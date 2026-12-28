(ns tasks.nido-test
  "`bb nido:test`, which the shell's `nido test` runs: the verb every full test suite on the machine
   starts through, holding the machine's test slot (nido.platform.test-slot). It does one of six
   things, in order:

   1. in a suite child (NIDO_TEST_HOME set), run its shard;
   2. given `--`, run the argv after it holding the slot, with the hold handed to it, and exit with
      its exit code;
   3. given :only <ns-prefix>, :namespaces [ns …] or :tests [ns/deftest … ns …] — the tests
      named and no other — run that narrowed selection of nido's own suite of the loaded tree,
      taking no slot, wherever it is run from;
   4. given :suite :own, run nido's own full suite of the loaded tree holding the slot;
   5. run from a session worktree or session home of any project, nido's own included, run that
      session's project's declared :test-command holding the slot — an argv as a process in the
      session's worktree, a project-command through the session — refusing by name, exit 2, when
      the project declares none or one platform-project refuses;
   6. otherwise, outside every session, run nido's own full suite of the loaded tree holding the
      slot.

   A live hold named in the environment decides only whether a run waits, never which of these it
   does. A run that would hold the slot (2, 4 and 5) is refused, exit 2, before it waits for it when
   it starts in a session whose workstream's design may not be built yet (`unbuildable`): the suite
   would test code whose premise is still open. :report <file> has a run of nido's own suite write
   its SuiteReport there: each child's exit and every test a child reported failing or erroring.
   :skip-fukan true, on a run of nido's own suite, leaves out the namespaces that start a real fukan
   (`starts-fukan?`); a landing whose change those cannot speak to runs so, and the nightly run has
   them. :shards <n> sets how many bb processes nido's bb suite is split across; unset, half of the
   processors less two, at most 10 for a narrowed run, so a suite leaves about half the machine to
   what else runs on it.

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
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :as t]
   [nido.boot.jobs :as jobs]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as cws]
   [nido.core.client :as client]
   [nido.platform.admission :as admission]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.enclosure.container :as container]
   [nido.platform.launch :as launch]
   [nido.platform.io :as io]
   [nido.platform.config :as config]
   [nido.platform.process :as process]
   [nido.platform.project :as project]
   [nido.platform.task-args :as task-args]
   [nido.platform.test-slot :as test-slot]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.run :as session-run]
   [nido.session.state :as state]))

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

(defn- named-tests
  "The tests `opts` names by :tests, each namespace → the set of its deftests named, or nil for the
   whole namespace; nil when it names none. A test is named `ns/deftest`, a whole namespace by its
   bare name — how a SuiteReport's failing tests are asked for again."
  [opts]
  (when-let [v (:tests opts)]
    (reduce (fn [m t]
              (let [[n test] (str/split (str t) #"/" 2)
                    n (symbol n)]
                (cond
                  (nil? test)                              (assoc m n nil)
                  (and (contains? m n) (nil? (get m n)))   m
                  :else                                    (update m n (fnil conj (sorted-set)) test))))
            (sorted-map) (if (sequential? v) v [v]))))

(defn- named-set
  "The named set of test namespaces in `opts`, those of the tests it names included, or nil when
   none is named."
  [opts]
  (let [v (:namespaces opts)
        tests (named-tests opts)]
    (when (or v tests)
      (into (set (keys tests)) (map (comp symbol str)) (if (or (nil? v) (sequential? v)) v [v])))))

(defn- discover-test-namespaces
  "Find test namespaces under test/ of `root` (the current directory by default), narrowed by
   prefix and by a named set."
  ([prefix named] (discover-test-namespaces "." prefix named))
  ([root prefix named]
   (narrow (test-namespaces-under root "test") prefix named)))

;; ── The plan ────────────────────────────────────────────────────────────────

(defn- starts-fukan?
  "Whether the bb test namespace `ns` of `root` starts a real fukan, a JVM of its own each time: it
   says so itself, `^:starts-fukan` on the name in its ns form."
  [root ns]
  (let [f (fs/path root "test" (-> (str ns) (str/replace "-" "_") (str/replace "." "/") (str ".clj")))]
    (boolean (re-find #"(?m)^\(ns\s+\^:starts-fukan\s" (slurp (str f))))))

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

(defn- suite-plan
  "`shard-plan` over `nses`, with the namespaces `fukan?` answers true for planned as one, so they
   run in one shard, one after another, and the suite never has two fukans running."
  [nses timings n fukan?]
  (let [[one & others :as together] (filter fukan? nses)
        known (keep timings together)]
    (mapv (fn [shard] (vec (mapcat #(if (= one %) together [%]) shard)))
          (shard-plan (remove (set others) nses)
                      (cond-> timings (and one (seq known)) (assoc one (reduce + known)))
                      n))))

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

(def ^:private failures-out-env
  "Names the file a bb shard writes, one EDN form a line, as it goes: `[:start ns]` before it loads
   a namespace, `[:fail ns test]` for each test reported failing or erroring there, `[:end ns]` once
   the namespace's tests have run — so a namespace a shard died in reads as started and not ended."
  "NIDO_TEST_FAILURES_OUT")

(def ^:private ran-out-env
  "Names the file the JVM suite makes once its runner has run all it was given
   (`nido.test-home-guard/marking-the-end`)."
  "NIDO_TEST_RAN_OUT")

(defn- failures-marker
  "A function appending one form a line to the file NIDO_TEST_FAILURES_OUT names, or doing nothing
   when it names none."
  []
  (if-let [f (not-empty (System/getenv failures-out-env))]
    (fn [form] (spit f (str (pr-str form) "\n") :append true))
    (fn [_] nil)))

(defn- recording-failures
  "Call `f` — the tests of `ns-sym` — with every failure and error clojure.test reports also
   written through `mark!` as `[:fail ns test]`: the deftest it ran in (the outermost of the test
   vars), nil for one reported outside every test (a fixture)."
  [mark! ns-sym f]
  (let [report t/report]
    (binding [t/report (fn [m]
                         (when (#{:fail :error} (:type m))
                           (mark! [:fail (str ns-sym) (some-> (last t/*testing-vars*) meta :name str)]))
                         (report m))]
      (f))))

(defn- test-named!
  "Run the deftests `names` of the loaded `ns-sym` and no other, under the namespace's fixtures,
   answering their counts. A name it holds no deftest by is its error, so a test that is gone is
   never read as one that passed."
  [ns-sym names]
  (binding [t/*report-counters* (ref t/*initial-report-counters*)]
    (t/do-report {:type :begin-test-ns :ns (the-ns ns-sym)})
    (let [found (into {} (for [n names] [n (ns-resolve ns-sym (symbol n))]))]
      (doseq [[n v] found :when (not (:test (meta v)))]
        (t/do-report {:type :error :message (str ns-sym " holds no test " n) :expected n :actual nil}))
      (t/test-vars (filter (comp :test meta) (vals found))))
    (t/do-report {:type :end-test-ns :ns (the-ns ns-sym)})
    @t/*report-counters*))

(defn- run-ns!
  "Load `ns-sym` and run its tests — all of them, or the deftests `names` alone — answering their
   counts. A namespace that does not load is reported as its one error, so the shard's later
   namespaces still run."
  [ns-sym names]
  (try (require ns-sym)
       (if names (test-named! ns-sym names) (t/test-ns ns-sym))
       (catch Throwable e
         (t/do-report {:type :error :ns ns-sym :message (str "loading " ns-sym " failed")
                       :expected nil :actual e})
         {:test 0 :pass 0 :fail 0 :error 1})))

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
        tests (named-tests opts)
        nses (discover-test-namespaces only (named-set opts))]
    (when (empty? nses)
      (println "No test namespaces found." (when only (str "filter: " only)))
      (System/exit 0))
    (let [times   (atom {})
          mark!   (failures-marker)
          out     (System/getenv timings-out-env)
          ;; Written as each namespace ends, so a later namespace that does not load or run keeps
          ;; none of the times already taken from the parent [timings-recorded].
          results (do
                    (doall
                     (for [ns-sym nses]
                       (let [t0 (System/nanoTime)
                             _  (mark! [:start (str ns-sym)])
                             r  (recording-failures mark! ns-sym #(run-ns! ns-sym (get tests ns-sym)))]
                         (mark! [:end (str ns-sym)])
                         (swap! times assoc ns-sym (max 1 (quot (- (System/nanoTime) t0) 1000000)))
                         (when out (spit out (pr-str @times)))
                         r))))
          summary (assoc (apply merge-with + results) :type :summary)]
      (t/do-report summary)
      (System/exit (if (zero? (+ (or (:fail summary) 0) (or (:error summary) 0))) 0 1)))))

;; ── The parent ──────────────────────────────────────────────────────────────

(declare suite-job!)

(def ^:private host-env
  "What a child of the suite takes from the process that starts it, by name: where programs, their
   configuration and their libraries are, the locale, the terminal, and the heap a capped Job's JVM
   sizes itself to. Nothing else crosses — not the turn or landing the suite runs in, not the
   variables that tell a process it is in nido's runtime, no credential, no signing — so a test
   reads the same environment on a host and in a runtime container, and a variable either gains is
   kept from it until it is named here."
  ["PATH" "HOME" "USER" "LOGNAME" "SHELL" "LANG" "LC_ALL" "LC_CTYPE" "TZ" "TERM"
   "JAVA_HOME" "JAVA_OPTS" "JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS"
   "CLJ_CONFIG" "GITLIBS" "DEPS_CLJ_TOOLS_DIR"
   ;; the directory the suite's own tests hold a child in (test/tasks/nido_test_hold.clj)
   "NIDO_TEST_HOLD"])

(def ^:private suite-identity
  "Who the suite's commits are made by, git's and jj's, in the repositories its tests make: named
   here, so no test needs an identity of the machine's own configuration."
  (let [who "nido suite" email "suite@nido.invalid"]
    {"GIT_AUTHOR_NAME" who "GIT_AUTHOR_EMAIL" email
     "GIT_COMMITTER_NAME" who "GIT_COMMITTER_EMAIL" email
     "JJ_USER" who "JJ_EMAIL" email}))

(defn- allowed-only
  "`argv` run with the variables named `ks` alone, each as the environment it is started in holds
   it: an image sets variables of its own under any environment a container is given, so what a
   child may not read is dropped by its command. Only names are in the argv, never a value."
  [ks argv]
  (let [ks (sort (distinct ks))]
    (assert (every? #(re-matches #"[A-Za-z_][A-Za-z0-9_]*" %) ks))
    (into ["sh" "-c" (str "exec env -i " (str/join " " (map #(str "${" % "+\"" % "=$" % "\"}") ks)) " \"$@\"") "sh"]
          argv)))

(def ^:private harness-driver
  "The test harness's Enclosure driver (`nido.test.enclosure-driver`): nido runs in its runtime,
   and outside it no driver of nido's encloses, so the suite — run on a host — registers its own,
   in this process and, through the variable it names, in every process the suite starts."
  'nido.test.enclosure-driver)

(defn- register-harness-driver!
  "Register the harness's Enclosure driver in this process, and name it in the environment every
   process this one starts inherits."
  []
  ((requiring-resolve (symbol (str harness-driver) "register!"))))

(defn- suite-env
  "The whole environment a child of the suite in `machine` runs in: `host-env` as this process has
   it, the suite's identity, the in-process core (`client/local-env`), so no process the child or a
   test starts — a `bb nido:test` it runs included — speaks to a daemon, the harness's driver, and
   `env` over them — answered whole through test-slot's isolated-env, so it names no hold and a slot
   of its own inside the child's machine directory, and nothing a test runs reaches the machine's
   slot or this run's hold."
  [machine env]
  (test-slot/isolated-env (merge (select-keys (into {} (System/getenv)) host-env)
                                 suite-identity
                                 {client/local-env "1"}
                                 @(requiring-resolve (symbol (str harness-driver) "env"))
                                 env)
                          (str (fs/path machine "test-slot"))))

(defn- docker-calls-file
  "Where the `docker` of the child in `machine` (`no-docker!`) records what it was asked."
  [machine]
  (str (fs/path machine "docker.calls")))

(defn- no-docker!
  "Make the `docker` the child in `machine` finds, and answer the directory it is in: it records its
   arguments (`docker-calls-file`), says on stderr that a unit test asked Docker, and fails. The child
   fails for it as it ends (`docker-first`), so a test that passes over the failure is seen all the same.
   A test that puts a `docker` of its own before it on PATH never meets it."
  [machine]
  (let [bin (str (fs/create-dirs (fs/path machine "no-docker")))
        f   (str (fs/path bin "docker"))]
    (spit f (str "#!/bin/sh\n"
                 "printf '%s\\n' \"docker $*\" >> '" (docker-calls-file machine) "'\n"
                 "echo \"a unit test asked Docker: docker $*\" >&2\n"
                 "exit 1\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    bin))

(defn- docker-calls
  "What the child in `machine` asked Docker, a line each, oldest first; none where it asked nothing."
  [machine]
  (let [f (some-> machine docker-calls-file)]
    (if (and f (fs/exists? f)) (str/split-lines (slurp f)) [])))

(defn- docker-first
  "`argv` run in the child in `machine` with the `docker` of `no-docker!` first on the PATH it is started
   with, whatever that is: a container's image has a PATH of its own, which no environment handed to it
   replaces. It exits as `argv` does, but 1 in place of 0 where that `docker` was asked anything."
  [machine argv]
  (into ["sh" "-c" (str "PATH=\"$1:$PATH\"; export PATH; calls=$2; shift 2; \"$@\"; r=$?; "
                        "[ \"$r\" = 0 ] && [ -s \"$calls\" ] && r=1; exit \"$r\"")
         "sh" (no-docker! machine) (docker-calls-file machine)]
        argv))

(defn- suite-child!
  "Start `argv` in `dir` as a child of the suite in `machine` (`suite-job!`): with `suite-env` over
   `env`, and nothing but it, and the Enclosure id its Job's members carry, and a `docker` that only
   records it was asked first on its PATH, for which it fails (`docker-first`)."
  [argv dir machine env out cpu]
  (let [env (suite-env machine env)]
    (suite-job! (allowed-only (conj (keys env) "NIDO_ENCLOSURE") (docker-first machine argv))
                dir env out cpu)))

(def ^:private narrowed-shards-max
  "The most bb processes a narrowed run splits its bb suite across when :shards does not say. It
   holds no test slot, so several may share the host."
  10)

(defn- shard-count
  "The shard count `opts` gives a run, or nil when it gives a :shards that is not a positive
   integer. Unset, half of the processors less two: each shard requests one core and the JVM suite
   beside them two, so a suite holds about half the host and the rest stays free for the turns,
   judges and checks that share it; a narrowed run, not `full?`, at most `narrowed-shards-max`.
   Never fewer than one; `shard-plan` makes no more shards than namespaces."
  [opts full?]
  (if (contains? opts :shards)
    (let [n (:shards opts)]
      (when (and (int? n) (pos? n)) n))
    (let [n (max 1 (quot (- (.availableProcessors (Runtime/getRuntime)) 2) 2))]
      (if full? n (min narrowed-shards-max n)))))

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

(defn- machine-root []
  (or (not-empty (System/getenv machine-root-env)) "/tmp"))

(def ^:private run-mark
  "The file in each machine directory naming the run that made it: {:pid :started-ms} of the
   parent process. It is what lets a later run tell a directory a dead run left behind from one a
   live run still holds."
  "run.edn")

(defn- this-run []
  (let [ph (java.lang.ProcessHandle/current)]
    {:pid (.pid ph)
     :started-ms (some-> (.info ph) .startInstant (.orElse nil) .toEpochMilli)}))

(defn- run-live?
  "Whether the run a machine directory's mark names is still running: a process with its pid that
   started when it did, so a pid reused by another process reads as gone. A missing or unreadable
   mark reads as live — a directory is reclaimed only on a positive sign its run is gone, never on
   the absence of one (a run writes its mark just after creating the directory)."
  [mark]
  (if-not (and (int? (:pid mark)) (int? (:started-ms mark)))
    true
    (let [ph (java.lang.ProcessHandle/of (long (:pid mark)))]
      (boolean (and (.isPresent ph)
                    (let [h ^java.lang.ProcessHandle (.get ph)]
                      (and (.isAlive h)
                           (= (:started-ms mark)
                              (some-> (.info h) .startInstant (.orElse nil) .toEpochMilli)))))))))

(defn- short-machine-dir!
  "A new machine directory for one child, <root>/nt-<6 hex>, the root /tmp unless
   NIDO_TEST_MACHINE_ROOT names another: the home lies inside it, at homes/t, and a Unix socket a
   test binds in a temp directory nested below that home must stay under the path cap, so the name
   is kept as short as a collision-free one can be — create-temp-dir's would spend nineteen digits
   on it. Taken by creating it, so two children never share one. It is marked with this run
   (`run-mark`), so a run killed before it could release it is reclaimed by the next
   (`sweep-orphans!`)."
  []
  (let [root (machine-root)]
    (loop [n 0]
      (let [d (str (fs/path root (format "nt-%06x" (rand-int 0x1000000))))]
        (if (try (fs/create-dir d) true
                 (catch java.nio.file.FileAlreadyExistsException _ (when (> n 100) (throw (ex-info "no free test machine directory" {}))) false))
          (do (spit (str (fs/path d run-mark)) (pr-str (this-run)))
              d)
          (recur (inc n)))))))

;; ── What a run holds ────────────────────────────────────────────────────────

(defn- holdings
  "What one run holds, to be let go of once: the machine directories it made (each with the home,
   the temp dir and the band in it) and the child processes it started, each added the moment it
   exists. `release!` lets go of them all, from the run's own end or from the shutdown hook an
   interrupt runs, whichever comes first."
  []
  {:lock (Object.) :held (atom {:machines [] :procs []}) :closed (atom false) :released (promise)
   :report (atom nil) :started (atom [])})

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

(defn- test-fukan-cache
  "Where every fukan the suite starts remembers its extractions: a store of the suite's own, kept
   across runs beside the host's. TMPDIR does not move fukan's — a JVM on macOS reads its temp dir
   from the system, not from TMPDIR — so without this every test that runs fukan over a small tree
   wrote into the host's store, whose sixteen slots then evicted the project's own extractions:
   the landing's check, run after the suite, extracted cold every time."
  []
  (str (fs/path (fs/temp-dir) "nido-test")))

(defn- make-child!
  "In the machine directory `machine`, the home of the one clutch registered there —
   <machine>/homes/t, seeded before it is registered — with `band`, reserved for `machine`: the
   child's environment and where it lives. Two more roots move into the home with NIDO_HOME.
   CODEX_HOME, because the session registry merges legacy files under it (nido.session.state), so
   a real one there would hand tests real session ports. The temp dir, so the private homes tests
   make for themselves are inside this one and go with it. The memory admission gate, so no
   wrapped launch a test makes waits at the host's (`test-gate-env`). And fukan's extraction store
   (`test-fukan-cache`), so no test evicts the host's.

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
                  "TMPDIR"       tmp
                  "FUKAN_CACHE_DIR" (test-fukan-cache)})}))

(defn- remove-child!
  "Remove the machine directory `machine`, with what register! kept beside it and the home in it,
   and let go of the band held for it."
  [machine]
  (try (clutch/remove-machine! machine) (catch Exception _ nil))
  (try (fs/delete-tree (clutch/home-of machine "t")) (catch Exception _ nil))
  (try (fs/delete-tree machine) (catch Exception _ nil))
  (process/release-ports! machine))

(defn- sweep-orphans!
  "Remove every machine directory under the machine root whose run is gone (`run-live?`), with its
   home and what register! kept beside it, and release its band — what a run SIGKILLed mid-release
   (an Enclosure ended past its grace, a budget run out, a reboot) left holding ports no run will
   ever give back. Answers how many it removed."
  []
  (let [orphans (for [d (try (fs/list-dir (machine-root)) (catch Exception _ []))
                      :when (and (fs/directory? d) (re-matches #"nt-[0-9a-f]{6}" (str (fs/file-name d))))
                      :let [mark (try (some-> (fs/path d run-mark) str slurp read-string)
                                      (catch Exception _ nil))]
                      :when (and mark (not (run-live? mark)))]
                  (str d))]
    (doseq [d orphans] (try (remove-child! d) (catch Exception _ nil)))
    (count orphans)))

(def ^:private suite-budget
  "How long one child of the suite — a bb shard or the JVM suite — may run as its Job."
  "2h")

(def ^:private bb-shard-cpu
  "The centicores a bb shard's Job requests of the machine: one bb process, one core."
  100)

(def ^:private jvm-suite-cpu
  "The centicores the JVM suite's Job requests of the machine: one JVM running its tests on one
   thread, with its compiler and collector threads beside it."
  200)

(defn- suite-job!
  "Run `argv` in `dir` with the whole environment `env` — every variable of this process's it does
   not name removed — as a :test-suite Job requesting `cpu` centicores of the machine, opened
   through the job-client under the calling Job, else its clutch's operator, its stdout and stderr
   into `out`, on a thread of its own. Answers
   :run, a promise of its exit code (-1 with why written to `out` when its Job did not run to an
   exit); :enclosure, a promise delivered the Enclosure its Attempt runs in, which `stop-child!`
   ends; :settled, a promise delivered once the launch has returned — its Job ended, however it
   ended — which `stop-child!` awaits; and :thread, which `stop-child!` interrupts to cancel a
   launch still waiting to be admitted. The thread always runs its body, so an interrupt that
   lands before the launch began still ends with it settled."
  [argv dir env out cpu]
  (let [enc     (promise)
        settled (promise)
        exit    (promise)
        full (merge (zipmap (keys (System/getenv)) (repeat nil)) env)
        body (fn []
               (try
                 (let [a (agent/launch! {:argv (mapv str argv) :cwd (str dir) :env full :job-type :test-suite
                                         :or-operator? true :quiet? true :tell-job? false
                                         :fresh-log? true :out-file out :err-file (str out ".err")
                                         :budget suite-budget :cpu cpu
                                         :on-start #(deliver enc (:enclosure %))})
                       err (try (slurp (str out ".err")) (catch Exception _ ""))]
                   (when (seq err) (spit out err :append true))
                   (deliver exit
                            (case (:answer a)
                              :succeeded 0
                              :ended (if (= :exited (get-in a [:outcome :ended]))
                                       (get-in a [:outcome :exit])
                                       (do (spit out (str "\nits Job ended " (name (:state a)) "\n") :append true) -1))
                              (do (spit out (str "\nits Job did not run: " (pr-str a) "\n") :append true) -1))))
                 (catch Throwable t
                   (try (spit out (str "\nits launch ended: " (or (ex-message t) (str t)) "\n") :append true)
                        (catch Exception _ nil)))
                 (finally (deliver exit -1) (deliver enc nil) (deliver settled true))))
        t    (doto (Thread. ^Runnable body "nido-test-suite-job") (.start))]
    {:enclosure enc :settled settled :run exit :thread t}))

(defn- start-bb-shard!
  "Start one bb shard over `nses` in `child`, its stdout and stderr into one file of its machine
   directory, read whole once it exits."
  [root child nses tests]
  (let [out (str (fs/path (:machine child) "out.log"))
        named (select-keys tests nses)
        tf  (str (fs/path (:machine child) "timings.edn"))
        ff  (str (fs/path (:machine child) "failures.edn"))]
    (assoc child
           :out out :timings-file tf :failures-file ff :nses nses
           :proc (suite-child! (cond-> ["bb" (str "-Djava.io.tmpdir=" (:tmp child))
                                        "--config" (str (fs/path root "bb.edn")) "nido:test"
                                        ":namespaces" (pr-str (vec nses))]
                                 (seq named)
                                 (conj ":tests" (pr-str (vec (mapcat (fn [[n ts]]
                                                                       (if ts (map #(symbol (str n) %) ts) [n]))
                                                                     named)))))
                               root (:machine child) (assoc (:env child) timings-out-env tf failures-out-env ff)
                               out bb-shard-cpu))))

(defn- jvm-namespaces
  "What the JVM suite runs: nil for all of it (narrowed by `only` alone), the named namespaces it
   holds, or ::none when there is no test-jvm/ or a named set holds none of its namespaces."
  [root only named]
  (cond
    (not (fs/exists? (fs/path root "test-jvm"))) ::none
    named (let [nses (narrow (test-namespaces-under root "test-jvm") only named)]
            (if (empty? nses) ::none (vec nses)))
    :else nil))

(defn- deftests-of
  "The names of the deftests the test-jvm/ source of `ns-sym` under `root` holds, read off its text:
   the runner selects by test or by namespace, never both, so a whole namespace asked for beside
   single tests is asked for test by test."
  [root ns-sym]
  (let [f (fs/path root "test-jvm" (str (-> (str ns-sym) (str/replace "." "/") (str/replace "-" "_")) ".clj"))]
    (map second (re-seq #"(?m)^\(deftest\s+(?:\^\S+\s+)*([^\s()]+)" (slurp (str f))))))

(defn- jvm-selection
  "The test runner's arguments selecting what the JVM suite runs: the tests `tests` names in `nses`
   and no other where it names any there, else each named namespace, else
   every namespace under the prefix `only` whose name ends -test — the runner's own default
   filter, which a -r regex replaces, so a prefix alone would load test-jvm/'s helpers and benches
   as tests — else none, for all of it."
  [root only nses tests]
  (cond
    (some tests nses)
    (vec (mapcat (fn [n] (into ["-n" (str n)]
                               (mapcat #(vector "-v" (str n "/" %)))
                               (or (get tests n) (deftests-of root n))))
                 nses))
    nses (vec (mapcat (fn [n] ["-n" (str n)]) nses))
    only ["-r" (str "^(?=" (java.util.regex.Pattern/quote only) ").*-test$")]
    :else []))

(defn- start-jvm-suite!
  "Start the JVM suite (test-jvm/, through deps.edn's :core-test alias) in `child`. These are the
   coordination core's tests, which need a classpath bb cannot give them. `only` narrows them by
   namespace prefix and `nses` names them, as they narrow the bb suite."
  [root child only nses tests]
  (let [out (str (fs/path (:machine child) "out.log"))
        ran (str (fs/path (:machine child) "ran"))]
    (assoc child
           :out out :ran-file ran
           :proc (suite-child! (into ["clojure" (str "-J-Djava.io.tmpdir=" (:tmp child)) "-M:core-test"]
                                     (jvm-selection root only nses (or tests {})))
                               root (:machine child) (assoc (:env child) ran-out-env ran) out jvm-suite-cpu))))

(defn- counts
  "The tests, assertions, failures and errors a child's output reports, summed over every
   clojure.test summary in it."
  [text]
  (let [ran (re-seq #"Ran (\d+) tests containing (\d+) assertions\." text)
        bad (re-seq #"(\d+) failures, (\d+) errors\." text)
        sum (fn [xs i] (reduce + 0 (map #(parse-long (nth % i)) xs)))]
    {:tests (sum ran 1) :assertions (sum ran 2) :failures (sum bad 1) :errors (sum bad 2)}))

;; ── The suite report ────────────────────────────────────────────────────────

(defn- shard-failing
  "The tests a bb shard reported failing or erroring, read from the lines it wrote to
   `failures-file` (`failures-out-env`): {:reported, each `[:fail ns test]`, :unended, a namespace
   it started and never ended — it did not load, or the shard died in it — as failing whole (test
   nil)}. An unended namespace is a failure the shard did not report, so it names no failure."
  [failures-file]
  (let [forms   (if (and failures-file (fs/exists? failures-file))
                  (keep #(try (edn/read-string %) (catch Exception _ nil))
                        (str/split-lines (slurp failures-file)))
                  [])
        ended   (set (keep (fn [[k n]] (when (= :end k) n)) forms))
        started (distinct (keep (fn [[k n]] (when (= :start k) n)) forms))]
    {:reported (vec (keep (fn [[k n test]] (when (= :fail k) {:ns n :test test})) forms))
     :unended  (vec (for [n started :when (not (ended n))] {:ns n :test nil}))}))

(defn- output-failing
  "The tests clojure.test's output `text` reports failing or erroring: each `FAIL in (…)` and
   `ERROR in (…)` line under the `Testing <ns>` line before it, by that namespace and the deftest
   the line names first — nil where it names none (a fixture's)."
  [text]
  (:failing
   (reduce (fn [{:keys [ns] :as acc} line]
             (if-let [[_ n] (re-matches #"^Testing (\S+)\s*$" line)]
               (assoc acc :ns n)
               (if-let [[_ _ vars] (re-find #"^(FAIL|ERROR) in \(([^)]*)\)" line)]
                 (cond-> acc
                   ns (update :failing conj {:ns ns :test (first (remove str/blank? (str/split vars #"\s+")))}))
                 acc)))
           {:ns nil :failing []}
           (str/split-lines (or text "")))))

(defn- cut-short?
  "Whether a child that ran to an exit ended before it ran all it was given, whatever it exited
   with — a test that ends its process with 0 among them: a bb shard by a namespace of its :nses it
   never ended, the JVM suite by the file its runner makes once it has run them all, never by its
   output, where a test's own run of tests prints a summary like the runner's."
  [{:keys [exit nses failures-file ran-file]}]
  (boolean
   (and (int? exit) (not (neg? exit))
        (if nses
          (let [ended (if (and failures-file (fs/exists? failures-file))
                        (set (keep #(try (let [[k n] (edn/read-string %)] (when (= :end k) n))
                                         (catch Exception _ nil))
                                   (str/split-lines (slurp failures-file))))
                        #{})]
            (not-every? (comp ended str) nses))
          (not (and ran-file (fs/exists? ran-file)))))))

(defn- marked
  "Child `c`, its :exit known where it has one, with its output as :text, :cut-short? saying
   whether it was (`cut-short?`) and :docker-calls what it asked Docker (`docker-calls`), for which
   its Job has failed (`docker-first`). An exit of 0 from one cut short is no pass, and becomes 1."
  [{:keys [out machine] :as c}]
  (let [c     (assoc c :text (try (slurp out) (catch Exception _ "")))
        cut   (cut-short? c)]
    (cond-> (assoc c :cut-short? cut :docker-calls (docker-calls machine))
      (and cut (= 0 (:exit c))) (assoc :exit 1))))

(defn- suite-report
  "The SuiteReport of a run whose children are `outputs` and whose exit code is `exit`: each child's
   exit, and every test any child reported failing or erroring, by namespace and deftest — a bb
   shard's from the lines it wrote as it ran, with each namespace it started and never ended as
   failing whole, the JVM suite's from its output — with each child that exited non-zero while
   reporting no failing or erroring test marked an unnamed failure, a namespace it never ended
   being none it reported. One marked :cut-short? (`cut-short?`) is an unnamed failure whatever it
   reported: running again the tests it named would leave out those it never came to. So is one with
   :docker-calls: no test it named need be the one that asked."
  [exit outputs]
  (let [per (mapv (fn [{:keys [label exit failures-file text cut-short? docker-calls]}]
                    (let [{:keys [reported unended]} (if failures-file
                                                       (shard-failing failures-file)
                                                       {:reported (output-failing text) :unended []})]
                      {:child label :exit exit :reported reported :failing (into reported unended)
                       :unnamed? (or cut-short? (seq docker-calls))}))
                  outputs)]
    {:exit     exit
     :children (mapv (fn [{:keys [child exit reported unnamed?]}]
                       {:child child :exit exit
                        :unnamed-failure (boolean (or unnamed? (and (not= 0 exit) (empty? reported))))})
                     per)
     :failing  (vec (distinct (mapcat :failing per)))}))

(defn- write-report!
  "Write `report` to `file`, whole: a temp file renamed into place."
  [file report]
  (let [f   (str (fs/absolutize file))
        tmp (str f "." (random-uuid) ".tmp")]
    (some-> (fs/parent f) fs/create-dirs)
    (spit tmp (pr-str report))
    (fs/move tmp f {:replace-existing true :atomic-move true})))

(def ^:private report-retry-ms
  "The wait before a report write's second try; it doubles before each try after, eight in all."
  200)

(defn- secs [ms] (format "%.1fs" (/ ms 1000.0)))

(def ^:private child-stop-wait-ms
  "How long `release!` waits for a child it ended to exit before it ends it by force."
  10000)

(defn- stop-child!
  "End the child Job `proc` and answer whether its launch has settled. A Job still waiting Pending
   or Starved has started nothing: its launch is cancelled — interrupted while it waits, which
   ends its Job :cancelled — so it can never be admitted later and start against a machine
   directory `release!` is about to remove. A Job running is ended with its Enclosure, and with it
   every process in it. Either way it then waits for the launch to settle, for at most
   child-stop-wait-ms."
  [proc]
  (or (realized? (:settled proc))
      (do (when-not (realized? (:enclosure proc))
            (.interrupt ^Thread (:thread proc)))
          ;; a launch admitted as it was cancelled delivers its Enclosure: it is ended all the same
          (when-let [enc (deref (:enclosure proc) child-stop-wait-ms nil)]
            (enclosure/end! launch/call! enc))
          (some? (deref (:settled proc) child-stop-wait-ms nil)))))

(defn- snapshot-report!
  "Set `h`'s report, when its run has set none of its own, to the SuiteReport of what the children
   it started reported so far — each one's exit where it exited, nil where it did not — under exit
   2: a run ended before every child exited (an interrupt, a throw) still names every failure a
   child reported. A snapshot replaces an earlier snapshot, never the run's own report, so the one
   `release!` takes before it ends the children is there however long ending them takes, and the
   one it takes once they have ended — before it removes the machine directories their reports are
   written in — names what they reported meanwhile."
  [h]
  (let [started @(:started h)]
    (when (seq started)
      (let [snap (with-meta
                   (suite-report 2 (mapv (fn [{:keys [proc] :as c}]
                                           (marked (assoc c :exit (let [r (:run proc)] (when (and r (realized? r)) @r)))))
                                         started))
                   {::snapshot true})]
        (swap! (:report h) (fn [r] (if (or (nil? r) (::snapshot (meta r))) snap r)))))))

(defn- release-wait-ms
  "The longest `release!` of `h` can take: each child it ends waits at most twice
   child-stop-wait-ms, one after another, and removing the machine directories after."
  [h]
  (+ (* 3 child-stop-wait-ms) (* 2 child-stop-wait-ms (count (:procs @(:held h))))))

(defn- release!
  "Let go of everything `h` holds, once: end every child — cancelling a launch still queued — and
   wait for each to settle, then remove every machine directory — the home, the temp dir and what
   register! kept beside it — and release its band. A child whose launch did not settle could still
   start against them, so where one did not, no machine directory is removed and the ones kept are
   named on stderr. The first call does it; any later one, the run's own end or the shutdown hook,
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
          ;; what the children reported so far, before ending them can take its time
          (try (snapshot-report! h) (catch Exception _ nil))
          (if (every? identity (doall (for [proc procs]
                                        (try (stop-child! proc) (catch Exception _ false)))))
            (do
              ;; every child has ended: what each reported is whole, and still on disk
              (try (snapshot-report! h) (catch Exception _ nil))
              (doseq [machine machines]
                (try (remove-child! machine) (catch Exception _ nil))))
            (do
              (try (snapshot-report! h) (catch Exception _ nil))
              (binding [*out* *err*]
                (println (str "bb nido:test: a child's launch did not settle; its machine directories are kept: "
                              (str/join ", " machines))))))
          (when interrupted? (.interrupt (Thread/currentThread)))
          true)
        (finally (deliver (:released h) true))))))

(defn ^{:malli/schema [:=> [:cat [:sequential [:maybe :int]]] :int]}
  worst-exit
  "The exit code a run of children answers: 0 only when every child exited 0; else the largest
   positive exit among them, or 1 where none exited positive — a child whose Job did not run to an
   exit answers -1 (or nothing), and a failure is never read as the absence of a larger code."
  [exits]
  (let [bad (remove #(= 0 %) exits)]
    (cond (empty? bad)        0
          (some #(and (int? %) (pos? %)) bad) (apply max (filter #(and (int? %) (pos? %)) bad))
          :else               1)))

(defn- run-in-children!
  "The parent's run, over `h`: plan, reserve, start every child at once and wait for them all; then
   print each one's output whole, one summary over them all, and record the shards' times. Answers
   the exit code — the worst child's, or 2 on a refusal. Every machine directory and child process
   is held in `h` the moment it exists, so `release!` reaches all of them however this ends."
  [h opts n]
  (let [root   (core/nido-source-dir)
        only   (some-> (:only opts) str)
        named  (named-set opts)
        tests  (named-tests opts)
        fukan? (partial starts-fukan? root)
        found  (discover-test-namespaces root only named)
        nses   (cond->> found (:skip-fukan opts) (remove fukan?))
        plan   (suite-plan nses (read-timings) n fukan?)
        jvm    (jvm-namespaces root only named)
        wanted (+ (count plan) (if (= ::none jvm) 0 1))
        ;; one :skip-fukan leaves out is there all the same, and stops no other from running
        absent (remove (into (set found) (when (vector? jvm) jvm)) (keys tests))]
    (when (empty? nses)
      (println "No bb test namespaces found." (when only (str "filter: " only))))
    (cond
      ;; tests asked for by name are run or the run is refused: one that is gone never reads as passed
      (seq absent)
      (do (binding [*out* *err*]
            (println (str "bb nido:test refused: no test namespace " (str/join ", " absent))))
          2)
      (zero? wanted) 0
      :else
      (let [{:keys [children refused]} (reserve-children! h wanted)]
        (if refused
          (do (binding [*out* *err*] (println (str "bb nido:test refused: " refused)))
              2)
          (let [t0      (System/currentTimeMillis)
                begun   (fn [start] (let [c (atom nil)]
                                      (hold! h :procs #(:proc (reset! c (start))))
                                      @c))
                made    (mapv make-child! children)
                ;; each child is kept in `h` as it starts, so a run ended before they all exit
                ;; still reports what they reported (`snapshot-report!`)
                began!  (fn [c] (swap! (:started h) conj c) c)
                shards  (mapv (fn [i c ns]
                                (began! (assoc (begun #(start-bb-shard! root c ns tests))
                                               :label (str "bb shard " (inc i) "/" (count plan)))))
                              (range) made plan)
                started (cond-> shards
                          (not= ::none jvm)
                          (conj (began! (assoc (begun #(start-jvm-suite! root (peek made) only jvm tests))
                                               :label "JVM suite"))))
                ;; each child's time is taken as it exits, not as this thread reaches it
                waits   (mapv (fn [{:keys [proc]}]
                                (future (let [exit (deref (:run proc))]
                                          {:exit exit :ms (- (System/currentTimeMillis) t0)})))
                              started)
                done    (mapv (fn [c w] (merge c @w)) started waits)
                wall    (- (System/currentTimeMillis) t0)
                outputs (mapv marked done)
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
                          " errors"
                          ;; a child that died before reporting — a namespace that does not load —
                          ;; counts no failure, so the headline names it rather than read clean
                          (let [failed (filter #(not= 0 (:exit %)) outputs)]
                            (when (seq failed)
                              (str ", nonzero exit: " (str/join ", " (map :label failed)))))
                          " · wall " (secs wall) " ══"))
            (doseq [{:keys [label ms exit cut-short? docker-calls]} outputs]
              (println (str "  " label " · " (secs ms) " · exit " exit
                            (when cut-short? " · ended before it ran everything it was given")
                            (when (seq docker-calls) " · a unit test asked Docker, which none may:")))
              (doseq [call docker-calls] (println (str "    " call))))
            (let [exit (worst-exit (map :exit outputs))]
              (reset! (:report h) (suite-report exit outputs))
              exit)))))))

(defn- run-children!
  "The parent of nido's own suite, `n` shards: run it in children (`run-in-children!`), let go of
   everything the run held (`release!`), and answer its exit code. An interrupt — Ctrl-C, SIGINT,
   SIGTERM — ends the process without unwinding this thread, so the release is also the shutdown
   hook's: whichever of the two comes first ends the children, removes their machine directories,
   homes and temp dirs, and releases their bands, and the other does nothing again. A launch that
   failed part-way is released the same way, over what it had made. A run whose children all
   exited sets `report` to its SuiteReport (`suite-report`)."
  [opts n report]
  (let [h (assoc (holdings) :report report)]
    ;; the report's writer, from an interrupt's shutdown hook, waits for this run's release, which
    ;; sets the report from what the children reported before it removes their machine directories
    (alter-meta! report assoc ::released (:released h) ::release-wait-ms #(release-wait-ms h))
    (let [n (sweep-orphans!)]
      (when (pos? n)
        (binding [*out* *err*]
          (println (str "bb nido:test: reclaimed " n " machine director" (if (= 1 n) "y" "ies")
                        " a killed run left behind")))))
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. ^Runnable
                               (fn []
                                 (when (release! h)
                                   (binding [*out* *err*]
                                     (println "\nbb nido:test interrupted: its children were ended and their homes removed"))))))
    (try (run-in-children! h opts n)
         (finally (release! h)))))

(defn- reporting
  "Call `(f report)` — a run of nido's own suite, which sets the atom `report` to its SuiteReport
   once its children have all exited — and answer its exit code, writing a SuiteReport to
   `opts`'s :report file, when it names one, before the run ends however it ends: the run's own
   when it set one, else one naming no child and no failure under the run's exit — 2 for a run
   that refused, threw or was ended by an interrupt (whose shutdown hook writes it). Written once.
   A write that still fails after its retries is said on stderr, and the run answers 2 for it,
   what it threw said there too, so a run whose report is missing is never green."
  [opts f]
  (let [file (some-> (:report opts) str not-empty)]
    (if-not file
      (f (atom nil))
      (let [report  (atom nil)
            lock    (Object.)
            written (atom false)
            ;; tried again while it fails (a moment's lock, a full disk being freed), the wait
            ;; doubling; the in-place write is the fallback for a failed atomic rename
            write!  (fn [exit]
                      (locking lock
                        (when (compare-and-set! written false true)
                          (let [r (or @report {:exit exit :children [] :failing []})]
                            (loop [n 1]
                              (let [why (try (write-report! file r) nil
                                             (catch Exception _
                                               (try (spit (str (fs/absolutize file)) (pr-str r)) nil
                                                    (catch Exception e (or (ex-message e) (str (class e)))))))]
                                (cond (nil? why) nil
                                      (< n 8)    (do (Thread/sleep (* report-retry-ms (bit-shift-left 1 (dec n)))) (recur (inc n)))
                                      :else      (do (reset! written ::failed)
                                                     (binding [*out* *err*]
                                                       (println (str "bb nido:test: its report could not be written to " file ": " why)))))))))))
            ;; shutdown hooks run at once: wait for the run's own release (`run-children!`), which
            ;; sets the report from what its children reported, before writing it
            ;; however long it waits, what the release has set by then is what is written: the
            ;; release snapshots what the children reported before it ends them
            hook    (Thread. ^Runnable #(let [m (meta report)]
                                          (some-> (::released m)
                                                  (deref (if-let [w (::release-wait-ms m)] (w) (* 4 child-stop-wait-ms)) nil))
                                          (write! 2)))]
        (.addShutdownHook (Runtime/getRuntime) hook)
        (let [exit (try (f report)
                        (catch Throwable t
                          (write! 2)
                          (when-not (= ::failed @written) (throw t))
                          (binding [*out* *err*]
                            (println (str "bb nido:test: the run failed: " (or (ex-message t) (str (class t))))))
                          2))]
          (write! (if (int? exit) exit 2))
          (try (.removeShutdownHook (Runtime/getRuntime) hook) (catch IllegalStateException _ nil))
          ;; a report that could not be written is never a green run: whoever reads it sees none
          (if (= ::failed @written) 2 exit))))))

;; ── Which suite, and the slot ───────────────────────────────────────────────

(defn- refuse
  "Say why the run is refused, on stderr; the exit code a refusal answers."
  [why]
  (binding [*out* *err*]
    (println (str "bb nido:test refused: " why)))
  2)

(defn- cwd
  "The cwd as it was named: $PWD when it names the same directory as user.dir, so a cwd reached
   through a symlink — a `:lite` session's worktree, a link to the project checkout — keeps the
   path it was reached by; user.dir otherwise (a $PWD inherited from another directory)."
  []
  (let [dir (System/getProperty "user.dir")
        pwd (System/getenv "PWD")]
    (if (and (not (str/blank? pwd)) (= (lifecycle/canonical pwd) (lifecycle/canonical dir)))
      pwd
      dir)))

(defn- path-forms
  "`p` as named (absolute, normalized) and as resolved, each a path; the resolved form falls back
   to the named one where `p` does not exist, so neither ever throws."
  [p]
  (distinct [(fs/normalize (fs/absolutize p)) (fs/path (lifecycle/canonical p))]))

(defn- retained-session
  "The session whose worktree holds `here`, read from the disk alone — running or stopped, since a
   stopped session keeps its worktree but not its registry entry: the outermost directory strictly
   under a registered project's worktrees dir, on the way down to `here`, that is a jj workspace or
   git worktree root. `here` and the worktrees dir are each matched as named and as resolved, the
   named form first, so a `:lite` worktree — a symlink to the checkout — is the session it is
   named as, while the checkout itself is none. Its path relative to the worktrees dir is the
   session's name. Nil when `here` is in none."
  [here]
  (some (fn [[proj {:keys [directory]}]]
          (let [wd (lifecycle/worktrees-dir proj directory)]
            (some (fn [[h base]]
                    (when (and (fs/starts-with? h base) (not= h base))
                      (when-let [root (->> (iterate fs/parent h)
                                           (take-while #(and % (not= % base)))
                                           (filter #(or (fs/exists? (fs/path % ".jj"))
                                                        (fs/exists? (fs/path % ".git"))))
                                           last)]
                        (let [session (str (fs/relativize base root))]
                          {:project proj :session session
                           :worktree (lifecycle/worktree-path proj directory session)}))))
                  (for [h (path-forms here) base (path-forms wd)] [h base]))))
        (config/read-projects)))

(defn- home-session
  "The session whose session home holds `here` — the home itself, anything under it, or its code
   through the home's `worktree` link — as {:project :session :worktree}, or nil when `here` is
   under no session home. The home is the deepest directory on the way down from the sessions
   root that carries a `worktree` link, never descending through a link, so the rest of the path —
   `worktree/src`, `.claude` — is never read as part of the session's name. `here` and the root are
   each matched as named and as resolved."
  [here]
  (some (fn [[h root]]
          (when (and (fs/starts-with? h root) (not= h root))
            (let [segs  (mapv str (fs/relativize root h))
                  dirs  (->> (range 1 (inc (count segs)))
                             (map (fn [i] [i (apply fs/path root (subvec segs 0 i))]))
                             (take-while (fn [[_ d]] (not (fs/sym-link? d)))))
                  homes (keep (fn [[i d]]
                                (when (and (>= i 2)
                                           (fs/exists? (fs/path d "worktree") {:nofollow-links true}))
                                  i))
                              dirs)]
              (when-let [i (last homes)]
                (let [proj    (first segs)
                      session (str/join "/" (subvec segs 1 i))]
                  (when-let [{:keys [directory]} (get (config/read-projects) proj)]
                    {:project proj :session session
                     :worktree (lifecycle/worktree-path proj directory session)}))))))
        (for [h (path-forms here) root (path-forms (state/sessions-root))] [h root])))

(defn- session-here
  "The session the cwd belongs to — standing in its worktree or its session home — as {:project
   :session :worktree}, or nil outside every session. A cwd named under a session home is that
   home's session, whatever its resolved path is. Whether the session is running does not enter
   into it."
  []
  (let [here (cwd)]
    (or (home-session here)
        (some-> (lifecycle/session-from-cwd here) (select-keys [:project :session :worktree]))
        (retained-session here))))

(defn- unbuildable
  "Why the workstream of the session `s` (as `session-here` names it) may not run a full suite yet,
   or nil: its governing design has no clearance and no person's grant, or no longer stands, or
   nido's recipe runs on it and it holds no design. `:buildable?` — what lets the code be written —
   and not the confirmed premises a landing asks for besides. A workstream whose recipe a person
   deactivated, a plain one with no design, and a session no workstream owns run theirs. The
   workstream is the core turn's this process runs in, else the open one `s` belongs to, found by
   the session's name and never its directory, so a stopped or :lite session is asked about too. A
   core that cannot answer throws: the suite's own Jobs need it as well."
  [{:keys [project session]}]
  (when-let [[project ws-id] (or (cws/turn-ws)
                                 (when-let [id (cws/of-session (keyword project) session)]
                                   [(keyword project) id]))]
    (let [w (cws/read-ws project ws-id)
          {:keys [design standing]} (when-not (some-> w standing/deactivated?)
                                      (standing/governing project ws-id))
          tell (fn [why]
                 (str why " — a full suite waits until the design may be built. `nido owed` says what"
                      " comes next (bb nido:review:design clears a design); a narrowed run"
                      " (:only <ns-prefix> or :namespaces [ns …]) takes no slot and is not held"))]
      (cond
        (:buildable? standing) nil
        design (tell (str "the design at entry " (:seq design) " of " ws-id " is not cleared ("
                          (name (:reason (:blocked standing) :not-cleared)) ")"))
        (some-> w standing/activated?) (tell (str "nido's recipe runs on " ws-id ", which holds no design"))))))

(defn- who
  "What the slot is told about a start: the workstream when the turn running it names one, the
   worktree it runs in, the command it runs."
  [worktree command]
  {:workstream (not-empty (System/getenv "NIDO_CORE_WS"))
   :worktree   (str worktree)
   :command    command})

(defn- holding
  "Call `(f hold)` holding the machine's test slot for `w` (`who`), saying when it is held; while it
   waits, its allocation stands aside (`admission/stand-aside`)."
  [w f]
  (admission/stand-aside
   (fn [resume!]
     (test-slot/with-slot w {:may-run? launch/may-run?}
       (fn [hold]
         (resume!)
         (binding [*out* *err*]
           (println (str "nido test slot: held for " (:command w) " in " (:worktree w)))
           (flush))
         (f hold))))))

(defn- own-suite
  "nido's own suite of the loaded tree: narrowed by :only/:namespaces and run without the slot, or
   full and run holding it. Answers the exit code."
  [opts full?]
  ;; nido's own suite alone runs its children in the harness's driver; a project's declared suite
  ;; and a command run through the slot open real Jobs — a CI Job a container of its own, with
  ;; the CI gate — wherever `nido test` runs, a unit's turn included (r3-sessions B2)
  (register-harness-driver!)
  (reporting opts
             (fn [report]
               (if-let [n (shard-count opts full?)]
                 (if full?
                   (holding (who (core/nido-source-dir) "bb nido:test (nido's own suite)")
                            (fn [_] (run-children! opts n report)))
                   (run-children! opts n report))
                 (refuse (str ":shards is a positive integer, not " (pr-str (:shards opts))))))))

(defn- run-argv
  "Run `argv` in `dir` holding the slot, with the hold — and the clutch this process acts for —
   added to its environment, as a :test-suite Job opened through the job-client under the calling
   Job, else its clutch's operator, its output echoed as it runs. Answers its exit code: -1, saying
   why, when its Job did not run to an exit."
  [dir argv]
  (holding (who dir (str/join " " argv))
           (fn [hold]
             (let [r ((jobs/command-runner :test-suite) (mapv str argv)
                      {:dir (str dir) :env (merge (clutch/child-env) (test-slot/hold-env hold))
                       :echo? true :timeout-ms (* 2 60 60 1000)})]
               (when-let [e (not-empty (:err r))] (binding [*out* *err*] (print e) (flush)))
               (cond (:exit r)      (:exit r)
                     (:timed-out r) (do (println "bb nido:test: its Job ran out of its budget") -1)
                     :else          (do (println (str "bb nido:test: " (:message r))) -1))))))

(defn- run-declared
  "Run the declared :test-command of the session `s` holding the slot, or refuse by name, running
   nothing, when its project declares none or one platform-project refuses. Answers the exit code."
  [{:keys [project session worktree]}]
  (let [tc (project/test-command project)]
    (cond
      (nil? tc)
      (refuse (str "project " project " declares no :test-command in its registry entry"
                   " (projects.edn) — declare an argv, e.g. :test-command [\"bb\" \"test\"], or"
                   " {:project-command <ref>}; or run a command through the slot with"
                   " `nido test -- <command>`"))

      (:error tc)
      (refuse (str "project " project "'s :test-command " (pr-str (:value tc)) " is neither an"
                   " argv of strings nor {:project-command <keyword>}"))

      (vector? tc)
      (run-argv worktree tc)

      :else
      (holding (who worktree (str "project-command " (:project-command tc) " of " project "/" session))
               (fn [hold]
                 ;; run as the :test-suite Job it is, like an argv's [jobs-by-type]
                 (:exit (session-run/run-command-in-session! project session (:project-command tc)
                                                             (test-slot/hold-env hold))))))))

(defn- harness-outside-runtime!
  "Outside nido's runtime no driver of nido's encloses a Job, so there a declared suite and a
   command run through the slot run their Job in the harness's driver, as nido's own suite does —
   what gates a landing made from a host before its cutover. In the runtime they open real Jobs:
   a CI Job a container of its own, with the CI gate (r3-sessions B2)."
  []
  (when-not (container/runtime?) (register-harness-driver!)))

(defn- dispatch
  "The run `args` ask for, in the module's order; its exit code."
  [args]
  (if-let [after (some->> args (drop-while #(not= "--" %)) seq rest)]
    (if (empty? after)
      (refuse "`--` names no command to run")
      (if-let [why (some-> (session-here) unbuildable)]
        (refuse why)
        (do (harness-outside-runtime!)
            (run-argv (cwd) (vec after)))))
    (let [opts (second (task-args/split-args args))]
      (cond
        (some #(contains? opts %) [:only :namespaces :tests]) (own-suite opts false)
        (not (contains? #{nil :own} (:suite opts)))
        (refuse (str ":suite names nido's own suite as :own, not " (pr-str (:suite opts))))
        :else
        (let [s (session-here)]
          (if-let [why (some-> s unbuildable)]
            (if (= :own (:suite opts))
              ;; a refused run of nido's own suite still writes its report
              (reporting opts (fn [_] (refuse why)))
              (refuse why))
            (if (and s (not= :own (:suite opts)))
              (do (harness-outside-runtime!)
                  (run-declared s))
              (own-suite (dissoc opts :suite) true))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run [& args]
  (if (System/getenv test-home-env)
    (do (register-harness-driver!)
        (run-tests! (second (task-args/split-args args))))
    (System/exit (dispatch args))))
