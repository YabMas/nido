(ns nido.ui.server-fleet-test
  "The fleet card's one mutation: down a single idle session."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.session.fleet :as fleet]
   [nido.ui.dev :as dev]
   [nido.ui.held-fixture :as fixture]
   [nido.ui.server :as server]))

(use-fixtures :each fixture/with-nothing-held)

(defn- panel
  "The ops panel once the fleet has been read."
  []
  (let [ask #(:body (server/handle-request {:request-method :get :uri "/_fragment/ops"}))]
    (ask)
    (fixture/settled! :fleet)
    (ask)))

(defn- post [uri]
  (server/handle-request {:request-method :post :uri uri
                          :body (java.io.ByteArrayInputStream. (.getBytes "" "UTF-8"))}))

(deftest down-stops-exactly-the-named-session
  (let [called (atom [])]
    (with-redefs [dev/stop-session! (fn [p s] (swap! called conj [p s]) "brian--x")
                  fleet/snapshot    (fn [& _] [])]
      (let [resp (post "/ops/fleet/brian/impl-br-5559/down")]
        (is (= 200 (:status resp)))
        (is (= [["brian" "impl-br-5559"]] @called)
            "one session, by name — not its workstream")
        (is (str/includes? (:body resp) "ops-panel")
            "and the answer patches the panel the click came from")))))

(deftest a-branch-prefixed-session-name-survives-the-round-trip
  ;; `feat/learning-goals` is a real session name. Unencoded it would split the
  ;; path and address a session called "feat".
  (let [called (atom [])]
    (with-redefs [dev/stop-session! (fn [p s] (swap! called conj [p s]) "brian--learning-goals")
                  fleet/snapshot    (fn [& _] [])]
      (post "/ops/fleet/brian/feat%2Flearning-goals/down")
      (is (= [["brian" "feat/learning-goals"]] @called)))))

(deftest an-in-flight-stop-is-visible-on-the-row
  (let [row {:instance-id "brian--idle" :project "brian" :session "idle"
             :bytes 1000 :candidate? true :signals-ok? true :idle-ms (* 50 3600000)}]
    (testing "stopping"
      (with-redefs [fleet/snapshot          (fn [& _] [row])
                    fleet/candidates        (fn [_] [row])
                    dev/current-app-state   (fn [_] {:state :stopping})]
        (let [body (panel)]
          (is (str/includes? body "stopping"))
          (is (not (str/includes? body "/ops/fleet/brian/idle/down"))
              "no second click while the first is in flight"))))

    (testing "failed keeps the button and says why"
      (with-redefs [fleet/snapshot        (fn [& _] [row])
                    fleet/candidates      (fn [_] [row])
                    dev/current-app-state (fn [_] {:state :failed :error-msg "pg_ctl refused"})]
        (let [body (panel)]
          (is (str/includes? body "pg_ctl refused"))
          (is (str/includes? body "/ops/fleet/brian/idle/down")
              "the action stays retryable"))))))

(def ^:private idle-row
  {:instance-id "brian--idle" :project "brian" :session "idle"
   :bytes 1000 :candidate? true :signals-ok? true :idle-ms (* 50 3600000)})

(defn- ops [] (:body (server/handle-request {:request-method :get :uri "/_fragment/ops"})))

(deftest the-card-is-of-the-sessions-the-core-holds-up
  (let [asked (promise)]
    (with-redefs [fleet/snapshot (fn [_ up?] (deliver asked up?) [])
                  nido.coordinator.work/live-session-names (fn [p] (get {"brian" #{"idle"}} p #{}))]
      (panel)
      (let [up? (deref asked 5000 nil)]
        (is (true? (up? {:project-name "brian" :session-name "idle"})))
        (is (not-any? up? [{:project-name "brian" :session-name "gone"} {:project-name "nido" :session-name "idle"}]))))))

(defn- eventually [pred]
  (loop [n 400] (cond (pred) true (zero? n) false :else (do (Thread/sleep 5) (recur (dec n))))))

(def ^:private down-button "/ops/fleet/brian/idle/down")

(deftest a-stopped-session-is-not-offered-again-from-a-reading-begun-before-the-stop-ended
  (let [up       (atom [idle-row])
        begun    (promise)
        answer   (promise)
        reads    (atom 0)
        ended    (promise)]
    (with-redefs [fleet/snapshot   (fn [& _] (let [rows @up]
                                            ;; the second reading sees the session up, and answers late
                                            (when (= 2 (swap! reads inc))
                                              (deliver begun true)
                                              (deref answer 20000 nil))
                                            rows))
                  fleet/candidates (fn [rows] rows)
                  nido.session.lifecycle/session-coords
                  (fn [s _] {:wt-path (str "/wt/" s) :instance-id (str "brian--" s)})
                  nido.session.engine/read-profile-for-session (constantly nil)
                  nido.session.lifecycle/down! (fn [_ _] (deref ended 20000 nil) (reset! up []))]
      (is (str/includes? (panel) down-button) "idle, it is offered")
      (fixture/aged! :fleet 5000)
      (ops)
      (is (deref begun 20000 false) "a reading has begun with the session up")
      (post down-button)
      (is (not (str/includes? (ops) down-button)) "not while it is being stopped")
      (deliver ended true)
      (is (eventually #(nil? (dev/current-app-state "brian--idle"))) "the stop has ended")
      (testing "from the reading held when it ended"
        (let [body (ops)]
          (is (str/includes? body "stopping"))
          (is (not (str/includes? body down-button)))))
      (testing "from the reading begun before it ended and answered after"
        (deliver answer true)
        (fixture/settled! :fleet)
        (let [body (ops)]
          (is (str/includes? body "stopping"))
          (is (not (str/includes? body down-button)))))
      (testing "a reading begun after it ended is shown as it is"
        (fixture/aged! :fleet 5000)
        (ops)
        (fixture/settled! :fleet)
        (is (= 3 @reads))
        (is (not (str/includes? (ops) "brian/idle")))
        ;; started again, and idle once more
        (reset! up [idle-row])
        (fixture/aged! :fleet 5000)
        (ops)
        (fixture/settled! :fleet)
        (is (str/includes? (ops) down-button) "a session up again is offered again")))))

(deftest a-wound-down-workstreams-session-is-not-offered-from-an-older-reading
  (with-redefs [fleet/snapshot   (fn [& _] [(assoc idle-row :instance-id "brian--wound" :session "wound")])
                fleet/candidates (fn [rows] rows)
                nido.coordinator.work/bring-down! (fn [_ _] {:downed ["wound"]})
                nido.coordinator.work/refresh-selected! (fn [_ _] nil)
                nido.coordinator.work/all-grouped (fn [] [])
                nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                server/read-rail-daemon (fn [] {:state :up})]
    (is (str/includes? (panel) "/ops/fleet/brian/wound/down"))
    (post "/workstreams/brian/ws-1/winddown")
    (is (eventually #(empty? (dev/pending-winddown-keys))))
    (is (not (str/includes? (ops) "/ops/fleet/brian/wound/down")))))

(deftest a-stopped-session-is-not-offered-from-an-older-reading-whatever-its-state-since
  (let [row (assoc idle-row :instance-id "brian--marked" :session "marked")
        button "/ops/fleet/brian/marked/down"]
    (with-redefs [fleet/snapshot   (fn [& _] [row])
                  fleet/candidates (fn [rows] rows)]
      (try
        (is (str/includes? (panel) button))
        (dev/note-stopped! "brian" "marked")
        (doseq [state [:starting :restarting :failed]]
          (testing state
            (dev/set-app-state! "brian--marked" state "did not open its port")
            (let [body (ops)]
              (is (str/includes? body "stopping…"))
              (is (not (str/includes? body button)))
              (is (not (str/includes? body "did not open its port"))))))
        (testing "a reading begun after the stop offers it, with the failure it still carries"
          (fixture/aged! :fleet 5000)
          (ops)
          (fixture/settled! :fleet)
          (let [body (ops)]
            (is (str/includes? body button))
            (is (str/includes? body "did not open its port"))))
        (finally (dev/clear-app-state! "brian--marked"))))))

(deftest a-wind-down-marks-a-session-an-earlier-stop-had-failed-on
  (with-redefs [fleet/snapshot   (fn [& _] [(assoc idle-row :instance-id "brian--retried" :session "retried")])
                fleet/candidates (fn [rows] rows)
                nido.coordinator.work/bring-down! (fn [_ _] {:downed ["retried"]})
                nido.coordinator.work/refresh-selected! (fn [_ _] nil)
                nido.coordinator.work/all-grouped (fn [] [])
                nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                server/read-rail-daemon (fn [] {:state :up})]
    (try
      (dev/set-app-state! "brian--retried" :failed "pg_ctl refused")
      (is (str/includes? (panel) "/ops/fleet/brian/retried/down") "a failed stop stays retryable")
      (post "/workstreams/brian/ws-2/winddown")
      (is (eventually #(empty? (dev/pending-winddown-keys))))
      (let [body (ops)]
        (is (str/includes? body "stopping…"))
        (is (not (str/includes? body "/ops/fleet/brian/retried/down")))
        (is (not (str/includes? body "pg_ctl refused"))))
      (finally (dev/clear-app-state! "brian--retried")))))
