(ns canvas.coordinator.source.core
  "Self-spec: the source substrate — the registry, the per-source state, the manual queue, and
   the routing that turns an arrival into a fire request."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :as cstate :refer [Path]]
            [canvas.coordinator.record.triggers :refer [Trigger]]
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
   naming it. A trigger's :source map with the trigger's :project added: a map carrying its
   plugin's :type and its :project, and beside them whatever keys that type needs, which the
   plugin's own :schema states (the map is open). A clutch-wide plugin's config — one source
   started once for the clutch, whatever project files the triggers on it — carries no :project."
  [:map [:type :keyword] [:project {:optional true} :project/id]])

;; ---------------------------------------------------------------------------------------------
;; The event and its payload union — the one schema deliver! parses against.
;;
;; Declared here whole so the union reads in one place. In code each source plugin registers its
;; own slice as :events (register-source!), and the registry names none of them: adding a source
;; adds its variants by registering, not by editing this module's code.
;; ---------------------------------------------------------------------------------------------

(Kind EventId
  "An event's identity within its source-config: a non-blank string — one holding at least one
   character that is not whitespace — that is a function of the external change alone."
  [:and :string [:re #"\S"]])

(Kind Instant
  "A time an event carries that its consumers order or settle by: text that reads as an instant,
   such as 2026-01-31T09:00:00Z. deliver! refuses an event whose such field does not read."
  :string)

(Kind GithubPayload
  "What the `:github` source delivers, tagged by :kind. A merge carries its PR's merge time; an
   assignment change carries the issue's update time as GitHub reported it — for an issue GitHub
   no longer shows, the one its last complete listing reported — which issue intake orders by,
   an unassignment after an assignment of the same time. A merge-queue
   step carries GitHub's id and time for it, and a removal the reason GitHub gives."
  [:or [:map [:kind [:= "pr-merged"]] [:project :string] [:repo :string] [:pr :string]
             [:number :int] [:url :string] [:title :string] [:merged-at Instant]
             [:base {:optional true} :string]]
       [:map [:kind [:enum "issue-assigned" "issue-unassigned"]] [:project :string] [:repo :string]
             [:issue :string] [:number :int] [:url :string] [:title :string]
             [:updated-at Instant]]
       [:map [:kind [:= "merge-queue-step"]] [:project :string] [:repo :string] [:pr :string]
             [:number :int] [:step [:enum "added" "removed"]] [:queue-event :string] [:at Instant]
             [:reason {:optional true} :string]]])

(Kind NotionViewPayload
  "What the `:notion-view` source delivers, tagged by :kind. A page entering the view carries the
   normalised page — its own fields, then each property promoted to the top level beside
   :properties for trigger filters; a promoted property never replaces one of the payload's own
   fields. A linked page whose status changed carries the page's edit time, which notion-sync
   orders by, and the same sync facts a :notion-pages report of that
   edit carries — its status and its ball holders — so whichever of the two is recorded first
   decides the same sync action; it is for the Lane alone (:lane-only?), which resolves the page's
   workstream itself, since no payload carries nido's own state."
  [:or [:map [:kind [:= "page-entered"]] [:page-id :string] [:url :string]
             [:title [:maybe :string]] [:created-time :string] [:edited-time :string]
             [:properties [:map-of :keyword :any]] [:priority {:optional true} :any]]
       [:map [:kind [:= "page-status"]] [:lane-only? [:= true]]
             [:page-id :string] [:br :string] [:status [:maybe :string]] [:edited-time Instant]
             [:ballholders [:vector [:map [:id :string] [:name {:optional true} [:maybe :string]]]]]]])

(Kind NotionPagesPayload
  "What the `:notion-pages` source delivers: one variant, a linked page whose status or ball
   holders changed, with the edit time it was read at."
  [:map [:kind [:= "page-changed"]] [:project :string] [:page-id :string] [:edited-time Instant]
        [:status [:maybe :string]]
        [:ballholders [:vector [:map [:id :string] [:name {:optional true} [:maybe :string]]]]]])

(Kind SlackChannelPayload
  "What the `:slack-channel` source delivers: one variant, a qualifying top-level message."
  [:map [:kind [:= "message"]] [:adapter [:= :slack-message]] [:id :string] [:ts :string]
        [:channel :string] [:url [:maybe :string]] [:title :string] [:text :string]
        [:user [:maybe :string]]])

(Kind SlackEventsPayload
  "What the `:slack-events` source delivers: one variant, an owled thread — keyed by its root,
   its text the transcript, the reacted message's ts beside it."
  [:map [:kind [:= "thread-owled"]] [:adapter [:= :slack-message]] [:id :string] [:ts :string]
        [:reacted-ts :string] [:channel :string] [:url [:maybe :string]] [:title :string]
        [:text :string] [:user [:maybe :string]] [:once-per-ref? [:= true]]])

(Kind SessionFailurePayload
  "What the `:session-failure` source delivers: one variant, a due cause of kept start failures."
  [:map [:kind [:= "start-failures"]] [:adapter [:= :session-recovery]] [:id :string]
        [:title :string] [:cause :string] [:project :string] [:session :string]
        [:message :string] [:failures :string] [:count :string]])

(Kind DrainPayload
  "What the `:drain` source delivers, tagged by :kind (which replaces the :what it carried):
   the start of a planned slice, instances no slice's claim binds, or a failed census reading
   with its cause (a census with no recipe fires nothing)."
  [:or [:map [:kind [:= "start-slice"]] [:adapter [:= :drain]] [:id :string] [:project :string]
             [:drain :string] [:plan :int]]
       [:map [:kind [:= "instances-unbound"]] [:adapter [:= :drain]] [:id :string] [:project :string]
             [:drain :string] [:instances [:vector :string]]]
       [:map [:kind [:= "census-failed"]] [:adapter [:= :drain]] [:id :string] [:project :string]
             [:drain :string] [:cause [:enum :reading-failed :counter-failed :unreadable :invalid]]
             [:detail :string]]])

(Kind MainPayload
  "What the `:main` source delivers: one variant, a project's main found at a commit other than
   the one last delivered, with when the pass read it."
  [:map [:kind [:= "main-moved"]] [:adapter [:= :main]] [:id :string] [:project :string]
        [:commit :string] [:observed-at :int]])

(Kind PhonehomePayload
  "What the `:phonehome` source delivers: a message a clutch handed off, its :kind the kind
   platform-phonehome carries."
  [:map [:id :string] [:kind :string]])

(Kind SchedulePayload
  "What the `:schedule` source delivers: one variant, the instant that came due, its id the
   instant itself as an ISO-8601 UTC string — a function of the cadence alone, so every observer
   of one instant names one event."
  [:map [:kind [:= "scheduled"]] [:id :string] [:project :string] [:instant :string]])

(Kind ReviewQueueNightlyPayload
  "What deliver! admits of the `:review-queue-nightly` source: a nightly run by its id. The source
   delivers none today — both its fires are direct-target envelopes it queues under keys of its own."
  [:map [:id :string] [:nightly [:= "true"]]])

(Kind Event
  "One external change as an adapter hands it to deliver!, tagged by :type — the source plugin
   that registered its payload union — and within that by its payload's :kind. This is the whole
   payload union: every event deliver! admits is one of these alternatives, and deliver! refuses
   (:rejected, quarantined) any value that is none of them. deliver! is the only place an event
   is parsed: everything after it — the queue, the drain, routing, trigger
   filters and templates, the Lane consumers, the retry rule — reads the admitted payload's
   fields as this schema states them and checks none of them again. Malli maps are open, so a
   variant's extra keys pass; only those named here are promised. A direct-target envelope
   (enqueue-keyed!, enqueue!) is not an event: deliver! never sees it, and its payload is its
   caller's, read only by the trigger it names."
  [:or [:map [:type [:= :github]]            [:source-config SourceConfig] [:event-id EventId] [:payload GithubPayload]]
       [:map [:type [:= :notion-view]]       [:source-config SourceConfig] [:event-id EventId] [:payload NotionViewPayload]]
       [:map [:type [:= :notion-pages]]      [:source-config SourceConfig] [:event-id EventId] [:payload NotionPagesPayload]]
       [:map [:type [:= :slack-channel]]     [:source-config SourceConfig] [:event-id EventId] [:payload SlackChannelPayload]]
       [:map [:type [:= :slack-events]]      [:source-config SourceConfig] [:event-id EventId] [:payload SlackEventsPayload]]
       [:map [:type [:= :session-failure]]   [:source-config SourceConfig] [:event-id EventId] [:payload SessionFailurePayload]]
       [:map [:type [:= :drain]]             [:source-config SourceConfig] [:event-id EventId] [:payload DrainPayload]]
       [:map [:type [:= :schedule]]          [:source-config SourceConfig] [:event-id EventId] [:payload SchedulePayload]]
       [:map [:type [:= :main]]              [:source-config SourceConfig] [:event-id EventId] [:payload MainPayload]]
       [:map [:type [:= :phonehome]]         [:source-config SourceConfig] [:event-id EventId] [:payload PhonehomePayload]]
       [:map [:type [:= :review-queue-nightly]] [:source-config SourceConfig] [:event-id EventId] [:payload ReviewQueueNightlyPayload]]])

(Module source-queue
  "The envelope queue every arrival waits in, one file per envelope, each with an identity.

   A directory rather than a channel, and that is the durability: an envelope written while the
   daemon is down is picked up on the next drain rather than lost. HIDES where envelopes, claims,
   taken identities and quarantined events are kept, and how a claimed envelope's thrown
   dispatches are kept — how often, the last refusal and when — until it retires, for intake
   status to list. A keyed envelope — every broadcast, and a
   direct-target one queued under a key — is admitted once per key: the key stays taken while it
   waits, while it is claimed and once it is retired, and where a key's envelope stands is read
   by prefix, and what waits is read without claiming it. An envelope is retired only once its
   dispatch returned; until then every dispatch pass takes it back."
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
     until it is retired. It reads back what admit! wrote and checks no event against a schema
     again; a file that does not read at all is quarantined."
    {:signature [:=> [:catn] [:vector Envelope]] :delegates [cstate/queue-dir quarantine-dir]})
  (Operation claimed
    "The envelopes claimed and not retired, by this host or one before it — taken back by every
     dispatch pass, in no order."
    {:signature [:=> [:catn] [:vector Envelope]] :delegates [quarantine-dir]})
  (Operation dispatch-threw!
    "Record that a claimed envelope's dispatch threw, with the refusal and when, durably beside its
     claim — counted once per thrown dispatch."
    {:signature [:=> [:catn [:envelope :map] [:refusal :string]] :any]})
  (Operation refused
    "Each claimed envelope whose dispatch has thrown, with how often, the last refusal and when —
     read by intake status whether or not the intake host runs."
    {:signature [:=> [:catn] [:vector [:map [:envelope Envelope] [:count :int] [:refusal :string] [:at :string]]]]})
  (Operation waiting
    "Every envelope pending or claimed, each with its identity, read without claiming or moving
     anything."
    {:signature [:=> [:catn] [:vector Envelope]] :delegates [cstate/queue-dir]})
  (Operation key-states
    "Each taken key with a prefix, and whether its envelope is pending, claimed or retired — read
     under the lock that orders drain and retire, so a key is reported in one state."
    {:signature [:=> [:catn [:prefix :string]] [:map-of :string [:enum :pending :claimed :retired]]]
     :delegates [cstate/queue-dir cstate/fired-keys-dir]})
  (Operation retire!
    "Retire a claimed envelope once its dispatch returned: a keyed one moves to fired-keys, which
     keeps its key taken; an unkeyed one is deleted. What was recorded of its thrown dispatches is
     dropped with the claim."
    {:signature [:=> [:catn [:envelope :map]] :any] :delegates [cstate/fired-keys-dir]})
  (Operation enqueue-keyed!
    "Queue a direct-target envelope under a key unless the key is taken; its identity is the key."
    {:signature [:=> [:catn [:key :string] [:envelope Envelope]] :map]
     :delegates [admit!]})
  (Operation enqueue! "Write an envelope into the queue under an id the queue gives it."
    {:signature [:=> [:catn [:envelope Envelope]] :any] :delegates [cstate/queue-dir]}))

(Module source-registry
  "The plugin registry and the push contract: sources register at load time, and the intake
   host starts each configured instance on deliver! — start!(source-config, deliver!) answering
   {:stop!} — and never calls into one to make it observe anything. HIDES how plugins are stored
   and looked up, the poller helper's cadence, cursor and half-open breaker, and how a delivered
   event is parsed and handed to the queue.

   Registration is idempotent so a reload replaces rather than duplicates — a source registered
   twice would poll twice and emit every event twice."
  {:child [SourceConfig]}
  (Operation register-source!
    "Register a source plugin {:type :schema :events :start!}: its config schema, its :events —
     the malli schema of its payloads, its slice of the union [Event] writes out (GithubPayload
     for :github, and so on), tagged by :kind with one variant per change it reports, each with
     its required fields — and start!, taking a source-config and deliver! and answering
     {:stop!}. A plugin registered :clutch-wide? is started once for the clutch, its configs
     carrying no :project, and deliver! admits its events without one. Idempotent."
    {:signature [:=> [:catn [:plugin [:map [:type :keyword] [:schema :any] [:events :any] [:start! :any]
                                            [:clutch-wide? {:optional true} :boolean]]]] :any]})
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
     release kept it under, when the typed key holds none and the untyped one holds this
     type's state — so a cursor survives the upgrade there, and a poller whose untyped state was
     another type's, or whose config-hash changed, starts afresh as the record accepts."
    {:signature [:=> [:catn [:source-config SourceConfig]] :string] :delegates [state-key config-hash]})
  (Operation admission-key
    "The key an event is admitted under: its source type, its source-config's hash and a hash of
     its event id — one per (source-config, event id)."
    {:signature [:=> [:catn [:event :map]] :string] :delegates [config-hash]})
  (Operation duration-ms "A duration like \"30s\", \"5m\" or \"2h\" in milliseconds, or nil."
    {:signature [:=> [:catn [:s [:maybe :string]]] [:maybe :int]]})
  (Operation advance!
    "Persist a step of the running pass's state at once — a cursor that must be durable before
     anything later in the pass can happen, such as a merge-queue hold. Each path it names is the
     poller helper's for the rest of the pass, as poll-pass! states."
    {:signature [:=> [:catn [:advance :any]] :any]})
  (Operation deliver-advancing!
    "Deliver an event and advance the running pass's persisted state with it once deliver!
     answered other than :failed, the event and its advance persisted as pending before the
     delivery — so the state an adapter compares its next observation with is never behind an
     event the queue holds, which every poller cursor needs. Each path it
     advances is the poller helper's for the rest of the pass, as poll-pass! states."
    {:signature [:=> [:catn [:deliver :any] [:event :map] [:advance :any]] [:enum :delivered :duplicate :rejected :failed]]})
  (Operation poll-pass!
    "One pass of a poller: skip while its breaker is open and cooling down, else first deliver
     again the pending event a stopped pass left and advance by it — while that delivery answers
     :failed the pending is kept and the adapter's pass does not run — then run the adapter's pass
     on its persisted state and persist what it answers through the one set of breaker rules —
     success closes, connectivity and rate limits never trip, auth opens at once, other errors
     open at the threshold — over what the pass persisted as it ran. The helper, not the adapter,
     owns every path a pass advanced through advance! or deliver-advancing!: what the pass answers
     is merged over its persisted state and those advances are applied again, in order, over the
     merge — so no adapter fallback, whatever state it rebuilds from, can move a delivered cursor
     back. An adapter moves such a path again only by another advance!.
     One pass at a time runs on a state-key, from its read to its write: a replacement instance's
     pass waits for a stopped instance's pass still in flight, and reads what it wrote."
    {:signature [:=> [:catn [:source-config :map] [:state-key :string] [:pass :any] [:opts [:? :map]]] :any]})
  (Operation await-worker!
    "Wait until a stopped instance's thread has ended, for at most a minute or the limit given; say
     on stderr that one still runs, and answer whether it ended."
    {:signature [:=> [:catn [:source-config :map] [:worker :any] [:limit-ms [:? [:maybe :int]]]] :boolean]})
  (Operation poller
    "The handle of a polling adapter's instance: a thread of its own runs its pass at once and
     then every :poll, until stopped. The host calls only :stop!, which starts no further pass,
     interrupts the one in flight and waits for its end, for a minute at most — poll-pass! keeps a
     replacement's pass from overlapping one that runs on."
    {:signature [:=> [:catn [:source-config :map] [:pass :any] [:opts [:? :map]]] :map]
     :delegates [poll-pass! duration-ms adopt-state! await-worker!]})
  (Operation emit-broadcast!
    "deliver!, the function every adapter is handed and the only place an event is parsed: parse one
     untrusted value against [Event] — a registered :type, a
     :source-config map, a non-blank string :event-id, and a :payload its plugin's :events union
     accepts — then admit the parsed event once per (source-config, event id). Answers, never
     throwing."
    {:signature [:=> [:catn [:event :map]] [:enum :delivered :duplicate :rejected :failed]]
     :delegates [lookup admission-key admit! quarantine!]}))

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
  "What the Notion source keeps of each page it polls: the per-page facts its snapshot holds,
   which its delivery cursor compares from one poll to the next."
  (Operation parse-priority-rank
    "The leading integer of a priority label, for ordering. A label without one sorts last."
    {:signature [:=> [:catn [:s [:maybe :string]]] :int]})
  (Operation page-facts
    "What a pass keeps of one normalised page: its status, priority rank, Ball Holder ids and
     people, title, ticket number and the edit time Notion stamped on it."
    {:signature [:=> [:catn [:p :map]] :map] :delegates [parse-priority-rank]})
  (Operation pages-snapshot "The per-page facts a poll observed."
    {:signature [:=> [:catn [:pages :any]] :map] :delegates [page-facts]}))
