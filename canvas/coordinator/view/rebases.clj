(ns canvas.coordinator.view.rebases
  "Self-spec: `nido.coordinator.view.rebases` — what keeping units on a moved main cost."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.rebases :as record-rebases]
            [fukan.common.typing.malli]))

(Module view-rebases
  "How a project's units were brought onto its moving main over a window, read from the core's
   records alone. Pure read model: it writes nothing.

   HIDES how a main move is paired with the rebase that answered it, and how a turn woken only by a
   moved main is told from one that heard something else too."
  (Operation figures
    "A project's rebases over a window: the conductor turns a moved main alone woke, beside all of
     them; the delay from a main move to the rebase that answered it; and the share of owed rebases
     an agent was needed for."
    {:signature [:=> [:catn [:project :project/id] [:from :int] [:to :int]] :map]
     :delegates [record-rebases/walk]}))
