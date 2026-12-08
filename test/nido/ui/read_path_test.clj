(ns nido.ui.read-path-test
  "The dashboard's read path: what a render, a poll and an acting POST do to the rows this process
   holds. Renders draw the held rows as they are and never refresh or build them; a POST that acted
   on a workstream refreshes that workstream before the act reads as done; the pane's question card
   is computed afresh; identical overlapping polls share one computation."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as workstream]
   [nido.coordinator.source.notion-cache :as notion-cache]
   [nido.coordinator.work :as work]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.test.fake-core :as fake-core]
   [nido.ui.dev :as dev]
   [nido.ui.server :as server]))

(defn- with-held
  "Call `(f core ws-id position)` with a fresh nido home holding one brian workstream, a fake core,
   and this process holding its rows with no sweep and no feed — so nothing but what the test
   does moves a held row. `position` is an atom holding the pipeline position the workstream reads
   at; it starts owed to the person, so the workstream's row carries a ledger card."
  [f]
  (let [tmp      (fs/create-temp-dir)
        position (atom {:at :recipe-proposed :next {:stage :approve-recipe :mode :human}})]
    (try
      (with-redefs [core/nido-root                  (constantly (str tmp))
                    project/list-projects           (fn [] {:brian {:directory (str tmp)}})
                    notion-cache/project-page-facts (constantly {})
                    work/live-session-names         (constantly #{})
                    pipeline/of                     (fn [& _] @position)
                    standing/activated?             (constantly true)
                    server/read-rail-daemon         (constantly {:state :up})]
        (cstate/ensure-dirs!)
        (let [w (workstream/create! :brian {:external-refs []})]
          (workstream/append-entry! :brian (:id w) {:kind :scratch} (pr-str {:format :scratch}))
          (fake-core/with-fake-core
            (fn [c]
              (try
                (work/hold! {:sweep? false})
                (f c (:id w) position)
                (finally (work/release!)))))))
      (finally (fs/delete-tree tmp)))))

(defn- carded
  "The ws-ids Needs you cards, as `read-gates` answers them."
  []
  (set (map :ws-id (:gates (work/read-gates)))))

(defn- act-off-the-record!
  "What answering the card does to the workstream's records, made without the dashboard: its
   position no longer owed to the person, and a ledger entry, so its stamp moves."
  [ws-id position]
  (Thread/sleep 15)
  (reset! position {:at :recipe-approved :next {:stage :drain :mode :agent}})
  (workstream/append-entry! :brian ws-id {:kind :note} (pr-str {:format :note :text "answered"})))

(defn- pane-body
  "The pane poll's response body for `ws-id`."
  [ws-id]
  (with-redefs [work/machine-facts        (constantly {})
                dev/ws-session-dev-states (constantly {})]
    (str (:body (server/handle-request
                 {:request-method :get :uri (str "/_fragment/workstream/brian/" ws-id)})))))

(deftest an-acting-post-refreshes-its-workstream-before-the-act-reads-as-done
  ;; [acting-post-refreshes], shown by [poll-read-path-verified]: a gate answered through the
  ;; dashboard is drawn as answered on the next render once its pending mark clears.
  (with-held
    (fn [_ ws-id position]
      (work/grouped :brian)
      (is (contains? (carded) ws-id) "the held row carries the card")
      (testing "an act made off the dashboard leaves the held card as it was: renders refresh nothing"
        (act-off-the-record! ws-id position)
        (is (contains? (carded) ws-id)))
      (testing "answered through the dashboard, the card is gone once the pending mark clears"
        (let [mark-at-refresh (atom ::unseen)
              refresh         work/refresh-selected!]
          (with-redefs [work/resolve-gate!      (fn [& _] {:decision :approved})
                        work/refresh-selected!  (fn [p id]
                                                  (reset! mark-at-refresh
                                                          (contains? (dev/pending-resolve-keys) (str p "/" id)))
                                                  (refresh p id))
                        server/*run-resolve*    (fn [g] (g))]
            (server/handle-request {:request-method :post
                                    :uri            (str "/workstreams/brian/" ws-id "/gate/approve-recipe")
                                    :body           (java.io.ByteArrayInputStream. (.getBytes "{}" "UTF-8"))}))
          (is (true? @mark-at-refresh) "the refresh is made while the act is still pending")
          (is (not (contains? (dev/pending-resolve-keys) (str "brian/" ws-id))) "the mark has cleared")
          (is (not (contains? (carded) ws-id)) "the next render draws the act's effect"))))))

(deftest a-request-thread-act-refreshes-before-it-answers
  (with-held
    (fn [_ ws-id position]
      (work/grouped :brian)
      (act-off-the-record! ws-id position)
      (is (contains? (carded) ws-id))
      (with-redefs [work/pause!              (fn [& _] nil)
                    work/machine-facts        (constantly {})
                    dev/ws-session-dev-states (constantly {})]
        (server/handle-request {:request-method :post :uri (str "/workstreams/brian/" ws-id "/pause")}))
      (is (not (contains? (carded) ws-id)) "the response came back after the refresh"))))

(deftest the-pane-s-question-card-follows-the-records-not-the-held-row
  ;; [pane-gate-from-the-core], shown by [poll-read-path-verified]: a pane drawn while its held
  ;; row still carries a card its records no longer owe draws no card, and one its records newly
  ;; owe is drawn before the held row has it.
  (with-held
    (fn [_ ws-id position]
      (work/grouped :brian)
      (is (some? (work/gate :brian ws-id)) "the records owe the card, as the held row does")
      (is (re-find #"Approve recipe" (pane-body ws-id)) "the pane draws it")
      (act-off-the-record! ws-id position)
      (is (contains? (carded) ws-id) "the held row still carries the card")
      (is (nil? (work/gate :brian ws-id)) "the pane's card follows the records")
      (is (nil? (:gate (work/workstream :brian ws-id))) "and so does the pane's detail")
      (is (not (re-find #"Approve recipe" (pane-body ws-id))) "the pane's poll draws no card")
      (testing "a card the records newly owe is drawn before the held row has it"
        (work/refresh-selected! :brian ws-id)
        (is (not (contains? (carded) ws-id)))
        (Thread/sleep 15)
        (reset! position {:at :recipe-proposed :next {:stage :approve-recipe :mode :human}})
        (workstream/append-entry! :brian ws-id {:kind :note} (pr-str {:format :note :text "again"}))
        (is (not (contains? (carded) ws-id)) "the held row has not caught up")
        (is (some? (work/gate :brian ws-id)) "the pane's card has")))))

(defn- render-routes
  "Every dashboard GET render [renders-make-no-refresh] names, for workstream `ws-id` of brian."
  [ws-id]
  ["/" "/workstreams" (str "/workstreams/brian/" ws-id)
   "/_fragment/needs" "/_fragment/workstreams" (str "/_fragment/workstream/brian/" ws-id)])

(defn- answered-while-locked
  "Each of `uris` GET-rendered while another thread holds brian's held-rows lock, as
   {uri response-or-::blocked}: a render that waits on the lock is ::blocked."
  [uris]
  (let [locked  (java.util.concurrent.CountDownLatch. 1)
        release (java.util.concurrent.CountDownLatch. 1)
        holder  (future (locking (#'work/project-lock "brian")
                          (.countDown locked)
                          (.await release)))]
    (.await locked)
    (try
      (with-redefs [work/machine-facts                (constantly {})
                    dev/ws-session-dev-states         (constantly {})
                    nido.session.chat/transcript      (fn [_] {:items [] :busy? false})]
        (into {} (for [uri uris]
                   [uri (deref (future (server/handle-request {:request-method :get :uri uri}))
                               10000 ::blocked)])))
      (finally (.countDown release) @holder))))

(deftest no-render-refreshes-or-waits-on-the-held-rows-lock
  ;; [renders-make-no-refresh], shown by [poll-read-path-verified].
  (with-held
    (fn [_ ws-id _]
      (work/grouped :brian)
      (with-redefs [work/refresh-list!     (fn [& _] (throw (ex-info "a render refreshed the list" {})))
                    work/refresh-selected! (fn [& _] (throw (ex-info "a render refreshed a row" {})))]
        (doseq [[uri resp] (answered-while-locked (render-routes ws-id))]
          (is (not= ::blocked resp) (str uri " answers while the lock is held"))
          (is (= 200 (:status resp)) uri))))))

(deftest no-render-builds-a-project-s-rows
  ;; [render-never-builds], shown by [poll-read-path-verified]: rendered while the project's first
  ;; build is held back, every render answers, builds nothing, and draws the project as loading.
  (with-held
    (fn [_ ws-id _]
      (is (not (work/held? :brian)) "nothing has built brian's rows yet")
      (let [answers (answered-while-locked (render-routes ws-id))]
        (doseq [[uri resp] answers]
          (is (not= ::blocked resp) (str uri " answers while the build is held back"))
          (is (= 200 (:status resp)) uri))
        (is (not (work/held? :brian)) "and no render built them")
        (is (re-find #"Reading brian(&apos;|')s workstreams" (str (:body (get answers "/_fragment/workstreams"))))
            "the board draws the project as loading, not as one with no workstreams")))))
