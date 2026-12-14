(ns nido.test.reviews
  "A finished implementation review, recorded as `bb nido:review:loop` records one — for a test that
   needs a workstream reviewed without running a review."
  (:require [nido.coordinator.record.drain :as drain]
            [nido.coordinator.record.standing :as standing]
            [nido.coordinator.record.workstream :as ws]))

(defn review!
  "Append a :review with `status` to `ws-id`, citing — as the verb does — a drain slice's batch as
   it holds it now, else the governing design, else nothing. The append's answer."
  [project ws-id status]
  (let [w      (ws/read-ws project ws-id)
        batch  (when (drain/slice? w)
                 (let [d (ws/read-ws project (drain/drain-of w))
                       n (:plan (drain/slice-birth w))]
                   {:plan n :instances (drain/batch-held d (first (filter #(= n (:seq %)) (drain/plans d))))}))
        design (when-not batch (standing/governing-design project ws-id))]
    (ws/append-entry! project ws-id {:kind :review}
                      (pr-str (cond-> {:format :fabric-review :status status :base "abc" :rounds 1
                                       :at-stake [] :live [] :unaccounted [] :agent [] :fixer []
                                       :person [] :judged 0 :dropped 0}
                                batch  (assoc :batch batch)
                                design (assoc :design {:seq (:seq design)}))))))
