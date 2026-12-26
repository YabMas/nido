(ns canvas.tasks.nido-bench-surfaces
  "Self-spec: `tasks.nido-bench-surfaces` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.process :as process]
            [fukan.common.typing.malli]))

(Module nido-bench-surfaces
  "The surface bench: how long the dashboard's pages and the TUI's screens take to render, against
   a clone of the current clutch's store and against that clone enlarged with synthetic settled
   workstreams. It never reads or writes the live store in place."
  (Operation surfaces
    "`bb nido:bench:surfaces`: make a machine directory of its own, and in it two homes,
     <that directory>/homes/<name> each — a clone of the current clutch's home with the live core's
     workstreams snapshotted into it, and a second clone enlarged with the synthetic settled
     workstreams — each filled before it is registered. Register both with platform-clutch's
     register! given that directory, each with a Band reserve-band! holds for it in the current
     clutch's port ledger, and measure each in a child given that clutch's child-env, never
     writing into a home once it is registered. Once the children have exited, remove-machine!
     removes the machine directory, with what register! kept beside it, then the homes are
     removed and release-ports! drops the bands."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/register! clutch/child-env clutch/remove-machine!
                 process/reserve-band! process/release-ports!]})
  (Operation measure
    "`bb nido:bench:surfaces:measure`: the child half of `surfaces` — load the store's core
     snapshot, render each surface, and print the medians as EDN."
    {:signature [:=> [:catn [:args [:* :any]]] :any]}))
