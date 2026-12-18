(ns nido.libraries.murmur.fns
  "Named derivations the Murmur tests declare vocabularies with, and the vocabularies themselves.
   A vocabulary names its functions by qualified symbol, so they live in a namespace of their own.")

;; --- entry counts: a fold over an append-only input, with no :retract --------------------------

(defn count-add [acc row] (-> acc (assoc :s (:s row)) (update :count inc)))
(defn count-extract [acc _k] (select-keys acc [:s :count]))

;; --- open asks: a fold over a retractable input, undone by its :retract ------------------------

(def fold-calls (atom []))

(defn asks-add [acc row]
  (swap! fold-calls conj [:add (:id row)])
  (cond-> (assoc acc :s (:s row)) (:open row) (update :open assoc (:id row) (:v row))))
(defn asks-retract [acc row]
  (swap! fold-calls conj [:retract (:id row)])
  (update acc :open dissoc (:id row)))
(def extract-calls (atom []))

(defn asks-touches [row] [[(:s row) (:id row)]])
(defn asks-extract [{:keys [s open]} [_ id :as k]]
  (swap! extract-calls conj k)
  (when (contains? open id) {:s s :id id :v (get open id)}))

;; --- the largest ask: a :needs-rows fold, whose retraction reads the rows still held -----------

(defn ask-v [row] (:v row))
(defn max-of [_ _ ms] (when-let [[_ row] (first (rseq ms))] {:s (:s row) :max (:v row)}))
(defn max-extract [acc _k] acc)

;; --- tiers and a broadcast ----------------------------------------------------------------------

(defn closed? [row] (true? (:closed row)))
(defn live? [row] (not (true? (:closed row))))

(def standing-calls (atom []))

(defn standing
  "A group function over a unit, its open asks and — while the unit is hot — every main."
  [{:keys [s] :as gkey} {:keys [unit asks main] :as inputs}]
  (swap! standing-calls conj [gkey (set (keys inputs))])
  [{:s s
    :open (count asks)
    :unit? (boolean (seq unit))
    :rev (when main (reduce max 0 (map :rev (vals main))))}])

(defn summary [{:keys [s]} {:keys [st]}]
  (for [row (vals st)] {:s s :busy (pos? (:open row))}))

(defn boom [_ _] (throw (ex-info "boom" {})))

(defrecord Rec [s])

(defn rec-add [_ row] (->Rec (:s row)))
(defn rec-extract [acc _k] {:s (:s acc)})

;; --- accumulators `=` cannot tell from what a snapshot reads back, but behaviour can -----------

(defn sorted-add
  "Keeps the group's values in a sorted map, and reads its largest through rseq — which only a
   sorted map answers."
  [acc row]
  (assoc (or acc (sorted-map)) (:n row) (:s row)))
(defn sorted-extract [acc [s]] {:s s :largest (key (first (rseq acc)))})

(defn listed-add
  "Keeps the group's values in a seq built by cons, newest first — read back, it is a list, which
   answers peek where the seq throws."
  [acc row]
  (cons (:n row) (or acc ())))
(defn listed-extract [acc [s]] {:s s :newest (first acc)})

(defn float-add [acc row] (float (+ (or acc 0) (:n row))))
(defn float-extract [acc [s]] {:s s :total (double acc)})

(defn meta-add [acc row] (with-meta (conj (or acc []) (:n row)) {:seen true}))
(defn meta-extract [acc [s]] {:s s :seen (boolean (:seen (meta acc)))})

(defn as-record
  "A derivation answering its row as a record, which no serialization of Murmur's keeps."
  [{:keys [s]} _]
  [(->Rec s)])

(def decl
  "A vocabulary holding every kind of derivation: folds with and without :retract, a :needs-rows
   fold, keyed operators (two anti-joins, one keyed by its left's key and one by a wider :key it
   declares), a group function with a tier and a broadcast read, and a group function over a
   group function's output."
  {:base {:entry {:key [:s :n] :attrs {:s :string :n :int :kind :keyword} :append-only true}
          :ask   {:key [:s :id] :attrs {:s :string :id :int :open :boolean :v :int}}
          :unit  {:key [:s] :attrs {:s :string :project :string :closed :boolean}}
          :main  {:key [:project] :attrs {:project :string :rev :int}}
          :mark  {:key [:s :n] :attrs {:s :string :n :int} :append-only true}}
   :derived
   {:entry-count {:group [:s] :key [:s] :reads {:e {:rel :entry}}
                  :fold {:init {:count 0} :add `count-add :extract `count-extract}}
    :open-asks   {:group [:s] :key [:s :id] :reads {:a {:rel :ask}}
                  :fold {:init {:open {}} :add `asks-add :retract `asks-retract
                         :touches `asks-touches :extract `asks-extract}}
    :max-ask     {:group [:s] :key [:s] :reads {:a {:rel :ask}}
                  :fold {:init nil :add `max-of :retract `max-of :extract `max-extract
                         :needs-rows true :order `ask-v}}
    ;; a union of base relations: pass-through, holding no group
    :history     {:union [:entry :mark] :key [:s :n]}
    :history-count {:group [:s] :key [:s] :reads {:h {:rel :history}}
                    :fold {:init {:count 0} :add `count-add :extract `count-extract}}
    :closed      {:select {:from :unit :where `closed?}}
    :live        {:select {:from :unit :where `live?}}
    :units       {:union [:closed :live] :key [:s]}
    :by-project  {:group-by {:from :unit :by [:project] :agg {:units :count}}}
    :unit-main   {:join {:left :unit :right :main :on [[:project :project]] :bounded {:left 64}}
                  :key [:project :s]}
    :unit-no-main {:anti-join {:left :unit :right :main :on [[:project :project]] :bounded {:left 64}}
                   :key [:project :s]}
    :ask-no-unit {:anti-join {:left :ask :right :unit :on [[:s :s]] :bounded {:left 64}}}
    :standing    {:group [:s] :key [:s] :fn `standing :version 1 :tier :closed
                  :reads {:unit {:rel :unit :bounded 1}
                          :asks {:rel :open-asks}
                          :main {:rel :main :by [] :on [] :broadcast true :bounded 16}}}
    :summary     {:group [:s] :key [:s] :fn `summary :reads {:st {:rel :standing :bounded 1}}}}})

(defn summary-v2 [{:keys [s]} {:keys [st]}]
  (for [row (vals st)] {:s s :busy (pos? (:open row)) :v 2}))

;; --- paths: a resolver the vocabulary names, a reader applies ---------------------------------

(defn under-home
  "A path resolver: a relative path is read under the context's :home, an absolute one as kept."
  [{:keys [home]} p]
  (if (.startsWith ^String p "/") p (str home "/" p)))

;; --- an ordered fold: handed its rows in order, keeping none ----------------------------------

(defn entry-n [row] (:n row))
(defn seen-add [acc row] (conj (or acc []) (:n row)))
(defn seen-extract [acc [s]] {:s s :seen acc})

(def ordered-decl
  "`decl` with an ordered fold over its entries."
  (assoc-in decl [:derived :entries-seen]
            {:group [:s] :key [:s] :reads {:e {:rel :entry}}
             :fold {:init [] :add `seen-add :extract `seen-extract :order `entry-n}}))

(defn entry-kind [row] (:kind row))
