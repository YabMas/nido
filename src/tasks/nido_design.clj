;; src/tasks/nido_design.clj
(ns tasks.nido-design
  "`bb nido:design:check` — does this worktree's code stand up the project's declared design?
   `bb nido:design:diff`  — what does this branch change about that declaration?
   `bb nido:fabric:retrace` — carry what was judged of the claims this branch moved

   The terminal-facing half of the same readings the briefing, the review loop and the landing
   gate use. It exists so a human can ask the questions directly and get the answers a machine
   would have got, rather than second, kinder ones."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.boot.jobs :as jobs]
   [nido.design.check :as design]
   [nido.platform.config :as config]
   [nido.platform.task-args :as task-args]
   [nido.coordinator.record.fabric :as rf]
   [nido.coordinator.record.workstream :as cws]
   [nido.review.cwd :as rcwd]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.jj :as jj]))

(defn- project-for-dir
  "The registered project whose directory contains `dir` — how a check run in the project's own
   checkout, rather than in one of its session worktrees, still knows whose design it is
   reading. Longest match wins, so a project nested inside another resolves to the inner one."
  [dir]
  (->> (config/read-projects)
       (filter (fn [[_ {:keys [directory]}]] (str/starts-with? (str dir) (str directory))))
       (sort-by (fn [[_ {:keys [directory]}]] (- (count (str directory)))))
       ffirst))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  coords
  "[project worktree] for `cwd`: a nido session's if cwd is inside one, otherwise the project's
   own checkout. Returns nil when cwd belongs to no registered project at all.

   Public because the landing gate asks the same question, and two answers to \"whose design is
   this?\" would eventually disagree about a nested checkout."
  [cwd]
  (if-let [{:keys [project worktree]} (try (lifecycle/session-from-cwd cwd) (catch Throwable _ nil))]
    [project worktree]
    (when-let [p (project-for-dir cwd)] [p cwd])))

(defn- fukan-line
  "The one line saying which fukan answered a check, or nil for a check that carries none."
  [fukan]
  (case (:kind fukan)
    :unread    (str "fukan: unread — " (:unread fukan))
    :root      (str "fukan: " (:root fukan) " (neither a jj workspace nor a git checkout)")
    (:workspace :checkout)
               (str "fukan: " (:root fukan) " @ " (subs (:commit fukan) 0 (min 12 (count (:commit fukan))))
                    (when (:edited fukan) " · its working copy holds edits")
                    (when (:working-copy fukan) " · fukan's registered checkout, not a pin"))
    nil))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  check
  "Report the design status of the worktree at `:cwd` (default: here). Returns the exit code."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        cwd      (or (:cwd opts) (System/getProperty "user.dir"))]
    (if-let [[project worktree] (coords cwd)]
      (let [result (design/check project worktree)]
        (when-let [l (fukan-line (:fukan result))] (println (str "design:check · " l)))
        (case (:status result)
          :unmodelled  (do (println (str "design:check ok · " (design/unmodelled-line project)
                                          " — nothing to check"))
                           0)
          :satisfied   (do (println (str "design:check ok · " project " stands up its declared design"))
                           0)
          :violated    (let [{:keys [body] n :count} (design/refusal result)]
                         (println (str "design:check REFUSED · " n " violation"
                                       (when (not= 1 n) "s") " of " project
                                       "'s declared design\n"))
                         (println body)
                         1)
          :undecidable (do (println (str "design:check UNDECIDABLE · " (:error result)))
                           (println "\nThis is not a clean bill of health: nobody could tell. Fix the\nchecker before reading anything into a green run.")
                           2)))
      (do (println (str "design:check ok · " cwd " belongs to no registered project — nothing to check"))
          0))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  cmd
  "bb entry point: exits non-zero on a refusal, so a recipe that runs it before the push stops
   there without anyone having to read the output. Outside nido's runtime its fukan readings run
   as Jobs under the harness's Enclosure driver (`jobs/harness-outside-runtime!`), as
   `bb nido:land:check`'s do — what `bb nido:verify` runs from a host checkout."
  [& args]
  (jobs/harness-outside-runtime!)
  (let [code (apply check args)]
    (when-not (zero? code) (System/exit code))))

(defn- workstream-scope
  "The selection the workstream running in `cwd` settled on, or nil.

   The baseline round is the one round that reads the code before deciding which part of the
   declaration governs its area, and it records that decision as `:scope`. Every later session
   on the workstream is briefed with exactly that part — and a diff shown at a different width
   than the briefing answers a question nobody asked.

   nil outside a session, and nil before the workstream is baselined: the round whose job is to
   establish a scope cannot be handed one."
  [cwd]
  (try
    (when-let [[project ws-id] (rcwd/project+ws-from-cwd cwd)]
      (:scope (cws/latest-entry project ws-id :baseline)))
    (catch Throwable _ nil)))

(defn- spec-dirs-at
  "`project`'s spec dirs at `from`, as `jj/materialize-spec-dirs!` writes them; or nil once `verb`
   has said why there are none: the revision names nothing, or a file it holds could not be read."
  [verb project worktree from spec-dirs]
  (try (or (jj/materialize-spec-dirs! worktree from spec-dirs)
           (println (str verb " · could not read " project " at " from " — does that revision exist?")))
       (catch clojure.lang.ExceptionInfo e
         (when-not (:unreadable (ex-data e)) (throw e))
         (println (str verb " UNDECIDABLE · " (ex-message e))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  diff
  "Print what this branch changes about the project's declared design. Returns the exit code.

   Zero whatever it finds. This is a READING, not a gate: it answers a question a human asked
   before deciding whether the change is one they want, and a non-zero exit would make it
   unusable in exactly the place it is most useful — beside a `check` that means something
   different by refusing."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:from})
        cwd      (or (:cwd opts) (System/getProperty "user.dir"))
        from     (or (:from opts) "main")]
    (if-let [[project worktree] (coords cwd)]
      ;; `design-of` is asked for the spec dirs to materialize with, not for the answer —
      ;; `design/diff` says :unmodelled for itself, and two paths to one answer is how the
      ;; sentence came to be written twice in this function.
      (if-let [{:keys [spec-dirs select]} (design/design-of project worktree)]
        ;; explicit flag, then the workstream's settled scope, then the project's default.
        ;; The middle one is the point: a session briefed with one part of the declaration is
        ;; shown its change at the same width.
        (let [scope    (or (:scope opts) (workstream-scope cwd) select)
              base-dir (spec-dirs-at "design:diff" project worktree from spec-dirs)]
          (if-not base-dir
            1
            (try
              (let [{:keys [status diff digest error]}
                    (design/diff project worktree base-dir scope)]
                (case status
                  :unmodelled (println (str "design:diff · " (design/unmodelled-line project)))
                  :unchanged  (println (str "design:diff · this branch changes nothing about "
                                            project "'s declared design (" digest ")"))
                  :changed    (do (println (str "design:diff · what this branch changes about "
                                                project "'s declared design, against " from
                                                (when scope (str ", scoped to " (pr-str scope)))
                                                "\n"))
                                  (println diff)
                                  (println (str "design digest on this branch: " digest))
                                  (println (str "Quote it in the approval — a design reviewed "
                                                "over a working copy\nis carried by no revision, "
                                                "so nothing else names what was approved.")))
                  :undecidable (println (str "design:diff UNDECIDABLE · " error))))
              0
              (finally (fs/delete-tree base-dir)))))
        (do (println (str "design:diff · " (design/unmodelled-line project))) 0))
      (do (println (str "design:diff · " cwd " belongs to no registered project")) 0))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  diff-cmd
  "bb entry point for the diff."
  [& args]
  (let [code (apply diff args)]
    (when-not (zero? code) (System/exit code))))

;; ── retrace: carry what was judged of claims a change moved ─────────────────────────────────

(defn- original-id
  "The id of the record a carried copy copies — fukan's `<original id>~<digest>`."
  [id]
  (subs id 0 (or (str/last-index-of id "~") (count id))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  retrace
  "Carry the fabric records about the claims this change MOVED — written into their owner's form,
   so under another id, nothing else about them changed — onto their new ids, so nothing is judged
   again because it moved. The moves are read off the canvas against `:rename-from` (main): a claim
   of the same name under another id. fukan copies every record the moves touch (`retrace`); each
   copy is appended to the ledger its original is in — the project's, or this session's
   workstream's. A copy is not a new verdict or acceptance, and its id names the record it copies.
   Returns the exit code: 0 carried or nothing moved, 2 when fukan did not answer, or the core did not
   say which workstream this directory is of, whose ledger would be passed over. `:dry-run true` prints
   what would be carried and writes nothing."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:rename-from})
        cwd      (or (:cwd opts) (System/getProperty "user.dir"))
        from     (or (:rename-from opts) "main")
        dry?     (contains? #{true "true"} (:dry-run opts))]
    (if-let [[project worktree] (coords cwd)]
      (if-let [{:keys [spec-dirs]} (design/design-of project worktree)]
        (if-let [base-dir (spec-dirs-at "fabric:retrace" project worktree from spec-dirs)]
          (try
            (let [renames (design/claim-renames (str base-dir) (str worktree) spec-dirs)
                  owner   (rcwd/refusing-unread #(do (println (str "fabric:retrace UNDECIDABLE · " %)) :unread)
                                                (fn [] (rcwd/known-owner cwd)))
                  ws-id   (when-not (= :unread owner) (second owner))
                  ws-file (when ws-id (let [f (rf/ledger-path project ws-id)] (when (fs/exists? f) (str f))))
                  files   (cond-> (rf/project-ledger-files project) ws-file (conj ws-file))]
              (println (str "fabric:retrace · " (count renames) " claim(s) moved against " from))
              (doseq [[o n] renames] (println (str "  " o " → " n)))
              (cond
                (empty? renames) 0
                (= :unread owner) 2
                (empty? files)   (do (println "fabric:retrace · no ledger to carry") 0)
                :else
                (let [{:keys [status records error]} (design/retrace project worktree files renames)]
                  (if (not= :carried status)
                    (do (println (str "fabric:retrace UNDECIDABLE · " (or error (name status)))) 2)
                    (let [in-ws   (if ws-id (into #{} (map :id) (rf/read-records project ws-id)) #{})
                          {ws true proj false} (group-by #(contains? in-ws (original-id (:id %))) records)]
                      (println (str "fabric:retrace · " (count records) " record(s) to carry — "
                                    (count proj) " in the project's ledger, " (count ws)
                                    " in the workstream's"))
                      (if dry?
                        (doseq [r records] (prn r))
                        (let [a (when (seq proj)
                                  (rf/write-project-records! project (str "retrace-" (subs (str (random-uuid)) 0 8)) proj))
                              b (when (seq ws) (rf/write-records! project ws-id ws))]
                          (println (str "fabric:retrace · carried " (+ (count a) (count b))
                                        " (the rest were carried already)"))))
                      0)))))
            (finally (fs/delete-tree base-dir)))
          2)
        (do (println (str "fabric:retrace · " (design/unmodelled-line project) " — nothing to carry")) 0))
      (do (println (str "fabric:retrace · " cwd " belongs to no registered project")) 0))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  retrace-cmd
  "bb entry point for retrace."
  [& args]
  (let [code (apply retrace args)]
    (when-not (zero? code) (System/exit code))))

;; ── readings: what the heavy fukan readings cost on this machine ─────────────────────────────

(defn- p
  "The `q` quantile of `xs` by nearest rank, or nil for none."
  [xs q]
  (when (seq xs)
    (let [v (vec (sort xs))]
      (nth v (max 0 (dec (long (Math/ceil (* q (count v))))))))))

(defn- scope-of
  "Whether a reading was over the design's code root or a part of it, as the log recorded it."
  [r]
  (:scope r :whole))

(defn- fukan-of [r] (some-> (:fukan r) (subs 0 (min 12 (count (:fukan r))))))

(def ^:private slower-by
  "How much slower a fukan's median reading must be than the fukan before it to be called out."
  1.25)

(def ^:private enough
  "How many readings a fukan must have answered for its median to be compared."
  3)

(defn ^{:malli/schema [:=> [:cat [:vector :map]] :map]}
  readings-summary
  "The readings log as rows and call-outs. A row per project, verb, scope (`:whole` when fukan was
   given the design's code root, `:part` when it was given anything else) and fukan commit: how
   many readings were asked for, how many a remembered one answered, how many fukan ran to an
   exit, how many timed out — running, or waiting for a turn — or never started, and, over the
   runs that exited, the median and p95 wall clock, the median build and work phase (`laws` for
   check, `reading` for liveness), the median time outside fukan's own phases (admission, JVM
   start) and the query count. Fukans are ordered by their latest reading, so the newest is the one
   that answered the most recent reading. A call-out names every project, verb and scope whose newest fukan
   has at least `enough` runs that exited and a median `slower-by` the latest fukan before it that
   has as many; a newest fukan with fewer gets none, whatever the fukans before it did."
  [rs]
  (let [groups (group-by (juxt :project :verb scope-of) rs)
        row    (fn [[project verb scope] fukan xs]
                 (let [;; a run fukan finished: not answered from memory, not a request that
                       ;; never got a turn or never started, not one its budget ended
                       ran (filter #(nat-int? (:exit %)) (remove #(or (:remembered %) (:unrun %)) xs))
                       ph  #(keep (fn [r] (get-in r [:phases %])) ran)]
                   {:project project :verb verb :scope scope :fukan fukan
                    :last (reduce max (map :at xs))
                    :n (count xs) :remembered (count (filter :remembered xs))
                    :p50 (p (keep :ms ran) 0.5) :p95 (p (keep :ms ran) 0.95)
                    :build (p (ph :build) 0.5)
                    :work (p (concat (ph :laws) (ph :reading)) 0.5)
                    :queries (p (keep :queries ran) 0.5)
                    ;; what the run cost beyond fukan's own phases: the Job's admission, the
                    ;; JVM's start, the classpath
                    :outside (p (keep #(when-let [t (get-in % [:phases :total])] (- (:ms %) t)) ran) 0.5)
                    :timeouts (count (filter :timeout xs))
                    :ran (count ran)}))
        rows   (vec (for [[k xs] (sort-by key groups)
                          ;; ordered by each fukan's LATEST reading: a pin restored to an
                          ;; earlier fukan makes that one the newest again
                          [fukan ys] (sort-by (fn [[_ ys]] (reduce max (map :at ys))) (group-by fukan-of xs))]
                      (row k fukan ys)))
        ;; the NEWEST fukan, never the newest with enough readings: a pin moved since is what
        ;; the reader is asking about, and until it has enough there is nothing to say yet
        sampled? #(and (>= (:ran %) enough) (:p50 %))
        slower (vec (for [[_ rs*] (group-by (juxt :project :verb :scope) rows)
                          :let [now (last rs*)
                                was (last (filter sampled? (butlast rs*)))]
                          :when (and was (sampled? now) (> (:p50 now) (* slower-by (:p50 was))))]
                      {:project (:project now) :verb (:verb now) :scope (:scope now)
                       :was (:fukan was) :was-p50 (:p50 was) :now (:fukan now) :now-p50 (:p50 now)}))]
    {:rows rows :slower slower}))

(defn- secs [ms] (if ms (format "%.1fs" (/ ms 1000.0)) "-"))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  readings-cmd
  "bb entry point: what the heavy fukan readings — check, elements, domain, liveness — cost on this
   machine over the last `:days` (7), per project, verb, scope and fukan commit, and which got
   slower when the pin moved. A reading, not a gate: exits 0."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        days     (some-> (:days opts) str parse-long)
        rs       (design/readings (or days 7))
        {:keys [rows slower]} (readings-summary rs)]
    (println (str "fukan readings · last " (or days 7) " days · " (count rs) " readings, "
                  (count (filter :remembered rs)) " answered from a remembered one"))
    (when (seq rows)
      (println)
      (println (format "%-8s %-9s %-6s %-13s %4s %4s %8s %8s %8s %8s %8s %8s %4s"
                       "project" "verb" "scope" "fukan" "n" "mem" "p50" "p95" "build" "work" "outside" "queries" "t/o"))
      (doseq [{:keys [project verb scope fukan n remembered p50 p95 build work outside queries timeouts]} rows]
        (println (format "%-8s %-9s %-6s %-13s %4d %4d %8s %8s %8s %8s %8s %8s %4d"
                         (str project) (str verb) (name scope) (str fukan) n remembered
                         (secs p50) (secs p95) (secs build) (secs work) (secs outside)
                         (str (or queries "-")) timeouts))))
    (doseq [{:keys [project verb scope was was-p50 now now-p50]} slower]
      (println (str "\nSLOWER · " project " " verb " (" (name scope) "): fukan " now " takes " (secs now-p50)
                    " at the median, against " (secs was-p50) " under " was
                    (format " (+%.0f%%)" (* 100.0 (dec (/ (double now-p50) was-p50)))))))
    0))
