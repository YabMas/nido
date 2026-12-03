(ns nido.platform.admission-wrapper-test
  "The admission wrapper wrap-command prefixes a launch with: how it ends what it runs, and the
   lease it holds while it does."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is use-fixtures]]
   [nido.platform.admission :as admission]))

(def ^:private root-env
  "The variable a wrapper process reads its records' directory from."
  @#'admission/root-env)

(def ^:dynamic ^:private *root*
  "The records this namespace's wrappers wait on and its lease checks read: a directory of each
   test's own, so neither the host's leases nor another test's hold one back."
  nil)

(use-fixtures :each
  (fn [t]
    (let [dir (str (fs/create-temp-dir {:prefix "nido-admission-records"}))]
      (try (binding [*root* dir]
             (with-redefs-fn {#'admission/*root* (fn [] (java.io.File. ^String dir))} t))
           (finally (fs/delete-tree dir))))))

(defn- wrapped
  "A ProcessBuilder for `argv`, its wrapper reading this test's records."
  ^ProcessBuilder [argv]
  (let [pb (ProcessBuilder. ^java.util.List argv)]
    (.put (.environment pb) root-env *root*)
    pb))

(defn- alive? [pid] (boolean (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive)))

(defn- wait-until [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (pred) true
                   (> (System/currentTimeMillis) end) false
                   :else (do (Thread/sleep 50) (recur))))))

(deftest a-stopped-wrapper-ends-only-after-what-it-ran
  ;; The wrapper's end ends its lease and any lock it was started under, so a command that
  ;; ignores SIGTERM is killed before the wrapper exits, never left running unleased.
  (let [dir  (fs/create-temp-dir {:prefix "nido-admission-wrapper"})
        pidf (str (fs/path dir "pid"))
        pb   (doto (wrapped
                                    (admission/wrap-command
                                     :agent-run ["sh" "-c" (str "trap '' TERM; echo $$ > " pidf "; exec sleep 60")]))
               (.redirectErrorStream true)
               (.redirectOutput (java.io.File. (str (fs/path dir "out")))))
        p    (.start pb)]
    (try
      (is (wait-until #(and (fs/exists? pidf) (seq (slurp pidf))) 30000) "the command ran")
      (let [child (parse-long (clojure.string/trim (slurp pidf)))]
        (.destroy p)
        (Thread/sleep 1000)
        (is (.isAlive p) "the wrapper waits for the command it asked to stop")
        (Thread/sleep 3000)
        (is (and (.isAlive p) (alive? child))
            "given no grace, it gives the command wrapper-end-grace-ms (5000ms), not less")
        (is (wait-until #(not (.isAlive p)) 15000))
        (is (not (alive? child)) "and kills it once its grace has passed"))
      (finally (.destroyForcibly p) (fs/delete-tree dir)))))

(deftest a-stopped-wrapper-holds-its-lease-while-a-descendant-lives
  ;; The command exits on SIGTERM, but a descendant that ignores it is still resident through the
  ;; grace: the lease must stay live until the wrapper has ended the tree, not end when the command
  ;; does.
  (let [dir  (fs/create-temp-dir {:prefix "nido-admission-descendant"})
        pidf (str (fs/path dir "pid"))
        pb   (doto (wrapped
                                    (admission/wrap-command
                                     :agent-run ["sh" "-c" (str "(trap '' TERM; exec sh -c 'echo $$ > " pidf
                                                                "; exec sleep 60') & wait")]
                                     {:end-grace-ms 2000}))
               (.redirectErrorStream true)
               (.redirectOutput (java.io.File. (str (fs/path dir "out")))))
        p    (.start pb)
        held? #(some (fn [l] (= (.pid p) (:holder l))) (:leases (admission/status)))]
    (try
      (is (wait-until #(and (fs/exists? pidf) (seq (slurp pidf))) 30000) "the command ran")
      (is (held?) "the wrapper holds a lease")
      (let [child (parse-long (clojure.string/trim (slurp pidf)))]
        (.destroy p)
        (Thread/sleep 700)
        (is (alive? child) "the descendant ignores SIGTERM and lives through the grace")
        (is (held?) "so the lease that covers it is still live")
        (is (wait-until #(not (.isAlive p)) 15000))
        (is (not (alive? child))))
      (finally (.destroyForcibly p) (fs/delete-tree dir)))))

(deftest a-command-under-its-scopes-lease-runs-under-it-and-leaves-it-held
  ;; Inside a scope holding a lease of its kind, the command waits for nothing: it adopts that
  ;; lease, is covered by it, and leaves it for the scope to end.
  (admission/with-admission-scope
   :agent-run {:lease-first? true}
   (fn []
     (let [argv  (admission/wrap-command :agent-run ["sh" "-c" "exit 7"])
           lease #(some (fn [l] (when (and (= :agent-run (:kind l))
                                                     (= (.pid (java.lang.ProcessHandle/current)) (:holder l)))
                                            l)) (:leases (admission/status)))
           p     (.start (doto (wrapped argv) (.redirectErrorStream true)))]
       (is (some #{":held"} argv))
       (is (= 7 (.waitFor p)) "the command ran, and its exit code is the wrapper's")
       (is (some? (lease)) "the scope's lease is still held")
       (is (seq (:covers (lease))) "and covered the command while it ran")))))

(deftest a-shorter-grace-ends-the-command-sooner
  ;; :end-grace-ms rides the wrapper's command line, and the wrapper kills a command that ignores
  ;; SIGTERM that long after it is asked to stop — not wrapper-end-grace-ms.
  (is (some #{":end-grace-ms"} (admission/wrap-command :agent-run ["true"] {:end-grace-ms 200})))
  (is (not (some #{":end-grace-ms"} (admission/wrap-command :agent-run ["true"])))
      "given none, the wrapper's command line carries none: it uses wrapper-end-grace-ms")
  (is (= (* 2 admission/wrapper-end-grace-ms) admission/wrapper-stop-ms 10000)
      "wrapper-stop-ms stays twice the default grace")
  (doseq [bad [-1 5001 1.5]]
    (is (thrown? clojure.lang.ExceptionInfo (admission/wrap-command :agent-run ["true"] {:end-grace-ms bad}))
        (str "a grace outside 0–" admission/wrapper-end-grace-ms "ms is refused: " bad)))
  (let [dir  (fs/create-temp-dir {:prefix "nido-admission-grace"})
        pidf (str (fs/path dir "pid"))
        pb   (doto (wrapped
                                    (admission/wrap-command
                                     :agent-run ["sh" "-c" (str "trap '' TERM; echo $$ > " pidf "; exec sleep 60")]
                                     {:end-grace-ms 200}))
               (.redirectErrorStream true)
               (.redirectOutput (java.io.File. (str (fs/path dir "out")))))
        p    (.start pb)]
    (try
      (is (wait-until #(and (fs/exists? pidf) (seq (slurp pidf))) 30000) "the command ran")
      (let [child (parse-long (clojure.string/trim (slurp pidf)))
            t0    (System/currentTimeMillis)]
        (.destroy p)
        (is (wait-until #(not (alive? child)) 5000) "the command is killed")
        (is (< (- (System/currentTimeMillis) t0) 2500)
            (str "within its 200ms grace and the wrapper's own stop, not 5s: "
                 (- (System/currentTimeMillis) t0) "ms"))
        (is (wait-until #(not (.isAlive p)) 5000) "and the wrapper ends after it"))
      (finally (.destroyForcibly p) (fs/delete-tree dir)))))
