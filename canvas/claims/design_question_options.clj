(ns canvas.claims.design-question-options
  "The claims the design-question-options design (workstream ws-20261204-16c790) commits nido to,
   declared where they live on: a design run's questions carry their answers as branches, the
   recommended one marked, from the reconciling read through the stop blocker to the gate, and an
   answer given there reaches the next design round. Each Claim's name is the claim's id, its
   docstring the statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :as work]
            [canvas.ui.surface :as surface]))

(Claim several-gate-comments-every-question
  "A ledger blocker asking several questions is answered by a Send answers that records notes: the card offers each question its options as choices and a field for the person's own words beside them, so each question is answered by a choice, by words, both, or left open. A blocker asking one question with options is offered a button per option and a free-text Answer or Reply beside them."
  {:evidence "round" :reads [work/gate-actions surface/ui-components-ask] :kind "guarantee" :source "judged"})

