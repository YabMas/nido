(ns canvas.claims.no-design-grant
  "The claims the no-design-grant design commits nido to: a design is built once its decision round
   proceeds, no person's grant is written, and a person's judgement reaches a design only as a
   blocker the next round reads.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.pipeline :as position]
            [canvas.coordinator.lane.drive :refer [next-action]]
            [canvas.coordinator.reading.card]
            [canvas.coordinator.reading.standing :refer [of-design]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report.ask :refer [ask]]
            [canvas.coordinator.work :refer [coordinator-work]]))

(Claim no-grant-is-written
  "The ledger refuses every new :design-approved append."
  {:evidence "round" :owner record-workstream :reads [canvas.coordinator.record.workstream/append-entry! canvas.coordinator.record.workstream/check-entry] :kind "guarantee" :source "judged"})

(Claim no-grant-is-written-no-gate-offers
  "No gate action offers to write a :design-approved or tells a person to approve, accept or grant a design."
  {:evidence "round" :owner canvas.coordinator.reading.card/gate-actions :reads [canvas.coordinator.reading.card/gate-actions] :kind "guarantee" :source "judged"})

(Claim old-grants-still-read
  "of-design still reads a :design-approved already on a ledger: it validates, it makes the design it names buildable while nothing blocks it, and it answers an invalidating verdict appended before it. It confirms no premise, so a granted design that rests on premises is :cleared? only once a clearance has confirmed, or ruled out of the code's reach, every one of them; one that rests on none has nothing to confirm, and is :cleared? while it is buildable."
  {:evidence "round" :owner of-design :reads [of-design] :kind "guarantee" :source "judged"})

(Claim invalidation-routes-back
  "An invalidating verdict on the governing design, with no grant appended after it, leaves the design not cleared, and a workstream of places at :design-invalidated has as next-action the :design stage in :authoring mode; a superseding design answers it, and implementation waits for that design's own proceeding decision."
  {:evidence "round" :owner position/reading-pipeline :reads [position/of position/next-action] :kind "guarantee" :source "judged"})

(Claim a-person-owes-four-moves
  "The stages next-action gives as the person's — in mode :human, or :release for a release candidate's landing — are only these: accepting a triage, answering a blocker, asserting a gate, landing, approving a drain's claim or its recipe, closing an exhausted supervised drain, and deciding an Establish proposal. None asks the person to approve a workstream's own design before it is built."
  {:evidence "round" :owner next-action :reads [next-action] :kind "guarantee" :source "judged"})
