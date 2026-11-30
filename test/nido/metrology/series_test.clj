(ns nido.metrology.series-test
  "window-stats, rates and spikes against series whose answers are worked out in advance."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.metrology.series :as sut]))

(defn- close? [a b] (< (Math/abs (- (double a) (double b))) 1e-9))

(deftest window-stats-over-raw-points
  ;; 1..20 shuffled: p50 at rank 9.5 → 10.5; p95 at rank 18.05 → 19.05; max 20; last as given.
  (let [vs [7 3 20 1 15 9 2 18 11 4 6 13 19 5 8 17 10 12 16 14]
        r (sut/window-stats vs)]
    (is (= 20 (:n r)))
    (is (= :points (:over r)))
    (is (close? 10.5 (:p50 r)))
    (is (close? 19.05 (:p95 r)))
    (is (close? 20 (:max r)))
    (is (close? 14 (:last r)) "the newest value, not the largest"))
  (is (= {:n 0 :over :points} (sut/window-stats []))))

(deftest window-stats-over-a-coarse-tiers-buckets
  ;; Bucket means 2.5, 5, 3 → p50 3; p95 at rank 1.9 of [2.5 3 5] → 3 + 0.9·2 = 4.8; the max is
  ;; the largest bucket maximum (9), not the largest mean; last is the newest bucket's last.
  (let [r (sut/window-stats [{:min 1 :max 4 :sum 10 :count 4 :last 4}
                             {:min 2 :max 9 :sum 20 :count 4 :last 9}
                             {:min 0 :max 3 :sum 6 :count 2 :last 1}])]
    (is (= :buckets (:over r)) "labelled as bucket aggregates, never as raw")
    (is (= 3 (:n r)))
    (is (close? 3.0 (:p50 r)))
    (is (close? 4.8 (:p95 r)))
    (is (close? 9 (:max r)))
    (is (close? 1 (:last r)))))

(deftest rates-of-a-counter-with-a-reset
  (let [r (sut/rates [{:t 0 :v 100} {:t 10000 :v 150} {:t 20000 :v 150} {:t 30000 :v 30}
                      {:t 30000 :v 40} {:t 32000 :v 50}])]
    (is (= [10000 20000 30000 32000] (map :t r)) "none for points sharing a time")
    (is (close? 5.0 (:rate (nth r 0))) "50 over 10 s")
    (is (close? 0.0 (:rate (nth r 1))))
    (is (close? 3.0 (:rate (nth r 2))) "a decrease is a reset: 30 counted from 0 over 10 s")
    (is (close? 5.0 (:rate (nth r 3))))
    (is (every? #(>= (:rate %) 0) r) "never negative")))

(defn- series [vs] (vec (map-indexed (fn [i v] {:t (* 1000 i) :v v}) vs)))

(deftest spikes-against-the-median-and-mad
  (testing "a nonzero MAD: window [10 11 9 10 12], median 10, MAD 1, threshold 3·1.4826 = 4.4478"
    (is (= [5000] (map :t (sut/spikes (series [10 11 9 10 12 30 10]) 5))) "30 is flagged, 10 after it is not")
    (is (= [] (sut/spikes (series [10 11 9 10 12 14]) 5)) "14 lies 4 from the median: within")
    (is (= [5000] (map :t (sut/spikes (series [10 11 9 10 12 15]) 5))) "15 lies 5 from it: beyond")
    (let [[p] (sut/spikes (series [10 11 9 10 12 30]) 5)]
      (is (close? 10 (:median p)))
      (is (close? 4.4478 (:threshold p)))))
  (testing "a zero-MAD window: [5 5 5 6 5], MAD 0, mean deviation 0.2, threshold 3·1.2533·0.2 = 0.75198"
    (is (= [5000] (map :t (sut/spikes (series [5 5 5 6 5 6]) 5))) "1 away: flagged")
    (is (= [] (sut/spikes (series [5 5 5 6 5 5.5]) 5)) "0.5 away: within")
    (is (close? 0.75198 (:threshold (first (sut/spikes (series [5 5 5 6 5 6]) 5))))))
  (testing "a constant window — median and both deviations 0, zeros among them"
    (is (= [6000] (map :t (sut/spikes (series [0 0 0 0 0 0 0.001]) 5)))
        "a zero equal to the window's is not flagged; anything else is")
    (is (= [] (sut/spikes (series [7 7 7 7 7 7]) 5)))
    (is (= [5000] (map :t (sut/spikes (series [7 7 7 7 7 6.9]) 5)))))
  (is (= [] (sut/spikes (series [1 100]) 5)) "no point without a full trailing window"))
