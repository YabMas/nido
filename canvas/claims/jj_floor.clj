(ns canvas.claims.jj-floor
  "The claims the convergence loop's retirement commits nido to: one jj wrapper on the floor, a
   design seam handed directories rather than revisions, and nothing of the loop left anywhere.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.jj :refer [platform-jj materialize-spec-dirs!]]
            [canvas.tasks.nido-design :refer [nido-design]]
            [canvas.tasks.nido-help :refer [nido-help]]
            [canvas.ui.structure :refer [ui-structure]]))

(Claim jj-on-the-floor
  "nido.platform.jj, in the Platform band, is nido's one jj wrapper: the review loop, the landing, recovery and design tasks, the composition root and the structure explorer run jj through its jj!, current-change-id and materialize-spec-dirs!, and no other namespace publishes a jj wrapper; one that shapes jj calls for itself alone keeps that private."
  {:evidence "round" :owner platform-jj :reads [platform-jj] :kind "guarantee" :source "judged"})

(Claim design-seam-takes-a-directory
  "A declaration at a revision is resolved to a directory by materialize-spec-dirs!, and nido.design.* is handed that directory, never a revision."
  {:evidence "round" :owner platform-jj :reads [materialize-spec-dirs! platform-jj] :kind "guarantee" :source "judged"})

