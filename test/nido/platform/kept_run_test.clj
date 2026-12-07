(ns nido.platform.kept-run-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.kept-run :as kept-run]
            [nido.platform.launch :as launch]))

(def ^:private committed
  {:attempt (fn [_] {:recorded :refused :reason :not-a-job-attempt})
   :owner   (fn [_] {:recorded :committed :position 1 :committed-at 0})})

(use-fixtures :each
  (fn [t]
    (let [root (str (fs/create-temp-dir {:prefix "kept-run-root"}))]
      (with-redefs [core/nido-root (constantly root)]
        (binding [launch/*recorder* committed]
          (try (t) (finally (try (fs/delete-tree root) (catch Exception _ nil)))))))))

(defn- operator [] (enclosure/make {:kind :operator :id "operator:clutch"} :operator {}))

(defn- tmp-log [] (str (fs/path (fs/create-temp-dir {:prefix "kept-run"}) "out.log")))

(defn- await-exit [log label]
  (let [deadline (+ (System/currentTimeMillis) 20000)]
    (loop []
      (let [o (kept-run/outcome log label)]
        (if (or (:exit o) (> (System/currentTimeMillis) deadline)) o (do (Thread/sleep 50) (recur)))))))

(defn- start! [m] (kept-run/start! (assoc m :enclosure (operator))))

(deftest a-kept-run-records-its-exit-under-its-label
  (let [log  (tmp-log)
        proc (start! {:argv ["sh" "-c" "echo one; printf two; exit 3"] :dir (str (fs/parent log))
                      :log log :label "update"})]
    (is (= 3 @(:settled proc)))
    (let [o (await-exit log "update")]
      (is (= ["one" "two" "update exited · 3"] (:lines o)) "the exit line on a line of its own")
      (is (= 3 (:exit o)))
      (is (false? (:running o))))
    (is (nil? (:exit (kept-run/outcome log "publish"))) "another label's exit line is not this one's")))

(deftest a-kept-run-runs-in-its-directory-with-its-environment
  (let [log  (tmp-log)
        dir  (str (fs/parent log))
        proc (start! {:argv ["sh" "-c" "pwd; echo $KEPT_X"] :dir dir :log log :label "x"
                      :env {"KEPT_X" "here"}})]
    @(:settled proc)
    (is (= [(str (fs/canonicalize dir)) "here" "x exited · 0"] (:lines (kept-run/outcome log "x"))))))

(deftest a-kept-run-reads-running-only-while-its-process-runs
  (let [log  (tmp-log)
        proc (start! {:argv ["sh" "-c" "sleep 30"] :dir (str (fs/parent log)) :log log :label "update"})]
    (try
      (Thread/sleep 300)
      (is (true? (:running (kept-run/outcome log "update"))))
      (testing "a run killed outright leaves no exit line, and reads neither running nor exited"
        (let [h (.orElse (java.lang.ProcessHandle/of (:pid proc)) nil)]
          (doseq [^java.lang.ProcessHandle d (cons h (iterator-seq (.iterator (.descendants h))))]
            (.destroyForcibly d)))
        (deref (:settled proc) 10000 nil)
        (let [o (kept-run/outcome log "update")]
          (is (nil? (:exit o)))
          (is (false? (:running o)))))
      (finally (enclosure/end! launch/call! (:enclosure proc))))))

(deftest a-command-that-cannot-start-records-an-exit-of-minus-one
  (testing "the Owner is not durable: nothing starts, and the refusal is kept"
    (let [log (tmp-log)]
      (binding [launch/*recorder* {:owner (fn [_] {:recorded :refused :reason :owner-not-held})}]
        (is (nil? (start! {:argv ["true"] :dir (str (fs/parent log)) :log log :label "update"})))
        (is (= -1 (:exit (kept-run/outcome log "update"))) (slurp log)))))
  (testing "the program cannot be found"
    (let [log  (tmp-log)
          proc (start! {:argv ["nido-no-such-program"] :dir (str (fs/parent log)) :log log :label "update"})]
      @(:settled proc)
      (is (= -1 (:exit (kept-run/outcome log "update"))) (slurp log)))))

(deftest a-pruned-files-process-record-is-forgotten-at-the-next-start
  (let [log (tmp-log)
        dir (str (fs/parent log))]
    @(:settled (start! {:argv ["true"] :dir dir :log log :label "x"}))
    (is (= 1 (count (fs/glob dir ".*.pid"))))
    (fs/delete log)
    (let [next (str (fs/path dir "next.log"))]
      @(:settled (start! {:argv ["true"] :dir dir :log next :label "x"}))
      (is (= [".next.log.pid"] (mapv #(str (fs/file-name %)) (fs/glob dir ".*.pid")))))))
