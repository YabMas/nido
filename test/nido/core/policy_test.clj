(ns nido.core.policy-test
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.core.policy :as policy]))

(deftest a-path-the-table-does-not-hold-throws
  (is (= 8 (policy/of [:watch :max-open])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no policy at" (policy/of [:watch :max-opne]))))

(deftest a-backoff-doubles-from-its-base-to-its-ceiling
  (let [b {:base-ms 100 :max-ms 1000 :max-doublings 10}]
    (is (= [100 100 200 400 800 1000 1000] (mapv #(policy/backoff-ms b %) [0 1 2 3 4 5 50])))
    (is (= 200 (policy/backoff-ms {:base-ms 100 :max-ms 10000 :max-doublings 1} 9))
        "the doublings stop at their cap")))

(deftest the-rules-read-their-bounds-from-the-table
  (testing "a workstream's watches"
    (is (= (policy/of [:watch :max-open]) d/max-watches))
    (is (= (policy/of [:watch :max-lapse-ms]) d/max-lapse-ms)))
  (testing "the conductor's exhaustion backoff"
    (is (= (* 30 1000) (d/exhaustion-backoff-ms 1)))
    (is (= (* 15 60 1000) (d/exhaustion-backoff-ms 12)))))
