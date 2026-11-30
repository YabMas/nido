(ns nido.coordinator.source.notion
  "The :notion-view source plugin. Polls a Notion database via the views
   registry, diffs results against the per-source state snapshot, emits
   one event per new page.

   View resolution: :view (keyword) is looked up in the per-project
   notion-views.edn registry via nido.notion.views/resolve-view, which
   returns {:database <id> :filter <filter>}. An optional :additional-filter
   on the source-config is merged with the view filter via {:and [...]}.

   See spec §Source: :notion-view."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.source.notion-cache :as notion-cache]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]
   [nido.notion.client :as notion]
   [nido.notion.views :as views]))

(defn- priority-from-page
  "Given a normalised Notion page and a :priority-from config map, extract the
   numeric value or return nil. Defensive — accepts both the flattened
   top-level value (when normalise-page promoted it) and the raw formula
   map (in case the property hasn't been promoted)."
  [page priority-from]
  (when-let [prop-name (:property priority-from)]
    (let [;; Build the kebab-keyword the way client/normalise-page does.
          k (-> prop-name
                str/lower-case
                (str/replace #"[^a-z0-9]+" "-")
                (str/replace #"^-|-$" "")
                keyword)
          v (or (get page k)                              ;; promoted top-level
                (get-in page [:properties k]))]           ;; fallback
      (cond
        (number? v)                                (long v)
        (and (map? v) (number? (:number v)))       (long (:number v))
        (and (map? v) (-> v :formula :number number?))
        (long (-> v :formula :number))
        :else nil))))

(defn- merge-filters
  "Combine the view's filter with an optional :additional-filter into a
   single Notion filter object."
  [view-filter additional-filter]
  (cond
    (nil? additional-filter) view-filter
    (nil? view-filter)       additional-filter
    :else                    {:and [view-filter additional-filter]}))

(defn- query-all
  "Every row of the view, paged until Notion reports no more — the rows a pass keeps as its cursor
   are the whole view, never its first page. Answers data-source-query's shape: {:status 200
   :results} or its error."
  [ds-id token filter]
  (loop [cursor nil, acc []]
    (let [{:keys [status results has_more next_cursor] :as resp}
          (notion/data-source-query ds-id token (cond-> {:filter filter} cursor (assoc :start-cursor cursor)))]
      (cond
        (not= 200 status)        resp
        (and has_more next_cursor) (recur next_cursor (into acc results))
        :else                    {:status 200 :results (into acc results)}))))

(def ^:private own-fields
  "The fields a page-entered payload holds of its own, beside the promoted properties."
  [:source :page-id :url :title :created-time :edited-time :properties])

(defn- entered-payload
  "The page-entered payload of normalised page `page`: each property promoted to the top level
   beside :properties for trigger filters — a promoted property never replacing one of the
   payload's own fields — tagged :kind, with the rank `priority` read from :priority-from when
   there is one."
  [page priority]
  (cond-> (merge (:properties page) (select-keys page own-fields) {:kind "page-entered"})
    priority (assoc :priority priority)))

(defn ^{:malli/schema [:=> [:cat :map :any :any] :map]}
  poll-once!
  "One pass for a given source-config: resolve :view via the views registry, query the Notion
   data source, and deliver one event per page newly in the view (its id the page at the edit it
   was observed at) — with :reconcile? true, the
   first listing delivers every member already in it instead of seeding silently. Never a
   re-delivery to cause a retry: that is the retry rule's, beside the intake.

   source-config must have :project (keyword) and :view (keyword); an optional
   :additional-filter is merged with the view's filter.

   Reads its prior state (the cursor: the rows last seen) from disk and returns the state to
   persist, its :last-poll-result the pass's result — the poller helper's breaker reads it. A
   page whose delivery answered :failed is left out of the rows kept as the cursor, so the next
   pass observes it entering again; every other page — delivered, or leaving the view — advances,
   so a departure is not forgotten for a sibling's failure."
  [source-config token emit-fn]
  (let [hash        (sources/state-key source-config)
        prior-state (or (sst/read-state hash) {})
        {:keys [project view additional-filter priority-from]} source-config
        {:keys [database filter]}  (views/resolve-view project view)
        combined-filter            (merge-filters filter additional-filter)
        ds-id                      (notion/resolve-data-source-id database token)
        {:keys [status results error]} (query-all ds-id token combined-filter)
        base (assoc prior-state :type :notion-view :source-config source-config
                    :last-polled-at (clock/now-iso))]
    (if (= status 200)
      (let [pages        (mapv notion/normalise-page results)
            current-rows (into #{} (map :page-id) pages)
            prev         (:last-rows prior-state)
            entered?     (cond
                           (some? prev)              #(not (contains? prev (:page-id %)))
                           (:reconcile? source-config) (constantly true)
                           :else                     (constantly false))
            failed       (into #{}
                               (keep (fn [page]
                                       (when (= :failed (emit-fn (entered-payload page (priority-from-page page priority-from))))
                                         (:page-id page))))
                               (filterv entered? pages))]
        (if (seq failed)
          (assoc base
                 :last-rows        (into #{} (remove failed) current-rows)
                 :last-poll-result {:error :deliver-failed})
          (assoc base
                 :last-rows        current-rows
                 :pages            (notion-cache/pages-snapshot pages)
                 :last-poll-result :ok)))
      (assoc base :last-poll-result {:error error :status status}))))

(defn- linked-by-br
  "Each BR the linked-pages reading `linked` names → the page id it names with it, or nil when its
   ref names only the BR. The reading is the intake host's: this adapter reads neither the core nor
   the ledger for which pages are linked."
  [linked]
  (into {} (map (juxt :br :page-id)) linked))

(defn- carried
  "`pages` with each page marked :linked? when the linked-pages reading names its BR — unless it is
   :stale?, when it is not."
  [pages linked]
  (let [brs (linked-by-br linked)]
    (into {}
          (map (fn [[page-id {:keys [br stale?] :as facts}]]
                 [page-id (if (and br (not stale?) (contains? brs br))
                            (assoc facts :linked? true)
                            (dissoc facts :linked? :ws-id))]))
          pages)))

(defn- ball-ids [{:keys [ball-ids ballholders]}]
  (set (or ball-ids (map :id ballholders))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :any :map] [:vector :map]]}
  status-events
  "The page-status event of every page in `pages` whose status or ball holders differ from what
   this instance's own cursor `prior` last saw for it — each {:event-id :payload}, its payload
   {:kind page-status :lane-only? true :page-id :br :status :edited-time :ballholders},
   the page's edit time and the same sync facts a :notion-pages report of that edit carries — a
   :status of nil when the page's status was cleared.
   `pages` and `prior` are page-id → facts, a page the linked-pages reading names marked :linked?
   (`carried`), and only such a page is reported; no payload carries its workstream — notion-sync
   resolves it from the BR. Compared with the cursor alone, never with a ledger: ordering a report against what a
   workstream already recorded is the Lane's notion-sync, which these events reach and no trigger
   does (:lane-only?). This adapter writes no work record. The event id names the page, the edit
   it was observed at and its status — the external change alone, since an edit Notion stamps
   anew whatever it changed."
  [_project pages prior]
  (into []
        (keep (fn [[page-id {:keys [status br linked? edited-time ballholders] :as facts}]]
                (let [seen (get prior page-id)]
                  ;; A cleared status (nil) is a change too, delivered like any other. A page
                  ;; the reading names only since is reported at its next change.
                  (when (and br linked?
                             (or (not= status (:status seen))
                                 (and seen (not= (ball-ids facts) (ball-ids seen)))))
                    {:event-id (str "page-status:" page-id "@" edited-time "|" status)
                     :payload  {:kind "page-status" :lane-only? true
                                :page-id page-id :br br :status status
                                :edited-time (str edited-time) :ballholders (vec ballholders)}}))))
        pages))

(defn- unseen-pages
  "The pages the linked-pages reading `linked` names, by page id, that neither `prior-pages` nor
   `pages` holds — a page that was never in the view, or left it before it was linked, which no
   poll would otherwise ask about. Once read it is tracked as any departed page is."
  [prior-pages pages linked]
  (into {}
        (for [{:keys [br page-id]} linked
              :when (and br page-id (not (contains? pages page-id)) (not (contains? prior-pages page-id)))]
          [page-id {:br br}])))

(defn- departed-pages
  "The pages `prior-pages` held that `pages` does not — and the `unseen-pages` the reading names —
   each with the status and ball holders Notion holds for it now while the linked-pages reading
   `linked` names its BR: fetched, since a view filtering on Status drops the very page whose
   status a person just changed. The poll keeps the answer as :departed and asks again every poll,
   so a page that stays outside its view still has each edit recorded, until the page returns to
   the view. A page the reading does not name — its workstream closed, or not yet created — is
   kept as last seen and not asked about, so the BR it maps to is still known when a workstream
   reopens or first claims it; it is marked :stale?, and a status nobody observed is never
   recorded — views that last saw such a page at different statuses would otherwise record
   each other's, alternately, on every poll. A page Notion no longer has (404) is left out; any other failure
   to fetch throws, so the poll keeps its baseline and asks again."
  [prior-pages pages token linked]
  (let [brs (linked-by-br linked)]
    (into {}
          (keep (fn [[page-id {:keys [br] :as prior}]]
                  (when (and br (not (contains? pages page-id)))
                    (if-not (contains? brs br)
                      [page-id (assoc (select-keys prior [:status :br :ball-ids :ballholders]) :stale? true)]
                      (let [p (notion/retrieve-page page-id token)]
                        (cond
                          (not (:error p))    [page-id (assoc (notion-cache/page-facts (notion/normalise-page p)) :br br)]
                          (= 404 (:status p)) nil
                          :else (throw (ex-info (str "fetching departed page " page-id " failed")
                                                {:page-id page-id :error (:error p)}))))))))
          (merge (unseen-pages prior-pages pages linked) prior-pages))))

(defn- page-event-id
  "A page's arrival in a view, identified by the page and the edit it was observed at: the same
   arrival observed twice is one event, and a page that leaves and comes back — an edit — is a new
   one."
  [{:keys [page-id edited-time]}]
  (str page-id "@" (or edited-time "unedited")))

(defn ^{:malli/schema [:function [:=> [:cat :map :any] :map] [:=> [:cat :map :any :map] :map]]}
  start-instance!
  "Start one source-instance on `deliver`: a poller of its own (`sources/poller`) runs one pass at
   a time and answers {:stop! :poll-now!}.

   `opts` are the poller's; :linked is the linked-pages reading the intake host hands in,
   `(fn [project])` answering [{:br :page-id}] — the pages whose status and ball holders the pass
   reports, none without it — and :token bypasses the keychain read (tests)."
  ([source-config deliver] (start-instance! source-config deliver {}))
  ([source-config deliver {:keys [token linked] :as opts}]
   (let [token (or token (notion/keychain-token))
         emit  (fn [payload]
                 (deliver {:type          :notion-view
                           :source-config source-config
                           :event-id      (page-event-id payload)
                           :payload       payload}))]
     (sources/poller
      source-config
      (fn [prior-state]
        ;; The snapshot is the pass's cursor for which pages left the view, so it advances only
        ;; once their status events are delivered — page by page: a page whose delivery failed
        ;; keeps, in :status-baseline, the facts the pass started from, so the next pass asks
        ;; about it again, while every other page advances to what this pass saw. Pages already
        ;; outside the view are carried in :departed.
        (let [baseline (merge (:departed prior-state)
                              (or (:status-baseline prior-state) (:pages prior-state)))
              next     (poll-once! source-config token emit)
              final    (if (= :ok (:last-poll-result next))
                         (let [project  (:project source-config)
                               ;; Each delivered status is persisted with its delivery, into the
                               ;; map the next pass reads its baseline from — so a stop, or a throw
                               ;; below, leaves no baseline older than an event the queue holds.
                               bkey      (if (:status-baseline prior-state) :status-baseline :pages)
                               delivered (atom {})
                               ;; Which pages are linked decides what is delivered, so a reading
                               ;; that fails fails the status pass: the baseline is kept, never
                               ;; advanced past changes nothing was delivered for, nor held back
                               ;; from those that were.
                               [lp departed failed]
                               (try (let [lp  (vec (when linked (linked project)))
                                          d   (carried (departed-pages baseline (:pages next) token lp) lp)
                                          cur (merge (carried (:pages next) lp) d)]
                                     [lp d
                                      (into #{}
                                            (keep (fn [{:keys [event-id payload]}]
                                                    (let [id (:page-id payload)
                                                          f  (get cur id)]
                                                      (if (= :failed
                                                             (sources/deliver-advancing!
                                                              deliver
                                                              {:type :notion-view :source-config source-config
                                                               :event-id event-id :payload payload}
                                                              [[[bkey id] f]]))
                                                        id
                                                        (do (swap! delivered assoc id f) nil)))))
                                            (status-events project cur baseline))])
                                   (catch Exception e
                                     (binding [*out* *err*]
                                       (println "notion source: delivering status changes failed —"
                                                (ex-message e)))
                                     nil))]
                           (cond
                             (nil? departed)
                             (assoc next :status-baseline (merge baseline @delivered)
                                    :departed (:departed prior-state))
                             ;; nil, not dissoc: the poller merges a pass's state over the prior
                             ;; one, so a removed key would keep the failed pass's baseline
                             (empty? failed)
                             (assoc next :status-baseline nil
                                    :departed departed :pages (carried (:pages next) lp))
                             ;; Every map the next pass merges into its baseline holds, for a page
                             ;; whose delivery failed, only what was last delivered from — the
                             ;; baseline's facts, or none — never what this pass saw of it.
                             :else
                             (let [as-delivered (fn [m] (reduce (fn [m id]
                                                                  (if-let [b (get baseline id)] (assoc m id b) (dissoc m id)))
                                                                m failed))]
                               (binding [*out* *err*]
                                 (println "notion source: delivering status changes failed for" (sort failed)))
                               (assoc next
                                      :status-baseline (as-delivered (merge (carried (:pages next) lp) departed))
                                      :departed (as-delivered departed) :pages (carried (:pages next) lp)))))
                         next)]
          {:result (:last-poll-result final) :state final}))
      (assoc (dissoc opts :linked) :deliver deliver)))))

(def ^:private ballholders [:vector [:map [:id :string] [:name {:optional true} [:maybe :string]]]])

(def events
  "What this source delivers, tagged by :kind. A page entering the view carries the normalised
   page, its own fields first; a linked page whose status or ball holders changed carries the page's edit time and
   the same sync facts a :notion-pages report of that edit carries — its status (nil once
   cleared) and its ball holders — and is for the Lane alone (:lane-only?)."
  [:or
   [:map [:kind [:= "page-entered"]] [:page-id :string] [:url :string]
    [:title [:maybe :string]] [:created-time :string] [:edited-time :string]
    [:properties [:map-of :keyword :any]] [:priority {:optional true} :any]]
   [:map [:kind [:= "page-status"]] [:lane-only? [:= true]]
    [:page-id :string] [:br :string] [:status [:maybe :string]] [:edited-time :string]
    [:ballholders ballholders]]])

(defn ^{:malli/schema [:function [:=> [:cat] :any] [:=> [:cat [:map [:linked {:optional true} :any]]] :any]]}
  register!
  "Register this plugin with the source registry. `:linked`, `(fn [project])` answering the
   linked pages [{:br :page-id}], is the reading the intake host hands in — this adapter reaches
   neither the core nor the ledger for it; without it no page's status is reported."
  ([] (register! {}))
  ([{:keys [linked]}]
   (sources/register-source!
    {:type   :notion-view
     :schema [:map
              [:type    [:= :notion-view]]
              [:project keyword?]
              [:view    keyword?]
              [:poll    {:optional true} string?]
              [:reconcile? {:optional true} boolean?]
              [:additional-filter {:optional true} [:map-of keyword? any?]]
              [:priority-from     {:optional true} [:map [:property string?]]]]
     :events events
     :start! (fn [source-config deliver] (start-instance! source-config deliver {:linked linked}))})))
