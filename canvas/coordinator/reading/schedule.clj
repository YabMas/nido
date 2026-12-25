(ns canvas.coordinator.reading.schedule
  "Self-spec: `nido.coordinator.reading.schedule` — what a scheduled trigger's runs say of it, as a pure
   reading."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module reading-schedule
  "What a scheduled trigger's runs say of it: each run as a row names it, and whether the trigger is
   red — its newest finished run failed — with the runs a person reads the cause between. It is handed
   the recorded trigger set and the runs, and fetches neither."
  (Operation run-of
    "One run as a row names it: its id, status, when it fired, its report's summary, and its subject —
     its report's, else the one it was started with."
    {:signature [:=> [:catn [:r :map]] :map]})
  (Operation trigger-runs
    "One trigger's runs, newest fired first."
    {:signature [:=> [:catn [:runs [:sequential :map]] [:tname :any]] [:vector :map]]
     :delegates [run-of]})
  (Operation redness
    "A trigger's failed newest finished run with the newest that completed before it, or nil when its
     newest finished run did not fail."
    {:signature [:=> [:catn [:runs [:sequential :map]]] [:maybe :map]]})
  (Operation red-trigger
    "A red trigger with its failed run, that run's subject and summary, and the subject of its newest run
     that completed before it; nil when it is not red."
    {:signature [:=> [:catn [:project :string] [:tname :any] [:runs [:sequential :map]]] [:maybe :map]]
     :delegates [redness]})
  (Operation red
    "A project's scheduled triggers that are red, or that they are not known while no trigger set is
     recorded for it. Its runs are asked for only when a trigger is scheduled."
    {:signature [:=> [:catn [:project :string] [:recorded [:maybe [:sequential :map]]] [:runs :any]]
                 [:or [:map [:red [:vector :map]]] [:map [:unknown :string]]]]
     :delegates [trigger-runs red-trigger]}))
