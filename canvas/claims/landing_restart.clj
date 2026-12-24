(ns canvas.claims.landing-restart
  "The claims the landing-restart design commits nido to that still describe main: a landing
   nido makes, queued or started by hand, is refused when its suite or its check refuses it. It is
   not the only way to main — the manual recipe in CLAUDE.md stays. What follows the push is
   the ui-hot-reload design's (`canvas.claims.ui-hot-reload`).

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.tasks.nido-land :refer [nido-land]]))

(Claim gate-refuses-a-red-landing
  "bb nido:land and the landing queue reach main only through gate!, for a change prepare! answered ready, and push nothing when bb nido:land:check refuses the change or a test of its run fails again on its rerun."
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-skips-only-the-fukan-tests
  "An arc that is not Surface-only lands on the whole suite, less the tests that start a real fukan (:skip-fukan) only when jj listed every path it changes and none of them is under src/nido/review, src/nido/design, src/nido/coordinator/reading, test/nido/review or canvas/vocab, a source of nido.coordinator.record.fabric or nido.coordinator.record.standing, deps.edn or bb.edn; the gate then prints that the nightly suite runs them."
  {:evidence "test" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})
