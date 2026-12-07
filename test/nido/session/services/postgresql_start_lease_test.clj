(ns nido.session.services.postgresql-start-lease-test
  "Every postmaster start is admitted, and admitted before any lock it runs under: a shared, test
   or template cluster's under a lease `with-start-admission` takes, a session's own under the
   session start's lease. `pg-ctl-start!` never waits for memory itself."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.admission :as admission]
   [nido.platform.io :as io]
   [nido.platform.launch :as launch]
   [nido.session.services.postgresql :as pg]
   [nido.session.shared-pg :as shared]
   [nido.session.state :as state]))

(defn- run-with [admit f]
  (let [events (atom [])
        d      (str (fs/create-temp-dir {:prefix "nido-pg-lease"}))]
    (try
      (with-redefs [admission/admit!   (fn [kind _] (swap! events conj [:admit kind]) (admit))
                    admission/release! (fn [_] (swap! events conj [:release]) nil)
                    launch/sh!         (fn [_ & argv]
                                         (when (some #(re-find #"pg_ctl$" (str %)) (flatten argv))
                                           (swap! events conj [:pg_ctl]))
                                         {:exit 0 :out "" :err ""})
                    ;; pg_ctl starts in an operator-owned :session Enclosure of its own
                    pg/run-in-enclosure! (fn [_ _ argv _]
                                           (when (some #(re-find #"pg_ctl$" (str %)) argv)
                                             (swap! events conj [:pg_ctl]))
                                           {:exit 0 :out "" :err ""})
                    launch/operator-enclosure (fn [] {:owner {:kind :operator :id "operator:clutch"}})]
        (try (f d events)
             (catch clojure.lang.ExceptionInfo e (swap! events conj [:threw (ex-message e)]))))
      @events
      (finally (fs/delete-tree d)))))

(defn- start! [d _] (pg/pg-ctl-start! "/nowhere/bin" d 1 (str d "/log")))

(deftest a-postmaster-start-outside-a-session-start-waits-for-its-own-lease
  (is (= [[:admit :session-start] [:pg_ctl] [:release]]
         (run-with (constantly {:id "l"}) (fn [d e] (pg/with-start-admission d #(start! d e)))))))

(deftest a-refused-postmaster-start-never-runs-pg-ctl
  (let [ev (run-with (constantly {:refused :unmeasured-kind :kind :session-start})
                     (fn [d e] (pg/with-start-admission d #(start! d e))))]
    (is (= [:admit :session-start] (first ev)))
    (is (not-any? #{[:pg_ctl]} ev))
    (is (= :threw (first (last ev))))))

(deftest an-unadmitted-postmaster-start-throws-and-never-waits
  (let [ev (run-with (constantly {:id "l"}) start!)]
    (is (not-any? #{[:pg_ctl] [:admit :session-start]} ev))
    (is (= :threw (first (last ev))))))

(deftest a-postmaster-a-session-start-runs-is-under-that-start-s-lease
  (testing "the session start's lease covers it: no second lease"
    (is (= [[:admit :session-start] [:pg_ctl] [:release]]
           (run-with (constantly {:id "l"})
                     (fn [d e]
                       (admission/admitted-start
                        :session-start {}
                        #(binding [pg/*start-leased?* true]
                           (pg/with-start-admission d (fn [] (start! d e)))))))))))

(deftest a-postmaster-started-after-its-session-start-ended-takes-a-lease-of-its-own
  ;; A future conveys the start's bindings past its end: there its lease is released, and a
  ;; postmaster started there is admitted on its own, never as if that lease still held.
  (is (= [[:admit :session-start] [:release] [:admit :session-start] [:pg_ctl] [:release]]
         (run-with (constantly {:id "l"})
                   (fn [d e]
                     (let [later (admission/admitted-start
                                  :session-start {}
                                  #(binding [pg/*start-leased?* true]
                                     (bound-fn [] (start! d e))))]
                       (later)))))))

(deftest the-shared-cluster-is-admitted-before-its-lock-is-taken
  ;; A session start holds its lease, then takes this lock: a standalone start that waited for
  ;; memory holding it would leave neither able to finish.
  (let [ev (run-with (constantly {:id "l"})
                     (fn [d events]
                       (with-redefs [state/shared-pg-data-dir (constantly d)
                                     state/shared-lock-file   (constantly (str d "/lock"))
                                     io/with-file-lock        (fn [_ f] (swap! events conj [:lock]) (f))
                                     shared/start-existing!   (fn [& _] 1)]
                         (spit (str d "/PG_VERSION") "16")
                         (shared/ensure-up! "p" nil))))]
    (is (= [[:admit :session-start] [:lock] [:release]] ev))))

(deftest a-cluster-found-stopped-under-the-lock-is-admitted-holding-nothing
  ;; Probed running before its lock, stopped by the time the lock is held: the start is unwound,
  ;; admitted holding no lock, and run again — never refused as unadmitted.
  (let [probes (atom 0)
        ev     (run-with (constantly {:id "l"})
                         (fn [d events]
                           (with-redefs [pg/detect-running-postmaster
                                         (fn [_] {:status (if (= 1 (swap! probes inc)) :running :stopped)})]
                             (pg/with-start-admission
                              d
                              (fn []
                                (swap! events conj [:lock])
                                (try (start! d events)
                                     (finally (swap! events conj [:unlock]))))))))]
    (is (= [[:lock] [:unlock] [:admit :session-start] [:lock] [:pg_ctl] [:unlock] [:release]] ev))))
