(ns canvas.coordinator.work
  "Self-spec: `nido.coordinator.work` — the single vocabulary every surface wraps."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.answers :as answers]
            [canvas.core.domain :as domain]
            [canvas.core.replica :as replica]
            [canvas.coordinator.lane.drive :as pipeline]
            [canvas.coordinator.lane.start :as start]
            [canvas.coordinator.lane.work :as lanes]
            [canvas.coordinator.reading.board :as board]
            [canvas.coordinator.reading.card :as card]
            [canvas.coordinator.reading.recovery :as recovery]
            [canvas.coordinator.record.standing :as standing]
            [canvas.coordinator.source.core :as queue]
            [canvas.coordinator.source.start-failures :as start-failures]
            [canvas.coordinator.record.triggers :as triggers]
            [canvas.coordinator.record.state :refer [Path RunId]]
            [canvas.coordinator.record.workstream :as workstream :refer [Workstream]]
            [canvas.coordinator.view.workstreams :as view]
            [canvas.coordinator.view.schedules :as schedules]
            [canvas.integration.notion :refer [NotionToken]]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.jj :as jj]
            [canvas.session.casualties :as casualties]
            [canvas.session.lifecycle :as lifecycle]
            [canvas.session.state :as sstate]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Kind Gate
  "A workstream that wants a person now: the category it needs them in (:needs — an ask, a
   landing, a system error), what it is waiting on, and the follow-actions available. Only an
   ask asks a question; a landing offers Land and a failed start Retry. A failed start's card
   whose kept failure start-failures' held answers under the release the clutch runs offers Retry
   all the same, and says the failure is held on a nido defect reported home.

   The gate is DERIVED, never stored: a workstream has one exactly while its activity answers
   :needs-you, in the category that activity names — the core's ask where it holds one, a stopped
   conductor's first, else a landing's Land, a failed start's Retry, or the move its position owes
   — so a gate cannot outlive the thing it was gating.")

(Kind GateReading
  "What reading every project's gates came to: the gates read, and, by project name, why a project's
   were not read (:unavailable), which then has none in :gates, or why whether its scheduled
   triggers are red is not known (:red-unknown), which has every other gate there. So an unread
   project is never mistaken for one with nothing to ask, nor a read one for an unread."
  [:map
   [:gates [:vector :map]]
   [:unavailable [:map-of :string :string]]
   [:red-unknown {:optional true} [:map-of :string :string]]])

(Kind Screen
  "The whole rendered state of a surface, from view-state alone. Pure: the same view-state always
   produces the same screen, which is what lets the TUI and the dashboard render the same board
   without either being the definition of it.")

(Module coordinator-work
  "The work plane's vocabulary: what the surfaces read, and every mutation they may make.

   ONE spine — intake, triage, ready, in-progress, done — with scratch folded in at in-progress
   and runs presented as autonomous sessions. Surfaces render and route; all model logic lives
   here, which is what stops a TUI and a dashboard disagreeing about what stage something is at.

   Ships as a PROJECTION over today's storage. Nothing here has its own records: every reading
   is derived from workstreams, sessions and the ledger, so the facade could be replaced without
   a migration."
  {:child [Gate GateReading Screen]}
  (Operation board-bands "The ordered stage bands the board shows: the work nido drives."
    {:signature [:=> [:catn [:grouped :map]] :any]})
  (Operation option-action? "Whether an action id names one of a blocker's options."
    {:signature [:=> [:catn [:action-id :any]] :boolean]
     :delegates [card/option-action?]})
  (Operation position-carrying-action?
    "Whether an action must be rendered with the ledger position it was derived from — the
     optimistic lock that stops two people deciding the same thing twice."
    {:signature [:=> [:catn [:action-id :any]] :boolean]
     :delegates [card/position-carrying-action?]})
  (Operation release-candidate?
    "Whether a position is a release candidate: Land offered, the person's move — on Needs you as a landing."
    {:signature [:=> [:catn [:position [:maybe :map]]] :boolean]})
  (Operation position
    "Where a workstream stands and whose move is next, placed as its board row is: a claim waiting on
     the person by what the project's main holds of it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]
     :delegates [board/place-claim]})
  (Operation awaiting-human
    "The stage a PERSON owes a position, or nil when the next move is nido's own. What makes a
     grant reachable: the round that decides a design runs as a task and parks nobody, so a
     workstream waiting to be approved has no parked session to be read from."
    {:signature [:=> [:catn [:position [:maybe :map]]] [:maybe :keyword]]
     :delegates [card/awaiting-human]})
  (Operation gate-actions "The follow-actions for a gate, from its stage and halt."
    {:signature [:=> [:catn [:stage :keyword] [:parked? :boolean] [:origin [:? :any]]
                            [:opts [:? :map]]] :any]
     :delegates [card/gate-actions]})
  (Operation asks-several?
    "Whether a report is a blocker asking more than one question — answered on its card, one answer
     per question, by :answer-questions."
    {:signature [:=> [:catn [:report [:maybe :map]]] :boolean]
     :delegates [card/asks-several?]})
  (Operation classify-origin "Where a workstream came from, from its raw record."
    {:signature [:=> [:catn [:ws Workstream]] :keyword]})
  (Operation with-shared-rows
    "Run a thunk with one read of each project's rows shared across it. The board asks two
     questions of the same rows, and this is what makes them one read rather than two."
    {:signature [:=> [:catn [:f :any]] :any]})
  (Operation traced-render
    "A render and everything it read of the core, so a surface can tell which commits change it."
    {:signature [:=> [:catn [:f fn?]] [:tuple :any :map]]})
  (Operation on-commit!
    "Call a listener with the stream key of every commit as the feed delivers it."
    {:signature [:=> [:catn [:id :any] [:f [:maybe ifn?]]] :any]})
  (Operation touches?
    "Whether a commit to any of some keys can change a render that read what a trace holds."
    {:signature [:=> [:catn [:reads :map] [:ks [:set :any]]] :boolean]})
  (Operation with-request-read
    "Run one render with one request read open across it: every history derivation inside it —
     session recovery and the reads within it — asks the core once
     for each project's runs and each workstream it reads."
    {:signature [:=> [:catn [:f :any]] :any]})
  (Operation newest-workstream
    "The id of a project's newest minted workstream the core holds, or nil."
    {:signature [:=> [:catn [:project :project/id]] [:maybe :string]]})
  (Operation list-workstreams "Every workstream of a project, as enriched rows on the spine."
    {:signature [:=> [:catn [:project :project/id]] [:vector :map]]
     :delegates [view/workstream-rows board/entry]})
  (Operation winding-down
    "Workstreams that are FINISHED and still holding a live session — the ones costing memory
     for work nobody is doing."
    {:signature [:=> [:catn [:project :project/id] [:live-names :any] [:rows [:? :any]]] [:vector :map]]
     :delegates [board/finished? board/wind board/still-live]})
  (Operation grouped "A project's workstreams grouped along the spine."
    {:signature [:=> [:catn [:project :project/id] [:live-names [:? :any]]] :map]
     :delegates [list-workstreams]})
  (Operation board-stamp
    "The held rows' version, moved only by a refresh that changed a row; a held row is kept
     while nothing its computation read has moved. A process that holds no rows gets a value
     equal to no other. Blind to what moves neither the core nor the disk: a session port gone
     dead."
    {:signature [:=> [:catn [:project :project/id]] :any]})
  (Operation hold!
    "Make this process hold its rows and start the sweep that keeps them: the surfaces that
     render the board over and over call it, and every board reading answers from what is held
     from then on. Idempotent; `{:sweep? false}` holds with no sweep thread."
    {:signature [:=> [:catn [:opts [:? :map]]] :any]})
  (Operation release!
    "Stop holding: drop every held row, so readings read the records again."
    {:signature [:=> [:catn] :any]})
  (Operation holding? "Whether this process holds its rows."
    {:signature [:=> [:catn] :boolean]})
  (Operation held?
    "Whether this process holds `project`'s rows yet: false until their first build — made on
     the sweep's thread — has finished, so a render that must not wait on it asks first."
    {:signature [:=> [:catn [:project :project/id]] :boolean]})
  (Operation refresh-list!
    "The list refresh the feed's catch-up and the TUI board make: every unsettled workstream, the
     rows whose own Notion page moved and any new workstream, each recomputed only when its stamp
     moved. Never closed history. No dashboard render makes it."
    {:signature [:=> [:catn [:project [:? :project/id]]] :any]})
  (Operation refresh-selected!
    "The selection refresh of one workstream's row alone, made by the feed for each workstream a
     core commit changes and by a dashboard POST that acted on it; every other row stays as held."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :any]})
  (Operation sweep!
    "One run of the sweep: every row, closed history included, recomputed if its stamp moved;
     the held casualty reading recomputed."
    {:signature [:=> [:catn] :any]})
  (Operation refused-sessions
    "Every unit session whose destroy was refused as not the session's own to remove, on any
     workstream or run of any project the core holds records of — closed and discarded ones, and
     projects no longer registered, included — with its workstream, unit, kept path and why it was kept: what the
     Operations page lists for as long as it reads refused."
    {:signature [:=> [:catn] [:vector :map]]})
  (Operation flaky-tests
    "Every test that passed only when rerun on a landing of a registered project, with its project
     and the landings it was seen on, the most recently seen first: what the Operations page lists."
    {:signature [:=> [:catn] [:vector :map]]})
  (Operation failed-upgrade
    "The upgrade a landing leaves owed that failed, with why, or nil: what the Operations page lists
     and a desktop notification says, since no workstream asks it."
    {:signature [:=> [:catn] [:maybe :map]]
     :delegates [domain/failed-upgrade]})
  (Operation shown-revivals
    "The casualties a render shows: the sweep's held copy while the process holds its rows,
     `owed-revivals` otherwise."
    {:signature [:=> [:catn] casualties/Unsettled]
     :delegates [owed-revivals]})
  (Operation latest-report "The workstream's most recent ledger entry."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]
     :delegates [board/latest-report]})
  (Operation environment "The workstream's current environment — the session of its last open unit the core has ready."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]
     :delegates [workstream/sessions]})
  (Operation holds
    "The three records that CURRENTLY hold for a workstream — what it is standing on right now,
     as against everything its ledger ever said. The design is the governing one."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :map]
     :delegates [workstream/latest-entry standing/governing-design]})
  (Operation workstream "Full detail for one workstream."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:selected-seq [:? :any]]] :map]
     :delegates [classify-origin holds latest-report environment workstream/read-ws workstream-qa board/with-status]})
  (Operation qa-report*
    "A workstream's QA report, derived on read and stored nowhere, from its QA reading, the plan it
     stands on and the walks it names: every plan step with what the newest counted walk recorded
     of it, who played each of the plan's roles in that walk, every counted walk's note — with its
     failing steps where a newer walk superseded it and it did not pass — the earlier walks that did
     not pass with their failing steps, whether the plan has Also check items, and
     the passed-steps tally — nil without a counted walk of a :product plan."
    {:signature [:=> [:catn [:reading :map] [:plan [:maybe :map]] [:walks [:map-of :int :map]]] [:maybe :map]]})
  (Operation workstream-qa
    "A workstream's QA as the surfaces read it: its QA reading, the plan it stands on, and the QA
     report composed from the entries that reading names, fetched by seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:reading [:? [:maybe :map]]]] :map]
     :delegates [qa-report* workstream/entry-at-seq]})
  (Operation qa-screenshot
    "A QA walk's screenshot by digest, for the dashboard to serve."
    {:signature [:=> [:catn [:digest :any]] [:maybe :map]]
     :delegates [workstream/screenshot]})
  (Operation gates "The workstreams of a project that want a person now."
    {:signature [:=> [:catn [:project :project/id]] [:vector Gate]]
     :delegates [list-workstreams board/entry]})
  (Operation replyable?
    "Whether a reply has someone to reach on a workstream: a session waiting on a person's reply,
     or a conductor's escalation owed the person's answer, whoever's session the work runs in."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :boolean]})
  (Operation gate
    "Full gate detail for one workstream, computed afresh on each call: the core's ask or stall for
     it, else the card the Needs you derivation makes of a row computed from its own records then,
     never of the held row; nil when it is not gating."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe Gate]]
     :delegates [board/row-gate]})
  (Operation conductor-failures
    "The conductor turns that failed since one last did not, oldest first, each with its reason
     in words and the last its run wrote to stderr when the core kept it."
    {:signature [:=> [:catn [:state [:maybe :map]]] [:vector :map]]
     :delegates [card/conductor-failures]})
  (Operation read-gates
    "Every registered project's gates: the core's asks — a stopped conductor among them, as a
     :system-error — one request per project, then every stall the core holds, as a :system-error
     offering Wake, read from the core's state and the workstream's records whatever rows this
     process holds, then the cards of the rows this process already
     holds whose activity answers :needs-you with no core ask beside them — a landing, a failed
     start, a move their position owes — building no row — the boundary where each project's core
     reply becomes its outcome, its gates or its reason in :unavailable. A workstream its ledger
     settled is on no list, as its board row reads it settled, whatever the core still holds open.
     Last, one :system-error card per red scheduled trigger, which is no workstream's: it names the
     trigger, the subject its failed run reported and the subject of its newest completed run
     before it, and links to the schedules page."
    {:signature [:=> [:catn] GateReading]
     :delegates [classify-origin workstream/record-of-state board/entry board/core-gate start-failures/recoveries-in-core
                 start-failures/kept-index start-failures/running-release recovery/held-start? answers/of
                 answers/settled schedules/red card/red-schedule-gate]}
    (Claim unknown-red-is-said-beside-the-gates
      "While whether a project's scheduled triggers are red is not known, read-gates names it in :red-unknown, with why, and not in :unavailable, and still answers every other gate it read of that project."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation needs-kind
    "The kind a gate is counted under."
    {:signature [:=> [:catn [:gate :map]] :keyword]
     :delegates [card/needs-kind]})
  (Operation all-gates
    "The gates read-gates reads: every project's the core answered for."
    {:signature [:=> [:catn] [:vector Gate]] :delegates [read-gates]})
  (Operation default-target "Where a new or promote gesture lands by default."
    {:signature [:=> [:catn [:project :project/id] [:action :keyword]] :keyword]})
  (Operation set-stage!
    "Move a workstream to a stage. THE single mutation behind every board gesture — one place
     that writes the spine, so a surface cannot invent a transition. A choice naming the stage
     already stored is still recorded, since status reads choices off the ledger."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:target :keyword]] :any]
     :delegates [workstream/advance-stage!]})
  (Operation dismiss! "Take a workstream off the radar, recording that it was dismissed."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :any]
     :delegates [workstream/dismiss!]})
  (Operation restore! "Undo a dismissal, making the ticket re-triable."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :any]
     :delegates [workstream/restore!]})
  (Operation closed-with-asks "The workstreams of a project the core holds closed with an ask still open on them."
    {:signature [:=> [:catn [:project :project/id]] [:vector :map]]})
  (Operation settle-closed! "Withdraw what a closed workstream still asks and end the turns waiting on it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :any]})
  (Operation apply!
    "Accept a triage verdict — execute its writes, then record the acceptance on the ledger,
     and only then start any drive the verdict begins. Resumes nobody. `opts` is what a gate click carries and a CLI apply does not: the ledger position
     the button was rendered at, which a stale click is refused against, and the index of the
     solution direction the human chose."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:opts [:? :map]]] :any]})
  (Operation conclude!
    "Carry a concluded Slack proposal out before anyone accepts it: file the product ticket and
     link it in the thread, or post the doubt mentioning its owner. A thread's verdict proposing
     several tickets is carried out by giving each its own workstream and concluding that. Never
     starts a drive."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :map]})
  (Operation resolve-gate!
    "Apply a gate follow-action. Position-carrying actions check the ledger has not moved, which
     is what makes two people clicking the same button safe. An action the core answers — an
     option, a reply or a withdrawal of a question, Wake, Land, Retry, Promote, Done, Drop — is
     sent to it as the person's keyed command (`core-resolve!`). An option, a reply or a
     withdrawal never reaches a machine failure; Wake answers a stopped conductor's stop, and
     otherwise wakes a stalled conductor with :wake-conductor."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:action-id :any]
                            [:payload [:? :any]]] :map]
     :delegates [set-stage!]})
  (Operation open-target "Where opening a workstream lands — on a unit's session the core has ready, an open unit's first."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]
     :delegates [workstream/sessions]})
  (Operation facet-dimensions "The facet keys available for a source in a project."
    {:signature [:=> [:catn [:project :project/id] [:source [:? :any]]] :any]})
  (Operation grouped-rows "Every row in a grouped map, flat."
    {:signature [:=> [:catn [:grouped :map]] :any]})
  (Operation facet-values "The distinct values a facet takes across a project."
    {:signature [:=> [:catn [:project :project/id] [:k :keyword]] :any]})
  (Operation facet-match? "Whether a row satisfies every active facet selection."
    {:signature [:=> [:catn [:facet-filter :map] [:row :map]] :boolean]})
  (Operation live-session-names
    "The sessions of a project that are up, as the core last committed it. Of the sessions named
     alone, when some are."
    {:signature [:=> [:catn [:project :project/id] [:names [:? [:set :string]]]] :any]
     :delegates [domain/session-members-up replica/project]})
  (Operation owed-revivals
    "The unsettled casualties a person is owed a revive of, one per workstream: each whose
     workstream is open and no drain's slice and holds a session a person works in — an open unit
     no trigger opened: the one the runtime was registered under, else the activation's, else the
     only one, never a guess among several — carrying that session."
    {:signature [:=> [:catn] casualties/Unsettled]
     :delegates [casualties/unsettled workstream-of-session workstream/read-ws workstream/closure workstream/units
                 workstream/sessions lifecycle/session-coords]})
  (Operation bring-down! "Down every session of a workstream's units that runs."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :any]
     :delegates [workstream/sessions lifecycle/down!]})
  (Operation activate!
    "Hand `ws-id` to the core for a person: their :activated entry on its ledger, then their
     command opening its unit — named `:unit`, else for
     the workstream — whose session the core provisions, never one already up; given `:brief`,
     that is the unit's first turn. Activating
     twice changes nothing. Answers {:ws-id :already?}; throws when the core refuses."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]
                       [:opts [:? [:map [:brief {:optional true} [:maybe :string]]
                                        [:unit {:optional true} :string]]]]] :map]
     :delegates [workstream/activate!]})
  (Operation start-goal!
    "Start work on a goal: a workstream minted for it and handed to the core, the brief its unit's
     first turn, in a session the core provisions under the given name. Answers the workstream's
     id."
    {:signature [:=> [:catn [:project :project/id] [:session :session/name] [:brief :string]] :workstream/id]
     :delegates [activate! workstream/create!]})
  (Operation pause!
    "Pause a workstream for a person, with their note: no conductor drives it while the pause
     stands, and every surface reads it paused rather than stalled."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:note [:maybe :string]]] :map]
     :delegates [workstream/pause!]})
  (Operation resume!
    "Lift a person's pause on a workstream."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :map]
     :delegates [workstream/resume!]})
  (Operation deactivate!
    "Take nido's recipe off a workstream for a person — its :deactivated entry — and answer whether
     the recipe was running."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:session [:maybe :string]]] :map]
     :delegates [workstream/deactivate! standing/activated?]})
  (Operation workstream-of-session
    "The open workstream a unit of which has a session, whatever runtime that session is on, or nil."
    {:signature [:=> [:catn [:project [:or :project/id :string]] [:session-name :session/name]] [:maybe :workstream/id]]
     :delegates [workstream/of-session]})
  (Operation start!
    "Bring a person's own session up: no workstream's, recorded as no work — a workstream's session
     is the core's to provision. Idempotent on a live session."
    {:signature [:=> [:catn [:project :project/id] [:session-name :session/name] [:opts :map]] :any]
     :delegates [lifecycle/up!]})
  (Operation machine-rows "Machine facts for every worktree of one project."
    {:signature [:=> [:catn [:project-name :project/id] [:project-dir Path]] [:vector :map]]})
  (Operation machine-facts "Machine facts for named sessions, keyed by name."
    {:signature [:=> [:catn [:project :project/id] [:names :any]] :map] :delegates [machine-rows]})
  (Operation session-recovery
    "Session recovery as the Operations page shows it. The door, not the derivation: it gathers
     kept failures, the clutch's recoveries — its recovery runs, archived recovery holders and
     recovery journal, as the recovery source reads them — and that source's pacing, and hands
     them to the recovery read model."
    {:signature [:=> [:catn [:opts [:? [:maybe :map]]]] :map]})
  (Operation review-queues
    "The latest review-queue grooming of every project whose triggers declare the plan trigger —
     its stage, its plan's tickets in rank order each with its proposed writes, and what was
     decided and done with each write. A project that declares the trigger and was never groomed
     is there at stage :none, so a surface can offer to run it."
    {:signature [:=> [:catn] [:vector :map]]
     :delegates [triggers/load-for-project]})
  (Operation decide-review-item!
    "Approve or skip one write of a grooming's plan. Only those two verdicts are recorded; an
     item the plan does not have, or a plan already being applied, is refused without writing."
    {:signature [:=> [:catn [:run-id RunId] [:n :int] [:verdict :keyword]] :map]})
  (Operation begin-review-apply!
    "Freeze a grooming's decisions and queue its apply through the fire the caller hands it —
     the control facade's fire!, since an envelope is something done to the daemon. Refused
     while an item is undecided, when nothing is approved, and once a fire is recorded; a fire
     that throws leaves the plan frozen and unfired, and the next call fires it again."
    {:signature [:=> [:catn [:run-id RunId] [:fire [:=> [:cat :keyword :map :string] :any]]] :map]})
  (Operation all-grouped "Grouped boards across every registered project."
    {:signature [:=> [:catn] [:vector :map]] :delegates [grouped]})
  (Operation screen
    "The single pure derivation from view-state to what a surface shows. Pure, so the TUI and
     the dashboard render the same board without either being its definition."
    {:signature [:=> [:catn [:view-state :map]] Screen]})
  (Operation pickup! "Resolve a pasted reference into a workstream."
    {:signature [:=> [:catn [:project :project/id] [:input :string] [:token NotionToken]] :map]})
  (Operation start-intent!
    "Start work from a description: enqueue it for the daemon, which mints the ref-less
     workstream and hands the text to an agent as its first message.

     No lane, because there is no decision left for one to hide — `spawn/ensure-workstream!`
     already creates a workstream for a payload carrying no external ref, and the agent writes
     the `:intent`. A lane here would advance nothing and hide nothing, which by this project's
     own vocabulary is a file rather than a module.

     Enqueues through `Source` rather than through `control/fire!`, which builds the same
     envelope: `WorkPlane` declares no `Control` edge, and a facade reaching a peer facade is
     the wrong shape. That `fire!` belongs in the queue's own vocabulary is FU-39.

     Resolves the leg through `Record` BEFORE it writes: a project that declares no
     `:start-intent` trigger is refused here, rather than by an envelope the daemon drains,
     routes to nothing and drops to stderr."
    {:signature [:=> [:catn [:project :project/id] [:text :string]] :map]
     :delegates [triggers/load-for-project triggers/find-by-name queue/enqueue!]})
  (Operation file-findings! "File a findings round on a shipped workstream."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:opts :map]] :map]})
  (Operation finding-done!
    "The person marks one finding of a round done, naming what fixed it or nothing."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:round :int] [:id :string]
                            [:by [:maybe :string]]] :map]})
  (Operation core-open?
    "Whether the core holds workstream `ws-id` open: it has heard of it, and has not closed it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :boolean]})
  (Operation core-ask-card
    "The question card for an operator ask, in the Ask shape every card renders: its options
     lettered and chosen, then sent with a comment per question by Send answers, beside a free
     answer and a withdrawal. One question without options is answered in its own field alone."
    {:signature [:=> [:catn [:ask :map]] :map]
     :delegates [card/core-ask-card]})
  (Operation core-resolve!
    "Do what a gate action asks of the core, as the person's keyed command; nil when the action is
     not one the core answers. An option, a reply or Send answers — a choice and a comment per
     question, rendered to one string — answers the oldest open ask, a withdrawal takes
     it back, Land grants the landing, Retry sends the core its :retry-provision of the unit whose
     session failed to start, Promote opens the workstream's unit, Done and Drop retract
     its open units and close it. Inside a bound write key (record-workstream's with-write-key) each
     core command it issues is keyed from that key, the workstream and the write instead, and the
     units or ask it acts on are the ones record-workstream's chosen-targets answers."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:action-id :any] [:payload [:? :any]]]
                 [:maybe :map]]})
  (Operation core-landing?
    "Whether the core holds a workstream's :merge grant — the person's Land, which a merge spends
     — so its landing is under way."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :boolean]})
  (Operation core-merged!
    "Tell the core that what a workstream's open units built has landed, keyed by the landing so a
     retry is answered rather than repeated, and close it as the outcome its ledger's close is about
     to say. Whether it is closed. Inside a bound
     write key (record-workstream's with-write-key) each core command it issues is keyed from that
     key, the workstream and the write instead, and the units it records merged are the ones
     record-workstream's chosen-targets answers, not the ones open now."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:landing :string] [:outcome [:maybe :keyword]]] :boolean]})
  (Operation person-says!
    "What a person said to a workstream outside a gate — from a bb verb, or passed on by the
     workstream's side chat — as their commands to the core: words answer the oldest question
     awaiting them, or are posted to the conductor's chat when none does — and wake a conductor
     stopped on a failure, so it hears them; images, named by digest, go with
     the words to the conductor's chat; each grant is given, save :merge. Answers {:answered :posted :granted
     :refused}."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:words [:maybe :string]]
                       [:grants [:maybe [:sequential :keyword]]]
                       [:images [:? [:maybe [:sequential :string]]]]] :map]})
  (Operation external-ref
    "The external ref an event payload names, or nil when it carries no usable id."
    {:signature [:=> [:catn [:payload :map]] [:maybe :map]]})
  (Operation ensure-workstream!
    "The workstream an arrival's payload is for: the one its ref already names — or, naming no
     ref, the one the arrival's key (:fired-by) already made — or a new one stamped with the
     payload's facets, born running nido's recipe."
    {:signature [:=> [:catn [:project :project/id] [:payload :map] [:opts [:? [:maybe :map]]]] Workstream]})
  (Operation fire-unit
    "The :open-unit command a trigger's fire opens as `unit` toward `goal`: its first turn is the
     trigger's skill on the rendered payload, run once the unit's session is up."
    {:signature [:=> [:catn [:routed :map] [:unit :string] [:goal :string]] :map]})
  (Operation fire-key
    "The core command key a fire is admitted under: its target and its envelope's identity, plus
     the attempt ordinal the retry rule issued it under and how often the core refused that
     attempt, so a refused attempt is decided afresh — so an envelope dispatched again repeats as
     a no-op. A fire made by hand, carrying no identity, is keyed by the fallback it names."
    {:signature [:=> [:catn [:kind :string] [:project :any] [:trigger :string] [:routed :map] [:fallback :any]] :string]})
  (Operation own-reaction
    "The reaction a trigger-routed fire already produced, found by its target and its envelope's
     identity — a unit or a run — or nil: what tells a replay from a first fire."
    {:signature [:=> [:catn [:routed :map]] [:maybe :map]] :delegates [fire-key external-ref]})
  (Operation run-trigger?
    "Whether a fire of a trigger is a run rather than a workstream's unit: a `:run?` trigger's, and
     every `:command` trigger's — a command has no ledger to write to."
    {:signature [:=> [:catn [:trigger :map]] :boolean]})
  (Operation open-reaction!
    "Open the unit a spawning fire asks for, on the workstream its ref names or a new one, keyed by
     the trigger and the fire's event identity so an envelope dispatched again is answered rather
     than repeated, its unit named from that key. Answers {:result :ws-id :unit}, :result one of
     :opened, :running, :settled or :refused."
    {:signature [:=> [:catn [:routed :map]] :map] :delegates [fire-key]})
  (Operation open-fire!
    "`open-reaction!`, answering its :result."
    {:signature [:=> [:catn [:routed :map]] :keyword] :delegates [open-reaction!]})
  (Operation reaction-reading
    "How a reaction stands in the core: whether it is idle — no turn running, no ask awaiting the
     person, and ended — how its unit's latest turn ended, and whether its workstream is closed."
    {:signature [:=> [:catn [:project :project/id] [:target :map]] :map]})
  (Operation attempt!
    "Dispatch one attempt of a reaction, keyed by its target, the envelope's identity and the
     attempt ordinal: a new turn on its own unit while open, else a new unit on the item's
     workstream, or a new run — that plan handed to the caller's choose before any command is
     issued, which answers the plan recorded for this attempt, so a replay issues the same command
     for the same target. Answers {:result :target}."
    {:signature [:function [:=> [:catn [:routed :map] [:target :map]] :map]
                 [:=> [:catn [:routed :map] [:target :map] [:choose fn?]] :map]]
     :delegates [fire-key start-reaction!]})
  (Operation attempt-admitted?
    "Whether the core holds the turn, the unit or the run a planned retry attempt makes."
    {:signature [:=> [:catn [:project :project/id] [:plan :map]] :boolean]})
  (Operation triage-settled?
    "Whether a bug-report triage reaction is settled, over the ticket's workstream with the retry
     rule's own entries left out: a standing verdict, or a status past investigating."
    {:signature [:=> [:catn [:project :project/id] [:payload :map] [:caused [:set :int]]] :boolean]
     :delegates [standing/verdict]})
  (Operation start-reaction!
    "Start the run a fire of a `:run?` or `:command` trigger asks for: no workstream; for a skill
     trigger one turn of the trigger's skill with no ask tool, in a session of the trigger's
     profile, told where its artifacts go; for a command trigger one Job of the command executor
     running the trigger's argv in the project's directory, with no session and no agent, under the
     trigger's budget; a trigger declaring :subject has it read and recorded in its run's payload
     first, and starts no run while it cannot be read;
     keyed by the trigger and the fire's event identity so an envelope dispatched again starts no
     second run, its id named from that key and nothing else of the trigger's config — or, given
     one, the run a retry attempt recorded. Answers {:result :opened|:refused :run-id}, :run-id the
     run the core recorded under the key, so a dispatch again names the run its key admitted."
    {:signature [:function [:=> [:catn [:routed :map]] :map]
                 [:=> [:catn [:routed :map] [:id :string]] :map]]
     :delegates [fire-key jj/jj!]})
  (Operation start-run!
    "`start-reaction!`, answering its :result."
    {:signature [:=> [:catn [:routed :map]] :keyword] :delegates [start-reaction!]})
  (Operation enqueue-inbox!
    "Pen a queue-mode fire for the person, found by its event identity or its ref before one is
     made, and placed at :incoming. The core is told nothing until the person promotes it."
    {:signature [:=> [:catn [:routed :map]] Workstream]})
  (Operation expire-stale!
    "Drop every penned workstream still at :incoming and older than `max-age-ms`, in its work
     records and in the core. Answers their ids."
    {:signature [:=> [:catn [:project :project/id] [:max-age-ms :int] [:now-ms :int]] [:vector :string]]})
  (Operation carry-closes!
    "Close in the core every workstream its ledger holds closed and the core still holds open, once
     nothing on it is left to finish. Answers their ids."
    {:signature [:=> [:catn [:project :project/id]] [:vector :string]]})
  (Operation drain-fire!
    "Carry out one fire a drain source emitted, with lane-drain reaching the core."
    {:signature [:=> [:catn [:fire :any]] :any]})
  (Operation drain-wakes!
    "Wake each open drain's coordinator for each event it has not been woken for."
    {:signature [:=> [:catn [:project :project/id]] :any]})
  (Operation look-for-claims!
    "Look on main for the claim each open drain of a project waits with, noted in the core."
    {:signature [:=> [:catn [:project :project/id] [:tip [:maybe :string]] [:now-ms :int]] :any]})
  (Operation renewal-wakes!
    "Post again the notice of each Try again whose post committed nothing after its :renewed did,
     keyed by that :renewed, while the core holds the :merge grant."
    {:signature [:=> [:catn [:project :project/id]] :any]})
  (Operation drain-land!
    "The person landing a slice, granted in the core."
    {:signature [:=> [:catn [:project :project/id] [:slice-id :workstream/id]] :map]})
  (Operation advance-phase!
    "Assert a phased workstream's gate with its evidence and open its next phase. A gate that
     will not open is an answer — {:decision :phase-refused :because …} — not a thrown failure."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:evidence [:maybe :string]]] :map]
     :delegates [lanes/advance!]})
  (Operation drains
    "Every open drain, as the drains index shows it, across every project or the one a scope names — with what runs on each and its slices; a project whose drains cannot be read is listed with why, never as none."
    {:signature [:=> [:catn [:scope [:maybe :string]]] [:vector :map]]})
  (Operation drain
    "One drain as its page shows it: view-drains' value with what runs on the drain and on each of its slices, composed from view-activity's reading of each row as the board composes it; nil when it is no drain."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]})
  (Operation drain-census!
    "The person's take of a drain's census now: source-drain's take-census! through `read` — the drain's reading on main, which the caller supplies — started off the request, at most one at a time per drain in this process. Answers whether it started, or that one is already running."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:read fn?]] :map]})
  (Operation start-drain!
    "The person's start of a drain from the drains page — the exit criterion and the workstream or
     landed commit that established the pattern — through lane-drain's start, answering the new
     drain or what its records refused."
    {:signature [:=> [:catn [:project :string] [:opts :map]] :map]})
  (Operation start-establish!
    "The person's start of an Establish workstream on a candidate pattern, from the Establish tab,
     through lane-establish's start with the core reached, answering
     the new workstream or what refused it."
    {:signature [:=> [:catn [:project :string] [:opts :map]] :map]})
  (Operation establishes
    "Every Establish workstream of the project a scope names, as the Establish tab shows it."
    {:signature [:=> [:catn [:scope [:maybe :string]]] [:vector :map]]})
  (Operation establish-act!
    "Carry out one of the person's acts on an Establish workstream from the Establish tab — confirm
     or reject its pending proposal — answering what it did or what its records refused."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:act :keyword] [:arg [:maybe :string]]] :map]})
  (Operation drain-act!
    "Carry out one of the person's acts on a drain from the drains page — approve or reject a
     recipe proposal, land a slice, close the drain — answering what it did or what its records refused."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:act :keyword] [:arg [:maybe :string]]] :map]}))
