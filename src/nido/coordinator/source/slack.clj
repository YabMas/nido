(ns nido.coordinator.source.slack
  "The :slack-channel source plugin. Polls a Slack channel via
   conversations.history, watermarks on message ts, and emits one event per
   new top-level message.

   Cold start: the first poll seeds the watermark to the channel's newest ts
   and emits nothing, so turning the trigger on does not replay the backlog.
   Subsequent polls page (newest-first) until has_more is false, then emit
   qualifying messages oldest-first and advance the watermark to the max ts.

   See spec §Polling & identity mechanics."
  (:require
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]
   [nido.slack.client :as client]))

(def ^:private default-subtypes-skip #{"channel_join" "channel_leave" "channel_topic"
                                       "channel_purpose" "channel_name" "channel_archive"})
(def ^:private max-pages 10)

(defn- ts> [a b]
  (and a (or (nil? b) (pos? (compare (bigdec a) (bigdec b))))))

(defn- qualifies?
  "A top-level user/bot message that is not a skipped system subtype."
  [skip {:keys [subtype ts]}]
  (and ts (not (contains? skip subtype))))

(defn- fetch-since
  "Page conversations.history (newest-first) collecting all messages after
   `oldest`. Returns {:messages [...]} (newest-first) or {:error :kw}."
  [channel token oldest]
  (loop [cursor nil, acc [], pages 0]
    (let [resp (client/conversations-history channel token
                                             (cond-> {} oldest (assoc :oldest oldest)
                                                        cursor (assoc :cursor cursor)))]
      (if (:error resp)
        resp
        (let [acc' (into acc (:messages resp))]
          (if (and (:has_more resp) (:next_cursor resp) (< (inc pages) max-pages))
            (recur (:next_cursor resp) acc' (inc pages))
            {:messages acc'}))))))

(defn ^{:malli/schema [:=> [:cat :map :any :any] :map]}
  poll-once!
  "One pass for a source-config: read the prior state (its ts cursor), and return the state to
   persist, its :last-poll-result the pass's result for the poller helper's breaker. With no
   cursor it seeds at the channel's newest ts and delivers nothing; else it delivers each
   qualifying message after the cursor, oldest first, and advances the cursor only past what
   deliver! did not answer :failed for. source-config must have :project, :channel."
  [source-config token emit-fn]
  (let [hash        (sources/config-hash source-config)
        prior-state (or (sst/read-state hash) {})
        channel     (:channel source-config)
        skip        (or (:subtypes-skip source-config) default-subtypes-skip)
        base        (assoc prior-state :type :slack-channel :source-config source-config
                           :last-polled-at (clock/now-iso))
        watermark   (:last-seen-ts prior-state)
        resp        (fetch-since channel token watermark)]
    (if (:error resp)
      (assoc base :last-poll-result (cond-> {:error (:error resp)} (:detail resp) (assoc :detail (:detail resp))))
      (let [msgs   (->> (:messages resp)
                        (filter #(qualifies? skip %))
                        ;; Exclude messages at or before the watermark: Slack's oldest param is
                        ;; exclusive but stubs (and edge cases) may still return the boundary.
                        (filter #(ts> (:ts %) watermark))
                        (sort-by :ts #(compare (bigdec %1) (bigdec %2))))  ; oldest-first
            newest (reduce (fn [m {:keys [ts]}] (if (ts> ts m) ts m)) watermark (:messages resp))]
        (if (nil? watermark)
          (assoc base :last-seen-ts (or newest "0") :last-poll-result :ok)
          ;; Advance past each delivered message in order, stopping at the first :failed.
          (let [cursor (reduce (fn [cursor m]
                                 (let [permalink (client/chat-permalink channel (:ts m) token)]
                                   (if (= :failed (emit-fn (client/normalise-message channel m permalink)))
                                     (reduced [:failed cursor])
                                     (:ts m))))
                               watermark msgs)]
            (if (vector? cursor)
              (assoc base :last-seen-ts (second cursor) :last-poll-result {:error :deliver-failed})
              (assoc base :last-seen-ts (or newest watermark) :last-poll-result :ok))))))))

(defn ^{:malli/schema [:function [:=> [:cat :map :any] :map] [:=> [:cat :map :any :map] :map]]}
  start-instance!
  "Start one instance on `deliver`: a poller of its own (`sources/poller`). `opts` are the
   poller's; :token bypasses the keychain read (tests)."
  ([source-config deliver] (start-instance! source-config deliver {}))
  ([source-config deliver {:keys [token] :as opts}]
   (let [token (or token (client/keychain-token))
         emit  (fn [payload]
                 (deliver {:type :slack-channel :source-config source-config :event-id (:id payload) :payload payload}))]
     (sources/poller source-config
                     (fn [_] (let [st (poll-once! source-config token emit)]
                               {:result (:last-poll-result st) :state st}))
                     opts))))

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
    :events [:map [:source [:= :slack-channel]] [:id string?]]
    :start! (fn [source-config deliver] (start-instance! source-config deliver {}))}))
