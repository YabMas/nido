(ns nido.platform.kept-run-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.kept-run :as kept-run]))

(defn- tmp-log [] (str (fs/path (fs/create-temp-dir {:prefix "kept-run"}) "out.log")))

(defn- await-exit [log label]
  (let [deadline (+ (System/currentTimeMillis) 20000)]
    (loop []
      (let [o (kept-run/outcome log label)]
        (if (or (:exit o) (> (System/currentTimeMillis) deadline)) o (do (Thread/sleep 50) (recur)))))))

(deftest a-kept-run-records-its-exit-under-its-label
  (let [log  (tmp-log)
        proc (kept-run/start! {:argv ["sh" "-c" "echo one; printf two; exit 3"] :dir (str (fs/parent log))
                               :log log :label "update"})]
    (is (= 3 @(:settled proc)))
    (let [o (await-exit log "update")]
      (is (= ["one" "two" "update exited · 3"] (:lines o)) "the exit line on a line of its own")
      (is (= 3 (:exit o)))
      (is (false? (:running o))))
    (is (nil? (:exit (kept-run/outcome log "publish"))) "another label's exit line is not this one's")))

(deftest a-kept-run-reads-running-only-while-its-process-runs
  (let [log  (tmp-log)
        proc (kept-run/start! {:argv ["sh" "-c" "sleep 30"] :dir (str (fs/parent log)) :log log :label "update"})]
    (try
      (Thread/sleep 300)
      (is (true? (:running (kept-run/outcome log "update"))))
      (testing "a run killed outright leaves no exit line, and reads neither running nor exited"
        (.destroyForcibly ^Process (:proc proc))
        (deref (:settled proc) 10000 nil)
        (let [o (kept-run/outcome log "update")]
          (is (nil? (:exit o)))
          (is (false? (:running o)))))
      (finally (.destroyForcibly ^Process (:proc proc))))))

(deftest a-command-that-cannot-start-records-an-exit-of-minus-one
  (let [log (tmp-log)]
    (with-redefs [kept-run/own-scope (constantly ["false"])]
      (let [proc (kept-run/start! {:argv ["true"] :dir (str (fs/parent log)) :log log :label "update"})]
        @(:settled proc)
        (is (= -1 (:exit (kept-run/outcome log "update"))) (slurp log))))))

(deftest a-pruned-files-process-record-is-forgotten-at-the-next-start
  (let [log (tmp-log)
        dir (str (fs/parent log))]
    @(:settled (kept-run/start! {:argv ["true"] :dir dir :log log :label "x"}))
    (is (= 1 (count (fs/glob dir ".*.pid"))))
    (fs/delete log)
    (let [next (str (fs/path dir "next.log"))]
      @(:settled (kept-run/start! {:argv ["true"] :dir dir :log next :label "x"}))
      (is (= [".next.log.pid"] (mapv #(str (fs/file-name %)) (fs/glob dir ".*.pid"))))))
)
