(ns nido.coordinator.view.queues
  "The factory's queues as a person reads them: every resource of the catalogue a Job holds or
   waits on, whether it is full, who holds it and for how long, who waits on it and since when, in
   the order they will be admitted; the machine's gate — its memory and its CPU — beside them; and how long each JobType
   has waited to start over a recent window, from the AccountingRows of the Jobs that ended in it.

   A pure read model over Record: it writes nothing."
  (:require [nido.coordinator.record.accounting :as accounting]
            [nido.coordinator.record.queues :as queues]))

(def ^:private window-ms
  "The window queue times are read over, ending now: one day."
  (* 24 3600 1000))

(defn- nearest-rank
  "The `q` quantile of sorted vector `xs` by nearest rank, or nil when it is empty."
  [xs q]
  (when (seq xs) (nth xs (dec (long (Math/ceil (* q (count xs))))))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:vector :map]]}
  queue-times
  "How long each JobType waited to start, over `rows` (RowFacts): {:type :jobs :p50-ms :p95-ms
   :max-ms} per JobType of a Job's row, the busiest first. A row's :queue-ms is the time its Job
   waited Pending or Starved before its first admission; a Session's or an operator day's row has
   none and is not counted."
  [rows]
  (->> rows
       (keep (fn [{:keys [row]}] (when (and (:job row) (int? (:queue-ms row))) [(:type row) (:queue-ms row)])))
       (group-by first)
       (map (fn [[t xs]] (let [ms (vec (sort (map second xs)))]
                           {:type t :jobs (count ms)
                            :p50-ms (nearest-rank ms 0.5) :p95-ms (nearest-rank ms 0.95) :max-ms (peek ms)})))
       (sort-by (juxt (comp - :jobs) (comp str :type)))
       vec))

(defn- aged
  "Queue entry `e` with how long it has been in its place at `now`: :for-ms since :since."
  [now e]
  (cond-> e (int? (:since e)) (assoc :for-ms (max 0 (- now (:since e))))))

(defn ^{:malli/schema [:=> [:cat [:vector :map] :int] [:vector :map]]}
  resources
  "`qs` (`nido.core.buffer/queues`) as read at `now`: each with :full? — its holders take its whole
   capacity, so its waiters wait on it — and every holder and waiter aged (`:for-ms`). Those with
   waiters first, then by name."
  [qs now]
  (->> qs
       (mapv (fn [{:keys [capacity held] :as q}]
               (-> q
                   (assoc :full? (boolean (and capacity held (>= held capacity))))
                   (update :holders #(mapv (partial aged now) %))
                   (update :waiting #(mapv (partial aged now) %)))))
       (sort-by (juxt (comp empty? :waiting) :resource))
       vec))

(defn- read-from
  "`read-at`'s answer from `standing`, the queues as `nido.coordinator.record.queues/now` read them."
  [now {:keys [queues unreadable gate]}]
  (let [rows (accounting/rows (- now window-ms) now)]
    (cond-> {:gate gate :window-ms window-ms}
      unreadable          (assoc :unreadable unreadable)
      queues              (assoc :resources (resources queues now))
      (:rows rows)        (assoc :queue-times (queue-times (:rows rows)))
      (:malformed rows)   (assoc :times-left-out (:malformed rows))
      (:unreadable rows)  (assoc :times-unreadable (:unreadable rows)))))

(defn ^{:malli/schema [:=> [:cat :int [:? :map]] :map]}
  read-at
  "The queues at `now` (epoch ms): {:resources :gate :queue-times :window-ms}, with :unreadable in
   place of :resources when the core could not be read, and :times-unreadable in place of
   :queue-times when its rows could not be; :times-left-out lists the rows that did not parse, where
   any did not, which :queue-times does not count. :gate is `gate`, the GateStatus the caller read,
   or, with none given, the gate's status read now."
  ([now] (read-from now (queues/now)))
  ([now gate] (read-from now (queues/now gate))))
