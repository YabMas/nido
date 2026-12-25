(ns nido.ui.server-operations-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is use-fixtures]]
   [nido.platform.core :as core]
   [nido.coordinator.control :as control]
   [nido.coordinator.control.release :as control-release]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.view.schedules :as schedules-view]
   [nido.coordinator.work :as work]
   [nido.platform.admission :as admission]
   [nido.platform.host :as host]
   [nido.platform.project :as project]
   [nido.session.fleet :as fleet]
   [nido.ui.held-fixture :as fixture]
   [nido.ui.server :as server]))

(use-fixtures :each fixture/with-nothing-held)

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

(def ^:private operations-uris
  "Every Operations page and its poll, and the ops panel's: what is answered from held readings."
  (concat (for [p ["" "/machine" "/queues" "/spend" "/release"] pre ["/operations" "/_fragment/operations"]]
            (str pre p))
          ["/_fragment/ops"]))

(deftest no-operations-request-waits-on-a-reading-or-measures
  (with-root
    (fn []
      (let [never     (promise)
            asked     (promise)
            ;; The threads answering a request now: one that has answered goes back to the pool a
            ;; reading takes its own from.
            answering (atom #{})
            waited    (atom false)
            thread    #(.getId (Thread/currentThread))
            hung      (fn [& _]
                        (when (@answering (thread)) (reset! waited true))
                        (deliver asked true)
                        @never)]
        (with-redefs [host/read-host            hung
                      admission/status          hung
                      admission/shared-status   hung
                      fleet/snapshot            hung
                      control-release/standing  hung
                      work/session-recovery     hung
                      work/refused-sessions     hung
                      work/flaky-tests          hung
                      server/compute-machine    hung
                      server/compute-spend      hung]
          (doseq [uri operations-uris]
            (let [resp (deref (future (swap! answering conj (thread))
                                      (try (server/handle-request {:request-method :get :uri uri :query-string "scope=nido"})
                                           (finally (swap! answering disj (thread)))))
                              20000 ::waited)]
              (is (= 200 (:status resp)) (str uri " answers while every reading hangs"))))
          @asked
          (is (not @waited) "no reading runs on a request's own thread")
          (let [home (page "/operations")]
            (is (= 3 (count (re-seq #">reading<" home))) "the host, the release and the recovery say they are being read")
            (is (not (str/includes? home "Flaky tests")) "a notice not read yet says nothing"))
          (deliver never nil))))))

(deftest a-failed-host-read-keeps-the-old-figures-and-says-so
  (with-root
    (fn []
      (let [reading {:at-ms (System/currentTimeMillis) :cores 7 :load nil :memory nil :disk nil :processes nil}
            calls   (atom 0)]
        (with-redefs [control/coordinator-pid  (constantly nil)
                      admission/shared-status  (constantly nil)
                      control-release/standing (constantly nil)
                      host/read-host           (constantly reading)]
          (page "/_fragment/operations")
          (fixture/settled! :host)
          (is (str/includes? (page "/_fragment/operations") "7 cores"))
          (is (not (str/includes? (page "/_fragment/operations") "last refresh failed"))))
        (fixture/aged! :host 4500)
        (with-redefs [control/coordinator-pid  (constantly nil)
                      admission/shared-status  (constantly nil)
                      control-release/standing (constantly nil)
                      host/read-host           (fn [_] (swap! calls inc) (throw (ex-info "boom" {})))]
          (page "/_fragment/operations")
          (fixture/settled! :host)
          (let [body (page "/_fragment/operations")]
            (is (str/includes? body "7 cores") "the figures last read stay")
            (is (re-find #"as of [0-9:]+" body))
            (is (str/includes? body "last refresh failed"))
            (is (str/includes? body "boom") "with why"))
          (is (= 1 @calls) "and it is not tried again inside the interval"))))))

(deftest a-held-release-does-not-stay-current-past-its-fetch
  (fixture/hold! :release {:reading :read :release "r" :base "a" :source "/c" :target "main@origin" :main "b"
                           :origin-main "b" :behind 0 :fresh true
                           :fetched-at (- (System/currentTimeMillis) (* 11 60000))})
  (is (false? (:fresh (first (#'server/release-standing)))) "read while its fetch was fresh, judged when shown"))

(deftest a-notice-that-could-not-be-read-says-so
  (with-root
    (fn []
      (let [says? (fn [said] (loop [n 0]
                               (cond (str/includes? (page "/_fragment/operations") said) true
                                     (< n 100) (do (Thread/sleep 50) (recur (inc n))))))]
        (with-redefs [work/flaky-tests (fn [] (throw (ex-info "the core does not answer" {})))]
          (is (says? "Flaky tests")))))))
