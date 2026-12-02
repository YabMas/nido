(ns canvas.coordinator.daemon.brakes
  "Self-spec: the coordinator's safety brakes — `halt`, `pid`, `breakers`.

   Three modules and one subject: how the daemon is stopped, and how it notices it should be.
   Each is a file whose PRESENCE or CONTENT is the fact — nothing is held in memory, so a
   crashed daemon comes back to the same brakes it left."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.clock :as clock]
            [canvas.coordinator.record.state :as state]
            [canvas.platform.io :as io]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Kind HaltInfo
  "Why the coordinator was paused: by a person or by the machinery, optionally why, and when."
  [:map [:source :keyword]
        [:reason {:optional true} [:maybe :keyword]]
        [:note {:optional true} [:maybe :string]]
        [:halted-at {:optional true} :string]])

(Kind Breaker
  "One trigger's circuit state: consecutive failures, whether it auto-tripped, whether a person
   disabled it. The two halves are kept apart because a deliberate pause is a normal operational
   state and an auto-trip is a fault — collapsing them makes a long-standing manual pause mask a
   genuine new failure.")

(Module daemon-halt
  "The kill switch. Its PRESENCE is the halt; its contents say who and why.

   A file rather than a flag, because the thing that needs to survive is a decision made while
   the daemon was not running."
  {:child [HaltInfo]}
  (Operation halted?
    "Whether the coordinator is paused."
    {:signature [:=> [:catn] :boolean]
     :delegates [state/halted-path]})
  (Operation read-halt-info
    "Why and when, or nil when it is running."
    {:signature [:=> [:catn] [:maybe HaltInfo]]
     :delegates [halted? state/halted-path]})
  (Operation halt!
    "Pause the coordinator, stamping when."
    {:signature [:=> [:catn [:info HaltInfo]] :any]
     :delegates [state/halted-path clock/now-iso]})
  (Operation resume!
    "Un-pause. Idempotent — resuming a running coordinator is not an error."
    {:signature [:=> [:catn] :any]
     :delegates [halted? state/halted-path]}))

(Module daemon-pid
  "The background daemon's pid file, and whether the process it names is still there.

   Liveness is checked against the OS rather than trusted from the file: a pid file outlives a
   crash, so its presence proves nothing on its own."
  (Operation read
    "The pid on record, or nil when there is none or it is unreadable."
    {:signature [:=> [:catn] [:maybe :int]]
     :delegates [state/pid-path]})
  (Operation write!
    "Record a pid. The caller is responsible for it being the right one."
    {:signature [:=> [:catn [:pid :int]] :any]
     :delegates [state/pid-path]})
  (Operation delete!
    "Remove the pid file. Idempotent."
    {:signature [:=> [:catn] :any]
     :delegates [state/pid-path]})
  (Operation alive?
    "Whether the recorded pid is a live process — asked of the OS, not of the file."
    {:signature [:=> [:catn] :boolean]
     :delegates [read]}))

(Module daemon-breakers
  "Per-trigger circuit breakers: how a trigger that keeps failing stops being fired.

   Auto-trip and user-disable are stored separately and cleared together. Both stop the daemon
   processing that trigger, so the loop reads their union; only the auto half is a fault, so the
   health dot reads that alone."
  {:child [Breaker]}
  (Operation read-all
    "Every breaker on record."
    {:signature [:=> [:catn] :map]
     :delegates [state/breakers-path]})
  (Operation consecutive-failures
    "How many times in a row this trigger has failed."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword]] :int]
     :delegates [read-all]})
  (Operation tripped?
    "Whether this trigger's breaker is open — auto-tripped OR disabled by a person, because
     both stop the daemon processing it."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword]] :boolean]
     :delegates [read-all]})
  (Operation record-failure!
    "Count a failure, tripping the breaker at the threshold.

     One locked update rather than a read and a write: `bb nido:trigger:enable` clears breakers
     from a separate process while the loop is recording failures, and the surviving write is
     what decides whether the trigger fires at all."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword] [:max-failures :int]] :any]
     :delegates [state/breakers-path io/update-edn!]})
  (Operation record-success!
    "Clear the failure count and any auto-trip. A user disable SURVIVES a success — it was a
     decision, not a symptom."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword]] :any]
     :delegates [state/breakers-path io/update-edn!]})
  (Operation disable-by-user!
    "Pause a trigger deliberately, with a note. Persists across successes."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword] [:note :string]] :any]
     :delegates [state/breakers-path io/update-edn!]})
  (Operation enable!
    "Clear both the auto-trip and the user disable for one trigger."
    {:signature [:=> [:catn [:project ProjectName] [:trigger :keyword]] :any]
     :delegates [state/breakers-path io/update-edn!]})
  (Operation take-projects!
    "Remove every breaker record of the named projects' triggers and answer them as they were —
     split's half in the clutch it moves them out of. Other projects' records are untouched."
    {:signature [:=> [:catn [:projects [:sequential ProjectName]]] [:vector Breaker]]
     :delegates [state/breakers-path io/update-edn!]})
  (Operation put-records!
    "Add breaker records exactly as take-projects! answered them, so a trigger stopped where it
     was stays stopped — split's half, in a child acting for the clutch they move into. Refuses,
     adding none, when this clutch already holds a record for one of their triggers."
    {:signature [:=> [:catn [:records [:vector Breaker]]] :any]
     :delegates [state/breakers-path io/update-edn!]})
  (Operation tripped-triggers
    "Every open breaker — the set the daemon skips."
    {:signature [:=> [:catn] [:vector :map]]
     :delegates [read-all]})
  (Operation auto-tripped-triggers
    "Only the breakers that tripped on failures. The alarm-worthy set: a deliberate pause is not
     a fault, and must not be able to mask a genuine new one."
    {:signature [:=> [:catn] [:vector :map]]
     :delegates [read-all]}))

(Kind HeldFire
  "A first fire a trigger's breaker held back, kept for a person to decide: its project, trigger
   and envelope identity — the record's key — the item's ref, the payload, when it was held, and
   one state of :held, :firing, :fired, :discarded or :superseded."
  [:map [:project :keyword]
        [:trigger :keyword]
        [:identity :string]
        [:ref {:optional true} [:maybe :string]]
        [:payload :map]
        [:held-at :string]
        [:state [:enum :held :firing :fired :discarded :superseded]]])

(Module daemon-held-fires
  "What an open breaker held back, waiting for a person: one record per (project, trigger,
   envelope identity) under the coordinator's home, apart from the source queue, the retry store
   and every adapter's state ([breaker-holds-first-fire]).

   Nothing here fires anything. A person's Fire marks a record :firing, and the intake host
   releases it ([held-fire-decided]); a newer identity for the same item supersedes it
   ([held-fire-superseded])."
  {:child [HeldFire]}
  (Operation hold!
    "Store a fire the breaker held back. Answers :held, or :repeat — writing nothing — when its
     identity already holds a record in any state."
    {:signature [:=> [:catn [:fire :map]] [:enum :held :repeat]]
     :delegates [state/coordinator-dir io/update-edn! clock/now-iso]})
  (Operation record
    "The held record of one (project, trigger, identity), or nil."
    {:signature [:=> [:catn [:project :any] [:trigger :any] [:identity :string]] [:maybe HeldFire]]})
  (Operation awaiting
    "Every record awaiting a decision or its release — :held and :firing — oldest held first."
    {:signature [:=> [:catn] [:vector HeldFire]]})
  (Operation supersede!
    "Make every :held and :firing record of an item under a trigger, other than the newer
     identity's own, :superseded by that identity. An item with no ref supersedes nothing."
    {:signature [:=> [:catn [:project :any] [:trigger :any] [:ref [:maybe :string]] [:identity :string]] :any]
     :delegates [io/update-edn!]})
  (Operation decide!
    "A person's decision on a :held record: :fire makes it :firing, :discard makes it :discarded.
     Answers the record written, or {:refused why} — writing nothing — on a record not :held."
    {:signature [:=> [:catn [:project :any] [:trigger :any] [:identity :string] [:decision [:enum :fire :discard]]] :map]
     :delegates [io/update-edn! clock/now-iso]})
  (Operation fired!
    "Make a :firing record :fired, once the intake host's dispatch of it returned without the
     breaker holding it again."
    {:signature [:=> [:catn [:record HeldFire]] :any]
     :delegates [io/update-edn! clock/now-iso]}))
