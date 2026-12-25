(ns canvas.claims.declared-breaks
  "The claims the declared-breaks design commits nido to: what a design says it breaks is not
   carried as true by any model derived from it.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.fork :refer [record-fork fork!]]
            [canvas.coordinator.report.model :refer [effective]]
            [canvas.review.merge :refer [review-merge]]))

(Claim broken-elements-are-restated
  "The model effective derives carries no claim a design declared broken that the design does not state again."
  {:evidence "test" :owner effective :reads [effective] :kind "guarantee" :source "judged"})
