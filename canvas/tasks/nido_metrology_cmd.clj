(ns canvas.tasks.nido-metrology-cmd
  "Self-spec: `tasks.nido-metrology-cmd` — a bb task entry point.

   Ends in -cmd because its path, nido:metrology, would otherwise pair with the nido.metrology
   namespaces (see the Tasks band)."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module nido-metrology-cmd
  "Bb task entry points that print what Metrology has measured, for a person."
  (Operation show-cmd
    "bb nido:metrology:show [:unit <u>] [:metric <m>] [:window 1h] — the units and their last
     values, or one series' last value with p50, p95 and max over the window and its tier."
    {:signature [:=> [:catn [:args [:* :any]]] :any]}))
