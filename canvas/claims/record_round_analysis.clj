(ns canvas.claims.record-round-analysis
  "The claims the record-round-analysis design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.review.core :refer [review-analysis payload]]))

(Claim headline-rendered-in-code
  "Every envelope carries a headline payload renders for its kind of run; a diff run's envelope still carries every field it carries today."
  {:evidence "round" :owner payload :reads [payload] :kind "guarantee" :source "judged"})

(Claim headline-rendered-in-code-template-renders-headline
  "The :review-analysis template renders that headline line rather than naming a diff run's fields one by one, so a template not yet changed renders a diff run as before."
  {:evidence "round" :owner review-analysis :reads [payload review-analysis] :kind "guarantee" :source "judged"})
