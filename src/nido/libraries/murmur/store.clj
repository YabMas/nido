(ns nido.libraries.murmur.store
  "Materialization kept across restarts.

   HIDES where derived state is kept beyond the engine's memory and how it is brought back.
   Snapshots are plain EDN — the engine's state at a position, keyed by the vocabulary's definition
   hashes, base relations' included — written by this namespace with no eval and read back with
   clojure.edn, one file per snapshot in a directory of their own, never in the log's database.
   What is written is what the engine keeps of its state (`engine/persisted`) — indexes, hot groups
   and a fold's sorted rows are rebuilt on load — and only when it reads back holding every value as
   the engine holds it: a snapshot that would restore an engine `=` to the running one but holding
   a value otherwise is refused, so a cold start from it steps as the engine that wrote it.

   A cold start loads the newest snapshot whose definition hashes, base and derived, are all the
   vocabulary's, and folds only the log after the snapshot's position, as one batch. With no such
   snapshot it folds the whole log as one batch: a changed definition is never patched into a
   snapshot at start — moving a running engine onto it is the blue/green rebuild below.

   Rebuilding a running engine onto a changed vocabulary is blue/green: the relations whose hash
   moved, and so everything that reads them, are computed beside the engine from the state it held
   when the rebuild began, while the old relations keep serving; then the new state is stepped over
   whatever the engine applied meanwhile and swapped in at once. A base relation redefined is
   refused here — the log has to be read again under its new declaration, which is a cold start.

   The policies themselves — :eager, :lazy with its eviction, :none — are the engine's to honour;
   they are declared apart from the vocabulary and no part of any hash."
  (:require [clojure.edn :as edn]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as log])
  (:import (java.io File)
           (java.nio.file Files StandardCopyOption)))

(defn- snapshot-files [dir]
  (->> (.listFiles (File. ^String dir))
       (filter #(re-matches #"snapshot-\d{20}\.edn" (.getName ^File %)))
       (sort-by #(.getName ^File %))
       reverse))

(defn- printed [x]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-namespace-maps* false]
    (pr-str x)))

(defn- kind
  "What reading a value's EDN back keeps of its type: a plain map, set, vector or list, or —
   for a sorted collection, a record and every other value — its class."
  [x]
  (cond
    (or (record? x) (sorted? x)) (class x)
    (map? x)    ::map
    (set? x)    ::set
    (vector? x) ::vector
    (list? x)   ::list
    :else       (class x)))

(defn- same-representation?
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

(defn- reads-back? [x s]
  (same-representation? x (try (edn/read-string s) (catch Exception _ ::unreadable))))

(defn- write-edn!
  "Write `data` to `name` in `dir` as EDN, refusing — before anything is written — data whose EDN
   does not read back holding every value as `data` holds it (`same-representation?`): a snapshot
   is kept only if restoring it gives the engine back the state it held, not merely one `=` to it.
   Throws ex-info carrying the rule :unrepresentable and the relations whose state does not."
  [^File dir ^String name data]
  (let [s (printed data)]
    (when-not (reads-back? data s)
      (let [rels (vec (for [[rel groups] (get-in data [:state :rels])
                            :when (not (reads-back? groups (printed groups)))]
                        rel))]
        (throw (ex-info (str "the snapshot does not read back as the state it holds"
                             (when (seq rels) (str ": " (pr-str rels) "'s state would come back otherwise")))
                        {:murmur/rule :unrepresentable :murmur/rels rels}))))
    (let [tmp (File/createTempFile "snapshot" ".tmp" dir)]
      (spit tmp s)
      (Files/move (.toPath tmp) (.toPath (File. dir name))
                  (into-array java.nio.file.CopyOption [StandardCopyOption/ATOMIC_MOVE])))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  snapshot!
  "Write what the engine keeps of its state at its position (`engine/persisted`) to its snapshot
   directory, keyed by the definition hashes it was computed under; answers the position written.
   A state that would not read back holding every value as the engine holds it — a fold
   accumulator holding a record, a sorted map, a list or a Float, say — is refused before anything
   is written, by an ex-info carrying the rule :unrepresentable."
  [engine]
  (let [dir (doto (File. ^String (:snapshots engine)) (.mkdirs))
        {:keys [vocab state]} (engine/value engine)
        pos (:pos state)]
    (write-edn! dir (format "snapshot-%020d.edn" pos)
                {:murmur/snapshot 1 :pos pos :hashes (:hashes vocab) :state (engine/persisted state)})
    pos))

(defn- log-reaches? [lg pos]
  (or (zero? pos) (= pos (:pos (first (log/read-from lg (dec pos) {:limit 1}))))))

(defn- usable [lg vocab f]
  (let [snap (try (edn/read-string (slurp f)) (catch Exception _ nil))]
    (when (and (= 1 (:murmur/snapshot snap))
               (= (:hashes snap) (:hashes vocab))
               (log-reaches? lg (:pos snap)))
      snap)))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  cold-start
  "An engine over `(:log opts)` for the checked vocabulary `(:vocab opts)` under `(:policies
   opts)`, keeping its snapshots in the directory `(:snapshots opts)`: from the newest snapshot
   there computed under exactly the vocabulary's definition hashes, then the log after it folded
   as one batch. Answers `{:ok engine :from pos}` —
   `pos` the snapshot's position, 0 with none — or `{:failed f}`."
  [{:keys [log vocab policies snapshots]}]
  (let [lg log
        snap (when snapshots
               (some #(usable lg vocab %) (when (.isDirectory (File. ^String snapshots)) (snapshot-files snapshots))))
        e (try (assoc (engine/engine {:log lg :vocab vocab :policies policies :state (:state snap)})
                      :snapshots snapshots)
               (catch clojure.lang.ExceptionInfo ex
                 (if-let [f (:failure (ex-data ex))] {:failed f} (throw ex))))]
    (if (:failed e)
      e
      (let [r (engine/batch! e)]
        (if (:failed r)
          {:failed (:failed r)}
          {:ok e :from (:pos snap 0)})))))

(defn ^{:malli/schema [:=> [:cat :any :map] :map]}
  rebuild!
  "Move a running engine onto the checked vocabulary `vocab`, blue/green: every relation whose
   definition hash changed is computed beside the old ones, which keep serving, then caught up and
   swapped in at once. Answers `{:ok {:rebuilt [rel …]}}`, or the failure, leaving the engine as
   it was."
  [engine vocab]
  (loop []
    (let [{old :vocab :keys [policies state] :as v} (engine/value engine)
          changed (vec (filter #(not= (get-in old [:hashes %]) (get-in vocab [:hashes %])) (:order vocab)))
          r (engine/rebuilt vocab policies state (:hashes old))]
      (if (:failed r)
        r
        (let [a (engine/adopt! engine {:vocab vocab :state (:ok r) :expect v})]
          (cond
            (= :adopt-conflict (get-in a [:failed :rule])) (recur)
            (:failed a) a
            :else {:ok {:rebuilt changed}}))))))
