(ns canvas.coordinator.source.daily-report
  "Self-spec: `nido.coordinator.source.daily-report` — a clutch's daily report to the mothership,
   a source plugin.

   The intake host of every clutch but the mothership runs it. It emits no event: once a day it
   hands the review-loop analyses the clutch finished since its last report to phonehome as one
   report, and keeps the mark of that report in its own source state, under the clutch's home."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source]
            [canvas.platform.phonehome :as phonehome]
            [fukan.common.typing.malli]))

(Module source-daily-report
  "The :daily-report source: once a day, the clutch's newly finished analyses, phoned home."
  (Operation poll-once!
    "One poll: when a day's report is owed, hand the analyses finished since the mark to
     phonehome/send! as one report, and return the state to persist with the mark moved past them."
    {:signature [:=> [:catn [:source-config :map] [:emit-fn :any]] :map]
     :delegates [phonehome/send!]})
  (Operation take-projects!
    "Take the cursors of the named projects' holders out of the clutch's daily-report source
     state, for a split moving them: a pending report is first sent whole under its id, then the
     cursors are removed here and answered for put-marks! in the new clutch, past only what a
     report carried."
    {:signature [:=> [:catn [:projects [:sequential :string]]] [:vector :map]]
     :delegates [source/list-state-hashes source/read-state source/write-state! phonehome/send!]})
  (Operation put-marks!
    "Add the cursors take-projects! answered to this clutch's daily-report source state, each
     holder's the later of the two."
    {:signature [:=> [:catn [:taken [:sequential :map]]] :any]
     :delegates [source/config-hash source/read-state source/write-state!]})
  (Operation start-instance!
    "Start one configured instance: a poller of its own runs a pass that writes what poll-once!
     returns as the source's state. The poller keeps its cadence and breaker under a key of its own,
     so its write after a pass never overwrites the one the pass made. The handle answers {:stop!}
     to the host (and :poll-now! to a test)."
    {:signature [:function [:=> [:catn [:source-config :map] [:emit-fn :any]] :map] [:=> [:catn [:source-config :map] [:emit-fn :any] [:opts :map]] :map]]
     :delegates [poll-once! source/poller source/config-hash source/write-state!]})
  (Operation register!
    "Register this plugin with the source registry, at load time."
    {:signature [:=> [:catn] :any]
     :delegates [source/register-source! start-instance!]}))
