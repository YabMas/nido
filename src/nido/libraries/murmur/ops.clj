(ns nido.libraries.murmur.ops
  "Keyed relational operators across groups: :select, :union, :join, :anti-join and :group-by.

   HIDES how each operator is maintained from its inputs' deltas. An operator is declared as data;
   `plan` answers what the engine maintains for it, in the one shape every derived relation has —
   the attributes that group its rows, the keyed slices each group reads, and either a derivation
   over those slices or a fold over the one slice it reads:

   - :select  groups by its input's key, so a group is one input row; it is kept only while the
     predicate holds of that row — a refused row holds no group (`:drop-empty`);
   - :union   groups by the output key, reading each input's rows at that key — two inputs
     holding one key is a failure, never a choice between them. A union of base relations alone is
     PASS-THROUGH (`:pass-through`, marked by the vocabulary): it holds no group, its rows are its
     inputs', and the engine passes their deltas on as its own;
   - :join    groups by the join attributes of its left side, reading both sides' rows at those
     values. The per-key indexes a join needs are the slices themselves: the engine keeps every
     relation's rows indexed by the attributes some reader slices it by;
   - :anti-join groups as :join does and answers the left side's rows at those values when the
     right side holds none there: a row of the right arriving retracts them, its last row leaving
     asserts them again. Its rows are the left's, keyed by the left's key unless it declares one;
   - :group-by groups by its :by attributes and folds :count and [:sum attr] aggregates, each
     kept in an exact accumulator and so retracted as exactly as it is added — a float sum too,
     whose rounding subtraction would not undo — and a retraction costs what an assertion does.
     It is keyed by its group, so its one output row is extracted at the group key alone.

   Every operator's slices are bounded by construction or by declaration: a select's and a union's
   slices are key lookups; a join side is either sliced by its own key or declares a bound; a
   group-by is a fold.")

(defn- fail! [rule why]
  (throw (ex-info why {:murmur/rule rule})))

(defn- key-of [relations rel] (get-in relations [rel :key]))

(defn- select-plan [rel {:keys [from where]} relations]
  (let [k (key-of relations from)
        pred (requiring-resolve where)]
    {:group k :key k
     :reads {:from {:rel from :by k :on k :bounded 1}}
     :compute (fn [_ {rows :from}] (filter pred (vals rows)))
     ;; a row the predicate refuses holds no group: one is kept only while it answers a row
     :drop-empty true
     :rel rel}))

(defn- union-plan [rel rels {k :key} relations]
  (when-not (and (vector? rels) (seq rels) (every? keyword? rels) (apply distinct? rels))
    (fail! :shape "a :union names a vector of distinct relations"))
  (doseq [r rels]
    (when-not (= (set k) (set (key-of relations r)))
      (fail! :unbounded-slice (str "the union " rel " slices " r " by " k ", which is not its key"))))
  {:group k :key k
   :reads (into {} (map (fn [r] [r {:rel r :by k :on k :bounded 1}])) rels)
   :compute (fn [_ inputs]
              (let [rows (mapcat vals (vals inputs))]
                (when (< 1 (count rows))
                  (fail! :duplicate-key (str "two inputs of the union " rel " hold a row at one key")))
                rows))
   :inputs rels
   :rel rel})

(defn- join-reads
  "The two slices a join of either kind reads, grouped by its left side's :on attributes: each
   side sliced by its own :on attributes, bounded by 1 where those are its key and by its declared
   :bounded otherwise. `what` names the operator in a refusal."
  [what rel {:keys [left right on bounded]} relations]
  (when-not (and (vector? on) (seq on) (every? #(and (vector? %) (= 2 (count %))) on))
    (fail! :shape (str "the " what " " rel "'s :on is a vector of [left-attr right-attr] pairs")))
  (let [l-attrs (mapv first on)
        r-attrs (mapv second on)
        side (fn [side-rel attrs n]
               (cond
                 (= (set attrs) (set (key-of relations side-rel))) 1
                 (pos-int? n) n
                 :else (fail! :unbounded-slice
                              (str "the " what " " rel " slices " side-rel " by " attrs
                                   ", neither its key nor a declared :bounded"))))
        lb (side left l-attrs (:left bounded))
        rb (side right r-attrs (:right bounded))]
    {:group l-attrs
     :reads {:left {:rel left :by l-attrs :on l-attrs :bounded lb}
             :right {:rel right :by r-attrs :on l-attrs :bounded rb}}}))

(defn- join-plan [rel decl {k :key} relations]
  (assoc (join-reads "join" rel decl relations)
         :key k
         :compute (fn [_ {ls :left rs :right}]
                    (for [l (vals ls) r (vals rs)] (merge r l)))
         :rel rel))

(defn- anti-join-plan
  "The left side's rows at the join values where the right side holds none, keyed by the :key
   declared, else by the left's key; either must hold every left :on attribute, since the group is
   those attributes. A declared :key must also hold every attribute of the left's key, or two left
   rows could meet at one output key, and only attributes the left's rows hold, or rows would be
   kept under nil keys — which the vocabulary checks, since it knows the sides' attributes and this
   plan does not."
  [rel {:keys [left] :as decl} {k :key} relations]
  (assoc (join-reads "anti-join" rel decl relations)
         :key (or k (key-of relations left))
         :compute (fn [_ {ls :left rs :right}] (if (seq rs) [] (vals ls)))
         :rel rel))

(defn- sum-step
  "A [:sum attr] accumulator with the number `x` added (`sign` 1) or retracted (-1). Every
   accumulator field is exact, so a retraction undoes its addition whatever was added between —
   float addition rounds, and subtracting a float does not undo adding it. A finite number is kept
   as the exact rational it is, with a count of the floats and of the decimals among them, which
   say the sum's type, and integers are summed without overflow, so no intermediate total fails
   where the total over the rows that remain would not; a NaN or an infinity is counted apart,
   since no finite sum holds it."
  [acc sign x]
  (let [bump (fn [acc k] (update acc k (fnil + 0) sign))]
    (cond
      (not (number? x))
      (throw (ex-info (str "a [:sum] reads " (pr-str x) ", not a number") {:murmur/rule :shape}))
      (float? x)
      (let [d (double x)]
        (cond
          (Double/isNaN d)                (bump acc :nan)
          (= d Double/POSITIVE_INFINITY)  (bump acc :pos-inf)
          (= d Double/NEGATIVE_INFINITY)  (bump acc :neg-inf)
          :else (-> (bump acc :floats)
                    (update :exact (fnil +' 0) (*' sign (rationalize (java.math.BigDecimal. d)))))))
      (decimal? x) (-> (bump acc :decimals) (update :exact (fnil +' 0) (*' sign (rationalize x))))
      :else        (update acc :exact (fnil +' 0) (*' sign x)))))

(defn- sum-value
  "What a [:sum attr] accumulator answers: a float when any float was summed, a decimal when any
   decimal was, otherwise the exact integer or ratio — the type Clojure's own `+` gives them."
  [{:keys [exact floats decimals nan pos-inf neg-inf] :or {exact 0 floats 0 decimals 0 nan 0 pos-inf 0 neg-inf 0}}]
  (cond
    (or (pos? nan) (and (pos? pos-inf) (pos? neg-inf))) ##NaN
    (pos? pos-inf) ##Inf
    (pos? neg-inf) ##-Inf
    (pos? floats)  (double exact)
    (pos? decimals) (bigdec exact)
    :else exact))

(defn- agg-step
  "The fold's accumulator with `row` added (`sign` 1) or retracted (-1). The declared aggregates
   are kept under :aggs, apart from the fold's own :n, so no name a declaration picks can
   reach them; each is an exact accumulator, so a retraction undoes its addition."
  [sign aggs row]
  (fn [acc]
    (update acc :aggs
            #(reduce-kv (fn [m out spec]
                          (cond
                            (= spec :count) (update m out (fnil + 0) sign)
                            (and (vector? spec) (= :sum (first spec)))
                            (update m out sum-step sign (or (get row (second spec)) 0))
                            :else m))
                        % aggs))))

(defn- agg-values
  "The aggregates' values from their accumulators."
  [aggs accs]
  (into {} (map (fn [[out spec]]
                  [out (if (= spec :count) (get accs out 0) (sum-value (get accs out)))]))
        aggs))

(defn- group-by-plan [rel {:keys [from by agg]} relations]
  (when-not (and (vector? by) (seq by)) (fail! :shape (str "the group-by " rel "'s :by is a vector of attributes")))
  (when-not (and (map? agg)
                 (every? #(or (= :count %) (and (vector? %) (= :sum (first %)) (keyword? (second %))))
                         (vals agg)))
    (fail! :shape (str "the group-by " rel "'s :agg maps names to :count or [:sum attr]")))
  (when-let [clash (seq (filter (set by) (keys agg)))]
    (fail! :shape (str "the group-by " rel "'s :agg names " (vec clash) ", which its :by attributes already name")))
  {:group by :key by
   :reads {:from {:rel from :by by :on by}}
   :fold {:init {:n 0 :aggs {}}
          :add (fn [acc row] ((agg-step 1 agg row) (update acc :n inc)))
          :retract (fn [acc row] ((agg-step -1 agg row) (update acc :n dec)))
          ;; The :by attributes come from the group key — every one of them, nil where the rows
          ;; grouped under it hold none — never from a row the fold happened to keep.
          :extract (fn [{:keys [n] :as acc} k]
                     (when (pos? n) (merge (zipmap by k) (agg-values agg (:aggs acc)))))}
   :input-key (key-of relations from)
   :rel rel})

(def ^:private op-kinds [:select :union :join :anti-join :group-by])

(defn ^{:malli/schema [:=> [:cat :keyword :map :map] :map]}
  plan
  "What the engine maintains for the derived relation `rel` declared by the operator in `decl`,
   given every declared relation by name: `{:group attrs :key attrs :reads {name slice}}` with a
   `:compute` derivation over a group's slices or a `:fold`. Throws ex-info carrying
   `:murmur/rule` when the operator is malformed or a slice it needs is unbounded."
  [rel decl relations]
  (let [[kind & more] (filter #(contains? decl %) op-kinds)]
    (when more (fail! :shape (str rel " declares more than one operator")))
    (case kind
      :select   (select-plan rel (:select decl) relations)
      :union    (union-plan rel (:union decl) decl relations)
      :join     (join-plan rel (:join decl) decl relations)
      :anti-join (anti-join-plan rel (:anti-join decl) decl relations)
      :group-by (group-by-plan rel (:group-by decl) relations)
      nil)))
