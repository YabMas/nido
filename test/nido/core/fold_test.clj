(ns nido.core.fold-test
  (:require [clojure.test :refer [deftest is]]
            [nido.core.fold :as fold]))

(deftest a-family-a-newer-release-recorded-folds-to-nothing
  ;; A release rolled back to replays every row of the log a newer one wrote to: a family it does
  ;; not know must fold to no event rather than stop the core from opening.
  (is (= [] (fold/row-events {:f :a-family-from-a-newer-release :ws "s" :tx 1 :i 0 :x 1})))
  (let [acc (fold/apply-row nil {:f :a-family-from-a-newer-release :ws "s" :tx 1 :i 0})]
    (is (= [] (:events acc)) "and a row of it changes nothing the stream holds")))

(deftest the-facts-the-readings-need-fold-back-to-the-events-that-recorded-them
  (is (= [{:event :recipe-bound :qa :browser :landing :push-main :by :backfill}]
         (fold/row-events {:f :recipe-bound :ws "p/w" :tx 1 :i 0 :qa :browser :landing :push-main :by :backfill})))
  (is (= [{:event :recipe-bound :landing :pr-auto :by :opened}]
         (fold/row-events {:f :recipe-bound :ws "p/w" :tx 1 :i 0 :landing :pr-auto :by :opened}))
      "a binding declaring no QA keeps none")
  (is (= [{:event :running-release-recorded :release "r1"}]
         (fold/row-events {:f :running-release :ws "core:release" :tx 1 :i 0 :release "r1"})))
  (is (= [{:event :session-named :unit "u" :name "feat"}]
         (fold/row-events {:f :session-name :ws "p/w" :tx 1 :i 0 :unit "u" :name "feat"}))))
