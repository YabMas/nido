(ns canvas.tasks.nido-spend-cmd
  "Self-spec: `tasks.nido-spend-cmd` — a bb task entry point.

   Ends in -cmd so its path, nido:spend, pairs with no production namespace (see the Tasks
   band)."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module nido-spend-cmd
  "Bb task entry point that prints the spend read model, for an agent or a person without the
   dashboard.

   HIDES argument parsing and the text layout of the model."
  (Operation show-cmd
    "bb nido:spend:show [:project p] [:ws id] [:from d :to d | :days n] [:compare ws|range] —
     the spend model as text: every section the Spend page shows, each partial or unavailable
     figure saying why."
    {:signature [:=> [:catn [:args [:* :any]]] :any]}))
