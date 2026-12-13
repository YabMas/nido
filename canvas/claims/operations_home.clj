(ns canvas.claims.operations-home
  "The claims the Operations home design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.ui.surface :refer [handle-request operations-home-cards]]))

(Claim home-cards-read-what-pages-read
  "operations-home-cards renders one card per concern — the improvement backlog, session recovery, and the review queue wherever a project declares its trigger — each linking to that concern's own page; a concern whose reading failed says so on its card rather than showing zero."
  {:evidence "round" :owner operations-home-cards :reads [operations-home-cards] :kind "guarantee" :source "judged"})

(Claim home-cards-read-what-pages-read-same-readings-as-pages
  "Each card operations-home-cards renders is computed from the same work readings that its concern's own page renders."
  {:evidence "round" :owner canvas.ui.surface/ui-views :reads [operations-home-cards canvas.ui.surface/ui-views] :kind "guarantee" :source "judged"})
