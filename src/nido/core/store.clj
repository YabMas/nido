(ns nido.core.store
  "Where committed state lives: the clutch's Murmur log (`murmur.db`) and its blob store (`blobs/`)
   beside the path the core names its store by (`<home>/core/core.db`), and what control keeps
   (`control.db`). HIDES the log's layout, the states read from it, and the control overlay.

   The log is the one truth. Every committed command is one transaction of facts, translated from
   the events `step` answered by `nido.core.facts` — the translation the migration wrote history
   with — with a `:tx-meta` row naming the command's key, its stream and when it committed. A
   stream's state is its facts folded in order (`nido.core.fold`): every stream's accumulator is
   held in memory, replayed from the log when the store opens, and moved forward by each commit
   from the facts it wrote. So the state the writer decides the next command on is the state a
   replay of the log gives, item ids and all, never the one `step` folded for itself.

   What control keeps and the log does not — a unit's open provision attempt, a review claim's
   renewed lease, a Job's waiting mark, the intake host's running sources — is an overlay per
   stream, kept in `control.db` and laid over the folded state: taken from `step`'s state after
   each command, as the writer commits it. Losing it loses those marks and nothing else. A
   refusal is kept there too, by command key, so a refused key repeated is answered as it was.

   What a reader asks beyond a state is read from the facts: an entry's content and a record's
   body from the blobs their rows name, AccountingRows as each transaction's end folds them by
   `step`'s own rule (`fold/finish`). Paths are read under the home the store lies in: a `:path`
   attribute through the vocabulary's resolver, a path inside a value through
   `clutch/resolve-home-refs`; written, a value names its home's files home-relatively
   (`clutch/home-refs`) and a `:path` keeps them relative.

   A store whose `core.db` holds history its log does not — no migration run, or one that did not
   reach its end — is refused when opened, naming the migration; a home with no `core.db` starts
   an empty log.

   Positions. Each commit is given the next position of the store's publication counter, floored
   by the clock (microseconds since the epoch) and by the last one control kept, so a store opened
   again never gives one it gave before. A stream's stamp is the position of its last commit, and every stream is stamped when
   the store opens: what changed since a position is what was committed after it, or every
   stream when the position predates this opening."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [nido.core.domain :as d]
            [nido.core.facts :as facts]
            [nido.core.fold :as fold]
            [nido.core.job :as job]
            [nido.core.legacy-store :as legacy]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.vocab :as mvocab]
            [nido.platform.clutch :as clutch])
  (:import (java.sql Connection)))

;; The on-disk format this release writes, read from the source by `nido.core.release` to tell
;; whether an upgrade could be rolled back: 2 is the Murmur log, which nothing converts back to a
;; `core.db` — an upgrade onto it from a release before is refused, and made by hand.
(def format-version 2)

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

;; ── the control overlay ──────────────────────────────────────────────────────

(defn- control-of
  "What control keeps of state `st`: each unit's open provision attempt, the review claim's lease,
   each Job's waiting mark, and the running sources — nil keys left out."
  [st]
  (let [attempts (into {} (keep (fn [[u x]] (when-let [a (get-in x [:session :attempt])] [u a]))) (:units st))
        waiting (into {} (keep (fn [[j t]] (when (contains? t :waiting-memory) [j (:waiting-memory t)]))) (:jobs st))
        lease (get-in st [:review-claim :lease-until])]
    (cond-> {}
      (seq attempts) (assoc :attempts attempts)
      (some? lease) (assoc :lease-until lease)
      (seq waiting) (assoc :waiting waiting)
      (contains? st :running-sources) (assoc :running-sources (:running-sources st)))))

(defn- overlaid
  "Folded state `st` with control's overlay `ov` laid over it."
  [st {:keys [attempts lease-until waiting] :as ov}]
  (cond-> st
    attempts (update :units (fn [us] (reduce-kv (fn [us u a] (if (contains? us u) (assoc-in us [u :session :attempt] a) us))
                                                us attempts)))
    (and (some? lease-until) (:review-claim st)) (assoc-in [:review-claim :lease-until] lease-until)
    waiting (update :jobs (fn [js] (reduce-kv (fn [js j w] (if (contains? js j) (assoc-in js [j :waiting-memory] w) js))
                                              js waiting)))
    (contains? ov :running-sources) (assoc :running-sources (:running-sources ov))))

(def ^:private control-schema
  [;; `cmd` names the command whose log transaction this overlay is written ahead of, and `prev`
   ;; the overlay before it: read as `prev` while the log holds no such command
   "CREATE TABLE IF NOT EXISTS overlay(ws TEXT PRIMARY KEY, data TEXT NOT NULL, prev TEXT, cmd TEXT)"
   ;; every command answered without a transaction of the log: refused (no position), yielding
   ;; nothing, or changing only what control keeps
   "CREATE TABLE IF NOT EXISTS answers(key TEXT PRIMARY KEY, ws TEXT NOT NULL, outcome TEXT NOT NULL, pos INTEGER)"
   "CREATE TABLE IF NOT EXISTS positions(id INTEGER PRIMARY KEY CHECK (id = 1), last INTEGER NOT NULL)"
   ;; what control took from the migration's files, once each
   "CREATE TABLE IF NOT EXISTS seeded(what TEXT PRIMARY KEY)"])

(defn- seed-answers!
  "Take into control, once for each file the migration writes, the answers it carried (`answers.edn`): each command the
   old store answered without a transaction the log keeps, kept where neither the log
   (`committed?`) nor control holds an answer of its own for its key."
  [^Connection c ^java.io.File dir committed?]
  (let [f (io/file dir "answers.edn")
        ;; each file the migration writes is taken once: a later run writes another
        what (str "answers:" (.lastModified f) ":" (.length f))]
    (when (and (.exists f) (not (jdbc/execute-one! c ["SELECT 1 FROM seeded WHERE what = ?" what])))
      (jdbc/with-transaction [t c]
        (doseq [{:keys [key ws outcome]} (edn/read-string (slurp f)) :when (not (committed? key))]
          (jdbc/execute! t ["INSERT OR IGNORE INTO answers(key, ws, outcome, pos) VALUES (?,?,?,NULL)" key ws (pr-str outcome)]))
        (jdbc/execute! t ["INSERT INTO seeded(what) VALUES (?)" what])))))

(defn- last-given
  "The last position a commit was given, as control keeps it; 0 with none kept."
  [^Connection c]
  (or (when c (:last (jdbc/execute-one! c ["SELECT last FROM positions WHERE id = 1"] {:builder-fn rs/as-unqualified-lower-maps})))
      0))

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

(defn- read-overlays
  "Each stream's overlay as control keeps it, by key: the one written ahead of a log transaction
   that `applied?` (a command key) says the log does not hold read as the one before it."
  [^Connection c applied?]
  (into {} (keep (fn [{:keys [ws data prev cmd]}]
                   (let [ov (if (or (nil? cmd) (applied? cmd)) data prev)]
                     (when-let [ov (some-> ov edn/read-string not-empty)] [ws ov]))))
        (when c (jdbc/execute! c ["SELECT ws, data, prev, cmd FROM overlay"] {:builder-fn rs/as-unqualified-lower-maps}))))

(defn- seed-claims
  "The overlay `control.edn` — what the migration wrote of each review claim still taken — gives a
   control store that holds none: each claim's lease."
  [^java.io.File dir]
  (let [f (io/file dir "control.edn")]
    (when (.exists f)
      (into {} (keep (fn [[ws c]] (when-let [l (:lease-until c)] [ws {:lease-until l}])))
            (:review-claims (edn/read-string (slurp f)))))))

;; ── reading the log ──────────────────────────────────────────────────────────

(defn- readable
  "Row `row` of `rel` as the fold reads it: its paths resolved under the store's home."
  [{:keys [vocab home rehome]} rel row]
  (clutch/resolve-home-refs home (mvocab/resolve-paths vocab rel row {:home home}) rehome))

(defn- fetcher
  "How the store reads a blob's value: whole, its paths resolved under its home."
  [{:keys [blobs home rehome]}]
  (fn [dig]
    (clutch/resolve-home-refs home (vocab/blob-value (or (blob/fetch blobs dig)
                                                         (throw (ex-info "a blob the log names is not held" {:digest dig}))))
                              rehome)))

(defn- account
  "AccountingRows `acct` with event `e` of stream `ws`'s transaction `tx` applied, as the old store
   kept them: a Job's row under its id, a Session's down under its transaction, an operator day
   under its day, a :job-metered amending its Job's row; the first row under a ref stands."
  [acct ws tx e]
  (if (= :job-metered (:event e))
    (if (contains? acct [ws (:job e)]) (update-in acct [[ws (:job e)] :row] job/metered-row e) acct)
    (if-let [ref (case (:event e)
                   :job-accounted          (:job e)
                   :session-accounted      (str "down/" tx)
                   :operator-day-accounted (str "day/" (:day e))
                   nil)]
      (if (contains? acct [ws ref])
        acct
        (assoc acct [ws ref] {:ws ws :ref ref :type (name (get-in e [:row :type]))
                              :ended-at (or (:at e) (:ended-at e) 0) :row (:row e)}))
      acct)))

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
   accumulator and state (under overlay `ov`), its entries', records' and AccountingRows' indexes,
   the want each unit's last written provision outcome answered, and the command its :tx-meta
   names."
  [db store tx changes ov]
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
        (assoc-in [:states ws] (overlaid (:state acc) ov))
        (update-in [:entries ws] (fnil into {}) (for [{:keys [rel row]} rows :when (= :ledger-entry rel)]
                                                  [(:seq row) (:content row)]))
        (update-in [:records ws] (fnil into (sorted-map)) (for [{:keys [rel row]} rows :when (= :record rel)]
                                                            [(:seq row) {:kind (:kind row) :body (:body row)}]))
        (update :accounting #(reduce (fn [a e] (account a ws tx e)) % (concat events accounted)))
        (update-in [:wants ws] merge (into {} (for [{:keys [rel row]} rows :when (= :session-outcome rel)]
                                                [(:unit row) (:want row)])))
        (cond-> meta (assoc-in [:cmds (:cmd meta)] {:tx tx :ws ws}))
        (cond-> (:src-pos meta) (update :src-pos max (:src-pos meta)))
        (assoc :last tx))))

(defn- replay
  "Every transaction of the log folded, from the AccountingRows `kept` — what the old store kept,
   which later transactions may amend — with no overlay laid on."
  [store kept]
  (binding [fold/*fetch* (fetcher store)]
    (reduce (fn [db {:keys [pos changes]}] (fold-tx db store pos changes nil))
            {:accs {} :states {} :entries {} :records {} :accounting (or kept {}) :cmds {} :wants {}
             :last 0 :src-pos 0}
            (mlog/read-from (:log store) 0))))

(defn- now-pos [] (* 1000 (System/currentTimeMillis)))

(defn- refuse-unmigrated!
  "Refuse a store whose `core.db` at `path` holds history its log does not: positions past `src-pos`,
   the last the log's migration read, or a migration recorded as not finished — or never run."
  [path ^java.io.File dir src-pos]
  (let [run (let [f (io/file dir "migrate.edn")] (when (.exists f) (edn/read-string (slurp f))))
        src-pos (max src-pos (:src-pos run 0))]
    (when (and (nil? run) (.exists (io/file (str path))))
      (throw (ex-info (str "the core store at " path " was never carried onto its log: run bb nido:core:migrate, then start the core again")
                      {:refused :unmigrated :store (str path)})))
    (when (and run (not (:finished? run)))
      (throw (ex-info (str "the migration of the core store at " path " did not finish: run bb nido:core:migrate :fresh true")
                      {:refused :unmigrated :store (str path)})))
    (when (.exists (io/file (str path)))
      (let [r (legacy/open-reader (str path))
            pos (try (legacy/position r) (finally (legacy/close r)))]
        (when (> pos src-pos)
          (throw (ex-info (str "the core store at " path " holds history its log does not (to position " pos
                               ", the log to " src-pos "): run bb nido:core:migrate, then start the core again")
                          {:refused :unmigrated :store (str path) :store-position pos :migrated-to src-pos})))))))

(defn- open* [path read-only?]
  (let [dir (dir-of path)
        home (home-of path)
        ;; a store never migrated is refused before anything is made beside it, so the migration
        ;; finds its target as it left it
        _ (when-not (.exists (io/file dir "migrate.edn")) (refuse-unmigrated! path dir 0))
        _ (when-not read-only? (.mkdirs dir))
        _ (when (and read-only? (not (.exists (io/file dir "murmur.db"))))
            (throw (ex-info (str "no core store at " path ": the core has never run here")
                            {:refused :no-store :store (str path)})))
        v (vocabulary)
        blobs (blob/directory (str dir "/blobs") {:root home})
        log (mlog/open (str dir "/murmur.db") v (cond-> {:blobs blobs} read-only? (assoc :read-only true)))
        conn (try (control-conn dir read-only?) (catch Throwable t (mlog/close! log) (throw t)))]
    (try
      (let [store {:path (str path) :home home :dir dir :vocab v :blobs blobs :log log :control conn
                   :rehome (clutch/rehomer) :read-only read-only? :lock (Object.)}
            db (replay store (kept-accounting dir home (:rehome store)))
            _ (refuse-unmigrated! path dir (:src-pos db))
            stored (read-overlays conn #(contains? (:cmds db) %))
            ovs (merge (when (empty? stored) (seed-claims dir)) stored)
            ;; each overlay laid over its stream's fold; a stream control alone holds — the
            ;; sources stream — read as its overlay
            db (reduce-kv (fn [db ws ov]
                            (assoc-in db [:states ws] (overlaid (or (get-in db [:accs ws :state]) d/empty-state) ov)))
                          db ovs)
            ;; after every position given before, by the clock or, opened again within a moment,
            ;; by what control kept
            p (max (now-pos) (inc (last-given conn)))]
        (when-not read-only? (seed-answers! conn dir #(contains? (:cmds db) %)))
        (when (and (empty? stored) (seq ovs) (not read-only?))
          (doseq [[ws ov] ovs]
            (jdbc/execute! conn ["INSERT OR REPLACE INTO overlay(ws, data) VALUES (?,?)" ws (pr-str ov)])))
        (assoc store :db (atom (assoc db :ovs ovs :p p :stamps (zipmap (keys (:states db)) (repeat p))))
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

(defn ^{:malli/schema [:=> [:cat :map] :nil]} close
  "Close a store opened by `open` or `open-reader`."
  [store]
  (try (some-> ^Connection (:control store) .close)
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

(defn- next-pos [db] (max (inc (:p db)) (now-pos)))

(defn- in-control!
  "Run `f` with control's connection in one transaction of its own."
  [^Connection control f]
  (jdbc/with-transaction [c control] (f c)))

(defn- answered!
  "Keep command `key`'s answer — it wrote no transaction of the log — with the position it was
   given, nil for one that changed nothing."
  [c key ws outcome pos]
  (jdbc/execute! c ["INSERT OR REPLACE INTO answers(key, ws, outcome, pos) VALUES (?,?,?,?)" key ws (pr-str outcome) pos]))

(defn- overlay! [c ws ov prev cmd]
  (if (or (seq ov) cmd)
    (jdbc/execute! c ["INSERT OR REPLACE INTO overlay(ws, data, prev, cmd) VALUES (?,?,?,?)"
                      ws (pr-str (or ov {})) (some-> prev pr-str) cmd])
    (jdbc/execute! c ["DELETE FROM overlay WHERE ws = ?" ws])))

(defn- given! [c p] (jdbc/execute! c ["INSERT OR REPLACE INTO positions(id, last) VALUES (1, ?)" p]))

(defn- commit-one!
  ;; Control is written first, in one transaction of its own: an overlay written ahead of the log
  ;; transaction it belongs to names that transaction's command and keeps the one before it, so a
  ;; log append that never happened leaves control read as it was. The in-memory store moves only
  ;; once everything is durable.
  [{:keys [home blobs log ^Connection control db] :as store} {:keys [key ws events outcome state]}]
  (let [ws (legacy/current-key ws)
        cur @db
        old (get-in cur [:ovs ws])
        publish! (fn [db' ov p]
                   (reset! db (-> db' (assoc :p p) (assoc-in [:stamps ws] p) (assoc-in [:ovs ws] ov)))
                   p)]
    (cond
      (:refused outcome)
      (do (in-control! control #(answered! % key ws outcome nil)) nil)

      (empty? events)
      (do (in-control! control #(answered! % key ws outcome nil)) nil)

      :else
      (let [st (get-in cur [:states ws] d/empty-state)
            tx (inc (:last cur))
            put (fn [v] (blob/put! blobs (vocab/blob-bytes (clutch/home-refs home v))))
            {:keys [rows]} (binding [facts/*home* {:home home :rehome identity}]
                             (facts/translate {:states {ws st} :wants {ws (get-in cur [:wants ws])}
                                               :known (constantly true)}
                                              ws tx (vec events) put))
            ov (not-empty (control-of (or state st)))
            p (next-pos cur)]
        (if (empty? rows)
          ;; nothing but what control keeps changed
          (do (in-control! control (fn [c] (given! c p) (overlay! c ws ov nil nil) (answered! c key ws outcome p)))
              (publish! (assoc-in cur [:states ws] (overlaid (or (get-in cur [:accs ws :state]) d/empty-state) ov)) ov p))
          (let [changes (conj (vec (map-indexed (fn [i [rel row]]
                                                  {:op :assert :rel rel :key [ws tx i]
                                                   :row (assoc (encoded home row) :ws ws :tx tx :i i :f rel)})
                                                rows))
                              {:op :assert :rel :tx-meta :key [key]
                               :row {:cmd key :tx tx :ws ws :at (System/currentTimeMillis)}})
                db' (binding [fold/*fetch* (fetcher store)] (fold-tx cur store tx changes ov))]
            (when-let [v (seq (filter (comp constrained :violation) (d/violations (get-in db' [:states ws]))))]
              (throw (ex-info "commit breaks a store constraint" {:violations (vec v)})))
            (in-control! control (fn [c] (given! c p) (overlay! c ws ov old key)))
            (let [r (try (mlog/append! log changes) (catch Throwable t {:thrown t}))]
              (when-not (= tx (:ok r))
                ;; put control back as it was; were this lost too, the overlay names a command the
                ;; log does not hold, and is read as the one before it
                (try (in-control! control #(overlay! % ws old nil nil)) (catch Throwable _))
                (cond (:thrown r) (throw (:thrown r))
                      (:failed r) (throw (ex-info (str "the log refused command " key ": " (get-in r [:failed :why]))
                                                  {:failed (:failed r) :key key}))
                      :else (throw (ex-info "the log appended at an unexpected position" {:want tx :got r})))))
            (publish! db' ov p)))))))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] [:vector [:maybe :int]]]} commit!
  "Make `batch` durable, entry by entry, and answer each entry's position (nil for one that
   yielded no events, such as a refusal).

   Each entry of `batch` is {:key :ws :events :outcome :state}: a command's key, the stream it was
   decided against, the events it yielded, the outcome to answer a repeat of its key with, and the
   state `step` folded them to — read only for what control keeps. Each entry is one transaction
   of the log, decided against the state the log folds to; an entry whose state breaks an
   invariant the store holds (`constrained`) or that the log refuses writes nothing of itself and
   throws,
   and the entries before it stay committed."
  [store batch]
  (locking (:lock store)
    (mapv #(commit-one! store %) batch)))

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
  (some-> (:control store) (jdbc/execute-one! ["SELECT outcome, pos FROM answers WHERE key = ?" key]
                             {:builder-fn rs/as-unqualified-lower-maps})))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :any]]} command-outcome
  "The outcome a command with `key` was answered with — its refusal, or the events its facts fold
   to — or nil if no such command committed."
  [store key]
  (or (some-> (answer-of store key) :outcome edn/read-string)
      (when-let [{:keys [tx]} (get-in @(:db store) [:cmds key])]
        (let [{:keys [changes]} (first (mlog/read-from (:log store) (dec tx) {:limit 1}))]
          (binding [fold/*fetch* (fetcher store)]
            {:events (vec (mapcat (fn [{:keys [rel row]}] (when (not= :tx-meta rel) (fold/row-events (readable store rel row))))
                                  changes))})))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :int]]} command-position
  "Where the command with `key` landed — the position control kept for a change only control
   keeps, else its stream's stamp — or nil when it changed nothing: a refusal, no events, or no
   such command."
  [store key]
  (let [db @(:db store)]
    (or (:pos (answer-of store key))
        (when-let [{:keys [ws]} (get-in db [:cmds key])] (get-in db [:stamps ws])))))

(defn ^{:malli/schema [:=> [:cat :map :string] :map]} state
  "Stream `ws`'s committed state; the empty state for a stream with none."
  [store ws]
  (get-in @(:db store) [:states (legacy/current-key ws)] d/empty-state))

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
  (get-in @(:db store) [:stamps (legacy/current-key ws)]))

(defn ^{:malli/schema [:=> [:cat :map :string] [:map-of :string :int]]} stamps
  "Every stream of `project`'s stamp, by key, so a reader that keeps states re-reads only those
   that moved."
  [store project]
  (let [st (:stamps @(:db store))]
    (into {} (map (fn [ws] [ws (get st ws)])) (of-project store project))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:map-of :string :map]]} asking
  "The committed state of every stream of `project` a person owes a move now — an open ask on a
   workstream that is not closed — by key."
  [store project]
  (let [sts (:states @(:db store))]
    (into (sorted-map) (keep (fn [ws] (when (:asking? (summary-of store ws)) [ws (get sts ws)])))
          (of-project store project))))

(defn ^{:malli/schema [:=> [:cat :map :string [:sequential :int]] [:map-of :int :string]]} entry-contents
  "The content of each entry of workstream `ws` named in `seqs`, by seq, its paths resolved under
   the store's home; a seq the ledger does not hold is left out."
  [store ws seqs]
  (let [es (get-in @(:db store) [:entries (legacy/current-key ws)])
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
   (let [ws (legacy/current-key ws)]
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
  "The position of the last commit — or of the store's opening, before any."
  [store]
  (:p @(:db store)))

(defn ^{:malli/schema [:=> [:cat :map :int :int [:? [:maybe :string]]] [:vector :map]]} accounting
  "Every AccountingRow whose Job or Session ended in [from, to) — of streams whose key starts with
   `prefix` where one is given — oldest first, each the row with :ws, its stream's key, and
   :ended-at."
  ([store from to] (accounting store from to nil))
  ([store from to prefix]
   (->> (vals (:accounting @(:db store)))
        (filter (fn [{:keys [ws ended-at]}] (and (<= from ended-at) (< ended-at to)
                                                 (or (nil? prefix) (.startsWith ^String ws prefix)))))
        (sort-by (juxt :ended-at :ws :ref))
        (mapv (fn [{:keys [ws ended-at row]}] (assoc row :ws ws :ended-at ended-at))))))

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
