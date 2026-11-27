(ns canvas.coordinator.source.core
  "Self-spec: the source substrate — the registry, the per-source state, the manual queue, and
   the routing that turns an arrival into a fire request."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :as cstate :refer [Path]]
            [canvas.coordinator.record.triggers :refer [Trigger]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Kind Envelope
  "One thing that arrived, addressed. Two shapes: aimed at a project and trigger, or broadcast
   for the router to resolve. Everything the coordinator acts on enters as one of these, which
   is what lets a source be added without the daemon learning about it.")

(Kind FireRequest
  "An envelope resolved against a project's triggers — what will actually be run, and with what.
   The output of routing, and the input to spawning.")

(Kind SourceConfig
  "One configured instance of a source plugin: its type and whatever that type needs. Identified
   by a stable hash of itself, which is how its poll state survives a restart without anyone
   naming it.")

(Module source-registry
  "The plugin registry and the push contract: sources register at load time, and the intake
   host starts each configured instance on deliver! — start!(source-config, deliver!) answering
   {:stop!} — and never calls into one to make it observe anything. HIDES how plugins are stored
   and looked up, the poller helper's cadence, cursor and half-open breaker, and how a delivered
   event is parsed and handed to the queue.

   Registration is idempotent so a reload replaces rather than duplicates — a source registered
   twice would poll twice and emit every event twice."
  {:child [SourceConfig]}
  (Operation register-source! "Register a source plugin. Idempotent."
    {:signature [:=> [:catn [:plugin :map]] :any]})
  (Operation lookup "The plugin for a source type, or nil."
    {:signature [:=> [:catn [:type :keyword]] [:maybe :map]]})
  (Operation config-hash
    "A stable short hash of a source config, its type left out — the identity its events are
     admitted under, beside their type."
    {:signature [:=> [:catn [:source-config SourceConfig]] :string]})
  (Operation state-key
    "The key one source-instance keeps its state under — cursor, breaker, health: its type and its
     config-hash, so two source types configured alike keep a state each, and a changed config
     starts clean."
    {:signature [:=> [:catn [:source-config SourceConfig]] :string] :delegates [config-hash]})
  (Operation adopt-state!
    "The instance's state-key, its state carried over first from the untyped key an earlier
     release kept it under, so a cursor survives the upgrade."
    {:signature [:=> [:catn [:source-config SourceConfig]] :string] :delegates [state-key config-hash]})
  (Operation admission-key
    "The key an event is admitted under: its source type, its source-config's hash and a hash of
     its event id — one per (source-config, event id)."
    {:signature [:=> [:catn [:event :map]] :string] :delegates [config-hash]})
  (Operation duration-ms "A duration like \"30s\", \"5m\" or \"2h\" in milliseconds, or nil."
    {:signature [:=> [:catn [:s [:maybe :string]]] [:maybe :int]]})
  (Operation poll-pass!
    "One pass of a poller: skip while its breaker is open and cooling down, else run the
     adapter's pass on its persisted state and persist what it answers through the one set of
     breaker rules — success closes, connectivity and rate limits never trip, auth opens at once,
     other errors open at the threshold."
    {:signature [:=> [:catn [:source-config :map] [:state-key :string] [:pass :any] [:opts [:? :map]]] :any]})
  (Operation poller
    "The handle of a polling adapter's instance: a thread of its own runs its pass at once and
     then every :poll, until stopped. The host calls only :stop!."
    {:signature [:=> [:catn [:source-config :map] [:pass :any] [:opts [:? :map]]] :map]
     :delegates [poll-pass! duration-ms adopt-state!]})
  (Operation emit-broadcast!
    "deliver!, the function every adapter is handed: check one event against the event shape
     ({:type :source-config :event-id :payload}) and admit it once per (source-config, event id).
     Answers, never throwing, :delivered (durable), :duplicate (its identity already taken,
     nothing written), :rejected (malformed, kept in the quarantine) or :failed (nothing durable
     written) — and an adapter acks or advances past an event only on the first three."
    {:signature [:=> [:catn [:event :map]] [:enum :delivered :duplicate :rejected :failed]]
     :delegates [lookup admission-key]}))

(Module source-state
  "Each source config's own state file: its last poll snapshot, its watermark, its breaker.

   Filed under the config's hash rather than a name, so nothing has to be named and a config
   that changes materially starts from a clean watermark instead of skipping what it missed."
  (Operation sources-dir "Where source state lives."
    {:signature [:=> [:catn] Path]})
  (Operation state-path "One source config's state file."
    {:signature [:=> [:catn [:config-hash :string]] Path] :delegates [sources-dir]})
  (Operation read-state "A source's state, or nil when it has never polled."
    {:signature [:=> [:catn [:config-hash :string]] [:maybe :map]] :delegates [state-path]})
  (Operation write-state! "Persist a source's state."
    {:signature [:=> [:catn [:config-hash :string] [:state :map]] :any]
     :delegates [state-path sources-dir]})
  (Operation delete-state! "Drop a source's state."
    {:signature [:=> [:catn [:config-hash :string]] :any] :delegates [state-path]})
  (Operation list-state-hashes "Every source config that has state on disk."
    {:signature [:=> [:catn] [:vector :string]] :delegates [sources-dir]}))

(Module source-queue
  "The envelope queue every arrival waits in, one file per envelope, each with an identity.

   A directory rather than a channel, and that is the durability: an envelope written while the
   daemon is down is picked up on the next drain rather than lost. HIDES where envelopes, claims,
   taken identities and quarantined events are kept. A keyed envelope — every broadcast, and a
   direct-target one queued under a key — is admitted once per key: the key stays taken while it
   waits, while it is claimed and once it is retired. An envelope stays claimed until its dispatch
   returned, so one a stopped host left claimed is dispatched again in whole."
  {:child [Envelope]}
  (Operation admit!
    "Queue an envelope under a key unless the key is taken — waiting, claimed or retired.
     Queueing and taking the key are one write. Answers :delivered, :duplicate or :failed; never
     throws."
    {:signature [:=> [:catn [:key :string] [:envelope Envelope]] [:enum :delivered :duplicate :failed]]
     :delegates [cstate/queue-dir cstate/fired-keys-dir]})
  (Operation quarantine-dir "Where malformed files and rejected events are kept."
    {:signature [:=> [:catn] Path]})
  (Operation quarantine! "Keep a refused value with why it was refused, for a person to read."
    {:signature [:=> [:catn [:value :any] [:why :any]] Path] :delegates [quarantine-dir]})
  (Operation drain!
    "Claim every pending envelope and return them; a claimed one stays claimed, its key taken,
     until it is retired."
    {:signature [:=> [:catn] [:vector Envelope]] :delegates [cstate/queue-dir quarantine-dir]})
  (Operation claimed
    "The envelopes claimed and never retired, to be dispatched again when the host starts."
    {:signature [:=> [:catn] [:vector Envelope]] :delegates [quarantine-dir]})
  (Operation retire!
    "Retire a claimed envelope once its dispatch returned: a keyed one moves to fired-keys, which
     keeps its key taken; an unkeyed one is deleted."
    {:signature [:=> [:catn [:envelope :map]] :any] :delegates [cstate/fired-keys-dir]})
  (Operation enqueue-keyed!
    "Queue a direct-target envelope under a key unless the key is taken; its identity is the key."
    {:signature [:=> [:catn [:key :string] [:envelope Envelope]] :map]
     :delegates [admit!]})
  (Operation enqueue! "Write an envelope into the queue under an id the queue gives it."
    {:signature [:=> [:catn [:envelope Envelope]] :any] :delegates [cstate/queue-dir]}))

(Module source-events
  "Routing: one envelope becomes the fire requests it resolves to.

   Pure. A broadcast envelope resolves against every project's triggers, an addressed one
   against the project it names — and both answer with a vector, because one arrival can
   legitimately fire more than one trigger."
  {:child [FireRequest]}
  (Operation route "The fire requests an envelope resolves to."
    {:signature [:=> [:catn [:envelope Envelope] [:triggers-by-project :map]] [:vector FireRequest]]}))

(Module source-filter
  "Trigger filters over event payloads: map equality and set membership.

   Pure, and deliberately narrow — a filter language that could do more would be a place for
   logic to accumulate outside any namespace that could be tested."
  (Operation accept? "Whether an event satisfies every key of a filter."
    {:signature [:=> [:catn [:filter-map :map] [:event :map]] :boolean]}))

(Module source-notion-cache
  "A read model over the Notion source's own snapshots.

   The poller already persists what each page looked like; this reads those snapshots so the
   board can show a page's status without asking Notion again. Reading the source's state rather
   than re-querying is what keeps a board render off the network."
  (Operation parse-priority-rank
    "The leading integer of a priority label, for ordering. A label without one sorts last."
    {:signature [:=> [:catn [:s [:maybe :string]]] :int]})
  (Operation pages-snapshot "The per-page facts a poll observed."
    {:signature [:=> [:catn [:pages :any]] :map] :delegates [parse-priority-rank]})
  (Operation project-page-facts
    "Every page fact across a project's Notion sources, merged."
    {:signature [:=> [:catn [:project ProjectName]] :map]}))
