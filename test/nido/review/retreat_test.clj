;; test/nido/review/retreat_test.clj
(ns nido.review.retreat-test
  (:require
   [clojure.test :refer [deftest is]]
   [nido.review.retreat :as retreat]))

(deftest the-headline-count-is-split-by-class
  ;; Seen live (c12ee6): 7 retreats, 6 of them citations the record still made elsewhere and 1 asked
  ;; for, and the headline said '7 weakenings'.
  (let [rs (concat (repeat 6 {:what :evidence-dropped :relocated true})
                   [{:what :evidence-dropped :ordered true}])]
    (is (= {:unasked 0 :requested 1 :relocated 6 :declared 0} (retreat/classes rs)))
    (is (= "0 weakenings (1 requested, 6 relocated)" (retreat/tally (retreat/classes rs)))
        "'weakenings' names only what nobody accounts for")
    (is (= "1 weakening" (retreat/tally (retreat/classes [{:what :claim-dropped}]))))))

(deftest a-retreat-reads-as-a-line-marked-with-its-class
  (is (= "claim-dropped — c1 is no longer made [asked for]"
         (retreat/line {:what :claim-dropped :detail "c1 is no longer made" :ordered true})))
  (is (= "claim-dropped — c1 is no longer made"
         (retreat/line {:what :claim-dropped :detail "c1 is no longer made"})))
  (is (= [{:what :claim-dropped}] (retreat/unasked [{:what :claim-dropped} {:what :x :relocated true}]))))
