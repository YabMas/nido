(ns nido.coordinator.record.loop-records-test
  "A review loop's stream, reached through the Record band: opened naming its workstream, its
   events appended in order by the one process that writes them, ended, listed, and a loop from
   before streams imported once."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.record.records :as records]
   [nido.core.client :as client]
   [nido.platform.core :as core]))

(use-fixtures :each
  (fn [f]
    (let [tmp (str (fs/create-temp-dir {:prefix "nido-loop-records"}))]
      (try (with-redefs [core/nido-root (constantly tmp)] (f))
           (finally (fs/delete-tree tmp))))))

(deftest a-loop-stream-holds-what-its-loop-emitted-in-order
  (let [k (records/open-loop! :nido "review-1" {:ws "nido/ws-1" :kind :diff-review :target {:base "main"}
                                                :started-at "t0"})
        {:keys [append! flush! close!]} (records/loop-appender k)]
    (is (= "loop:nido/review-1" k))
    (doseq [i (range 25)] (append! {:kind :fix-progress :i i}))
    (is (true? (flush! 10000)))
    (close!)
    (is (= (range 25) (map :i (records/loop-records k))))
    (is (= (range 1 26) (map :seq (records/loop-records k))))
    (is (= [24] (map :i (records/loop-records k {:from 25}))))
    (testing "ended, it says so and admits nothing more"
      (records/end-loop! k :converged "t1")
      (records/end-loop! k :converged "t1")
      (is (= [:converged true "t1"] ((juxt :status :closed? :ended-at) (records/loop-of k)))))
    (is (= {"review-1" :converged} (update-vals (records/loops :nido) :status)))
    (is (nil? (records/loop-of (records/loop-key :nido "nope"))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (records/open-loop! :nido "review-2" {:kind :diff-review :target nil}))
        "a live loop names its workstream")))

(deftest a-loop-stream-names-the-process-its-loop-runs-in
  (let [k (records/open-loop! :nido "review-pid" {:ws "nido/ws-1" :kind :diff-review :target {:base "main"}
                                                  :started-at "t0" :pid 4242})]
    (is (= {:pid 4242 :started-at "t0"}
           (select-keys (:loop (records/loop-of k)) [:pid :started-at]))
        "a refused caller is shown the holder's process from the stream: claims carry none")))

(deftest an-old-loop-is-imported-once
  (is (= :imported (records/import-loop! :nido "design-loop-9" {:kind :design-round :target {:seq 3}}
                                         [{:kind :round-finished :n 1}] :converged "t9")))
  (is (= :present (records/import-loop! :nido "design-loop-9" {:kind :design-round :target {:seq 3}}
                                        [{:kind :round-finished :n 1}] :converged "t9")))
  (let [k (records/loop-key :nido "design-loop-9")]
    (is (= [1] (map :n (records/loop-records k))))
    (is (nil? (get-in (records/loop-of k) [:loop :ws])))
    (is (true? (get-in (records/loop-of k) [:loop :imported?])))))

(deftest a-record-whose-reply-was-lost-is-resent-under-the-key-it-was-sent-with
  (let [k     (records/open-loop! :nido "review-3" {:ws "nido/ws-1" :kind :diff-review :target {:base "main"}
                                                    :started-at "t0"})
        real  client/command!
        lost  (atom false)
        sent  (atom [])]
    (with-redefs [client/command! (fn [k' key c]
                                    (let [o (real k' key c)]
                                      (if (= :append-record (:command c))
                                        (do (swap! sent conj key)
                                            ;; Committed, and the reply lost on the way back.
                                            (if (compare-and-set! lost false true) (client/unavailable "/lost") o))
                                        o)))]
      (let [{:keys [append! flush! close!]} (records/loop-appender k)]
        (append! {:kind :fix-progress :i 0})
        (append! {:kind :fix-progress :i 1})
        (is (true? (flush! 10000)))
        (close!)))
    (is (= [0 1] (map :i (records/loop-records k)))
        "each record is committed once, though the first commit's reply was lost")
    (is (= (first @sent) (second @sent)) "the retry kept its key")
    (is (not= (first @sent) (nth @sent 2)) "and the next record has a key of its own")))

(deftest a-flush-answers-whether-every-record-was-committed-not-only-whether-the-queue-drained
  (let [k (records/open-loop! :nido "review-4" {:ws "nido/ws-1" :kind :diff-review :target {:base "main"}
                                                :started-at "t0"})
        {:keys [append! flush! close!]} (binding [*err* (java.io.StringWriter.)] (records/loop-appender k))]
    (binding [*err* (java.io.StringWriter.)]
      (append! {:kind :fix-progress :i 0})
      (append! {:i 1})                       ; refused by the core: a record names its kind
      (is (false? (flush! 10000))
          "a stream may not be ended on it: the record it skipped is missing for good"))
    (close!)))

(deftest two-writers-of-one-stream-never-share-a-records-command
  ;; A loop's worker that outlived `close!` and the settling of the loop both append: the second
  ;; read the count before the first's record landed, and sends its own record after the same seq.
  (let [k (records/open-loop! :nido "review-5" {:ws "nido/ws-1" :kind :diff-review :target {:base "main"}
                                                :started-at "t0"})]
    (records/append-loop! k [{:kind :fix-progress :i 0}])
    (let [real  client/record-count
          stale (atom true)]
      (with-redefs [client/record-count (fn [k'] (if (compare-and-set! stale true false) {:count 0} (real k')))]
        (is (true? (records/append-loop! k [{:kind :fix-progress :i 1}])))))
    (is (= [0 1] (map :i (records/loop-records k)))
        "the second record is kept, not answered with the first one's outcome")))
