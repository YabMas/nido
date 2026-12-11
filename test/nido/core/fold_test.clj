(ns nido.core.fold-test
  (:require [clojure.test :refer [deftest is]]
            [nido.core.fold :as fold]))

(deftest a-family-a-newer-release-recorded-folds-to-nothing
  ;; A release rolled back to replays every row of the log a newer one wrote to: a family it does
  ;; not know must fold to no event rather than stop the core from opening.
  (is (= [] (fold/row-events {:f :a-family-from-a-newer-release :ws "s" :tx 1 :i 0 :x 1})))
  (let [acc (fold/apply-row nil {:f :a-family-from-a-newer-release :ws "s" :tx 1 :i 0})]
    (is (= [] (:events acc)) "and a row of it changes nothing the stream holds")))
