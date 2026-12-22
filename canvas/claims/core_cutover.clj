(ns canvas.claims.core-cutover
  "The claims the core cut-over design (workstream ws-20261122-3274ad) commits nido to, declared
   where they live on. Each Claim's name is the claim's id, its docstring the statement, and its
   :about the elements it is about. The design's restated landing-grant claims live in
   canvas.claims.merge-grant and canvas.claims.project-landing."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :refer [boot-intake]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.core.api :refer [core-api]]
            [canvas.core.buffer :refer [core-buffer]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.feed :refer [core-feed]]
            [canvas.core.provision :refer [core-provision]]
            [canvas.core.reconcile :refer [core-reconcile]]
            [canvas.core.release :refer [core-release]]
            [canvas.core.store :refer [core-store]]
            [canvas.core.turn :refer [core-turn]]
            [canvas.core.writer :refer [core-writer]]
            [canvas.ui.surface :refer [ui-server ui-tui]]))

(Claim start-is-recovery
  "Starting the core daemon with run! is its only recovery path, and it assumes nothing a crash left in flight done or not done: it opens the store, folding every stream from the log, ends each turn the last core left running and records its outcome [start-is-recovery-ends-running-turns], and then hands the conductor rules and core-provision the committed state of every workstream not closed, read through the store's existing reads, as a commit hands them a change, so whatever they owed at a kill is issued again and nothing already done is done twice, their commands being keyed and admitted against that state and the session verb a provisioning attempt calls being idempotent. It starts no turn over — what follows an ended turn is its conductor's to decide — and needs no shutdown step, so a kill at any instant loses no acknowledged command."
  {:evidence "round" :owner core-release :reads [canvas.core.release/run! core-release] :kind "guarantee" :source "judged"})

(Claim start-is-recovery-ends-running-turns
  "At the core's start no turn the last core launched is taken back: its Launcher was that core, so the reaper ends the Job's Enclosure and records its Attempt failed with its launcher gone (classified on what its run directory kept, as its executor would have), and that outcome reaches the turn's conductor, which decides what follows; an Attempt a core before the factory design launched is ended the same way the first time its Job is seen — its process group, named by its run directory's pid file, killed and confirmed gone before its failure is recorded, so one whose pid cannot be read or whose kill fails is left for the next pass."
  {:evidence "round" :owner core-reconcile :reads [core-reconcile] :kind "guarantee" :source "judged"})

(Claim upgrade-is-a-gated-restart
  "A release goes live by a restart of its clutch's three services onto it (the upgrade verb): the new core binds the command socket only after its gate passes — the store opens with its log folded whole, and each executor and the session verb answer — and the release is kept only once the core serves and the intake host and the dashboard both serve on it; otherwise the previous release is restored and the three started on it; a release that writes a store format the previous release cannot read is refused before anything stops unless the upgrade can convert the store back, and where that conversion fails the previous core is not started. Nothing is committed before the gate passes but the clutch's operator stream, recorded once so the gate's probes run in its Enclosure. Every state is folded from the log when the store opens, so a release that changes the fold needs no rebuild. The restart ends the turns that were running: the core that starts records each one's outcome [start-is-recovery-ends-running-turns], and its conductor decides what follows."
  {:evidence "round" :owner core-release :reads [core-release] :kind "guarantee" :source "judged"})

(Claim handover-wakes-are-capped
  "A workstream's conductor wake is owed exactly when, in its committed state, its inbox holds items, it is not closed, no conductor turn of it runs or waits to resume, and it is not stopped. It is stopped once its last :max-failures conductor turns failed — a cancelled turn gives back what it heard and counts toward nothing — until the person answers the operator ask a rule raises on it saying its conductor has stopped; that answer clears the stop, and so does a chat message the person sends a stopped conductor, which is posted to its inbox and then answers that ask. A wake is not issued while the workstream backs off a host's refusal of resources (its :conductor-retry-at), a person's input included. Otherwise an owed wake whose inbox holds a person's input — a chat message or an answer to an operator ask — is issued at once, and every other owed wake is admitted under a daemon-wide cap on the conductor turns running for inboxes holding no person's input: while fewer such turns run than the cap, the wakes are issued in the order they became owed — those that became owed in the same pass of the rules by workstream name — at each start too [start-is-recovery]; a wake whose spec cannot be made yet is withheld, takes no place under the cap and is decided again. So hundreds of handed-over workstreams start their conductors a few at a time with none passed over, and a conductor that cannot run reaches the person instead of going silent."
  {:evidence "round" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})

(Claim session-before-first-turn
  "A unit's session is part of its state: opening a unit makes it owe one, core-provision makes attempts at what the state owes — keeping in control, not in the log, which are in flight and what failed of them, so a start derives the owed want again — and each attempt's outcome is recorded as ready (with the working directory turns run in) or failed; decide refuses a unit turn while the unit's session is not ready, and a unit turn's working directory is its unit's session, never an argument a conductor supplies. A unit opened with a first Job on the command executor is the one exception: that Job runs its spec's argv in its spec's :cwd with no agent, so the unit owes no session (session-want answers nothing for it) and the Job starts without one."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/sessions-owed canvas.core.domain/session-want] :kind "guarantee" :source "judged"})

(Claim surfaces-render-the-feed
  "The dashboard renders the core's coordination — its asks, its chat and its closure — as core-feed delivered it at its latest commit, and derives none of it from work records or from a probe of a port, process or CLI. Work records, which are not coordination [one-coordination-writer], it reads from the core to render [records-read-from-core], and what it presents from them is its own to derive: the position a row is placed at, a ledger closure settling the row [board-stage-from-records] and the Ask an :ask card builds for the move its position owes [every-gate-carries-an-ask]. What it shows as awaiting the person is what each row's activity names as :needs [owed-by-the-person-is-needs-you], carded in the gates read-gates answers [needs-you-list-is-the-activity] — the core's open operator asks among them — and, beside these, the card read-gates answers for each red scheduled trigger, which no row holds [red-schedule-asks-the-person]; a session's liveness, which the board's row refresh observes [row-follows-own-stamp], is shown as an observation of that session, not as coordination."
  {:evidence "round" :owner ui-server :reads [ui-server canvas.ui.surface/derive-screen] :kind "guarantee" :source "judged"})

(Claim surfaces-render-the-feed-tui
  "The TUI renders the core's coordination — its asks, its chat and its closure — as core-feed delivered it at its latest commit, and derives none of it from work records or from a probe of a port, process or CLI; work records it reads from the core to render [records-read-from-core], and a session's liveness it shows as an observation of that session, not as coordination."
  {:evidence "round" :owner ui-tui :reads [ui-tui canvas.ui.surface/board-rows] :kind "guarantee" :source "judged"})

(Claim person-acts-by-command
  "Everything a person does to coordination — answering or withdrawing an ask, holding or releasing a unit, granting, closing, chatting — is a keyed core command sent through core-api, from the dashboard, the TUI and the bb verbs alike, marked as input so it is taken ahead of background commands, and none of them writes a coordination file. What a person's act leaves in the workstream's ledger — their activation, deactivation or pause, their answer to a stopped review's :blocker, the :landing :renewed that starts the refusals in a row again when they press Land at a refused landing or Try again, and a close, a reopen or a stage choice that names them, as the Done or Drop that ends a plan waiting between phases leaves — is an entry appended through record-workstream, itself a core command that core-writer commits and marked as input too; of these the core reads the activation and the deactivation, to hold code until a design is cleared, and hears the :blocker's answer, to wake the conductor."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work canvas.coordinator.work/core-resolve! canvas.coordinator.work/hold! canvas.coordinator.work/release! canvas.coordinator.work/person-says!] :kind "guarantee" :source "judged"})

(Claim arrivals-open-units
  "Work that arrives from a source, a trigger fire or a person's start becomes core commands: a workstream identity created in the core where it is new, then a command opening a unit in its project with its goal and, for a trigger, its first turn's instructions, which a rule starts once the unit's session is ready. The intake host applies a trigger's circuit breaker, reading committed state before it dispatches; what bounds the jobs the fire leads to — the trigger's in-flight cap, its exclusives and its job budget — goes on the unit's command, and the core enforces it when it admits each job. The intake host starts no agent and writes no Run or session record, a unit's session being core-provision's to bring up [session-before-first-turn]. A queue-mode trigger's fire is the exception: it creates the workstream and pens it at :incoming in its work records, carrying the trigger and payload, and opens no unit, so nothing is provisioned for it; the board offers the person Promote, the person's start that opens the unit as above, or Dismiss; and the intake host drops a penned workstream still at :incoming past the inbox expiry — decided from its ledger's stage and its creation time under its append lock, then closed in the core where the core holds it open and in its records."
  {:evidence "round" :owner boot-intake :reads [canvas.boot.intake/dispatch! canvas.boot.intake/apply-once! canvas.boot.intake/tick!] :kind "guarantee" :source "judged"})

(Claim one-coordination-writer
  "Coordination state — state from which something decides what runs, whatever its entry's kind name — is written only by core-writer, from commands: the core's closed flag is the only closure that decides what runs, a landing reaches the core as a :record-merge command whichever route it took (GitHub merge polling, or nido:land:record after appending its work records, through core-api), and a :grant is read from the core through core-api; workstream identity and the work records are core commands too [one-store-per-workstream]; what a provision attempt is backing off until and the leases a new release resumes are written through that writer as well, never beside it."
  {:evidence "round" :owner core-writer :reads [core-writer canvas.core.writer/submit!] :kind "guarantee" :source "judged"})

(Claim one-coordination-writer-work-records
  "Work records — the ledger's entries, each appended by a core command — are those from which nothing decides what runs but one reading: core-domain's code-held, which reads a workstream's activation (:activated, :deactivated), design, clearance and retraction records to decide that a unit's Job starts read-only while nido's recipe runs with no design cleared; beside it the conductor is told where the recipe stands from them, and decides on that what runs. They are read by work-record readers — a landing's or merge's :closed with its phase outcome and its :merged, the phase checks, the design append, the pipeline's placement of a workstream on its arc, the landing record's own check that it has not already recorded the landing, the review's analysis and a stopped review's :blocker — and whether a workstream is closed or merged is read by the passes the intake host carries from the core, never from its :closed or :merged record. A person's answer to an ask a stopped review raised is appended as their :blocker-answered — naming the :blocker it answers, with the person's words as its summary, neither :by :nido nor carrying an :act — by the process that answers it, the dashboard or the bb verb, in the person's own process and outside any turn the core runs, so the commit gate does not judge it."
  {:evidence "round" :owner record-workstream :reads [record-workstream canvas.coordinator.record.workstream/LedgerEntry] :kind "guarantee" :source "judged"})

(Claim old-loops-gone
  "The old coordinator's pickup, drive, conduct, conductor, seat and tick loops, its claude --bg substrate and its restart and reconcile passes are deleted from the tree."
  {:evidence "round" :owner core-release :reads [core-release] :kind "guarantee" :source "judged"})

(Claim old-claims-leave-with-their-modules
  "A reference to an element this design removes, or to an operation declared in one — a claim under canvas/claims whose :about names it, or the declaration of an element that stays requiring or delegating to it — leaves canvas/ in the landing that takes that element out of canvas/, unless this design restates the claim over elements that stay; so none is carried past the landing that deletes the old loops."
  {:evidence "round" :owner core-release :reads [core-release] :kind "guarantee" :source "judged"})

(Claim settled-unit-session-is-stopped
  "When a unit merges or its goal is retracted, a rule records a stop of its session and core-provision stops the session's services while keeping its working copy on disk, destroying the working copy only when its workstream closes: a stop is reversible and costs disk, a destroy is neither, and a merged unit's working copy is what a person or the conductor reads to check what landed."
  {:evidence "round" :owner core-provision :reads [canvas.core.provision/stopper canvas.core.provision/remover] :kind "guarantee" :source "judged"})
