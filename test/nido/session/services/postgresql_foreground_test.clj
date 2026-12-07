(ns nido.session.services.postgresql-foreground-test
  "A Session's own cluster runs as its :pg service Job: the postmaster in the foreground of the
   launcher's wrapper, never daemonized through pg_ctl, so its Job's Enclosure holds it and the exit
   it ends with is kept [service-jobs] [service-launch-unawaited]."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.platform.admission :as admission]
   [nido.platform.core :as core]
   [nido.platform.process :as proc]
   [nido.session.service-job :as service-job]
   [nido.session.services.postgresql :as pg]))

(defn- await-until [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) end) (Thread/sleep 50) (recur))))))

(deftest a-sessions-own-cluster-runs-in-the-foreground-as-its-pg-job
  (let [home    (fs/create-temp-dir)
        data    (str (fs/path home "pg-data"))
        sock    (str (fs/create-temp-dir {:prefix "pgs"}))
        bin     (pg/find-pg-bin-dir)
        port    (proc/find-available-port 6900 500 {:range [6900 7400]})
        opened  (atom [])]
    (try
      (with-redefs [core/nido-home (constantly (str home))
                    core/nido-root (constantly (str home))
                    core/log-step  (constantly nil)
                    admission/admitted-start (fn [_kind _opts f] (f))]
        (pg/initdb! bin data "user" nil)
        (binding [service-job/*port*
                  {:session-key (fn [p i] (str "session:" p "/" i))
                   :open        (fn [o] (swap! opened conj o) {:answer :admitted :job "service-pg-1"})
                   :recorder    (fn [_ _] {:attempt (fn [_] {:recorded :committed :position 1
                                                            :committed-at (System/currentTimeMillis)})})
                   :fail        (fn [& _] nil)}
                  pg/*start-leased?* true]
          (let [job (#'pg/start-session-postmaster! bin data port (str (fs/path home "pg.log")) sock "proj" "inst")]
            (try
              (is (proc/tcp-open? port) "it accepts connections once started")
              (is (= :service/pg (:type (first @opened))) "opened as the Session's :pg service Job")
              (let [argv (str/join " " (get-in (first @opened) [:spec :argv]))]
                (is (str/includes? argv "postgres"))
                (is (not (str/includes? argv "pg_ctl")) "never daemonized through pg_ctl"))
              (is (= {:running true} (service-job/exit job)) "its wrapper holds it while it runs")
              (finally
                (pg/pg-ctl-stop! data)))
            (is (await-until #(:exit (service-job/exit job)) 30000))
            (is (= {:exit 0} (service-job/exit job)) "a clean stop is kept as its exit"))))
      (finally
        (try (pg/pg-ctl-stop! data) (catch Exception _ nil))
        (fs/delete-tree home)
        (fs/delete-tree sock)))))
