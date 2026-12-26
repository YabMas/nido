(ns canvas.coordinator.lane.rebase
  "Self-spec: the Lane's part in a project's main moving: telling the core of it, and bringing one
   unit's working copy onto it."
  (:require [canvas.core.rebase :refer [RebaseOutcome]]
            [canvas.session.chat :as chat]
            [canvas.session.container :as container]
            [canvas.session.fleet :as fleet]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module lane-rebase
  "Tell every open workstream with a unit in a project that the project's main moved, so the core
   brings the unit onto it, and bring one unit's working copy onto a
   commit when the core's rebase Job asks for it.

   HIDES which workstreams a main move concerns, how a unit already on the new main is
   recognised — asked of the unit's working copy, never assumed — how it is told that somebody is
   in a session, and how a rebase that conflicts is put back. It reaches the core only through the
   functions boot hands it."
  (Operation on-main-moved!
    "Consume one main-moved event of a project: for every open core workstream with an open unit
     in the project, send :note-main-moved keyed by the event and the workstream, carrying the
     event's commit and the time it was observed, and naming the
     units whose working copy already holds the commit."
    {:signature [:=> [:catn [:project :project/id] [:event :map] [:core :map]] :any]})
  (Operation bring-onto!
    "Bring a unit's working copy onto a commit and say how it ended, never throwing: nothing is
     moved while somebody is in the session, and a rebase that conflicts is put back before it is
     answered. The unit is given by its project, session and working copy, and the core's answer to
     who is in a session as a function."
    {:signature [:=> [:catn [:project :project/id] [:unit :map] [:commit :string]] RebaseOutcome]
     :delegates [fleet/session-homes container/read-services chat/holds? chat/carried chat/rebase-onto! chat/abandon-rebase! chat/rebase-standing]}))
