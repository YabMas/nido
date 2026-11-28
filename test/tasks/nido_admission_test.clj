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
        _    (.put (.environment pb) "NIDO_ADMISSION_HEADROOM_BYTES" "0")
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
