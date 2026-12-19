(ns canvas.claims.landing-restart
  "The claims the landing-restart design commits nido to that still describe main: bb nido:land's
   gate refuses a landing its suite or its check refuses. It is not the only way to main — the
   manual recipe in CLAUDE.md stays. What follows the push is the ui-hot-reload design's
   (`canvas.claims.ui-hot-reload`).

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.tasks.nido-land :refer [nido-land]]))

(Claim gate-refuses-a-red-landing
  "bb nido:land's gate runs bb nido:test and bb nido:land:check at the landed tip and refuses the landing, pushing nothing, on either."
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})
