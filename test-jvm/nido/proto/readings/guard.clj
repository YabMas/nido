(ns nido.proto.readings.guard
  "L2a F8: the heap guard around the bounded host (`nido.proto.readings.bounded`), and its test
   under the core's production flags (-Xmx4g, G1, -XX:G1PeriodicGCInterval=60000) with a simulated
   writer committing beside derivation.

   - SOFT: every resident stream is charged a structural estimate of the groups it holds
     (`blobcache/charge`), recomputed at each sweep for the streams a step repaired since; while the
     total exceeds the soft budget the coldest resident streams (oldest newest fact) are evicted.
   - HARD: a collection-usage threshold on the old-generation pool (`MemoryPoolMXBean`). Once
     crossed, derivation halts at its next step boundary and drops everything it holds — the
     engine's groups and indexes, the parse service's entries — and every read answers
     :unavailable. The writer goes on. Derivation stays halted until the old generation's usage
     after a collection is below the soft budget, waits a backoff that doubles at each trip, and
     restarts from the per-group store at the position of its last flush, every stream evicted,
     faulting each in on demand. The store is written as a snapshot for this (`:snapshot?`): every
     group a step repaired is written, or deleted, at each sweep.

   `guard :home <copy> [:window 3000] [:speed 30] [:hard-mb 2870] [:soft-mb 1480] [:inflate-at 0.3]`
   runs the writer alone over the last :window positions of the copy (committing each into a
   scratch log at its recorded spacing, :speed times faster), then the writer with derivation
   following it, the host stepped and swept as in `l2a`; at :inflate-at of the window it inflates
   the engine — every evicted stream faulted back in, a few per step, eviction off — until the
   guard trips. Reported: commit latency with and without derivation, when the threshold was
   crossed and when the trip fired, heap after collection after the drop, trips, restarts.

   Not covered (r5 §3.2): an allocation burst between collections still shares the OOM domain."
  (:require [clojure.pprint :as pprint]
            [nido.core.fold :as fold]
            [nido.core.vocab :as cv]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.vocab :as mv]
            [nido.proto.readings.bench :as bench]
            [nido.libraries.murmur.parse :as blobcache]
            [nido.proto.readings.bounded :as b]
            [nido.proto.readings.groupstore :as gs]
            [nido.proto.readings.l2a :as l2a]
            [nido.proto.readings.vocab :as rv])
  (:import (java.lang.management ManagementFactory MemoryNotificationInfo MemoryPoolMXBean MemoryType)
           (javax.management NotificationEmitter NotificationListener)))

;; ── the old generation ───────────────────────────────────────────────────────

(defn old-pool
  "The heap pool whose collection usage the hard guard watches: G1's old generation."
  ^MemoryPoolMXBean []
  (or (first (filter #(and (= MemoryType/HEAP (.getType ^MemoryPoolMXBean %))
                           (.isCollectionUsageThresholdSupported ^MemoryPoolMXBean %)
                           (re-find #"Old" (.getName ^MemoryPoolMXBean %)))
                     (ManagementFactory/getMemoryPoolMXBeans)))
      (throw (ex-info "no old-generation pool supports a collection-usage threshold" {}))))

(defn after-gc-mb
  "The old generation's usage after its last collection, in MB (G1 updates it on a mixed or full
   collection)."
  []
  (some-> (.getCollectionUsage (old-pool)) .getUsed (quot 1048576)))

(defn old-used-mb
  "The old generation's usage now, collected or not, in MB."
  []
  (quot (.getUsed (.getUsage (old-pool))) 1048576))

(defn arm!
  "Set the hard threshold at `hard-mb` on the old generation and call `on-trip` (with the usage
   notified) each time a collection leaves it above. Answers the listener, to disarm."
  [hard-mb on-trip]
  (let [pool (old-pool)
        mx (ManagementFactory/getMemoryMXBean)
        l (reify NotificationListener
            (handleNotification [_ n _]
              (when (= MemoryNotificationInfo/MEMORY_COLLECTION_THRESHOLD_EXCEEDED (.getType n))
                (on-trip (quot (.getUsed (.getUsage (MemoryNotificationInfo/from (.getUserData n)))) 1048576)))))]
    (.setCollectionUsageThreshold pool (* hard-mb 1048576))
    (.addNotificationListener ^NotificationEmitter mx l nil nil)
    l))

(defn disarm! [l]
  (.removeNotificationListener ^NotificationEmitter (ManagementFactory/getMemoryMXBean) l))

;; ── the soft budget ──────────────────────────────────────────────────────────

(defn charges
  "Per resident stream, a structural estimate of the bytes its groups hold, recomputed for the
   streams `dirty-streams` names and for every resident stream `prior` holds no charge for, and
   carried from `prior` for the rest."
  [h prior dirty-streams]
  (let [dir @(:dir h)
        ;; a resident stream with no charge yet (new, or faulted back in since) is measured too
        dirty-streams (into (set dirty-streams)
                            (for [[s {:keys [st]}] dir :when (and (= :resident st) (not (contains? prior s)))] s))
        st (:state @(:db (:engine h)))
        by-stream (when (seq dirty-streams)
                    (reduce (fn [acc [rel gs]]
                              (reduce (fn [acc [gkey g]]
                                        (if-let [s (some #(when (contains? dirty-streams %) %) gkey)]
                                          (update acc s (fnil + 0) (blobcache/charge (dissoc g :trace)))
                                          acc))
                                      acc gs))
                            {} (:rels st)))]
    (into {} (for [[s {:keys [st]}] dir :when (= :resident st)]
               [s (if (contains? dirty-streams s) (get by-stream s 0) (get prior s 0))]))))

(defn soft-evict!
  "Evict the coldest resident streams until the charged total is within `budget` bytes. Answers
   the streams evicted."
  [h charge budget]
  (let [total (reduce + 0 (vals charge))]
    (if (<= total budget)
      #{}
      (let [dir @(:dir h)
            coldest (sort-by #(get-in dir [% :last-pos] 0) (keys charge))
            victims (loop [[s & more] coldest acc #{} t total]
                      (if (or (nil? s) (<= t budget)) acc (recur more (conj acc s) (- t (get charge s 0)))))]
        (b/evict! h victims)
        victims))))

;; ── the writer ───────────────────────────────────────────────────────────────

(defn- window-txs
  "The copy's transactions after `from` up to `head`, each with its recorded commit time."
  [home from head]
  (let [lg (mlog/open (str home "/core/murmur.db") (:ok (mv/vocabulary cv/declaration)) {:read-only true})]
    (try (vec (for [tx (mlog/read-from lg from {:limit (- head from)})]
                (assoc tx :at (some #(when (= :tx-meta (:rel %)) (get-in % [:row :at])) (:changes tx)))))
         (finally (mlog/close! lg)))))

(defn writer!
  "A thread committing `txs` into a fresh scratch log at `path` (the core's vocabulary, its blobs
   read from the copy, fsync per commit as the core's log does), each at its recorded spacing divided
   by `speed` (a gap with no recorded time counts 1 s), setting `committed` to each position the
   copy names as it commits it. Answers {:thread :latencies (an atom of ns) :failed (an atom of the
   error that stopped it, or nil)}."
  [home path txs speed committed stop?]
  (doseq [s ["" "-wal" "-shm"]] (.delete (java.io.File. (str path s))))
  (let [v (:ok (mv/vocabulary cv/declaration))
        copy (mlog/open (str home "/core/murmur.db") v
                        {:read-only true :blobs (blob/directory (str home "/core/blobs") {:root home})})
        lg (mlog/open path v {:blobs (:blobs copy)})
        lat (atom [])
        failed (atom nil)
        t (Thread.
           ^Runnable
           (fn []
             (try
               (loop [[tx & more] txs prev-at nil]
                 (when (and tx (not @stop?))
                   (let [gap (if (and prev-at (:at tx)) (max 0 (- (:at tx) prev-at)) 1000)]
                     (Thread/sleep (long (/ gap speed)))
                     (let [t0 (System/nanoTime)
                           r (mlog/append! lg (vec (:changes tx)))]
                       (swap! lat conj (- (System/nanoTime) t0))
                       (when (:failed r) (throw (ex-info "the writer's append failed" r)))
                       (reset! committed (:pos tx)))
                     (recur more (or (:at tx) prev-at)))))
               (catch Throwable t (reset! failed (str t)))
               (finally (mlog/close! lg) (mlog/close! copy)))))]
    (.start t)
    {:thread t :latencies lat :failed failed}))

(defn- pct [xs p] (when (seq xs) (let [v (vec (sort xs))] (nth v (min (dec (count v)) (int (* p (count v))))))))
(defn- ms [ns] (when ns (/ (Math/round (/ ns 1e4)) 100.0)))
(defn- lat-summary [xs] {:n (count xs) :p50-ms (ms (pct xs 0.5)) :p99-ms (ms (pct xs 0.99)) :max-ms (ms (when (seq xs) (apply max xs)))})

;; ── the test ─────────────────────────────────────────────────────────────────

(defn run
  [{:keys [home out window speed hard-mb soft-mb inflate-at]}]
  (let [home (bench/use-home! home)
        head (@#'bench/last-pos home)
        num (fn [v d] (if v (parse-double (str v)) d))
        window (long (num window 3000)) speed (num speed 30.0)
        hard-mb (long (num hard-mb 2870)) soft-mb (long (num soft-mb 1480)) inflate-at (num inflate-at 0.3)
        from (- head window)
        txs (window-txs home from head)
        out (or out (str home "-l2a-guard.edn"))
        scratch (str home "-l2a-writer-" (System/currentTimeMillis) ".db")
        res (atom {:home home :head head :window window :speed speed :hard-mb hard-mb :soft-mb soft-mb
                   :inflate-at inflate-at
                   :max-heap-mb (quot (.maxMemory (Runtime/getRuntime)) 1048576)
                   :jvm-args (vec (.getInputArguments (ManagementFactory/getRuntimeMXBean)))})]
    (println "guard over" home "window" window "speed" speed "hard" hard-mb "soft" soft-mb)
    ;; 1. the writer alone
    (let [committed (atom from) stop? (atom false)
          w (writer! home scratch txs speed committed stop?)]
      (.join ^Thread (:thread w))
      (swap! res assoc :writer-alone (lat-summary @(:latencies w)) :writer-alone-error @(:failed w))
      (println "writer alone" (:writer-alone @res)))
    ;; 2. the host stepped to the window's start, bounded, its store a snapshot
    (let [posts (@#'nido.proto.readings.measure/posts-for home head)
          svc (blobcache/service (* 64 1048576))
          _ (reset! rv/parse-service svc)
          h (assoc (l2a/host-on home {:idle-days 7.0 :posts posts}) :snapshot? true)
          fetch (:fetch h)
          trips (atom []) halted (atom false)
          listener (atom nil)
          crossed (atom nil) charge (atom {})
          inflating (atom false) inflated (atom 0) restarts (atom []) backoff (atom 5000)
          step-ms (atom []) evicting (atom true)
          sweep! (fn [p]
                   (let [dirty-streams (set (keep (fn [[_ gkey]] (some #(when (string? %) %) gkey)) @(:dirty h)))]
                     (when @evicting (b/evict-due! h))
                     (b/flush! h)
                     (reset! charge (charges h @charge dirty-streams))
                     (when @evicting (soft-evict! h @charge (* soft-mb 1048576)))))
          step-to! (fn [target]
                     (binding [fold/*fetch* fetch rv/*fetch* fetch]
                       (loop []
                         (let [pos (get-in @(:db (:engine h)) [:state :pos])]
                           (when (and (< pos target) (not @halted))
                             (reset! (:cap h) (inc pos))
                             (let [t (System/nanoTime)]
                               (b/step! h)
                               (swap! step-ms conj (- (System/nanoTime) t)))
                             (when (zero? (mod (inc pos) 500)) (sweep! (inc pos)))
                             (when @inflating
                               ;; inflate: fault every evicted stream back in, a few per step
                               (doseq [s (take 8 (for [[s {:keys [st]}] @(:dir h) :when (= :evicted st)] s))]
                                 (b/fault-in! h s :read)
                                 (swap! inflated inc)))
                             (when (and @inflating (nil? @crossed) (> (old-used-mb) hard-mb))
                               (reset! crossed {:at-ms (System/currentTimeMillis) :pos (inc pos) :old-mb (old-used-mb)}))
                             (recur))))))]
      (try
        (step-to! from)
        (sweep! from)
        (swap! res assoc :at-window-start {:heap-mb (bench/heap-mb) :directory (:by-state (b/directory-stats h))})
        (println "host at window start" (:at-window-start @res))
        ;; armed from the window on: the setup steps the imported history, which is not the test
        (reset! listener (arm! hard-mb (fn [mb] (swap! trips conj {:at-ms (System/currentTimeMillis) :notified-mb mb})
                                         (reset! halted true))))
        ;; 3. the writer with derivation following it
        (let [committed (atom from) stop? (atom false)
              w (writer! home scratch txs speed committed stop?)
              t0 (System/currentTimeMillis)
              inflate-pos (+ from (long (* inflate-at window)))]
          (loop []
            (let [c @committed]
              (cond
                @halted
                (let [t-halt (System/currentTimeMillis)]
                  (b/drop-all! h) (blobcache/empty! svc)
                  (reset! inflating false)
                  (reset! evicting true)
                  ;; hysteresis: halted until the old generation after a collection is under soft.
                  ;; The test waits 15 minutes at most; past that derivation stays halted — it never
                  ;; restarts above the soft budget — and the run ends, counted as a failure to fall.
                  (loop [] (when (and (< (- (System/currentTimeMillis) t-halt) 900000)
                                      (let [a (after-gc-mb)] (or (nil? a) (>= a soft-mb))))
                             (Thread/sleep 250) (recur)))
                  (let [after (after-gc-mb) t-low (System/currentTimeMillis)]
                    (if (or (nil? after) (>= after soft-mb))
                      (do (swap! restarts conj {:halted-ms (- t-low t-halt) :after-gc-mb after :gave-up true
                                                :writer-at c :at-ms t-low})
                          nil)
                      (do (Thread/sleep @backoff)
                          (b/restart! h @(:flushed h))
                          (swap! restarts conj {:halted-ms (- t-low t-halt) :after-gc-mb after :backoff-ms @backoff
                                                :restarted-at-pos @(:flushed h) :writer-at c
                                                :at-ms (System/currentTimeMillis)})
                          (swap! backoff * 2)
                          (reset! halted false)
                          (recur)))))
                ;; the writer is done — all of the window committed, or it failed part way (its
                ;; error is kept, and the run fails: not every transaction committed) — and
                ;; derivation has reached what it committed
                (and (not (.isAlive ^Thread (:thread w)))
                     (>= (get-in @(:db (:engine h)) [:state :pos]) @committed))
                nil
                :else
                (do (when (and (not @inflating) (empty? @trips) (>= c inflate-pos))
                      (reset! inflating true) (reset! evicting false)
                      (swap! res assoc :inflate-started {:at-ms (System/currentTimeMillis) :pos c}))
                    (if (< (get-in @(:db (:engine h)) [:state :pos]) c)
                      (step-to! c)
                      (Thread/sleep 5))
                    (recur)))))
          (.join ^Thread (:thread w))
          (swap! res assoc
                 :writer-with-derivation (lat-summary @(:latencies w))
                 :writer-error @(:failed w)
                 :writer-wall-ms (- (System/currentTimeMillis) t0)
                 :crossed @crossed :trips @trips :restarts @restarts :inflated @inflated
                 :step (lat-summary @step-ms)
                 :end {:heap-mb (bench/heap-mb) :after-gc-mb (after-gc-mb)
                       :directory (:by-state (b/directory-stats h)) :host @(:stats h)}))
        (finally
          (some-> @listener disarm!)
          (gs/close! (:store h))
          (doseq [p [(get-in h [:store :path]) scratch] s ["" "-wal" "-shm"]] (.delete (java.io.File. (str p s)))))))
    (let [r @res
          alone (get-in r [:writer-alone :p99-ms]) with (get-in r [:writer-with-derivation :p99-ms])
          first-trip (first (:trips r))]
      (swap! res assoc :verdict
             {:tripped (boolean first-trip)
              :trip-lag-ms (when (and first-trip (:crossed r)) (- (:at-ms first-trip) (get-in r [:crossed :at-ms])))
              :writer-kept-committing (and (nil? (:writer-alone-error r)) (nil? (:writer-error r))
                                           (= window (get-in r [:writer-alone :n]))
                                           (= window (get-in r [:writer-with-derivation :n])))
              :after-drop-below-soft (every? #(and (not (:gave-up %)) (< (:after-gc-mb %) soft-mb)) (:restarts r))
              :trips (count (:trips r))
              :halts (count (:restarts r))
              ;; no oscillation: no trip once derivation restarted
              :trips-after-first-restart (when-let [t (:at-ms (first (:restarts r)))]
                                           (count (filter #(> (:at-ms %) t) (:trips r))))
              :commit-p99-ratio (when (and alone with (pos? alone)) (/ (Math/round (* 100 (/ with alone))) 100.0))
              :commit-p99-within-100ms (when with (<= with 100))}))
    (println "verdict" (:verdict @res))
    (@#'bench/spit-private! out (with-out-str (binding [*print-length* nil *print-level* nil] (pprint/pprint @res))))
    (println "results written to" out)
    @res))

(defn passed?
  "Whether the run met what it tested: the writer committed every transaction within the commit
   bound (≤ 2× alone, ≤ 100 ms p99); and, where it inflated the engine (:inflate-at ≤ 1), the guard
   tripped, derivation recovered below the soft budget every time, and no trip followed a restart."
  [{:keys [verdict inflate-at]}]
  (let [{:keys [tripped writer-kept-committing after-drop-below-soft trips-after-first-restart
                commit-p99-ratio commit-p99-within-100ms]} verdict]
    (boolean (and writer-kept-committing commit-p99-within-100ms
                  commit-p99-ratio (<= commit-p99-ratio 2.0)
                  (or (and inflate-at (< 1.0 inflate-at))
                      (and tripped after-drop-below-soft (= 0 trips-after-first-restart)))))))

(defn -main [& args]
  (let [opts (@#'bench/parse-args args)
        r (run opts)]
    (shutdown-agents)
    (System/exit (if (passed? r) 0 1))))
