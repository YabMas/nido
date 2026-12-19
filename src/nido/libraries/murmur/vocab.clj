(ns nido.libraries.murmur.vocab
  "The vocabulary: base and derived relations, declared as data and checked once.

   HIDES how a declaration is validated, how every relation's definition hash is computed, how the
   DAG of relations is ordered into heights, and how a relation's tier is read. Every refusal a
   definition can earn is raised here, at definition time, naming the relation.

   A declaration:

       {:path-resolver ns/sym                                       ; optional, see `resolve-paths`
        :code    {ns-sym code-key}     ; optional: each namespace's code key, a string (below)
        :base    {rel {:key [attr …] :attrs {attr type} :append-only bool}}
        :admission {:attr attr :admits fq-symbol}   ; optional: which keys are derived (below)
        :residency {:ends fq-symbol :clock fq-symbol :idle-ms n}   ; optional: when keys leave memory
        :derived {rel {:group [attr …] :key [attr …]
                       :reads {name {:rel r :by [attr …] :on [attr …] :bounded n :broadcast bool}}
                       :paths [attr …]                                ; optional: attrs holding paths
                       ;; then exactly one of
                       :fn ns/sym  :version v  :tier rel            ; a group function
                       :fold {:init v :add ns/sym :retract ns/sym
                              :touches ns/sym :extract ns/sym
                              :needs-rows bool :order ns/sym}       ; a fold
                       :select {…} | :union […] | :join {…} | :anti-join {…} | :group-by {…}}}}

   A read hands a group the rows of relation r whose :by attributes equal the group's :on
   attributes (both default to the group's). Every attribute vector — :key, :group, :by, :on —
   names each attribute once. A keyed read is :on the whole group key; a :broadcast read is :on
   part of it and is withheld from a group the relation's :tier reads as cold — a group is cold
   exactly when its tier relation holds a row in it.

   A fold's output is answered by key: (:extract acc k) is the group's row at the output key k, or
   nil, and (:touches row) the output keys a row's arrival or departure can change. A fold keyed
   by its group alone answers at most the one row at the group key and needs no :touches; one
   keyed wider must declare it. A fold with :needs-rows is handed, with each row, the group's rows
   sorted by :order; one with an :order and no :needs-rows keeps no rows and is handed them in
   that order, unique within a group — a row ordered at or before one it was handed already is
   refused — and its input must be append-only, since it cannot take back a row it no longer
   holds. A fold needs a :retract unless what it reads is append-only: an :append-only base
   relation, or a union or :select of such.

   An :admission names which keys the engine derives: a base relation keyed first by its :attr
   holds a row only for a key its :admits predicate admits, or one a read has named since — a slice
   read by that attribute, or a read whose slice names it, admits the key, and the engine
   recomputes its rows from the log. A base relation no derived relation reads holds no row under
   an admission. Without one, every key is derived and every base row held.

   A :residency, beside an admission, says when a key's groups leave memory for the engine's
   store: once its newest end fact ends it (:ends answers :end or :reopen of a base row;
   one retracted or replaced ends nothing), or once it
   has had no fact for :idle-ms of the log's clock (:clock reads a transaction's time off its
   changes). The engine evicts on `sweep!` and faults a key back in when a fact lands in it or a
   read names it.

   A relation's definition hash is the SHA-256 of its whole declaration — its :path types and :paths,
   and for a base relation holding a path the :path-resolver, among it — together with the hash of
   every relation it reads, so a changed base relation moves every hash downstream of it. Functions are
   named by qualified symbol. Without :code only the symbol is hashed, and the code behind it moves
   no hash unless the relation's :version moves with it. With :code — every namespace's code key,
   which the host computes over the source the namespace reaches — a relation's hash holds the code
   key of the namespace of every function its declaration names (its :path-resolver's too, for a
   base relation holding a path), so changed code moves the hash of every relation that names it
   and of everything downstream; a function whose namespace has no key is refused. A relation's
   :version is hashed beside them, never in their place: moving it forces a rebuild the code did
   not, and it never keeps changed code from moving the hash."
  (:require [clojure.string :as str]
            [nido.libraries.murmur.client :as client]
            [nido.libraries.murmur.ops :as ops])
  (:import (java.security MessageDigest)))

(def Vocabulary
  "A checked vocabulary: the declaration's relations, each relation's height in the DAG, and every
   relation's definition hash."
  [:map [:relations [:map-of :keyword :map]] [:heights [:map-of :keyword :int]]
   [:hashes [:map-of :keyword :string]]])

(def VocabResult
  "What checking a declaration answers: the Vocabulary, or the rule it breaks, the relation and why."
  [:or [:map {:closed true} [:ok Vocabulary]]
   [:map {:closed true} [:refused :keyword] [:rel :keyword] [:why :string]]])

(def ^:private types
  #{:string :keyword :int :number :boolean :inst :uuid :any :ref :blob :map :path})

(defn- type-ok? [t]
  (or (contains? types t)
      (and (vector? t) (= 2 (count t)) (#{:vector :set :maybe} (first t)) (type-ok? (second t)))))

(defn- refuse [rule rel why] (throw (ex-info why {:murmur/refused rule :murmur/rel rel})))

(declare path-type?)

(defn- functions-of
  "Every function the declaration `d` names, read off the places that name one: a :fn, a :fold's
   functions and a :select's :where. A symbol anywhere else — in a fold's :init, say — is data."
  [{:keys [fold select] f :fn}]
  (filter qualified-symbol?
          (concat [f (:where select)] (map #(get fold %) [:add :retract :touches :extract :order]))))

(defn- code-of
  "The code keys, by namespace, of every function the declaration `d` of `rel` names, and of the
   functions `also`, under the declaration's `code`: nil without :code."
  [rel d code also]
  (when code
    (into (sorted-map)
          (for [s (concat (functions-of d) also)
                :let [n (symbol (namespace s))]]
            [n (or (get code n)
                   (refuse :code-unkeyed rel (str rel " names " s ", whose namespace " n " has no code key")))]))))

;; ---------------------------------------------------------------------------------------------
;; Hashing

(defn- sha256 [^String s]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

;; ---------------------------------------------------------------------------------------------
;; Checks

(defn- attrs?
  "Whether `x` is a vector of attributes, each named once. Every attribute vector the log or the
   engine maps positionally onto values — a :key, a :group, a read's :by and :on — is checked by
   this, so a vector naming an attribute twice, which would place two values at one attribute and
   keep only the last, is refused wherever it is declared."
  [x]
  (and (vector? x) (every? keyword? x) (= (count x) (count (set x)))))

(defn- check-functions!
  "No anonymous function anywhere in a declaration: a function is named by a qualified symbol, so
   the declaration can be hashed and written down."
  [rel decl]
  (doseq [x (tree-seq coll? seq decl)]
    (when (fn? x)
      (refuse :anonymous-fn rel (str rel " holds an anonymous function; name it by a qualified symbol")))))

(defn- resolve-fn! [rel what sym]
  (when-not (qualified-symbol? sym)
    (refuse :unresolved-fn rel (str rel "'s " what " is " (pr-str sym) ", not a qualified symbol")))
  (let [v (try (requiring-resolve sym) (catch Exception _ nil))]
    (when-not (and v (ifn? @v))
      (refuse :unresolved-fn rel (str rel "'s " what " " sym " does not resolve to a function")))
    @v))

(defn- check-base! [rel {:keys [key attrs append-only] :as decl}]
  (when-not (map? decl) (refuse :shape rel (str "the base relation " rel " is declared by a map")))
  (when (contains? decl :support)
    (refuse :support-unbuilt rel (str rel " declares :support; per-tuple support traces are not built in v0.1")))
  (when-not (and (attrs? key) (seq key))
    (refuse :shape rel (str "the base relation " rel "'s :key is a non-empty vector of attributes, each named once")))
  (when-not (and (map? attrs) (every? keyword? (keys attrs)))
    (refuse :shape rel (str "the base relation " rel "'s :attrs maps attributes to types")))
  (doseq [[a t] attrs]
    (when-not (type-ok? t) (refuse :unknown-type rel (str rel "'s attribute " a " has no type " (pr-str t))))
    ;; A reader resolves a path held directly or one collection down, and no deeper.
    (when (and (vector? t) (vector? (second t)) (some #{:path} (tree-seq vector? seq t)))
      (refuse :path-depth rel (str rel "'s attribute " a " holds paths more than one collection deep"))))
  (doseq [a key]
    (when-not (contains? attrs a)
      (refuse :key-attr-undeclared rel (str rel "'s key attribute " a " is not among its :attrs")))
    ;; A reader resolves the paths a row holds, so a key holding one would read back as a key the
    ;; log does not hold.
    (when (let [t (get attrs a)] (or (= :path t) (and (vector? t) (some #{:path} (tree-seq vector? seq t)))))
      (refuse :path-key rel (str rel "'s key attribute " a " holds a path; a key is an identity, never resolved"))))
  (when-not (or (nil? append-only) (boolean? append-only))
    (refuse :shape rel (str rel "'s :append-only is a boolean"))))

(defn- normalize-read [owner group read-name spec known]
  (let [{:keys [rel by on bounded broadcast]} spec]
    (when-not (and (map? spec) (keyword? rel))
      (refuse :shape owner (str owner "'s read " read-name " names a relation by :rel")))
    (when-not (contains? known rel)
      (refuse :unknown-relation owner (str owner "'s read " read-name " names " rel
                                           ", which the vocabulary does not declare")))
    {:rel rel :by (or by group) :on (or on group) :bounded bounded :broadcast (boolean broadcast)}))

(defn- check-reads! [rel group reads]
  (doseq [[n {:keys [by on bounded broadcast]}] reads]
    (when-not (and (attrs? by) (attrs? on) (= (count by) (count on)))
      (refuse :shape rel (str rel "'s read " n " pairs its :by attributes with as many :on attributes, each named once")))
    (when-not (or (nil? bounded) (pos-int? bounded))
      (refuse :shape rel (str rel "'s read " n " declares a :bounded that is not a positive integer")))
    (if broadcast
      (when-not (every? (set group) on)
        (refuse :shape rel (str rel "'s broadcast read " n " is :on attributes outside its group")))
      (when-not (= (set on) (set group))
        (refuse :read-not-keyed-by-group rel
                (str rel "'s read " n " is :on " on ", not its whole group key " group))))))

(def ^:private user-kinds [:fn :fold])

(defn- user-plan
  "The plan of a derived relation declared with :fn or :fold."
  [rel {:keys [group key reads fold tier] f :fn :as decl} known]
  (when-not (and (attrs? group) (seq group))
    (refuse :shape rel (str rel "'s :group is a non-empty vector of attributes, each named once")))
  (when-not (and (map? reads) (seq reads))
    (refuse :shape rel (str rel " declares no :reads")))
  (let [reads (into {} (map (fn [[n spec]] [n (normalize-read rel group n spec known)])) reads)]
    (check-reads! rel group reads)
    (if f
      {:kind :fn :group group :key key :reads reads :tier tier
       :compute (resolve-fn! rel ":fn" f)}
      (do
        (when-not (= 1 (count reads))
          (refuse :fold-one-read rel (str "the fold " rel " reads exactly one relation")))
        (when (:broadcast (val (first reads)))
          (refuse :fold-one-read rel (str "the fold " rel "'s read is keyed by its group, never :broadcast")))
        (when tier (refuse :shape rel (str "the fold " rel " declares a :tier; only a group function has one")))
        (when-not (map? fold) (refuse :shape rel (str rel "'s :fold is a map")))
        (let [{:keys [init add retract touches extract needs-rows order]} fold]
          (when-not (and add extract) (refuse :shape rel (str "the fold " rel " declares :add and :extract")))
          (when (and needs-rows (not order))
            (refuse :shape rel (str "the fold " rel " declares :needs-rows without an :order to sort its rows by")))
          {:kind :fold :group group :key key :reads reads
           :fold {:init init
                  :add (resolve-fn! rel ":add" add)
                  :retract (when retract (resolve-fn! rel ":retract" retract))
                  :touches (when touches (resolve-fn! rel ":touches" touches))
                  :extract (resolve-fn! rel ":extract" extract)
                  :needs-rows (boolean needs-rows)
                  :order (when order (resolve-fn! rel ":order" order))}})))))

(defn- deps-of [{:keys [reads tier]}]
  (cond-> (set (map :rel (vals reads))) tier (conj tier)))

(defn- heights! [base derived-deps]
  (let [memo (atom (zipmap base (repeat 0)))]
    (letfn [(h [rel path]
              (or (get @memo rel)
                  (do (when (contains? path rel)
                        (refuse :cycle rel (str rel " reads itself through " (str/join " → " (map name path)))))
                      (let [v (inc (reduce max 0 (map #(h % (conj path rel)) (get derived-deps rel))))]
                        (swap! memo assoc rel v)
                        v))))]
      (doseq [r (keys derived-deps)] (h r #{}))
      @memo)))

(defn- fold-relation? [plans rel] (= :fold (get-in plans [rel :kind])))

(defn- append-only?
  "Whether no row of `rel` ever leaves it: an :append-only base relation, a union of such — which
   only passes on what its inputs add — or a :select over such, since its predicate is a function
   of the row alone and a row of its input never leaves or changes."
  [decl rel]
  (or (true? (get-in decl [:base rel :append-only]))
      (when-let [from (get-in decl [:derived rel :select :from])]
        (append-only? decl from))
      (let [u (get-in decl [:derived rel :union])]
        (boolean (and (vector? u) (seq u) (every? #(append-only? decl %) u))))))

(defn- check-plan! [decl plans rel {:keys [kind group key reads tier fold operator]}]
  ;; Every plan's attribute vectors, a user's and an operator's alike (a group-by's :by, a join's
  ;; :on pairs), each naming every attribute once: a row is routed to its group by reading each
  ;; :on attribute off its :by partner, so one named twice would route it by one partner while the
  ;; slice demands both.
  (when-not (and (attrs? key) (seq key))
    (refuse :shape rel (str rel "'s :key is a non-empty vector of attributes, each named once")))
  (when-not (attrs? group)
    (refuse :shape rel (str rel "'s :group " group " is not a vector of attributes, each named once")))
  ;; Explain answers each read's rows by its name, and a tier's under :murmur/tier.
  (when (contains? reads :murmur/tier)
    (refuse :shape rel (str rel " names a read :murmur/tier, the name explain gives a relation's tier")))
  (doseq [[n {:keys [by on]}] reads
          [what v] [[":by" by] [":on" on]]]
    (when-not (attrs? v)
      (refuse :shape rel (str rel "'s read " n " " what " " v " is not a vector of attributes, each named once"))))
  (when-not (every? (set key) group)
    (refuse :key-covers-group rel (str rel "'s :key " key " does not hold every attribute of its group " group)))
  (when (= kind :fn)
    (doseq [[n {input :rel bounded :bounded}] reads]
      (when-not (or bounded (fold-relation? plans input))
        (refuse :unbounded-slice rel
                (str rel "'s read " n " of " input " is neither declared :bounded nor derived by a fold")))))
  (when (= kind :fold)
    (let [{input :rel} (val (first reads))]
      (when (and (:order fold) (not (:needs-rows fold)) (not (append-only? decl input)))
        (refuse :ordered-fold-needs-append-only rel
                (str "the fold " rel " keeps no rows and is handed them in :order, so it cannot take back a row "
                     "from the middle of them; " input " can retract — declare :needs-rows")))
      (when (and (nil? (:retract fold)) (not (append-only? decl input)))
        (refuse :fold-needs-retract rel
                (str "the fold " rel " reads " input ", which can retract, and declares no :retract")))
      (when (and (nil? (:touches fold)) (not= (set key) (set group)))
        (refuse :fold-needs-touches rel
                (str "the fold " rel " is keyed by " key ", wider than its group " group
                     ", and declares no :touches naming the output keys a row can change")))))
  (when (and (some :broadcast (vals reads)) (nil? tier))
    (refuse :broadcast-needs-tier rel (str rel " reads a :broadcast input and names no :tier")))
  (when tier
    (let [t (get plans tier)]
      (cond
        (nil? t)
        (refuse :broadcast-needs-tier rel (str rel "'s tier " tier " is not a derived relation"))
        (not= (:group t) group)
        (refuse :broadcast-needs-tier rel (str rel "'s tier " tier " is grouped by " (:group t) ", not " group))
        (some :broadcast (vals (:reads t)))
        (refuse :broadcast-needs-tier rel (str rel "'s tier " tier " itself reads a :broadcast input"))))))

(defn- operator-inputs [d]
  (concat (some-> d :select :from vector) (when (vector? (:union d)) (:union d))
          (some-> d :join :left vector) (some-> d :join :right vector)
          (some-> d :anti-join :left vector) (some-> d :anti-join :right vector)
          (some-> d :group-by :from vector)))

(defn- row-attrs
  "The attributes `rel`'s rows can hold, as far as the declaration says, or nil where it does not.
   A base relation's are its :attrs. An operator's follow from what it reads: a :select's and an
   :anti-join's are their input's (the :left side's), a :union's every input's, a :join's both
   sides' — each together with the key it is declared with — and a :group-by's its :by attributes
   and its aggregates' names. A :fn or a :fold relation's are not knowable: its rows are what its
   function answers, which may hold any attribute beside its :key and :group, so it answers nil
   and so does every operator reading one."
  ([relations rel] (row-attrs relations rel #{}))
  ([relations rel seen]
   (let [{:keys [base attrs key] :as d} (get relations rel)
         up (fn [r] (when-not (contains? seen r) (row-attrs relations r (conj seen rel))))
         with-key (fn [as] (when as (into as (when (sequential? key) key))))]
     (cond
       (nil? d) nil
       base (set (keys attrs))
       (:select d) (with-key (up (get-in d [:select :from])))
       (:anti-join d) (with-key (up (get-in d [:anti-join :left])))
       (:join d) (let [l (up (get-in d [:join :left])) r (up (get-in d [:join :right]))]
                   (when (and l r) (with-key (into l r))))
       (vector? (:union d)) (let [ins (map up (:union d))]
                              (when (and (seq ins) (every? some? ins)) (with-key (reduce into #{} ins))))
       (:group-by d) (let [{:keys [by agg]} (:group-by d)]
                       (when (and (sequential? by) (map? agg)) (into (set by) (keys agg))))
       :else nil))))

(defn- check-join-sides!
  "A join's or an anti-join's two sides and its key. Each side names a relation by a keyword, and
   every relation it names is declared. Every attribute its :on pairs read off a side is one that
   side's rows can hold, wherever `row-attrs` knows them: a base side's :attrs, and a derived
   side's followed through :select, :anti-join, :union, :join and :group-by down to base
   relations. A side whose rows a :fn or a :fold answers — or any operator reading one — holds
   attributes the declaration does not name, so the :on attributes read off it go unchecked.

   A declared :key is checked the same way: every attribute of a join's :key is one of its two
   sides' (where both are knowable), and an anti-join's :key, which keys the left side's rows,
   holds every attribute of the left's key — a key narrower would place two left rows at one
   output key — and only attributes the left's rows can hold, where those are knowable."
  [rel d relations known]
  (doseq [op [:join :anti-join] :when (contains? d op)
          :let [spec (get d op)]]
    (when-not (map? spec) (refuse :shape rel (str rel "'s " op " is a map")))
    (doseq [side [:left :right] :let [r (get spec side)]]
      (when-not (keyword? r)
        (refuse :shape rel (str rel "'s " op " names its " side " side by a keyword, not " (pr-str r))))
      (when-not (contains? known r)
        (refuse :unknown-relation rel (str rel "'s " op " " side " side is " r
                                           ", which the vocabulary does not declare"))))
    (let [on (:on spec)
          attrs-of (fn [side] (row-attrs relations (get spec side)))]
      (when (and (vector? on) (every? #(and (vector? %) (= 2 (count %))) on))
        (doseq [[side pick] [[:left first] [:right second]]
                :let [r (get spec side)
                      attrs (attrs-of side)]
                :when attrs
                a (map pick on)
                :when (not (contains? attrs a))]
          (refuse :on-attr-undeclared rel
                  (str rel "'s " op " :on reads " a " off its " side " side " r
                       ", whose rows do not hold it"))))
      (let [k (:key d)]
        (when (attrs? k)
          (when (= op :anti-join)
            (let [lk (get-in relations [(:left spec) :key])]
              (when (and (sequential? lk) (not (every? (set k) lk)))
                (refuse :key-covers-left-key rel
                        (str "the anti-join " rel "'s :key " k " does not hold every attribute of its left side "
                             (:left spec) "'s key " lk)))))
          (let [attrs (if (= op :anti-join)
                        (attrs-of :left)
                        (let [l (attrs-of :left) r (attrs-of :right)] (when (and l r) (into l r))))]
            (when attrs
              (doseq [a k :when (not (contains? attrs a))]
                (refuse :key-attr-undeclared rel
                        (str rel "'s :key attribute " a " is not one its " op "'s "
                             (if (= op :anti-join) (str "left side " (:left spec)) "two sides")
                             " hold"))))))))))

(defn- derived-plan [rel d relations known]
  (when-not (map? d) (refuse :shape rel (str rel " is declared by a map")))
  (check-functions! rel d)
  (when (contains? d :support)
    (refuse :support-unbuilt rel (str rel " declares :support; per-tuple support traces are not built in v0.1")))
  (when (and (contains? d :paths) (not (attrs? (:paths d))))
    (refuse :shape rel (str rel "'s :paths is a vector of attributes, each named once")))
  (let [user (filter #(contains? d %) user-kinds)
        operator? (some #(contains? d %) [:select :union :join :anti-join :group-by])]
    (when (or (< 1 (count user)) (and (seq user) operator?))
      (refuse :shape rel (str rel " declares more than one derivation")))
    (cond
      (seq user) (user-plan rel d known)
      operator?
      (do (check-join-sides! rel d relations known)
          (doseq [r (operator-inputs d)]
            (when-not (contains? known r)
              (refuse :unknown-relation rel (str rel " reads " r ", which the vocabulary does not declare"))))
          (when (:select d) (resolve-fn! rel ":where" (get-in d [:select :where])))
          (when (and (or (:union d) (:join d)) (not (and (attrs? (:key d)) (seq (:key d)))))
            (refuse :shape rel (str rel "'s :key is a non-empty vector of attributes, each named once")))
          (let [op (try (ops/plan rel d relations)
                        (catch clojure.lang.ExceptionInfo e
                          (if-let [rule (:murmur/rule (ex-data e))]
                            (refuse rule rel (ex-message e))
                            (throw e))))]
            (assoc op :kind (if (:fold op) :fold :fn) :operator true)))
      :else (refuse :shape rel (str rel " declares no :fn, :fold or operator")))))

(defn- plans-of
  "Every derived relation's plan, each planned after the operators it reads, so an operator is
   handed every relation's key as resolved — a :select's and a :group-by's inferred, not only the
   keys a declaration states."
  [base derived known]
  (let [plans (atom {})
        relations (fn [] (merge (update-vals base #(assoc % :base true))
                                (into {} (map (fn [[rel d]]
                                                [rel (if-let [k (get-in @plans [rel :key])]
                                                       (assoc d :key k)
                                                       d)]))
                                      derived)))]
    (letfn [(plan! [rel path]
              (when-not (contains? @plans rel)
                (when (contains? path rel)
                  (refuse :cycle rel (str rel " reads itself through " (str/join " → " (map name (conj path rel))))))
                (let [d (get derived rel)]
                  (when (map? d)
                    (doseq [r (operator-inputs d) :when (contains? derived r)]
                      (plan! r (conj path rel))))
                  (swap! plans assoc rel (derived-plan rel d (relations) known)))))]
      (doseq [rel (keys derived)] (plan! rel #{}))
      @plans)))

(defn- check! [decl]
  (when-not (map? decl) (refuse :shape :vocabulary "a declaration is a map of :base and :derived"))
  (let [base (or (:base decl) {})
        derived (or (:derived decl) {})
        known (into (set (keys base)) (keys derived))]
    (when-let [both (seq (filter (set (keys base)) (keys derived)))]
      (refuse :shape (first both) (str (first both) " is declared both base and derived")))
    (when-let [code (:code decl)]
      (when-not (and (map? code) (every? simple-symbol? (keys code)) (every? string? (vals code)))
        (refuse :shape :vocabulary ":code maps namespace symbols to code keys (strings)")))
    (doseq [[rel d] base] (check-functions! rel d) (check-base! rel d))
    (let [relations (merge (update-vals base #(assoc % :base true)) derived)
          plans (plans-of base derived known)
          _ (doseq [[rel {:keys [tier]}] plans]
              (when (and tier (not (contains? known tier)))
                (refuse :unknown-relation rel (str rel "'s tier " tier " is not declared"))))
          heights (heights! (keys base) (update-vals plans deps-of))]
      (doseq [[rel p] plans] (check-plan! decl plans rel p))
      ;; A declaration is hashed by its canonical form, so it must be one that form keeps: two
      ;; declarations that print alike would otherwise share a hash.
      (doseq [[rel d] (concat base derived)]
        (when-not (client/representable? d)
          (refuse :unrepresentable rel (str rel "'s declaration holds a value its canonical form does not "
                                            "read back as — a record, a NaN, or a symbol or keyword that "
                                            "prints as another value"))))
      (let [order (sort-by (juxt heights str) (keys plans))
            hashes (reduce (fn [hs rel]
                             (assoc hs rel
                                    (sha256 (client/canonical
                                             (if (contains? base rel)
                                               (let [d (get base rel)
                                                     ;; one that is no qualified symbol is refused below, by resolve-fn!
                                                     resolver (when (and (qualified-symbol? (:path-resolver decl)) (some path-type? (vals (:attrs d))))
                                                                [(:path-resolver decl)])]
                                                 (cond-> {:base d}
                                                   resolver (assoc :path-resolver (first resolver))
                                                   (:code decl) (assoc :code (code-of rel d (:code decl) resolver))))
                                               (let [d (get derived rel)]
                                                 (cond-> {:derived d
                                                          :reads (into {} (map (fn [d] [d (get hs d)]))
                                                                       (deps-of (get plans rel)))}
                                                   (:code decl) (assoc :code (code-of rel d (:code decl) nil)))))))))
                           {} (concat (sort-by str (keys base)) order))
            ;; a union of base relations keyed as it is, attribute for attribute in order, is
            ;; pass-through: it holds no group, so it reads no slice of its inputs by key — the engine
            ;; indexes it from the deltas it passes on, comparing its inputs' keys as they are
            plans (into {} (map (fn [[rel p]]
                                  [rel (if (and (:operator p) (:inputs p)
                                                (every? #(and (contains? base %) (= (:key p) (get-in relations [% :key])))
                                                        (:inputs p)))
                                         (assoc p :pass-through (vec (:inputs p)))
                                         p)]))
                        plans)]
        {:relations relations
         :path-resolver (when-let [r (:path-resolver decl)] (resolve-fn! :vocabulary ":path-resolver" r))
         :admission (when-let [{:keys [attr admits] :as a} (:admission decl)]
                      (when-not (and (map? a) (keyword? attr) (qualified-symbol? admits))
                        (refuse :shape :vocabulary ":admission is {:attr <attribute> :admits <qualified symbol>}"))
                      {:attr attr :admits (resolve-fn! :vocabulary ":admits" admits)
                       ;; what a store's cut is compared by: the predicate's code is in it, so a cut
                       ;; taken under other code is folded again
                       :declared (cond-> {:attr attr :admits admits}
                                   (:code decl) (assoc :code (code-of :vocabulary {} (:code decl) [admits])))})
         :residency (when-let [{:keys [ends clock idle-ms] :as r} (:residency decl)]
                      (when-not (:admission decl)
                        (refuse :shape :vocabulary ":residency keys its residents by the :admission attribute; declare one"))
                      (when-not (and (map? r) (or (nil? ends) (qualified-symbol? ends)) (or (nil? clock) (qualified-symbol? clock))
                                     (or (nil? idle-ms) (pos-int? idle-ms)))
                        (refuse :shape :vocabulary ":residency is {:ends <qualified symbol> :clock <qualified symbol> :idle-ms <ms>}"))
                      ;; :declared is what a key's directory entry is computed by; :idle-ms is read when asked
                      ;; and, under :code, by their code: a cut whose directory was computed by other
                      ;; code is not reused
                      (cond-> {:declared (cond-> (into {} (filter val) {:ends ends :clock clock})
                                           (:code decl) (assoc :code (code-of :vocabulary {} (:code decl) (remove nil? [ends clock]))))}
                        ends (assoc :ends (resolve-fn! :vocabulary ":ends" ends))
                        clock (assoc :clock (resolve-fn! :vocabulary ":clock" clock))
                        idle-ms (assoc :idle-ms idle-ms)))
         :heights heights
         :hashes hashes
         :base (set (keys base))
         :order (vec order)
         :plans plans
         :index-specs (into (set (for [[_ p] plans :when (not (:pass-through p))
                                       [_ {:keys [rel by]}] (:reads p)] [rel by]))
                            (for [[_ {:keys [tier]}] plans :when tier] [tier (get-in plans [tier :group])]))
         :readers (reduce (fn [m [rel p]]
                            (reduce #(update %1 %2 (fnil conj #{}) rel) m (deps-of p)))
                          {} plans)}))))

(defn- path-type?
  "Whether `t` types an attribute holding paths: :path, or a :vector, :set or :maybe of :path."
  [t]
  (or (= :path t) (and (vector? t) (= :path (second t)))))

(defn ^{:malli/schema [:=> [:cat :map :keyword] [:set :keyword]]}
  path-attrs
  "The attributes of `rel`'s rows that hold paths: a base relation's attributes typed :path (or a
   :vector, :set or :maybe of :path), a derived relation's as its :paths declares."
  [vocab rel]
  (let [{:keys [base attrs paths]} (get-in vocab [:relations rel])]
    (if base
      (into #{} (keep (fn [[a t]] (when (path-type? t) a))) attrs)
      (set paths))))

(defn ^{:malli/schema [:=> [:cat :map :keyword [:maybe :map] :any] [:maybe :map]]}
  resolve-paths
  "`row` of `rel` with every path it holds resolved under `ctx` by the vocabulary's
   :path-resolver — `(resolver ctx path)` for each path string, inside a vector, set or maybe
   alike. A vocabulary that declares no resolver leaves every path as the log keeps it.

   The log keeps a path as written, and a derivation is handed it as kept: resolving is a
   reader's act, under the context it reads in, never part of what a relation derives."
  [vocab rel row ctx]
  (let [f (:path-resolver vocab)
        as (when (and f row) (path-attrs vocab rel))
        one (fn [v] (if (string? v) (f ctx v) v))
        each (fn [v] (cond (set? v) (into #{} (map one) v)
                           (vector? v) (mapv one v)
                           :else (one v)))]
    (if (seq as)
      (reduce (fn [r a] (if (contains? r a) (update r a each) r)) row as)
      row)))

(defn ^{:malli/schema [:=> [:cat :map] VocabResult]}
  vocabulary
  "A checked vocabulary from its declaration, or a refusal naming the rule the declaration breaks,
   the relation it breaks it in and why."
  [decl]
  (try
    {:ok (check! decl)}
    (catch clojure.lang.ExceptionInfo e
      (if-let [rule (:murmur/refused (ex-data e))]
        {:refused rule :rel (:murmur/rel (ex-data e)) :why (ex-message e)}
        (throw e)))))
