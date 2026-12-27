(ns canvas.claims.land-refusal
  "The claims the land-refusal design commits nido to: once the person presses Land, the landing is
   nido's to finish. Every refused Land is recorded on the workstream whatever procedure it lands by
   and keeps the person's grant; it takes the workstream off release candidate, to a unit turn that
   rebases onto origin's main, re-runs the tests and checks and lands again — back to the person
   only when the unit names the goal condition or design claim at stake, or at the third refusal in
   a row, when the person is asked to try again or send it back — never offered Land again.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.board :as board]
            [canvas.coordinator.reading.pipeline :as position]
            [canvas.coordinator.reading.reentry :as reentry]
            [canvas.coordinator.lane.github :refer [lane-github-merge]]
            [canvas.coordinator.lane.landing :refer [land!]]
            [canvas.coordinator.record.workstream :refer [append-landing-refused!]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.core.buffer :refer [core-buffer brief]]
            [canvas.tasks.nido-commit-gate :refer [refusal]]
            [canvas.tasks.nido-land :as nido-land]
            [canvas.tasks.nido-workstream :refer [pr-land* send-back*]]))

(Claim refusal-recorded-for-every-procedure
  "Every refusal pr-land* answers for the workstream it resolved, from a directory of that workstream, is appended as one :landing :refused entry whose :words are the words that refusal was answered in, save one made of a drain's slice while lane-pipeline's slice-held says it may not be landed [canvas.tasks.nido-workstream/a-held-slices-landing-waits-under-its-grant], and one whose append is refused or throws [canvas.claims.stack-landing/refusal-says-next-step-recorded]."
  {:evidence "round" :owner pr-land* :reads [pr-land*] :kind "guarantee" :source "judged"})


(Claim refused-candidate-leaves-release
  "reading-pipeline places :landing-refused where it would otherwise place :land-granted, :release-candidate or :published, while the workstream's current landing — its :refused entries written after its newest :merged, :phase-gate, :reopened and :sent-back, and its :ejected entries that name a PR a :submitted written after that boundary names and are written after that :submitted, which reading-pipeline reads off the ledger itself; a refusal outside it is history and places nothing — holds a refusal newer than its newest :submitted and than every :merge grant the ledger records unspent; that refusal is what placed it. The refusals in a row are those of the current landing written after its newest :renewed; a :submitted does not start them again. Its next is {:stage :clear-refusal :mode :working-copy} while fewer than three are in a row, and {:stage :answer-refusal :mode :human} from the third on."
  {:evidence "round" :owner position/reading-pipeline :reads [position/of position/next-action] :kind "guarantee" :source "judged"})

(Claim refusal-words
  "coordinator-report answers the words of a :landing entry that places :landing-refused, the one reading both the brief and the row quote: a :refused entry's :words; for an :ejected entry, a sentence saying the merge queue removed its PR, followed by GitHub's :reason where the entry carries one, or saying GitHub gave no reason where it carries none."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim conductor-told-the-refusal
  "At :landing-refused, a conductor's brief quotes the refusal's words [refusal-words] verbatim and never tells the conductor the workstream is a release candidate or that nothing is owed. With the core holding the :merge grant and fewer than three refusals in a row, it directs, without asking the person, the unit whose working copy holds the change to fetch, rebase onto main@origin — for a PR, rebase its branch onto its base and push it — resolve the conflicts, run bb nido:test and bb nido:land:check (for a PR project, the project's own checks), then run nido:workstream:pr:land again and report what it printed — save for a change the landing queue holds again at a step it moves on by itself or at :asks-person, which it directs no retry or landing of [queued-change-directed-to-no-landing] and no rebase of [queued-change-directed-to-no-rebase], save, at :asks-person, the rebase onto a noted main that [conductor-directs-the-rebase] directs; and to ask the person through the core instead of landing only when it can name the intent's done-when condition or the design claim, by id, that clearing the refusal would break, naming it in the ask, or when the refusal names an assumption the person has not accepted, which it puts to them quoting what the assumption says, with an option to accept it and one to reject it that each say what follows, and never accepts for them. A unit whose rebase the core owes is directed to no rebase [core-owed-rebase-directs-nobody]: the brief says nido makes it, directs the other steps, and has the conductor wait by a watch where only that rebase can clear the refusal. A unit owing an agent's rebase is directed nothing while a turn of it is active [rebase-waits-for-the-units-turn]. With no grant held and the implementation review not passed, which the refusal it is told carries as :review-passed?, it says that review is owed and directs the unit holding the change to run bb nido:review:loop, and no landing. From the third refusal in a row under the grant, or with no grant held and that review passed, it says the move is the person's and directs no unit, save the rebase onto a noted main that [conductor-directs-the-rebase] directs. Where the design is cleared and the review that judges the change as it stands left the person assumptions to accept, those come first, whatever the grant and the count [canvas.core.buffer/what-a-review-leaves-the-person-reaches-them]: the brief still quotes the refusal and has them put to the person, directs no landing, and gives what clears the refusal only once that review has passed. While the recipe runs and its design is not cleared — every unit turn but the owed main rebase read-only on the code — it says the refusal is worked only once the design clears, and directs no unit to clear or land it, whatever the grant and the count. A brief that tells the conductor of the person's Land at :landing-refused directs nothing of its own: the direction is this claim's alone."
  {:evidence "round" :owner brief :reads [brief] :kind "guarantee" :source "judged"})

(Claim a-landing-owing-its-pr-is-told-to-open-it-first
  "Where the landing a workstream is bound to is a pull request's (:pr-auto or :pr-squash) and its ledger records no :pr-opened, every direction in a conductor's brief that has a unit run pr:land — on hearing the landing granted, while the held grant's landing is owed, and at a refusal the unit clears — also says to have the unit open the pull request with /prepare-draft-pr first, then land. With a :pr-opened recorded, or a binding that names no pull request, no brief adds it."
  {:evidence "test" :owner brief :reads [brief] :kind "guarantee" :source "judged"})

(Claim person-sees-the-refusal
  "At a refused landing the person's Try again appends a :landing :renewed, their act, leaving the grant held, so the refusals in a row start again. Their Land there, once the implementation review passed, first appends a :landing :renewed, as Try again does, so the refusals in a row start again, and then gives the core the :merge grant. Where that Land queues a change [land-queues-the-change], the landing queue lands it and the conductor is not told of the Land; where it queues none, the conductor hears it and, under [conductor-told-the-refusal], directs the unit to clear the refusal. While that review has not passed, Land gives no grant."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim person-sees-the-refusal-on-the-row
  "with-status places a refused workstream's row at :landing-refused, never :land-granted or :release-candidate, carrying the refusal's words [refusal-words] verbatim, and no card offers Land on it while the core holds the :merge grant. With the grant held and fewer than three refusals in a row the clearing is the agent's move: the row does not need the person while the core works on it or a deliberate wait stands, and with the core idle and no such wait it reads stalled, needing the person as a :system-error, as any agent-owed move nothing makes does. From the third, with the grant held, it needs the person, and its card quotes the words of each refusal in the row and offers Try again and Send back. With no grant held — a landing the person ran without pressing Land — and the implementation review passed, the person owes the move and is offered Land. With no grant held and that review not passed, the row owes the implementation review, the machine's move, and no card offers Land."
  {:evidence "round" :owner board/reading-board :reads [board/with-status board/row-gate] :kind "guarantee" :source "judged"})

(Claim sent-back-restarts
  "A :sent-back is a restart: no trail record before it is a stage passed."
  {:evidence "round" :owner reentry/reading-reentry :reads [reentry/restart reentry/trail-standing] :kind "guarantee" :source "judged"})

(Claim sent-back-restarts-written-on-the-persons-words
  "A :sent-back is written only from :release-candidate, :published, :land-granted or :landing-refused, by the send-back verb carrying the person's words — which the conductor's send_back tool runs when it hears them, and the person may run in a shell of their own; run as a command in a turn of nido's it is refused [sent-back-restarts-gate-refuses] — and in the same core commit it spends the :merge grant the core held."
  {:evidence "round" :owner canvas.tasks.nido-workstream/nido-workstream :reads [send-back* canvas.tasks.nido-workstream/nido-workstream] :kind "guarantee" :source "judged"})

(Claim sent-back-restarts-gate-refuses
  "The commit gate refuses the send-back verb as a Bash command in every turn nido runs — a unit's, the conductor's own, a background run's — whatever grant is held; outside every such turn it is the person's, and allowed."
  {:evidence "round" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim refusal-heard-by-the-conductor
  "An :ejected that on-queue-step! records on a workstream whose core holds the :merge grant, which no unit turn's end follows, posts a notice to the workstream's core keyed by GitHub's event id for the step, waking the conductor with no person's action."
  {:evidence "round" :owner canvas.coordinator.lane.github/on-queue-step! :reads [canvas.coordinator.lane.github/on-queue-step!] :kind "guarantee" :source "judged"})

(Claim refusal-heard-by-the-conductor-renewed
  "The :renewed the person's Try again records on a landing whose change the landing queue is not moving on — not queued, or queued at :needs-work or :asks-person — which no unit turn's end follows, posts a notice to the workstream's core keyed by that entry, waking the conductor with no further person's action."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})
