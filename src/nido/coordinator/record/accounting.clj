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
            [malli.core :as m]
            [nido.core.client :as client]
            [nido.core.job :as job]
            [nido.coordinator.record.records :as records]))

(def ^:private Owner
  [:map {:closed true}
   [:kind [:enum :workstream :unit-of-work :job :session :operator]] [:id :string]])

(def ^:private Tokens [:map-of :string [:map-of :keyword :int]])

(def ^:private Usage
  [:map-of :keyword [:map [:value [:maybe :int]] [:partial :boolean]]])

(def ^:private answered-entries
  "What the core answers beside every row: the stream it was recorded on and when it ended."
  [[:ws :string] [:ended-at :int]])

(def ^:private spent-entries
  "What a Job's row and a Session's both say of what they spent."
  [[:owners [:vector Owner]]
   [:conversations {:optional true} [:map-of :string Tokens]]
   [:tokens {:optional true} Tokens]
   [:outcome [:enum :succeeded :failed :aborted :cancelled]]
   [:requests [:vector [:map {:closed true} [:resource :string] [:amount :int]
                        [:kind {:optional true} :keyword] [:cap-bytes {:optional true} :int]
                        [:declared? {:optional true} :boolean]]]]
   [:queue-ms :int] [:starved-ms :int] [:held-ms :int] [:running-ms :int] [:attempts :int]
   [:usage Usage]])

(defn- closed [& entries] (into [:map {:closed true}] cat entries))

(def ^:private Row
  "An AccountingRow as the core answers it — the three alternatives core-job folds, told apart by
   :type, each whole and closed — with its stream and end."
  [:multi {:dispatch #(get #{:session :operator} (:type %) :job)}
   [:job (closed answered-entries
                 [[:job :string] [:type :keyword]
                  [:enclosures {:optional true} [:vector :string]]
                  [:trigger {:optional true} :string]
                  [:review {:optional true}
                   [:map {:closed true} [:loop :string] [:round :int] [:role :keyword]
                    [:attempt [:enum :first :retry :relaunch :stand-in]]]]
                  [:stage {:optional true} :keyword]]
                 spent-entries)]
   [:session (closed answered-entries [[:session :string] [:type [:= :session]] [:unread {:optional true} :string]] spent-entries)]
   [:operator (closed answered-entries
                      [[:operator :string] [:day :string] [:type [:= :operator]]
                       [:owners [:vector Owner]] [:conversations [:map-of :string Tokens]]
                       [:usage Usage]])]])

(def ^:private Enclosure
  "An Enclosure as the core answers it: its id, its Job's stream, JobType and owner chain, and when
   that Job ended — absent while it is live."
  [:map {:closed true}
   [:enclosure :string] [:ws :string] [:job :string] [:type :keyword] [:owners [:vector Owner]]
   [:ended-at {:optional true} :int]])

(def ^:private flaws
  "What a value that does not parse is said to lack, by the part of it that does not."
  {:ws        "its stream is not named"
   :ended-at  "its end is not an integer time"
   :type      "it names no JobType"
   :job       "it names no Job"
   :session   "it names no Session"
   :operator  "it names no operator"
   :day       "it names no day"
   :enclosure "it has no id"
   :owners    "its owner chain does not read"
   :outcome   "it names no terminal outcome"
   :usage     "its usage does not read"})

(defn- flaw-in
  "A function of a value: why it is none of `schema`'s, by the first part of it that does not parse,
   or nil where it is one."
  [schema]
  (let [valid?  (m/validator schema)
        explain (m/explainer schema)]
    (fn [x]
      (when-not (valid? x)
        (let [{[part] :in :keys [type]} (first (:errors (explain x)))]
          (if (= :malli.core/extra-key type)
            (str "it carries " (pr-str part) ", which none of its kind does")
            (or (flaws part) (str "its " (if (keyword? part) (name part) "shape") " does not read"))))))))

(def ^:private row-flaw (flaw-in Row))
(def ^:private enclosure-flaw (flaw-in Enclosure))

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
