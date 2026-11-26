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

   Idempotent rather than deduped, because dispatch is at least once: a workstream already
   settled is left alone and the :merged is appended once, so the same event dispatched again
   files nothing twice."
  (Operation on-merged! "Consume one pr-merged event of a project."
    {:signature [:=> [:catn [:project ProjectName] [:cfg :map] [:pr :map] [:core [:? [:maybe :map]]]] :any]
     :delegates [workstream/append-entry!]}))
