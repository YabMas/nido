(ns canvas.claims.review-levels
  "The claims the review-levels design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.review.passes :refer [review-launch]]
            [canvas.strata :refer [review-language review-programs]]))

(Claim launch-apart-from-pass
  "review-launch holds only launching a reviewer — which agent judges, running it through coordinator-agent's one-shot call, its stand-in on the refusals the registry names, and why none could be run."
  {:evidence "round" :owner review-launch :reads [review-launch canvas.review.passes/run-reviewer! canvas.review.passes/reviewer-for] :kind "guarantee" :source "judged"})

(Claim review-machinery-levels
  "nido's review machinery is declared as two strata — review-language, which is review-launch; and review-programs, which is review-merge and review-tree — with review-programs resting on review-language, and design:check refuses a call between them that no edge declares, a module in both, and a cycle."
  {:evidence "law" :reads [review-language review-programs] :kind "guarantee" :source "computed"})
