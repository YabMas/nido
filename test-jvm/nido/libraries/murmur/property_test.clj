(ns nido.libraries.murmur.property-test
  "incremental-equals-recompute: at every log position, every derived relation the engine
   maintains step by step — cold groups included — equals the same relation computed from scratch
   over the log prefix, and equals what folding that prefix as one batch gives.

   The from-scratch evaluator here is the test's own: it shares the vocabulary's derivations (the
   user's functions and the operators' group computations) but none of the engine's maintenance —
   no indexes, deltas, touched groups, hot lists, cutoff or traces. It groups every relation by
   scanning its inputs' rows whole."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.fns :as fns]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.store :as store]
            [nido.libraries.murmur.vocab :as vocab])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def checked
  "Every kind of derivation, and a union whose inputs a transaction may move a key between, passed
   through (:held) and by group (:kept), each read by an aggregate."
  (let [side {:key [:k] :attrs {:k :string :v :int}}
        by-v (fn [from] {:group-by {:from from :by [:v] :agg {:n :count}}})]
    (:ok (vocab/vocabulary
          (-> fns/decl
              (update :base assoc :left side :right side)
              (update :derived assoc
                      :held {:union [:left :right] :key [:k]}
                      :held-by-v (by-v :held)
                      :lefts {:select {:from :left :where `some?}}
                      :rights {:select {:from :right :where `some?}}
                      :kept {:union [:lefts :rights] :key [:k]}
                      :kept-by-v (by-v :kept)))))))

;; ---------------------------------------------------------------------------------------------
;; From scratch

(defn- base-rows [txs]
  (reduce (fn [acc {:keys [op rel key row]}]
            (if (= op :assert) (assoc-in acc [rel key] row) (update acc rel dissoc key)))
          {} (mapcat :changes txs)))

(defn- matching [rows by vals]
  (into {} (filter (fn [[_ r]] (= vals (mapv r by)))) rows))

(defn- naive-fold
  "The group `gm`'s rows: every input row added, then the output extracted at each key a row
   touches — the group key, for a fold keyed by its group alone."
  [{:keys [init add extract touches needs-rows order]} group key gm rows]
  (let [[acc] (reduce (fn [[acc ms] [k row]]
                        (if needs-rows
                          (let [ms (assoc ms [(order row) (pr-str k)] row)] [(add acc row ms) ms])
                          [(add acc row) ms]))
                      [init (sorted-map)] rows)
        ks (if touches (set (mapcat touches (vals rows))) (when (seq rows) #{(mapv gm key)}))]
    (keep #(extract acc %) ks)))

(defn- recompute
  "Every relation, base and derived, computed from scratch over the base rows `base`."
  [{:keys [order plans]} base]
  (reduce
   (fn [env rel]
     (let [{:keys [kind group key reads tier compute fold]} (get plans rel)
           gkeys (set (for [[_ {in :rel :keys [by on broadcast]}] reads
                            :when (not broadcast)
                            [_ r] (get env in)]
                        (mapv (zipmap on (map r by)) group)))
           cold? (fn [g] (and tier (some (fn [[_ r]] (= g (mapv r group))) (get env tier))))
           rows-of (fn [g]
                     (let [gm (zipmap group g)
                           inputs (into {} (for [[n {in :rel :keys [by on broadcast]}] reads
                                                 :when (not (and broadcast (cold? g)))]
                                             [n (matching (get env in) by (mapv gm on))]))]
                       (if (= kind :fold)
                         (naive-fold fold group key gm (val (first inputs)))
                         (compute gm inputs))))]
       (assoc env rel (into {} (for [g gkeys row (rows-of g)] [(mapv row key) row])))))
   base order))

(defn- anti-joins-by-hand
  "The vocabulary's two anti-joins written out over the base rows, sharing nothing with the
   operator: a unit whose project main holds no row, and an ask whose unit is absent. `recompute`
   runs the operator's own group computation, so an inverted anti-join would pass it; not this."
  [base]
  (let [mains (set (map first (keys (:main base))))
        units (set (map first (keys (:unit base))))]
    {:unit-no-main (into {} (for [[[s] u] (:unit base) :when (not (mains (:project u)))]
                              [[(:project u) s] u]))
     :ask-no-unit (into {} (for [[k a] (:ask base) :when (not (units (first k)))] [k a]))}))

;; ---------------------------------------------------------------------------------------------
;; The engine, step by step and as one batch

(defn- derived-now [e]
  (into {} (for [rel (:order checked)] [rel (:ok (engine/read-rel e rel))])))

(defn- batch-at [txs]
  (let [lg (log/in-memory checked)]
    (doseq [{:keys [changes]} txs] (log/append! lg changes))
    (let [e (engine/engine {:log lg :vocab checked :policies {:summary {:policy :lazy}}})]
      (engine/batch! e)
      (derived-now e))))

;; ---------------------------------------------------------------------------------------------
;; Generated transactions

(def ^:private s-gen (gen/elements ["a" "b" "c"]))
(def ^:private project-gen (gen/elements ["p" "q"]))

(def ^:private change-gen
  (gen/one-of
   [(gen/let [s s-gen n (gen/choose 0 6) kind (gen/elements [:note :ask])]
      {:op :assert :rel :entry :key [s n] :row {:kind kind}})
    ;; a mark: the pass-through union's other input, at keys no entry holds
    (gen/let [s s-gen n (gen/choose 10 14)]
      {:op :assert :rel :mark :key [s n] :row {}})
    (gen/let [s s-gen id (gen/choose 0 3) open gen/boolean v (gen/choose 0 9)]
      {:op :assert :rel :ask :key [s id] :row {:open open :v v}})
    (gen/let [s s-gen id (gen/choose 0 3)]
      {:op :retract :rel :ask :key [s id]})
    (gen/let [s s-gen project project-gen closed (gen/frequency [[2 (gen/return false)] [1 (gen/return true)]])]
      {:op :assert :rel :unit :key [s] :row {:project project :closed closed}})
    (gen/let [s s-gen] {:op :retract :rel :unit :key [s]})
    (gen/let [project project-gen rev (gen/choose 0 5)]
      {:op :assert :rel :main :key [project] :row {:rev rev}})
    (gen/let [project project-gen] {:op :retract :rel :main :key [project]})]))

(def ^:private held-gen
  "A key held by one side of the two unions from now on, whichever held it before, or by neither."
  (gen/let [k (gen/elements ["k" "l"]) v (gen/choose 0 2) side (gen/elements [:left :right nil]) swap gen/boolean]
    (cond-> (vec (for [s [:left :right]]
                   (if (= s side)
                     {:op :assert :rel s :key [k] :row {:v v}}
                     {:op :retract :rel s :key [k]})))
      swap (-> rseq vec))))

(def ^:private log-gen
  (gen/vector (gen/fmap #(into [] cat %)
                        (gen/vector (gen/frequency [[4 (gen/fmap vector change-gen)] [1 held-gen]]) 1 4))
              1 25))

(defn- holds-at-every-position? [txs]
  (let [lg (log/in-memory checked)
        e (engine/engine {:log lg :vocab checked :policies {:summary {:policy :lazy}}})]
    (loop [txs txs accepted []]
      (if-let [changes (first txs)]
        (let [a (log/append! lg changes)
              accepted (if (:ok a) (conj accepted {:pos (:ok a) :changes (:changes (peek (log/read-from lg (dec (:ok a)))))}) accepted)
              _ (when (:ok a) (engine/step! e))
              base (base-rows (log/read-from lg 0))
              expected (select-keys (recompute checked base) (:order checked))
              stepped (derived-now e)]
          (if (and (= expected stepped) (= expected (batch-at accepted))
                   (= (anti-joins-by-hand base) (select-keys stepped [:unit-no-main :ask-no-unit])))
            (recur (rest txs) accepted)
            (do (println "diverged at" (count accepted) "\n expected" expected "\n stepped " stepped)
                false)))
        true))))

(deftest incremental-equals-recompute-at-every-position
  (let [r (tc/quick-check 150 (prop/for-all [txs log-gen] (holds-at-every-position? txs)) :seed 20261210)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :seed :fail])))))

(deftest the-generated-logs-move-keys-between-a-union-s-inputs
  (let [moves (fn [txs]
                (first (reduce (fn [[n base] changes]
                                 (let [after (base-rows [{:changes (into (vec (for [[rel rows] base [k row] rows] {:op :assert :rel rel :key k :row row}))
                                                                         changes)}])
                                       on (fn [b k] (first (filter #(contains? (get b %) k) [:left :right])))]
                                   [(+ n (count (for [k [["k"] ["l"]] :let [was (on base k) is (on after k)]
                                                      :when (and was is (not= was is))] k)))
                                    after]))
                               [0 {}] txs)))]
    (is (< 50 (reduce + (map moves (gen/sample log-gen 100)))))))

(deftest the-generated-logs-reach-cold-groups-and-retractions
  (testing "the vocabulary the property runs over exercises tiers, broadcasts and retraction"
    (let [txs [[{:op :assert :rel :unit :key ["a"] :row {:project "p" :closed false}}
                {:op :assert :rel :main :key ["p"] :row {:rev 1}}]
               [{:op :assert :rel :unit :key ["a"] :row {:project "p" :closed true}}]
               [{:op :assert :rel :main :key ["p"] :row {:rev 2}}]
               [{:op :assert :rel :ask :key ["a" 1] :row {:open true :v 3}}]
               [{:op :retract :rel :ask :key ["a" 1]}]
               [{:op :assert :rel :unit :key ["a"] :row {:project "p" :closed false}}]]]
      (is (holds-at-every-position? txs)))))

;; ---------------------------------------------------------------------------------------------
;; A restored engine holds what the running one held

(def ^:private same-representation? @#'store/same-representation?)

(defn- restores-as-held?
  "At every position: the running engine's state — its lazy groups read and kept first — is
   flushed to its per-group store, an engine cold-started from that store, and the restored state
   must hold every group, every base row and the engine's position as the running one holds them,
   by `same-representation?`, not only `=`: accumulators, each fold's sorted rows, traces aside
   (the store keeps a group's state, not when it was last verified)."
  [policies txs]
  (let [lg (log/in-memory checked)
        g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))
        e (engine/engine {:log lg :vocab checked :policies policies :store g})
        ;; an empty relation entry and an absent one hold the same: no group, no row
        non-empty #(into {} (filter (comp seq val)) %)
        view (fn [st] {:pos (:pos st) :base (non-empty (:base st))
                       :rels (non-empty (update-vals (:rels st) (fn [gs] (update-vals gs #(dissoc % :trace)))))})]
    (try
      (every? (fn [changes]
                (when (:ok (log/append! lg changes)) (engine/step! e))
                (doseq [rel (keys policies)] (engine/read-rel e rel))
                (engine/flush! e)
                (let [{r :ok from :from} (store/cold-start {:log lg :vocab checked :policies policies :store g})
                      held (view (:state (engine/value e)))
                      back (view (:state (engine/value r)))]
                  (or (and (= from (:pos held)) (same-representation? held back))
                      (do (println "restored otherwise at" (:pos held) "\n held" held "\n back" back) false))))
              txs)
      (finally (groups/close-store! g)))))

(deftest a-restored-engine-holds-what-the-running-one-held
  (doseq [policies [{:summary {:policy :lazy}}
                    {:summary {:policy :lazy} :max-ask {:policy :lazy}}]]
    (testing (str "under " (pr-str policies))
      (let [r (tc/quick-check 60 (prop/for-all [txs log-gen] (restores-as-held? policies txs)) :seed 20261210)]
        (is (:pass? r) (pr-str (select-keys r [:shrunk :seed :fail])))))))
