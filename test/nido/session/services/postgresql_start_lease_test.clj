(ns nido.session.services.postgresql-start-lease-test
  "Every postmaster start is admitted: a shared, test or template cluster's under a lease of its
   own, a session's own under the session start's lease."
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.admission :as admission]
   [nido.session.services.postgresql :as pg]))

(defn- start-with [admit]
  (let [events (atom [])
        d      (str (fs/create-temp-dir {:prefix "nido-pg-lease"}))]
    (try
      (with-redefs [admission/admit!   (fn [kind _] (swap! events conj [:admit kind]) (admit))
                    admission/release! (fn [_] (swap! events conj [:release]) nil)
                    babashka.process/shell (fn [& _] (swap! events conj [:pg_ctl]) {:exit 0})]
        (try (pg/pg-ctl-start! "/nowhere/bin" d 1 (str d "/log"))
             (catch clojure.lang.ExceptionInfo e (swap! events conj [:threw (ex-message e)]))))
      @events
      (finally (fs/delete-tree d)))))

(deftest a-postmaster-start-outside-a-session-start-waits-for-its-own-lease
  (is (= [[:admit :session-start] [:pg_ctl] [:release]]
         (start-with (constantly {:id "l"})))))

(deftest a-refused-postmaster-start-never-runs-pg-ctl
  (let [ev (start-with (constantly {:refused :unmeasured-kind :kind :session-start}))]
    (is (= [:admit :session-start] (first ev)))
    (is (not-any? #{[:pg_ctl]} ev))
    (is (= :threw (first (last ev))))))

(deftest a-postmaster-a-session-start-runs-is-under-that-start-s-lease
  (testing "the session start's lease covers it: no second lease"
    (is (= [[:pg_ctl]]
           (binding [pg/*start-leased?* true]
             (start-with (constantly {:id "l"})))))))
