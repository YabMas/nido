(ns canvas.claims.review-loops-end
  "What ends a review loop whose process is gone, declared where it lives on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :as intake]))

(Claim a-dead-reviews-stream-is-ended
  "Within an hour of its review's process going — killed, or gone with its host — intake ends, :abandoned, every loop stream the core holds unended whose run no unexpired review claim names, and ends none while the core cannot say which claims hold; so a review that never reached its own end reads as ended, not as running for ever."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})
