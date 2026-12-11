(ns canvas.strata
  "Nido's declared strata: the levels of an area, at module grain, where they have been read.

   Bands say which packages may reach which. Strata say, inside and across them, which modules
   provide a vocabulary and which are written in it. They are declared area by area as a
   workstream reads the levels, never as a sweep, so most modules belong to none yet."
  (:require [fukan.common.vocab.code.stratum :refer [Stratum]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.report.model :refer [report-model]]
            [canvas.coordinator.record.standing :refer [record-standing]]
            [canvas.coordinator.record.drain :refer [record-drain]]
            [canvas.coordinator.record.establish :refer [record-establish]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.record.generation :refer [record-generation]]
            [canvas.coordinator.record.seats :refer [record-seats]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline]]
            [canvas.coordinator.lane.reentry :refer [lane-reentry]]
            [canvas.review.core :refer [review-analysis review-cache review-conformance review-loop
                                        review-prompts review-reconcile review-retreat]]
            [canvas.review.merge :refer [review-merge]]
            [canvas.review.passes :refer [review-launch review-layers review-pass
                                          review-stages review-verdict]]
            [canvas.review.record :refer [review-record]]
            [canvas.review.settled :refer [review-settled]]
            [canvas.review.tree :refer [review-tree]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.store :refer [core-store]]
            [canvas.core.writer :refer [core-writer]]
            [canvas.core.api :refer [core-api]]
            [canvas.core.feed :refer [core-feed]]
            [canvas.core.read :refer [core-read]]
            [canvas.core.client :refer [core-client]]
            [canvas.core.replica :refer [core-replica]]
            [canvas.core.local :refer [core-local]]
            [canvas.core.turn :refer [core-turn]]
            [canvas.core.ask-tool :refer [core-ask-tool]]
            [canvas.core.reconcile :refer [core-reconcile]]
            [canvas.core.job :refer [core-job]]
            [canvas.platform.launch :refer [platform-launch]]
            [canvas.platform.enclosure :refer [platform-enclosure]]
            [canvas.coordinator.agent :refer [coordinator-agent]]
            [canvas.ui.surface :refer [ui-stylesheet ui-components-state ui-components-row
                                       ui-components-ask ui-components-chat ui-components-dialog
                                       ui-components-control]]))

;; ── the record machinery, floor first ────────────────────────────────────────

(Stratum record-vocabulary
  "Typed ledger records: what each kind may carry when it is written, and the era an older one is
   read in. A caller validates or parses a record and never names a schema tier."
  {:provided-by [coordinator-report]})

(Stratum record-model
  "Any record read as one model of elements and claims, whatever era it was written in; models
   overlaid and combined by id, and a combination is a model again; and which of a survey's
   claims a design laid over it rests on."
  {:provided-by [report-model]
   :rests-on    [record-vocabulary]})

(declare core-commit core-rules job-launch job-client)

(Stratum ledger
  "A workstream's identity and entries, appended only when the cross-record checks hold — the
   baseline a design cites, every health observation routed, a seam's phase planned — each append
   committed as a core command after the ledger it was checked against, and read back by kind."
  {:provided-by [record-workstream record-generation]
   :rests-on    [record-model record-vocabulary core-commit]})

;; ── what the records mean, above the ledger ─────────────────────────────────

(Stratum record-status
  "Whether a record still holds: a design decidable, buildable or cleared — cleared once the
   premises it rests on are confirmed — a baseline verified, a goal live — and what stops it, with
   the seqs that decide it. The one reading of what a retraction unseats. And what a drain's
   records say now — every reading record-drain's interface offers of a drain — and a slice's
   drain and recipe version, and whether its landing is under way, joined from its units, and a
   drain's position, joined from whether its slices stand landed. And
   what an Establish workstream's records say — every reading record-establish's interface offers
   of an Establish workstream."
  {:provided-by [record-standing record-drain record-establish]
   ;; record-model directly: standing asks which survey claims a design rests on itself, not
   ;; through the ledger.
   :rests-on    [ledger record-model record-vocabulary]})

(Stratum workstream-position
  "Where a workstream is, what it owes next and in which mode, who owes it, whether nido's recipe
   runs on it and whether a person's pause stands — read off the records' standing and the arc
   they travelled. Whether anything is working on it is not offered here: the core says what runs,
   and view-activity reads it beside these record facts. What the board, attach and the driver
   are written in."
  {:provided-by [lane-pipeline lane-reentry]
   :rests-on    [record-status ledger record-vocabulary]})

(Stratum seats
  "A workstream as the seats an embodiment may occupy: one per id the current generation fixes, or
   the generation's one whole seat while it fixes none, each with the interface the governing design gives it once a design of the generation states it, its
   open tensions and the accords that settled others; the generation it belongs to and what that
   generation inherited. What occupancy and every embodiment are written in."
  {:provided-by [record-seats]
   :rests-on    [record-status ledger record-model record-vocabulary]})

;; ── the review machinery, floor first ────────────────────────────────────────
;;
;; Two levels, and only two: the language the review programs are written in, and the programs.
;; What a program is made of — its prompts, its steps, its readings — sits at the program's level,
;; however many modules it takes; a module boundary is not a level.
;; review-report, review-provenance, review-render and review-frontend belong to none, because a
;; run's record and its display are an output sink, and a sink is not a level: the report folds the
;; programs' own phases and statuses, so it is written in their vocabulary, not they in its.
;; review-digest belongs to none, because a helper everything calls is not one either.

(Stratum review-language
  "What every review program is written in: rounds of a pipeline run to a terminal status, its
   findings told apart across rounds by the identity the program's caller passes, and a reviewer
   opened as a child Job over a prompt and an answer schema — the agent chosen for it, or the one
   that stands in for it — with why none could be run.

   Two primitives side by side, neither written in the other, and one level because the programs
   are written in both: a record round runs its rounds on the engine and judges through the
   launch, and the diff review is run by the engine and judges through the launch."
  ;; job-client: the launch opens its reviewer as a Job owned by the review's Job and awaits it,
  ;; which job-launch alone cannot express — it starts Attempts already owned and admitted.
  {:provided-by [review-loop review-launch]
   :rests-on    [job-client job-launch]})

(Stratum review-programs
  "The review programs a task or the daemon runs: the diff review over a stack, the baseline and
   design rounds, a forked unit's design merged back into its parent's, and a finished or orphaned
   run settled. Nothing else in the review machinery is written in them."
  {:provided-by [review-stages review-layers review-cache review-conformance review-prompts
                 review-pass review-verdict review-record review-settled review-retreat
                 review-merge review-analysis review-reconcile review-tree]
   ;; job-client directly: the programs open their own agents — the warden, the fixer, the
   ;; amender and the verdict judge — as child Jobs of the review's Job, read a finished call's
   ;; log and state their budgets in its vocabulary (stages.clj:4618,6796, record.clj:7577,
   ;; verdict.clj:2027). None of those is what review-language offers, which is a reviewer over a
   ;; prompt and an answer schema; a fixer and an amender write, so neither is one.
   ;; job-launch directly: the programs read the tree they review — a stack's layers, a produced
   ;; tree, a settled run's revisions — through jj and git, each a bounded call in the program's
   ;; own Enclosure (layers.clj, tree.clj, settled.clj). A bounded call is no Job, so job-client
   ;; does not offer it; before the launcher took every start they made those calls themselves.
   :rests-on    [review-language job-client job-launch record-status ledger record-model record-vocabulary]})

;; ── the dashboard's visual language, floor first ─────────────────────────────
;;
;; The pages above these levels — ui-views, and the component catalog — belong to none, because
;; nobody has read the levels inside a page: the composition of a page and the reading of a
;; ledger record are both still in ui-views, and until that is read apart a stratum over it
;; would be a declaration nobody derived.
;;
;; ⚠ The floor's vocabulary is consumed by CLASS NAME, not by require: a block's markup writes
;; `pos-you` and the stylesheet decides what that means, so the extracted call graph shows no
;; edge from a block to ui-stylesheet. The level is real — the two levels above write no class
;; rule, and every colour and font size they state is one of its custom properties; the inline
;; layout attributes the markup already carries stay with it — and the law that checks
;; edges has nothing here to check. Its :rests-on edges are a statement of what is written in
;; what, not a constraint on anything the extractor can see.

(Stratum ui-visual-language
  "The dashboard's visual language: nido's token values — colour, type, spacing, radius, shadow
   and motion — which the UI library emits as the one :root block; every class rule no block
   registration carries: the state marks', the pages', and those blocks and pages share; and the
   house controls, the functions that write the control classes beside the one rule that styles
   each. Its interface is the tokens, the class rules markup names, and the control functions
   that write those classes. The blocks and pages above are written in its vocabulary: every
   control they show is one of its functions, and every spacing they set is one of its classes or
   tokens, with no inline literal reaching past it. ui-registry assembles it with every
   registration's rules once, and every chrome that renders dashboard markup emits what it holds."
  {:provided-by [ui-stylesheet ui-components-control]})

(Stratum ui-state-marks
  "A workstream's state as a reader sees it — the words each facet is said in, and the mark that
   says it: a glyph or a chip in its semantic colour, with its words in a title. The level the
   rows and the pages say a position, a next stage, an owner, an arc stage and an arc stage's mark
   in, and the reason no surface can word one twice."
  {:provided-by [ui-components-state]
   :rests-on    [ui-visual-language]})

(Stratum ui-blocks
  "The composable regions a page is built from, each a block value registered with the UI library:
   a scannable list row, one Ask offered for answer, a chat panel over a transcript and a dialog —
   each rendered over props, the explicit context and the caller's router, reading nothing. The level the
   dashboard's pages and its component catalog are both written in, which is what lets the
   catalog be a preview of the app rather than a second implementation of it. A registration's
   rules are the layout of the region it composes; the controls inside it are the visual
   language's, one level down."
  {:provided-by [ui-components-row ui-components-ask ui-components-chat ui-components-dialog]
   :rests-on    [ui-state-marks ui-visual-language]})

;; ── starting a process ──────────────────────────────────────────────────────
;;
;; Below the core, in Platform, because every band that needs a process reaches it. A process sits
;; on two axes — whose it is (a recorded Owner, in its Enclosure, or the desk's unrecorded
;; lifetime on a machine that holds no clutch) and what ends it (its awaiting Launcher, its
;; Session, its Enclosure, its caller's process, or its deadline). The drivers belong to none —
;; each implements the Enclosure port, and nothing is written in what one does.

(Stratum job-launch
  "A process started through one seam, on two independent axes. Whose it is: a recorded Owner the
   recorder port confirms durable, the process placed in that Owner's Enclosure, a bounded call in
   its caller's; or, for the desk alone on a machine that holds no clutch, the desk's own
   unrecorded lifetime, in no Enclosure. What ends it: the Launcher awaiting it to one outcome (a
   one-shot Job's Attempt); its Session (a session service Job's Attempt, awaited by none and
   watched against no clock); its Enclosure, and its caller's process where the caller asks (an
   owned process that is no Attempt, each of its standard streams kept, piped back to its caller
   to be spoken to over, or inherited); the desk's end (its tethered process); or its deadline (a
   bounded call). Live processes moved into an Enclosure; an Enclosure's members listed,
   ended and sampled. What core-outside, job-client, session-service, the desk and whatever starts
   a Session's chat or a clutch's service are written in."
  {:provided-by [platform-launch platform-enclosure]})

;; ── the coordination core, floor first ──────────────────────────────────────
;;
;; core-buffer belongs to none: the dispatcher is an application program written in
;; core-commit's commands and core-rules' Job decisions, and nothing is written in
;; what it does. core-release, the daemon's program, is what core-outside is written for.
;; The provider adapters (executor-claude, executor-codex) and executor-registry belong to none
;; either: each adapter implements the ports core-turn and coordinator-agent define, the registry
;; only wires them, and nothing is written in what they do.

(Stratum core-rules
  "What a workstream, a UnitOfWork, a Job and an ask may be and how each changes: a command decided against current state to events or a refusal, an event
   folded into state. Pure."
  {:provided-by [core-domain core-job]})

(Stratum core-persistence
  "Committed state: each command's events made durable as one transaction of facts in the log,
   refused where the store's own constraints are broken, and every state the fold of its stream's
   facts. A workstream's work-record entries are kept by seq in blobs their facts name, so their
   content is read by seq and never carried in state."
  {:provided-by [core-store]
   :rests-on    [core-rules]})

(Stratum core-commit
  "Commands in, committed changes out: a keyed command submitted and answered with its committed
   outcome, committed state read, and the change feed subscribed to from a position. A process
   outside the daemon reaches it through core-client and keeps one copy of what it read in
   core-replica; core-local answers the same requests from
   memory for the bb test suite and the surface bench's measuring child."
  {:provided-by [core-writer core-api core-feed core-read core-client core-replica core-local]
   :rests-on    [core-persistence core-rules]})

(Stratum core-outside
  "The world nido does not own, as the core sees it: the Attempt of a Job the dispatcher admitted,
   of any executor, executed with one outcome, the ask an agent raises, the external effects a commit recorded attempted under their
   key, observations that carry their age and expire, and the reaper ending what no owner holds.
   What the core daemon's program, core-release, is written in beside core-commit: it starts the
   Attempt executor and the reaper and hands each commit to the executor."
  {:provided-by [core-turn core-ask-tool core-reconcile]
   :rests-on    [core-commit core-rules job-launch]})

(Stratum job-client
  "A Job of a named JobType opened from outside the core, owned by its caller's Owner, admitted by
   the core, its Attempt started through job-launch in the caller's process, and awaited to one
   answer, a value and never thrown: its typed output once it succeeded; its other terminal state
   — failed, aborted or cancelled — with the Outcome its Attempt ended with where one ran; or that
   nothing ran, because its budget was refused, or the core refused it, with its reason, or could
   not be reached, or its Attempt did not start, with the launcher's reason. A Job whose Attempt is started where it is
   handed, such as a Session's service Job, is answered once admitted, or with the core's refusal
   or unreachability, and a Session's down is committed for the program bringing it down, answered
   once committed or with the core's refusal or unreachability. And the recorder port, with the
   operator Enclosure, that a process outside the core binds job-launch to for an owned process
   that is no Job's Attempt: the level offers it because confirming that process's Owner durable
   is a core-commit read job-launch cannot make and its callers above may not, the same reach it
   makes for a Job's Attempt. What review-language's launch is written in."
  ;; core-commit for opening and admitting the Job as keyed commands; job-launch for its Attempt.
  {:provided-by [coordinator-agent]
   :rests-on    [core-commit job-launch]})

