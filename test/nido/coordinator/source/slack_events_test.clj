(ns nido.coordinator.source.slack-events-test
  "The daemon's one Socket Mode connection, shared by every Slack instance, and the :slack-events
   adapter that delivers an owled thread from the socket's callback, acking only once delivered."
  (:require [clojure.test :refer [deftest is use-fixtures testing]]
            [babashka.fs :as fs]
            [nido.platform.core :as core]
            [nido.coordinator.record.state :as cstate]
            [nido.coordinator.source.registry :as sources]
            [nido.coordinator.source.state :as sst]
            [nido.coordinator.source.slack-events :as se]
            [nido.slack.client :as client]
            [nido.slack.socket :as socket]))

(use-fixtures :each
  (fn [t] (let [d (fs/create-temp-dir)]
            (with-redefs [core/nido-root (fn [] (str d))]
              (cstate/ensure-dirs!) (t)))))

(def sc {:type :slack-events :project :brian :emoji "owl"})

(def thread
  {"1.1" [{:ts "1.1" :user "U1" :text "export hangs" :thread_ts "1.1"}
          {:ts "1.2" :user "U2" :text "me too" :thread_ts "1.1"}]
   ;; Slack answers a reply's ts with the reply alone; its :thread_ts names the root.
   "1.2" [{:ts "1.2" :user "U2" :text "me too" :thread_ts "1.1"}]})

(defn- stubbed [f]
  (with-redefs [client/conversations-replies (fn [_ ts _] {:messages (get thread ts)})
                client/users-info            (fn [u _] ({"U1" "ann"} u))
                client/chat-permalink        (fn [_ _ _] "https://perma")]
    (f)))

(defn- owl [ts] {:kind :reaction :channel "C1" :ts ts :user "U9" :reaction "owl"})

(defn- collecting [out answer] (fn [e] (swap! out conj e) answer))

(deftest an-owl-on-a-reply-delivers-the-whole-thread-keyed-by-its-root
  (stubbed
   (fn []
     (let [out (atom [])]
       (is (true? (se/on-reaction! sc (owl "1.2") "tok" (collecting out :delivered))))
       (is (= 1 (count @out)))
       (let [{:keys [event-id payload] :as e} (first @out)]
         (is (= :slack-events (:type e)))
         (is (= "C1|1.2" event-id) "the event is the reacted message")
         (is (= "slack-C1-1.1" (:id payload)) "its payload is keyed by the thread")
         (is (= "1.2" (:reacted-ts payload)))
         (is (true? (:once-per-ref? payload)))
         (is (= "ann: export hangs\n\nU2: me too" (:text payload)))
         (is (= "https://perma" (:url payload))))))))

(deftest a-duplicate-may-be-acked-and-a-failed-delivery-may-not
  (stubbed
   (fn []
     (is (true? (se/on-reaction! sc (owl "1.1") "tok" (constantly :duplicate))))
     (is (true? (se/on-reaction! sc (owl "1.1") "tok" (constantly :rejected))))
     (is (false? (se/on-reaction! sc (owl "1.1") "tok" (constantly :failed)))
         "unacked, so Slack redelivers it"))))

(deftest other-emoji-and-other-events-deliver-nothing-and-are-acked
  (let [out (atom [])]
    (is (true? (se/on-reaction! sc (assoc (owl "1.1") :reaction "eyes") "tok" (collecting out :delivered))))
    (is (true? (se/on-reaction! sc {:kind :message :channel "C1" :ts "3.0"} "tok" (collecting out :delivered))))
    (is (empty? @out))))

(deftest an-unreadable-thread-is-retried-then-left-unacked
  (let [calls (atom 0) out (atom [])]
    (with-redefs [client/conversations-replies (fn [_ _ _] (swap! calls inc) {:error :rate-limit})]
      (is (false? (se/on-reaction! sc (owl "1.1") "tok" (collecting out :delivered)
                                   {:attempts 3 :retry-ms 1})))
      (is (= 3 @calls))
      (is (empty? @out)))))

(deftest one-connection-is-shared-by-every-slack-instance
  (let [connects (atom 0) closes (atom 0) on-event (atom nil)]
    (with-redefs [socket/connect! (fn [_ f _] (swap! connects inc) (reset! on-event f) #(swap! closes inc))]
      (stubbed
       (fn []
         (let [got-a (atom []) got-b (atom [])
               a (se/start-instance! sc (collecting got-a :delivered) {:token "t" :app-token "x"})
               b (se/start-instance! (assoc sc :project :nido) (collecting got-b :delivered)
                                     {:token "t" :app-token "x"})]
           (is (= 1 @connects) "one connection, whichever instance started first")
           (is (true? (@on-event (owl "1.1"))) "acked once every instance answered")
           (is (= 1 (count @got-a)) "every running instance receives the event")
           (is (= 1 (count @got-b)))
           (testing "an envelope is not acked while one instance's delivery failed"
             (let [c (se/start-instance! (assoc sc :project :third) (constantly :failed)
                                         {:token "t" :app-token "x" :attempts 1})]
               (is (false? (@on-event (owl "1.1"))))
               ((:stop! c))))
           ((:stop! a))
           (is (zero? @closes) "the connection stays while an instance runs")
           ((:stop! b))
           (is (= 1 @closes) "the last to go closes it")))))))

(deftest it-says-it-is-push-only-and-how-its-connection-stands
  (with-redefs [socket/connect! (fn [_ _ _] (throw (ex-info "must not connect" {})))
                socket/app-token (fn [] nil)]
    (let [h  (se/start-instance! sc (fn [_]) {:token "t"})
          st (sst/read-state (sources/state-key sc))]
      (is (true? (:push-only? st)) "it cannot catch up, and says so")
      (is (= :no-app-token (-> st :connection :error)))
      (is (= :open (:breaker st)) "a refused connection shows as an open breaker")
      ((:stop! h)))))

(deftest a-stopped-instance-does-not-read-as-connected
  ;; It leaves before the connection closes and hears no :closed: its health says it stopped.
  (with-redefs [se/subscribe!   (fn [_ _ _] {:state :open :since "s" :last-connected-at "s"})
                se/unsubscribe! (fn [_] nil)]
    (let [h (se/start-instance! sc (constantly :delivered) {:token "t" :app-token "x"})]
      (is (= :open (-> (sst/read-state (sources/state-key sc)) :connection :state)))
      ((:stop! h))
      (let [c (:connection (sst/read-state (sources/state-key sc)))]
        (is (= :stopped (:state c)))
        (is (= "s" (:last-connected-at c)))))))

;; [halt-is-downtime]: a stop returns once the reaction being read has been dealt with, and a
;; reaction handed over after it is neither read nor acked.
(deftest a-stop-waits-for-the-reaction-being-read
  (let [entered (promise) release (promise) reads (atom 0) handlers (atom nil)]
    (with-redefs [se/subscribe!   (fn [_ hs _] (reset! handlers hs) {:state :open :since "s"})
                  se/unsubscribe! (fn [_] nil)
                  se/on-reaction! (fn [& _] (swap! reads inc) (deliver entered true) @release true)]
      (let [h       (se/start-instance! sc (constantly :delivered) {:token "t" :app-token "x"})
            reading (future ((:on-event @handlers) {:kind :reaction}))
            _       (deref entered 5000 nil)
            stop    (future ((:stop! h)) :stopped)]
        (is (= ::waiting (deref stop 200 ::waiting)) "the stop waits for the reaction under way")
        (deliver release true)
        (is (= :stopped (deref stop 5000 ::waiting)))
        (is (true? @reading))
        (is (not ((:on-event @handlers) {:kind :reaction})) "a later one is left for Slack to redeliver")
        (is (= 1 @reads) "and not read")))))

(deftest a-restarted-instance-still-says-when-it-last-held-its-connection
  ;; [catch-up-or-say-so]: a push-only adapter states since when it last held its connection — a
  ;; restart whose new connection has not opened yet does not erase it.
  (with-redefs [se/subscribe!   (fn [_ _ _] {:state :open :since "s" :last-connected-at "s"})
                se/unsubscribe! (fn [_] nil)]
    ((:stop! (se/start-instance! sc (constantly :delivered) {:token "t" :app-token "x"}))))
  (with-redefs [se/subscribe!   (fn [_ _ _] {:state :connecting :since "later"})
                se/unsubscribe! (fn [_] nil)]
    (let [h (se/start-instance! sc (constantly :delivered) {:token "t" :app-token "x"})
          c (:connection (sst/read-state (sources/state-key sc)))]
      (is (= :connecting (:state c)))
      (is (= "s" (:last-connected-at c)))
      ((:stop! h)))))
