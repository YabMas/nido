(ns nido.coordinator.reading.establish
  "Where an Establish workstream stands on its outcome, derived from the ledger it is handed: the
   outcomes its session proposed, the person's rejections and the conclusion, each on its own
   ledger. Pure; `nido.coordinator.record.establish` fetches that ledger and appends to it."
  (:require
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.standing :as standing]))

(defn- rows-of [ledger kind]
  (filter #(= kind (:kind %)) (:entries ledger)))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  establish?
  "Whether the workstream is an Establish one: its ledger holds an :establish birth entry."
  [ledger]
  (boolean (seq (rows-of ledger :establish))))

(defn- concluded-seq
  "The proposal seq the :establish-concluded cites, or nil while none is concluded."
  [ledger]
  (:proposal (first (ledger/of-kind ledger :establish-concluded))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  proposals
  "Every :establish-proposed entry, oldest first, each with how it stands in `:standing`: :pending,
   :rejected — its `:rejection` the person's reason — or :concluded."
  [ledger]
  (let [rejected (into {} (map (juxt :proposal :reason)) (ledger/of-kind ledger :establish-rejected))
        concl    (concluded-seq ledger)]
    (mapv (fn [p]
            (let [n (:seq p)]
              (cond
                (= concl n)            (assoc p :standing :concluded)
                (contains? rejected n) (assoc p :standing :rejected :rejection (rejected n))
                :else                  (assoc p :standing :pending))))
          (ledger/of-kind ledger :establish-proposed))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  pending-proposal
  "The proposal awaiting the person — the newest :establish-proposed that no rejection or
   conclusion cites, while none is concluded — or nil."
  [ledger]
  (when-not (concluded-seq ledger)
    (last (filter #(= :pending (:standing %)) (proposals ledger)))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  conclusion
  "The concluded outcome — the proposal the :establish-concluded cites, its `:proposal` the
   outcome, stamped with its own :seq and the conclusion's as `:concluded` — or nil while none is
   concluded."
  [ledger]
  (when-let [c (first (ledger/of-kind ledger :establish-concluded))]
    (some-> (first (filter #(= (:proposal c) (:seq %)) (proposals ledger)))
            (assoc :concluded (:seq c)))))

(defn- merged?
  "Whether the ledger records its own landing."
  [ledger]
  (boolean (seq (rows-of ledger :merged))))

(defn- decidable?
  "Whether proposal `p` may be decided on the records alone: an invalidated one always; an
   established one when its own landing, if it leverages one, is recorded merged."
  [ledger p]
  (let [o (:proposal p)]
    (or (= :invalidated (:outcome o))
        (not (get-in o [:leverages :own-landing?]))
        (merged? ledger))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  establish-position
  "Where an Establish workstream stands on its outcome — :established or :invalidated once
   concluded; else :establish-proposed while a proposal awaits the person and is decidable — an
   invalidated one, or an established one whose own landing, when it leverages one, its ledger
   records merged; else :closed-unconcluded once its ledger records it closed — or nil while it is
   open and still stress-testing, when the standard arc places it. nil for a workstream that is no
   Establish one."
  [ledger]
  (when (establish? ledger)
    (let [c (conclusion ledger)
          p (pending-proposal ledger)]
      (cond
        c                              (get-in c [:proposal :outcome])
        (and p (decidable? ledger p))  :establish-proposed
        (standing/closure ledger)      :closed-unconcluded))))
