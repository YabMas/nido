(ns nido.coordinator.source.slack
  "The :slack-channel source plugin: one event per new top-level message of a configured channel.

   It hears its channel's messages as message events of the daemon's one Socket Mode connection
   (`slack-events/subscribe!`), and delivers each that qualifies — a top-level message of its
   channel whose subtype is not skipped — identified by channel and ts. It reads channel history
   only to catch up: when it starts and whenever the connection opens again, from its persisted
   ts cursor to the present, delivering what it missed as the same events. With no cursor it
   starts at the present, so turning a trigger on does not replay the channel's backlog.

   The cursor advances only past a message deliver! did not answer :failed for; a live event
   whose delivery failed is left unacked and puts the instance behind, so its next catch-up reads
   the message again — whatever Slack does with an unacked envelope. A live message moves the
   cursor only while catch-up has reached the present; until one does, catch-up is tried again.

   Live message events reach it only while the Slack app subscribes its bot to message.channels
   and message.groups. A catch-up that delivers a message posted while the connection was open —
   one never heard live — says so in the instance's health (:live-messages-missing), until a live
   message is heard again.

   See spec §Polling & identity mechanics."
  (:require
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.slack-events :as slack-events]
   [nido.coordinator.source.state :as sst]
   [nido.slack.client :as client]
   [nido.slack.socket :as socket]))

(def ^:private default-subtypes-skip #{"channel_join" "channel_leave" "channel_topic"
                                       "channel_purpose" "channel_name" "channel_archive"})

(def ^:private event-only-subtypes
  "Subtypes only a live event carries — an edit, a deletion, a reply's echo on its root. None is a
   message posted, so none qualifies, whatever :subtypes-skip says: history never returned them."
  #{"message_changed" "message_deleted" "message_replied"})

(def ^:private catch-up-retry-ms
  "How long a catch-up that did not reach the present waits before it reads history again."
  60000)

(defn- ts> [a b]
  (and a (or (nil? b) (pos? (compare (bigdec a) (bigdec b))))))

(defn- qualifies?
  "A top-level message — not a reply — whose subtype is not skipped."
  [skip {:keys [subtype ts thread-ts thread_ts]}]
  (let [thread (or thread-ts thread_ts)]
    (and ts
         (or (nil? thread) (= thread ts))
         (not (contains? skip subtype))
         (not (contains? event-only-subtypes subtype)))))

(defn- fetch-since
  "Page conversations.history (newest-first) collecting all messages after
   `oldest`, until Slack reports no more. Returns {:messages [...]} (newest-first) or {:error :kw}."
  [channel token oldest]
  (loop [cursor nil, acc []]
    (let [resp (client/conversations-history channel token
                                             (cond-> {} oldest (assoc :oldest oldest)
                                                        cursor (assoc :cursor cursor)))]
      (if (:error resp)
        resp
        (let [acc' (into acc (:messages resp))]
          (if (and (:has_more resp) (:next_cursor resp))
            (recur (:next_cursor resp) acc')
            {:messages acc'}))))))

(defn- ts-at [ms] (format "%d.%06d" (quot ms 1000) (* 1000 (rem ms 1000))))

(defn- now-ts [] (ts-at (System/currentTimeMillis)))

(defn- now-ts-minus [s] (ts-at (- (System/currentTimeMillis) (* 1000 s))))

(defn- state-key [source-config] (sources/state-key source-config))

(defn- read-state [source-config] (or (sst/read-state (state-key source-config)) {}))

(defn- write-state! [source-config f]
  (let [prior (read-state source-config)]
    (sst/write-state! (state-key source-config)
                      (merge (f prior) {:type :slack-channel :source-config source-config}))))

(defn- behind!
  "Record that catch-up has not reached the present: only `catch-up!` says it has, and a start or
   any change of the connection is a gap it has to read again."
  [source-config]
  (write-state! source-config #(assoc % :caught-up? false)))

(defn- deliver-message!
  "Deliver one qualifying message; answers deliver!'s answer."
  [source-config token deliver m]
  (let [channel   (:channel source-config)
        permalink (client/chat-permalink channel (:ts m) token)
        payload   (assoc (client/normalise-message channel m permalink) :kind "message")]
    (deliver {:type :slack-channel :source-config source-config
              :event-id (:id payload) :payload payload})))

(def ^:private live-grace-s
  "How long after a message is posted its live event may still be on its way: a message caught up
   younger than this may simply have been read before its event arrived."
  60)

(defn- ts-minus [ts s]
  (ts-at (- (long (* 1000 (bigdec ts))) (* 1000 s))))

(defn- unheard-live?
  "Whether a message posted at `ts` and delivered by catch-up — never heard live, or its live
   delivery would have taken its identity first — was posted while the connection was open — since
   `open-since`, or within one of the `closed` spans [from to] a connection was open over before
   — and long enough before now, or before that span's close, that its live event should have
   arrived: the sign that the Slack app does not send this channel's message events (its bot not
   subscribed to message.channels / message.groups)."
  [open-since closed ts]
  (boolean (some (fn [[from to]]
                   (and from (ts> ts from) (ts> (if to (ts-minus to live-grace-s) (now-ts-minus live-grace-s)) ts)))
                 (cons [open-since nil] closed))))

(defn- connection-closed
  "State `s` with the connection no longer open: the span it was open over, if it was, kept in
   :closed-spans until a catch-up that reaches the present has checked what it caught up against
   it."
  [s]
  (cond-> (dissoc s :open-since-ts)
    (:open-since-ts s) (update :closed-spans (fnil conj []) [(:open-since-ts s) (now-ts)])))

(defn ^{:malli/schema [:=> [:cat :map :any :any] :map]}
  catch-up!
  "Read the channel's history from the cursor to the present and deliver every qualifying message
   after it, oldest first, advancing the cursor past each one deliver! did not answer :failed for
   and stopping at the first that it did. With no cursor it starts at the present and reads
   nothing. :caught-up? says whether the cursor reached the present — only then may a live
   message move it (`on-message!`). Answers the state written."
  [source-config token deliver]
  (let [cursor (:last-seen-ts (read-state source-config))]
    (if (nil? cursor)
      (write-state! source-config #(assoc % :last-seen-ts (now-ts) :last-poll-result :ok
                                          :caught-up? true :last-polled-at (clock/now-iso)))
      (let [skip (or (:subtypes-skip source-config) default-subtypes-skip)
            resp (fetch-since (:channel source-config) token cursor)]
        (if (:error resp)
          (write-state! source-config #(assoc % :last-poll-result {:error (:error resp)}
                                              :caught-up? false :last-polled-at (clock/now-iso)))
          (let [msgs   (->> (:messages resp)
                            (filter #(qualifies? skip %))
                            (filter #(ts> (:ts %) cursor))
                            (sort-by :ts #(compare (bigdec %1) (bigdec %2))))
                newest (reduce (fn [m {:keys [ts]}] (if (ts> ts m) ts m)) cursor (:messages resp))
                {open :open-since-ts closed :closed-spans} (read-state source-config)
                missed (volatile! nil)
                [at failed?] (reduce (fn [[at _] m]
                                       (let [answer (deliver-message! source-config token deliver m)]
                                         (when (and (= :delivered answer) (unheard-live? open closed (:ts m)))
                                           (vreset! missed (:ts m)))
                                         (if (= :failed answer)
                                           (reduced [at true])
                                           [(:ts m) false])))
                                     [cursor false] msgs)]
            (write-state! source-config
                          #(cond-> (assoc % :last-seen-ts (if failed? at newest)
                                          ;; Reached the present, every span it read was checked.
                                          :closed-spans (if failed? (:closed-spans %) nil)
                                          :caught-up? (not failed?)
                                          :last-poll-result (if failed? {:error :deliver-failed} :ok)
                                          :last-polled-at (clock/now-iso))
                             @missed (assoc :live-messages-missing
                                            {:ts @missed :noticed-at (clock/now-iso)})))))))))

(defn ^{:malli/schema [:=> [:cat :map :map :any :any] :boolean]}
  on-message!
  "Deliver a live message event when it qualifies for this channel; answer whether its envelope
   may be acked — false only when deliver! answered :failed. A delivered message's ts advances
   the cursor only while it is caught up: behind history not yet read, the cursor stays where
   catch-up left it, and a failed delivery puts it behind, so catch-up reads it again."
  [source-config event token deliver]
  (let [skip (or (:subtypes-skip source-config) default-subtypes-skip)]
    (if-not (and (= :message (:kind event))
                 (= (:channel source-config) (:channel event))
                 (qualifies? skip event))
      true
      (let [answer (deliver-message! source-config token deliver event)]
        (write-state! source-config
                      #(cond
                         (= :failed answer) (assoc % :caught-up? false)
                         (and (:caught-up? %) (ts> (:ts event) (:last-seen-ts %)))
                         (assoc % :last-seen-ts (:ts event) :live-messages-missing nil)
                         :else (assoc % :live-messages-missing nil)))
        (not= :failed answer)))))

(defn ^{:malli/schema [:=> [:cat :map :any :map] :map]}
  start-instance!
  "Subscribe this instance to the daemon's Socket Mode connection and catch up from its cursor,
   then again each time the connection opens, and — while a catch-up has not reached the present,
   or a live delivery failed — again every `catch-up-retry-ms` until one does; answer {:stop!}.
   Opts may carry :token, :app-token and :retry-ms."
  [source-config deliver {:keys [token app-token retry-ms]}]
  (sources/adopt-state! source-config)
  ;; Until catch-up reaches the present, it is behind, and
  ;; the connection a previous run saw is not this run's. A span it saw open and close is kept for
  ;; catch-up to check against; one left open has no known close — the run ended unrecorded — and
  ;; is dropped rather than read as open until now.
  (behind! source-config)
  (write-state! source-config #(dissoc % :connection :open-since-ts))
  (let [k         (str "slack-channel:" (state-key source-config))
        token     (or token (client/keychain-token))
        app-token (or app-token (socket/app-token))
        retry-ms  (or retry-ms catch-up-retry-ms)
        lock      (Object.)
        stopped?  (atom false)
        retrying  (atom false)]
    (letfn [(catch-up []
              (locking lock
                (when-not @stopped?
                  (try (catch-up! source-config token deliver)
                       (catch Throwable t
                         (write-state! source-config (fn [s] (assoc s :caught-up? false :last-poll-result
                                                                    {:error :threw :detail (ex-message t)})))))))
              (when-not (:caught-up? (read-state source-config)) (retry-later!)))
            ;; Behind the present: read history again later, whatever arrives live meanwhile.
            (retry-later! []
              (when (and (not @stopped?) (compare-and-set! retrying false true))
                (future (Thread/sleep (long retry-ms))
                        (reset! retrying false)
                        (when-not @stopped? (catch-up)))))]
      (let [c (slack-events/subscribe!
               k
               {:on-event  #(let [ack? (locking lock (and (not @stopped?) (on-message! source-config % token deliver)))]
                              (when-not ack? (retry-later!))
                              ack?)
                :on-status (fn [c]
                             ;; The connection changed: what it missed meanwhile is unread until caught up —
                             ;; written under the lock, so a catch-up already reading cannot clear it.
                             ;; Since when it is open is what tells a message it never heard live.
                             (locking lock (write-state! source-config
                                                         #(if (= :open (:state c))
                                                            (assoc % :connection c :caught-up? false
                                                                   :open-since-ts (or (:open-since-ts %) (now-ts)))
                                                            (assoc (connection-closed %) :connection c :caught-up? false))))
                             (when (= :open (:state c)) (catch-up)))}
               app-token)]
        ;; Joining a connection another Slack instance holds hears no status until it next
        ;; changes, so what subscribe! answers is this run's connection — unless a status already
        ;; arrived, which is newer. Open now, it is open to this instance from now: a message
        ;; older than that was never this instance's to hear live.
        (locking lock
          (write-state! source-config
                        #(if (:connection %)
                           %
                           (assoc % :connection c
                                  :open-since-ts (when (= :open (:state c)) (now-ts)))))))
      (catch-up)
      {:stop! (fn []
                (reset! stopped? true)
                (slack-events/unsubscribe! k)
                ;; Gone before the connection closes, it hears no :closed: say it stopped listening.
                (locking lock
                  (write-state! source-config
                                #(-> %
                                     connection-closed
                                     (assoc :connection (merge (select-keys (:connection %) [:last-connected-at])
                                                               {:state :stopped :since (clock/now-iso)}))))))})))

(def events
  "What this source delivers: one variant, a qualifying top-level message."
  [:map [:kind [:= "message"]] [:adapter [:= :slack-message]] [:id :string] [:ts :string]
   [:channel :string] [:url [:maybe :string]] [:title :string] [:text :string]
   [:user [:maybe :string]]])

(defn ^{:malli/schema [:=> [:cat] :any]}
  register! []
  (sources/register-source!
   {:type   :slack-channel
    :schema [:map
             [:type    [:= :slack-channel]]
             [:project keyword?]
             [:channel string?]
             [:poll    {:optional true} string?]
             [:subtypes-skip {:optional true} [:set string?]]]
    :events events
    :start! (fn [source-config deliver] (start-instance! source-config deliver {}))}))
