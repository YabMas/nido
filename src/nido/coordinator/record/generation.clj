(ns nido.coordinator.record.generation
  "Which generation of a workstream's design an entry belongs to, read off the ledger.

   A :generation entry opens a generation: every entry from it to the next one belongs to it, and
   a ledger holding none is wholly its first. Intents, baselines, their reviews and the retractions
   of these belong to none and are read in every generation — a re-cut changes the design, never
   what the arc is for or the status quo it was surveyed against, so a new generation re-enters at
   the design round with the workstream's intent and baseline.

   Every reader that must not see an earlier generation's designs reads through here rather than
   cutting the ledger itself: the append checks, standing and position, and the seats above them.

   How a ledger is cut is the pure reading's (`nido.coordinator.reading.ledger`), answered here for
   a workstream record, with the entries a cut weighs fetched for it.

   The mark a design puts on an element — :defines-generation — is all this level knows of why an
   element matters: that changing it makes a new generation. How a marked element is carried is
   decided above."
  (:require
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.record.entry :as entry]))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] :int] [:maybe :int]]}
  generation-of
  "The generation the entry at `seq` belongs to — 1 on a ledger with no :generation entry, and for
   a :generation entry the one it opens — or nil for an intent, a baseline, a baseline review or a
   retraction of one of these, and for a seq the ledger does not hold."
  [entries seq]
  (ledger/generation-of entries seq))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] :int]}
  current
  "The number of the current generation: 1 until a :generation entry opens another."
  [entries]
  (ledger/current entries))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:sequential :map]]}
  current-span
  "The index rows of the current generation, with every entry that belongs to no generation."
  [entries]
  (ledger/current-span entries))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:maybe :map]]}
  opened-by
  "The :generation row that opened the current generation, or nil for the first."
  [entries]
  (ledger/opened-by entries))

(defn- entry-at
  "The entry at `n` on `w`, through the read contract — nil when absent or unreadable."
  [w n]
  (some-> (entry/parsed w n) (dissoc :seq :at)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :int]]}
  current-design
  "The seq of the current span's design whose plan governs the workstream: the one its
   :between-phases close names, else the one the span's newest phase gate is under while no design
   follows that gate, else the span's newest design — or nil when the span holds none. The append
   checks take the current design from here and standing gives it as the governing design, so the
   two cannot disagree."
  [w]
  (ledger/current-design
   (ledger/handed (:project w) (:id w) (:entries w)
                  {:closed (entry/parsed-of w :closed)})))

(defn ^{:malli/schema [:=> [:cat :map :int] [:maybe :int]]}
  closed-design
  "The seq of the design that governed the generation the :generation entry at `seq` closes, read
   over that generation's span as current-design reads the current one — or nil when it held none.
   A generation is opened only while the workstream is not paused between phases, so no close is
   read."
  [w seq]
  (ledger/closed-design (:entries w) seq))

(defn ^{:malli/schema [:=> [:cat :map] [:set :string]]}
  defining-ids
  "The ids of a design's elements marked generation-defining; empty for a design that marks none.
   A design states every element it holds over its baseline, so its own model is the whole
   answer."
  [design]
  (into #{} (comp (filter :defines-generation) (map :id)) (get-in design [:model :elements])))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :int]]}
  fixing-design
  "The seq of the current span's design that fixes its generation-defining elements as they stand:
   the first design marking any element that is cleared or approved, in the order those clearances
   and approvals were written — nil while none is. What its marked elements hide is what the
   generation's later designs are held to keep."
  [w]
  (some (fn [row]
          (let [d (get-in (entry-at w (:seq row)) [:design :seq])]
            (when (some->> d (entry-at w) defining-ids not-empty) d)))
        (->> (current-span (:entries w))
             (filter #(#{:design-cleared :design-approved} (:kind %)))
             (sort-by :seq))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe [:set :string]]]}
  fixed-ids
  "The generation-defining ids the current generation fixes: those its :generation entry carries,
   or in a first generation those of the design marking any element that is first cleared or
   approved — nil while none is fixed. The append checks hold a generation's designs to these and
   the seats are read from them, so the two start from one event."
  [w]
  (if-let [opened (opened-by (:entries w))]
    (some-> (entry-at w (:seq opened)) :ids set)
    (some->> (fixing-design w) (entry-at w) defining-ids)))
