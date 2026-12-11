(ns sim.store
  "The run store.")

(defn- keep? [r] (some? (:id r)))
(defn- normalize [r] (assoc r :status (or (:status r) :new)))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]}
  runs
  "Every run the store keeps."
  [db]
  (filter keep? (:runs db)))

(defn ^{:malli/schema [:=> [:cat :map :map] :map]}
  add
  "Add a run."
  [db r]
  (update db :runs conj (normalize r)))

(defn size [db] (count (:runs db)))
