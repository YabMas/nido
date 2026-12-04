(ns tasks.nido-test
  "Run unit tests under test/ and test-jvm/. Optional :only <ns-prefix> filter, or :namespaces
   [ns …] — a named set of test namespaces, which the landing gate passes for a Surface-only arc.
   Either narrows the bb and the JVM suite alike. :shards <n> sets how many bb processes the bb
   suite is split across.

   Every child runs against a nido home of its own. A test that reaches the home it
   was given — a coordinator tick, a session lookup, a registry prune — acts on
   whatever sessions that home names, and the real ~/.nido names live ones: a
   test that stopped a session there stops a person's REPL. So the suite never
   runs in the caller's process. `run` plans the selected bb namespaces into shards
   (`shard-plan`) from the times the last run recorded, and runs each shard, and the
   JVM suite beside them, in a child of its own: each child gets a machine directory
   made for it, one clutch registered there whose home is made fresh, and a band of
   its own, and runs with NIDO_MACHINE that directory and NIDO_HOME that home, which
   every nido-home read in the child — and every process the child starts — resolves
   to. Shards are processes, never threads: test namespaces redefine shared vars, so
   two running at once in one process would see each other's redefinitions."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :as t]
   [nido.core.client :as client]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.process :as process]
   [nido.platform.task-args :as task-args]))

(def ^:private test-home-env
  "Names the home the parent made for this child. Its presence is what tells the
   child it is the child; its value is what the child checks NIDO_HOME against."
  "NIDO_TEST_HOME")

(def ^:private timings-out-env
  "Names the file a bb shard writes the time it spent on each namespace to: in its machine
   directory, which the parent reads before removing it."
  "NIDO_TEST_TIMINGS_OUT")

(defn- test-namespaces-under
  "The test namespaces under `dir` (relative to `root`), by their file names."
  [root dir]
  (->> (fs/glob (fs/path root dir) "**/*_test.clj")
       (map #(str (fs/relativize (fs/path root dir) %)))
       (map #(-> %
                 (str/replace #"\.clj$" "")
                 (str/replace "_" "-")
                 (str/replace "/" ".")
                 symbol))
       sort))

(defn- narrow
  "`nses` kept by the prefix `prefix` and the named set `named`, each only when given."
  [nses prefix named]
  (filter (fn [ns-sym]
            (and (or (str/blank? prefix) (str/starts-with? (str ns-sym) prefix))
                 (or (nil? named) (contains? named ns-sym))))
          nses))

(defn- named-set
  "The named set of test namespaces in `opts`, or nil when none is named."
  [opts]
  (when-let [v (:namespaces opts)]
    (set (map (comp symbol str) (if (sequential? v) v [v])))))

(defn- discover-test-namespaces
  "Find test namespaces under test/ of `root` (the current directory by default), narrowed by
   prefix and by a named set."
  ([prefix named] (discover-test-namespaces "." prefix named))
  ([root prefix named]
   (narrow (test-namespaces-under root "test") prefix named)))

;; ── The plan ────────────────────────────────────────────────────────────────

(defn- median
  "The middle of `xs` once sorted — the lower of the two middles of an even count — or nil."
  [xs]
  (when (seq xs)
    (let [v (vec (sort xs))]
      (v (quot (dec (count v)) 2)))))

(defn ^{:malli/schema [:=> [:cat [:sequential :symbol] [:map-of :symbol :int] [:int {:min 1}]]
                       [:vector [:vector :symbol]]]}
  shard-plan
  "`nses` split into at most `n` shards, every namespace in exactly one and no shard empty.

   Each namespace weighs its recorded time in `timings`, or, with none, the median of the times
   recorded for the others, or 1 when none of them has one; a weight is never below 1, so every
   shard holds weight once it holds a namespace. Heaviest first, ties by name, each goes onto the
   shard whose total is then least, ties to the lowest-numbered — so the same namespaces, timings
   and count always give the same plan. There are no more shards than namespaces. Reads nothing."
  [nses timings n]
  (let [nses    (vec (distinct nses))
        k       (min n (count nses))
        default (or (median (keep #(get timings %) nses)) 1)
        weight  (fn [ns] (max 1 (long (get timings ns default))))
        order   (sort-by (juxt (comp - weight) str) nses)
        lightest (fn [totals] (reduce (fn [best i] (if (< (totals i) (totals best)) i best))
                                      0 (range (count totals))))]
    (if (zero? k)
      []
      (loop [[ns & more :as left] order
             totals (vec (repeat k 0))
             shards (vec (repeat k []))]
        (if (empty? left)
          shards
          (let [i (lightest totals)]
            (recur more (update totals i + (weight ns)) (update shards i conj ns))))))))

;; ── The child ───────────────────────────────────────────────────────────────

(def ^:private marker
  "The file `run` writes into every home it makes. The real ~/.nido never holds
   one, so a home without it is somebody's, whatever NIDO_HOME says."
  ".nido-test-home")

(def ^:private fixture-projects
  "The projects every test may assume are registered. Each one's checkout and
   worktrees directory sit inside the test home and start empty, so a test that
   lists a project's sessions finds none rather than a person's."
  ["brian" "nido"])

(defn- seed-home!
  "Make `home` a test home: the marker, and a registry of the fixture projects."
  [home]
  (spit (str (fs/path home marker)) "made by bb nido:test\n")
  (spit (str (fs/path home "projects.edn"))
        (pr-str (into {} (for [p fixture-projects]
                           [p {:directory (str (fs/create-dirs (fs/path home "checkouts" p)))}])))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :string] [:maybe :string]]}
  home-refusal
  "Why the suite must not run against `home`, or nil when it may. `expected` is
   the home the parent made (NIDO_TEST_HOME), nil when there was none.

   The only home the tests may use is the one `run` made for this child: the one
   NIDO_TEST_HOME names, carrying the marker `run` writes. The real ~/.nido is
   refused by name as well, so no marker copied into it can admit it."
  [expected home]
  (cond
    (str/blank? expected)
    "no test home was made for this run — start the suite with `bb nido:test`"

    (not= (str (fs/canonicalize expected)) (str (fs/canonicalize home)))
    (str "the nido home the tests would see (" home ") is not the one made for this run ("
         expected ")")

    (= (str (fs/canonicalize home))
       (str (fs/canonicalize (fs/path (System/getProperty "user.home") ".nido"))))
    (str "the nido home the tests would see is the real one (" home ")")

    (not (fs/exists? (fs/path home marker)))
    (str "the nido home the tests would see (" home ") was not made by bb nido:test")))

(defn- run-tests!
  "The child: refuse unless the home is the fresh one made for it, then run its namespaces in
   this process, one after another, keeping the time each took — its load and its tests — in the
   file NIDO_TEST_TIMINGS_OUT names. Exits 2 on a refusal, so it never reads as a test failure,
   and never as a pass."
  [opts]
  (when-let [why (home-refusal (System/getenv test-home-env) (core/nido-home))]
    (binding [*out* *err*]
      (println (str "bb nido:test refused: " why)))
    (System/exit 2))
  ;; No core daemon serves a test home: the suite's workstreams are held by an in-process core
  ;; over the same domain, one per nido home a test points at.
  (client/use-local!)
  (let [only (some-> (:only opts) str)
        nses (discover-test-namespaces only (named-set opts))]
    (when (empty? nses)
      (println "No test namespaces found." (when only (str "filter: " only)))
      (System/exit 0))
    (let [times   (atom {})
          results (do
                    (doall
                     (for [ns-sym nses]
                       (let [t0 (System/nanoTime)
                             _  (require ns-sym)
                             r  (t/test-ns ns-sym)]
                         (swap! times assoc ns-sym (max 1 (quot (- (System/nanoTime) t0) 1000000)))
                         r))))
          summary (assoc (apply merge-with + results) :type :summary)]
      (t/do-report summary)
      (when-let [f (System/getenv timings-out-env)]
        (spit f (pr-str @times)))
      (System/exit (if (zero? (+ (or (:fail summary) 0) (or (:error summary) 0))) 0 1)))))

;; ── The parent ──────────────────────────────────────────────────────────────

(def ^:private turn-env
  "What the core sets in the environment of a turn it runs, naming the turn's workstream, turn and
   unit and the time it is ended at, and what its memory admission sets: the lease the turn runs under, and the file that says
   it waits. Code reads the workstream it serves from it, so a suite run inside a turn would find a
   real one where a test expects none — and a test's own wrapped launch would mark the real run
   waiting for memory."
  ["NIDO_CORE_WS" "NIDO_CORE_TURN" "NIDO_CORE_UNIT" "NIDO_CORE_DEADLINE" "NIDO_ADMISSION_LEASE" "NIDO_ADMISSION_WAIT_FILE"])

(defn- suite-env
  "The whole environment a suite runs in: this process's, without the turn's, with `env` over it."
  [env]
  (merge (apply dissoc (into {} (System/getenv)) turn-env) env))

(def ^:private default-shards
  "How many bb processes a run splits its bb suite across when :shards does not say, at most:
   never more than the host's processors less two, never fewer than one. Each shard is a bb
   process whose tests also start jj, git, bb and sh children of their own, so a shard per core
   oversubscribes the host, and the JVM suite runs beside them on what is left."
  10)

(defn- shard-count
  "The shard count `opts` gives a run, or nil when it gives a :shards that is not a positive
   integer."
  [opts]
  (if (contains? opts :shards)
    (let [n (:shards opts)]
      (when (and (int? n) (pos? n)) n))
    (max 1 (min default-shards (- (.availableProcessors (Runtime/getRuntime)) 2)))))

(def ^:private child-band-size
  "How many ports each child's clutch is given — a band reserve-band! holds for it in the clutch
   the run is started from. A child's tests pick ports from it a few at a time; a run asks one
   band per shard and one for the JVM suite, and several runs at once (landings, other sessions'
   checks) share the band of the clutch they start from."
  40)

(defn- timings-path
  "The caller's record of how long each bb test namespace took the last time it ran."
  []
  (str (fs/path (core/nido-home) "test-timings.edn")))

(defn- recorded-times
  "The times record `m` holds, symbol → ms, or none when it is not a record of them."
  [m]
  (if (map? m)
    (into {} (filter (fn [[k v]] (and (symbol? k) (int? v)))) m)
    {}))

(defn- read-timings
  "The recorded times, symbol → ms, or none when there is no record or it cannot be read."
  []
  (recorded-times (try (io/read-edn (timings-path)) (catch Exception _ nil))))

(defn- record-timings!
  "Keep `times` in the caller's record, over the times it held for the same namespaces, keeping
   every other namespace's — read and written under the record's lock, so a run from the same home
   ending meanwhile loses none of its own."
  [times]
  (when (seq times)
    (try (io/update-edn! (timings-path) #(merge (recorded-times %) times))
         (catch Exception e
           (binding [*out* *err*]
             (println (str "bb nido:test: could not record the namespaces' times: " (ex-message e))))))))

(def ^:private machine-root-env
  "Names the directory a run makes its children's machine directories in, /tmp when unset. A test
   that runs the runner names a directory of its own, so what the run leaves there is the run's."
  "NIDO_TEST_MACHINE_ROOT")

(defn- short-machine-dir!
  "A new machine directory for one child, <root>/nt-<6 hex>, the root /tmp unless
   NIDO_TEST_MACHINE_ROOT names another: the home lies inside it, at homes/t, and a Unix socket a
   test binds in a temp directory nested below that home must stay under the path cap, so the name
   is kept as short as a collision-free one can be — create-temp-dir's would spend nineteen digits
   on it. Taken by creating it, so two children never share one."
  []
  (let [root (or (not-empty (System/getenv machine-root-env)) "/tmp")]
    (loop [n 0]
      (let [d (str (fs/path root (format "nt-%06x" (rand-int 0x1000000))))]
        (if (try (fs/create-dir d) true
                 (catch java.nio.file.FileAlreadyExistsException _ (when (> n 100) (throw (ex-info "no free test machine directory" {}))) false))
          d
          (recur (inc n)))))))

;; ── What a run holds ────────────────────────────────────────────────────────

(defn- holdings
  "What one run holds, to be let go of once: the machine directories it made (each with the home,
   the temp dir and the band in it) and the child processes it started, each added the moment it
   exists. `release!` lets go of them all, from the run's own end or from the shutdown hook an
   interrupt runs, whichever comes first."
  []
  {:lock (Object.) :held (atom {:machines [] :procs []}) :closed (atom false) :released (promise)})

(defn- hold!
  "Make `make` — a machine directory, or a started child process — under `k` of `h`, and add it,
   under the lock `release!` takes, so nothing is made after the release began and missed by it.
   Throws once the release has begun."
  [h k make]
  (locking (:lock h)
    (when @(:closed h)
      (throw (ex-info "bb nido:test is ending: nothing more is started" {:holding k})))
    (let [v (make)]
      (swap! (:held h) update k conj v)
      v)))

(defn- reserve-children!
  "A machine directory and a band reserve-band! holds for it, for each of `n` children, each
   machine held in `h` as it is made — or, when the clutch's band cannot hold them all, why, naming
   the shortage. What was reserved stays held in `h` either way, for `release!`."
  [h n]
  (loop [got []]
    (if (= n (count got))
      {:children got}
      (let [machine (hold! h :machines short-machine-dir!)
            band    (try (process/reserve-band! machine child-band-size)
                         (catch clojure.lang.ExceptionInfo e e))]
        (if (instance? Exception band)
          {:refused (str "the run needs " n " bands of " child-band-size " consecutive free ports, "
                         (* n child-band-size) " in all — one for each of its " (dec n)
                         " bb shard(s) and its JVM suite — and the band of the clutch it starts from"
                         " held only " (count got) " (" (ex-message band) "). Run fewer shards"
                         " with :shards <n>, or once other runs have ended.")}
          (recur (conj got {:machine machine :band band})))))))

(defn- test-gate-env
  "The admission gate a child in `machine` gets instead of the host's: a directory of its own
   inside the child's machine directory, gone with it, and a declared reading with room for any
   start.

   Without it every wrapped launch a test makes — an agent, fukan's explorer — joins the
   machine-wide gate: on a busy host it waits behind real starts, and its waiting line lands in the
   very stderr the test compares. A real start would wait behind a test's, too. The variables are
   inherited by every process the child starts, so its gate holds the child and every wrapper it
   launches; no child's launch ever reaches the host's.

   What the suite starts is therefore admitted at once and owes the host's gate nothing, however
   short of memory the host is: the launches it wraps are stand-ins, not agents or clusters."
  [machine]
  {"NIDO_ADMISSION_ROOT"    (str (fs/path machine "admission"))
   "NIDO_ADMISSION_READING" (pr-str {:available-bytes (* 1024 1024 1024 1024) :pressure 0.0})})

(defn- make-child!
  "In the machine directory `machine`, the home of the one clutch registered there —
   <machine>/homes/t, seeded before it is registered — with `band`, reserved for `machine`: the
   child's environment and where it lives. Two more roots move into the home with NIDO_HOME.
   CODEX_HOME, because the session registry merges legacy files under it (nido.session.state), so
   a real one there would hand tests real session ports. The temp dir, so the private homes tests
   make for themselves are inside this one and go with it. The memory admission gate, so no
   wrapped launch a test makes waits at the host's (`test-gate-env`).

   Both are made under /tmp, not the system temp dir: a Unix socket path is capped near 104
   bytes, macOS's temp dir alone leaves no room for one, and tests bind sockets in temp dirs
   nested two levels below the home."
  [{:keys [machine band]}]
  (let [home (clutch/home-of machine "t")
        tmp  (str (fs/path home "tmp"))]
    (fs/create-dirs home)
    (seed-home! home)
    (fs/create-dirs tmp)
    (clutch/register! {:name "t" :band band} machine)
    {:machine machine :home home :tmp tmp
     :env (merge (clutch/child-env {:home home :machine machine})
                 (test-gate-env machine)
                 {test-home-env  home
                  "CODEX_HOME"   (str (fs/path home "codex"))
                  "TMPDIR"       tmp})}))

(defn- remove-child!
  "Remove the machine directory `machine`, with what register! kept beside it and the home in it,
   and let go of the band held for it."
  [machine]
  (try (clutch/remove-machine! machine) (catch Exception _ nil))
  (try (fs/delete-tree (clutch/home-of machine "t")) (catch Exception _ nil))
  (try (fs/delete-tree machine) (catch Exception _ nil))
  (process/release-ports! machine))

(defn- start-bb-shard!
  "Start one bb shard over `nses` in `child`, its stdout and stderr into one file of its machine
   directory, read whole once it exits."
  [root child nses]
  (let [out (str (fs/path (:machine child) "out.log"))
        tf  (str (fs/path (:machine child) "timings.edn"))]
    (assoc child
           :out out :timings-file tf :nses nses
           :proc (p/process {:dir root :env (suite-env (assoc (:env child) timings-out-env tf))
                             :out :write :out-file (fs/file out) :err :out}
                            "bb" (str "-Djava.io.tmpdir=" (:tmp child))
                            "--config" (str (fs/path root "bb.edn")) "nido:test"
                            ":namespaces" (pr-str (vec nses))))))

(defn- jvm-namespaces
  "What the JVM suite runs: nil for all of it (narrowed by `only` alone), the named namespaces it
   holds, or ::none when there is no test-jvm/ or a named set holds none of its namespaces."
  [root only named]
  (cond
    (not (fs/exists? (fs/path root "test-jvm"))) ::none
    named (let [nses (narrow (test-namespaces-under root "test-jvm") only named)]
            (if (empty? nses) ::none (vec nses)))
    :else nil))

(defn- start-jvm-suite!
  "Start the JVM suite (test-jvm/, through deps.edn's :core-test alias) in `child`. These are the
   coordination core's tests, which need a classpath bb cannot give them. `only` narrows them by
   namespace prefix and `nses` names them, as they narrow the bb suite."
  [root child only nses]
  (let [out (str (fs/path (:machine child) "out.log"))]
    (assoc child
           :out out
           :proc (apply p/process {:dir root :env (suite-env (:env child))
                                   :out :write :out-file (fs/file out) :err :out}
                        "clojure" (str "-J-Djava.io.tmpdir=" (:tmp child)) "-M:core-test"
                        (cond
                          nses (mapcat (fn [n] ["-n" (str n)]) nses)
                          only ["-r" (str "^" (java.util.regex.Pattern/quote only) ".*")])))))

(defn- counts
  "The tests, assertions, failures and errors a child's output reports, summed over every
   clojure.test summary in it."
  [text]
  (let [ran (re-seq #"Ran (\d+) tests containing (\d+) assertions\." text)
        bad (re-seq #"(\d+) failures, (\d+) errors\." text)
        sum (fn [xs i] (reduce + 0 (map #(parse-long (nth % i)) xs)))]
    {:tests (sum ran 1) :assertions (sum ran 2) :failures (sum bad 1) :errors (sum bad 2)}))

(defn- secs [ms] (format "%.1fs" (/ ms 1000.0)))

(def ^:private child-stop-wait-ms
  "How long `release!` waits for a child it ended to exit before it ends it by force."
  10000)

(defn- stop-child!
  "End `proc` and every process below it that is still there, and wait for it to exit: asked
   first, by force once child-stop-wait-ms has passed. A process its child detached from the tree
   before this runs is not reached."
  [proc]
  (let [^Process jp (:proc proc)]
    (when (.isAlive jp)
      (p/destroy-tree proc))
    (when-not (.waitFor jp child-stop-wait-ms java.util.concurrent.TimeUnit/MILLISECONDS)
      (doseq [d (iterator-seq (.iterator (.descendants (.toHandle jp))))]
        (.destroyForcibly d))
      (.destroyForcibly jp)
      (.waitFor jp))))

(defn- release!
  "Let go of everything `h` holds, once: end every child process and wait for each to exit, then
   remove every machine directory — the home, the temp dir and what register! kept beside it — and
   release its band. The first call does it; any later one, the run's own end or the shutdown hook,
   whichever comes second, waits for the first to finish and does nothing again — so a hook run
   while the run's end is mid-release does not let the process halt before it is done. Answers
   whether this call was the one that released."
  [h]
  (let [first? (locking (:lock h) (compare-and-set! (:closed h) false true))]
    (if-not first?
      (do @(:released h) false)
      (try
        ;; an interrupt of this thread would cut each wait short: set aside while they run, and
        ;; put back after
        (let [interrupted? (Thread/interrupted)
              {:keys [procs machines]} @(:held h)]
          (doseq [proc procs]
            (try (stop-child! proc) (catch Exception _ nil)))
          (doseq [machine machines]
            (try (remove-child! machine) (catch Exception _ nil)))
          (when interrupted? (.interrupt (Thread/currentThread)))
          true)
        (finally (deliver (:released h) true))))))

(defn- run-in-children!
  "The parent's run, over `h`: plan, reserve, start every child at once and wait for them all; then
   print each one's output whole, one summary over them all, and record the shards' times. Answers
   the exit code — the worst child's, or 2 on a refusal. Every machine directory and child process
   is held in `h` the moment it exists, so `release!` reaches all of them however this ends."
  [h opts n]
  (let [root   (core/nido-source-dir)
        only   (some-> (:only opts) str)
        named  (named-set opts)
        nses   (discover-test-namespaces root only named)
        plan   (shard-plan nses (read-timings) n)
        jvm    (jvm-namespaces root only named)
        wanted (+ (count plan) (if (= ::none jvm) 0 1))]
    (when (empty? nses)
      (println "No bb test namespaces found." (when only (str "filter: " only))))
    (if (zero? wanted)
      0
      (let [{:keys [children refused]} (reserve-children! h wanted)]
        (if refused
          (do (binding [*out* *err*] (println (str "bb nido:test refused: " refused)))
              2)
          (let [t0      (System/currentTimeMillis)
                begun   (fn [start] (let [c (atom nil)]
                                      (hold! h :procs #(:proc (reset! c (start))))
                                      @c))
                made    (mapv make-child! children)
                shards  (mapv (fn [i c ns]
                                (assoc (begun #(start-bb-shard! root c ns))
                                       :label (str "bb shard " (inc i) "/" (count plan))))
                              (range) made plan)
                started (cond-> shards
                          (not= ::none jvm)
                          (conj (assoc (begun #(start-jvm-suite! root (peek made) only jvm))
                                       :label "JVM suite")))
                ;; each child's time is taken as it exits, not as this thread reaches it
                waits   (mapv (fn [{:keys [proc]}]
                                (future (let [r (deref proc)]
                                          {:exit (:exit r) :ms (- (System/currentTimeMillis) t0)})))
                              started)
                done    (mapv (fn [c w] (merge c @w)) started waits)
                wall    (- (System/currentTimeMillis) t0)
                outputs (mapv #(assoc % :text (try (slurp (:out %)) (catch Exception _ ""))) done)
                total   (apply merge-with + (map (comp counts :text) outputs))]
            (doseq [{:keys [label text exit nses]} outputs]
              (println (str "\n══ " label (when nses (str " · " (count nses) " namespaces"))
                            " · exit " exit " ══"))
              (print text)
              (flush))
            (record-timings!
             (into {} (mapcat (fn [{:keys [timings-file]}]
                                (when (and timings-file (fs/exists? timings-file))
                                  (try (io/read-edn timings-file) (catch Exception _ nil)))))
                   outputs))
            (println)
            (println (str "══ bb nido:test · " (:tests total) " tests, " (:assertions total)
                          " assertions, " (:failures total) " failures, " (:errors total)
                          " errors · wall " (secs wall) " ══"))
            (doseq [{:keys [label ms exit]} outputs]
              (println (str "  " label " · " (secs ms) " · exit " exit)))
            (reduce max 0 (map :exit outputs))))))))

(defn- run-children!
  "The parent: run the suite in children (`run-in-children!`), let go of everything the run held
   (`release!`), and exit with its code. An interrupt — Ctrl-C, SIGINT, SIGTERM — ends the process
   without unwinding this thread, so the release is also the shutdown hook's: whichever of the two
   comes first ends the children, removes their machine directories, homes and temp dirs, and
   releases their bands, and the other does nothing again. A launch that failed part-way is
   released the same way, over what it had made."
  [args]
  (let [opts (second (task-args/split-args args))
        n    (shard-count opts)]
    (when-not n
      (binding [*out* *err*]
        (println (str "bb nido:test refused: :shards is a positive integer, not " (pr-str (:shards opts)))))
      (System/exit 2))
    (let [h (holdings)]
      (.addShutdownHook (Runtime/getRuntime)
                        (Thread. ^Runnable
                                 (fn []
                                   (when (release! h)
                                     (binding [*out* *err*]
                                       (println "\nbb nido:test interrupted: its children were ended and their homes removed"))))))
      (System/exit (try (run-in-children! h opts n)
                        (finally (release! h)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run [& args]
  (if (System/getenv test-home-env)
    (run-tests! (second (task-args/split-args args)))
    (run-children! args)))
