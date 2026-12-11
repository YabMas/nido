(ns nido.core.legacy-store
  "The store the core kept before it moved onto Murmur (`core.db`), kept so the migration can read
   it (`nido.core.migrate`) and a store can tell whether it was migrated (`nido.core.store`). No
   core writes it any more; it goes once both clutches have run on the log.

   Where committed state lived: one SQLite database, in WAL mode with synchronous=FULL.

   A commit makes a batch durable as one transaction: the events of every command in the batch,
   each command's key with its outcome, and the state those events fold to. That state is stored
   twice. Each workstream's whole state is kept as EDN, for reads. Its Jobs, units and operator
   asks are also kept as rows, so the store itself can state the invariants as table constraints.
   Both are a cache over the events, and `verify` checks that they equal the fold.

   The constraints refuse an illegal state even when a write bypasses core-domain, such as raw SQL
   or a bug above. They are:
     - a Job is asked exactly when it carries a call
     - a unit has at most one Job running, asked or resolved
     - a workstream's conductor has at most one Job running
     - a held unit has no active Job
     - an open operator ask binds only asked Jobs, and no call is bound by two open asks
     - an open operator ask binds at least one call, and no unit it concerns (the one it names,
       every unit when it names none, and those whose calls it binds) has a running Job: both
       are checked by the `violations` view at commit, because they span rows written in either
       order

   Each workstream's summary (`nido.core.domain/summary`) is kept beside its state, written in the
   same transaction, so a reader of a whole project reads one small row per workstream, and finds
   the workstreams a person owes a move without reading any other state. A stream is filed under
   the project that precedes the first slash of its key, so a UnitOfWork with no workstream (keyed
   `work:<project>/<id>`) is filed under `work:<project>`, and a read of a project's workstreams
   never returns one.

   A workstream's work records are entries on its ledger: each one's index row is part of the
   state, and its content is kept once more in the entries table, by workstream and seq, so an
   entry is read without reading the events. Both are written from the :entry-appended event in
   the transaction that commits it, and an entry is never rewritten. A UnitOfWork's, journal's or
   loop's records are kept the same way, by (stream, seq) in the records table, from the
   :record-appended event that commits each.

   History is never rewritten, and is read in today's names. A store written before the factory
   vocabulary keeps its events as they were committed, under the keys they were committed under;
   the names they used are listed as data outside the core (resources/nido/core/legacy-names.edn),
   and every event is upcast through that table as it is read (`upcast`), every stream key read
   in today's form (`current-key`). The projection tables such a store holds are caches named in
   the old vocabulary: `open` drops them and rebuilds every stream from its events, once.

   One writer only. core-writer holds the connection `open` returns; readers use `open-reader`,
   which never writes and, under WAL, never waits on the writer."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [nido.core.domain :as d]
            [nido.core.job :as job]
            [nido.platform.clutch :as clutch])
  (:import [java.sql Connection]))

;; ── schema ───────────────────────────────────────────────────────────────────

(def ^:private schema
  ["CREATE TABLE IF NOT EXISTS events(
      pos     INTEGER PRIMARY KEY AUTOINCREMENT,
      ws      TEXT NOT NULL,
      cmd_key TEXT NOT NULL,
      data    TEXT NOT NULL)"
   "CREATE INDEX IF NOT EXISTS events_by_ws ON events(ws, pos)"
   ;; `command-position` answers every re-sent command by its key: unindexed, each was a scan of
   ;; the whole log, and a store of gigabytes stalled the writer behind them
   "CREATE INDEX IF NOT EXISTS events_by_cmd ON events(cmd_key, pos)"
   "CREATE TABLE IF NOT EXISTS commands(
      key     TEXT PRIMARY KEY,
      ws      TEXT NOT NULL,
      outcome TEXT NOT NULL)"
   "CREATE TABLE IF NOT EXISTS workstreams(
      ws    TEXT PRIMARY KEY,
      state TEXT NOT NULL,
      pos   INTEGER NOT NULL)"
   "CREATE INDEX IF NOT EXISTS workstreams_by_pos ON workstreams(pos)"
   "CREATE TABLE IF NOT EXISTS units(
      ws     TEXT NOT NULL,
      id     TEXT NOT NULL,
      status TEXT NOT NULL CHECK (status IN ('open','merged','retracted','finished')),
      held   INTEGER NOT NULL CHECK (held IN (0,1)),
      PRIMARY KEY (ws, id))"
   "CREATE TABLE IF NOT EXISTS jobs(
      ws      TEXT NOT NULL,
      id      TEXT NOT NULL,
      unit    TEXT,
      status  TEXT NOT NULL
              CHECK (status IN ('running','asked','resolved','completed','failed','cancelled')),
      call_id TEXT,
      client  INTEGER NOT NULL DEFAULT 0 CHECK (client IN (0,1)),
      PRIMARY KEY (ws, id),
      CHECK ((status = 'asked') = (call_id IS NOT NULL)))"
   "CREATE UNIQUE INDEX IF NOT EXISTS one_active_job_per_unit ON jobs(ws, unit)
      WHERE unit IS NOT NULL AND status IN ('running','asked','resolved')"
   ;; A client Job — opened by its Owner, no unit's and no conductor's — is no conductor turn, so
   ;; a stream runs any number of them beside its one conductor Job.
   "CREATE UNIQUE INDEX IF NOT EXISTS one_running_conductor_job_v2 ON jobs(ws)
      WHERE unit IS NULL AND client = 0 AND status = 'running'"
   "CREATE TRIGGER IF NOT EXISTS held_unit_runs_no_job BEFORE INSERT ON jobs
      WHEN NEW.unit IS NOT NULL AND NEW.status IN ('running','asked','resolved')
       AND EXISTS (SELECT 1 FROM units WHERE ws = NEW.ws AND id = NEW.unit AND held = 1)
    BEGIN SELECT RAISE(ABORT, 'held unit has an active job'); END"
   "CREATE TABLE IF NOT EXISTS operator_asks(
      ws       TEXT NOT NULL,
      id       TEXT NOT NULL,
      status   TEXT NOT NULL CHECK (status IN ('open','answered','withdrawn')),
      concerns TEXT,
      kind     TEXT,
      PRIMARY KEY (ws, id))"
   "CREATE TABLE IF NOT EXISTS ask_jobs(
      ws   TEXT NOT NULL,
      ask  TEXT NOT NULL,
      job  TEXT NOT NULL,
      PRIMARY KEY (ws, ask, job))"
   "CREATE TRIGGER IF NOT EXISTS open_ask_binds_asked_jobs BEFORE INSERT ON ask_jobs
      WHEN EXISTS (SELECT 1 FROM operator_asks a WHERE a.ws = NEW.ws AND a.id = NEW.ask AND a.status = 'open')
       AND NOT EXISTS (SELECT 1 FROM jobs j WHERE j.ws = NEW.ws AND j.id = NEW.job AND j.status = 'asked')
    BEGIN SELECT RAISE(ABORT, 'open operator ask binds a job that is not asked'); END"
   "CREATE TRIGGER IF NOT EXISTS job_call_bound_once BEFORE INSERT ON ask_jobs
      WHEN EXISTS (SELECT 1 FROM operator_asks a WHERE a.ws = NEW.ws AND a.id = NEW.ask AND a.status = 'open')
       AND EXISTS (SELECT 1 FROM ask_jobs b JOIN operator_asks a ON a.ws = b.ws AND a.id = b.ask
                   WHERE b.ws = NEW.ws AND b.job = NEW.job AND a.status = 'open')
    BEGIN SELECT RAISE(ABORT, 'call bound by two open operator asks'); END"
   "CREATE VIEW IF NOT EXISTS ask_violations AS
      SELECT a.ws, a.id AS ask, 'open operator ask binds no call' AS violation
      FROM operator_asks a
      WHERE a.status = 'open' AND a.kind IS NOT 'conductor-stopped'
        AND NOT EXISTS (SELECT 1 FROM ask_jobs b WHERE b.ws = a.ws AND b.ask = a.id)
      UNION ALL
      SELECT a.ws, a.id AS ask, 'open operator ask concerns a unit with a running job' AS violation
      FROM operator_asks a JOIN jobs j ON j.ws = a.ws
      WHERE a.status = 'open' AND j.status = 'running' AND j.unit IS NOT NULL
        AND a.kind IS NOT 'conductor-stopped'
        AND (a.concerns IS NULL OR a.concerns = j.unit
             OR EXISTS (SELECT 1 FROM ask_jobs b JOIN jobs bj ON bj.ws = b.ws AND bj.id = b.job
                        WHERE b.ws = a.ws AND b.ask = a.id AND bj.unit = j.unit))"
   "CREATE TABLE IF NOT EXISTS entries(
      ws      TEXT NOT NULL,
      seq     INTEGER NOT NULL,
      content TEXT NOT NULL,
      PRIMARY KEY (ws, seq))"
   "CREATE TABLE IF NOT EXISTS records(
      stream  TEXT NOT NULL,
      seq     INTEGER NOT NULL,
      kind    TEXT NOT NULL,
      content TEXT NOT NULL,
      PRIMARY KEY (stream, seq))"
   "CREATE TABLE IF NOT EXISTS summaries(
      ws      TEXT PRIMARY KEY,
      project TEXT,
      asking  INTEGER NOT NULL CHECK (asking IN (0,1)),
      data    TEXT NOT NULL)"
   "CREATE INDEX IF NOT EXISTS summaries_by_project ON summaries(project, asking)"
   ;; Every AccountingRow the core folded — a terminal Job's, keyed by the Job, and a Session's
   ;; down's, keyed by its event's position — written with the event that carries it.
   "CREATE TABLE IF NOT EXISTS accounting(
      ws       TEXT NOT NULL,
      ref      TEXT NOT NULL,
      type     TEXT NOT NULL,
      ended_at INTEGER NOT NULL,
      data     TEXT NOT NULL,
      PRIMARY KEY (ws, ref))"
   "CREATE INDEX IF NOT EXISTS accounting_by_end ON accounting(ended_at)"])

(declare backfill-summaries! backfill-records! bound-legacy-streams! entry-contents
         format-version store-version rebuild!)

(defn- exec! [^Connection c sql] (with-open [st (.createStatement c)] (.execute st sql)))

;; ── names from before the factory vocabulary ────────────────────────────────

(def ^:private legacy
  "The upcasting table: the names the stored history used before the factory vocabulary, read
   from data outside the core so no namespace of it names them."
  (delay (edn/read-string (slurp (io/resource "nido/core/legacy-names.edn")))))

(defn- rename-keys* [m renames]
  (if (and (map? m) (seq renames))
    (reduce-kv (fn [acc from to] (if (contains? acc from)
                                   (-> acc (dissoc from) (assoc to (get acc from)))
                                   acc))
               m renames)
    m))

(defn- rewrite-reference
  "String `s` rewritten by the first of `rules` ([[pattern replacement] …]) whose pattern matches
   it whole, else `s`."
  [rules s]
  (or (some (fn [[pat rep]] (let [m (re-matcher (re-pattern pat) s)]
                              (when (.matches m) (.replaceFirst m ^String rep))))
            rules)
      s))

(defn- upcast-references
  "Event `e` with the references the upcasting table names for its kind (`:references`) rewritten
   into today's names: a string, or each string of a vector, under each key it names."
  [e]
  (reduce-kv (fn [ev k rules]
               (let [v (get ev k)]
                 (cond (string? v)     (assoc ev k (rewrite-reference rules v))
                       (sequential? v) (assoc ev k (mapv #(if (string? %) (rewrite-reference rules %) %) v))
                       :else           ev)))
             e
             (get-in @legacy [:references (:event e)])))

(defn- upcast
  "Event `e` in today's names: its kind and the keys the upcasting table names renamed, then the
   references it carries to what earlier events named renamed with them (`upcast-references`),
   and nothing else touched. An event committed under today's names is returned as it is."
  [e]
  (upcast-references
   (if-let [{:keys [as keys in]} (get-in @legacy [:events (:event e)])]
     (reduce-kv (fn [ev k renames] (cond-> ev (map? (get ev k)) (update k rename-keys* renames)))
                (cond-> (rename-keys* e keys) as (assoc :event as))
                in)
     e)))

(defn ^{:malli/schema [:=> [:cat :string] :string]} current-key
  "Stream key `k`, as stored, in today's form: a legacy prefix replaced by the one it became."
  [k]
  (or (some (fn [[old new]] (when (str/starts-with? k old) (str new (subs k (count old)))))
            (:stream-prefixes @legacy))
      k))

(defn- stored-keys
  "Every key the events of stream `k` (in today's form) may be stored under: `k` itself and, for a
   prefix that had a legacy name, the key it was committed under before."
  [k]
  (into [k] (keep (fn [[old new]] (when (str/starts-with? k new) (str old (subs k (count new))))))
        (:stream-prefixes @legacy)))

(defn- legacy-projections?
  "Whether the store `c` holds a projection table of the old vocabulary."
  [c]
  (some #(jdbc/execute-one! c ["SELECT 1 FROM sqlite_master WHERE type='table' AND name = ?" %])
        (:projection-tables @legacy)))

(defn- rebuild-pending?
  "Whether the store `c` holds the marker `drop-legacy-projections!` leaves until `rebuild!` has
   committed — a store whose legacy projections were dropped by an open that ended before it
   rebuilt."
  [c]
  (some? (jdbc/execute-one! c ["SELECT 1 FROM sqlite_master WHERE type='table' AND name='rebuild_pending'"])))

(defn- drop-legacy-projections!
  "Drop the projection tables and views of the old vocabulary, answering whether the store owes a
   rebuild: they are caches over the events, rebuilt under today's names by `rebuild!`. The drop
   commits with a marker, `rebuild_pending`, in one transaction, and the marker stays until the
   rebuild has committed (`rebuild-done!`), so an open that ends between the two is followed by
   one that rebuilds [history-folds]. The events themselves are never touched."
  [c]
  (if (legacy-projections? c)
    (do (jdbc/with-transaction [tx c]
          (exec! tx "CREATE TABLE IF NOT EXISTS rebuild_pending(since INTEGER)")
          (doseq [v (:projection-views @legacy)] (exec! tx (str "DROP VIEW IF EXISTS " v)))
          (doseq [t (:projection-tables @legacy)] (exec! tx (str "DROP TABLE IF EXISTS " t))))
        true)
    (rebuild-pending? c)))

(defn- rebuild-done!
  "Remove the marker that a rebuild was owed, once `rebuild!` has committed."
  [c]
  (exec! c "DROP TABLE IF EXISTS rebuild_pending"))


(defn- mark-client-jobs!
  "Give the jobs table of a store created before client Jobs were told apart its `client` column
   — 0 on every row it holds, each stream's rows written again, flagged, at its next commit — and
   drop the index that counted a running client Job as a stream's conductor, which `schema`
   recreates without them. Runs before `schema`; a no-op on a store already marked."
  [^Connection c]
  (let [ddl (:sql (jdbc/execute-one! c ["SELECT sql FROM sqlite_master WHERE type='table' AND name='jobs'"]
                                     {:builder-fn rs/as-unqualified-maps}))]
    (when (and ddl (not (str/includes? ddl "client")))
      (jdbc/with-transaction [tx c]
        (exec! tx "ALTER TABLE jobs ADD COLUMN client INTEGER NOT NULL DEFAULT 0 CHECK (client IN (0,1))"))))
  (exec! c "DROP INDEX IF EXISTS one_running_conductor_job"))

(defn- widen-unit-status!
  "Rebuild the units table of a store created before a unit could finish, whose CHECK refuses
   'finished' — so every commit folding a unit :finished failed, leaving its Job running and its
   workstream impossible to close. The rows are a cache of the state, so they are kept as they
   are and the table is recreated by `schema`; its trigger on jobs reads units, so it is dropped
   with it and recreated beside it. Runs before `schema`; a no-op on a store already widened."
  [^Connection c]
  (let [ddl (:sql (jdbc/execute-one! c ["SELECT sql FROM sqlite_master WHERE type='table' AND name='units'"]
                                     {:builder-fn rs/as-unqualified-maps}))]
    (when (and ddl (not (str/includes? ddl "'finished'")))
      (jdbc/with-transaction [tx c]
        (exec! tx "CREATE TEMP TABLE units_keep AS SELECT ws, id, status, held FROM units")
        (exec! tx "DROP TRIGGER IF EXISTS held_unit_runs_no_job")
        (exec! tx "DROP TABLE units")
        (doseq [s schema :when (re-find #"(?s)^CREATE (TABLE|TRIGGER) IF NOT EXISTS (units|held_unit_runs_no_job)\b" s)]
          (exec! tx s))
        (exec! tx "INSERT INTO units(ws, id, status, held) SELECT ws, id, status, held FROM units_keep")
        (exec! tx "DROP TABLE units_keep")))))

(defn- home-of
  "The home a store at `path` belongs to: the directory its database lies two levels under
   (<home>/core/core.db)."
  [path]
  (some-> (io/file (str path)) .getAbsoluteFile .getParentFile .getParentFile str))

(defn- enc
  "`x` as the store writes it: EDN, with every path under `home` named relative to it, so a
   workstream moved into another home's store names its files there."
  [home x]
  (pr-str (clutch/home-refs home x)))

(defn- dec*
  "EDN `s` the store wrote, read with its home-relative paths resolved under `home` — and a path
   written before that encoding rebased whole when it lies under a home this clutch's records can
   have been carried from."
  [home s]
  (clutch/resolve-home-refs home (edn/read-string s)))

(defn- connect ^Connection [path]
  (io/make-parents (io/file path))
  (jdbc/get-connection {:dbtype "sqlite" :dbname (str path)}))

(defn- store-id
  "The store file at `path` as a key that a file recreated there does not share: path and inode."
  [path]
  [(str path) (try (java.nio.file.Files/getAttribute (.toPath (java.io.File. (str path))) "unix:ino"
                                                     (make-array java.nio.file.LinkOption 0))
                   (catch Exception _ (Object.)))])

(defn- format-refused!
  "Refuse to write a store `c` at `path` that holds tables but is at a format before
   `format-version`: `commit!` writes every value through `enc` whatever the store's format, so
   writing it would leave rows in two formats while reads decode by the one its user_version names.
   Such a store is converted once, outside the core, by the job in
   scripts/oneoff/2026-12-core-store-format-1/. Answers whether the store is new (no tables yet), so
   `open` stamps it at `format-version` once its schema stands."
  [^Connection c path]
  (let [new? (nil? (jdbc/execute-one! c ["SELECT 1 FROM sqlite_master WHERE type='table' AND name='entries'"]))
        v (store-version c)]
    (when (and (not new?) (< v format-version))
      (.close c)
      (throw (ex-info (str "core store " path " is at format " v "; this release writes only format "
                           format-version ". Stop the core and convert the store once with "
                           "scripts/oneoff/2026-12-core-store-format-1 (see its README).")
                      {:refused :store-format :path (str path) :format v :wants format-version})))
    new?))

(defn ^{:malli/schema [:=> [:cat :string] :map]} open
  "Open the store at `path` for writing, creating it and its schema if they are absent. Exactly one
   writer may hold it; core-writer is that writer. A store holding the old vocabulary's projections
   is rebuilt as it opens, and the handle then says so (`:rebuilt? true`), so a caller about to
   rebuild it does not do it twice. A store that exists at a format before
   `format-version` is refused, never converted (`format-refused!`)."
  [path]
  (let [c (connect path)
        new? (format-refused! c path)]
    (exec! c "PRAGMA journal_mode=WAL")
    (exec! c "PRAGMA synchronous=FULL")
    ;; A new store is stamped before its schema is written: a store holding tables at no format
    ;; is refused at every later open (`format-refused!`), so an open that ended between the two
    ;; would leave one no open could read.
    (when new? (exec! c (str "PRAGMA user_version = " format-version)))
    (let [legacy? (drop-legacy-projections! c)]
      (widen-unit-status! c)
      (mark-client-jobs! c)
      (doseq [s schema] (exec! c s))
      (let [store {:conn c :path (str path) :id (store-id path) :home (home-of path)}]
        (if legacy?
          ;; Every stream's state, rows, summary, entries and records, under today's names and keys;
          ;; the marker that it was owed goes only once it has committed.
          (do (rebuild! store) (rebuild-done! c) (assoc store :rebuilt? true))
          (do (backfill-summaries! c (home-of path))
              (backfill-records! c (home-of path))
              (bound-legacy-streams! c (home-of path))
              store))))))

(defn ^{:malli/schema [:=> [:cat :string] :map]} open-reader
  "Open the store at `path` for reading only. Under WAL a reader sees the last committed state and
   never waits on the writer."
  [path]
  (let [c (connect path)]
    (exec! c "PRAGMA query_only=1")
    {:conn c :path (str path) :id (store-id path) :home (home-of path)}))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} close
  "Close a store opened by `open` or `open-reader`."
  [store]
  (.close ^Connection (:conn store)))

;; ── rows: the state, restated as tables the constraints read ──────────────────

(defn- rows-of
  "The rows `state` of workstream `ws` is stored as, in the order they must be inserted so each
   trigger sees what it checks against: units, jobs, asks, then the calls asks bind."
  [ws state]
  {:units (for [u (vals (:units state))]
            [ws (:id u) (name (:status u)) (if (:held? u) 1 0)])
   :jobs  (for [j (vals (:jobs state))]
            [ws (:id j) (:unit j) (name (:status j)) (get-in j [:call :id]) (if (:owner j) 1 0)])
   :asks  (for [a (vals (:operator-asks state))]
            [ws (:id a) (name (:status a)) (:concerns a) (some-> (:kind a) name)])
   :binds (for [a (vals (:operator-asks state)), t (:binds a)]
            [ws (:id a) t])})

(def ^:private row-sql
  {:units "INSERT INTO units(ws,id,status,held) VALUES (?,?,?,?)"
   :jobs  "INSERT INTO jobs(ws,id,unit,status,call_id,client) VALUES (?,?,?,?,?,?)"
   :asks  "INSERT INTO operator_asks(ws,id,status,concerns,kind) VALUES (?,?,?,?,?)"
   :binds "INSERT INTO ask_jobs(ws,ask,job) VALUES (?,?,?)"})

(defn- replace-rows!
  "Replace workstream `ws`'s rows with those of `state`. The cost is the workstream's own size,
   never the ledger's."
  [c ws state]
  (doseq [t ["ask_jobs" "operator_asks" "jobs" "units"]]
    (jdbc/execute! c [(str "DELETE FROM " t " WHERE ws = ?") ws]))
  (let [rows (rows-of ws state)]
    (doseq [k [:units :jobs :asks :binds], r (get rows k)]
      (jdbc/execute! c (into [(row-sql k)] r)))))

;; The on-disk format this release writes, kept as the store's user_version: 1 names every path
;; under the home relatively in every column (`enc`), the entries' bodies included; a store at 0 is
;; a release before that's: raw entry bodies, absolute paths. `nido.core.release` reads the number
;; from a release's source, so it stays a literal on the definition's own line, to tell whether a
;; rollback must convert the store back (`decode-store!`).
(def format-version 1)

(defn- insert-accounting!
  "Keep the AccountingRow event `e`, committed at position `pos` of stream `ws`, carries — a Job's
   under its id, a Session's down under the position — or apply a :job-metered to the row of its
   Job (`nido.core.job/metered-row`); nothing for any other event."
  [c home ws pos e]
  (if (= :job-metered (:event e))
    (when-let [{:keys [data]} (jdbc/execute-one! c ["SELECT data FROM accounting WHERE ws = ? AND ref = ?" ws (:job e)]
                                                 {:builder-fn rs/as-unqualified-lower-maps})]
      (jdbc/execute! c ["UPDATE accounting SET data = ? WHERE ws = ? AND ref = ?"
                        (enc home (job/metered-row (dec* home data) e)) ws (:job e)]))
    (when-let [ref (case (:event e)
                     :job-accounted          (:job e)
                     :session-accounted      (str "down/" pos)
                     :operator-day-accounted (str "day/" (:day e))
                     nil)]
      (jdbc/execute! c ["INSERT OR IGNORE INTO accounting(ws,ref,type,ended_at,data) VALUES (?,?,?,?,?)"
                        ws ref (name (get-in e [:row :type])) (or (:at e) (:ended-at e) 0)
                        (enc home (:row e))]))))

(defn- store-version [c]
  (:user_version (jdbc/execute-one! c ["PRAGMA user_version"] {:builder-fn rs/as-unqualified-lower-maps})))

(defn- entries-encoded?
  "Whether the entries table holds its bodies as every other column holds its values (`enc`): a
   store written before that keeps each body as its raw text, until the one-off job in
   scripts/oneoff/2026-12-core-store-format-1/ converts it."
  [c]
  (pos? (store-version c)))

(defn- insert-entries!
  "Keep the content of every entry `events` append to workstream `ws` as `enc` writes it under
   `home`, so `read-entries` decodes it to exactly the text appended, whatever the body is — prose,
   a whole path, serialized data. An entry already kept under its seq refuses the insert, so
   nothing can rewrite one."
  [c home ws events]
  (doseq [{:keys [event row content]} events :when (= :entry-appended event)]
    (jdbc/execute! c ["INSERT INTO entries(ws,seq,content) VALUES (?,?,?)" ws (:seq row) (enc home content)])))

(def ^:private encoded-columns
  "Every column `enc` writes, as [table key-columns value-column]."
  [["events" ["pos"] "data"]
   ["workstreams" ["ws"] "state"]
   ["commands" ["key"] "outcome"]
   ["summaries" ["ws"] "data"]
   ["records" ["stream" "seq"] "content"]])

(defn ^{:malli/schema [:=> [:cat :string] :int]} decode-store!
  "Convert the store at `path` back to format 0, the format of a release before `format-version`
   1, for a rollback onto such a release (`nido.core.release/upgrade!`): every column `enc` wrote is
   written again as plain EDN with its paths absolute under the store's home, and every entry body
   as its raw text, in one transaction, and the store's user_version cleared. A store already at 0
   is left as it is. Connects without `open`, which refuses a store before `format-version`.
   Answers the number of values rewritten."
  [path]
  (let [home (home-of path)]
    (with-open [c (connect path)]
      (if-not (entries-encoded? c)
        0
        (jdbc/with-transaction [tx c]
          (let [n (volatile! 0)
                q #(jdbc/execute! tx [%] {:builder-fn rs/as-unqualified-lower-maps})]
            (doseq [[table ks col] encoded-columns
                    row (q (str "SELECT " (str/join ", " ks) ", " col " FROM " table))]
              (jdbc/execute! tx (into [(str "UPDATE " table " SET " col " = ? WHERE "
                                            (str/join " AND " (map #(str % " = ?") ks)))
                                       (pr-str (dec* home (get row (keyword col))))]
                                      (map #(get row (keyword %)) ks)))
              (vswap! n inc))
            (doseq [{:keys [ws seq content]} (q "SELECT ws, seq, content FROM entries")]
              (let [v (dec* home content)]
                (jdbc/execute! tx ["UPDATE entries SET content = ? WHERE ws = ? AND seq = ?"
                                   (if (string? v) v (pr-str v)) ws seq])
                (vswap! n inc)))
            (exec! tx "PRAGMA user_version = 0")
            @n))))))

(defn- read-entries
  "The kept content of workstream `ws`'s entries — the one at `n` when given, else every one — by
   seq, decoded under `home` as `insert-entries!` encoded it there (`dec*`), or, from a store not
   yet brought to that encoding, its raw text resolved (`clutch/resolve-home-refs`). Every reader
   of the entries table but the raw copy between stores reads through this, so none compares or
   answers an encoded body."
  ([c home ws] (read-entries c home ws nil))
  ([c home ws n]
   (let [decode (if (entries-encoded? c) #(dec* home %) #(clutch/resolve-home-refs home %))]
     (into {} (map (fn [{:keys [seq content]}] [seq (decode content)]))
           (jdbc/execute! c (if n
                              ["SELECT seq, content FROM entries WHERE ws = ? AND seq = ?" ws n]
                              ["SELECT seq, content FROM entries WHERE ws = ?" ws])
                          {:builder-fn rs/as-unqualified-lower-maps})))))

(defn- appended-records
  "The records `events` append, each with the seq it was given. An event committed before records
   were kept by seq carries none; it is numbered back from `count-after`, the stream's record
   count once `events` are folded."
  [events count-after]
  (let [evs (filter #(= :record-appended (:event %)) events)
        n0  (- count-after (count evs))]
    (map-indexed (fn [i {:keys [record seq]}] (assoc record :seq (or seq (+ n0 i 1)))) evs)))

(defn- insert-records!
  "Keep every record `events` append to stream `ws` by (stream, seq), as `enc` writes it under
   `home`. A record already kept under its seq refuses the insert, so nothing can rewrite one."
  [c home ws events count-after]
  (doseq [r (appended-records events count-after)]
    (jdbc/execute! c ["INSERT INTO records(stream,seq,kind,content) VALUES (?,?,?,?)"
                      ws (:seq r) (str (symbol (:kind r))) (enc home r)])))

(defn- backfill-records!
  "Give every stream that has appended records and whose rows the records table lacks those rows,
   from its events: a store written before the table existed reads its records from the first
   open."
  [c home]
  (let [missing (jdbc/execute! c ["SELECT w.ws, w.state FROM workstreams w
                                   WHERE (w.ws LIKE 'work:%' OR w.ws LIKE 'journal:%' OR w.ws LIKE 'loop:%')
                                     AND NOT EXISTS (SELECT 1 FROM records r WHERE r.stream = w.ws)"]
                               {:builder-fn rs/as-unqualified-lower-maps})]
    (when (seq missing)
      (jdbc/with-transaction [tx c]
        (doseq [{:keys [ws state]} missing
                :let [evs (mapv #(upcast (dec* home (:data %)))
                                (jdbc/execute! tx ["SELECT data FROM events WHERE ws = ? ORDER BY pos" ws]
                                               {:builder-fn rs/as-unqualified-lower-maps}))]]
          (insert-records! tx home ws evs (d/record-count (dec* home state))))))))

(declare put-summary! parsed)

(defn- bound-legacy-streams!
  "Rewrite every stream state that still carries its records, and every summary that still does,
   into the shape a stream keeps now (`d/without-records`): a store written before records were
   kept by (stream, seq) would otherwise re-serialize all of a stream's earlier records on its every
   append. After `backfill-records!`, which reads a legacy state's count to number its records."
  [c home]
  (let [legacy (jdbc/execute! c ["SELECT w.ws, w.state FROM workstreams w LEFT JOIN summaries s ON s.ws = w.ws
                                  WHERE (w.ws LIKE 'work:%' OR w.ws LIKE 'journal:%' OR w.ws LIKE 'loop:%')
                                    AND (w.state LIKE '%:records %' OR s.data LIKE '%:records %')"]
                              {:builder-fn rs/as-unqualified-lower-maps})]
    (when (seq legacy)
      (jdbc/with-transaction [tx c]
        (doseq [{:keys [ws state]} legacy
                :let [s (dec* home state)
                      b (d/without-records s)]]
          (when-not (identical? s b)
            (jdbc/execute! tx ["UPDATE workstreams SET state = ? WHERE ws = ?" (enc home b) ws]))
          (put-summary! tx home ws b)))
      ;; States were rewritten in place, positions unmoved: nothing parsed before holds.
      (reset! parsed {}))))

(defn- project-of
  "The project a workstream key names: what precedes its first slash, or nil."
  [ws]
  (let [i (str/index-of ws "/")] (when (and i (pos? i)) (subs ws 0 i))))

(defn- put-summary!
  "Keep `state`'s summary (`nido.core.domain/summary`) as workstream `ws`'s row of the summaries
   table, under the project its key names."
  [c home ws state]
  (let [sm (d/summary state)]
    (jdbc/execute! c ["INSERT INTO summaries(ws,project,asking,data) VALUES (?,?,?,?)
                       ON CONFLICT(ws) DO UPDATE SET project = excluded.project,
                         asking = excluded.asking, data = excluded.data"
                      ws (project-of ws) (if (:asking? sm) 1 0) (enc home sm)])))

(defn- backfill-summaries!
  "Give every workstream the summaries table holds no row for its summary, from its stored state:
   a store written before the table existed reads whole from the first open."
  [c home]
  (let [missing (jdbc/execute! c ["SELECT w.ws, w.state FROM workstreams w
                                   LEFT JOIN summaries s ON s.ws = w.ws WHERE s.ws IS NULL"]
                               {:builder-fn rs/as-unqualified-lower-maps})]
    (when (seq missing)
      (jdbc/with-transaction [tx c]
        (doseq [{:keys [ws state]} missing]
          (put-summary! tx home ws (dec* home state)))))))

(defn- violation-rows [c]
  (jdbc/execute! c ["SELECT ws, ask, violation FROM ask_violations"]
                 {:builder-fn rs/as-unqualified-lower-maps}))

(defn- upcast-outcome
  "A stored command outcome in today's names: the events it answered with upcast (`upcast`)."
  [o]
  (cond-> o (sequential? (:events o)) (update :events #(mapv upcast %))))

;; ── commit ───────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] [:vector [:maybe :int]]]} commit!
  "Make `batch` durable as one transaction and answer, entry by entry, the position of the
   entry's last event (nil for an entry that yielded none, such as a refusal).

   Each entry of `batch` is {:key :ws :events :outcome :state}: a command's key, the workstream it
   was decided against, the events it yielded, the outcome to answer a repeat of its key with, and
   the state the workstream folds to after it. If any constraint refuses, nothing in the batch is
   written and the exception is rethrown, so a caller is never answered for a batch that did not
   commit."
  [store batch]
  (let [^Connection c (:conn store) home (:home store)]
    (jdbc/with-transaction [tx c]
      (let [last-pos (volatile! 0)
            positions (volatile! [])]
        (doseq [{:keys [key ws events outcome state]} batch
                :let [ws (current-key ws)]]
          (doseq [e events]
            (jdbc/execute! tx ["INSERT INTO events(ws,cmd_key,data) VALUES (?,?,?)" ws key (enc home e)])
            (vreset! last-pos (:pos (jdbc/execute-one! tx ["SELECT last_insert_rowid() AS pos"]
                                                       {:builder-fn rs/as-unqualified-lower-maps})))
            (insert-accounting! tx home ws @last-pos e))
          (insert-entries! tx home ws events)
          (insert-records! tx home ws events (d/record-count state))
          (jdbc/execute! tx ["INSERT INTO commands(key,ws,outcome) VALUES (?,?,?)" key ws (enc home outcome)])
          (when (seq events)
            (jdbc/execute! tx ["INSERT INTO workstreams(ws,state,pos) VALUES (?,?,?)
                                ON CONFLICT(ws) DO UPDATE SET state = excluded.state, pos = excluded.pos"
                               ws (enc home state) @last-pos])
            (replace-rows! tx ws state)
            (put-summary! tx home ws state))
          (vswap! positions conj (when (seq events) @last-pos)))
        (when-let [v (seq (violation-rows tx))]
          (throw (ex-info "commit breaks a store constraint" {:violations (vec v)})))
        @positions))))

;; ── reads ────────────────────────────────────────────────────────────────────

(defonce ^:private parsed
  ;; {[store-id ws] [pos state]}: each state parsed once per event position. Readers poll whole
  ;; projects; re-parsing every stored state's EDN on every read was most of the core's CPU.
  (atom {}))

(defn- parsed-state
  "Workstream `ws`'s parsed state at event position `pos`: from `parsed` when it holds that
   position, else read and parsed now (with the position it was read at)."
  [store ws pos]
  (let [k [(:id store) ws]
        [p st] (get @parsed k)]
    (if (and st (= p pos))
      st
      (when-let [{:keys [state pos]} (jdbc/execute-one! (:conn store) ["SELECT state, pos FROM workstreams WHERE ws = ?" ws]
                                                        {:builder-fn rs/as-unqualified-lower-maps})]
        (let [st (dec* (:home store) state)]
          (swap! parsed assoc k [pos st])
          st)))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :any]]} command-outcome
  "The outcome a command with `key` was answered with, or nil if no such command committed."
  [store key]
  (some-> (jdbc/execute-one! (:conn store) ["SELECT outcome FROM commands WHERE key = ?" key]
                             {:builder-fn rs/as-unqualified-lower-maps})
          :outcome (->> (dec* (:home store))) (upcast-outcome)))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :int]]} command-position
  "The position of the last event the command with `key` committed, or nil when it committed none —
   a refusal, or no such command."
  [store key]
  (:pos (jdbc/execute-one! (:conn store) ["SELECT max(pos) AS pos FROM events WHERE cmd_key = ?" key]
                           {:builder-fn rs/as-unqualified-lower-maps})))

(defn ^{:malli/schema [:=> [:cat :map :string] :map]} state
  "Workstream `ws`'s committed state; the empty state for a workstream with no events."
  [store ws]
  (or (some->> (jdbc/execute-one! (:conn store) ["SELECT pos FROM workstreams WHERE ws = ?" (current-key ws)]
                                  {:builder-fn rs/as-unqualified-lower-maps})
               :pos (parsed-state store (current-key ws)))
      d/empty-state))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :string]]} workstreams
  "The ids of every workstream with committed events."
  [store]
  (mapv :ws (jdbc/execute! (:conn store) ["SELECT ws FROM workstreams ORDER BY ws"]
                           {:builder-fn rs/as-unqualified-lower-maps})))

(defn ^{:malli/schema [:=> [:cat :map :string] [:map-of :string :map]]} states
  "The committed state of every workstream whose id starts with `prefix`, by id."
  [store prefix]
  (into {}
        (keep (fn [{:keys [ws pos]}] (some->> (parsed-state store ws pos) (vector ws))))
        (jdbc/execute! (:conn store)
                       ["SELECT ws, pos FROM workstreams WHERE substr(ws, 1, ?) = ? ORDER BY ws"
                        (count prefix) prefix]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn ^{:malli/schema [:=> [:cat :map :string] [:map-of :string :map]]} summaries
  "The summary (`nido.core.domain/summary`) of every workstream of `project`, by key — one read of
   a small row per workstream, never a state."
  [store project]
  (into {}
        (map (fn [{:keys [ws data]}] [ws (dec* (:home store) data)]))
        (jdbc/execute! (:conn store) ["SELECT ws, data FROM summaries WHERE project = ? ORDER BY ws" project]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :int]]} stamp
  "The position of the last event applied to workstream `ws`, or nil when it has none: it moves
   whenever the state does."
  [store ws]
  (:pos (jdbc/execute-one! (:conn store) ["SELECT pos FROM workstreams WHERE ws = ?" (current-key ws)]
                           {:builder-fn rs/as-unqualified-lower-maps})))

(defn ^{:malli/schema [:=> [:cat :map :string] [:map-of :string :int]]} stamps
  "The position of the last event applied to every workstream of `project`, by key — it moves
   whenever the state does, so a reader that keeps states can re-read only those that moved."
  [store project]
  (into {}
        (map (fn [{:keys [ws pos]}] [ws pos]))
        (jdbc/execute! (:conn store) ["SELECT w.ws, w.pos FROM summaries s JOIN workstreams w ON w.ws = s.ws
                                       WHERE s.project = ?" project]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn ^{:malli/schema [:=> [:cat :map :string] [:map-of :string :map]]} asking
  "The committed state of every workstream of `project` a person owes a move now — an open ask on
   a workstream that is not closed — by key. Reads only those, through the summaries' index."
  [store project]
  (into {}
        (keep (fn [{:keys [ws pos]}] (some->> (parsed-state store ws pos) (vector ws))))
        (jdbc/execute! (:conn store) ["SELECT w.ws, w.pos FROM summaries s JOIN workstreams w ON w.ws = s.ws
                                       WHERE s.project = ? AND s.asking = 1 ORDER BY w.ws" project]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn ^{:malli/schema [:=> [:cat :map :string :map] :map]} project-states
  "Every workstream of `project`, read in one pass over the summaries' index:
   {:states {key state}}, and with `:summaries? true` {:summaries {key summary}} beside it. With
   `:open? true` only those whose summary is neither closed nor discarded, read off the summary so
   no other state is parsed. With `:newest-of [kind …]`, {:contents {key {seq content}}}: the
   content of each returned workstream's newest ledger entry of one of those kinds, for a reader
   whose fold reads that entry of every workstream."
  [store project {:keys [open? summaries? newest-of]}]
  (let [kinds (set newest-of)
        rows  (into []
                    (keep (fn [{:keys [ws pos data]}]
                            (let [sm (dec* (:home store) data)]
                              (when-not (and open? (or (:closed? sm) (:discarded? sm)))
                                (when-let [st (parsed-state store ws pos)] [ws st sm])))))
                    (jdbc/execute! (:conn store)
                                   ["SELECT w.ws, w.pos, s.data FROM summaries s JOIN workstreams w ON w.ws = s.ws
                                     WHERE s.project = ? ORDER BY w.ws" project]
                                   {:builder-fn rs/as-unqualified-lower-maps}))]
    (cond-> {:states (into {} (map (fn [[ws st]] [ws st])) rows)}
      summaries?  (assoc :summaries (into {} (map (fn [[ws _ sm]] [ws sm])) rows))
      (seq kinds) (assoc :contents
                         (into {}
                               (keep (fn [[ws st]]
                                       (when-let [row (last (filter #(kinds (:kind %)) (:ledger st)))]
                                         (let [c (entry-contents store ws [(:seq row)])]
                                           (when (seq c) [ws c])))))
                               rows)))))

(defn ^{:malli/schema [:=> [:cat :map :string [:sequential :int]] [:map-of :int :string]]} entry-contents
  "The content of each entry of workstream `ws` named in `seqs`, by seq, a typed body's paths
   resolved under the home reading it (`clutch/resolve-home-refs`); a seq the ledger does not hold
   is left out."
  [store ws seqs]
  (into {} (mapcat #(read-entries (:conn store) (:home store) (current-key ws) %)) (distinct seqs)))

(defn ^{:malli/schema [:=> [:cat :map :string [:? :map]] [:vector :map]]} records
  "The records of stream `ws` by seq, oldest first, each with its `:seq`; with `:from` and `:to`
   only those whose seq lies in [from, to], and with `:kinds` only those of those kinds. Read from
   the records table, never from the stream's state."
  ([store ws] (records store ws {}))
  ([store ws {:keys [from to kinds]}]
   (let [ks (seq (map #(str (symbol %)) kinds))
         ws (current-key ws)]
     (mapv #(dec* (:home store) (:content %))
           (jdbc/execute! (:conn store)
                          (into [(str "SELECT content FROM records WHERE stream = ? AND seq >= ? AND seq <= ?"
                                      (when ks (str " AND kind IN (" (str/join "," (repeat (count ks) "?")) ")"))
                                      " ORDER BY seq")
                                 ws (or from 0) (or to Long/MAX_VALUE)]
                                ks)
                          {:builder-fn rs/as-unqualified-lower-maps})))))

(defn ^{:malli/schema [:=> [:cat :map :string [:? :map]] [:map-of :string [:vector :map]]]} prefix-records
  "The records of every stream whose key starts with `prefix`, by key, as `records` reads one;
   `:kinds` keeps only those of those kinds. One read for a reader folding many streams."
  ([store prefix] (prefix-records store prefix {}))
  ([store prefix {:keys [kinds]}]
   (let [ks (seq (map #(str (symbol %)) kinds))]
     (reduce (fn [m {:keys [stream content]}] (update m stream (fnil conj []) (dec* (:home store) content)))
             {}
             (jdbc/execute! (:conn store)
                            (into [(str "SELECT stream, content FROM records WHERE substr(stream, 1, ?) = ?"
                                        (when ks (str " AND kind IN (" (str/join "," (repeat (count ks) "?")) ")"))
                                        " ORDER BY stream, seq")
                                   (count prefix) prefix]
                                  ks)
                            {:builder-fn rs/as-unqualified-lower-maps})))))

(defn- in-clause [ks] (str "(" (str/join "," (repeat (count ks) "?")) ")"))

(defn ^{:malli/schema [:=> [:cat :map :string] [:sequential :map]]} events
  "Workstream `ws`'s events, in commit order, each in today's names (`upcast`) — those committed
   under the key its stream had before the factory vocabulary included."
  [store ws]
  (let [ks (stored-keys (current-key ws))]
    (mapv #(upcast (dec* (:home store) (:data %)))
          (jdbc/execute! (:conn store) (into [(str "SELECT data FROM events WHERE ws IN " (in-clause ks)
                                                   " ORDER BY pos")] ks)
                         {:builder-fn rs/as-unqualified-lower-maps}))))

(defn ^{:malli/schema [:=> [:cat :map :int :any :any] :any]} scan
  "Reduce `f` over every event of the store after position `from`, in commit order, from `init`:
   each {:pos :ws :cmd-key :event}, the stream key in today's form and the event in today's names
   (`upcast`) but otherwise as stored — its paths under the store's home still in the
   {:home-relative …} form `enc` wrote, so whoever writes it on keeps them so. Streams the events
   off the database, so the whole log is never held: what the migration onto Murmur reads."
  [store from f init]
  (reduce (fn [acc row]
            (f acc {:pos (:pos row) :ws (current-key (:ws row)) :cmd-key (:cmd_key row)
                    :event (upcast (edn/read-string (:data row)))}))
          init
          (jdbc/plan (:conn store) ["SELECT pos, ws, cmd_key, data FROM events WHERE pos > ? ORDER BY pos" from])))

(defn ^{:malli/schema [:=> [:cat :map :int] [:sequential :map]]} changed-since
  "Every workstream whose last commit is after position `pos`, each {:ws :pos :state} at its
   last commit, in commit order. Costs the workstreams that changed, never the ledger."
  [store pos]
  (mapv #(update % :state (partial dec* (:home store)))
        (jdbc/execute! (:conn store) ["SELECT ws, pos, state FROM workstreams WHERE pos > ? ORDER BY pos" pos]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn ^{:malli/schema [:=> [:cat :map] :int]} position
  "The position of the last committed event; 0 for an empty store."
  [store]
  (or (:pos (jdbc/execute-one! (:conn store) ["SELECT max(pos) AS pos FROM events"]
                               {:builder-fn rs/as-unqualified-lower-maps}))
      0))

;; ── verify and rebuild: reading all of history, only when asked ───────────────

(def ^:private row-columns
  {:units ["units"         [:ws :id :status :held]]
   :jobs  ["jobs"          [:ws :id :unit :status :call_id :client]]
   :asks  ["operator_asks" [:ws :id :status :concerns :kind]]
   :binds ["ask_jobs"      [:ws :ask :job]]})

(defn- stored-rows
  "Workstream `ws`'s rows as the tables hold them, each kind a set of vectors in `rows-of` order."
  [c ws]
  (into {}
        (for [[k [table cols]] row-columns]
          [k (set (map (apply juxt cols)
                       (jdbc/execute! c [(str "SELECT * FROM " table " WHERE ws = ?") ws]
                                      {:builder-fn rs/as-unqualified-lower-maps})))])))

(defn- expected-rows [ws state]
  (update-vals (rows-of ws state) #(set (map vec %))))


(defn- stored-summary [c home ws]
  (some-> (jdbc/execute-one! c ["SELECT data FROM summaries WHERE ws = ?" ws]
                             {:builder-fn rs/as-unqualified-lower-maps})
          :data (->> (dec* home))))

(defn- stored-records [c home ws]
  (mapv #(dec* home (:content %))
        (jdbc/execute! c ["SELECT content FROM records WHERE stream = ? ORDER BY seq" ws]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn- expected-entries [events]
  (into {} (for [{:keys [event row content]} events :when (= :entry-appended event)]
             [(:seq row) content])))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} verify
  "Every way the stored state disagrees with the fold of the ledger, as data; empty when the cache
   is faithful. Reads all of history, so it runs only when explicitly requested (a verify command,
   a test, a migration), never at start."
  [store]
  (let [c (:conn store)]
    (vec
     (for [ws (workstreams store)
           :let [folded (d/fold (events store ws))
                 stored (state store ws)]
           problem (concat
                    (when (not= folded stored) [{:ws ws :problem :state-differs-from-fold}])
                    (when (not= (stored-rows c ws) (expected-rows ws stored))
                      [{:ws ws :problem :rows-differ-from-state}])
                    (when (not= (read-entries c (:home store) ws) (expected-entries (events store ws)))
                      [{:ws ws :problem :entries-differ-from-events}])
                    (when (not= (stored-records c (:home store) ws)
                                (vec (appended-records (events store ws) (d/record-count folded))))
                      [{:ws ws :problem :records-differ-from-events}])
                    (when (not= (stored-summary c (:home store) ws) (d/summary stored))
                      [{:ws ws :problem :summary-differs-from-state}])
                    (for [v (d/violations folded)] {:ws ws :problem :violation :violation v}))]
       problem))))

(defn- folded-stream
  "Stream `ws`'s fold, read from `store` on a connection of its own (`c`): its state, encoded as the
   store writes it, its summary and the position of its last event. Pure but for the read, so the
   streams of a rebuild are folded side by side."
  [store c ws]
  (let [ks  (stored-keys ws)
        evs (mapv #(upcast (dec* (:home store) (:data %)))
                  (jdbc/execute! c (into [(str "SELECT data FROM events WHERE ws IN " (in-clause ks)
                                               " ORDER BY pos")] ks)
                                 {:builder-fn rs/as-unqualified-lower-maps}))
        s   (d/fold evs)
        pos (:pos (jdbc/execute-one! c (into [(str "SELECT max(pos) AS pos FROM events WHERE ws IN "
                                                   (in-clause ks))] ks)
                                     {:builder-fn rs/as-unqualified-lower-maps}))]
    {:ws ws :state s :enc (enc (:home store) s) :pos pos
     :entries (count (filter #(= :entry-appended (:event %)) evs))
     :records (count (filter #(= :record-appended (:event %)) evs))
     :evs (delay evs)}))

(defn- fold-all
  "Every stream of `wss` folded (`folded-stream`), on as many threads as the host has cores, each
   reading through a read-only connection of its own; in `wss`'s order."
  [store wss]
  (let [n    (max 1 (min 8 (.availableProcessors (Runtime/getRuntime))))
        pool (java.util.concurrent.Executors/newFixedThreadPool n)
        conns (java.util.concurrent.LinkedBlockingQueue.)]
    (try
      (dotimes [_ n] (.put conns (doto (connect (:path store)) (exec! "PRAGMA query_only=1"))))
      (let [fs (mapv (fn [ws]
                       (.submit pool ^java.util.concurrent.Callable
                                (fn []
                                  (let [c (.take conns)]
                                    (try (folded-stream store c ws) (finally (.put conns c)))))))
                     wss)]
        (mapv #(.get ^java.util.concurrent.Future %) fs))
      (finally
        (.shutdownNow pool)
        (doseq [^Connection c conns] (.close c))))))

(defn- kept-count [c table col ws]
  (:n (jdbc/execute-one! c [(str "SELECT count(*) AS n FROM " table " WHERE " col " = ?") ws]
                         {:builder-fn rs/as-unqualified-lower-maps})))

(defn ^{:malli/schema [:=> [:cat :map] :int]} rebuild!
  "Recompute every workstream's stored state, its rows and its summary from its events, in one
   transaction, and answer how many workstreams were rebuilt. This is what a release that changes
   the fold runs before it serves.

   Its cost is the events read and folded, never the content written again: the streams are folded
   side by side (`fold-all`), and the entries and records a stream keeps — its events' own content,
   which no fold changes — are moved under the key it is read under today where it was committed
   under another, and written again only where what is kept is not one row per event that
   appends one."
  [store]
  (let [c   (:conn store)
        q   #(jdbc/execute! c % {:builder-fn rs/as-unqualified-lower-maps})
        ;; Every stream with events, by the key it is read under today; a stream whose projection
        ;; rows are kept under the key it had before is moved to today's.
        stored (map :ws (q ["SELECT ws FROM events GROUP BY ws"]))
        wss (vec (distinct (map current-key stored)))
        folded (fold-all store wss)]
    (jdbc/with-transaction [tx c]
      (doseq [old (distinct (concat stored (map :ws (q ["SELECT ws FROM workstreams"]))))
              :when (not= old (current-key old))
              t ["ask_jobs" "operator_asks" "jobs" "units" "summaries" "workstreams"]]
        (jdbc/execute! tx [(str "DELETE FROM " t " WHERE ws = ?") old]))
      ;; Content kept under a key a stream had before moves to today's whole: no row is rewritten.
      (doseq [old stored :let [new (current-key old)] :when (not= old new)]
        (jdbc/execute! tx ["UPDATE entries SET ws = ? WHERE ws = ?" new old])
        (jdbc/execute! tx ["UPDATE records SET stream = ? WHERE stream = ?" new old])
        (jdbc/execute! tx ["UPDATE accounting SET ws = ? WHERE ws = ?" new old]))
      (doseq [{:keys [ws state pos entries records evs] :as f} folded]
        (jdbc/execute! tx ["INSERT INTO workstreams(ws,state,pos) VALUES (?,?,?)
                            ON CONFLICT(ws) DO UPDATE SET state = excluded.state, pos = excluded.pos"
                           ws (:enc f) pos])
        (replace-rows! tx ws state)
        (put-summary! tx (:home store) ws state)
        (when (not= entries (kept-count tx "entries" "ws" ws))
          (jdbc/execute! tx ["DELETE FROM entries WHERE ws = ?" ws])
          (insert-entries! tx (:home store) ws @evs))
        (when (not= records (kept-count tx "records" "stream" ws))
          (jdbc/execute! tx ["DELETE FROM records WHERE stream = ?" ws])
          (insert-records! tx (:home store) ws @evs (d/record-count state)))))
    ;; States were rewritten in place, positions unmoved: nothing parsed before holds.
    (reset! parsed {})
    (count wss)))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]} kept-accounting
  "Every AccountingRow the store kept, as it kept it — {:ws :ref :type :ended-at :row}, the key and
   every stream an owner chain names in today's form, paths in the {:home-relative …} form `enc`
   wrote — or none for a store from before it kept them: what the migration carries beside the
   log."
  [store]
  (let [c (:conn store)]
    (if (jdbc/execute-one! c ["SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'accounting'"])
      (mapv (fn [{:keys [ws ref type ended_at data]}]
              {:ws (current-key ws) :ref ref :type type :ended-at ended_at
               :row (update (edn/read-string data) :owners
                            (fn [os] (mapv #(cond-> % (string? (:id %)) (update :id current-key)) os)))})
            (jdbc/execute! c ["SELECT ws, ref, type, ended_at, data FROM accounting ORDER BY ended_at, ws, ref"]
                           {:builder-fn rs/as-unqualified-lower-maps}))
      [])))

(defn ^{:malli/schema [:=> [:cat :map [:fn ifn?]] [:vector :map]]} kept-answers
  "Every command the store answered whose key `written?` does not hold — refused, or answered with
   events the log keeps nothing of — as {:key :ws :outcome}, its stream's key in today's form and
   its outcome as `command-outcome` reads it: what the migration carries into control."
  [store written?]
  (into []
        (comp (remove #(written? (:key %)))
              (map (fn [{:keys [key ws outcome]}]
                     {:key key :ws (current-key ws)
                      :outcome (upcast-outcome (dec* (:home store) outcome))})))
        (jdbc/plan (:conn store) ["SELECT key, ws, outcome FROM commands"])))

(defn ^{:malli/schema [:=> [:cat :map :int :int [:? [:maybe :string]]] [:vector :map]]} accounting
  "Every AccountingRow the core folded whose Job or Session ended in [from, to) — of streams whose
   key starts with `prefix` where one is given — oldest first, each the row with :ws, its stream's
   key, and :ended-at. The key, and every stream an owner chain names, read in today's form
   (`current-key`): a row keeps the key its stream had when it was folded."
  ([store from to] (accounting store from to nil))
  ([store from to prefix]
   (let [home (:home store)
         today (fn [row] (update row :owners (fn [os] (mapv #(cond-> % (string? (:id %)) (update :id current-key)) os))))]
     (mapv (fn [{:keys [ws ended_at data]}] (assoc (today (dec* home data)) :ws (current-key ws) :ended-at ended_at))
           (jdbc/execute! (:conn store)
                          (cond-> [(str "SELECT ws, ended_at, data FROM accounting WHERE ended_at >= ? AND ended_at < ?"
                                        (when prefix " AND substr(ws, 1, ?) = ?")
                                        " ORDER BY ended_at, ws, ref")
                                   from to]
                            prefix (conj (count prefix) prefix))
                          {:builder-fn rs/as-unqualified-lower-maps})))))

(defn ^{:malli/schema [:=> [:cat :map :int :int] [:vector :map]]} enclosures
  "Every Enclosure an Attempt recorded whose Job is live now or ended in [from, to), each as
   {:enclosure id :ws its stream's key :job :type :owners [:ended-at]} — :ended-at absent while its
   Job runs. Ended ones are read from the AccountingRows (`accounting`), which name their Attempts'
   Enclosures; live ones from the states of the streams the jobs table holds a Job running, asked
   or resolved on — so a read costs the span's rows and the live streams' states, never a scan of
   every stream. Keys and owner chains in today's form."
  [store from to]
  (let [today (fn [os] (mapv #(cond-> % (string? (:id %)) (update :id current-key)) os))
        ended (for [{:keys [job type owners ws ended-at] :as r} (accounting store from to)
                    :when job
                    enc (:enclosures r)]
                {:enclosure enc :ws ws :job job :type type :owners owners :ended-at ended-at})
        live  (for [{:keys [ws pos]} (jdbc/execute! (:conn store)
                                                    ["SELECT DISTINCT w.ws, w.pos FROM jobs j JOIN workstreams w ON w.ws = j.ws
                                                      WHERE j.status IN ('running','asked','resolved') ORDER BY w.ws"]
                                                    {:builder-fn rs/as-unqualified-lower-maps})
                    :let [st (parsed-state store ws pos)]
                    :when st
                    e (d/live-enclosures (current-key ws) st)]
                (update e :owners today))]
    (vec (concat ended live))))

(defn ^{:malli/schema [:=> [:cat :map] [:map-of :string :map]]} live-states
  "{ws {:state :pos}} for every stream with a Job open — running, asked or resolved; a Job waiting
   for admission is running here — or a unit open, keyed in today's form: the streams the
   dispatcher's catalogue is counted over, read without a scan of every stream. A workstream that
   holds an exclusive with neither is not among them, so its hold is not seen."
  [store]
  (into {}
        (for [{:keys [ws pos]} (jdbc/execute! (:conn store)
                                              ["SELECT w.ws, w.pos FROM workstreams w WHERE w.ws IN
                                                (SELECT ws FROM jobs WHERE status IN ('running','asked','resolved')
                                                 UNION SELECT ws FROM units WHERE status = 'open')"]
                                              {:builder-fn rs/as-unqualified-lower-maps})
              :let [st (parsed-state store ws pos)]
              :when st]
          [(current-key ws) {:state st :pos pos}])))

;; ── moving a project group between stores ────────────────────────────────────

(defn- of-projects?
  "Whether key `ws` belongs to one of `projects`: its workstream `<p>/…`, UnitOfWork `work:<p>/…`,
   journal `journal:<p>/…`, review loop `loop:<p>/…` or Session `session:<p>/…`."
  [projects ws]
  (let [p (project-of (current-key ws))
        p (some-> p (str/replace #"^(work|journal|loop|session):" ""))]
    (contains? projects p)))

(defn- keys-of [c projects]
  (into (sorted-set)
        (comp (map :ws) (map current-key) (filter #(of-projects? projects %)))
        (jdbc/execute! c ["SELECT DISTINCT ws FROM events UNION SELECT ws FROM workstreams"]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn- event-rows
  "Stream `ws`'s event rows as stored — under whichever key each was committed — in commit order."
  [c ws]
  (let [ks (stored-keys ws)]
    (jdbc/execute! c (into [(str "SELECT pos, ws, cmd_key, data FROM events WHERE ws IN " (in-clause ks)
                                 " ORDER BY pos")] ks)
                   {:builder-fn rs/as-unqualified-lower-maps})))

(defn- same-events? [from-c to-c ws]
  (= (map (juxt :cmd_key :data) (event-rows from-c ws))
     (map (juxt :cmd_key :data) (event-rows to-c ws))))

(defn ^{:malli/schema [:=> [:cat :map :map [:sequential :string]] :map]} move-workstreams!
  "Move everything store `from` keeps for `projects` to store `to`: every workstream's, UnitOfWork's,
   journal's and loop's events in their order, the command outcomes, the entries and the records,
   with the state, rows and summary their fold gives. `to` takes them in one transaction, at positions after its own and
   after every one `from` ever gave out, so no key derived from a position collides, and is
   checked to hold them before `from` drops them in another; a re-run completes a move cut between
   the two, since a key `to` already holds with the same events is not copied again. Refuses
   (ex-data :refused :held-otherwise), changing neither store, when `to` holds one of them with
   other events. Only split calls it, while neither clutch's core runs, in a JVM, where alone a
   store opens. Answers {:moved [key …] :events n}."
  [from to projects]
  (let [ps     (set (map name projects))
        fc     ^Connection (:conn from)
        tc     ^Connection (:conn to)
        ks     (keys-of fc ps)
        held   (into #{} (map (comp current-key :ws)) (jdbc/execute! tc ["SELECT DISTINCT ws FROM events"]
                                                  {:builder-fn rs/as-unqualified-lower-maps}))
        clash  (filter #(and (held %) (not (same-events? fc tc %))) ks)]
    (when (seq clash)
      (throw (ex-info (str "the destination store holds " (first clash) " otherwise")
                      {:refused :held-otherwise :keys (vec clash)})))
    (let [todo   (remove held ks)
          evs    (sort-by :pos (mapcat #(event-rows fc %) todo))
          ;; Every position `from` ever gave out, deleted rows included: AUTOINCREMENT keeps it.
          from-seq (or (:seq (jdbc/execute-one! fc ["SELECT seq FROM sqlite_sequence WHERE name = 'events'"]
                                                {:builder-fn rs/as-unqualified-lower-maps}))
                       0)]
      (jdbc/with-transaction [tx tc]
        ;; Identities and command keys are derived from positions (`conductor-<pos>`,
        ;; `buffer/wake/…`, `buffer/stop/<pos>`), and the moved rows keep the ones `from` derived.
        ;; So `to` gives out positions only beyond every one `from` used, before the copy takes
        ;; any: neither a copied event nor a later commit lands on a position a moved key names.
        ;; The sequence is stored, so it holds across a restart.
        (when (pos? from-seq)
          (if (jdbc/execute-one! tx ["SELECT seq FROM sqlite_sequence WHERE name = 'events'"])
            (jdbc/execute! tx ["UPDATE sqlite_sequence SET seq = max(seq, ?) WHERE name = 'events'" from-seq])
            (jdbc/execute! tx ["INSERT INTO sqlite_sequence(name, seq) VALUES ('events', ?)" from-seq])))
        (let [last-pos (volatile! {})]
          (doseq [{:keys [ws cmd_key data]} evs]
            (jdbc/execute! tx ["INSERT INTO events(ws,cmd_key,data) VALUES (?,?,?)" ws cmd_key data])
            (vswap! last-pos assoc (current-key ws) (:pos (jdbc/execute-one! tx ["SELECT last_insert_rowid() AS pos"]
                                                               {:builder-fn rs/as-unqualified-lower-maps}))))
          (doseq [ws todo]
            (doseq [k (stored-keys ws)
                    {:keys [key outcome]} (jdbc/execute! fc ["SELECT key, outcome FROM commands WHERE ws = ?" k]
                                                         {:builder-fn rs/as-unqualified-lower-maps})]
              (jdbc/execute! tx ["INSERT OR IGNORE INTO commands(key,ws,outcome) VALUES (?,?,?)" key k outcome]))
            (doseq [{:keys [seq content]} (jdbc/execute! fc ["SELECT seq, content FROM entries WHERE ws = ?" ws]
                                                         {:builder-fn rs/as-unqualified-lower-maps})]
              (jdbc/execute! tx ["INSERT INTO entries(ws,seq,content) VALUES (?,?,?)" ws seq content]))
            (doseq [{:keys [seq kind content]} (jdbc/execute! fc ["SELECT seq, kind, content FROM records WHERE stream = ?" ws]
                                                              {:builder-fn rs/as-unqualified-lower-maps})]
              (jdbc/execute! tx ["INSERT INTO records(stream,seq,kind,content) VALUES (?,?,?,?)" ws seq kind content]))
            (doseq [{:keys [ref type ended_at data]} (jdbc/execute! fc ["SELECT ref, type, ended_at, data FROM accounting WHERE ws = ?" ws]
                                                                   {:builder-fn rs/as-unqualified-lower-maps})]
              (jdbc/execute! tx ["INSERT OR IGNORE INTO accounting(ws,ref,type,ended_at,data) VALUES (?,?,?,?,?)"
                                 ws ref type ended_at data]))
            (when-let [{st :state} (jdbc/execute-one! fc ["SELECT state FROM workstreams WHERE ws = ?" ws]
                                                      {:builder-fn rs/as-unqualified-lower-maps})]
              ;; Copied as written: what it names under the source home is home-relative, so
              ;; it resolves under the destination's when read there.
              (let [s (edn/read-string st)]
                (jdbc/execute! tx ["INSERT INTO workstreams(ws,state,pos) VALUES (?,?,?)" ws st
                                   (or (get @last-pos ws) (position to))])
                (replace-rows! tx ws s)
                (put-summary! tx (:home to) ws s))))
          (when-let [v (seq (violation-rows tx))]
            (throw (ex-info "the moved rows break a store constraint" {:violations (vec v)})))))
      (when-let [missing (seq (remove #(same-events? fc tc %) ks))]
        (throw (ex-info (str "the destination does not hold " (first missing) " after the copy; the source is left whole")
                        {:refused :copy-unverified :keys (vec missing)})))
      (jdbc/with-transaction [tx fc]
        (doseq [ws ks
                t ["ask_jobs" "operator_asks" "jobs" "units" "entries" "summaries" "workstreams"]]
          (jdbc/execute! tx [(str "DELETE FROM " t " WHERE ws = ?") ws]))
        (doseq [ws ks, k (stored-keys ws), t ["commands" "events"]]
          (jdbc/execute! tx [(str "DELETE FROM " t " WHERE ws = ?") k]))
        (doseq [ws ks]
          (jdbc/execute! tx ["DELETE FROM records WHERE stream = ?" ws])
          (jdbc/execute! tx ["DELETE FROM accounting WHERE ws = ?" ws])))
      {:moved (vec ks) :events (count evs)})))
