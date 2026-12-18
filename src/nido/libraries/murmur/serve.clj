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
     view disagrees resyncs — computed once per relation, slice, position and definition within a
     publish, and shared by every subscriber it is due to;
   - and, should its queue fill or its relation be redefined or stop being maintained, a :cut-off
     naming the position to resume from, after which it is dropped. A full queue never blocks a
     step.

   A key the engine starts reading outside a step changes a relation at a position already served:
   a live subscriber whose slice it changed is sent a fresh :snapshot at that position, and a view at
   that position is never resumed from the deltas after it.

   Every snapshot build, whoever it is for, runs at most `:max-builds` at a time, and identical ones — same relation, slice,
   position and definition hash — are built once and shared; none runs under the engine's lock. Subscribing to a relation the engine does not keep at
   every step first has it kept (its policy made :eager).

   The transport is the caller's: the server steps the engine with `publish!`, and each subscriber
   takes its messages as data. Every message reflects a whole log prefix, because the engine
   publishes only whole positions and the server publishes a step only after the engine has
   applied it."
  (:require [nido.libraries.murmur.client :as client]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as log])
  (:import (java.util.concurrent ArrayBlockingQueue Semaphore TimeUnit)))

(def ^:private defaults {:retain 1024 :digest-every 16 :queue 256 :max-builds 4})

(declare ^:private sync-since! ^:private slice-delta)

(def ^:private ^:dynamic *shared*
  "Within one publish: what one subscriber computed that another of the same relation, slice and
   definition, at the same position, would compute again — the slice's rows and its digests — keyed
   [what rel where pos hash]. A digest is a pure function of those, so it is computed once and
   shared, as identical snapshot builds are."
  nil)

(defn ^{:malli/schema [:=> [:cat :any [:? :map]] :map]}
  server
  "A subscription server over `engine`. `opts`: `:retain` — how many positions' deltas are kept for
   resuming; `:digest-every` — steps between digests; `:queue` — each subscriber's queue bound;
   `:max-builds` — snapshot builds run at once."
  ([eng] (server eng {}))
  ([eng opts]
   (let [o (merge defaults opts)
         s {:engine eng :opts o :lock (Object.)
            :subs (atom {}) :history (atom clojure.lang.PersistentQueue/EMPTY) :inflight (atom {}) :ids (atom 0)
            :since (atom {})
            :builds (Semaphore. (int (:max-builds o)))}]
     (locking (:lock eng) (sync-since! s (engine/value eng)))
     s)))

(defn- cut-off!
  "Tell `sub` the position to resume from, and drop it."
  [server {:keys [^ArrayBlockingQueue queue id last-pos]}]
  (.offer queue {:type :cut-off :resume-from @last-pos})
  (swap! (:subs server) dissoc id))

(defn- sync-since!
  "Bring up to date, from the engine value `v`, each maintained relation's span: `{:from p :hash h
   :admissions n}`,
   the definition hash `h` its retained deltas were emitted under and the position `p` they start
   at — the position at which it was last made maintained or redefined; positions before it hold
   none of its deltas, or another definition's. The span is the one key every judgement of a view
   reads: a resume or a snapshot is carried forward only within it, and a live subscriber whose
   relation's span changed — redefined, at whatever position, or no longer maintained — is cut
   off with the position to resume from, which then answers it a fresh snapshot. A span also starts
   again when the engine admitted keys into the relation outside a step, `n` counting how often:
   there a live subscriber whose slice those changed is owed its snapshot anew, not cut off: answers
   those, for the caller to send `v`'s rows (`send-snapshots!`) once it has let the engine's lock go
   and before any later step reaches them. Run under the engine's lock, before stepping, so no step
   falls between."
  [server v]
  (let [{:keys [vocab state]} v
        pos (:pos state)
        span @(:since server)
        span' (into {} (map (fn [rel]
                              (let [now {:hash (get-in vocab [:hashes rel]) :admissions (get-in state [:admission-n rel] 0)}]
                                [rel (if (= now (dissoc (get span rel) :from)) (get span rel) (assoc now :from pos))])))
                    (:maintained state))]
    (reset! (:since server) span')
    (reduce (fn [owed {:keys [rel where] :as sub}]
              (let [was (get span rel) is (get span' rel)]
                (cond
                  (= was is) owed
                  (and was is (= (:hash was) (:hash is)))
                  (let [deltas (get-in state [:admission-rows rel])]
                    (cond-> owed
                      (or (empty? deltas) (some #(seq (slice-delta where %)) deltas)) (conj sub)))
                  :else (do (cut-off! server sub) owed))))
            [] (vals @(:subs server)))))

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
  [server {:keys [^ArrayBlockingQueue queue last-pos] :as sub} msg]
  (if (< 1 (.remainingCapacity queue))
    (do (.offer queue msg)
        (when-let [p (:pos msg)] (reset! last-pos p))
        true)
    (do (cut-off! server sub) false)))

(defn- send-step! [server {:keys [rel where] :as sub} {:keys [pos deltas]}]
  (let [d (slice-delta where (get deltas rel {}))]
    (offer! server sub (if (seq d) {:type :delta :pos pos :delta d} {:type :progress :pos pos}))))

(defn- shared [k f]
  (if-let [a *shared*]
    (if-let [e (find @a k)] (val e) (let [v (f)] (swap! a assoc k v) v))
    (f)))

(defn- rows-at
  "The rows of `rel` in the slice `where` at the engine value `v`'s position."
  [server v rel where]
  (shared [:rows rel where (get-in v [:state :pos]) (get-in v [:vocab :hashes rel])]
          #(let [r (engine/read-value (:engine server) v rel where)]
             (if (:failed r) (throw (ex-info (:why (:failed r)) {:failure (:failed r)})) (:ok r)))))

(defn- publish-to!
  "Send `sub` every step of `applied`, and after each step that completes `:digest-every` of its
   steps the digest of its slice at that step's position — the rows at the last step, `rows`,
   taken back step by step to it."
  [server {:keys [rel where steps] :as sub} applied rows digest-every hash]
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
                         (offer! server sub {:type :digest :pos (:pos step)
                                             :digest (shared [:digest rel where (:pos step) hash]
                                                             #(client/digest (get views i)))})))
            (recur (inc i))))))))

(defn- deliver!
  "Send `sub` the steps `applied`, ending at the engine value `v`'s position, with its digests —
   the one way a step reaches a subscriber, whether published, caught up on a resume or replayed
   after a snapshot, so every step it is sent counts toward its next digest."
  [server {:keys [rel where steps] :as sub} applied v]
  (let [digest-every (get-in server [:opts :digest-every])]
    (publish-to! server sub applied
                 (when (<= digest-every (+ @steps (count applied))) (rows-at server v rel where))
                 digest-every (get-in v [:vocab :hashes rel]))))

(defn- snapshot-of
  "The rows of `rel` in the slice `where` at the engine value `v`, with its position, the definition
   hash of `rel` they were computed under and how often keys were admitted into it outside a step;
   built once for every identical request in flight — the same relation, slice, position and
   definition — and never more than `:max-builds` at a time. Waits for a build that may need the
   engine's lock, so is never called under it. A build in flight that came before keys were
   admitted at the same position is shared too: its :admissions say so."
  [server v rel where]
  (let [pos (get-in v [:state :pos])
        hash (get-in v [:vocab :hashes rel])
        k [rel where pos hash]
        build (delay (let [^Semaphore s (:builds server)]
                       (.acquire s)
                       (try {:pos pos :hash hash :admissions (get-in v [:state :admission-n rel] 0)
                             :rows (rows-at server v rel where)}
                            (finally (.release s)))))
        d (get (swap! (:inflight server) #(if (contains? % k) % (assoc % k build))) k)]
    (try @d (finally (swap! (:inflight server) #(if (identical? (get % k) d) (dissoc % k) %))))))

(defn- snapshot-at
  "`snapshot-of` at the engine's value now."
  [server rel where]
  (snapshot-of server (engine/value (:engine server)) rel where))

(defn- send-snapshots!
  "Send each of `subs` the snapshot of its slice at the engine value `v`, the keys admitted by then
   in it, one build (`snapshot-of`) for each slice. Run under the server's lock and not the engine's.
   Where the rows cannot be read — the engine halted meanwhile — the subscribers are cut off."
  [server v subs]
  (doseq [[[rel where] subs] (group-by (juxt :rel :where) subs)
          :let [admissions (get-in v [:state :admission-n rel] 0)
                built (try (loop []
                             (let [built (snapshot-of server v rel where)]
                               ;; one begun before the admission lacks its rows: built again
                               (if (< (:admissions built) admissions) (recur) built)))
                           (catch clojure.lang.ExceptionInfo e
                             (when-not (:failure (ex-data e)) (throw e))))]
          sub subs]
    (if built
      (offer! server sub {:type :snapshot :pos (:pos built) :rows (:rows built)})
      (cut-off! server sub))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  publish!
  "Step the server's engine and publish every position it applied to every subscriber; answers
   what the engine's step answered."
  [server]
  (locking (:lock server)
    (let [eng (:engine server)
          [before owed r v] (locking (:lock eng)
                              (let [before (engine/value eng)
                                    owed (sync-since! server before)
                                    r (engine/step! eng)]
                                [before owed r (engine/value eng)]))
          applied (vec (or (:ok r) (:applied r)))
          {:keys [retain]} (:opts server)]
      (when (seq applied)
        ;; A queue, so a step costs the deltas it adds and drops, never a walk of what is retained.
        (swap! (:history server) #(loop [q (into % applied)] (if (< retain (count q)) (recur (pop q)) q))))
      (send-snapshots! server before owed)
      (when (seq applied)
        ;; every subscriber of one slice is sent one digest, computed once
        (binding [*shared* (atom {})]
          (doseq [sub (vals @(:subs server))]
            (deliver! server sub applied v))))
      r)))

(defn- admit-keys!
  "Have the engine make the keys `ks` resident, for the relation `rel`, at the position `pos`. Throws
   ex-info carrying the `:failure` when that fails."
  [server rel pos ks]
  (try (engine/admit! (:engine server) (vec ks))
       (catch clojure.lang.ExceptionInfo e
         (if-let [rule (:murmur/rule (ex-data e))]
           (let [f {:pos pos :rel (or (:murmur/rel (ex-data e)) rel) :rule rule :why (ex-message e)}]
             (throw (ex-info (:why f) {:failure f})))
           (throw e)))))

(defn- keep-maintained!
  "Have the engine maintain `rel`, building it from the engine's value and adopting it only onto
   that value's policies — built again when another adoption came between, and when building it
   needs keys not resident, those it reads or those evicted, once the engine has them, as a read
   does. Throws ex-info carrying the `:failure` when admitting, building or adopting fails, so no
   subscriber is registered against a relation nothing maintains."
  [server rel]
  (let [eng (:engine server)
        fail! (fn [f] (throw (ex-info (:why f) {:failure f})))]
    (loop []
      (let [{:keys [vocab policies state] :as v} (engine/value eng)]
        (when (and (contains? (:plans vocab) rel) (not (contains? (:maintained state) rel)))
          (let [p (assoc policies rel {:policy :eager})
                {f :failed ks :admit built :ok} (engine/rebuilt vocab p state (:hashes vocab))
                ks (if (= :evicted-keys (:rule f)) (:evicted state) ks)]
            (cond
              ;; a halted engine admits nothing, so its failure stands
              (and f (seq ks) (not (:halted state))) (do (admit-keys! server rel (:pos state) ks) (recur))
              f (fail! f)
              :else
              (let [a (engine/adopt! eng {:policies p :state built :expect v})]
                (cond
                  (= :adopt-conflict (get-in a [:failed :rule])) (recur)
                  (:failed a) (fail! (:failed a)))))))))))

(defn ^{:malli/schema [:=> [:cat :any :keyword :map] :any]}
  subscribe!
  "Subscribe to the derived relation `rel`, its slice `(:where opts)`, from `(:from opts)` — a
   position the subscriber's view reflects, or :now (the default). Answers the subscription,
   whose messages `take!` hands out. A resume is served from the retained deltas only when they
   reach back to that position for `rel` as the engine now defines and maintains it; otherwise
   the subscriber gets a fresh snapshot. A subscriber's position does not say which definition its
   view was computed under, so a resume from the very position at which `rel` was last made
   maintained or redefined is answered with a snapshot too. However it starts, a slice naming
   a key by the vocabulary's admission attribute has the engine read that key from then on."
  [server rel {:keys [where from] :or {where {} from :now}}]
  (keep-maintained! server rel)
  (let [eng (:engine server)
        ;; One identity for a slice however it was written, so identical requests coalesce; a slice
        ;; with none is refused here, before a snapshot or a resume could serve it.
        where (or (log/admitted where)
                  (let [f {:pos (get-in (engine/value eng) [:state :pos]) :rel rel :rule :shape
                           :why (str "the slice " (pr-str where) " is not a map of attributes to plain values")}]
                    (throw (ex-info (:why f) {:failure f}))))
        id (swap! (:ids server) inc)
        sub {:id id :rel rel :where where
             :queue (ArrayBlockingQueue. (int (inc (get-in server [:opts :queue]))))
             :last-pos (atom 0) :steps (atom 0)}
        ;; Called under the server's lock and the engine's, with `v` the engine's value then: the
        ;; history then ends at v's position, and no step or adoption moves it meanwhile. A view at
        ;; `p` is carried forward by the retained deltas only when they are `rel`'s, under the
        ;; definition the view was computed by, for every step after `p` — within `rel`'s span
        ;; (`sync-since!`). A view after the span's start was computed under the span's
        ;; definition; a view at its start only when its definition hash `h` is known and is the
        ;; span's, and so is the count of keys admitted into it — a client's position alone says
        ;; neither, so it is resumed only from after it.
        retained-after? (fn [v p built]
                          (let [hist @(:history server)
                                now (get-in v [:state :pos])
                                {since :from :as span} (get @(:since server) rel)]
                            (and span (<= p now)
                                 (or (< since p)
                                     (and (= since p) (some? built)
                                          (= (:admissions built) (:admissions span))))
                                 (or (nil? built) (= (:hash built) (:hash span)))
                                 (or (= p now) (and (seq hist) (<= (:pos (first hist)) (inc p)))))))
        catch-up! (fn [v p] (deliver! server sub (filterv #(< p (:pos %)) @(:history server)) v))
        under-locks (fn [f]
                      (locking (:lock server)
                        (let [[v owed r thrown]
                              (locking (:lock eng)
                                (let [v (engine/value eng)
                                      owed (sync-since! server v)]
                                  (try [v owed (f v) nil]
                                       (catch Throwable t
                                         (swap! (:subs server) dissoc id)
                                         [v owed nil t]))))]
                          ;; what others are owed, before the server's lock lets a step reach them
                          (send-snapshots! server v owed)
                          (if thrown (throw thrown) r))))]
    (or (when (int? from)
          ;; A resume reads its slice as a snapshot does: the key the slice names is made resident
          ;; first. One not read before moves the relation's span to the position now, so a view
          ;; that lacks its history is answered with a snapshot, not resumed.
          (let [{:keys [vocab state]} (engine/value eng)]
            (when-let [[_ k] (find where (get-in vocab [:admission :attr]))]
              (admit-keys! server rel (:pos state) [k])))
          (under-locks
           (fn [v]
             (when (retained-after? v from nil)
               (reset! (:last-pos sub) from)
               (swap! (:subs server) assoc id sub)
               (catch-up! v from)
               sub))))
        ;; Every snapshot is built by `snapshot-at` — admitted under :max-builds and shared with
        ;; identical builds in flight — and never under the engine's lock. One
        ;; that cannot be carried forward to the engine's position now (its relation redefined or
        ;; no longer maintained since, its history gone) is built again, the locks released first.
        (loop []
          (keep-maintained! server rel)
          (let [{:keys [pos rows] :as built} (snapshot-at server rel where)
                r (under-locks
                   (fn [v]
                     (if (retained-after? v pos built)
                       (do (swap! (:subs server) assoc id sub)
                           (when (offer! server sub {:type :snapshot :pos pos :rows rows})
                             (catch-up! v pos))
                           sub)
                       ::rebuild)))]
            (if (= ::rebuild r) (recur) r))))))

(defn ^{:malli/schema [:=> [:cat :map] :int]}
  cut-off-all!
  "Cut every subscriber off — each sent a :cut-off naming the position to resume from — and drop
   what the server retains: its subscribers, their queues' owners, its history of deltas. What a
   halted engine's server does, so nothing it held outlives the halt. Answers how many were cut
   off."
  [server]
  (locking (:lock server)
    (let [subs (vals @(:subs server))]
      (doseq [{:keys [^ArrayBlockingQueue queue last-pos]} subs]
        (.clear queue)
        (.offer queue {:type :cut-off :resume-from @last-pos}))
      (reset! (:subs server) {})
      (reset! (:history server) clojure.lang.PersistentQueue/EMPTY)
      ;; whatever the engine answers next, no view from before the cut is carried forward to it
      (reset! (:since server) {})
      (count subs))))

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
