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
   nido project's — which the run tries to forget and remove, and a later run tries again where it
   could not), the order of its steps, how it reads which tests failed (the SuiteReport
   `bb nido:test :report` writes), and how it bisects."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.boot.jobs :as jobs]
            [nido.platform.admission :as admission]
            [nido.platform.clutch :as clutch]
            [nido.platform.jj :as jj]
            [nido.platform.project :as project]
            [nido.platform.task-args :as task-args]
            [nido.platform.launch :as launch]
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
   `workspace-root`: {:name :dir}, or {:failed why}. It holds every file of the commit, whatever
   sparse patterns the checkout carries: the suite runs the tests it finds on disk.
   jj makes no workspace under `--ignore-working-copy`, so this one command goes without it."
  [checkout c]
  (try
    (let [root (doto (workspace-root checkout) fs/create-dirs)
          dir  (str (fs/path (fs/create-temp-dir {:dir root :prefix ws-prefix}) "tree"))
          name (str ws-prefix (subs (str (random-uuid)) 0 8))
          {:keys [exit err]} (jj/jj! checkout "workspace" "add" "--name" name
                                        "--sparse-patterns" "full" "-r" c dir)]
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
   other verification's workspace is live. Each one that could not be cleaned is said on stderr,
   and so is a listing that could not be read. It never throws: a cleanup that fails costs the
   verification nothing."
  [checkout]
  (let [warn   (fn [& parts] (binding [*out* *err*] (apply say parts)))
        listed (atom nil)]
    (when-let [why (attempt #(if-let [out (jj-out checkout "workspace" "list" "-T" "name ++ \"\\n\"")]
                               (do (reset! listed (lines out)) nil)
                               "jj could not list them"))]
      (warn "could not read which workspaces are left in " checkout ": " why))
    (doseq [name @listed :when (str/starts-with? name ws-prefix)]
      (say "forgetting workspace " name ", left by a verification")
      (when-let [why (forget-workspace! checkout name)]
        (warn "could not forget workspace " name ": " why)))
    (let [root (workspace-root checkout)
          dirs (atom nil)]
      (when-let [why (attempt #(do (reset! dirs (when (fs/directory? root) (vec (fs/list-dir root)))) nil))]
        (warn "could not read which workspace directories are left in " root ": " why))
      (doseq [d @dirs]
        (say "removing " d ", left by a verification")
        (when-let [why (remove-dir! d)]
          (warn "could not remove " d ": " why))))))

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

(def ^:private job-stop-wait-ms
  "How long an ended verification waits for the Job it was running to end."
  20000)

(defn- to-its-end
  "What `run` answers, called on a thread of its own. When this process is ended meanwhile
   (`on-shutdown!`), that thread is interrupted, which ends the Job its launch opened — cancelled
   where it waits to be admitted, ended with every process of it where it runs — and waited for;
   the caller is then thrown to, so it starts no other."
  [run]
  (let [answer   (promise)
        stopped  (atom false)
        t        (doto (Thread. ^Runnable (bound-fn* #(deliver answer (try {:value (run)} (catch Throwable e {:thrown e}))))
                                "nido-verify-job")
                   (.start))
        disarm!  (on-shutdown! #(when-not (realized? answer)
                                  (reset! stopped true)
                                  (say "ending the Job it was running")
                                  (.interrupt ^Thread t)
                                  (when (nil? (deref answer job-stop-wait-ms nil))
                                    (say "the Job it was running did not end in " (quot job-stop-wait-ms 1000)
                                         "s: `bb nido:core:status` lists it"))))
        {:keys [value thrown]} @answer]
    (when @stopped (throw (ex-info "the verification was ended, and the Job it was running with it" {})))
    (disarm!)
    (when thrown (throw thrown))
    value))

(defn- run-job*
  "Run `argv` in `dir` with `env` added as a Job of JobType `type`, its output echoed: {:exit :out},
   :exit nil, saying why, when its Job did not run to an exit. The Job ends with this process
   (`to-its-end`)."
  [type dir env argv]
  (let [r (to-its-end #((jobs/command-runner type) (vec argv) {:dir (str dir) :env env :echo? true :timeout-ms budget-ms}))]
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

(defn- inconclusive
  "Why a bisection run whose SuiteReport `report` does not name test `t` failing cannot say that it
   passes, or nil when it can: a child that failed naming no failing test, a run that failed naming
   none, or `t`'s namespace failing as a whole, may each have ended before `t` ran."
  [report {:keys [ns]}]
  (cond
    (some :unnamed-failure (:children report))
    "had a child that failed naming no failing test"

    (and (not= 0 (:exit report 0)) (not-any? :test (:failing report)))
    (str "failed (exit " (:exit report) ") naming no failing test")

    (some #(and (= ns (:ns %)) (nil? (:test %))) (:failing report))
    (str "failed " ns " as a whole")))

(defn- bisect
  "The first commit of `range` — the commits after the green base up to the red one, oldest first,
   the red one last and known to fail — at which test `t` fails while at the one before it (or the
   green base) it does not, by halving: `run-at` (fn [commit ns]) answers that commit's SuiteReport
   of the namespace alone, or {:failed why}. {:first-failing commit} or {:unbisected why} — the
   latter too when a run that does not name `t` failing is `inconclusive`: it is no pass."
  [range t run-at]
  (loop [lo -1 hi (dec (count range))]
    (if (<= (- hi lo) 1)
      {:first-failing (nth range hi)}
      (let [mid (quot (+ lo hi) 2)
            r   (run-at (nth range mid) (:ns t))]
        (if (and (not (:failed r)) (fails? r t))
          (recur lo mid)
          (if-let [why (or (:failed r) (inconclusive r t))]
            {:unbisected (str "the bisection run at " (short-id (nth range mid)) " " why)}
            (recur mid hi)))))))

(def ^:private no-green-base "no green ancestor is recorded")

(defn- bisect-all
  "Each failing test of a red verdict of `c`, with its :first-failing over green-base..c, or why it
   was not bisected, each handed to `note!`, when given, as soon as it is answered."
  [checkout c base failing hold-env & [note!]]
  (if (nil? base)
    (mapv #(assoc % :unbisected no-green-base) failing)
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
                                                       :else          (assoc report :exit exit)))))]
                         (swap! cache assoc [commit ns] r)
                         r)))]
      (if (or (empty? range) (not= c (peek range)))
        (mapv #(assoc % :unbisected (str "the commits after " (short-id base) " up to " (short-id c) " could not be listed")) failing)
        (mapv (fn [t]
                (let [b (merge t (try (bisect range t run-at)
                                      (catch Exception e {:unbisected (str "the bisection failed: " (or (ex-message e) (str (class e))))})))]
                  (when note! (note! b))
                  b))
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

;; What a verification has found so far is a map in an atom, `found`, each part noted as soon as it
;; is known, so a run that ends early still has it: :no-workspace, why its workspace could not be
;; made; :suite, the suite's {:exit :wall-ms :report}; :design, {:exit} of the design check; :base,
;; the green base of a red one; :bisected, the failing tests answered so far.

(defn- judged
  "`judge` of what `found` holds: a part it does not hold did not run to an exit."
  [{:keys [no-workspace suite design]}]
  (judge no-workspace (:exit suite) (:exit design)))

(defn- red? [found] (= :red (:verdict (judged found))))

(defn- failing-tests
  "The tests `found`'s suite report names failing, each once."
  [found]
  (vec (distinct (map #(select-keys % [:ns :test]) (:failing (:report (:suite found)))))))

(defn- verdict-from
  "The Verdict of `commit` from what its verification `found`. `ended` is nil for a verification
   that went through, else why it ended early: such a run is red when what it had found was red —
   keeping each failing test, one it had not bisected saying so — and undecided, for that reason,
   otherwise."
  [commit {:keys [suite design base bisected] :as found} ended]
  (let [j        (judged found)
        red      (red? found)
        answered (into {} (map (juxt (juxt :ns :test) identity)) bisected)
        why      (cond
                   red   (not-empty (str/join "; " (remove nil? [(red-why (assoc suite :design (:exit design))) ended])))
                   ended ended
                   :else (:why j))]
    (cond-> {:commit commit :at (System/currentTimeMillis)
             :verdict (cond red :red ended :undecided :else (:verdict j))
             :suite {:exit (:exit suite) :wall-ms (:wall-ms suite)}
             :design {:exit (:exit design)}
             :failing (if red
                        (mapv #(or (answered [(:ns %) (:test %)])
                                   (assoc % :unbisected (if (and ended (or base (not (contains? found :base))))
                                                          (str "the run ended before it was: " ended)
                                                          no-green-base)))
                              (failing-tests found))
                        [])
             :green-base (when red base)}
      why (assoc :why why))))

(defn- note-base!
  "Note in `found` the green base of `commit`, once what it holds is red and it has none noted."
  [checkout commit found]
  (when (and (red? @found) (not (contains? @found :base)))
    (swap! found assoc :base (green-base checkout commit))))

(defn- ended-verdict
  "The Verdict of a verification of `commit` that ended early, for the reason `ended`, from what it
   had `found`. A red one's green base is read now when the run had not read it; one that cannot be
   read is said in the verdict's :why and never costs the red."
  [checkout commit found ended]
  (let [unread (try (note-base! checkout commit found) nil
                    (catch Throwable e (str "its green base could not be read: " (or (ex-message e) (str (class e))))))]
    (verdict-from commit @found (str/join "; " (remove nil? [ended unread])))))

(defn- examine!
  "Run the whole own suite and the design check on `commit` in a workspace of `checkout`'s own under
   `hold-env`, then, when they found it red, bisect each failing test, noting all of it in `found`."
  [checkout commit hold-env found]
  (let [ran (in-workspace checkout commit
                          (fn [wdir]
                            (say "running the whole own suite in " wdir)
                            (swap! found assoc :suite (suite! wdir hold-env))
                            ;; read before the design check, so a run interrupted in it has it
                            (note-base! checkout commit found)
                            (say "running the design check")
                            (swap! found assoc :design {:exit (design-check! wdir)})
                            nil))]
    (when-let [why (:failed ran)] (swap! found assoc :no-workspace why))
    (note-base! checkout commit found)
    (when-let [failing (and (red? @found) (seq (failing-tests @found)))]
      (swap! found assoc :bisected
             (bisect-all checkout commit (:base @found) failing hold-env
                         #(swap! found update :bisected (fnil conj []) %))))))

(defn- verdict-of-run
  "The Verdict of verifying `commit` in a workspace of `checkout`'s own under `hold-env`, what it
   finds noted in `found` as it goes (`examine!`)."
  [checkout commit hold-env found]
  (sweep! checkout)
  ;; and again at the end, still under the slot: whatever workspace of this run a cleanup step
  ;; could not clean is tried once more before the run ends
  (try (examine! checkout commit hold-env found)
       (finally (sweep! checkout)))
  (verdict-from commit @found nil))

(defn- to-verify
  "What a verification of `rev` (main@origin when nil) verifies, once origin is fetched in the nido
   project's registered checkout: {:dir :commit}, or {:refused why} — a step that threw refuses
   too, since it resolved no commit to verify."
  [rev]
  ;; the checkout, once known, is kept on a refusal however it came, so the refusal still sweeps
  (let [known (atom nil)]
    (try
      (let [{:keys [dir refused]} (nido-checkout)]
        (if refused
          {:refused refused}
          (do (reset! known dir)
              (let [{:keys [exit err]} (jj/fetch-origin! dir {:ignore-working-copy? true})]
                (if (zero? exit)
                  (merge {:dir dir} (resolve-main-commit dir rev))
                  {:dir dir :refused (str "origin could not be fetched in " dir ": " err)})))))
      (catch Exception e
        (cond-> {:refused (str "no commit could be resolved: " (or (ex-message e) (str (class e))))}
          @known (assoc :dir @known))))))

(defn- with-slot
  "Call `(f hold)` holding the machine's test slot for `who`; while it waits, its allocation stands
   aside (`admission/stand-aside`), so the holder's suite never waits for room this one keeps."
  [who f]
  (admission/stand-aside
   (fn [resume!] (test-slot/with-slot who {:may-run? launch/may-run?} (fn [hold] (resume!) (f hold))))))

(defn- verify*
  "The verification of `rev` (main@origin when nil): its exit code."
  [rev]
  (let [{:keys [dir commit refused]} (to-verify rev)]
    (if refused
      (do (say "REFUSED — " refused)
          ;; a refusal still cleans what an earlier verification left, when it knows the checkout
          (when dir
            (try (with-slot
                   {:workstream (not-empty (System/getenv "NIDO_CORE_WS")) :worktree dir
                    :command "bb nido:verify (sweep)"}
                   (fn [_] (sweep! dir)))
                 (catch Throwable e
                   (binding [*out* *err*]
                     (say "could not sweep earlier verifications' workspaces: "
                          (or (ex-message e) (str (class e))))))))
          2)
      (let [found     (atom {})
            ended     #(ended-verdict dir commit found %)
            lock      (Object.)
            kept      (atom nil)
            over?     (atom false)
            ;; at most one verdict: the first handed here that the store takes is the run's,
            ;; and every later one answers it instead. Tried again while it fails (a full
            ;; disk, a moment's lock), given up only once every try has failed — and never
            ;; tried once the run's hold of the slot is over, whoever asks
            record!   (fn [v] (locking lock
                                (or @kept
                                    (if-let [why (if @over?
                                                   "the test slot is released"
                                                   (attempt #(do (verdict/record! v) nil)))]
                                      (throw (ex-info (str "the verdict could not be recorded: " why) {:verdict v}))
                                      (reset! kept v)))))
            disarm!   (on-shutdown!
                       #(when-not @kept
                          (try (record! (ended "the verification was ended before it recorded a verdict"))
                               (catch Throwable _ nil))))
            failed    #(str % (or (ex-message %2) (str (class %2))))
            ;; the run's last tries, once `e` ended it with no verdict kept
            last-try! (fn [e]
                        (try (record! (ended (failed "the verification ended without a verdict: " e)))
                             ;; the hook's try is made here, not once this run has chosen its exit
                             ;; code, so a verdict it does record is the one the code answers for
                             (catch Throwable e2 (disarm!) (or @kept (throw e2)))))
            held?     (atom false)
            v (try
                (with-slot
                  {:workstream (not-empty (System/getenv "NIDO_CORE_WS")) :worktree dir
                   :command (str "bb nido:verify " (short-id commit))}
                  (fn [hold]
                    (reset! held? true)
                    (say "verifying " commit " · holding the test slot")
                    ;; every try at recording is made in here, under the hold
                    (try
                      (record! (try (verdict-of-run dir commit (test-slot/hold-env hold) found)
                                    (catch Throwable e (ended (failed "the verification failed: " e)))))
                      (catch Throwable e (last-try! e))
                      (finally (locking lock (reset! over? true))))))
                (catch Throwable e
                  (cond @kept  @kept
                        @held? (throw e)
                        ;; the slot was never granted, so nothing was started under it
                        :else  (last-try! e))))]
        (disarm!)
        (print-verdict v)
        (case (:verdict v) :green 0 :red 1 2)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  verify
  "`bb nido:verify [:rev <commit>]`: fetch origin in the nido project's registered checkout;
   resolve :rev (main@origin when not given) to a full commit id, refusing — exit 2, recording
   nothing — one that is not main@origin or an ancestor of it. Holding the machine's test slot for
   the whole verification, make a jj workspace of its own at that commit, run `bb nido:test :suite
   :own` there under that hold with a suite report, then `bb nido:design:check` there, and record
   a Verdict for the commit before letting the slot go: at most one a run, and one whenever the
   verdict store can be written, a run that fails or is interrupted included — red when what it had found by then was red, else
   undecided, saying why. When it is red and the suite named failing tests, bisect each over
   the commits after the newest green ancestor up to the verified one, running only its namespace
   at each in a workspace of its own, and record the first commit it fails at, or why it was not
   bisected. Print the verdict, and exit 0 for green, 1 for red, 2 for undecided. Outside nido's
   runtime — a person's host checkout before cutover — its Jobs run under the harness's Enclosure
   driver (`jobs/harness-outside-runtime!`), as `bb nido:test`'s do."
  [& args]
  (jobs/harness-outside-runtime!)
  (let [[_ opts] (task-args/split-args args #{:rev})
        code (try (verify* (some-> (:rev opts) str))
                  (catch Throwable e
                    (say "FAILED — " (or (ex-message e) (str (class e))))
                    2))]
    (System/exit code)))
