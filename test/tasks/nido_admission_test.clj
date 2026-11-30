(ns tasks.nido-admission-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.platform.admission :as admission]))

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
        pb   (doto (ProcessBuilder. ^java.util.List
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
        (is (wait-until #(not (.isAlive p)) 15000))
        (is (not (alive? child)) "and kills it once its grace has passed"))
      (finally (.destroyForcibly p) (fs/delete-tree dir)))))

(deftest a-stopped-wrapper-holds-its-lease-while-a-descendant-lives
  ;; The command exits on SIGTERM, but a descendant that ignores it is still resident through the
  ;; grace: the lease must stay live until the wrapper has ended the tree, not end when the command
  ;; does.
  (let [dir  (fs/create-temp-dir {:prefix "nido-admission-descendant"})
        pidf (str (fs/path dir "pid"))
        pb   (doto (ProcessBuilder. ^java.util.List
                                    (admission/wrap-command
                                     :agent-run ["sh" "-c" (str "(trap '' TERM; exec sh -c 'echo $$ > " pidf
                                                                "; exec sleep 60') & wait")]))
               (.redirectErrorStream true)
               (.redirectOutput (java.io.File. (str (fs/path dir "out")))))
        p    (.start pb)
        held? #(some (fn [l] (= (.pid p) (:holder l))) (:leases (admission/status)))]
    (try
      (is (wait-until #(and (fs/exists? pidf) (seq (slurp pidf))) 30000) "the command ran")
      (is (held?) "the wrapper holds a lease")
      (let [child (parse-long (clojure.string/trim (slurp pidf)))]
        (.destroy p)
        (Thread/sleep 1500)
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
           p     (.start (doto (ProcessBuilder. ^java.util.List argv) (.redirectErrorStream true)))]
       (is (some #{":held"} argv))
       (is (= 7 (.waitFor p)) "the command ran, and its exit code is the wrapper's")
       (is (some? (lease)) "the scope's lease is still held")
       (is (seq (:covers (lease))) "and covered the command while it ran")))))
