(ns nido.proto.readings.oracle
  "Today's readings, computed by today's functions over a copy of a clutch's log, as the bench's
   oracle.

   The copy is opened by `nido.core.store/open-reader`, with the log's reads capped at a position
   to read the store as it stood there. Each workstream's readings are then computed under a
   per-group shim: the in-process core (`nido.core.local`) is emptied and handed that workstream
   alone — its state and its entries' contents — and every request today's functions make of it
   that is not about that workstream is recorded as an undeclared input and answered as the
   shim's core answers it: as nothing. Every outside input they read (`replica/observed`) is
   recorded as an undeclared input too, and read for real.

   The process answers every core request locally (`client/use-local!`) and its home is the
   copy's; nothing here reaches a daemon."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.coordinator.lane.pipeline :as pl]
            [nido.coordinator.record.workstream :as ws]
            [nido.core.client :as client]
            [nido.core.domain :as d]
            [nido.core.local :as local]
            [nido.core.replica :as replica]
            [nido.core.store :as store]
            [nido.libraries.murmur.log :as mlog]
            [nido.coordinator.record.entry]
            [nido.platform.clutch :as clutch]
            [nido.proto.readings.deep :as deep]))

(defn- canonical [p] (.getCanonicalPath (io/file (str p))))

(defn- inside? [dir path]
  (let [d (canonical dir) p (canonical path)]
    (or (= d p) (str/starts-with? p (str d "/")))))

(defn live-dir
  "The live directory `path` lies inside, or nil when it lies inside none: ~/.nido, the machine
   directory (`clutch/machine-dir`), or any clutch's home the machine registers. A registry that
   does not read is answered as a live directory, never as none."
  [path]
  (let [homes (try (mapv :home (clutch/clutches)) (catch Exception e e))]
    (if (instance? Exception homes)
      (str "machine directory, whose clutch registry does not read (" (ex-message homes) ")")
      (some #(when (inside? % path) %)
            (concat [(str (System/getProperty "user.home") "/.nido") (clutch/machine-dir)] homes)))))

(defn refuse-live-home!
  "Throws, naming the live directory, unless `path` lies outside every live nido home — the bench
   reads only a copy."
  [path]
  (when-let [d (live-dir path)]
    (throw (ex-info (str "refusing to read " (canonical path) ": it lies inside the live " d
                         "; the readings bench reads only a copy (bb nido:bench:readings copy)")
                    {:refused :live-home :path (canonical path) :live d}))))

(defn open-at
  "The store at `path` (<home>/core/core.db) opened read-only as it stood at log position `pos`
   (nil: the whole log)."
  [path pos]
  (refuse-live-home! path)
  (if-not pos
    (store/open-reader path)
    (let [read-from mlog/read-from
          capped (fn
                   ([lg from] (filterv #(<= (:pos %) pos) (read-from lg from)))
                   ([lg from opts] (filterv #(<= (:pos %) pos) (read-from lg from opts))))]
      (with-redefs [mlog/read-from capped]
        (store/open-reader path)))))

(defn workstream-keys
  "The keys of the store's workstreams: `<project>/<ws-id>` streams whose state holds an identity
   and is not discarded — what `ws/read-ws` answers a record for."
  [s]
  (vec (for [k (store/workstreams s)
             :when (and (str/includes? k "/") (not (str/includes? k ":")))
             :let [st (store/state s k)]
             :when (and (:identity st) (not (:discarded? st)))]
         k)))

(defn- split-key [k]
  (let [i (.indexOf ^String k "/")] [(keyword (subs k 0 i)) (subs k (inc i))]))

(def ^:private own-ops #{:state :stamp :entries})

(defn- reset-local! []
  (reset! @#'local/cores {})
  (reset! @#'replica/copies {})
  nil)

(defn readings
  "Today's readings of workstream `k` on the store `s`, computed under the shim:
   {:readings {…} :undeclared [request …] :threw {reading message}}."
  [s k]
  (let [[project ws-id] (split-key k)
        st (store/state s k)
        seqs (mapv :seq (:ledger st))
        contents (store/entry-contents s k seqs)
        undeclared (atom [])
        answer local/answer
        observed replica/observed
        threw (atom {})
        reading (volatile! nil)
        try* (fn [what f]
               (vreset! reading what)
               (try (f) (catch Throwable t (swap! threw assoc what (str (class t) ": " (ex-message t))) ::threw)
                    (finally (vreset! reading nil))))]
    (reset-local!)
    ;; today's entry caches are the process's, keyed by home, stream and seq: emptied, so every
    ;; text this workstream's readings read comes from the store (paths resolved), never from
    ;; what the engine's group functions fetched raw by digest
    (run! #(reset! % {}) [@#'nido.coordinator.record.entry/texts @#'nido.coordinator.record.entry/parsed-cache])
    (local/put! k (constantly st) contents)
    (with-redefs [local/answer (fn [req]
                                 (when-not (and (= k (:ws req)) (own-ops (:op req)))
                                   (swap! undeclared conj (assoc (select-keys req [:op :ws :prefix :project])
                                                                 :reading @reading)))
                                 (if (and (= k (:ws req)) (own-ops (:op req)))
                                   (answer req)
                                   ;; a foreign read: what an empty core answers
                                   (let [cores @#'local/cores saved @cores]
                                     (reset! cores {})
                                     (try (answer req) (finally (reset! cores saved))))))
                  replica/observed (fn [kk] (swap! undeclared conj {:op :observed :what kk :reading @reading}) (observed kk))]
      (let [w (ws/read-ws project ws-id)]
        {:readings
         {:activation (try* :activation #(ws/activation w))
          :pause-seq (try* :pause #(:seq (ws/pause w)))
          :closure (try* :closure #(ws/closure w))
          :open-asks (try* :open-asks #(not-empty (vec (sort (map :id (d/awaiting-person st))))))
          :owed-blocker (try* :owed-blocker #(pl/owed-blocker project ws-id))
          :unspent-grants (try* :unspent-grants #(not-empty (ws/unspent-grants project ws-id)))
          ;; each entry with the digest of its content, as the store's log holds it
          :ledger (let [digests (get-in @(:db s) [:entries (@#'store/current-key k)])]
                    (not-empty (mapv #(-> % (dissoc :ws) (assoc :content-digest (get digests (:seq %))))
                                     (:ledger st))))
          ;; R2
          :standing (try* :standing #(not-empty (deep/standing-of project ws-id)))
          :pipeline-of (try* :pipeline-of #(pl/of project ws-id))
          :pipeline-status (try* :pipeline-status #(pl/status project ws-id))
          :board-row (try* :board-row #(deep/entry-of project ws-id))}
         :undeclared (vec (distinct @undeclared))
         :threw @threw}))))

(defn all
  "Every workstream's readings on store `s`, by key."
  [s]
  (client/use-local!)
  (into (sorted-map) (map (fn [k] [k (readings s k)])) (workstream-keys s)))
