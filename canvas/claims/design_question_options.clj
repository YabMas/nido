(ns canvas.claims.design-question-options
  "The claims the design-question-options design (workstream ws-20261204-16c790) commits nido to,
   declared where they live on: a design run's questions carry their answers as branches, the
   recommended one marked, from the reconciling read through the stop blocker to the gate, and an
   answer given there reaches the next design round. Each Claim's name is the claim's id, its
   docstring the statement, and its :about the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.review.record :as record]
            [canvas.coordinator.work :as work]
            [canvas.ui.surface :as surface]))

(Claim reconcile-writes-options
  "The reconciling read gives each kept question its answers as data: :options, two to the authoring cap of {:label :summary :recommended?} with at most one recommended, when the question is a choice between answers, and none when it is not; the read is told that a choice it keeps is offered there, its recommended answer marked, and not in the question's sentence alone. A kept entry whose options do not hold that shape is kept with none: options never make a read unreconciled and never drop a question."
  {:about [record/reconcile-asks] :evidence "round" :owner record/reconcile-asks :reads [record/reconcile-asks] :kind "guarantee" :source "judged"})

(Claim option-label-is-the-answer
  "Each option's label states the answer it gives, readable on its own as the person's reply to its question, and its summary what taking it means; the reconciling read is told so."
  {:about [record/reconcile-asks] :evidence "round" :owner record/reconcile-asks :reads [record/reconcile-asks] :kind "guarantee" :source "judged"})

(Claim stop-blocker-carries-options
  "A design run's stop blocker carries each kept question's options as its branches, :recommended? on the one recommended: beside :needs when it asks one question, on that question under :questions when it asks several. A kept question with no options is asked in words, as before, and a stop with no reconciled set (:unreconciled) puts every question in words."
  {:about [record/settle-run-asks! record/design-decision!] :evidence "round" :reads [record/settle-run-asks! record/design-decision!] :kind "guarantee" :source "judged"})

(Claim several-gate-comments-every-question
  "A ledger blocker asking several questions is answered by a Send answers that records notes: the card offers each question its options as choices and a field for the person's own words beside them, so each question is answered by a choice, by words, both, or left open. A blocker asking one question with options is offered a button per option and a free-text Answer or Reply beside them."
  {:about [work/gate-actions surface/ui-components-ask] :evidence "round" :reads [work/gate-actions surface/ui-components-ask] :kind "guarantee" :source "judged"})

(Claim option-answer-reaches-next-round
  "An answer given at a design run's stop blocker — a branch clicked, or Send answers with branches chosen and words written — is recorded as the person's :blocker-answered whose text names, for each question answered, the question and the chosen branch's label and the words written, and the next design round over that design shows it as the person's reply, paired with the decision the blocker's :design-ask names, to its judge and to its stop's reconciling read."
  {:about [work/resolve-gate! record/answered] :evidence "round" :reads [work/resolve-gate! record/answered] :kind "guarantee" :source "judged"})

(Claim question-options-acceptance
  "The change lands with tests: a fixture reconciling read keeping one question with options and one without yields a stop blocker carrying the first's options, recommended marked, and the second in words; the gate's Ask over that blocker gives the first question its options and both a text field; a Send answers choosing a branch on the first and writing words on the second, resolved through the gate, is a reply the next round's answered pairs with the decision the blocker asked about; and bb nido:test passes."
  {:about [record/review-record] :evidence "round" :owner record/review-record :reads [record/review-record] :kind "guarantee" :source "judged"})
