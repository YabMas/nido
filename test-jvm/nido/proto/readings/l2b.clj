(ns nido.proto.readings.l2b
  "L2b on a copy: R3's declaration (`nido.proto.readings.across`) on the library's own forms —
   the pass-through union, admission over the stream key — with no bench host around the engine.

   `l2b :home <copy> [:mode memory|check] [:budget-mb 64] [:sweep 1000] [:out f]`

   The engine keeps its derived state in a per-group store beside the copy (removed at the end) and
   sweeps its residency every :sweep positions.

   - memory (the default): the engine alone, stepped to the head; the heap after collection at the
     head with and without the parse service, the groups each relation holds, what admission holds
     unread.
   - check: the library engine beside the plain R3 engine (every key read), stepped in lockstep. At
     six positions and the head every relation is read whole from both and compared; a row only the
     plain engine holds that names a key the library engine holds unread is classed :unread-stream,
     any other difference is unexplained (exit 1)."
  (:require [clojure.pprint :as pprint]
            [nido.core.fold :as fold]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.vocab :as mv]
            [nido.proto.readings.across :as across]
            [nido.proto.readings.bench :as bench]
            [nido.proto.readings.blobcache :as blobcache]
            [nido.proto.readings.bounded :as b]
            [nido.proto.readings.fact-select :as fact-select]
            [nido.proto.readings.group :as group]
            [nido.proto.readings.l2a :as l2a]
            [nido.proto.readings.oracle :as oracle]
            [nido.core.store :as cstore]
            [nido.proto.readings.vocab :as rv])
  (:import (java.lang.management ManagementFactory)))

(defn read-stream?
  "The admission predicate: the stream kinds the declared readings read (`bounded/read-kinds`)."
  [ws]
  (contains? b/read-kinds (b/stream-kind ws)))

(defn clock
  "A transaction's commit time: its :tx-meta's :at."
  [changes]
  (some #(when (= :tx-meta (:rel %)) (get-in % [:row :at])) changes))

(def declaration
  "R3's declaration with the library's admission over the stream key, and its residency: a stream
   leaves memory once its end fact lands (`bounded/end-fact`) or after 7 days of the log's clock
   with no fact."
  (assoc across/declaration
         :admission {:attr :ws :admits `read-stream?}
         :residency {:ends `b/end-fact :clock `clock :idle-ms (* 7 86400000)}))

(defn- checked [decl]
  (let [r (mv/vocabulary decl)] (or (:ok r) (throw (ex-info (str "refused: " (pr-str r)) r)))))

(defn posts-for
  "Every change the bench posts into the copy's log (control's leases at the head), position →
   changes — as `measure` posts them."
  [home head]
  (let [leases (let [s (oracle/open-at (str home "/core/core.db") nil)]
                 (try (cstore/leases s) (finally (cstore/close s))))]
    (bench/renewal-posts leases head)))

(defn- load-avg [] (.getSystemLoadAverage (ManagementFactory/getOperatingSystemMXBean)))

(defn- engine-on
  ([home vocab posts] (engine-on home vocab posts nil))
  ([home vocab posts store]
   (let [{:keys [log cap fetch]} (@#'l2a/open home vocab posts)]
     {:e (engine/engine {:log log :vocab vocab :policies {} :store store}) :cap cap :fetch fetch :log log})))

(defn- compare-at [le pe rels]
  (let [unread (or (:unread (:state (engine/value le))) #{})]
    (into {}
          (for [rel rels]
            (let [got (engine/read-value le (engine/value le) rel {})
                  ref (engine/read-rel pe rel {})]
              (if (or (:failed got) (:failed ref))
                [rel {:failed [(:failed got) (:failed ref)]}]
                (let [g (:ok got) r (:ok ref)
                      only-ref (remove (fn [[k v]] (= v (get g k))) r)
                      only-lib (remove (fn [[k _]] (contains? r k)) g)
                      {un true other false} (group-by (fn [[_ row]] (boolean (some #(contains? unread %) (vals row)))) only-ref)]
                  [rel (cond-> {:rows (count r)}
                         (seq un) (assoc :unread-stream (count un))
                         (or (seq other) (seq only-lib))
                         (assoc :unexplained (+ (count other) (count only-lib))
                                :examples (vec (take 3 (concat other only-lib)))))])))))))

(defn parts
  "The heap each part of the engine's state holds at the head, dropped in turn: groups of keys not
   resident (pinned), groups no key owns, groups of resident keys, indexes/hot/moved, base rows,
   and the residency directory with the unread and admitted sets — retained history being the
   pinned groups, the unowned ones and the directory."
  [e]
  (let [db (:db e) st (:state @db)
        dir (or (:dir st) {}) evicted (or (:evicted st) #{})
        owner (fn [gkey] (some #(when (or (contains? dir %) (contains? evicted %)) %) gkey))
        gs (for [[rel m] (:rels st) gkey (keys m)] [rel gkey (owner gkey)])
        {pinned :pinned unowned :unowned resident :resident}
        (group-by (fn [[_ _ o]] (cond (nil? o) :unowned (contains? evicted o) :pinned :else :resident)) gs)
        drop! (fn [xs] (swap! db update :state (fn [s] (reduce (fn [s [rel gkey]] (update-in s [:rels rel] dissoc gkey)) s xs))))
        n-dir (count dir)
        h0 (bench/heap-mb)
        _ (drop! pinned) h1 (bench/heap-mb)
        _ (drop! unowned) h2 (bench/heap-mb)
        _ (drop! resident) h3 (bench/heap-mb)
        _ (swap! db update :state assoc :idx {} :hot {} :moved {}) h4 (bench/heap-mb)
        _ (swap! db update :state assoc :base {}) h5 (bench/heap-mb)
        _ (swap! db update :state dissoc :dir :evicted :unread :admitted) h6 (bench/heap-mb)]
    {:heap-mb h0
     :pinned {:mb (- h0 h1) :groups (count pinned)}
     :no-owner {:mb (- h1 h2) :groups (count unowned)}
     :resident {:mb (- h2 h3) :groups (count resident)}
     :indexes-hot-moved-mb (- h3 h4)
     :base-mb (- h4 h5)
     :directory {:mb (- h5 h6) :keys n-dir}
     :left-mb h6}))

(defn run
  [{:keys [home out mode budget-mb sweep]}]
  (let [home (bench/use-home! home)
        head (@#'bench/last-pos home)
        mode (or mode "memory")
        check? (= "check" mode)
        posts (posts-for home head)
        svc (blobcache/service (* 1048576 (if budget-mb (parse-long (str budget-mb)) 64)))
        _ (reset! rv/parse-service svc)
        _ (bench/empty-entry-caches!)
        store-path (str home "-l2b-store-" (System/currentTimeMillis) ".db")
        g (groups/open-store store-path)
        lib (engine-on home (checked declaration) posts g)
        sweep (if sweep (parse-long (str sweep)) 1000)
        plain (when check? (engine-on home (checked across/declaration) posts))
        rels (vec (remove #{:fact} (:order (checked across/declaration))))
        samples (set (when check? (conj (map #(* % (quot head 6)) (range 1 6)) head)))
        out (or out (str home "-l2b-" mode ".edn"))
        res (atom {:home home :head head :mode mode :load-start (load-avg)})
        t0 (System/nanoTime)]
    (println "l2b" mode "over" home "head" head "load" (load-avg))
    (binding [fold/*fetch* (:fetch lib) rv/*fetch* (:fetch lib) group/*undeclared* nil]
      (loop [p 1]
        (when (<= p head)
          (reset! (:cap lib) p)
          (let [r (engine/step! (:e lib))] (when (:failed r) (throw (ex-info "the library engine failed" {:failed (:failed r)}))))
          (when plain
            (reset! (:cap plain) p)
            (let [r (engine/step! (:e plain))] (when (:failed r) (throw (ex-info "the plain engine failed" {:failed (:failed r)})))))
          (when (zero? (mod p sweep)) (engine/sweep! (:e lib)))
          (when (= p (- head 5000))
            (engine/sweep! (:e lib))
            (blobcache/clear! svc)
            (swap! res assoc :heap-5000-before {:pos p :heap-mb (bench/heap-mb)}))
          (when (samples p)
            (engine/sweep! (:e lib))
            (let [c (compare-at (:e lib) (:e plain) rels)]
              (swap! res update :compared (fnil conj []) {:pos p :rels c})
              (println "compared at" p (pr-str (into {} (keep (fn [[r v]] (when (or (:unexplained v) (:failed v)) [r v]))) c)))))
          (recur (inc p)))))
    (engine/sweep! (:e lib))
    (when check?
      ;; keyed reads of 50 evicted workstreams' board rows: each a fault-in on read
      (let [ev (->> (:evicted (:state (engine/value (:e lib)))) (filter #(= :workstream (b/stream-kind %))) sort (take 50))
            diffs (binding [fold/*fetch* (:fetch lib) rv/*fetch* (:fetch lib) group/*undeclared* nil]
                    (vec (for [ws ev :when (not= (engine/read-rel (:e lib) :board-row {:ws ws}) (engine/read-rel (:e plain) :board-row {:ws ws}))] ws)))]
        (swap! res assoc :keyed-reads {:read (count ev) :differ diffs})
        (engine/sweep! (:e lib))))
    (when plain (reset! (:db (:e plain)) nil))
    (let [st (:state (engine/value (:e lib)))
          full (bench/heap-mb)
          _ (blobcache/clear! svc)
          engine-only (bench/heap-mb)]
      (swap! res assoc :heap-mb full :heap-mb-without-parse-service engine-only
             :unread (count (:unread st)) :admitted (count (:admitted st))
             :evicted (count (:evicted st)) :resident (count (remove (or (:evicted st) #{}) (keys (:dir st))))
             :pinned (:pinned st 0) :store (groups/size g)
             :groups (fact-select/group-counts (:e lib))
             :wall-ms (/ (- (System/nanoTime) t0) 1e6) :load-end (load-avg)))
    (let [unexplained (reduce + 0 (for [{:keys [rels]} (:compared @res) [_ v] rels] (+ (:unexplained v 0) (if (:failed v) 1 0))))]
      (swap! res assoc :unexplained (+ unexplained (count (get-in @res [:keyed-reads :differ])))))
    (when-let [b (:heap-5000-before @res)]
      (swap! res assoc :interim-growth-mb-per-1k (/ (Math/round (* 100.0 (/ (- (:heap-mb-without-parse-service @res) (:heap-mb b)) 5.0))) 100.0)))
    (swap! res assoc :parts (parts (:e lib)))
    (groups/close-store! g)
    (doseq [x ["" "-wal" "-shm"]] (.delete (java.io.File. (str store-path x))))
    (println "heap" (:heap-mb @res) "without parse service" (:heap-mb-without-parse-service @res)
             "unexplained" (:unexplained @res) "unread" (:unread @res) "admitted" (:admitted @res))
    (@#'bench/spit-private! out (with-out-str (binding [*print-length* nil *print-level* nil] (pprint/pprint @res))))
    @res))
