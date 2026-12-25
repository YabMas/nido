(ns canvas.review.own-state
  "Self-spec: what a claim's own state is, read off its row in a fabric reading."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module review-own-state
  "What a claim lacks itself, for the Design stage, the implementation review and the landing check
   alike. HIDES which of the reasons fukan gives for a claim being due it always gives, and which it
   leaves out beside another."
  (Operation own-state
    "What stands of one claim itself: that its newest judgement valid on the tree read holds, that a
     verdict would make it live, that its acceptance is the person's to give, and whether that
     acceptance, or an argument for it once met, would make it live as it stands."
    {:signature [:=> [:catn [:row [:maybe :map]]]
                 [:set [:enum :verdict-holds :awaits-verdict :awaits-acceptance :acceptance-lifts :argument-lifts]]]}
    (Claim an-own-state-reads-past-the-reasons
      "own-state answers of a due claim what is so of it whichever reasons its row names beside a finding: :awaits-acceptance of an assumption the person has not accepted that a finding stands against, and :verdict-holds only of a claim whose row is marked as having passed on the tree read, never because a finding is the one reason it is due."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation finding-alone?
    "Whether a finding is all that keeps one claim from being live."
    {:signature [:=> [:catn [:row [:maybe :map]]] :boolean]
     :delegates [own-state]}))
