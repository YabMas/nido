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

(def ^:dynamic *admitting*
  "True while an admission applies the history of keys it starts reading: rows that may be ordered
   before what an ordered fold was handed, which the fold's group is computed whole to take."
  false)

(def ^:dynamic *repairing*
  "The derived relation whose group the engine is repairing or computing on this thread, or nil:
   what a host service a derivation calls (a parse service) counts its reads under."
  nil)

(def ^:private ^:dynamic *away-slice*
  "`(f rel by vals)`: the rows a slice holds of evicted keys, away in the store (`away-slices`), bound
   while a fold's group may be computed whole though some of its rows' keys are evicted; or nil."
  nil)

(def ^:private ^:dynamic *away-every*
  "While a rebuild computes a relation over keys away in the store, the derived relations it computes
   for every owner, the :stale keys included; or nil. `*away-slice*` then hands every group its
   slices' away rows, whatever its kind."
  nil)

(def ^:private ^:dynamic *settling*
  "True while `settle!` runs the engine's pending rebuild on this thread: what it calls does not
   settle again."
  false)

(def ^:private ^:dynamic *admit-needs*
  "An atom while a rebuild computes over keys away: a key a slice needs resident is noted in it,
   and the read goes on, instead of failing the computation at the first (`admit-check`), no
   derivation being run from there on, since its slices may lack rows (`compute-group`); the
   rebuild then answers :admit naming them all, at once."
  nil)

(def ^:private ^:dynamic *moved*
  "An atom while a start steps past a relation that failed (`past-failure`): what each application
   of changes moved, base and derived, composed under :moved, and of it what keys admitted late
   brought, under :late too; and the rows of keys recomputed (`recomputed-state`), which moved
   nothing but which a relation let go of was not computed over, under :back, those of them that are
   base rows memory lacked under :fresh; or nil."
  nil)

(declare settle! run-pending! ^:private owner-index)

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

(defn- merged-inputs
  "The rows of the pass-through union `rel` over `inputs`, whose rows by relation are `rows`. Two
   inputs holding one key fail, as they fail a step (`pass-through-delta`)."
  [rel inputs rows]
  (let [merged (into {} (map #(get rows %)) inputs)]
    (when (< (count merged) (reduce + (map #(count (get rows %)) (distinct inputs))))
      (fail! :duplicate-key rel (str "two inputs of the union " rel " hold a row at one key")))
    merged))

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

(defn- held-base?
  "Whether the engine holds rows of the base relation `rel`: under an admission, only one some
   derived relation reads."
  [vocab rel]
  (or (nil? (:admission vocab)) (boolean (seq (get-in vocab [:readers rel])))))

(defn- held-bases
  "The base relations the engine holds rows of under `vocab` (`held-base?`)."
  [vocab]
  (into #{} (filter #(held-base? vocab %)) (:base vocab)))

(defn- as-logged?
  "Whether the rows of `rel` are the log's facts as they are — a base relation's, or a pass-through
   union's — so no definition a key's stored rows of it were computed under can go out of date: they
   are current in the store though the key is :stale there."
  [vocab rel]
  (boolean (or (contains? (:base vocab) rel) (get-in vocab [:plans rel :pass-through]))))

(defn- admit-check
  "A read of a slice of `rel` whose attributes `by` include the admission attribute, at a value no key
   admitted yet or one evicted — but, during a rebuild that reads keys away from the store, one
   whose rows of `rel` are current there or in memory: the key is not :stale, or `rel` holds the log's
   facts (`as-logged?`), is owned by no key, or is computed for every owner here (`*away-every*`) — makes that key resident: it fails what is
   being computed with the rule :admit naming it, and the engine admits it — restoring it from the store, or recomputing its
   rows from the log — and computes again."
  [vocab state rel by vals]
  (when-let [attr (get-in vocab [:admission :attr])]
    (let [i (.indexOf ^java.util.List by attr)]
      (when-not (neg? i)
        (let [v (nth vals i)]
          (when (or (not (admitted-key? vocab state v))
                    (and (contains? (:evicted state) v)
                         ;; a rebuild reads an admitted key away from the store (`*away-every*`) —
                         ;; unless what the store holds of it is :stale
                         (or (not *away-every*)
                             (and (contains? (or (:stale state) #{}) v)
                                  (not (as-logged? vocab rel))
                                  (some? (owner-index vocab rel))
                                  (not (contains? *away-every* rel))))))
            (if *admit-needs*
              (swap! *admit-needs* conj v)
              (throw (ex-info (str "a read names " (pr-str v) ", not resident")
                              {:murmur/rule :admit :murmur/admit #{v}})))))))))

(defn- slice [vocab state rel by vals]
  (admit-check vocab state rel by vals)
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
  "Whether `rel`'s tier reads the group `gkey` as cold: the tier relation holds a row in it — in
   memory, or away in the store with the key owning both (:cold-away)."
  [vocab state {:keys [tier]} gkey]
  ;; read without the admission check: a group's own keyed reads name its key first, and restoring
  ;; or evicting a key reads its tiers while the key is still away
  (boolean (and tier (or (seq (get-in state [:idx [tier (get-in vocab [:plans tier :group])] gkey]))
                         (some #(contains? (get-in state [:cold-away %]) [tier gkey]) gkey)))))

(defn- within-bound!
  "Fails `rel` where its read `n` of `in` at `vals`, declared :bounded by `bounded`, holds `held` rows,
   over that bound."
  [rel n {in :rel :keys [bounded]} vals held]
  (when (and bounded (< bounded held))
    (fail! :bound-exceeded rel
           (str rel "'s slice " n " of " in " at " (pr-str vals) " holds " held " rows, over its bound " bounded))))

(defn- group-reads
  "The slices the group `gkey` of `plan` reads now, as `{name {:slice [rel by vals] :rows rows}}`,
   a :broadcast read withheld when the group is cold. Throws when a bounded slice is over its bound."
  [vocab state rel {:keys [group reads] :as plan} gkey]
  (let [gm (zipmap group gkey)
        cold (cold? vocab state plan gkey)]
    (reduce-kv (fn [acc n {in :rel :keys [by on broadcast] :as rd}]
                 (if (and broadcast cold)
                   acc
                   (let [vals (mapv gm on)
                         rows (slice vocab state in by vals)]
                     (within-bound! rel n rd vals (count rows))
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

(defn- handed
  "The fold group `g` of `rel` handed the operations `ops`, in the fold's order. A failure at an
   addition to an ordered fold says where in that order it was, under :murmur/at: what comes after
   it there cannot mend it."
  [rel {:keys [order] :as fold} g ops]
  (reduce (fn [g [op k row]]
            (try
              (if (= op :add) (fold-add fold g k row) (fold-retract rel fold g k row))
              (catch Exception e
                (if (and order (= op :add))
                  (let [data (ex-data e)]
                    (throw (ex-info (if (:murmur/rule data) (ex-message e)
                                        (str rel "'s derivation threw: " (if data (ex-message e) e)))
                                    (merge {:murmur/rule :threw :murmur/rel rel} data
                                           {:murmur/at (ms-key order row k)})
                                    e)))
                  (throw e)))))
          g (in-order fold ops)))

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

(defn- with-away-rows
  "The reads `rs` of a group of `rel`, whose plan is `plan`, a fold keeping no rows also handed those its slice holds of
   evicted keys: such a fold lets its input's rows leave memory without it (`evictable?`); during a
   rebuild (`*away-every*`), every group is. A bounded slice is held to its bound with those rows."
  [rel {:keys [kind fold reads]} rs]
  (if (and *away-slice* (or *away-every* (and (= :fold kind) (not (:needs-rows fold)))))
    (reduce-kv (fn [acc n {[in by vals] :slice :as rd}]
                 (let [{:keys [rows] :as rd} (update rd :rows into (*away-slice* in by vals))]
                   (within-bound! rel n (get reads n) vals (count rows))
                   (assoc acc n rd)))
               {} rs)
    rs))

(defn- compute-group
  "The group `gkey` of `rel` computed whole from the slices it reads now: `{:group g :exists? b}`,
   where `g` holds its :out (and, for a fold, its accumulator) but no trace yet. `record` is called
   with each read's name and rows as the derivation is handed them, and — for a relation with a
   tier, whose slice the group's trace records as read too (`trace-reads`) — with :murmur/tier and
   the tier's rows in the group, which decided whether a :broadcast read was withheld. Whoever asks
   for it — a repair, a fill, a lazy read, an explanation — what it reads of a host service is
   counted under `rel`. While a rebuild has keys to ask for (`*admit-needs*`) the slices are read,
   noting what they need too, and the group answers as one that does not exist: the derivation is
   never handed slices that lack a key's rows."
  [vocab state rel {:keys [kind compute fold group tier] :as plan} gkey record]
  (binding [*repairing* rel]
  (let [rs (with-away-rows rel plan (group-reads vocab state rel plan gkey))
        ex (exists? plan rs)
        _ (when tier (record :murmur/tier (slice vocab state tier (get-in vocab [:plans tier :group]) gkey)))]
    (if (seq (some-> *admit-needs* deref))
    {:reads rs :exists? false :group {:out {}}}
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
                     g (handed rel fold (fresh-fold fold) (map (fn [[k row]] [:add k row]) rows))]
                 (assoc g :out (into {} (filter val) (extract-at plan gkey g (touched-keys plan gkey (vals rows))))))))}))))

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
   `[:retract k row]`) its keyed read received. A broadcast's row naming an evicted key makes that
   key resident first: a group it owns may read the broadcast, and is listed hot only in memory."
  [vocab state rel {:keys [group reads tier]} pending]
  (let [attr (get-in vocab [:admission :attr])
        add-op (fn [acc gkey op] (update acc gkey (fnil conj []) op))
        acc (reduce-kv
             (fn [acc n {in :rel :keys [broadcast by] :as rd}]
               (reduce-kv
                (fn [acc k {:keys [op before after change]}]
                  (let [[b a] (case op :added [nil after] :removed [before nil] :changed change)]
                    (if broadcast
                      (reduce (fn [acc row]
                                (when (and attr (some #{attr} by) (contains? (:evicted state) (get row attr)))
                                  (admit-check vocab state in by (mapv row by)))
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
  (binding [*repairing* rel]
  (let [prior (get-in state [:rels rel gkey])
        old-out (:out prior {})
        computed (when (= kind :fn) (compute-group vocab state rel plan gkey (fn [_ r] r)))
        rs (if computed (:reads computed) (group-reads vocab state rel plan gkey))
        [g ex delta]
        (case kind
          :fn (let [g (:group computed)] [g (kept? plan (:exists? computed) (:out g)) (zset/diff old-out (:out g))])
          ;; A fold's output moves only at the keys the rows that reached it touch: those alone are
          ;; extracted and diffed, whatever else the group holds.
          :fold (if (and *admitting* (:order fold) (not (:needs-rows fold)) (contains? prior :last)
                         (some (fn [[op _ row]] (and (= :add op) (not (pos? (compare ((:order fold) row) (:last prior))))))
                               ops))
                  ;; history admitted late reaches an ordered fold behind what it was handed: the
                  ;; group is computed whole — over the evicted keys' rows too, read from the store —
                  ;; as folding the log restricted to the keys read would
                  (let [{g :group} (compute-group vocab state rel plan gkey (fn [_ r] r))]
                    [g (pos? (:n g)) (zset/diff old-out (:out g))])
                (guarded rel
                  (let [[n {[_ _ vals] :slice}] (first rs)
                        ;; counted from the group: a fold keeping no rows lets those of evicted keys
                        ;; leave the slice in memory
                        _ (within-bound! rel n (get-in plan [:reads n]) vals
                                         (reduce (fn [held [op]] (if (= op :add) (inc held) (dec held))) (:n prior 0) ops))
                        g (handed rel fold (or prior (fresh-fold fold)) ops)
                        at (extract-at plan gkey g (touched-keys plan gkey (map peek ops)))
                        out (reduce-kv (fn [out k row] (if row (assoc out k row) (dissoc out k))) old-out at)]
                    (when (and (zero? (:n g)) (seq out))
                      (fail! :fold-untouched-output
                             (str "the fold " rel "'s group " (pr-str gkey) " holds no row but still answers "
                                  (pr-str (keys out)) ", keys no row that left it touched")))
                    [(assoc g :out out) (pos? (:n g))
                     (zset/diff (select-keys old-out (keys at)) (into {} (filter val) at))]))))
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
     delta])))

(defn- admitted-changes
  "The changes of a transaction the engine holds, and the keys whose changes it dropped: under an
   admission, a change to a relation keyed first by the admission attribute is held only for an
   admitted key, and a base relation no derived relation reads is not held at all."
  [vocab state changes]
  (if-let [{:keys [attr]} (:admission vocab)]
    (let [evicted (or (:evicted state) #{})
          keyed? #(= attr (first (get-in vocab [:relations % :key])))
          ;; a fact landing in an evicted key's slice makes it resident first (fault-in on write)
          back (into #{} (comp (filter (fn [{:keys [rel key]}] (and (keyed? rel) (contains? evicted (first key)))))
                               (map (comp first :key)))
                     changes)]
      (when (seq back)
        (throw (ex-info (str "a transaction writes to " (pr-str back) ", not resident")
                        {:murmur/rule :admit :murmur/admit back})))
      (reduce (fn [[kept unread] {:keys [rel key] :as c}]
                (cond
                  (not (held-base? vocab rel)) [kept unread]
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

(defn- residency-changes
  "Those of `changes` the residency directory notes: the ones to a relation some derived relation
   reads, keyed first by the admission attribute, at a key the engine derives."
  [vocab state changes]
  (when-let [attr (get-in vocab [:admission :attr])]
    (filter (fn [{:keys [rel key]}]
              (and (= attr (first (get-in vocab [:relations rel :key])))
                   (seq (get-in vocab [:readers rel]))
                   (admitted-key? vocab state (first key))))
            changes)))

(defn- note-end
  "The directory entry `d` after the change `c` of its key, `:at` [position, index in its
   transaction]. :ends holds the end facts that stand — the base rows the residency's :ends answers
   :end or :reopen of — and :ended? whether the newest of them answers :end: a row retracted, or
   asserted again as no end fact, leaves the key to those that remain. One of an :append-only
   relation stands for good, so none older than it is kept."
  [vocab d {:keys [op rel key row at]}]
  (let [ends (get-in vocab [:residency :ends])
        says (when (and ends (= :assert op)) (#{:end :reopen} (ends rel row)))
        fact [rel key]]
    (if (or says (contains? (:ends d) fact))
      (let [standing (cond
                       (nil? says) (dissoc (:ends d) fact)
                       (get-in vocab [:relations rel :append-only]) {fact {:at at :says says}}
                       :else (assoc (:ends d) fact {:at at :says says}))
            newest (reduce (fn [a b] (if (and a (pos? (compare (:at a) (:at b)))) a b)) nil (vals standing))]
        (cond-> (dissoc d :ends :ended?)
          (seq standing) (assoc :ends standing)
          (= :end (:says newest)) (assoc :ended? true)))
      d)))

(defn- placed
  "The changes of the transaction at `pos`, each with where it lies in the log, `:at`."
  [pos changes]
  (map-indexed (fn [i c] (assoc c :at [pos i])) changes))

(defn- note-residency
  "State `state` with its residency directory moved by the transactions `txs`, each by itself and in
   order, however many are applied together: the log's clock the residency's :clock reads off one,
   and, for each key whose facts it holds, its newest position, the log's clock there (the last one
   read, where that transaction tells none) and the end facts of it that stand (`note-end`)."
  [vocab state txs]
  (if-not (:residency vocab)
    state
    (let [clock (get-in vocab [:residency :clock])]
      (reduce (fn [state {:keys [pos changes]}]
                (let [read (when clock (clock changes))
                      state (cond-> state
                              read (update :clock (fn [c] (cond-> (assoc c :at read)
                                                            (nil? (:first-at c)) (assoc :first-at read :first-pos pos)))))
                      at (get-in state [:clock :at])]
                  (reduce (fn [state {:keys [key] :as c}]
                            (update-in state [:dir (first key)]
                                       #(note-end vocab (cond-> (assoc % :last-pos pos) at (assoc :last-at at)) c)))
                          state (residency-changes vocab state (placed pos changes)))))
              state txs))))

(defn- clock-at
  "The log `lg`'s clock at position `pos`: what the residency's :clock reads off the newest
   transaction at or before it that tells one, none before `first-pos` doing so; or nil."
  [lg clock pos first-pos]
  (loop [to pos n 1]
    (when (<= first-pos to)
      (let [from (max 0 (- to n))]
        (or (some (fn [tx] (when (<= (:pos tx) to) (clock (:changes tx))))
                  (rseq (vec (log/read-from lg from {:limit (- to from)}))))
            (recur from (min 256 (* 4 n))))))))

(defn- note-history
  "State `state` with the directory entry of the key `k`, unread until now, as `note-residency`
   would have left it had the key been read from the log's start: its newest fact's position and
   the log's clock there, and the end facts of it that stand."
  [lg vocab state k]
  (if-not (:residency vocab)
    state
    (let [clock (get-in vocab [:residency :clock])
          changes (residency-changes vocab state (log/of-key lg (set (:base vocab)) k (:pos state)))
          newest (reduce max 0 (map :pos changes))
          ;; the newest change of each base key decides whether an end fact stands there
          standing (filter #(:ends (note-end vocab {} %))
                           (vals (reduce (fn [m {:keys [rel key] :as c}] (assoc m [rel key] c)) {} changes)))
          append-only? #(get-in vocab [:relations (:rel %) :append-only])
          from (reduce max 0 (map :pos (filter append-only? standing)))
          ;; `log/of-key` may order one transaction's changes its own way: those holding the end
          ;; facts that stand are read whole
          facts-at (-> (group-by :pos (filter #(<= from (:pos %)) standing))
                       (update-vals (fn [cs] (into #{} (map (juxt :rel :key)) cs))))]
      (if (empty? changes)
        state
        (let [first-pos (get-in state [:clock :first-pos])
              at (when (and clock first-pos) (clock-at lg clock newest first-pos))]
          (assoc-in state [:dir k]
                    (reduce (partial note-end vocab)
                            (cond-> {:last-pos newest} at (assoc :last-at at))
                            (for [[p facts] (sort-by key facts-at)
                                  c (placed p (:changes (first (log/read-from lg (dec p) {:limit 1}))))
                                  :when (contains? facts [(:rel c) (:key c)])]
                              c))))))))

(defn- directory-folded
  "State `state` with the directory and clock its vocabulary's :residency declares, folded from the
   log `lg` up to the state's position for the keys the state derives; none without a residency."
  [lg vocab state]
  (let [pos (:pos state 0)
        bare (dissoc state :dir :clock)]
    (if-not (:residency vocab)
      bare
      (loop [from 0 st bare]
        (let [txs (if (< from pos) (log/read-from lg from {:limit (min 256 (- pos from))}) [])]
          (if (empty? txs) st (recur (:pos (peek txs)) (note-residency vocab st txs))))))))

(defn- reading
  "State `state`, derived under an :admission while nothing read the base relations `rels`, made to
   hold of them what it would had `vocab`, which reads them, derived it from the log `lg`'s start:
   the rows of every key it derives, and of a relation no key owns all of them; the directory
   entries their facts move; and the keys it does not derive noted as unread. The rows of a key away
   are noted for the next flush too: the store lacks them, or holds them as of when they were last
   read. What reads them is the caller's to compute (`rebuilt`)."
  [lg vocab state rels]
  (let [rels (set rels)
        pos (:pos state 0)
        attr (get-in vocab [:admission :attr])
        owned? (fn [rel] (= attr (first (get-in vocab [:relations rel :key]))))
        newest (loop [from 0 newest {}]
                 (let [txs (if (< from pos) (log/read-from lg from {:limit (min 256 (- pos from))}) [])]
                   (if (empty? txs)
                     newest
                     (recur (:pos (peek txs))
                            (reduce (fn [m {:keys [rel key] :as c}] (if (contains? rels rel) (assoc m [rel key] c) m))
                                    newest (mapcat :changes txs))))))
        {owners true unread false} (group-by #(boolean (admitted-key? vocab state %))
                                             (into #{} (comp (filter (comp owned? first)) (map (comp first second))) (keys newest)))
        unread (set unread)
        state (reduce-kv (fn [st [rel key] {:keys [op row]}]
                           (if (and (= :assert op) (not (and (owned? rel) (contains? unread (first key)))))
                             (assoc-in st [:base rel key] row)
                             st))
                         (update state :base #(apply dissoc % rels)) newest)
        state (cond-> state
                (seq unread) (update :unread (fnil into #{}) unread)
                (:track state) (-> (update :dirty-owners (fnil into #{}) owners)
                                   (update :dirty (fnil into #{})
                                           (for [k owners :when (contains? (:evicted state) k)
                                                 rel rels :when (owned? rel)]
                                             [rel [k :murmur/base]]))
                                   (update :dirty-base (fnil into #{}) (remove owned?) rels)))]
    (reduce #(note-history lg vocab %1 %2) state owners)))

(defn- advance
  "The state after applying `changes` at position `pos`, with what the position emitted:
   `[state {:pos pos :deltas {rel delta} :repaired n}]`. Throws ex-info carrying :murmur/rule on
   a failure."
  [vocab policies state pos changes]
  (let [maintained (:maintained state)
        [changes unread] (admitted-changes vocab state changes)
        state (cond-> state
                (seq unread) (update :unread (fnil into #{}) unread)
                (:track state) ((note-dirty vocab changes)))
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
        (do (when *moved* (let [all (merge base-delta out)]
                          (swap! *moved* #(cond-> (update % :moved composed all)
                                            *admitting* (update :late composed all)))))
            [state {:pos pos :deltas out :repaired repaired}])))))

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

(defn- evict
  "The state holding at most `max-groups` groups of `rel` (nil: any number), those verified longest
   ago let go and noted for the next flush to delete from a store."
  [state rel max-groups]
  (let [groups (get-in state [:rels rel])]
    (if (and max-groups (< max-groups (count groups)))
      (let [victims (map key (take (- (count groups) max-groups) (sort-by (comp :verified-at :trace val) groups)))]
        (cond-> (update-in state [:rels rel] #(apply dissoc % victims))
          (:track state) (update :dirty (fnil into #{}) (map (fn [gkey] [rel gkey])) victims)))
      state)))

(defn- bounded
  "The state with every relation `maintained` leaves out held within the group count its policy
   declares (`evict`)."
  [policies maintained state]
  (reduce-kv (fn [st rel policy]
               (if (contains? maintained rel) st (evict st rel (get-in policy [:evict :max-groups]))))
             state (or policies {})))

(declare ^:private stored-rows ^:private away? ^:private superseded-noted ^:private index-rows)

(defn- away-rows
  "The rows keys away in the store `g` hold, as of the state `state`, by slice: `:slice` (rel by
   vals → rows, as `stored-rows` answers them: never a group computed under another definition) and
   `:slice-keys` (rel by → the slice values they hold rows at, under any definition: a group of a
   relation computed over them is then found whatever its input's definition was), each relation
   read from the store once; and under :computed, `computed`, the relations the rebuild computes for
   every owner (`*away-every*`)."
  [vocab state g computed]
  (let [by-slice (memoize (fn [rel by]
                            (reduce (fn [m [k row]] (assoc-in m [(mapv row by) k] row))
                                    {} (stored-rows {:store g} {:vocab vocab :state state} rel))))
        attr (get-in vocab [:admission :attr])
        any-def (memoize (fn [rel by]
                           (into #{}
                                 (map (fn [row] (mapv row by)))
                                 (cond
                                   ;; sliced by its owner alone: the keys away holding a group of it,
                                   ;; read off the store's owners, nothing parsed
                                   (and (= [attr] by) (contains? (:plans vocab) rel)
                                        (not (get-in vocab [:plans rel :pass-through])) (owner-index vocab rel))
                                   (for [{:keys [owner gkey] :as entry} (groups/of-rel g rel false)
                                         :when (and (away? state entry) (not (contains? (get-in state [:rels rel]) gkey)))]
                                     {attr owner})
                                   (and (contains? (:plans vocab) rel) (not (get-in vocab [:plans rel :pass-through])))
                                   (for [{:keys [gkey] stored :state :as entry} (groups/of-rel g rel)
                                         :when (and (away? state entry) (not (contains? (get-in state [:rels rel]) gkey)))
                                         row (vals (:out stored))]
                                     row)
                                   :else (map second (stored-rows {:store g} {:vocab vocab :state state} rel))))))]
    {:computed computed
     :slice (fn [rel by vals] (get (by-slice rel by) vals))
     :slice-keys (fn [rel by] (any-def rel by))
     :base-rows (memoize (fn [rel] (into {} (stored-rows {:store g} {:vocab vocab :state state} rel))))}))

(defn- computed-over
  "The group `gkey` of `rel` computed whole (`compute-group`), over the rows of keys away too with
   `away` (`away-rows`)."
  [vocab state rel plan gkey away]
  (binding [*away-slice* (or (:slice away) *away-slice*)
            *away-every* (or (:computed away) *away-every*)]
    (compute-group vocab state rel plan gkey (fn [_ r] r))))

(defn- group-keys-over
  "`group-keys`, with those the slices of keys away hold rows for with `away` (`away-rows`)."
  [state plan away]
  (cond-> (group-keys state plan)
    away (into (for [[_ {r :rel :keys [by broadcast] :as rd}] (:reads plan)
                     :when (not broadcast)
                     vals ((:slice-keys away) r by)]
                 (gkey-from (:group plan) rd (zipmap by vals))))))

(defn- fill-stale
  "The state with every group of `rel` the keys `stale`, away, own computed whole and held beside
   those it holds: `rel` is kept as it is, and the store holds these under another definition, or
   not at all. The keys stay away."
  [vocab state rel away stale]
  (let [plan (get-in vocab [:plans rel])
        i (owner-index vocab rel)]
    (reduce (fn [state gkey]
              (let [{:keys [group exists? reads]} (computed-over vocab state rel plan gkey away)]
                (if (kept? plan exists? (:out group))
                  (-> (index-rows vocab state rel (:out group) true)
                      (update :dirty (fnil conj #{}) [rel gkey])
                      (assoc-in [:rels rel gkey]
                                (assoc group :trace (trace/record (trace-reads vocab state plan reads gkey)
                                                                  (get-in vocab [:hashes rel]) (:pos state) nil true)))
                      (update-hot rel plan gkey (not (cold? vocab state plan gkey))))
                  state)))
            state
            (filter #(and (contains? stale (nth % i)) (not (contains? (get-in state [:rels rel]) %)))
                    (group-keys-over state plan away)))))

(defn- stale-noted
  "State `state` with every group the store `g` holds of the relations `rels` for the keys `stale`,
   and the state does not, noted for the next flush to write over or delete, and no longer read
   there: `fill-stale` computes them, tiers among them."
  [state g rels stale]
  (if (empty? rels)
    state
    (-> state
        (update :dirty (fnil into #{})
                (for [rel rels
                      {:keys [gkey owner] :as entry} (groups/of-rel g rel false)
                      :when (and (contains? entry :owner) (contains? stale owner)
                                 (not (contains? (get-in state [:rels rel]) gkey)))]
                  [rel gkey]))
        (update :cold-away (fn [m] (reduce (fn [m k] (cond-> m (contains? m k)
                                                       (update k #(into #{} (remove (comp (set rels) first)) %))))
                                           m stale))))))

(defn- fill-rel
  "The state with every group of `rel` computed whole at the state's position — a pass-through
   union's none, only its index. With `away` (`away-rows`), the groups whose owners are away in the
   store are computed too, over their stored slices, the keys staying away."
  ([vocab state rel] (fill-rel vocab state rel nil nil))
  ([vocab state rel away] (fill-rel vocab state rel away nil))
  ([vocab state rel away skipped]
  (if-let [inputs (get-in vocab [:plans rel :pass-through])]
    ;; two inputs holding one row key fail it, whether the key is resident or away
    (do (merged-inputs rel inputs (cond->> (:base state)
                                    away (merge-with merge (into {} (for [r inputs] [r ((:base-rows away) r)])))))
        (ensure-indexes vocab (drop-rel state rel)))
  (let [plan (get-in vocab [:plans rel])
        pos (:pos state)
        state (drop-rel state rel)
        state (reduce (fn [state gkey]
                        (let [{:keys [group exists? reads]} (computed-over vocab state rel plan gkey away)]
                          (if (kept? plan exists? (:out group))
                            (-> (cond-> state (:track state) (update :dirty (fnil conj #{}) [rel gkey]))
                                (assoc-in [:rels rel gkey]
                                          (assoc group :trace (trace/record (trace-reads vocab state plan reads gkey)
                                                                            (get-in vocab [:hashes rel]) pos nil true)))
                                (update-hot rel plan gkey (not (cold? vocab state plan gkey))))
                            state)))
                      state (cond->> (group-keys-over state plan away)
                              ;; `skipped`, an atom: a group whose owner is away is not computed here,
                              ;; its owner noted in it (`rebuilt` makes it :stale)
                              skipped (remove (fn [gkey]
                                                (when-let [i (owner-index vocab rel)]
                                                  (let [o (nth gkey i)]
                                                    (when (contains? (:evicted state) o) (swap! skipped conj o) true)))))))]
    (ensure-indexes vocab state)))))

(defn- rows-held
  "The sorted rows a maintained :needs-rows fold group `gkey` of `rel` holds: its keyed read's
   slice, keyed as `fold-add` keys them — what stepping it has added and not retracted."
  [vocab state rel gkey]
  (let [{:keys [fold] :as plan} (get-in vocab [:plans rel])
        [_ {:keys [rows]}] (first (group-reads vocab state rel plan gkey))]
    (binding [*repairing* rel]
      (into (sorted-map) (map (fn [[k row]] [(ms-key (:order fold) row k) row])) rows))))

(defn- normalize
  "A state made whole for `vocab` from what `persisted` keeps of one: what it holds of relations
   the vocabulary does not declare dropped, and everything derived from the rows rebuilt — every
   index the vocabulary reads, the sorted rows of each maintained :needs-rows fold group, and the
   hot groups. With keys evicted the slices lack their rows, so a fold group that comes with its
   sorted rows keeps them. So a state restored is the state persisted from, held exactly as it was held. The
   positions at which slices moved are kept, so a kept lazy group's staleness still reads true."
  [vocab state]
  (let [state (merge empty-state (dissoc state :hot :idx))
        state (update state :rels #(select-keys % (remove (fn [r] (get-in vocab [:plans r :pass-through]))
                                                         (keys (:plans vocab)))))
        state (update state :rels (fn [rels]
                                    (if (seq (:evicted state))
                                      rels
                                      (update-vals rels (fn [groups] (update-vals groups #(dissoc % :ms)))))))
        state (ensure-indexes vocab state)
        state (reduce (fn [s rel]
                        (if (get-in vocab [:plans rel :fold :needs-rows])
                          (reduce-kv (fn [s gkey g]
                                       (if (:ms g) s (assoc-in s [:rels rel gkey :ms] (rows-held vocab s rel gkey))))
                                     s (get-in s [:rels rel]))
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
  (-> (dissoc state :idx :hot :dirty :dirty-owners :dirty-base :track :admission-n :admission-rows :away :away-from :pending
              :catching-up)
      (update :rels (fn [rels] (update-vals rels (fn [groups] (update-vals groups #(dissoc % :ms))))))))

;; ---------------------------------------------------------------------------------------------
;; The engine

(declare ^:private explain-support rebuilt)

(defn- stamped
  "State `state` holding the :admission declaration its keys are derived under, when `vocab` has
   one, and the base relations it then holds rows of, under :read; and the :residency declaration
   its directory is kept under, when `vocab` has one."
  [vocab state]
  (let [declared (get-in vocab [:admission :declared])
        residency (get-in vocab [:residency :declared])]
    (cond-> (dissoc state :admission :read :residency)
      declared (assoc :admission declared :read (held-bases vocab))
      residency (assoc :residency residency))))

(declare base-owned? admit!)

(defn- all-dirty
  "State `state` with everything it holds noted for the next flush to write: every group, the base
   rows of every key and every base relation no key owns."
  [vocab state]
  (assoc state
         :dirty (set (for [[rel gs] (:rels state) gkey (keys gs)] [rel gkey]))
         :dirty-owners (set (for [[rel rows] (:base state) :when (base-owned? vocab rel) k (keys rows)] (first k)))
         :dirty-base (set (remove #(base-owned? vocab %) (keys (:base state))))))

(defn- noted-for
  "State `state`, about to be adopted by an engine whose state is `cur`, with what the next flush to
   the engine's store `g` has to write noted. A state whose changes were not noted for `g` — its
   :track names the store they were — is noted whole, with what `cur` had still to write: what left
   `cur` since its last flush is in the store yet, and no part of `state`. Of a relation not maintained, every group
   `cur` holds or had still to write is noted too: which of them are kept differs between the two."
  [vocab g cur state]
  (if-not g
    state
    (let [state (if (= (:path g) (:track state))
                  state
                  (merge-with into (assoc (all-dirty vocab state) :track (:path g))
                              (select-keys cur [:dirty :dirty-owners :dirty-base])))
          unmaintained? (fn [[rel]] (not (contains? (:maintained state) rel)))]
      (update state :dirty (fnil into #{})
              (filter unmaintained?)
              (concat (:dirty cur) (for [st [cur state] [rel gs] (:rels st) gkey (keys gs)] [rel gkey]))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  engine
  "An engine over `(:log opts)` maintaining the checked vocabulary `(:vocab opts)` under the
   materialization `(:policies opts)` — relation to `{:policy :eager|:lazy|:none :evict
   {:max-groups n}}`, :eager when absent — from `(:state opts)`, a state another engine or a
   snapshot held (by default the empty state at position 0). A given state is first made the
   state of `policies`, whatever materialization it was kept under: a relation they maintain and it
   does not is computed whole, and one they declare :none is dropped. Over a store `(:store opts)`,
   what the engine starts from replaces what the store held: the store is emptied, and a given state
   written whole at the next flush — unless `(:cut opts)` says it is what the store's last cut holds.
   A key evicted in a given state that is no such cut is recomputed from the log: its rows are in
   the store of the engine that evicted it. Until then a relation computed whole across keys would
   lack them, so one the state does not hold is refused (:evicted-keys). Throws ex-info carrying the
   `:failure` when computing one fails."
  [{:keys [log vocab policies state store cut]}]
  (check-policies! vocab policies)
  (let [maintained (maintained-set vocab policies)
        tracked #(cond-> % store (assoc :track (:path store)))
        away (when-not cut (seq (:evicted state)))
        st (if state
             (let [r (rebuilt vocab policies (cond-> (assoc (tracked state) :log log)
                                              ;; only its own cut's store holds what it says of keys away
                                              (and store cut) (assoc :store store)
                                              away (update :stale (fnil into #{}) away))
                              (:hashes vocab))]
               (if-let [f (:failed r)] (throw (ex-info (:why f) {:failure f}))
                       (cond->> (:ok r) (and store (not cut)) (all-dirty vocab))))
             (tracked (stamped vocab (assoc empty-state :maintained maintained))))
        db (atom {:vocab vocab :policies (or policies {}) :state (ensure-indexes vocab st)})
        e {:log log :lock (Object.) :db db :store store}]
    (when (and store (not cut)) (groups/clear! store))
    (when away
      (try (admit! e (vec away))
           (catch clojure.lang.ExceptionInfo ex
             (if-let [f (failure-of ex (:pos st) :rebuild)]
               (throw (ex-info (:why f) {:failure f}))
               (throw ex)))))
    (assoc e :explain (explain-support e))))

;; ---------------------------------------------------------------------------------------------
;; Residency: the per-group store, eviction and fault-in

(defn- owner-index
  "Where in `rel`'s group key its owner sits, or nil when no key owns its groups: at the admission
   attribute, when a keyed read slices its input by that attribute there — so repairing a group
   names its key, and restores it first. A value equal to a key under any other attribute is not one."
  [vocab rel]
  (when-let [attr (get-in vocab [:admission :attr])]
    (let [{:keys [group reads]} (get-in vocab [:plans rel])
          i (.indexOf ^java.util.List (vec group) attr)]
      (when (and (nat-int? i)
                 (some (fn [{:keys [by on broadcast]}]
                         (and (not broadcast) (some #{[attr attr]} (map vector by on))))
                       (vals reads)))
        i))))

(defn- owner-of
  "The key owning the group `gkey` of `rel` (`owner-index`) — one the engine has held rows of — as
   `[k]`, nil being a key like any other, or nil when none does: the group is evicted and faulted
   in with it."
  [vocab state rel gkey]
  (when-let [i (owner-index vocab rel)]
    (let [k (nth gkey i)]
      (when (or (contains? (:dir state) k) (contains? (:evicted state) k)) [k]))))

(defn- unwritten?
  "Whether the next flush writes over or deletes the stored entry: what it holds is no longer the
   state's."
  [state {:keys [rel gkey]}]
  (contains? (or (:dirty state) #{}) [rel gkey]))

(defn- away?
  "Whether the stored entry is one an evicted key of `state` owns, and still what the state holds of
   it (`unwritten?`)."
  [state {:keys [owner] :as entry}]
  (and (contains? entry :owner) (contains? (:evicted state) owner) (not (unwritten? state entry))))

(defn- superseded
  "Every entry the store `g` holds, its state unread, of a derived relation that moved from the
   definition hashes `hashes` to `vocab`'s, or that `vocab` no longer declares."
  [vocab g hashes]
  (for [rel (into (set (keys hashes)) (:order vocab))
        :when (not (or (contains? (:base vocab) rel) (= (get hashes rel) (get-in vocab [:hashes rel]))))
        entry (groups/of-rel g rel false)]
    entry))

(defn- superseded-noted
  "State `state`, of the vocabulary `vocab`, with every group the store `g` holds under a definition
   it moved from since the hashes `hashes` (`superseded`) noted for the next flush to write over or delete. Left there, one would pass for current once a later
   vocabulary declares the definition it was computed under again."
  [vocab g hashes state]
  (update state :dirty (fnil into #{}) (map (juxt :rel :gkey)) (superseded vocab g hashes)))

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
  "THE READERS RULE: whether an owned group of `rel` may be evicted — every read of `rel`, and of a
   pass-through union holding its rows, slices by the admission attribute, so a read of its rows
   names its owner and faults it in, or is a fold that keeps no rows and reads them only as
   operations; and every relation it is the tier of is owned too, so faults its tier in with it."
  [vocab rel]
  (let [attr (get-in vocab [:admission :attr])]
    (and (every? (fn [[r _ {:keys [by]}]] (or (row-less-fold? vocab r) (some #{attr} by)))
                 (readers-of vocab rel))
         (every? (fn [[r p]] (or (not= rel (:tier p)) (owner-index vocab r))) (:plans vocab))
         (every? #(evictable? vocab %) (unions-of vocab rel)))))

(defn- broadcast-ok?
  "Whether group `gkey` of `plan` may go cold with its owner `owner`: every broadcast read it holds
   slices by the admission attribute at `owner`, or it is `cold` (it is handed no broadcast)."
  [vocab plan gkey owner cold]
  (let [gm (zipmap (:group plan) gkey)
        attr (get-in vocab [:admission :attr])]
    (or cold
        (every? (fn [{:keys [broadcast by on]}]
                  (or (not broadcast) (some (fn [[b o]] (and (= attr b) (= owner (gm o)))) (map vector by on))))
                (vals (:reads plan))))))

(defn- stored-group
  "Group `g` as the store keeps it: a fold's sorted rows kept as the vector of their entries, and of
   its trace only where its output last changed. The slices it read moved in a run the store
   outlives, or while its key was away, but early cutoff answers that position once it is restored."
  [g]
  (let [g (update g :trace select-keys [:changed-at])]
    (if-let [ms (:ms g)] (-> g (dissoc :ms) (assoc :ms-entries (vec ms))) g)))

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
  (boolean (and (:residency vocab) (owned-rel? vocab rel) (evictable? vocab rel))))

(defn- store-meta [vocab state]
  {:hashes (:hashes vocab) :admission (get-in vocab [:admission :declared])
   :residency (get-in vocab [:residency :declared]) :maintained (or (:maintained state) #{}) :resident? (boolean (:residency vocab))
   :read (held-bases vocab)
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
        ;; an evicted key's base rows are the store's already: a pinned group of its may be dirty. Those
        ;; read while it was away (`reading`) are not, and are noted in `dirty` relation by relation
        owners (into #{} (remove #(contains? (:evicted state) %))
                     (concat (:dirty-owners state) (mapcat (fn [[rel gkey]] (owner-of vocab state rel gkey)) dirty)))
        owned (into {} (for [rel (:base vocab) :when (base-owned? vocab rel)]
                         [rel (group-by (comp first key) (get-in state [:base rel]))]))
        emptied (for [[rel by-owner] owned k owners :when (not (contains? by-owner k))] [rel [k :murmur/base]])
        base (concat
              (for [[rel by-owner] owned [k rows] by-owner
                    :when (or (contains? owners k) (contains? dirty [rel [k :murmur/base]]))]
                {:rel rel :gkey [k :murmur/base] :defkey "" :owner k :state (into {} rows)})
              (for [rel (:dirty-base state)]
                {:rel rel :gkey [:murmur/base] :defkey "" :state (get-in state [:base rel] {})}))]
    (groups/write! g
                   (concat (for [[rel gkey] live
                                 :let [[owner :as owned] (owner-of vocab state rel gkey)]]
                             (cond-> {:rel rel :gkey gkey :defkey (get-in vocab [:hashes rel])
                                      :state (stored-group (get-in state [:rels rel gkey]))}
                               owned (assoc :owner owner)))
                           base)
                   (concat gone emptied)
                   (store-meta vocab state))
    (dissoc state :dirty :dirty-owners :dirty-base)))

(defn- moved-of
  "The moved positions of the slices naming one of the keys `ks` by the admission attribute, by key."
  [vocab state ks]
  (let [attr (get-in vocab [:admission :attr])]
    (reduce-kv (fn [acc [_ by vals :as slice] p]
                 (let [i (.indexOf ^java.util.List by attr)]
                   (if (and (nat-int? i) (contains? ks (nth vals i))) (assoc-in acc [(nth vals i) slice] p) acc)))
               {} (:moved state))))

(def ^:private evictions
  "Numbers evictions in this process, so two values of an engine can tell whether a key is away
   from the same one."
  (java.util.concurrent.atomic.AtomicLong.))

(defn- eviction-of
  "The eviction the evicted key `k` of `state` is away from."
  [state k]
  (get-in state [:away k] (:away-from state)))

(defn- as-evicted?
  "Whether the store still holds the key `k`, evicted in `state`, as it was evicted there: the
   engine's state `now` has it away from the same eviction. Once it was faulted in, a later write
   may have put a newer position's rows over those."
  [now state k]
  (and (contains? (:evicted now) k) (= (eviction-of now k) (eviction-of state k))))

(defn- moved-on
  "The evicted keys of `state` the store no longer holds as they were evicted there (`as-evicted?`)."
  [now state]
  (when-not (identical? now state)
    (seq (remove #(as-evicted? now state %) (:evicted state)))))

(defn- away-anew
  "State `state` with those of the keys `ks` it has evicted away from a new eviction: what the store
   holds of them is no longer what a value taken before may read (`as-evicted?`)."
  [state ks]
  (let [n (.incrementAndGet ^java.util.concurrent.atomic.AtomicLong evictions)]
    (update state :away (fnil into {}) (comp (filter #(contains? (:evicted state) %)) (map #(vector % n))) ks)))

(defn- evicted-state
  "State `state` with the resident keys `ks` evicted to the store `g`, after a flush (so the store
   stays one cut): every group a key owns, of a relation the readers rule lets go and whose
   broadcasts allow it, dropped with its rows in every index; its base rows and the positions its
   slices moved at kept beside them; the rest pinned — written, and kept. The groups of relations not
   maintained are dropped, as an admission drops them: each is computed again when read. Answers the
   state."
  [vocab g state ks]
  (let [state (reduce drop-rel state (remove (:maintained state) (keys (:rels state))))
        state (flushed vocab g state)
        lets-go? (memoize #(evictable? vocab %))
        picked (for [[rel gs] (:rels state)
                     :let [i (owner-index vocab rel)] :when i
                     [gkey grp] gs
                     :let [o (nth gkey i)] :when (contains? ks o)]
                 [rel gkey grp o])
        {go true pin false} (group-by (fn [[rel gkey _ o]]
                                        (let [plan (get-in vocab [:plans rel])]
                                          (boolean (and (lets-go? rel)
                                                        (broadcast-ok? vocab plan gkey o (cold? vocab state plan gkey))))))
                                      picked)
        ;; a pinned group's tier may leave without it: what it read is noted
        cold-away (reduce (fn [m [rel gkey _ o]]
                            (let [plan (get-in vocab [:plans rel])]
                              (cond-> m (cold? vocab state plan gkey) (update o (fnil conj #{}) [(:tier plan) gkey]))))
                          {} pin)
        eviction (.incrementAndGet ^java.util.concurrent.atomic.AtomicLong evictions)
        base (for [rel (:base vocab) :when (base-owned? vocab rel)
                   [k row] (get-in state [:base rel]) :when (contains? ks (first k))]
               [rel k row])
        moved (moved-of vocab state ks)]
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
                        state (filter (fn [[rel]] (lets-go? rel)) base))
          state (update state :moved #(reduce (fn [m [_ kmap]] (apply dissoc m (keys kmap))) % moved))]
      (-> state
          (update :evicted (fnil into #{}) ks)
          (update :away (fnil into {}) (map #(vector % eviction)) ks)
          (update :cold-away merge cold-away)
          (assoc :pinned (+ (:pinned state 0) (count pin)))))))

(defn- away-held-evicted
  "State `state`, just flushed, with what keys away hold in memory of relations whose groups leave
   with their owner — a rebuild computes them, and reads the rows of a base relation nothing read
   before, for every owner (`rebuilt`) — dropped again (`evicted-state`, whose flush then writes
   nothing): the residency as it was before the rebuild."
  [vocab g state]
  (let [owners (into #{}
                     (filter #(contains? (:evicted state) %))
                     (concat
                      (for [[rel gs] (:rels state)
                            :let [i (owner-index vocab rel)]
                            :when (and i (evictable? vocab rel))
                            gkey (keys gs)]
                        (nth gkey i))
                      (for [[rel rows] (:base state)
                            :when (and (seq (:evicted state)) (base-owned? vocab rel) (evictable? vocab rel))
                            k (keys rows)]
                        (first k))))]
    (if (and g (seq owners)) (evicted-state vocab g state owners) state)))

(defn- returned
  "State `state` with the keys `ks` no longer noted as away."
  [state ks]
  (-> state
      (update :evicted #(reduce disj % ks))
      (update :away #(reduce dissoc % ks))
      (update :cold-away #(reduce dissoc % ks))))

(defn- restored-state
  "State `state` with the evicted key `k` resident again from the store `g`: its base rows and moved
   positions, then its groups in the vocabulary's order — each with its rows in every index — then
   the hot sets and, for a fold keeping its rows, those rows. A group the engine holds already
   (pinned) is not restored, nor is one of a relation not maintained: it is computed when read — but
   one let go of past a failure is, since it is mended from what it last held (`past-failure`); nor
   is anything the next flush replaces, base rows read since among them (`unwritten?`). Answers nil when a stored group was computed under another definition
   key: the key is then recomputed from the log instead."
  [vocab g state k]
  (let [entries (remove (fn [{:keys [rel] :as entry}]
                          (or (unwritten? state entry)
                              (and (contains? (:plans vocab) rel) (not (contains? (:maintained state) rel))
                                   (not (contains? (:broken state) rel)))))
                        (groups/of-owner g k))
        state (returned state [k])]
    (when-not (some (fn [{:keys [rel defkey]}] (and (contains? (:plans vocab) rel) (not= defkey (get-in vocab [:hashes rel]))))
                    entries)
      (let [order (into {} (map-indexed (fn [i r] [r i])) (:order vocab))
            {base true grps false} (group-by #(boolean (or (= :murmur/moved (:rel %)) (contains? (:base vocab) (:rel %)))) entries)
            state (reduce (fn [st {:keys [rel state]}]
                            (if (= :murmur/moved rel)
                              (update st :moved #(merge-with max state %))
                              (-> (index-base-rows vocab st rel (apply dissoc state (keys (get-in st [:base rel]))) true)
                                  (update-in [:base rel] merge state))))
                          state (filter #(or (= :murmur/moved (:rel %)) (held-base? vocab (:rel %))) base))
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

(defn- base-rows-noted
  "State `state` holding the base rows of the keys `ks`, away in it, as the log `lg` has them at the
   state's position, noted for the next flush to write over what the store holds of them: the store
   then holds every key's base rows as they are, a :stale key's too (`as-logged?`)."
  [lg vocab state ks]
  (let [owned (filter #(and (base-owned? vocab %) (held-base? vocab %)) (:base vocab))
        rows (reduce (fn [m {:keys [rel key row]}] (assoc-in m [rel key] row))
                     {} (mapcat #(key-history lg vocab % (:pos state)) ks))]
    (reduce (fn [st rel]
              (let [rs (apply dissoc (get rows rel {}) (keys (get-in st [:base rel])))]
                (cond-> (update st :dirty (fnil into #{}) (map (fn [k] [rel [k :murmur/base]])) ks)
                  (seq rs) (-> (as-> st (index-base-rows vocab st rel rs true))
                               (update-in [:base rel] merge rs)))))
            state owned)))

(defn- recomputed-state
  "State `state` with the evicted keys `ks` resident again, recomputed instead of restored: their
   base rows read from the log as of the state's position, then every group they own computed whole
   in the vocabulary's order, all the keys' together, since one's may read another's. What no key
   owns holds their rows already, and is left as it is. Every entry the store `g` holds of them is
   noted for the next flush to write over or delete. A relation let go of past a failure is not
   computed: what it would have read of the keys is noted for it (`*moved*`)."
  [lg g vocab state ks]
  (let [entries (when g (into [] (mapcat #(groups/of-owner g %)) ks))
        pos (:pos state)
        attr (get-in vocab [:admission :attr])
        rows (reduce (fn [m {:keys [rel key row]}] (assoc-in m [rel key] row))
                     {} (filter #(seq (get-in vocab [:readers (:rel %)])) (mapcat #(key-history lg vocab % pos) ks)))
        state (-> (returned state ks)
                  (update :stale #(reduce disj (or % #{}) ks))
                  (update :moved #(reduce (fn [m e] (merge-with max m (:state e))) %
                                          (filter (comp #{:murmur/moved} :rel) entries)))
                  (update :dirty-owners (fnil into #{}) ks)
                  (update :dirty (fnil into #{}) (map (juxt :rel :gkey)) entries))
        fresh (into {} (map (fn [[rel rs]] [rel (apply dissoc rs (keys (get-in state [:base rel])))])) rows)
        state (reduce-kv (fn [st rel rs]
                           (-> (index-base-rows vocab st rel (get fresh rel) true)
                               (update-in [:base rel] merge rs)))
                         state rows)
        ;; a union let go of holds none of those rows yet: it is handed them as it is mended
        state (reduce (fn [st [union in]] (index-rows vocab st union (get fresh in) false))
                      state (for [union (:broken state) in (get-in vocab [:plans union :pass-through])] [union in]))
        ;; the groups of `ks` a keyed read holds rows for: from their own rows where those are all
        ;; it can hold — it slices rows their key owns by that key — else from its index, which
        ;; other keys' rows reach too
        gkeys-of (fn [state rows group {:keys [rel by on broadcast] :as rd}]
                   (cond
                     broadcast nil
                     (and (some #{[attr attr]} (map vector by on)) (owned-rel? vocab rel))
                     (map #(gkey-from group rd %) (vals (get rows rel)))
                     :else (let [idx (get-in state [:idx [rel by]])
                                 i (.indexOf ^java.util.List on attr)]
                             (for [vals (if (= 1 (count by))
                                          (filter #(contains? idx %) (map vector ks))
                                          (filter #(contains? ks (nth % i)) (keys idx)))]
                               (gkey-from group rd (zipmap by vals))))))
        [state rows]
     (reduce
      (fn [[state rows] rel]
        (let [{:keys [group reads pass-through] :as plan} (get-in vocab [:plans rel])
              i (owner-index vocab rel)]
          (cond
            pass-through [state (assoc rows rel (merged-inputs rel pass-through rows))]
            (nil? i) [state rows]
            :else
            (reduce
             (fn [[state rows] gkey]
               (if-let [held (get-in state [:rels rel gkey])]
                 [state (update rows rel merge (:out held))]
                 (let [{g :group :keys [exists? reads]}
                       (compute-group vocab state rel plan gkey (fn [_ r] r))]
                   (if (kept? plan exists? (:out g))
                     [(-> (index-rows vocab state rel (:out g) true)
                          (assoc-in [:rels rel gkey]
                                    (assoc g :trace (trace/record (trace-reads vocab state plan reads gkey)
                                                                  (get-in vocab [:hashes rel]) pos nil true)))
                          (update-hot rel plan gkey (not (cold? vocab state plan gkey)))
                          (update :dirty conj [rel gkey]))
                      (update rows rel merge (:out g))]
                     [state rows]))))
             [state rows]
             (into #{} (comp (mapcat #(gkeys-of state rows group %)) (filter #(contains? ks (nth % i))))
                   (vals reads))))))
      [state rows] (filter (:maintained state) (:order vocab)))]
    (when *moved*
      (let [added (fn [rows] (update-vals rows (fn [rs] (update-vals rs (fn [row] {:op :added :after row})))))]
        (swap! *moved* #(-> %
                            (update :back (partial merge-with merge) (added rows))
                            (update :fresh (partial merge-with merge) (added fresh))))))
    state))

(defn- away-slices
  "What `*away-slice*` is bound to at the engine value `v`: the rows a slice holds of the keys
   evicted there, read from the engine's store once per slice spec. A slice naming a key by the
   admission attribute has none, its key being resident to be read. Keys whose rows the store does
   not hold as `v` left them — it moved on (`moved-on`), or another definition computed them — are
   made resident first, by the rule :admit."
  [engine {:keys [vocab state] :as v}]
  (let [attr (get-in vocab [:admission :attr])
        evicted (:evicted state)
        by-slice (memoize (fn [rel by]
                            (reduce (fn [m [k row]] (assoc-in m [(mapv row by) k] row)) {} (stored-rows engine v rel))))]
    (fn [rel by vals]
      (when (and (seq evicted) (not (some #{attr} by)))
        (when-let [gone (seq (into (set (moved-on (:state @(:db engine)) state)) (filter #(contains? evicted %)) (:stale state)))]
          (throw (ex-info (str "a fold reads rows of " (pr-str gone) ", not resident")
                          {:murmur/rule :admit :murmur/admit (set gone)})))
        (get (by-slice rel by) vals)))))

(defn- admitted-value
  "The engine's database value `v` with the keys `ks` made resident, and the deltas that emitted:
   `[v deltas]`. An evicted key is restored from the engine's store (`restored-state`), or
   recomputed from the log when its stored groups were computed under another definition, or the
   store has moved on from the value (`as-evicted?`) (`recomputed-state`): the engine's answers held its rows all along, so neither emits anything. A
   key held unread is recomputed from the log — its history read by key (`log/of-key`) and applied
   as one transaction at the value's position, so everything it reaches is repaired as a batch
   would leave it. Any other key is simply admitted. A key that names further keys not resident
   makes them resident in turn, and its own history is applied with theirs. Given `at`, the
   position of the transaction a step is applying, that history is still the one as of the value's
   position, but is applied at `at`: what it moves moved there. The value stays at its own position."
  [{lg :log g :store db :db :as engine} {:keys [vocab policies state] :as v} ks & [at]]
  (loop [state state ks (set ks) unread #{}]
    (let [pos (:pos state)
          now (:state @db)
          or-admit (fn [f] (try {:ok (f)}
                                (catch clojure.lang.ExceptionInfo e
                                  (if-let [more (:murmur/admit (ex-data e))] {:admit more} (throw e)))))
          unread (into unread (filter #(contains? (:unread state) %)) ks)
          state (-> state
                    (update :admitted (fnil into #{}) (remove #((or (get-in vocab [:admission :admits]) (constantly true)) %) ks))
                    (update :unread #(apply disj (or % #{}) ks)))
          back (or-admit
                (fn []
                  (let [[state lost]
                        (reduce (fn [[st lost] k]
                                  (if-let [restored (when (and (not (contains? (:stale st) k)) (as-evicted? now st k))
                                                      (restored-state vocab g st k))]
                                    [restored lost]
                                    [st (conj lost k)]))
                                [state #{}] (filter #(contains? (:evicted state) %) ks))]
                    (if (seq lost) (recomputed-state lg g vocab state lost) state))))]
      (if-let [more (:admit back)]
        ;; recomputing a key reads another not resident: they are made resident together
        (recur state (into ks more) unread)
        (let [state (:ok back)
              changes (into [] (mapcat #(key-history lg vocab % pos)) unread)
              noted (reduce #(note-history lg vocab %1 %2) state unread)
              r (if (empty? changes)
                  {:ok [noted {:deltas {}}]}
                  (or-admit #(binding [*admitting* true
                                        *away-slice* (away-slices engine (assoc v :state noted))]
                                (advance vocab policies noted (or at pos) changes))))]
          (if-let [more (:admit r)]
            (recur state (set more) unread)
            (let [[state out] (:ok r)
                  state (assoc state :pos pos)
                  ;; history applied at the value's own position moves no slice past a lazy group's
                  ;; trace, so the groups of relations not maintained are dropped, to be computed again
                  state (if (empty? changes)
                          state
                          (reduce drop-rel state (remove #(or (contains? (:maintained state) %)
                                                                  ;; kept as it last held (`past-failure`)
                                                                  (contains? (:broken state) %))
                                                             (keys (:rels state)))))]
              [(assoc v :state state) (:deltas out)])))))))

(defn- admitted-entries
  "The store's entries for the keys reads have named, `named` from key to the position each was first
   named at: from there on the engine read it, so a later fold of the log has to as well."
  [named]
  (for [[k pos] named] {:rel :murmur/admitted :gkey [k] :defkey "" :state pos}))

(defn- publish-value!
  "Make `v` the engine's database value. Which keys a read has named, and since when, is the one
   thing a store's cut and the log after it do not say, so a key newly admitted is written to the
   store first."
  [{:keys [db store]} v]
  (let [before (get-in @db [:state :admitted] #{})
        now (get-in v [:state :admitted] #{})]
    (when (and store (not= (count before) (count now)))
      (groups/write! store (admitted-entries (for [k now :when (not (contains? before k))] [k (get-in v [:state :pos])])) [] nil))
    (reset! db v)))

(defn- made-resident
  "The engine value `v` with the keys `ks` made resident outside a step, kept as the engine's while
   it still holds `v`; once it has moved on, the keys are admitted to what it holds now too. Each relation it changed is counted under :admission-n, with the deltas since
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
      (if (identical? v @(:db engine)) (publish-value! engine v') (admit! engine ks))
      v')))

(defn- apply-one
  "Apply the transaction `tx` — or, given `:txs`, those transactions as one, its :changes theirs
   in order — to the engine's database value, answering the new value and what the
   position emitted, or the Failure. A read during it naming a key not resident, or a fact written
   to one, makes that key resident (`admitted-value`) and applies the transaction again — both at
   the transaction's position; what that emitted is part of what the position emits."
  [engine v {:keys [pos changes txs] :as tx}]
  (let [attempt (fn [f] (try (f)
                             (catch clojure.lang.ExceptionInfo e
                               (if-let [ks (:murmur/admit (ex-data e))]
                                 [::admit ks]
                                 (if-let [f (failure-of e pos :step)] [nil f] (throw e))))))]
    (loop [v v admitted {}]
      (let [[s out :as r] (attempt #(advance (:vocab v) (:policies v)
                                                  (note-residency (:vocab v) (:state v) (or txs [tx])) pos changes))]
        (cond
          (nil? s) r
          (= ::admit s) (let [[v' deltas :as r] (attempt #(admitted-value engine v out pos))]
                          (if v' (recur v' (composed admitted deltas)) r))
          :else [(assoc v :state (dissoc s :admission-rows))
                 (cond-> out (seq admitted) (update :deltas #(composed admitted %)))])))))

(defn- halted-failure [state]
  {:pos (:pos state) :rel :engine :rule :unavailable
   :why "the engine is halted; it steps nothing until restarted"})

(defn- admit-ahead!
  "Admit the keys reads had named at or before the engine's position that a start stopped short of
   (`:named-ahead`, by the position each was named at: `replay-to!`). Answers nil, or the Failure
   admitting them met, which leaves them to be admitted by whoever steps next."
  [{:keys [db] :as engine}]
  (when-let [ahead (seq (get-in @db [:state :named-ahead]))]
    (let [pos (get-in @db [:state :pos])
          due (into {} (filter #(<= (val %) pos)) ahead)]
      (when (seq due)
        (try
          (admit! engine (vec (keys due)))
          (swap! db update :state
                 (fn [st] (let [left (apply dissoc (:named-ahead st) (keys due))]
                            (if (seq left) (assoc st :named-ahead left) (dissoc st :named-ahead)))))
          nil
          (catch clojure.lang.ExceptionInfo e
            (or (failure-of e pos :engine) (throw e))))))))

(defn ^{:malli/schema [:=> [:cat :any [:? :map]] StepResult]}
  step!
  "Apply the transactions after the engine's position, one position at a time — at most
   `(:limit opts)` of them, where given: a host that folds a long log in batches flushes, sweeps and
   ticks its guard between them — answering the derived deltas each position emitted, stamped with
   it — `{:pos p :deltas {rel delta} :repaired n}` — or the failed position, relation and rule beside the positions applied before
   it. Each position is published whole: the engine is at the last position that applied. A
   restart's pending rebuild runs first (`settle!`), the positions it caught up over answered as
   the steps they are, and no part of the limit."
  ([engine] (step! engine {}))
  ([engine {:keys [limit]}]
   (locking (:lock engine)
     (let [{f :failed caught-up :applied :or {caught-up []}} (run-pending! engine true)]
       (cond
         f {:failed f :applied caught-up}
         (:halted (:state @(:db engine)))
         {:failed (halted-failure (:state @(:db engine))) :applied []}
         :else
         (loop [applied caught-up left limit]
           (let [unnamed (admit-ahead! engine)
                 txs (when-not unnamed
                       (log/read-from (:log engine) (get-in @(:db engine) [:state :pos])
                                      {:limit (if left (max 0 (min 256 left)) 256)}))]
             (cond
               unnamed {:failed unnamed :applied applied}
               (empty? txs) {:ok applied}
               :else
               (let [r (reduce (fn [applied tx]
                                 (let [[v out] (apply-one engine @(:db engine) tx)]
                                   (if v
                                     (do (publish-value! engine v)
                                         (if-let [f (admit-ahead! engine)]
                                           (reduced {:failed f :applied (conj applied out)})
                                           (conj applied out)))
                                     (reduced {:failed out :applied applied}))))
                               applied txs)]
                 (if (map? r) r (recur r (when left (- left (count txs))))))))))))))

(defn- batch-to!
  "`batch!` over the transactions up to the position `to`, or over every one when it is nil."
  [engine to]
  (locking (:lock engine)
    (let [unsettled (settle! engine)
          {:keys [pos halted] :as state} (:state @(:db engine))
          txs (when-not halted
                (log/read-from (:log engine) pos (if to {:limit (max 0 (- to pos))} {})))]
      (cond
        halted {:failed (halted-failure state) :applied []}
        ;; the rebuild failed, and stays pending: the moved relations are not there to be stepped
        (:pending state) {:failed unsettled :applied []}
        (empty? txs) {:ok []}
        :else
        (let [[v out] (apply-one engine @(:db engine) {:pos (:pos (peek txs)) :changes (vec (mapcat :changes txs)) :txs txs})]
          (if v
            (do (publish-value! engine v)
                (if-let [f (admit-ahead! engine)] {:failed f :applied [out]} {:ok [out]}))
            {:failed out :applied []}))))))

(defn ^{:malli/schema [:=> [:cat :any] StepResult]}
  batch!
  "Apply every transaction after the engine's position as one batch: their changes netted
   together, in order, and every group they reach repaired once, as one step stamped with the last
   position. A cold start without an :admission folds its log this way. Under an :admission every
   transaction is a step of its own (`step!`): a step reads each key its derivations name at its
   position, and a batch would never see one a later fact names no more. A halted engine refuses, as
   it does a step; a restart's pending rebuild runs first, and where it fails nothing is applied."
  [engine]
  (if (:admission (:vocab @(:db engine)))
    (step! engine)
    (batch-to! engine nil)))

;; ---------------------------------------------------------------------------------------------
;; A start past a step that failed

(defn- reading-rels
  "The derived relations among `rels` that read `rel`, directly or through others, and `rel`."
  [vocab rels rel]
  (reduce (fn [acc r]
            (let [{:keys [reads tier pass-through]} (get-in vocab [:plans r])]
              (cond-> acc
                (and (contains? rels r) (some acc (concat (map :rel (vals reads)) pass-through (when tier [tier]))))
                (conj r))))
          #{rel} (:order vocab)))

(defn- netted
  "The fold operations `net` holds of a group ({row key [row before, row after]}) with `ops` after them."
  [net ops]
  (reduce (fn [net [op k row]]
            (let [[b] (get net k [(when (= :retract op) row) nil])]
              (assoc net k [b (when (= :add op) row)])))
          net ops))

(defn- net-ops [net]
  (mapcat (fn [[k [b a]]] (when (not= b a) (cond-> [] b (conj [:retract k b]) a (conj [:add k a])))) net))

(defn- mendable?
  "Whether what now moved — the operations `touched` holds by group, `late` those of them keys
   admitted late reached, `wide?` one every group may read — may mend the broken relation `o` stands
   for, on the group it failed on: any of it, but for an ordered fold's addition. One out of order
   stays so, its input being append-only, unless the group is to be computed whole, for older rows
   admitted late; one its :add refused is handed the same rows until one ordered before it moves."
  [{{:keys [order]} :fold} {:keys [failing at failed]} touched late wide?]
  (cond
    (nil? failing)                  true
    (= :out-of-order (:rule failed)) (contains? late failing)
    at (boolean (some (fn [[op k row]] (or (= :retract op) (neg? (compare (ms-key order row k) at))))
                      (get touched failing)))
    :else (or (boolean wide?) (contains? touched failing))))

(defn- owed-by
  "The scratch `{:v :owed}` with what `pending` moved owed to each broken relation that reads it:
   by group, the operations since the relation last held — by row key, for a pass-through union —
   and under :again whether the group it failed on may answer otherwise now; the groups the part of
   it keys admitted late brought reached, under :late. Of the rows under :back, only the groups their
   keys own are owed: any other holds them. The derived part of what moved is kept under
   :deltas, which the start emits. Throws :admit for an evicted key a broadcast's row names, as a
   step does (`touched-groups`)."
  [{:keys [v owed] :as scratch} {pending :moved late :late :keys [back fresh]}]
  (let [{:keys [vocab state]} v]
    (assoc scratch
           :deltas (composed (:deltas scratch) (select-keys pending (:order vocab)))
           :owed
           (reduce (fn [owed rel]
                     (let [{:keys [reads tier pass-through] :as plan} (get-in vocab [:plans rel])
                           touched-by (fn [pending]
                                        (if pass-through
                                          ;; several inputs may move at one key: each keeps its own operations
                                          (reduce (fn [m [k ops]] (update m k (fnil into []) ops))
                                                  {}
                                                  (for [in (distinct pass-through) [k {:keys [op before after change]}] (get pending in)
                                                        :let [[b a] (case op :added [nil after] :removed [before nil] :changed change)]]
                                                    [k (cond-> [] b (conj [:retract [in k] b]) a (conj [:add [in k] a]))]))
                                          (touched-groups vocab state rel plan pending)))
                           i (when back (owner-index vocab rel))
                           touched (merge-with into
                                               (when (and back (or pass-through i))
                                                 (into {} (remove (fn [[g]] (contains? (get-in state [:rels rel]) g)))
                                                       (touched-by (if pass-through fresh back))))
                                               (touched-by pending))
                           ;; a group is listed for a broadcast only where it held, so any may be moved by one
                           lates (when (and late (not pass-through)) (keys (touched-groups vocab state rel plan late)))
                           wide? (some #(seq (get pending %)) (cons tier (map :rel (filter :broadcast (vals reads)))))]
                       (update owed rel
                               (fn [o] (-> o
                                           (update :nets #(reduce-kv (fn [m g ops] (update m g netted ops)) % touched))
                                           (update :late (fnil into #{}) lates)
                                           (update :again #(or % (mendable? plan o touched (set lates) wide?))))))))
                   owed (keys owed)))))

(defn- owing
  "`owed-by`, each evicted key a broadcast's row names made resident first, so its groups are listed
   where the broadcast looks for them: restored as it was evicted, it moves nothing."
  [engine scratch moved]
  (loop [scratch scratch]
    (let [{:keys [ok admit]} (try {:ok (owed-by scratch moved)}
                                  (catch clojure.lang.ExceptionInfo e
                                    (if-let [ks (:murmur/admit (ex-data e))] {:admit ks} (throw e))))]
      (or ok (recur (update scratch :v #(first (admitted-value engine % admit))))))))

(defn- repaired-whole
  "The broken relation `rel` repaired in the scratch's state over everything owed it, the group it
   failed on first: `{:state :delta}`, or at the first that fails `{:failing group :failed Failure :at}`, :at where in
   an ordered fold's order."
  [engine {:keys [v owed]} rel]
  (let [{:keys [vocab state]} v
        pos (:pos state)
        {:keys [nets failing late]} (get owed rel)
        plan (get-in vocab [:plans rel])
        groups (cond->> (keys nets) (contains? nets failing) (cons failing) true distinct)]
    (reduce (fn [acc g]
              (try
                (if-let [inputs (:pass-through plan)]
                  (let [pending (reduce-kv (fn [m [in k] [b a]]
                                             (update m in merge (zset/diff (if b {k b} {}) (if a {k a} {}))))
                                           {} (get nets g))]
                    (update acc :delta into (pass-through-delta state rel inputs pending)))
                  (let [[state d] (binding [*admitting* (contains? late g)
                                              ;; such a group is computed whole, evicted keys' rows too
                                              *away-slice* (when (contains? late g) (away-slices engine v))]
                                    (repair vocab (:state acc) pos rel plan g (net-ops (get nets g))))]
                    {:state state :delta (into (:delta acc) d)}))
                (catch clojure.lang.ExceptionInfo e
                  (if-let [f (when-not (:murmur/admit (ex-data e)) (failure-of e pos rel))]
                    (reduced {:failing g :failed f :at (:murmur/at (ex-data e))})
                    (throw e)))))
            {:state state :delta {}} groups)))

(defn- moving
  "`(f)`, answering a value and more, with what it moved: `[answer moved]`."
  [f]
  (let [moved (atom {:moved {}})]
    [(binding [*moved* moved] (f)) @moved]))

(defn- since-met
  "Failure `failed`, met repairing group `failing` at `at` in its order, stamped with the position the
   broken relation `o` stands for first met it at: a repair that meets the failure it stands on again
   has mended nothing, and the step to name is the one that brought it."
  [o failing failed at]
  (cond-> failed
    (and (contains? o :failing) (= failing (:failing o)) (= at (:at o))
         (= (select-keys failed [:rel :rule]) (select-keys (:failed o) [:rel :rule])))
    (assoc :pos (:pos (:failed o)))))

(defn- let-go
  "The scratch without the relation the Failure `failed` names and every one reading it, each owed
   what moves from here on; or nil where it names none that holds."
  [{{:keys [vocab state]} :v :as scratch} {:keys [rel] :as failed}]
  (let [held (:maintained state)]
    (when (contains? held rel)
      (let [lost (reading-rels vocab held rel)]
        (-> scratch
            (update-in [:v :state :maintained] #(apply disj % lost))
            (update-in [:v :state :broken] (fnil into #{}) lost)
            (update :owed into (map (fn [r] [r (cond-> {:nets {} :again true} (= r rel) (assoc :failed failed))])) lost))))))

(defn- inputs-hold?
  "Whether everything the derived relation `rel` reads holds in the scratch."
  [{:keys [v owed]} rel]
  (let [{:keys [reads tier pass-through]} (get-in v [:vocab :plans rel])]
    (not-any? #(contains? owed %) (concat (map :rel (vals reads)) pass-through (when tier [tier])))))

(defn- admitted-past
  "The scratch with the keys `ks` made resident, `{:scratch s}`, letting go of every relation their
   rows fail, as a step that failed would have it. Answers `{:failed Failure}` instead where that
   leaves the relation `for-rel`, which names them, without something it reads, or where the failure
   is of no relation that could be let go of."
  [engine scratch ks & [for-rel]]
  (loop [scratch scratch]
    (let [{:keys [failed] [[v'] moved] :ok}
          (try {:ok (moving #(admitted-value engine (:v scratch) ks))}
               (catch clojure.lang.ExceptionInfo e
                 (if-let [f (failure-of e (get-in scratch [:v :state :pos]) :engine)] {:failed f} (throw e))))]
      (if-not failed
        {:scratch (owing engine (assoc scratch :v v') moved)}
        (let [past (let-go scratch failed)]
          (if (and past (or (nil? for-rel) (inputs-hold? past for-rel)))
            (recur past)
            {:failed failed}))))))

(defn- retrying
  "The scratch with every relation that waits for the keys it names to be admissible (`mended`) to be
   tried again: a key not read has its facts moved unseen, so nothing tells when it became so."
  [scratch]
  (update scratch :owed update-vals #(cond-> % (:waits %) (assoc :again true))))

(defn- mended
  "The scratch with every broken relation that holds again maintained again, in the vocabulary's
   order, so one mended is there for those that read it. What it names that is not resident is
   admitted — for good only where it then holds. Where the rows of what it names fail a relation it
   does not read, that one is let go of in turn; where they fail one it reads, it has no value yet
   and stays out, those keys unread, waiting (:waits) to be tried again at the next position."
  [engine scratch]
  (let [ready? (fn [scratch rel] (and (get-in scratch [:owed rel :again]) (inputs-hold? scratch rel)))
        mend (fn [scratch rel]
               (loop [trial scratch]
                 (let [{:keys [state delta failing failed at admit]}
                       (try (repaired-whole engine trial rel)
                            (catch clojure.lang.ExceptionInfo e
                              (if-let [ks (:murmur/admit (ex-data e))] {:admit (set ks)} (throw e))))]
                   (cond
                     admit (let [{trial' :scratch f :failed} (admitted-past engine trial admit rel)]
                             (if trial'
                               (recur trial')
                               (update-in scratch [:owed rel]
                                          (fn [{was :failed :keys [waits] :as o}]
                                            (-> (dissoc o :failing :at)
                                                (assoc :again false :waits admit
                                                       ;; still waiting, the step to name is the one that met it
                                                       :failed (if (and (= waits admit)
                                                                        (= (select-keys was [:rel :rule]) (select-keys f [:rel :rule])))
                                                                 was f)))))))
                     failed (update-in scratch [:owed rel]
                                       #(-> (assoc % :failing failing :failed (since-met % failing failed at) :at at :again false)
                                            (dissoc :waits)))
                     :else (let [{:keys [v]} trial
                                 state (-> (if (seq delta) (index-delta (:vocab v) state rel delta (:pos state)) state)
                                           (update :maintained conj rel)
                                           (update :broken disj rel))]
                             (retrying (owing engine
                                              (-> trial (assoc-in [:v :state] state) (update :owed dissoc rel))
                                              {:moved {rel delta}})))))))]
    ;; again while one is to be tried: a relation let go of on the way, or waiting, may come earlier
    (loop [scratch scratch]
      (let [order (:order (:vocab (:v scratch)))]
        (if (some #(ready? scratch %) order)
          (recur (reduce (fn [scratch rel] (if (ready? scratch rel) (mend scratch rel) scratch)) scratch order))
          scratch)))))

(defn- past-failure
  "The engine's value once the log after it, up to `to`, holds again past a step that fails, as
   `[value out]`, or `[nil Failure]` with the failure still standing where the log ends. A relation
   that fails, and every one reading it, is let go of and the rest stepped on, one position at a
   time, so each key they name is admitted at the position it is named at, as are the keys reads had
   named there, `(named v pos)`, and before the first of them `(named v nil)`; a broken relation is
   computed again, over what has moved since it last held, when something it reads moved. Rows that
   fail a relation as their key is admitted are met as a step that fails is (`admitted-past`). What
   only a relation that fails would name is not known: it has no value there. Nothing is the
   engine's until every relation holds again."
  [engine to named]
  ;; every :stale key comes back first, while all that can be computed over it still holds
  (let [admitting (fn [{:keys [failed] :as r} ks] (if (or failed (empty? ks)) r (admitted-past engine (:scratch r) ks)))
        v @(:db engine)
        start (-> {:scratch {:v v :owed {} :deltas {}}}
                  (admitting (:stale (:state v)))
                  (admitting (named v nil)))]
    (loop [{:keys [scratch failed]} start]
      (let [{:keys [v owed]} scratch
            pos (get-in v [:state :pos])
            tx (when (and scratch (or (nil? to) (< pos to))) (first (log/read-from (:log engine) pos {:limit 1})))
            whole (fn [scratch] [(update (:v scratch) :state dissoc :broken)
                                 {:pos (get-in scratch [:v :state :pos]) :deltas (:deltas scratch) :repaired 0}])]
        (cond
          failed [nil failed]
          (and (nil? tx) (empty? owed)) (whole scratch)
          (nil? tx) [nil (:failed (first (filter :failed (map #(get owed %) (:order (:vocab v))))))]
          :else
          (let [[[v' out] moved] (moving #(apply-one engine v tx))]
            (if-not v'
              (if-let [past (let-go scratch out)] (recur {:scratch past}) [nil out])
              (let [{:keys [scratch failed]} (admitting {:scratch (owing engine (assoc scratch :v v') moved)} (named v' (:pos tx)))
                    scratch (when-not failed (mended engine (retrying scratch)))]
                (if (or failed (seq (:owed scratch)))
                  (recur {:scratch scratch :failed failed})
                  (whole scratch))))))))))

(defn- replay-to!
  "Bring an engine from its store's cut to the position `to`, or the log's end when it is nil, reading
   the keys one that stepped there would: `named` holds those reads have named, each with the
   position it was named at. Under an :admission the log is stepped, each named key admitted at its
   position — a step admits the keys its derivations name there, and a batch, netting the steps,
   would never see one a later fact names no more — and past a step that fails, since a later fact
   may mend what it failed on (`past-failure`). Without one it is folded as one batch. With `stepped?`
   every position is a step whatever the vocabulary, and the first that fails ends it, the engine
   left at the position before. `note` is called
   with what each position emitted, once it is published, and with nil once named keys were
   admitted. A key named past where this stops — at `to`, or at a failure — is left to the steps
   after it, which admit it at that position (`admit-ahead!`). Answers nil, or the Failure."
  [{:keys [db] :as engine} to named note & [stepped?]]
  (let [vocab (:vocab @db)
        pos #(get-in @db [:state :pos])
        at (group-by val named)
        admit-named! (fn [entries]
                       (when-let [ks (seq (for [[k] entries :when (not (admitted-key? vocab (:state @db) k))] k))]
                         (try (admit! engine ks)
                              (note nil)
                              nil
                              (catch clojure.lang.ExceptionInfo e
                                (or (failure-of e (pos) :engine) (throw e))))))
        by-now (fn [p] (filter #(<= (val %) p) named))]
    (let [step-all! (fn []
                      (loop []
                        (let [txs (log/read-from (:log engine) (pos) {:limit (if to (max 0 (min 256 (- to (pos)))) 256)})]
                          (when (seq txs)
                            (or (some (fn [tx]
                                        (let [[v out] (apply-one engine @db tx)]
                                          (if v
                                            (do (publish-value! engine v) (note out) (admit-named! (get at (:pos tx))))
                                            out)))
                                      txs)
                                (recur))))))
          named-at (fn [v p]
                     (for [[k] (if p (get at p) (by-now (get-in v [:state :pos])))
                           :when (not (admitted-key? vocab (:state v) k))]
                       k))
          from-here! #(or (admit-named! (by-now (pos))) (step-all!))
          failed (cond
                   stepped? (from-here!)
                   (:admission vocab)
                   (loop []
                     (when (from-here!)
                       (let [[v out] (past-failure engine to named-at)]
                         (if v (do (publish-value! engine v) (note out) (recur)) out))))
                   :else (let [{:keys [ok failed]} (batch-to! engine to)] (run! note ok) failed))]
      (if (or failed to)
        (let [ahead (into {} (filter #(< (pos) (val %))) named)]
          (when (seq ahead) (swap! db assoc-in [:state :named-ahead] ahead))
          failed)
        (admit-named! named)))))

(defn- cold-away-noted
  "State `state` with :cold-away holding what the tiers of the relations `computed` — about to be
   computed for keys away too — read as cold there: of a tier kept as it is, every group the store
   `g` holds a row of for a key away; of one in `filling`, computed here itself, nothing the store
   held of it."
  [vocab state g computed filling]
  (reduce (fn [st tier]
            (if (contains? filling tier)
              (update st :cold-away update-vals (fn [cold] (into #{} (remove #(= tier (first %))) cold)))
              (reduce (fn [st {:keys [gkey owner]}]
                        (update-in st [:cold-away owner] (fnil conj #{}) [tier gkey]))
                      st
                      (for [{:keys [defkey] stored :state :as entry} (groups/of-rel g tier)
                            :when (and (away? st entry) (= defkey (get-in vocab [:hashes tier])) (seq (:out stored)))]
                        entry))))
          state (into #{} (keep #(get-in vocab [:plans % :tier])) computed)))

(defn ^{:malli/schema [:=> [:cat :map :map :map :map] :map]}
  rebuilt
  "The state `state`, computed under the definition hashes `hashes`, made the state of the checked
   vocabulary `vocab` under `policies`: every relation whose hash is unchanged is kept as it is,
   and every other one the policies maintain is computed whole from its inputs, as one batch,
   beside them. Under an :admission, a base relation read now that nothing read before has no rows
   in the state: they are read from the log `state` carries under :log (`reading`), and one nothing
   reads any more loses its own. Under a :residency whose :ends or :clock is not the one the state's
   directory was kept under, the directory is folded from that log again. Answers `{:ok state}`, or `{:failed f}` — with the rule :base-redefined when a base
   relation's hash differs, since then the log itself has to be folded again; :admission-redefined
   when the state was derived under another :admission, whose keys are not this one's; :evicted-keys
   when a relation has to be computed while some keys' rows are away and the state came without the
   store that holds them (under :store; keys stay away: see below); and :admit, the keys
   beside it under :admit, when computing one reads keys not read yet: the caller has the engine
   admit them (`admit!`) and builds again. A derived relation's rows of keys away that are :stale —
   the store holds those under another definition, or not at all — are computed for those keys
   where one computed here reads them (`fill-stale`)."
  [vocab policies state hashes]
  (let [pos (:pos state 0)
        lg (:log state)
        ;; the store keys away are kept in: what a relation computed whole reads of them
        g (:store state)
        ;; nor is a state built from one taken during a catch-up itself catching up
        state (dissoc state :log :store :catching-up)
        ;; nothing is missing at position 0, nor held by a halted state
        newly (when (and (:admission vocab) (pos? pos) (not (:halted state)))
                (seq (remove (or (:read state) #{}) (held-bases vocab))))
        redirected (and (pos? pos) (not (:halted state))
                        (not= (:residency state) (get-in vocab [:residency :declared])))
        [b] (filter #(not= (get hashes %) (get-in vocab [:hashes %])) (:base vocab))]
    (cond
      b
      {:failed {:pos pos :rel b :rule :base-redefined :why (str "the base relation " b "'s declaration changed")}}
      ;; a halted state holds no key; whoever adopts it is refused as halted
      (and (pos? pos) (not (:halted state)) (not= (:admission state) (get-in vocab [:admission :declared])))
      {:failed {:pos pos :rel :engine :rule :admission-redefined
                :why "the vocabulary's :admission changed: which keys are derived has to be folded from the log again, by a cold start"}}
      (and newly (nil? lg))
      {:failed {:pos pos :rel (first newly) :rule :base-unread
                :why (str "the base relation " (first newly) " was read by nothing, so the state holds none of its rows, "
                          "and it came without the log to read them from")}}
      (and redirected (:residency vocab) (nil? lg))
      {:failed {:pos pos :rel :engine :rule :residency-redefined
                :why "the vocabulary's :residency changed, and the state came without the log to read which keys it ends from"}}
      :else
      (let [maintained (maintained-set vocab policies)
            kept (into #{} (filter #(= (get hashes %) (get-in vocab [:hashes %]))) (:order vocab))
            state (stamped vocab (merge empty-state state))
            state (if g (superseded-noted vocab g hashes state) state)
            state (if redirected (directory-folded lg vocab state) state)
            state (if newly (reading lg vocab state newly) state)
            state (update state :base #(into {} (filter (fn [[rel _]] (held-base? vocab rel))) %))
            state (reduce drop-rel state (remove #(and (kept %)
                                                       (or (contains? maintained %)
                                                           (not= :none (policy-of policies %))))
                                                 (keys (:rels state))))
            ;; a store or another engine may have kept more lazy groups than these policies allow
            state (bounded policies maintained state)
            held (into #{} (filter kept) (:maintained state))
            ;; a restart's pending rebuild (`from-store`) is computed later, by `settle!`
            pending (set (get-in state [:pending :rels]))
            fill (filter #(and (contains? maintained %) (not (contains? held %)) (not (contains? pending %))) (:order vocab))
            state (normalize vocab (assoc state :maintained held))
            ;; the keys computing needs resident, noted as they are met (`*admit-needs*`)
            needs (atom #{})]
        ;; a relation whose groups leave and return with their owner may be computed over the keys
        ;; resident when every key away is :stale — each is recomputed when it comes back
        ;; keys away stay away: a relation that must stay resident, and what it reads that is computed
        ;; here, is computed for every owner over the slices the store holds of those away
        ;; (`away-rows`) — what an away owner then holds of a relation whose groups leave with it goes
        ;; back to the store at the engine's next flush (`away-held-evicted`)
        (if (and (seq fill) (seq (:evicted state)) (nil? g)
                 (not (and (every? #(recomputable-by-key? vocab %) fill)
                           (every? #(contains? (or (:stale state) #{}) %) (:evicted state)))))
          {:failed {:pos pos :rel (first fill) :rule :evicted-keys
                    :why (str (first fill) " cannot be computed whole while keys are evicted and no store holds their rows")}}
          (try
            (let [any-away (boolean (and g (seq (:evicted state))))
                  ;; a relation whose groups leave with their owner is computed for every owner only
                  ;; where one that must stay resident reads it, directly or through others computed
                  ;; here; otherwise for the keys resident, its away owners :stale — recomputed, and a
                  ;; key that fails failing alone, when each comes back
                  fill-set (set fill)
                  inputs-of (fn [rel] (let [p (get-in vocab [:plans rel])]
                                        (cond-> (concat (map :rel (vals (:reads p))) (:pass-through p))
                                          ;; the tier decides which broadcasts each owner's group is handed
                                          (:tier p) (conj (:tier p)))))
                  ;; what is computed for every owner, or on a read, from slices naming no key would
                  ;; take a :stale key's rows as missing: the store holds them under another definition,
                  ;; or not at all. A derived relation kept as it is whose rows leave with their key has the
                  ;; :stale keys' groups computed here too (`again`), from what they read in turn; base
                  ;; rows are read from the store as any key's away are (`as-logged?`). No key comes back
                  stale (when any-away (into #{} (filter #(contains? (:evicted state) %)) (:stale state)))
                  again? (fn [rel] (and (seq stale) (not (contains? fill-set rel))
                                        (not (as-logged? vocab rel)) (some? (owner-index vocab rel))))
                  on-read (remove #(or (kept %) (contains? maintained %) (recomputable-by-key? vocab %)) (:order vocab))
                  whole (loop [todo (into (vec (remove #(recomputable-by-key? vocab %) fill))
                                          (comp (mapcat inputs-of) (filter again?))
                                          on-read)
                               seen #{}]
                          (if-let [[r & more] (seq todo)]
                            (if (contains? seen r)
                              (recur more seen)
                              (recur (into (vec more) (filter #(or (contains? fill-set %) (again? %))) (inputs-of r))
                                     (conj seen r)))
                            seen))
                  needed (into #{} (filter fill-set) whole)
                  again (into #{} (remove fill-set) whole)
                  state (if (seq again) (stale-noted state g again stale) state)

                  ;; a relation kept as it is that this declaration keeps resident, whose groups of
                  ;; keys away were in the store — the old one let them go — is held again, as a
                  ;; restart holds what must be resident (`eager-entry?`)
                  resident-again (when any-away
                                   (filter #(and (contains? kept %) (contains? maintained %)
                                                 (owner-index vocab %) (not (evictable? vocab %)))
                                           (:order vocab)))
                  ;; whether such a group is hot asks its tier, which may be away with it
                  state (if any-away (cold-away-noted vocab state g resident-again fill-set) state)
                  state (if any-away
                          (reduce (fn [st rel]
                                    (let [plan (get-in vocab [:plans rel])
                                          held (get-in st [:rels rel])]
                                      (reduce (fn [st {:keys [gkey] stored :state}]
                                                (let [grp (held-group stored)
                                                      st (index-rows vocab (assoc-in st [:rels rel gkey] grp) rel (:out grp) true)]
                                                  (update-hot st rel plan gkey (not (cold? vocab st plan gkey)))))
                                              st
                                              (for [{:keys [gkey defkey] :as e} (groups/of-rel g rel)
                                                    :when (and (away? st e) (not (contains? held gkey))
                                                               (= defkey (get-in vocab [:hashes rel])))]
                                                e))))
                                  state resident-again)
                          state)
                  ;; so are the base rows of keys away, of a relation a reader new here keeps resident
                  state (if any-away
                          (reduce (fn [st rel]
                                    (let [held (get-in st [:base rel])
                                          rows (into {} (remove #(contains? held (key %)))
                                                     (stored-rows {:store g} {:vocab vocab :state st} rel))]
                                      (if (empty? rows)
                                        st
                                        (-> (index-base-rows vocab st rel rows true)
                                            (update-in [:base rel] merge rows)))))
                                  state
                                  (filter (fn [rel]
                                            (and (base-owned? vocab rel) (held-base? vocab rel) (not (evictable? vocab rel))
                                                 (some (fn [[reader]] (not (kept reader)))
                                                       (mapcat #(readers-of vocab %) (cons rel (unions-of vocab rel))))))
                                          (:base vocab)))
                          state)
                  lazy-per-key (remove needed fill)
                  ;; marked once everything is computed: a key :stale is one a computation reads from
                  ;; the log, not the store, and what `needed` reads of it in the store is current
                  ;; every key away, not only those that held a group of it: one an old predicate
                  ;; or a relation new here gave none may hold one now
                  lazy-owners (when (and any-away (seq lazy-per-key)) (:evicted state))
                  ;; computing an away owner's group asks its tier first, which may be away with it
                  state (if any-away (cold-away-noted vocab state g whole fill-set) state)
                  away (when any-away (away-rows vocab state g whole))]
              (let [skipped (atom #{})
                    filled (binding [*admit-needs* (when any-away needs)]
                             (reduce (fn [st rel] (cond
                                                    (contains? again rel) (fill-stale vocab st rel away stale)
                                                    (contains? needed rel) (fill-rel vocab st rel away)
                                                    :else (fill-rel vocab st rel nil (when any-away skipped))))
                                     state (filter #(or (contains? fill-set %) (contains? again %)) (:order vocab))))
                    filled (cond-> filled
                             (or (seq @skipped) (seq lazy-owners)) (update :stale (fnil into #{}) (concat @skipped lazy-owners)))]
                (if (seq @needs)
                  {:failed {:pos pos :rel :rebuild :rule :admit
                            :why (str "computing reads " (count @needs) " keys not resident")}
                   :admit @needs}
                  {:ok (assoc filled :maintained (apply disj maintained pending))})))
            (catch clojure.lang.ExceptionInfo e
              (if-let [f (failure-of e pos :rebuild)]
                ;; a read naming keys not resident: the caller admits them and builds again — as it
                ;; does when something failed over slices lacking the rows of keys noted by then
                (let [ks (seq (into @needs (:murmur/admit (ex-data e))))]
                  (cond-> {:failed f} ks (assoc :admit (set ks))))
                (throw e)))))))))

(defn ^{:malli/schema [:=> [:cat :any :map] :map]}
  adopt!
  "Replace the engine's vocabulary, policies and state with those in `opts` — the state built
   beside the engine at some earlier position — first stepping that state over every position the
   engine has applied since, then swapping all three in at once. Steps wait while it catches up;
   reads keep being answered from the old state until the swap. With `:expect`, the engine value
   (`value`) the state was built from, the swap is made only if no other adoption has replaced the
   engine's vocabulary or policies since — steps alone it catches up over — and is otherwise
   refused with the rule :adopt-conflict, so a caller builds again from the value now. A key the
   engine admitted since is admitted in the new state too. A state built while a restart's rebuild was
   pending (`settle!`) is refused as :adopt-conflict too: it holds none of the relations that rebuild
   computes. Over a store, the next flush leaves it
   holding the adopted state (`noted-for`). A halted engine refuses. Answers
   `{:ok pos}`, or the failure, leaving the engine as it was."
  [engine {:keys [vocab policies state expect]}]
  (locking (:lock engine)
    (let [unsettled (settle! engine)
          cur @(:db engine)
          target (get-in cur [:state :pos])]
      (cond
        (:halted (:state cur)) {:failed (halted-failure (:state cur))}
        ;; the rebuild failed, and stays pending: there is no settled state to replace
        (:pending (:state cur)) {:failed unsettled}
        (:pending state)
        {:failed {:pos target :rel :engine :rule :adopt-conflict
                  :why "the state was built while a restart's rebuild was pending, which has run since"}}
        (and expect (not (and (identical? (:vocab cur) (:vocab expect))
                              (identical? (:policies cur) (:policies expect)))))
        {:failed {:pos target :rel :engine :rule :adopt-conflict
                  :why "another adoption replaced the engine's vocabulary or policies since the state was built"}}
        :else
        (let [;; a key away in `state` that the engine has had back since is no longer in the store
              ;; as `state` left it: it is recomputed from the log when it is faulted in
              moved (moved-on (:state cur) state)
              state (cond-> (dissoc state :catching-up)
                      moved (-> (update :stale (fnil into #{}) moved) (away-anew moved)))
              v {:vocab (or vocab (:vocab cur)) :policies (or policies (:policies cur))
                 :state (noted-for (or vocab (:vocab cur)) (:store engine) (:state cur) state)}
              v (if-let [g (:store engine)]
                  ;; what the engine evicted while the state was built was stored under its old vocabulary
                  (update v :state #(superseded-noted (:vocab v) g (get-in cur [:vocab :hashes]) %))
                  v)
              v (cond-> v
                  (and moved (:store engine)) (update :state #(base-rows-noted (:log engine) (:vocab v) % moved)))
              _ (check-policies! (:vocab v) (:policies v))
              r (reduce (fn [v tx]
                          (let [[v' out] (apply-one engine v tx)]
                            (if v' v' (reduced {:failed out}))))
                        v (log/read-from (:log engine) (:pos state) {:limit (max 0 (- target (:pos state)))}))
              since (when-not (:failed r) (remove #(contains? (get-in r [:state :admitted]) %) (get-in cur [:state :admitted])))
              r (if (seq since)
                  (try (first (admitted-value engine r since))
                       (catch clojure.lang.ExceptionInfo e
                         (if-let [f (failure-of e target :rebuild)] {:failed f} (throw e))))
                  r)
              ;; the next flush replaces or deletes what the store holds under the old definitions, which
              ;; a value held from before reads there: it has those keys recomputed from the log instead
              r (if-let [g (when-not (:failed r) (:store engine))]
                  (update r :state away-anew
                          (into [] (comp (filter #(contains? % :owner)) (map :owner))
                                (superseded (:vocab r) g (get-in cur [:vocab :hashes]))))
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

(defn- as-held
  "The keys `ks` a caller names, each as the engine and its store hold it (`log/admitted`): the store
   finds a key by how it prints, so one merely equal to the key held — 1N for 1 — would find nothing
   there. One the log could not hold names no key, and is left out."
  [ks]
  (into #{} (mapcat #(let [k (log/admitted %)] (when (or (some? k) (nil? %)) [k]))) ks))

(defn- no-store! []
  (throw (ex-info "the engine keeps no store: residency needs one (`:store`)" {:murmur/rule :no-store})))

(defn- settled-to-write!
  "Run the engine's pending rebuild (`settle!`) before its state is written to its store, under its
   lock. Where the rebuild fails, and so stays pending, throws ex-info carrying the `:failure`: the
   state lacks the moved relations, and written under the new definition hashes it would pass for a
   cut of them, where the store's own is still good. A catch-up that fails leaves a whole state, at
   the position before it, to write."
  [engine]
  (let [f (settle! engine)]
    (when (get-in @(:db engine) [:state :pending])
      (throw (ex-info (:why f) {:failure f})))))

(defn ^{:malli/schema [:=> [:cat :any] :int]}
  flush!
  "Write to the engine's store every group a step repaired since the last write, the base rows of
   every key whose facts it held since, and what the engine keeps of itself — one cut, at its
   position. Answers the position written. A halted engine has nothing to write: the store keeps the
   cut it is restarted from, whose position is answered. A restart's pending rebuild runs first;
   where it fails nothing is written, and this throws ex-info carrying the `:failure`."
  [engine]
  (locking (:lock engine)
    (settled-to-write! engine)
    (let [{:keys [vocab state]} @(:db engine) g (or (:store engine) (no-store!))]
      (if (:halted state)
        (:pos (groups/meta-of g) 0)
        ;; what a rebuild computed for keys away, of relations whose groups leave with them, is
        ;; written and then dropped again (`away-held-evicted`)
        (do (swap! (:db engine) assoc :state (away-held-evicted vocab g (flushed vocab g state)))
            (:pos state))))))

(defn ^{:malli/schema [:=> [:cat :any [:sequential :any]] :map]}
  evict!
  "Evict the resident keys `ks` to the engine's store (`evicted-state`): a flush, then every group
   they own that the readers rule lets go, with their base rows and moved positions, dropped from
   memory; the groups it does not let go are pinned. Answers {:evicted n :pinned n}. Throws as
   `flush!` does where a restart's pending rebuild fails."
  [engine ks]
  (locking (:lock engine)
    (settled-to-write! engine)
    (let [{:keys [vocab state]} @(:db engine) g (or (:store engine) (no-store!))
          ks (into #{} (remove #(contains? (:evicted state) %)) (as-held ks))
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
  "Evict every key the residency ends now (`due`). Answers what `due` named, with the counts.
   Throws as `flush!` does where a restart's pending rebuild fails."
  [engine]
  (locking (:lock engine) (settled-to-write! engine))
  (let [d (due engine)]
    (merge d (evict! engine (concat (:ended d) (:idle d))))))

(declare value)

(defn- cold-in-store
  "The [tier gkey] of every group a tier relation's entry in the store `g` reads as cold."
  [vocab g]
  (let [tiers (into #{} (keep :tier) (vals (:plans vocab)))]
    (if (empty? tiers)
      #{}
      (groups/reduce-entries g (fn [acc {:keys [rel gkey state-text]}]
                                 (cond-> acc
                                   (and (contains? tiers rel) (seq (:out (edn/read-string state-text)))) (conj [rel gkey])))
                             #{}))))

(defn- eager-entry?
  "Whether a stored entry must be resident from a cold start on, not faulted in with its owner:
   what eviction never lets go of — a group no key owns, or of a relation some reader does not slice
   by its owner (`lets-go?` of the relation, the readers rule), or holding a broadcast read its owner does not name while its tier does not read
   it cold (`cold`, the cold groups in the store); base rows likewise — or whose owner is not one
   left evicted."
  [vocab state cold lets-go? {:keys [rel gkey] :as entry}]
  (if (contains? (:base vocab) rel)
    (or (not (away? state entry)) (not (lets-go? rel)))
    (when-let [plan (get-in vocab [:plans rel])]
      (let [[owner :as owned] (owner-of vocab state rel gkey)]
        (or (nil? owned)
            (not (contains? (:evicted state) owner))
            (not (lets-go? rel))
            (not (broadcast-ok? vocab plan gkey owner (contains? cold [(:tier plan) gkey]))))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  from-store
  "An engine over `(:log opts)` for the checked vocabulary `(:vocab opts)` under `(:policies opts)`,
   started from its store `(:store opts)` (a `groups` store): at the position of the store's last
   cut, every entry that must be resident (`eager-entry?`) read back — one row at a time, parsed
   only when kept — and every key it owns otherwise left evicted, to be faulted in when a fact lands
   in it or a read names it; then the log after that position folded as one batch or, under an
   :admission, stepped, every key the store says a read had named admitted at the position it was
   named at (`replay-to!`). A store whose cut the
   log does not reach, or written under another :admission or another :ends or :clock of its
   :residency, or under another declaration of any base relation, is cleared and the whole log
   folded instead; so is one where a moved relation that must stay resident newly reads a base
   relation no key owns, whose rows the cut does not hold. Under another declaration of a derived relation (its hash moved) the cut is kept
   and the engine answers at once (R5 item 5): the moved relations' stored groups are not read back,
   and they are rebuilt (`rebuilt`), and the log after the cut caught up, by whoever next takes the
   engine's lock (`settle!`) — a read of a moved relation waiting for it, one of any other answering
   at the cut. Keys away stay away (`rebuilt`): a moved relation that must stay resident, and what it
   reads that is rebuilt too, is computed for every owner over the slices the store holds; a moved
   relation whose groups leave with their owner (`recomputable-by-key?`) and that none of those
   reads is computed for the keys resident, its away owners :stale. The rows of a base relation read
   now and not at the cut are read from the log (`reading`), for the keys away too. Keys already :stale at the cut
   stay away too: where what is rebuilt reads rows a derived relation holds of them, those are computed
   for them (`fill-stale`), and their base rows are read from the store, as any key's away are (`as-logged?`). What the store held of a moved
   relation is replaced at the next flush. A relation the policies maintain and
   the cut's did not counts as under another declaration while keys are away; a stored group of one
   they do not maintain whose key is away is dropped, to be computed when read. Answers `{:ok engine :from pos}` — 0 when folded whole —
   or `{:failed f}`. With `(:to opts)` the log is folded up to that position and
   the rest left to be stepped: nothing of it where the cut is at that position or past it, so with 0
   the engine starts at the cut, or at 0 where the store holds none it can use, and a host steps the
   rest in batches (`step!`) whatever the store held; a key named past there is admitted as the steps
   reach the position it was named at."
  [{:keys [log vocab policies store to]}]
  (let [meta (groups/meta-of store)
        dir (or (:dir meta) {})
        probe {:dir dir :evicted (into (or (:evicted meta) #{}) (keys dir))}
        maintained (maintained-set vocab policies)
        unmaintained? (fn [rel] (and (contains? (:plans vocab) rel) (not (contains? maintained rel))))
        cold (cold-in-store vocab store)
        lets-go? (memoize #(evictable? vocab %))
        stale? (fn [{:keys [rel defkey]}] (and (contains? (:plans vocab) rel) (not= defkey (get-in vocab [:hashes rel]))))
        undeclared? (fn [rel] (not (or (contains? (:plans vocab) rel) (contains? (:base vocab) rel) (= "murmur" (namespace rel)))))
        {:keys [eager named outdated dropped]}
        (groups/reduce-entries store
                               (fn [acc {:keys [rel gkey owner] :as e}]
                                 (cond
                                   (= :murmur/admitted rel) (update acc :named assoc (first gkey) (edn/read-string (:state-text e)))
                                   ;; no definition keeps it, and one declared again later must not find it (`superseded-noted`)
                                   (undeclared? rel) (update acc :dropped conj [rel gkey])
                                   ;; kept, it would count toward no :max-groups until its key came back
                                   (and (unmaintained? rel) (away? probe e)) (update acc :dropped conj [rel gkey])
                                   ;; a key :stale at the cut is recomputed, though a relation new here
                                   ;; has its groups stay resident now
                                   (and (stale? e) (away? probe e) (contains? (:stale meta) owner))
                                   (update acc :outdated conj [rel owner])
                                   (eager-entry? vocab probe cold lets-go? e) (update acc :eager conj e)
                                   (stale? e) (update acc :outdated conj [rel owner])
                                   :else acc))
                               {:eager [] :named {} :outdated #{} :dropped #{}})
        moved? #(not= (get-in meta [:hashes %]) (get-in vocab [:hashes %]))
        ;; a relation the cut did not maintain has no group there for a key that is away
        unfilled? #(and (seq (:evicted probe)) (contains? maintained %) (not (contains? (:maintained meta) %)))
        changed (filter #(or (moved? %) (unfilled? %)) (:order vocab))
        settled (if (:resident? meta) (remove #(recomputable-by-key? vocab %) changed) changed)
        ;; every one of them is rebuilt, pending, by `settle!` — one that did not move and is
        ;; maintained only now, by a policy or a reader new here, too. Only one that must stay
        ;; resident (one computed on read need not) and itself reads a base relation no key owns,
        ;; not read at the cut, folds the log again: an unmoved one reads none such. No relation
        ;; between the two hides such a read: one another reads is maintained, and so is itself
        ;; among these
        rebuilt-rels (set changed)
        newly-read (into #{} (remove (or (:read meta) #{})) (held-bases vocab))
        pinned-reads-unheld? (fn [rel]
                               (and (contains? maintained rel)
                                    (let [{:keys [reads pass-through]} (get-in vocab [:plans rel])]
                                      (some #(and (contains? newly-read %) (not (base-owned? vocab %)))
                                            (concat (map :rel (vals reads)) pass-through)))))
        eager (remove #(contains? rebuilt-rels (:rel %)) eager)
        ;; a key with a group stored under another definition is recomputed when it comes back —
        ;; unless that relation is rebuilt at start, which does not read its stored groups
        outdated (into #{} (keep (fn [[rel owner]] (when-not (contains? rebuilt-rels rel) owner))) outdated)

        ;; a cut past the log's end is of no prefix of it, and would skip what is appended next
        reached? (fn [pos] (or (zero? pos) (= pos (:pos (first (log/read-from log (dec pos) {:limit 1}))))))
        usable? (and (:pos meta) (:maintained meta)
                     (reached? (:pos meta))
                     (not-any? moved? (:base vocab))
                     ;; which keys were derived is the admission's: a cut taken under another one
                     ;; holds another set of keys' history, so it is folded again from the log
                     (= (:admission meta) (get-in vocab [:admission :declared]))
                     ;; as is the directory the residency's: which keys it ends, and since when each is idle
                     (= (:residency meta) (get-in vocab [:residency :declared]))
                     (not-any? pinned-reads-unheld? settled)
                     (not-any? stale? eager))
        named (merge (zipmap (:admitted meta) (repeat (:pos meta))) named)
        caught-up (fn [e from]
                    (try (if-let [f (replay-to! e to named (fn [_]))]
                           {:failed f}
                           (do (swap! (:db e) update :state dissoc :admission-n :admission-rows)
                               {:ok e :from from}))
                         (catch clojure.lang.ExceptionInfo ex
                           (if-let [f (failure-of ex (get-in (value e) [:state :pos]) :engine)] {:failed f} (throw ex)))))
        start (fn [state]
                (try (engine {:log log :vocab vocab :policies policies :state state :store store :cut true})
                     (catch clojure.lang.ExceptionInfo ex
                       (if-let [f (:failure (ex-data ex))] {:failed f} (throw ex)))))]
    (if-not usable?
      (do (when (:pos meta)
            (groups/clear! store)
            (groups/write! store (admitted-entries named) [] nil))
          (let [e (start nil)]
            (if (:failed e) e (caught-up e 0))))
      (let [eager (map #(assoc % :state (held-group (edn/read-string (:state-text %)))) eager)
            {base true grps false} (group-by #(contains? (:base vocab) (:rel %)) eager)
            st {:pos (:pos meta) :moved {} :clock (:clock meta) :admission (:admission meta) :residency (:residency meta)
                ;; a key named after the cut is admitted where it was named
                :admitted (or (:admitted meta) #{}) :unread (:unread meta)
                :dir dir :evicted (:evicted probe)
                :away-from (.incrementAndGet ^java.util.concurrent.atomic.AtomicLong evictions)
                ;; a group pinned though cold: its tier's row stays in the store with its owner
                :cold-away (reduce (fn [m {:keys [rel gkey]}]
                                     (let [tier (get-in vocab [:plans rel :tier])
                                           [owner :as owned] (owner-of vocab probe rel gkey)]
                                       (cond-> m (and owned (contains? cold [tier gkey]))
                                               (update owner (fnil conj #{}) [tier gkey]))))
                                   {} grps)
                ;; a key away is :stale — recomputed from the log, not restored, when it comes back —
                ;; as it was at the cut; the away owners of a relation rebuilt key by key are :stale'd
                ;; by `rebuilt`, once what reads keys away from the store has been computed
                :stale (into (or (:stale meta) #{}) outdated)
                :base (reduce (fn [m {:keys [rel state]}] (if (seq state) (update m rel merge state) m)) {} base)
                :rels (reduce (fn [m {:keys [rel gkey state]}] (assoc-in m [rel gkey] state)) {} grps)
                ;; a relation rebuilt at start is not held yet: the engine computes it whole
                :maintained (apply disj (set (:maintained meta)) rebuilt-rels)
                ;; the rows of a base relation read now and not at the cut are read from the log as the
                ;; engine starts, keys away staying away (`rebuilt`)
                :read (or (:read meta) #{})
                :dirty dropped}
            ;; R5 item 5: the engine answers as soon as the cut is restored; the moved relations
            ;; are rebuilt, and the log after the cut caught up, by whoever takes the lock next
            ;; (`settle!`), reads of them waiting for it
            st (cond-> st
                 (seq rebuilt-rels) (assoc :pending {:rels rebuilt-rels :to to :named named
                                                     ;; the state rebuilt at the cut, for whoever still
                                                     ;; holds a value from before (`settled-value`)
                                                     :settled (atom nil)}))
            e (start st)]
        (cond
          (:failed e) e
          (seq rebuilt-rels) {:ok e :from (:pos meta)}
          :else (caught-up e (:pos meta)))))))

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
   replayed. What was posted while it was halted is left to `step!`: the keys a read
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
        add (fn [m [k :as owned] n] (if owned (update-in m [k :bytes] (fnil + 0) n) m))
        m (reduce-kv (fn [m rel gs]
                       (if (owner-index vocab rel)
                         (reduce-kv (fn [m gkey g] (add m (owner-of vocab state rel gkey) (charge (dissoc g :trace)))) m gs)
                         m))
                     {} (:rels state))
        m (reduce (fn [m rel]
                    (if (base-owned? vocab rel)
                      (reduce-kv (fn [m k row] (add m [(first k)] (charge row))) m (get-in state [:base rel]))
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
   reflect come from one value however the engine steps meanwhile. Its metadata names the engine,
   which a reader handed the value alone restores evicted keys through (`fold-accumulator`)."
  [{:keys [db] :as engine}]
  (let [v @db]
    (if (identical? db (:db (::engine (meta v))))
      v
      (swap! db vary-meta assoc ::engine (select-keys engine [:log :lock :db :store])))))

(declare read-value unavailable settled-value await-catch-up!)

(defn ^{:malli/schema [:=> [:cat :map :keyword :any] :any]}
  fold-accumulator
  "The accumulator of the fold `rel`'s group `gkey` at the engine value `v` (`value`): what its
   :add and :retract calls built from the rows that reached the group — nil where the group holds
   no row, or `rel` is not a maintained fold (and where the accumulator is itself nil). For a host
   that reads a group whole, where extracting it as rows would cost its size at every step. A group
   whose key is evicted is made resident first, as a read naming the key does (`read-value`); where
   that fails, or the engine is halted — whichever value is handed, resident group or not — throws
   ex-info carrying the `:failure`. A key not read yet is not admitted by it: its group holds no row.
   A fold pending a restart's rebuild is settled first, as a read of it is, and answers at `v`'s
   position (`settled-value`); a rebuild that fails throws as above."
  [v rel gkey]
  (let [{:keys [vocab state]} v
        gkey (log/admitted gkey)
        engine (::engine (meta v))
        refuse (fn [f] (throw (ex-info (:why f) {:failure f})))
        refuse-halted (fn [] (when (or (:halted state) (and engine (halted? engine)))
                               (refuse (:failed (unavailable state rel)))))]
    (await-catch-up! engine state rel)
    (refuse-halted)
    (if (contains? (set (get-in state [:pending :rels])) rel)
      (let [{settled :ok f :failed} (settled-value engine v)]
        (if f (refuse f) (fold-accumulator settled rel gkey)))
    (when (and (= :fold (get-in vocab [:plans rel :kind])) (contains? (:maintained state) rel))
      (let [[k :as owned] (owner-of vocab state rel gkey)
            v (if-not (and owned (contains? (:evicted state) k))
                v
                (locking (:lock engine)
                  ;; halted while this waited for the lock
                  (refuse-halted)
                  (try (made-resident engine v [k])
                       (catch clojure.lang.ExceptionInfo e
                         (if-let [f (failure-of e (:pos state) rel)] (refuse f) (throw e))))))]
        (get-in v [:state :rels rel gkey :acc]))))))

(defn- take-admitted!
  "What admitting keys outside a step changed since the last one, as one delta per relation
   (`made-resident`), no longer noted in the engine's state."
  [{:keys [db]}]
  (let [rows (get-in @db [:state :admission-rows])]
    (swap! db update :state dissoc :admission-rows)
    (reduce (fn [acc [rel deltas]] (reduce #(composed %1 {rel %2}) acc deltas)) {} rows)))

(defn- run-pending!
  "`settle!`, under the engine's lock: answers nil where nothing is pending, else `{:applied [out …]}`
   — what each position the catch-up applied emitted, as a step answers it, what keys admitted on
   the way changed being part of it — with the Failure beside it under :failed. `told?` says the
   caller answers those as steps, so each position is one, and one that fails leaves the engine
   before it; otherwise the catch-up is a cold start's (`replay-to!`), and each relation they changed is counted under
   :admission-n, as one keys admitted outside a step changed is, so a subscriber whose view is of
   the cut is owed its rows anew."
  [{:keys [db] :as engine} told?]
  (when (and (not *settling*) (get-in @db [:state :pending]))
    (binding [*settling* true]
      (let [{counted :admission-n noted :admission-rows} (:state @db)
            ;; changed by keys admitted before the first position caught up over, then the positions
            early (volatile! {})
            applied (volatile! [])
            note (fn [out]
                   (if out
                     (do (vswap! applied conj (update out :deltas #(composed @early %)))
                         (vreset! early {}))
                     (let [delta (take-admitted! engine)]
                       (if (seq @applied)
                         (vswap! applied #(conj (pop %) (update (peek %) :deltas composed delta)))
                         (vswap! early composed delta)))))
            _ (swap! db update :state dissoc :admission-rows)
            failed
            (loop []
              (let [{:keys [vocab policies state] :as v} @db
                    {:keys [rels to named settled]} (:pending state)
                    r (rebuilt vocab policies
                               (cond-> (assoc (dissoc state :pending) :log (:log engine))
                                 (:store engine) (assoc :store (:store engine)))
                               (apply dissoc (:hashes vocab) rels))]
                (cond
                  (:admit r) (do (made-resident engine v (vec (:admit r))) (recur))
                  (:failed r) (:failed r)
                  :else
                  (let [st (update (:ok r) :dirty (fnil into #{})
                                   (for [rel rels gkey (keys (get-in (:ok r) [:rels rel]))] [rel gkey]))]
                    (when settled (reset! settled st))
                    ;; the positions caught up over are published one by one: a read of a moved
                    ;; relation waits for the last of them (`:catching-up`), as it did for the rebuild
                    (swap! db assoc :state (assoc st :catching-up (set rels)))
                    (try
                      (note nil)
                      (replay-to! engine to named note told?)
                      (finally (swap! db update :state dissoc :catching-up)))))))
            _ (note nil)
            untold (cond-> [@early] (not told?) (into (map :deltas) @applied))
            rows (reduce (fn [m deltas] (reduce-kv (fn [m rel d] (cond-> m (seq d) (update rel (fnil conj []) d))) m deltas))
                         {} untold)]
        (swap! db update :state
               #(assoc % :admission-n (reduce (fn [n rel] (update n rel (fnil inc 0))) (or counted {}) (keys rows))
                         :admission-rows (merge-with into (or noted {}) rows)))
        (cond-> {:applied @applied} failed (assoc :failed failed))))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  settle!
  "Run the engine's pending work, once, holding its lock: a restart's rebuild of the relations whose
   definition moved (`from-store`), then the catch-up over the log after the cut. Whoever takes the
   lock next runs it — the host's derivation thread, by a step or a flush, or a read of a pending
   relation — and everyone else waits on the lock until the catch-up is done too: a read of a pending
   relation never answers from its old definition, nor from a position caught up over, and one of any other relation answers at the cut meanwhile. A key the
   rebuild reads that is not read yet is made resident and the rebuild run again; a key away stays away. Answers nil, or the failure: of the rebuild, which then stays pending for
   whoever comes next, or of the catch-up, which leaves the engine at the position before it."
  [engine]
  (let [{:keys [pending catching-up]} (:state @(:db engine))]
    (when (and (not *settling*) (or pending catching-up))
      (locking (:lock engine)
        (:failed (run-pending! engine false))))))

(defn- moved-relation?
  "Whether `rel` is one a restart's pending work recomputes, that work not done yet in `state`: the
   rebuild is still owed, or the catch-up after it was still running when `state` was taken."
  [state rel]
  (or (contains? (set (get-in state [:pending :rels])) rel)
      (contains? (or (:catching-up state) #{}) rel)))

(defn- await-catch-up!
  "Where the engine value's `state` was taken during a restart's catch-up, wait for that catch-up to
   end before reading the moved relation `rel` from it: it runs under the engine's lock."
  [engine state rel]
  (when (and engine (contains? (or (:catching-up state) #{}) rel))
    (locking (:lock engine) nil)))

(defn- settled-value
  "The engine value `v`, taken while a restart's rebuild was pending, with that rebuild done:
   `{:ok v'}` at `v`'s position, however far the catch-up took the engine, or `{:failed f}`."
  [engine {{:keys [pos pending]} :state :as v}]
  (let [f (settle! engine)
        rebuilt-state (some-> (:settled pending) deref)
        now (value engine)]
    (cond
      rebuilt-state {:ok (assoc v :state rebuilt-state)}
      f {:failed f}
      ;; a halt dropped the rebuild `v` waited for
      (or (:halted (:state now)) (= pos (get-in now [:state :pos]))) {:ok now}
      :else {:failed {:pos pos :rel :engine :rule :unavailable
                      :why "the engine was halted before the rebuild this value waits for ran; read its value now"}})))

(defn ^{:malli/schema [:=> [:cat :any [:sequential :any]] :nil]}
  admit!
  "Start reading the keys `ks` of the vocabulary's admission attribute — a reading that newly reads
   them, or a read naming them: each not admitted yet is recomputed from the log
   (`admitted-value`). A vocabulary declaring no admission reads every key already. A halted engine
   derives nothing: it notes the keys in its store, and reads them once restarted."
  [engine ks]
  (settle! engine)
  (locking (:lock engine)
    (let [v @(:db engine)
          new (filter #(or (not (admitted-key? (:vocab v) (:state v) %)) (contains? (:evicted (:state v)) %)) (as-held ks))]
      (when (seq new)
        (if (:halted (:state v))
          ;; the halted state holds no key: one the store has already keeps the position it was named at
          (when-let [g (:store engine)]
            (let [noted (into #{} (map (comp first :gkey)) (groups/of-rel g :murmur/admitted))]
              (groups/write! g (vec (admitted-entries (for [k new :when (not (contains? noted k))] [k (get-in v [:state :pos])])))
                             [] nil)))
          (made-resident engine v new)))))
  nil)

(defn- stored-rows
  "The rows of `rel` the evicted keys of the engine value `v` hold in the engine's store: each
   evicted group's output not held in memory, a base relation's rows, a pass-through union's
   inputs'. A group computed under another definition, or written at a later position than `v`'s,
   is never read (`read-value` has its key recomputed first)."
  [engine {:keys [vocab state]} rel]
  (let [g (:store engine)
        base-rows (fn [r] (for [{:keys [gkey] stored :state :as entry} (when (held-base? vocab r) (groups/of-rel g r))
                                :when (and (away? state entry) (= :murmur/base (peek gkey)))
                                kv stored]
                            kv))]
    (cond
      (contains? (:base vocab) rel) (base-rows rel)
      (get-in vocab [:plans rel :pass-through]) (mapcat base-rows (get-in vocab [:plans rel :pass-through]))
      :else (let [held (get-in state [:rels rel])]
              (for [{:keys [gkey defkey] stored :state :as entry} (groups/of-rel g rel)
                    :when (and (away? state entry) (= defkey (get-in vocab [:hashes rel])))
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
   (if-let [f (when (moved-relation? (:state (value engine)) rel) (settle! engine))]
     ;; a relation pending a restart's rebuild is read once it ran, at the position that caught up to
     {:failed f}
   (if (and (:store engine) (seq (get-in (value engine) [:state :evicted])))
     ;; the value read at is the one the store goes with
     (locking (:lock engine) (read-value engine (value engine) rel where))
     (read-value engine (value engine) rel where)))))

(defn- computed-without-evicted?
  "Whether computing the groups of the unmaintained relation `rel` that a read of its slice `where`
   needs could miss rows of evicted keys without asking for them: the groups are to be found from the
   slices in memory though the read does not name each one's owner, or one reads a slice that names no
   key (`admit-check`) of a relation whose rows leave memory with theirs."
  [vocab rel where]
  (let [attr (get-in vocab [:admission :attr])
        {:keys [group reads]} (get-in vocab [:plans rel])
        reads (vals reads)]
    (boolean
     (or (some (fn [{in :rel :keys [by]}] (and (not-any? #{attr} by) (evictable? vocab in))) reads)
         (not (or (covered-gkey group where)
                  (and (contains? where attr) (some #{attr} group)
                       (every? (fn [{:keys [by on broadcast]}] (or broadcast (some #{[attr attr]} (map vector by on))))
                               reads))))))))

(defn- not-resident
  "The keys a read of `rel`'s slice `where` at the engine value `v` needs resident that are not: the
   one the slice names by the admission attribute; every evicted key, where the read computes groups
   of a relation not maintained from slices that lack their rows (`computed-without-evicted?`); or —
   for any other read naming none — every evicted key whose stored groups another definition computed,
   its stored base rows being as old."
  [{:keys [vocab state]} rel where]
  (when-let [attr (get-in vocab [:admission :attr])]
    (let [k (get where attr) evicted (:evicted state)]
      (cond
        (and (contains? where attr) (or (contains? evicted k) (not (admitted-key? vocab state k)))) [k]
        (and (seq evicted) (contains? (:plans vocab) rel) (not (contains? (:maintained state) rel))
             (computed-without-evicted? vocab rel where))
        (seq evicted)
        (not (contains? where attr)) (seq (:stale state))))))

(defn- reads-store?
  "Whether a read of `rel`'s slice `where` at the engine value `v` is answered from the store too:
   keys are evicted, and the slice neither names one — every row an evicted key holds names it —
   nor is one group, which no key then owns."
  [engine {:keys [vocab state]} rel where]
  (boolean (and (:store engine) (seq (:evicted state))
                (not (contains? where (get-in vocab [:admission :attr])))
                (let [{:keys [group pass-through]} (get-in vocab [:plans rel])]
                  (or (nil? group) pass-through (not (covered-gkey group where)))))))

(defn- unavailable [state rel]
  {:failed {:pos (:pos state) :rel rel :rule :unavailable
            :why "the engine is halted; it answers nothing until restarted"}})

(defn- read-at
  "`read-value`, the store not moving on meanwhile when `v` has keys in it."
  [engine v rel where]
  (let [{:keys [vocab policies state]} v
        asked where
        where (log/admitted where)
        pos (:pos state)
        plan (get-in vocab [:plans rel])
        or-failed (fn [f] (try (f)
                               (catch clojure.lang.ExceptionInfo e
                                 (if-let [f (failure-of e pos rel)] {:failed f} (throw e)))))
        then-read (fn [f] (let [r (or-failed f)] (if (:failed r) r (read-at engine r rel where))))
        from-store? (and (map? where) (reads-store? engine v rel where))
        now (:state @(:db engine))]
    (cond
      ;; a halted engine answers no read, whichever value it is handed
      (or (:halted state) (:halted now)) (unavailable state rel)
      (not (map? where))
      {:failed {:pos pos :rel rel :rule :shape
                :why (str "the slice " (pr-str asked) " is not a map of attributes to plain values")}}
      (not-resident v rel where)
      (then-read #(made-resident engine v (not-resident v rel where)))
      ;; keys the store holds at a later position than `v`'s are recomputed at `v`'s, for this read
      (and from-store? (moved-on now state))
      (then-read #(first (admitted-value engine v (moved-on now state))))
      (contains? (:base vocab) rel)
      {:ok (where-rows (cond-> (get-in state [:base rel] {})
                         from-store? (into (stored-rows engine v rel)))
                       where)}
      (nil? plan) {:failed {:pos pos :rel rel :rule :unknown-relation :why (str "no relation " rel " is declared")}}
      (contains? (:maintained state) rel)
      {:ok (where-rows (if-let [gkey (and (not (:pass-through plan)) (covered-gkey (:group plan) where))]
                         (get-in state [:rels rel gkey :out] {})
                         (cond-> (rows-of vocab state rel)
                           ;; an evicted key's rows are still the relation's: read from the store —
                           ;; a group's output, or for a pass-through union its inputs' base rows
                           from-store? (into (stored-rows engine v rel))))
                       where)}
      :else
      (try
        (let [gkeys (if-let [gkey (covered-gkey (:group plan) where)] [gkey] (group-keys state plan))
              [groups computed] (lazy-groups vocab state rel plan gkeys)]
          (when (= :lazy (policy-of policies rel))
            (swap! (:db engine)
                   (fn [v]
                     ;; a read begun before a halt keeps nothing: a halted engine holds no group
                     ;; nor does one an admission came after: it read the keys at this position as
                     ;; they were before history was applied to them
                     (if (and (not (:halted (:state v))) (= pos (get-in v [:state :pos]))
                              (identical? vocab (:vocab v)) (identical? policies (:policies v))
                              (identical? (:admitted state) (get-in v [:state :admitted]))
                              (identical? (:unread state) (get-in v [:state :unread]))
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
            (then-read #(made-resident engine v ks))
            (if-let [f (failure-of e pos rel)] {:failed f} (throw e))))))))

(defn ^{:malli/schema [:=> [:cat :any :map :keyword :map] ReadResult]}
  read-value
  "`read-rel` at the engine value `v` (`value`), its rows those of `v`'s position, however far the
   engine and its store have moved on since: an evicted key's rows are read from the store while it
   holds them as `v` left them, and recomputed from the log at `v`'s position otherwise. The :lazy
   groups it computes are kept only while the engine still holds `v`'s position, vocabulary,
   policies and admitted keys, and still does not maintain `rel`; a key the read made resident stays so whatever the
   engine holds by then. A halted engine answers no read, :unavailable until it restarts."
  [engine v rel where]
  (await-catch-up! engine (:state v) rel)
  (if (contains? (set (get-in v [:state :pending :rels])) rel)
    ;; a relation pending a restart's rebuild answers from its new definition only (`settle!`), and
    ;; at `v`'s position, though settling caught the engine up past it
    (let [{settled :ok :as r} (settled-value engine v)]
      (if settled (read-value engine settled rel where) r))
  (if (and (:store engine) (seq (get-in v [:state :evicted])))
    (locking (:lock engine) (read-at engine v rel where))
    (read-at engine v rel where))))

(defn- with-input-slices
  "State `state` holding, for the pass-through union `plan`, the slice each of its reads takes at
   the row key `gkey`: a union whose rows are its inputs' own has them indexed for no step, and is
   keyed as they are, so each slice is the one row the input holds there, or none."
  [state {:keys [group reads]} gkey]
  (let [gm (zipmap group gkey)]
    (reduce (fn [st {:keys [rel by on]}]
              (if-let [[k row] (find (get-in st [:base rel]) gkey)]
                (assoc-in st [:idx [rel by] (mapv gm on)] {k row})
                st))
            state (vals reads))))

(defn- explain-support
  "What explain needs of an engine, handed to it as capabilities so the trace module never reaches
   the engine's state itself: pin the engine's value now, locate a row's group in a pinned value,
   and re-run one group of it with its reads recorded — both at the one pinned position. Locating
   a row of a relation pending a restart's rebuild settles the engine (`settle!`) and reads the
   value that left, which the group key located carries as metadata: the group is re-run over it."
  [engine]
  {:pin (fn [] (value engine))
   :locate (fn [v rel k]
             (let [pending? (contains? (set (get-in v [:state :pending :rels])) rel)
                   failed (when pending? (settle! engine))
                   {:keys [vocab state] :as v} (if pending? (value engine) v)
                   k (log/admitted k)
                   {:keys [group key] :as plan} (get-in vocab [:plans rel])]
               (cond
                 failed {:failed failed}
                 (or (nil? plan) (not (and (vector? k) (= (count k) (count key)))))
                 {:failed {:pos (:pos state) :rel rel :rule :unknown-relation
                           :why (str rel " is not a derived relation keyed by " (pr-str k))}}
                 :else
                 (let [gm (select-keys (zipmap key k) group)
                       r (read-value engine v rel gm)]
                   (cond
                     (:failed r) r
                     (not (contains? (:ok r) k)) {:absent k}
                     :else {:gkey (with-meta (mapv gm group) {::read-at v}) :key k :row (get (:ok r) k)})))))
   :rerun (fn rerun [v rel gkey record]
            (let [{:keys [vocab state] :as v} (::read-at (meta gkey) v)
                  plan (get-in vocab [:plans rel])
                  state (cond-> state (:pass-through plan) (with-input-slices plan gkey))]
              (try
                ;; locked: the store the evicted keys' rows are read from does not move on meanwhile
                (locking (:lock engine)
                  (if (halted? engine)
                    (unavailable state rel)
                    (binding [*away-slice* (away-slices engine v)]
                      {:ok (:out (:group (compute-group vocab state rel plan gkey record))) :pos (:pos state)})))
                (catch clojure.lang.ExceptionInfo e
                  (if-let [ks (:murmur/admit (ex-data e))]
                    (rerun (made-resident engine v ks) rel (with-meta gkey nil) record)
                    (if-let [f (failure-of e (:pos state) rel)] {:failed f} (throw e)))))))})
