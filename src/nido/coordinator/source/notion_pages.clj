(ns nido.coordinator.source.notion-pages
  "The :notion-pages source plugin: the pages a project's open workstreams are linked to, as
   events when one's status or ball holder changes.

   Notion's webhooks cannot reach a daemon with no public URL, so this adapter polls — with the
   registry's poller, which owns the cadence and the breaker. One instance per project whose
   notion-sync config is on. Each pass reads every page the linked-pages reading the intake host
   hands in names — this adapter reads neither the core nor the ledger for which pages are
   linked, and reads none without the reading — and delivers one event per page whose status or ball holder differs from what the
   last pass saw — and for a page it has not seen before, so a page already at a terminal status
   when sync was turned on still reaches the Lane. What a status or a ball holder means to a
   workstream is the Lane's notion-sync; this adapter writes no work record.

   An event's id names the page, the edit Notion stamped and what changed, so the same change
   observed twice is one event. A page whose read fails is left at what was last seen and asked
   again next pass; an auth refusal ends the pass, and opens the breaker."
  (:require
   [clojure.string :as str]
   [nido.coordinator.source.registry :as sources]
   [nido.notion.client :as notion]))

(def ^:private breaker-cooldown-s (* 30 60))

(defn- linked-pages
  "The page ids the linked-pages reading `linked` names for `project`, `(fn [project])` answering
   [{:br :page-id}] — none without it."
  [project linked]
  (into (sorted-set) (keep :page-id) (when linked (linked project))))

(defn- facts
  "What this adapter watches on a retrieved page: its status and its ball holders."
  [page]
  {:status      (get-in page [:properties :Status :status :name])
   :ballholders (mapv #(select-keys % [:id :name])
                      (get-in page [:properties (keyword "Ball Holder") :people]))})

(defn- event-id [page-id edited {:keys [status ballholders]}]
  (str "page:" page-id "@" (or edited "unedited") "|" (or status "")
       "|" (str/join "," (sort (map :id ballholders)))))

(defn ^{:malli/schema [:=> [:cat :map :map :any :any [:? :any]] :map]}
  pass
  "One pass over `prior` ({:pages {page-id facts}}): deliver a page-changed event for every
   page the linked-pages reading `linked` names whose facts changed, and answer {:result :state} for the poller. The facts kept
   for a page advance only once its delivery did not answer :failed."
  [source-config prior token deliver & [linked]]
  (let [project (:project source-config)]
    (if-not token
      {:result {:error :auth :detail "no Notion token"} :state {}}
      (loop [[page-id & more] (seq (linked-pages project linked))
             seen   (or (:pages prior) {})
             failed nil]
        (if-not page-id
          {:result (if failed {:error failed} :ok) :state {:pages seen}}
          (let [page (notion/retrieve-page page-id token)]
            (cond
              (= :auth (:error page)) {:result {:error :auth} :state {:pages seen}}
              (:error page)           (recur more seen (or failed :read-failed))
              :else
              (let [f (facts page)]
                (if (= f (get seen page-id))
                  (recur more seen failed)
                  ;; The page's facts are persisted with its delivery, so a stop before the pass
                  ;; ends leaves no facts older than the event the queue holds.
                  (let [answer (sources/deliver-advancing!
                                deliver
                                {:type :notion-pages :source-config source-config
                                 :event-id (event-id page-id (:last_edited_time page) f)
                                 :payload (merge {:kind "page-changed" :page-id page-id
                                                  :project (name project)
                                                  :edited-time (:last_edited_time page)}
                                                 f)}
                                [[[:pages page-id] f]])]
                    (if (= :failed answer)
                      (recur more seen :deliver-failed)
                      (recur more (assoc seen page-id f) failed))))))))))))

(defn ^{:malli/schema [:function [:=> [:cat :map :any] :map] [:=> [:cat :map :any :map] :map]]}
  start-instance!
  "Start one configured instance on `deliver`: a poller of its own runs `pass` every :poll of the
   project's notion-sync config (10m when unset). `opts` are the poller's; :linked is the
   linked-pages reading `pass` reads by, and :token bypasses the keychain read (tests)."
  ([source-config deliver] (start-instance! source-config deliver {}))
  ([source-config deliver {:keys [token linked] :as opts}]
   (sources/poller source-config
                   #(pass source-config % (or token (notion/keychain-token)) deliver linked)
                   (merge {:cooldown-s breaker-cooldown-s :default-poll "10m" :deliver deliver} (dissoc opts :linked)))))

(def events
  "What this source delivers: one variant, a linked page whose status or ball holders changed,
   with the edit time it was read at."
  [:map [:kind [:= "page-changed"]] [:project :string] [:page-id :string] [:edited-time sources/Instant]
   [:status [:maybe :string]]
   [:ballholders [:vector [:map [:id :string] [:name {:optional true} [:maybe :string]]]]]])

(defn ^{:malli/schema [:function [:=> [:cat] :any] [:=> [:cat [:map [:linked {:optional true} :any]]] :any]]}
  register!
  "Register this plugin with the source registry. `:linked`, `(fn [project])` answering the
   linked pages [{:br :page-id}], is the reading the intake host hands in; without it no page is
   read."
  ([] (register! {}))
  ([{:keys [linked]}]
   (sources/register-source!
    {:type   :notion-pages
     :schema [:map
              [:type    [:= :notion-pages]]
              [:project keyword?]
              [:poll    {:optional true} string?]]
     :events events
     :start! (fn [source-config deliver] (start-instance! source-config deliver {:linked linked}))})))
