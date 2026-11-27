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
   [nido.coordinator.record.workstream :as ws]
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
   delivery answered :failed advances nothing: the prior rows stay the cursor, so the next pass
   observes the page again."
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
            answers      (doall
                          (for [page pages :when (entered? page)]
                            (emit-fn (entered-payload page (priority-from-page page priority-from)))))]
        (if (some #{:failed} answers)
          (assoc base :last-poll-result {:error :deliver-failed})
          (assoc base
                 :last-rows        current-rows
                 :pages            (notion-cache/pages-snapshot pages)
                 :last-poll-result :ok)))
      (assoc base :last-poll-result {:error error :status status}))))

(defn- read-all
  "Every workstream of `project` that reads, in id order, read in one request."
  [project]
  (ws/project-records project))

(defn- by-ref
  "Each external-ref id the workstreams `wss` carry → the first of them, in `wss`'s order, that
   carries it: `ws/find-by-ref-id`'s answer for every id at once. A poll asks it of every page
   that has left its view, and a scan of every ledger per page held the coordinator's loop for
   most of each poll."
  [wss]
  (reduce (fn [m w]
            (reduce #(if (contains? %1 (:id %2)) %1 (assoc %1 (:id %2) w))
                    m (:external-refs w)))
          {}
          wss))

(defn ^{:malli/schema [:=> [:cat :ProjectName :any :any] [:vector :map]]}
  status-events
  "The page-status event of every page in `pages` whose workstream's newest :notion-status names
   another status — each {:event-id :payload}, its payload {:kind \"page-status\" :lane-only?
   true :ws-id :page-id :br :status}. `wss` is the project's workstreams as the pass read them
   (`read-all`). This adapter writes no work record: recording the status is the Lane's
   notion-sync, which these events reach and no trigger does (:lane-only?).

   Each observation is compared with the ledger alone — never with what this view saw before —
   so a change another view recorded in between, a page that gained its workstream after it was
   first polled, and a restart all compare against the one record that says what the workstream
   last saw. The event id names the page, the workstream, the status and the ledger position it
   was compared at, so the same unrecorded change delivered again is a duplicate, and a status
   that returns after another was recorded is a new event."
  [project pages wss]
  (let [carrying (by-ref wss)]
    (into []
          (keep (fn [[page-id {:keys [status br stale? edited-time ballholders]}]]
                  (when-let [w (and status br (not stale?) (carrying br))]
                    (let [newest (last (ws/entries-of project (:id w) :notion-status))]
                      (when-not (= status (:status newest))
                        {:event-id (str "page-status:" page-id "|" (:id w) "|" status "|" (or (:seq newest) 0))
                         :payload  {:kind "page-status" :lane-only? true :ws-id (:id w)
                                    :page-id page-id :br br :status status
                                    :edited-time (str edited-time) :ballholders (vec ballholders)}})))))
          pages)))

(defn- ref-page-id
  "The page a Notion ref names: its :page-id, else the one its :url names."
  [r]
  (or (:page-id r) (notion/extract-page-id (:url r))))

(defn- unrecorded-pages
  "The pages an open workstream's Notion ref names that neither `prior-pages` nor `pages` holds,
   while that workstream records no Notion status — a page that left the view before its
   workstream existed, which no poll would otherwise ask about again. Once recorded it is
   tracked as any departed page is. `wss` is the project's workstreams (`read-all`)."
  [prior-pages pages wss]
  (into {}
        (for [w     wss
              :when (and (nil? (ws/closure w))
                         (not-any? #(= :notion-status (:kind %)) (:entries w)))
              r     (:external-refs w)
              :let  [page-id (and (= :notion (:adapter r)) (:id r) (ref-page-id r))]
              :when (and page-id (not (contains? pages page-id)) (not (contains? prior-pages page-id)))]
          [page-id {:br (:id r)}])))

(defn- departed-pages
  "The pages `prior-pages` held that `pages` does not — and the `unrecorded-pages` an open
   workstream names — each with the status Notion holds for it now while an open workstream
   carries its BR: fetched, since a view filtering on Status drops the very page whose status a
   person just changed. The poll keeps the answer as :departed and asks again every poll, so a
   page that stays outside its view still has each edit recorded, until the page returns to the
   view. A page no open workstream carries — its workstream closed, or not yet created — is kept
   as last seen and not asked about, so the BR it maps to is still known when a workstream
   reopens or first claims it; it is marked :stale?, and a status nobody observed is never
   recorded — views that last saw such a page at different statuses would otherwise record
   each other's, alternately, on every poll. A page Notion no longer has (404) is left out; any other failure
   to fetch throws, so the poll keeps its baseline and asks again. `wss` is the project's
   workstreams as the poll read them once (`read-all`)."
  [prior-pages pages token wss]
  (into {}
        (keep (let [carrying (by-ref wss)]
               (fn [[page-id {:keys [br] :as prior}]]
                (when (and br (not (contains? pages page-id)))
                  (let [w (carrying br)]
                    (if (or (nil? w) (ws/closure w))
                      [page-id (assoc (select-keys prior [:status :br]) :stale? true)]
                      (let [p (notion/retrieve-page page-id token)]
                        (cond
                          (not (:error p))    [page-id (assoc (notion-cache/page-facts (notion/normalise-page p)) :br br)]
                          (= 404 (:status p)) nil
                          :else (throw (ex-info (str "fetching departed page " page-id " failed")
                                                {:page-id page-id :error (:error p)}))))))))))
        (merge (unrecorded-pages prior-pages pages wss) prior-pages)))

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

   `opts` are the poller's, and :token bypasses the keychain read (tests)."
  ([source-config deliver] (start-instance! source-config deliver {}))
  ([source-config deliver {:keys [token] :as opts}]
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
        ;; once their status events are delivered. A failed delivery keeps the pages it started
        ;; from as :status-baseline, and the next pass asks about the same departures again —
        ;; what was delivered is a duplicate the queue answers. Pages already outside the view
        ;; are carried in :departed.
        (let [baseline (merge (:departed prior-state)
                              (or (:status-baseline prior-state) (:pages prior-state)))
              next     (poll-once! source-config token emit)
              final    (if (= :ok (:last-poll-result next))
                         (let [project  (:project source-config)
                               departed (try (let [wss (read-all project)
                                                   d   (departed-pages baseline (:pages next) token wss)]
                                               (when (some #{:failed}
                                                           (doall
                                                            (for [{:keys [event-id payload]}
                                                                  (status-events project (merge (:pages next) d) wss)]
                                                              (deliver {:type :notion-view :source-config source-config
                                                                        :event-id event-id :payload payload}))))
                                                 (throw (ex-info "a page-status delivery failed" {})))
                                               d)
                                             (catch Exception e
                                               (binding [*out* *err*]
                                                 (println "notion source: delivering status changes failed —"
                                                          (ex-message e)))
                                               nil))]
                           (if departed
                             (-> next (dissoc :status-baseline) (assoc :departed departed))
                             (assoc next :status-baseline baseline :departed (:departed prior-state))))
                         next)]
          {:result (:last-poll-result final) :state final}))
      opts))))

(def ^:private ballholders [:vector [:map [:id :string] [:name {:optional true} [:maybe :string]]]])

(def events
  "What this source delivers, tagged by :kind. A page entering the view carries the normalised
   page, its own fields first; a linked page whose status changed carries the page's edit time and
   the same sync facts a :notion-pages report of that edit carries — its status and its ball
   holders — and is for the Lane alone (:lane-only?)."
  [:or
   [:map [:kind [:= "page-entered"]] [:page-id :string] [:url :string]
    [:title [:maybe :string]] [:created-time :string] [:edited-time :string]
    [:properties [:map-of :keyword :any]] [:priority {:optional true} :any]]
   [:map [:kind [:= "page-status"]] [:lane-only? [:= true]] [:ws-id :string]
    [:page-id :string] [:br :string] [:status :string] [:edited-time :string]
    [:ballholders ballholders]]])

(defn ^{:malli/schema [:=> [:cat] :any]}
  register! []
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
    :start! (fn [source-config deliver] (start-instance! source-config deliver {}))}))
