(ns nido.coordinator.source.slack-events
  "The :slack-events source plugin, and the daemon's one Slack Socket Mode connection.

   THE CONNECTION is shared: it is open while any Slack instance — :slack-events or
   :slack-channel — runs, whichever started first, and no instance holds it to another's
   exclusion. Every reaction and message event it carries is handed to every running Slack
   instance (`subscribe!`), each of which delivers under its own source-config what its config
   admits; the envelope is acked only once every instance answered that it may be — that is,
   once deliver! answered :delivered, :duplicate or :rejected for every event an instance took
   from it. A :failed delivery leaves it unacked, and Slack redelivers it.

   THE :slack-events PLUGIN delivers one event per newly owled message, wherever the bot has been
   added — public channel, private channel, a top-level message or a reply. Its config names no
   channel: what it hears is decided by where a person added the bot, and it never joins anything
   itself. It delivers from the socket's callback thread, holding no inbox between arrival and
   delivery: a thread that cannot be read yet is retried here, and the envelope it came in is
   acked only once the thread is delivered. The event's id is the reacted message (channel and
   ts), so a redelivered reaction is a duplicate the queue answers; its payload is keyed by the
   THREAD and carries :once-per-ref? true, so a thread nido already has a workstream for is
   never triaged again.

   It cannot catch up: a reaction made while the connection is down is not recovered. Its state
   says so — :push-only? true, the connection's state and since when, and when it last held it —
   which the coordinator's source health shows."
  (:require
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]
   [nido.slack.client :as client]
   [nido.slack.socket :as socket]))

;; ── the one connection ───────────────────────────────────────────────────────

(defonce ^:private !hub
  ;; {:close <fn or nil> :connection {:state … :since …} :subscribers {key {:on-event :on-status}}}
  (atom {:subscribers {}}))

(defn- hub-event
  "Hand `event` to every subscriber; whether the envelope may be acked — every one answered so."
  [event]
  (let [answers (doall (for [{:keys [on-event]} (vals (:subscribers @!hub))]
                         (try (boolean (on-event event)) (catch Throwable _ false))))]
    (every? true? answers)))

(defn- hub-status [{:keys [state] :as status}]
  (let [now (clock/now-iso)
        c   (:connection (swap! !hub update :connection
                                (fn [c] (cond-> (merge (select-keys c [:last-connected-at])
                                                       (dissoc status :state)
                                                       {:state state :since now})
                                          (= :open state) (assoc :last-connected-at now)))))]
    (doseq [{:keys [on-status]} (vals (:subscribers @!hub)) :when on-status]
      (try (on-status c) (catch Throwable _ nil)))))

(defn ^{:malli/schema [:=> [:cat :string :map [:maybe :string]] :map]}
  subscribe!
  "Hand every reaction and message event of the daemon's connection to `handlers` under `key` —
   {:on-event (fn [event] → truthy when its envelope may be acked) :on-status (fn [connection])}
   — opening the connection with `app-token` when none is open. Answers the connection's state.
   With no app token and no open connection it answers a refused state and opens nothing."
  [key handlers app-token]
  (let [hub (swap! !hub assoc-in [:subscribers key] handlers)]
    (cond
      (:close hub) (:connection hub)

      (nil? app-token)
      {:state :refused :error :no-app-token :since (clock/now-iso)}

      :else
      (let [opened (promise)
            hub    (swap! !hub (fn [h] (if (:close h)
                                         h
                                         (assoc h :close opened
                                                :connection {:state :connecting :since (clock/now-iso)}))))]
        (when (identical? opened (:close hub))
          (deliver opened (socket/connect! app-token hub-event hub-status)))
        (:connection @!hub)))))

(defn ^{:malli/schema [:=> [:cat :string] :any]}
  unsubscribe!
  "Stop handing events to `key`; the last to go closes the connection."
  [key]
  (let [[before after]
        (swap-vals! !hub (fn [h] (let [h (update h :subscribers dissoc key)]
                                   (if (empty? (:subscribers h)) (dissoc h :close :connection) h))))]
    (when (and (:close before) (not (:close after)))
      (when-let [close (deref (:close before) 5000 nil)] (close)))))

;; ── the :slack-events plugin ─────────────────────────────────────────────────

(defn- thread-of
  "The thread a reacted message belongs to, oldest first, or {:error kw}. A reply's ts answers
   only the reply from conversations.replies, so its :thread_ts is followed to the root."
  [{:keys [channel ts]} token]
  (let [r (client/conversations-replies channel ts token)]
    (if (:error r)
      r
      (let [root-ts (or (:thread_ts (first (:messages r))) ts)]
        (if (= root-ts ts)
          r
          (client/conversations-replies channel root-ts token))))))

(defn- with-names
  "Each message with the :user-name Slack shows for its author, looked up once per author."
  [messages token]
  (let [names (into {} (for [u (distinct (keep :user messages))]
                         [u (client/users-info u token)]))]
    (mapv #(cond-> % (get names (:user %)) (assoc :user-name (get names (:user %)))) messages)))

(defn ^{:malli/schema [:=> [:cat :map :map :any :any [:? :map]] :boolean]}
  on-reaction!
  "Deliver the thread a reaction owled, when it is a reaction of the configured emoji; answer
   whether its envelope may be acked. A thread not readable yet is read again up to :attempts
   times :retry-ms apart; one still unreadable answers false, leaving the envelope for Slack to
   redeliver. An event not taken — another kind, another emoji — answers true."
  [source-config event token deliver & [{:keys [attempts retry-ms] :or {attempts 3 retry-ms 2000}}]]
  (if-not (and (= :reaction (:kind event))
               (= (or (:emoji source-config) "owl") (:reaction event)))
    true
    (loop [n 1]
      (let [thread (thread-of event token)]
        (if (or (:error thread) (empty? (:messages thread)))
          (if (< n attempts)
            (do (Thread/sleep (long retry-ms)) (recur (inc n)))
            false)
          (let [msgs      (with-names (:messages thread) token)
                root      (first msgs)
                permalink (client/chat-permalink (:channel event) (:ts root) token)
                payload   (assoc (client/normalise-thread (:channel event) msgs (:ts event) permalink)
                                 :once-per-ref? true :kind "thread-owled")]
            (not= :failed
                  (deliver {:type          :slack-events
                            :source-config source-config
                            ;; The reacted message: a second owl on another reply of one thread
                            ;; is its own event, which the thread's once-per-ref guard answers.
                            :event-id      (str (:channel event) "|" (:ts event))
                            :payload       payload}))))))))

(defn- write-health!
  "Record that this adapter is push-only, and the connection's state and since when — and when it
   last held a connection: a connection that has not opened yet, a new one after a restart among
   them, keeps the last time recorded rather than reading as never connected."
  [source-config connection]
  (let [refused?   (= :refused (:state connection))
        held       (get-in (sst/read-state (sources/state-key source-config)) [:connection :last-connected-at])
        connection (cond-> connection
                     (and held (nil? (:last-connected-at connection))) (assoc :last-connected-at held))]
    (sst/write-state! (sources/state-key source-config)
                      (cond-> {:type           :slack-events
                               :source-config  source-config
                               :push-only?     true
                               :connection     connection
                               :last-poll-result (if refused?
                                                   {:error (or (:error connection) :refused)}
                                                   :ok)}
                        refused? (assoc :breaker :open
                                        :breaker-opened-at (or (:since connection) (clock/now-iso)))))))

(defn ^{:malli/schema [:=> [:cat :map :any :map] :map]}
  start-instance!
  "Subscribe this instance to the daemon's connection — opening it when no Slack instance has —
   and answer {:stop!}, which unsubscribes it (the last to go closes the connection) and returns
   once a reaction being read has been dealt with. Opts may
   carry :token, :app-token, and :attempts / :retry-ms for reading an unready thread."
  [source-config deliver {:keys [token app-token] :as opts}]
  (let [_         (sources/adopt-state! source-config)
        k         (str "slack-events:" (sources/config-hash source-config))
        token     (or token (client/keychain-token))
        app-token (or app-token (socket/app-token))
        lock      (Object.)
        heard     (atom nil)
        reading   (Object.)   ; held while a reaction is read and delivered
        stopped?  (atom false)
        c         (subscribe! k {:on-event  #(locking reading
                                               (and (not @stopped?) (on-reaction! source-config % token deliver opts)))
                                 :on-status #(locking lock (reset! heard %) (write-health! source-config %))}
                              app-token)]
    ;; A status heard since subscribing is newer than what subscribe! answered.
    (locking lock (when-not @heard (write-health! source-config c)))
    {:stop! (fn []
              (reset! stopped? true)
              (unsubscribe! k)
              (locking reading)
              ;; Gone before the connection closes, it hears no :closed: say it stopped listening.
              (locking lock
                (write-health! source-config
                               (merge (select-keys (or @heard c) [:last-connected-at])
                                      {:state :stopped :since (clock/now-iso)}))))}))

(def events
  "What this source delivers: one variant, an owled thread — keyed by its root, its text the
   transcript, the reacted message's ts beside it."
  [:map [:kind [:= "thread-owled"]] [:adapter [:= :slack-message]] [:id :string] [:ts :string]
   [:reacted-ts :string] [:channel :string] [:url [:maybe :string]] [:title :string]
   [:text :string] [:user [:maybe :string]] [:once-per-ref? [:= true]]])

(defn ^{:malli/schema [:=> [:cat] :any]}
  register! []
  (sources/register-source!
   {:type   :slack-events
    :schema [:map
             [:type    [:= :slack-events]]
             [:project keyword?]
             [:emoji   {:optional true} string?]
             [:poll    {:optional true} string?]]
    :events events
    :start! (fn [source-config deliver] (start-instance! source-config deliver {}))}))
