(ns canvas.coordinator.view.schedules
  "Self-spec: `nido.coordinator.view.schedules` — what each scheduled trigger is about to do and
   what it last did, read-only."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.records :as records]
            [canvas.coordinator.source.schedule :as schedule]
            [fukan.common.typing.malli]))

(Module view-schedules
  "Every trigger whose source is a :schedule, as the person reads it: its cadence and missed-fire
   policy, whether it is enabled, paused, halted or a dry run, the next instant it will fire, and
   its runs' outcomes — read from the trigger configuration, the schedule source's persisted state
   and the runs the core holds for the trigger. Pure read model: it writes nothing.

   A scheduled trigger is RED when its newest finished run failed. What a red trigger asks of the
   person is derived from its runs alone: the subject of its failed run — the one it reported, else
   the one it was started with — and the subject of its newest run that completed before it, if any. It is no longer red once a later run of it
   completes, so nothing has to be dismissed."
  (Operation schedules
    "Every scheduled trigger of every registered project, each with its next fire, its last fire's
     outcome and subject, the instants recorded missed since its last fire, its newest completed
     run, and whether it is red. A project the core cannot answer for is named as not read,
     never shown as having nothing scheduled."
    {:signature [:=> [:catn] [:map [:schedules [:vector :map]] [:unavailable [:map-of :string :string]]]]
     :delegates [schedule/next-instant records/runs]})
  (Operation red
    "The scheduled triggers of a project that are red, each with the failed run, its subject and
     summary, and the subject of the newest completed run before it."
    {:signature [:=> [:catn [:project :project/id]] [:vector :map]]
     :delegates [records/runs]}))
