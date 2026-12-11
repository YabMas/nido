(ns canvas.claims.level-test
  "The claims the level-test design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.report :refer [coordinator-report]]))

(Claim lens-can-say-no-level
  ":stratified/level reads a stratum sound, mixed, bypassed, wide or not-a-level — the last for a stratum nothing resting on it is written in that is not the one level the program is written at — and a baseline reading a stratum not-a-level is refused unless health names it."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

