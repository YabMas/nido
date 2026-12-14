(ns nido.proto.readings.blobcache
  "R4: the parse cache as r3-results item 7 designs it — a host service under the engine, not a
   relation and not a process-global atom of the bench's.

   HIDES how parsed blobs are kept and bounded. A blob's parse is a pure function of its digest
   (a digest fixes its bytes) and of the kind it is read as, so it is kept by [digest kind], shared
   by every relation and every reader of one host. The service is bounded by BYTES: each entry is
   charged an estimate of its parsed size (`charge`, a structural walk of the value made once, at
   parse) against a budget, and the least recently read entries are evicted until the charged total
   fits. A hit is never wrong, so eviction costs only a parse again.

   What the engine would own is modelled beside it, bench-side, because the engine takes no such
   declaration today (adding one is a production change, named in r4-results): the relations
   whose group functions read parsed blobs are DECLARED (`declare-readers!`), every read is counted
   under the relation being repaired (`*rel*`, bound by the bench's repair wrapper) — hits, misses
   and the bytes they charged — and a read by a relation not declared is counted apart
   (:undeclared), as the engine would refuse it. Its size, hits, misses and evictions are what an
   engine metric would report (`metrics`).

   The charge is an estimate, not a measurement: the bench compares the charged total with the heap
   the service actually holds (the heap given back when it is emptied) and reports the ratio."
  (:import (java.util LinkedHashMap Map$Entry)))

(def ^:dynamic *rel*
  "The relation whose group is being repaired or read, bound by the host; nil outside one."
  nil)

;; ── charging a parsed value its bytes ────────────────────────────────────────

(def ^:private obj 16)
(def ^:private ref-size 4)

(defn charge
  "An estimate of the heap bytes value `x` holds, by a walk of its structure: a 16-byte header per
   object, 4-byte references (compressed oops), a string's bytes as Latin-1 (one per char, as a
   compact JDK string of ASCII holds them), a persistent map or vector its entries' arrays.
   Keywords and symbols are interned and charged nothing; small boxed longs, which the JVM caches,
   are charged as boxed all the same. Shared substructure is charged each time it is reached."
  ^long [x]
  (cond
    (nil? x) 0
    (or (keyword? x) (symbol? x) (boolean? x)) 0
    (string? x) (+ obj 24 (.length ^String x))
    (number? x) (+ obj 8)
    (map? x) (+ obj 32 (* 2 ref-size (count x))
                (reduce-kv (fn [^long n k v] (+ n (charge k) (charge v))) 0 x))
    (or (vector? x) (set? x) (seq? x) (instance? java.util.Collection x))
    (+ obj 32 (* ref-size (count x)) (reduce (fn [^long n v] (+ n (charge v))) 0 x))
    :else (+ obj 16)))

;; ── the service ──────────────────────────────────────────────────────────────

(defn service
  "A parse service bounded at `budget` bytes charged. Its entries are kept in access order (LRU)."
  [budget]
  {:budget budget
   :lock (Object.)
   ;; access-ordered: a get moves the entry to the young end
   :entries (LinkedHashMap. 4096 0.75 true)
   :bytes (atom 0)
   :declared (atom #{})
   :stats (atom {:hits 0 :misses 0 :evictions 0 :evicted-bytes 0 :charge-ns 0 :parse-ns 0
                 :by-rel {} :undeclared {} :by-kind {} :outside-repair {}})})

(defn declare-readers!
  "Declare the relations whose group functions read parsed blobs — what the engine would hold as
   part of each such relation's inputs."
  [svc rels]
  (reset! (:declared svc) (set rels))
  svc)

(defn- count-read! [svc kind hit? bytes]
  (let [rel *rel*
        declared? (or (nil? rel) (contains? @(:declared svc) rel))]
    (swap! (:stats svc)
           (fn [s]
             (cond-> (update s (if hit? :hits :misses) inc)
               rel (update-in [:by-rel rel (if hit? :hits :misses)] (fnil inc 0))
               (and rel (not hit?)) (update-in [:by-rel rel :bytes] (fnil + 0) bytes)
               ;; a read outside any repair — a whole computation (a rebuild, a cold start's batch),
               ;; explain, a lazy read — is counted apart, not as declared
               (nil? rel) (update-in [:outside-repair (if hit? :hits :misses)] (fnil inc 0))
               (not hit?) (-> (update-in [:by-kind kind :misses] (fnil inc 0))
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

(defn parsed
  "The parse of the blob `digest` read as `kind`: kept, or computed by `(parse)` — which answers
   the parsed value or nil — charged its bytes and kept, evicting the least recently read until the
   charged total fits the budget. An entry larger than the whole budget is answered and not kept."
  [svc kind digest parse]
  (let [k [digest kind]
        hit (locking (:lock svc) (.get ^LinkedHashMap (:entries svc) k))]
    (if hit
      (do (count-read! svc kind true 0) (:v hit))
      (let [t0 (System/nanoTime)
            v (parse)
            t1 (System/nanoTime)
            c (+ 64 (charge v))
            t2 (System/nanoTime)]
        (swap! (:stats svc) #(-> % (update :parse-ns + (- t1 t0)) (update :charge-ns + (- t2 t1))))
        (count-read! svc kind false c)
        (when (<= c (:budget svc))
          (locking (:lock svc)
            (when-not (.containsKey ^LinkedHashMap (:entries svc) k)
              (.put ^LinkedHashMap (:entries svc) k {:v v :charge c})
              (swap! (:bytes svc) + c)
              (evict! svc))))
        v))))

(defn clear!
  "Empty the service, keeping its statistics."
  [svc]
  (locking (:lock svc)
    (.clear ^LinkedHashMap (:entries svc))
    (reset! (:bytes svc) 0)))

(defn metrics
  "What an engine would report of the service: its budget, the bytes charged and entries held, hits,
   misses, the hit rate, evictions, the time spent parsing and charging, reads by relation and by
   kind (the 12 kinds charged most), and reads by relations not declared as blob readers."
  [svc]
  (let [s @(:stats svc)
        reads (+ (:hits s) (:misses s))]
    {:budget-bytes (:budget svc)
     :charged-bytes @(:bytes svc)
     :entries (locking (:lock svc) (.size ^LinkedHashMap (:entries svc)))
     :hits (:hits s) :misses (:misses s)
     :hit-rate (when (pos? reads) (/ (Math/round (* 1000.0 (/ (:hits s) reads))) 1000.0))
     :evictions (:evictions s) :evicted-bytes (:evicted-bytes s)
     :parse-ms (quot (:parse-ns s) 1000000) :charge-ms (quot (:charge-ns s) 1000000)
     :declared (vec (sort @(:declared svc)))
     :by-rel (into (sorted-map) (:by-rel s))
     :by-kind (into {} (take 12 (sort-by (comp - :bytes val) (:by-kind s))))
     :undeclared (:undeclared s)
     :outside-repair (:outside-repair s)}))

(defn counts
  "Misses and parse time so far, to take a difference across one piece of work."
  [svc]
  (select-keys @(:stats svc) [:hits :misses :parse-ns]))

(defn since
  "What the service did since `before` (`counts`): hits, misses (parses) and parse ms."
  [svc before]
  (let [now (counts svc)]
    {:hits (- (:hits now) (:hits before)) :parses (- (:misses now) (:misses before))
     :parse-ms (quot (- (:parse-ns now) (:parse-ns before)) 1000000)}))
