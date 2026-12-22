(ns tasks.nido-queues-cmd
  "`bb nido:queues:show` — what the factory's Jobs wait on now, for an agent or a person without
   the dashboard: each resource of the catalogue a Job holds or waits on — its capacity, its
   holders and how long they have held it, its waiters in the order they will be admitted — the
   machine's gate, its memory and its CPU, and how long each JobType waited to start over the last
   day.

   It prints what `nido.coordinator.view.queues/read-at` answers and computes no figure of its own.

   Ends in -cmd because its path, nido:queues, would otherwise pair with the view's namespace."
  (:require
   [clojure.string :as str]
   [nido.coordinator.view.queues :as view]))

(defn- dur
  "Milliseconds as a person reads a wait: 850ms, 12s, 4m, 2h05."
  [ms]
  (cond
    (nil? ms)       "—"
    (< ms 1000)     (str ms "ms")
    (< ms 60000)    (str (quot ms 1000) "s")
    (< ms 3600000)  (str (quot ms 60000) "m")
    :else           (format "%dh%02d" (quot ms 3600000) (quot (mod ms 3600000) 60000))))

(defn- gib [b] (if b (format "%.1f GiB" (/ (double b) 1073741824)) "?"))

(defn- cores [c] (if c (format "%.1f cores" (/ (double c) 100)) "?"))

(defn- who
  "A holder or waiter as one line's subject: its stream, and its Job and JobType when it names one."
  [{:keys [ws job type by]}]
  (str ws (when job (str "  " job)) (when type (str "  " (name type)))
       (when (and by (not= :job by)) (str "  (held by its " (name by) ")"))))

(defn- print-resource [{:keys [resource capacity held machine-scope? full? holders waiting]}]
  (println (str resource "  "
                (cond machine-scope? "machine-scope — the machine's gate below decides it"
                      capacity       (str held "/" capacity (when full? " · full"))
                      :else          (str held " held, no capacity declared"))))
  (doseq [h holders]
    (println (str "  holds    " (who h) (when (:amount h) (str "  " (cores (:amount h)))) "  for " (dur (:for-ms h)))))
  (doseq [w waiting]
    (println (str "  waits #" (:position w) "  " (who w) (some->> (:class w) name (str "  "))
                  (when (:amount w) (str "  " (cores (:amount w))))
                  "  " (name (:state w)) " for " (dur (:for-ms w))
                  (when (:backing-off? w) "  (backing off)")))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  show-cmd
  "Print the queues now."
  [& _args]
  (let [{:keys [resources unreadable gate queue-times times-unreadable times-left-out]} (view/read-at (System/currentTimeMillis))]
    (println "── Catalogue")
    (cond
      unreadable        (println (str "  unreadable: " unreadable))
      (empty? resources) (println "  nothing holds or waits on any resource")
      :else             (doseq [r resources] (print-resource r)))
    (println)
    (println "── Machine gate (machine-wide, every clutch)")
    (let [{:keys [measured? unmeasured available-bytes pressure cpu leases waiters]} gate]
      (println (str "  " (if measured? "measured" (str "UNMEASURED — could not read " (str/join ", " (map name (sort unmeasured)))))
                    " · available " (gib available-bytes)
                    " · pressure " (if pressure (format "%.2f" pressure) "?")
                    " · " (count leases) " leases · " (count waiters) " waiting"))
      (println (str "  CPU: capacity " (cores (:capacity cpu)) " · load " (cores (:load cpu))
                    " · reserved " (cores (:reserved cpu))))
      (doseq [{:keys [kind holder] c :cpu x :excess} leases :when c]
        (println (str "  holds  " (name kind) "  " (cores c) (when x (str " (" (cores x) " beyond its parent)"))
                      "  pid " holder)))
      (doseq [{:keys [kind priority holder] c :cpu} waiters]
        (println (str "  waits  " (name kind) "  priority " priority (when c (str "  " (cores c))) "  pid " holder))))
    (println)
    (println "── Queue time by JobType, last day")
    (doseq [{:keys [source why]} times-left-out] (println (str "  left out: " source " — " why)))
    (cond
      times-unreadable    (println (str "  unreadable: " times-unreadable))
      (empty? queue-times) (println "  no Job ended in the last day")
      :else
      (do (println (format "  %-24s %6s %8s %8s %8s" "type" "jobs" "p50" "p95" "max"))
          (doseq [{:keys [type jobs p50-ms p95-ms max-ms]} queue-times]
            (println (format "  %-24s %6d %8s %8s %8s" (name type) jobs (dur p50-ms) (dur p95-ms) (dur max-ms))))))))
