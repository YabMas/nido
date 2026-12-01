(ns canvas.coordinator.control
  "Self-spec: `nido.coordinator.control` — daemon control, as its callers ask for it."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.daemon.brakes :as brakes]
            [canvas.coordinator.daemon.lifecycle :as lifecycle]
            [canvas.coordinator.record.triggers :as triggers :refer [Trigger]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Kind DaemonHealth
  "The rail dot: one state for `is anything wrong anywhere`, and when the daemon last spoke.

   A SEVERITY ladder, not a liveness predicate — it ranks an open breaker above a healthy
   daemon, so a single tripped trigger outranks everything. Reading it as go/no-go reported a
   healthy daemon as down whenever any unrelated trigger was tripped, which is why the question
   `will THIS envelope run` has its own answer."
  [:map [:state :keyword] [:heartbeat-at [:maybe :string]]])

(Module coordinator-control
  "The work plane's second facade: is the coordinator healthy, will this envelope run, pause it,
   resume it, clear a breaker, fire a trigger.

   Separate from the work facade because the subject is different. `work` is the vocabulary of
   workstreams, tickets and runs; nothing in it wants to know about a pid file. One facade
   answering two unrelated questions is how a facade becomes a junk drawer.

   The pure/impure split is deliberate and predates the namespace: the derivations came from the
   dashboard, where they were coordinator semantics wearing a UI namespace. The surfaces render
   what these return."
  {:child [DaemonHealth]}
  (Operation latest-landing
    "No landing waits on a restart: `nido:land` upgrades the core onto what it lands before it
     returns, so a surface has nothing to show."
    {:signature [:=> [:catn] [:map [:none :boolean]]]})
  (Operation daemon-health
    "Derive the rail state from already-read inputs. Pure."
    {:signature [:=> [:catn [:inputs :map]] DaemonHealth]})
  (Operation queue-blocker
    "Why a queued envelope for one trigger would NOT be processed, or nil when it will. The
     counterpart to the dot: same files, a different question. Pure."
    {:signature [:=> [:catn [:inputs :map]] [:maybe :keyword]]})
  (Operation read-daemon-health
    "Read the daemon's files and derive the rail state."
    {:signature [:=> [:catn] DaemonHealth]
     :delegates [daemon-health]})
  (Operation read-queue-blocker
    "Read the daemon's files and derive what, if anything, blocks an envelope for this trigger."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword]] [:maybe :keyword]]
     :delegates [queue-blocker]})
  (Operation coordinator-pid
    "The live coordinator's pid, or nil when no coordinator runs — what a host reading needs to
     find the coordinator's process among the others."
    {:signature [:=> [:catn] [:maybe :int]]})
  (Operation halted?
    "Whether the coordinator is paused."
    {:signature [:=> [:catn] :boolean]})
  (Operation halt-info
    "Why and when it was paused, or nil when it is running. Named for the question rather than
     for the file it reads."
    {:signature [:=> [:catn] [:maybe :map]]})
  (Operation halt!
    "Pause the coordinator, recording who and why."
    {:signature [:=> [:catn [:info :map]] :any]})
  (Operation resume!
    "Un-pause. Idempotent."
    {:signature [:=> [:catn] :any]})
  (Operation tripped-triggers
    "Every open breaker — auto-tripped or user-disabled, which is the set the daemon skips."
    {:signature [:=> [:catn] [:vector :map]]})
  (Operation clear-breaker!
    "Clear one trigger's automatic trip. A person's pause, and its note, stay: clearing a trip is a
     repair, and a pause is a decision only resume-trigger! undoes."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword]] :any]
     :delegates [brakes/record-success!]})
  (Operation resume-trigger!
    "Undo a person's pause on one trigger, and any trip with it — the explicit act a surface offers
     only for a trigger a person paused."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword]] :any]
     :delegates [brakes/enable!]})
  (Operation triggers-for
    "Every trigger a project declares. Unfiltered — the TUI's picker and the dashboard's form
     disagree about which subset they want."
    {:signature [:=> [:catn [:project ProjectName]] [:vector Trigger]]
     :delegates [triggers/load-for-project]})
  (Operation trigger-placeholders
    "The fields a fire form has to collect for this trigger."
    {:signature [:=> [:catn [:payload :string]] [:vector :keyword]]
     :delegates [triggers/placeholder-keys]})
  (Operation held-fires
    "Every fire a breaker held back that awaits a person's decision or its release, each with
     whether its trigger's breaker is open now ([held-fire-decided])."
    {:signature [:=> [:catn] [:vector :map]]
     :delegates [brakes/awaiting brakes/tripped?]})
  (Operation fire-held!
    "A person's Fire on one held fire: refused, writing nothing, while its trigger's breaker is
     open, when the trigger is no longer configured, or on a record not :held; else :firing, for
     the intake host to release ([held-fire-decided])."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword] [:identity :string]] :map]
     :delegates [brakes/decide! brakes/tripped? triggers/load-for-project]})
  (Operation discard-held!
    "A person's Discard on one held fire: :discarded, never dispatched; refused only on a record
     not :held ([held-fire-decided])."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword] [:identity :string]] :map]
     :delegates [brakes/decide!]})
  (Operation fire!
    "Queue an envelope at a trigger. Takes the three things a caller HAS rather than the envelope
     map four call sites were each building by hand — the queue's wire shape was leaking into
     two surfaces and a review loop. With a key the fire is idempotent: it queues once, and every
     later fire with that key queues nothing and says so."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword] [:payload :map]
                          [:key [:? :string]]] :any]}))
