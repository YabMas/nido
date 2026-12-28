(ns canvas.claims.core-target
  "The claims the target-core design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.client :refer [core-client]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.store :refer [core-store]]
            [canvas.core.writer :refer [core-writer]]
            [canvas.core.api :refer [core-api]]
            [canvas.core.feed :refer [core-feed]]
            [canvas.core.turn :refer [core-turn]]
            [canvas.core.executor-claude :refer [executor-claude]]
            [canvas.core.ask-tool :refer [core-ask-tool]]
            [canvas.core.buffer :refer [core-buffer]]
            [canvas.core.reconcile :refer [core-reconcile]]))

(Claim one-writer
  "Every durable change to the state the core holds — workstreams, units of work, turns, asks, each conductor's inbox, the work records on each workstream's ledger, and what control keeps beside the log (review-claim leases, provision attempts, the running sources) — goes through core-writer, whose one thread at a time applies commands and is the only writer of core-store but for the writes [one-store-per-workstream] names besides core-writer's, each made while no writer runs."
  {:evidence "round" :owner core-writer :reads [core-writer canvas.core.writer/submit!] :kind "guarantee" :source "judged"})

(Claim commands-are-keyed
  "Every command core-writer decides carries a key its sender chose, and core-writer decides a key at most once: a command whose key is already committed is not decided again, and is answered with what was committed under it — its refusal as committed, the events its transaction of the log folds back to, at that transaction's position, or, where it changed only what control keeps and so wrote no transaction, those events as committed, an entry or record among them named by its kind and seq rather than carrying its content, which a reader fetches by seq — the same answer whether the repeat comes in the batch that committed it or later — so a sender that resends through core-api after losing its answer learns what its first sending committed, and nothing is committed twice."
  {:evidence "round" :owner core-writer :reads [core-writer canvas.core.writer/submit!] :kind "guarantee" :source "judged"})

(Claim commit-is-the-fold
  "core-store commits each command's events as one transaction of the log, and the state it serves is core-domain's fold of that log: opening the store replays the log and folds every stream from it, each commit folds its own transaction into the state held in memory only once the log holds it, and no state rows are stored beside the log — but for what control keeps of the streams the log holds nothing of (the running sources), restored from control when the store opens — and but for what core-derivation keeps, derived from the log, decided on by nothing and deleted without loss — so stored state cannot differ from the fold and a release that changes the fold needs no migration of state."
  {:evidence "round" :owner core-store :reads [core-store canvas.core.store/commit! canvas.core.store/open] :kind "guarantee" :source "judged"})

(Claim output-gate
  "core-writer releases nothing a command produced — a caller result, a message it publishes to core-feed, or an external effect to be attempted — before the commit that recorded it is durable."
  {:evidence "round" :owner core-writer :reads [core-writer canvas.core.writer/submit!] :kind "guarantee" :source "judged"})

(Claim ask-ends-the-turn
  "A turn that asks ends: its executor returns the outcome asked, carrying the pending call, which core-turn records only once the Attempt's Enclosure is confirmed to hold no process, ending it where something the agent started outlived it; no process runs that turn until a resolution is recorded and the turn is resumed with it, so an asked turn produces no further effects."
  {:evidence "round" :owner core-turn :reads [canvas.core.turn/start canvas.core.turn/parse-outcome] :kind "guarantee" :source "judged"})

(Claim asks-equal-asked-turns
  "In every committed state the open asks are exactly the asks of turns in state asked, one per asked turn, beside the operator asks a rule raises — the :conductor-stopped ask a stopped conductor raises, which binds no call and concerns no unit, and the :landing-interrupted ask a queued landing's interruption cap raises, which binds no call and names its unit without holding it still; a unit of work has at most one active turn — running, asked, or resolved and not yet resumed, a Job never admitted that waits beside a rebase of its unit being none; a unit an open operator ask concerns — the unit it names, or every unit of its workstream when it names none, the :conductor-stopped and :landing-interrupted asks excepted — has no running turn and admits no new one, the commit raising the ask recording each such unit's running turn as cancelled, that turn's process cancelled only after the commit [output-gate] and the outcome it reports afterwards discarded, the turn staying cancelled (a command Job's output is kept with it); and a workstream's conductor has at most one turn running, an asked or resolved conductor turn not counting against it. core-domain admits no command that commits otherwise."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/violations] :kind "guarantee" :source "judged"})


(Claim buffer-answers-first
  "Every ask a unit's turn raises is resolved in exactly one way: by its workstream's core-buffer — answered (the turn resumes with the answer), returned for exploration (the turn resumes with instructions), or raised in one operator ask, alone or consolidated with asks from sibling units, bound to its pending call — or closed with its Job: as taken over by a hold on its unit [attach-is-a-hold], or when a clock of its Job runs out while it waits, which withdraws the operator ask binding it and resolves that ask's sibling calls with a refusal, or cancelled as its workstream closes [a-close-leaves-nothing-waiting-on-an-answer]. A unit's ask is shown as awaiting the person only inside an operator ask core-buffer raised bound to its call; conversation in a resident chat may carry its question, and resolves it only as one of those recorded dispositions."
  {:evidence "round" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})

(Claim operator-ask-lives-with-its-call
  "Every operator ask binds at least one pending call — a unit turn's, or a conductor turn's own [conductor-asks-go-to-the-person] — and is open exactly while every call it binds is pending, but one: the :conductor-stopped ask a rule raises on a stopped conductor binds no call, and closes when the person answers it. Whatever closes one of the calls an ask binds closes the ask and all its calls in one commit, each call in exactly one way: as taken over, where a hold on its unit took it [attach-is-a-hold] — the call refused with the reply :taken-over, and its Job then cancelled with the hold — or with a resolution — the person's answer, or, where the ask is withdrawn on a premise change or because a hold took another of its calls, a refusal and its reason."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim operator-ask-lives-with-its-call-resumed-after-commit
  "core-buffer resumes each turn whose call closed with a resolution with it only after that commit is durable [output-gate] [effects-recorded-before-attempted], and never resumes a turn whose call was taken over."
  {:evidence "round" :owner core-buffer :reads [core-buffer canvas.core.buffer/respond] :kind "guarantee" :source "judged"})

(Claim turn-knows-no-provider
  "core-turn's executor port is provider-free: an executor adapter alone maps a Turn's run onto a provider's mechanism — the command that runs it from its instructions, context and, for an asked turn resumed, the resolution, and the account it runs under (:launch); the one outcome of completed, asked, failed or cancelled its output carries (:outcome); whether that output reads as a final answer (:settled?); and what the provider leaves to do once the run is over (:after, :after!) — and a provider's hooks and output reach nido only through its adapter, parsed at the executor port. Cancelling a running turn, and ending one a restart left running, are platform-launch's and the reaper's, by the turn's Enclosure, and name no provider."
  {:evidence "round" :owner core-turn :reads [core-turn canvas.core.turn/start canvas.core.turn/parse-outcome] :kind "guarantee" :source "judged"})

(Claim observations-expire
  "core-reconcile acts on an observation of something nido does not own only within the pass that made it: the next pass observes again, and an observation that failed is unavailable, on which nothing is ended or recorded as gone, never read as absent or empty. What it keeps past that pass ends nothing and records nothing as gone: it is only ever recorded as a measure, decides whether a line is written to the log again, or is an end that is final — of an Enclosure in which nothing starts again, which is then read no more."
  {:evidence "round" :owner core-reconcile :reads [core-reconcile] :kind "guarantee" :source "judged"})

(Claim events-before-probes
  "A reconciler core-reconcile starts converges on the events handed to it, never polling for one, and with none handed resyncs no more often than its declared period. The reaper is handed none: once a minute it reads the core's committed state as it then stands, so what a commit leaves it to end or remove waits for its next pass; what no event delivers — whether an Attempt's launcher still runs, what its Enclosure still holds — the reaper observes in such a pass and in its first, at the core's start, and nowhere else."
  {:evidence "round" :owner core-reconcile :reads [core-reconcile] :kind "guarantee" :source "judged"})

(Claim idle-does-nothing
  "With no command, event or due timer, the daemon executes nothing — its threads block. Beyond the store's own open, which replays the log, an ordinary start's check of a sample of at most fifty workstreams against their history, and core-derivation's fold where its store holds no usable cut, only explicitly requested work reads all of history: a verification of stored state, or the upgrade verb's rebuild, which runs whenever the new release's core-domain source differs from the old one's."
  {:evidence "round" :reads [core-writer core-reconcile] :kind "guarantee" :source "judged"})

(Claim external-calls-are-bounded
  "Every call core-turn makes outside the daemon carries a deadline: a turn's run is started through platform-launch with its start-to-close, and is ended at it, its outcome recorded cancelled, never success or empty; reading or ending an Enclosure and ending a legacy run's process group are bounded calls, whose unanswered result confirms nothing. The executor port's operations — building a run's command (:launch), reading its outcome (:outcome) and whether it reads settled (:settled?), and reading and doing what is left once it is over (:after, :after!) — run inside the daemon over the Attempt's own files and the clutch's, and start no process but the bounded call that reads the Claude token a run is handed from the clutch's secrets."
  {:evidence "round" :owner core-turn :reads [core-turn canvas.core.turn/start] :kind "guarantee" :source "judged"})

(Claim external-calls-are-bounded-by-reconcile
  "Every command core-reconcile has run outside the daemon — git, gh, ps, docker — is a platform-launch bounded call: it carries a deadline, which its launcher checks between waits for its exit. One whose exit no wait has seen when a check finds the deadline passed is ended and its answer read as unavailable, never as success or empty, whatever the process does while it is being ended. One whose exit a wait sees first, even past the deadline, is answered with that exit, unless its output is drained neither by the deadline nor by the time its exit is seen, which is read as unavailable too. A session verb core-reconcile has run — the stop or the removal of a session — runs in a container of its own and is awaited under a deadline: past it, the container is ended and the verb read as failed; where the runtime does not confirm that end, the container may run on, which the failure says, and later tries wait on what it holds. The one exception is what the containers run that pay-upgrade! has started — the upgrade the landings owe, which outlives the core it restarts [upgrade-outlives-the-core], the making of its data, and the reading of main for a push nobody answered for: the start of each is a bounded call, and its container has a limit of its own. Reading nido's own files on this machine, a run directory's or the kernel's, is not such a call."
  {:evidence "round" :owner core-reconcile :reads [core-reconcile] :kind "guarantee" :source "judged"})

(Claim attach-is-a-hold
  "A hold on a unit, which attaches a person to its raw agent session, is a fault-recovery hatch, not a flow: its commit marks the unit held, records the unit's active turn's outcome as cancelled by takeover, closes any pending call as taken over and withdraws any operator ask binding it, and that cancelled outcome is the one that reaches the conductor, which starts nothing on a held unit. While held, nothing asked inside the session is routed through a conductor and nothing of its activity is recorded; releasing it reaches the conductor as an outside event. A hold stops no sibling unit."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim attach-is-a-hold-cancels-after-commit
  "core-turn ends a held unit's turn process only after the hold's commit, by interrupting the thread that awaits its Attempt."
  {:evidence "round" :owner core-turn :reads [core-turn canvas.core.turn/stop!] :kind "guarantee" :source "judged"})

(Claim held-job-report-is-discarded
  "Of what a Job a hold cancelled reports after the hold's commit, decide keeps nothing but that its Attempt exited and that Attempt's meter [every-attempt-is-metered]."
  {:evidence "round" :owner canvas.core.domain/decide :reads [canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim workstream-command-job-is-a-landing-step
  "decide starts a command Job on a workstream only as the step the workstream's queued landing is at, or as the core's own rebase of a unit."
  {:evidence "round" :owner canvas.core.domain/decide :reads [canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim unit-of-work-admits-no-hold
  "decide refuses a hold on the unit of a UnitOfWork."
  {:evidence "round" :owner canvas.core.domain/decide :reads [canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim workstream-composes-units
  "A workstream composes its units of work — each one goal and its argument in exactly one project, with its own turns and asks, its work records on the workstream's one ledger — and is the boundary core-domain decides every command about its units against — a stream of another kind, a UnitOfWork's, a Session's, the operator's, a journal's or a review loop's, is decided against its own state and holds none of them — so an invariant spanning units holds in the same commit that changes any unit: a unit's landing is refused while a unit it is ordered after has no recorded merge, naming that unit; the workstream closes only once every unit has merged or had its goal retracted; an operator ask binds calls from several units; a sibling's change withdraws an ask."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim conductor-hears-every-outcome
  "Every outcome of a turn of any unit of a workstream — completed, asked, failed or cancelled, in any project — and every observed event bearing on its units, such as a merge, reaches that workstream's conductor at least once, save what the landing queue settles by itself — an event about a unit whose change it is moving on [queued-change-is-silent] and the end of a landing Job [landing-job-end-wakes-only-for-work] — save a move of a project's main [main-move-wakes-no-conductor] — and save what is still unheard when the workstream closes, its last unit's merge included, since a closed workstream wakes no conductor: it stays in the inbox, to be heard if the workstream is reopened; and save a rebase handed over that no agent owes any more — a newer main was noted [overtaken-handover-is-unheard], or that rebase was made, recorded failed or is otherwise no longer owed — which leaves the inbox and is not given back. An identical failure repeated is heard once: a conductor turn that failed or was cancelled gives back every other item it heard, so the next conductor turn hears them again, and one that completed has heard them. core-buffer decides there what runs next on a unit: a next turn, a proposed unit for the person to grant, or an operator ask, which binds the unit's pending call where its turn asked and is otherwise its conductor turn's own ask [conductor-asks-go-to-the-person], so the person's answer reaches the conductor as that turn's resolution."
  {:evidence "round" :owner core-buffer :reads [core-buffer canvas.core.buffer/decisions] :kind "guarantee" :source "judged"})

(Claim input-ahead-of-background
  "core-writer takes a command marked as a person's input ahead of every command not so marked — background ones, such as turn outcomes, observations and due timers — and not already in the batch being committed, and a batch commits a bounded number of commands, so such input waits on at most the batch in progress and earlier input, whatever the number of workstreams or the background backlog. Which commands carry the mark is decided where they are sent [background-process-sends-no-input]."
  {:evidence "round" :owner core-writer :reads [core-writer canvas.core.writer/submit!] :kind "guarantee" :source "judged"})

(Claim background-process-sends-no-input
  "Once a process has said that it serves no person, core-client drops the mark of a person's input from every command it sends the core, whatever the sender it shares with a surface put on it."
  {:evidence "test" :owner core-client :reads [core-client canvas.core.client/request! canvas.core.client/send-in-background!] :kind "guarantee" :source "judged"})

(Claim input-ahead-of-background-reads-never-wait
  "core-api answers reads from committed state without waiting on core-writer, save a read that names a position it must not be answered before, as one following a command does: it waits, under a deadline, until the core holds that position, and is answered that the core is behind where it does not by then."
  {:evidence "round" :owner core-api :reads [core-api canvas.core.api/request] :kind "guarantee" :source "judged"})

(Claim input-ahead-of-background-feed-buffers
  "core-feed delivers to each subscriber from a buffer of its own, cutting off one that falls behind to resume from its last position."
  {:evidence "round" :owner core-feed :reads [core-feed canvas.core.feed/subscribe! canvas.core.feed/take!] :kind "guarantee" :source "judged"})

(Claim conductor-asks-go-to-the-person
  "An ask a conductor turn raises is never answered or returned for exploration by a conductor: core-buffer raises it, as it was asked and whether or not it offers options, as an operator ask bound to that turn's own pending call — but one a later conductor turn overtook unraised, or one on a workstream closed for good [a-close-leaves-nothing-waiting-on-an-answer] — and withdrawing that operator ask when its premise changes [operator-ask-lives-with-its-call] answers nothing the person said: it resolves the turn's call with the refusal and its reason, and the conductor turn resumes with that resolution."
  {:evidence "round" :owner core-buffer :reads [core-buffer canvas.core.buffer/call-tool] :kind "guarantee" :source "judged"})

(Claim operator-asks-are-decision-ready
  "Every operator ask core-ask-tool carries states the question, what was explored and the options of its decision, each with its consequence, or one entry per decision, whose options, where it gives any, each say theirs — an ask missing any of these is refused, naming what to add — and carries every option, consequence and recommendation its agent gave, as given; a recommendation is asked for only when the agent holds one."
  {:evidence "round" :owner core-ask-tool :reads [core-ask-tool canvas.core.ask-tool/respond canvas.core.ask-tool/content] :kind "guarantee" :source "judged"})

(Claim effects-recorded-before-attempted
  "An external effect a command core-writer decides produces is attempted only after a commit records it under that command's key, and once the migration is complete every external effect nido attempts is produced so, save what a verb that installs, starts, stops, upgrades or moves the core, the intake host or the dashboard does to those services: it has to work while no core serves to record it first."
  {:evidence "round" :owner core-writer :reads [core-writer canvas.core.writer/submit!] :kind "guarantee" :source "judged"})

(Claim effects-recorded-before-attempted-unknown-on-recovery
  "On recovery a unit turn whose launcher died and that still runs apart from it is taken back and awaited to the outcome it comes to [start-is-recovery-ends-running-turns], and core-reconcile records any other as failed with its actions unknown once its Enclosure is confirmed ended [reap-converges]. Either way the turn holds its unit until its outcome is recorded, and an unknown holds it until it is settled, so nothing else runs on that unit meanwhile; what is safe to repeat and a crash cut short is made again rather than recorded unknown: a session bring-up or stop, and a step of a queued landing, whose next attempt first reads main for a push nobody answered [cut-off-push-read-from-main]."
  {:evidence "round" :owner core-reconcile :reads [core-reconcile canvas.core.reconcile/reap!] :kind "guarantee" :source "judged"})

(Claim effects-recorded-before-attempted-conductor-settles
  "A unit with an effect whose outcome is unknown starts and resumes nothing until the workstream's conductor settles that unknown [unknowns-settled-admit-again]. core-buffer tells the conductor of each: the key to settle it under, the unit's worktree where its session has one, to find out what happened before settling it, and to ask the person, by an ask of its own [conductor-asks-go-to-the-person], only when an effect outside the worktree may have happened, nothing it can read tells whether it did, and doing it twice would matter. The conductor settles it by saying how it established what happened, and that is recorded as it said it; the core does not check it, so whether an effect is repeated or missed rests on what the conductor found."
  {:evidence "round" :owner core-buffer :reads [core-buffer canvas.core.buffer/decisions] :kind "guarantee" :source "judged"})

(Claim unknowns-settled-admit-again
  "core-domain refuses a Job's admission, and the record of an admitted Job's Attempt, while its unit has an unknown, and core-buffer's dispatcher asks for no admission on such a unit; once the unit's unknowns settle, the dispatcher asks for a Job's admission, and core-turn's recorder for its Attempt's record, under a key that counts the unknowns settled on the unit, so neither refused under an unknown recorded after it was asked for answers that Job again, and an otherwise runnable Job is admitted and started."
  {:evidence "test" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})

(Claim a-retry-converges-on-the-newest-state
  "A convergence core-turn schedules again — for a legacy Attempt not yet ended — carries no state of its own: when it runs, core-turn converges the stream on the newest committed state it holds, so a retry never acts on a state a later commit it already consumed replaced."
  {:evidence "test" :owner core-turn :reads [core-turn] :kind "guarantee" :source "judged"})

(Claim events-are-inputs
  "Every event core-domain yields is one of three: an input nido cannot recompute — a person's command, a turn's outcome, a conductor's judgement, a merge; an observation recorded as seen at a moment, which a later event ends, such as an Attempt whose process would not go when its end was asked for; or what a decision derives from the state and the events of its own transaction — a Job's admission, its AccountingRow, its settlement or its cancellation because its Owner ended — which the log keeps only where its other facts do not imply it, such as an admission committed later than the Job's opening, and which the fold otherwise derives again by the same rule, so a replay holds what the writer held. No event states a current condition as standing true."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/fold] :kind "guarantee" :source "judged"})

(Claim rebase-entry-only-by-its-command
  "decide refuses an :append-entry of a :rebased or :rebase-failed entry: such an entry is appended only in the commit of the command that records that rebase or its failure, or the end of the core's own rebase Job, so what the fold makes of one was decided by that command."
  {:evidence "test" :owner canvas.core.domain/decide :reads [canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim events-are-inputs-legacy-import
  "A :workstream-created event the retired legacy-ledger import committed, which is marked imported, and the entries committed with it stay in the log with their content as written; core-domain's fold reads them as the legacy records they are, keeping the imported identity and, of each entry, its place in the ledger, the row its kind is indexed by, and of its content nothing but what the fold reads from any entry: the outcome a :closed entry names, the step a :landing entry records, and the unit and main a :rebased or :rebase-failed entry names, since the log keeps a rebase as its entry [rebase-entry-only-by-its-command]."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/evolve core-domain] :kind "guarantee" :source "judged"})

(Claim executor-state-is-a-handle
  "What core-turn records of a turn's executor is a handle, never the provider's session state: what its adapter needs to name the conversation again and to finish with an Attempt once it is over. It is committed on the Attempt's record before the Attempt's process starts, so whichever core awaits the Attempt to its end hands its executor the same one, and it is carried to the turn's next Attempt to resume the conversation. A conversation its executor can no longer resume, and an Attempt no core can await any more, its Launcher gone and nothing of it running apart, is that turn's failed outcome, recorded like any other."
  {:evidence "round" :owner core-turn :reads [core-turn canvas.core.turn/start] :kind "guarantee" :source "judged"})
