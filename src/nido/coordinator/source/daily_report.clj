(ns nido.coordinator.source.daily-report
  "The :daily-report source — a clutch's daily report to the mothership, a source plugin.

   The intake host of every clutch whose registry lacks the nido project runs it, once, through the
   built-in :daily-report trigger (nido.boot.intake). It emits no event: once a day it hands the
   review-loop analyses the clutch finished since its last report to phonehome as one report, and
   keeps, for each holder, the seq of the last analysis a report carried in its own source state,
   under the clutch's home. In the
   mothership a run of record-daily-report records each analysis the report carries as a
   :review-analysis record of its own, where the improvement sweep reads it as a proposal."
  (:require
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]
   [nido.platform.phonehome :as phonehome]
   [nido.platform.project :as project]
   [clojure.string :as str]))

(defn- cursor-key [project holder] (str project "/" holder))

(defn- analyses-since
  "Every :review-analysis record of the clutch's projects not yet reported, oldest first, each
   {:project :holder :seq :at :analysis}. `marks` maps each holder (`cursor-key`) to the seq of the
   last analysis a report carried from it; a holder it does not name has had none reported.

   The cursor is per holder and by the core's seq, never one instant across them: projects are read
   one after another and a record's `:at` is stamped before the core orders it, so an analysis
   appended while the others are read can carry an `:at` behind the newest one read, and a mark
   moved to that newest instant would pass over it for good. Within one holder the core assigns
   seqs in the order it commits them, and one read of a project's holders sees each holder up to
   some seq, so whatever a read did not see has a seq above that holder's cursor."
  [marks]
  (->> (for [p (map keyword (keys (project/list-projects)))
             r (records/holders p)
             a (:records r)
             :when (= :review-analysis (:kind a))
             :let [holder (str (:id r))]
             :when (> (:seq a) (get marks (cursor-key (name p) holder) 0))]
         {:project (name p) :holder holder :seq (:seq a)
          :at (str (or (:at a) (get-in r [:run :fired-at])))
          :analysis (dissoc a :seq :at :kind)})
       (sort-by :at)
       vec))

(defn- advance
  "`marks` moved past every analysis in `found`."
  [marks found]
  (reduce (fn [m {:keys [project holder seq]}]
            (update m (cursor-key project holder) (fnil max 0) seq))
          (or marks {}) found))

(defn- today [] (str (java.time.LocalDate/now)))

(defn- report-id
  "The message id of a report carrying `found`, derived from the identity of each analysis it
   carries — its project, holder and seq — so a report sent again after a crash between the send
   and the state write is the same message and phonehome absorbs it rather than handing the
   mothership a second copy, and a report carrying any other analysis is another message."
  [found]
  (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256")
                        (.getBytes (pr-str (mapv (juxt :project :holder :seq) found)) "UTF-8"))]
    (str "daily-report-" (subs (apply str (map #(format "%02x" (bit-and % 0xff)) digest)) 0 16))))

(defn ^{:malli/schema [:=> [:cat :map :any] :map]}
  poll-once!
  "One poll: when today has no report yet and analyses not yet reported (`analyses-since`), hand
   them to phonehome/send! as one :daily-report and return the state to persist with each holder's
   cursor in `:marks` moved past them; otherwise the state as it was. The batch is written to the
   source's state as `:pending`, with the id it is sent under as `:pending-id`, before it is sent,
   and a poll finding one pending sends that batch again under that id rather than one it gathers
   anew: a report re-sent after a crash between the send and the state write carries the first
   send's analyses and id, whatever finished in between — the id as it was recorded, never derived
   again. `emit-fn` is never called — this source fires nothing."
  [source-config _emit-fn]
  (let [hash  (sources/config-hash source-config)
        prior (sst/read-state hash)
        {:keys [marks reported-on pending pending-id]} prior
        base  {:type :daily-report :source-config source-config :marks marks :reported-on reported-on
               :last-polled-at (clock/now-iso) :last-poll-result :ok}
        found (or (not-empty pending)
                  (when (not= (today) reported-on) (analyses-since marks)))]
    (if (seq found)
      (let [msg-id (or (when (seq pending) pending-id) (report-id found))]
        (when-not (seq pending) (sst/write-state! hash (assoc base :pending found :pending-id msg-id)))
        (let [{:keys [id]} (phonehome/send! {:kind :daily-report :id msg-id
                                             :body (pr-str found)})]
          (merge base {:marks (advance marks found) :reported-on (today) :sent id
                       :carried (count found)})))
      base)))

(defn- daily-report-states
  "Every daily-report source state the clutch keeps, as [hash state]."
  []
  (for [h (sst/list-state-hashes)
        :let [st (sst/read-state h)]
        :when (= :daily-report (:type st))]
    [h st]))

(defn- deliver-pending!
  "State `st` with its pending batch, when it has one, handed to phonehome/send! under the id it
   was recorded with — the send poll-once! would make next — and the cursors moved past it, as that
   poll leaves them. Written back under `h` before it is answered."
  [h {:keys [pending pending-id marks] :as st}]
  (if (seq pending)
    (let [{:keys [id]} (phonehome/send! {:kind :daily-report :id pending-id :body (pr-str pending)})
          st' (-> st
                  (dissoc :pending :pending-id)
                  (assoc :marks (advance marks pending) :reported-on (today) :sent id
                         :carried (count pending)))]
      (sst/write-state! h st')
      st')
    st))

(defn ^{:malli/schema [:=> [:cat [:sequential :string]] [:vector :map]]}
  take-projects!
  "Take the cursors of `projects`' holders out of the clutch's daily-report source state, for a
   split moving those projects to another clutch: removed from each state here and answered as
   [{:source-config :marks} …], for put-marks! in a process acting for that clutch. A pending
   batch is delivered first, whole and under its id (`deliver-pending!`), so the cursors answered
   are past only analyses a report has carried: the clutch they stay in may start no daily-report
   source again — a split taking every project leaves it none — and the clutch they go to skips
   what they are past."
  [projects]
  (let [mine? (fn [k] (some #(str/starts-with? k (str % "/")) projects))]
    (vec (for [[h st0] (doall (daily-report-states))
               :let [st    (deliver-pending! h st0)
                     marks (into {} (filter (comp mine? key)) (:marks st))]
               :when (seq marks)]
           (do (sst/write-state! h (update st :marks #(into {} (remove (comp mine? key)) %)))
               {:source-config (:source-config st) :marks marks})))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] :any]}
  put-marks!
  "Add the cursors take-projects! answered to this clutch's daily-report source state for the same
   config, each holder's the later of the two, so the analyses they were moved past are not
   reported again from here."
  [taken]
  (doseq [{:keys [source-config marks]} taken
          :let [h (sources/config-hash source-config)
                st (or (sst/read-state h) {:type :daily-report :source-config source-config})]]
    (sst/write-state! h (update st :marks #(merge-with max (or % {}) marks)))))

(defn ^{:malli/schema [:function [:=> [:cat :map :any] :map] [:=> [:cat :map :any :map] :map]]}
  start-instance!
  "Start one configured instance: a poller of its own (`sources/poller`) runs a pass that writes
   what poll-once! returns as the source's state, under its config-hash. The poller keeps its own
   cadence and breaker under another key: the state it writes after a pass would otherwise
   overwrite the one the pass wrote, and the poller's :pending would be read as this source's batch."
  ([source-config emit-fn] (start-instance! source-config emit-fn {}))
  ([source-config emit-fn opts]
   (let [hash (sources/config-hash source-config)]
     (sources/poller source-config
                     (fn [_] (sst/write-state! hash (poll-once! source-config emit-fn)) {:result :ok})
                     (merge {:state-key (str "daily-report-pass-" hash)} opts)))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  register! []
  (sources/register-source!
   {:clutch-wide? true
    :type   :daily-report
    :schema [:map [:type [:= :daily-report]] [:poll {:optional true} string?]]
    :events [:map]
    :start! start-instance!}))
