(ns nido.session.test-pg-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :refer [process shell]]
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
            (testing "a database of before owners were recorded is handed to nobody, and goes once its session has another"
              (let [id    "tpgproj--old"
                    old   (#'test-pg/unrecorded-db-name "app_test" id)
                    n     #(psql port "postgres" (str "select count(*) from pg_database where datname = '" old "'"))
                    make! #(psql port "postgres" (str "create database " old))
                    drop! #(test-pg/drop-session-db! project {:db-stem "app_test" :instance-id id})
                    start! #(get-in (service/start-service! def (ctx id) {}) [:context :db-name])]
                (make!)
                (is (not= old (start!)))
                (is (= "0" (n)) "dropped at the start that made the new one")
                (testing "kept by a start while it is in use, dropped by the destroy"
                  (make!)
                  (let [conn (process {:out :string :err :string}
                                      (pg/pg-cmd (pg/find-pg-bin-dir) "psql")
                                      "-h" "127.0.0.1" "-p" (str port) "-U" "user" "-d" old)]
                    (loop [t 50]
                      (when (and (pos? t) (= "0" (psql port "postgres" (str "select count(*) from pg_stat_activity where datname = '" old "'"))))
                        (Thread/sleep 100) (recur (dec t))))
                    (start!)
                    (is (= "1" (n)))
                    (drop!)
                    (is (= "0" (n)))
                    (.close ^java.io.OutputStream (:in conn))
                    @conn))
                (testing "kept while another session nido knows gives its name"
                  (let [id    #(str "r--" (apply str (repeat 55 "a")) %)
                        x     (id "44fk8rjyprxo")
                        y     (id "xhm3evmr4bfq")
                        old   (#'test-pg/unrecorded-db-name "app_test" x)
                        n     #(psql port "postgres" (str "select count(*) from pg_database where datname = '" old "'"))
                        known (fs/path home "profiles" (str y ".edn"))]
                    (is (= old (#'test-pg/unrecorded-db-name "app_test" y)) "the ids do collide")
                    (fs/create-dirs (fs/parent known))
                    (spit (str known) "{}")
                    (psql port "postgres" (str "create database " old))
                    (service/start-service! def (ctx x) {})
                    (test-pg/drop-session-db! project {:db-stem "app_test" :instance-id x})
                    (is (= "1" (n)))
                    (fs/delete known)
                    (test-pg/drop-session-db! project {:db-stem "app_test" :instance-id x})
                    (is (= "0" (n)))))))
            (testing "with no source repo, the template follows the checkout's baseline"
              ;; [template-is-nidos-alone]
              (let [has #(psql port %1 (str "select count(*) from pg_tables where tablename = '" %2 "'"))]
                (psql port "nido_test_template" "create table app.kept (id int)")
                (service/start-service! def (ctx "tpgproj--c") {})
                (is (= "1" (has "nido_test_template" "kept")) "kept while the baseline is the same")
                (spit baseline "CREATE TABLE app.later (id int);\n" :append true)
                (let [d (service/start-service! def (ctx "tpgproj--d") {})]
                  (is (= ["0" "1"] (map #(has (get-in d [:context :db-name]) %) ["kept" "later"]))
                      "built again once it changed")
                  (is (= "1" (psql port (get-in a [:context :db-name]) "select count(*) from thing"))
                      "and no session's database is dropped for it"))))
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

(def ^:private baseline-file "resources/db/migrations/V1__baseline.sql")

(def ^:private baseline-sql
  (str "CREATE SCHEMA app;\n"
       "CREATE TABLE app.flyway_schema_history (installed_rank int primary key,"
       " version text, description text, type text, script text, checksum int,"
       " installed_by text, installed_on timestamp default now(),"
       " execution_time int, success boolean);\n"))

(defn- sh [dir & args] (apply shell {:dir dir :out :string :err :string} args))

(defn- with-branch
  "Run (f m) with a project whose main@origin holds `files` {path content} and a session's checkout
   of it, in a home of its own. m: :start! (fn [id] | [file id]) starts session `id`'s :test-pg
   service and returns its context, :branch the checkout, :repo the source repo."
  [project files f]
  (if-not (pg-available?)
    (println "skipping: no PostgreSQL on this machine")
    (let [home   (str (fs/create-temp-dir {:prefix "nido-test-pg"}))
          up     (str (fs/path home "up"))
          repo   (str (fs/path home "repo"))
          branch (str (fs/path home "branch"))
          start! (fn start!
                   ([id] (start! baseline-file id))
                   ([file id]
                    (:context
                     (service/start-service!
                      {:type :test-pg :name :test-pg :db-stem "app_test" :schema "app"
                       :baseline {:file file :version "1" :description "baseline"}}
                      {:session {:project-name project :project-dir branch :instance-id id}} {}))))]
      (doseq [[path content] files]
        (fs/create-dirs (fs/parent (fs/path up path)))
        (spit (str (fs/path up path)) content))
      (sh up "git" "init" "-q" "-b" "main")
      (sh up "git" "add" ".")
      (sh up "git" "-c" "user.name=t" "-c" "user.email=t@example.com" "commit" "-q" "-m" "main")
      (sh home "git" "clone" "-q" up repo)
      (sh repo "jj" "git" "init" "--colocate")
      (sh repo "jj" "workspace" "add" branch)
      (fs/create-dirs (fs/parent (fs/path branch baseline-file)))
      (with-redefs [core/nido-home (constantly home)]
        (try
          (f {:start! start! :branch branch :repo repo})
          (finally
            (test-pg/reset! project)
            (fs/delete-tree home)))))))

(defn- tables [port db table]
  (psql port db (str "select count(*) from pg_tables where tablename = '" table "'")))

(defn- make-stale!
  "Leave the template as one a branch's baseline built: another checksum, and a table of its own."
  [port]
  (psql port "nido_test_template" "create table app.branch_only (id int)")
  (psql port "nido_test_template" "update app.flyway_schema_history set checksum = 1 where version = '1'"))

(deftest a-branchs-baseline-never-reaches-the-template
  ;; [template-is-nidos-alone]: the first session to start builds the template for all of them, so
  ;; what its own checkout changes about the baseline must stay out of it.
  (with-branch "tpgbranch" {baseline-file baseline-sql}
    (fn [{:keys [start! branch repo]}]
      (spit (str (fs/path branch baseline-file)) (str baseline-sql "CREATE TABLE app.branch_only (id int);\n"))
      (let [{:keys [port]} (start! "tpgbranch--a")
            has #(tables port "nido_test_template" %)]
        (is (= "1" (has "flyway_schema_history")) "main's baseline is loaded")
        (is (= "0" (has "branch_only")) "and nothing of the branch's")
        (testing "a template main's baseline built is kept"
          (psql port "nido_test_template" "create table app.kept (id int)")
          (start! "tpgbranch--b")
          (is (= "1" (has "kept"))))
        (testing "one a branch's baseline built is built again from main's"
          (make-stale! port)
          (start! "tpgbranch--c")
          (is (= "0" (has "branch_only"))))
        (testing "one whose build was cut off is built again"
          (psql port "nido_test_template" "drop schema app cascade")
          (start! "tpgbranch--d")
          (is (= "1" (has "flyway_schema_history"))))
        (testing "a main that cannot be read refuses the start, and the template stands"
          (sh repo "jj" "git" "remote" "remove" "origin")
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not be read at main@origin"
                                (start! "tpgbranch--e")))
          (is (= "1" (has "flyway_schema_history"))))))))

(deftest a-baseline-main-lacks-serves-only-the-session-that-brings-it
  ;; [template-is-nidos-alone]: a project's first baseline is on a branch before it is on main.
  (with-branch "tpgfirst" {"README" "x"}
    (fn [{:keys [start! branch]}]
      (let [write! #(spit (str (fs/path branch baseline-file)) (str baseline-sql "CREATE TABLE app." % " (id int);\n"))
            _      (write! "first")
            a      (start! "tpgfirst--a")
            port   (:port a)
            _      (write! "second")
            b      (start! "tpgfirst--b")
            dbs    #(psql port "postgres" (str "select count(*) from pg_database where datname = '" % "'"))]
        (is (= ["1" "0"] (map #(tables port (:db-name a) %) ["first" "second"])))
        (is (= ["0" "1"] (map #(tables port (:db-name b) %) ["first" "second"])) "not a clone of a's")
        (is (= "0" (psql port (:db-name b) "select count(*) from second")) "the schema is on its search path")
        (is (= ["0" "0"] (map dbs ["nido_test_template" "nido_test_own_build"])) "and nothing is left for others")
        (testing "a restart keeps the session's database"
          (psql port (:db-name a) "insert into first values (1)")
          (start! "tpgfirst--a")
          (is (= "1" (psql port (:db-name a) "select count(*) from first"))))))))

(deftest a-rebuild-waits-for-a-clone-and-spares-running-sessions
  ;; [template-is-nidos-alone]
  (with-branch "tpgrebuild" {baseline-file baseline-sql}
    (fn [{:keys [start!]}]
      (let [{:keys [port db-name]} (start! "tpgrebuild--a")]
        (testing "a running session keeps its database and its open connection"
          (psql port db-name "create table app.mine (id int)")
          (let [conn (process {:out :string :err :string}
                              (pg/pg-cmd (pg/find-pg-bin-dir) "psql")
                              "-h" "127.0.0.1" "-p" (str port) "-U" "user" "-d" db-name
                              "-v" "ON_ERROR_STOP=1" "-At")
                say! #(doto ^java.io.OutputStream (:in conn) (.write (.getBytes ^String % "UTF-8")) (.flush))
                open #(psql port "postgres" (str "select count(*) from pg_stat_activity where datname = '" db-name "'"))]
            (say! "insert into app.mine values (1);\n")
            (loop [n 50] (when (and (= "0" (open)) (pos? n)) (Thread/sleep 100) (recur (dec n))))
            (is (= "1" (open)))
            (make-stale! port)
            (start! "tpgrebuild--b")
            (is (= "0" (tables port "nido_test_template" "branch_only")) "the template was rebuilt")
            (say! "insert into app.mine values (2);\n")
            (.close ^java.io.OutputStream (:in conn))
            (is (= 0 (:exit @conn)) "the connection outlived the rebuild")
            (is (= "2" (psql port db-name "select count(*) from app.mine")))))
        (testing "a template being cloned is not rebuilt until the clone is done"
          (let [real    @#'test-pg/psql!
                sqls    (atom [])
                cloning (promise)
                go      (promise)
                drop?   #(str/starts-with? % "DROP DATABASE IF EXISTS nido_test_template")
                clone?  #(str/starts-with? % "CREATE DATABASE app_test_tpgrebuild_c")]
            (with-redefs-fn
              {#'test-pg/psql! (fn [port user db sql]
                                 (when (clone? sql)
                                   (deliver cloning true)
                                   (deref go 60000 nil))
                                 (let [out (real port user db sql)]
                                   (swap! sqls conj sql)
                                   out))}
              (fn []
                (let [c (future (start! "tpgrebuild--c"))]
                  (is (true? (deref cloning 60000 false)))
                  (make-stale! port)
                  (let [d (future (start! "tpgrebuild--d"))]
                    (is (= ::waiting (deref d 4000 ::waiting)))
                    (is (not-any? drop? @sqls) "nothing is dropped while c is cloning")
                    (deliver go true)
                    (is (:db-name (deref c 60000 nil)))
                    (is (:db-name (deref d 60000 nil)))
                    (is (= [:clone :drop]
                           (keep #(cond (clone? %) :clone (drop? %) :drop) @sqls)))))))))))))
