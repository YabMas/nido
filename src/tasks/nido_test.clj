(ns tasks.nido-test
  "Run unit tests under test/. Optional :only <ns-prefix> filter, or :namespaces [ns …] — a named
   set of test namespaces, which the landing gate passes for a Surface-only arc. Either narrows the
   bb and the JVM suite alike.

   Every run is against a nido home of its own. A test that reaches the home it
   was given — a coordinator tick, a session lookup, a registry prune — acts on
   whatever sessions that home names, and the real ~/.nido names live ones: a
   test that stopped a session there stops a person's REPL. So the suite never
   runs in the caller's process. `run` makes a machine directory for the run,
   registers one clutch in it whose home is made fresh, and runs the suite in a
   child bb whose NIDO_MACHINE is that directory and NIDO_HOME that home, which
   every nido-home read in the child — and every bb the child starts — resolves
   to."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :as t]
   [nido.core.client :as client]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.process :as process]
   [nido.platform.task-args :as task-args]))

(def ^:private test-home-env
  "Names the home the parent made for this run. Its presence is what tells the
   child it is the child; its value is what the child checks NIDO_HOME against."
  "NIDO_TEST_HOME")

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
  "Find test namespaces under test/, narrowed by prefix and by a named set."
  [prefix named]
  (narrow (test-namespaces-under "." "test") prefix named))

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

   The only home the tests may use is the one `run` made for this run: the one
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
  "The child: refuse unless the home is the fresh one made for this run, then
   run the suite in this process. Exits 2 on a refusal, so it never reads as a
   test failure, and never as a pass."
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
    (doseq [ns-sym nses]
      (require ns-sym))
    (let [{:keys [fail error]} (apply t/run-tests nses)]
      (System/exit (if (zero? (+ (or fail 0) (or error 0))) 0 1)))))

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

(defn- test-gate-env
  "The admission gate a suite run in `machine` gets instead of the host's: a directory of its own
   inside the run's machine directory, gone with it, and a declared reading with room for any start.

   Without it every wrapped launch a test makes — an agent, fukan's explorer — joins the
   machine-wide gate: on a busy host it waits behind real starts, and its waiting line lands in the
   very stderr the test compares. A real start would wait behind a test's, too. The variables are
   inherited by every process the suite starts, so the one gate holds the bb suite, the JVM suite
   and every wrapper either launches.

   What the suite starts is therefore admitted at once and owes the host's gate nothing, however
   short of memory the host is: the launches it wraps are stand-ins, not agents or clusters."
  [machine]
  {"NIDO_ADMISSION_ROOT"    (str (fs/path machine "admission"))
   "NIDO_ADMISSION_READING" (pr-str {:available-bytes (* 1024 1024 1024 1024) :pressure 0.0})})

(defn- run-jvm-tests!
  "Run the JVM suite (test-jvm/, through deps.edn's :core-test alias) in the same fresh home, and
   answer its exit code. These are the coordination core's tests, which need a classpath bb cannot
   give them; a checkout with no test-jvm/ has none and answers 0. `only` narrows them by namespace
   prefix and `named` by a named set, as they narrow the bb suite; a named set holding none of them
   runs none."
  [root env tmp only named]
  (let [nses (when named (narrow (test-namespaces-under root "test-jvm") only named))]
    (if (or (not (fs/exists? (fs/path root "test-jvm"))) (and named (empty? nses)))
      0
      (:exit (apply p/shell {:continue true :dir root :env (suite-env env)}
                    "clojure" (str "-J-Djava.io.tmpdir=" tmp) "-M:core-test"
                    (cond
                      named (mapcat (fn [n] ["-n" (str n)]) nses)
                      only  ["-r" (str "^" (java.util.regex.Pattern/quote only) ".*")]))))))

(def ^:private test-band-size
  "How many ports the run's clutch is given — the band reserve-band! holds for it in the clutch the
   run is started from."
  400)

(defn- short-machine-dir!
  "A new machine directory for one run, /tmp/nt-<6 hex>: the home lies inside it, at homes/t, and a
   Unix socket a test binds in a temp directory nested below that home must stay under the path
   cap, so the name is kept as short as a collision-free one can be — create-temp-dir's would
   spend nineteen digits on it. Taken by creating it, so two runs never share one."
  []
  (loop [n 0]
    (let [d (format "/tmp/nt-%06x" (rand-int 0x1000000))]
      (if (try (fs/create-dir d) true
               (catch java.nio.file.FileAlreadyExistsException _ (when (> n 100) (throw (ex-info "no free test machine directory" {}))) false))
        d
        (recur (inc n))))))

(defn- run-in-fresh-home!
  "The parent: make a machine directory for the run and, in it, the home of the one clutch it
   registers — <machine>/homes/t, seeded before it is registered, with a band reserve-band! holds for it
   in the clutch the run is started from — run the suite in a child bb whose NIDO_MACHINE is that
   directory and NIDO_HOME that home, then remove the machine directory, the home with it, release
   the band, and exit with the child's code.

   Two more roots move into the home with NIDO_HOME. CODEX_HOME, because the
   session registry merges legacy files under it (nido.session.state), so a
   real one there would hand tests real session ports. The turn's own variables are dropped
   (`turn-env`), so a suite run inside a core turn reads no real workstream. The temp dir, so the
   private homes tests make for themselves are inside this one and go with it. The memory
   admission gate, so no wrapped launch a test makes waits at the host's (`test-gate-env`).

   Both are made under /tmp, not the system temp dir: a Unix socket path is
   capped near 104 bytes, macOS's temp dir alone leaves no room for one, and
   tests bind sockets in temp dirs nested two levels below the home."
  [args]
  (let [machine (short-machine-dir!)
        home    (clutch/home-of machine "t")
        tmp     (str (fs/path home "tmp"))
        root    (core/nido-source-dir)
        env     (merge (clutch/child-env {:home home :machine machine})
                       (test-gate-env machine)
                       {test-home-env  home
                        "CODEX_HOME"   (str (fs/path home "codex"))
                        "TMPDIR"       tmp})
        opts    (second (task-args/split-args args))
        only    (some-> (:only opts) str)
        exit    (try
                  (fs/create-dirs home)
                  (seed-home! home)
                  (fs/create-dirs tmp)
                  (clutch/register! {:name "t" :band (process/reserve-band! machine test-band-size)} machine)
                  (let [bb-exit (:exit (apply p/shell {:continue true :dir root :env (suite-env env)}
                                              "bb" (str "-Djava.io.tmpdir=" tmp)
                                              "--config" (str (fs/path root "bb.edn")) "nido:test"
                                              (map str args)))]
                    (max bb-exit (run-jvm-tests! root env tmp only (named-set opts))))
                  (finally
                    (clutch/remove-machine! machine)
                    (fs/delete-tree home)
                    (process/release-ports! machine)))]
    (System/exit exit)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run [& args]
  (if (System/getenv test-home-env)
    (run-tests! (second (task-args/split-args args)))
    (run-in-fresh-home! args)))
