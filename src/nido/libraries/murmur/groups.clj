(ns nido.libraries.murmur.groups
  "The per-group store: derived state kept beyond the engine's memory, one row per group.

   HIDES how a group is kept. A SQLite table keyed (relation, group key) holds each group's state as
   printed EDN, with the definition key it was computed under and the key that owns it (the
   admission attribute's value its group key names — nil and false among them — or none); a second table holds what the engine
   keeps of itself beside its groups (its position, which keys it reads, holds unread or has
   evicted). A state is written only if its EDN reads back holding every value as it is held —
   `same-representation?`, the rule every restore relies on — and a batch holding one that does not
   is refused whole, before anything is written. Every write is one transaction: a relation's batch,
   an owner's, or a flush. Never in the log's database: a store is rebuilt from the log when lost."
  (:require [clojure.edn :as edn])
  (:import (java.sql Connection DriverManager ResultSet)
           (java.util Properties)))

(defn ^{:malli/schema [:=> [:cat :any] :string]}
  printed
  "`x` as the EDN the store keeps: no print length, level, metadata or namespace maps."
  [x]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-namespace-maps* false]
    (pr-str x)))

(defn- kind
  "What reading a value's EDN back keeps of its type: a plain map, set, vector or list, or — for a
   sorted collection, a record and every other value — its class."
  [x]
  (cond
    (or (record? x) (sorted? x)) (class x)
    (map? x)    ::map
    (set? x)    ::set
    (vector? x) ::vector
    (list? x)   ::list
    :else       (class x)))

(defn ^{:malli/schema [:=> [:cat :any :any] :boolean]}
  same-representation?
  "Whether `y` holds every value `x` holds as `x` holds it: `=`, and of the same kind, with the
   same metadata and — a decimal — the same scale, at every depth. `=` alone answers true where
   behaviour differs: a sorted map and the plain one it reads back as, a list and a vector, a
   Float and the double it equals, a value and its metadata dropped."
  [x y]
  (and (= (kind x) (kind y))
       (= (meta x) (meta y))
       (cond
         (map? x)        (and (= (count x) (count y))
                              (every? (fn [[k v]] (when-let [e (find y k)]
                                                    (and (same-representation? k (key e))
                                                         (same-representation? v (val e)))))
                                      x))
         (set? x)        (and (= (count x) (count y))
                              (every? #(and (contains? y %) (same-representation? % (get y %))) x))
         (sequential? x) (and (= (count x) (count y)) (every? true? (map same-representation? x y)))
         (decimal? x)    (.equals ^java.math.BigDecimal x y)
         :else           (= x y))))

(defn ^{:malli/schema [:=> [:cat :any :string] :boolean]}
  reads-back?
  "Whether the EDN `s` reads back as `x`, held as `x` holds it."
  [x s]
  (same-representation? x (try (edn/read-string s) (catch Exception _ ::unreadable))))

(defn- exec! [^Connection conn sql]
  (with-open [st (.createStatement conn)] (.execute st sql)))

(defn- snapshot-of
  "The store at `path` as it stands now, to read from while the store itself is written on: a
   connection of its own, inside one read transaction, so every read of it answers this one cut."
  [path]
  (let [conn (DriverManager/getConnection (str "jdbc:sqlite:" path) (Properties.))]
    (try
      (.setAutoCommit conn false)
      ;; a deferred transaction's cut is the one its first read sees
      (with-open [st (.createStatement conn)
                  rs (.executeQuery st "SELECT k FROM murmur_meta LIMIT 1")]
        (.next rs))
      {:conn conn :lock (Object.) :path path}
      (catch Throwable t (.close conn) (throw t)))))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  open-store
  "The store in the SQLite database at `path`, created when absent. Refuses a database holding a
   Murmur log (as `log/open` refuses one holding a store). Its :snapshot, called, answers the store
   as it stands then (`snapshot-of`), for whoever called it to read from and close (`close-store!`)."
  [path]
  (.mkdirs (.getParentFile (.getAbsoluteFile (java.io.File. ^String path))))
  (let [conn (DriverManager/getConnection (str "jdbc:sqlite:" path) (Properties.))]
    (when (with-open [st (.createStatement conn)
                      rs (.executeQuery st "SELECT 1 FROM sqlite_master WHERE name = 'murmur_change'")]
            (.next rs))
      (.close conn)
      (throw (ex-info (str path " holds a Murmur log; derived state is never kept in the log's database")
                      {:murmur/rule :store-in-log})))
    (exec! conn "PRAGMA journal_mode = WAL")
    ;; a store is rebuilt from the log when it is lost: no fsync per batch
    (exec! conn "PRAGMA synchronous = NORMAL")
    (exec! conn (str "CREATE TABLE IF NOT EXISTS murmur_group (rel TEXT NOT NULL, gkey TEXT NOT NULL,"
                     " defkey TEXT NOT NULL, owner TEXT, state TEXT NOT NULL, PRIMARY KEY (rel, gkey))"))
    (exec! conn "CREATE INDEX IF NOT EXISTS murmur_group_owner ON murmur_group (owner)")
    (exec! conn "CREATE TABLE IF NOT EXISTS murmur_meta (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
    {:conn conn :lock (Object.) :path path :snapshot #(snapshot-of path)}))

(defn ^{:malli/schema [:=> [:cat :map] :nil]}
  close-store! [{:keys [^Connection conn]}] (.close conn) nil)

(defn- in-tx [{:keys [^Connection conn lock]} f]
  (locking lock
    (.setAutoCommit conn false)
    (try (let [r (f conn)] (.commit conn) r)
         (catch Throwable t (.rollback conn) (throw t))
         (finally (.setAutoCommit conn true)))))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map] [:sequential :any] [:maybe :map]] :int]}
  write!
  "In one transaction: every entry of `puts` — {:rel :gkey :defkey :owner :state}, with no :owner
   where no key owns it (nil is a key like any other) — written over what its (rel gkey) held, every [rel gkey] of `deletes` removed, and `meta` (a map, or nil)
   kept beside them. Refuses the whole batch, writing nothing, by an ex-info carrying the rule
   :unrepresentable and the relations whose state would come back otherwise. Answers the bytes
   written."
  [g puts deletes meta]
  (let [printed-puts (mapv (fn [e] (assoc e :text (printed (:state e)))) puts)
        bad (vec (distinct (for [{:keys [rel state text]} printed-puts :when (not (reads-back? state text))] rel)))]
    (when (seq bad)
      (throw (ex-info (str "the store refuses state that does not read back as held: " (pr-str bad))
                      {:murmur/rule :unrepresentable :murmur/rels bad})))
    (in-tx g (fn [^Connection conn]
               (with-open [del (.prepareStatement conn "DELETE FROM murmur_group WHERE rel = ? AND gkey = ?")]
                 (doseq [[rel gkey] deletes]
                   (.setString del 1 (printed rel)) (.setString del 2 (printed gkey)) (.executeUpdate del)))
               (with-open [meta-st (.prepareStatement conn "INSERT OR REPLACE INTO murmur_meta (k, v) VALUES (?, ?)")]
                 (doseq [[k v] meta]
                   (.setString meta-st 1 (printed k)) (.setString meta-st 2 (printed v)) (.executeUpdate meta-st)))
               (with-open [put (.prepareStatement
                                conn "INSERT OR REPLACE INTO murmur_group (rel, gkey, defkey, owner, state) VALUES (?,?,?,?,?)")]
                 (reduce (fn [n {:keys [rel gkey defkey owner text] :as e}]
                           (.setString put 1 (printed rel)) (.setString put 2 (printed gkey))
                           (.setString put 3 (str defkey)) (.setString put 4 (when (contains? e :owner) (printed owner)))
                           (.setString put 5 text) (.executeUpdate put)
                           (+ n (count text)))
                         0 printed-puts))))))

(defn ^{:malli/schema [:=> [:cat :map] :nil]}
  clear!
  "Remove every group and everything the engine kept beside them."
  [g]
  (in-tx g (fn [^Connection conn] (exec! conn "DELETE FROM murmur_group") (exec! conn "DELETE FROM murmur_meta")))
  nil)

(defn ^{:malli/schema [:=> [:cat :map :any] :nil]}
  delete-owner!
  "Remove every group the key `owner` owns."
  [g owner]
  (in-tx g (fn [^Connection conn]
             (with-open [st (.prepareStatement conn "DELETE FROM murmur_group WHERE owner = ?")]
               (.setString st 1 (printed owner)) (.executeUpdate st))))
  nil)

(defn- entry [^ResultSet rs parse?]
  (cond-> {:rel (edn/read-string (.getString rs 1)) :gkey (edn/read-string (.getString rs 2))
           :defkey (.getString rs 3)}
    (.getString rs 4) (assoc :owner (edn/read-string (.getString rs 4)))
    parse? (assoc :state (edn/read-string (.getString rs 5)))
    (not parse?) (assoc :state-text (.getString rs 5))))

(defn- query [{:keys [^Connection conn lock]} sql bind parse?]
  (locking lock
    (with-open [st (.prepareStatement conn sql)]
      (bind st)
      (with-open [^ResultSet rs (.executeQuery st)]
        (loop [acc []] (if (.next rs) (recur (conj acc (entry rs parse?))) acc))))))

(def ^:private cols "SELECT rel, gkey, defkey, owner, state FROM murmur_group")

(defn ^{:malli/schema [:=> [:cat :map :any] [:sequential :map]]}
  of-owner
  "Every group the key `owner` owns, its state read back."
  [g owner]
  (query g (str cols " WHERE owner = ?") #(.setString ^java.sql.PreparedStatement % 1 (printed owner)) true))

(defn ^{:malli/schema [:=> [:cat :map :keyword [:? :boolean]] [:sequential :map]]}
  of-rel
  "Every group of `rel` the store holds, its state read back — or, with `parse?` false, still
   printed (:state-text), for a caller that reads its keys and owners alone."
  ([g rel] (of-rel g rel true))
  ([g rel parse?]
   (query g (str cols " WHERE rel = ?") #(.setString ^java.sql.PreparedStatement % 1 (printed rel)) parse?)))

(defn ^{:malli/schema [:=> [:cat :map :any :any] :any]}
  reduce-entries
  "Reduce `f` over every group the store holds, one row at a time, its state still printed
   (:state-text) — a caller keeping few of them parses only those."
  [{:keys [^Connection conn lock]} f init]
  (locking lock
    (with-open [st (.prepareStatement conn cols)
                ^ResultSet rs (.executeQuery st)]
      (loop [acc init] (if (.next rs) (recur (f acc (entry rs false))) acc)))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  meta-of
  "What the engine kept of itself beside its groups at its last write."
  [{:keys [^Connection conn lock]}]
  (locking lock
    (with-open [st (.createStatement conn)
                ^ResultSet rs (.executeQuery st "SELECT k, v FROM murmur_meta")]
      (loop [m {}] (if (.next rs) (recur (assoc m (edn/read-string (.getString rs 1)) (edn/read-string (.getString rs 2)))) m)))))

(defn ^{:malli/schema [:=> [:cat :map :string] :nil]}
  copy-to!
  "Write a consistent copy of the store to a new database at `path` — the store as of its last
   write, which a cold start may read as its own."
  [{:keys [^Connection conn lock]} path]
  (locking lock
    (with-open [st (.prepareStatement conn "VACUUM INTO ?")]
      (.setString st 1 path)
      (.execute st)))
  nil)

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  size
  "How many groups the store holds, and the bytes of their printed states."
  [{:keys [^Connection conn lock]}]
  (locking lock
    (with-open [st (.createStatement conn)
                ^ResultSet rs (.executeQuery st "SELECT COUNT(*), COALESCE(SUM(LENGTH(state)), 0) FROM murmur_group")]
      (.next rs)
      {:groups (.getLong rs 1) :bytes (.getLong rs 2)})))
