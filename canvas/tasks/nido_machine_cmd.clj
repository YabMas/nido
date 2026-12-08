(ns canvas.tasks.nido-machine-cmd
  "Self-spec: `tasks.nido-machine-cmd` — a bb task entry point.

   Ends in -cmd so its path, nido:machine, pairs with no production namespace (see the Tasks
   band)."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module nido-machine-cmd
  "Bb task entry point that prints the machine read model, for an agent or a person without the
   dashboard."
  (Operation show-cmd
    "bb nido:machine:show [:window 1h|24h|7d] — the machine model of the window as text, every
     section the Machine page shows."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation print-model
    "Print a machine model as text: every section the Machine page shows, each partial or
     unavailable figure with a numbered note saying why, each unit under the owner its recorded
     Enclosure names — or unattributed, saying why — and a trend's largest spikes."
    {:signature [:=> [:catn [:model :map]] :any]}))
