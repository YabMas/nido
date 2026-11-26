(ns nido.coordinator.source.slack-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.slack :as slack-src]
   [nido.coordinator.source.slack-events :as slack-events]
   [nido.coordinator.source.state :as sst]
   [nido.coordinator.record.state :as cstate]
   [nido.slack.client :as client]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private sc {:type :slack-channel :project :brian :channel "C123" :poll "2m"})

(defn- msg [ts text & {:keys [subtype]}]
  (cond-> {:type "message" :ts ts :user "U1" :text text}
    subtype (assoc :subtype subtype)))

(defn- stub-history
  "Returns a one-page conversations-history stub (newest-first)."
  [messages]
  (fn [_chan _tok _opts] {:messages messages :has_more false :next_cursor nil}))

(defn- start [deliver]
  (with-redefs [slack-events/subscribe! (fn [_ _ _] {:state :open})]
    (slack-src/start-instance! sc deliver {:token "t" :app-token "x"})))

(deftest with-no-cursor-it-starts-at-the-present-and-replays-nothing
  (with-tmp
    (fn [_]
      (let [emitted (atom [])]
        (with-redefs [client/conversations-history (fn [& _] (throw (ex-info "must not read history" {})))]
          (start #(swap! emitted conj %))
          (is (empty? @emitted) "turning a trigger on does not replay the backlog")
          (is (some? (:last-seen-ts (sst/read-state (sources/config-hash sc))))))))))

(deftest after-a-restart-it-catches-up-from-its-cursor-oldest-first
  (with-tmp
    (fn [_]
      (sst/write-state! (sources/config-hash sc) {:last-seen-ts "1.0"})
      (let [emitted (atom [])]
        (with-redefs [client/conversations-history (stub-history [(msg "3.0" "third") (msg "2.0" "second")
                                                                  (msg "1.0" "first")
                                                                  (msg "2.5" "joined" :subtype "channel_join")])
                      client/chat-permalink         (fn [_ _ _] "u")]
          (start #(do (swap! emitted conj %) :delivered))
          (is (= ["second" "third"] (map #(-> % :payload :text) @emitted)))
          (is (= ["slack-C123-2.0" "slack-C123-3.0"] (map :event-id @emitted)))
          (is (= "3.0" (:last-seen-ts (sst/read-state (sources/config-hash sc))))))))))

(deftest a-failed-catch-up-delivery-holds-the-cursor-there
  (with-tmp
    (fn [_]
      (sst/write-state! (sources/config-hash sc) {:last-seen-ts "1.0"})
      (with-redefs [client/conversations-history (stub-history [(msg "3.0" "third") (msg "2.0" "second")])
                    client/chat-permalink         (fn [_ _ _] "u")]
        (start (fn [e] (if (= "third" (-> e :payload :text)) :failed :delivered)))
        (is (= "2.0" (:last-seen-ts (sst/read-state (sources/config-hash sc)))))))))

(deftest live-messages-arrive-over-the-socket
  (with-tmp
    (fn [_]
      (sst/write-state! (sources/config-hash sc) {:last-seen-ts "1.0"})
      (let [emitted (atom []) handlers (atom nil)]
        (with-redefs [slack-events/subscribe!      (fn [_ h _] (reset! handlers h) {:state :open})
                      client/conversations-history (stub-history [])
                      client/chat-permalink        (fn [_ _ _] "u")]
          (slack-src/start-instance! sc #(do (swap! emitted conj %) :delivered) {:token "t" :app-token "x"})
          (let [on-event (:on-event @handlers)
                live     (fn [m] (on-event (merge {:kind :message :channel "C123" :user "U1"} m)))]
            (is (true? (live {:ts "2.0" :text "hello"})))
            (is (true? (live {:ts "2.1" :text "a reply" :thread-ts "2.0"})) "a reply is not top-level")
            (is (true? (live {:ts "2.2" :text "x" :subtype "channel_join"})) "a skipped subtype")
            (is (true? (live {:ts "2.3" :text "edit" :subtype "message_changed"})))
            (is (true? (on-event {:kind :message :channel "OTHER" :ts "2.4" :text "elsewhere"})))
            (is (= ["hello"] (map #(-> % :payload :text) @emitted)) "only its channel's top-level messages")
            (is (= "2.0" (:last-seen-ts (sst/read-state (sources/config-hash sc)))))
            (is (false? (slack-src/on-message! sc {:kind :message :channel "C123" :ts "5.0" :text "x"} "t"
                                               (constantly :failed)))
                "a failed delivery leaves the envelope unacked")
            (is (= "2.0" (:last-seen-ts (sst/read-state (sources/config-hash sc))))
                "and advances nothing"))
          (testing "a reconnect catches up from the cursor"
            (with-redefs [client/conversations-history (stub-history [(msg "4.0" "missed")])]
              ((:on-status @handlers) {:state :open})
              (is (= "missed" (-> @emitted last :payload :text))))))))))

(deftest plugin-is-registered
  (slack-src/register!)
  (is (some? (sources/lookup :slack-channel))))
