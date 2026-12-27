(ns canvas.claims.qa-walk-supersede
  "The claims the qa-walk-supersede design (workstream ws-20261128-58b9af) commits nido to: the
   newest walk of a QA plan recorded after the newest build decides the QA reading's state, so a
   re-walk of the same build supersedes the walks before it, and a superseded walk that did not
   pass still shows in the QA report and the landing brief as a finding on the way. It restates
   qa-has-one-reading (from canvas.claims.qa-stage) and report-is-derived, brief-carries-report and
   notion-report-layout (from canvas.claims.qa-walk-report), and replaces
   failure-returns-through-build. qa-has-one-reading is restated by the slice-qa-yardstick design
   (ws-20261201-a8ea7a): the plans it reads are those citing the QA yardstick, which is a slice's
   recipe version rather than a governing design. Each Claim's name is the claim's id, its docstring the
   statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.pipeline :as position]
            [canvas.coordinator.reading.standing :as reading]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.tasks.nido-workstream :refer [nido-workstream]]))

(Claim qa-has-one-reading
  "A workstream's QA is answered by one reading, reading-standing's qa*, from the ledger — the plans citing its QA yardstick [qa-yardstick-per-class], their walks, and the newest build, read by the registry's per-kind build fact — and from whether the project declares :qa, which its caller passes in. The reading is a value carrying its state, the seq of the plan it stands on and that plan's surface, :product or :none; in every state the plan it stands on is the newest plan citing that yardstick, and there is none when no plan cites it or when any QA plan on the ledger cannot be read. Its state is exactly one of :off, :not-applicable, :owed, :failed or :passed: :off without the declaration; with it, :owed, marked indeterminate and naming the unreadable ledger, while a QA plan cannot be read, or a QA walk cannot be read and the plan it stands on is :product, whatever the entries that can be read say; and otherwise :not-applicable while the newest such plan is :none, whatever earlier plans or walks say; :failed while the newest walk of the newest plan recorded after the newest build has a step not :pass; :passed while that walk passes every step; :owed when no such walk exists. Of a workstream bound to a recipe, the fold, the arc, show and the brief all ask that reading through reading-pipeline, and take the plan from it."
  {:evidence "round" :owner reading/reading-standing :reads [reading/qa* reading/newest-build reading/qa-yardstick] :kind "guarantee" :source "judged"})

(Claim qa-has-one-reading-pipeline
  "reading-pipeline passes the QA reading whether the workstream's recipe binding declares :qa — the registry's `qa` as it stood when the workstream was bound, never the project's current declaration, so an edit to the registry after binding changes no bound workstream's QA — reading it beside the landing the same binding holds, and implementation-review-passed? asks reading-standing for the newest build instead of naming the build kinds itself."
  {:evidence "round" :owner position/reading-pipeline :reads [position/of position/qa position/implementation-review-passed?] :kind "guarantee" :source "judged"})

(Claim qa-has-one-reading-build-kinds
  "Which record kinds are a build is stated once, as report's build-kinds beside the record-kind registry, and every reader that needs it reads it through standing rather than restating it."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report canvas.coordinator.report/EntryKind] :kind "guarantee" :source "judged"})

(Claim newest-walk-decides
  "Of the walks of the plan recorded after the newest build, the newest decides the QA reading's state and the earlier ones are superseded: a failed walk holds the reading :failed until a newer walk of the same plan passes every step or something else the reading stands on moves it — among them a build is recorded, a newer :qa-plan cites the governing design, or on a drain's slice its batch, the governing design changes, the workstream's recipe binding stops declaring :qa, or a QA entry cannot be read — and a failing walk recorded after a passing one reads :failed. A superseded walk stays named in the reading's :walks, which names every walk of the plan recorded after the newest build, oldest first."
  {:evidence "round" :owner reading/qa* :reads [reading/qa*] :kind "guarantee" :source "judged"})

(Claim newest-walk-decides-placement
  "While a workstream's QA reading is :failed or :owed it is at no position whose next action is :land. One on the standard recipe is placed as [qa-gates-the-candidate] says. A drain slice is placed :qa-failed under :failed wherever its own recipe has it before it lands; under :owed, wherever its recipe has it reviewed, cleared or landing — a landing already granted included — it is placed :qa-owed or :qa-unplanned as [qa-gates-the-candidate] says, unless its review comes first [no-slice-lands-under-a-review-that-has-not-passed]; anywhere else its recipe places it. The board's row, kept by relations, and the drain's page, read off the records, place it alike. A landing granted before its QA settled waits there under its grant."
  {:evidence "round" :owner position/reading-pipeline :reads [position/of position/next-action] :kind "guarantee" :source "judged"})

(Claim no-slice-lands-under-a-review-that-has-not-passed
  "A drain slice its recipe has reviewed, cleared or landing — a landing already granted included — is placed at no position whose next action is :land, whatever its QA reads, while its newest review of its batch in the phase it is in has not passed over the slice as it stands: it ended any way but clean or converged, a build, a findings round or a send-back came after it, or the batch holds an instance it was not held to. Short of a failed walk, which is addressed first, it is placed :review-owed where that review ended owing the agent and none of those came after it, and :slice-implemented, next :review-slice, otherwise. The grant stands meanwhile, and the slice is back at its landing once a review of its batch passes and its QA lets it. A slice never reviewed in that phase is placed by its recipe."
  {:evidence "test" :owner position/reading-pipeline :reads [position/of position/next-action] :kind "guarantee" :source "judged"})

(Claim report-is-derived
  "The QA report is one value, derived on read in coordinator-work and stored nowhere, from the QA reading and the plan and walks it names by seq: every plan step in plan order with its number, action and the result the newest counted walk recorded for it (outcome, note, screenshots); every counted walk with its :app and :note and, for a counted walk other than the newest that did not pass, the steps it did not pass with their outcome and note; every walk of the plan recorded before the newest build that did not pass, with its :app and :note and the steps it did not pass with their outcome and note; whether the plan carries Also check items, which no walk carries out; and the tally of passed steps in the newest counted walk."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim brief-carries-report
  "nido-workstream renders the landing brief from the QA reading, its plan and the QA report: under a :passed reading it is the plan's sections followed by one section, 'Tested before landing', rendered from the report; under :not-applicable it is the one-line reason, with no report; under any other state there is no brief. A failed or blocked step can therefore reach a brief only from a walk that no longer decides: an earlier walk's, before the newest build, or a counted walk's that a newer walk of the same build superseded."
  {:evidence "round" :owner nido-workstream :reads [nido-workstream] :kind "guarantee" :source "judged"})

(Claim notion-report-layout
  "In Notion the report sits inside the QA instructions callout after Not in this change: a 'Tested before landing' heading; one summary line (how many of the plan's steps passed, on how many walks of the build that lands); 'How it was walked' with each counted walk's note, attributed to its walk when there is more than one, and after a counted walk that did not pass its steps that did not pass with their outcome and note; 'Earlier walks' with each earlier walk that did not pass, giving its note and naming its steps that did not pass with their outcome and note; a line saying the Also check items were not walked when the plan has any; and a collapsed toggle 'Step results' holding one numbered item per step, matching the step's number above, with its outcome and note and its screenshots as images nested under it. A screenshot that could not be uploaded is replaced by a line saying so, and never stops the brief."
  {:evidence "round" :owner nido-workstream :reads [nido-workstream] :kind "guarantee" :source "judged"})

