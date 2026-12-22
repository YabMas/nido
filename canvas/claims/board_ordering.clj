(ns canvas.claims.board-ordering
  "The claims the board-ordering design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.view.workstreams :refer [view-workstreams grouped-by-stage format-row]]
            [canvas.coordinator.work :refer [coordinator-work gates all-gates]]
            [canvas.ui.surface :refer [ui-tui ui-views]]))

(Claim newest-first-within-band
  "grouped-by-stage orders the Incoming, Awaiting gate, In progress, Shipping and Dismissed bands by :last-activity alone, newest first, with a nil :last-activity last; a row's :needs-you has no effect on its position in any band."
  {:evidence "round" :owner grouped-by-stage :reads [grouped-by-stage] :kind "guarantee" :source "judged"})

(Claim needs-you-still-shown
  "format-row marks a row that needs a person with the ⏸ prefix, without reading the row's position."
  {:evidence "round" :owner format-row :reads [format-row] :kind "guarantee" :source "judged"})

(Claim needs-you-still-shown-dashboard
  "The dashboard row of a workstream that needs a person carries a mark saying so — the mark of the kind it needs them in, or the needs-you dot for a need nothing names — read from the row's status and never from its position."
  {:evidence "round" :owner canvas.ui.surface/workstreams-fragment :reads [canvas.ui.surface/workstreams-fragment] :kind "guarantee" :source "judged"})

(Claim all-gates-docstring-true
  "all-gates' docstring states the order gates come in as the code produces it, and claims no order nothing produces."
  {:evidence "round" :owner all-gates :reads [all-gates] :kind "guarantee" :source "judged"})
