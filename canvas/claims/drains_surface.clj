(ns canvas.claims.drains-surface
  "The claims the drains operating-surface design (ws-20261127-6eff82) commits nido to that still
   stand: a drain's phase and a slice's state said by the state level, the census trend drawn as a
   sparkline, and a drain started from below the list with an explicit choice of what established
   the pattern. Its claims about the card layout, the lead act and the unfolded fragment were
   broken by the redesign of ws-20261130-7e4221, whose claims are in
   canvas.claims.drain-operating-surface.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.view.drains :refer [view-drains]]
            [canvas.strata :refer [ui-visual-language ui-state-marks]]
            [canvas.ui.surface :refer [drains-fragment drains-page ui-server ui-views
                                       ui-components-control ui-components-state
                                       ui-catalog-scenes]]))

(Claim drain-states-said-by-the-state-level
  "ui-components-state says a drain's phase and a slice's state, each as a chip in its state's semantic hue — the person's yellow where the person owes the move (a proposal to approve, a drain to close, a slice to land), the working blue where nido or an agent has it, ok for landed — with its words."
  {:evidence "round" :owner ui-components-state :reads [canvas.ui.surface/drain-phase-tag canvas.ui.surface/slice-state-tag] :kind "guarantee" :source "judged"})

(Claim start-posts-only-the-chosen-source
  "ui-server hands work/start-drain! only the chosen established-by source's value, so a drain start never carries both a workstream and a commit."
  {:evidence "round" :owner canvas.ui.surface/handle-request :reads [canvas.ui.surface/handle-request] :kind "guarantee" :source "judged"})

(Claim start-posts-only-the-chosen-source-form
  "The drains page's start form offers its established-by source as one choice between a workstream and a landed commit, each field under a visible label."
  {:evidence "round" :owner drains-page :reads [drains-page] :kind "guarantee" :source "judged"})

(Claim trend-drawn-as-a-sparkline
  "A drain's census trend under its current recipe, when it has two or more readings, is drawn by ui-components-control's sparkline, and no arrow-joined trend string is written."
  {:evidence "round" :owner drains-fragment :reads [drains-fragment] :kind "guarantee" :source "judged"})

(Claim trend-drawn-as-a-sparkline-svg
  "sparkline draws an SVG whose points are computed from the readings, with no style attribute and the readings in its accessible name."
  {:evidence "round" :owner canvas.ui.surface/sparkline :reads [canvas.ui.surface/sparkline] :kind "guarantee" :source "judged"})

