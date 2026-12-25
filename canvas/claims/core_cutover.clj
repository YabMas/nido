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
            [canvas.ui.surface :refer [ui-server ui-tui workstream-pane]]))

(Claim start-is-recovery
  "Starting the core daemon with run! is its only recovery path, and it assumes nothing a crash left in flight done or not done: it opens the store, folding every stream from the log, ends each turn the last core left running and records its outcome, save one left for a later pass of the reaper [start-is-recovery-ends-running-turns], and then hands the conductor rules and core-provision the committed state of every workstream not closed, read through the store's existing reads, as a commit hands them a change, so whatever they owed at a kill is issued again and nothing already done is done twice, their commands being keyed and admitted against that state and the session verb a provisioning attempt calls being idempotent. It starts no turn over — what follows an ended turn is its conductor's to decide — and needs no shutdown step, so a kill at any instant loses no acknowledged command."
  {:evidence "round" :owner core-release :reads [canvas.core.release/run! core-release] :kind "guarantee" :source "judged"})

(Claim start-is-recovery-ends-running-turns
  "At the core's start no turn the last core launched is taken back: its Launcher was that core, so the reaper ends the Job's Enclosure and records its Attempt failed with its launcher gone (classified on what its run directory kept, as its executor would have), and that outcome reaches the turn's conductor, which decides what follows; one whose Enclosure was made by a driver that no longer encloses on this host, where that driver cannot say what lives or does not confirm the end, stays recorded as running, the start going on without it, and each later pass asks again until it can be recorded; an Attempt a core before the factory design launched is ended the same way the first time its Job is seen — its process group, named by its run directory's pid file, killed and confirmed gone before its failure is recorded, so one whose pid cannot be read or whose kill fails is left for the next pass."
  {:evidence "round" :owner core-reconcile :reads [core-reconcile] :kind "guarantee" :source "judged"})

(Claim upgrade-is-a-gated-restart
  "A release goes live by a restart of its clutch's three services onto it (the upgrade verb): the new core binds the command socket only after its gate passes — the store opens with its log folded whole, and each executor and the session verb answer — and the release is kept only once the core serves and the intake host and the dashboard both serve on it; otherwise the previous release is restored and the three started on it; a release that writes a store format the previous release cannot read is refused before anything stops unless the upgrade can convert the store back, and where that conversion fails the previous core is not started. Nothing is committed before the gate passes but the clutch's operator stream, recorded once so the gate's probes run in its Enclosure. Every state is folded from the log when the store opens, so a release that changes the fold needs no rebuild. The restart ends the turns that were running: the core that starts records each one's outcome [start-is-recovery-ends-running-turns], and its conductor decides what follows."
  {:evidence "round" :owner core-release :reads [core-release] :kind "guarantee" :source "judged"})

(Claim handover-wakes-are-capped
  "A workstream's conductor wake is owed exactly when, in its committed state, its inbox holds an item not quieted by an undone dismissal, it is not closed, no conductor turn of it runs or waits to resume, and it is not stopped. It is stopped once its last :max-failures conductor turns failed — a cancelled turn gives back what it heard, save a handed-over rebase nobody owes any more [overtaken-handover-is-unheard], and counts toward nothing — until the person answers or withdraws the operator ask a rule raises on it saying its conductor has stopped, which nobody else can do, or its workstream closes [a-close-leaves-nothing-waiting-on-an-answer]; that clears the stop, and so does a chat message the person sends a stopped conductor, which is posted to its inbox and then answers that ask. A wake is not issued while the workstream backs off a host's refusal of resources (its :conductor-retry-at), a person's input included. Otherwise an owed wake whose inbox holds a person's input — a chat message, an answer to an operator ask or to a blocker, or a Wake — is issued at once, and every other owed wake is admitted under a daemon-wide cap on the conductor turns running for inboxes holding no person's input: while fewer such turns run than the cap, the wakes are issued in the order they became owed — those that became owed in the same pass of the rules by workstream name — at each start too [start-is-recovery]; a wake whose spec cannot be made yet is withheld, takes no place under the cap and is decided again. So hundreds of handed-over workstreams start their conductors a few at a time with none passed over, and a conductor that cannot run reaches the person instead of going silent."
  {:evidence "round" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})

(Claim a-close-leaves-nothing-waiting-on-an-answer
  "An accepted :close-workstream command withdraws, in its own commit, every open operator ask of the workstream and cancels every job of it that waits on an answer or to be resumed, puts no answer of the person's in the inbox, and lifts a conductor's stop with the ask that raised it; a job that asks once its workstream is closed for good is cancelled and raises no ask, what it asked kept in its outcome's detail. On a workstream closed already the command is accepted only while something of that is left to settle, or, told to stop, while a job of it still runs [a-close-that-stops-is-one-commit], and settles that alone."
  {:evidence "test" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim a-question-between-phases-reaches-the-person
  "While a workstream the core holds closed was closed :between-phases — as the close itself says when a landing makes it, from its own commit on, and as the newest :closed entry says otherwise — a job of it that still runs may ask: core-domain admits the call and the operator ask that carries it to the person [a-question-between-phases-is-raised-to-the-person], counts the workstream among those asking until it is answered, and the answer resumes the job, whose session, lost while it waited, is wanted up again until the job ends — also where the workstream has been reopened before the answer came, but not once it is closed for good or discarded."
  {:evidence "test" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/evolve canvas.core.domain/session-want] :kind "guarantee" :source "judged"})

(Claim a-question-between-phases-is-raised-to-the-person
  "decisions raises to the person, as an operator ask, each unanswered call no ask carries yet of a workstream closed :between-phases, a unit's as the conductor's own, as it was asked, whether or not it offers options: no conductor is woken there to answer it or to write it again."
  {:evidence "test" :owner core-buffer :reads [canvas.core.buffer/decisions core-buffer] :kind "guarantee" :source "judged"})

(Claim only-an-undone-dismissal-reopens-quietly
  "A reopen of a workstream whose newest close its ledger names a dismissal quiets what its conductor had not heard — every item in the inbox at the dismissal, and since then every item but the person's input — each kept in the inbox, marked quiet [quieted-items-wake-no-conductor]. Every other reopen quiets nothing. An item folded after the reopen, in its commit or a later one, is never quieted by it."
  {:evidence "test" :owner canvas.core.domain/evolve :reads [canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim quieted-items-wake-no-conductor
  "wake-owed? owes a conductor no wake for an inbox that holds nothing but quieted items, so undoing a dismissal wakes nobody by itself; the Dispose Job woken for any other item hears them with it."
  {:evidence "test" :owner core-buffer :reads [canvas.core.buffer/wake-owed? core-buffer] :kind "guarantee" :source "judged"})

(Claim a-findings-round-reaches-the-conductor
  "file-findings! reopens the workstream in the core and then asks the core, in a commit after the reopen, for something to wake its conductor: the unit of a ticket started again, else, on an activated workstream, a notice of the round. One never activated is only reopened."
  {:evidence "test" :owner canvas.coordinator.work/file-findings! :reads [canvas.coordinator.work/file-findings!] :kind "guarantee" :source "judged"})

(Claim the-person-marks-a-finding-done
  "finding-done! records the finding as resolved exactly as lane-findings' resolve! does, by what the person says fixed it or, where they say nothing, by the person — only when the round it names is the workstream's newest and that finding is still open in it; otherwise it refuses, saying why, and records nothing. On an activated workstream it leaves open, its conductor is told which finding was marked done and how many are left."
  {:evidence "test" :owner canvas.coordinator.work/finding-done! :reads [canvas.coordinator.work/finding-done!] :kind "guarantee" :source "judged"})

(Claim a-finding-is-done-only-once-confirmed
  "The workstream pane asks before a finding is marked done: Mark as done posts nothing and asks, in that finding's own card, whether it is done, saying that it can't be reopened. Only the answer Yes, it's done carries the request that marks it done, for that finding; Keep it open posts nothing and takes the question back. One finding asks at a time, and neither asking nor either answer clears what was typed about the fix. The answers stand below the row Mark as done stands in, so its second click never lands on one."
  {:evidence "test" :owner workstream-pane :reads [workstream-pane] :kind "guarantee" :source "judged"})

(Claim a-close-that-stops-is-one-commit
  "A :close-workstream command told to stop is never refused over open units: in the commit that closes the workstream it cancels every running job of its units and of its conductor, each read as a store cancel whose Attempt's exit is still awaited, so the runner ends its process, and retracts every open unit's goal. On a workstream closed already, which a close between phases leaves its running jobs, one told to stop cancels those in its commit and closes nothing again. Told nothing, a close is refused while a unit is open and changes nothing."
  {:evidence "test" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim a-close-of-what-is-finished-ends-no-work
  "A :close-workstream command told to close only what is finished is refused, changing nothing, where the state it would commit on holds the workstream closed already, a job running or about to resume, or a job cancelled whose Attempt's exit the core still awaits, since the close would have its session taken down under a process still ending; and, for a close between phases only, also where it holds a question open to the person that is no machine failure, or, while its conductor is not stopped, a job whose call has yet to be answered. For any other outcome neither of those two holds it: the close withdraws the question and cancels the job that asked."
  {:evidence "test" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/finished-for?] :kind "guarantee" :source "judged"})

(Claim dismiss-and-restore-agree-with-the-core
  "dismiss! and restore! of the ledger's record, which the dashboard's Dismiss and Restore and bb nido:ticket:dismiss all go through, act on the core first — a close that stops what runs, a reopen — and append their ledger entry only once the core admitted it or already stood so; one the core refuses or gives no answer to throws why and appends nothing. A workstream its ledger holds dismissed and the core holds open is closed in the core by dismissing it again, with no second entry."
  {:evidence "test" :owner record-workstream :reads [record-workstream] :kind "guarantee" :source "judged"})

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
  "Everything a person does to coordination — answering or withdrawing an ask, holding or releasing a unit, granting, closing, chatting — is a keyed core command sent through core-api, from the dashboard, the TUI and the bb verbs alike, marked as input so it is taken ahead of background commands, and none of them writes a coordination file. What a person's act leaves in the workstream's ledger — their activation, deactivation or pause, their answer to a stopped review's :blocker, the findings round they file and the finding they mark done, the :phase-gate they assert, the :triage-accepted of the triage they accept, the :landing :renewed that starts the refusals in a row again when they press Land at a refused landing or Try again, and a close, a reopen or a stage choice that names them, as the Done or Drop that ends a plan waiting between phases leaves, and any other entry that names the person as its author, as their decisions on a drain or an Establish proposal do — is an entry appended through record-workstream, itself a core command that core-writer commits and marked as input too; where a decision of the core's rests on such an entry it reads it there, among others an activation or a deactivation, to hold code until a design is cleared, and a close, a reopen or a :phase-gate, to know what a workstream it holds closed was closed for, and it hears the :blocker's answer, to wake the conductor."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work canvas.coordinator.work/core-resolve! canvas.coordinator.work/hold! canvas.coordinator.work/release! canvas.coordinator.work/person-says!] :kind "guarantee" :source "judged"})

(Claim arrivals-open-units
  "Work that arrives from a source, a trigger fire or a person's start becomes core commands: a workstream identity created in the core where it is new, then a command opening a unit in its project with its goal and, for a trigger, its first turn's instructions, which a rule starts once the unit's session is ready. The intake host applies a trigger's circuit breaker, reading committed state before it dispatches; what bounds the jobs the fire leads to — the trigger's in-flight cap, its exclusives and its job budget — goes on the unit's command, and the core enforces it when it admits each job. The intake host starts no agent and writes no Run or session record, a unit's session being core-provision's to bring up [session-before-first-turn]. A queue-mode trigger's fire is the exception: it creates the workstream and pens it at :incoming in its work records, carrying the trigger and payload, and opens no unit, so nothing is provisioned for it; the board offers the person Promote, the person's start that opens the unit as above, or Dismiss; and the intake host drops a penned workstream still at :incoming past the inbox expiry — decided from its ledger's stage and its creation time under its append lock, then closed in the core where the core holds it open and in its records."
  {:evidence "round" :owner boot-intake :reads [canvas.boot.intake/dispatch! canvas.boot.intake/apply-once! canvas.boot.intake/tick!] :kind "guarantee" :source "judged"})

(Claim one-coordination-writer
  "Coordination state — the state the core holds and decides from what runs, whatever its entry's kind name — is written only by core-writer, from commands, but for what [one-store-per-workstream] names that touches its store besides: the core's closed flag is the only closure from which the core decides what runs, a landing reaches the core as a command whichever route it took — :end-landing, sent by its own landing Job, for one the landing queue makes [one-ending-per-landing-job], and :record-merge for the merge of a unit any other route landed (GitHub merge polling, or nido:land:record after appending its work records, through core-api), and a :grant is read from the core through core-api; workstream identity and the work records are core commands too [one-store-per-workstream]; what a provision attempt is backing off until and the leases a new release resumes are written through that writer as well, never beside it. What nido keeps outside the core is no part of it, such as the intake host's queue, source cursors, breakers, halt, held fires and retry records, or the machine's admission queue: something may decide from one of these whether or when to ask the core, and what it then asks changes the core's state only as a command the core admits or refuses."
  {:evidence "round" :owner core-writer :reads [core-writer canvas.core.writer/submit!] :kind "guarantee" :source "judged"})

(Claim one-coordination-writer-work-records
  "Apart from the writes [one-store-per-workstream] names that touch the core's store besides core-writer's, work records — the entries on a workstream's ledger — give coordination state no second writer: the core alone writes it [one-coordination-writer], and an entry reaches a ledger only by a command of the core's, which folds with it, in the same commit, whatever else of its state the entry changes. What reads a ledger outside the core, such as a drain's passes, changes coordination state only by a command the core admits or refuses on the state it holds; inside the core an entry is read as such a command is decided, such as code-held, by which a unit's Job starts read-only while nido's recipe runs with no design cleared, or a watch waiting for an entry of a kind. A reader outside may keep a record of its own by what it reads: the intake host's retry rule settles or renews its record of when an attempt is due [retry-state-durable], which is not the core's state and starts nothing itself, each attempt reaching the core as a command [failed-reaction-retried]. Whether a workstream is closed the core reads from its own state, which no ledger entry changes by being appended; what it was closed for it may take from the entry [recorded-events-fold-as-before]. A workstream that its ledger holds closed, not reopened since, and the core still holds open is closed there by a pass of the intake host, which sends the core a :close-workstream naming the outcome the ledger does: the core takes it only where, on the state the close commits on, nothing of the workstream has still to finish — no job running or about to resume, no cancelled job whose process is still ending, and, where the close is between phases, no question to the person [a-close-of-what-is-finished-ends-no-work] — and one refused is tried again on a later pass. A person's answer to an ask a stopped review raised is appended as their :blocker-answered — naming the :blocker it answers, with the person's words as its summary, neither :by :nido nor carrying an :act — by the process that answers it, the dashboard or the bb verb, in the person's own process and outside any turn the core runs, so the commit gate does not judge it."
  {:evidence "round" :owner record-workstream :reads [record-workstream canvas.coordinator.record.workstream/LedgerEntry] :kind "guarantee" :source "judged"})

(Claim an-expiry-is-the-core-s-drop-first
  "expire-stale! drops a penned workstream in the core, where the core holds it open, before it writes the ledger's close, writes no close where the core refuses the drop, and leaves alone a workstream its ledger already holds closed."
  {:evidence "test" :owner coordinator-work :reads [coordinator-work canvas.coordinator.work/expire-stale!] :kind "guarantee" :source "judged"})

(Claim old-loops-gone
  "The old coordinator's pickup, drive, conduct, conductor, seat and tick loops, its claude --bg substrate and its restart and reconcile passes are deleted from the tree."
  {:evidence "round" :owner core-release :reads [core-release] :kind "guarantee" :source "judged"})

(Claim old-claims-leave-with-their-modules
  "A reference to an element this design removes, or to an operation declared in one — a claim under canvas/claims whose :about names it, or the declaration of an element that stays requiring or delegating to it — leaves canvas/ in the landing that takes that element out of canvas/, unless this design restates the claim over elements that stay; so none is carried past the landing that deletes the old loops."
  {:evidence "round" :owner core-release :reads [core-release] :kind "guarantee" :source "judged"})

(Claim settled-unit-session-is-stopped
  "When a unit merges or its goal is retracted on a workstream that stays open, core-provision, once no job is active in the unit's session, stops the session's services and keeps its working copy on disk, where a person or the conductor can still read what landed. It destroys a session only where session-want wants it :destroyed."
  {:evidence "round" :owner core-provision :reads [canvas.core.provision/stopper canvas.core.provision/remover] :kind "guarantee" :source "judged"})

(Claim settled-unit-session-is-stopped-until-its-stream-ends
  "session-want wants a unit's session :destroyed only when its stream is closed or discarded, or is a UnitOfWork whose unit is over: the session of a workstream's unit is never destroyed for that unit's own end."
  {:evidence "round" :owner canvas.core.domain/session-want :reads [canvas.core.domain/session-want] :kind "guarantee" :source "judged"})
