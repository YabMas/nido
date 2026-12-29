(ns canvas.claims.landing-queue
  "The claims the landing-queue design (ws-20261220-a21f2d) commits nido to: once the person
   presses Land on a project that pushes main, the core takes the change there without an agent —
   queued in Land order, prepared outside the lane, gated inside it, its end a typed outcome that
   alone decides what follows.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.runtime :as runtime]
            [canvas.coordinator.lane.landing :as lane-landing]
            [canvas.coordinator.view.landings :as view]
            [canvas.coordinator.work :as work]
            [canvas.core.buffer :as buffer]
            [canvas.core.domain :as domain]
            [canvas.core.facts :as facts]
            [canvas.core.fold :as fold]
            [canvas.core.landing :as landing]
            [canvas.core.reconcile :as reconcile]
            [canvas.core.release :as release]
            [canvas.core.vocab :as vocab]
            [canvas.design.footprint :as footprint]
            [canvas.domain.model :as model]
            [canvas.review.implementation :as review]
            [canvas.tasks.nido-container :as nido-container]
            [canvas.tasks.nido-land :as land]
            [canvas.tasks.nido-test :as nido-test]
            [canvas.tasks.nido-workstream :as nw]
            [canvas.ui.surface :as surface]))

;; ── the queue ────────────────────────────────────────────────────────────────

(Claim land-queues-the-change
  "Giving a workstream whose landing pushes main the :merge grant, while none of its changes is queued and its landing order lets an open unit land next, puts one change in the landing queue in the same commit: that of the open unit its landing order puts next, the earliest opened among several."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim queued-only-under-a-held-grant
  "decide admits a command queueing a unit's change only while the workstream holds the :merge grant and its landing pushes main."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim place-is-the-lands-log-position
  "A queued change's place is the position in the core's log of the commit that gave its Land."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim commit-positions-are-unique
  "No two commits share a position in the core's log."
  {:evidence "round" :owner facts/translate :reads [facts/translate] :kind "guarantee" :source "judged"})

(Claim place-kept-through-every-step
  "No transition changes a queued change's place."
  {:evidence "round" :owner landing/transition :reads [landing/transition] :kind "guarantee" :source "judged"})

(Claim queue-holds-each-change-once
  "queue answers every queued change across the workstreams exactly once."
  {:evidence "round" :owner landing/queue :reads [landing/queue] :kind "guarantee" :source "judged"})

(Claim queue-in-place-order
  "queue orders changes by place, earliest first."
  {:evidence "round" :owner landing/queue :reads [landing/queue] :kind "guarantee" :source "judged"})

(Claim queue-is-folded-from-the-log
  "A workstream's queued change, with its place and step, is state evolve folds from committed events alone."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim core-starts-owed-steps
  "On every commit, and once the earliest landing backoff ends, the dispatcher submits the opening of one command-executor Job for each step landing/owed answers."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/landings buffer/start] :kind "guarantee" :source "judged"})

(Claim step-runs-the-running-release
  "A landing Job the dispatcher opens runs the landing verb of the release the core runs, never the code of the worktree it lands."
  {:evidence "round" :owner buffer/landings :reads [buffer/landings] :kind "guarantee" :source "judged"})

(Claim single-unit-land-wakes-no-conductor
  "A Land that queues a change puts nothing in the conductor's inbox."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim landing-job-end-wakes-only-for-work
  "The end of a landing Job before its push puts an item in the conductor's inbox only when its outcome is :needs-work."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim owed-steps-wait-for-the-units-jobs
  "owed answers no step for a unit while a Job of that unit is neither terminal nor never admitted."
  {:evidence "round" :owner landing/owed :reads [landing/owed] :kind "guarantee" :source "judged"})

(Claim landing-goes-before-a-waiting-turn
  "While a unit's agent Job never admitted waits only because the landing queue is moving the unit's change and the unit's base is not its project's newest noted main [canvas.claims.mechanical-rebase/queued-units-turn-waits-while-behind], decide starts and admits a step of the change's landing beside it."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim owed-step-ignores-a-waiting-turn
  "owed answers a change's next step as if no Job of its unit were there that waits-for-the-landing? says waits for that landing."
  {:evidence "round" :owner landing/core-landing :reads [landing/owed landing/waits-for-the-landing?] :kind "guarantee" :source "judged"})

(Claim landing-step-admitted-behind-main
  "decide never refuses to admit a landing step's Job because its unit's base differs from its project's newest noted main; it refuses one while the core's own rebase of the unit has not ended."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim landed-change-ends-its-waiting-turn
  "The commit that records a queued change landed cancels every agent Job of its unit that was never admitted."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

;; ── outcomes ─────────────────────────────────────────────────────────────────

(Claim one-ending-per-landing-job
  "decide accepts one ending of a landing Job and refuses a second."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim silent-landing-job-is-interrupted
  "A landing Job that ends with its process having submitted no ending leaves its change the outcome :interrupted."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim outcome-alone-decides
  "transition decides a queued change's next step from its present step and an outcome's :outcome and :cause, never from its :words."
  {:evidence "round" :owner landing/transition :reads [landing/transition] :kind "guarantee" :source "judged"})

(Claim gate-answers-an-outcome
  "gate! answers, however it ends, a throw inside it included, a LandingOutcome or that the change must be prepared again."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim prepare-answers-ready-or-an-outcome
  "prepare! answers either that the change is ready, naming the main and the tip it was prepared at, or a :needs-work or :interrupted LandingOutcome."
  {:evidence "round" :owner land/prepare! :reads [land/prepare!] :kind "guarantee" :source "judged"})

(Claim unanswered-question-is-no-refusal
  "An attempt in which no question refused the change and some question could not be answered ends :interrupted, never :needs-work — save where what could not be read is a record of the change itself, its ledger or its newest review's outcome, or commits that outcome names and jj no longer holds: no later attempt reads those, so it ends :needs-work and says how to repair them. A jj that fails over commits it still holds is a question not answered, and so is a claim nothing holds back but a verdict nobody has given, on it, on an argument for it or on a premise of it; one that wants anything changed or accepted refuses the change."
  {:evidence "round" :owner land/nido-land :reads [land/prepare! land/gate!] :kind "guarantee" :source "judged"})

(Claim reported-refusal-outlives-the-check
  "A landing check whose report already holds a refusal other than claims nobody has judged [preparation-rejudges-what-main-moved] ends the attempt :needs-work, even when the check then runs out of its budget or its exit is never observed, save a check gate! reads on a main that moved since the preparation [moved-main-not-clear-prepares-again]."
  {:evidence "round" :owner land/nido-land :reads [land/prepare! land/gate!] :kind "guarantee" :source "judged"})

(Claim check-answers-kept-as-given
  "A landing check asked for a report has written each question's answer to it before it asks the next question, so a question that then throws or is cut off takes back no refusal an earlier one gave."
  {:evidence "round" :owner land/check :reads [land/check] :kind "guarantee" :source "judged"})

(Claim check-cut-short-never-clears
  "A landing check that did not exit zero is never read as clear, whatever the answers its report holds."
  {:evidence "round" :owner land/nido-land :reads [land/prepare! land/gate!] :kind "guarantee" :source "judged"})

;; ── interrupted ──────────────────────────────────────────────────────────────

(Claim interruption-requeued-with-backoff
  "An :interrupted outcome below the cap, save one by :never-fits, returns the change to :waiting until a delay that doubles with each interruption in a row has passed."
  {:evidence "round" :owner landing/transition :reads [landing/transition] :kind "guarantee" :source "judged"})

(Claim prepare-again-waits-for-no-delay
  "A change the gate sends back to be prepared again is :waiting with no delay."
  {:evidence "round" :owner landing/transition :reads [landing/transition] :kind "guarantee" :source "judged"})

(Claim prepare-again-is-no-interruption
  "A change the gate sends back to be prepared again keeps its count of interruptions."
  {:evidence "round" :owner landing/transition :reads [landing/transition] :kind "guarantee" :source "judged"})

(Claim interruption-cap-asks-the-person
  "When an interruption reaches the cap, or is by :never-fits, the workstream owes the person one question: try the landing again, or send the change back."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim interruption-retry-read-with-its-comment
  "An answer to the question an interruption cap raises that chose the option to try the landing again — the option's label alone, or the one line per question the person's answer renders when they add a comment — requeues the change and keeps its :merge grant; only an answer that chose no such option takes it out of the queue."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim interruptions-are-not-refusals
  "No :interrupted outcome is counted toward the refusals in a row that bring a landing back to the person."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

;; ── needs work ───────────────────────────────────────────────────────────────

(Claim needs-work-recorded-as-refused
  "A :needs-work outcome appends one :landing :refused entry carrying its :words, in the commit that records the outcome."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim needs-work-wakes-the-conductor
  "A :needs-work outcome puts one item naming the unit, the cause and the words in the conductor's inbox."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim pr-land-requeues-on-push-main
  "For a workstream whose landing pushes main, pr-land* queues the unit's change again."
  {:evidence "round" :owner nw/pr-land* :reads [nw/pr-land*] :kind "guarantee" :source "judged"})

(Claim waiting-change-blocks-nobody
  "Every :land step owed answers is for the earliest-placed :ready change whose unit may start a step."
  {:evidence "round" :owner landing/owed :reads [landing/owed] :kind "guarantee" :source "judged"})

(Claim ready-change-waits-only-for-the-lane
  "While some :ready change's unit may start a step, owed answers a :land step unless an upgrade is due or a Job waits for or holds the merge lane."
  {:evidence "round" :owner landing/owed :reads [landing/owed] :kind "guarantee" :source "judged"})

(Claim queued-change-directed-to-no-landing
  "brief directs no landing of a unit whose change is in the landing queue at a step before :needs-work."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim queued-change-directed-to-no-rebase
  "brief directs no rebase of a unit whose change is in the landing queue at a step before :needs-work."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

;; ── preparation and the lane ─────────────────────────────────────────────────

(Claim owed-step-runs-step-cmd
  "The Job opened for an owed landing step runs step-cmd for that change and that step."
  {:evidence "round" :owner release/run! :reads [release/run!] :kind "guarantee" :source "judged"})

(Claim prepare-step-prepares
  "step-cmd's :prepare step runs prepare! on the queued change, unless one of the things it reads first ends the attempt: the core's state of the change, an earlier push of the change nobody has answered, the review asked for before the preparation, or the tip to land."
  {:evidence "round" :owner land/step-cmd :reads [land/step-cmd] :kind "guarantee" :source "judged"})

(Claim clear-copy-is-ready
  "prepare! answers ready whenever the landing check clears its copy at the first reading, or at the reading after the judging when claims nobody had judged were all that the first one found."
  {:evidence "round" :owner land/prepare! :reads [land/prepare!] :kind "guarantee" :source "judged"})

(Claim ready-is-told-to-the-core
  "When prepare! answers a queued change ready, step-cmd submits to the core that the change is prepared."
  {:evidence "round" :owner land/step-cmd :reads [land/step-cmd] :kind "guarantee" :source "judged"})

(Claim prepared-change-becomes-ready
  "A :preparing change that is told prepared moves to :ready."
  {:evidence "round" :owner landing/transition :reads [landing/transition] :kind "guarantee" :source "judged"})

(Claim preparation-holds-no-lane
  "The Job of a :prepare step requests no exclusive."
  {:evidence "round" :owner buffer/landings :reads [buffer/landings] :kind "guarantee" :source "judged"})

(Claim preparations-run-side-by-side
  "owed answers a :prepare step for every waiting change whose unit may start a step and whose backoff has passed, whatever step the others are at, up to the preparation bound core-policy states."
  {:evidence "round" :owner landing/owed :reads [landing/owed] :kind "guarantee" :source "judged"})

(Claim prepared-means-checked-on-that-main
  "prepare! answers ready only when the landing check cleared a copy of the arc on the main it names."
  {:evidence "round" :owner land/nido-land :reads [land/prepare! land/check] :kind "guarantee" :source "judged"})

(Claim preparation-rejudges-what-main-moved
  "When the check on the copy finds claims unjudged, prepare! has them judged once by rejudge! before it answers."
  {:evidence "round" :owner land/prepare! :reads [land/prepare!] :kind "guarantee" :source "judged"})

(Claim preparation-judges-as-the-projects-reviewer
  "The :reviewer a preparation hands each judge it asks is what reviewer-for answers for the project's configured :reviewer."
  {:evidence "round" :owner land/nido-land :reads [land/prepare! land/claims-check] :kind "guarantee" :source "judged"})

(Claim rejudge-only-judges
  "rejudge! changes no file of the change."
  {:evidence "round" :owner review/rejudge! :reads [review/rejudge!] :kind "guarantee" :source "judged"})

(Claim rejudge-asks-only-the-unjudged
  "rejudge! asks the judge only about the claims that stand unjudged on the copy."
  {:evidence "round" :owner review/rejudge! :reads [review/rejudge!] :kind "guarantee" :source "judged"})

(Claim clear-preparation-starts-no-agent
  "prepare! starts no agent when the check on its copy leaves no claim unjudged, beyond the judge that check itself asks of claims a finding alone holds back [canvas.claims.unit-of-work/landing-asks-only-what-a-finding-alone-blocks]."
  {:evidence "round" :owner land/prepare! :reads [land/prepare!] :kind "guarantee" :source "judged"})

(Claim preparation-runs-no-turn
  "prepare! starts no turn of a conductor or of a unit."
  {:evidence "round" :owner land/prepare! :reads [land/prepare!] :kind "guarantee" :source "judged"})

(Claim queued-change-is-silent
  "No event about a unit whose change is in the landing queue at a step before :needs-work puts an item in the conductor's inbox, save its merge and an event that itself takes the change to :needs-work."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim lane-opened-for-one-ready-change
  "owed answers a :land step only while no Job of the clutch waits for or holds the merge lane."
  {:evidence "round" :owner landing/owed :reads [landing/owed] :kind "guarantee" :source "judged"})

(Claim land-step-opens-a-landing-job
  "The Job landings opens for a :land step has the JobType :landing."
  {:evidence "round" :owner buffer/landings :reads [buffer/landings] :kind "guarantee" :source "judged"})

(Claim queued-change-gated-in-its-land-step
  "step-cmd runs gate! only as the :land step, in the Job the core opened for that step."
  {:evidence "round" :owner land/step-cmd :reads [land/step-cmd] :kind "guarantee" :source "judged"})

(Claim land-step-runs-the-gate
  "step-cmd's :land step runs gate! on the queued change, unless the core's state of the change could not be read, which ends the attempt interrupted."
  {:evidence "round" :owner land/step-cmd :reads [land/step-cmd] :kind "guarantee" :source "judged"})

(Claim cleared-copy-is-tested
  "When the copy gate! makes on the current main is one the landing check cleared — in the preparation, where main has not moved since, else read again on that main — gate! runs on it the tests landing-tests answers."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim gate-rechecks-only-a-moved-main
  "Inside the lane and before it runs any test, gate! reads the landing check again exactly when origin's main is no longer the commit the change was prepared on."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim gate-starts-no-agent
  "gate! starts no agent."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim gate-reads-the-check-asking-no-judge
  "Every time gate! reads the landing check, it has the check ask no judge."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim moved-main-not-clear-prepares-again
  "gate! answers that the change must be prepared again exactly when either main moved since its preparation and the check read on the new main reported a refusal, however that check then ended, or ended with claims nobody has judged as all that keeps it from clearing; or main did not move and the check, read again for what reviews have said since, ended with such claims as all that keeps it from clearing."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim moved-main-repeats-only-copy-and-check
  "When main moved since the preparation, gate! repeats nothing of the preparation but the copy onto the new main and the reading of the landing check over it."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim judgement-stands-until-what-it-read-moves
  "claims-check counts a claim judged before main moved as still judged unless what that judgement read changed with the move."
  {:evidence "round" :owner land/claims-check :reads [land/claims-check] :kind "guarantee" :source "judged"})

(Claim pushed-only-with-tests-passed
  "gate! pushes a copy to main only after the tests landing-tests answers have passed on that copy, a test that passed on its rerun counted as passed."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim passing-copy-lands
  "gate! answers :landed for its copy, that copy's commit pushed to main, when the tests have passed on that copy — a test that passed on its rerun counted as passed — the ledger asked again and any landing check read again let it land, the core admits the push and origin takes it."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim ledger-asked-again-before-the-push
  "Before its push, gate! asks the workstream's ledger again whether the design stands and a slice may land."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim late-objection-read-before-the-push
  "gate! asks for the admission of its push only when, at its last reading of the reviews before asking, no review of the change had ended and no objection had been recorded in a fabric ledger the check reads since the check was last read, save an objection to a claim or an argument which that check read and nothing it checked rests on, or which neither the tree it read nor main names, or which that check's own judge recorded; a judgement that a finding does not hold dismisses that finding and is no objection."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim recorded-by-the-landing-itself
  "A change the queue lands has the append of its :merged entry attempted, once and best-effort, by the landing's own process once main holds the commit."
  {:evidence "round" :owner land/nido-land :reads [land/step-cmd land/record] :kind "guarantee" :source "judged"})

(Claim queued-landing-merges-its-unit-alone
  "A queued landing records merged the unit it landed and no other."
  {:evidence "round" :owner land/step-cmd :reads [land/step-cmd] :kind "guarantee" :source "judged"})

;; ── a red run ────────────────────────────────────────────────────────────────

(Claim failed-tests-rerun-once
  "When a landing's test run names failing tests, gate! runs exactly those tests once more on the same copy."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim named-tests-run-alone
  "Given a set of named tests, run runs those tests and no other."
  {:evidence "round" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

(Claim rerun-pass-counts-as-passed
  "A test run that itself ran to an exit within its budget, whose children all ran to an exit, none of them failing without naming a test, and whose failing tests all pass when rerun counts as passed."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim rerun-pass-lands-as-flaky
  "A :landed outcome names under :flaky every test that passed only when rerun."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim red-twice-needs-work
  "A test that fails again on its rerun ends the attempt :needs-work by :tests-red, whatever either run left unfinished."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim unnamed-failure-is-red
  "A test run one of whose children ran to a non-zero exit naming no failing test ends the attempt :needs-work by :tests-red, whatever the rerun of the tests other children named answers and whatever either run left unfinished."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim unfinished-run-is-interrupted
  "A test run one of whose children did not run to an exit, or that ran out of its budget or did not exit, ends the attempt :interrupted unless it or its rerun found a refusal [red-twice-needs-work] [unnamed-failure-is-red]."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim one-place-selects-the-tests
  "landing-tests alone decides which tests a landing runs."
  {:evidence "round" :owner footprint/landing-tests :reads [footprint/landing-tests] :kind "guarantee" :source "judged"})

(Claim rerun-ignores-the-selection
  "gate! chooses what to rerun from the failed run's report alone."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim flaky-shown-on-operations
  "The Operations page lists every test recorded flaky on a landing, with the landings it was recorded on."
  {:evidence "round" :owner surface/operations-home-cards :reads [surface/operations-home-cards] :kind "guarantee" :source "judged"})

;; ── a landing a person starts ────────────────────────────────────────────────

(Claim hand-started-landing-same-path
  "land reaches main only through prepare! and then gate!, the two a queued landing runs."
  {:evidence "round" :owner land/nido-land :reads [land/land land/prepare! land/gate!] :kind "guarantee" :source "judged"})

(Claim hand-started-landing-takes-the-lane
  "A landing a person starts runs gate! only inside a :landing Job that requests the merge lane."
  {:evidence "round" :owner land/nido-land :reads [land/land land/land-cmd] :kind "guarantee" :source "judged"})

(Claim hand-started-landing-prepares-outside
  "A landing a person starts opens its :landing Job only once prepare! has answered its change ready."
  {:evidence "round" :owner land/nido-land :reads [land/land land/land-cmd] :kind "guarantee" :source "judged"})

;; ── the upgrade ──────────────────────────────────────────────────────────────

(Claim landing-upgrades-nothing
  "No landing runs the core upgrade or the dashboard's move."
  {:evidence "round" :owner land/nido-land :reads [land/land land/step-cmd land/gate!] :kind "guarantee" :source "judged"})

(Claim landed-leaves-the-upgrade-owed
  "Every push main took joins the upgrade owed in core state."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim owed-upgrade-names-the-newest-landing
  "upgrade-owed names, of the landings it joins, the commit whose push the core admitted last."
  {:evidence "round" :owner landing/upgrade-owed :reads [landing/upgrade-owed] :kind "guarantee" :source "judged"})

(Claim dashboard-alone-iff-all-surface-only
  "An owed upgrade is the dashboard's alone exactly when every landing it stands for is Surface-only."
  {:evidence "round" :owner landing/join-upgrade :reads [landing/join-upgrade] :kind "guarantee" :source "judged"})

(Claim full-upgrade-due-when-drained-or-late
  "A full upgrade is due only onto a landed commit whose release has the data its readings go on from: onto the newest once no queued change is preparing, ready, landing or pushing, and, whatever the queue holds, onto the newest that has it once the oldest landing it stands for is older than the upgrade bound core-policy states, and in neither case before the time its last try left for the next one. The bound is on the wait for a quiet queue, never on the data: while no landed commit's release has any, none is due, however old the oldest landing is."
  {:evidence "test" :owner landing/core-landing :reads [landing/upgrade-due landing/upgrade-ready] :kind "guarantee" :source "judged"})

(Claim an-owed-upgrade-makes-no-data-in-the-lane
  "The Job that pays the upgrade the landings owe, which holds the merge lane, makes no data: it asks the core for the upgrade alone, which goes onto the image that made the data [a-landing-goes-onto-the-image-its-data-was-made-by] while that data stands [an-upgrade-begins-only-while-its-data-stands]. Where it stands no longer, or was made for another commit than they go onto now, nothing is moved and no landing is told paid or failed, so the upgrade stays owed, and the core has the data made outside the lane before another is due [an-upgrade-s-data-is-made-while-the-core-runs]. Data made twice in a row for one landing and deleted each time before its upgrade began is not made a third time: the upgrade failed."
  {:evidence "test" :owner land/nido-land :reads [land/upgrade-cmd land/restart-daemon!] :kind "guarantee" :source "judged"})

(Claim an-upgrade-begins-only-while-its-data-stands
  "upgrade!, told the board's data a release goes on from, looks whether it stands before it stops anything of its own, once no earlier upgrade is left cut off [upgrade-refuses-before-it-stops], and where it does not it stops nothing and answers that the data is what is missing."
  {:evidence "test" :owner runtime/upgrade! :reads [runtime/upgrade!] :kind "guarantee" :source "judged"})

(Claim busy-day-puts-no-upgrade-off
  "However often changes land, and whatever each makes the readings go on from, a full upgrade onto a landed commit whose data is made is due within the upgrade bound core-policy states and one making of that data, as long as the data can be made and no try is waited for: a landing that joins while data is being made does not start the making over."
  {:evidence "test" :owner landing/core-landing :reads [landing/upgrade-due landing/preparation-due] :kind "guarantee" :source "judged"})

(Claim upgrade-whose-data-cannot-be-made-failed
  "Where the making of what the owed upgrade goes onto answers that it cannot be, because a step of the release's own build or its own code failed, main does not hold the landing, or the clutch follows release tags, that upgrade failed as one that did not serve does: the running release goes on, and no upgrade is started until a newer landing joins it. What of the two a making's end is, the maker says [a-making-given-up-on-is-the-release-s-own-fault]. Where the making never started, was cut off, or is one to be tried again, that counts as a try that started no upgrade: it is tried again after the growing wait, and failed after as many in a row as core-policy bounds, its words naming the making."
  {:evidence "test" :owner land/upgrade-cmd :reads [land/upgrade-cmd] :kind "guarantee" :source "judged"})

(Claim dashboard-moved-alone-reads-the-rows-it-expects
  "The dashboard is moved alone for landings only while every landing the upgrade stands for is Surface-only, since any other one it stands for makes the upgrade a full one, while a landing main took after them, which the tree they are moved onto does not hold, stays owed an upgrade of its own; and the upgrader moves it alone only onto a tree in which every namespace outside the Surface band is the one the core serving it runs [surface-landing-moves-the-dashboard-alone-read-by-the-upgrader]. What defines a relation and shapes its rows lies outside Surface, so the rows the dashboard expects are of the form that core serves."
  {:evidence "round" :owner landing/join-upgrade :reads [landing/join-upgrade] :kind "guarantee" :source "judged"})

(Claim dashboard-move-due-at-once
  "An owed upgrade of the dashboard alone is due at once, or at the time its last try left for the next one."
  {:evidence "round" :owner landing/upgrade-due :reads [landing/upgrade-due] :kind "guarantee" :source "judged"})

(Claim due-upgrade-goes-before-the-next-landing
  "owed answers no :land step while upgrade-due answers one."
  {:evidence "round" :owner landing/core-landing :reads [landing/owed landing/upgrade-due] :kind "guarantee" :source "judged"})

(Claim upgrade-holds-the-lane
  "The upgrade verb puts the services onto a landing only while its own Job holds the merge lane, so it never runs beside a landing that is testing or pushing."
  {:evidence "round" :owner land/upgrade-cmd :reads [land/upgrade-cmd] :kind "guarantee" :source "judged"})

(Claim upgrade-reads-what-is-owed-in-the-lane
  "The upgrade verb reads the commit it is owed once it holds the lane."
  {:evidence "round" :owner land/upgrade-cmd :reads [land/upgrade-cmd] :kind "guarantee" :source "judged"})

(Claim upgrade-outlives-the-core
  "start-landing-upgrade! starts the upgrade verb that pays what the landings owe in a container of its own, so the core restart it performs does not end it."
  {:evidence "round" :owner runtime/platform-runtime :reads [runtime/start-landing-upgrade! runtime/verb-argv] :kind "guarantee" :source "judged"})

(Claim due-upgrade-is-started-without-a-commit
  "The reconciler starts a due upgrade within a minute of its coming due, whether or not anything commits, save while an upgrade runs already, whoever began it, where the serving release holds what is owed by then, and while one waits for its next try."
  {:evidence "round" :owner reconcile/start :reads [reconcile/start] :kind "guarantee" :source "judged"})

(Claim a-run-that-says-how-it-went-is-no-try
  "The core tells its reconciler of a run for the owed upgrade as one that ended without a word only where it exited neither 0 nor as one after which the upgrade stays owed; where what it exited with cannot be read, it is one without a word."
  {:evidence "test" :owner release/core-release :reads [release/core-release] :kind "guarantee" :source "judged"})

(Claim a-making-given-up-on-is-the-release-s-own-fault
  "An upgrade's maker answers that what a landing is owed cannot be made only where a step of the release's own build, or its own code making the data, failed, where nido's main does not hold the landing, or where the clutch follows release tags. A fetch, an export, a build or a making of the data that failed for anything else, or for what cannot be told from it, is answered as one to be tried again. For the build's own is taken a Dockerfile that does not parse, or its last step, which fetches nothing, ending by itself with a failure and the build saying nothing of a full disk. What is taken for its own code's the making itself says [a-making-of-the-data-says-whose-its-failure-is]."
  {:evidence "test" :owner nido-container/upgrade-run :reads [nido-container/upgrade-run] :kind "guarantee" :source "judged"})

(Claim a-making-of-the-data-says-whose-its-failure-is
  "A making of the board's data that failed is taken for the fault of the release's own code only where the program that makes it exited 1 and said something, and what it said is not that the JVM did not start, that memory, disk or open files ran out, or that its libraries could not be fetched. Any other failure, one that said nothing included, is tried once more there, and where that fails so too it is answered as one to be tried again."
  {:evidence "test" :owner release/make-readings! :reads [release/make-readings!] :kind "guarantee" :source "judged"})

(Claim upgrade-tries-are-counted
  "pay-upgrade! submits, before it starts another, every run for the owed upgrade, the making of its data among them, that did not start or ended without a word of how it went, as one more try in a row, with its reason, save where the serving release holds what is owed by then, which is submitted as paid. A run that began before the last try was counted is no further one. A run that ended well, and one that ended saying that the upgrade stays owed, because its data stands no longer or because it is now the whole clutch's, is no try [a-run-that-says-how-it-went-is-no-try]."
  {:evidence "round" :owner reconcile/pay-upgrade! :reads [reconcile/pay-upgrade!] :kind "guarantee" :source "judged"})

(Claim another-upgrade-is-awaited
  "While an upgrade somebody else began runs, pay-upgrade! starts none and submits no try: it submits only that another was met, and that only where an upgrade is due. Once none runs, the landings no upgrade has paid are submitted as paid where the serving release holds them all, and otherwise tried once due."
  {:evidence "round" :owner reconcile/pay-upgrade! :reads [reconcile/pay-upgrade!] :kind "guarantee" :source "judged"})

(Claim upgrade-tries-are-the-owed-upgrades
  "Joining a landing no try has stood for to the owed upgrade changes neither how many tries in a row it has had nor when its next is due. Of landings that tries have stood for, the upgrade has the most tries and the latest wait any of them has, never their sum, and a landing whose upgrade failed brings it neither."
  {:evidence "round" :owner landing/join-upgrade :reads [landing/join-upgrade] :kind "guarantee" :source "judged"})

(Claim upgrade-tries-are-bounded
  "decide's :answer-upgrade, told of a try that started no upgrade, keeps the landings it names owed, their next try after the landings' backoff core-policy states, until the tries in a row are as many as a landing's interruptions may be; then it records their upgrade failed, with the last try's reason. Told that another upgrade was met, or that the machine had no room for it, it puts them off without counting."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim lane-admits-in-arrival-order
  "Jobs waiting for the merge lane are admitted to it in the order they were opened."
  {:evidence "round" :owner buffer/decisions :reads [buffer/decisions] :kind "guarantee" :source "judged"})

(Claim landing-job-is-bounded
  "The :landing JobType declares a budget."
  {:evidence "round" :owner domain/job-type :reads [domain/job-type] :kind "guarantee" :source "judged"})

(Claim budget-ends-the-landing-job
  "A landing Job admitted for longer than its budget is ended by the dispatcher."
  {:evidence "round" :owner buffer/decisions :reads [buffer/decisions] :kind "guarantee" :source "judged"})

(Claim ended-landing-job-frees-the-lane
  "A landing Job that ends, however it ends, no longer holds the merge lane."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim failed-upgrade-waits-for-a-new-landing
  "An upgrade that failed is not started again until a landing pushed after every one it stood for joins it."
  {:evidence "round" :owner landing/core-landing :reads [landing/upgrade-owed landing/upgrade-due landing/join-upgrade] :kind "guarantee" :source "judged"})

(Claim landing-closes-the-record-with-its-workstream
  "While a workstream's change is in the landing queue, decide appends a :closed entry to its ledger only when it decides the :end-landing that reports the change landed, in the commit that closes the workstream, which it does only where no other unit of it is open; an :append-entry of one is refused."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

;; ── withdrawal and the grant ─────────────────────────────────────────────────

(Claim withdrawal-leaves-the-queue
  "Sending a workstream back, or spending its :merge grant, takes its change out of the landing queue."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim withdrawal-cancels-the-landing-job
  "The commit that takes a change out of the landing queue, other than that of the :end-landing its own landing Job reports its end with, cancels the change's unfinished landing Job."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim push-admitted-by-the-core
  "In nido's runtime gate! pushes only after the core has committed an admission of that push naming its commit. A landing a person runs outside it asks for none, and is not held back for that: the only core there is one of a home not yet cut over, which would take its services onto a main that runs in the runtime alone."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim admission-begins-the-push
  "A push begins with the commit admitting it: gate! does nothing between that answer and sending the push."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim withdrawn-change-is-not-admitted
  "decide refuses to admit the push of a change that is not in the landing queue under a held :merge grant, unless a person started that landing by hand."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim no-withdrawal-during-the-push
  "decide refuses a command that would take a change out of the landing queue exactly while that change's push has begun and is unanswered."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim cut-off-push-read-from-main
  "An attempt on a change whose last admitted push was never answered answers :landed, pushing nothing, when origin's main holds the commit that push named."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim grant-kept-through-the-queue
  "decide spends a :merge grant a change is queued under only by recording that change's unit merged or by withdrawing the change."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim merged-unit-spends-the-grant
  "Recording a queued change's unit merged spends the :merge grant it was queued under."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim withdrawal-spends-the-grant
  "Withdrawing a queued change spends the :merge grant it was queued under."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

;; ── what the person sees, and the figures ────────────────────────────────────

(Claim board-rows-carry-the-queued-change
  "The row list-workstreams gives a workstream with a queued change carries that QueuedLanding, its step and words included."
  {:evidence "round" :owner work/list-workstreams :reads [work/list-workstreams] :kind "guarantee" :source "judged"})

(Claim board-rows-carry-the-position
  "The row list-workstreams gives a workstream with a queued change carries the change's position in queue."
  {:evidence "round" :owner work/list-workstreams :reads [work/list-workstreams] :kind "guarantee" :source "judged"})

(Claim board-row-says-the-position
  "A board row with a queued change says its position in the queue."
  {:evidence "round" :owner surface/ui-components-row :reads [surface/ui-components-row] :kind "guarantee" :source "judged"})

(Claim board-row-says-the-step
  "A board row with a queued change says what the change is doing now."
  {:evidence "round" :owner surface/ui-components-row :reads [surface/ui-components-row] :kind "guarantee" :source "judged"})

(Claim board-row-says-why-requeued
  "A board row with a change that was requeued says why, in the words the change carries."
  {:evidence "round" :owner surface/ui-components-row :reads [surface/ui-components-row] :kind "guarantee" :source "judged"})

(Claim every-outcome-recorded-with-its-times
  "Every landing attempt's outcome is kept as a :landing entry on its workstream carrying the time each part of it took."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim flaky-tests-kept-on-the-entry
  "The :landing entry of a :landed outcome keeps every test the outcome names under :flaky."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim figures-from-the-records
  "figures is computed from typed :landing and :merged entries, the core's Job records and when the core says an upgrade paid for a landing, reading no printed output."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

(Claim baseline-is-kept
  "baseline answers the landing figures entry 4 of ws-20261220-a21f2d's ledger states for 2026-12-10 to 2026-12-20."
  {:evidence "round" :owner view/baseline :reads [view/baseline] :kind "guarantee" :source "judged"})

(Claim figures-measure-what-the-baseline-does
  "figures answers every measure baseline answers, in the same unit."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

(Claim figures-give-the-median
  "figures answers the median over pushed landings of the time each step took."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

(Claim figures-credit-the-upgrade-that-paid
  "figures counts in a pushed landing's :after-suite the minutes of the upgrade that paid for that landing, and never those of another, an upgrade onto an older landed commit that left it unpaid among them. A landing it cannot tell the paying upgrade of is left out of :after-suite: one no upgrade paid for in the window, one started by hand, and one whose workstream queued another since."
  {:evidence "test" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

(Claim figures-give-the-p90
  "figures answers the p90 over pushed landings of the time each step took."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

(Claim figures-give-lane-time-per-outcome
  "figures answers the minutes the lane was held for each outcome."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

(Claim figures-read-any-past-window
  "figures answers for any past window from the entries recorded in that window, and for the upgrades that paid for its landings from what the core still holds of them."
  {:evidence "round" :owner view/figures :reads [view/figures] :kind "guarantee" :source "judged"})

;; ── what the change establishes ──────────────────────────────────────────────

(Claim landing-facts-round-trip
  "translate keeps every landing-queue event as a fact naming everything the event changed."
  {:evidence "test" :owner facts/translate :reads [facts/translate] :kind "guarantee" :source "judged"})

(Claim landing-facts-fold-as-their-event
  "Folding the fact of a landing-queue event leaves the state the event itself leaves, but for the id of an inbox item, which the fold names by the row it was heard from."
  {:evidence "round" :owner fold/apply-row :reads [fold/apply-row] :kind "guarantee" :source "judged"})

(Claim landing-facts-have-a-family
  "core-vocab declares the families every landing-queue fact is kept in."
  {:evidence "round" :owner vocab/core-vocab :reads [vocab/core-vocab] :kind "guarantee" :source "judged"})

(Claim domain-declares-the-landing
  "Every command the core decides for the landing queue is enacted by an action domain-model declares."
  {:evidence "round" :owner model/domain-model :reads [model/domain-model] :kind "guarantee" :source "judged"})

(Claim land-hands-push-main-to-the-queue
  "For a landing that pushes main, land! submits the queueing of the change to the core."
  {:evidence "round" :owner lane-landing/land! :reads [lane-landing/land!] :kind "guarantee" :source "judged"})
