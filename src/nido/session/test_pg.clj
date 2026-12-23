(ns nido.session.test-pg
  "The databases a session's test runs work against: one disposable Postgres
   cluster per project, a template database in it kept at main@origin, and a
   database per session cloned from that template.

   The cluster runs without fsync, full-page writes or synchronous commit, so a
   crash may cost every database in it; nothing here is worth more than the time
   the project's test fixture takes to rebuild it. That is why it is not the
   shared cluster: durability is cluster-wide, and the shared cluster holds a dev
   database worth keeping.

   Only nido connects to the template. A database cannot be cloned while anyone
   else is connected to it, and a session writing to it would leak into every
   later clone."
  (:refer-clojure :exclude [reset!])
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.launch :as launch]
   [nido.platform.process :as proc]
   [nido.session.service :as service]
   [nido.session.services.postgresql :as pg]
   [nido.session.shared-pg :as shared]
   [nido.session.state :as state])
  (:import
   [java.util.zip CRC32]))

(def ^:private template-db
  "Never a session database: those all start with the declared stem and end in
   a hash, see `session-db-name`."
  "nido_test_template")

(def ^:private own-build-db
  "Where a session's database is built when main holds no baseline (`clone-own-baseline!`)."
  "nido_test_own_build")

(def ^:private default-max-connections 200)

(defn- cluster-dir [project-name]
  (str (fs/path (core/nido-home) "test-pg" project-name)))

(defn- data-dir [project-name] (str (fs/path (cluster-dir project-name) "pg-data")))
(defn- log-file [project-name] (str (fs/path (cluster-dir project-name) "pg.log")))
(defn- lock-file [project-name] (str (fs/path (cluster-dir project-name) "test-pg.lock")))

(defn- owners-file
  "Which session each test database name of the project is taken by, {name instance-id}. Kept
   beside the cluster's data rather than in it, so a name stays its session's while its database
   is gone — dropped, rebuilt by the project's own fixture, or lost with the whole cluster."
  [project-name]
  (str (fs/path (cluster-dir project-name) "owners.edn")))

(defn- initialized? [project-name]
  (fs/exists? (str (fs/path (data-dir project-name) "PG_VERSION"))))

(defn- with-lock
  "Run (f) holding the project's test-cluster lock. A section that may start the cluster takes
   its admission first (`with-start-lock`). Not reentrant: the public
   functions take it once and call only lock-free helpers inside it."
  [project-name f]
  (fs/create-dirs (cluster-dir project-name))
  (io/with-file-lock (lock-file project-name) f))

;; ---------------------------------------------------------------------------
;; The cluster
;; ---------------------------------------------------------------------------

(def ^:private settings-file
  "Rewritten before every start, so a changed :max-connections or :settings takes
   effect the next time the cluster starts; a running cluster keeps the values it
   started with."
  "nido-test.conf")

(defn- write-settings!
  "settings: the project's own postgresql.conf parameters, name → value, written
   after nido's and so overriding them — what the project's CI database runs
   with (wal_level, timezone, …). A value is written verbatim: quote a string
   the way postgresql.conf wants it."
  [project-name max-connections settings]
  (spit (str (fs/path (data-dir project-name) settings-file))
        (str "fsync = off\n"
             "full_page_writes = off\n"
             "synchronous_commit = off\n"
             "max_connections = " max-connections "\n"
             (apply str (for [[k v] settings] (str (name k) " = " v "\n"))))))

(defn- initdb!
  "Initialize the cluster. A data dir with no PG_VERSION and no live postmaster
   is a half-made one from an interrupted init, and is replaced. The locale is
   fixed here for the cluster's life: a changed :locale takes a `reset!`."
  [bin-dir project-name db-user locale]
  (let [dir (data-dir project-name)]
    (when (and (fs/exists? dir) (not (pg/detect-running-postmaster dir)))
      (fs/delete-tree dir))
    (pg/initdb! bin-dir dir db-user locale)
    (spit (str (fs/path dir "postgresql.conf"))
          (str "\ninclude_if_exists = '" settings-file "'\n")
          :append true)))

(defn- start!
  "Start the cluster, or adopt the one already running over its data dir.
   Never touches the data of a running cluster. Returns its port."
  [bin-dir project-name max-connections settings]
  (let [dir      (data-dir project-name)
        existing (pg/finish-stopping! dir (pg/detect-running-postmaster dir))]
    (if (= :running (:status existing))
      (:port existing)
      (let [preferred (proc/deterministic-port (cluster-dir project-name) 5500 7500)
            ;; Held in the ledger for the cluster itself, as `shared-pg`'s is.
            port      (binding [proc/*port-owner* (str "test-pg:" project-name)]
                        (proc/find-available-port preferred 200 {:probe :listen :range [5500 7500]}))]
        (when (= :stale (:status existing))
          (fs/delete-if-exists (:pid-file existing)))
        (write-settings! project-name max-connections settings)
        (pg/pg-ctl-start! bin-dir dir port (log-file project-name) pg/socket-base-dir)
        (pg/wait-for-tcp! port)
        (core/log-step (str "Test cluster for " project-name " running (port " port ")"))
        port))))

(defn- with-start-lock
  "Run (f), which may start the cluster, admitted and then holding the project's test-cluster
   lock: admission is taken before the lock, so a wait for memory never holds it."
  [project-name f]
  (pg/with-start-admission (data-dir project-name) #(with-lock project-name f)))

(defn- up!
  "The cluster running, initialized first when there is none. Returns its port."
  [project-name {:keys [db-user max-connections settings locale]
                 :or {db-user "user" max-connections default-max-connections}}]
  (let [bin-dir (pg/find-pg-bin-dir)]
    (when-not (initialized? project-name)
      (initdb! bin-dir project-name db-user locale))
    (start! bin-dir project-name max-connections settings)))

(defn- psql! [port db-user db-name sql]
  (let [result (launch/sh! {:timeout-ms 300000}
                      (pg/pg-cmd (pg/find-pg-bin-dir) "psql")
                      "-h" "127.0.0.1" "-p" (str port) "-U" db-user "-d" db-name
                      "-v" "ON_ERROR_STOP=1" "-At" "-c" sql)]
    (when-not (zero? (:exit result))
      (throw (ex-info "test cluster SQL failed" {:sql sql :error (:err result)})))
    (:out result)))

(defn- database-exists? [port db-user db-name]
  (= "1" (str/trim (psql! port db-user "postgres"
                          (str "select 1 from pg_database where datname = '" db-name "'")))))

;; ---------------------------------------------------------------------------
;; The template
;; ---------------------------------------------------------------------------

(defn- built-from
  "The Flyway checksum of the baseline the template was built from, as its history records it, or
   nil when it records none: a build that was cut off before it was done."
  [port db-user {:keys [schema baseline]}]
  (let [table (str (when schema (str schema ".")) "flyway_schema_history")]
    (when (= "t" (str/trim (psql! port db-user template-db (str "select to_regclass('" table "') is not null"))))
      (some-> (psql! port db-user template-db
                     (str "select checksum from " table " where version = '" (:version baseline "1") "'"))
              str/trim not-empty parse-long))))

(defn- build-database!
  "Create the database `db-name` from the baseline under `dir`, replacing the one there is."
  [port {:keys [db-user schema baseline]} db-name dir]
  (psql! port db-user "postgres" (str "DROP DATABASE IF EXISTS " db-name " WITH (FORCE)"))
  (pg/setup-fresh-database! {:bin-dir (pg/find-pg-bin-dir) :pg-port port :db-user db-user
                             :db-name db-name :schema schema :baseline baseline
                             :project-dir dir}))

(defn- advance-to-main!
  "Apply main@origin's pending migrations to the database `db-name`."
  [port {:keys [db-user schema source-repo]} db-name]
  (shared/advance-shared-to-main! {:port port :db-name db-name :owner-user db-user
                                   :schema schema :source-repo source-repo}))

(defn- mains-baseline!
  "Write the baseline main@origin holds under `dir` and return its path, or nil when main holds
   none. Throws when main cannot be read: whether it holds one is then unknown."
  [{:keys [baseline source-repo]} dir]
  (let [file (:file baseline)
        path (str (fs/path dir file))]
    (try
      (when (shared/main-holds-file? source-repo file)
        (shared/materialize-main-file! source-repo file path)
        path)
      (catch clojure.lang.ExceptionInfo e
        (throw (ex-info (str "The test template is built from main's baseline, and " file
                             " could not be read at main@origin: " (str/trim (str (:error (ex-data e)))))
                        (assoc (ex-data e) :source-repo source-repo
                               :hint "The project must be a jj repository with a main@origin.")
                        e))))))

(defn- ensure-template!
  "Bring the template to main@origin and return whether there is one to clone. It is built from the
   baseline main holds, whichever session comes first: its own checkout may hold a branch's. One
   built from any other baseline, or never finished, is built again. Where main holds no baseline
   there is no template, and whatever stands under its name is left alone. A project with no source
   repo to read main from has its template built from the baseline in `project-dir`, by the same
   rule, and never advanced.

   Run under the lock: a clone and a rebuild or an advance must never overlap, since a clone
   refuses a template anyone is connected to."
  [port {:keys [db-user baseline project-dir source-repo] :as opts}]
  (let [exists? #(database-exists? port db-user template-db)
        build!  (fn [dir]
                  (core/log-step "Building the test template database from the baseline")
                  (build-database! port opts template-db dir))
        from?   (fn [path] (and (exists?) (= (pg/flyway-checksum path) (built-from port db-user opts))))]
    (if (and source-repo baseline)
      (let [tmp (str (fs/create-temp-dir {:prefix "nido-test-baseline"}))]
        (try
          (if-let [path (mains-baseline! opts tmp)]
            (do (when-not (from? path) (build! tmp))
                (advance-to-main! port opts template-db)
                true)
            false)
          (finally (fs/delete-tree tmp))))
      (do (when-not (if baseline (from? (str (fs/path project-dir (:file baseline)))) (exists?))
            (build! project-dir))
          (when source-repo (advance-to-main! port opts template-db))
          true))))

(defn- clone!
  "Create the database `db-name` as a copy of `from`."
  [port {:keys [db-user]} db-name from]
  (core/log-step (str "Cloning test database " db-name " from " from))
  (psql! port db-user "postgres" (str "CREATE DATABASE " db-name " TEMPLATE " from)))

(defn- clone-own-baseline!
  "Create the session database `db-name` where main holds no baseline to build a template from: from
   the one in the session's own checkout, brought to main's migrations. It is built under another
   name first, so a build cut off never stands under the session's, and is dropped after: no other
   session is given it."
  [port {:keys [db-user project-dir baseline] :as opts} db-name]
  (core/log-step (str "main@origin holds no " (:file baseline)
                      ": building this session's test database from its own checkout's"))
  (try
    (build-database! port opts own-build-db project-dir)
    (advance-to-main! port opts own-build-db)
    (clone! port opts db-name own-build-db)
    (finally
      (psql! port db-user "postgres" (str "DROP DATABASE IF EXISTS " own-build-db " WITH (FORCE)")))))

;; ---------------------------------------------------------------------------
;; Public
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :project/id :map] :map]}
  ensure-ready!
  "Bring the project's test cluster up and its template database to
   main@origin, under the project's test lock. Returns {:port p}.

   opts: :db-user, :max-connections, :settings (see `write-settings!`),
   :locale (the cluster's default collation; nil is C), and what the template
   is built from —
   :schema, :baseline and :project-dir as `setup-fresh-database!` takes them,
   and :source-repo, whose main@origin the template follows, the baseline
   included (nil: the baseline is :project-dir's, and there is no advance).
   Where main@origin holds no baseline there is no template to bring up."
  [project-name opts]
  (with-start-lock project-name
    (fn []
      (let [opts (merge {:db-user "user"} opts)
            port (up! project-name opts)]
        (ensure-template! port opts)
        {:port port}))))

(defn- instance-hash [instance-id]
  (let [crc (doto (CRC32.) (.update (.getBytes ^String instance-id "UTF-8")))]
    (format "%08x" (.getValue crc))))

(defn- db-name-of
  "`stem`, a slug of `instance-id` cut to fit, and `suffix`, within Postgres's 63-byte limit."
  [stem instance-id suffix]
  (let [slug (-> (str/lower-case instance-id)
                 (str/replace #"[^a-z0-9]+" "_")
                 (str/replace #"^_+|_+$" ""))
        room (- 63 (count stem) (count suffix) 2)
        slug (subs slug 0 (max 0 (min room (count slug))))]
    (str/join "_" (remove str/blank? [stem slug suffix]))))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  session-db-name
  "The test database name for one session: the stem, a readable slug of the
   instance id, and a hash of the instance id, within Postgres's 63-byte
   identifier limit. The hash is what keeps two sessions apart — instance ids
   that slug alike (`a-b`, `a_b`) or are truncated alike still differ in it.
   The `s` before the hash keeps these names apart from `unrecorded-db-name`'s,
   whose databases say nothing of whose they are and so are never handed out."
  [stem instance-id]
  (db-name-of stem instance-id (str "s" (instance-hash instance-id))))

(defn- unrecorded-db-name
  "The name a session's test database had before nido recorded whose each one is. Read only to
   drop what a session of that time left."
  [stem instance-id]
  (db-name-of stem instance-id (instance-hash instance-id)))

(defn- known-ids
  "Every id nido holds a record of on this home: the runtimes' (their state dirs) and the
   sessions' own (their profiles), the two a test database is keyed by."
  []
  (let [names (fn [dir f] (when (fs/exists? dir) (map (comp str f) (fs/list-dir dir))))]
    (concat (names (state/state-dir) fs/file-name)
            (names (fs/path (core/nido-home) "profiles") (comp fs/strip-ext fs/file-name)))))

(defn- drop-unrecorded-db!
  "Drop the database `instance-id` was handed before nido recorded whose each one is. Nothing on it
   says whose it is, so it goes only when no other id nido knows (`known-ids`) gives its name: a
   session made since was never handed one. Left, too, while anything is connected to it, unless
   `force?`: its session may still be working against it, and its next start tries again."
  [port db-user stem instance-id {:keys [force?]}]
  (let [db-name (unrecorded-db-name stem instance-id)
        leave!  #(core/log-step (str "Leaving old test database " db-name ": " %))]
    (when (database-exists? port db-user db-name)
      (cond
        (some #(and (not= instance-id %) (= db-name (unrecorded-db-name stem %))) (known-ids))
        (leave! "another session's id gives the same name")

        (and (not force?)
             (not= "0" (str/trim (psql! port db-user "postgres"
                                        (str "select count(*) from pg_stat_activity where datname = '"
                                             db-name "'")))))
        (leave! "it is in use")

        :else
        (do (core/log-step (str "Dropping old test database " db-name))
            (psql! port db-user "postgres"
                   (str "DROP DATABASE IF EXISTS " db-name (when force? " WITH (FORCE)"))))))))

(defn- owner-of
  "The instance id session database name `db-name` is taken by: as the comment on the database
   records, else as `owners-file` does — the database is gone, or the project's fixture made it
   again without the comment. nil when neither names one: nido never handed the name out."
  [project-name port db-user db-name]
  (or (not-empty (str/trim (psql! port db-user "postgres"
                                  (str "select coalesce(shobj_description(oid, 'pg_database'), '')"
                                       " from pg_database where datname = '" db-name "'"))))
      (get (io/read-edn (owners-file project-name)) db-name)))

(defn- take-name!
  "Record that `db-name` is `instance-id`'s, before its database is made. Run under the lock."
  [project-name db-name instance-id]
  (let [owners (io/read-edn (owners-file project-name))]
    (when (not= instance-id (get owners db-name))
      (io/write-edn! (owners-file project-name) (assoc owners db-name instance-id)))))

(defn- release-name!
  "Forget that `db-name` is `instance-id`'s; another session's name is left. Run under the lock."
  [project-name db-name instance-id]
  (let [owners (io/read-edn (owners-file project-name))]
    (when (= instance-id (get owners db-name))
      (io/write-edn! (owners-file project-name) (dissoc owners db-name)))))

(defn- own!
  "Record on session database `db-name` that it is `instance-id`'s."
  [port db-user db-name instance-id]
  (psql! port db-user "postgres"
         (str "COMMENT ON DATABASE " db-name " IS '" (str/replace instance-id "'" "''") "'")))

(defn ^{:malli/schema [:=> [:cat :project/id :map] :map]}
  ensure-session-db!
  "Create a session's test database from the template when it does not exist;
   where main@origin holds no baseline, from its own checkout's instead.
   Idempotent: an existing database is left as the session last left it. The
   database records whose it is, as `owners-file` does while there is none, and
   a name that is another session's, whose id gave the same one, is refused
   rather than shared. The one the session had before nido recorded owners is
   dropped (`drop-unrecorded-db!`); failing to costs the start nothing.
   opts: those of `ensure-ready!`, plus :db-stem and :instance-id.
   Returns {:port p :db-name n}."
  [project-name {:keys [db-user schema db-stem instance-id] :or {db-user "user"} :as opts}]
  (let [db-name (session-db-name db-stem instance-id)
        opts    (assoc opts :db-user db-user)]
    (with-start-lock project-name
      (fn []
        (let [port      (up! project-name opts)
              template? (ensure-template! port opts)]
          (when-let [owner (owner-of project-name port db-user db-name)]
            (when (not= owner instance-id)
              (throw (ex-info (str "The test database " db-name " is " owner "'s: " instance-id
                                   " gives the same name")
                              {:db-name db-name :owner owner :instance-id instance-id
                               :hint "Start the session under another name."}))))
          (take-name! project-name db-name instance-id)
          (when-not (database-exists? port db-user db-name)
            (if template?
              (clone! port opts db-name template-db)
              (clone-own-baseline! port opts db-name))
            ;; A clone does not inherit database-level settings.
            (when schema
              (psql! port db-user "postgres"
                     (str "ALTER DATABASE " db-name " SET search_path TO " schema ", public"))))
          (own! port db-user db-name instance-id)
          (try (drop-unrecorded-db! port db-user db-stem instance-id {})
               (catch Exception e
                 (core/log-step (str "warning: dropping the session's old test database: " (ex-message e)))))
          {:port port :db-name db-name})))))

(defn ^{:malli/schema [:=> [:cat :project/id :map] :any]}
  drop-session-db!
  "Drop a session's test database if it exists, bringing the test cluster up
   to do so, and free its name; one that is another session's
   (`ensure-session-db!`) is left. So is dropped the one it had before nido
   recorded owners (`drop-unrecorded-db!`). A project with no
   test cluster has no database to drop.
   opts: :db-user, :max-connections, :settings, :locale, :db-stem, :instance-id."
  [project-name {:keys [db-user db-stem instance-id] :or {db-user "user"} :as opts}]
  (let [db-name (session-db-name db-stem instance-id)]
    (when (initialized? project-name)
      (with-start-lock project-name
        (fn []
          (let [port (up! project-name opts)]
            (if (contains? #{nil instance-id} (owner-of project-name port db-user db-name))
              (do (core/log-step (str "Dropping test database " db-name " (if exists)"))
                  (psql! port db-user "postgres"
                         (str "DROP DATABASE IF EXISTS " db-name " WITH (FORCE)")))
              (core/log-step (str "Leaving test database " db-name ", another session's")))
            (drop-unrecorded-db! port db-user db-stem instance-id {:force? true})))))
    (when (fs/exists? (owners-file project-name))
      (with-lock project-name #(release-name! project-name db-name instance-id)))))

(defn ^{:malli/schema [:=> [:cat :project/id] :any]}
  status
  "Print what state the project's test cluster is in, and which databases it holds."
  [project-name]
  (let [dir      (data-dir project-name)
        running  (when (initialized? project-name) (pg/detect-running-postmaster dir))
        port     (when (= :running (:status running)) (:port running))]
    (println "nido test cluster:")
    (println "  project:" project-name)
    (println "  data-dir:" dir)
    (println "  initialized?:" (initialized? project-name))
    (println "  running?:" (boolean port))
    (when port
      (println "  port:" port)
      (println "  databases:")
      (doseq [db (->> (str/split-lines
                       (psql! port "user" "postgres"
                              "select datname from pg_database where not datistemplate and datname <> 'postgres' order by 1"))
                      (remove str/blank?))]
        (println "   " db (if (= db template-db) "(template)" ""))))))

(defn ^{:malli/schema [:=> [:cat :project/id] :any]}
  reset!
  "Stop the test cluster and delete it, with every session's test database in
   it. The next session start, or a session's next test run, rebuilds what it
   needs; each name stays its session's (`owners-file`), whose context still
   gives it."
  [project-name]
  (with-lock project-name
    (fn []
      (let [dir (data-dir project-name)]
        (when (fs/exists? dir)
          (when (= :running (:status (pg/detect-running-postmaster dir)))
            (pg/pg-ctl-stop! dir))
          (fs/delete-tree dir)
          (core/log-step (str "Deleted the test cluster for " project-name)))))))

;; ---------------------------------------------------------------------------
;; The session service
;; ---------------------------------------------------------------------------

(defn- service-opts [service-def ctx]
  (let [project-dir (get-in ctx [:session :project-dir])]
    (merge (select-keys service-def [:db-user :schema :baseline :max-connections :settings :locale :db-stem])
           {:project-dir project-dir
            :instance-id (or (get-in ctx [:session :instance-id])
                             (get-in ctx [:session :project-name]))
            :source-repo ((requiring-resolve 'nido.session.engine/source-project-root)
                          project-dir)})))

(defn- start-db! [{:keys [db-user db-password] :or {db-user "user" db-password "password"} :as service-def}
                  ctx]
  (let [project-name (get-in ctx [:session :project-name])
        {:keys [port db-name]} (ensure-session-db! project-name (service-opts service-def ctx))]
    {:state {:project-name project-name :port port :db-name db-name}
     :context {:port port :db-name db-name :db-user db-user :db-password db-password}}))

(defmethod service/start-service! :test-pg
  [service-def ctx _opts]
  (start-db! service-def ctx))

(defn ^{:malli/schema [:=> [:cat :map :map :string] :map]}
  member-context
  "The context `service-def` hands a session that shares a runtime it does not run out of: a test
   database of its own, keyed by `session-key` rather than by the runtime, created from the
   template when missing. `ctx` is the runtime's. Sessions sharing a runtime share its dev
   database; the runtime's test database is the one its own REPL reads."
  [service-def ctx session-key]
  (:context (start-db! service-def (assoc-in ctx [:session :instance-id] session-key))))

(defmethod service/stop-service! :test-pg
  [_service-def _saved-state]
  (core/log-step "Leaving the test cluster running; the session keeps its test database."))

(defmethod service/service-status :test-pg
  [_service-def {:keys [project-name port]}]
  (let [running (when project-name (pg/detect-running-postmaster (data-dir project-name)))]
    {:alive? (= :running (:status running))
     :listening? (boolean (and port (proc/tcp-open? port)))
     :port port}))
