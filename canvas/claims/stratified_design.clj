(ns canvas.claims.stratified-design
  "The claims the stratified-design design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.report.model :refer [report-model]]
            [canvas.review.core :refer [review-prompts]]
            [canvas.review.passes :refer [review-stages read-stance]]
            [canvas.session.briefing :refer [session-launcher]]))

(Claim stance-names-stratified-design
  "The stance read-stance delivers names Abelson & Sussman's 'Lisp: A Language for Stratified Design' and Normand's Grokking Simplicity as the third stage after Parnas and Ousterhout — how boundaries stack, each level a vocabulary the level above is written in — and holds that stage to Ousterhout's test that a level provides a different abstraction from the one below it."
  {:evidence "round" :owner review-stages :reads [read-stance review-stages] :kind "guarantee" :source "judged"})

(Claim stance-read-whole
  "Every judge the stance reaches reads it whole: no stance nido ships is longer than read-stance's cap, and a stance grown past it fails nido's tests instead of reaching a judge truncated."
  {:evidence "round" :owner review-stages :reads [read-stance review-stages] :kind "guarantee" :source "judged"})

(Claim record-machinery-stratified
  "The record machinery is declared as three strata — record vocabulary, record model, ledger — each written only in those below it, and design:check refuses a code dependency between members of two strata that no :rests-on edge declares, a module in two strata, and a :rests-on cycle."
  {:evidence "law" :reads [coordinator-report report-model record-workstream] :kind "guarantee" :source "computed"})

(Claim design-states-no-cut
  "A design appended from this change on carries no :layers — the append refuses one — and every record appended before it, :layers included, still reads under the tier it was written in."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim doctrine-cuts-from-strata
  "The doctrine a session is briefed with has /stack draw a stack's default cut at stack time from the strata the design names, bottom-up, plus the three boundaries that are not levels; it never has a design state its layers."
  {:evidence "round" :owner session-launcher :reads [session-launcher] :kind "guarantee" :source "judged"})

(Claim warden-judges-no-cut
  "Against a design that states no cut, the warden raises no finding about which layers the design did or did not name; against an earlier design carrying :layers it judges them as it does today."
  {:evidence "round" :owner review-prompts :reads [review-prompts] :kind "guarantee" :source "judged"})
