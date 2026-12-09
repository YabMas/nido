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
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.record.workstream :as workstream]
   [nido.coordinator.source.notion-cache :as notion-cache]
   [nido.coordinator.work :as work]
   [nido.notion.client :as notion]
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

(defn- concurrently
  "Send `reqs` through `wrapped` at once while its handler is held at `gate`: the first is let in,
   the rest arrive while it computes, then the gate opens. Answers each request's response, or the
   exception it threw."
  [wrapped entered gate reqs]
  (let [[first-req & more] reqs
        first-f (future (try (wrapped first-req) (catch Throwable t t)))]
    (.await ^java.util.concurrent.CountDownLatch entered)
    (let [more-fs (mapv (fn [r] (future (try (wrapped r) (catch Throwable t t)))) more)]
      ;; Let every later request reach the in-flight computation before it finishes.
      (Thread/sleep 300)
      (.countDown ^java.util.concurrent.CountDownLatch gate)
      (into [@first-f] (map deref) more-fs))))

(defn- counting-handler
  "A handler that counts its computations and holds each at `gate` once it has started, answering
   (or throwing) what `answer` makes of the computation's number."
  [n entered gate answer]
  (fn [_]
    (let [i (swap! n inc)]
      (.countDown ^java.util.concurrent.CountDownLatch entered)
      (.await ^java.util.concurrent.CountDownLatch gate)
      (answer i))))

(defn- poll [uri & {:keys [qs cookie]}]
  (cond-> {:request-method :get :uri uri}
    qs     (assoc :query-string qs)
    cookie (assoc :headers {"cookie" cookie})))

(deftest identical-overlapping-polls-share-one-computation
  ;; [one-computation-per-poll], shown by [poll-read-path-verified]: the fragment's computations
  ;; counted under concurrent identical requests.
  (doseq [uri ["/_fragment/needs" "/_fragment/workstreams" "/_fragment/workstream/brian/ws-1"]]
    (testing uri
      (let [n (atom 0) entered (java.util.concurrent.CountDownLatch. 1) gate (java.util.concurrent.CountDownLatch. 1)
            wrapped (server/coalesce-polls (counting-handler n entered gate (fn [i] {:status 200 :body (str "computation " i)})))
            ;; Same path, query string and focus cookie; another cookie beside it is not read.
            reqs    [(poll uri :qs "sel=brian:ws-1" :cookie "nido-focus=brian")
                     (poll uri :qs "sel=brian:ws-1" :cookie "nido-focus=brian; nido-chat=open")
                     (poll uri :qs "sel=brian:ws-1" :cookie "other=1; nido-focus=brian")
                     (poll uri :qs "sel=brian:ws-1" :cookie "nido-focus=brian")]
            resps   (concurrently wrapped entered gate reqs)]
        (is (= 1 @n) "four overlapping requests, one computation")
        (is (apply = {:status 200 :body "computation 1"} resps) "each answered with its response")
        (let [after (wrapped (first reqs))]
          (is (= 2 @n) "a request after it finished computes afresh")
          (is (= "computation 2" (:body after))))))))

(deftest polls-that-read-differently-compute-apart
  (let [n (atom 0) entered (java.util.concurrent.CountDownLatch. 1) gate (java.util.concurrent.CountDownLatch. 1)
        wrapped (server/coalesce-polls (counting-handler n entered gate (fn [i] {:status 200 :body (str i)})))
        resps   (concurrently wrapped entered gate
                              [(poll "/_fragment/workstreams" :cookie "nido-focus=brian")
                               (poll "/_fragment/workstreams" :cookie "nido-focus=nido")
                               (poll "/_fragment/workstreams" :qs "sel=brian:ws-2" :cookie "nido-focus=brian")
                               (poll "/_fragment/needs" :cookie "nido-focus=brian")])]
    (is (= 4 @n) "another focus, query string or fragment is another computation")
    (is (= 4 (count (set (map :body resps)))))))

(deftest a-failed-computation-fails-every-request-sharing-it
  (let [n (atom 0) entered (java.util.concurrent.CountDownLatch. 1) gate (java.util.concurrent.CountDownLatch. 1)
        wrapped (server/coalesce-polls (counting-handler n entered gate (fn [_] (throw (ex-info "the core did not answer" {})))))
        resps   (concurrently wrapped entered gate (repeat 3 (poll "/_fragment/needs")))]
    (is (= 1 @n))
    (is (every? #(and (instance? clojure.lang.ExceptionInfo %) (= "the core did not answer" (ex-message %))) resps)
        "each request rethrows the computation's failure")))

(deftest other-requests-are-never-shared
  (let [n (atom 0) entered (java.util.concurrent.CountDownLatch. 3) gate (java.util.concurrent.CountDownLatch. 1)
        wrapped (server/coalesce-polls (counting-handler n entered gate (fn [i] {:status 200 :body (str i)})))
        fs      (mapv #(future (wrapped %))
                      [{:request-method :post :uri "/_fragment/needs"}
                       (poll "/workstreams")
                       (poll "/_fragment/operations")])]
    (.await entered)
    (.countDown gate)
    (run! deref fs)
    (is (= 3 @n) "a POST, a page and an unlisted fragment each compute")))

(defn- wind-entry
  "A held entry for a finished workstream whose wind-down names `workers`."
  [ws-id workers]
  {:row {:ws-id ws-id :stage :done} :page-id nil :covers #{} :sessions (set workers)
   :settled? true :at-rest? true :gate nil :stamp []
   :wind {:ws-id ws-id :workers (vec workers)}})

(deftest a-selection-refresh-installs-its-workstream-s-own-liveness
  ;; [acting-post-refreshes]: a wind-down's refresh, made before its pending mark clears, takes the
  ;; workstream's stopped sessions out of the winding-down band — and only that workstream's.
  (let [held {:order ["w" "x"] :facts {} :live #{"w-s" "x-s"}
              :entries {"w" (wind-entry "w" ["w-s"]) "x" (wind-entry "x" ["x-s"])}}]
    (with-redefs [notion-cache/project-page-facts (constantly {})
                  work/live-session-names         (constantly #{})
                  nido.coordinator.work/refresh-entry (fn [_ _ e _] e)]
      (let [p (#'work/refresh-one :brian (#'work/index-project :brian held) "w")]
        (is (= #{"x-s"} (:live p)) "the acted workstream's session reads down; the other's is kept as held")
        (is (= ["x"] (map :ws-id (#'work/held-winding-down p))))))))

(defn- sweeping
  "Run one sweep of brian over held value `p0`, reading `facts` and `live` (atoms) as the
   project's page facts and live session names, with `meanwhile` run after the run has read
   everything and before it installs — a refresh made while the sweep computes. The rows' records
   never move (`refresh-entry` keeps each held row). Answers the held value the sweep leaves."
  [p0 facts live meanwhile]
  (let [model  @#'work/model
        before @model]
    (try
      (reset! model {:projects {"brian" p0}})
      (with-redefs [notion-cache/project-page-facts      (fn [_] @facts)
                    work/live-session-names              (fn [_] @live)
                    nido.coordinator.work/refresh-entry  (fn [_ _ e _] e)
                    workstream/ledger-stamp              (fn [_ id] (when (contains? (:entries p0) id) "s"))
                    workstream/over-project              (fn [_ f]
                                                           (let [r (f (map (fn [id] {:id id}) (:order p0)))]
                                                             (meanwhile)
                                                             r))]
        (#'work/sweep-project! :brian))
      (get-in @model [:projects "brian"])
      (finally (reset! model before)))))

(deftest a-sweep-install-carries-its-own-facts-and-liveness-past-a-concurrent-refresh
  ;; [refresh-paths]: a sweep run whose project moved under it installs its page facts and live
  ;; session names all the same; a row something else refreshed meanwhile keeps that reading.
  (let [p0    (#'work/index-project :brian {:order ["w" "x"] :facts {"old" {:br "BR-1"}} :live #{"w-s" "x-s"}
                                            :entries {"w" (wind-entry "w" ["w-s"]) "x" (wind-entry "x" [])}})
        facts (atom {})
        live  (atom #{})
        p     (sweeping p0 facts live
                        (fn []
                          (let [model @#'work/model]
                            (swap! model update-in [:projects "brian"]
                                   #(#'work/index-project :brian (-> %
                                                                      (assoc-in [:entries "x" :row :note] "refreshed")
                                                                      (assoc-in [:read [:entry "x"]] (#'work/next-read!))))))))]
    (is (= {} (:facts p)) "the run's page facts are installed: the bare row it no longer reads is gone")
    (is (= #{} (:live p)) "the run's liveness: nothing re-read any session after it")
    (is (= "refreshed" (get-in p [:entries "x" :row :note])) "the moved row keeps its reading")))

(deftest a-sweep-install-keeps-a-liveness-only-refresh-made-meanwhile
  ;; [acting-post-refreshes] past a sweep: a wind-down's refresh that moves only the live session
  ;; names — its row's stamp unchanged — is not undone by a sweep run that read them before it.
  (let [p0   (#'work/index-project :brian {:order ["w"] :facts {} :live #{"w-s"}
                                           :entries {"w" (wind-entry "w" ["w-s"])}})
        live (atom #{"w-s"})
        p    (sweeping p0 (atom {}) live
                       (fn [] (reset! live #{}) (work/refresh-selected! :brian "w")))]
    (is (= #{} (:live p)) "w-s stays down as the wind-down's refresh read it")
    (is (= [] (#'work/held-winding-down p)))))

(deftest a-sweep-install-keeps-a-reading-re-read-unchanged-meanwhile
  ;; [acting-post-refreshes] past a sweep: S came up outside the dashboard and the sweep read it
  ;; up; a wind-down then stopped it and its refresh read it down — the value already held. That
  ;; reading is newer than the run's, so the install keeps it.
  (let [p0   (#'work/index-project :brian {:order ["w"] :facts {} :live #{}
                                           :entries {"w" (wind-entry "w" ["w-s"])}})
        live (atom #{"w-s"})
        p    (sweeping p0 (atom {}) live
                       (fn [] (reset! live #{}) (work/refresh-selected! :brian "w")))]
    (is (= #{} (:live p)) "the refresh's reading, equal to what was held, is not overwritten")
    (is (= [] (#'work/held-winding-down p))))
  (testing "and a page's facts re-read unchanged by a selection refresh likewise"
    (let [e     (assoc (wind-entry "w" []) :page-id "pg" :covers #{"pg"})
          p0    (#'work/index-project :brian {:order ["w"] :facts {"pg" {:br "BR-1"}} :live #{}
                                              :entries {"w" e}})
          facts (atom {"pg" {:br "BR-1" :status "moved"}})
          p     (sweeping p0 facts (atom #{})
                          (fn [] (reset! facts {"pg" {:br "BR-1"}}) (work/refresh-selected! :brian "w")))]
      (is (= {"pg" {:br "BR-1"}} (:facts p)) "the selection refresh's newer reading of its page stands"))))

(deftest a-bare-row-act-refreshes-the-workstream-that-covers-its-page
  ;; [acting-post-refreshes] for a bare row: its acts are made on the page-id, and what they
  ;; change is the workstream that covers the page — minted by a dismissal or a triage.
  (let [model  @#'work/model
        before @model
        e      (assoc (wind-entry "w" []) :page-id "pg" :covers #{"pg"} :row {:ws-id "w" :stage :triage})
        p0     (#'work/index-project :brian {:order [] :facts {"pg" {:br "BR-1"}} :live #{} :entries {}})]
    (try
      (reset! model {:projects {"brian" p0}})
      (is (= ["pg"] (map :ws-id (:rows p0))) "the page is a bare row")
      (with-redefs [notion-cache/project-page-facts     (constantly {"pg" {:br "BR-1"}})
                    work/live-session-names             (constantly #{})
                    nido.coordinator.work/refresh-entry (fn [_ id e* _] (or e* (when (= "w" id) e)))
                    workstream/ledger-stamp             (fn [_ id] (when (= "w" id) "s"))
                    workstream/find-by-ref-id           (fn [_ br] (when (= "BR-1" br) {:id "w"}))]
        (work/refresh-selected! :brian "pg"))
      (let [p (get-in @model [:projects "brian"])]
        (is (contains? (:entries p) "w") "the covering workstream is held")
        (is (= ["w"] (map :ws-id (:rows p))) "and the bare row it covers is gone"))
      (finally (reset! model before)))))

(def ^:private bare-page
  "A Notion page as the API answers it, untriaged: no workstream covers it."
  {:id         "01234567-89ab-cdef-0123-456789abcdef"
   :url        "https://www.notion.so/bare"
   :properties {"ID"          {:type "unique_id" :unique_id {:prefix "BR" :number 9}}
                "Task result" {:type "title" :title [{:plain_text "Move Licences"}]}
                "Status"      {:type "status" :status {:name "Needs verification"}}}})

(deftest a-bare-row-s-start-triage-is-drawn-on-the-workstream-it-mints
  ;; [acting-post-refreshes] for Start triage on a bare row, with no ref lookup stubbed: the act
  ;; mints the workstream through the core's fire, its ref is the page's ID as normalise-page reads
  ;; it, and the page fact's :br is that same value — so the act's refresh finds the workstream that
  ;; now covers the page and the bare row leaves before the pending mark clears.
  (with-held
    (fn [_ _ _]
      (let [page-id (:id bare-page)
            facts   (notion-cache/pages-snapshot [(notion/normalise-page bare-page)])]
        (with-redefs [notion-cache/project-page-facts (constantly facts)
                      triggers/load-for-project       (fn [_] [{:name :triage-new :skill :triage-bug
                                                                :session-profile :full
                                                                :payload "Triage {{event/title}} {{event/url}}"}])
                      nido.notion.views/facet-properties (constantly nil)
                      notion/keychain-token           (constantly "token")
                      notion/retrieve-page            (fn [_ _] bare-page)
                      server/*run-resolve*            (fn [g] (g))]
          (work/grouped :brian)
          (is (some #(= page-id (:ws-id %)) (work/list-workstreams :brian)) "the page is a bare row")
          (let [refresh  work/refresh-selected!
                pending? (atom ::unseen)]
            (with-redefs [work/refresh-selected! (fn [p id]
                                                   (reset! pending? (contains? (dev/pending-resolve-keys) (str p "/" id)))
                                                   (refresh p id))]
              (server/handle-request {:request-method :post
                                      :uri            (str "/workstreams/brian/" page-id "/gate/start-triage")
                                      :body           (java.io.ByteArrayInputStream. (.getBytes "{}" "UTF-8"))}))
            (is (true? @pending?) "the refresh is made while the act is still pending")
            (is (nil? (dev/current-app-state (str "brian/" page-id))) "and the act settled"))
          (let [minted (workstream/find-by-ref-id :brian "BR-9")
                rows   (work/list-workstreams :brian)]
            (is (some? minted) "the act minted the page's workstream")
            (is (some #(= (:id minted) (:ws-id %)) rows) "the held rows draw it")
            (is (not-any? #(= page-id (:ws-id %)) rows) "and the bare row it covers is gone")))))))

(deftest a-selection-refresh-leaves-other-uncovered-pages-as-held
  ;; [refresh-paths]: a selection refresh made on a bare row's page reaches that page's facts and
  ;; the workstream covering it — no other watched page's bare row, and no other session's liveness.
  (let [model  @#'work/model
        before @model
        e      (assoc (wind-entry "w" ["w-s"]) :page-id "pg" :covers #{"pg"} :row {:ws-id "w" :stage :triage})
        p0     (#'work/index-project :brian {:order [] :facts {"pg" {:br "BR-1"} "other" {:br "BR-2"}}
                                             :live #{"w-s" "x-s"} :entries {}})]
    (try
      (reset! model {:projects {"brian" p0}})
      (with-redefs [notion-cache/project-page-facts     (constantly {"pg" {:br "BR-1"} "other" {:br "BR-2" :status "moved"}})
                    work/live-session-names             (constantly #{})
                    nido.coordinator.work/refresh-entry (fn [_ id e* _] (or e* (when (= "w" id) e)))
                    workstream/ledger-stamp             (fn [_ id] (when (= "w" id) "s"))
                    workstream/find-by-ref-id           (fn [_ br] (when (= "BR-1" br) {:id "w"}))]
        (work/refresh-selected! :brian "pg"))
      (let [p (get-in @model [:projects "brian"])]
        (is (= #{"w" "other"} (set (map :ws-id (:rows p)))) "only the acted page's bare row leaves")
        (is (= {:br "BR-2"} (get-in p [:facts "other"])) "another page's facts stay as held")
        (is (= #{"x-s"} (:live p)) "only the covering workstream's own session is re-read"))
      (finally (reset! model before)))))

(deftest no-refresh-builds-a-project-s-rows
  ;; [render-never-builds]: the first build is the sweep's. A feed delivery or an acting POST on a
  ;; project not yet held makes no build on its own thread; the sweep's build reads the act.
  (with-held
    (fn [_ ws-id _]
      (work/refresh-selected! :brian ws-id)
      (work/refresh-list! :brian)
      (is (not (work/held? :brian)) "neither refresh built brian's rows"))))
