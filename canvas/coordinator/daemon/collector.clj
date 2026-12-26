(ns canvas.coordinator.daemon.collector
  "Self-spec: `nido.coordinator.daemon.collector` — the collector loop the daemon runs."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.metrology.sample :as sample]
            [canvas.metrology.store :as store]
            [canvas.coordinator.record.operator-day :as operator-day]
            [canvas.platform.admission :as admission]
            [fukan.common.typing.malli]))

(Module daemon-collector
  "Measure the machine, and the agent conversations on it, on a schedule and keep what it reads.

   HIDES the cadence of each pass, that passes run on a thread of their own beside the intake
   loop, and that a pass that throws or overruns costs only its own sample. Whether this clutch
   runs the :agents pass it asks the store's agents-clutch?. In nido's runtime every clutch's
   collector takes the admission census of its own container every minute; elsewhere the clutch the
   :agents pass runs in takes the one of the whole host.
   Beside the passes it accounts the operator chat's finished days, hourly."
  (Operation collect!
    "Run one pass: sample it and append the pass — its kind, time, coverage and points — or, for a
     pass sample! answers failed, append nothing. The store holds its minute open while it reads, up to a deadline."
    {:signature [:=> [:catn [:pass :keyword] [:now :int] [:opts :map]] :any]
     :delegates [store/holding-open sample/sample! store/downsample!]})
  (Operation account-operator-days!
    "Account each of the last seven finished UTC days whose operator row the core does not hold:
     what each conversation the operator's chats recorded spent that day in this clutch's operator
     directory. Answers the
     days committed, or why the core could not say which it holds."
    {:signature [:=> [:catn [:now :int]] :any]
     :delegates [operator-day/accounted operator-day/account! sample/dir-conversations]})
  (Operation start!
    "Start the collector on its own thread; answers a function that stops it."
    {:signature [:=> [:catn [:opts :map]] :any]
     :delegates [collect! store/agents-clutch? admission/census!]}))
