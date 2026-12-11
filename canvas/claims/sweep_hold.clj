(ns canvas.claims.sweep-hold
  "The claims the sweep-hold reading commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [coordinator-work improvement-holds]]
            [canvas.ui.surface :refer [handle-request improvements-page sweep-fragment]]))

(Claim operations-shows-the-hold
  "The improvement-backlog page renders improvement-holds above the proposals as a fragment of its own: each hold as one line naming what it works on, no holds as nothing, and a reading that could not be made as a sentence saying so, with the proposals still rendered."
  {:evidence "round" :owner canvas.ui.surface/ui-views :reads [improvements-page sweep-fragment] :kind "guarantee" :source "judged"})

(Claim operations-shows-the-hold-in-the-poll
  "handle-request answers the improvement-backlog page's (/operations/improvements) five-second poll by patching the holds fragment in the same SSE event as the proposals."
  {:evidence "round" :owner canvas.ui.surface/ui-server :reads [handle-request] :kind "guarantee" :source "judged"})

(Claim holds-are-open-attempts
  "improvement-holds answers, for each project whose triggers declare an :improvement-sweep source, one hold per improvement attempt run not yet over, read from the core on every call, each in state :working."
  {:evidence "round" :owner coordinator-work :reads [improvement-holds] :kind "guarantee" :source "judged"})
