(ns canvas.coordinator.lane.github-issue-intake
  "Self-spec: `nido.coordinator.lane.github-issue-intake` — assigned issues as workstreams."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.workstream :as workstream]
            [fukan.common.typing.malli]))

(Module lane-github-issue-intake
  "Keep a project's assigned issues as workstreams, from the :github source adapter's
   issue-assigned and issue-unassigned events."
  (Operation on-assignment!
    "Consume one issue event of a project, applied by the issue's update time as
     [lane-settles-by-version] states — held in a record of its own that outlives the workstream
     an unassignment deletes, and written after the event's workstream writes. An applied
     assigned issue gets its :ready workstream; an applied unassigned one is deleted while it is
     still unpromoted — open as the core says, which `core` reads, not dismissed, and read past
     its conductor's record. A repeat of the event is dispatch's guard ([applied-once-per-identity])."
    {:signature [:=> [:catn [:project :project/id] [:issue :map] [:core :map]] :any]
     :delegates [workstream/find-by-ref workstream/create! workstream/delete!]}))
