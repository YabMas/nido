(ns nido.coordinator.view.establish
  "Each Establish workstream of a project as the Establish tab shows it: its candidate pattern,
   its state — :stress-testing, :establish-proposed, :invalidated, :established or
   :closed-unconcluded — the pending proposal the person owes a decision on, and the concluded
   outcome. Pure read model — NO WRITES.

   HIDES how the rows are gathered from the project's workstreams. It reads state through
   record-establish's establish-position — a nil position read as :stress-testing — and the
   outcome through its readings, never deriving either itself."
  (:require
   [nido.coordinator.record.establish :as establish]
   [nido.coordinator.record.workstream :as ws]))

(defn- row [project w]
  (let [state (or (establish/establish-position w) :stress-testing)]
    (cond-> {:project    (name project)
             :ws-id      (:id w)
             :candidate  (:candidate (establish/birth w))
             :state      state
             :open?      (nil? (ws/closure w))
             :created-at (:created-at w)}
      (= :establish-proposed state) (assoc :pending (establish/pending-proposal w))
      (#{:established :invalidated} state) (assoc :conclusion (establish/conclusion w)))))

(defn ^{:malli/schema [:=> [:cat :ProjectName] [:vector :map]]}
  establishes
  "Every Establish workstream of `project`, open ones first, newest first within each."
  [project]
  (->> (ws/project-records project)
       (filter establish/establish?)
       (map #(row project %))
       ;; Open before closed; within each, newest first — :created-at is an ISO instant, so its
       ;; text orders as the time does.
       (sort (fn [a b] (compare [(not (:open? a)) (str (:created-at b))]
                                [(not (:open? b)) (str (:created-at a))])))
       vec))
