(ns nido.libraries.murmur.replay
  "The replay harness: steps a Murmur engine over a foreign SQLite store, to measure what a step
   costs on a real history.

   HIDES how the foreign store is opened and paged through, and how a step's cost is measured. The
   store is opened read-only — SQLite's own read-only open mode, then `query_only` — so the harness
   can neither write it nor take a write lock on it, and a path that holds no database answers
   :unopened rather than creating one. The caller supplies the query, a translator from one result
   row (a map of column keyword to value) to the transactions it means — each a vector of changes
   — and the vocabulary; the harness appends each transaction to an in-memory log, steps the engine
   and records the position, the nanoseconds the step took, the groups it repaired and, where the
   JVM can say, the bytes it allocated. It ships no translator: what a foreign log's rows mean is
   the caller's to say."
  (:require [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as log])
  (:import (java.io File)
           (java.lang.management ManagementFactory)
           (java.sql DriverManager ResultSet)
           (java.util Properties)))

(def Failure
  "Why a workflow over the log failed: the position, the relation, the rule broken and why."
  [:map {:closed true} [:pos :int] [:rel :keyword] [:rule :keyword] [:why :string]])

(def ReplayResult
  "What a replay answers: the per-step costs and the engine at the end; the failure a step met
   beside the costs of the steps before it; or why the store could not be opened read-only."
  [:or [:map {:closed true} [:ok [:map [:costs [:sequential :map]] [:engine :any]]]]
   [:map {:closed true} [:failed Failure] [:costs [:sequential :map]]]
   [:map {:closed true} [:unopened :string]]])

(defn- allocated-bytes
  "The bytes this thread has allocated, where the JVM reports it; nil where it does not."
  []
  (let [mx (ManagementFactory/getThreadMXBean)]
    (when (instance? com.sun.management.ThreadMXBean mx)
      (.getThreadAllocatedBytes ^com.sun.management.ThreadMXBean mx (.getId (Thread/currentThread))))))

(defn- open-read-only [path]
  (if-not (.isFile (File. ^String path))
    {:unopened (str path " holds no database")}
    (try
      (let [conn (DriverManager/getConnection (str "jdbc:sqlite:" path)
                                              (doto (Properties.) (.setProperty "open_mode" "1")))]
        (with-open [st (.createStatement conn)] (.execute st "PRAGMA query_only = 1"))
        {:conn conn})
      (catch Exception e {:unopened (str path " could not be opened read-only: " (ex-message e))}))))

(defn- rows-of [^ResultSet rs]
  (let [md (.getMetaData rs)
        cols (mapv #(keyword (.getColumnLabel md (int %))) (range 1 (inc (.getColumnCount md))))]
    ((fn step []
       (lazy-seq
        (when (.next rs)
          (cons (into {} (map-indexed (fn [i c] [c (.getObject rs (int (inc i)))])) cols)
                (step))))))))

(defn- step-one! [e lg changes]
  (let [a (log/append! lg changes)]
    (if (:failed a)
      a
      (let [alloc0 (allocated-bytes)
            t0 (System/nanoTime)
            r (engine/step! e)
            nanos (- (System/nanoTime) t0)
            alloc1 (allocated-bytes)]
        (if (:failed r)
          r
          {:cost (cond-> {:pos (:ok a) :nanos nanos :repaired (reduce + 0 (map :repaired (:ok r)))}
                   (and alloc0 alloc1) (assoc :alloc (- alloc1 alloc0)))})))))

(defn ^{:malli/schema [:=> [:cat :map] ReplayResult]}
  replay
  "Step an engine over a foreign store's rows: `(:store opts)` the database's path, `(:query
   opts)` the SQL selecting its rows in order, `(:translate opts)` a function from one row to the
   transactions it means, `(:vocab opts)` the checked vocabulary and `(:policies opts)` its
   materialization. Answers each step's cost and the engine at the end, or the failure a step met
   beside the costs of the steps before it."
  [{:keys [store query translate vocab policies]}]
  (let [{:keys [conn unopened]} (open-read-only store)]
    (if unopened
      {:unopened unopened}
      (with-open [^java.sql.Connection conn conn
                  st (.createStatement conn)]
        (.setFetchSize st 512)
        (let [lg (log/in-memory vocab)
              e (engine/engine {:log lg :vocab vocab :policies policies})]
          (with-open [rs (.executeQuery st query)]
            (loop [rows (rows-of rs) costs []]
              (if-let [row (first rows)]
                (let [txs (try {:ok (vec (translate row))}
                               (catch Exception ex
                                 {:failed {:pos (inc (count costs)) :rel :replay :rule :translate
                                           :why (str "the translator threw on " (pr-str row) ": " (ex-message ex))}}))
                      r (if (:failed txs)
                          txs
                          (reduce (fn [costs changes]
                                    (let [s (step-one! e lg changes)]
                                      (if (:failed s) (reduced (assoc s :costs costs)) (conj costs (:cost s)))))
                                  costs (:ok txs)))]
                  (if (:failed r)
                    {:failed (:failed r) :costs (or (:costs r) costs)}
                    (recur (rest rows) r)))
                {:ok {:costs costs :engine e}}))))))))
