(ns nido.ui.server-drains-test
  "Every drains-page response renders under the scope it was requested from, and the page's start of
   a drain routes through lane-drain's start."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.work :as work]
   [nido.ui.server :as server]))

(defn- post [uri qs body]
  (server/handle-request {:request-method :post :uri uri :query-string qs
                          :body (java.io.ByteArrayInputStream. (.getBytes (str body) "UTF-8"))}))

(deftest a-drain-act-answers-the-tab-it-was-posted-from
  (let [acts (atom [])]
    (with-redefs [work/drain-act!    (fn [_ _ act arg] (swap! acts conj [act arg]) {:refused "nope"})
                  work/drain-census! (fn [& _] (swap! acts conj [:census]) {:started true})
                  work/drain         (fn [_ _] nil)]
      (doseq [uri ["/drains/brian/d1/approve/3" "/drains/brian/d1/land/s1" "/drains/brian/d1/close"]]
        (testing uri
          (let [resp (post uri "tab=coverage" "{}")]
            (is (str/includes? (str (:body resp)) "drain-tab")))))
      (post "/drains/brian/d1/reject/3" "tab=recipe" "{\"drReason_3\":\"too broad\"}")
      (is (= [:reject "3 too broad"] (last @acts)) "the reason rides the signal body")
      (post "/drains/brian/d1/mode/autonomous" "tab=overview" "{}")
      (is (= [:mode "autonomous"] (last @acts)) "the mode switch reaches drain-act!")
      (post "/drains/brian/d1/census" "tab=overview" "{}")
      (is (= [:census] (last @acts))))))

(deftest a-drain-poll-seeds-the-signals-of-controls-it-brings
  (with-redefs [work/drain (fn [_ _] {:project "brian" :ws-id "d1" :charter {:exit "e"} :steps {:current :draining}
                                      :next {:owner :nido :why "w"} :instances [{:instance "g@brian.a.x" :generic "g" :element "brian.a.x" :status :unbatched}]
                                      :slices [{:ws-id "ws-new" :plan 1 :column :building :instances [] :misfits 0 :unlandable {:message "not ready"}}]
                                      :proposals [{:seq 7 :standing :pending}]
                                      :tally {:total 1} :needs [] :recipes [] :entries []})]
    (let [body (str (:body (server/handle-request {:request-method :get :uri "/_fragment/drain/brian/d1"
                                                   :query-string "tab=overview"})))]
      (is (str/includes? body "event: datastar-patch-signals\ndata: onlyIfMissing true\n")
          "seeded only where the page lacks them")
      (doseq [k ["drMenu_ws_new" "drConfirm_ws_new" "drDiff_7" "drReason_7" "drArea_g"]]
        (is (str/includes? body (str "\"" k "\"")) k)))))

(deftest a-drain-page-holds-its-tab-in-the-url
  (with-redefs [work/drain (fn [_ _] {:project "brian" :ws-id "d1" :charter {:exit "e"} :steps {:current :draining}
                                      :next {:owner :nido :why "w"} :sites [] :slices [] :proposals []
                                      :tally {:total 0} :needs [] :recipes [] :entries []})]
    (let [body (str (:body (server/handle-request {:request-method :get :uri "/structure/drains/brian/d1"
                                                   :query-string "scope=brian&tab=coverage"})))]
      (is (str/includes? body "/_fragment/drain/brian/d1?tab=coverage"))
      (is (str/includes? body "Coverage")))))

(deftest the-page-starts-a-drain-through-lane-drains-start
  (let [called (atom nil)]
    (with-redefs [work/start-drain! (fn [p opts] (reset! called [p opts]) {:ok "d1"})
                  work/drains       (fn [_] [])]
      (post "/drains/start" "scope=brian"
            "{\"drain_exit\":\"wrap-conn deleted\",\"drain_source\":\"ws\",\"drain_established_ws\":\"ws-1\",\"drain_established_commit\":\"\",\"drain_project\":\"other\"}")
      (is (= ["brian" {:exit "wrap-conn deleted" :established-by-ws "ws-1" :established-by-commit nil}]
             @called)
          "a scoped page starts the drain in its scope")
      (post "/drains/start" nil "{\"drain_exit\":\"x\",\"drain_source\":\"commit\",\"drain_established_commit\":\"abc\",\"drain_project\":\"nido\"}")
      (is (= "nido" (first @called)) "an unscoped page starts it in the project the person picked"))))

(deftest a-start-posts-only-the-chosen-source
  (let [called (atom nil)]
    (with-redefs [work/start-drain! (fn [_ opts] (reset! called opts) {:ok "d1"})
                  work/drains       (fn [_] [])]
      (let [both "\"drain_established_ws\":\"ws-1\",\"drain_established_commit\":\"abcdef1\""]
        (post "/drains/start" "scope=brian" (str "{\"drain_exit\":\"x\",\"drain_source\":\"commit\"," both "}"))
        (is (= {:exit "x" :established-by-ws nil :established-by-commit "abcdef1"} @called)
            "the commit was chosen, so the workstream left in the other field does not ride along")
        (post "/drains/start" "scope=brian" (str "{\"drain_exit\":\"x\",\"drain_source\":\"ws\"," both "}"))
        (is (= {:exit "x" :established-by-ws "ws-1" :established-by-commit nil} @called))))))

(deftest the-drains-page-offers-the-start
  (with-redefs [work/drains (fn [_] [])]
    (let [body (str (:body (server/handle-request {:request-method :get :uri "/structure/drains" :query-string "scope=brian"})))]
      (is (str/includes? body "/drains/start?scope=brian"))
      (is (str/includes? body "/structure?scope=brian") "it is a view of the Structure slice, beside the declared design")
      (is (re-find #"<details class=\"drain-start\" open" body) "with no drain open, the start is unfolded"))))

(deftest the-start-sits-below-the-drains-folded-while-one-is-open
  (with-redefs [work/drains       (fn [_] [{:project "brian" :ws-id "d1" :charter {:exit "e"} :version 2
                                            :slices [] :readings [] :needs [] :progress nil}])
                work/establishes (fn [_] [{:project "brian" :ws-id "ws-e" :candidate "a door" :state :established}
                                          {:project "brian" :ws-id "ws-s" :candidate "a hall" :state :stress-testing}])]
    (let [body (str (:body (server/handle-request {:request-method :get :uri "/structure/drains" :query-string "scope=brian"})))
          drains-at (str/index-of body "id=\"drains\"")
          start-at  (str/index-of body "class=\"drain-start\"")]
      (is (and drains-at start-at (< drains-at start-at)) "the start form follows the drains")
      (is (not (re-find #"<details class=\"drain-start\" open" body)) "folded while a drain is listed")
      (doseq [label ["Exit criterion" "Established by" "Established by the Establish workstream" "Landed commit"]]
        (is (str/includes? body (str "<span class=\"labelled-l\">" label "</span>")) label))
      (is (str/includes? body "value=\"ws-e\"") "an established workstream is a choice")
      (is (not (str/includes? body "value=\"ws-s\"")) "one still stress-testing is not"))))

(deftest the-old-drains-path-opens-the-structure-slice
  (let [r (server/handle-request {:request-method :get :uri "/drains" :query-string "scope=brian"})]
    (is (= 302 (:status r)))
    (is (= "/structure/drains?scope=brian" (get-in r [:headers "Location"])))))
