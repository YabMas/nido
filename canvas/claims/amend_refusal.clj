(ns canvas.claims.amend-refusal
  "The claims the amend-refusal design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.review.core :refer [review-report]]))

(Claim refusals-on-the-report
  "An amend phase in the run report carries :refusals — every refusal its round was repaired over, oldest first — whenever there was at least one, and no :refusals when the ledger took the amendment first time."
  {:evidence "test" :owner review-report :reads [review-report] :kind "guarantee" :source "judged"})

