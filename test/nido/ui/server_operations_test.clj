(ns nido.ui.server-operations-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.platform.core :as core]
   [nido.coordinator.control :as control]
   [nido.platform.admission :as admission]
   [nido.platform.host :as host]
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
