(ns nido.coordinator.record.accounting
  "The core's AccountingRows as facts a reader of spend and of the machine reads (the factory
   design, ws-20261205-0d3cbd): one row per Job that ended and one per Session down, each with the
   stream it was recorded on and when it ended [accounting-is-the-read].

   HIDES that the rows are read through core-client from the core's store, and how a row's owner
   chain names the workstream it was for. A reader gets facts and their sums, never a store."
  (:require [clojure.string :as str]
            [nido.core.client :as client]))

(defn ^{:malli/schema [:=> [:cat :int :int]
                       [:or [:map {:closed true} [:rows [:vector :RowFact]]]
                        [:map {:closed true} [:unreadable :string]]]]}
  rows
  "Every AccountingRow of a Job or a Session that ended in [from, to), oldest first, each as
   {:ws <its stream's key> :ended-at <ms> :row <the row>} — or why they could not be read."
  [from to]
  (let [r (client/accounting from to)]
    (cond
      (client/unavailable? r) {:unreadable (str "the core did not answer: " (get-in r [:unavailable :message]))}
      (:error r)              {:unreadable (str "the core refused the read: " (pr-str (:error r)))}
      :else {:rows (mapv (fn [x] {:ws (str (:ws x)) :ended-at (long (or (:ended-at x) 0))
                                  :row (dissoc x :ws :ended-at)})
                         (:rows r))})))

(defn ^{:malli/schema [:=> [:cat :RowFact] [:maybe :string]]}
  workstream-of
  "The workstream a row fact was for, as \"<project>/<ws-id>\": the nearest :workstream Owner its
   owner chain names, else the stream it was recorded on where that is a workstream's; nil for a
   UnitOfWork's, a Session's or the operator's that no workstream owns."
  [{:keys [ws row]}]
  (or (some #(when (= :workstream (:kind %)) (:id %)) (:owners row))
      (when (and ws (not (re-find #"^[a-z]+:" ws)) (str/includes? ws "/")) ws)))

(defn ^{:malli/schema [:=> [:cat :RowFact] :string]}
  owner-of
  "The nearest Owner a row fact names, as \"<kind>:<id>\"."
  [{:keys [row]}]
  (let [{:keys [kind id]} (first (:owners row))]
    (if kind (str (name kind) ":" id) "none")))

(defn- add-tokens [a b] (merge-with #(merge-with + %1 %2) a b))

(defn ^{:malli/schema [:=> [:cat [:sequential :RowFact]] :Figures]}
  figures
  "What `facts`, row facts as `rows` answers them, sum to: how many Jobs and Session downs they
   are, their terminal outcomes, Attempts, queue, starved, held and running milliseconds and tokens
   summed, and the largest peak memory any measured — :partial where any row's usage was read only
   in part or not at all, since a missing measurement is never read as 0."
  [facts]
  (reduce (fn [acc {:keys [row]}]
            (let [peak (get-in row [:usage :mem-peak])
                  mem  (or peak (get-in row [:usage :mem-bytes]))]
              (-> acc
                  (update (if (= :session (:type row)) :sessions :jobs) inc)
                  (update-in [:outcomes (:outcome row)] (fnil inc 0))
                  (update :attempts + (long (or (:attempts row) 0)))
                  (update :queue-ms + (long (or (:queue-ms row) 0)))
                  (update :starved-ms + (long (or (:starved-ms row) 0)))
                  (update :held-ms + (long (or (:held-ms row) 0)))
                  (update :running-ms + (long (or (:running-ms row) 0)))
                  (update :tokens add-tokens (or (:tokens row) {}))
                  (update :mem-peak (fn [m] (let [v (:value mem)] (if (int? v) (max (or m 0) v) m))))
                  (update :partial #(or % (nil? peak) (boolean (:partial peak)))))))
          {:jobs 0 :sessions 0 :outcomes {} :attempts 0 :queue-ms 0 :starved-ms 0 :held-ms 0
           :running-ms 0 :tokens {} :mem-peak nil :partial false}
          facts))
