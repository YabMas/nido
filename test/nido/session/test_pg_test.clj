(ns nido.session.test-pg-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :refer [shell]]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.session.service :as service]
   [nido.session.services.postgresql :as pg]
   [nido.session.test-pg :as test-pg]))

(deftest session-db-name-keeps-sessions-apart
  (testing "ids that slug alike still get different names"
    (is (not= (test-pg/session-db-name "brian_test" "brian--a-b")
              (test-pg/session-db-name "brian_test" "brian--a_b"))))
  (testing "stable for one session"
    (is (= (test-pg/session-db-name "brian_test" "brian--x")
           (test-pg/session-db-name "brian_test" "brian--x"))))
  (testing "a legal unquoted identifier within Postgres's 63-byte limit"
    (let [n (test-pg/session-db-name "brian_test" (apply str "brian--" (repeat 120 "Long-Name")))]
      (is (<= (count n) 63))
      (is (re-matches #"[a-z][a-z0-9_]*" n))
      (is (str/starts-with? n "brian_test_")))))

(defn- pg-available? []
  (try (some? (pg/find-pg-bin-dir)) (catch Exception _ false)))

(defn- psql [port db sql]
  (str/trim (:out (shell {:out :string :err :string}
                         (pg/pg-cmd (pg/find-pg-bin-dir) "psql")
                         "-h" "127.0.0.1" "-p" (str port) "-U" "user" "-d" db "-At" "-c" sql))))

(deftest a-session-gets-its-own-database-in-one-disposable-cluster
  (if-not (pg-available?)
    (println "skipping: no PostgreSQL on this machine")
    (let [home     (str (fs/create-temp-dir {:prefix "nido-test-pg"}))
          baseline (str (fs/path home "V1__baseline.sql"))
          project  "tpgproj"]
      (spit baseline (str "CREATE SCHEMA app;\n"
                          "CREATE TABLE app.flyway_schema_history (installed_rank int primary key,"
                          " version text, description text, type text, script text, checksum int,"
                          " installed_by text, installed_on timestamp default now(),"
                          " execution_time int, success boolean);\n"
                          "CREATE TABLE app.thing (id int);\n"))
      (with-redefs [core/nido-home (constantly home)]
        (try
          (let [def  {:type :test-pg :name :test-pg :db-stem "app_test" :schema "app"
                      :max-connections 37 :settings {"timezone" "'UTC'"}
                      :locale "en_US.UTF-8"
                      :baseline {:file "V1__baseline.sql" :version "1" :description "baseline"}}
                ctx  (fn [id] {:session {:project-name project :project-dir home :instance-id id}})
                a    (service/start-service! def (ctx "tpgproj--a") {})
                b    (service/start-service! def (ctx "tpgproj--b") {})
                port (get-in a [:context :port])]
            (testing "one cluster, a database per session"
              (is (= port (get-in b [:context :port])))
              (is (not= (get-in a [:context :db-name]) (get-in b [:context :db-name]))))
            (testing "each database is a clone of the template, with the schema on its search path"
              (is (= "0" (psql port (get-in a [:context :db-name]) "select count(*) from thing"))))
            (testing "durability is off and the connection limit is the declared one"
              (is (= "off" (psql port "postgres" "show fsync")))
              (is (= "off" (psql port "postgres" "show full_page_writes")))
              (is (= "off" (psql port "postgres" "show synchronous_commit")))
              (is (= "37" (psql port "postgres" "show max_connections"))))
            (testing "the project's declared settings are in force"
              (is (= "UTC" (psql port "postgres" "show timezone"))))
            (testing "a session database collates by the cluster's declared locale"
              (is (= "en_US.UTF-8"
                     (psql port "postgres"
                           (str "select datcollate from pg_database where datname = '"
                                (get-in a [:context :db-name]) "'")))))
            (testing "a restart keeps what a session wrote"
              (psql port (get-in a [:context :db-name]) "insert into thing values (1)")
              (service/start-service! def (ctx "tpgproj--a") {})
              (is (= "1" (psql port (get-in a [:context :db-name]) "select count(*) from thing"))))
            (testing "two sessions whose ids give one name never share a database"
              ;; both CRC32s and both truncated slugs of these ids agree
              (let [id   #(str "p--" (apply str (repeat 55 "a")) %)
                    x    (id "44fk8rjyprxo")
                    y    (id "xhm3evmr4bfq")
                    db   #(get-in (service/start-service! def (ctx %) {}) [:context :db-name])
                    name (test-pg/session-db-name "app_test" x)
                    n    #(psql port "postgres" (str "select count(*) from pg_database where datname = '" name "'"))]
                (is (= name (test-pg/session-db-name "app_test" y)) "the ids do collide")
                (is (= name (db x)))
                (is (= name (db x)) "its own again")
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"gives the same name" (db y)))
                (test-pg/drop-session-db! project {:db-stem "app_test" :instance-id y})
                (is (= "1" (n)) "and dropping the refused session's drops nothing")
                (test-pg/drop-session-db! project {:db-stem "app_test" :instance-id x})
                (is (= "0" (n)))))
            (testing "a name stays its session's while the database does not say whose it is"
              (let [id   #(str "q--" (apply str (repeat 55 "a")) %)
                    x    (id "44fk8rjyprxo")
                    y    (id "xhm3evmr4bfq")
                    db   #(get-in (service/start-service! def (ctx %) {}) [:context :db-name])
                    name (db x)]
                (is (= name (test-pg/session-db-name "app_test" y)) "the ids do collide")
                (psql port "postgres" (str "drop database " name))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"gives the same name" (db y)) "while it is gone")
                (psql port "postgres" (str "create database " name))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"gives the same name" (db y))
                    "and once a fixture made it again, without the record")
                (is (= name (db x)))
                (test-pg/drop-session-db! project {:db-stem "app_test" :instance-id x})
                (is (= name (db y)) "a destroyed session's name is free")
                (test-pg/drop-session-db! project {:db-stem "app_test" :instance-id y})))
            (testing "a database of before owners were recorded is handed to nobody, and goes with its session"
              (let [old (#'test-pg/unrecorded-db-name "app_test" "tpgproj--old")
                    n   #(psql port "postgres" (str "select count(*) from pg_database where datname = '" old "'"))]
                (psql port "postgres" (str "create database " old))
                (is (not= old (get-in (service/start-service! def (ctx "tpgproj--old") {}) [:context :db-name])))
                (is (= "1" (n)))
                (test-pg/drop-session-db! project {:db-stem "app_test" :instance-id "tpgproj--old"})
                (is (= "0" (n)))))
            (testing "drop-session-db! drops that session's database and no other"
              (test-pg/drop-session-db! project {:db-stem "app_test" :instance-id "tpgproj--a"})
              (is (= "" (psql port "postgres"
                              (str "select 1 from pg_database where datname = '"
                                   (get-in a [:context :db-name]) "'"))))
              (is (= "1" (psql port "postgres"
                               (str "select 1 from pg_database where datname = '"
                                    (get-in b [:context :db-name]) "'"))))))
          (finally
            (test-pg/reset! project)
            (fs/delete-tree home)))))))

(deftest a-branchs-baseline-never-reaches-the-template
  ;; [template-is-nidos-alone]: the first session to start builds the template for all of them, so
  ;; what its own checkout changes about the baseline must stay out of it.
  (if-not (pg-available?)
    (println "skipping: no PostgreSQL on this machine")
    (let [home    (str (fs/create-temp-dir {:prefix "nido-test-pg"}))
          up      (str (fs/path home "up"))
          repo    (str (fs/path home "repo"))
          branch  (str (fs/path home "branch"))
          file    "resources/db/migrations/V1__baseline.sql"
          project "tpgbranch"
          sql     (str "CREATE SCHEMA app;\n"
                       "CREATE TABLE app.flyway_schema_history (installed_rank int primary key,"
                       " version text, description text, type text, script text, checksum int,"
                       " installed_by text, installed_on timestamp default now(),"
                       " execution_time int, success boolean);\n")
          sh      (fn [dir & args] (apply shell {:dir dir :out :string :err :string} args))]
      (fs/create-dirs (fs/parent (fs/path up file)))
      (spit (str (fs/path up file)) sql)
      (sh up "git" "init" "-q" "-b" "main")
      (sh up "git" "add" ".")
      (sh up "git" "-c" "user.name=t" "-c" "user.email=t@example.com" "commit" "-q" "-m" "baseline")
      (sh home "git" "clone" "-q" up repo)
      (sh repo "jj" "git" "init" "--colocate")
      (sh repo "jj" "workspace" "add" branch)
      (spit (str (fs/path branch file)) (str sql "CREATE TABLE app.branch_only (id int);\n"))
      (with-redefs [core/nido-home (constantly home)]
        (try
          (let [{{:keys [port]} :context}
                (service/start-service!
                 {:type :test-pg :name :test-pg :db-stem "app_test" :schema "app"
                  :baseline {:file file :version "1" :description "baseline"}}
                 {:session {:project-name project :project-dir branch :instance-id "tpgbranch--a"}} {})
                has #(psql port "nido_test_template" (str "select count(*) from pg_tables where tablename = '" % "'"))]
            (is (= "1" (has "flyway_schema_history")) "main's baseline is loaded")
            (is (= "0" (has "branch_only")) "and nothing of the branch's"))
          (finally
            (test-pg/reset! project)
            (fs/delete-tree home)))))))
