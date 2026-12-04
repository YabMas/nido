(ns canvas.coordinator.daemon.collector
  "Self-spec: `nido.coordinator.daemon.collector` — the collector loop the daemon runs."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.metrology.sample :as sample]
            [canvas.metrology.store :as store]
            [fukan.common.typing.malli]))

(Module daemon-collector
  "Measure the machine, and the agent conversations on it, on a schedule and keep what it reads.

   HIDES the cadence of each pass, that passes run on a thread of their own beside the intake
   loop, and that a pass that throws or overruns costs only its own sample. Whether this clutch
   runs the :agents pass it asks the store's agents-clutch?."
  (Operation collect!
    "Run one pass: sample it and append the pass — its kind, time, coverage and points — or, for a
     pass sample! answers failed, append nothing. The store holds its minute open while it reads, up to a deadline."
    {:signature [:=> [:catn [:pass :keyword] [:now :int] [:opts :map]] :any]
     :delegates [store/holding-open sample/sample! store/downsample!]})
  (Operation start!
    "Start the collector on its own thread; answers a function that stops it."
    {:signature [:=> [:catn [:opts :map]] :any]
     :delegates [collect! store/agents-clutch?]}))
