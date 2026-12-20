(ns canvas.claims.hot-areas
  "The claims the hot-areas design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.report]
            [canvas.strata :refer [record-vocabulary]]))

(Claim record-schemas-carry-step-back
  "The record kinds gain two optional fields: a design decision's :step-back, whose entries carry an area id, a step among :restate, :recut, :resurvey and :ask, and the classes of finding that made the area hot as strings; and a :rejected entry's :area, an element or claim id. Entries written before carry neither and still read as they did (read-schemas); the :design-decision kind's write contract is retired, the Design stage having replaced the rounds that wrote it, so none is written new."
  {:evidence "round" :owner canvas.coordinator.report/coordinator-report :reads [canvas.coordinator.report/coordinator-report] :kind "guarantee" :source "judged"})
