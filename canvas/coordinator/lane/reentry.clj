(ns canvas.coordinator.lane.reentry
  "Self-spec: `nido.coordinator.lane.reentry` — how far up the arc a workstream's records still
   stand.

   Its own spec file rather than a module beside `lane-pipeline`, because an Operation's symbol
   IS its var: both modules publish an `of`, and two in one file would have the second silently
   replace the first."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.reentry :as reading]
            [canvas.coordinator.reading.standing :refer [Standing]]
            [canvas.coordinator.record.standing :as standing]
            [canvas.coordinator.record.workstream :as workstream :refer [Workstream]]
            [fukan.common.typing.malli]))

(Module lane-reentry
  "How far up the arc a workstream's records still stand, answered for a workstream the core holds:
   reading-reentry's reading, over the index rows and standings `of` fetches here."

  (Operation trail-standing
    "How each trail kind stands against the current design: which are current, which are behind."
    {:signature [:=> [:catn [:w Workstream] [:current :int]] :map]
     :delegates [reading/trail-standing]})
  (Operation current-standing
    "The standing that answers for a workstream's current records — the governing design's, as
     record-standing's `governing-design` gives it, else the newest baseline's, else the newest
     intent's. The one place that choice is made."
    {:signature [:=> [:catn [:design-standing [:maybe :map]] [:baseline-standing [:maybe :map]]
                      [:intent-standing [:maybe :map]]]
                 [:maybe :map]]
     :delegates [reading/current-standing]})
  (Operation restart
    "The :seq of the newest restart on a workstream — a :phase-gate, a :findings or a :sent-back —
     or nil. Each puts a workstream that carried a trail back to work, so a trail record written
     before it is history, never a stage passed."
    {:signature [:=> [:catn [:w :any]] [:maybe :int]]
     :delegates [reading/restart]})
  (Operation standing-trail-records
    "The trail records that stand since the newest restart (`restart`), oldest first, or nil
     when there is none — the records `standing-trail` is the kinds of, so the record that
     placed a trail position is nameable."
    {:signature [:=> [:catn [:w Workstream] [:design [:maybe :map]]] [:maybe [:vector :map]]]
     :delegates [reading/standing-trail-records]})
  (Operation standing-trail
    "The trail kinds that stand since the newest :phase-gate or :findings, or nil when there is
     neither. A gate or a findings round puts a workstream that already carried a trail back to
     work, and what it owes is written after it — so the trail from before it is history, never a
     stage passed."
    {:signature [:=> [:catn [:w Workstream] [:design [:maybe :map]]] [:maybe [:set :keyword]]]
     :delegates [reading/standing-trail]})
  (Operation of*
    "Re-entry from what a caller already holds — pure, and the arity the fold uses. The newest
     baseline's standing is one of its inputs: a goal replaced after that survey, or the survey
     retracted, sends the arc back to the baseline rung — over a design, only when that survey
     is the one the design cites."
    {:signature [:=> [:catn [:w Workstream] [:design [:maybe :map]] [:standing [:maybe Standing]]
                      [:baseline-standing [:maybe :map]]]
                 [:maybe :map]]
     :delegates [reading/of*]})
  (Operation of
    "Re-entry for a workstream, reading what it needs."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]
     :delegates [of* workstream/read-ws standing/governing-design standing/of-design standing/of-baseline]}))
