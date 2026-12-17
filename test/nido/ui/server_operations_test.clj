(ns nido.ui.server-operations-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.platform.core :as core]
   [nido.coordinator.control :as control]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.view.schedules :as schedules-view]
   [nido.platform.admission :as admission]
   [nido.platform.host :as host]
   [nido.platform.project :as project]
   [nido.ui.server :as server]))

(defn- with-root
  "A throwaway root, with the daemon-health seam stubbed so the rail renders."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    server/read-rail-daemon (constantly {:state :up})]
        (f))
      (finally (fs/delete-tree tmp)))))

(defn- page [uri]
  (str (:body (server/handle-request {:request-method :get :uri uri :query-string "scope=nido"}))))

(deftest the-page-is-a-rail-destination
  (with-root
    (fn []
      (let [body (str (:body (server/handle-request
                              {:request-method :get :uri "/operations" :query-string "scope=nido"})))]
        (is (= 200 (:status (server/handle-request
                             {:request-method :get :uri "/operations" :query-string "scope=nido"}))))
        (is (str/includes? body "/operations") "the rail links to it")
        (is (str/includes? body "_fragment/operations") "and the page polls its own fragment")))))

(deftest the-home-is-a-card-per-concern-each-opening-its-page
  (with-root
    (fn []
      (let [home (page "/operations")
            poll (page "/_fragment/operations")]
        (doseq [body [home poll]]
          (is (str/includes? body "id=\"ops-home\"") "patched under its own id")
          (is (str/includes? body "href=\"/operations/recovery\""))
          (is (not (str/includes? body "/operations/improvements"))
              "the improvement backlog is retired with the sweep"))))))

(deftest each-concern-has-its-own-page
  (with-root
    (fn []
      (let [recovery (page "/operations/recovery")]
        (is (str/includes? recovery "id=\"recovery\""))
        (is (str/includes? recovery "_fragment/operations/recovery"))))))

(deftest the-schedules-page-is-served-over-the-schedules-view
  (with-root
    (fn []
      (with-redefs [schedules-view/schedules
                    (constantly {:schedules [{:project "nido" :trigger "nightly-suite" :cadence {:at "00:00"}
                                              :missed :catch-up :enabled? true :next "2099-01-01T00:00:00Z"
                                              :missed-instants [] :red? false}]
                                 :unavailable {}})]
        (doseq [body [(page "/operations/schedules") (page "/_fragment/operations/schedules")]]
          (is (str/includes? body "id=\"schedules\""))
          (is (str/includes? body "nido/nightly-suite")))
        (is (str/includes? (page "/operations") "href=\"/operations/schedules\"")
            "the home's card links to it")))))

;; The dashboard is not the intake host, and its process loads the built-ins all the same: a
;; schedule nobody declared has its row too.
(deftest the-dashboard-s-schedules-include-the-built-in-ones
  (with-root
    (fn []
      (with-redefs [project/list-projects (fn [] {"nido" {:directory "/c"}})
                    records/runs          (constantly [])]
        (is (= ["nightly-suite"] (map :trigger (:schedules (schedules-view/schedules)))))))))

(deftest a-failed-host-read-is-not-retried-inside-the-interval
  (let [readings @#'server/host-readings
        calls    (atom 0)]
    (reset! readings nil)
    (try
      (with-redefs [control/coordinator-pid (constantly nil)
                    ;; the gate's status reads the host itself; this counts the card's reads
                    admission/status        (constantly nil)
                    host/read-host          (fn [_] (swap! calls inc) (throw (ex-info "boom" {})))]
        (let [first-model (#'server/host-model)]
          (#'server/host-model)
          (#'server/host-model)
          (is (= 1 @calls) "a failed read is served as unreadable until the interval passes")
          (is (= first-model (#'server/host-model)))))
      (finally (reset! readings nil)))))
