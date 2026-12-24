(ns canvas.claims.land-status
  "The claims the land-status design commits nido to: past the arc's stages, which stay the unit's,
   a Land rung projected from the row's activity and the core's grant, whose line tells the
   landing's trail from the steps nido observed, recorded in nido's ledger alone.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :refer [arc stage-of]]
            [canvas.boot.intake :refer [boot-intake]]
            [canvas.coordinator.lane.github :refer [lane-github-merge]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.source.github :refer [source-github]]
            [canvas.coordinator.view.activity :refer [of]]
            [canvas.coordinator.work :refer [coordinator-work workstream]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.integration.github :refer [github-client]]
            [canvas.tasks.nido-workstream :refer [nido-workstream]]
            [canvas.ui.surface :refer [ui-components-row ui-components-state ui-views]]))

(Claim land-rung-past-the-arc
  "A merge is no stage of the arc: the arc's stages are unit-stages alone, whatever landing the entries it is given hold, and :landing and :merged, which stage-of files under :shipping, fall to its excursions."
  {:evidence "round" :owner canvas.coordinator.lane.drive/lane-pipeline :reads [arc stage-of] :kind "guarantee" :source "judged"})

(Claim land-rung-past-the-arc-as-shown
  "The arc workstream answers is read over the ledger's entries less the :landing and :merged ones written before its newest :reopened, less every :phase-gate, and less the implementation's trail — its completion, reviews, pull requests, landings and merges — written before the newest :phase-gate, so its excursions count none of those. What lies past the arc's stages it carries beside them under :past: a person awaited at no stage of the spine as :needs, and a merge underway as :doing, for which no stage reads running."
  {:evidence "round" :owner coordinator-work :reads [workstream coordinator-work] :kind "guarantee" :source "judged"})

(Claim land-rung-past-the-arc-land-rung
  "Past the stages, workstream adds to the arc it answers one Land rung, under :land, which no stage-of kind files under, holding the records of the workstream's newest landing: the :landing and :merged entries written after its newest :phase-gate and its newest :reopened."
  {:evidence "round" :owner coordinator-work :reads [workstream coordinator-work] :kind "guarantee" :source "judged"})

(Claim land-rung-reads-the-activity
  "The Land rung is a projection of the row's activity and position, never a stage the arc is read at. It reads :done once it holds its landing's :merged, whoever merged it, or while the position is :awaiting-gate (a workstream standing closed :between-phases, a close only a landing or a findings round re-settling the landed phase writes). Otherwise it reads :current while the core holds the workstream's :merge grant, and :ahead without one. While :current it carries what the arc says past its stages, and only that: the arc's :past :needs as its awaiting mark, titled with that category; the arc's :past :doing, a merge underway, as the merge's own words on its line; and :running while the activity answers :live and no stage of the arc carries a mark. Where the position names a spine stage, that stage keeps its marks and the rung carries none. A rung that is not :current carries no mark, and the arc's :past is then drawn as main draws it."
  {:evidence "round" :owner workstream :reads [workstream] :kind "guarantee" :source "judged"})

(Claim landing-steps-observed
  "on-queue-step! records, on the workstream one of whose landings submitted the step's PR — the one a :submitted naming the PR stands on, whether or not a later phase has opened on it or it has been reopened since — :queued for each add and :ejected for each removal whose reason is not the PR's merge, whether or not the PR has merged since and whether or not the merge has closed the workstream since, at most once per GitHub event id, matching the id against the workstream's :landing entries so a step main's merge poller recorded earlier is not recorded again; each :landing entry it writes is one step it observed."
  {:evidence "round" :owner lane-github-merge :reads [canvas.coordinator.lane.github/on-queue-step! canvas.coordinator.lane.github/landing-prs] :kind "guarantee" :source "judged"})

(Claim landing-steps-observed-pr-land
  "For a landing that names a PR, pr-land* answers ok only having recorded one :submitted step, with :via and the PR, save where a landing of it is already under way, which it answers without recording anything [a-landing-under-way-is-not-made-again]; when land! answered ok and that step could not be recorded, it throws, in place of the answer, that the PR was handed over and that this stands."
  {:evidence "round" :owner canvas.tasks.nido-workstream/pr-land* :reads [canvas.tasks.nido-workstream/pr-land*] :kind "guarantee" :source "judged"})

(Claim queued-landing-records-no-submitted
  "For a landing that pushes main, pr-land* appends no :landing entry when the change was queued."
  {:evidence "round" :owner canvas.tasks.nido-workstream/pr-land* :reads [canvas.tasks.nido-workstream/pr-land*] :kind "guarantee" :source "judged"})

(Claim landing-steps-observed-pr-land-renewed-and-each-entry-one-fact
  "The person's Try again, or their Land where the core holds no :merge grant, at a refused landing records :renewed [person-sees-the-refusal] — each :landing entry one fact observed at a moment by whoever observed it."
  {:evidence "round" :owner nido-workstream :reads [canvas.tasks.nido-workstream/pr-land* nido-workstream] :kind "guarantee" :source "judged"})

(Claim landing-steps-observed-poller
  "The :github source's poller reads merge-queue timelines, each whole, on every pass and before it lists merges, of the PRs named by the landings reading the intake host hands it and of each PR whose steps it holds — one whose timeline it could not read, or for one of whose steps deliver! answered :failed; it keeps the PRs it holds in its persisted state and reads each one's queue on every pass, whether or not the reading still names it, until a pass reads its timeline and no step of it answers :failed, so a merge in another repository that closes the workstream ends the reading of no held PR's queue; it reads neither the core nor the ledger for it, reads the queue of no PR the reading has never named, and delivers each add to and removal from the queue as one merge-queue-step event whose identity is GitHub's id for that step, a removal carrying the reason GitHub gives."
  {:evidence "round" :owner source-github :reads [canvas.coordinator.source.github/pass canvas.coordinator.source.github/start-instance!] :kind "guarantee" :source "judged"})

(Claim landing-steps-observed-landings-reading
  "The intake host hands the :github source a landings reading naming, for each open workstream the core reports as holding a :merge grant at that reading, the PR its current landing submitted: the PR the newest :submitted written after the newest :phase-gate and :reopened names."
  {:evidence "round" :owner boot-intake :reads [boot-intake canvas.boot.intake/sources-for] :kind "guarantee" :source "judged"})

(Claim land-row-tells-the-trail
  "The Land rung's line is made of two parts: first, while the core holds the :merge grant, a granted step read from that grant at the moment of reading, which no record stores, so the step is absent once the merge has spent the grant; then the landing's recorded steps, oldest first — the :landing and :merged entries the rung holds [land-rung-past-the-arc] — which workstream builds from the active-ledger snapshot it already holds, hydrating the entries the rung names by seq, and hands with the grant reading on the rung."
  {:evidence "round" :owner workstream :reads [workstream] :kind "guarantee" :source "judged"})

(Claim land-row-tells-the-trail-wording
  "land-trail words the Land rung's granted step and recorded steps, and an ejection stays in the trail after the re-queue that follows it."
  {:evidence "round" :owner canvas.ui.surface/land-trail :reads [canvas.ui.surface/land-trail] :kind "guarantee" :source "judged"})

(Claim land-row-tells-the-trail-arc-rows
  "The rows the pane's arc block draws are the arc's stages, then Land, and the pane's ?stage= is checked against them, so the Land rung's records open like any stage's, while the unit's spine stays the arc's stages."
  {:evidence "round" :owner coordinator-work :reads [workstream coordinator-work] :kind "guarantee" :source "judged"})

(Claim pane-draws-the-land-rung
  "The pane's arc block renders one arc-row block per arc stage and then one arc-row block for the Land rung, worded by ui-components-state's arc wording (Land among its entries) and marked by arc-mark from the rung's state and mark. While the rung is :current the arc's :past is said on its row — its awaiting mark and, on its line, the merge's words — and is not drawn again as separate lines; while it is not, the :past lines render as main renders them: the awaiting arc-mark with needs-words, and state-mark's merge badge. The excursions stay one 'off the arc · <stage> ×n' text line. The Status heading is status-heading's, unchanged [heading-is-the-position]."
  {:evidence "round" :owner canvas.ui.surface/workstream-pane :reads [canvas.ui.surface/workstream-pane] :kind "guarantee" :source "judged"})

(Claim landing-touches-no-notion
  "Recording a landing's queue steps sends nothing to Notion; on-merged!'s Notion write is the merge reaction's only one."
  {:evidence "round" :owner lane-github-merge :reads [canvas.coordinator.lane.github/on-queue-step! canvas.coordinator.lane.github/on-merged!] :kind "guarantee" :source "judged"})

(Claim landing-touches-no-notion-pr-land
  "Recording and showing a landing through pr-land* writes nothing outside nido's ledger and sends nothing to Notion."
  {:evidence "round" :owner canvas.tasks.nido-workstream/pr-land* :reads [canvas.tasks.nido-workstream/pr-land*] :kind "guarantee" :source "judged"})
