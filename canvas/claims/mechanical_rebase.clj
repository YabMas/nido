(ns canvas.claims.mechanical-rebase
  "The claims the mechanical-rebase design (ws-20261220-e9fa2d) commits nido to: the core brings
   every unit that owes a rebase onto its project's newest main itself, as a command Job that runs
   no agent and no check, only while nothing and nobody is at work in the unit's session. A rebase
   that conflicts is put back and handed to the unit's agent; one that keeps failing is tried again
   by the core a bounded number of times before it is handed over too.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.rebase :as lrebase]
            [canvas.coordinator.view.rebases :as view]
            [canvas.core.buffer :as buffer]
            [canvas.core.domain :as domain]
            [canvas.core.rebase :as rebase]
            [canvas.session.chat :as chat]
            [canvas.session.fleet :as fleet]
            [canvas.tasks.nido-rebase :as tasks]))

;; ── who owes the rebase, and when the core tries it ─────────────────────────

(Claim rebase-is-the-cores-until-handed-over
  "owed-by answers :agent only for a unit whose rebase onto that same main was handed over, and :core for every other unit that owes one."
  {:evidence "round" :owner rebase/owed-by :reads [rebase/owed-by] :kind "guarantee" :source "judged"})

(Claim core-rebase-due-only-when-owed
  "core-rebases-due names only units that rebases-owed names."
  {:evidence "round" :owner domain/core-domain :reads [domain/core-rebases-due domain/rebases-owed] :kind "guarantee" :source "judged"})

(Claim core-rebase-due-only-when-nothing-holds-the-unit
  "core-rebases-due names only units that are open, not held, with a ready session, no open question to the person concerning them, nothing unknown about their last Job, and no admitted Job of theirs unended."
  {:evidence "round" :owner domain/core-rebases-due :reads [domain/core-rebases-due] :kind "guarantee" :source "judged"})

(Claim core-rebase-due-once-the-unit-is-free
  "core-rebases-due names every unit owing the core a rebase that none of [core-rebase-due-only-when-nothing-holds-the-unit]'s conditions excludes and due? answers true for."
  {:evidence "round" :owner domain/core-rebases-due :reads [domain/core-rebases-due] :kind "guarantee" :source "judged"})

(Claim due-unless-waiting-after-a-try
  "due? is false for a rebase the core owes only while the wait after its last try onto that main runs."
  {:evidence "round" :owner rebase/due? :reads [rebase/due?] :kind "guarantee" :source "judged"})

(Claim core-opens-the-rebase-due
  "rebases answers, for every unit core-rebases-due names, the opening of one Job on the command executor that runs nido's rebase step for that unit onto its project's newest noted main."
  {:evidence "round" :owner buffer/rebases :reads [buffer/rebases] :kind "guarantee" :source "judged"})

(Claim rebase-step-runs-the-cores-release
  "The rebase step rebases runs is the one of the release the core runs, never of the working copy it rebases."
  {:evidence "round" :owner buffer/rebases :reads [buffer/rebases] :kind "guarantee" :source "judged"})

(Claim rebase-rules-run-on-every-commit
  "start submits what rebases answers on every commit it is handed."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/start buffer/rebases] :kind "guarantee" :source "judged"})

(Claim rebase-rules-run-when-a-wait-ends
  "start submits what rebases answers once the wait after a try of a rebase ends."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/start buffer/rebases] :kind "guarantee" :source "judged"})

(Claim core-rebase-admitted-only-when-due
  "decide starts the core's rebase Job of a unit only when core-rebases-due names that unit in the state it commits on."
  {:evidence "round" :owner domain/core-domain :reads [domain/decide domain/core-rebases-due] :kind "guarantee" :source "judged"})

(Claim core-rebase-is-onto-the-newest-main
  "decide refuses to open the core's rebase Job onto any commit but the newest main noted for the unit's project in the state it commits on."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim rebase-step-runs-no-check
  "The rebase step runs no check or test of the project."
  {:evidence "round" :owner tasks/step-cmd :reads [tasks/step-cmd] :kind "guarantee" :source "judged"})

(Claim rebase-step-runs-no-agent
  "The rebase step starts no agent."
  {:evidence "round" :owner tasks/step-cmd :reads [tasks/step-cmd] :kind "guarantee" :source "judged"})

(Claim rebase-step-looks-in-the-unit-s-own-home
  "The rebase step has bring-onto! look for somebody in the session home of the unit's own project, which may not be its workstream's."
  {:evidence "round" :owner tasks/step-cmd :reads [tasks/step-cmd] :kind "guarantee" :source "judged"})

(Claim obsolete-waiting-rebase-bars-nothing
  "The core's rebase Job of a unit that waits to be admitted — its admission returned before an Attempt of it was recorded — is ended once a newer main is noted for the unit's project, the unit is recorded as holding the main it rebases onto, a failed rebase of the unit onto that main is recorded, the unit's change enters the landing queue or the unit ends, and from then on bars neither a rebase onto a newer main nor any Job of the unit."
  {:evidence "round" :owner domain/core-domain :reads [domain/evolve domain/core-rebases-due] :kind "guarantee" :source "judged"})

(Claim waiting-jobs-bar-no-newer-rebase
  "While a unit's automatic first Job and the agent Job started as its rebase both wait, neither ever admitted, a newer main noted for the unit's project leaves the core able to open and admit its own rebase Job of the unit."
  {:evidence "round" :owner domain/core-domain :reads [domain/decide domain/evolve domain/violations domain/core-rebases-due] :kind "guarantee" :source "judged"})

(Claim agent-share-printed-over-all-owed
  "The rebase figures print the owed rebases an agent was needed for as a fraction and a percentage of the same rebases: every one owed in the window."
  {:evidence "round" :owner tasks/figures-cmd :reads [tasks/figures-cmd] :kind "guarantee" :source "judged"})

(Claim rebase-step-reports-what-bring-onto-answered
  "The rebase step reports to the core the outcome bring-onto! answered, unchanged."
  {:evidence "round" :owner tasks/step-cmd :reads [tasks/step-cmd] :kind "guarantee" :source "judged"})

(Claim core-rebase-runs-as-it-is-opened
  "decide admits the core's rebase Job in the commit that opens it."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

;; ── what the rebase leaves alone ────────────────────────────────────────────

(Claim units-turn-waits-for-the-core-rebase
  "decide admits no agent Job of a unit while a rebase Job of the core's for that unit runs, core-rebases-due names the unit, or core-rebases-due would name it but for cancelled Jobs of the unit whose processes are being ended."
  {:evidence "round" :owner domain/core-domain :reads [domain/decide domain/core-rebases-due] :kind "guarantee" :source "judged"})

(Claim queued-units-turn-waits-while-behind
  "decide admits no agent Job of a unit that was never admitted before while the landing queue is moving the unit's change and the unit's base differs from its project's newest noted main."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim unit-job-not-started-while-held
  "decide starts or resumes no agent Job of a unit while the unit is held."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim unit-job-not-started-without-a-ready-session
  "decide starts or resumes no agent Job of a unit while its session is not ready."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim unit-job-not-started-with-unknowns
  "decide starts or resumes no agent Job of a unit while anything is unknown about its last Job."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim unit-job-not-started-while-a-question-concerns-it
  "decide starts or resumes no agent Job of a unit while an open question to the person concerns it."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim waiting-turn-bars-no-core-rebase
  "An agent Job of a unit that was never admitted does not keep core-rebases-due from naming the unit."
  {:evidence "round" :owner domain/core-rebases-due :reads [domain/core-rebases-due] :kind "guarantee" :source "judged"})

(Claim occupied-session-is-not-moved
  "bring-onto! changes nothing in a session occupancy does not answer :vacant for, and answers :occupied."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim vacant-only-when-no-other-process-is-there
  "occupancy answers :vacant only when no process but those it is told are the session's own sits in the session's worktree or home and nothing holds a connection to its nREPL port."
  {:evidence "round" :owner fleet/occupancy :reads [fleet/occupancy] :kind "guarantee" :source "judged"})

(Claim who-works-in-a-session-has-a-process-there
  "Whoever is working in a session, save in an editor that runs nothing there, has a process sitting in its worktree or home, or a connection to its nREPL port."
  {:evidence "round" :owner fleet/occupancy :reads [fleet/occupancy] :kind "assumption" :source "judged"})

(Claim nidos-own-processes-are-nobody
  "The rebase step gives bring-onto! as the session's own every process nido started, save those of a chat of one of the clutch's sessions, of the clutch's operator and of another of the clutch's Jobs still running that is no service of a Session."
  {:evidence "round" :owner tasks/step-cmd :reads [tasks/step-cmd] :kind "guarantee" :source "judged"})

;; Another clutch's chats and Jobs are nido's own here because every project belongs to one
;; clutch: they work in other projects' repositories, never on this unit's arc. An operator's
;; process is what a person started from nido, and its Enclosure does not say which clutch's: it
;; counts as somebody whichever clutch started it, which only makes the rebase wait.
(Claim other-clutchs-processes-are-nobody
  "The rebase step gives bring-onto! as the session's own every process another clutch's nido started, its chats and Jobs included, save its operator's."
  {:evidence "round" :owner tasks/step-cmd :reads [tasks/step-cmd] :kind "guarantee" :source "judged"})

(Claim no-other-clutch-works-in-a-unit-s-session
  "Nobody works in a unit's session through a chat or a Job of a clutch other than the one that holds the unit."
  {:evidence "round" :owner tasks/step-cmd :reads [tasks/step-cmd] :kind "assumption" :source "judged"})

(Claim carried-names-every-workspace-the-rebase-moves
  "carried names every other workspace of the repository whose working-copy commit a rebase-onto! of the session onto that commit would rewrite."
  {:evidence "round" :owner chat/session-change :reads [chat/carried chat/rebase-onto!] :kind "guarantee" :source "judged"})

(Claim carried-workspace-occupied-is-not-moved
  "bring-onto! answers :occupied, changing nothing, when the rebase would rewrite a commit on which the working copy of another workspace stands that occupancy does not answer :vacant for."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim hold-leaves-a-running-core-rebase
  "Holding a unit leaves a rebase Job of the core's that is running for it to end by itself."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim release-ends-the-wait
  "Releasing a unit ends the wait after its last try of a rebase the core owes."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim uncommitted-work-survives-the-rebase
  "Once rebase-onto! has answered, every uncommitted edit the working copy held is in the working copy, in a path it names conflicted, or — when undoing the rebase itself failed — in the commit its failure names."
  {:evidence "round" :owner chat/rebase-onto! :reads [chat/rebase-onto!] :kind "guarantee" :source "judged"})

(Claim uncommitted-work-survives-the-undo
  "Once abandon-rebase! has answered :restored, the working copy holds every uncommitted edit it held before that rebase."
  {:evidence "round" :owner chat/abandon-rebase! :reads [chat/abandon-rebase!] :kind "guarantee" :source "judged"})

(Claim failed-undo-loses-no-work
  "When abandon-rebase! answers :failed, every uncommitted edit the working copy held before the rebase is in a commit the session's rebase record names."
  {:evidence "round" :owner chat/abandon-rebase! :reads [chat/abandon-rebase!] :kind "guarantee" :source "judged"})

(Claim failed-rebase-loses-no-work
  "When rebase-onto! answers :failed, the working copy holds every uncommitted edit it held before the call — or, where the rebase was cut off part-way and undoing it failed too, the commit its answer names holds them."
  {:evidence "round" :owner chat/rebase-onto! :reads [chat/rebase-onto!] :kind "guarantee" :source "judged"})

(Claim rebase-pushes-nothing
  "rebase-onto! pushes no branch or bookmark."
  {:evidence "round" :owner chat/rebase-onto! :reads [chat/rebase-onto!] :kind "guarantee" :source "judged"})

(Claim arriving-mid-rebase-is-accepted
  "A person who opens a session in the seconds between the core's look at it and the end of its rebase may see files move."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "assumption" :source "judged"})

;; ── how a try ends ──────────────────────────────────────────────────────────

(Claim rebased-only-when-it-holds-the-main
  "bring-onto! answers :rebased only when the working copy holds the commit with no conflict in the arc's own commits."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim clean-rebase-answers-rebased
  "bring-onto! answers :rebased whenever the session is vacant and the rebase it makes completes with no conflict."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim cut-off-rebase-is-undone
  "rebase-onto! undoes a rebase cut off part-way after its rewrite took effect — its command refused, killed or past its deadline, or a read after it of the workspaces it carried or the conflicts it left failing — before it answers, save where undoing it fails, which it answers :failed."
  {:evidence "round" :owner chat/rebase-onto! :reads [chat/rebase-onto!] :kind "guarantee" :source "judged"})

(Claim cut-off-rebase-answers-failed
  "bring-onto! answers :failed for a rebase that rebase-onto! cut off part-way."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim others-conflicts-stop-no-rebase
  "rebase-onto! never refuses a jj working copy's rebase for a conflict held only in commits that neither the working copy sits on nor stand on a commit of its own arc — other work on main, also where the arc was moved by hand onto a newer main than its last recorded rebase."
  {:evidence "round" :owner chat/rebase-onto! :reads [chat/rebase-onto!] :kind "guarantee" :source "judged"})

(Claim conflict-answers-conflicted
  "bring-onto! answers :conflicted, naming every conflicted path, whenever the rebase it makes leaves a conflict and the arc is put back."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim what-cannot-be-made-answers-failed
  "bring-onto! answers :failed whenever the fetch, the rebase or the putting back could not be made."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim reported-outcome-is-settled
  "evolve folds the outcome a rebase Job of the core's reported into its unit as settled answers for it."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim outcome-commits-with-the-jobs-end
  "The outcome of the core's rebase Job is folded into its unit in the same commit that ends the Job."
  {:evidence "round" :owner domain/core-domain :reads [domain/decide domain/evolve] :kind "guarantee" :source "judged"})

(Claim rebased-sets-the-base
  "settled makes the commit a :rebased outcome names the unit's base."
  {:evidence "round" :owner rebase/settled :reads [rebase/settled] :kind "guarantee" :source "judged"})

(Claim core-rebase-recorded-as-unchecked
  "A :rebased outcome appends one :rebased entry that says the core made the rebase and that nothing was checked after it."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim clean-rebase-wakes-nobody
  "A :rebased outcome puts no item in the conductor's inbox."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim conflicting-rebase-is-always-put-back
  "Whenever the rebase bring-onto! makes leaves a conflict, bring-onto! has the arc put back before it answers — by abandon-rebase!, or by rebase-onto! undoing it, a git rebase stopped while it held the working copy's edits aside included — save where putting it back failed, which it answers :failed."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim conflict-is-put-back
  "bring-onto! answers :conflicted only once the arc is restored to the commits it had."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim a-conflict-not-put-back-is-named
  "When a rebase onto the commit, made by bring-onto! or left by an earlier try of the core's, conflicts and cannot be put back, the :failed outcome bring-onto! answers names the conflicted paths, save where they could not be read."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim conflicts-are-reported-by-some-try
  "When the core's rebase of a unit onto a main conflicts, at least one of the core's tries onto that main reports the conflicted paths to the core before the rebase is handed over."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "assumption" :source "judged"})

(Claim stranded-is-the-core-try-s-own
  "bring-onto! puts back as an earlier try's only the very rebase that try made, told by a token the try handed rebase-onto! and kept beside it; a later rebase onto the same commit — an agent's, made after the try's was abandoned — is never put back."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim stranded-rebase-is-put-back-first
  "bring-onto! abandons a rebase an earlier try of the core's left unfinished before it rebases."
  {:evidence "round" :owner lrebase/bring-onto! :reads [lrebase/bring-onto!] :kind "guarantee" :source "judged"})

(Claim conflict-hands-the-rebase-over
  "settled hands the rebase over on a :conflicted outcome."
  {:evidence "round" :owner rebase/settled :reads [rebase/settled] :kind "guarantee" :source "judged"})

(Claim handed-over-names-the-conflict
  "settled hands a rebase over with the conflicted paths the newest outcome onto that main to name any named, whichever outcome hands it over."
  {:evidence "round" :owner rebase/settled :reads [rebase/settled] :kind "guarantee" :source "judged"})

(Claim handed-over-is-heard-once
  "A rebase of an open unit handed over onto the project's newest noted main puts one item in the conductor's inbox, naming the unit, that main and the conflicted paths or the reason it kept failing. While the landing queue is moving the unit's change at a step before :needs-work, the item is kept back instead, and it is put in the inbox when the change leaves those steps — withdrawn, or waiting on the person after its interruptions — if an agent still owes the rebase onto that main then. It is dropped when that rebase is no longer owed, the change having landed or a newer main having been noted, and when the change comes to need work, which wakes the conductor with an item of its own."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim overtaken-outcome-is-not-heard
  "An outcome naming a commit that is no longer the project's newest noted main puts no item in the conductor's inbox."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim overtaken-handover-is-unheard
  "Noting a newer main, or recording a unit's rebase as made or as failed, takes every unheard handed-over rebase that no agent owes any more out of the inbox, and a conductor turn that gives back what it heard gives none such back."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim failed-try-waits-longer-each-time
  "settled makes the wait after each :failed outcome in a row onto one main longer, up to the policy's ceiling."
  {:evidence "round" :owner rebase/settled :reads [rebase/settled] :kind "guarantee" :source "judged"})

(Claim try-without-an-outcome-is-a-failed-one
  "A rebase Job of the core's that ends with no outcome is settled as :failed."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim failures-in-a-row-hand-the-rebase-over
  "settled hands the rebase over when the :failed outcomes in a row onto one main reach the policy's cap."
  {:evidence "round" :owner rebase/settled :reads [rebase/settled] :kind "guarantee" :source "judged"})

(Claim failure-below-the-cap-wakes-nobody
  "A :failed outcome that does not hand the rebase over puts no item in the conductor's inbox."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim occupied-is-no-failure
  "settled counts an :occupied outcome toward no cap."
  {:evidence "round" :owner rebase/settled :reads [rebase/settled] :kind "guarantee" :source "judged"})

(Claim occupied-is-tried-again-later
  "settled makes a rebase that found its session occupied wait the policy's recheck time before it is due again."
  {:evidence "round" :owner rebase/settled :reads [rebase/settled] :kind "guarantee" :source "judged"})

(Claim newer-main-starts-over
  "due? is true at once for a rebase the core owes onto a main it has not yet tried."
  {:evidence "round" :owner rebase/due? :reads [rebase/due?] :kind "guarantee" :source "judged"})

;; ── what the next turn is told ──────────────────────────────────────────────

(Claim moved-base-is-told-to-the-next-turn
  "The first agent Job of a unit admitted after the unit's base changed from a commit nido knew it to be is told that commit and the commit it is now, and that an earlier result still stands unless what the new base brought in changes something it rests on."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

;; ── the risk, and the figures ───────────────────────────────────────────────

(Claim break-found-at-landing-is-accepted
  "A break that main's move and the change cause together, with no conflict between them, is first found at the landing or by the next turn that runs the tests."
  {:evidence "round" :owner domain/core-domain :reads [domain/core-domain] :kind "assumption" :source "judged"})

(Claim rebase-baseline-kept
  "The rebase figures for the mothership's nido project over the seven days to 2026-12-20 are entry 4 of ws-20261220-e9fa2d's ledger."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

(Claim figures-count-turns-a-moved-main-alone-woke
  "figures answers how many conductor turns of the window heard only items a moved main caused, beside how many ran."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

(Claim figures-give-the-delay-to-the-rebase
  "figures answers the median and the p90 of the time from a main move to the :rebased entry that answers it."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

(Claim figures-give-the-share-an-agent-was-needed-for
  "figures answers the share of owed rebases that were handed to an agent."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

(Claim figures-read-any-window
  "figures answers for any past window from the core's records of that window."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})
