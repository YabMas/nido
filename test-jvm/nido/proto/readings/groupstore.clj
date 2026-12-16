(ns nido.proto.readings.groupstore
  "L2a F6/F2: the per-group store — a random-access SQLite table keyed (relation, group key,
   definition key) holding each group's state as printed EDN, beside the bench, never in the
   log's database.

   HIDES how a group is kept beyond memory. A group is written as the engine holds it (its output,
   its fold accumulator, its trace — never a fold's sorted rows, which are rebuilt from its slice),
   under the definition key the vocabulary gives its relation now; a read under another key answers
   nothing, so a redefined relation's group is recomputed rather than restored. Every row a stream
   owns is also filed under the stream (`stream` column), so one stream's groups are read back in
   one query. Rows the engine keeps of base relations are kept the same way, under the base
   relation, with an empty definition key.

   Writes are batched: `put!` takes many entries in one transaction (one relation's batch, or one
   stream's), so a flush pins only what it is writing. Every state is checked to read back as held
   before its batch is written (r5 decision 2 names a sampled check; the bench checks them all)."
  (:require [clojure.edn :as edn]
            [nido.libraries.murmur.store])
  (:import (java.sql Connection DriverManager PreparedStatement ResultSet)
           (java.util Properties)))

(defn- printed [x]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-namespace-maps* false]
    (pr-str x)))

(defn- exec! [^Connection conn sql]
  (with-open [st (.createStatement conn)] (.execute st sql)))

(defn open
  "A store in the SQLite database at `path`, created empty (any file there is replaced: a store is
   the bench's scratch, made for one run)."
  [path]
  (let [f (java.io.File. ^String path)]
    (doseq [suffix ["" "-wal" "-shm"]]
      (.delete (java.io.File. (str path suffix))))
    (.mkdirs (.getParentFile (.getAbsoluteFile f)))
    (let [conn (DriverManager/getConnection (str "jdbc:sqlite:" path) (Properties.))]
      (exec! conn "PRAGMA journal_mode = WAL")
      ;; the store is rebuilt from the log whenever it is lost: no fsync per batch
      (exec! conn "PRAGMA synchronous = OFF")
      (exec! conn (str "CREATE TABLE murmur_group (rel TEXT NOT NULL, gkey TEXT NOT NULL, defkey TEXT NOT NULL,"
                       " stream TEXT, state TEXT NOT NULL, PRIMARY KEY (rel, gkey))"))
      (exec! conn "CREATE INDEX murmur_group_stream ON murmur_group (stream)")
      {:conn conn :lock (Object.) :path path
       :stats (atom {:batches 0 :written 0 :bytes 0 :reads 0 :read-rows 0 :deleted 0})})))

(defn close! [{:keys [^Connection conn]}] (.close conn))

(defn- same? [x y] (@#'nido.libraries.murmur.store/same-representation? x y))

(defn put!
  "Write `entries` — each {:rel r :gkey k :defkey d :stream s :state v} — in one transaction,
   replacing what each (rel gkey) held, refusing the whole batch (nothing written) when a state's EDN
   does not read back as the value held, of the same kind at every depth (`murmur.store`'s rule).
   Answers the bytes written."
  [{:keys [^Connection conn lock stats]} entries]
  (if (empty? entries)
    0
    (locking lock
      (.setAutoCommit conn false)
      (try
        (let [n (with-open [st (.prepareStatement
                                conn "INSERT OR REPLACE INTO murmur_group (rel, gkey, defkey, stream, state) VALUES (?,?,?,?,?)")]
                  (reduce (fn [n {:keys [rel gkey defkey stream state]}]
                            (let [s (printed state)]
                              ;; refused before anything is kept: a value EDN gives back otherwise
                              ;; (a sorted map read back plain) would change how the group steps
                              (when-not (same? state (try (edn/read-string s) (catch Exception _ ::unreadable)))
                                (throw (ex-info (str "the store refuses " rel " " (pr-str gkey)
                                                     ": its state does not read back as held")
                                                {:rel rel :gkey gkey :rule :unrepresentable})))
                              (.setString st 1 (printed rel))
                              (.setString st 2 (printed gkey))
                              (.setString st 3 (str defkey))
                              (.setString st 4 stream)
                              (.setString st 5 s)
                              (.executeUpdate st)
                              (+ n (count s))))
                          0 entries))]
          (.commit conn)
          (swap! stats #(-> % (update :batches inc) (update :written + (count entries)) (update :bytes + n)))
          n)
        (catch Throwable t (.rollback conn) (throw t))
        (finally (.setAutoCommit conn true))))))

(defn delete!
  "Remove every (rel gkey) of `keys` from the store."
  [{:keys [^Connection conn lock stats]} keys]
  (when (seq keys)
    (locking lock
      (.setAutoCommit conn false)
      (try
        (with-open [st (.prepareStatement conn "DELETE FROM murmur_group WHERE rel = ? AND gkey = ?")]
          (doseq [[rel gkey] keys]
            (.setString st 1 (printed rel))
            (.setString st 2 (printed gkey))
            (.executeUpdate st)))
        (.commit conn)
        (swap! stats update :deleted + (count keys))
        (catch Throwable t (.rollback conn) (throw t))
        (finally (.setAutoCommit conn true))))))

(defn delete-stream!
  "Remove every entry the store files under stream `s`."
  [{:keys [^Connection conn lock stats]} s]
  (locking lock
    (with-open [st (.prepareStatement conn "DELETE FROM murmur_group WHERE stream = ?")]
      (.setString st 1 s)
      (swap! stats update :deleted + (.executeUpdate st)))))

(defn- rows [^ResultSet rs]
  (loop [acc []]
    (if (.next rs)
      (recur (conj acc {:rel (edn/read-string (.getString rs 1)) :gkey (edn/read-string (.getString rs 2))
                        :defkey (.getString rs 3) :stream (.getString rs 4)
                        :state (edn/read-string (.getString rs 5))}))
      acc)))

(defn of-stream
  "Every entry the store files under stream `s`."
  [{:keys [^Connection conn lock stats]} s]
  (locking lock
    (with-open [st (.prepareStatement conn "SELECT rel, gkey, defkey, stream, state FROM murmur_group WHERE stream = ?")]
      (.setString st 1 s)
      (let [r (with-open [rs (.executeQuery st)] (rows rs))]
        (swap! stats #(-> % (update :reads inc) (update :read-rows + (count r))))
        r))))

(defn of-rel
  "Every entry the store holds of relation `rel`."
  [{:keys [^Connection conn lock stats]} rel]
  (locking lock
    (with-open [st (.prepareStatement conn "SELECT rel, gkey, defkey, stream, state FROM murmur_group WHERE rel = ?")]
      (.setString st 1 (printed rel))
      (let [r (with-open [rs (.executeQuery st)] (rows rs))]
        (swap! stats #(-> % (update :reads inc) (update :read-rows + (count r))))
        r))))

(defn all
  "Every entry the store holds."
  [{:keys [^Connection conn lock]}]
  (locking lock
    (with-open [st (.prepareStatement conn "SELECT rel, gkey, defkey, stream, state FROM murmur_group")]
      (with-open [rs (.executeQuery st)] (rows rs)))))

(defn reduce-entries
  "Reduce `f` over every entry the store holds, from `init`, reading one row at a time: `f` is handed
   the accumulator and {:rel :gkey :stream :state-text} — the state still printed, so a caller that
   keeps few entries parses only those (`clojure.edn/read-string`)."
  [{:keys [^Connection conn lock]} f init]
  (locking lock
    (with-open [st (.prepareStatement conn "SELECT rel, gkey, stream, state FROM murmur_group")]
      (with-open [^ResultSet rs (.executeQuery st)]
        (loop [acc init]
          (if (.next rs)
            (recur (f acc {:rel (edn/read-string (.getString rs 1)) :gkey (edn/read-string (.getString rs 2))
                           :stream (.getString rs 3) :state-text (.getString rs 4)}))
            acc))))))

(defn size
  "How many entries the store holds, and the bytes of their printed states."
  [{:keys [^Connection conn lock]}]
  (locking lock
    (with-open [st (.createStatement conn)
                rs (.executeQuery st "SELECT COUNT(*), COALESCE(SUM(LENGTH(state)), 0) FROM murmur_group")]
      (.next rs)
      {:entries (.getLong rs 1) :bytes (.getLong rs 2)})))
