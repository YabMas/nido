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
   [nido.slack.client :as client]
   [tasks.nido-coordinator]))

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

(defn- start
  "Start an instance, catching up once, and stop it: no retry it schedules outlives the test."
  [deliver]
  (with-redefs [slack-events/subscribe!   (fn [_ _ _] {:state :open})
                slack-events/unsubscribe! (fn [_] nil)]
    (let [h (slack-src/start-instance! sc deliver {:token "t" :app-token "x"})]
      ((:stop! h))
      h)))

(deftest with-no-cursor-it-starts-at-the-present-and-replays-nothing
  (with-tmp
    (fn [_]
      (let [emitted (atom [])]
        (with-redefs [client/conversations-history (fn [& _] (throw (ex-info "must not read history" {})))]
          (start #(swap! emitted conj %))
          (is (empty? @emitted) "turning a trigger on does not replay the backlog")
          (is (some? (:last-seen-ts (sst/read-state (sources/state-key sc))))))))))

(deftest after-a-restart-it-catches-up-from-its-cursor-oldest-first
  (with-tmp
    (fn [_]
      (sst/write-state! (sources/state-key sc) {:last-seen-ts "1.0"})
      (let [emitted (atom [])]
        (with-redefs [client/conversations-history (stub-history [(msg "3.0" "third") (msg "2.0" "second")
                                                                  (msg "1.0" "first")
                                                                  (msg "2.5" "joined" :subtype "channel_join")])
                      client/chat-permalink         (fn [_ _ _] "u")]
          (start #(do (swap! emitted conj %) :delivered))
          (is (= ["second" "third"] (map #(-> % :payload :text) @emitted)))
          (is (= ["slack-C123-2.0" "slack-C123-3.0"] (map :event-id @emitted)))
          (is (= "3.0" (:last-seen-ts (sst/read-state (sources/state-key sc))))))))))

(deftest a-failed-catch-up-delivery-holds-the-cursor-there
  (with-tmp
    (fn [_]
      (sst/write-state! (sources/state-key sc) {:last-seen-ts "1.0"})
      (with-redefs [client/conversations-history (stub-history [(msg "3.0" "third") (msg "2.0" "second")])
                    client/chat-permalink         (fn [_ _ _] "u")]
        (start (fn [e] (if (= "third" (-> e :payload :text)) :failed :delivered)))
        (is (= "2.0" (:last-seen-ts (sst/read-state (sources/state-key sc)))))))))

(deftest live-messages-arrive-over-the-socket
  (with-tmp
    (fn [_]
      (sst/write-state! (sources/state-key sc) {:last-seen-ts "1.0"})
      (let [emitted (atom []) handlers (atom nil)]
        (with-redefs [slack-events/subscribe!      (fn [_ h _] (reset! handlers h) {:state :open})
                      client/conversations-history (stub-history [])
                      client/chat-permalink        (fn [_ _ _] "u")]
          (let [live-handle (slack-src/start-instance! sc #(do (swap! emitted conj %) :delivered)
                                                       {:token "t" :app-token "x"})
                on-event (:on-event @handlers)
                live     (fn [m] (on-event (merge {:kind :message :channel "C123" :user "U1"} m)))]
            (is (true? (live {:ts "2.0" :text "hello"})))
            (is (true? (live {:ts "2.1" :text "a reply" :thread-ts "2.0"})) "a reply is not top-level")
            (is (true? (live {:ts "2.2" :text "x" :subtype "channel_join"})) "a skipped subtype")
            (is (true? (live {:ts "2.3" :text "edit" :subtype "message_changed"})))
            (is (true? (on-event {:kind :message :channel "OTHER" :ts "2.4" :text "elsewhere"})))
            (is (= ["hello"] (map #(-> % :payload :text) @emitted)) "only its channel's top-level messages")
            (is (= "2.0" (:last-seen-ts (sst/read-state (sources/state-key sc)))))
            (is (false? (slack-src/on-message! sc {:kind :message :channel "C123" :ts "5.0" :text "x"} "t"
                                               (constantly :failed)))
                "a failed delivery leaves the envelope unacked")
            (is (= "2.0" (:last-seen-ts (sst/read-state (sources/state-key sc))))
                "and advances nothing")
            (testing "a reconnect catches up from the cursor"
              (with-redefs [client/conversations-history (stub-history [(msg "4.0" "missed")])]
                ((:on-status @handlers) {:state :open})
                (is (= "missed" (-> @emitted last :payload :text)))))
            (with-redefs [slack-events/unsubscribe! (fn [_] nil)] ((:stop! live-handle)))))))))

(deftest catch-up-pages-until-slack-reports-no-more
  ;; Twelve pages of backlog, newest first: catch-up reads every one before moving the cursor,
  ;; so the oldest messages are delivered rather than skipped.
  (with-tmp
    (fn [_]
      (sst/write-state! (sources/state-key sc) {:last-seen-ts "0.5"})
      (let [emitted (atom [])
            pages   (vec (for [p (range 12)] [(msg (str (- 12 p) ".0") (str "m" (- 12 p)))]))]
        (with-redefs [client/conversations-history
                      (fn [_ _ {:keys [cursor]}]
                        (let [i (if cursor (parse-long cursor) 0)]
                          {:messages (pages i) :has_more (< i 11) :next_cursor (when (< i 11) (str (inc i)))}))
                      client/chat-permalink (fn [_ _ _] "u")]
          (start #(do (swap! emitted conj %) :delivered))
          (is (= (mapv #(str "m" %) (range 1 13)) (mapv #(-> % :payload :text) @emitted)))
          (is (= "12.0" (:last-seen-ts (sst/read-state (sources/state-key sc))))))))))

(deftest a-live-message-does-not-skip-an-unfinished-catch-up
  ;; Catch-up could not read history: the cursor stays behind it, a live message delivered
  ;; meanwhile does not move it past the unread backlog, and catch-up is tried again.
  (with-tmp
    (fn [_]
      (sst/write-state! (sources/state-key sc) {:last-seen-ts "1.0"})
      (let [emitted (atom []) handlers (atom nil) history (atom {:error :ratelimited})]
        (with-redefs [slack-events/subscribe!      (fn [_ h _] (reset! handlers h) {:state :open})
                      slack-events/unsubscribe!    (fn [_] nil)
                      client/conversations-history (fn [& _] @history)
                      client/chat-permalink        (fn [_ _ _] "u")]
          (let [h (slack-src/start-instance! sc #(do (swap! emitted conj %) :delivered)
                                             {:token "t" :app-token "x" :retry-ms 50})]
            (is ((:on-event @handlers) {:kind :message :channel "C123" :user "U1" :ts "5.0" :text "live"}))
            (is (= "1.0" (:last-seen-ts (sst/read-state (sources/state-key sc))))
                "the backlog after 1.0 is still unread")
            (reset! history {:messages [(msg "5.0" "live") (msg "3.0" "backlog")] :has_more false})
            (Thread/sleep 400)
            (is (= ["live" "backlog" "live"] (mapv #(-> % :payload :text) @emitted))
                "the retried catch-up delivers the backlog; the live one again is the queue's duplicate")
            (is (= "5.0" (:last-seen-ts (sst/read-state (sources/state-key sc)))))
            ((:stop! h))))))))

(deftest plugin-is-registered
  (slack-src/register!)
  (is (some? (sources/lookup :slack-channel))))

(deftest a-restart-does-not-trust-the-last-run-s-caught-up
  ;; The last run left the cursor at 1.0, caught up then. Another Slack instance holds the
  ;; connection, so a live message reaches this one the moment it subscribes, before its own
  ;; catch-up: it must not move the cursor past what was missed while this instance was stopped.
  (with-tmp
    (fn [_]
      (sst/write-state! (sources/state-key sc) {:type :slack-channel :last-seen-ts "1.0" :caught-up? true})
      (let [emitted (atom [])]
        (with-redefs [slack-events/subscribe!      (fn [_ h _]
                                                     ((:on-event h) {:kind :message :channel "C123" :user "U1"
                                                                     :ts "5.0" :text "live"})
                                                     {:state :open})
                      slack-events/unsubscribe!    (fn [_] nil)
                      client/conversations-history (stub-history [(msg "5.0" "live") (msg "3.0" "missed")])
                      client/chat-permalink        (fn [_ _ _] "u")]
          (let [h (slack-src/start-instance! sc #(do (swap! emitted conj %) :delivered) {:token "t" :app-token "x"})]
            (is (some #(= "missed" (-> % :payload :text)) @emitted) "what was missed is caught up")
            (is (= "5.0" (:last-seen-ts (sst/read-state (sources/state-key sc)))))
            ((:stop! h))))))))

(deftest a-catch-up-that-delivers-a-message-posted-while-connected-says-live-events-are-missing
  ;; A message posted while the connection was open, long enough ago that its live event should
  ;; have come, and still delivered by catch-up — its identity not taken live — means the Slack
  ;; app sends this channel no message events.
  (with-tmp
    (fn [_]
      (let [now   (quot (System/currentTimeMillis) 1000)
            ts    #(format "%d.000000" (- now %))]
        (sst/write-state! (sources/state-key sc) {:last-seen-ts (ts 900) :open-since-ts (ts 600)
                                                  :connection {:state :open}})
        (with-redefs [client/conversations-history (stub-history [(msg (ts 300) "posted while open")
                                                                  (msg (ts 700) "posted while closed")])
                      client/chat-permalink         (fn [_ _ _] "u")]
          (slack-src/catch-up! sc "t" (constantly :delivered))
          (is (= (ts 300) (-> (sst/read-state (sources/state-key sc)) :live-messages-missing :ts))
              "the message posted while open is named in the source's health")
          (is (re-find #"live message events are not reaching it"
                       (#'tasks.nido-coordinator/source-health (sst/read-state (sources/state-key sc))))))
        (testing "a message caught up before the connection opened says nothing"
          (sst/write-state! (sources/state-key sc) {:last-seen-ts (ts 900) :open-since-ts (ts 100)
                                                    :connection {:state :open}})
          (with-redefs [client/conversations-history (stub-history [(msg (ts 300) "posted before it opened")])
                        client/chat-permalink         (fn [_ _ _] "u")]
            (slack-src/catch-up! sc "t" (constantly :delivered))
            (is (nil? (:live-messages-missing (sst/read-state (sources/state-key sc)))))))))))

(deftest an-instance-joining-an-open-connection-counts-it-open-from-its-own-start
  ;; [one-socket-fans-out]: another Slack instance already holds the connection, so this one hears
  ;; no :open status — what subscribe! answers is its connection. A previous run's open-since is
  ;; not this run's: a message posted while this instance was stopped is not one it missed live.
  (with-tmp
    (fn [_]
      (let [now (quot (System/currentTimeMillis) 1000)
            ts  #(format "%d.000000" (- now %))]
        (sst/write-state! (sources/state-key sc) {:type :slack-channel :last-seen-ts (ts 900)
                                                  :caught-up? true :open-since-ts (ts 2000)
                                                  :connection {:state :open :since "old"}})
        (with-redefs [slack-events/subscribe!      (fn [_ _ _] {:state :open :since "joined"})
                      slack-events/unsubscribe!    (fn [_] nil)
                      client/conversations-history (stub-history [(msg (ts 300) "posted while stopped")])
                      client/chat-permalink        (fn [_ _ _] "u")]
          (let [h (slack-src/start-instance! sc (constantly :delivered) {:token "t" :app-token "x"})
                s (sst/read-state (sources/state-key sc))]
            (is (= {:state :open :since "joined"} (:connection s)) "the joined connection is its health")
            (is (some? (:open-since-ts s)) "open from this instance's start")
            (is (nil? (:live-messages-missing s)) "no false alarm for what was posted while stopped")
            ((:stop! h))
            (let [s (sst/read-state (sources/state-key sc))]
              (is (= :stopped (-> s :connection :state)) "a stopped instance does not read as connected")
              (is (nil? (:open-since-ts s))))))))))

(deftest a-reconnect-catch-up-checks-what-it-reads-against-the-connection-before-it
  ;; [slack-channel-over-socket]: a message posted while an earlier connection was open, and never
  ;; heard live, is missed live though the catch-up that reads it runs on a newer connection — so
  ;; the span a closed connection was open over is kept until a catch-up has checked against it.
  (with-tmp
    (fn [_]
      (let [now      (quot (System/currentTimeMillis) 1000)
            ts       #(format "%d.000000" (- now %))
            on-stat  (atom nil)
            history  (atom [])]
        (sst/write-state! (sources/state-key sc) {:type :slack-channel :last-seen-ts (ts 900) :caught-up? true})
        (with-redefs [slack-events/subscribe!      (fn [_ {:keys [on-status]} _] (reset! on-stat on-status) {:state :open})
                      slack-events/unsubscribe!    (fn [_] nil)
                      client/conversations-history (fn [& _] {:messages @history :has_more false :next_cursor nil})
                      client/chat-permalink        (fn [_ _ _] "u")]
          (let [h (slack-src/start-instance! sc (constantly :delivered) {:token "t" :app-token "x"})]
            (@on-stat {:state :closed})
            (is (= 1 (count (:closed-spans (sst/read-state (sources/state-key sc)))))
                "the span the connection was open over is kept")
            ((:stop! h)))))
      (testing "the catch-up on the next connection names a message posted within that span"
        (let [now (quot (System/currentTimeMillis) 1000)
              ts  #(format "%d.000000" (- now %))]
          (sst/write-state! (sources/state-key sc) {:last-seen-ts (ts 900) :open-since-ts (ts 10)
                                                    :closed-spans [[(ts 600) (ts 100)]]
                                                    :connection {:state :open}})
          (with-redefs [client/conversations-history (stub-history [(msg (ts 300) "posted on the last connection")])
                        client/chat-permalink         (fn [_ _ _] "u")]
            (slack-src/catch-up! sc "t" (constantly :delivered))
            (let [s (sst/read-state (sources/state-key sc))]
              (is (= (ts 300) (-> s :live-messages-missing :ts)))
              (is (nil? (:closed-spans s)) "checked, and dropped once the catch-up reached the present"))))))))
