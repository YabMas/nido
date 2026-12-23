(ns nido.coordinator.record.phase
  "Where a workstream is in a phased design's plan, as the readers of its records ask for it. Every
   answer is `nido.coordinator.reading.phase`'s, over the design and the ledger rows the caller
   hands in: this reads no ledger and resolves no design either, which is what lets the ledger's own
   gate check ask it under its lock."
  (:require
   [nido.coordinator.reading.phase :as reading]))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] :map]}
  opened-by
  "`{phase-index gate-row}` — the gate that opened each phase of `design`'s plan
   (`reading.phase/opened-by`)."
  [design entries]
  (reading/opened-by design entries))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] [:maybe :PhaseProgress]]}
  progress
  "Where the workstream whose index rows are `entries` stands in `design`'s plan, or nil when it
   has none (`reading.phase/progress`)."
  [design entries]
  (reading/progress design entries))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] :keyword]}
  landing-outcome
  "The outcome a landing of the current phase closes the workstream with
   (`reading.phase/landing-outcome`)."
  [design entries]
  (reading/landing-outcome design entries))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] :boolean]}
  delivered?
  "Whether `design` has landed all the work it planned (`reading.phase/delivered?`)."
  [design entries]
  (reading/delivered? design entries))
