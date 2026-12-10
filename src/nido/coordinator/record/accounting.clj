(ns nido.coordinator.record.accounting
  "The core's AccountingRows as facts a reader of spend and of the machine reads (the factory
   design, ws-20261205-0d3cbd): one row per Job that ended, one per Session down and one per
   operator day, each with the stream it was recorded on, when it ended and, for a review loop's
   Job, the terminal status its loop ended with [accounting-is-the-read].

   HIDES that the rows are read through core-client from the core's store, that a loop's status is
   read from its own stream at read time — never kept on the row, since the row is folded before
   its loop ends — and how a row's owner chain names the workstream it was for. A reader gets facts
   and their sums, never a store."
  (:require [clojure.string :as str]
            [nido.core.client :as client]
            [nido.core.job :as job]
            [nido.coordinator.record.records :as records]))

(defn- loop-statuses
  "The terminal status of each loop a review row of `rows` names, by [project loop]: absent for a
   loop that runs still or that could not be read."
  [rows]
  (into {}
        (for [[p lp] (distinct (keep (fn [r] (when-let [l (get-in r [:review :loop])]
                                               (when-let [p (client/key-project (:ws r))] [p l])))
                                     rows))
              :let [st (try (:status (records/loop-of (records/loop-key p lp))) (catch Exception _ nil))]
              :when (and (keyword? st) (not= :running st))]
          [[p lp] st])))

(defn ^{:malli/schema [:=> [:cat :int :int]
                       [:or [:map {:closed true} [:rows [:vector :RowFact]]]
                        [:map {:closed true} [:unreadable :string]]]]}
  rows
  "Every AccountingRow of a Job, a Session or an operator day that ended in [from, to), oldest
   first, each as {:ws <its stream's key> :ended-at <ms> :row <the row>} — a review loop's Job's
   with :loop-status, the status its loop ended with, once it has — or why they could not be read."
  [from to]
  (let [r (client/accounting from to)]
    (cond
      (client/unavailable? r) {:unreadable (str "the core did not answer: " (get-in r [:unavailable :message]))}
      (:error r)              {:unreadable (str "the core refused the read: " (pr-str (:error r)))}
      :else (let [rs (:rows r)
                  st (loop-statuses rs)]
              {:rows (mapv (fn [x] (let [ws (str (:ws x))
                                         s  (get st [(client/key-project ws) (get-in x [:review :loop])])]
                                     (cond-> {:ws ws :ended-at (long (or (:ended-at x) 0))
                                              :row (dissoc x :ws :ended-at)}
                                       s (assoc :loop-status s))))
                           rs)}))))

(defn- enclosure-fact
  "What the core records of an Enclosure, as an EnclosureFact: a Session's where its Job's nearest
   Owner is that Session — a session service's Enclosure is made for the Session — else its Job's."
  [{:keys [job type owners]}]
  (let [[o] owners]
    (if (= :session (:kind o))
      {:class :session :owners (vec owners) :of {:session (:id o)}}
      {:class :job :owners (vec owners) :of {:job job :type type}})))

(defn ^{:malli/schema [:=> [:cat :int :int]
                       [:or [:map {:closed true} [:enclosures [:map-of :string :EnclosureFact]]]
                        [:map {:closed true} [:unreadable :string]]]]}
  enclosures
  "Every Enclosure the core records as live now or ended in [from, to), by its id — the unit name
   Metrology records its usage under — or why they could not be read. The core records an
   Enclosure where an Attempt ran in it, so a Job's and a Session's service's are here; the
   operator's, in which no Attempt runs, is not."
  [from to]
  (let [r (client/enclosures from to)]
    (cond
      (client/unavailable? r) {:unreadable (str "the core did not answer: " (get-in r [:unavailable :message]))}
      (:error r)              {:unreadable (str "the core refused the read: " (pr-str (:error r)))}
      :else {:enclosures (into {} (for [e (:enclosures r) :when (string? (:enclosure e))]
                                    [(:enclosure e) (enclosure-fact e)]))})))

(defn ^{:malli/schema [:=> [:cat :any :string] :string]}
  session-key
  "The id the core records the Session of runtime `instance-id` of `project` under — what an
   EnclosureFact of that Session names."
  [project instance-id]
  (client/session-key project instance-id))

(defn ^{:malli/schema [:=> [:cat :RowFact] [:maybe :string]]}
  project-of
  "The project a row fact was for: the project its stream's key names; nil for the operator's."
  [{:keys [ws]}]
  (client/key-project ws))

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
   are (an operator day is neither, and adds its tokens alone), their terminal outcomes, Attempts,
   queue, starved, held and running milliseconds and tokens summed, and the largest peak memory any measured — :partial where any row's usage was read only
   in part or not at all, since a missing measurement is never read as 0."
  [facts]
  (reduce (fn [acc {:keys [row]}]
            (let [peak (get-in row [:usage :mem-peak])
                  mem  (or peak (get-in row [:usage :mem-bytes]))]
              (-> acc
                  (cond-> (not= :operator (:type row)) (update (if (= :session (:type row)) :sessions :jobs) inc))
                  (cond-> (:outcome row) (update-in [:outcomes (:outcome row)] (fnil inc 0)))
                  (update :attempts + (long (or (:attempts row) 0)))
                  (update :queue-ms + (long (or (:queue-ms row) 0)))
                  (update :starved-ms + (long (or (:starved-ms row) 0)))
                  (update :held-ms + (long (or (:held-ms row) 0)))
                  (update :running-ms + (long (or (:running-ms row) 0)))
                  (update :tokens add-tokens (job/row-tokens row))
                  (update :mem-peak (fn [m] (let [v (:value mem)] (if (int? v) (max (or m 0) v) m))))
                  (update :partial #(or % (nil? peak) (boolean (:partial peak)))))))
          {:jobs 0 :sessions 0 :outcomes {} :attempts 0 :queue-ms 0 :starved-ms 0 :held-ms 0
           :running-ms 0 :tokens {} :mem-peak nil :partial false}
          facts))

(defn ^{:malli/schema [:=> [:cat :int :int]
                       [:or [:map {:closed true} [:conversations [:set :string]]]
                        [:map {:closed true} [:unreadable :string]]]]}
  job-conversations
  "The conversations the AccountingRows of Jobs that ended in [from, to) name — each one counted
   on its own Job's row — or why they could not be read. A reader metering a Session's chat or an
   operator day from the transcripts of a directory leaves these out, so a headless Job run in
   that directory is not counted again as a person's [tokens-only-from-the-store]."
  [from to]
  (let [r (rows from to)]
    (if (:unreadable r)
      r
      {:conversations (into #{}
                            (comp (map :row)
                                  (remove #(#{:session :operator} (:type %)))
                                  (mapcat (comp keys :conversations))
                                  (map str))
                            (:rows r))})))
