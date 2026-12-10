(ns canvas.claims.drains-surface
  "The claims the drains operating-surface design (ws-20261127-6eff82) commits nido to that still
   stand: a drain's phase and a slice's state said by the state level, the census trend drawn as a
   sparkline, and a drain started from below the list with an explicit choice of what established
   the pattern. Its claims about the card layout, the lead act and the unfolded fragment were
   broken by the redesign of ws-20261130-7e4221, whose claims are in
   canvas.claims.drain-operating-surface.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.view.drains :refer [view-drains]]
            [canvas.strata :refer [ui-visual-language ui-state-marks]]
            [canvas.ui.surface :refer [drains-fragment drains-page ui-server ui-views
                                       ui-components-control ui-components-state
                                       ui-catalog-scenes]]))

(Claim drain-states-said-by-the-state-level
  "A drain's phase and a slice's state are said on the page only through ui-components-state: each is a chip in its state's semantic hue — the person's yellow where the person owes the move (a proposal to approve, a drain to close, a slice to land), the working blue where nido or an agent has it, ok for landed — with its words, and ui-views holds no word table for either."
  {:about [ui-components-state ui-views ui-state-marks] :evidence "round" :reads [ui-components-state ui-views ui-state-marks] :kind "guarantee" :source "judged"})

(Claim start-posts-only-the-chosen-source
  "The start form's established-by source is one choice between a workstream and a landed commit, each field under a visible label; ui-server hands work/start-drain! only the chosen source's value, so a start never carries both."
  {:about [drains-page ui-server] :evidence "round" :reads [drains-page ui-server] :kind "guarantee" :source "judged"})

(Claim trend-drawn-as-a-sparkline
  "A drain's census trend under its current recipe, when it has two or more readings, is drawn by ui-components-control's sparkline — an SVG whose points are computed from the readings, with no style attribute and the readings in its accessible name — and no arrow-joined trend string is written."
  {:about [ui-components-control drains-fragment ui-visual-language] :evidence "round" :reads [ui-components-control drains-fragment ui-visual-language] :kind "guarantee" :source "judged"})

(Claim test-suite-passes
  "bb nido:test passes on the change, nido.ui.controls-test and nido.ui.catalog-test among its tests."
  {:about [ui-views ui-components-control ui-components-state ui-catalog-scenes] :evidence "round" :reads [ui-views ui-components-control ui-components-state ui-catalog-scenes] :kind "guarantee" :source "judged"})
