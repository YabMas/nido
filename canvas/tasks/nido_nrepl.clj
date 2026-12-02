(ns canvas.tasks.nido-nrepl
  "Self-spec: `tasks.nido-nrepl` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: decide the port, bind the nREPL, block."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.process :as process]
            [fukan.common.typing.malli]))

(Module nido-nrepl
  "A worktree's development nREPL, on a port platform-process picked for it."
  (Operation bind-port
    "The port the nREPL binds: one handed it with its owner, only when the clutch's port ledger
     holds it for that owner; else one picked from the clutch's band and held until it exits."
    {:signature [:=> [:catn [:opts :map] [:dir :string]] [:tuple :int [:maybe :string]]]
     :delegates [process/held-port! process/find-available-port]})
  (Operation run
    "Bind the nREPL on its port, write .nrepl-port, block; release a picked port on exit."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [bind-port process/release-ports!]}))
