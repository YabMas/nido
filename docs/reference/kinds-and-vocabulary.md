# Kinds and the domain vocabulary

Every name in a signature is a word of one of two kinds. A word of nido's domain is a word of its
Lexicon vocabulary (`nido.domain.model`, one namespace per noun under `nido.domain.`). A shape
that is no part of the domain is a fukan `Kind` declared in `canvas/`. Both are written the same
way, under one convention:

- **One value passes as its attribute.** `[:=> [:catn [:project :project/id] [:ws-id
  :workstream/id]] Path]`. The parameter's name is local and carries no meaning.
- **An entity is declared once, whole, in the vocabulary.** Every attribute it has is declared
  there, whoever reads it.
- **A use declares the view it needs.** A signature that passes a whole record, or part of one,
  names a view declared by the module that uses it and qualified by that module's namespace
  (`:board/workstream-row`, `:control/owed-session`), as fukan's one way says. A view is the
  use's selection of an entity. It never stands in for the entity, and the entity is never
  declared as a view.
- **An entity's identity is `<entity>/id`.** `:project/id` holds the name a project was
  registered under.

Kind is left to shrink: it keeps the shapes that are no part of the domain. Every domain word
that is still a Kind is listed below as owed to the vocabulary.

## The nouns are the Factory's

The vocabulary uses the names the Factory design settled (ws-20261205-0d3cbd;
`canvas/core/job.clj`, `canvas/core/domain.clj`, `canvas/platform/enclosure.clj`,
`canvas/claims/factory.clj`):

- **The nouns:** WorkStream, UnitOfWork, Job (a static goal, with Attempts), Attempt, Session,
  Recipe, Pipeline and Enclosure.
- **Held and Starved** are distinct Job states: Held waits on the person, Starved on capacity.
- **Run and Turn name no entity.**

| word | Factory source | in the vocabulary |
|---|---|---|
| UnitOfWork (`:unit-of-work/*`) | `UnitOfWork` Kind, canvas/core/job.clj; `factory-vocabulary` claim | renamed from Unit (`:unit/*`) |
| Session (`:session/*`) | `Owner` and `session-enclosure`, canvas/core/job.clj and claims/factory.clj | now an entity: was a value shape embedded in Unit |
| Attempt (`:attempt/*`) | `Attempt` Kind, canvas/core/job.clj | new entity, as the core's Job machine holds it |
| `:job/latest-attempt` | `Attempt` `:n` | renamed from `:job/attempt`, a count, so that `:job/attempts` names the Attempts |
| `:job/machine` | `JobState`, canvas/core/job.clj | realigned: `:running` replaces `:admitted`, which no Job state is |
| Recipe, Pipeline | `Pipeline` Kind; Recipe in canvas/core/domain.clj | not declared: a workstream's state holds neither |
| Enclosure | canvas/platform/enclosure.clj | not declared: a workstream's state holds none; an Attempt names its Enclosure by id |

## Moved to the vocabulary (D7, 2026-12-13)

| Kind | word | entity |
|---|---|---|
| `ProjectName` | `:project/id` | Project. Its shape is `[:or :keyword :string]`: a keyword where it is addressed, a string where the core stores it. |
| `WorkstreamId` | `:workstream/id` | Workstream |
| `SessionName` | `:session/name` | Session: the work episode's name |
| `InstanceId` | `:session/instance-id` | Session: the runtime instance its services run as |

## Left as Kinds on purpose

- **`RunId`, `RunStatus`: legacy.** The Factory dropped Run, and the core's own run streams read
  as UnitOfWorks with no workstream (`legacy-names-upcast`). Live code still writes and reads
  run directories under `runs/`:
  - `bb nido:review` mints one per review loop (`tasks/nido_review.clj`, `cstate/run-dir`);
  - the review queue's plans are kept by run id (`record/review_queue.clj`);
  - `lane/runs_clean.clj`, `record/loop_import.clj` and the clutch split read them.

  They are not modelled.
- **`TicketId`, `Ticket`: the Notion edge.** A ticket belongs to the Notion integration's region,
  not the core's. That region may get a vocabulary of its own later.

## Domain, still a Kind: owed to the vocabulary

These name things of nido's domain.

- **Values, owed as attributes:**
  - `JobState`, `TerminalState`: `:job/machine`.
  - `Stage`, `WorkstreamStatus`: a workstream's position.
  - `EntryKind`: a ledger entry's kind.
  - `EventId`: an arrival's id.
  - `SeatId`.
  - `Role`, `WorkRole`: who spent.
- **Whole records.** Each one's entity is owed in full to the vocabulary. Each signature passing
  one then names a view its own module declares.
  - **Factory:** `Job`, `Attempt`, `UnitOfWork`, `Owner`, `Binding`, `Admission`, `Pipeline`,
    `Enclosure`. The vocabulary already declares Job, Attempt, UnitOfWork, Session and Binding;
    each of these Kinds becomes core-job's view of its entity.
  - **Work:** `Workstream`, `WorkstreamUnit`, `UnitSession`, `Session`, `Ask`, `Watch`,
    `Landing`, `QueuedMerge`, `MergeProposal`.
  - **Records:** `LedgerEntry`, `LedgerEvent`, `Finding`, `ReviewReport`, `Claim`, `Lease`.
  - **Intake:** `Trigger`, `Envelope`, `FireRequest`, `Event`, the `*Payload` shapes.
  - **Failures:** `SessionFailure`, `Casualty`, `CasualtyRecord`.
  - **Readings of them:** `RegistryEntry`, `WorkstreamRow`, `Gate`, `Need`, `Activity`,
    `Standing`, `Outcome`. These are already views. They are owed only their module-qualified
    names once their entities are declared.
  - **Costs:** `AccountingRow`, `JobCost`, `JobFigures`, `UnitFigures`, `Rollup`.

## Not the domain: stays a Kind

- **Where things live, and secrets:** `Path`, `NotionToken`, `SlackToken`, `AppToken`, `Band`.
- **The host and its processes:** `EnclosureFact`, `HostReading`, `HostModel`, `ProcessKind`,
  `ShellResult`, `Exit`, `Started`, `Spawned`, `Streams`, `Launcher`, `BootHandoff`,
  `ServiceLifetime`, `Timeouts`, `BoundedTimeouts`, `WallClock`, `Resource`, `Image`.
- **Measuring:** `Point`, `SeriesPoint`, `Figure`, `Figures`, `Span`, `RowFact`, `Tokens`,
  `TokenKind`, `SpendTokens`, `SpendFigure`, `SpendInput`, `SpendModel`, `SpendOwner`,
  `SpendSide`, `MachineFacts`, `MachineInput`, `MachineModel`, `MachineWindow`.
- **Fukan and design readings:** `DesignConfig`, `DesignDocument`, `DesignDiff`, `CheckResult`,
  `DeclaredElements`, `Element`, `FukanRevision`, `LivenessInputs`, `LivenessReading`,
  `DomainReadings`, `Reading`, `ReadingScope`, `ReadResult`, `Vocabulary`, `VocabResult`,
  `View`, `Invariant`.
- **The dashboard and the TUI:** `ViewState`, `Screen`, `Place`, `Section`, `Block`, `Action`,
  `AnchorEntry`, `Labelled`, `PlanRow`, `FleetRow`.
- **Murmur and the core's wire:** `Delta`, `DeltaEntry`, `CoreRequest`, `Request`, `ReadReply`,
  `AppendResult`, `ApplyResult`, `CommandOutcome`, `Unavailable`, `Unreadable`, `Refusal`,
  `Conflict`, `Recorded`, `Handed`, `Waiter`, `SlotHold`, `Holding`, `Tethered`, `Lineage`,
  `Change`, `Observation`, `Message`, `Transcript`, `Conversation`, `Capabilities`, `Model`.
- **Plumbing:** `Effect`, `Profile`, `SessionContext`, `TestCommand`, `SourceConfig`,
  `NotionView`, `Lane`, `PhaseProgress`, `StepResult`, `ReplayResult`, `ExplainResult`,
  `KeptRecord`, `HeldFire`, `HaltInfo`, `Breaker`, `DaemonHealth`, `GateCpu`, `GateReading`,
  `GateStatus`, `Running`, `Ended`, `DownCommitted`, `ReleaseStanding`, `UpdateOutcome`,
  `Origin`, `Failure`, `Item`, `Unsettled`, `ReviveInput`, `JobAnswer`, `JobType`,
  `CallResult`, `WorkFacts`, `FlowSnapshot`, `Observed`, `EstablishActed`,
  `EstablishAppended`, `EstablishBirth`, `EstablishOutcome`.
