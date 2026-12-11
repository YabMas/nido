(ns canvas.claims.no-design-grant
  "The claims the no-design-grant design commits nido to: a design is built once its decision round
   proceeds, no person's grant is written, and a person's judgement reaches a design only as a
   blocker the next round reads.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline next-action]]
            [canvas.coordinator.lane.reentry :refer [lane-reentry]]
            [canvas.coordinator.record.standing :refer [of-design]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.report.ask :refer [ask]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.tasks.nido-design :as nido-design]
            [canvas.tasks.nido-land :as nido-land]
            [canvas.tasks.nido-test :as nido-test]))

(Claim no-grant-is-written
  "The ledger refuses every new :design-approved append, and no verb, gate action or round offers to write one; nor does any verb's output or way-out — nido:land:check, nido:review:design and nido:attach among them — or any skill's text tell a person to approve, accept or grant a design, or name bb nido:design:approve."
  {:evidence "round" :reads [record-workstream coordinator-work] :kind "guarantee" :source "judged"})

(Claim old-grants-still-read
  "A :design-approved already on a ledger is read as before — it validates, it counts toward :cleared?, and it answers an invalidating verdict appended before it — so no ledger existing today changes position or becomes :unplaceable because of this change, except a design at :design-decided or :design-invalidated, which moves to the step this design names for those positions."
  {:evidence "round" :reads [of-design coordinator-report] :kind "guarantee" :source "judged"})

(Claim invalidation-routes-back
  "An invalidating verdict on the governing design, with no grant appended after it, leaves the design not cleared, and a workstream placed at :design-invalidated has next action the :design stage in :authoring mode; a superseding design answers it, and implementation waits for that design's own proceeding decision."
  {:evidence "round" :reads [of-design lane-pipeline lane-reentry] :kind "guarantee" :source "judged"})

(Claim a-person-owes-four-moves
  "On a workstream's arc from intent to landing, the position level names the moves only a person can make as :human stages of next-action — accept-triage, assert-gate, answer-blocker and land — each with one ask kind. A drain keeps the moves it owes a person, approve-recipe and close-drain."
  {:evidence "round" :reads [next-action ask] :kind "guarantee" :source "judged"})

(Claim the-landing-passes-its-checks
  "The tree this change lands passes bb nido:test, bb nido:design:check and bb nido:land:check."
  {:evidence "round" :reads [nido-test/run nido-design/check nido-land/check] :kind "guarantee" :source "judged"})
