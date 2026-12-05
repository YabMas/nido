(ns canvas.coordinator.record.turns
  "Self-spec: `nido.coordinator.record.turns` — the core's turns as facts a reader of spend joins
   on."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.launch :as launch]
            [fukan.common.typing.malli]))

(Module record-turns
  "Every turn the core holds, with what its handles say of it: whose it is, how it ended, the
   conversation it ran in and when each of its runs was launched, last wrote and asked.

   HIDES that a turn's ownership and outcome are read from the core's state through core-client
   while what was kept of its runs is read through platform-launch's kept-record; a reader gets
   one fact per turn and never opens either."
  (Operation turns
    "Every turn of a workstream — or, given none, of every workstream and every trigger's run —
     with the stream it belongs to (a workstream's id, or a run's id and trigger), its id, unit
     (nil for the conductor's), its status or outcome as the core holds it, and each run's
     kept-record."
    {:signature [:=> [:catn [:ws [:? [:maybe :string]]]]
                 [:vector [:map
                           [:stream [:multi {:dispatch :kind}
                                     [:ws [:map {:closed true} [:kind [:= :ws]] [:ws :string]]]
                                     [:run [:map {:closed true} [:kind [:= :run]] [:run :string]
                                            [:trigger :string]]]]]
                           [:turn :string] [:unit [:maybe :string]]
                           [:status :keyword] [:conversation [:maybe :string]] [:runs [:vector :map]]
                           [:unreadable [:vector :map]]]]]
     :delegates [launch/kept-record]}))
