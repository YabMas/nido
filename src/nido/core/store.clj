(ns nido.core.store
  "Where committed state lives: the clutch's Murmur log (`murmur.db`) and its blob store (`blobs/`,
   read behind the blobs the log's own database keeps) beside the path the core names its store by (`<home>/core/core.db`), and what control keeps
   (`control.db`). HIDES the log's layout, the states read from it, and what control keeps.

   The log is the one truth. Every committed command is one transaction of facts, translated from
   the events `step` answered by `nido.core.facts` — the translation the migration wrote history
   with — with a `:tx-meta` row naming the command's key, its stream and when it committed. A
   stream's state is its facts folded in order (`nido.core.fold`): every stream's accumulator is
   held in memory, replayed from the log when the store opens, and moved forward by each commit
   from the facts it wrote. So the state the writer decides the next command on is the state a
   replay of the log gives, item ids and all, never the one `step` folded for itself.

   What control keeps and the log does not is kept in `control.db`, never laid over a folded
   state: each review claim's lease as its holder renews it (`lease`), the sources the intake host
   runs (the state of `d/sources-stream`, which the log holds nothing of), each unit's failed
   provision attempts (`attempt`), and every refusal, by command key, so a refused key repeated is
   answered as it was. A lease is written once the commit that takes or ends its claim is in the
   log; one a crash left unwritten is made again from the claim when the store opens. A committed
   command's key is found by the log's own index on it (`mlog/position-of`), never held here.

   AccountingRows are control's too, as a function of the log: control holds them through the
   position its `accounted` row names, and each commit writes its transaction's rows and moves that
   position in one control transaction, once the log holds it. What control does not hold yet —
   a crash between the two writes, a write control refused, an older release that wrote none —
   is kept :pending, written by the next commit or when the store opens, and laid over control's
   rows when read; a reader writes nothing and reads it pending. Rows are amended only past the
   position, so a replay never counts an amendment twice.

   What a reader asks beyond a state is read from the facts: an entry's content and a record's
   body from the blobs their rows name, AccountingRows from control as each transaction's end
   folds them by `step`'s own rule (`fold/finish`). Paths are read under the home the store lies in: a `:path`
   attribute through the vocabulary's resolver, a path inside a value through
   `clutch/resolve-home-refs`; written, a value names its home's files home-relatively
   (`clutch/home-refs`) and a `:path` keeps them relative.

   A store whose `core.db` holds history its log does not — no migration run, one that did not
   reach its end, or a core.db written after it finished — is refused when opened; a home with no `core.db` starts
   an empty log.

   Positions. Each commit is given the next position of the store's publication counter, floored
   by the clock (microseconds since the epoch) and by the last one control kept, so a store opened
   again never gives one it gave before. A stream's stamp is the position of its last commit, and every stream is stamped when
   the store opens: what changed since a position is what was committed after it, or every
   stream when the position predates this opening."
  (:require [clojure.edn :as edn]
            [clojure.walk :as walk]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [nido.core.domain :as d]
            [nido.core.facts :as facts]
            [nido.core.fold :as fold]
            [nido.core.job :as job]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.client :as mclient]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.vocab :as mvocab]
            [nido.platform.clutch :as clutch])
  (:import (java.sql Connection)))


;; The on-disk format this release writes, which its image names (`nido.platform.runtime/folds-of`):
;; 2 is the Murmur log, which nothing converts back to a `core.db`.
(def format-version 2)

;; Whether this release can convert its store back to the format of the release before it. Nothing
;; converts the Murmur log back.
(def converts-back? false)

;; The latest on-disk format this release reads a store in, which its image names: a later release
;; goes live over this one only while this one could be put back on what it writes
;; (`nido.platform.runtime/unfoldable`). 3 keeps small blobs in the log's own database, which this
;; release finds there and writes none of.
(def reads-format 3)

;; ── where it lies ────────────────────────────────────────────────────────────

(defn- dir-of
  "The directory a store named by `path` (<home>/core/core.db) lies in."
  ^java.io.File [path]
  (-> (io/file (str path)) .getAbsoluteFile .getParentFile))

(defn- home-of
  "The home a store at `path` belongs to: the directory its core directory lies in."
  [path]
  (str (.getParentFile (dir-of path))))

(defn- vocabulary []
  (let [r (mvocab/vocabulary vocab/declaration)]
    (or (:ok r) (throw (ex-info "nido's vocabulary is refused" r)))))

;; ── what control keeps ──────────────────────────────────────────────────────

(defn- lease-of
  "What events `evs` committed on a stream whose state held claim `claim` leave of its review
   claim's lease: {:loop :until}, :none when they end the claim, nil when they leave it alone."
  [claim evs]
  (reduce (fn [l {:keys [event] :as e}]
            (case event
              :review-claim-taken   {:loop (get-in e [:claim :loop]) :until (get-in e [:claim :lease-until])}
              :review-claim-renewed {:loop (or (when (map? l) (:loop l)) (:loop claim)) :until (:lease-until e)}
              (:review-claim-released :review-claim-lapsed) :none
              l))
          nil evs))

(defn- lease! [c ws l]
  (if (map? l)
    (jdbc/execute! c ["INSERT OR REPLACE INTO leases(ws, loop, until) VALUES (?,?,?)" ws (:loop l) (:until l)])
    (jdbc/execute! c ["DELETE FROM leases WHERE ws = ?" ws])))

(defn- sources! [c ids]
  (jdbc/execute! c ["INSERT OR REPLACE INTO sources(id, ids) VALUES (1, ?)" (pr-str (vec (sort ids)))]))

(defn- with-lease [leases ws l]
  (cond (map? l) (assoc leases ws l) (= :none l) (dissoc leases ws) :else leases))

(def ^:private control-schema
  [;; each held review claim's lease, as its holder last renewed it
   "CREATE TABLE IF NOT EXISTS leases(ws TEXT PRIMARY KEY, loop TEXT NOT NULL, until INTEGER NOT NULL)"
   ;; the source instances the intake host last recorded running
   "CREATE TABLE IF NOT EXISTS sources(id INTEGER PRIMARY KEY CHECK (id = 1), ids TEXT NOT NULL)"
   ;; every command answered without a transaction of the log: refused (no position), yielding
   ;; nothing, or changing only what control keeps
   "CREATE TABLE IF NOT EXISTS answers(key TEXT PRIMARY KEY, ws TEXT NOT NULL, outcome TEXT NOT NULL, pos INTEGER)"
   ;; each unit's provision attempts at its session's want since that want last held: how many
   ;; failed, when the next may be made, and why the last failed — one row per unit
   "CREATE TABLE IF NOT EXISTS attempts(ws TEXT NOT NULL, unit TEXT NOT NULL, want TEXT NOT NULL, n INTEGER NOT NULL, next_at INTEGER NOT NULL, reason TEXT, PRIMARY KEY (ws, unit))"
   ;; the AccountingRows the log's transactions fold to (`fold/finish`), through the position
   ;; `accounted` names: a function of the log through it, derived, never a truth of their own
   "CREATE TABLE IF NOT EXISTS accounting(ws TEXT NOT NULL, ref TEXT NOT NULL, type TEXT, ended_at INTEGER NOT NULL, row TEXT NOT NULL, PRIMARY KEY (ws, ref))"
   "CREATE INDEX IF NOT EXISTS accounting_ended ON accounting(ended_at)"
   "CREATE TABLE IF NOT EXISTS accounted(id INTEGER PRIMARY KEY CHECK (id = 1), through INTEGER NOT NULL)"
])

(defn- control-conn
  "The control store in `dir`; for a reader, nil when there is none — a log nothing ever ran on."
  ^Connection [^java.io.File dir read-only?]
  (let [f (io/file dir "control.db")]
    (when-not (and read-only? (not (.exists f)))
      (let [c (jdbc/get-connection {:dbtype "sqlite" :dbname (str f)})]
      (if read-only?
        (jdbc/execute! c ["PRAGMA query_only=1"])
        (do (jdbc/execute! c ["PRAGMA journal_mode=WAL"])
              (doseq [s control-schema] (jdbc/execute! c [s]))))
        c))))

(defn- control-reads
  "A connection reading `dir`'s control store and writing nothing: the one AccountingRows are read
   on, beside the writer's."
  ^Connection [^java.io.File dir]
  (doto (jdbc/get-connection {:dbtype "sqlite" :dbname (str (io/file dir "control.db"))})
    (jdbc/execute! ["PRAGMA query_only=1"])))

(defn- overlays
  "What the overlay table a release before leases kept holds, by stream — read once, to carry its
   leases and sources into their tables; one written ahead of a log transaction `applied?` (a
   command key) says the log does not hold is read as the one before it. Nil without the table."
  [^Connection c applied?]
  (when (and c (jdbc/execute-one! c ["SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'overlay'"]))
    (into {} (keep (fn [{:keys [ws data prev cmd]}]
                     (let [ov (if (or (nil? cmd) (applied? cmd)) data prev)]
                       (when-let [ov (some-> ov edn/read-string not-empty)] [ws ov]))))
          (jdbc/execute! c ["SELECT ws, data, prev, cmd FROM overlay"] {:builder-fn rs/as-unqualified-lower-maps}))))

(defn- has-table?
  "Whether control's connection `c` holds table `t` — a reader opens a control store an older
   release wrote as it stands."
  [^Connection c t]
  (and c (some? (jdbc/execute-one! c ["SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?" t]))))

(defn- kept-control
  "Leases and running sources as control keeps them over replayed `db`: a lease for every held
   claim — the one kept when it is that claim's, else the old overlay's, else the one it was taken
   with — and none for a claim not held; the sources kept, else the old overlay's."
  [^Connection c db log]
  (let [has? (partial has-table? c)
        ;; a reader opens a control store a release before leases wrote, as it stands
        rows (when (has? "leases") (into {} (map (fn [{:keys [ws loop until]}] [ws {:loop loop :until until}]))
                           (jdbc/execute! c ["SELECT ws, loop, until FROM leases"] {:builder-fn rs/as-unqualified-lower-maps})))
        ovs (overlays c #(some? (mlog/position-of log :tx-meta [%])))
        leases (into {} (for [[ws st] (:states db)
                              :let [claim (:review-claim st)]
                              ;; a claim naming no loop is one no holder can renew or release
                              :when (:loop claim)
                              :let [row (get rows ws)]]
                          [ws (if (= (:loop row) (:loop claim))
                                row
                                {:loop (:loop claim)
                                 ;; a claim that names no lease lapses at the first look
                                 :until (or (get-in ovs [ws :lease-until]) (:lease-until claim) 0)})]))
        kept (some-> (when (has? "sources") c) (jdbc/execute-one! ["SELECT ids FROM sources WHERE id = 1"] {:builder-fn rs/as-unqualified-lower-maps})
                     :ids edn/read-string)
        sources (or kept (get-in ovs [d/sources-stream :running-sources]))]
    {:leases leases :sources sources :changed? (or (not= rows leases) (some? ovs) (and sources (nil? kept)))}))

;; ── reading the log ──────────────────────────────────────────────────────────

(defn- readable
  "Row `row` of `rel` as the fold reads it: its paths resolved under the store's home."
  [{:keys [vocab home rehome]} rel row]
  (clutch/resolve-home-refs home (mvocab/resolve-paths vocab rel row {:home home}) rehome))

(def ^:private relocated-file
  "Beside the log: the moves ({old directory → new directory}) every import of this store applied,
   composed — what a blob written before them still names, since a blob is kept as written."
  "relocated.edn")

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:map [:moves [:map-of :string :string]] [:relocate fn?]]]]} relocation
  "How a blob of the store in core directory `dir` reads since an import carried it here: {:moves m
   :relocate f}, `m` what `relocated-file` holds and `f` answering a value with every string in it
   relocated by them; nil where no import moved it. Whoever reads a blob of the log for what it says
   reads it through `f`, and keeps nothing made of it under other moves."
  [dir]
  (let [f (io/file (str dir) relocated-file)]
    (when (.exists f)
      (when-let [moves (not-empty (edn/read-string (slurp f)))]
        (let [r (clutch/relocator moves)]
          {:moves moves :relocate (fn [v] (walk/postwalk (fn [x] (if (string? x) (r x) x)) v))})))))

(defn- fetcher
  "How the store reads a blob's value: whole, its paths resolved under its home, and every string
   in it relocated by the moves an import applied (`relocated-file`) — a Job's spec, written on the
   machine the clutch came from, names that machine's checkouts."
  [{:keys [blobs home rehome] {:keys [relocate]} :relocation}]
  (fn [dig]
    (cond->> (clutch/resolve-home-refs home (vocab/blob-value (or (blob/fetch blobs dig)
                                                                  (throw (ex-info "a blob the log names is not held" {:digest dig}))))
                                       rehome)
      relocate relocate)))

(def ^:private accounting-kinds
  "The events an AccountingRow is folded from, or amended by."
  #{:job-accounted :session-accounted :operator-day-accounted :job-metered})

(defn- row-of
  "The AccountingRow event `e` of stream `ws`'s transaction `tx` folds to — a Job's under its id, a
   Session's down under its transaction, an operator day under its day — or nil for one that folds
   none (a :job-metered amends one)."
  [ws tx e]
  (when-let [ref (case (:event e)
                   :job-accounted          (:job e)
                   :session-accounted      (str "down/" tx)
                   :operator-day-accounted (str "day/" (:day e))
                   nil)]
    {:ws ws :ref ref :type (name (get-in e [:row :type]))
     :ended-at (or (:at e) (:ended-at e) 0) :row (:row e)}))

(defn- account
  "AccountingRows `acct`, by [ws ref], with event `e` of stream `ws`'s transaction `tx` applied:
   its row added (`row-of`), or a :job-metered amending its Job's row; the first row under a ref
   stands."
  [acct ws tx e]
  (if (= :job-metered (:event e))
    (if (contains? acct [ws (:job e)]) (update-in acct [[ws (:job e)] :row] job/metered-row e) acct)
    (let [r (row-of ws tx e)]
      (if (or (nil? r) (contains? acct [ws (:ref r)])) acct (assoc acct [ws (:ref r)] r)))))

(defn- kept-accounting
  "The AccountingRows the old store kept, as the migration wrote them beside the log
   (`accounting.edn`), by [ws ref]."
  [^java.io.File dir home rehome]
  (let [f (io/file dir "accounting.edn")]
    (when (.exists f)
      (into {} (map (fn [r] [[(:ws r) (:ref r)] (update r :row #(clutch/resolve-home-refs home % rehome))]))
            (edn/read-string (slurp f))))))

(defn- fold-tx
  "Store value `db` with transaction `tx` — its `changes`, as appended — folded in: the stream's
   accumulator and state, its entries', records' and AccountingRows' indexes,
   the want each unit's last written provision outcome answered, and the command its :tx-meta
   names."
  [db store tx changes]
  (let [meta (some #(when (= :tx-meta (:rel %)) (:row %)) changes)
        rows (remove #(= :tx-meta (:rel %)) changes)
        ws (or (:ws meta) (get-in (first rows) [:row :ws]))
        acc (reduce (fn [a {:keys [rel row]}] (fold/apply-row a (readable store rel row)))
                    (get-in db [:accs ws]) rows)
        {:keys [acc events accounted]} (fold/finish acc ws (:at meta))
        ;; a transaction the migration wrote is accounted by the rows the old store kept
        ;; (`accounting.edn`), as the code of its time folded them
        [events accounted] (if (:src-pos meta) [[] []] [events accounted])]
    (-> db
        (assoc-in [:accs ws] acc)
        (assoc-in [:states ws] (:state acc))
        (update-in [:entries ws] (fnil into {}) (for [{:keys [rel row]} rows :when (= :ledger-entry rel)]
                                                  [(:seq row) (:content row)]))
        (update-in [:records ws] (fnil into (sorted-map)) (for [{:keys [rel row]} rows :when (= :record rel)]
                                                            [(:seq row) {:kind (:kind row) :body (:body row)}]))
        ;; what control does not hold yet: every transaction past the position it holds through
        (cond-> (and (> tx (:through db 0)) (some (comp accounting-kinds :event) (concat events accounted)))
          (update :pending assoc tx (into [] (comp (filter (comp accounting-kinds :event)) (map (fn [e] [ws e])))
                                          (concat events accounted))))
        (update-in [:wants ws] merge (into {} (for [{:keys [rel row]} rows :when (= :session-outcome rel)]
                                                [(:unit row) (:want row)])))
        (cond-> (:src-pos meta) (update :src-pos max (:src-pos meta)))
        (assoc-in [:stamps ws] tx)
        (assoc :last tx))))

(defn- replay
  "Every transaction of the log folded; the AccountingRows of those past `through`, the position
   control holds them through, kept as :pending."
  [store through]
  (binding [fold/*fetch* (fetcher store)]
    (reduce (fn [db {:keys [pos changes]}]
              (try (fold-tx db store pos changes)
                   ;; a value this release has no reading for: a refusal of the store's, named, where a
                   ;; disk that fails under the fold is none
                   (catch IllegalArgumentException e
                     (throw (ex-info (str "this release cannot fold the log at position " pos ": " (ex-message e))
                                     {:refused :unfoldable :pos pos} e)))))
            {:accs {} :states {} :entries {} :records {} :wants {} :through through
             :pending (sorted-map) :last 0 :src-pos 0}
            (mlog/read-from (:log store) 0))))

;; ── AccountingRows, control's ───────────────────────────────────────────────

(declare in-control!)

(defn- accounted-through
  "The log position control holds the AccountingRows through, or nil when it holds none yet —
   a control store no release that keeps them wrote, or none at all."
  [^Connection c]
  (when (has-table? c "accounted")
    (:through (jdbc/execute-one! c ["SELECT through FROM accounted WHERE id = 1"]
                                 {:builder-fn rs/as-unqualified-lower-maps}))))

(defn- written [home v] (binding [*print-length* nil *print-level* nil] (pr-str (clutch/home-refs home v))))

(defn- insert-row! [c home {:keys [ws ref type ended-at row]}]
  (jdbc/execute! c ["INSERT OR IGNORE INTO accounting(ws, ref, type, ended_at, row) VALUES (?,?,?,?,?)"
                    ws ref type ended-at (written home row)]))

(defn- carry-kept!
  "Hold in control, once, the AccountingRows the migration kept beside the log (`kept`, by
   [ws ref]), through no position yet: control is about to catch up over the whole log."
  [^Connection control home kept]
  (in-control! control (fn [c]
                         (doseq [r (vals kept)] (insert-row! c home r))
                         (jdbc/execute! c ["INSERT OR REPLACE INTO accounted(id, through) VALUES (1, 0)"]))))

(defn- account!
  "Apply `pending` (position -> [[ws event] …]) to control's AccountingRows on `c`, oldest
   first, as `account` applies them to rows in memory, and hold them through its last position."
  [^Connection c home pending]
  (doseq [[tx wes] pending [ws e] wes]
    (if (= :job-metered (:event e))
      (when-let [{:keys [row]} (jdbc/execute-one! c ["SELECT row FROM accounting WHERE ws = ? AND ref = ?" ws (:job e)]
                                                  {:builder-fn rs/as-unqualified-lower-maps})]
        ;; a meter carries no path: amended as written
        (jdbc/execute! c ["UPDATE accounting SET row = ? WHERE ws = ? AND ref = ?"
                          (written home (job/metered-row (edn/read-string row) e)) ws (:job e)]))
      (some->> (row-of ws tx e) (insert-row! c home))))
  (jdbc/execute! c ["INSERT OR REPLACE INTO accounted(id, through) VALUES (1, ?)" (key (last pending))]))

(defn- flush-accounting!
  "Store value `db` with what it holds :pending written to control, oldest first, in one control
   transaction, and control's position moved past it; as it was — the rows kept pending for the
   next commit to write — when control refuses the write."
  [{:keys [home ^Connection control]} db]
  (if (empty? (:pending db))
    db
    (try (in-control! control #(account! % home (:pending db)))
         (assoc db :pending (sorted-map) :through (key (last (:pending db))))
         (catch Throwable t
           (binding [*out* *err*]
             (println "nido.core.store: AccountingRows through" (key (last (:pending db)))
                      "not kept in control; kept pending for the next commit -" (.getMessage t)))
           db))))

(def ^:private legacy-names
  (delay (edn/read-string (slurp (io/resource "nido/core/legacy-names.edn")))))

(defn- current-key
  "Stream key `k` in today's form: a prefix it had under a legacy name replaced by the one it became."
  [k]
  (or (some (fn [[old new]] (when (str/starts-with? k old) (str new (subs k (count old)))))
            (:stream-prefixes @legacy-names))
      k))


(def ^:private migrating-release
  "The last release that carries an old store onto its log; this one only refuses one."
  "a4b3a2fb")

(defn- refuse-unmigrated!
  "Refuse a home whose old `core.db` at `path` holds history its log does not: one never carried
   onto the log, one whose migration did not finish, or one written after its migration finished
   (a release from before the log ran on it since). Its file's time is what says so: nothing of
   this release opens it."
  [path ^java.io.File dir]
  (let [old (io/file (str path))
        mf (io/file dir "migrate.edn")
        run (when (.exists mf) (edn/read-string (slurp mf)))
        wal (io/file (str path "-wal"))
        ;; a WAL holding frames was written; one holding only its 32-byte header, or nothing, is
        ;; what a reader left (Apple's sqlite3 keeps it), and says nothing was
        written (when (.exists old)
                  (max (.lastModified old) (if (> (.length wal) 32) (.lastModified wal) 0)))
        refuse (fn [why way-out] (throw (ex-info (str "the core store at " path " " why ": " way-out)
                                                 {:refused :unmigrated :store (str path)})))
        migrate (str "carry it onto its log with bb nido:core:migrate under release " migrating-release
                     ", then start the core again")]
    (when (.exists old)
      (cond (nil? run)             (refuse "was never carried onto its log" migrate)
            (not (:finished? run)) (refuse "was carried onto its log by a migration that did not finish" migrate)
            (> written (.lastModified mf))
            (refuse "was written after its migration finished"
                    (str "a release from before the log wrote to it; the log does not hold what it "
                         "wrote. Restore the core.db the migration read, or run that release again"))))))

(declare in-control!)

(defn- open* [path read-only?]
  (let [dir (dir-of path)
        home (home-of path)
        ;; a store never migrated is refused before anything is made beside it, so the migration
        ;; finds its target as it left it
        _ (refuse-unmigrated! path dir)
        _ (when-not read-only? (.mkdirs dir))
        _ (when (and read-only? (not (.exists (io/file dir "murmur.db"))))
            (throw (ex-info (str "no core store at " path ": the core has never run here")
                            {:refused :no-store :store (str path)})))
        v (vocabulary)
        log (mlog/open (str dir "/murmur.db") v (cond-> {:blobs (blob/directory (str dir "/blobs") {:root home})}
                                                  read-only? (assoc :read-only true)))
        conn (try (control-conn dir read-only?) (catch Throwable t (mlog/close! log) (throw t)))]
    (try
      (let [store {:path (str path) :home home :dir dir :vocab v :blobs (:blobs log) :log log :control conn
                   ;; AccountingRows are read on a connection of their own, under a lock of their
                   ;; own: a read never waits on a commit, nor a commit on a read
                   :accounting-reads (when-not read-only? (control-reads dir)) :read-lock (Object.)
                   :rehome (clutch/rehomer) :relocation (relocation (str dir)) :read-only read-only? :lock (Object.)}
            through (accounted-through conn)
            ;; a reader reads the log as it stood when it opened, and control moves on with the
            ;; writer: it folds every row of its snapshot itself, from what the migration kept, and
            ;; reads none of control's
            kept (when (or read-only? (nil? through)) (kept-accounting dir home (:rehome store)))
            ;; the first open of a writer that keeps AccountingRows carries what the migration kept
            ;; into control, and catches control up over the whole log
            _ (when (and (nil? through) (not read-only?)) (carry-kept! conn home kept))
            db (replay store (if read-only? 0 (or through 0)))
            db (if read-only?
                 (assoc db :kept (or kept {}))
                 (flush-accounting! store db))
            {:keys [leases sources changed?]} (kept-control conn db log)
            ;; the sources stream, which the log holds nothing of, is what control keeps of it
            db (cond-> db sources (assoc-in [:states d/sources-stream] (assoc d/empty-state :running-sources (set sources))))]
        ;; What control keeps is derived again here, and served from memory; rows that disagree
        ;; are rewritten by the writer, ahead of its first commit (`repair-control!`), so the open
        ;; writes nothing of control itself [one-writer].
        (assoc store :db (atom (assoc db :leases leases))
               :control-repair (atom (when (and changed? (not read-only?)) {:leases leases :sources sources}))
               :summaries (atom {})))
      (catch Throwable t
        (try (some-> conn .close) (catch Throwable c (.addSuppressed t c)))
        (try (mlog/close! log) (catch Throwable c (.addSuppressed t c)))
        (throw t)))))

(defn ^{:malli/schema [:=> [:cat :string] :map]} open
  "Open the store named `path` (<home>/core/core.db) for writing: its log, blobs and control store
   in the directory `path` lies in, created when absent, every stream replayed from the log.
   Exactly one writer holds it; core-writer is that writer. Refused when `core.db` holds history
   the log does not."
  [path]
  (open* path false))

(defn ^{:malli/schema [:=> [:cat :string] :map]} open-reader
  "Open the store named `path` for reading only: the log replayed as it stands when it is opened —
   what is committed after is not read — and nothing written."
  [path]
  (open* path true))

(defn ^{:malli/schema [:=> [:cat :string :string fn? :any] :any]} history
  "Reduce `f` from `init` over every transaction the store named `path` holds of the streams whose
   key starts with `prefix`, in commit order: each {:ws :at :events :state} — the stream, when it
   committed (epoch ms), the events its facts fold to and the stream's state once they are. The log
   is read as it stands when the read begins and nothing is written; history is folded by the rules
   of the code that reads it, so its events are what was committed and its states are what those
   rules make of them. `f` may answer `reduced`."
  [path prefix f init]
  (let [dir   (dir-of path)
        home  (home-of path)
        _     (when-not (.exists (io/file dir "murmur.db"))
                (throw (ex-info (str "no core store at " path ": the core has never run here")
                                {:refused :no-store :store (str path)})))
        v     (vocabulary)
        log   (mlog/open (str dir "/murmur.db") v {:blobs (blob/directory (str dir "/blobs") {:root home}) :read-only true})
        store {:home home :vocab v :blobs (:blobs log) :rehome (clutch/rehomer) :relocation (relocation (str dir))}]
    (try
      (binding [fold/*fetch* (fetcher store)]
        (:out (reduce (fn [{:keys [accs out] :as m} {:keys [pos changes]}]
                        (let [meta (some #(when (= :tx-meta (:rel %)) (:row %)) changes)
                              rows (remove #(= :tx-meta (:rel %)) changes)
                              ws   (or (:ws meta) (get-in (first rows) [:row :ws]))]
                          (if-not (and ws (str/starts-with? ws prefix))
                            m
                            (let [{:keys [acc events]}
                                  (try (fold/finish (reduce (fn [a {:keys [rel row]}] (fold/apply-row a (readable store rel row)))
                                                            (get accs ws) rows)
                                                    ws (:at meta))
                                       ;; as an open refuses it: a value this release has no reading for
                                       (catch IllegalArgumentException e
                                         (throw (ex-info (str "this release cannot fold the log at position " pos ": " (ex-message e))
                                                         {:refused :unfoldable :pos pos} e))))
                                  out (f out {:ws ws :at (:at meta) :events events :state (:state acc)})]
                              (if (reduced? out)
                                (reduced {:out @out})
                                {:accs (assoc accs ws acc) :out out})))))
                      {:accs {} :out init}
                      (mlog/read-from log 0))))
      (finally (mlog/close! log)))))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} close
  "Close a store opened by `open` or `open-reader`."
  [store]
  (try (some-> ^Connection (:control store) .close)
       (some-> ^Connection (:accounting-reads store) .close)
       (finally (mlog/close! (:log store))))
  nil)

;; ── commit ───────────────────────────────────────────────────────────────────

(defn- encoded
  "Row `row` as the log keeps it: a value holding paths under `home` naming them home-relatively.
   A scalar is kept as written — a :path is already, and a string an attribute types as text
   stays text."
  [home row]
  (into {} (map (fn [[k v]] [k (if (coll? v) (clutch/home-refs home v) v)])) row))

(def ^:private constrained
  "The invariants a commit is refused for breaking — those the store has always held every
   committed state to: a Job asked exactly when it carries a call, one active Job per unit, one
   running conductor Job, no active Job on a held unit, and an open operator ask binding only asked
   Jobs, each call at most once, at least one, and concerning no unit with a running Job. The
   others `domain/violations` states are the domain's to keep, and not refused here."
  #{:ask-without-asked-job :unit-has-two-active-jobs :conductor-has-two-running-jobs
    :held-unit-has-active-job :open-ask-binds-resolved-call :call-bound-twice :open-ask-binds-nothing
    :ask-concerns-a-running-unit})


(defn- in-control!
  "Run `f` with control's connection in one transaction of its own."
  [^Connection control f]
  (jdbc/with-transaction [c control] (f c)))

(defn- answered!
  "Keep command `key`'s answer — it wrote no transaction of the log — with the position it was
   given, nil for one that changed nothing."
  [c key ws outcome pos]
  (jdbc/execute! c ["INSERT OR REPLACE INTO answers(key, ws, outcome, pos) VALUES (?,?,?,?)" key ws (pr-str outcome) pos]))


(declare attempts!)

(defn- commit-one!
  ;; A command is given the position of its transaction of the log; a lease that transaction
  ;; takes or ends is written to control once it is in the log, and
  ;; one a crash left unwritten is derived again when the store opens (`kept-control`) and
  ;; written by the writer's next commit (`repair-control!`). What changes
  ;; only what control keeps — a renewal, the running sources — is written in one control
  ;; transaction with its answer. The in-memory store moves only once everything is durable.
  [{:keys [home blobs log ^Connection control db] :as store} {:keys [key ws events outcome state]}]
  (let [ws (current-key ws)
        cur @db
        st (get-in cur [:states ws] d/empty-state)
        lease (lease-of (:review-claim st) events)
        publish! (fn [db'] (reset! db (update db' :leases with-lease ws lease)))]
    (cond
      (:refused outcome)
      (do (in-control! control #(answered! % key ws outcome nil)) nil)

      (empty? events)
      (do (in-control! control #(answered! % key ws outcome nil)) nil)

      :else
      (let [tx (inc (:last cur))
            put (fn [v] (blob/put! blobs (vocab/blob-bytes (clutch/home-refs home v))))
            {:keys [rows]} (binding [facts/*home* {:home home :rehome identity}]
                             (facts/translate {:states {ws st} :wants {ws (get-in cur [:wants ws])}
                                               :known (constantly true)}
                                              ws tx (vec events) put))
            sources? (= d/sources-stream ws)]
        (if (empty? rows)
          ;; nothing but what control keeps changed: no position, since the log holds nothing new
          (do (in-control! control (fn [c]
                                     (when lease (lease! c ws lease))
                                     (when sources? (sources! c (:running-sources state)))
                                     (doseq [e events :when (= :provision-attempts-kept (:event e))]
                                       (attempts! c ws (:unit e) (:record e)))
                                     (answered! c key ws outcome nil)))
              (publish! (cond-> cur sources? (assoc-in [:states ws] state)))
              nil)
          (let [changes (conj (vec (map-indexed (fn [i [rel row]]
                                                  {:op :assert :rel rel :key [ws tx i]
                                                   :row (assoc (encoded home row) :ws ws :tx tx :i i :f rel)})
                                                rows))
                              {:op :assert :rel :tx-meta :key [key]
                               :row {:cmd key :tx tx :ws ws :at (System/currentTimeMillis)}})
                db' (binding [fold/*fetch* (fetcher store)] (fold-tx cur store tx changes))]
            (when-let [v (seq (filter (comp constrained :violation) (d/violations (get-in db' [:states ws]))))]
              (throw (ex-info "commit breaks a store constraint" {:violations (vec v)})))
            (let [r (try (mlog/append! log changes) (catch Throwable t {:thrown t}))]
              (when-not (= tx (:ok r))
                (cond (:thrown r) (throw (:thrown r))
                      (:failed r) (throw (ex-info (str "the log refused command " key ": " (get-in r [:failed :why]))
                                                  {:failed (:failed r) :key key}))
                      :else (throw (ex-info "the log appended at an unexpected position" {:want tx :got r})))))
            (when lease
              (try (in-control! control #(lease! % ws lease))
                   (catch Throwable t
                     (binding [*out* *err*]
                       (println "nido.core.store: lease of" ws "not kept; made again at the next open -" (.getMessage t))))))
            (publish! (flush-accounting! store db'))
            tx))))))

(defn- repair-control!
  "Write control as the open derived it (`kept-control`) — a lease for every held claim and none
   for another, the running sources, and the old overlay dropped — when its rows disagreed: once,
   by the writer, ahead of its first commit. Until then the store serves the derived values, and an
   open that comes first derives them again."
  [{:keys [^Connection control control-repair]}]
  (when-let [{:keys [leases sources]} (some-> control-repair deref)]
    (in-control! control (fn [c]
                           (jdbc/execute! c ["DELETE FROM leases"])
                           (doseq [[ws l] leases] (lease! c ws l))
                           (when sources (sources! c sources))
                           (jdbc/execute! c ["DROP TABLE IF EXISTS overlay"])))
    (reset! control-repair nil)))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] [:vector [:maybe :int]]]} commit!
  "Make `batch` durable, entry by entry, and answer each entry's position, its transaction of the
   log (nil for one that wrote none: a refusal, no events, or a change only control keeps).

   Each entry of `batch` is {:key :ws :events :outcome :state}: a command's key, the stream it was
   decided against, the events it yielded, the outcome to answer a repeat of its key with, and the
   state `step` folded them to — read only for the running sources, which control alone keeps. Each entry is one transaction
   of the log, decided against the state the log folds to; an entry whose state breaks an
   invariant the store holds (`constrained`) or that the log refuses writes nothing of itself and
   throws,
   and the entries before it stay committed."
  [store batch]
  (locking (:lock store)
    (repair-control! store)
    (mapv #(commit-one! store %) batch)))

;; ── provision attempts, control's ──────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :string :string] [:maybe :map]]} attempt
  "What control keeps of stream `ws`'s unit `unit`'s failed provision attempts —
   {:want :n :next-at :reason} — or nil when none failed since its want last held."
  [store ws unit]
  (locking (:lock store)
    (some-> (jdbc/execute-one! (:control store) ["SELECT want, n, next_at, reason FROM attempts WHERE ws = ? AND unit = ?" ws unit]
                               {:builder-fn rs/as-unqualified-lower-maps})
            (as-> r {:want (keyword (:want r)) :n (:n r) :next-at (:next_at r) :reason (:reason r)}))))

(defn- attempts!
  "Keep `a` ({:want :n :next-at :reason}) as stream `ws`'s unit `unit`'s failed attempts on control
   connection `c`, or forget them for nil. Written only by `commit-one!`, for the
   `:provision-attempts-kept` events a `:keep-provision-attempts` command the writer decided yields."
  [c ws unit a]
  (if a
    (jdbc/execute! c ["INSERT OR REPLACE INTO attempts(ws, unit, want, n, next_at, reason) VALUES (?,?,?,?,?,?)"
                      ws unit (name (:want a)) (:n a) (:next-at a) (:reason a)])
    (jdbc/execute! c ["DELETE FROM attempts WHERE ws = ? AND unit = ?" ws unit])))

;; ── review-claim leases, control's ─────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :map]]} lease
  "The lease of stream `ws`'s held review claim as control keeps it, {:loop :until}, or nil."
  [store ws]
  (get-in @(:db store) [:leases (current-key ws)]))

(defn ^{:malli/schema [:=> [:cat :map] [:map-of :string :map]]} leases
  "Every held review claim's lease as control keeps it, by stream."
  [store]
  (:leases @(:db store)))

;; ── reads ────────────────────────────────────────────────────────────────────

(defn- project-of
  "The project a stream key names: what precedes its first slash, or nil."
  [ws]
  (let [i (.indexOf ^String ws "/")] (when (pos? i) (subs ws 0 i))))

(defn- summary-of [store ws]
  (let [db @(:db store)
        stamp (get-in db [:stamps ws])
        [s sm] (get @(:summaries store) ws)]
    (if (and sm (= s stamp))
      sm
      (let [sm (d/summary (get-in db [:states ws]))]
        (swap! (:summaries store) assoc ws [stamp sm])
        sm))))

(defn- of-project [store project]
  (filter #(= project (project-of %)) (sort (keys (:states @(:db store))))))

(defn- answer-of [store key]
  ;; control's one connection is shared with the threads that keep attempts: never used by two at once
  (locking (:lock store)
    (some-> (:control store) (jdbc/execute-one! ["SELECT outcome, pos FROM answers WHERE key = ?" key]
                               {:builder-fn rs/as-unqualified-lower-maps}))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :any]]} command-outcome
  "The outcome a command with `key` was answered with — its refusal, or the events its facts fold
   to — or nil if no such command committed."
  [store key]
  (or (some-> (answer-of store key) :outcome edn/read-string)
      (when-let [tx (mlog/position-of (:log store) :tx-meta [key])]
        (let [{:keys [changes]} (first (mlog/read-from (:log store) (dec tx) {:limit 1}))]
          (binding [fold/*fetch* (fetcher store)]
            {:events (vec (mapcat (fn [{:keys [rel row]}] (when (not= :tx-meta rel) (fold/row-events (readable store rel row))))
                                  changes))})))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :int]]} command-position
  "Where the command with `key` landed — its transaction of the log — or nil when it wrote none:
   a refusal, no events, a change only control keeps, or no such command."
  [store key]
  (let [db @(:db store)]
    ;; a position control kept before positions were the log's transactions is no position here
    (or (when-let [p (:pos (answer-of store key))] (when (<= p (:last db)) p))
        (mlog/position-of (:log store) :tx-meta [key]))))

(defn ^{:malli/schema [:=> [:cat :map :string] :map]} state
  "Stream `ws`'s committed state; the empty state for a stream with none."
  [store ws]
  (get-in @(:db store) [:states (current-key ws)] d/empty-state))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :string]]} workstreams
  "The key of every stream with committed state."
  [store]
  (vec (sort (keys (:states @(:db store))))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:map-of :string :map]]} states
  "The committed state of every stream whose key starts with `prefix`, by key."
  [store prefix]
  (into (sorted-map) (filter #(.startsWith ^String (key %) prefix)) (:states @(:db store))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:map-of :string :map]]} summaries
  "The summary (`nido.core.domain/summary`) of every stream of `project`, by key."
  [store project]
  (into {} (map (fn [ws] [ws (summary-of store ws)])) (of-project store project)))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :int]]} stamp
  "The position of stream `ws`'s last commit — moving whenever its state does — or nil when it has
   none."
  [store ws]
  (get-in @(:db store) [:stamps (current-key ws)]))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :int]]} prefix-stamp
  "The newest stamp of the streams whose key starts with `prefix` — a value that moves whenever any
   of them does, records included — or nil when none is held."
  [store prefix]
  (reduce-kv (fn [m k s] (if (and (.startsWith ^String k prefix) (or (nil? m) (> s m))) s m))
             nil (:stamps @(:db store))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:map-of :string :int]]} stamps
  "Every stream of `project`'s stamp, by key, so a reader that keeps states re-reads only those
   that moved."
  [store project]
  (let [st (:stamps @(:db store))]
    (into {} (map (fn [ws] [ws (get st ws)])) (of-project store project))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:map-of :string :map]]} asking
  "The committed state of every stream of `project` a person owes a move now
   (`domain/asks-the-person?`), by key."
  [store project]
  (let [sts (:states @(:db store))]
    (into (sorted-map) (keep (fn [ws] (when (:asking? (summary-of store ws)) [ws (get sts ws)])))
          (of-project store project))))

(defn ^{:malli/schema [:=> [:cat :map :string [:sequential :int]] [:map-of :int :string]]} entry-contents
  "The content of each entry of workstream `ws` named in `seqs`, by seq, its paths resolved under
   the store's home; a seq the ledger does not hold is left out."
  [store ws seqs]
  (let [es (get-in @(:db store) [:entries (current-key ws)])
        fetch (fetcher store)]
    (into {} (keep (fn [n] (when-let [dig (get es n)] [n (fetch dig)]))) (distinct seqs))))

(defn ^{:malli/schema [:=> [:cat :map :string :map] :map]} project-states
  "Every workstream of `project`: {:states {key state}}, and with `:summaries? true` {:summaries
   {key summary}} beside it. With `:open? true` only those whose summary is neither closed nor
   discarded. With `:newest-of [kind …]`, {:contents {key {seq content}}}: the content of each
   returned workstream's newest ledger entry of one of those kinds."
  [store project {:keys [open? summaries? newest-of]}]
  (let [kinds (set newest-of)
        sts (:states @(:db store))
        rows (into [] (keep (fn [ws] (let [sm (summary-of store ws)]
                                       (when-not (and open? (or (:closed? sm) (:discarded? sm)))
                                         [ws (get sts ws) sm]))))
                   (of-project store project))]
    (cond-> {:states (into {} (map (fn [[ws st]] [ws st])) rows)}
      summaries?  (assoc :summaries (into {} (map (fn [[ws _ sm]] [ws sm])) rows))
      (seq kinds) (assoc :contents
                         (into {} (keep (fn [[ws st]]
                                          (when-let [row (last (filter #(kinds (:kind %)) (:ledger st)))]
                                            (let [c (entry-contents store ws [(:seq row)])]
                                              (when (seq c) [ws c])))))
                               rows)))))

(defn- kind-name [k] (str (symbol k)))

(defn- read-records [store ws recs {:keys [from to kinds]}]
  (let [ks (some->> (seq kinds) (map kind-name) set)
        fetch (fetcher store)]
    (into [] (keep (fn [[n {:keys [kind body]}]]
                     (when (and (<= (or from 0) n (or to Long/MAX_VALUE))
                                (or (nil? ks) (ks (kind-name kind))))
                       (assoc (fetch body) :seq n))))
          recs)))

(defn ^{:malli/schema [:=> [:cat :map :string [:? :map]] [:vector :map]]} records
  "The records of stream `ws` by seq, oldest first, each with its `:seq`; with `:from` and `:to`
   only those whose seq lies in [from, to], and with `:kinds` only those of those kinds."
  ([store ws] (records store ws {}))
  ([store ws opts]
   (let [ws (current-key ws)]
     (read-records store ws (get-in @(:db store) [:records ws]) opts))))

(defn ^{:malli/schema [:=> [:cat :map :string [:? :map]] [:map-of :string [:vector :map]]]} prefix-records
  "The records of every stream whose key starts with `prefix`, by key, as `records` reads one;
   `:kinds` keeps only those of those kinds."
  ([store prefix] (prefix-records store prefix {}))
  ([store prefix {:keys [kinds]}]
   (into {} (keep (fn [[ws recs]]
                    (when (.startsWith ^String ws prefix)
                      (let [rs (read-records store ws recs {:kinds kinds})] (when (seq rs) [ws rs])))))
         (:records @(:db store)))))

(defn ^{:malli/schema [:=> [:cat :map :int] [:sequential :map]]} changed-since
  "Every stream whose last commit is after position `pos`, each {:ws :pos :state} at its last
   commit, in commit order."
  [store pos]
  (let [{:keys [stamps states]} @(:db store)]
    (->> stamps
         (keep (fn [[ws p]] (when (> p pos) {:ws ws :pos p :state (get states ws)})))
         (sort-by (juxt :pos :ws))
         vec)))

(defn ^{:malli/schema [:=> [:cat :map] :int]} position
  "The position of the last commit: its transaction of the log, 0 before any."
  [store]
  (:last @(:db store)))

(defn ^{:malli/schema [:=> [:cat :map :int :int [:? [:maybe :string]]] [:vector :map]]} accounting
  "Every AccountingRow whose Job or Session ended in [from, to) — of streams whose key starts with
   `prefix` where one is given — oldest first, each the row with :ws, its stream's key, and
   :ended-at."
  ([store from to] (accounting store from to nil))
  ([store from to prefix]
   (let [{:keys [pending kept]} @(:db store)
         read (fn [{:keys [ws ref type ended_at row]}]
                [[ws ref] {:ws ws :ref ref :type type :ended-at ended_at
                           :row (clutch/resolve-home-refs (:home store) (edn/read-string row) (:rehome store))}])
         sql (fn [c q & args]
               (into {} (map read) (jdbc/execute! c (into [q] args) {:builder-fn rs/as-unqualified-lower-maps})))
         ;; a prefix is read by the database, so a stream's rows are the only ones decoded
         in-range (str "SELECT ws, ref, type, ended_at, row FROM accounting WHERE ended_at >= ? AND ended_at < ?"
                       (when prefix " AND substr(ws, 1, ?) = ?"))
         in-prefix? (fn [ws] (or (nil? prefix) (.startsWith ^String ws prefix)))
         ;; control's rows and the position they are held through, read in one snapshot; what is
         ;; pending past that position laid over them, with the rows it amends
         [held through]
         (locking (:read-lock store)
           (let [^Connection control (:accounting-reads store)]
             (if (and control (has-table? control "accounting"))
               (jdbc/with-transaction [c control]
                 (let [through (or (accounted-through c) 0)
                       pend (subseq pending > through)
                       touched (distinct (for [[_ wes] pend [ws e] wes
                                               :when (and (= :job-metered (:event e)) (in-prefix? ws))]
                                           [ws (:job e)]))]
                   [(merge (apply sql c in-range from to (when prefix [(count prefix) prefix]))
                           (into {} (mapcat (fn [[ws ref]] (sql c "SELECT ws, ref, type, ended_at, row FROM accounting WHERE ws = ? AND ref = ?" ws ref)))
                                 touched))
                    through]))
               [{} 0])))
         rows (reduce (fn [acct [tx wes]] (reduce (fn [a [ws e]] (account a ws tx e)) acct wes))
                      (merge kept held)
                      (subseq pending > through))]
     (->> (vals rows)
          (filter (fn [{:keys [ws ended-at]}] (and (<= from ended-at) (< ended-at to) (in-prefix? ws))))
          (sort-by (juxt :ended-at :ws :ref))
          (mapv (fn [{:keys [ws ended-at row]}] (assoc row :ws ws :ended-at ended-at)))))))

(defn ^{:malli/schema [:=> [:cat :map :string :string] :boolean]} job-recorded?
  "Whether stream `ws` has an AccountingRow of a Job by id `job`: one it opened, which ended —
   held still, or settled and retired since."
  [store ws job]
  (let [ws (current-key ws)
        {:keys [pending kept]} @(:db store)]
    (boolean
     (or (contains? kept [ws job])
         (some (fn [[_ wes]] (some (fn [[w e]] (and (= ws w) (= :job-accounted (:event e)) (= job (:job e)))) wes))
               pending)
         (when-let [^Connection c (:accounting-reads store)]
           (locking (:read-lock store)
             (and (has-table? c "accounting")
                  (some? (jdbc/execute-one! c ["SELECT 1 FROM accounting WHERE ws = ? AND ref = ?" ws job])))))))))

(defn- live? [st]
  (or (some #(#{:running :asked :resolved} (:status %)) (vals (:jobs st)))
      (some #(= :open (:status %)) (vals (:units st)))))

(defn ^{:malli/schema [:=> [:cat :map :int :int] [:vector :map]]} enclosures
  "Every Enclosure an Attempt recorded whose Job is live now or ended in [from, to), each as
   {:enclosure id :ws its stream's key :job :type :owners [:ended-at]} — :ended-at absent while its
   Job runs. Ended ones are read from the AccountingRows, live ones from the states of the streams
   with a Job running, asked or resolved."
  [store from to]
  (let [ended (for [{:keys [job type owners ws ended-at] :as r} (accounting store from to)
                    :when job
                    enc (:enclosures r)]
                {:enclosure enc :ws ws :job job :type type :owners owners :ended-at ended-at})
        live (for [[ws st] (sort-by key (:states @(:db store)))
                   :when (some #(#{:running :asked :resolved} (:status %)) (vals (:jobs st)))
                   e (d/live-enclosures ws st)]
               e)]
    (vec (concat ended live))))

(defn ^{:malli/schema [:=> [:cat :map] [:map-of :string :map]]} live-states
  "{ws {:state :pos}} for every stream with a Job open — running, asked or resolved — or a unit
   open: the streams the dispatcher's catalogue is counted over."
  [store]
  (let [{:keys [states stamps]} @(:db store)]
    (into {} (keep (fn [[ws st]] (when (live? st) [ws {:state st :pos (get stamps ws)}]))) states)))

(defn ^{:malli/schema [:=> [:cat :map :map [:sequential :string]] :map]} move-workstreams!
  "Refused: a project group's streams are not carried between logs yet."
  [_from _to projects]
  (throw (ex-info "moving workstreams between clutches is not carried onto the core's log yet"
                  {:refused :split-not-on-murmur :projects (vec projects)})))

;; ── carried to another machine ──────────────────────────────────────────────

(defn- relocated-db!
  "Run `body` (fn [conn]) on the SQLite database at `path`, where it exists, in one transaction,
   folding its write-ahead log back in afterwards."
  [path body]
  (when (.exists (io/file (str path)))
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname (str path)})]
      (.setAutoCommit c false)
      (body c)
      (.commit c)
      (jdbc/execute! c ["PRAGMA wal_checkpoint(TRUNCATE)"]))))

(defn ^{:malli/schema [:=> [:cat :string [:map-of :string :string]] :map]} relocate!
  "Rewrite, in the stopped store under core directory `dir`, every path `moves` relocates
   ({old directory → new directory}, through `clutch/relocator`): each change of the log whose key
   or row names one — written again in the log's canonical serialization, so a relocated key is
   still the one key it names — and every text column of what control keeps. What a clutch carried
   to another machine needs: the home's own files are named home-relatively and move with it,
   while a project's checkout or worktrees, or a home of the source machine named before records
   named them so, are absolute. Blobs are kept as written, since their content names them: the
   moves are composed into `relocated-file` beside the log instead — each earlier move's target
   relocated by these, then these added — and a blob is relocated as the store reads it. Answers
   {database {table rows-rewritten}}."
  [dir moves]
  (let [r     (clutch/relocator moves)
        f     (io/file (str dir) relocated-file)
        _     (when (.exists (io/file (str dir) "murmur.db"))
                (spit f (pr-str (merge (update-vals (if (.exists f) (edn/read-string (slurp f)) {}) r) moves))))
        ks    (clutch/written-forms moves)
        lower {:builder-fn rs/as-unqualified-lower-maps}
        fix   (fn [s] (when s (let [s' (r s)] (if (= s s') s (mclient/canonical (edn/read-string s'))))))
        out   (atom {})]
    (relocated-db! (str dir "/murmur.db")
      (fn [c]
        (doseq [k ks
                row (jdbc/execute! c ["SELECT pos, idx, k, row FROM murmur_change WHERE instr(k, ?) > 0 OR instr(row, ?) > 0" k k] lower)
                :let [k2 (fix (:k row)) v2 (fix (:row row))]
                :when (or (not= k2 (:k row)) (not= v2 (:row row)))]
          (jdbc/execute! c ["UPDATE murmur_change SET k = ?, row = ? WHERE pos = ? AND idx = ?" k2 v2 (:pos row) (:idx row)])
          (swap! out update-in ["murmur.db" "murmur_change"] (fnil inc 0)))))
    (relocated-db! (str dir "/control.db")
      (fn [c]
        (doseq [t   (map :name (jdbc/execute! c ["SELECT name FROM sqlite_master WHERE type = 'table'"] lower))
                col (map :name (jdbc/execute! c [(str "SELECT name FROM pragma_table_info('" t "') WHERE type = 'TEXT'")] lower))
                k   ks
                row (jdbc/execute! c [(str "SELECT rowid AS id, " col " AS v FROM " t " WHERE instr(" col ", ?) > 0") k] lower)
                :let [v2 (r (:v row))]
                :when (not= v2 (:v row))]
          (jdbc/execute! c [(str "UPDATE " t " SET " col " = ? WHERE rowid = ?") v2 (:id row)])
          (swap! out update-in ["control.db" t] (fnil inc 0)))))
    @out))
