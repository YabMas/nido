(ns nido.proto.readings.l2a
  "L2a on a copy: R3's declaration (`nido.proto.readings.across`) run through the bounded host
   (`nido.proto.readings.bounded`) — F9's predicate over stream kinds, F5's pass-through union, F6's
   end-fact and idle tiers with the per-group store — stepped over a copy, never a live home.

   `l2a :home <copy> [:mode memory|check] [:idle-days 7] [:sweep 1000] [:budget-mb 64] [:out f]`

   - memory (the default): the host alone, stepped to the head with a tier sweep every :sweep
     positions; the heap after collection at every tenth of the log and 5,000 positions before the
     head (after a sweep, the parse service emptied), so an interim growth per 1,000 positions on
     one copy; at the head with and without the parse service; the directory, the store, what the
     host did, and the heap each part of its state holds (`parts`).
   - check: the host beside a plain engine over R3's declaration, stepped in lockstep. At six
     positions and the head every derived relation the two share is read whole from both — the
     host's read as if nothing were evicted (`bounded/read-rows`) — and compared; a row only the
     plain engine holds whose stream the host does not read (an operator, core or unit-of-work
     stream) is classed :unread-stream, any other difference is unexplained. At the head, 50 evicted
     workstreams' board rows are read by key through the host (each a fault-in on read) and compared
     too. Exit 1 on an unexplained difference.

   The plain engine is R4's: today's readings agree with it on these copies (the bench's `run`).
   So the host agreeing with it is the host agreeing with today's readings, by that chain."
  (:require [clojure.pprint :as pprint]
            [clojure.string :as str]
            [nido.core.fold :as fold]
            [nido.core.streams :as streams]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.vocab :as mv]
            [nido.proto.readings.across :as across]
            [nido.proto.readings.bench :as bench]
            [nido.libraries.murmur.parse :as blobcache]
            [nido.proto.readings.bounded :as b]
            [nido.proto.readings.fact-select :as fact-select]
            [nido.proto.readings.group :as group]
            [nido.proto.readings.groupstore :as gs]
            [nido.proto.readings.measure]
            [nido.proto.readings.vocab :as rv])
  (:import (java.lang.management ManagementFactory)))

(defn- load-avg [] (.getSystemLoadAverage (ManagementFactory/getOperatingSystemMXBean)))

(defn- checked [decl]
  (let [r (mv/vocabulary decl)] (or (:ok r) (throw (ex-info (str "refused: " (pr-str r)) r)))))

(defmacro ^:private with-fetch [fetch & body]
  `(binding [fold/*fetch* ~fetch rv/*fetch* ~fetch group/*undeclared* nil]
     ~@body))

(defn- ms [ns] (/ (Math/round (/ ns 1e4)) 100.0))

(def ^:private dist @#'bench/dist)

(defn- open
  "The copy's log under `vocab`, capped at the atom `cap`, with the bench's posts."
  [home vocab posts]
  (let [cap (atom 0) last-ws (atom nil)
        {:keys [log blobs]} (bench/open-log home vocab cap last-ws (atom posts) (atom nil) (atom []))]
    {:log log :cap cap :fetch (@#'bench/home-fetch home blobs)}))

(defn host-on
  "A bounded host over the copy `home` up to nothing yet, with its store beside the copy."
  [home {:keys [idle-days posts]}]
  (let [vocab (checked (b/pass-through across/declaration))
        {:keys [log cap fetch]} (open home vocab posts)
        store (gs/open (str home "-l2a-store-" (System/currentTimeMillis) ".db"))
        h (b/host {:raw-log log :vocab vocab :store store
                   :idle-ms (when idle-days (long (* idle-days 86400000)))
                   :db-path (str home "/core/murmur.db")})]
    (assoc h :cap cap :fetch fetch)))

(defn- shared-rels
  "The derived relations of R3's declaration the host also derives: all but the union it replaces."
  [vocab]
  (vec (remove #{:fact} (:order vocab))))

(defn- unread-row?
  "Whether `row` names a stream the host does not read."
  [h row]
  (let [dir @(:dir h)]
    (some (fn [v] (and (string? v) (= :unread (get-in dir [v :st])))) (vals row))))

(defn- compare-at
  "Every shared relation read whole from the host and from the plain engine `pe`, classed."
  [h pe rels]
  (into {}
        (for [rel rels]
          (let [got (b/read-rows h rel {})
                ref (engine/read-rel pe rel {})]
            (if (or (:failed got) (:failed ref))
              [rel {:failed [(:failed got) (:failed ref)]}]
              (let [g (:ok got) r (:ok ref)
                    only-ref (remove (fn [[k v]] (= v (get g k))) r)
                    only-host (remove (fn [[k _]] (contains? r k)) g)
                    {unread true other false} (group-by (fn [[_ row]] (boolean (unread-row? h row))) only-ref)]
                [rel (cond-> {:rows (count r)}
                       (seq unread) (assoc :unread-stream (count unread))
                       (seq other) (assoc :unexplained-ref (vec (take 3 other)) :unexplained (count other))
                       (seq only-host) (assoc :unexplained-host (vec (take 3 only-host))
                                              :unexplained (+ (count other) (count only-host))))]))))))

(defn parts
  "The heap each part of the host's state holds at the head, dropped in turn (spends the host): the
   groups of streams not resident (pinned by the readers rule), the groups no stream owns, the
   groups of resident streams, the indexes, hot sets and moved positions, the base rows, and the
   directory. Each is a floor: shared structure goes with its last holder."
  [h]
  (let [db (:db (:engine h))
        dir @(:dir h)
        owner (fn [gkey] (some #(when (and (string? %) (contains? dir %)) %) gkey))
        gs (for [[rel m] (get-in @db [:state :rels]) gkey (keys m)] [rel gkey (owner gkey)])
        {pinned :pinned unowned :unowned resident :resident}
        (group-by (fn [[_ _ s]] (cond (nil? s) :unowned (= :resident (get-in dir [s :st])) :resident :else :pinned)) gs)
        ndir (count dir)
        drop! (fn [xs] (swap! db update :state (fn [st] (reduce (fn [st [rel gkey]] (update-in st [:rels rel] dissoc gkey)) st xs))))
        count-by (fn [xs] (into (sorted-map) (frequencies (map first xs))))
        h0 (bench/heap-mb)
        _ (drop! pinned) h1 (bench/heap-mb)
        _ (drop! unowned) h2 (bench/heap-mb)
        _ (drop! resident) h3 (bench/heap-mb)
        _ (swap! db update :state assoc :idx {} :hot {} :moved {}) h4 (bench/heap-mb)
        _ (swap! db update :state assoc :base {}) h5 (bench/heap-mb)
        _ (reset! (:dir h) {}) _ (reset! (:away h) #{}) h6 (bench/heap-mb)]
    {:heap-mb h0
     :pinned-of-streams-not-resident {:mb (- h0 h1) :groups (count pinned) :by-rel (count-by pinned)}
     :no-stream {:mb (- h1 h2) :groups (count unowned) :by-rel (count-by unowned)}
     :resident-streams {:mb (- h2 h3) :groups (count resident)}
     :indexes-hot-moved-mb (- h3 h4)
     :base-mb (- h4 h5)
     :directory {:mb (- h5 h6) :streams ndir}
     :left-mb h6}))

(defn run
  [{:keys [home out mode idle-days sweep budget-mb]}]
  (let [home (bench/use-home! home)
        head (@#'bench/last-pos home)
        mode (or mode "memory")
        idle-days (if idle-days (parse-double (str idle-days)) 7.0)
        sweep (if sweep (parse-long (str sweep)) 1000)
        budget (* 1048576 (if budget-mb (parse-long (str budget-mb)) 64))
        posts (@#'nido.proto.readings.measure/posts-for home head)
        svc (blobcache/service budget)
        _ (reset! rv/parse-service svc)
        _ (bench/empty-entry-caches!)
        check? (= "check" mode)
        h (host-on home {:idle-days idle-days :posts posts})
        fetch (:fetch h)
        pe (when check?
             (let [{:keys [log cap fetch]} (open home (checked across/declaration) posts)]
               {:e (engine/engine {:log log :vocab (checked across/declaration) :policies {}}) :cap cap}))
        rels (shared-rels (checked across/declaration))
        samples (set (when check? (conj (map #(* % (quot head 6)) (range 1 6)) head)))
        ;; every tenth, and 5,000 positions before the head (an interim growth on one copy)
        tenths (conj (set (map #(* % (quot head 10)) (range 1 10))) (- head 5000))
        out (or out (str home "-l2a-" mode ".edn"))
        ;; one long per position, allocated whole up front: nothing kept for the timings grows
        ;; between the heap samples
        steps (long-array head)
        res (atom {:home home :head head :mode mode :idle-days idle-days :sweep sweep
                   :budget-mb (quot budget 1048576) :load-start (load-avg)})
        t0 (System/nanoTime)]
    (println "l2a" mode "over" home "head" head "idle-days" idle-days "sweep" sweep "load" (load-avg))
    (try
      (with-fetch fetch
        (loop [pos 0]
          (when (< pos head)
            (let [p (inc pos)]
              (reset! (:cap h) p)
              (let [t (System/nanoTime)]
                (b/step! h)
                (aset-long steps pos (- (System/nanoTime) t)))
              (when pe
                (reset! (:cap pe) p)
                (let [r (engine/step! (:e pe))]
                  (when (:failed r) (throw (ex-info "the plain engine failed" {:failed (:failed r)})))))
              (when (zero? (mod p sweep))
                (b/evict-due! h)
                (reset! (:dirty h) #{}))
              (when (tenths p)
                (b/evict-due! h)
                (reset! (:dirty h) #{})
                ;; the engine alone: the parse service emptied first (it refills from here)
                (blobcache/empty! svc)
                (swap! res update :heap-by-tenth (fnil conj [])
                       {:pos p :heap-mb (bench/heap-mb) :directory (:by-state (b/directory-stats h))
                        :load (load-avg)}))
              (when (samples p)
                (b/evict-due! h)
                (let [c (compare-at h (:e pe) rels)]
                  (swap! res update :compared (fnil conj []) {:pos p :rels c})
                  (println "compared at" p (pr-str (into {} (keep (fn [[r v]] (when (or (:unexplained v) (:failed v)) [r v]))) c)))))
              (recur p)))))
      (b/evict-due! h)
      (reset! (:dirty h) #{})

      (let [steps (vec steps)]
        (swap! res assoc :stepping {:wall-ms (ms (- (System/nanoTime) t0)) :step (dist steps) :load (load-avg)}))
      (when check?
        ;; keyed reads of evicted workstreams: each a fault-in on read
        (let [evicted (->> @(:dir h)
                           (filter (fn [[ws {:keys [st]}]] (and (= :evicted st) (= :workstream (streams/kind ws)))))
                           (map key) sort (take 50))
              diffs (with-fetch fetch
                      (vec (for [ws evicted
                                 :let [got (b/read-rows h :board-row {:ws ws})
                                       ref (engine/read-rel (:e pe) :board-row {:ws ws})]
                                 :when (not= got ref)]
                             {:ws ws})))]
          (swap! res assoc :keyed-reads {:evicted-read (count evicted) :differ diffs})))
      (when pe (reset! (:db (:e pe)) nil))
      (let [full (bench/heap-mb)
            m (blobcache/metrics svc)
            _ (blobcache/empty! svc)
            engine-only (bench/heap-mb)]
        (swap! res assoc
               :heap-mb full :heap-mb-without-parse-service engine-only
               :parse-service (select-keys m [:entries :hit-rate :misses :evictions :charged-bytes])
               :directory (b/directory-stats h)
               :store (merge (gs/size (:store h)) @(:stats (:store h)))
               :host @(:stats h)
               :groups (fact-select/group-counts (:engine h))
               :load-end (load-avg))
        (when-not check?
          (swap! res assoc :parts (parts h))))
      (finally
        (gs/close! (:store h))
        (doseq [s ["" "-wal" "-shm"]] (.delete (java.io.File. (str (get-in h [:store :path]) s))))))
    (let [r @res
          before (some #(when (= (- head 5000) (:pos %)) %) (:heap-by-tenth r))]
      (when (and before (:heap-mb-without-parse-service r))
        (swap! res assoc :interim-growth-mb-per-1k
               (/ (Math/round (* 100.0 (/ (- (:heap-mb-without-parse-service r) (:heap-mb before)) 5.0))) 100.0))))
    (let [unexplained (reduce + 0 (for [{:keys [rels]} (:compared @res) [_ v] rels] (+ (:unexplained v 0) (if (:failed v) 1 0))))
          keyed (count (get-in @res [:keyed-reads :differ]))]
      (swap! res assoc :unexplained (+ unexplained keyed) :wall-ms (ms (- (System/nanoTime) t0))))
    (println "heap" (:heap-mb @res) "without parse service" (:heap-mb-without-parse-service @res)
             "unexplained" (:unexplained @res) "host" (:host @res))
    (@#'bench/spit-private! out (with-out-str (binding [*print-length* nil *print-level* nil] (pprint/pprint @res))))
    (println "results written to" out)
    @res))
