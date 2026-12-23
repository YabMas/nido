(ns canvas.claims.blocker-question
  "The claims the multi-question asking design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.card :as card]
            [canvas.coordinator.report :as report]
            [canvas.coordinator.report.ask :as ask]
            [canvas.coordinator.report.ask-guidance :as ask-guidance]
            [canvas.coordinator.work :as work]
            [canvas.ui.surface :as surface]))

(Claim one-question-per-blocker
  "A :blocker asks either one question, in :needs with its top-level :options, or two or more, in :questions — each {:id qN :question :context? :recommendation? :options?}, ids q1, q2… in order — and never both. validate-event holds every question on write to one line of at most 240 characters ending in '?', read without the space around it, which blocker-questions drops too; it refuses the blocker with the first question that fails named, and holds each question's :options to 2..cap branches, none of them approving a design (:approves-design)."
  {:evidence "test" :owner report/coordinator-report :reads [report/coordinator-report report/validate-event] :kind "guarantee" :source "judged"})

(Claim blocker-questions-one-reading
  "report/blocker-questions is the one reading of the questions a :blocker or a conductor :escalate body asks, in either form and era, as a vector of parts {:id :question :context :recommendation? :options} — a :needs one as one question through blocker-parts. Every other function that shows, compares or matches such a question, in report or outside it, reads it there; only the write contract (validate-event) and the conductor's copy of an escalation's question form into its halt take :needs or :questions off the record themselves."
  {:evidence "round" :owner report/coordinator-report :reads [report/blocker-questions report/coordinator-report] :kind "guarantee" :source "judged"})

(Claim blocker-asks-one-question
  "The :answer-blocker kind yields an Ask of one question per question of the owed blocker; a one-question blocker's Ask has options carrying their own gate actions, and a multi-question blocker's options carry no action, its Ask's :submit being the gate's :answer-questions action."
  {:evidence "test" :owner ask/report-ask :reads [ask/ask ask/Ask] :kind "guarantee" :source "judged"})

(Claim blocker-asks-one-question-actions
  "gate-actions offers :answer-questions exactly when the owed blocker asks several questions, and on that gate offers no :reply action, Reply or Answer, so an answer given on the card is recorded per question."
  {:evidence "test" :owner card/gate-actions :reads [card/gate-actions] :kind "guarantee" :source "judged"})

(Claim card-answers-each-question
  "In submit mode the card offers each question its options as toggles, and a field for words where the submit action's descriptor says its resolver records them — on every question when it records a note per question, on each question without options when it records words alone, and nowhere otherwise, so nothing typed is dropped unseen. Each answer is held under the card's signal by question index, and the submit posts every index in order, a blank for a question left unanswered."
  {:evidence "test" :owner surface/ui-components-ask :reads [surface/ui-components-ask] :kind "guarantee" :source "judged"})

(Claim answer-names-each-question
  "The person's answer to a multi-question blocker is recorded as one :blocker-answered naming the blocker's seq, whose words give, when the person answered on the card, every question in order with its answer — the chosen option, the person's comment on it, or that it was left open — and otherwise the person's own words, unchanged but for the space around them. nido resumes no session with it (answer-blocker! answers :answered-unresumed): whatever the blocker halted reads the answer from that record."
  {:evidence "test" :owner work/coordinator-work :reads [work/resolve-gate! work/coordinator-work] :kind "guarantee" :source "judged"})

(Claim authors-told-one-question
  "The asking briefing (resources/asking/ask.md, through guidance) tells its reader to ask each thing the person must decide as its own question — one in :needs, several in :questions, each in its parts — and never to pack several into one line."
  {:evidence "round" :owner ask-guidance/guidance :reads [ask-guidance/guidance] :kind "guarantee" :source "judged"})

(Claim authors-told-one-question-escalation-brief-carries
  "The conductor's escalation brief carries the asking briefing that tells its reader to ask each thing the person must decide as its own question."
  {:evidence "round" :owner ask-guidance/guidance :reads [ask-guidance/guidance] :kind "guarantee" :source "judged"})
