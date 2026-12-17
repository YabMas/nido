(ns tasks.nido-verify
  "`bb nido:verify [:rev <commit>]` — the full verification of one commit of nido's main: the verb
   a release (`bb nido:release`) and the nightly scheduled job both call, and the only one that
   writes a verdict (`nido.platform.verdict`).

   Landings run a selected part of the suite; this is where the whole of it runs on purpose. It
   runs in a jj workspace of its own at the commit, never a live worktree, so what it judges is
   exactly the commit and nothing a session holds.

   HIDES the workspace the verification runs in (a jj workspace of the nido project's registered
   checkout, at the commit, in a directory of its own under the checkout's ignored
   `.cpcache/nido-verify/` — inside the checkout, so `bb nido:design:check` there reads it as the
   nido project's — forgotten and removed however the run ends, and any an earlier run left
   swept before the next one starts), the order of its steps, how it reads which tests failed (the SuiteReport
   `bb nido:test :report` writes), and how it bisects."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.boot.jobs :as jobs]
            [nido.platform.clutch :as clutch]
            [nido.platform.jj :as jj]
            [nido.platform.project :as project]
            [nido.platform.task-args :as task-args]
            [nido.platform.test-slot :as test-slot]
            [nido.platform.verdict :as verdict]))

(def ^:private budget-ms
  "How long one child — the full suite, the design check, one bisection run — may take."
  (* 2 60 60 1000))

(defn- short-id [c] (subs (str c) 0 (min 12 (count (str c)))))

(defn- say [& parts] (println (apply str "verify · " parts)) (flush))

(defn- jj-out
  "The trimmed output of a jj command in `dir` that reads without snapshotting its working copy —
   the registered checkout is a person's — or nil when it exits non-zero."
  [dir & args]
  (let [{:keys [exit out]} (apply jj/jj! dir "--ignore-working-copy" args)]
    (when (zero? exit) (str/trim (str out)))))

(defn- lines [s] (vec (remove str/blank? (str/split-lines (or s "")))))

;; ── which commit ────────────────────────────────────────────────────────────

(defn- resolve-main-commit
  "Revision `rev` (main@origin when nil) resolved in checkout `dir` to a full commit id, as
   {:commit id}, only when it is main@origin or an ancestor of it as `dir` last fetched origin;
   otherwise {:refused why}. A release resolves its commit the same way."
  [dir rev]
  (let [rev (if (str/blank? rev) "main@origin" (str/trim rev))
        ids (some-> (jj-out dir "log" "--no-graph" "-r" rev "-T" "commit_id ++ \"\\n\"") lines)]
    (cond
      (nil? ids)          {:refused (str rev " does not resolve in " dir)}
      (not= 1 (count ids)) {:refused (str rev " names " (count ids) " commits, not one")}
      :else
      (let [c (first ids)]
        (if (seq (jj-out dir "log" "--no-graph" "-r" (str c " & ::main@origin") "-T" "commit_id"))
          {:commit c}
          {:refused (str rev " (" (short-id c) ") is not origin's main or an ancestor of it")})))))

(defn- nido-checkout
  "The nido project's registered checkout: {:dir} or {:refused why}."
  []
  (let [dir (:directory (project/get-project "nido"))]
    (cond
      (str/blank? (str dir))  {:refused "the nido project is not registered (projects.edn) — no checkout to verify in"}
      (not (jj/repo? dir))    {:refused (str "the nido project's checkout " dir " is not a jj repository")}
      :else                   {:dir (str dir)})))

;; ── a workspace of its own ──────────────────────────────────────────────────

(def ^:private ws-prefix "nido-verify-")

(defn- workspace-root
  "Where `checkout`'s verification workspaces are made: a directory the checkout ignores
   (`/.cpcache` is in its .gitignore), so no snapshot of the person's working copy takes them in,
   and inside the checkout, so a check run in one resolves to the project the checkout is
   registered as (`tasks.nido-design/coords`) rather than to none."
  [checkout]
  (str (fs/path checkout ".cpcache" "nido-verify")))

(defn- workspace!
  "A jj workspace of `checkout`'s repository at commit `c`, in a directory made for it under
   `workspace-root`: {:name :dir}, or {:failed why}."
  [checkout c]
  (try
    (let [root (doto (workspace-root checkout) fs/create-dirs)
          dir  (str (fs/path (fs/create-temp-dir {:dir root :prefix ws-prefix}) "tree"))
          name (str ws-prefix (subs (str (random-uuid)) 0 8))
          {:keys [exit err]} (jj/jj! checkout "--ignore-working-copy" "workspace" "add" "--name" name "-r" c dir)]
      (if (zero? exit)
        {:name name :dir dir}
        (do (try (fs/delete-tree (fs/parent dir)) (catch Exception _ nil))
            {:failed (str "jj could not make a workspace at " (short-id c) ": " err)})))
    (catch Exception e {:failed (str "the workspace could not be made: " (or (ex-message e) (str (class e))))})))

(def ^:private tries
  "How many times a step that must happen — a cleanup, the verdict's recording — is tried before
   it is given up, each try waiting twice as long as the one before (0.2s … 12.8s, ~25s in all)."
  8)

(defn- attempt
  "Try `f` up to `tries` times, each a while after the last, the wait doubling, until it answers
   nil: nil once it did, or the reason the last try gave."
  [f]
  (loop [n 1]
    (let [why (try (f) (catch Exception e (or (ex-message e) (str (class e)))))]
      (cond (nil? why)   nil
            (< n tries)  (do (Thread/sleep (* 200 (bit-shift-left 1 (dec n)))) (recur (inc n)))
            :else        why))))

(defn- forget-workspace! [checkout name]
  (attempt #(let [r (jj/jj! checkout "--ignore-working-copy" "workspace" "forget" name)]
              (when-not (zero? (:exit r)) (str (:err r))))))

(defn- remove-dir! [d]
  (attempt #(do (fs/delete-tree d) (when (fs/exists? d) "it is still there"))))

(defn- forget!
  "Forget workspace `ws` and remove its directory, however its run ended: each step is tried even
   when the other failed, and tried again when it fails; one that still fails is said on stderr and
   left to the sweep the verification ends with, and the one the next starts with (`sweep!`)."
  [checkout {:keys [name dir]}]
  (when name
    (when-let [why (forget-workspace! checkout name)]
      (binding [*out* *err*] (say "could not forget workspace " name ": " why))))
  (when dir
    (when-let [why (remove-dir! (fs/parent dir))]
      (binding [*out* *err*] (say "could not remove " (fs/parent dir) ": " why)))))

(defn- sweep!
  "Forget every verification workspace `checkout`'s repository still lists and remove every
   directory under `workspace-root`: what a run ended past its own cleanup left (a SIGKILL, a host
   that went down, a cleanup step that kept failing). Run under the machine's test slot, so no
   other verification's workspace is live. Each one that could not be cleaned is said on stderr."
  [checkout]
  (doseq [name (lines (jj-out checkout "workspace" "list" "-T" "name ++ \"\\n\""))
          :when (str/starts-with? name ws-prefix)]
    (say "forgetting workspace " name ", left by an earlier verification")
    (when-let [why (forget-workspace! checkout name)]
      (binding [*out* *err*] (say "could not forget workspace " name ": " why))))
  (let [root (workspace-root checkout)]
    (when (fs/directory? root)
      (doseq [d (fs/list-dir root)]
        (say "removing " d ", left by an earlier verification")
        (when-let [why (remove-dir! d)]
          (binding [*out* *err*] (say "could not remove " d ": " why)))))))

(defn- on-shutdown!
  "Run `f` once: from the shutdown hook this registers, when the process ends before the returned
   function is called (an interrupt — SIGINT, SIGTERM — ends it without unwinding this thread), or
   from the returned function, which also unregisters the hook. Whichever comes first runs `f`; the
   other does nothing."
  [f]
  (let [done (atom false)
        once (fn [] (when (compare-and-set! done false true) (f)))
        hook (Thread. ^Runnable once)]
    (.addShutdownHook (Runtime/getRuntime) hook)
    (fn []
      (try (.removeShutdownHook (Runtime/getRuntime) hook) (catch IllegalStateException _ nil))
      (once))))

(defn- in-workspace
  "Call `(f dir)` in a workspace of its own at `c`, forgotten afterwards — when `f` returns or
   throws, and, through a shutdown hook, when the process is ended while `f` runs; {:failed why}
   when none could be made."
  [checkout c f]
  (let [ws (workspace! checkout c)]
    (if (:failed ws)
      ws
      (let [cleanup! (on-shutdown! #(forget! checkout ws))]
        (try (f (:dir ws)) (finally (cleanup!)))))))

;; ── its children ────────────────────────────────────────────────────────────

(defn- run-job*
  "Run `argv` in `dir` with `env` added as a Job of JobType `type`, its output echoed: {:exit :out},
   :exit nil, saying why, when its Job did not run to an exit."
  [type dir env argv]
  (let [r ((jobs/command-runner type) (vec argv) {:dir (str dir) :env env :echo? true :timeout-ms budget-ms})]
    (when-let [e (not-empty (:err r))] (binding [*out* *err*] (print e) (flush)))
    {:out (str (:out r))
     :exit
     (cond
        ;; a process's exit is never negative: command-runner answers -1 for a Job that ended
        ;; without one (cancelled, killed with its Enclosure), which is no exit at all
        (and (int? (:exit r)) (not (neg? (:exit r)))) (:exit r)
        (:exit r)      (do (say (first argv) " did not run to an exit: " (or (not-empty (str/trim (str (:err r)))) "its Job ended without one")) nil)
        (:timed-out r) (do (say (first argv) " ran out of its budget") nil)
        :else          (do (say (:message r)) nil))}))

(defn- run-job!
  "Run `argv` as `run-job*` does: its exit code, or nil, saying why, when its Job did not run to an
   exit."
  [type dir env argv]
  (:exit (run-job* type dir env argv)))

(defn- read-report [f]
  (when (fs/exists? f) (try (edn/read-string (slurp f)) (catch Exception _ nil))))

(defn- suite!
  "bb nido:test in workspace `dir` under `hold-env`, writing its SuiteReport: the whole own suite,
   or only namespace `ns` when given. {:exit :wall-ms :report}, :exit nil when it did not run to an
   exit."
  [dir hold-env & [ns]]
  (let [rf   (str (fs/path (fs/parent dir) (str "report-" (random-uuid) ".edn")))
        argv (into ["bb" "nido:test"]
                   (concat (if ns [":namespaces" (pr-str [(symbol ns)])] [":suite" ":own"])
                           [":report" rf]))
        t0   (System/currentTimeMillis)
        exit (run-job! :test-suite dir (merge (clutch/child-env) hold-env) argv)]
    {:exit exit :wall-ms (- (System/currentTimeMillis) t0) :report (read-report rf)}))

(def ^:private design-stood
  "The line `bb nido:design:check` prints when it checked nido's tree against nido's declared design
   and found it stands. Its exit 0 alone does not say so: it exits 0 too for a directory it reads as
   no registered project's, or as a project with no design — \"nothing to check\"."
  "design:check ok · nido stands up its declared design")

(defn- design-check!
  "bb nido:design:check over workspace `dir`: its exit code, nil when it did not run to an exit —
   and 2, saying why, for an exit 0 that is no reading of nido's design (`design-stood` unsaid)."
  [dir]
  (let [{:keys [exit out]} (run-job* :fukan-check dir (clutch/child-env) ["bb" "nido:design:check" ":cwd" (str dir)])]
    (if (and (= 0 exit) (not (str/includes? out design-stood)))
      (do (say "the design check exited 0 without checking nido's design: "
               (or (some #(when (str/starts-with? % "design:check ok") %) (lines out)) "it said nothing"))
          2)
      exit)))

;; ── the verdict ─────────────────────────────────────────────────────────────

(defn- judge
  "The verdict of one verification, from why its workspace could not be made (nil when it was), the
   suite's exit (nil when it did not run to one) and the design check's: {:verdict :why?}. Red
   wins over undecided: a suite that ran to a non-zero exit, or a design check that found a
   violation (1), is evidence against the commit however the other part went."
  [ws-failed suite-exit design-exit]
  (cond
    ws-failed
    {:verdict :undecided :why ws-failed}

    (or (and (int? suite-exit) (not (zero? suite-exit))) (= 1 design-exit))
    {:verdict :red}

    (nil? suite-exit)
    {:verdict :undecided :why "the suite did not run to an exit"}

    (not (#{0 1} design-exit))
    {:verdict :undecided :why (if (nil? design-exit)
                                "the design check did not run to an exit"
                                (str "the design check could not decide (exit " design-exit ")"))}

    :else {:verdict :green}))

(defn- green-base
  "The newest ancestor of `c` holding a green verdict, read in `checkout`, or nil when none does:
   every ancestor, through any parent of a merge, newest first as jj orders them."
  [checkout c]
  (some #(when (= :green (:verdict (verdict/verdict-of %))) %)
        (lines (jj-out checkout "log" "--no-graph" "-r" (str "::" c " ~ " c) "-T" "commit_id ++ \"\\n\""))))

(defn- fails?
  "Whether SuiteReport `report` says test `t` ({:ns :test}) fails: a deftest only when the report
   names that deftest failing — its namespace failing as a whole (it did not load) is not that test
   reported failing, so a bisection never puts the test's first failure where it never ran — and a
   namespace whole (test nil) when the report names any failure of that namespace."
  [report {:keys [ns test]}]
  (boolean (some (fn [f] (and (= ns (:ns f)) (or (nil? test) (= test (:test f)))))
                 (:failing report))))

(defn- bisect
  "The first commit of `range` — the commits after the green base up to the red one, oldest first,
   the red one last and known to fail — at which test `t` fails while at the one before it (or the
   green base) it does not, by halving: `run-at` (fn [commit ns]) answers that commit's SuiteReport
   of the namespace alone, or {:failed why}. {:first-failing commit} or {:unbisected why}."
  [range t run-at]
  (loop [lo -1 hi (dec (count range))]
    (if (<= (- hi lo) 1)
      {:first-failing (nth range hi)}
      (let [mid (quot (+ lo hi) 2)
            r   (run-at (nth range mid) (:ns t))]
        (cond
          (:failed r)    {:unbisected (str "the bisection run at " (short-id (nth range mid)) " " (:failed r))}
          (fails? r t)   (recur lo mid)
          :else          (recur mid hi))))))

(defn- bisect-all
  "Each failing test of a red verdict of `c`, with its :first-failing over green-base..c, or why it
   was not bisected."
  [checkout c base failing hold-env]
  (if (nil? base)
    (mapv #(assoc % :unbisected "no green ancestor is recorded") failing)
    (let [range  (lines (jj-out checkout "log" "--no-graph" "--reversed" "-r"
                                (str "first_ancestors(" c ") ~ ::" base)
                                "-T" "commit_id ++ \"\\n\""))
          cache  (atom {})
          run-at (fn [commit ns]
                   (or (get @cache [commit ns])
                       (let [r (in-workspace checkout commit
                                             (fn [dir]
                                               (say "bisecting " ns " at " (short-id commit))
                                               (let [{:keys [exit report]} (suite! dir hold-env ns)]
                                                 (cond (nil? exit)    {:failed "did not run to an exit"}
                                                       (nil? report)  {:failed (str "wrote no report (exit " exit ")")}
                                                       :else          report))))]
                         (swap! cache assoc [commit ns] r)
                         r)))]
      (if (or (empty? range) (not= c (peek range)))
        (mapv #(assoc % :unbisected (str "the commits after " (short-id base) " up to " (short-id c) " could not be listed")) failing)
        (mapv (fn [t] (merge t (try (bisect range t run-at)
                                    (catch Exception e {:unbisected (str "the bisection failed: " (or (ex-message e) (str (class e))))}))))
              failing)))))

(defn- red-why
  "Why a red verdict is red, where its failing tests do not say it: a suite that exited non-zero
   with a report naming no failing test — and which of its children exited so, or that it wrote
   no report — or a design check that found a violation, or could not decide beside a failing
   suite. Nil when the report names the failures and nothing else needs saying."
  [{:keys [exit report design]}]
  (let [unnamed (seq (keep #(when (:unnamed-failure %) (str (:child %) " (exit " (:exit %) ")"))
                           (:children report)))
        parts   (cond-> []
                  (and (int? exit) (not (zero? exit)) (empty? (:failing report)))
                  (conj (str "the suite exited " exit " naming no failing test"
                             (cond (nil? report) " — it wrote no report"
                                   unnamed       (str " — non-zero with no failure named: " (str/join ", " unnamed))
                                   :else         "")))

                  (and (int? exit) (not (zero? exit)) (seq (:failing report)) unnamed)
                  (conj (str "children exited non-zero naming no failing test: " (str/join ", " unnamed)))

                  (= 1 design)
                  (conj "the design check found a violation (exit 1)")

                  (not (#{0 1} design))
                  (conj (if (nil? design)
                          "the design check did not run to an exit"
                          (str "the design check could not decide (exit " design ")"))))]
    (when (seq parts) (str/join "; " parts))))

(defn- print-verdict [{:keys [commit verdict failing why green-base]}]
  (println (str "verify · " (short-id commit) " is " (str/upper-case (name verdict))
                (when why (str " — " why))))
  (when green-base (println (str "  newest green ancestor: " (short-id green-base))))
  (doseq [{:keys [ns test first-failing unbisected]} failing]
    (println (str "  failing: " ns (when test (str "/" test))
                  (cond first-failing (str " · first fails at " (short-id first-failing))
                        unbisected    (str " · not bisected: " unbisected))))))

(declare verdict-of-run*)

(defn- verdict-of-run
  "The Verdict of verifying `commit` in a workspace of `checkout`'s own under `hold-env`: the whole
   own suite and the design check, then, for a red one, each failing test bisected."
  [checkout commit hold-env]
  (sweep! checkout)
  ;; and again at the end, still under the slot: whatever workspace of this run a cleanup step
  ;; could not clean is tried once more before the run ends
  (try (verdict-of-run* checkout commit hold-env)
       (finally (sweep! checkout))))

(defn- verdict-of-run*
  [checkout commit hold-env]
  (let [t0      (System/currentTimeMillis)
        ran     (in-workspace checkout commit
                              (fn [wdir]
                                (say "running the whole own suite in " wdir)
                                (let [s (suite! wdir hold-env)]
                                  (say "running the design check")
                                  (assoc s :design (design-check! wdir)))))
        ws-fail (:failed ran)
        j       (judge ws-fail (:exit ran) (:design ran))
        red?    (= :red (:verdict j))
        failing (if red?
                  (vec (distinct (map #(select-keys % [:ns :test]) (:failing (:report ran)))))
                  [])
        why     (or (:why j) (when red? (red-why ran)))
        base    (when red? (green-base checkout commit))
        failing (if (seq failing) (bisect-all checkout commit base failing hold-env) failing)]
    (cond-> {:commit commit :at (System/currentTimeMillis)
             :verdict (:verdict j)
             :suite {:exit (:exit ran) :wall-ms (when-not ws-fail (or (:wall-ms ran) (- (System/currentTimeMillis) t0)))}
             :design {:exit (:design ran)}
             :failing failing
             :green-base base}
      why (assoc :why why))))

(defn- verify*
  "The verification of `rev` (main@origin when nil): its exit code."
  [rev]
  (let [{:keys [dir refused]} (nido-checkout)]
    (if refused
      (do (say "REFUSED — " refused) 2)
      (let [{:keys [exit err]} (jj/fetch-origin! dir {:ignore-working-copy? true})]
        (if-not (zero? exit)
          (do (say "REFUSED — origin could not be fetched in " dir ": " err) 2)
          (let [{:keys [commit refused]} (resolve-main-commit dir rev)]
            (if refused
              (do (say "REFUSED — " refused) 2)
              (let [undecided (fn [why]
                                {:commit commit :at (System/currentTimeMillis) :verdict :undecided
                                 :suite {:exit nil :wall-ms nil} :design {:exit nil} :failing []
                                 :green-base nil :why why})
                    lock      (Object.)
                    kept      (atom nil)
                    ;; a resolved commit is recorded once whatever happens after: the first verdict
                    ;; handed here is recorded, and every later one answers it instead
                    ;; tried again while it fails (a full disk, a moment's lock): a run that resolved its
                    ;; commit gives up recording it only once every try has failed
                    record!   (fn [v] (locking lock
                                        (or @kept
                                            (if-let [why (attempt #(do (verdict/record! v) nil))]
                                              (throw (ex-info (str "the verdict could not be recorded: " why) {:verdict v}))
                                              (reset! kept v)))))
                    disarm!   (on-shutdown!
                               #(when-not @kept
                                  (try (record! (undecided "the verification was ended before it recorded a verdict"))
                                       (catch Throwable _ nil))))
                    failed    #(str % (or (ex-message %2) (str (class %2))))
                    v (try
                        (test-slot/with-slot
                          {:workstream (not-empty (System/getenv "NIDO_CORE_WS")) :worktree dir
                           :command (str "bb nido:verify " (short-id commit))}
                          {}
                          (fn [hold]
                            (say "verifying " commit " · holding the test slot")
                            ;; recorded under the hold, so the slot is held until it is recorded
                            (record! (try (verdict-of-run dir commit (test-slot/hold-env hold))
                                          (catch Exception e (undecided (failed "the verification failed: " e)))))))
                        (catch Exception e
                          (record! (undecided (failed "the verification ended without a verdict: " e)))))]
                (disarm!)
                (print-verdict v)
                (case (:verdict v) :green 0 :red 1 2)))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  verify
  "`bb nido:verify [:rev <commit>]`: fetch origin in the nido project's registered checkout;
   resolve :rev (main@origin when not given) to a full commit id, refusing — exit 2, recording
   nothing — one that is not main@origin or an ancestor of it. Holding the machine's test slot for
   the whole verification, make a jj workspace of its own at that commit, run `bb nido:test :suite
   :own` there under that hold with a suite report, then `bb nido:design:check` there, and record
   the commit's one Verdict. When it is red and the suite named failing tests, bisect each over
   the commits after the newest green ancestor up to the verified one, running only its namespace
   at each in a workspace of its own, and record the first commit it fails at, or why it was not
   bisected. Print the verdict, and exit 0 for green, 1 for red, 2 for undecided."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:rev})
        code (try (verify* (some-> (:rev opts) str))
                  (catch Exception e
                    (say "FAILED — " (or (ex-message e) (str (class e))))
                    2))]
    (System/exit code)))
