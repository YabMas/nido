(ns canvas.claims.no-design-grant
  "The claims the no-design-grant design commits nido to: a design is built once its decision round
   proceeds, no person's grant is written, and a person's judgement reaches a design only as a
   blocker the next round reads.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline next-action]]
            [canvas.coordinator.record.standing :refer [of-design]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report.ask :refer [ask]]
            [canvas.coordinator.work :refer [coordinator-work]]))

(Claim no-grant-is-written
  "The ledger refuses every new :design-approved append."
  {:evidence "round" :owner record-workstream :reads [canvas.coordinator.record.workstream/append-entry! canvas.coordinator.record.workstream/check-entry] :kind "guarantee" :source "judged"})

(Claim no-grant-is-written-no-gate-offers
  "No gate action offers to write a :design-approved or tells a person to approve, accept or grant a design."
  {:evidence "round" :owner canvas.coordinator.work/gate-actions :reads [canvas.coordinator.work/gate-actions] :kind "guarantee" :source "judged"})

(Claim old-grants-still-read
  "of-design reads a :design-approved already on a ledger as before — it validates, it counts toward :cleared?, and it answers an invalidating verdict appended before it."
  {:evidence "round" :owner of-design :reads [of-design] :kind "guarantee" :source "judged"})

(Claim old-grants-still-read-no-ledger-moves
  "No ledger existing today changes position or becomes :unplaceable because of this change, except a design at :design-decided or :design-invalidated, which moves to the step this design names for those positions."
  {:evidence "round" :owner canvas.coordinator.record.standing/record-standing :reads [of-design canvas.coordinator.record.standing/record-standing] :kind "guarantee" :source "judged"})

(Claim invalidation-routes-back
  "An invalidating verdict on the governing design, with no grant appended after it, leaves the design not cleared, and a workstream of places at :design-invalidated has as next-action the :design stage in :authoring mode; a superseding design answers it, and implementation waits for that design's own proceeding decision."
  {:evidence "round" :owner lane-pipeline :reads [canvas.coordinator.lane.drive/of next-action] :kind "guarantee" :source "judged"})

(Claim a-person-owes-four-moves
  "On a workstream's arc from intent to landing, next-action names the moves only a person can make as :human stages — accept-triage, assert-gate, answer-blocker and land — each with one ask kind; a drain keeps the moves it owes a person, approve-recipe and close-drain."
  {:evidence "round" :owner lane-pipeline :reads [next-action] :kind "guarantee" :source "judged"})
