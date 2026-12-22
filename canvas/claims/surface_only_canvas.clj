(ns canvas.claims.surface-only-canvas
  "The claims the surface-only-canvas design commits nido to: a changed canvas/ file that declares
   only Surface modules, read from its forms, leaves a landing Surface-only.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.design.footprint :as footprint]))

(Claim canvas-file-declares-only-surface
  "A changed .clj file under canvas/ counts as Surface-only exactly when, read from its forms at the landed tip, it declares at least one Module; every top-level form after its ns form is a Module form or a Kind form; every Module form, at any depth, is paired by name with exactly one namespace under src/ — the one whose name ends in the Module's name as a dotted suffix, - and . alike, as the declaration pairs them [module-pairs-by-name-suffix] — and that namespace is under a prefix the declaration gives the Surface band; and every top-level Kind is named in the :child of a Module form in the same file. Its path below canvas/ plays no part. Any other canvas file — one holding a claim, Band, Stratum or Fulfilment form at any depth, inside a Module's form too and however its name is reached, one declaring no Module, one that cannot be read — answers not Surface-only. Every reason footprint gives for refusing a canvas file names that file's path, and the footprint tests show both placements: a file under canvas/ui/ declaring a Module paired outside Surface is refused, and a file elsewhere under canvas/ declaring only Surface-paired Modules is counted Surface-only."
  {:evidence "round" :owner footprint/design-footprint :reads [footprint/design-footprint footprint/footprint] :kind "guarantee" :source "judged"})
