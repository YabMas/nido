(ns nido.coordinator.source.registry-test
  (:require
   [clojure.test :refer [deftest is]]
   [nido.coordinator.source.registry :as sources]))

(defn- reset-registry! [] (reset! (var-get #'nido.coordinator.source.registry/!registry) {}))

(deftest register-and-lookup-round-trip
  (reset-registry!)
  (sources/register-source! {:type    :test-src
                             :schema  [:map [:foo string?]]
                             :events  [:map [:bar string?]]
                             :start!  (fn [_ _] {:stop! (fn [])})})
  (let [src (sources/lookup :test-src)]
    (is (= [:map [:foo string?]] (:schema src)))
    (is (= [:map [:bar string?]] (:events src)))
    (is (fn? (:start! src)))))

(deftest lookup-nil-for-unknown
  (reset-registry!)
  (is (nil? (sources/lookup :no-such-source))))

(deftest config-hash-is-deterministic
  (is (= (sources/config-hash {:database "abc" :view "v" :poll "5m"})
         (sources/config-hash {:poll "5m" :view "v" :database "abc"}))))

(deftest config-hash-strips-type
  (is (= (sources/config-hash {:database "abc" :poll "5m"})
         (sources/config-hash {:type :notion-view :database "abc" :poll "5m"}))))

(deftest config-hash-differs-for-different-configs
  (is (not= (sources/config-hash {:database "a"})
            (sources/config-hash {:database "b"}))))

(deftest config-hash-is-12-hex-chars
  (is (re-matches #"[0-9a-f]{12}" (sources/config-hash {:database "abc"}))))

(deftest two-source-types-configured-alike-keep-a-state-each
  ;; A :github and a :notion-pages instance of one project polling alike: GitHub's auth refusal
  ;; opens GitHub's breaker only, and each keeps its own state.
  (let [tmp (babashka.fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-root (constantly (str tmp))]
        (nido.coordinator.record.state/ensure-dirs!)
        (let [gh {:type :github :project :brian :poll "5m"}
              np {:type :notion-pages :project :brian :poll "5m"}
              p1 (sources/poller gh (fn [_] {:result {:error :auth} :state {:merged-cursor "c"}}) {:manual? true})
              p2 (sources/poller np (fn [_] {:result :ok :state {:pages {"P" {}}}}) {:manual? true})]
          ((:poll-now! p1))
          ((:poll-now! p2))
          (let [gs (nido.coordinator.source.state/read-state (sources/state-key gh))
                ns (nido.coordinator.source.state/read-state (sources/state-key np))]
            (is (= :open (:breaker gs)))
            (is (nil? (:breaker ns)) "the Notion pages poller's breaker is not GitHub's")
            (is (= "c" (:merged-cursor gs)))
            (is (nil? (:merged-cursor ns)) "nor its cursor"))))
      (finally (babashka.fs/delete-tree tmp)))))

(deftest a-state-kept-under-the-untyped-key-is-carried-over
  (let [tmp (babashka.fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-root (constantly (str tmp))]
        (nido.coordinator.record.state/ensure-dirs!)
        (let [sc {:type :slack-channel :project :brian :channel "C1"}]
          (nido.coordinator.source.state/write-state! (sources/config-hash sc) {:type :slack-channel :last-seen-ts "1.0"})
          (is (= (sources/state-key sc) (sources/adopt-state! sc)))
          (is (= "1.0" (:last-seen-ts (nido.coordinator.source.state/read-state (sources/state-key sc)))))))
      (finally (babashka.fs/delete-tree tmp)))))

(deftest a-pending-delivery-that-fails-again-is-kept-and-holds-the-pass
  ;; [catch-up-or-say-so]: an event a stopped pass may have made durable stays pending, and the
  ;; adapter's pass waits, until delivering it again answers durably — only then is it advanced by.
  (let [tmp (babashka.fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-root (constantly (str tmp))]
        (nido.coordinator.record.state/ensure-dirs!)
        (let [sc      {:type :github :project :brian :poll "5m"}
              k       (sources/state-key sc)
              read    #(nido.coordinator.source.state/read-state k)
              answer  (atom :failed)
              passes  (atom 0)
              pending {:event {:event-id "e1"} :advance [[[:assigned 1]]]}
              p       (sources/poller sc (fn [s] (swap! passes inc) {:result :ok :state {:seen (:assigned s)}})
                                      {:manual? true :deliver (fn [_] @answer)})]
          (nido.coordinator.source.state/write-state! k {:assigned {1 :a} :pending pending})
          ((:poll-now! p))
          (is (= pending (:pending (read))) "a failed recovery keeps the pending")
          (is (= {1 :a} (:assigned (read))) "and advances nothing")
          (is (zero? @passes) "and runs no pass over a baseline behind the queue")
          (reset! answer :duplicate)
          ((:poll-now! p))
          (is (nil? (:pending (read))))
          (is (= {} (:assigned (read))) "advanced once the event is known durable")
          (is (= 1 @passes))))
      (finally (babashka.fs/delete-tree tmp)))))

(deftest a-pass-cannot-answer-an-advanced-path-back
  ;; [catch-up-or-say-so]: a path a pass advanced through deliver-advancing! or advance! is the
  ;; poller's. A state the pass answers under it — a fallback rebuilt from the state the pass
  ;; started from — never moves it back; only a later advance! moves it, and the other keys the
  ;; pass answers are taken as answered.
  (let [tmp (babashka.fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-root (constantly (str tmp))]
        (nido.coordinator.record.state/ensure-dirs!)
        (let [sc   {:type :github :project :brian :poll "5m"}
              k    (sources/state-key sc)
              read #(nido.coordinator.source.state/read-state k)
              p    (sources/poller
                    sc
                    (fn [prior]
                      (sources/deliver-advancing! (constantly :delivered) {:event-id "e1"} [[[:cursor :a] 2]])
                      (sources/advance! [[[:held] [1 2]]])
                      (sources/advance! [[[:held] [2]]])
                      {:result :ok :state {:cursor (:cursor prior) :held [1 2 3] :other :answered}})
                    {:manual? true :deliver (constantly :delivered)})]
          (nido.coordinator.source.state/write-state! k {:cursor {:a 1 :b 1}})
          ((:poll-now! p))
          (is (= {:a 2 :b 1} (:cursor (read))) "the delivered advance stands over the answered baseline")
          (is (= [2] (:held (read))) "the last advance wins over the answer")
          (is (= :answered (:other (read))) "a path nothing advanced is the pass's to answer")))
      (finally (babashka.fs/delete-tree tmp)))))

(deftest a-replacement-pass-waits-for-the-stopped-instances-pass-in-flight
  ;; [catch-up-or-say-so]: :stop! waits for a pass in flight only so long, so the instance started
  ;; in its place on the same state-key must wait too: its pass reads what the stopped one wrote,
  ;; never runs beside it and is never overwritten by it.
  (let [tmp (babashka.fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-root (constantly (str tmp))]
        (nido.coordinator.record.state/ensure-dirs!)
        (let [sc      {:type :github :project :brian :poll "5m"}
              k       (sources/state-key sc)
              read    #(nido.coordinator.source.state/read-state k)
              entered (promise)
              release (promise)
              old     (sources/poller sc (fn [_] (deliver entered true) @release
                                           {:result :ok :state {:cursor :old}})
                                      {:manual? true})
              seen    (atom nil)
              new     (sources/poller sc (fn [s] (reset! seen (:cursor s)) {:result :ok :state {:cursor :new}})
                                      {:manual? true})
              in-old  (future ((:poll-now! old)))]
          @entered
          ((:stop! old))
          (let [in-new (future ((:poll-now! new)))]
            (Thread/sleep 200)
            (is (nil? @seen) "the replacement's pass waits while the stopped one's is in flight")
            (deliver release true)
            @in-old @in-new
            (is (= :old @seen) "and then reads what the stopped pass wrote")
            (is (= :new (:cursor (read))) "whose write the replacement's follows, not the other way"))))
      (finally (babashka.fs/delete-tree tmp)))))

;; [halt-is-downtime]: a stop returns once the pass under way has ended — cut short by the stop, it
;; is no failure of the source — or, where the pass does not end, after its limit, and says so.
(deftest a-stop-returns-once-the-pass-under-way-has-ended
  (let [tmp (babashka.fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-root (constantly (str tmp))]
        (nido.coordinator.record.state/ensure-dirs!)
        (let [sc      {:type :github :project :brian :poll "5m"}
              state   #(nido.coordinator.source.state/read-state (sources/state-key sc))
              entered (promise)
              ended   (atom false)
              p       (sources/poller sc (fn [_]
                                           (deliver entered true)
                                           (try (Thread/sleep 60000)
                                                (finally
                                                  ;; what a pass does on its way out, uninterrupted
                                                  (Thread/interrupted)
                                                  (Thread/sleep 300)
                                                  (reset! ended true))))
                                      {})]
          @entered
          ((:stop! p))
          (is @ended "no pass of the instance runs once :stop! has returned")
          (is (some? (state)))
          (is (zero? (or (:consecutive-failures (state)) 0)) "a pass cut short counts toward no breaker")))
      (finally (babashka.fs/delete-tree tmp)))))

(deftest a-pass-that-does-not-end-is-said-when-the-stop-stops-waiting
  (let [tmp (babashka.fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-root (constantly (str tmp))]
        (nido.coordinator.record.state/ensure-dirs!)
        (let [sc      {:type :github :project :brian :poll "5m"}
              entered (promise)
              release (promise)
              left    (promise)
              p       (sources/poller sc (fn [_]
                                           (deliver entered (Thread/currentThread))
                                           (while (not (realized? release))
                                             (try (Thread/sleep 20) (catch InterruptedException _ nil)))
                                           (deliver left true)
                                           {:result :ok :state {}})
                                      {:stop-ms 200})
              err     (java.io.StringWriter.)]
          @entered
          (binding [*err* err] ((:stop! p)))
          (is (not (realized? left)) "the stop did not wait for ever")
          (is (re-find #"github pass still running" (str err)))
          (deliver release true)
          (is (deref left 5000 nil))
          ;; the pass still writes its state on the way out, so the directory goes only after it
          (.join ^Thread @entered 5000)
          (is (not (.isAlive ^Thread @entered)))))
      (finally (babashka.fs/delete-tree tmp)))))
