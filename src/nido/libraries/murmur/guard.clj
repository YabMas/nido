(ns nido.libraries.murmur.guard
  "The heap guard: an engine's memory bounded within the process it shares.

   HIDES how the heap is watched and what derivation gives back. Two budgets:

   - SOFT: while the heap after a collection is above the soft budget, the coldest resident keys
     (oldest newest fact) are evicted until their estimated charge (`engine/charges`) covers the
     excess — at a sweep, never inside a step.
   - HARD: a collection-usage threshold on the old generation. Crossed, derivation halts at its next
     step boundary (`tick!`): the engine drops everything it holds (`engine/halt!`), every halt hook
     runs (a server cutting its subscribers off, a parse service emptying), and every read answers
     :unavailable while the writer goes on. The pool has one such threshold for the whole process, so
     it is kept at the lowest budget of the guards armed, and each guard trips at its own. Derivation stays halted until the old generation after
     a collection is below the soft budget, then waits a backoff that doubles at each trip, then
     restarts from the engine's store (`engine/restart!`), faulting keys back in on demand.

   What it does not cover: an allocation burst between collections shares the process's memory
   with everything else in it, and the old generation's usage after a collection moves only on a
   mixed or full collection, so a trip and a release can lag the heap."
  (:require [nido.libraries.murmur.engine :as engine])
  (:import (java.lang.management ManagementFactory MemoryNotificationInfo MemoryPoolMXBean MemoryType)
           (javax.management NotificationEmitter NotificationListener)))

(defn- old-pool ^MemoryPoolMXBean []
  (or (first (filter #(and (= MemoryType/HEAP (.getType ^MemoryPoolMXBean %))
                           (.isCollectionUsageThresholdSupported ^MemoryPoolMXBean %)
                           (re-find #"Old|Tenured" (.getName ^MemoryPoolMXBean %)))
                     (ManagementFactory/getMemoryPoolMXBeans)))
      (throw (ex-info "no old-generation pool supports a collection-usage threshold" {}))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :int]]}
  after-collection-mb
  "The old generation's usage after its last collection, in MB."
  []
  (some-> (.getCollectionUsage (old-pool)) .getUsed (quot 1048576)))

(def ^:private kept "How many of its newest events a guard's :log keeps." 100)

(defn- note! [g event]
  (swap! (:log g) (fn [log] (vec (take-last kept (conj log event))))))

(defonce ^:private ^{:doc "The hard budget in bytes of every guard armed in this process, by its listener."}
  armed (atom {}))

(defn- watch!
  "Change which guards are armed by `f` of the budgets by listener and `args`, and set the pool's one
   threshold to the lowest budget left — 0, which turns it off, when none is. The JVM notifies at
   every collection that leaves the pool at or above it, so a guard with a higher budget hears of
   its own crossing too."
  [f & args]
  (locking armed
    (.setCollectionUsageThreshold (old-pool) (long (reduce min (or (vals (apply swap! armed f args)) [0]))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  guard
  "A guard over `(:engine opts)` with a hard threshold of `(:hard-mb opts)` and a soft budget of
   `(:soft-mb opts)`, the first backoff `(:backoff-ms opts)` (5 s by default). `(:on-halt opts)`:
   functions called with no argument when derivation halts. `(:on-trip opts)`: called with none, on
   the JVM's notifying thread, when the hard threshold trips, for a host that blocks while there is
   nothing to step and has to be woken to `tick!`. Armed: the listener is registered."
  [{:keys [engine hard-mb soft-mb backoff-ms on-halt on-trip]}]
  (let [g {:engine engine :hard-mb hard-mb :soft-mb soft-mb :on-halt (vec on-halt)
           :tripped (atom false) :halted-at (atom nil) :backoff (atom (or backoff-ms 5000))
           :log (atom [])}
        pool (old-pool)
        ;; a threshold past what the pool can hold is the pool's maximum: it never trips early
        hard (let [mx (.getMax (.getUsage pool))]
               (cond-> (* hard-mb 1048576) (pos? mx) (min mx)))
        l (reify NotificationListener
            (handleNotification [_ n _]
              (when (= MemoryNotificationInfo/MEMORY_COLLECTION_THRESHOLD_EXCEEDED (.getType n))
                (let [info (MemoryNotificationInfo/from (.getUserData n))
                      used (.getUsed (.getUsage info))]
                  ;; the pool's threshold may be another guard's, lower than this one's
                  (when (and (= (.getName pool) (.getPoolName info)) (<= hard used))
                    (note! g {:at (System/currentTimeMillis) :event :threshold :mb (quot used 1048576)})
                    (reset! (:tripped g) true)
                    (when on-trip (on-trip)))))))]
    (.addNotificationListener ^NotificationEmitter (ManagementFactory/getMemoryMXBean) l nil nil)
    (watch! assoc l hard)
    (assoc g :listener l)))

(defn ^{:malli/schema [:=> [:cat :map] :nil]}
  disarm!
  "Unregister the guard's listener; the guards still armed go on tripping at their own thresholds."
  [g]
  (watch! dissoc (:listener g))
  (.removeNotificationListener ^NotificationEmitter (ManagementFactory/getMemoryMXBean) (:listener g))
  nil)

(defn ^{:malli/schema [:=> [:cat :map] :keyword]}
  tick!
  "At a step boundary: halt derivation if the hard threshold tripped since; restart it once the old
   generation after a collection is below the soft budget and the backoff has passed (the backoff
   then doubles). A trip during the restart halts the next tick. A halt hook that throws is noted in
   the guard's log, and the hooks after it still run. Answers :running, :halted or :restarted."
  [{:keys [engine soft-mb tripped halted-at backoff on-halt] :as g}]
  (cond
    (and @tripped (not (engine/halted? engine)))
    (do (engine/halt! engine)
        ;; before the hooks: whatever they do, the backoff has a time to run from
        (reset! halted-at (System/currentTimeMillis))
        (note! g {:at @halted-at :event :halted})
        (doseq [f on-halt]
          (try (f)
               (catch Throwable t
                 (note! g {:at (System/currentTimeMillis) :event :hook-failed :failed (str t)}))))
        :halted)

    (engine/halted? engine)
    ;; a trip heard while halted is spent, its collection's usage being what `after` reads; cleared
    ;; before that read, so one heard from here on — the restart itself crossing — halts the next tick
    (let [after (do (reset! tripped false) (after-collection-mb))]
      (if (and after (< after soft-mb) (<= (+ @halted-at @backoff) (System/currentTimeMillis)))
        (let [r (engine/restart! engine)
              now (System/currentTimeMillis)]
          (swap! backoff * 2)
          (if-let [f (:failed r)]
            ;; a restart that fails leaves derivation halted, the next attempt a (doubled) backoff on
            (do (note! g {:at now :event :restart-failed :after-collection-mb after :failed f})
                (reset! halted-at now)
                :halted)
            (do (note! g {:at now :event :restarted :after-collection-mb after
                          :backoff-ms (quot @backoff 2) :pos (:ok r)})
                :restarted)))
        :halted))

    :else :running))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  soften!
  "While the old generation after a collection is above the soft budget, evict the coldest resident
   keys until their charge covers the excess. Answers {:evicted n :excess-mb m} (0 when under)."
  [{:keys [engine soft-mb] :as g}]
  (let [after (or (after-collection-mb) 0)
        excess (* (- after soft-mb) 1048576)]
    (if (or (<= excess 0) (engine/halted? engine))
      {:evicted 0 :excess-mb 0}
      (let [cs (sort-by (comp :last-pos val) (engine/charges engine))
            victims (loop [[[k {:keys [bytes]}] & more :as cs] cs acc [] freed 0]
                      (if (or (empty? cs) (>= freed excess)) acc (recur more (conj acc k) (+ freed bytes))))]
        (engine/evict! engine victims)
        (note! g {:at (System/currentTimeMillis) :event :softened :evicted (count victims)
                  :excess-mb (quot excess 1048576)})
        {:evicted (count victims) :excess-mb (quot excess 1048576)}))))
