(ns canvas.coordinator.lane.github
  "Self-spec: the Lane's consumer of a merged pull request — the :github source adapter's
   pr-merged events, every one of its project."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.workstream :as workstream]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Module lane-github-merge
  "React to a merged pull request nido raised: close its workstream, record the :merged, nudge
   its ticket.

   It keeps no rule of its own against a repeat: the same event dispatched again is answered by
   dispatch's guard and its keyed writes ([applied-once-per-identity]), and a pull request merges
   once, so there is nothing older to order against."
  (Operation on-merged! "Consume one pr-merged event of a project."
    {:signature [:=> [:catn [:project ProjectName] [:cfg :map] [:pr :map] [:core [:? [:maybe :map]]]] :any]
     :delegates [workstream/append-entry!]}))
