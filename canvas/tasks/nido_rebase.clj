(ns canvas.tasks.nido-rebase
  "Self-spec: `tasks.nido-rebase` — a bb task entry point."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.lane.rebase :as lrebase]
            [canvas.coordinator.view.rebases :as view]
            [fukan.common.typing.malli]))

(Module nido-rebase
  "The verb the core's rebase Job runs, and the rebase figures printed."
  (Operation step-cmd
    "Bring one unit's working copy onto one commit through lane-rebase and print the outcome as the
     report the core reads from a command Job."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [lrebase/bring-onto!]})
  (Operation figures-cmd
    "Print a project's rebase figures over a window."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [view/figures]}))
