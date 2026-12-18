(ns nido.proto.readings.l2b-guard
  "L2b F8 on a copy: the library's heap guard (`nido.libraries.murmur.guard`) around the library's
   engine — R3's declaration with admission and residency (`nido.proto.readings.l2b/declaration`)
   and its per-group store — under the core's production flags (-Xmx4g, G1, a periodic collection
   every 60 s), with the simulated writer of L2a's guard test (`nido.proto.readings.guard/writer!`).

   `guard-lib :home <copy> [:window 3000] [:speed 30] [:hard-mb 2870] [:soft-mb 1480] [:inflate-at 0.3]`

   The writer commits the copy's last :window transactions alone, then with derivation following
   it: the engine stepped to the writer's position, swept and flushed every 500 positions, softened
   to the soft budget there, the guard ticked at every step boundary. From :inflate-at of the window
   on, every evicted key is faulted back in, 8 a step, eviction off, until the guard trips (the
   guard is armed from the window's start: setup steps the imported history). Reported as L2a's:
   commit latency with and without derivation, when the threshold was crossed and the guard tripped,
   the halt, the restart and what the heap was after a collection, and every trip after a restart."
  (:require [clojure.pprint :as pprint]
            [nido.core.fold :as fold]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.guard :as mguard]
            [nido.libraries.murmur.vocab :as mv]
            [nido.proto.readings.bench :as bench]
            [nido.libraries.murmur.parse :as blobcache]
            [nido.proto.readings.group :as group]
            [nido.proto.readings.guard :as g]
            [nido.proto.readings.l2a :as l2a]
            [nido.proto.readings.l2b :as l2b]
            [nido.proto.readings.vocab :as rv]))

(defn run
  [{:keys [home out window speed hard-mb soft-mb inflate-at]}]
  (let [home (bench/use-home! home)
        head (@#'bench/last-pos home)
        num (fn [v d] (if v (parse-double (str v)) d))
        window (long (num window 3000)) speed (num speed 30.0)
        hard-mb (long (num hard-mb 2870)) soft-mb (long (num soft-mb 1480)) inflate-at (num inflate-at 0.3)
        from (- head window)
        txs (@#'g/window-txs home from head)
        lat @#'g/lat-summary
        out (or out (str home "-l2b-guard.edn"))
        scratch (str home "-l2b-writer-" (System/currentTimeMillis) ".db")
        store-path (str home "-l2b-guard-store-" (System/currentTimeMillis) ".db")
        res (atom {:home home :head head :window window :speed speed :hard-mb hard-mb :soft-mb soft-mb
                   :inflate-at inflate-at :max-heap-mb (quot (.maxMemory (Runtime/getRuntime)) 1048576)
                   :jvm-args (vec (.getInputArguments (java.lang.management.ManagementFactory/getRuntimeMXBean)))})]
    (println "guard-lib over" home "window" window "speed" speed "hard" hard-mb "soft" soft-mb)
    (let [committed (atom from) w (g/writer! home scratch txs speed committed (atom false))]
      (.join ^Thread (:thread w))
      (swap! res assoc :writer-alone (lat @(:latencies w)) :writer-alone-error @(:failed w)))
    (let [posts (l2b/posts-for home head)
          svc (blobcache/service (* 64 1048576))
          _ (reset! rv/parse-service svc)
          st (groups/open-store store-path)
          vocab (:ok (mv/vocabulary l2b/declaration))
          {:keys [log cap fetch]} (@#'l2a/open home vocab posts)
          e (engine/engine {:log log :vocab vocab :policies {} :store st})
          gd (atom nil) crossed (atom nil) inflating (atom false) inflated (atom 0) evicting (atom true)
          step-ms (atom [])
          step-to! (fn [target]
                     (binding [fold/*fetch* fetch rv/*fetch* fetch group/*undeclared* nil]
                       (loop []
                         (when @gd (mguard/tick! @gd))
                         (let [pos (get-in (engine/value e) [:state :pos])]
                           (when (and (< pos target) (not (engine/halted? e)))
                             (reset! cap (inc pos))
                             (let [t (System/nanoTime)
                                   r (engine/step! e)]
                               (when (:failed r) (throw (ex-info "the engine failed" {:failed (:failed r)})))
                               (swap! step-ms conj (- (System/nanoTime) t)))
                             (when (zero? (mod (inc pos) 500))
                               (when @evicting (engine/sweep! e))
                               (engine/flush! e)
                               (when (and @gd @evicting) (mguard/soften! @gd)))
                             (when @inflating
                               (let [ks (take 8 (:evicted (:state (engine/value e))))]
                                 (engine/admit! e ks)
                                 (swap! inflated + (count ks))))
                             (when (and @gd (nil? @crossed) (> (g/old-used-mb) hard-mb))
                               (reset! crossed {:at-ms (System/currentTimeMillis) :pos (inc pos) :old-mb (g/old-used-mb)}))
                             (recur))))))]
      (try
        (step-to! from)
        (engine/sweep! e) (engine/flush! e)
        (swap! res assoc :at-window-start {:heap-mb (bench/heap-mb)})
        (println "engine at window start" (:at-window-start @res))
        (reset! gd (mguard/guard {:engine e :hard-mb hard-mb :soft-mb soft-mb :backoff-ms 5000
                                  :on-halt [#(blobcache/empty! svc) #(reset! inflating false) #(reset! evicting true)]}))
        (let [committed (atom from)
              w (g/writer! home scratch txs speed committed (atom false))
              t0 (System/currentTimeMillis)
              inflate-pos (+ from (long (* inflate-at window)))
              halted-since (atom nil)]
          ;; a restart folds the log's tail, whose derivations read blobs: the fetch is bound
          ;; around every tick, as around every step
          (binding [fold/*fetch* fetch rv/*fetch* fetch group/*undeclared* nil]
          (loop []
            (let [c @committed
                  halted (engine/halted? e)]
              (when (and halted (nil? @halted-since)) (reset! halted-since (System/currentTimeMillis)))
              (when-not halted (reset! halted-since nil))
              (cond
                ;; a halt past 15 minutes: the run ends, counted as a failure to fall under soft
                (and halted (< 900000 (- (System/currentTimeMillis) @halted-since)))
                (swap! res assoc :gave-up {:after-collection-mb (mguard/after-collection-mb) :writer-at c})
                (and (not (.isAlive ^Thread (:thread w))) (not halted)
                     (>= (get-in (engine/value e) [:state :pos]) @committed))
                nil
                :else
                (do (when (and (not @inflating) (not (some #(= :halted (:event %)) @(:log @gd))) (>= c inflate-pos))
                      (reset! inflating true) (reset! evicting false)
                      (swap! res assoc :inflate-started {:at-ms (System/currentTimeMillis) :pos c}))
                    (if (or halted (>= (get-in (engine/value e) [:state :pos]) c))
                      (do (mguard/tick! @gd) (Thread/sleep 5))
                      (step-to! c))
                    (recur))))))
          (.join ^Thread (:thread w))
          (swap! res assoc
                 :writer-with-derivation (lat @(:latencies w))
                 :writer-error @(:failed w)
                 :writer-wall-ms (- (System/currentTimeMillis) t0)
                 :crossed @crossed :inflated @inflated :guard-log @(:log @gd)
                 :step (lat @step-ms)
                 :end {:heap-mb (bench/heap-mb) :after-collection-mb (mguard/after-collection-mb)
                       :evicted (count (:evicted (:state (engine/value e))))}))
        (finally
          (some-> @gd mguard/disarm!)
          (groups/close-store! st)
          (doseq [p [store-path scratch] s ["" "-wal" "-shm"]] (.delete (java.io.File. (str p s)))))))
    (let [r @res
          alone (get-in r [:writer-alone :p99-ms]) with (get-in r [:writer-with-derivation :p99-ms])
          glog (:guard-log r)
          trips (filter #(= :threshold (:event %)) glog)
          halts (filter #(= :halted (:event %)) glog)
          restarts (filter #(= :restarted (:event %)) glog)
          first-halt (first halts)]
      (swap! res assoc :verdict
             {:tripped (boolean first-halt)
              :halt-lag-ms (when (and first-halt (:crossed r)) (- (:at first-halt) (get-in r [:crossed :at-ms])))
              :writer-kept-committing (and (nil? (:writer-alone-error r)) (nil? (:writer-error r))
                                           (= window (get-in r [:writer-alone :n]))
                                           (= window (get-in r [:writer-with-derivation :n])))
              :after-drop-below-soft (and (nil? (:gave-up r)) (every? #(< (:after-collection-mb %) soft-mb) restarts))
              :restart-failures (count (filter #(= :restart-failed (:event %)) glog))
              :halts (count halts) :restarts (count restarts) :trips (count trips)
              :halts-after-first-restart (when-let [t (:at (first restarts))] (count (filter #(> (:at %) t) halts)))
              :commit-p99-ratio (when (and alone with (pos? alone)) (/ (Math/round (* 100 (/ with alone))) 100.0))
              :commit-p99-within-100ms (when with (<= with 100))}))
    (println "verdict" (:verdict @res))
    (@#'bench/spit-private! out (with-out-str (binding [*print-length* nil *print-level* nil] (pprint/pprint @res))))
    @res))

(defn -main [& args]
  (let [r (run (@#'bench/parse-args args))
        {:keys [tripped writer-kept-committing after-drop-below-soft halts-after-first-restart
                commit-p99-ratio commit-p99-within-100ms]} (:verdict r)
        inflated? (<= (:inflate-at r) 1.0)
        ok (and writer-kept-committing commit-p99-within-100ms commit-p99-ratio (<= commit-p99-ratio 2.0)
                (or (not inflated?) (and tripped after-drop-below-soft (= 0 halts-after-first-restart))))]
    (shutdown-agents)
    (System/exit (if ok 0 1))))
