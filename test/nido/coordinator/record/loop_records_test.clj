(ns nido.coordinator.record.loop-records-test
  "A review loop's stream, reached through the Record band: opened naming its workstream, its
   events appended in order by the one process that writes them, ended, listed, and a loop from
   before streams imported once."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.record.records :as records]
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

(deftest an-old-loop-is-imported-once
  (is (= :imported (records/import-loop! :nido "design-loop-9" {:kind :design-round :target {:seq 3}}
                                         [{:kind :round-finished :n 1}] :converged "t9")))
  (is (= :present (records/import-loop! :nido "design-loop-9" {:kind :design-round :target {:seq 3}}
                                        [{:kind :round-finished :n 1}] :converged "t9")))
  (let [k (records/loop-key :nido "design-loop-9")]
    (is (= [1] (map :n (records/loop-records k))))
    (is (nil? (get-in (records/loop-of k) [:loop :ws])))
    (is (true? (get-in (records/loop-of k) [:loop :imported?])))))
