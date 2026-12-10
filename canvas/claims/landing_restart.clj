(ns canvas.claims.landing-restart
  "The claims the landing-restart design commits nido to that still describe main: a landing lands
   only through its gate. What follows the push is the ui-hot-reload design's
   (`canvas.claims.ui-hot-reload`).

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.tasks.nido-land :refer [nido-land]]))

(Claim lands-through-the-gate
  "This change lands only through bb nido:land, whose gate runs bb nido:test and bb nido:land:check at the landed tip and refuses on either."
  {:about [nido-land] :evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})
