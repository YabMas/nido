(ns tasks.nido-design-readings-test
  (:require [clojure.test :refer [deftest is testing]]
            [tasks.nido-design :as d]))

(defn- r [at fukan ms & {:as more}]
  (merge {:at at :project "nido" :verb "liveness" :fukan fukan :src 1 :scope :whole :remembered false :exit 0 :ms ms
          :phases {:build 3000 :reading 4000 :total (- ms 4000)}}
         more))

(deftest a-row-per-fukan-and-a-call-out-when-the-pin-got-slower
  (let [old  (for [i (range 3)] (r i "aaaaaaaaaaaaaaaa" 10000))
        new  (for [i (range 3)] (r (+ 10 i) "bbbbbbbbbbbbbbbb" 14000))
        {:keys [rows slower]} (d/readings-summary (vec (concat old new [(r 20 "bbbbbbbbbbbbbbbb" 0 :remembered true)])))]
    (is (= ["aaaaaaaaaaaa" "bbbbbbbbbbbb"] (map :fukan rows)) "oldest fukan first, its commit cut short")
    (is (= [3 4] (map :n rows)))
    (is (= [0 1] (map :remembered rows)))
    (is (= [10000 14000] (map :p50 rows)) "a remembered reading is no run")
    (is (= [4000 4000] (map :outside rows)) "the wall clock fukan's own phases do not account for")
    (is (= [{:project "nido" :verb "liveness" :scope :whole
             :was "aaaaaaaaaaaa" :was-p50 10000 :now "bbbbbbbbbbbb" :now-p50 14000}]
           slower))
    (testing "too few readings, or within the margin, is no call-out"
      (is (empty? (:slower (d/readings-summary (vec (concat old (take 2 new)))))))
      (is (empty? (:slower (d/readings-summary
                            (vec (concat old (for [i (range 3)] (r (+ 10 i) "cccccccccccccccc" 12000)))))))))
    (testing "a reading over the change's files is not compared with one over the whole tree"
      (let [part (for [i (range 3)] (r (+ 10 i) "bbbbbbbbbbbbbbbb" 14000 :scope :part))]
        (is (empty? (:slower (d/readings-summary (vec (concat old part))))))))
    (testing "a newer fukan with too few readings silences the call-out about the one before it"
      (let [newest [(r 30 "cccccccccccccccc" 9000)]]
        (is (empty? (:slower (d/readings-summary (vec (concat old new newest))))))))
    (testing "a pin restored to an earlier fukan makes that fukan the newest again"
      (let [back [(r 30 "aaaaaaaaaaaaaaaa" 10000)]
            {:keys [rows slower]} (d/readings-summary (vec (concat old new back)))]
        (is (= ["bbbbbbbbbbbb" "aaaaaaaaaaaa"] (map :fukan rows)))
        (is (empty? slower) "the abandoned fukan is not called slower")))
    (testing "requests that never ran, or ran out of budget, are not runs to compare"
      (let [one     [(r 30 "dddddddddddddddd" 20000)]
            waited  (for [i (range 2)] {:at (+ 31 i) :project "nido" :verb "liveness" :fukan "dddddddddddddddd"
                                         :src 1 :scope :whole :remembered false :timeout true :unrun :slot})
            {:keys [rows slower]} (d/readings-summary (vec (concat old new one waited)))]
        (is (empty? slower) "one run and two that never started are not three runs")
        (is (= [1 2] ((juxt :ran :timeouts) (last rows))))))
    (testing "Jobs that never started exited -1 but ran nothing: no call-out from them"
      (let [refused (for [i (range 3)] {:at (+ 30 i) :project "nido" :verb "liveness" :fukan "eeeeeeeeeeeeeeee"
                                         :src 1 :scope :whole :remembered false :ms 30000 :exit -1 :unrun :start})
            {:keys [rows slower]} (d/readings-summary (vec (concat old new refused)))]
        (is (empty? slower))
        (is (zero? (:ran (last rows))))))
    (testing "a Job that never started is no run, however it was logged"
      (let [refused (for [i (range 3)] (r (+ 40 i) "eeeeeeeeeeeeeeee" 20000 :exit -1))]
        (is (empty? (:slower (d/readings-summary (vec (concat old refused))))))))))
