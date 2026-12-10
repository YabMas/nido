(ns nido.libraries.murmur.store
  "Materialization kept across restarts.

   HIDES where derived state is kept beyond the engine's memory and how it is brought back.
   Snapshots are plain EDN — the engine's state at a position, keyed by the vocabulary's definition
   hashes, base relations' included — written by this namespace with no eval and read back with
   clojure.edn, one file per snapshot in a directory of their own, never in the log's database.
   Indexes are not written: they are rebuilt from the rows on load.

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

(defn- floats-as-doubles
  "`x` with every Float in it the double it is `=` to — a Float prints as the shortest decimal of
   its own precision, which reads back as another double; the double reads back `=` to it."
  [x]
  (cond
    (instance? Float x) (double x)
    (record? x)         x
    (map-entry? x)      (mapv floats-as-doubles x)
    (map? x)            (into (empty x) (map (fn [[k v]] [(floats-as-doubles k) (floats-as-doubles v)])) x)
    (seq? x)            (apply list (map floats-as-doubles x))
    (coll? x)           (into (empty x) (map floats-as-doubles) x)
    :else               x))

(defn- printed [x]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-namespace-maps* false]
    (pr-str x)))

(defn- reads-back? [x s]
  (= x (try (edn/read-string s) (catch Exception _ ::unreadable))))

(defn- write-edn!
  "Write `data` to `name` in `dir` as EDN, refusing — before anything is written — data whose EDN
   does not read back `=` to it: what a snapshot holds is kept only if reading it gives it back.
   Throws ex-info carrying the rule :unrepresentable and the relations whose state does not."
  [^File dir ^String name data]
  (let [data (floats-as-doubles data)
        s (printed data)]
    (when-not (reads-back? data s)
      (let [rels (vec (for [[rel groups] (get-in data [:state :rels])
                            :when (not (reads-back? groups (printed groups)))]
                        rel))]
        (throw (ex-info (str "the snapshot does not read back equal to the state it holds"
                             (when (seq rels) (str ": " (pr-str rels) "'s state is not plain EDN")))
                        {:murmur/rule :unrepresentable :murmur/rels rels}))))
    (let [tmp (File/createTempFile "snapshot" ".tmp" dir)]
      (spit tmp s)
      (Files/move (.toPath tmp) (.toPath (File. dir name))
                  (into-array java.nio.file.CopyOption [StandardCopyOption/ATOMIC_MOVE])))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  snapshot!
  "Write the engine's state at its position to its snapshot directory, keyed by the definition
   hashes it was computed under; answers the position written. A state whose EDN would not read
   back `=` to it — a fold accumulator holding a record, say — is refused before anything is
   written, by an ex-info carrying the rule :unrepresentable."
  [engine]
  (let [dir (doto (File. ^String (:snapshots engine)) (.mkdirs))
        {:keys [vocab state]} (engine/value engine)
        pos (:pos state)]
    (write-edn! dir (format "snapshot-%020d.edn" pos)
                {:murmur/snapshot 1 :pos pos :hashes (:hashes vocab) :state (dissoc state :idx :hot)})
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
