(ns nido.coordinator.record.accounting
  "The core's AccountingRows as facts a reader of spend and of the machine reads (the factory
   design, ws-20261205-0d3cbd): one row per Job that ended, one per Session down and one per
   operator day, each with the stream it was recorded on, when it ended and, for a review loop's
   Job, the terminal status its loop ended with [accounting-is-the-read].

   Here is where what the core answered becomes trusted: every row and Enclosure is parsed, one that
   does not parse is left out and listed with why, and a reader parses none again.

   HIDES that the rows are read through core-client from the core's store, that a loop's status is
   read from its own stream at read time — never kept on the row, since the row is folded before
   its loop ends — and how a row's owner chain names the workstream it was for. A reader gets facts
   and their sums, never a store."
  (:require [clojure.string :as str]
            [nido.core.client :as client]
            [nido.core.job :as job]
            [nido.coordinator.record.records :as records]))

(defn- figures-ok?
  "Whether `m` is a map each of whose values is a usage figure: {:value <int or nil> :partial
   <boolean>}."
  [m]
  (and (map? m) (every? #(and (map? %) (or (nil? (:value %)) (int? (:value %))) (boolean? (:partial %))) (vals m))))

(defn- tokens-ok? [m]
  (and (map? m) (every? string? (keys m)) (every? #(and (map? %) (every? int? (vals %))) (vals m))))

(defn- owners-ok? [os]
  (and (sequential? os) (every? #(and (keyword? (:kind %)) (string? (:id %))) os)))

(defn- row-flaw
  "Why `x`, a row as the core answered it, is no AccountingRow with its stream and end — nil where
   it is one. A part a row may lack is judged only where it is there."
  [{:keys [ws ended-at type owners conversations tokens usage outcome requests review] :as x}]
  (let [job? (not (contains? #{:session :operator} type))
        in?  (fn [k ok?] (or (not (contains? x k)) (ok? (get x k))))]
    (cond
      (not (string? ws))              "its stream is not named"
      (not (int? ended-at))           "its end is not an integer time"
      (not (keyword? type))           "its type is not a JobType, :session or :operator"
      (not (string? (get x (if job? :job type)))) "it names no Job, Session or operator"
      (not (owners-ok? owners))       "its owner chain does not read"
      (not (and (in? :conversations #(and (map? %) (every? string? (keys %)) (every? tokens-ok? (vals %))))
                (in? :tokens tokens-ok?)
                (or conversations tokens)))
      "its tokens do not read"
      (not (figures-ok? usage))       "its usage does not read"
      (= :operator type)              (when-not (string? (:day x)) "an operator row that names no day")
      (not (keyword? outcome))        "it names no outcome"
      (not (and (sequential? requests) (every? map? requests))) "its requests do not read"
      (not (every? #(int? (get x %)) [:queue-ms :starved-ms :held-ms :running-ms :attempts]))
      "one of its times, or its count of Attempts, is not an integer"
      (not (and (in? :trigger string?) (in? :stage keyword?)
                (in? :enclosures #(and (sequential? %) (every? string? %)))))
      "its trigger, stage or Enclosures do not read"
      (not (in? :review #(and (string? (:loop %)) (int? (:round %)) (keyword? (:role %)) (keyword? (:attempt %)))))
      "the review loop it names does not read")))

(defn- enclosure-flaw
  "Why `e`, an Enclosure as the core answered it, names no unit or not whose it is — nil where it
   does."
  [{:keys [enclosure job type owners]}]
  (cond
    (not (string? enclosure))                   "it has no id"
    (not (and (string? job) (keyword? type)))   "it names no Job with its JobType"
    (not (owners-ok? owners))                   "its owner chain does not read"))

(defn- parsed
  "`xs` split into {:ok [..] :malformed [{:source :why} ..]}: those `flaw` finds nothing against, and
   for each other its name (`named`) and the flaw."
  [flaw named xs]
  (reduce (fn [acc x]
            (if-let [why (if (map? x) (flaw x) "it is not a map")]
              (update acc :malformed conj {:source (named x) :why why})
              (update acc :ok conj x)))
          {:ok [] :malformed []}
          xs))

(defn- row-name [x]
  (str "accounting row " (or (when (map? x) (some x [:job :session :operator])) "?")
       (when-let [ws (and (map? x) (:ws x))] (str " of " ws))))

(defn- enclosure-name [e]
  (str "enclosure " (or (when (map? e) (or (:enclosure e) (:job e))) "?")))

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
                       [:or [:map {:closed true} [:rows [:vector :RowFact]]
                             [:malformed {:optional true} [:vector :Malformed]]]
                        [:map {:closed true} [:unreadable :string]]]]}
  rows
  "Every AccountingRow of a Job, a Session or an operator day that ended in [from, to), oldest
   first, each as {:ws <its stream's key> :ended-at <ms> :row <the row>} — a review loop's Job's
   with :loop-status, the status its loop ended with, once it has — or why they could not be read.
   A row that does not parse is left out and listed in :malformed, there where any is."
  [from to]
  (let [r (client/accounting from to)]
    (cond
      (client/unavailable? r) {:unreadable (str "the core did not answer: " (get-in r [:unavailable :message]))}
      (:error r)              {:unreadable (str "the core refused the read: " (pr-str (:error r)))}
      :else (let [{rs :ok :keys [malformed]} (parsed row-flaw row-name (:rows r))
                  st (loop-statuses rs)]
              (cond-> {:rows (mapv (fn [{:keys [ws ended-at] :as x}]
                                     (let [s (get st [(client/key-project ws) (get-in x [:review :loop])])]
                                       (cond-> {:ws ws :ended-at ended-at :row (dissoc x :ws :ended-at)}
                                         s (assoc :loop-status s))))
                                   rs)}
                (seq malformed) (assoc :malformed malformed))))))

(defn- enclosure-fact
  "What the core records of an Enclosure, as an EnclosureFact: a Session's where its Job's nearest
   Owner is that Session — a session service's Enclosure is made for the Session — else its Job's."
  [{:keys [job type owners]}]
  (let [[o] owners]
    (if (= :session (:kind o))
      {:class :session :owners (vec owners) :of {:session (:id o)}}
      {:class :job :owners (vec owners) :of {:job job :type type}})))

(defn ^{:malli/schema [:=> [:cat :int :int]
                       [:or [:map {:closed true} [:enclosures [:map-of :string :EnclosureFact]]
                             [:malformed {:optional true} [:vector :Malformed]]]
                        [:map {:closed true} [:unreadable :string]]]]}
  enclosures
  "Every Enclosure the core records as live now or ended in [from, to), by its id — the unit name
   Metrology records its usage under — or why they could not be read. The core records an
   Enclosure where an Attempt ran in it, so a Job's and a Session's service's are here; the
   operator's, in which no Attempt runs, is not. One that does not parse is left out and listed in
   :malformed, there where any is."
  [from to]
  (let [r (client/enclosures from to)]
    (cond
      (client/unavailable? r) {:unreadable (str "the core did not answer: " (get-in r [:unavailable :message]))}
      (:error r)              {:unreadable (str "the core refused the read: " (pr-str (:error r)))}
      :else (let [{:keys [ok malformed]} (parsed enclosure-flaw enclosure-name (:enclosures r))]
              (cond-> {:enclosures (into {} (map (juxt :enclosure enclosure-fact)) ok)}
                (seq malformed) (assoc :malformed malformed))))))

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
