(ns nido.proto.readings.across
  "The vocabulary the bench runs: the core's own (`nido.core.vocab/declaration`), every stream derived,
   with the relations no reading of the core holds yet declared beside it.

   - THE RECIPE BINDING THROUGH THE DISCARD RULE (`:binding-live`), as a reader is told it.
   - THE REVIEW LEASE. `:claim-due`, the lease each held claim's due-at falls at — from the log's
     :review-claim facts and the renewals control keeps (`:lease-renewal`, posted by the bench at the
     head: renewal history is not in the log) — and `:claim-held`, the claims no lapse the control
     stand-in posted (`:lapse-posted`) names. The stand-in is the bench: once the log's clock passes
     a due-at, it posts the lapse into the next transaction, as control posts `:lapse-review-claim`.
   - PROJECT GATES. Each workstream's card (`:gate`, read off its board row): a project's gates are the
     relation read with :where on :project."
  (:require [clojure.string :as str]
            [nido.core.derived :as derived]
            [nido.core.policy :as policy]
            [nido.proto.readings.vocab :as rv]))

;; ── the review lease ─────────────────────────────────────────────────────────

(def grace-ms
  "How long after its lease passed control lapses a claim."
  (policy/of [:claim :lapse-grace-ms]))

(defn lease-add
  "The claim the stream's lease facts leave held, with the lease it holds until: a :taken claim at
   its lease-until, moved by each renewal control keeps of it, gone at its release or lapse."
  [acc r]
  (case (:f r)
    :review-claim (case (:op r)
                    :taken {:loop (get-in r [:claim :loop]) :until (get-in r [:claim :lease-until])}
                    (:released :lapsed) nil
                    acc)
    :lease-renewal (if (and acc (= (:loop acc) (:loop r))) (assoc acc :until (:until r)) acc)
    acc))

(defn lease-order [r] [(:tx r) (:i r)])

(defn lease-extract
  "The held claim's loop, its lease, and when control is due to lapse it."
  [acc [ws]]
  (when (and acc (int? (:until acc)))
    {:ws ws :loop (:loop acc) :until (:until acc) :due-at (+ (:until acc) grace-ms)}))

;; ── project gates ────────────────────────────────────────────────────────────

(defn gate
  "`:gate`: the workstream's Needs you card, as its board row holds it."
  [{k :ws} {:keys [board]}]
  (when-let [g (get-in (first (vals board)) [:entry :gate])]
    [{:ws k :project (first (str/split k #"/" 2)) :gate g}]))

;; ── the declaration ──────────────────────────────────────────────────────────

(def base
  "The base relations the bench posts: control's renewals and the stand-in's lapses."
  {:lease-renewal {:key [:ws :tx :i] :attrs {:ws :string :tx :int :i :int :f :keyword :loop :string :until :int}
                   :append-only true}
   :lapse-posted {:key [:ws :loop :until] :attrs {:ws :string :loop :string :until :int :at :int}
                  :append-only true}})

(def slice
  "The relations of this namespace."
  {:binding-live {:join {:left :binding :right :ws-live :on [[:ws :ws]] :bounded {:right 1}} :key [:ws]}

   ;; the review lease
   :lease-facts {:union [:lease-renewal :review-claim] :key [:ws :tx :i]}
   :claim-due {:group [:ws] :key [:ws] :reads {:f {:rel :lease-facts}}
               :fold {:init nil :add `lease-add :extract `lease-extract :order `lease-order}}
   :claim-held {:anti-join {:left :claim-due :right :lapse-posted
                            :on [[:ws :ws] [:loop :loop] [:until :until]] :bounded {:left 1}}
                :key [:ws :loop :until]}
   :claim-held-live {:join {:left :claim-held :right :ws-live :on [[:ws :ws]] :bounded {:left 1 :right 1}}
                     :key [:ws :loop :until]}

   ;; project gates
   :gate {:group [:ws] :key [:ws] :fn `gate :reads {:board {:rel :board-row :bounded 1}}}})

(def declaration
  "The core's vocabulary with the bench's own relations and base relations beside it."
  (-> rv/declaration
      (update :base merge base)
      (update :derived merge slice)))

(def families
  "Every derived relation by the reading it makes up, in the order the report lists them: the core's as
   the core declares them, and the bench's."
  (array-map :state (into [:ws-state] (keys derived/state))
             :ledger (vec (keys derived/ledger))
             :standing (vec (keys derived/standing))
             :drain (vec (keys derived/drain))
             :rebases (vec (keys derived/rebases))
             :board (vec (keys derived/board))
             :lease [:lease-facts :claim-due :claim-held :claim-held-live]
             :gates [:gate]
             :ledger-cells (conj rv/relations :binding-live)))

(def relations
  "Every relation of every family."
  (vec (distinct (mapcat val families))))
