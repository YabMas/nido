(ns canvas.coordinator.lane.rebase
  "Self-spec: the Lane's consumer of a project's main moving — the :main source's main-moved
   events."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Module lane-rebase
  "Tell every open workstream with a unit in a project that the project's main moved, so its
   conductor directs the unit onto it [every-open-workstream-noted].

   HIDES which workstreams a main move concerns, and how a unit already on the new main is
   recognised — asked of the unit's working copy, never assumed. It reaches the core only through
   the functions boot hands it."
  (Operation on-main-moved!
    "Consume one main-moved event of a project: for every open core workstream with an open unit
     in the project, send :note-main-moved keyed by the event and the workstream, carrying the
     event's commit and the time it was observed, and naming the
     units whose working copy already holds the commit."
    {:signature [:=> [:catn [:project ProjectName] [:event :map] [:core :map]] :any]}))
