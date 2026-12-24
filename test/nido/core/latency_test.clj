(ns nido.core.latency-test
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.latency :as latency]))

(deftest a-summary-is-within-an-eighth-of-the-times-counted
  (let [w (latency/window)]
    (is (nil? (latency/summary w)))
    (doseq [ms (range 1 101)] (latency/add! w (* ms 1000000)))
    (let [{:keys [n p50-ms p99-ms max-ms]} (latency/summary w)]
      (is (= 100 n))
      (doseq [[told true-ms] [[p50-ms 50] [p99-ms 99] [max-ms 100]]]
        (is (<= true-ms told (* 1.126 true-ms)))))))

(deftest every-duration-is-counted
  (let [w (latency/window)]
    (doseq [ns [0 1 7 8 9 1000 Long/MAX_VALUE]] (latency/add! w ns))
    (is (= 7 (:n (latency/summary w))))))

(deftest a-turn-forgets-what-came-before-the-last-one
  (let [w (latency/window)]
    (latency/add! w 1000000)
    (latency/turn! w)
    (latency/add! w 9000000)
    (testing "one turn on, both are held"
      (is (= 2 (:n (latency/summary w)))))
    (latency/turn! w)
    (testing "two turns on, the first is gone"
      (is (= 1 (:n (latency/summary w))))
      (is (< 8 (:p50-ms (latency/summary w)))))))
