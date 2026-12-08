(ns nido.libraries.murmur.serve
  "Subscriptions.

   HIDES how a subscription is served. A subscriber names a derived relation, a keyed slice of it
   (`:where`, attribute to value) and where to start: `:now`, or a position its view already
   reflects. It is answered, as messages on a bounded queue of its own:

   - a :snapshot of the slice at a position — unless it resumes from a position the server still
     retains the relation's deltas after, in which case only those deltas;
   - then, for each step, a :delta of the entries that changed its slice, stamped with that step's
     position, or a :progress marker when nothing in it changed;
   - every `:digest-every` steps, right after that step's message, the :digest of its slice at
     that step's position, computed by the client's own canonical serialization, so a client whose
     view disagrees resyncs;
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

(declare ^:private sync-since!)

(defn ^{:malli/schema [:=> [:cat :any [:? :map]] :map]}
  server
  "A subscription server over `engine`. `opts`: `:retain` — how many positions' deltas are kept for
   resuming; `:digest-every` — steps between digests; `:queue` — each subscriber's queue bound;
   `:max-builds` — snapshot builds run at once."
  ([eng] (server eng {}))
  ([eng opts]
   (let [o (merge defaults opts)
         s {:engine eng :opts o :lock (Object.)
            :subs (atom {}) :history (atom []) :inflight (atom {}) :ids (atom 0)
            :since (atom {}) :ident (atom {})
            :builds (Semaphore. (int (:max-builds o)))}]
     (locking (:lock eng) (sync-since! s (engine/value eng)))
     s)))

(defn- sync-since!
  "Bring up to date, from the engine value `v`, the position each relation's retained deltas start
   at: the history holds a relation's deltas only from the position at which it was last made
   maintained, or its definition last changed — positions before it hold none of them, or another
   definition's. Run under the engine's lock, before stepping, so no step falls between."
  [server v]
  (let [{:keys [vocab state]} v
        maintained (:maintained state)
        pos (:pos state)
        ident @(:ident server)]
    (reset! (:ident server) (into {} (map (fn [rel] [rel (get-in vocab [:hashes rel])])) maintained))
    (swap! (:since server)
           (fn [since]
             (into {} (map (fn [rel]
                             [rel (if (and (contains? since rel) (= (get ident rel) (get-in vocab [:hashes rel])))
                                    (get since rel)
                                    pos)]))
                   maintained)))))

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

(defn- unapply
  "The slice's rows before a step, from its rows after it and the step's slice delta."
  [rows delta]
  (reduce-kv (fn [rows k {:keys [op before change]}]
               (case op
                 :added   (dissoc rows k)
                 :removed (assoc rows k before)
                 :changed (assoc rows k (first change))))
             rows delta))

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

(defn- rows-at
  "The rows of `rel` in the slice `where` at the engine value `v`'s position."
  [server v rel where]
  (let [r (engine/read-value (:engine server) v rel where)]
    (if (:failed r) (throw (ex-info (:why (:failed r)) {:failure (:failed r)})) (:ok r))))

(defn- publish-to!
  "Send `sub` every step of `applied`, and after each step that completes `:digest-every` of its
   steps the digest of its slice at that step's position — the rows at the last step, `rows`,
   taken back step by step to it."
  [server {:keys [rel where steps] :as sub} applied rows digest-every]
  (let [n0 @steps
        n (count applied)
        due (set (filter #(zero? (mod (+ n0 (inc %)) digest-every)) (range n)))
        views (when (seq due)
                (loop [i (dec n) rows rows views {}]
                  (if (neg? i)
                    views
                    (recur (dec i)
                           (unapply rows (slice-delta where (get-in applied [i :deltas rel] {})))
                           (cond-> views (due i) (assoc i rows))))))]
    (reset! steps (mod (+ n0 n) digest-every))
    (loop [i 0]
      (when (< i n)
        (let [step (nth applied i)]
          (when (and (send-step! server sub step)
                     (or (not (due i))
                         (offer! server sub {:type :digest :pos (:pos step) :digest (client/digest (get views i))})))
            (recur (inc i))))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  publish!
  "Step the server's engine and publish every position it applied to every subscriber; answers
   what the engine's step answered."
  [server]
  (locking (:lock server)
    (let [eng (:engine server)
          [r v] (locking (:lock eng)
                  (sync-since! server (engine/value eng))
                  (let [r (engine/step! eng)] [r (engine/value eng)]))
          applied (vec (or (:ok r) (:applied r)))
          {:keys [retain digest-every]} (:opts server)]
      (when (seq applied)
        (swap! (:history server) #(vec (take-last retain (into % applied))))
        (doseq [{:keys [rel where] :as sub} (vals @(:subs server))]
          (publish-to! server sub applied
                       (when (<= digest-every (+ @(:steps sub) (count applied))) (rows-at server v rel where))
                       digest-every)))
      r)))

(defn- snapshot-at
  "The rows of `rel` in the slice `where` at the engine's position now, both taken from one engine
   value, built once for every identical request in flight and never more than `:max-builds` at a
   time."
  [server rel where]
  (let [v (engine/value (:engine server))
        pos (get-in v [:state :pos])
        k [rel where pos]
        build (delay (let [^Semaphore s (:builds server)]
                       (.acquire s)
                       (try {:pos pos :rows (rows-at server v rel where)}
                            (finally (.release s)))))
        d (get (swap! (:inflight server) #(if (contains? % k) % (assoc % k build))) k)]
    (try @d (finally (swap! (:inflight server) #(if (identical? (get % k) d) (dissoc % k) %))))))

(defn- keep-maintained!
  "Have the engine maintain `rel`, building it from the engine's value and adopting it only onto
   that value's policies — built again when another adoption came between. Throws ex-info
   carrying the `:failure` when building or adopting it fails, so no subscriber is registered
   against a relation nothing maintains."
  [server rel]
  (let [eng (:engine server)
        fail! (fn [f] (throw (ex-info (:why f) {:failure f})))]
    (loop []
      (let [{:keys [vocab policies state] :as v} (engine/value eng)]
        (when (and (contains? (:plans vocab) rel) (not (contains? (:maintained state) rel)))
          (let [p (assoc policies rel {:policy :eager})
                r (engine/rebuilt vocab p state (:hashes vocab))
                _ (when (:failed r) (fail! (:failed r)))
                a (engine/adopt! eng {:policies p :state (:ok r) :expect v})]
            (cond
              (= :adopt-conflict (get-in a [:failed :rule])) (recur)
              (:failed a) (fail! (:failed a)))))))))

(defn ^{:malli/schema [:=> [:cat :any :keyword :map] :any]}
  subscribe!
  "Subscribe to the derived relation `rel`, its slice `(:where opts)`, from `(:from opts)` — a
   position the subscriber's view reflects, or :now (the default). Answers the subscription,
   whose messages `take!` hands out. A resume is served from the retained deltas only when they
   reach back to that position for `rel` as the engine now defines and maintains it; otherwise
   the subscriber gets a fresh snapshot."
  [server rel {:keys [where from] :or {where {} from :now}}]
  (keep-maintained! server rel)
  (let [eng (:engine server)
        id (swap! (:ids server) inc)
        sub {:id id :rel rel :where where
             :queue (ArrayBlockingQueue. (int (inc (get-in server [:opts :queue]))))
             :last-pos (atom 0) :steps (atom 0)}
        ;; Called under the server's lock and the engine's, with `v` the engine's value then: the
        ;; history then ends at v's position, and no step or adoption moves it meanwhile.
        retained-after? (fn [v p]
                          (let [h @(:history server)
                                now (get-in v [:state :pos])
                                since (get @(:since server) rel)]
                            (and since (<= since p) (<= p now)
                                 (or (= p now) (and (seq h) (<= (:pos (first h)) (inc p)))))))
        catch-up! (fn [p] (doseq [step @(:history server) :when (< p (:pos step))] (send-step! server sub step)))
        under-locks (fn [f] (locking (:lock server)
                              (locking (:lock eng)
                                (let [v (engine/value eng)]
                                  (sync-since! server v)
                                  (f v)))))]
    (or (when (int? from)
          (under-locks
           (fn [v]
             (when (retained-after? v from)
               (reset! (:last-pos sub) from)
               (swap! (:subs server) assoc id sub)
               (catch-up! from)
               sub))))
        (let [{:keys [pos rows]} (snapshot-at server rel where)]
          (under-locks
           (fn [v]
             (if (retained-after? v pos)
               (do (swap! (:subs server) assoc id sub)
                   (offer! server sub {:type :snapshot :pos pos :rows rows})
                   (catch-up! pos))
               (let [rows (rows-at server v rel where)]
                 (swap! (:subs server) assoc id sub)
                 (offer! server sub {:type :snapshot :pos (get-in v [:state :pos]) :rows rows})))
             sub))))))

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
