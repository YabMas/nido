(ns nido.session.services.postgresql
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.admission :as admission]
   [nido.platform.core :as core]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.launch :as launch]
   [nido.platform.process :as proc]
   [nido.session.context :as ctx]
   [nido.session.service :as service]
   [nido.session.service-job :as service-job]
   [nido.session.state :as state])
  (:import
   [java.util.zip CRC32]))

(def ^:private probe-ms 30000)
(def ^:private pg-ms
  "The deadline of a psql, initdb, createdb, dropdb or pg_ctl stop call."
  300000)
(def ^:private copy-ms
  "The deadline of a PGDATA copy (a full one where there is no copy-on-write) or a baseline dump load."
  14400000)

(defn- keg-bin-dirs
  "The bin directories of Homebrew postgresql kegs under `opt-dir`."
  [opt-dir]
  (when (fs/exists? opt-dir)
    (->> (fs/list-dir opt-dir)
         (filter #(str/starts-with? (str (fs/file-name %)) "postgresql"))
         (map #(str (fs/path % "bin"))))))

(defn- debian-bin-dirs
  "The bin directories of Debian-layout installs under `root` (/usr/lib/postgresql/<major>/bin),
   highest major first — Debian keeps initdb off PATH, one directory per major."
  [root]
  (when (fs/exists? root)
    (->> (fs/list-dir root)
         (keep #(when-let [major (parse-long (str (fs/file-name %)))] [major %]))
         (sort-by first >)
         (map #(str (fs/path (second %) "bin"))))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :Path]]}
  find-pg-bin-dir
  "The directory holding initdb: from PATH, else a Homebrew keg, else a Debian-layout
   /usr/lib/postgresql/<major>/bin with the highest major first. Throws when there is none."
  []
  (let [result (launch/sh! {:timeout-ms probe-ms} "which" "initdb")]
    (if (zero? (:exit result))
      (str (fs/parent (str/trim (:out result))))
      (let [candidates (concat (keg-bin-dirs "/opt/homebrew/opt")
                               (keg-bin-dirs "/usr/local/opt")
                               (debian-bin-dirs "/usr/lib/postgresql"))
            found (first (filter #(fs/exists? (str (fs/path % "initdb"))) candidates))]
        (when-not found
          (throw (ex-info "PostgreSQL not found. Install with: brew install postgresql (macOS) or apt install postgresql-<major> (Debian/Ubuntu)"
                          {:hint "Ensure initdb is on PATH, or install PostgreSQL via Homebrew or apt."})))
        found))))

(defn ^{:malli/schema [:=> [:cat :Path :string] :string]}
  pg-cmd [bin-dir cmd]
  (let [full (str (fs/path bin-dir cmd))]
    (if (fs/exists? full) full cmd)))

(def socket-base-dir
  "Short, shared base for Unix-domain sockets. macOS caps `sun_path` at
   103 bytes, so PGDATA paths under `~/.nido/state/<long-instance-id>/
   pg-data/` overflow as soon as you append `.s.PGSQL.<port>`. Pointing
   PG's `-k` at a short directory keeps the socket file under the limit;
   different ports → different socket file names, so concurrent sessions
   and CI clusters coexist here without collision."
  "/tmp/nido-pg-sock")

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  flyway-checksum
  "Computes a Flyway-compatible CRC32 checksum over a SQL file.
   Reads line-by-line, converts each line to UTF-8 bytes, updates CRC32.
   Public: nido.session.shared-pg reuses it to record history rows when advancing the
   shared cluster, and it must match Flyway's own checksum exactly."
  [file-path]
  (let [crc (CRC32.)
        content (slurp file-path)]
    (doseq [line (str/split-lines content)]
      (let [bytes (.getBytes ^String line "UTF-8")]
        (.update crc bytes 0 (alength bytes))))
    (unchecked-int (.getValue crc))))

(defn- load-baseline!
  "Loads a baseline SQL dump via psql and inserts a Flyway history record."
  [{:keys [bin-dir pg-port db-user db-name schema baseline project-dir]}]
  (let [{:keys [file version description]
         :or {version "1" description "baseline"}} baseline
        sql-path (str (fs/path project-dir file))
        checksum (flyway-checksum sql-path)]
    (core/log-step (str "Loading baseline: " file))
    (let [result (launch/sh! {:timeout-ms copy-ms}
                        (pg-cmd bin-dir "psql")
                        "-h" "127.0.0.1" "-p" (str pg-port) "-U" db-user "-d" db-name
                        "-f" sql-path)]
      (when-not (zero? (:exit result))
        (throw (ex-info "Baseline SQL load failed"
                        {:error (:err result) :output (:out result)}))))
    (let [flyway-table (if schema
                         (str schema ".flyway_schema_history")
                         "flyway_schema_history")
          search-path-sql (when schema
                            (str "ALTER DATABASE " db-name
                                 " SET search_path TO " schema ", public; "))
          insert-sql (str "INSERT INTO " flyway-table
                          " (installed_rank, version, description, type, script,"
                          " checksum, installed_by, execution_time, success)"
                          " VALUES (1, '" version "', '" description "', 'SQL',"
                          " 'V" version "__" description ".sql', "
                          checksum ", '" db-user "', 0, true);")
          sql (str search-path-sql insert-sql)
          result (launch/sh! {:timeout-ms pg-ms}
                        (pg-cmd bin-dir "psql")
                        "-h" "127.0.0.1" "-p" (str pg-port) "-U" db-user "-d" db-name
                        "-c" sql)]
      (when-not (zero? (:exit result))
        (throw (ex-info "Flyway baseline record insert failed"
                        {:error (:err result) :output (:out result)}))))
    (core/log-step "Baseline loaded and Flyway history record inserted")))

;; ---------------------------------------------------------------------------
;; Cluster lifecycle helpers (reusable: session pg + template pg)
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :Path :Path :string [:maybe :string]] :any]}
  initdb!
  "Run initdb on data-dir if not already initialized. Idempotent.
   locale: the cluster's default locale, which every database created without
   one of its own collates by (e.g. \"en_US.UTF-8\"); nil is the C locale."
  [bin-dir data-dir db-user locale]
  (when-not (fs/exists? (str (fs/path data-dir "PG_VERSION")))
    (core/log-step (str "Initializing PostgreSQL data directory at " data-dir))
    (let [result (launch/sh! {:timeout-ms pg-ms}
                        (pg-cmd bin-dir "initdb")
                        "-D" data-dir
                        "--auth" "trust"
                        "--username" db-user
                        "--encoding" "UTF8"
                        (if locale (str "--locale=" locale) "--no-locale"))]
      (when-not (zero? (:exit result))
        (throw (ex-info "initdb failed" {:error (:err result) :output (:out result)}))))))

(defn ^{:malli/schema [:=> [:cat :Path] :boolean]}
  template-stopped?
  "A PGDATA dir is considered stopped iff it has no postmaster.pid file.
   pg_ctl removes it on clean shutdown."
  [data-dir]
  (not (fs/exists? (str (fs/path data-dir "postmaster.pid")))))

(defn- cow-copy-args
  "cp's arguments for a copy-on-write clone on this OS: clonefile on macOS, reflink elsewhere."
  []
  (if (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac")
    ["cp" "-cR"]
    ["cp" "-a" "--reflink=always"]))

(defn- copy-tree-cheaply!
  "Copy directory `source` to `target` (which must not exist) with copy-on-write where the
   filesystem has it, else a full copy that the log names as one. Throws only when even the
   full copy fails."
  [source target]
  (core/log-step "Cloning template PGDATA (copy-on-write)")
  (let [cow (launch/sh! {:timeout-ms copy-ms}
                   (conj (cow-copy-args) (str source) (str target)))]
    (when-not (zero? (:exit cow))
      (when (fs/exists? target) (fs/delete-tree target))
      (core/log-step (str "Copy-on-write clone unavailable here (" (str/trim (str (:err cow)))
                          "); taking a full copy of PGDATA instead"))
      (let [full (launch/sh! {:timeout-ms copy-ms}
                        "cp" "-R" (str source) (str target))]
        (when-not (zero? (:exit full))
          (throw (ex-info "Failed to clone PGDATA"
                          {:source source :target target :error (:err full)})))))))

(defn ^{:malli/schema [:=> [:cat :Path :Path] :any]}
  clone-pgdata!
  "Clone source-data-dir to target-data-dir with the filesystem's copy-on-write — clonefile on
   macOS, reflink on Linux — so the clone is essentially free: blocks are shared until either
   side mutates. Where the filesystem has no copy-on-write it takes a full copy and says so in
   the log; it never fails for want of one. Source must be stopped (no postmaster.pid) and have
   no refresh snapshot beside it. Target must not yet exist."
  [source-data-dir target-data-dir]
  (when-not (fs/exists? (str (fs/path source-data-dir "PG_VERSION")))
    (throw (ex-info "Template PGDATA does not exist or is not initialized"
                    {:source source-data-dir
                     :hint "Run `bb nido:template:pg:init :project <name>` first."})))
  (when-not (template-stopped? source-data-dir)
    (throw (ex-info "Template Postgres is not stopped (postmaster.pid present)"
                    {:source source-data-dir
                     :hint "Stop the template cluster before cloning a worktree from it."})))
  ;; A clone taken mid-refresh copies a database the refresh has dropped and
  ;; not yet restored: it boots, and fails later on whatever the project's
  ;; migrations make of an empty schema.
  (when (fs/exists? (state/refresh-snapshot-dir source-data-dir))
    (throw (ex-info (str "Template holds an unfinished refresh (a pre-refresh snapshot "
                         "is still beside it); refusing to clone it")
                    {:source source-data-dir
                     :snapshot (state/refresh-snapshot-dir source-data-dir)
                     :hint (str "If no refresh is running, restore the pre-refresh template with "
                                "`bb nido:template:pg:rollback :project <name>`.")})))
  (when (fs/exists? target-data-dir)
    (throw (ex-info "Target PGDATA already exists; refusing to overwrite"
                    {:target target-data-dir})))
  (when-let [parent (fs/parent target-data-dir)]
    (fs/create-dirs parent))
  (copy-tree-cheaply! source-data-dir target-data-dir))

(declare detect-running-postmaster)

(defn ^{:malli/schema [:=> [:cat :Path :any] :any]}
  with-start-admission
  "Run `f`, which may start the postmaster over `data-dir`, admitted: as a start of the
   :session-start kind — the start of a session service, whoever asks for it: a shared, test or
   template cluster as much as a session's own — on what already covers one (`admission/covered?`),
   else under a lease of its own taken here, held while `f` runs and released however it ends.
   Nothing is leased for a cluster found running, which `f` adopts. Take it BEFORE any lock `f`
   takes: a cluster `f` finds stopped under its lock, though it was running here, is refused
   rather than started (`pg-ctl-start!`), never waited for holding the lock."
  [data-dir f]
  (if (or (admission/covered? :session-start)
          (= :running (:status (detect-running-postmaster data-dir))))
    (f)
    (admission/with-lease
     :session-start
     {:on-wait #(core/log-step (str "Waiting for memory to start PostgreSQL (data-dir=" data-dir "): " %))}
     f)))

(def ^:private pg-ctl-start-ms
  "How long `pg_ctl start -w` may take before its start is ended: its own wait is 60s."
  (* 5 60 1000))

(def ^:private end-rounds
  "How many times a deadline's end is tried before its starter is answered, the rest of the tries
   going on behind it."
  3)

(defn- with-descendants
  "Process handles `phs` and every live descendant of each, read from the kernel with no command."
  [phs]
  (into (set phs)
        (mapcat #(iterator-seq (.iterator (.descendants ^java.lang.ProcessHandle %))))
        phs))

(defn- try-end!
  "One try at ending Enclosure `id` through its driver; a throw answers as an end not confirmed."
  [id]
  (try (enclosure/end! launch/call! id)
       (catch Exception e {:ended false :why (or (ex-message e) (str e))})))

(defn- end-whole!
  "End Enclosure `id`, whose starter's wrapper is `ph`, not giving up when its driver cannot. The
   wrapper's process tree is read before the first try, while the postmaster is still below
   `pg_ctl`; where a try is not confirmed — a driver that cannot list members signals none — that
   tree is killed by its handles, which needs no command, and the driver is asked again. Answers
   the last try's Ended; one still unconfirmed after `end-rounds` is tried on in the background,
   for as long as this process lives, until the driver confirms it."
  [id ph]
  (let [tree (with-descendants [ph])]
    (loop [n 1]
      (let [end (try-end! id)]
        (if (:ended end)
          end
          (do (doseq [^java.lang.ProcessHandle p (with-descendants tree)] (.destroyForcibly p))
              (if (< n end-rounds)
                (do (Thread/sleep 200) (recur (inc n)))
                (do (future (loop [] (when-not (:ended (try-end! id)) (Thread/sleep 5000) (recur))))
                    end))))))))

(defn ^{:malli/schema [:=> [:cat :map [:map-of :string :string] [:sequential :string] :int]
                        [:map [:exit :int] [:out :string] [:err :string]]]}
  run-in-enclosure!
  "Run `argv` with `env` added to its environment in `enclosure` through platform-launch's
   start-owned!, to its exit or `timeout-ms`, as {:exit :out :err} — exit 124 when the deadline
   ended it, 127 when it did not start, each with why on :err. What it forks stays in the
   Enclosure past its exit. A deadline ends the whole Enclosure — every member, the postmaster
   `pg_ctl` may have forked among them — never only the wrapper, which would leave what it ran
   alive [never-kills-to-make-room-stops-for-own-reasons]; where the driver cannot, the process
   tree is killed directly and the end retried until confirmed (`end-whole!`), and an end not yet
   confirmed is said on :err."
  [enclosure env argv timeout-ms]
  (let [sp (launch/start-owned! enclosure (launch/argv-in nil env argv)
                                {:in :kept :out :pipe :err :pipe} :enclosure)]
    (if-not (:started sp)
      {:exit 127 :out "" :err (str "could not be started: " (:because sp))}
      (let [out (future (slurp (:out sp) :encoding "UTF-8"))
            err (future (slurp (:err sp) :encoding "UTF-8"))
            ph  (.orElse (java.lang.ProcessHandle/of (:pid sp)) nil)
            ended (when ph (deref (.onExit ^java.lang.ProcessHandle ph) timeout-ms nil))]
        (if (and ph (nil? ended))
          (let [end (end-whole! (:enclosure sp) ph)]
            {:exit 124 :out ""
             :err  (str (first argv) " did not end within " timeout-ms " ms"
                        (when-not (:ended end)
                          (str "; its Enclosure " (:enclosure sp) " was not confirmed ended, and is still being ended: " (:why end))))})
          (let [x (loop [n 0]
                    (let [e (:exit (launch/exit-of (str (:enclosure sp) "/" (:pid sp))))]
                      (if (or (int? e) (> n 50)) e (do (Thread/sleep 20) (recur (inc n))))))]
            {:exit (if (int? x) x 1) :out (deref out 5000 "") :err (deref err 5000 "")}))))))

(defn- start-postmaster!
  "Run pg_ctl start, waiting until the postmaster accepts connections."
  [bin-dir data-dir pg-port log-path socket-dir server-settings]
   ;; LC_ALL / LANG must be set BEFORE pg_ctl forks the postmaster — on macOS
   ;; PG's startup invokes locale-sensitive code that becomes multithreaded
   ;; when the locale is empty, which fails the single-threaded-fork invariant
   ;; ("postmaster became multithreaded during startup"). Coordinator-driven
   ;; spawns from launchd have a minimal env (Stage 4 plist) and trigger this;
   ;; setting locale explicitly here protects every caller regardless of
   ;; ambient env. en_US.UTF-8 is a safe, ubiquitous macOS default.
   ;; A project-wide cluster — the shared one Sessions use, the test cluster, a template — is no
   ;; Session's: pg_ctl starts in a :session Enclosure of its own owned by its clutch's operator,
   ;; so the postmaster it forks sits there, uncapped and ranked as a session, whoever started it,
   ;; and outlives pg_ctl's exit [session-services-placed-on-their-own].
   (let [enc    (enclosure/make (:owner (launch/operator-enclosure)) :session {})
         result (run-in-enclosure!
                 enc {"LC_ALL" "en_US.UTF-8" "LANG" "en_US.UTF-8"}
                 [(pg-cmd bin-dir "pg_ctl")
                  "start" "-D" (str data-dir)
                  "-l" (str log-path)
                  "-o" (str "-p " pg-port " -k " socket-dir " -h 127.0.0.1"
                            (apply str (for [[k v] server-settings] (str " -c " k "=" v))))
                  "-w"]
                 pg-ctl-start-ms)]
     (when-not (zero? (:exit result))
       ;; pg_ctl writes "could not start server" to stderr but the actual
       ;; FATAL line is in log-path — slurp it so callers see the real reason.
       (let [pg-log (when (fs/exists? log-path)
                      (try (slurp log-path) (catch Exception _ nil)))]
         (throw (ex-info "pg_ctl start failed"
                         {:error    (:err result)
                          :output   (:out result)
                          :log-path log-path
                          :pg-log   pg-log}))))))

(defn ^{:malli/schema [:=> [:cat :Path :Path :int :Path [:? :any] [:? [:map-of :string :any]]] :any]}
  pg-ctl-start!
  "Start a Postgres cluster on a given port. Overrides port and socket dir via
   `-o` so the cloned cluster's stored postgresql.conf doesn't need editing.

   The optional `socket-dir` (4-arg arity → defaults to `data-dir`)
   controls where PG creates its Unix-domain socket. macOS's `sun_path`
   limit (103 bytes) makes the default impractical for deeply nested
   PGDATAs (e.g. CI step work-dirs under `~/.nido/state/<…>/runs/<…>/
   steps/<…>/work/pg-data/`); pass `/tmp` (or any short writable dir)
   for those callers.

   `server-settings` (name → value) are passed as `-c` flags, so they hold for
   this start whatever the cloned postgresql.conf says.

   It starts only on what covers a :session-start (`admission/covered?`) — a verb's allocation, or
   the lease of a session start or of `with-start-admission`, taken before any lock — and throws,
   starting nothing, outside one: it never waits for memory itself, so it never waits holding a
   lock its caller took."
  ([bin-dir data-dir pg-port log-path]
   (pg-ctl-start! bin-dir data-dir pg-port log-path data-dir))
  ([bin-dir data-dir pg-port log-path socket-dir]
   (pg-ctl-start! bin-dir data-dir pg-port log-path socket-dir {}))
  ([bin-dir data-dir pg-port log-path socket-dir server-settings]
   (core/log-step (str "Starting PostgreSQL on port " pg-port " (data-dir=" data-dir ")"))
   ;; The `-k` socket dir is a precondition of the flag, not something PG
   ;; creates. macOS reaps idle `/tmp` entries, so a short-lived socket-base-dir
   ;; under /tmp can vanish while a cluster is down — the next start then dies
   ;; with "could not create lock file …: No such file or directory". Ensure it
   ;; here so every caller (session, shared cluster, template) is protected.
   (fs/create-dirs socket-dir)
   (cond
     ;; On the allocation or lease of the start it is made in.
     (admission/covered? :session-start)
     (start-postmaster! bin-dir data-dir pg-port log-path socket-dir server-settings)

     :else
     (throw (ex-info (str "PostgreSQL start not admitted (data-dir=" data-dir "): take "
                          "pg/with-start-admission before any lock the start runs under")
                     {:data-dir data-dir :reason :start-not-admitted})))))

(defn- await-foreground!
  "Wait until the postmaster service Job `job` started answers on `pg-port`; throws, with its log,
   when it exits first or `timeout-ms` pass."
  [job pg-port log-path timeout-ms]
  (let [deadline (+ (proc/awake-ms) timeout-ms)]
    (loop []
      (cond
        (proc/tcp-open? pg-port) true
        (:exit (service-job/exit job))
        (throw (ex-info "PostgreSQL exited before it accepted connections"
                        {:port pg-port :exit (:exit (service-job/exit job)) :log-path log-path
                         :pg-log (when (fs/exists? log-path) (try (slurp log-path) (catch Exception _ nil)))}))
        (> (proc/awake-ms) deadline)
        (throw (ex-info "Timed out waiting for PostgreSQL" {:port pg-port :log-path log-path}))
        :else (do (Thread/sleep 100) (recur))))))

(defn- start-session-postmaster!
  "Start runtime `instance-id`'s own cluster over `data-dir` as its Session's :pg service Job — the
   postmaster in the foreground of its wrapper, never daemonized through pg_ctl, so its Job's
   Enclosure holds it and its exit is kept [service-jobs] — and wait until it accepts connections.
   Started only inside an admitted session start, as `pg-ctl-start!` is. Answers the Job."
  [bin-dir data-dir pg-port log-path socket-dir project-name instance-id]
  (core/log-step (str "Starting PostgreSQL on port " pg-port " (data-dir=" data-dir ")"))
  (fs/create-dirs socket-dir)
  (when-not (admission/covered? :session-start)
    (throw (ex-info (str "PostgreSQL start not admitted (data-dir=" data-dir ")") {:data-dir data-dir})))
  (let [cmd (str/join " " (map proc/quoted
                               [(pg-cmd bin-dir "postgres") "-D" (str data-dir) "-p" (str pg-port)
                                "-k" (str socket-dir) "-h" "127.0.0.1"]))
        job (service-job/start! {:project project-name :instance-id instance-id :service :pg
                                 ;; The locale is set before the postmaster starts: an empty one
                                 ;; makes its startup multithreaded on macOS, which it refuses.
                                 :argv ["bash" "-c" (str "exec " cmd " >> " (proc/quoted (str log-path)) " 2>&1")]
                                 :env {"LC_ALL" "en_US.UTF-8" "LANG" "en_US.UTF-8"}})]
    (await-foreground! job pg-port log-path 60000)
    job))

(defn ^{:malli/schema [:=> [:cat :int [:? :any]] :any]}
  wait-for-tcp!
  "Block until the given port accepts TCP connections, or throw on timeout."
  ([pg-port] (wait-for-tcp! pg-port 15000))
  ([pg-port timeout-ms]
   (let [deadline (+ (proc/awake-ms) timeout-ms)]
     (loop []
       (cond
         (proc/tcp-open? pg-port) true
         (> (proc/awake-ms) deadline)
         (throw (ex-info "Timed out waiting for PostgreSQL" {:port pg-port}))
         :else (do (Thread/sleep 250) (recur)))))))

(def ^:private stop-wait-secs
  "How long each `pg_ctl stop` waits for the postmaster to exit. pg_ctl's own
   default is 60s, and a fast shutdown's checkpoint on a large dev cluster
   routinely runs past it."
  180)

(defn- pg-ctl-stop-mode!
  "Run `pg_ctl stop -m <mode>` and wait for the postmaster to exit. True iff it did."
  [bin-dir data-dir mode]
  (zero? (:exit (launch/sh! {:timeout-ms pg-ms}
                       (pg-cmd bin-dir "pg_ctl")
                       "stop" "-D" data-dir "-m" mode "-w" "-t" (str stop-wait-secs)))))

(defn ^{:malli/schema [:=> [:cat :Path] :boolean]}
  pg-ctl-stop!
  "Stop a Postgres cluster. Returns true when pg_ctl saw the postmaster exit.

   A fast stop that outlasts its wait escalates to an immediate stop, never
   straight to a raw kill: SIGKILLing a postmaster mid-shutdown orphans its
   checkpointer, which keeps the shared-memory segment, and the next start
   on this PGDATA dies on 'pre-existing shared memory block is still in use'.
   The raw kill below is for when pg_ctl itself is unavailable or failed both."
  [data-dir]
  (when (and data-dir (fs/exists? data-dir))
    (core/log-step (str "Stopping PostgreSQL at " data-dir))
    (let [bin-dir (try (find-pg-bin-dir) (catch Exception _ nil))
          stopped? (when bin-dir
                     (or (pg-ctl-stop-mode! bin-dir data-dir "fast")
                         (do (core/log-step "Fast stop did not complete; escalating to immediate")
                             (pg-ctl-stop-mode! bin-dir data-dir "immediate"))))]
      (when-not stopped?
        (let [pid-file (str (fs/path data-dir "postmaster.pid"))]
          (when (fs/exists? pid-file)
            (when-let [pid (some-> (slurp pid-file) str/split-lines first str/trim parse-long)]
              (core/log-step (str "Falling back to kill for PG pid " pid))
              (proc/stop-process! pid)))))
      (boolean stopped?))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :int]]}
  read-pg-pid
  "Read the postmaster pid from a running cluster's postmaster.pid."
  [data-dir]
  (let [pid-file (str (fs/path data-dir "postmaster.pid"))]
    (when (fs/exists? pid-file)
      (some-> (slurp pid-file) str/split-lines first str/trim parse-long))))

(defn- read-postmaster-pid-file
  "Parse PGDATA/postmaster.pid into {:pid :port :pm-status}. PG writes a fixed
   line layout: line 1 = pid, line 4 = port, line 8 = the postmaster's status
   (\"starting\", \"ready\", \"standby\" or \"stopping\", space-padded; nil
   when absent, as before the postmaster has written it). Returns nil if the
   file is absent or its pid/port are unparseable."
  [data-dir]
  (let [pid-file (str (fs/path data-dir "postmaster.pid"))]
    (when (fs/exists? pid-file)
      (try
        (let [lines (str/split-lines (slurp pid-file))
              pid   (some-> (nth lines 0 nil) str/trim parse-long)
              port  (some-> (nth lines 3 nil) str/trim parse-long)
              pm    (some-> (nth lines 7 nil) str/trim not-empty)]
          (when (and (pos-int? pid) (pos-int? port))
            {:pid pid :port port :pm-status pm}))
        (catch Exception _ nil)))))

(defn ^{:malli/schema [:=> [:cat :Path] :map]}
  detect-running-postmaster
  "Inspect PGDATA for a live postmaster. Returns:
     {:status :running  :pid :port}   — live postmaster, adopt it
     {:status :stopping :pid :port}   — live, but a shutdown was requested: it
                                        refuses every new connection, so it must
                                        not be adopted (see finish-stopping!)
     {:status :stale    :pid-file …}  — pid file present but process dead
     nil                              — no pid file, free to start fresh"
  [data-dir]
  (when-let [{:keys [pid port pm-status]} (read-postmaster-pid-file data-dir)]
    (cond
      (not (proc/process-alive? pid))
      {:status :stale :pid pid :pid-file (str (fs/path data-dir "postmaster.pid"))}

      (= "stopping" pm-status) {:status :stopping :pid pid :port port}
      :else                    {:status :running :pid pid :port port})))

(defn ^{:malli/schema [:=> [:cat :Path [:maybe :map]] [:maybe :map]]}
  finish-stopping!
  "Given `existing` from detect-running-postmaster: when it is :stopping, finish
   that shutdown with pg-ctl-stop! and return the postmaster's state afterwards
   (nil or :stale, ready for a fresh start); otherwise return `existing` as is.

   A SMART shutdown (a bare SIGTERM to the postmaster — e.g. macOS terminating
   the terminal app a cluster was started from) waits for every client to
   disconnect, and long-lived session JVMs never do: the cluster then sits
   refusing all new connections indefinitely while its pid is alive. Finishing
   it costs the connected clients nothing they were not already losing, and is
   the only way a start can succeed. Callers that adopt a running postmaster
   call this first."
  [data-dir existing]
  (if (= :stopping (:status existing))
    (do (core/log-step (str "PostgreSQL at " data-dir " (pid " (:pid existing)
                            ") is shutting down and refusing connections; finishing the shutdown"))
        (pg-ctl-stop! data-dir)
        (detect-running-postmaster data-dir))
    existing))

(defn ^{:malli/schema [:=> [:cat :Path :int :string :string] :any]}
  dropdb!
  "Drop the named database if it exists. Wraps `dropdb --if-exists`, which
   connects to the maintenance `postgres` DB. Caller must ensure no other
   client is connected to db-name."
  [bin-dir pg-port db-user db-name]
  (core/log-step (str "Dropping database '" db-name "' (if exists)..."))
  (let [result (launch/sh! {:timeout-ms pg-ms}
                      (pg-cmd bin-dir "dropdb")
                      "--if-exists"
                      "-h" "127.0.0.1" "-p" (str pg-port) "-U" db-user db-name)]
    (when-not (zero? (:exit result))
      (throw (ex-info "dropdb failed" {:error (:err result) :output (:out result)})))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  setup-fresh-database!
  "After initdb + start, create the application database and apply baseline or
   raw schema/extensions. Skipped when starting from a cloned template."
  [{:keys [bin-dir pg-port db-user db-name schema extensions baseline project-dir]}]
  (core/log-step (str "Creating database '" db-name "'..."))
  (let [result (launch/sh! {:timeout-ms pg-ms}
                      (pg-cmd bin-dir "createdb")
                      "-h" "127.0.0.1" "-p" (str pg-port) "-U" db-user db-name)]
    (when-not (zero? (:exit result))
      (throw (ex-info "createdb failed" {:error (:err result) :output (:out result)}))))
  (if baseline
    (load-baseline! {:bin-dir bin-dir :pg-port pg-port :db-user db-user
                     :db-name db-name :schema schema :baseline baseline
                     :project-dir project-dir})
    (when (or schema (seq extensions))
      (core/log-step (str "Setting up schema/extensions for " db-name "..."))
      (let [schema-sql (when schema
                         (str "CREATE SCHEMA IF NOT EXISTS " schema "; "
                              "ALTER DATABASE " db-name " SET search_path TO " schema ", public; "))
            ext-sql (str/join " "
                              (for [ext extensions]
                                (str "DO $$ BEGIN CREATE EXTENSION IF NOT EXISTS " ext "; "
                                     "EXCEPTION WHEN OTHERS THEN RAISE NOTICE '"
                                     ext " not available: %', SQLERRM; END $$;")))
            psql-cmd (str schema-sql ext-sql)
            result (launch/sh! {:timeout-ms pg-ms}
                          (pg-cmd bin-dir "psql")
                          "-h" "127.0.0.1" "-p" (str pg-port) "-U" db-user "-d" db-name
                          "-c" psql-cmd)]
        (when-not (zero? (:exit result))
          (core/log-step (str "WARNING: psql schema setup had issues: " (:err result))))))))

;; ---------------------------------------------------------------------------
;; Service implementation — every session gets its own PGDATA, cloned copy-on-write
;; from the project's template cluster.
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :map] :keyword]}
  resolve-pg-mode
  "Resolve the effective PG provisioning mode from a service-def.
     :shared             — connect to the project's shared cluster (no clone).
     :isolated / :clone  — private per-session PGDATA (copy-on-write clone of template).
   Back-compat: :clone-from-template true (no :mode) resolves to :clone."
  [service-def]
  (let [{:keys [mode]} service-def]
    (if (#{:shared :isolated :clone} mode)
      mode
      :clone)))

(defn- shared-ready-settings
  "What readying the shared cluster for the runtime of project `project-name`, run out of
   `project-dir`, takes from its :shared `service-def`: `:budget`, the connection budget it
   declares (`shared-pg/validated-budget`), and `:opts`, what `shared-pg/ensure-ready!` is passed —
   database, owner, schema, app role, the source repository whose main@origin it advances to,
   and the cluster's connection limit. The one derivation of them, so the service's start and an
   app start (`ready-shared-for-app!`) cannot ready the cluster differently. Throws when the
   budget is invalid; touches no cluster."
  [project-name project-dir service-def]
  (let [{:keys [db-name db-user schema app-db-user] :or {db-user "user"}} service-def
        budget ((requiring-resolve 'nido.session.shared-pg/validated-budget) project-name service-def)]
    {:budget budget
     :opts   {:db-name db-name :owner-user db-user :schema schema
              :app-user app-db-user
              :source-repo ((requiring-resolve 'nido.session.engine/source-project-root) project-dir)
              :max-connections (:max-connections budget)}}))

(defn- shared-service-def
  "The :postgresql definition of running runtime `session` when it is in :shared mode, else nil.
   The record keeps each service's definition as declared, templates unresolved; it is
   substituted against the runtime's context first, as the runtime's start substituted it
   before the service's start read it, so both derive from the same resolved definition."
  [session]
  (some #(when (= :postgresql (:type %))
           (let [resolved (ctx/substitute (:context session) %)]
             (when (= :shared (resolve-pg-mode resolved)) resolved)))
        (:service-defs session)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  ready-shared-for-app!
  "Ready running runtime `session`'s database (its record, as `state/read-session` returns it) for
   an app start: when its :postgresql service is in :shared mode, bring the shared cluster up and
   to main@origin through `shared-pg/ensure-ready!`, with the opts the service's own start derives
   (`shared-ready-settings`); for any other runtime — :clone, :isolated, or no :postgresql service
   — nothing. Every app start on a running runtime calls it first, under the runtime's lock: the
   app's own Flyway migrates whatever schema it finds, and the service's start ran only once,
   when the runtime came up, so a migration main re-versioned since would otherwise be re-run
   rather than re-keyed. Throws what the advance throws; the caller's start fails with it."
  [session]
  (when-let [service-def (shared-service-def session)]
    (let [project-name (:project-name session)]
      ((requiring-resolve 'nido.session.shared-pg/ensure-ready!)
       project-name
       (:opts (shared-ready-settings project-name (:project-dir session) service-def))))))

(defn- sleeping-budget
  "The connection budget of running runtime `session` when it is on the shared cluster and its
   project declares :sleeping-connections, else nil: only such a runtime's claim moves with its
   on-demand JVM."
  [session]
  (when-let [service-def (shared-service-def session)]
    (let [budget ((requiring-resolve 'nido.session.shared-pg/validated-budget)
                  (:project-name session) service-def)]
      (when (:sleeping-connections budget) budget))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  admit-awake!
  "Admit running runtime `session` (its record, as `state/read-session` returns it) on the shared
   cluster at its full :session-connections, before its on-demand JVM starts. Throws the budget
   refusal when that does not fit, its claim left as it was. Nothing for a runtime that is not on
   the shared cluster or whose project declares no :sleeping-connections: its start claimed the
   full share."
  [session]
  (when-let [budget (sleeping-budget session)]
    (when-let [figures (:refused ((requiring-resolve 'nido.session.shared-pg/admit!)
                                  (:project-name session) (:instance-id session) budget))]
      (throw ((requiring-resolve 'nido.session.shared-pg/refusal) figures)))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  lower-asleep!
  "Lower running runtime `session`'s claim on the shared cluster to the :sleeping-connections its
   project declares, once its on-demand JVM is gone. Nothing for a runtime that is not on the
   shared cluster or whose project declares none."
  [session]
  (when-let [budget (sleeping-budget session)]
    ((requiring-resolve 'nido.session.shared-pg/lower-claim!)
     (:project-name session) (:instance-id session) (:sleeping-connections budget))))

(defmethod service/start-service! :postgresql
  [service-def ctx _opts]
  (if (= :shared (resolve-pg-mode service-def))
    ;; --- shared mode: no per-session PGDATA; connect to the shared cluster ---
    ;; Validated, then admitted on the cluster's connection budget, and only then readied:
    ;; a refusal throws here, before any later service — the session's JVM included — has
    ;; started, and session-engine keeps it as a failed start.
    (let [{:keys [db-name db-user db-password app-db-user app-db-password flyway-migrate?]
           :or {db-user "user" db-password "password" flyway-migrate? true}} service-def
          project-name (get-in ctx [:session :project-name])
          project-dir  (get-in ctx [:session :project-dir])
          instance-id  (or (get-in ctx [:session :instance-id]) project-name)
          ;; Derived before admission: a claim, once taken, is held only by the try below,
          ;; so nothing fallible may run between admit! and it.
          {:keys [budget opts]} (shared-ready-settings project-name project-dir service-def)
          ;; A runtime whose JVM waits for a first call can open only its sleeping share until
          ;; then; its front asks for the full one before it starts the JVM (`admit-awake!`).
          sleeping     (when (some #(and (map? %) (:on-demand %)) (vals ctx))
                         (:sleeping-connections budget))
          admission    ((requiring-resolve 'nido.session.shared-pg/admit!) project-name instance-id
                        (cond-> budget sleeping (assoc :connections sleeping)))
          _            (when-let [figures (:refused admission)]
                         (throw ((requiring-resolve 'nido.session.shared-pg/refusal) figures)))
          ;; Sessions connect with the DDL-less app role when configured, so a
          ;; migration attempt fails permission-denied instead of poisoning the
          ;; shared history. Falls back to the owner creds when not configured.
          conn-user (or app-db-user db-user)
          conn-pass (or app-db-password db-password)
          {:keys [admitted]} admission
          {:keys [port]} (try
                           (let [{:keys [port] :as ready}
                                 ((requiring-resolve 'nido.session.shared-pg/ensure-ready!)
                                  project-name opts)]
                             (core/log-step (str "Using shared cluster for " project-name " (port " port ")"
                                                 (when app-db-user (str " as " conn-user))
                                                 " — admitted " (:connections admitted) " connections; "
                                                 (:runtimes admitted) " other runtimes claim " (:claimed admitted)
                                                 " of " (:max-connections admitted) " (reserve "
                                                 (:reserved-connections admitted) ")"))
                             ready)
                           (catch Throwable t
                             ;; Rollback never stops the service whose start threw, so
                             ;; the claim this start took is released here.
                             ((requiring-resolve 'nido.session.shared-pg/release-claim!) project-name instance-id)
                             (throw t)))]
      {:state {:mode :shared :project-name project-name :pg-port port
               :instance-id instance-id}
       :context {:port port :db-name db-name :db-user conn-user
                 :db-password conn-pass :flyway-migrate? flyway-migrate?}})
    ;; --- private mode (:clone / :isolated): EXISTING body, unchanged ---
    (let [{:keys [db-name db-user db-password schema extensions port-range
                  clone-from-template flyway-migrate? baseline]
           :or {db-user "user" db-password "password"
                port-range [5500 7500]
                flyway-migrate? true}} service-def
          project-name (get-in ctx [:session :project-name])
          project-dir (get-in ctx [:session :project-dir])
          instance-id (or (get-in ctx [:session :instance-id]) project-name)
          [low high] port-range
          bin-dir (find-pg-bin-dir)
          data-dir (state/pg-data-dir instance-id)
          log-path (state/log-file instance-id :pg)
          already-initialized? (fs/exists? (str (fs/path data-dir "PG_VERSION")))
          ;; A live postmaster from a previous (partially-failed) lifecycle
          ;; still owns the data-dir; pg_ctl will refuse a second start on the
          ;; postmaster.pid lock regardless of port. Adopt it instead of
          ;; bailing out. A stale pid-file (process gone) is removed so the
          ;; fresh start can proceed.
          existing (when already-initialized?
                     (finish-stopping! data-dir (detect-running-postmaster data-dir)))
          adopted? (= :running (:status existing))
          pg-port (cond
                    adopted? (:port existing)
                    :else (let [preferred (proc/deterministic-port project-dir low high)]
                            (proc/find-available-port preferred (- high low) {:range [low high]})))
          cloned? (and clone-from-template (not already-initialized?))]
      (fs/create-dirs (state/log-dir instance-id))
      (fs/create-dirs socket-base-dir)
      (when (= :stale (:status existing))
        (core/log-step (str "Removing stale postmaster.pid (pid "
                            (:pid existing) " not alive)"))
        (fs/delete-if-exists (:pid-file existing)))
      (cond
        adopted?
        (core/log-step (str "Adopting running PostgreSQL (pid " (:pid existing)
                            ", port " pg-port ", data-dir=" data-dir ")"))
        cloned? (clone-pgdata! (state/template-pg-data-dir project-name) data-dir)
        :else (initdb! bin-dir data-dir db-user nil))
      (let [job (when-not adopted?
                  (start-session-postmaster! bin-dir data-dir pg-port log-path socket-base-dir
                                             project-name instance-id))]
      (wait-for-tcp! pg-port)
      (when-not (or adopted? cloned? already-initialized?)
        (setup-fresh-database! {:bin-dir bin-dir :pg-port pg-port :db-user db-user
                                :db-name db-name :schema schema :extensions extensions
                                :baseline baseline
                                :project-dir project-dir}))
      (let [pg-pid (read-pg-pid data-dir)]
        (core/log-step (str "PostgreSQL running (pid " pg-pid
                            ", port " pg-port
                            (cond adopted? ", adopted"
                                  cloned?  ", cloned from template"
                                  :else    "")
                            ")"))
        {:state (cond-> {:pg-port pg-port :pg-pid pg-pid
                         :pg-data-dir data-dir :instance-id instance-id :cloned? cloned?
                         :adopted? adopted?}
                  job (assoc :job job))
         :context {:port pg-port :db-name db-name :db-user db-user
                   :db-password db-password
                   :flyway-migrate? flyway-migrate?}})))))

(defmethod service/stop-service! :postgresql
  [_service-def saved-state]
  (if (= :shared (:mode saved-state))
    (let [{:keys [project-name instance-id]} saved-state]
      (when (and project-name instance-id)
        ((requiring-resolve 'nido.session.shared-pg/release-claim!) project-name instance-id))
      (core/log-step "Shared-mode session: leaving shared cluster running."))
    ;; --- private mode: EXISTING stop body, unchanged ---
    ;; Stop the cluster but leave PGDATA on disk. Sessions can be cycled
    ;; (down → up, JVM crash) without losing intra-session
    ;; DB state — re-cloning is reset!'s job, not down!'s. Without this
    ;; restraint, `bb nido:session:down` silently destroys ad-hoc data the
    ;; user pulled into the session (e.g. a one-off staging restore that
    ;; wasn't promoted to the template).
    (let [{:keys [pg-data-dir instance-id project-name]} saved-state
          id (or instance-id project-name)
          data-dir (or pg-data-dir
                       (when id (state/pg-data-dir id)))]
      (when (and data-dir (fs/exists? data-dir))
        (pg-ctl-stop! data-dir)))))

(defmethod service/stop-recorded! :postgresql
  [_service-def instance-id]
  ;; A start that saved no state may still have been admitted: its claim is released by
  ;; the stop that stops what it left.
  ((requiring-resolve 'nido.session.shared-pg/release-claims-of!) instance-id))

(defmethod service/service-status :postgresql
  [_service-def saved-state]
  (let [{:keys [pg-pid pg-port mode project-name]} saved-state]
    (if (= :shared mode)
      (let [data-dir (state/shared-pg-data-dir project-name)
            running? (and (fs/exists? data-dir)
                          (= :running (:status (detect-running-postmaster data-dir))))]
        {:alive? running? :listening? (and pg-port (proc/tcp-open? pg-port))
         :port pg-port :mode :shared})
      ;; --- private mode: EXISTING status body, unchanged ---
      {:alive? (and (pos-int? pg-pid) (proc/process-alive? pg-pid))
       :listening? (and (pos-int? pg-port) (proc/tcp-open? pg-port))
       :port pg-port
       :pid pg-pid})))
