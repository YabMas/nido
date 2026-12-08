(ns nido.libraries.murmur.serve
  "Subscriptions.

   HIDES how a subscription is served. A subscriber names a derived relation, a keyed slice of it
   (`:where`, attribute to value) and where to start: `:now`, or a position its view already
   reflects. It is answered, as messages on a bounded queue of its own:

   - a :snapshot of the slice at a position — unless it resumes from a position the server still
     retains the deltas after, in which case only those deltas;
   - then, for each step, a :delta of the entries that changed its slice, stamped with that step's
     position, or a :progress marker when nothing in it changed;
   - every `:digest-every` steps, the :digest of its slice, computed by the client's own canonical
     serialization, so a client whose view disagrees resyncs;
   - and, should its queue fill, a :cut-off naming the position to resume from, after which it is
     dropped. A full queue never blocks a step.

   Snapshot builds run at most `:max-builds` at a time, and identical ones — same relation, slice
   and position — are built once and shared. Subscribing to a relation the engine does not keep at
   every step first has it kept (its policy made :eager).

   The transport is the caller's: the server steps the engine with `publish!`, and each subscriber
   takes its messages as data. Every message reflects a whole log prefix, because the engine
   publishes only whole positions and the server publishes a step only after the engine has
   applied it."
  (:require [nido.libraries.murmur.client :as client]
            [nido.libraries.murmur.engine :as engine])
  (:import (java.util.concurrent ArrayBlockingQueue Semaphore TimeUnit)))

(def ^:private defaults {:retain 1024 :digest-every 16 :queue 256 :max-builds 4})

(defn ^{:malli/schema [:=> [:cat :any [:? :map]] :map]}
  server
  "A subscription server over `engine`. `opts`: `:retain` — how many positions' deltas are kept for
   resuming; `:digest-every` — steps between digests; `:queue` — each subscriber's queue bound;
   `:max-builds` — snapshot builds run at once."
  ([eng] (server eng {}))
  ([eng opts]
   (let [o (merge defaults opts)]
     {:engine eng :opts o :lock (Object.)
      :subs (atom {}) :history (atom []) :inflight (atom {}) :ids (atom 0)
      :builds (Semaphore. (int (:max-builds o)))})))

(defn- matches? [where row] (every? (fn [[a v]] (= v (get row a))) where))

(defn- slice-delta
  "The entries of `delta` as a subscriber to the slice `where` sees them: a row moving into the
   slice is :added, one moving out :removed."
  [where delta]
  (reduce-kv (fn [out k {:keys [op before after change] :as e}]
               (let [[b a] (case op :added [nil after] :removed [before nil] :changed change)
                     b (when (and b (matches? where b)) b)
                     a (when (and a (matches? where a)) a)]
                 (cond
                   (and b a) (assoc out k e)
                   b (assoc out k {:op :removed :before b})
                   a (assoc out k {:op :added :after a})
                   :else out)))
             {} delta))

(defn- offer!
  "Queue `msg` for `sub`, or — when its queue has no room left but the one slot kept for it — cut
   it off with the position to resume from. Answers false once the subscriber is cut off."
  [server {:keys [^ArrayBlockingQueue queue id last-pos]} msg]
  (if (< 1 (.remainingCapacity queue))
    (do (.offer queue msg)
        (when-let [p (:pos msg)] (reset! last-pos p))
        true)
    (do (.offer queue {:type :cut-off :resume-from @last-pos})
        (swap! (:subs server) dissoc id)
        false)))

(defn- send-step! [server {:keys [rel where] :as sub} {:keys [pos deltas]}]
  (let [d (slice-delta where (get deltas rel {}))]
    (offer! server sub (if (seq d) {:type :delta :pos pos :delta d} {:type :progress :pos pos}))))

(defn- rows-now [server rel where]
  (let [r (engine/read-rel (:engine server) rel where)]
    (if (:failed r) (throw (ex-info (:why (:failed r)) {:failure (:failed r)})) (:ok r))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  publish!
  "Step the server's engine and publish every position it applied to every subscriber; answers
   what the engine's step answered."
  [server]
  (locking (:lock server)
    (let [r (engine/step! (:engine server))
          applied (or (:ok r) (:applied r))
          {:keys [retain digest-every]} (:opts server)]
      (when (seq applied)
        (swap! (:history server) #(vec (take-last retain (into % applied))))
        (doseq [step applied
                sub (vals @(:subs server))]
          (send-step! server sub step))
        (let [pos (:pos (peek applied))]
          (doseq [{:keys [rel where steps] :as sub} (vals @(:subs server))]
            (when (<= digest-every (swap! steps + (count applied)))
              (reset! steps 0)
              (offer! server sub {:type :digest :pos pos :digest (client/digest (rows-now server rel where))})))))
      r)))

(defn- snapshot-at
  "The rows of `rel` in the slice `where` at the engine's position now, built once for every
   identical request in flight and never more than `:max-builds` at a time."
  [server rel where]
  (let [pos (get-in @(:db (:engine server)) [:state :pos])
        k [rel where pos]
        build (delay (let [^Semaphore s (:builds server)]
                       (.acquire s)
                       (try {:pos pos :rows (rows-now server rel where)}
                            (finally (.release s)))))
        d (get (swap! (:inflight server) #(if (contains? % k) % (assoc % k build))) k)]
    (try @d (finally (swap! (:inflight server) #(if (identical? (get % k) d) (dissoc % k) %))))))

(defn- keep-maintained! [server rel]
  (let [eng (:engine server)
        {:keys [vocab policies state]} @(:db eng)]
    (when (and (contains? (:plans vocab) rel) (not (contains? (:maintained state) rel)))
      (let [p (assoc policies rel {:policy :eager})
            r (engine/rebuilt vocab p state (:hashes vocab))]
        (when (:ok r) (engine/adopt! eng {:policies p :state (:ok r)}))))))

(defn ^{:malli/schema [:=> [:cat :any :keyword :map] :any]}
  subscribe!
  "Subscribe to the derived relation `rel`, its slice `(:where opts)`, from `(:from opts)` — a
   position the subscriber's view reflects, or :now (the default). Answers the subscription,
   whose messages `take!` hands out."
  [server rel {:keys [where from] :or {where {} from :now}}]
  (keep-maintained! server rel)
  (let [id (swap! (:ids server) inc)
        sub {:id id :rel rel :where where
             :queue (ArrayBlockingQueue. (int (inc (get-in server [:opts :queue]))))
             :last-pos (atom 0) :steps (atom 0)}
        engine-pos #(get-in @(:db (:engine server)) [:state :pos])
        retained-after? (fn [p] (let [h @(:history server)]
                                  (and (<= p (engine-pos))
                                       (or (= p (engine-pos)) (and (seq h) (<= (:pos (first h)) (inc p)))))))
        catch-up! (fn [p] (doseq [step @(:history server) :when (< p (:pos step))] (send-step! server sub step)))]
    (or (when (int? from)
          (locking (:lock server)
            (when (retained-after? from)
              (reset! (:last-pos sub) from)
              (swap! (:subs server) assoc id sub)
              (catch-up! from)
              sub)))
        (let [{:keys [pos rows]} (snapshot-at server rel where)]
          (locking (:lock server)
            (swap! (:subs server) assoc id sub)
            (if (retained-after? pos)
              (do (offer! server sub {:type :snapshot :pos pos :rows rows})
                  (catch-up! pos))
              (offer! server sub {:type :snapshot :pos (engine-pos) :rows (rows-now server rel where)}))
            sub)))))

(defn ^{:malli/schema [:=> [:cat :map :int] [:maybe :map]]}
  take!
  "The subscription's next message, waiting up to `timeout-ms` for one; nil when none came."
  [sub timeout-ms]
  (.poll ^ArrayBlockingQueue (:queue sub) (long timeout-ms) TimeUnit/MILLISECONDS))

(defn ^{:malli/schema [:=> [:cat :map :map] :nil]}
  unsubscribe!
  "Stop serving a subscription."
  [server sub]
  (swap! (:subs server) dissoc (:id sub))
  nil)
