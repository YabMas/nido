(ns nido.coordinator.reading.relation.standing-test
  "How a design stands, as the relations hold it, against the reading asked over the whole ledger."
  (:require
   [clojure.test :refer [deftest is]]
   [nido.test.relations :as r]))

(def ^:private k "p/ws-a")

(deftest a-designs-standing-is-the-readings-whatever-is-appended
  (doseq [seed [1 2 3 4]]
    (r/call-in-world
     (fn [w]
       (r/commit! w k (r/born "p" {:qa nil :landing :push-main})
                  (r/append {:format :intent :goal "g" :done-when ["d"]})
                  (r/append r/baseline)
                  (r/append {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "ok"})
                  (r/append r/design))
       (is (= 1 (count (r/rows w :standing {:ws k}))))
       (let [seen (atom #{})]
         (r/a-walk w seed 120 #(r/an-entry %1 %2 k)
                   (fn [i]
                     (swap! seen into (map #(dissoc % :ws :design-seq)) (r/rows w :standing {:ws k}))
                     (is (= [] (r/differences w [:standing])) (str "seed " seed " at " i))))
         (is (< 2 (count @seen)) "the walk makes designs stand in more ways than one"))
       (is (empty? (r/undeclared w)))))))
