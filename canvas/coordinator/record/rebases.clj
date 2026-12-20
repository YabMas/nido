(ns canvas.coordinator.record.rebases
  "Self-spec: `nido.coordinator.record.rebases` — what each commit of a project's workstreams said
   about its moving main."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.store :as store]
            [fukan.common.typing.malli]))

(Module record-rebases
  "What each commit of a project's workstreams said about its moving main, as facts a reader of the
   rebase figures counts.

   HIDES that it is read from the core's log rather than its state, how an inbox item's kind is
   read off the id a turn heard it by, and how an entry says the core made the rebase."
  (Operation walk
    "Reduce a function over every commit to a project's workstreams, oldest first: the conductor
     turns it started and whether a moved main alone woke each, the rebases it recorded and who
     made them, the rebases owed after it and each unit's newest noted main."
    {:signature [:=> [:catn [:project :project/id] [:f fn?] [:init :any]] :any]
     :delegates [store/history]}))
