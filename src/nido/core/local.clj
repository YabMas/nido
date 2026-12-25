(ns nido.core.local
  "A core held in this process, over the same core-domain the daemon decides with, for a process
   that has no daemon to speak to: the bb test suite and the surface bench's measuring child,
   each working in a nido home of its own. It answers the requests core-api answers, so a client cannot tell them apart.

   One core per nido home, keyed by `nido.platform.core/nido-root` as it reads at each request, so
   a test that points the home elsewhere gets an empty core there. Nothing is durable: a process
   that ends takes its core with it. Never installed in a process that serves a person."
  (:require [clojure.string :as str]
            [nido.core.domain :as d]
            [nido.core.job :as job]
            [nido.core.policy :as policy]
            [nido.platform.core :as core]))

(defonce ^:private cores
  (atom {}))

(def ^:private empty-core
  {:states {} :stamps {} :entries {} :records {} :accounting [] :outcomes {} :pos 0 :leases {} :times {:any 0 :session 0}})

(defn- with-lease
  "`leases` with what events `evs` of stream `ws`, whose claim was `claim`, leave of its lease —
   as the store keeps them in control (`nido.core.store`)."
  [leases ws claim evs]
  (reduce (fn [ls {:keys [event] :as e}]
            (case event
              :review-claim-taken   (assoc ls ws {:loop (get-in e [:claim :loop]) :until (get-in e [:claim :lease-until])})
              :review-claim-renewed (assoc ls ws {:loop (or (get-in ls [ws :loop]) (:loop claim)) :until (:lease-until e)})
              (:review-claim-released :review-claim-lapsed) (dissoc ls ws)
              ls))
          leases evs))

(defn- kept-records
  "The records `evs` append, with their seqs, as the store keeps them (`nido.core.store/records`)."
  [evs]
  (for [{:keys [event record seq]} evs :when (= :record-appended event)] (assoc record :seq seq)))

(defn- kept-rows
  "`rows` with the AccountingRows `evs` of stream `ws` carry, as the store keeps them
   (`nido.core.store/accounting`): each new row added, and each :job-metered applied to the row of
   its Job (`nido.core.job/metered-row`)."
  [rows ws evs]
  (reduce (fn [rows {:keys [event row at job] :as e}]
            (case event
              (:job-accounted :session-accounted :operator-day-accounted)
              (conj rows (assoc row :ws ws :ended-at (or at 0)))
              :job-metered (mapv #(if (and (= ws (:ws %)) (= job (:job %))) (job/metered-row % e) %) rows)
              rows))
          (vec rows) evs))

(defn- records-in [rs {:keys [from to kinds]}]
  (let [ks (some-> kinds set)]
    (filterv #(and (>= (:seq %) (or from 0)) (<= (:seq %) (or to Long/MAX_VALUE))
                   (or (nil? ks) (ks (:kind %))))
             rs)))

(defn- decide-command
  "`c` with the command `req` decided against it, and the outcome."
  [c {:keys [key ws command]}]
  (if-let [o (or (get-in c [:outcomes key])
                 ;; answered as the writer answers it, and recorded under no key
                 (when (job/stray-meter? ws key command) {:error :meter-under-another-key}))]
    [c o]
    (let [st (get-in c [:states ws] d/empty-state)
          ;; by the writer's own rule, but for its wait: this counts on where the writer waits
          times (d/next-times (:times c) (d/session-command? st command) (System/currentTimeMillis))
          now   (:any times)
          ;; Decided at this core's own clock, as the writer decides (`nido.core.writer`): a
          ;; lease is judged at the time a command is decided, never the time its sender stamped.
          [st' evs refused] (d/step st (cond-> (assoc command :now now :stream ws)
                                         ;; and a watch with the sources the core holds running
                                         (= :set-watch (:command command))
                                         (assoc :watcher ws
                                                :running-sources
                                                (vec (sort (get-in c [:states d/sources-stream :running-sources]))))
                                         ;; and a lapse with the lease control keeps, never its sender's
                                         (= :lapse-review-claim (:command command))
                                         (assoc :lease (get-in c [:leases ws]))
                                         ;; and a Job's opening with whether its id has a row here,
                                         ;; as the writer stamps it (`nido.core.writer`)
                                         (#{:open-job :start-job} (:command command))
                                         (assoc :job-recorded?
                                                (boolean (some #(and (= ws (:ws %)) (= (:job command) (:job %)))
                                                               (:accounting c))))))
          ;; It runs no dispatcher and holds no catalogue, so a client Job it opens is admitted in
          ;; the same commit — the daemon's dispatcher would admit it once its Requests fit, and
          ;; its opener waits on that.
          [st' evs] (reduce (fn [[s es] {:keys [event job at]}]
                              (if (= :job-opened event)
                                (let [[s' more] (d/step s {:command :admit-job :job job :now at})]
                                  [s' (into es more)])
                                [s es]))
                            [st' (vec evs)] evs)
          ;; a command that changed the stream is one commit, at the next position, which is the
          ;; stream's stamp from then on and the position its outcome answers — as the store's are
          pos (inc (:pos c))
          o (cond refused   {:refused refused}
                  (seq evs) {:events (vec evs) :position pos}
                  :else     {:events []})]
      [(cond-> (-> c (assoc :times times) (assoc-in [:outcomes key] o))
         (seq evs) (-> (update :leases with-lease ws (:review-claim st) evs)
                       (assoc-in [:states ws] st')
                       (assoc :pos pos)
                       (assoc-in [:stamps ws] pos)
                       (update :entries into (for [{:keys [event row content]} evs
                                                   :when (= :entry-appended event)]
                                               [[ws (:seq row)] content]))
                       (update-in [:records ws] (fnil into []) (kept-records evs))
                       (update :accounting kept-rows ws evs)))
       o])))

(declare answer*)

(defn ^{:malli/schema [:=> [:cat :map] :any]} answer
  "Answer `req` as core-api would, against the core of the current nido home: every state as a
   reader is served it (`d/served`)."
  [req]
  (let [r (answer* req)]
    (case (:op req)
      :state                   (update r :state d/served)
      (:states :asking)        (update r (:op req) update-vals d/served)
      :project-states          (update r :states update-vals d/served)
      r)))

(defn- answer*
  [req]
  (let [root (str (core/nido-root))
        c    #(get @cores root empty-core)]
    (case (:op req)
      :command (let [res (volatile! nil)]
                 (swap! cores update root
                        (fn [x] (let [x (or x empty-core)
                                      ;; It runs no lapse loop, so a lease that passed lapses here,
                                      ;; before the next command is decided, as control lapses it.
                                      x (reduce (fn [x l] (first (decide-command x l))) x
                                                (d/claims-lapsing (:leases x) (System/currentTimeMillis)
                                                                          (policy/of [:claim :lapse-grace-ms])))
                                      [x' o] (decide-command x req)]
                                  (vreset! res o) x')))
                 @res)
      :state       {:state (get-in (c) [:states (:ws req)] d/empty-state)}
      :states      {:states (into {} (filter #(str/starts-with? (key %) (str (:prefix req))))
                                  (:states (c)))}
      :entries     {:entries (into {} (for [n (:seqs req)
                                            :let [t (get-in (c) [:entries [(:ws req) n]])]
                                            :when t]
                                        [n t]))}
      :records     (let [opts (select-keys req [:from :to :kinds])]
                     (if (:ws req)
                       {:records (records-in (get-in (c) [:records (:ws req)] []) opts)}
                       {:streams (into {} (for [[k rs] (:records (c))
                                                :when (str/starts-with? k (str (:prefix req)))
                                                :let [rs (records-in rs opts)]
                                                :when (seq rs)]
                                            [k rs]))}))
      :summaries   {:summaries (into {} (for [[k st] (:states (c))
                                                  :when (str/starts-with? k (str (:project req) "/"))]
                                              [k (d/summary st)]))}
      :stamp       {:stamp (if (:prefix req)
                             (some->> (:stamps (c)) (keep (fn [[k s]] (when (str/starts-with? k (:prefix req)) s))) seq (reduce max))
                             (get-in (c) [:stamps (:ws req)]))}
      :stamps      {:stamps (into {} (for [[k _] (:states (c))
                                           :when (str/starts-with? k (str (:project req) "/"))]
                                       [k (get-in (c) [:stamps k])]))}
      :position    {:position (:pos (c))}
      :asking      {:asking (into {} (for [[k st] (:states (c))
                                            :when (and (str/starts-with? k (str (:project req) "/"))
                                                       (:asking? (d/summary st)))]
                                        [k st]))}
      :project-states
      (let [kinds (set (:newest-of req))
            rows  (for [[k st] (sort-by key (:states (c)))
                        :when (str/starts-with? k (str (:project req) "/"))
                        :let [sm (d/summary st)]
                        :when (not (and (:open? req) (or (:closed? sm) (:discarded? sm))))]
                    [k st sm])]
        (cond-> {:states (into {} (map (fn [[k st]] [k st])) rows)}
          (:summaries? req) (assoc :summaries (into {} (map (fn [[k _ sm]] [k sm])) rows))
          (seq kinds) (assoc :contents
                             (into {} (for [[k st] rows
                                            :let [row (last (filter #(kinds (:kind %)) (:ledger st)))
                                                  t   (when row (get-in (c) [:entries [k (:seq row)]]))]
                                            :when t]
                                        [k {(:seq row) t}])))))
      :workstreams {:workstreams (vec (sort (keys (:states (c)))))}
      :accounting  {:rows (filterv #(and (>= (:ended-at %) (or (:from req) 0))
                                         (< (:ended-at %) (or (:to req) Long/MAX_VALUE))
                                         (str/starts-with? (:ws %) (str (:prefix req))))
                                   (:accounting (c)))}
      :enclosures  {:enclosures (vec (concat
                                      (for [{:keys [job type owners ws ended-at] :as r} (:accounting (c))
                                            :when (and job (>= ended-at (:from req)) (< ended-at (:to req)))
                                            enc (:enclosures r)]
                                        {:enclosure enc :ws ws :job job :type type :owners owners :ended-at ended-at})
                                      (for [[ws st] (sort-by key (:states (c)))
                                            e (d/live-enclosures ws st)]
                                        e)))}
      ;; Resolved here, not required: every process that speaks to a core loads this namespace,
      ;; and only this read needs the dispatcher's count.
      :queues      {:queues ((requiring-resolve 'nido.core.buffer/queues)
                             (into {} (for [[k st] (:states (c))] [k {:state st :pos 0}]))
                             (System/currentTimeMillis))}
      {:error :unknown-op :op (:op req)})))

(defn ^{:malli/schema [:=> [:cat :string :any [:? [:map-of :int :string]]] :nil]} put!
  "Set workstream `k`'s state in the current home's in-process core to `(f state)`, and keep
   `contents` (seq → content) as its entries' content — history a test plants that no command may
   write any more, the way the ledger once held it. Never part of a served process."
  ([k f] (put! k f {}))
  ([k f contents]
   (swap! cores update (str (core/nido-root))
          (fn [c] (-> (or c empty-core)
                      (update-in [:states k] #(f (or % d/empty-state)))
                      ;; a planted state is a commit of its own, so whatever read the stream before reads it again
                      (update :pos inc)
                      (as-> c' (assoc-in c' [:stamps k] (:pos c')))
                      ;; A planted stream's records are what its state carries, kept by seq beside
                      ;; it as the store keeps them, and the state then carries none (`d/without-records`).
                      (as-> c' (if-let [rs (seq (get-in c' [:states k :records]))]
                                 (-> c' (assoc-in [:records k] (vec rs))
                                     (update-in [:states k] d/without-records))
                                 c'))
                      (update :entries into (for [[n t] contents] [[k n] t])))))
   nil))
