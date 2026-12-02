(ns nido.session.template-test
  "Tests for the snapshot+rollback guard around `refresh!`: a failed refresh
   (e.g. the staging fetch throws) must never leave the template destroyed,
   and a killed one must never leave it cloned or its snapshot discarded."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.session.services.postgresql :as pg]
   [nido.session.state :as state]
   [nido.session.template :as tpl]))

(defn- with-temp-template
  "Build a stopped fake template data-dir (PG_VERSION + a content marker) under
   a fresh temp dir and run (f data-dir backup-dir), cleaning up afterwards."
  [f]
  (let [tmp (fs/create-temp-dir {:prefix "nido-tpl-test"})
        data-dir (str (fs/path tmp "pg-data"))
        backup-dir (str data-dir ".refresh-bak")
        marker (str (fs/path data-dir "marker"))]
    (try
      (fs/create-dirs data-dir)
      (spit (str (fs/path data-dir "PG_VERSION")) "17")
      (spit marker "ORIGINAL")
      (f data-dir backup-dir marker)
      (finally
        (fs/delete-tree tmp)))))

(deftest rollback-discards-snapshot-and-keeps-result-on-success
  (with-temp-template
    (fn [data-dir backup-dir marker]
      (let [ret (#'tpl/with-template-rollback
                 data-dir
                 (fn [] (spit marker "REFRESHED") :ok))]
        (is (= :ok ret) "returns the thunk's value")
        (is (not (fs/exists? backup-dir)) "snapshot is deleted on success")
        (is (= "REFRESHED" (slurp marker)) "the refreshed content is kept")))))

(deftest rollback-restores-template-and-rethrows-on-failure
  (with-temp-template
    (fn [data-dir backup-dir marker]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"fetch boom"
           (#'tpl/with-template-rollback
            data-dir
            (fn []
              ;; the destructive reset wrecks the live template ...
              (spit marker "WRECKED")
              ;; ... and then the fetch step fails
              (throw (ex-info "fetch boom" {})))))
          "the original failure propagates")
      (is (= "ORIGINAL" (slurp marker))
          "the template is restored from the pre-refresh snapshot")
      (is (not (fs/exists? backup-dir)) "the snapshot is consumed by the restore"))))

(deftest rollback-aborts-before-running-thunk-if-snapshot-cannot-be-made
  ;; data-dir without a PG_VERSION → clone-pgdata! refuses. The destructive
  ;; thunk must never run, so nothing can be destroyed.
  (let [tmp (fs/create-temp-dir {:prefix "nido-tpl-test"})
        data-dir (str (fs/path tmp "pg-data"))
        ran? (atom false)]
    (try
      (fs/create-dirs data-dir)
      (is (thrown? Exception
                   (#'tpl/with-template-rollback
                    data-dir
                    (fn [] (reset! ran? true) :ok))))
      (is (false? @ran?)
          "the thunk must not run when the protective snapshot can't be made")
      (finally
        (fs/delete-tree tmp)))))

(defn- interrupt-refresh!
  "Leave the state a refresh killed mid-flight leaves: the snapshot holds the
   original template, and data-dir holds the half-built one."
  [data-dir backup-dir marker]
  (fs/copy-tree data-dir backup-dir)
  (spit marker "HALF-BUILT"))

(deftest a-refresh-after-a-killed-one-restores-the-snapshot-instead-of-discarding-it
  (with-temp-template
    (fn [data-dir backup-dir marker]
      (interrupt-refresh! data-dir backup-dir marker)
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"fetch boom"
           (#'tpl/with-template-rollback
            data-dir
            (fn [] (throw (ex-info "fetch boom" {})))))
          "the new refresh fails too")
      (is (= "ORIGINAL" (slurp marker))
          "the template is the pre-kill one, not the half-built one"))))

(deftest a-template-with-an-unfinished-refresh-is-never-cloned
  (with-temp-template
    (fn [data-dir backup-dir marker]
      (interrupt-refresh! data-dir backup-dir marker)
      (let [target (str (fs/path (fs/parent data-dir) "session-pg-data"))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"unfinished refresh"
             (pg/clone-pgdata! data-dir target)))
        (is (not (fs/exists? target)) "no clone is made")))))

(deftest rollback-restores-the-template-a-killed-refresh-left
  (with-temp-template
    (fn [data-dir backup-dir marker]
      (interrupt-refresh! data-dir backup-dir marker)
      (with-redefs [state/template-pg-data-dir (constantly data-dir)]
        (tpl/rollback! "proj"))
      (is (= "ORIGINAL" (slurp marker)))
      (is (not (fs/exists? backup-dir)) "the snapshot is consumed"))))

(deftest rollback-refuses-while-the-template-runs
  (with-temp-template
    (fn [data-dir backup-dir marker]
      (interrupt-refresh! data-dir backup-dir marker)
      (spit (str (fs/path data-dir "postmaster.pid")) "1")
      (with-redefs [state/template-pg-data-dir (constantly data-dir)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"running"
                              (tpl/rollback! "proj"))))
      (is (= "HALF-BUILT" (slurp marker)) "a live refresh is left alone")
      (is (fs/exists? backup-dir)))))

(deftest a-refresh-the-disk-cannot-hold-is-refused-up-front
  (with-temp-template
    (fn [data-dir _backup-dir marker]
      (spit marker (apply str (repeat 1000 "x")))
      (with-redefs-fn {#'tpl/free-bytes (constantly 500)}
        #(is (thrown-with-msg?
              clojure.lang.ExceptionInfo #"Not enough free disk space"
              (#'tpl/ensure-room-for-refresh! data-dir))
             "less free space than the template occupies is refused"))
      (with-redefs-fn {#'tpl/free-bytes (constantly 10000)}
        #(is (nil? (#'tpl/ensure-room-for-refresh! data-dir))
             "room for a full new copy is enough")))))

(deftest a-template-start-that-throws-gives-its-port-back
  ;; The port is held for the template from the pick: a start that throws, on init or refresh,
  ;; leaves no cluster on it, so the ledger lets it go.
  (with-temp-template
    (fn [data-dir _ _]
      (doseq [[what run!] [[:init #(tpl/init! "p" :force? true)] [:refresh #(tpl/refresh! "p")]]]
        (let [released (atom [])]
          (with-redefs-fn {#'nido.session.engine/load-session-edn (constantly {})
                           #'tpl/load-template-config (constantly {:refresh-steps [:x]})
                           #'tpl/resolve-project-dir (constantly "/code")
                           #'tpl/ensure-room-for-refresh! (constantly nil)
                           #'tpl/ensure-stopped! (constantly nil)
                           #'state/template-pg-data-dir (constantly data-dir)
                           #'state/template-log-file (constantly (str data-dir ".log"))
                           #'state/project-template-dir (constantly (str (fs/parent data-dir)))
                           #'pg/find-pg-bin-dir (constantly "/bin")
                           #'pg/initdb! (fn [_ dir _ _] (fs/create-dirs dir) (spit (str (fs/path dir "PG_VERSION")) "17"))
                           #'tpl/pick-template-port (constantly 5499)
                           #'pg/pg-ctl-start! (fn [& _] (throw (ex-info "start failed" {})))
                           #'pg/pg-ctl-stop! (constantly true)
                           #'nido.platform.process/release-ports! (fn [o] (swap! released conj o))}
            (fn []
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"start failed" (run!)) (str what))
              (is (= ["template-pg:p"] @released) (str what " gives the port back")))))))))
