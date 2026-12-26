(ns nido.libraries.murmur.parse
  "The parse service: a host service under the engine that keeps what derivations parse out of blobs.

   HIDES how parsed blobs are kept and bounded. A blob's parse is a pure function of its digest (a
   digest fixes its bytes), the kind it is read as and the parser's code, so it is kept by
   [digest kind] under the parser's hash and shared by every relation and reader of one host:
   in memory, bounded by BYTES — each entry charged a structural estimate of its parsed size at
   parse, the least recently read evicted until the charge fits the budget — and, given a disk
   store, on disk too, keyed [digest kind parser-hash], so a parse evicted from memory, or lost to a
   restart, is read back rather than parsed again. With a disk store a parse is handed out as its
   EDN reads back, from its first read on, so it is one value wherever it comes from; one that does
   not read back equal is refused, never kept in memory alone, and one on disk whose text no longer
   reads is parsed again and written over, the host told of it. A parse under another parser's hash is never read.
   Several processes may keep their parses in one file: each waits for the other's write, and one whose
   wait runs out answers its parse all the same, not kept on disk, and counts it.

   Which relations' derivations read parsed blobs is declared by the host (`declare-readers!`); every
   read a derivation makes is counted under the relation the engine is repairing or computing
   (`engine/*repairing*`), a read by an undeclared relation counted apart, as the engine would refuse
   it. Its size, hits, misses, disk reads and evictions are what the engine reports (`metrics`)."
  (:require [clojure.edn :as edn]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.groups :as groups])
  (:import (java.sql Connection DriverManager PreparedStatement ResultSet SQLException)
           (java.util LinkedHashMap Map$Entry Properties)))

(def ^:private obj 16)
(def ^:private ref-size 4)

(defn ^{:malli/schema [:=> [:cat :any] :int]}
  charge
  "An estimate of the heap bytes value `x` holds, by a walk of its structure: a 16-byte header per
   object, 4-byte references, a string's chars as bytes, a collection's entries; keywords, symbols
   and booleans, interned, nothing."
  ^long [x]
  (cond
    (nil? x) 0
    (or (keyword? x) (symbol? x) (boolean? x)) 0
    (string? x) (+ obj 24 (.length ^String x))
    (number? x) (+ obj 8)
    (map? x) (+ obj 32 (* 2 ref-size (count x)) (reduce-kv (fn [^long n k v] (+ n (charge k) (charge v))) 0 x))
    (or (vector? x) (set? x) (seq? x) (instance? java.util.Collection x))
    (+ obj 32 (* ref-size (count x)) (reduce (fn [^long n v] (+ n (charge v))) 0 x))
    :else (+ obj 16)))

;; ── the disk store ───────────────────────────────────────────────────────────

(defn- open-disk [path]
  (.mkdirs (.getParentFile (.getAbsoluteFile (java.io.File. ^String path))))
  (let [conn (DriverManager/getConnection (str "jdbc:sqlite:" path) (Properties.))]
    (with-open [st (.createStatement conn)]
      (.execute st "PRAGMA journal_mode = WAL")
      (.execute st "PRAGMA synchronous = NORMAL")
      (.execute st (str "CREATE TABLE IF NOT EXISTS murmur_parse (digest TEXT NOT NULL, kind TEXT NOT NULL,"
                        " parser TEXT NOT NULL, v TEXT NOT NULL, PRIMARY KEY (digest, kind, parser))")))
    conn))

(defn- disk-get
  "[parse], as the disk store holds it; nil where it holds none, or one whose text does not read, of
   which the host is told (:remade): that one is parsed again as one never kept is, and written over."
  [{:keys [^Connection disk disk-lock parser remade]} digest kind]
  (when disk
    (locking disk-lock
      (with-open [st (.prepareStatement disk "SELECT v FROM murmur_parse WHERE digest = ? AND kind = ? AND parser = ?")]
        (.setString st 1 (str digest)) (.setString st 2 (groups/printed kind)) (.setString st 3 (str parser))
        (with-open [^ResultSet rs (.executeQuery st)]
          (when (.next rs)
            ;; without an :eof, text cut off to nothing throws as any other cut does
            (try [(edn/read-string {} (.getString rs 1))]
                 (catch Exception e
                   (remade (str "the parse kept of " digest " as " (pr-str kind) " does not read: " (ex-message e)))
                   nil))))))))

(defn- locked?
  "Whether `e` says another process kept the file locked for longer than SQLite waits (5, busy)."
  [^SQLException e]
  (= 5 (bit-and 0xff (.getErrorCode e))))

(defn- disk-put!
  "Keep the parse `v` on disk, answering it as it would be read back; without a disk store, `v`. One
   that another process's lock keeps from the file is answered too, and counted :not-kept.
   Throws the rule :unrepresentable for a parse that does not read back equal."
  [{:keys [^Connection disk disk-lock parser stats]} digest kind v]
  (if-not disk
    v
    (let [s (groups/printed v)
          back (try (edn/read-string s) (catch Exception _ ::unreadable))]
      (when-not (= v back)
        (throw (ex-info (str "the parse of " digest " as " (pr-str kind) " does not read back as parsed, so it cannot be kept on disk")
                        {:murmur/rule :unrepresentable})))
      (locking disk-lock
        (with-open [st (.prepareStatement disk "INSERT OR REPLACE INTO murmur_parse (digest, kind, parser, v) VALUES (?,?,?,?)")]
          (.setString st 1 (str digest)) (.setString st 2 (groups/printed kind)) (.setString st 3 (str parser))
          (.setString st 4 s)
          (try (.executeUpdate st)
               (catch SQLException e
                 (when-not (locked? e) (throw e))
                 (swap! stats update :not-kept inc)))))
      back)))

;; ── the service ──────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :int [:? :map]] :map]}
  service
  "A parse service bounded at `budget` bytes charged in memory. `opts`: `:disk` — a SQLite path
   to keep every parse in as well; `:parser` — the parser's hash, under which parses are kept and
   read back (\"\" by default); `:remade` — called with why, each time a parse on disk is made again
   because its text does not read."
  ([budget] (service budget {}))
  ([budget {:keys [disk parser remade]}]
   {:budget budget
    :lock (Object.)
    :entries (LinkedHashMap. 4096 0.75 true)
    :bytes (atom 0)
    :declared (atom #{})
    :parser (or parser "")
    :remade (or remade (constantly nil))
    :disk (when disk (open-disk disk))
    :disk-path disk
    :disk-lock (Object.)
    :stats (atom {:hits 0 :misses 0 :disk-hits 0 :not-kept 0 :evictions 0 :evicted-bytes 0 :charge-ns 0 :parse-ns 0
                  :by-rel {} :undeclared {} :by-kind {} :outside-repair {}})}))

(defn ^{:malli/schema [:=> [:cat :map] :nil]}
  close-service!
  "Release the service's disk store."
  [svc]
  (some-> ^Connection (:disk svc) .close)
  nil)

(defn ^{:malli/schema [:=> [:cat :map [:sequential :keyword]] :map]}
  declare-readers!
  "Declare the relations whose derivations read parsed blobs."
  [svc rels]
  (reset! (:declared svc) (set rels))
  svc)

(defn- count-read! [svc kind how bytes]
  (let [rel engine/*repairing*
        declared? (or (nil? rel) (contains? @(:declared svc) rel))
        k (case how :hit :hits :disk :disk-hits :miss :misses)]
    (swap! (:stats svc)
           (fn [s]
             (cond-> (update s k inc)
               rel (update-in [:by-rel rel k] (fnil inc 0))
               (and rel (= :miss how)) (update-in [:by-rel rel :bytes] (fnil + 0) bytes)
               ;; a read no derivation made — a host's own — counted apart
               (nil? rel) (update-in [:outside-repair k] (fnil inc 0))
               (= :miss how) (-> (update-in [:by-kind kind :misses] (fnil inc 0))
                                 (update-in [:by-kind kind :bytes] (fnil + 0) bytes))
               (not declared?) (update-in [:undeclared rel] (fnil inc 0)))))))

(defn- evict! [svc]
  (let [^LinkedHashMap m (:entries svc)
        it (.iterator (.entrySet m))]
    (loop [n 0 b 0]
      (if (and (> @(:bytes svc) (:budget svc)) (.hasNext it))
        (let [^Map$Entry e (.next it)
              c (long (:charge (.getValue e)))]
          (.remove it)
          (swap! (:bytes svc) - c)
          (recur (inc n) (+ b c)))
        (when (pos? n)
          (swap! (:stats svc) #(-> % (update :evictions + n) (update :evicted-bytes + b))))))))

(defn- keep! [svc k v c]
  (when (<= c (:budget svc))
    (locking (:lock svc)
      (when-not (.containsKey ^LinkedHashMap (:entries svc) k)
        (.put ^LinkedHashMap (:entries svc) k {:v v :charge c})
        (swap! (:bytes svc) + c)
        (evict! svc)))))

(defn ^{:malli/schema [:=> [:cat :map :any :any :any] :any]}
  parsed
  "The parse of the blob `digest` read as `kind`: kept in memory; else read back from the disk store
   under the service's parser hash, where its text reads; else computed by `(parse)` — which answers the parsed value or
   nil — and kept in both, charged its bytes, the least recently read evicted from memory until the
   charge fits. An entry larger than the whole budget is answered and not kept in memory."
  [svc kind digest parse]
  (let [k [digest kind]
        hit (locking (:lock svc) (.get ^LinkedHashMap (:entries svc) k))]
    (if hit
      (do (count-read! svc kind :hit 0) (:v hit))
      (if-let [[v] (disk-get svc digest kind)]
        (do (count-read! svc kind :disk 0)
            (keep! svc k v (+ 64 (charge v)))
            v)
        (let [t0 (System/nanoTime)
              v (parse)
              t1 (System/nanoTime)
              c (+ 64 (charge v))
              t2 (System/nanoTime)]
          (swap! (:stats svc) #(-> % (update :parse-ns + (- t1 t0)) (update :charge-ns + (- t2 t1))))
          (count-read! svc kind :miss c)
          (let [v (disk-put! svc digest kind v)]
            (keep! svc k v c)
            v))))))

(defn ^{:malli/schema [:=> [:cat :map] :nil]}
  empty!
  "Empty the service's memory, keeping its disk store and statistics — what a halt drops."
  [svc]
  (locking (:lock svc)
    (.clear ^LinkedHashMap (:entries svc))
    (reset! (:bytes svc) 0))
  nil)

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  metrics
  "What the engine reports of the service: its budget, the bytes charged and entries held, hits,
   disk reads, misses, parses not kept on disk, the hit rate, evictions, the time spent parsing and charging, reads by
   relation and by kind (the 12 kinds charged most), and reads by relations not declared."
  [svc]
  (let [s @(:stats svc)
        reads (+ (:hits s) (:disk-hits s) (:misses s))]
    {:budget-bytes (:budget svc)
     :charged-bytes @(:bytes svc)
     :entries (locking (:lock svc) (.size ^LinkedHashMap (:entries svc)))
     :hits (:hits s) :disk-hits (:disk-hits s) :misses (:misses s) :not-kept (:not-kept s)
     :hit-rate (when (pos? reads) (/ (Math/round (* 1000.0 (/ (+ (:hits s) (:disk-hits s)) reads))) 1000.0))
     :evictions (:evictions s) :evicted-bytes (:evicted-bytes s)
     :parse-ms (quot (:parse-ns s) 1000000) :charge-ms (quot (:charge-ns s) 1000000)
     :declared (vec (sort @(:declared svc)))
     :by-rel (into (sorted-map) (:by-rel s))
     :by-kind (into {} (take 12 (sort-by (comp - :bytes val) (:by-kind s))))
     :undeclared (:undeclared s)
     :outside-repair (:outside-repair s)}))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  counts
  "Hits, disk reads, misses and parse time so far, to take a difference across one piece of work."
  [svc]
  (select-keys @(:stats svc) [:hits :disk-hits :misses :parse-ns]))

(defn ^{:malli/schema [:=> [:cat :map :map] :map]}
  since
  "What the service did since `before` (`counts`): hits, disk reads, parses and parse ms."
  [svc before]
  (let [now (counts svc)]
    {:hits (- (:hits now) (:hits before)) :disk-hits (- (:disk-hits now 0) (:disk-hits before 0))
     :parses (- (:misses now) (:misses before))
     :parse-ms (quot (- (:parse-ns now) (:parse-ns before)) 1000000)}))
