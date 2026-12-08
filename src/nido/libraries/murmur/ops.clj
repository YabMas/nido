(ns nido.libraries.murmur.ops
  "Keyed relational operators across groups: :select, :union, :join and :group-by.

   HIDES how each operator is maintained from its inputs' deltas. An operator is declared as data;
   `plan` answers what the engine maintains for it, in the one shape every derived relation has —
   the attributes that group its rows, the keyed slices each group reads, and either a derivation
   over those slices or a fold over the one slice it reads:

   - :select  groups by its input's key, so a group is one input row, kept when the predicate
     holds of it;
   - :union   groups by the output key, reading each input's rows at that key — two inputs
     holding one key is a failure, never a choice between them;
   - :join    groups by the join attributes of its left side, reading both sides' rows at those
     values. The per-key indexes a join needs are the slices themselves: the engine keeps every
     relation's rows indexed by the attributes some reader slices it by;
   - :group-by groups by its :by attributes and folds :count and [:sum attr] aggregates, each
     retracted as exactly as it is added, so a retraction costs what an assertion does.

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
   :rel rel})

(defn- join-plan [rel {:keys [left right on bounded]} {k :key} relations]
  (when-not (and (vector? on) (seq on) (every? #(and (vector? %) (= 2 (count %))) on))
    (fail! :shape (str "the join " rel "'s :on is a vector of [left-attr right-attr] pairs")))
  (let [l-attrs (mapv first on)
        r-attrs (mapv second on)
        side (fn [side-rel attrs n]
               (cond
                 (= (set attrs) (set (key-of relations side-rel))) 1
                 (pos-int? n) n
                 :else (fail! :unbounded-slice
                              (str "the join " rel " slices " side-rel " by " attrs
                                   ", neither its key nor a declared :bounded"))))
        lb (side left l-attrs (:left bounded))
        rb (side right r-attrs (:right bounded))]
    {:group l-attrs :key k
     :reads {:left {:rel left :by l-attrs :on l-attrs :bounded lb}
             :right {:rel right :by r-attrs :on l-attrs :bounded rb}}
     :compute (fn [_ {ls :left rs :right}]
                (for [l (vals ls) r (vals rs)] (merge r l)))
     :rel rel}))

(defn- agg-step
  "The fold's accumulator with `row` added (`sign` 1) or retracted (-1). The declared aggregates
   are kept under :aggs, apart from the fold's own :n and :by, so no name a declaration picks can
   reach them."
  [sign aggs row]
  (fn [acc]
    (update acc :aggs
            #(reduce-kv (fn [m out spec]
                          (cond
                            (= spec :count) (update m out (fnil + 0) sign)
                            (and (vector? spec) (= :sum (first spec)))
                            (update m out (fnil + 0) (* sign (or (get row (second spec)) 0)))
                            :else m))
                        % aggs))))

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
          :add (fn [acc row] ((agg-step 1 agg row) (-> acc (update :n inc) (assoc :by (select-keys row by)))))
          :retract (fn [acc row] ((agg-step -1 agg row) (update acc :n dec)))
          :extract (fn [{:keys [n] :as acc}]
                     (when (pos? n) [(merge (:by acc) (:aggs acc))]))}
   :input-key (key-of relations from)
   :rel rel})

(def ^:private op-kinds [:select :union :join :group-by])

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
      :group-by (group-by-plan rel (:group-by decl) relations)
      nil)))
