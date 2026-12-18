(ns nido.libraries.murmur.engine
  "The maintenance step.

   HIDES how a position is applied. A step nets its transaction into a delta per base relation;
   marks dirty the groups whose input slices that delta, or an upstream group's emitted delta,
   touched; repairs them in height order, each at most once; cuts off at a group whose output equals
   what it was; and emits each derived relation's delta. A group function is re-run over its
   group's slices; a fold is driven by the entries that reached its group — :add for a row that
   arrived, :retract for one that left — with its rows kept sorted when it declares :needs-rows,
   and handed in order when it declares an :order —
   and its output extracted and diffed only at the output keys those rows touch.

   The engine's state is one value, swapped in whole once a position has been applied, so every
   reader sees the derived state of a whole log prefix, and a position that fails — answered as
   its position, relation and rule, or thrown — leaves the engine at the position before it.

   A derivation is called with its group key, as a map of the group's attributes, and the slices it
   declares, as maps of row key to row; nothing else. A :broadcast slice is withheld from a group
   its relation's tier reads as cold: the derivation is handed no such slice, the group's trace
   records no position for it, and the broadcast's change touches only hot groups.

   Which groups are kept follows the policies declared apart from the vocabulary: an :eager
   relation, and any relation another relation reads, is maintained at every step; a :lazy one is
   computed per group when read, kept, and computed again once its trace is stale; a :none one is
   computed when read and never kept. A user's fold must reach the same accumulator whatever order
   its rows are added in — the engine adds rows as they arrive, a batch adds them in any order —
   unless it declares an :order: an ordered fold is handed its rows in that order, which must be
   unique within a group, and a step refuses a row ordered at or before one the fold was handed
   already (:out-of-order). A whole computation refuses a tie as a step does, but sorts every
   row, so it hands on a row a step would have refused as late: the order is the writer's to
   keep. And a group function must answer alike whatever order a slice's rows come in: the order
   of a map's entries is not part of its value, and a slice stepped to, batched or rebuilt from a
   restored state lists them in orders of its own.

   What of the state is kept beyond memory is `persisted`; the rest — indexes, hot groups, each
   fold group's sorted rows — is derived from the rows and rebuilt whenever the engine is handed a
   state, so a state restored is held exactly as the state persisted from."
  (:require [nido.libraries.murmur.client :as client]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.trace :as trace]
            [nido.libraries.murmur.zset :as zset]))

(def Failure
  "Why a workflow over the log failed: the position, the relation, the rule broken and why."
  [:map {:closed true} [:pos :int] [:rel :keyword] [:rule :keyword] [:why :string]])

(def StepResult
  "What stepping the engine answers: the derived deltas each applied position emitted, stamped
   with it; or the failure, beside the deltas of the positions applied before it."
  [:or [:map {:closed true} [:ok [:sequential :map]]]
   [:map {:closed true} [:failed Failure] [:applied [:sequential :map]]]])

(def ReadResult
  "What reading a derived relation answers: its rows by row key, or the failure computing them."
  [:or [:map {:closed true} [:ok :map]]
   [:map {:closed true} [:failed Failure]]])

(def ^:private empty-state {:pos 0 :base {} :rels {} :idx {} :moved {} :hot {} :maintained #{}})

;; ---------------------------------------------------------------------------------------------
;; Failures

(defn- fail!
  ([rule why] (throw (ex-info why {:murmur/rule rule})))
  ([rule rel why] (throw (ex-info why {:murmur/rule rule :murmur/rel rel}))))

(defn- failure-of
  "The Failure an ex-info thrown while computing `rel` at `pos` carries, or nil for a throwable
   that is not one of ours."
  [e pos rel]
  (if-let [rule (:murmur/rule (ex-data e))]
    {:pos pos :rel (or (:murmur/rel (ex-data e)) rel) :rule rule :why (ex-message e)}))

(defmacro ^:private guarded
  "Run `body` computing `rel`; a derivation that throws is a :threw failure of `rel`."
  [rel & body]
  `(try ~@body
        (catch clojure.lang.ExceptionInfo e#
          (if (:murmur/rule (ex-data e#))
            (throw (ex-info (ex-message e#) (update (ex-data e#) :murmur/rel #(or % ~rel))))
            (throw (ex-info (str ~rel "'s derivation threw: " (ex-message e#)) {:murmur/rule :threw :murmur/rel ~rel} e#))))
        (catch Exception e#
          (throw (ex-info (str ~rel "'s derivation threw: " e#) {:murmur/rule :threw :murmur/rel ~rel} e#)))))

;; ---------------------------------------------------------------------------------------------
;; Policies

(defn- policy-of [policies rel] (get-in policies [rel :policy] :eager))

(defn- maintained-set
  "The derived relations kept at every step: the :eager ones and every one another relation reads."
  [vocab policies]
  (into #{} (filter #(or (= :eager (policy-of policies %)) (seq (get-in vocab [:readers %]))))
        (:order vocab)))

(defn- check-policies! [vocab policies]
  (doseq [[rel {:keys [policy evict]}] policies]
    (when-not (contains? (:plans vocab) rel)
      (throw (ex-info (str "a policy names " rel ", which is not a derived relation") {:rel rel})))
    (when-not (#{:eager :lazy :none} policy)
      (throw (ex-info (str rel "'s policy " (pr-str policy) " is not :eager, :lazy or :none") {:rel rel})))
    (when (and evict (not (pos-int? (:max-groups evict))))
      (throw (ex-info (str rel "'s :evict declares :max-groups as a positive integer") {:rel rel})))))

;; ---------------------------------------------------------------------------------------------
;; Rows, slices and indexes

(defn- rows-of
  "Every row of `rel` the state holds, row key to row — a pass-through union's being its inputs'."
  [vocab state rel]
  (cond
    (contains? (:base vocab) rel) (get-in state [:base rel] {})
    (get-in vocab [:plans rel :pass-through])
    (reduce (fn [acc in] (into acc (get-in state [:base in] {}))) {} (get-in vocab [:plans rel :pass-through]))
    :else (reduce (fn [acc g] (into acc (:out g))) {} (vals (get-in state [:rels rel])))))

(defn- pass-through-delta
  "The delta a pass-through union `rel` emits: its inputs' deltas merged, a key that left one input
   for another compared by the row it held before and the row it holds after. Two inputs holding one
   key once the step is applied fail it, as a union's group would."
  [state rel inputs pending]
  (reduce (fn [delta k]
            (let [[holder & others] (filter #(contains? (get-in state [:base %]) k) inputs)
                  before (some (fn [in]
                                 (let [{:keys [op before change]} (get-in pending [in k])]
                                   (case op :removed before :changed (first change) nil)))
                               inputs)]
              (when others
                (fail! :duplicate-key rel (str "two inputs of the union " rel " hold a row at one key")))
              (into delta (zset/diff (if before {k before} {})
                                     (if holder {k (get-in state [:base holder k])} {})))))
          {} (into #{} (mapcat #(keys (get pending %))) inputs)))

(defn- composed
  "The per-relation deltas `a` then `b` as one: each key's row before `a` against its row after `b`."
  [a b]
  (let [ends (fn [{:keys [op before after change]}]
               (case op :added [nil after] :removed [before nil] :changed change))]
    (reduce-kv (fn [out rel delta]
                 (let [merged (reduce-kv (fn [m k entry]
                                           (let [[before after] (ends entry)
                                                 before (if-let [p (get m k)] (first (ends p)) before)]
                                             (into (dissoc m k) (zset/diff (if before {k before} {})
                                                                           (if after {k after} {})))))
                                         (get out rel {}) delta)]
                   (if (seq merged) (assoc out rel merged) (dissoc out rel))))
               a b)))

;; ---------------------------------------------------------------------------------------------
;; Admission

(defn- admitted-key?
  "Whether the engine derives the key `v` of its admission attribute: the declared predicate admits
   it, or a read named it."
  [vocab state v]
  (let [{:keys [admits]} (:admission vocab)]
    (or (nil? admits) (admits v) (contains? (:admitted state) v))))

(defn- admit-check
  "A read of a slice whose attributes `by` include the admission attribute, at a value no key
   admitted yet, starts that key being read: it fails what is being computed with the rule :admit
   naming it, and the engine admits it — recomputing its rows from the log — and computes again."
  [vocab state by vals]
  (when-let [attr (get-in vocab [:admission :attr])]
    (let [i (.indexOf ^java.util.List by attr)]
      (when-not (neg? i)
        (let [v (nth vals i)]
          (when-not (admitted-key? vocab state v)
            (throw (ex-info (str "a read names " (pr-str v) ", not yet read")
                            {:murmur/rule :admit :murmur/admit #{v}}))))))))

(defn- slice [vocab state rel by vals]
  (admit-check vocab state by vals)
  (get-in state [:idx [rel by] vals] {}))

(defn- specs-of [vocab rel] (filter #(= rel (first %)) (:index-specs vocab)))

(defn- prune-index [state spec vals]
  (if (empty? (get-in state [:idx spec vals])) (update-in state [:idx spec] dissoc vals) state))

(defn- index-delta
  "The state with relation `rel`'s delta folded into every index some reader slices it by, and
   every slice the delta touched marked as moved at `pos`."
  [vocab state rel delta pos]
  (reduce (fn [state [_ by :as spec]]
            (reduce-kv (fn [state k {:keys [op after before change]}]
                         (let [[b a] (case op :added [nil after] :removed [before nil] :changed change)]
                           (cond-> state
                             b (as-> s (let [bv (mapv b by)]
                                         (-> (update-in s [:idx spec bv] dissoc k)
                                             (prune-index spec bv)
                                             (assoc-in [:moved [rel by bv]] pos))))
                             a (as-> s (let [av (mapv a by)]
                                         (-> (assoc-in s [:idx spec av k] a)
                                             (assoc-in [:moved [rel by av]] pos)))))))
                       state delta))
          state (specs-of vocab rel)))

(defn- ensure-indexes
  "The state with an index for every slice spec the vocabulary reads, built from the rows held
   where it is missing."
  [vocab state]
  (reduce (fn [state [rel by :as spec]]
            (if (contains? (:idx state) spec)
              state
              (assoc-in state [:idx spec]
                        (reduce-kv (fn [m k row] (assoc-in m [(mapv row by) k] row))
                                   {} (rows-of vocab state rel)))))
          state (:index-specs vocab)))

;; ---------------------------------------------------------------------------------------------
;; Groups

(defn- gkey-from
  "The group key a row of the read `rd`'s relation belongs to: its :by values placed at the group
   attributes its :on names."
  [group {:keys [by on]} row]
  (let [m (zipmap on (map row by))] (mapv m group)))

(defn- cold?
  "Whether `rel`'s tier reads the group `gkey` as cold: the tier relation holds a row in it."
  [vocab state {:keys [tier]} gkey]
  (boolean (and tier (seq (slice vocab state tier (get-in vocab [:plans tier :group]) gkey)))))

(defn- group-reads
  "The slices the group `gkey` of `plan` reads now, as `{name {:slice [rel by vals] :rows rows}}`,
   a :broadcast read withheld when the group is cold. Throws when a bounded slice is over its bound."
  [vocab state rel {:keys [group reads] :as plan} gkey]
  (let [gm (zipmap group gkey)
        cold (cold? vocab state plan gkey)]
    (reduce-kv (fn [acc n {in :rel :keys [by on bounded broadcast]}]
                 (if (and broadcast cold)
                   acc
                   (let [vals (mapv gm on)
                         rows (slice vocab state in by vals)]
                     (when (and bounded (< bounded (count rows)))
                       (fail! :bound-exceeded rel
                              (str rel "'s slice " n " of " in " at " (pr-str vals) " holds "
                                   (count rows) " rows, over its bound " bounded)))
                     (assoc acc n {:slice [in by vals] :rows rows}))))
               {} reads)))

(defn- trace-reads [vocab state {:keys [tier]} reads gkey]
  (cond-> (into {} (map (fn [{s :slice}] [s (get-in state [:moved s] 0)])) (vals reads))
    tier (assoc [tier (get-in vocab [:plans tier :group]) gkey]
                (get-in state [:moved [tier (get-in vocab [:plans tier :group]) gkey]] 0))))

(defn- exists?
  "Whether a group exists: some keyed (non-broadcast) slice it reads holds a row."
  [{:keys [reads]} rs]
  (boolean (some (fn [[n {:keys [rows]}]] (and (not (:broadcast (get reads n))) (seq rows))) rs)))

(defn- kept?
  "Whether a group computed by a derivation is kept: it exists, and — for a plan declaring
   :drop-empty (a :select) — it answers some row. A group function's state is its output alone,
   computed again whenever a slice it reads moves, so a group answering nothing need not be held."
  [{:keys [drop-empty]} exists? out]
  (boolean (and exists? (or (not drop-empty) (seq out)))))

(defn- rows->out
  "The rows a derivation returned, by row key; a row outside its group, two at one key, or one the
   client's canonical serialization does not write faithfully (`client/representable?` — a
   record, say), fails. Each row is kept as `log/admitted` gives it."
  [{:keys [key group]} gkey rows]
  (reduce (fn [out returned]
            (let [row (when (map? returned) (log/admitted returned))
                  _ (when-not (map? row)
                      (fail! :shape (str "a derivation returned " (pr-str returned) ", not a row of plain values")))
                  k (mapv row key)]
              (when-not (= gkey (mapv row group))
                (fail! :row-outside-group (str "a derivation of the group " (pr-str gkey) " returned a row of "
                                               (pr-str (mapv row group)))))
              (when (contains? out k) (fail! :duplicate-key (str "two rows at the key " (pr-str k))))
              (assoc out k row)))
          {} rows))

(defn- ms-key [order row k] [(order row) (client/canonical k)])

(defn- fold-add [{:keys [add needs-rows order]} g k row]
  (cond
    needs-rows
    (let [ms (assoc (:ms g) (ms-key order row k) row)]
      (-> g (update :n inc) (assoc :ms ms) (assoc :acc (add (:acc g) row ms))))
    ;; An ordered fold keeps no rows: it is handed them in order, and a row ordered before one it
    ;; was handed already could only be folded by keeping them.
    ;; A group's :order values are unique and rows reach it in increasing order: a tie, whose
    ;; order a whole computation would break by key, and a row ordered before one already handed,
    ;; are both refused, so stepping and computing whole hand the fold the same sequence. The
    ;; vocabulary admits an ordered fold only over an append-only input, so no row leaves one.
    order
    (let [at (order row)]
      (when (and (contains? g :last) (not (pos? (compare at (:last g)))))
        (fail! :out-of-order (str "the row " (pr-str k) " ordered at " (pr-str at)
                                  " reached an ordered fold after a row ordered at " (pr-str (:last g)))))
      (-> g (update :n inc) (assoc :last at) (assoc :acc (add (:acc g) row))))
    :else
    (-> g (update :n inc) (assoc :acc (add (:acc g) row)))))

(defn- in-order
  "The fold operations `ops` ([op k row]) as a fold is handed them: retractions first, then — for
   a fold with an :order — additions in that order."
  [{:keys [order]} ops]
  (sort-by (fn [[op k row]] (if (= :retract op) [0] [1 (if order (ms-key order row k) [])])) ops))

(defn- fold-retract [rel {:keys [retract needs-rows order]} g k row]
  (when-not retract (fail! :fold-needs-retract (str "the fold " rel " has no :retract for a row that left it")))
  (if needs-rows
    (let [ms (dissoc (:ms g) (ms-key order row k))]
      (-> g (update :n dec) (assoc :ms ms) (assoc :acc (retract (:acc g) row ms))))
    (-> g (update :n dec) (assoc :acc (retract (:acc g) row)))))

(defn- fresh-fold
  "A fold group holding no row; only a :needs-rows fold keeps its rows, sorted, under :ms."
  [{:keys [init needs-rows]}]
  (cond-> {:acc init :n 0} needs-rows (assoc :ms (sorted-map))))

(defn- touched-keys
  "The output keys of the fold group `gkey` that the input rows `rows` arriving or leaving can
   change: every key its :touches names for one of them, or — for a fold keyed by its group alone —
   the group key, when any row reached it."
  [{:keys [group key fold]} gkey rows]
  (if-let [touches (:touches fold)]
    (into #{} (mapcat (fn [row]
                        (let [ks (touches row)]
                          (when-not (and (coll? ks) (every? #(and (vector? %) (= (count key) (count %))) ks))
                            (fail! :shape (str "a fold's :touches answered " (pr-str ks) " for " (pr-str row)
                                               ", not a collection of output keys over " key)))
                          (map (fn [k] (or (log/admitted k)
                                           (fail! :shape (str "a fold's :touches answered " (pr-str k)
                                                              ", not a key of plain values"))))
                               ks))))
          rows)
    (if (seq rows) #{(mapv (zipmap group gkey) key)} #{})))

(defn- extracted
  "The row :extract answered at the output key `k`, checked: nil, or a row of plain values whose
   key is `k` and which lies in the group `gkey`, as `log/admitted` gives it."
  [{:keys [key group]} gkey k row]
  (let [row (when (some? row)
              (or (when (map? row) (log/admitted row))
                  (fail! :shape (str "a fold's :extract returned " (pr-str row) ", not a row of plain values"))))]
    (when row
      (when-not (= k (mapv row key))
        (fail! :extract-wrong-key (str "a fold's :extract at the key " (pr-str k) " returned a row at "
                                       (pr-str (mapv row key)))))
      (when-not (= gkey (mapv row group))
        (fail! :row-outside-group (str "a derivation of the group " (pr-str gkey) " returned a row of "
                                       (pr-str (mapv row group))))))
    row))

(defn- extract-at
  "The fold group `g`'s output at each of the keys `ks`, key to row — nil where it answers none,
   and at every key when the group holds no row. :extract is called at these keys and no other."
  [{:keys [fold] :as plan} gkey g ks]
  (into {} (map (fn [k] [k (when (pos? (:n g)) (extracted plan gkey k ((:extract fold) (:acc g) k)))])) ks))

(defn- compute-group
  "The group `gkey` of `rel` computed whole from the slices it reads now: `{:group g :exists? b}`,
   where `g` holds its :out (and, for a fold, its accumulator) but no trace yet. `record` is called
   with each read's name and rows as the derivation is handed them, and — for a relation with a
   tier, whose slice the group's trace records as read too (`trace-reads`) — with :murmur/tier and
   the tier's rows in the group, which decided whether a :broadcast read was withheld."
  [vocab state rel {:keys [kind compute fold group tier] :as plan} gkey record]
  (let [rs (group-reads vocab state rel plan gkey)
        ex (exists? plan rs)
        _ (when tier (record :murmur/tier (slice vocab state tier (get-in vocab [:plans tier :group]) gkey)))]
    {:reads rs
     :exists? ex
     :group
     (guarded rel
       (case kind
         :fn   {:out (if ex
                       (rows->out plan gkey (compute (zipmap group gkey)
                                                     (into {} (map (fn [[n {:keys [rows]}]] [n (record n rows)])) rs)))
                       {})}
         :fold (let [[n {:keys [rows]}] (first rs)
                     _ (record n rows)
                     g (reduce (fn [g [_ k row]] (fold-add fold g k row)) (fresh-fold fold)
                               (in-order fold (map (fn [[k row]] [:add k row]) rows)))]
                 (assoc g :out (into {} (filter val) (extract-at plan gkey g (touched-keys plan gkey (vals rows))))))))}))

;; ---------------------------------------------------------------------------------------------
;; Hot groups

(defn- update-hot
  "The state with the group `gkey` of `rel` listed under every broadcast read it is hot for when
   `hot?`, and unlisted otherwise."
  [state rel {:keys [group reads]} gkey hot?]
  (reduce-kv (fn [state n {:keys [broadcast on]}]
               (if-not broadcast
                 state
                 (let [vals (mapv (zipmap group gkey) on)]
                   (if hot?
                     (update-in state [:hot [rel n] vals] (fnil conj #{}) gkey)
                     ;; Pruned to nothing where nothing is hot, as `normalize` lists it afresh.
                     (let [s (update-in state [:hot [rel n] vals] disj gkey)
                           s (if (empty? (get-in s [:hot [rel n] vals])) (update-in s [:hot [rel n]] dissoc vals) s)]
                       (if (empty? (get-in s [:hot [rel n]])) (update s :hot dissoc [rel n]) s))))))
             state reads))

;; ---------------------------------------------------------------------------------------------
;; The step

(defn- touched-groups
  "The groups of `rel` the pending deltas reach, each with the fold operations (`[:add k row]` or
   `[:retract k row]`) its keyed read received."
  [vocab state rel {:keys [group reads tier]} pending]
  (let [add-op (fn [acc gkey op] (update acc gkey (fnil conj []) op))
        acc (reduce-kv
             (fn [acc n {in :rel :keys [broadcast by] :as rd}]
               (reduce-kv
                (fn [acc k {:keys [op before after change]}]
                  (let [[b a] (case op :added [nil after] :removed [before nil] :changed change)]
                    (if broadcast
                      (reduce (fn [acc row]
                                (reduce #(update %1 %2 (fnil identity [])) acc
                                        (get-in state [:hot [rel n] (mapv row by)])))
                              acc (remove nil? [b a]))
                      (cond-> acc
                        b (add-op (gkey-from group rd b) [:retract k b])
                        a (add-op (gkey-from group rd a) [:add k a])))))
                acc (get pending in {})))
             {} reads)]
    (if tier
      (reduce-kv (fn [acc _ {:keys [op before after change]}]
                   (reduce #(update %1 (mapv %2 group) (fnil identity [])) acc
                           (remove nil? (case op :added [after] :removed [before] :changed change))))
                 acc (get pending tier {}))
      acc)))

(defn- repair
  "Repair the group `gkey` of `rel` at `pos`: re-run a group function over its slices, or drive a
   fold with the operations that reached it. Answers `[state delta]`, the delta empty when the
   group's output is what it was."
  [vocab state pos rel {:keys [kind fold] :as plan} gkey ops]
  (let [prior (get-in state [:rels rel gkey])
        old-out (:out prior {})
        computed (when (= kind :fn) (compute-group vocab state rel plan gkey (fn [_ r] r)))
        rs (if computed (:reads computed) (group-reads vocab state rel plan gkey))
        [g ex delta]
        (case kind
          :fn (let [g (:group computed)] [g (kept? plan (:exists? computed) (:out g)) (zset/diff old-out (:out g))])
          ;; A fold's output moves only at the keys the rows that reached it touch: those alone are
          ;; extracted and diffed, whatever else the group holds.
          :fold (guarded rel
                  (let [g (reduce (fn [g [op k row]]
                                    (if (= op :add) (fold-add fold g k row) (fold-retract rel fold g k row)))
                                  (or prior (fresh-fold fold))
                                  (in-order fold ops))
                        at (extract-at plan gkey g (touched-keys plan gkey (map peek ops)))
                        out (reduce-kv (fn [out k row] (if row (assoc out k row) (dissoc out k))) old-out at)]
                    (when (and (zero? (:n g)) (seq out))
                      (fail! :fold-untouched-output
                             (str "the fold " rel "'s group " (pr-str gkey) " holds no row but still answers "
                                  (pr-str (keys out)) ", keys no row that left it touched")))
                    [(assoc g :out out) (pos? (:n g))
                     (zset/diff (select-keys old-out (keys at)) (into {} (filter val) at))])))
        tr (trace/record (trace-reads vocab state plan rs gkey) (get-in vocab [:hashes rel]) pos
                         (:trace prior) (boolean (seq delta)))
        state (if ex
                (assoc-in state [:rels rel gkey] (assoc g :trace tr))
                ;; a group never kept leaves nothing behind, not even an empty relation entry
                (if (contains? (get-in state [:rels rel]) gkey)
                  (update-in state [:rels rel] dissoc gkey)
                  state))]
    [(update-hot state rel plan gkey (and ex (not (cold? vocab state plan gkey)))) delta]))

(defn- admitted-changes
  "The changes of a transaction the engine holds, and the keys whose changes it dropped: under an
   admission, a change to a relation keyed first by the admission attribute is held only for an
   admitted key, and a base relation no derived relation reads is not held at all."
  [vocab state changes]
  (if-let [{:keys [attr]} (:admission vocab)]
    (reduce (fn [[kept unread] {:keys [rel key] :as c}]
              (cond
                (not (seq (get-in vocab [:readers rel]))) [kept unread]
                (and (= attr (first (get-in vocab [:relations rel :key])))
                     (not (admitted-key? vocab state (first key))))
                [kept (conj unread (first key))]
                :else [(conj kept c) unread]))
            [[] #{}] changes)
    [changes #{}]))

(defn- advance
  "The state after applying `changes` at position `pos`, with what the position emitted:
   `[state {:pos pos :deltas {rel delta} :repaired n}]`. Throws ex-info carrying :murmur/rule on
   a failure."
  [vocab policies state pos changes]
  (let [maintained (:maintained state)
        [changes unread] (admitted-changes vocab state changes)
        state (cond-> state (seq unread) (update :unread (fnil into #{}) unread))
        base-delta (zset/net vocab (:base state) changes)
        state (reduce-kv (fn [s rel d]
                           (-> (update-in s [:base rel] zset/apply-delta d)
                               (#(index-delta vocab % rel d pos))))
                         (assoc state :pos pos) base-delta)]
    (loop [rels (:order vocab) state state pending base-delta out {} repaired 0]
      (if (seq rels)
        (if-not (contains? maintained (first rels))
          (recur (rest rels) state pending out repaired)
          (let [rel (first rels)
                plan (get-in vocab [:plans rel])]
            (if-let [inputs (:pass-through plan)]
              ;; no group: the inputs' deltas are the union's, indexed for its readers
              (let [delta (pass-through-delta state rel inputs pending)
                    state (if (seq delta) (index-delta vocab state rel delta pos) state)]
                (recur (rest rels) state
                       (cond-> pending (seq delta) (assoc rel delta))
                       (cond-> out (seq delta) (assoc rel delta))
                       repaired))
            (let [touched (touched-groups vocab state rel plan pending)
                [state delta] (reduce-kv (fn [[state delta] gkey ops]
                                           (let [[s d] (repair vocab state pos rel plan gkey ops)]
                                             [s (merge delta d)]))
                                         [state {}] touched)
                state (if (seq delta) (index-delta vocab state rel delta pos) state)]
            (recur (rest rels) state
                   (cond-> pending (seq delta) (assoc rel delta))
                   (cond-> out (seq delta) (assoc rel delta))
                   (+ repaired (count touched)))))))
        [state {:pos pos :deltas out :repaired repaired}]))))

;; ---------------------------------------------------------------------------------------------
;; Filling relations whole

(defn- group-keys
  "Every group of `rel` that exists now: the group keys its keyed slices hold rows for."
  [state {:keys [group reads]}]
  (into #{}
        (for [[_ {:keys [rel by broadcast] :as rd}] reads
              :when (not broadcast)
              [vals rows] (get-in state [:idx [rel by]])
              :when (seq rows)]
          (gkey-from group rd (zipmap by vals)))))

(defn- drop-rel
  "The state without anything it holds for the derived relation `rel`."
  [state rel]
  (-> state
      (update :rels dissoc rel)
      (update :idx #(into {} (remove (fn [[[r] _]] (= r rel))) %))
      (update :hot #(into {} (remove (fn [[[r] _]] (= r rel))) %))))

(defn- fill-rel
  "The state with every group of `rel` computed whole at the state's position — a pass-through
   union's none, only its index."
  [vocab state rel]
  (if-let [inputs (get-in vocab [:plans rel :pass-through])]
    (do (when (< (count (rows-of vocab state rel)) (reduce + (map #(count (get-in state [:base %])) (distinct inputs))))
          (fail! :duplicate-key rel (str "two inputs of the union " rel " hold a row at one key")))
        (ensure-indexes vocab (drop-rel state rel)))
  (let [plan (get-in vocab [:plans rel])
        pos (:pos state)
        state (drop-rel state rel)
        state (reduce (fn [state gkey]
                        (let [{:keys [group exists? reads]} (compute-group vocab state rel plan gkey (fn [_ r] r))]
                          (if (kept? plan exists? (:out group))
                            (-> (assoc-in state [:rels rel gkey]
                                          (assoc group :trace (trace/record (trace-reads vocab state plan reads gkey)
                                                                            (get-in vocab [:hashes rel]) pos nil true)))
                                (update-hot rel plan gkey (not (cold? vocab state plan gkey))))
                            state)))
                      state (group-keys state plan))]
    (ensure-indexes vocab state))))

(defn- rows-held
  "The sorted rows a maintained :needs-rows fold group `gkey` of `rel` holds: its keyed read's
   slice, keyed as `fold-add` keys them — what stepping it has added and not retracted."
  [vocab state rel gkey]
  (let [{:keys [fold] :as plan} (get-in vocab [:plans rel])
        [_ {:keys [rows]}] (first (group-reads vocab state rel plan gkey))]
    (into (sorted-map) (map (fn [[k row]] [(ms-key (:order fold) row k) row])) rows)))

(defn- normalize
  "A state made whole for `vocab` from what `persisted` keeps of one: what it holds of relations
   the vocabulary does not declare dropped, and everything derived from the rows rebuilt — every
   index the vocabulary reads, the sorted rows of each maintained :needs-rows fold group, and the
   hot groups. So a state restored is the state persisted from, held exactly as it was held. The
   positions at which slices moved are kept, so a kept lazy group's staleness still reads true."
  [vocab state]
  (let [state (merge empty-state (dissoc state :hot :idx))
        state (update state :rels #(select-keys % (remove (fn [r] (get-in vocab [:plans r :pass-through]))
                                                         (keys (:plans vocab)))))
        state (update state :rels (fn [rels] (update-vals rels (fn [groups] (update-vals groups #(dissoc % :ms))))))
        state (ensure-indexes vocab state)
        state (reduce (fn [s rel]
                        (if (get-in vocab [:plans rel :fold :needs-rows])
                          (reduce (fn [s gkey] (assoc-in s [:rels rel gkey :ms] (rows-held vocab s rel gkey)))
                                  s (keys (get-in s [:rels rel])))
                          s))
                      state (filter (:maintained state) (keys (:rels state))))]
    (reduce-kv (fn [s rel groups]
                 (let [plan (get-in vocab [:plans rel])]
                   (reduce (fn [s gkey] (update-hot s rel plan gkey (not (cold? vocab s plan gkey))))
                           s (keys groups))))
               state (select-keys (:rels state) (:maintained state)))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  persisted
  "What of the engine state `state` is kept beyond memory: everything but what is derived from its
   rows — its indexes, its hot groups and each fold group's sorted rows — which the engine rebuilds
   whenever it is handed a state (`engine`, `rebuilt`). Whoever persists it must give it back with
   every value held as it is held here, and refuse to keep what it cannot give back so: a state
   restored then steps as the state persisted from would have. An ordered fold's group keeps the
   :order value of the last row it was handed, so that value must be one the store gives back."
  [state]
  (-> (dissoc state :idx :hot)
      (update :rels (fn [rels] (update-vals rels (fn [groups] (update-vals groups #(dissoc % :ms))))))))

;; ---------------------------------------------------------------------------------------------
;; The engine

(declare ^:private explain-support rebuilt)

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  engine
  "An engine over `(:log opts)` maintaining the checked vocabulary `(:vocab opts)` under the
   materialization `(:policies opts)` — relation to `{:policy :eager|:lazy|:none :evict
   {:max-groups n}}`, :eager when absent — from `(:state opts)`, a state another engine or a
   snapshot held (by default the empty state at position 0). A given state is first made the
   state of `policies`, whatever materialization it was kept under: a relation they maintain and it
   does not is computed whole, and one they declare :none is dropped. Throws ex-info carrying the
   `:failure` when computing one fails."
  [{:keys [log vocab policies state]}]
  (check-policies! vocab policies)
  (let [maintained (maintained-set vocab policies)
        st (if state
             (let [r (rebuilt vocab policies state (:hashes vocab))]
               (if-let [f (:failed r)] (throw (ex-info (:why f) {:failure f})) (:ok r)))
             (assoc empty-state :maintained maintained))
        db (atom {:vocab vocab :policies (or policies {}) :state (ensure-indexes vocab st)})
        e {:log log :lock (Object.) :db db}]
    (assoc e :explain (explain-support e))))

(defn- admitted-value
  "The engine's database value `v` with the keys `ks` admitted: each key's rows recomputed from
   the log `lg` up to the value's position — its history read by key (`log/of-key`) and applied as
   one transaction at that position — so everything they reach is repaired as a batch would leave
   it. A key that names further keys not yet read admits them in turn."
  [lg {:keys [vocab policies state] :as v} ks]
  (loop [state state ks (set ks)]
    (let [attr (get-in vocab [:admission :attr])
          rels (set (filter #(= attr (first (get-in vocab [:relations % :key]))) (:base vocab)))
          pos (:pos state)
          rows (reduce (fn [m {:keys [op rel key row]}]
                         (if (= op :assert) (assoc m [rel key] row) (dissoc m [rel key])))
                       {}
                       (sort-by :pos (mapcat #(when (contains? (:unread state) %) (log/of-key lg rels % pos)) ks)))
          changes (vec (for [[[rel key] row] rows] {:op :assert :rel rel :key key :row row}))
          state (-> state
                    (update :admitted (fnil into #{}) ks)
                    (update :unread #(apply disj (or % #{}) ks)))
          r (try [:ok (advance vocab policies state pos changes)]
                 (catch clojure.lang.ExceptionInfo e
                   (if-let [more (:murmur/admit (ex-data e))] [:admit more] (throw e))))]
      (if (= :admit (first r))
        (recur state (second r))
        (assoc v :state (first (second r)))))))

(defn- apply-one
  "Apply the transaction `tx` to the engine's database value, answering the new value and what the
   position emitted, or the Failure. A read during it naming a key not yet read admits that key
   (`admitted-value`, from the log `lg`) and applies the transaction again."
  [lg {:keys [vocab policies state] :as v} {:keys [pos changes] :as tx}]
  (let [r (try
            (let [[s out] (advance vocab policies state pos changes)]
              [(assoc v :state s) out])
            (catch clojure.lang.ExceptionInfo e
              (cond
                (:murmur/admit (ex-data e)) [::admit (:murmur/admit (ex-data e))]
                :else (if-let [f (failure-of e pos :step)] [nil f] (throw e)))))]
    (if (= ::admit (first r))
      (recur lg (admitted-value lg v (second r)) tx)
      r)))

(defn ^{:malli/schema [:=> [:cat :any] StepResult]}
  step!
  "Apply the transactions after the engine's position, one position at a time, answering the
   derived deltas each position emitted, stamped with it — `{:pos p :deltas {rel delta}
   :repaired n}` — or the failed position, relation and rule beside the positions applied before
   it. Each position is published whole: the engine is at the last position that applied."
  [engine]
  (locking (:lock engine)
    (loop [applied []]
      (let [txs (log/read-from (:log engine) (get-in @(:db engine) [:state :pos]) {:limit 256})]
        (if (empty? txs)
          {:ok applied}
          (let [r (reduce (fn [applied tx]
                            (let [[v out] (apply-one (:log engine) @(:db engine) tx)]
                              (if v
                                (do (reset! (:db engine) v) (conj applied out))
                                (reduced {:failed out :applied applied}))))
                          applied txs)]
            (if (map? r) r (recur r))))))))

(defn ^{:malli/schema [:=> [:cat :any] StepResult]}
  batch!
  "Apply every transaction after the engine's position as one batch: their changes netted
   together, in order, and every group they reach repaired once, as one step stamped with the last
   position. A cold start folds its log this way."
  [engine]
  (locking (:lock engine)
    (let [txs (log/read-from (:log engine) (get-in @(:db engine) [:state :pos]))]
      (if (empty? txs)
        {:ok []}
        (let [[v out] (apply-one (:log engine) @(:db engine) {:pos (:pos (peek txs)) :changes (vec (mapcat :changes txs))})]
          (if v
            (do (reset! (:db engine) v) {:ok [out]})
            {:failed out :applied []}))))))

(defn ^{:malli/schema [:=> [:cat :map :map :map :map] :map]}
  rebuilt
  "The state `state`, computed under the definition hashes `hashes`, made the state of the checked
   vocabulary `vocab` under `policies`: every relation whose hash is unchanged is kept as it is,
   and every other one the policies maintain is computed whole from its inputs, as one batch,
   beside them. Answers `{:ok state}`, or `{:failed f}` — with the rule :base-redefined when a base
   relation's hash differs, since then the log itself has to be folded again."
  [vocab policies state hashes]
  (let [pos (:pos state 0)]
    (if-let [[b] (seq (filter #(not= (get hashes %) (get-in vocab [:hashes %])) (:base vocab)))]
      {:failed {:pos pos :rel b :rule :base-redefined :why (str "the base relation " b "'s declaration changed")}}
      (let [maintained (maintained-set vocab policies)
            kept (into #{} (filter #(= (get hashes %) (get-in vocab [:hashes %]))) (:order vocab))
            state (merge empty-state state)
            state (reduce drop-rel state (remove #(and (kept %)
                                                       (or (contains? maintained %)
                                                           (not= :none (policy-of policies %))))
                                                 (keys (:rels state))))
            held (into #{} (filter kept) (:maintained state))
            fill (filter #(and (contains? maintained %) (not (contains? held %))) (:order vocab))
            state (normalize vocab (assoc state :maintained held))]
        (try
          {:ok (assoc (reduce #(fill-rel vocab %1 %2) state fill) :maintained maintained)}
          (catch clojure.lang.ExceptionInfo e
            (if-let [f (failure-of e pos :rebuild)] {:failed f} (throw e))))))))

(defn ^{:malli/schema [:=> [:cat :any :map] :map]}
  adopt!
  "Replace the engine's vocabulary, policies and state with those in `opts` — the state built
   beside the engine at some earlier position — first stepping that state over every position the
   engine has applied since, then swapping all three in at once. Steps wait while it catches up;
   reads keep being answered from the old state until the swap. With `:expect`, the engine value
   (`value`) the state was built from, the swap is made only if no other adoption has replaced the
   engine's vocabulary or policies since — steps alone it catches up over — and is otherwise
   refused with the rule :adopt-conflict, so a caller builds again from the value now. Answers
   `{:ok pos}`, or the failure, leaving the engine as it was."
  [engine {:keys [vocab policies state expect]}]
  (locking (:lock engine)
    (let [cur @(:db engine)
          target (get-in cur [:state :pos])]
      (if (and expect (not (and (identical? (:vocab cur) (:vocab expect))
                                (identical? (:policies cur) (:policies expect)))))
        {:failed {:pos target :rel :engine :rule :adopt-conflict
                  :why "another adoption replaced the engine's vocabulary or policies since the state was built"}}
        (let [v {:vocab (or vocab (:vocab cur)) :policies (or policies (:policies cur)) :state state}
              _ (check-policies! (:vocab v) (:policies v))
              r (reduce (fn [v tx]
                          (let [[v' out] (apply-one (:log engine) v tx)]
                            (if v' v' (reduced {:failed out}))))
                        v (log/read-from (:log engine) (:pos state) {:limit (max 0 (- target (:pos state)))}))]
          (if (:failed r)
            r
            (do (reset! (:db engine) r) {:ok target})))))))

;; ---------------------------------------------------------------------------------------------
;; Reading

(defn- where-rows [rows where]
  (if (seq where)
    (into {} (filter (fn [[_ row]] (every? (fn [[a v]] (= v (get row a))) where))) rows)
    rows))

(defn- covered-gkey [group where] (when (every? #(contains? where %) group) (mapv where group)))

(defn- evict [state rel max-groups]
  (let [groups (get-in state [:rels rel])]
    (if (and max-groups (< max-groups (count groups)))
      (let [victims (take (- (count groups) max-groups) (sort-by (comp :verified-at :trace val) groups))]
        (update-in state [:rels rel] #(apply dissoc % (map key victims))))
      state)))

(defn- lazy-groups
  "The groups `gkeys` of the unmaintained relation `rel`, from what the state keeps where it is
   fresh and computed now where it is not: `[groups computed]`, `computed` the groups to keep."
  [vocab state rel plan gkeys]
  (reduce (fn [[groups computed] gkey]
            (let [held (get-in state [:rels rel gkey])]
              (if (and held (not (trace/stale? (:trace held) (:moved state) (get-in vocab [:hashes rel]))))
                [(assoc groups gkey held) computed]
                (let [{:keys [group exists? reads]} (compute-group vocab state rel plan gkey (fn [_ r] r))
                      ;; An unmaintained group is never stepped, so it keeps no sorted rows.
                      g (assoc (dissoc group :ms) :trace (trace/record (trace-reads vocab state plan reads gkey)
                                                          (get-in vocab [:hashes rel]) (:pos state)
                                                          (:trace held) (not= (:out held) (:out group))))]
                  (if (kept? plan exists? (:out g))
                    [(assoc groups gkey g) (assoc computed gkey g)]
                    [groups (assoc computed gkey nil)])))))
          [{} {}] gkeys))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  value
  "The engine's database value now — its vocabulary, policies and the state of one whole position,
   `(get-in v [:state :pos])` — to read from with `read-value`, so that rows and the position they
   reflect come from one value however the engine steps meanwhile."
  [engine]
  @(:db engine))

(declare read-value)

(defn ^{:malli/schema [:=> [:cat :map :keyword :any] :any]}
  fold-accumulator
  "The accumulator of the fold `rel`'s group `gkey` at the engine value `v` (`value`): what its
   :add and :retract calls built from the rows that reached the group — nil where the group holds
   no row, or `rel` is not a maintained fold (and where the accumulator is itself nil). For a host
   that reads a group whole, where extracting it as rows would cost its size at every step."
  [v rel gkey]
  (let [{:keys [vocab state]} v]
    (when (and (= :fold (get-in vocab [:plans rel :kind])) (contains? (:maintained state) rel))
      (get-in state [:rels rel (log/admitted gkey) :acc]))))

(defn ^{:malli/schema [:=> [:cat :any [:sequential :any]] :nil]}
  admit!
  "Start reading the keys `ks` of the vocabulary's admission attribute — a reading that newly reads
   them, or a read naming them: each not admitted yet is recomputed from the log
   (`admitted-value`). A vocabulary declaring no admission reads every key already. A halted engine
   derives nothing: it notes the keys in its store, and reads them once restarted."
  [engine ks]
  (locking (:lock engine)
    (let [v @(:db engine)
          new (remove #(admitted-key? (:vocab v) (:state v) %) ks)]
      (when (seq new)
        (reset! (:db engine) (admitted-value (:log engine) v new)))))
  nil)

(defn ^{:malli/schema [:=> [:cat :any :keyword [:? :map]] ReadResult]}
  read-rel
  "The rows of `rel` at the engine's position, row key to row, those whose attributes equal
   `where`'s. A :lazy group the engine does not hold, or holds stale, is computed — never read as
   empty — and kept; a :none relation is computed and never kept; a computation that fails answers
   the failure and keeps nothing."
  ([engine rel] (read-rel engine rel {}))
  ([engine rel where]
   (when-let [attr (get-in (value engine) [:vocab :admission :attr])]
     (when (contains? where attr)
       (admit! engine [(get where attr)])))
   (read-value engine (value engine) rel where)))

(defn ^{:malli/schema [:=> [:cat :any :map :keyword :map] ReadResult]}
  read-value
  "`read-rel` at the engine value `v` (`value`), its rows those of `v`'s position. The :lazy groups
   it computes are kept only while the engine still holds `v`'s position, vocabulary and
   policies, and still does not maintain `rel`."
  [engine v rel where]
   (let [{:keys [vocab policies state]} v
         asked where
         where (log/admitted where)
         pos (:pos state)
         plan (get-in vocab [:plans rel])]
     (cond
       (not (map? where))
       {:failed {:pos pos :rel rel :rule :shape
                 :why (str "the slice " (pr-str asked) " is not a map of attributes to plain values")}}
       (contains? (:base vocab) rel) {:ok (where-rows (get-in state [:base rel] {}) where)}
       (nil? plan) {:failed {:pos pos :rel rel :rule :unknown-relation :why (str "no relation " rel " is declared")}}
       (contains? (:maintained state) rel)
       {:ok (where-rows (if-let [gkey (and (not (:pass-through plan)) (covered-gkey (:group plan) where))]
                          (get-in state [:rels rel gkey :out] {})
                          (rows-of vocab state rel))
                        where)}
       :else
       (try
         (let [gkeys (if-let [gkey (covered-gkey (:group plan) where)] [gkey] (group-keys state plan))
               [groups computed] (lazy-groups vocab state rel plan gkeys)]
           (when (= :lazy (policy-of policies rel))
             (swap! (:db engine)
                    (fn [v]
                      (if (and (= pos (get-in v [:state :pos]))
                               (identical? vocab (:vocab v)) (identical? policies (:policies v))
                               (not (contains? (get-in v [:state :maintained]) rel)))
                        (update v :state
                                #(evict (reduce-kv (fn [s gkey g]
                                                     (if g (assoc-in s [:rels rel gkey] g) (update-in s [:rels rel] dissoc gkey)))
                                                   % computed)
                                        rel (get-in policies [rel :evict :max-groups])))
                        v))))
           {:ok (where-rows (reduce (fn [acc g] (into acc (:out g))) {} (vals groups)) where)})
         (catch clojure.lang.ExceptionInfo e
           (if-let [f (failure-of e pos rel)] {:failed f} (throw e)))))))

(defn- explain-support
  "What explain needs of an engine, handed to it as capabilities so the trace module never reaches
   the engine's state itself: pin the engine's value now, locate a row's group in a pinned value,
   and re-run one group of it with its reads recorded — both at the one pinned position."
  [engine]
  {:pin (fn [] (value engine))
   :locate (fn [v rel k]
             (let [{:keys [vocab state]} v
                   k (log/admitted k)
                   {:keys [group key] :as plan} (get-in vocab [:plans rel])]
               (if (or (nil? plan) (not (and (vector? k) (= (count k) (count key)))))
                 {:failed {:pos (:pos state) :rel rel :rule :unknown-relation
                           :why (str rel " is not a derived relation keyed by " (pr-str k))}}
                 (let [gm (select-keys (zipmap key k) group)
                       r (read-value engine v rel gm)]
                   (cond
                     (:failed r) r
                     (not (contains? (:ok r) k)) {:absent k}
                     :else {:gkey (mapv gm group) :key k :row (get (:ok r) k)})))))
   :rerun (fn [v rel gkey record]
            (let [{:keys [vocab state]} v
                  plan (get-in vocab [:plans rel])]
              (try
                {:ok (:out (:group (compute-group vocab state rel plan gkey record))) :pos (:pos state)}
                (catch clojure.lang.ExceptionInfo e
                  (if-let [f (failure-of e (:pos state) rel)] {:failed f} (throw e))))))})
