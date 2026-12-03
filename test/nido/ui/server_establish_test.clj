(ns nido.ui.server-establish-test
  "The Structure slice is three tabs — Explore, Establish, Drain — and the Establish tab shows each
   Establish workstream as view-establish reads it, offering Confirm and Reject only where a
   proposal awaits the person and a drain only from an established one; its start and acts route
   through the work plane."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.work :as work]
   [nido.ui.server :as server]))

(defn- get-body [uri qs]
  (str (:body (server/handle-request {:request-method :get :uri uri :query-string qs}))))

(defn- post [uri qs body]
  (server/handle-request {:request-method :post :uri uri :query-string qs
                          :body (java.io.ByteArrayInputStream. (.getBytes (str body) "UTF-8"))}))

(def ^:private rows
  [{:project "brian" :ws-id "ws-p" :candidate "every reader goes through the door"
    :state :establish-proposed :open? true
    :pending {:seq 7 :proposal {:outcome :invalidated :counterexample "the cache reads around it"}}}
   {:project "brian" :ws-id "ws-e" :candidate "one summing path" :state :established :open? false
    :conclusion {:seq 4 :proposal {:outcome :established :pattern "sum in the aggregate"
                                   :edge-cases ["an empty order"]
                                   :leverages {:own-landing? false :commits []}
                                   :counter {:command "bb countdown"}}}}
   {:project "brian" :ws-id "ws-s" :candidate "a hall" :state :stress-testing :open? true}])

(deftest the-structure-slice-is-three-tabs-in-order
  (with-redefs [work/establishes (fn [_] rows)
                work/drains      (fn [_] [])]
    (doseq [uri ["/structure/establish" "/structure/drains"]]
      (testing uri
        (let [body (get-body uri "scope=brian")
              at   #(str/index-of body (str ">" % "<"))]
          (is (and (at "Explore") (at "Establish") (at "Drain")))
          (is (< (at "Explore") (at "Establish") (at "Drain")) "Explore, Establish, Drain — in that order")
          (is (not (str/includes? body ">Declared design<")) "no fourth tab")
          (is (str/includes? body "/structure/establish?scope=brian")))))))

(deftest the-establish-tab-reads-the-view
  (with-redefs [work/establishes (fn [_] rows)]
    (let [body (get-body "/structure/establish" "scope=brian")]
      (is (str/includes? body "outcome proposed"))
      (is (str/includes? body "established"))
      (is (str/includes? body "stress-testing"))
      (testing "Confirm and Reject only on the row whose proposal awaits the person"
        (is (str/includes? body "/establish/brian/ws-p/confirm/7?scope=brian"))
        (is (str/includes? body "/establish/brian/ws-p/reject/7?scope=brian"))
        (is (= 1 (count (re-seq #"/confirm/" body)))))
      (testing "the start of a drain only on the established row"
        (is (= 1 (count (re-seq #"Start a drain from it" body)))))
      (is (str/includes? body "/establish/start?scope=brian") "and the start of an Establish session"))))

(deftest the-start-and-acts-route-through-the-work-plane
  (let [calls (atom [])]
    (with-redefs [work/establishes      (fn [_] [])
                  work/start-establish! (fn [p opts] (swap! calls conj [:start p opts]) {:refused "nope"})
                  work/establish-act!   (fn [p w act arg] (swap! calls conj [act p w arg]) {:ok {:seq 9}})]
      (let [resp (post "/establish/start" "scope=brian" "{\"establish_candidate\":\"a door\"}")]
        (is (= [:start "brian" {:candidate "a door"}] (last @calls)))
        (is (str/includes? (str (:body resp)) "nope") "a refusal is named"))
      (post "/establish/brian/ws-p/confirm/7" "scope=brian" "{}")
      (is (= [:confirm "brian" "ws-p" "7"] (last @calls)))
      (post "/establish/brian/ws-p/reject/7" "scope=brian" "{\"esReason_ws_p_7\":\"too narrow\"}")
      (is (= [:reject "brian" "ws-p" "7 too narrow"] (last @calls)) "the reason rides the row's signal"))))

(deftest the-explore-tab-starts-an-explorer-chat
  (let [body (get-body "/structure" "scope=brian")]
    (is (str/includes? body "/_chat/new?role=explorer"))
    (is (str/includes? body "nido-chat-open"))))
