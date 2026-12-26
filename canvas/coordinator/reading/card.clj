(ns canvas.coordinator.reading.card
  "Self-spec: `nido.coordinator.reading.card` — what a Needs you card offers and says, as a pure
   reading."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.pipeline :as reading-pipeline]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module reading-card
  "What a gate offers and says, made from a spine row, a report or the core's state as the caller
   holds it: the actions, the operator ask's question card, a stopped conductor's error card, and the
   cards of a landing and a stall. Which card a row makes is the work plane's; this makes it, and
   fetches nothing."
  (Operation option-action? "Whether an action id names one of a blocker's options."
    {:signature [:=> [:catn [:action-id :any]] :boolean]})
  (Operation position-carrying-action?
    "Whether an action must be rendered with the ledger position it was derived from — the
     optimistic lock that stops two people deciding the same thing twice."
    {:signature [:=> [:catn [:action-id :any]] :boolean]
     :delegates [option-action?]})
  (Operation gate-actions "The follow-actions for a gate, from its stage and halt."
    {:signature [:=> [:catn [:stage :keyword] [:parked? :boolean] [:origin [:? :any]]
                            [:opts [:? :map]]] :any]})
  (Operation awaiting-human
    "The stage a PERSON owes a position, or nil when the next move is nido's own."
    {:signature [:=> [:catn [:position [:maybe :map]]] [:maybe :keyword]]})
  (Operation person-lands?
    "Whether the person's Land lands a position: a release candidate, a slice its drain lands, or a
     refused landing no Land of theirs is held for and whose review passed — never one with something
     unsettled."
    {:signature [:=> [:catn [:position [:maybe :map]]] :boolean]
     :delegates [reading-pipeline/unsettled]}
    (Claim land-is-offered-only-once-settled
      "person-lands? answers false of every position reading-pipeline's unsettled says something of, so no surface that offers the person's Land through it offers one while a review, QA, a finding or a question is unsettled."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation asks-several?
    "Whether a report is a blocker asking more than one question — answered on its card, one answer
     per question, by :answer-questions."
    {:signature [:=> [:catn [:report [:maybe :map]]] :boolean]})
  (Operation ask-options
    "An operator ask's options, whether its writer gave strings or maps; a string recommends
     nothing."
    {:signature [:=> [:catn [:options :any]] [:vector :map]]})
  (Operation core-questions
    "The questions operator ask content puts to the person, one per decision."
    {:signature [:=> [:catn [:content :map]] [:vector :map]]
     :delegates [ask-options]})
  (Operation several?
    "Whether operator ask content asks several questions."
    {:signature [:=> [:catn [:content :map]] :boolean]})
  (Operation open-question?
    "Whether operator ask content puts one question that offers no options, so the person's words
     are its whole answer."
    {:signature [:=> [:catn [:content :map]] :boolean]
     :delegates [core-questions]})
  (Operation core-ask-card
    "The question card for an operator ask, in the Ask shape every card renders: its options
     lettered and chosen, then sent with a comment per question by Send answers, beside a free
     answer and a withdrawal. One question without options is answered in its own field alone."
    {:signature [:=> [:catn [:ask :map]] :map]
     :delegates [core-questions open-question?]})
  (Operation gate-of-asks
    "The gate of a spine row from the asks awaiting the person: the one a card offers, for answer, or
     nil when there are none."
    {:signature [:=> [:catn [:project :project/id] [:row :map] [:awaiting :any]] [:maybe :map]]
     :delegates [core-ask-card open-question?]})
  (Operation conductor-failures
    "The conductor turns that failed since one last did not, oldest first, each with its reason
     in words and the last its run wrote to stderr when the core kept it."
    {:signature [:=> [:catn [:state [:maybe :map]]] [:vector :map]]})
  (Operation error-of-asks
    "The error card of a spine row whose conductor stopped: what failed, why, and Wake; nil when no
     machine-side ask stands."
    {:signature [:=> [:catn [:project :project/id] [:row :map] [:state [:maybe :map]] [:failures :any]]
                 [:maybe :map]]
     :delegates [conductor-failures]})
  (Operation card
    "A Needs you card for a spine row that no core ask makes: the move owed, its report and actions,
     and what it says in place of a question."
    {:signature [:=> [:catn [:project :project/id] [:row :map] [:owes :keyword] [:report [:maybe :map]]
                            [:note [:maybe :string]] [:actions :any]] :map]})
  (Operation landing-gate
    "The :landing card of a spine row the person's Land lands: Land, or Land slice for a drain's slice."
    {:signature [:=> [:catn [:project :project/id] [:row :map]] [:maybe :map]]
     :delegates [card person-lands? gate-actions]})
  (Operation stall-gate
    "The :system-error card of a spine row its activity reads stalled, offering Wake."
    {:signature [:=> [:catn [:project :project/id] [:row :map]] [:maybe :map]]
     :delegates [card]})
  (Operation red-schedule-gate
    "The :system-error card of a red scheduled trigger, which is no workstream's: the trigger, the subject
     its failed run reported and that of its newest completed run before it, linking to the schedules
     page."
    {:signature [:=> [:catn [:red :map]] :map]})
  (Operation needs-kind
    "The kind a gate is counted under: its :needs, or an ask where it names none of the three."
    {:signature [:=> [:catn [:gate :map]] :keyword]})
  (Operation owes-card?
    "Whether a spine row gets a Needs you card: not dismissed, needing the person, and not settled
     unless it awaits a gate."
    {:signature [:=> [:catn [:row :map] [:settled? :any]] :boolean]}))
