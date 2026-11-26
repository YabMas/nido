(ns canvas.coordinator.lane.github-issue-intake
  "Self-spec: `nido.coordinator.lane.github-issue-intake` — assigned issues as workstreams."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.workstream :as workstream]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Module lane-github-issue-intake
  "Keep a project's assigned issues as workstreams, from the :github source adapter's
   issue-assigned and issue-unassigned events."
  (Operation on-assignment!
    "Consume one issue event of a project. An assigned issue gets its :ready workstream; one no
     longer assigned is deleted while it is still unpromoted — read past its conductor's record.
     Idempotent, since dispatch is at least once."
    {:signature [:=> [:catn [:project ProjectName] [:issue :map]] :any]
     :delegates [workstream/find-by-ref workstream/create! workstream/delete!]}))
