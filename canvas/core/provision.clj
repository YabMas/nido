(ns canvas.core.provision
  "Self-spec: `nido.core.provision`, part of the core cut-over design (workstream ws-20261122-3274ad). Its
   claims are in canvas.claims.core-cutover."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.answers :as answers]
            [fukan.common.typing.malli]))

(Module core-provision
  "Brings a unit's session up before its first turn, and stops it, as the log owes it; the attempts
   at it are control's — which are being made, and what failed since the want last held — and an
   attempt's outcome is posted as a keyed command only when it adds something.

   HIDES how a unit's session is brought up, stopped and destroyed: a bounded call of a session verb that
   brings the working copy and its services up or down through session-lifecycle alone, carrying
   the session into no conductor, seat or agent, and how its result is read back. An :up that came
   up carries the verb's :cwd and, when the verb gave them, its :writable dirs, as opaque absolute
   paths."
  (Operation remover
    "The reaper's removal port over the session verb: a function destroying the unit's session an
     attempt names — its worktree, session home and database clone — and answering the keyed
     command recording the outcome. Idempotent, as the verb is."
    {:signature [:=> [:catn [:opts :map]] fn?]})
  (Operation stopper
    "The reaper's stopping port over the session verb: a function bringing the unit's session an
     attempt names down — its Session's down committed, its services stopped — before its removal,
     and answering the Session the verb names for it, so its removal waits on every Enclosure that
     Session holds."
    {:signature [:=> [:catn [:opts :map]] fn?]})
  (Operation start
    "Start the provisioner, a reconciler over the sessions the log owes. A start hands it every
     workstream not closed, which is how an attempt a kill cut short is made again. It makes every
     attempt but a destroy, which is the reaper's, and makes a failed stop again after the policy's
     backoff."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation settle
    "What to post of an attempt's outcome, and what control keeps of the unit's failures after it:
     a success is posted and forgets them; a failed up is always posted; a failed stop or destroy
     only when first at its want, its reason changed, or at the policy's cap, as a give-up."
    {:signature [:=> [:catn [:cmd :map] [:prior [:maybe :map]] [:want :keyword] [:now :int]]
                 [:tuple [:maybe :map] [:maybe :map]]]})
  (Operation backing-off?
    "Whether an attempt at a want waits on the policy's backoff after failures at that same want."
    {:signature [:=> [:catn [:prior [:maybe :map]] [:want :keyword] [:now :int]] :boolean]})
  (Operation standing
    "Control's record of a unit's failures as it still stands: none once it reached the policy's
     cap, whose give-up holds the want off until a retry lifts it and the attempts start over."
    {:signature [:=> [:catn [:prior [:maybe :map]]] [:maybe :map]]})
  (Operation answered?
    "Whether the writer's answer to a post says it was decided, committed or refused, rather than
     lost."
    {:signature [:=> [:catn [:answer :any]] :boolean]})
  (Operation claim!
    "Take an attempt key into control's in-flight set, shared with the reaper; false when an
     attempt under it is being made."
    {:signature [:=> [:catn [:control :map] [:k :any]] :boolean]})
  (Operation changed!
    "Hand the provisioner a commit's changes. Never blocks."
    {:signature [:=> [:catn [:provisioner :map] [:changes [:sequential :map]]] :nil]})
  (Operation session-name
    "The session an attempt works on: its unit's id, when it has no working copy yet or its
     working copy's path ends in that id; else the working copy's last segment."
    {:signature [:=> [:catn [:attempt :map]] :string]
     :delegates [answers/session-name]})
  (Operation unit-session-name
    "The session a unit of the core's state works on: the name the provisioner ran its newest :up
     under, as the core recorded it — what a start that failed is kept under — else the name
     session-name gives its unit and working copy."
    {:signature [:=> [:catn [:unit :map]] :string]
     :delegates [answers/unit-session-name]})
  (Operation verb-argv
    "The argv of the session verb for an attempt."
    {:signature [:=> [:catn [:opts :map] [:attempt :map]] [:sequential :string]]})
  (Operation parse-result
    "The verb's result: the last line of its output that reads as an EDN map, or nil."
    {:signature [:=> [:catn [:out :string]] [:maybe :map]]})
  (Operation outcome-command
    "The keyed command recording an attempt's outcome, from the verb's run: :refused for a
     destroy the verb refused as not the session's own to remove, :failed for any other attempt
     that met that refusal."
    {:signature [:=> [:catn [:attempt :map] [:run :map]] :map]}))
