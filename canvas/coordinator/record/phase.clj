(ns canvas.coordinator.record.phase
  "Self-spec: `nido.coordinator.record.phase` — where a phased workstream is in its plan, as the
   readers of its records ask for it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.phase :as reading :refer [PhaseProgress]]
            [fukan.common.typing.malli]))

(Module record-phase
  "Which phase of its plan a workstream is in, answered by reading-phase over the design and the
   entries it is handed. Reads no ledger and resolves no design, which is what lets the ledger's own
   gate check ask it without a cycle."
  (Operation progress
    "Where a workstream is in a phased design's plan, given the design and the workstream's
     entries, or nil when the design has none."
    {:signature [:=> [:catn [:design [:maybe :map]] [:entries [:sequential :map]]] [:maybe PhaseProgress]]
     :delegates [reading/progress]})
  (Operation opened-by
    "Which :phase-gate entry opened each phase of a design's plan, by the phase's 0-based index."
    {:signature [:=> [:catn [:design [:maybe :map]] [:entries [:sequential :map]]] :map]
     :delegates [reading/opened-by]})
  (Operation landing-outcome
    "The outcome a landing closes a workstream with, given the same: :between-phases when the
     plan has a phase after the one that just landed, :done otherwise."
    {:signature [:=> [:catn [:design [:maybe :map]] [:entries [:sequential :map]]] :keyword]
     :delegates [reading/landing-outcome]})
  (Operation delivered?
    "Whether a design has landed all the work it planned."
    {:signature [:=> [:catn [:design [:maybe :map]] [:entries [:sequential :map]]] :boolean]
     :delegates [reading/delivered?]}))
