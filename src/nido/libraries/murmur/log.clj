(ns nido.libraries.murmur.log
  "The log: transactions of changes to base relations, at strictly increasing positions from 1.

   HIDES where and how transactions are kept. A log is a map of storage capabilities — append a
   transaction at a position, read from a position, ask whether a key of a relation was ever
   asserted and at which position, close — with two implementations: SQLite and memory. In SQLite a transaction is one
   row of `murmur_tx` and its changes rows of `murmur_change`, each change's key and row written as
   EDN in the client's canonical serialization, so keys equal as values are one key in the
   database whatever order their maps and sets were built in and whatever types their numbers are,
   and every value reads back equal to the one written; the writer runs in WAL mode with synchronous=FULL, one database transaction per log
   transaction, so a reader in this process or another JVM sees whole transactions only. The log's
   database holds the log, blobs its rows name (`murmur_blob`, by digest) and nothing derived from
   either; the one index it keeps, on a change's relation and key, is SQLite's own index over those
   rows.

   Appending parses every change against the vocabulary's base declarations: the relation is
   declared, the key has one value per key attribute, every attribute is declared and of its
   declared type, a :blob attribute names a digest the log's blob store holds, and an
   :append-only relation is never retracted nor asserted twice at a key. A change that does not
   parse appends nothing and is answered as the failure naming it. An asserted row is written with
   its key attributes in it, so a row read back is whole."
  (:require [clojure.edn :as edn]
            [nido.libraries.murmur.client :as client])
  (:import (java.sql Connection DriverManager PreparedStatement ResultSet)
           (java.util Properties)))

(def Failure
  "Why a workflow over the log failed: the position, the relation, the rule broken and why."
  [:map {:closed true} [:pos :int] [:rel :keyword] [:rule :keyword] [:why :string]])

(def AppendResult
  "What appending a transaction answers: its position, or the failure naming the change that does
   not parse."
  [:or [:map {:closed true} [:ok :int]]
   [:map {:closed true} [:failed Failure]]])

(def Change
  "One change to a base relation, tagged by :op."
  [:multi {:dispatch :op}
   [:assert [:map {:closed true} [:op [:= :assert]] [:rel :keyword] [:key :any] [:row :map]]]
   [:retract [:map {:closed true} [:op [:= :retract]] [:rel :keyword] [:key :any]]]])

;; ---------------------------------------------------------------------------------------------
;; Parsing a change

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  admitted
  "`x` as the engine may hold it — exactly the value its canonical serialization reads back as,
   which is what SQLite or a snapshot gives back for it — or nil when that serialization does not
   write it faithfully (`client/representable?`: a record at any depth, a NaN, …). So a Float
   becomes the double it is `=` to, a sorted collection the plain one, metadata is dropped, and
   whatever entered the engine has one identity whichever store it went through. Every value a
   caller or a derivation hands the engine — a row the log keeps or a derivation answers, a key
   :touches names, a key explain is asked for, a slice a read or a subscription asks for — is
   taken through this, and refused where it answers nil."
  [x]
  (client/read-back x))

(defn- refuse [rel rule why] (throw (ex-info why {:murmur/rel rel :murmur/rule rule})))

(defn- declared-type-holds? [blobs t v]
  (cond
    (vector? t) (case (first t)
                  :vector (and (vector? v) (every? #(declared-type-holds? blobs (second t) %) v))
                  :set    (and (set? v) (every? #(declared-type-holds? blobs (second t) %) v))
                  :maybe  (or (nil? v) (declared-type-holds? blobs (second t) v)))
    :else (case t
            :string (string? v) :path (string? v) :keyword (keyword? v) :int (int? v) :number (number? v)
            :boolean (boolean? v) :inst (inst? v) :uuid (uuid? v) :map (map? v)
            (:any :ref) true
            :blob (and (string? v) (some? blobs) ((:has? blobs) v)))))

(defn- type-holds?
  "Whether the attribute value `v` is of the declared type `t` and is a value the log can keep:
   one the client's canonical serialization writes faithfully (`client/representable?`), since
   that serialization is the log's identity for keys and its storage for rows — every key and row
   value a change carries is checked here."
  [blobs t v]
  (and (client/representable? v) (declared-type-holds? blobs t v)))

(defn- parse-change
  "The change `c` as the log keeps it — an assert's row holding its key attributes — or throws
   naming the rule it breaks. `held?` says whether a key of an append-only relation is already
   asserted, in the log or earlier in this transaction."
  [vocab blobs held? {:keys [op rel key row] :as c}]
  (let [{key-attrs :key attrs :attrs append-only :append-only :as decl}
        (get-in vocab [:relations rel])]
    (when-not (and (map? c) (#{:assert :retract} op))
      (refuse (if (keyword? rel) rel :log) :shape "a change is a map with an :op of :assert or :retract"))
    (when-not (and decl (:base decl))
      (refuse (if (keyword? rel) rel :log) :unknown-relation (str "no base relation " (pr-str rel) " is declared")))
    (when-not (and (vector? key) (= (count key) (count key-attrs)))
      (refuse rel :key-arity (str rel "'s key is a vector of " (count key-attrs) " values " key-attrs)))
    (doseq [[a v] (map vector key-attrs key)]
      (when-not (type-holds? blobs (get attrs a) v)
        (refuse rel :attr-type (str rel "'s key attribute " a " is not a " (pr-str (get attrs a)) ": " (pr-str v))))
      ;; A key is an identity only where `=` and `hash` agree on it. A NaN equals nothing, itself
      ;; included, and a Float is `=` to the Double of its value yet hashes apart from it, so a key
      ;; holding either would be one key in SQLite and another in memory and the engine's maps.
      (when (some #(or (instance? Float %) (and (double? %) (Double/isNaN %))) (tree-seq coll? seq v))
        (refuse rel :attr-type (str rel "'s key attribute " a " holds a Float or a NaN, which has no one identity: "
                                    (pr-str v)))))
    (when append-only
      (when (= op :retract) (refuse rel :append-only (str rel " is append-only; a retract of " (pr-str key) " is refused")))
      (when (held? rel key) (refuse rel :append-only (str rel " is append-only and already holds " (pr-str key)))))
    (if (= op :retract)
      {:op :retract :rel rel :key (admitted key)}
      (do
        (when-not (map? row) (refuse rel :shape (str "an assert to " rel " carries its row as a map")))
        (doseq [[a v] row]
          (when-not (contains? attrs a)
            (refuse rel :unknown-attr (str rel " declares no attribute " a)))
          (when-not (type-holds? blobs (get attrs a) v)
            (refuse rel (if (= :blob (get attrs a)) :blob-missing :attr-type)
                    (str rel "'s attribute " a " is not a " (pr-str (get attrs a)) " the log can hold: " (pr-str v)))))
        (doseq [[a v] (map vector key-attrs key)]
          (when (and (contains? row a) (not= (get row a) v))
            (refuse rel :key-mismatch (str rel "'s row holds " a " " (pr-str (get row a)) " under the key " (pr-str key)))))
        ;; The row whole, not only its attribute values: a record holding plain values is refused.
        (let [r (admitted (merge row (zipmap key-attrs key)))]
          (when-not (map? r)
            (refuse rel :shape (str "an assert to " rel " carries " (pr-str row)
                                    ", which the log cannot keep as the plain map of values it is")))
          {:op :assert :rel rel :key (admitted key) :row r})))))

;; ---------------------------------------------------------------------------------------------
;; Storage: memory

(defn- memory-storage []
  (let [txs (atom [])
        held (atom {})]
    {:append (fn [pos changes]
               (swap! txs conj {:pos pos :changes changes})
               (swap! held (fn [h] (reduce (fn [h c] (if (= :assert (:op c)) (update h [(:rel c) (:key c)] #(or % pos)) h))
                                           h changes))))
     :read   (fn [from limit]
               (let [v @txs n (count v)
                     start (min (max from 0) n)
                     end (if limit (min n (+ start (max limit 0))) n)]
                 (subvec v start end)))
     :held?  (fn [rel k] (contains? @held [rel k]))
     :position (fn [rel k] (get @held [rel k]))
     :of-key (fn [rels v upto]
               (vec (for [{:keys [pos changes]} @txs :when (<= pos upto)
                          c changes :when (and (contains? rels (:rel c)) (= v (first (:key c))))]
                      (assoc c :pos pos))))
     :last   (fn [] (count @txs))
     :close  (fn [] nil)}))

;; ---------------------------------------------------------------------------------------------
;; Storage: SQLite

(defn- rel-str [rel] (subs (str rel) 1))

(defn- exec! [^Connection conn sql]
  (with-open [st (.createStatement conn)] (.execute st sql)))

(defn- read-edn [s] (when s (edn/read-string s)))

(defn- sqlite-connection ^Connection [path read-only?]
  (let [props (doto (Properties.)
                (.setProperty "open_mode" (if read-only? "1" "6")))]
    (DriverManager/getConnection (str "jdbc:sqlite:" path) props)))

(defn- kept-blobs
  "The blobs the log's database at `path` keeps in its table murmur_blob: `{:fetch :holds? :close}`,
   by digest. Read on a connection of its own, so finding a blob never waits on an append, and an
   append never on it. A database whose writer made no such table yet holds none, and is looked at
   again each time until it has one: its writer may be a release that makes it later. A blob found
   here is as durable as the log's own transactions — a commit is seen by another connection only
   once it is forced."
  [path]
  (let [conn (sqlite-connection path true)
        lock (Object.)
        table? (volatile! false)
        look (fn [columns d answer]
               (locking lock
                 (when (and (string? d)
                            (or @table?
                                (with-open [st (.createStatement conn)
                                            rs (.executeQuery st "SELECT 1 FROM sqlite_master WHERE name = 'murmur_blob'")]
                                  (vreset! table? (.next rs)))))
                   (with-open [st (.prepareStatement conn (str "SELECT " columns " FROM murmur_blob WHERE digest = ?"))]
                     (.setString st 1 d)
                     (with-open [rs (.executeQuery st)] (when (.next rs) (answer rs)))))))]
    ;; SQLite answers an empty blob as null
    {:fetch  (fn [d] (look "bytes" d (fn [^ResultSet rs] (or (.getBytes rs 1) (byte-array 0)))))
     :holds? (fn [d] (boolean (look "1" d (constantly true))))
     :close  (fn [] (locking lock (.close conn)))}))

(defn- with-kept
  "The blob store `blobs` read behind the blobs the log's own database keeps (`kept-blobs`): a blob
   is looked for there first, then in `blobs`, and held when either holds it. A put goes to `blobs`."
  [{:keys [fetch has?] :as blobs} kept]
  (assoc blobs
         :fetch (fn [d] (or ((:fetch kept) d) (fetch d)))
         :has?  (fn [d] (or ((:holds? kept) d) (has? d)))))

(def ^:private format-read
  "The newest format of a log's database this code reads. SQLite keeps the number in the file's
   header (`user_version`): 0 in a database nothing set it in, 1 in one that keeps blobs beside the
   rows naming them. Nothing here writes it."
  1)

(defn- refuse-newer!
  "Close `conn` and throw when the database at `path` is of a format newer than this code reads."
  [^Connection conn path]
  (let [n (with-open [st (.createStatement conn)
                      rs (.executeQuery st "PRAGMA user_version")]
            (.next rs)
            (.getLong rs 1))]
    (when (< format-read n)
      (.close conn)
      (throw (ex-info (str path " is a log of format " n ", written by a newer release; this release reads formats up to "
                           format-read ". Start the release that wrote it, or a newer one")
                      {:murmur/rule :newer-format :format n :reads format-read})))))

(defn- sqlite-storage [path read-only? bulk?]
  (let [conn (sqlite-connection path read-only?)
        lock (Object.)]
    (refuse-newer! conn path)
    (when (with-open [st (.createStatement conn)
                      rs (.executeQuery st "SELECT 1 FROM sqlite_master WHERE name = 'murmur_group'")]
            (.next rs))
      (.close conn)
      (throw (ex-info (str path " holds a Murmur per-group store; a log's database holds the log alone")
                      {:murmur/rule :store-in-log})))
    (if read-only?
      (exec! conn "PRAGMA query_only = 1")
      (do (exec! conn "PRAGMA journal_mode = WAL")
          ;; A bulk load — a log written once from elsewhere, whose loss costs only writing it
          ;; again — skips the fsync per transaction; `close!` makes what it wrote durable.
          (exec! conn (if bulk? "PRAGMA synchronous = OFF" "PRAGMA synchronous = FULL"))
          (exec! conn "CREATE TABLE IF NOT EXISTS murmur_tx (pos INTEGER PRIMARY KEY)")
          (exec! conn (str "CREATE TABLE IF NOT EXISTS murmur_change (pos INTEGER NOT NULL, idx INTEGER NOT NULL,"
                           " rel TEXT NOT NULL, k TEXT NOT NULL, op TEXT NOT NULL, row TEXT,"
                           " PRIMARY KEY (pos, idx))"))
          (exec! conn "CREATE INDEX IF NOT EXISTS murmur_change_key ON murmur_change (rel, k)")
          ;; blobs kept beside the rows naming them, by digest; nothing writes one here yet
          (exec! conn "CREATE TABLE IF NOT EXISTS murmur_blob (digest TEXT PRIMARY KEY, bytes BLOB NOT NULL)")))
    {:append (fn [pos changes]
               (locking lock
                 (.setAutoCommit conn false)
                 (try
                   (with-open [tx (.prepareStatement conn "INSERT INTO murmur_tx (pos) VALUES (?)")
                               ch (.prepareStatement conn (str "INSERT INTO murmur_change (pos, idx, rel, k, op, row)"
                                                               " VALUES (?, ?, ?, ?, ?, ?)"))]
                     (.setLong tx 1 pos)
                     (.executeUpdate tx)
                     (doseq [[i {:keys [op rel key row]}] (map-indexed vector changes)]
                       (doto ^PreparedStatement ch
                         (.setLong 1 pos) (.setLong 2 i) (.setString 3 (rel-str rel))
                         (.setString 4 (client/canonical key)) (.setString 5 (name op))
                         (.setString 6 (when row (client/canonical row))))
                       (.executeUpdate ch)))
                   (.commit conn)
                   (catch Throwable t (.rollback conn) (throw t))
                   (finally (.setAutoCommit conn true)))))
     :read   (fn [from limit]
               (locking lock
                 (let [positions (with-open [st (.prepareStatement
                                                 conn (str "SELECT pos FROM murmur_tx WHERE pos > ? ORDER BY pos"
                                                           (when limit (str " LIMIT " (long limit)))))]
                                   (.setLong st 1 from)
                                   (with-open [rs (.executeQuery st)]
                                     (loop [acc []] (if (.next rs) (recur (conj acc (.getLong rs 1))) acc))))]
                   (if (empty? positions)
                     []
                     (let [changes (with-open [st (.prepareStatement
                                                   conn (str "SELECT pos, rel, k, op, row FROM murmur_change"
                                                             " WHERE pos > ? AND pos <= ? ORDER BY pos, idx"))]
                                     (.setLong st 1 from)
                                     (.setLong st 2 (peek positions))
                                     (with-open [^ResultSet rs (.executeQuery st)]
                                       (loop [acc {}]
                                         (if (.next rs)
                                           (let [op (keyword (.getString rs 4))
                                                 c (cond-> {:op op :rel (keyword (.getString rs 2))
                                                            :key (read-edn (.getString rs 3))}
                                                     (= op :assert) (assoc :row (read-edn (.getString rs 5))))]
                                             (recur (update acc (.getLong rs 1) (fnil conj []) c)))
                                           acc))))]
                       (mapv (fn [p] {:pos p :changes (get changes p [])}) positions))))))
     :of-key (fn [rels v upto]
               ;; a key's canonical form begins with its first value's: a key of `v` alone is that
               ;; form, and every longer key starting with `v` begins with that form open and a comma:
               ;; those and no others lie from there up to the same with a dash, the next character
               (let [c (client/canonical [v])
                     open (subs c 0 (dec (count c)))]
                 (locking lock
                   (with-open [st (.prepareStatement
                                   conn (str "SELECT pos, rel, k, op, row FROM murmur_change"
                                             " WHERE rel = ? AND (k = ? OR (k >= ? AND k < ?)) AND pos <= ? ORDER BY pos, idx"))]
                     (vec (mapcat (fn [rel]
                                    (.setString st 1 (rel-str rel))
                                    (.setString st 2 c)
                                    (.setString st 3 (str open ","))
                                    (.setString st 4 (str open "-"))
                                    (.setLong st 5 upto)
                                    (with-open [^ResultSet rs (.executeQuery st)]
                                      (loop [acc []]
                                        (if (.next rs)
                                          (let [op (keyword (.getString rs 4))]
                                            (recur (conj acc (cond-> {:pos (.getLong rs 1) :op op :rel (keyword (.getString rs 2))
                                                                      :key (read-edn (.getString rs 3))}
                                                               (= op :assert) (assoc :row (read-edn (.getString rs 5)))))))
                                          acc))))
                                  (sort rels)))))))
     :held?  (fn [rel k]
               (locking lock
                 (with-open [st (.prepareStatement conn (str "SELECT 1 FROM murmur_change"
                                                             " WHERE rel = ? AND k = ? AND op = 'assert' LIMIT 1"))]
                   (.setString st 1 (rel-str rel))
                   (.setString st 2 (client/canonical k))
                   (with-open [rs (.executeQuery st)] (.next rs)))))
     :position (fn [rel k]
                 (locking lock
                   (with-open [st (.prepareStatement conn (str "SELECT MIN(pos) FROM murmur_change"
                                                               " WHERE rel = ? AND k = ? AND op = 'assert'"))]
                     (.setString st 1 (rel-str rel))
                     (.setString st 2 (client/canonical k))
                     (with-open [rs (.executeQuery st)]
                       (when (.next rs) (let [p (.getLong rs 1)] (when-not (.wasNull rs) p)))))))
     :last   (fn []
               (locking lock
                 (with-open [st (.createStatement conn)
                             rs (.executeQuery st "SELECT COALESCE(MAX(pos), 0) FROM murmur_tx")]
                   (.next rs)
                   (.getLong rs 1))))
     ;; under the lock too: a read on another thread ends before the connection it reads goes, and one
     ;; that comes after is told by SQLite that it is closed
     :close  (fn []
              (locking lock
               (try
                 (when (and bulk? (not read-only?))
                   (exec! conn "PRAGMA synchronous = FULL")
                   ;; answers busy = 1 when a reader kept it from writing the WAL back whole
                   (with-open [st (.createStatement conn)
                               rs (.executeQuery st "PRAGMA wal_checkpoint(TRUNCATE)")]
                     (when (and (.next rs) (= 1 (.getInt rs 1)))
                       (throw (ex-info "a bulk load could not be made durable: a reader held the log" {})))))
                 (finally (.close conn)))))}))

;; ---------------------------------------------------------------------------------------------
;; The log

(defn ^{:malli/schema [:=> [:cat :map [:? :map]] :map]}
  in-memory
  "A log held in memory over the checked vocabulary `vocab`; `opts` may name the `:blobs` store a
   :blob attribute's digest must be held by."
  ([vocab] (in-memory vocab {}))
  ([vocab {:keys [blobs]}]
   {:vocab vocab :blobs blobs :storage (memory-storage) :lock (Object.)}))

(defn ^{:malli/schema [:=> [:cat :string :map [:? :map]] :map]}
  open
  "The log kept in the SQLite database at `path` over the checked vocabulary `vocab`, created when
   absent. With `{:read-only true}` the database is opened read-only — it must exist, and nothing
   can be appended through the handle; `:blobs` names the blob store, as for `in-memory`. The log
   answered carries under `:blobs` that store read behind the blobs its own database keeps, and it is
   the one to read a blob the log names from: `:blobs` as it was given may lack it. With
   `{:bulk true}` a transaction is not forced to disk as it is appended, only the whole at
   `close!`: for a log loaded once from elsewhere, where a crash costs loading it again."
  ([path vocab] (open path vocab {}))
  ([path vocab {:keys [read-only blobs bulk]}]
   (let [storage (sqlite-storage path (boolean read-only) (boolean bulk))
         kept (when blobs (try (kept-blobs path) (catch Throwable t ((:close storage)) (throw t))))]
     {:vocab vocab :blobs (cond-> blobs kept (with-kept kept)) :read-only (boolean read-only)
      ;; the blobs' connection first: the log's, closed last, is the one that writes the WAL back
      :storage (cond-> storage kept (update :close (fn [close] (fn [] (try ((:close kept)) (finally (close)))))))
      :lock (Object.)})))

(defn ^{:malli/schema [:=> [:cat :map] :nil]}
  close!
  "Release the log's storage."
  [log]
  ((get-in log [:storage :close]))
  nil)

(defn ^{:malli/schema [:=> [:cat :any [:sequential Change]] AppendResult]}
  append!
  "Append one transaction, its changes parsed against the vocabulary's base declarations, at the
   next position; answers that position, or the failure naming the change that does not parse —
   in which case nothing is appended."
  [log changes]
  (locking (:lock log)
    (let [{:keys [storage vocab blobs]} log
          pos (inc ((:last storage)))]
      (if (:read-only log)
        {:failed {:pos pos :rel :log :rule :read-only :why "the log was opened read-only"}}
        (try
          (let [parsed (loop [cs changes asserted #{} out []]
                         (if (seq cs)
                           (let [c (first cs)
                                 held? (fn [rel k] (or (contains? asserted [rel k]) ((:held? storage) rel k)))
                                 p (parse-change vocab blobs held? c)]
                             (recur (rest cs)
                                    (cond-> asserted (= :assert (:op p)) (conj [(:rel p) (:key p)]))
                                    (conj out p)))
                           out))]
            ((:append storage) pos parsed)
            {:ok pos})
          (catch clojure.lang.ExceptionInfo e
            (if-let [rule (:murmur/rule (ex-data e))]
              {:failed {:pos pos :rel (:murmur/rel (ex-data e)) :rule rule :why (ex-message e)}}
              (throw e))))))))

(defn ^{:malli/schema [:=> [:cat :any :keyword :any] [:maybe :int]]}
  position-of
  "The position of the transaction that first asserted key `key` of relation `rel`, or nil when
   none did: read off the log's one index, on a change's relation and key."
  [log rel key]
  ((get-in log [:storage :position]) rel key))

(defn ^{:malli/schema [:=> [:cat :any [:set :keyword] :any :int] [:sequential :map]]}
  of-key
  "Every change to the relations `rels` whose key's first value is `v`, at positions up to `upto`,
   in log order — each a change as appended (a SQLite log adds its :pos, in an order of its own
   between relations; a caller applying them orders by position). What a reader that starts reading
   one key late reads its history from."
  [log rels v upto]
  ((get-in log [:storage :of-key]) rels v upto))

(defn ^{:malli/schema [:=> [:cat :any :int [:? :map]] [:sequential :map]]}
  read-from
  "The transactions after position `from`, in position order — each `{:pos p :changes [...]}` —
   up to `(:limit opts)` of them."
  ([log from] (read-from log from {}))
  ([log from {:keys [limit]}]
   ((get-in log [:storage :read]) from limit)))
