(ns canvas.coordinator.lane.session-members
  "Self-spec: `nido.coordinator.lane.session-members` — which sessions each runtime carries, kept
   in the core."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.coordinator.agent :as agent]
            [canvas.session.casualties :as casualties]
            [canvas.session.state :as sstate]))

(Module lane-session-members
  "The registry's membership — which session, in which worktree, runs on which runtime, under
   which ports and URL — recorded on each runtime's Session in the core, by the process that
   watches the registry: the session band that writes it reaches no core. It also hands the boot's
   casualty record every entry the reboot stopped, the first time it sees one — and, in nido's
   runtime, every session whose container the runtime stopped with no word to nido. An entry from before
   this host boot, or a boot placeholder, is no member; whether a member's ports answer now is
   never recorded.

   HIDES how the registry is read and diffed against what the core holds."
  (Operation wanted
    "The members a registry says each Session carries."
    {:signature [:=> [:catn [:registry :map]] :map]
     :delegates [sstate/entry-phase sstate/registered-before-boot?]})
  (Operation changes
    "What to record to take the core from the members it holds to the wanted ones."
    {:signature [:=> [:catn [:held :map] [:wanted :map]] [:vector :map]]})
  (Operation observe!
    "Record in the core whatever the registry's membership says that it does not hold; the changes
     recorded."
    {:signature [:=> [:catn] [:vector :map]]
     :delegates [wanted changes sstate/read-registry agent/record-session-member!
                 agent/record-session-member-left! casualties/record! casualties/stopped
                 casualties/record-stopped!]}))
