(ns canvas.coordinator.reading.reentry
  "Self-spec: `nido.coordinator.reading.reentry` — how far up the arc a workstream's records still
   stand, as a pure reading."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.standing :refer [Standing]]
            [fukan.common.typing.malli]))

(Module reading-reentry
  "How far up the arc a workstream's records still stand.

   Its own boundary, taken OUT of `reading-pipeline` rather than added to it. The position fold
   decides its record-trail clauses on whether an entry kind is present in the index, and an
   index is append-only — so those clauses are monotone and no later entry can un-pass a stage
   they placed. The missing half is a reading of the same ledger saying how far up it is still
   good for; this is that reading, and the clamp stays `reading-pipeline`'s.

   Not folded into `reading-standing` either. That module answers about ONE design record and is
   what the landing gate, the design round's clearance and this all ask; a version of it that also knew
   about draft PRs would keep two secrets. DERIVED, never stored, for the reason both
   neighbours give."

  (Operation trail-standing
    "How each trail kind stands against the current design: which are current, which are behind."
    {:signature [:=> [:catn [:w :map] [:current :int]] :map]})
  (Operation current-standing
    "The standing that answers for a workstream's current records — the governing design's, as
     record-standing's `governing-design` gives it, else the newest baseline's, else the newest
     intent's. The one place that choice is made."
    {:signature [:=> [:catn [:design-standing [:maybe :map]] [:baseline-standing [:maybe :map]]
                      [:intent-standing [:maybe :map]]]
                 [:maybe :map]]})
  (Operation restart
    "The :seq of the newest restart on a workstream — a :phase-gate, a :findings or a :sent-back —
     or nil. Each puts a workstream that carried a trail back to work, so a trail record written
     before it is history, never a stage passed."
    {:signature [:=> [:catn [:w :any]] [:maybe :int]]})
  (Operation standing-trail-records
    "The trail records that stand since the newest restart (`restart`), oldest first, or nil
     when there is none — the records `standing-trail` is the kinds of, so the record that
     placed a trail position is nameable."
    {:signature [:=> [:catn [:w :map] [:design [:maybe :map]]] [:maybe [:vector :map]]]
     :delegates [trail-standing]})
  (Operation standing-trail
    "The trail kinds that stand since the newest :phase-gate or :findings, or nil when there is
     neither. A gate or a findings round puts a workstream that already carried a trail back to
     work, and what it owes is written after it — so the trail from before it is history, never a
     stage passed."
    {:signature [:=> [:catn [:w :map] [:design [:maybe :map]]] [:maybe [:set :keyword]]]
     :delegates [standing-trail-records]})
  (Operation of*
    "Re-entry from what a caller already holds — pure, and the arity the fold uses. The newest
     baseline's standing is one of its inputs: a goal replaced after that survey, or the survey
     retracted, sends the arc back to the baseline rung — over a design, only when that survey
     is the one the design cites."
    {:signature [:=> [:catn [:w :map] [:design [:maybe :map]] [:standing [:maybe Standing]]
                      [:baseline-standing [:maybe :map]]]
                 [:maybe :map]]
     :delegates [trail-standing]}))
