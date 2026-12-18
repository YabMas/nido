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
  (:require [clojure.edn :as edn]
            [nido.libraries.murmur.client :as client]
            [nido.libraries.murmur.groups :as groups]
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
  "The derived relations kept at every step: the :eager ones, every one another relation reads, and
   every pass-through union — it holds no group a policy could leave out."
  [vocab policies]
  (into #{} (filter #(or (= :eager (policy-of policies %)) (seq (get-in vocab [:readers %]))
                         (get-in vocab [:plans % :pass-through])))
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
   admitted yet or one evicted, makes that key resident: it fails what is being computed with the
   rule :admit naming it, and the engine admits it — restoring it from the store, or recomputing its
   rows from the log — and computes again."
  [vocab state by vals]
  (when-let [attr (get-in vocab [:admission :attr])]
    (let [i (.indexOf ^java.util.List by attr)]
      (when-not (neg? i)
        (let [v (nth vals i)]
          (when (or (not (admitted-key? vocab state v)) (contains? (:evicted state) v))
            (throw (ex-info (str "a read names " (pr-str v) ", not resident")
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
  ;; read without the admission check: a group's own keyed reads name its key first, and restoring
  ;; or evicting a key reads its tiers while the key is still away
  (boolean (and tier (seq (get-in state [:idx [tier (get-in vocab [:plans tier :group])] gkey])))))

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
    [(cond-> (update-hot state rel plan gkey (and ex (not (cold? vocab state plan gkey))))
       (:track state) (update :dirty (fnil conj #{}) [rel gkey]))
     delta]))

(defn- admitted-changes
  "The changes of a transaction the engine holds, and the keys whose changes it dropped: under an
   admission, a change to a relation keyed first by the admission attribute is held only for an
   admitted key, and a base relation no derived relation reads is not held at all."
  [vocab state changes]
  (if-let [{:keys [attr]} (:admission vocab)]
    (let [evicted (or (:evicted state) #{})
          keyed? #(= attr (first (get-in vocab [:relations % :key])))
          ;; a fact landing in an evicted key's slice makes it resident first (fault-in on write)
          back (into #{} (keep (fn [{:keys [rel key]}] (when (and (keyed? rel) (contains? evicted (first key))) (first key))))
                     changes)]
      (when (seq back)
        (throw (ex-info (str "a transaction writes to " (pr-str back) ", not resident")
                        {:murmur/rule :admit :murmur/admit back})))
      (reduce (fn [[kept unread] {:keys [rel key] :as c}]
                (cond
                  (not (seq (get-in vocab [:readers rel]))) [kept unread]
                  (and (keyed? rel) (not (admitted-key? vocab state (first key))))
                  [kept (conj unread (first key))]
                  :else [(conj kept c) unread]))
              [[] #{}] changes))
    [changes #{}]))

(defn- note-dirty
  "State with the owners and base relations a transaction's held changes move noted, for the next
   flush to write their base rows."
  [vocab kept]
  (fn [state]
    (let [attr (get-in vocab [:admission :attr])]
      (reduce (fn [state {:keys [rel key]}]
                (if (and attr (= attr (first (get-in vocab [:relations rel :key]))))
                  (update state :dirty-owners (fnil conj #{}) (first key))
                  (update state :dirty-base (fnil conj #{}) rel)))
              state kept))))

(defn- note-residency
  "State `state` with its residency directory moved by a transaction at `pos` whose changes are
   `all` (`kept`, those held): the log's clock its :clock reads off `all`, and, for each key whose
   facts it holds, its newest position and clock and whether its newest end fact ends it — :ends
   answers :end or :reopen of a base row."
  [vocab pos all kept]
  (fn [state]
    (let [{:keys [ends clock]} (:residency vocab)
          attr (get-in vocab [:admission :attr])
          at (when clock (clock all))
          state (cond-> state at (update :clock (fn [c] (cond-> (assoc c :at at) (nil? (:first-at c)) (assoc :first-at at)))))]
      (reduce (fn [state {:keys [rel key row]}]
                (if (= attr (first (get-in vocab [:relations rel :key])))
                  (let [k (first key) end (when ends (ends rel row))]
                    (update-in state [:dir k] (fn [d] (cond-> (assoc d :last-pos pos)
                                                        at (assoc :last-at at)
                                                        (= :end end) (assoc :ended? true)
                                                        (= :reopen end) (dissoc :ended?)))))
                  state))
              state kept))))

(defn- advance
  "The state after applying `changes` at position `pos`, with what the position emitted:
   `[state {:pos pos :deltas {rel delta} :repaired n}]`. Throws ex-info carrying :murmur/rule on
   a failure."
  [vocab policies state pos changes]
  (let [maintained (:maintained state)
        all-changes changes
        [changes unread] (admitted-changes vocab state changes)
        state (cond-> state
                (seq unread) (update :unread (fnil into #{}) unread)
                (:track state) ((note-dirty vocab changes))
                (:residency vocab) ((note-residency vocab pos all-changes changes)))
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
  "The state without anything it holds for the derived relation `rel`, its groups noted for the
   next flush to delete from a store."
  [state rel]
  (-> (cond-> state
        (:track state) (update :dirty (fnil into #{}) (map (fn [gkey] [rel gkey])) (keys (get-in state [:rels rel]))))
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
                            (-> (cond-> state (:track state) (update :dirty (fnil conj #{}) [rel gkey]))
                                (assoc-in [:rels rel gkey]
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
  (-> (dissoc state :idx :hot :dirty :dirty-owners :dirty-base :track :admission-n :admission-rows)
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
  [{:keys [log vocab policies state store]}]
  (check-policies! vocab policies)
  (let [maintained (maintained-set vocab policies)
        tracked #(cond-> % store (assoc :track true))
        st (if state
             (let [r (rebuilt vocab policies (tracked state) (:hashes vocab))]
               (if-let [f (:failed r)] (throw (ex-info (:why f) {:failure f})) (:ok r)))
             (tracked (assoc empty-state :maintained maintained)))
        db (atom {:vocab vocab :policies (or policies {}) :state (ensure-indexes vocab st)})
        e {:log log :lock (Object.) :db db :store store}]
    (assoc e :explain (explain-support e))))

;; ---------------------------------------------------------------------------------------------
;; Residency: the per-group store, eviction and fault-in

(defn- owner-of
  "The key of the admission attribute group key `gkey` names first — one the engine has held rows
   of — or nil: the group's owner, evicted and faulted in with it."
  [state gkey]
  (some #(when (or (contains? (:dir state) %) (contains? (:evicted state) %)) %) gkey))

(defn- readers-of [vocab rel]
  (for [[r p] (:plans vocab) [n rd] (:reads p) :when (= rel (:rel rd))] [r n rd]))

(defn- row-less-fold? [vocab rel]
  (let [p (get-in vocab [:plans rel])]
    (and (= :fold (:kind p)) (not (get-in p [:fold :needs-rows])))))

(defn- unions-of
  "The pass-through unions `rel` is an input of: its rows are theirs, and leave and return with them."
  [vocab rel]
  (for [[u p] (:plans vocab) :when (some #{rel} (:pass-through p))] u))

(defn- evictable?
  "THE READERS RULE: whether a group of `rel` whose owner sits at the group attributes `sattrs` may
   be evicted — every read of `rel`, and of a pass-through union holding its rows, slices by every
   one of them, so a read of its rows names its owner and faults it in, or is a fold that keeps no
   rows and reads them only as operations."
  [vocab rel sattrs]
  (and (every? (fn [[r _ {:keys [by]}]] (or (row-less-fold? vocab r) (every? (set by) sattrs)))
               (readers-of vocab rel))
       (every? #(evictable? vocab % sattrs) (unions-of vocab rel))))

(defn- owner-attrs [vocab state rel gkey]
  (let [group (if (contains? (:base vocab) rel) [(get-in vocab [:admission :attr])] (get-in vocab [:plans rel :group]))]
    (set (keep-indexed (fn [i v] (when (or (contains? (:dir state) v) (contains? (:evicted state) v)) (nth group i))) gkey))))

(defn- broadcast-ok?
  "Whether group `gkey` of `plan` may go cold with the keys `ks`: every broadcast read it holds
   slices at values naming one of them, or its tier reads it cold (it is handed no broadcast)."
  [vocab state plan gkey ks]
  (let [gm (zipmap (:group plan) gkey)]
    (every? (fn [[_ {:keys [broadcast on]}]]
              (or (not broadcast) (some ks (mapv gm on)) (cold? vocab state plan gkey)))
            (:reads plan))))

(defn- stored-group
  "Group `g` as the store keeps it: a fold's sorted rows kept as the vector of their entries."
  [g]
  (if-let [ms (:ms g)] (-> g (dissoc :ms) (assoc :ms-entries (vec ms))) g))

(defn- held-group
  "A stored group as the engine holds it."
  [g]
  (if-let [es (:ms-entries g)] (-> g (dissoc :ms-entries) (assoc :ms (into (sorted-map) es))) g))

(defn- index-rows
  "State `st` with `rows` (row key → row) of `rel` added to (`add?`) or removed from every index of
   it, no slice marked as moved."
  [vocab st rel rows add?]
  (reduce (fn [st [_ by :as spec]]
            (reduce-kv (fn [st k row]
                         (let [v (mapv row by)]
                           (if add?
                             (assoc-in st [:idx spec v k] row)
                             (prune-index (update-in st [:idx spec v] dissoc k) spec v))))
                       st rows))
          st (specs-of vocab rel)))

(defn- index-base-rows
  "`index-rows` for the base relation `rel` and every pass-through union its rows are rows of."
  [vocab st rel rows add?]
  (reduce #(index-rows vocab %1 %2 rows add?) st (cons rel (unions-of vocab rel))))

(defn- base-owned? [vocab rel]
  (= (get-in vocab [:admission :attr]) (first (get-in vocab [:relations rel :key]))))

(defn- owned-rel?
  "Whether every group of `rel` is owned by the key its rows come from: it is grouped by the
   admission attribute, and everything it reads is sliced by that attribute and so owned too."
  [vocab rel]
  (let [attr (get-in vocab [:admission :attr])
        {:keys [group reads pass-through]} (get-in vocab [:plans rel])]
    (cond
      (contains? (:base vocab) rel) (base-owned? vocab rel)
      pass-through (every? #(base-owned? vocab %) pass-through)
      :else (and (some #{attr} group)
                 (every? (fn [{:keys [rel by on broadcast]}]
                           (and (not broadcast) (some #{[attr attr]} (map vector by on)) (owned-rel? vocab rel)))
                         (vals reads))))))

(defn- recomputable-by-key?
  "Whether a changed definition of `rel` concerns only groups that leave and return with their
   owner, so each key's are recomputed when it is faulted in; any other relation may hold a
   group that must be resident."
  [vocab rel]
  (boolean (and (:residency vocab) (owned-rel? vocab rel) (evictable? vocab rel #{(get-in vocab [:admission :attr])}))))

(defn- store-meta [vocab state]
  {:hashes (:hashes vocab) :admission (get-in vocab [:admission :declared]) :maintained (or (:maintained state) #{}) :resident? (boolean (:residency vocab))
   :stale (or (:stale state) #{}) :pos (:pos state) :admitted (or (:admitted state) #{}) :unread (or (:unread state) #{})
   :evicted (or (:evicted state) #{}) :dir (or (:dir state) {}) :clock (:clock state)})

(defn- flushed
  "State `state` written to the store `g`: every group a step repaired since the last write (or its
   deletion, where it is gone), the base rows of every key whose facts it held since — their
   deletion, where its last row of a relation is gone — and of every base relation no key owns that
   moved, and what the engine keeps of itself — one transaction, so
   the store is one cut, at the state's position. Answers the state with nothing dirty."
  [vocab g state]
  (let [dirty (or (:dirty state) #{})
        {live true gone false} (group-by (fn [[rel gkey]] (boolean (get-in state [:rels rel gkey]))) dirty)
        ;; an evicted key's base rows are the store's already: a pinned group of its may be dirty
        owners (into #{} (remove #(contains? (:evicted state) %))
                     (concat (:dirty-owners state) (keep (fn [[_ gkey]] (owner-of state gkey)) dirty)))
        owned (into {} (for [rel (:base vocab) :when (base-owned? vocab rel)]
                         [rel (group-by (comp first key) (get-in state [:base rel]))]))
        emptied (for [[rel by-owner] owned k owners :when (not (contains? by-owner k))] [rel [k :murmur/base]])
        base (concat
              (for [[rel by-owner] owned [k rows] by-owner :when (contains? owners k)]
                {:rel rel :gkey [k :murmur/base] :defkey "" :owner k :state (into {} rows)})
              (for [rel (:dirty-base state)]
                {:rel rel :gkey [:murmur/base] :defkey "" :owner nil :state (get-in state [:base rel] {})}))]
    (groups/write! g
                   (concat (for [[rel gkey] live]
                             {:rel rel :gkey gkey :defkey (get-in vocab [:hashes rel]) :owner (owner-of state gkey)
                              :state (stored-group (dissoc (get-in state [:rels rel gkey]) :trace))})
                           base)
                   (concat gone emptied)
                   (store-meta vocab state))
    (dissoc state :dirty :dirty-owners :dirty-base)))

(defn- moved-of [state ks]
  (reduce-kv (fn [acc [_ _ vals :as k] p] (if-let [o (some ks vals)] (assoc-in acc [o k] p) acc)) {} (:moved state)))

(defn- evicted-state
  "State `state` with the resident keys `ks` evicted to the store `g`, after a flush (so the store
   stays one cut): every group a key owns, of a relation the readers rule lets go and whose
   broadcasts allow it, dropped with its rows in every index; its base rows and the positions its
   slices moved at kept beside them; the rest pinned — written, and kept. Answers the state."
  [vocab g state ks]
  (let [state (flushed vocab g state)
        picked (for [[rel gs] (:rels state) [gkey grp] gs
                     :let [o (owner-of state gkey)] :when (contains? ks o)]
                 [rel gkey grp o])
        {go true pin false} (group-by (fn [[rel gkey]]
                                        (boolean (and (evictable? vocab rel (owner-attrs vocab state rel gkey))
                                                      (broadcast-ok? vocab state (get-in vocab [:plans rel]) gkey ks))))
                                      picked)
        base (for [rel (:base vocab) :when (base-owned? vocab rel)
                   [k row] (get-in state [:base rel]) :when (contains? ks (first k))]
               [rel k row])
        moved (moved-of state ks)]
    (groups/write! g
                   (concat
                    (for [[rel gkey grp o] (concat go pin)]
                      {:rel rel :gkey gkey :defkey (get-in vocab [:hashes rel]) :owner o :state (stored-group grp)})
                    (for [[[rel k] rows] (group-by (fn [[rel k]] [rel (first k)]) base)]
                      {:rel rel :gkey [k :murmur/base] :defkey "" :owner k :state (into {} (map (fn [[_ kk row]] [kk row])) rows)})
                    (for [[o m] moved] {:rel :murmur/moved :gkey [o] :defkey "" :owner o :state m}))
                   [] nil)
    (let [state (reduce (fn [st [rel gkey grp]]
                          (-> (index-rows vocab st rel (:out grp) false)
                              (update-in [:rels rel] dissoc gkey)
                              (update-hot rel (get-in vocab [:plans rel]) gkey false)))
                        state go)
          state (reduce (fn [st [rel k row]]
                          (-> (index-base-rows vocab st rel {k row} false) (update-in [:base rel] dissoc k)))
                        state (filter (fn [[rel]] (evictable? vocab rel #{(get-in vocab [:admission :attr])})) base))
          state (update state :moved #(reduce (fn [m [_ kmap]] (apply dissoc m (keys kmap))) % moved))]
      (-> state
          (update :evicted (fnil into #{}) ks)
          (assoc :pinned (+ (:pinned state 0) (count pin)))))))

(defn- restored-state
  "State `state` with the evicted key `k` resident again from the store `g`: its base rows and moved
   positions, then its groups in the vocabulary's order — each with its rows in every index — then
   the hot sets and, for a fold keeping its rows, those rows. A group the engine holds already
   (pinned) is not restored. Answers nil when a stored group was computed under another definition
   key: the key is then recomputed from the log instead."
  [vocab g state k]
  (let [entries (groups/of-owner g k)
        state (update state :evicted disj k)]
    (when-not (some (fn [{:keys [rel defkey]}] (and (contains? (:plans vocab) rel) (not= defkey (get-in vocab [:hashes rel]))))
                    entries)
      (let [order (into {} (map-indexed (fn [i r] [r i])) (:order vocab))
            {base true grps false} (group-by #(boolean (or (= :murmur/moved (:rel %)) (contains? (:base vocab) (:rel %)))) entries)
            state (reduce (fn [st {:keys [rel state]}]
                            (if (= :murmur/moved rel)
                              (update st :moved #(merge-with max state %))
                              (-> (index-base-rows vocab st rel (apply dissoc state (keys (get-in st [:base rel]))) true)
                                  (update-in [:base rel] merge state))))
                          state base)
            todo (->> grps (remove #(get-in state [:rels (:rel %) (:gkey %)])) (sort-by #(order (:rel %)))
                      (map #(update % :state held-group)))
            state (reduce (fn [st {:keys [rel gkey state]}]
                            (index-rows vocab (assoc-in st [:rels rel gkey] state) rel (:out state) true))
                          state todo)
            state (reduce (fn [st {:keys [rel gkey]}]
                            (let [plan (get-in vocab [:plans rel])
                                  st (update-hot st rel plan gkey (not (cold? vocab st plan gkey)))]
                              (if (and (get-in plan [:fold :needs-rows]) (nil? (get-in st [:rels rel gkey :ms])))
                                (assoc-in st [:rels rel gkey :ms] (rows-held vocab st rel gkey))
                                st)))
                          state todo)]
        state))))

(defn- key-history
  "The rows the key `k` holds at position `pos`, from the log: one :assert for each, in log order."
  [lg vocab k pos]
  (let [rels (set (filter #(base-owned? vocab %) (:base vocab)))
        changes (map-indexed #(assoc %2 ::i %1) (sort-by :pos (log/of-key lg rels k pos)))
        newest (reduce (fn [m {:keys [rel key] :as c}] (assoc m [rel key] c)) {} changes)]
    (mapv #(select-keys % [:op :rel :key :row])
          (sort-by ::i (filter #(= :assert (:op %)) (vals newest))))))

(defn- recomputed-state
  "State `state` with the evicted key `k` resident again, recomputed instead of restored: its base
   rows read from the log, then every group it owns computed whole in the vocabulary's order. What
   no key owns holds its rows already, and is left as it is. Every entry the store `g` holds of it
   is noted for the next flush to write over or delete."
  [lg g vocab state k]
  (let [entries (groups/of-owner g k)
        pos (:pos state)
        rows (reduce (fn [m {:keys [rel key row]}] (assoc-in m [rel key] row))
                     {} (filter #(seq (get-in vocab [:readers (:rel %)])) (key-history lg vocab k pos)))
        state (-> state
                  (update :evicted disj k)
                  (update :stale #(disj (or % #{}) k))
                  (update :moved #(reduce (fn [m e] (merge-with max m (:state e))) %
                                          (filter (comp #{:murmur/moved} :rel) entries)))
                  (update :dirty-owners (fnil conj #{}) k)
                  (update :dirty (fnil into #{}) (map (juxt :rel :gkey)) entries))
        state (reduce-kv (fn [st rel rs]
                           (-> (index-base-rows vocab st rel (apply dissoc rs (keys (get-in st [:base rel]))) true)
                               (update-in [:base rel] merge rs)))
                         state rows)]
    (first
     (reduce
      (fn [[state rows] rel]
        (let [{:keys [group reads pass-through] :as plan} (get-in vocab [:plans rel])]
          (if pass-through
            [state (assoc rows rel (into {} (map rows) pass-through))]
            (let [gkeys (into #{}
                              (comp (mapcat (fn [{:keys [rel broadcast] :as rd}]
                                              (when-not broadcast (map #(gkey-from group rd %) (vals (get rows rel))))))
                                    (filter #(= k (owner-of state %))))
                              (vals reads))]
              (reduce
               (fn [[state rows] gkey]
                 (if-let [held (get-in state [:rels rel gkey])]
                   [state (update rows rel merge (:out held))]
                   (let [{g :group :keys [exists? reads]}
                         (binding [*repairing* rel] (compute-group vocab state rel plan gkey (fn [_ r] r)))]
                     (if (kept? plan exists? (:out g))
                       [(-> (index-rows vocab state rel (:out g) true)
                            (assoc-in [:rels rel gkey]
                                      (assoc g :trace (trace/record (trace-reads vocab state plan reads gkey)
                                                                    (get-in vocab [:hashes rel]) pos nil true)))
                            (update-hot rel plan gkey (not (cold? vocab state plan gkey)))
                            (update :dirty conj [rel gkey]))
                        (update rows rel merge (:out g))]
                       [state rows]))))
               [state rows] gkeys)))))
      [state rows] (filter (:maintained state) (:order vocab))))))

(defn- admitted-value
  "The engine's database value `v` with the keys `ks` made resident, and the deltas that emitted:
   `[v deltas]`. An evicted key is restored from the engine's store (`restored-state`), or
   recomputed from the log when its stored groups were computed under another definition
   (`recomputed-state`): the engine's answers held its rows all along, so neither emits anything. A
   key held unread is recomputed from the log — its history read by key (`log/of-key`) and applied
   as one transaction at the value's position, so everything it reaches is repaired as a batch
   would leave it. Any other key is simply admitted. A key that names further keys not resident
   makes them resident in turn, and its own history is applied with theirs."
  [{lg :log g :store} {:keys [vocab policies state] :as v} ks]
  (loop [state state ks (set ks) unread #{}]
    (let [pos (:pos state)
          unread (into unread (filter #(contains? (:unread state) %)) ks)
          state (-> state
                    (update :admitted (fnil into #{}) (remove #((or (get-in vocab [:admission :admits]) (constantly true)) %) ks))
                    (update :unread #(apply disj (or % #{}) ks)))
          state (reduce (fn [st k]
                          (or (when-not (contains? (:stale st) k) (restored-state vocab g st k))
                              (recomputed-state lg g vocab st k)))
                        state (filter #(contains? (:evicted state) %) ks))
          changes (into [] (mapcat #(key-history lg vocab % pos)) unread)
          r (if (empty? changes)
              {:ok [state {:deltas {}}]}
              (try {:ok (advance vocab policies state pos changes)}
                   (catch clojure.lang.ExceptionInfo e
                     (if-let [more (:murmur/admit (ex-data e))] {:admit more} (throw e)))))]
      (if-let [more (:admit r)]
        (recur state more unread)
        (let [[state out] (:ok r)]
          [(assoc v :state state) (:deltas out)])))))

(defn- admitted-entries [ks]
  (for [k ks] {:rel :murmur/admitted :gkey [k] :defkey "" :owner nil :state true}))

(defn- publish-value!
  "Make `v` the engine's database value. Which keys a read has named is the one thing a store's cut
   and the log after it do not say, so a key newly admitted is written to the store first."
  [{:keys [db store]} v]
  (let [before (get-in @db [:state :admitted] #{})
        now (get-in v [:state :admitted] #{})]
    (when (and store (not= (count before) (count now)))
      (groups/write! store (admitted-entries (remove before now)) [] nil))
    (reset! db v)))

(defn- made-resident
  "The engine value `v` with the keys `ks` made resident outside a step, kept as the engine's while
   it still holds `v`. Each relation it changed is counted under :admission-n, with the deltas since
   the last step under :admission-rows: a subscriber's view at this position lacks them."
  [engine v ks]
  (locking (:lock engine)
    (let [[v' deltas] (admitted-value engine v ks)
          v' (update v' :state
                     #(reduce-kv (fn [s rel delta]
                                   (-> s
                                       (update-in [:admission-n rel] (fnil inc 0))
                                       (update-in [:admission-rows rel] (fnil conj []) delta)))
                                 % deltas))]
      (when (identical? v @(:db engine)) (publish-value! engine v'))
      v')))

(defn- apply-one
  "Apply the transaction `tx` to the engine's database value, answering the new value and what the
   position emitted, or the Failure. A read during it naming a key not resident, or a fact written
   to one, makes that key resident (`admitted-value`) and applies the transaction again; what that
   emitted is part of what the position emits."
  [engine v {:keys [pos changes]}]
  (let [attempt (fn [f] (try (f)
                             (catch clojure.lang.ExceptionInfo e
                               (if-let [ks (:murmur/admit (ex-data e))]
                                 [::admit ks]
                                 (if-let [f (failure-of e pos :step)] [nil f] (throw e))))))]
    (loop [v v admitted {}]
      (let [[s out :as r] (attempt #(advance (:vocab v) (:policies v) (:state v) pos changes))]
        (cond
          (nil? s) r
          (= ::admit s) (let [[v' deltas :as r] (attempt #(admitted-value engine v out))]
                          (if v' (recur v' (composed admitted deltas)) r))
          :else [(assoc v :state (dissoc s :admission-rows))
                 (cond-> out (seq admitted) (update :deltas #(composed admitted %)))])))))

(defn- halted-failure [state]
  {:pos (:pos state) :rel :engine :rule :unavailable
   :why "the engine is halted; it steps nothing until restarted"})

(defn ^{:malli/schema [:=> [:cat :any] StepResult]}
  step!
  "Apply the transactions after the engine's position, one position at a time, answering the
   derived deltas each position emitted, stamped with it — `{:pos p :deltas {rel delta}
   :repaired n}` — or the failed position, relation and rule beside the positions applied before
   it. Each position is published whole: the engine is at the last position that applied."
  [engine]
  (locking (:lock engine)
    (if (:halted (:state @(:db engine)))
      {:failed (halted-failure (:state @(:db engine))) :applied []}
    (loop [applied []]
      (let [txs (log/read-from (:log engine) (get-in @(:db engine) [:state :pos]) {:limit 256})]
        (if (empty? txs)
          {:ok applied}
          (let [r (reduce (fn [applied tx]
                            (let [[v out] (apply-one engine @(:db engine) tx)]
                              (if v
                                (do (publish-value! engine v) (conj applied out))
                                (reduced {:failed out :applied applied}))))
                          applied txs)]
            (if (map? r) r (recur r)))))))))

(defn- batch-to!
  "`batch!` over the transactions up to the position `to`, or over every one when it is nil."
  [engine to]
  (locking (:lock engine)
    (let [{:keys [pos halted] :as state} (:state @(:db engine))
          txs (when-not halted
                (log/read-from (:log engine) pos (if to {:limit (max 0 (- to pos))} {})))]
      (cond
        halted {:failed (halted-failure state) :applied []}
        (empty? txs) {:ok []}
        :else
        (let [[v out] (apply-one engine @(:db engine) {:pos (:pos (peek txs)) :changes (vec (mapcat :changes txs))})]
          (if v
            (do (publish-value! engine v) {:ok [out]})
            {:failed out :applied []}))))))

(defn ^{:malli/schema [:=> [:cat :any] StepResult]}
  batch!
  "Apply every transaction after the engine's position as one batch: their changes netted
   together, in order, and every group they reach repaired once, as one step stamped with the last
   position. A cold start folds its log this way. A halted engine refuses, as it does a step."
  [engine]
  (batch-to! engine nil))

(defn ^{:malli/schema [:=> [:cat :map :map :map :map] :map]}
  rebuilt
  "The state `state`, computed under the definition hashes `hashes`, made the state of the checked
   vocabulary `vocab` under `policies`: every relation whose hash is unchanged is kept as it is,
   and every other one the policies maintain is computed whole from its inputs, as one batch,
   beside them. Answers `{:ok state}`, or `{:failed f}` — with the rule :base-redefined when a base
   relation's hash differs, since then the log itself has to be folded again, and :evicted-keys
   when a relation has to be computed while some keys' rows are away in a store."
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
        (if (and (seq fill) (seq (:evicted state)))
          {:failed {:pos pos :rel (first fill) :rule :evicted-keys
                    :why (str (first fill) " cannot be computed whole while keys are evicted; make them resident first")}}
          (try
            {:ok (assoc (reduce #(fill-rel vocab %1 %2) state fill) :maintained maintained)}
            (catch clojure.lang.ExceptionInfo e
              (if-let [f (failure-of e pos :rebuild)] {:failed f} (throw e)))))))))

(defn ^{:malli/schema [:=> [:cat :any :map] :map]}
  adopt!
  "Replace the engine's vocabulary, policies and state with those in `opts` — the state built
   beside the engine at some earlier position — first stepping that state over every position the
   engine has applied since, then swapping all three in at once. Steps wait while it catches up;
   reads keep being answered from the old state until the swap. With `:expect`, the engine value
   (`value`) the state was built from, the swap is made only if no other adoption has replaced the
   engine's vocabulary or policies since — steps alone it catches up over — and is otherwise
   refused with the rule :adopt-conflict, so a caller builds again from the value now. A key the
   engine admitted since is admitted in the new state too. A halted engine refuses. Answers
   `{:ok pos}`, or the failure, leaving the engine as it was."
  [engine {:keys [vocab policies state expect]}]
  (locking (:lock engine)
    (let [cur @(:db engine)
          target (get-in cur [:state :pos])]
      (cond
        (:halted (:state cur)) {:failed (halted-failure (:state cur))}
        (and expect (not (and (identical? (:vocab cur) (:vocab expect))
                              (identical? (:policies cur) (:policies expect)))))
        {:failed {:pos target :rel :engine :rule :adopt-conflict
                  :why "another adoption replaced the engine's vocabulary or policies since the state was built"}}
        :else
        (let [v {:vocab (or vocab (:vocab cur)) :policies (or policies (:policies cur)) :state state}
              _ (check-policies! (:vocab v) (:policies v))
              r (reduce (fn [v tx]
                          (let [[v' out] (apply-one engine v tx)]
                            (if v' v' (reduced {:failed out}))))
                        v (log/read-from (:log engine) (:pos state) {:limit (max 0 (- target (:pos state)))}))
              since (when-not (:failed r) (remove (get-in r [:state :admitted] #{}) (get-in cur [:state :admitted])))
              r (if (seq since)
                  (try (first (admitted-value engine r since))
                       (catch clojure.lang.ExceptionInfo e
                         (if-let [f (failure-of e target :rebuild)] {:failed f} (throw e))))
                  r)
              same-hash (fn [[rel _]] (= (get-in cur [:vocab :hashes rel]) (get-in (:vocab v) [:hashes rel])))]
          (if (:failed r)
            r
            (do (publish-value! engine
                                ;; what the engine admitted outside a step is still to be told its subscribers
                                (update r :state assoc
                                        :admission-n (get-in cur [:state :admission-n] {})
                                        :admission-rows (into {} (filter same-hash) (get-in cur [:state :admission-rows]))))
                {:ok target})))))))

;; ---------------------------------------------------------------------------------------------
;; Residency verbs

(defn- no-store! []
  (throw (ex-info "the engine keeps no store: residency needs one (`:store`)" {:murmur/rule :no-store})))

(defn ^{:malli/schema [:=> [:cat :any] :int]}
  flush!
  "Write to the engine's store every group a step repaired since the last write, the base rows of
   every key whose facts it held since, and what the engine keeps of itself — one cut, at its
   position. Answers the position written. A halted engine has nothing to write: the store keeps the
   cut it is restarted from, whose position is answered."
  [engine]
  (locking (:lock engine)
    (let [{:keys [vocab state]} @(:db engine) g (or (:store engine) (no-store!))]
      (if (:halted state)
        (:pos (groups/meta-of g) 0)
        (do (swap! (:db engine) assoc :state (flushed vocab g state))
            (:pos state))))))

(defn ^{:malli/schema [:=> [:cat :any [:sequential :any]] :map]}
  evict!
  "Evict the resident keys `ks` to the engine's store (`evicted-state`): a flush, then every group
   they own that the readers rule lets go, with their base rows and moved positions, dropped from
   memory; the groups it does not let go are pinned. Answers {:evicted n :pinned n}."
  [engine ks]
  (locking (:lock engine)
    (let [{:keys [vocab state]} @(:db engine) g (or (:store engine) (no-store!))
          ks (set (remove #(contains? (:evicted state) %) ks))
          before (:pinned state 0)]
      (if (or (:halted state) (empty? ks))
        {:evicted 0 :pinned 0}
        (let [st (evicted-state vocab g state ks)]
          (swap! (:db engine) assoc :state st)
          {:evicted (count ks) :pinned (- (:pinned st 0) before)})))))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  due
  "The resident keys the vocabulary's residency ends now: every one whose newest end fact ends it,
   and — with an :idle-ms — every one with no fact for that long of the log's clock (one whose last
   fact predates the clock is idle since the clock began). {:ended [k …] :idle [k …]}"
  [engine]
  (let [{:keys [vocab state]} @(:db engine)
        idle-ms (get-in vocab [:residency :idle-ms])
        {:keys [at first-at]} (:clock state)
        evicted (or (:evicted state) #{})]
    (reduce-kv (fn [acc k {:keys [ended? last-at]}]
                 (cond
                   (contains? evicted k) acc
                   ended? (update acc :ended conj k)
                   (and idle-ms at (< (+ (or last-at first-at at) idle-ms) at)) (update acc :idle conj k)
                   :else acc))
               {:ended [] :idle []} (:dir state))))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  sweep!
  "Evict every key the residency ends now (`due`). Answers what `due` named, with the counts."
  [engine]
  (let [d (due engine)]
    (merge d (evict! engine (concat (:ended d) (:idle d))))))

(declare value admit!)

(defn- eager-entry?
  "Whether a stored entry must be resident from a cold start on, not faulted in with its owner: a
   group no key owns, or whose owner is not one left evicted, or one eviction pins — of a relation some reader does not slice by its owner,
   or holding a broadcast read, which a group not resident would miss; or base rows no key owns, or
   of a relation eviction pins."
  [vocab state {:keys [rel gkey owner]}]
  (if (contains? (:base vocab) rel)
    (or (not (contains? (:evicted state) owner)) (not (evictable? vocab rel #{(get-in vocab [:admission :attr])})))
    (when-let [plan (get-in vocab [:plans rel])]
      (or (not (contains? (:evicted state) owner))
          (some :broadcast (vals (:reads plan)))
          (not (evictable? vocab rel (owner-attrs vocab state rel gkey)))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  from-store
  "An engine over `(:log opts)` for the checked vocabulary `(:vocab opts)` under `(:policies opts)`,
   started from its store `(:store opts)` (a `groups` store): at the position of the store's last
   cut, every entry that must be resident (`eager-entry?`) read back — one row at a time, parsed
   only when kept — and every key it owns otherwise left evicted, to be faulted in when a fact lands
   in it or a read names it; then the log after that position folded as one batch; then every key
   the store says a read had named and the engine does not read yet admitted. A store written under
   another :admission, or under another declaration of a relation that may hold a group that must be resident, or of any base
   relation, is cleared and the whole log folded instead; under another declaration of a relation
   whose groups come and go with their owner (`recomputable-by-key?`), every key is :stale:
   recomputed from the log, not restored, when it is faulted in. Answers `{:ok engine :from pos}` — 0 when folded whole —
   or `{:failed f}`. With `(:to opts)`, a position at or after the cut, the log is folded up to it
   and the rest left to be stepped."
  [{:keys [log vocab policies store to]}]
  (let [meta (groups/meta-of store)
        dir (or (:dir meta) {})
        probe {:dir dir :evicted (into (or (:evicted meta) #{}) (keys dir))}
        stale? (fn [{:keys [rel defkey]}] (and (contains? (:plans vocab) rel) (not= defkey (get-in vocab [:hashes rel]))))
        {:keys [eager named outdated]}
        (groups/reduce-entries store
                               (fn [acc {:keys [rel gkey owner] :as e}]
                                 (cond
                                   (= :murmur/admitted rel) (update acc :named conj (first gkey))
                                   (eager-entry? vocab probe e) (update acc :eager conj e)
                                   (stale? e) (update acc :outdated conj owner)
                                   :else acc))
                               {:eager [] :named #{} :outdated #{}})
        moved? #(not= (get-in meta [:hashes %]) (get-in vocab [:hashes %]))
        changed (filter moved? (:order vocab))
        usable? (and (:pos meta) (:maintained meta)
                     (not-any? moved? (:base vocab))
                     ;; which keys were derived is the admission's: a cut taken under another one
                     ;; holds another set of keys' history, so it is folded again from the log
                     (= (:admission meta) (get-in vocab [:admission :declared]))
                     (or (empty? changed) (and (:resident? meta) (every? #(recomputable-by-key? vocab %) changed)))
                     (not-any? stale? eager))
        named (into named (:admitted meta))
        caught-up (fn [e from]
                    (try (admit! e named)
                         (swap! (:db e) update :state dissoc :admission-n :admission-rows)
                         {:ok e :from from}
                         (catch clojure.lang.ExceptionInfo ex
                           (if-let [f (failure-of ex (get-in (value e) [:state :pos]) :engine)] {:failed f} (throw ex)))))
        start (fn [state]
                (try (engine {:log log :vocab vocab :policies policies :state state :store store})
                     (catch clojure.lang.ExceptionInfo ex
                       (if-let [f (:failure (ex-data ex))] {:failed f} (throw ex)))))]
    (if-not usable?
      (do (when (:pos meta)
            (groups/clear! store)
            (groups/write! store (admitted-entries named) [] nil))
          (let [e (start nil)]
            (if (:failed e) e
                (let [r (batch-to! e to)] (if (:failed r) {:failed (:failed r)} (caught-up e 0))))))
      (let [eager (map #(assoc % :state (held-group (edn/read-string (:state-text %)))) eager)
            {base true grps false} (group-by #(contains? (:base vocab) (:rel %)) eager)
            st {:pos (:pos meta) :moved {} :clock (:clock meta)
                ;; a key named after the cut was written unread: it is admitted once caught up
                :admitted (into #{} (remove (:unread meta)) named) :unread (:unread meta)
                :dir dir :evicted (:evicted probe)
                :stale (if (seq changed) (:evicted probe) (into (or (:stale meta) #{}) outdated))
                :base (reduce (fn [m {:keys [rel state]}] (if (seq state) (update m rel merge state) m)) {} base)
                :rels (reduce (fn [m {:keys [rel gkey state]}] (assoc-in m [rel gkey] state)) {} grps)
                :maintained (into (:maintained meta) changed)}
            e (start st)]
        (if (:failed e)
          e
          (do
            ;; the engine rebuilds a fold's sorted rows from its slice, which holds only what is
            ;; resident: the stored rows are put back over them
            (swap! (:db e) update :state
                   (fn [s] (reduce (fn [s {:keys [rel gkey state]}] (if (:ms state) (assoc-in s [:rels rel gkey :ms] (:ms state)) s))
                                   s grps)))
            (let [r (batch-to! e to)]
              (if (:failed r) {:failed (:failed r)} (caught-up e (:pos meta))))))))))

(defn ^{:malli/schema [:=> [:cat :any] :nil]}
  halt!
  "Drop everything the engine holds of its derived state — its groups, indexes, base rows — keeping
   only its position: a halted engine refuses to step and answers every read :unavailable until
   `restart!`. What a heap guard does when the heap crosses its threshold."
  [engine]
  (locking (:lock engine)
    (swap! (:db engine) update :state (fn [st] {:pos (:pos st) :halted true :maintained #{}})))
  nil)

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  halted?
  "Whether the engine is halted (`halt!`)."
  [engine]
  (boolean (:halted (:state @(:db engine)))))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  restart!
  "Restart a halted engine from its store's last cut (`from-store`): what must be resident read
   back, every other key left to be faulted in, the log from the cut to the position it halted at
   folded as one batch. What was posted while it was halted is left to `step!`: the keys a read
   names depend on the steps, and those it had named by the halt are in the store. The engine stays
   the same engine to whoever holds it. Answers {:ok pos}, the position it halted at, or the
   failure."
  [engine]
  (locking (:lock engine)
    (let [{:keys [vocab policies state]} @(:db engine)
          r (from-store {:log (:log engine) :vocab vocab :policies policies :to (:pos state)
                         :store (or (:store engine) (no-store!))})]
      (if-let [f (:failed r)]
        {:failed f}
        (do (reset! (:db engine) @(:db (:ok r)))
            {:ok (get-in @(:db engine) [:state :pos])})))))

(defn- charge
  "An estimate of the heap bytes value `x` holds, by a walk of its structure: a 16-byte header per
   object, 4-byte references, a string's chars as bytes, a collection's entries; keywords and
   symbols, interned, nothing."
  ^long [x]
  (cond
    (nil? x) 0
    (or (keyword? x) (symbol? x) (boolean? x)) 0
    (string? x) (+ 40 (.length ^String x))
    (number? x) 24
    (map? x) (+ 48 (* 8 (count x)) (reduce-kv (fn [^long n k v] (+ n (charge k) (charge v))) 0 x))
    (coll? x) (+ 48 (* 4 (count x)) (reduce (fn [^long n v] (+ n (charge v))) 0 x))
    :else 32))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  charges
  "Per resident key, a structural estimate of the bytes its groups and base rows hold — what a soft
   budget evicts by, coldest first. {key {:bytes n :last-pos p}}"
  [engine]
  (let [{:keys [vocab state]} @(:db engine)
        add (fn [m k n] (if k (update-in m [k :bytes] (fnil + 0) n) m))
        m (reduce-kv (fn [m _ gs] (reduce-kv (fn [m gkey g] (add m (owner-of state gkey) (charge (dissoc g :trace)))) m gs))
                     {} (:rels state))
        m (reduce (fn [m rel]
                    (if (base-owned? vocab rel)
                      (reduce-kv (fn [m k row] (add m (first k) (charge row))) m (get-in state [:base rel]))
                      m))
                  m (:base vocab))]
    (into {} (for [[k v] m :when (not (contains? (:evicted state) k))]
               [k (assoc v :last-pos (get-in state [:dir k :last-pos] 0))]))))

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
          new (filter #(or (not (admitted-key? (:vocab v) (:state v) %)) (contains? (:evicted (:state v)) %)) ks)]
      (when (seq new)
        (if (:halted (:state v))
          (when-let [g (:store engine)] (groups/write! g (vec (admitted-entries (distinct new))) [] nil))
          (made-resident engine v new)))))
  nil)

(defn- stored-rows
  "The rows of `rel` the evicted keys of the engine value `v` hold in the engine's store: each
   evicted group's output not held in memory, a base relation's rows, a pass-through union's
   inputs'. A group computed under another definition is never read (`read-value` has its key
   recomputed first)."
  [engine {:keys [vocab state]} rel]
  (let [evicted (:evicted state)
        g (:store engine)
        base-rows (fn [r] (for [{:keys [gkey owner] stored :state} (groups/of-rel g r)
                                :when (and (contains? evicted owner) (= :murmur/base (peek gkey)))
                                kv stored]
                            kv))]
    (cond
      (contains? (:base vocab) rel) (base-rows rel)
      (get-in vocab [:plans rel :pass-through]) (mapcat base-rows (get-in vocab [:plans rel :pass-through]))
      :else (let [held (get-in state [:rels rel])]
              (for [{:keys [gkey owner defkey] stored :state} (groups/of-rel g rel)
                    :when (and (contains? evicted owner) (= defkey (get-in vocab [:hashes rel])))
                    :when (not (contains? held gkey))
                    kv (:out stored)]
                kv)))))

(defn ^{:malli/schema [:=> [:cat :any :keyword [:? :map]] ReadResult]}
  read-rel
  "The rows of `rel` at the engine's position, row key to row, those whose attributes equal
   `where`'s. A :lazy group the engine does not hold, or holds stale, is computed — never read as
   empty — and kept; a :none relation is computed and never kept; a computation that fails answers
   the failure and keeps nothing."
  ([engine rel] (read-rel engine rel {}))
  ([engine rel where]
   (if (and (:store engine) (seq (get-in (value engine) [:state :evicted])))
     ;; the store answers for what is evicted, and must not move on meanwhile
     (locking (:lock engine) (read-value engine (value engine) rel where))
     (read-value engine (value engine) rel where))))

(defn- not-resident
  "The keys a read of `rel`'s slice `where` at the engine value `v` needs resident that are not: one
   the slice names, by the admission attribute or as a group's owner, and — for a read naming none —
   every evicted key whose stored groups another definition computed."
  [{:keys [vocab state]} rel where]
  (when-let [attr (get-in vocab [:admission :attr])]
    (let [evicted? #(contains? (:evicted state) %)
          owner (some->> (covered-gkey (get-in vocab [:plans rel :group]) where) (owner-of state))]
      (cond
        (contains? where attr) (let [k (get where attr)]
                                 (when (or (evicted? k) (not (admitted-key? vocab state k))) [k]))
        (some? owner) (when (evicted? owner) [owner])
        (contains? (:base vocab) rel) nil
        :else (seq (:stale state))))))

(defn ^{:malli/schema [:=> [:cat :any :map :keyword :map] ReadResult]}
  read-value
  "`read-rel` at the engine value `v` (`value`), its rows those of `v`'s position. The :lazy groups
   it computes are kept only while the engine still holds `v`'s position, vocabulary and
   policies, and still does not maintain `rel`; so is a key the read made resident."
  [engine v rel where]
   (let [{:keys [vocab policies state]} v
         asked where
         where (log/admitted where)
         pos (:pos state)
         plan (get-in vocab [:plans rel])]
     (cond
       (:halted state)
       {:failed {:pos pos :rel rel :rule :unavailable :why "the engine is halted; it answers nothing until restarted"}}
       (not (map? where))
       {:failed {:pos pos :rel rel :rule :shape
                 :why (str "the slice " (pr-str asked) " is not a map of attributes to plain values")}}
       (not-resident v rel where)
       (let [r (try (made-resident engine v (not-resident v rel where))
                    (catch clojure.lang.ExceptionInfo e
                      (if-let [f (failure-of e pos rel)] {:failed f} (throw e))))]
         (if (:failed r) r (read-value engine r rel where)))
       (contains? (:base vocab) rel)
       {:ok (where-rows (cond-> (get-in state [:base rel] {})
                          (and (:store engine) (seq (:evicted state))) (into (stored-rows engine v rel)))
                        where)}
       (nil? plan) {:failed {:pos pos :rel rel :rule :unknown-relation :why (str "no relation " rel " is declared")}}
       (contains? (:maintained state) rel)
       {:ok (where-rows (if-let [gkey (and (not (:pass-through plan)) (covered-gkey (:group plan) where))]
                          (get-in state [:rels rel gkey :out] {})
                          (cond-> (rows-of vocab state rel)
                            ;; an evicted key's rows are still the relation's: read from the store —
                            ;; a group's output, or for a pass-through union its inputs' base rows
                            (and (:store engine) (seq (:evicted state)))
                            (into (stored-rows engine v rel))))
                        where)}
       :else
       (try
         (let [gkeys (if-let [gkey (covered-gkey (:group plan) where)] [gkey] (group-keys state plan))
               [groups computed] (lazy-groups vocab state rel plan gkeys)]
           (when (= :lazy (policy-of policies rel))
             (swap! (:db engine)
                    (fn [v]
                      ;; a read begun before a halt keeps nothing: a halted engine holds no group
                      (if (and (not (:halted (:state v))) (= pos (get-in v [:state :pos]))
                               (identical? vocab (:vocab v)) (identical? policies (:policies v))
                               (not (contains? (get-in v [:state :maintained]) rel)))
                        (update v :state
                                #(evict (reduce-kv (fn [s gkey g]
                                                     (cond-> (if g (assoc-in s [:rels rel gkey] g) (update-in s [:rels rel] dissoc gkey))
                                                       ;; a lazy group kept, or gone, is the store's to know too
                                                       (:track s) (update :dirty (fnil conj #{}) [rel gkey])))
                                                   % computed)
                                        rel (get-in policies [rel :evict :max-groups])))
                        v))))
           {:ok (where-rows (reduce (fn [acc g] (into acc (:out g))) {} (vals groups)) where)})
         (catch clojure.lang.ExceptionInfo e
           (if-let [ks (:murmur/admit (ex-data e))]
             (let [r (try (made-resident engine v ks)
                          (catch clojure.lang.ExceptionInfo e
                            (if-let [f (failure-of e pos rel)] {:failed f} (throw e))))]
               (if (:failed r) r (read-value engine r rel where)))
             (if-let [f (failure-of e pos rel)] {:failed f} (throw e))))))))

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
   :rerun (fn rerun [v rel gkey record]
            (let [{:keys [vocab state]} v
                  plan (get-in vocab [:plans rel])]
              (try
                {:ok (:out (:group (compute-group vocab state rel plan gkey record))) :pos (:pos state)}
                (catch clojure.lang.ExceptionInfo e
                  (if-let [ks (:murmur/admit (ex-data e))]
                    (rerun (made-resident engine v ks) rel gkey record)
                    (if-let [f (failure-of e (:pos state) rel)] {:failed f} (throw e)))))))})
