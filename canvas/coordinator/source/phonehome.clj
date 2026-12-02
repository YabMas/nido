(ns canvas.coordinator.source.phonehome
  "Self-spec: `nido.coordinator.source.phonehome` — the mothership's end of phonehome, a source
   plugin.

   Only the mothership runs it — or, on a machine not yet adopted, the legacy home. Each message another clutch handed off becomes one event, which
   the intake host's built-in trigger for its kind takes up: a defect report opens a nido
   workstream of the fix-nido-defect skill, and a daily report fires a run of the nido project that records each analysis it
   carries as a :review-analysis record of its own, where the improvement sweep's owed set reads
   the nido project's proposals."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source]
            [canvas.platform.phonehome :as phonehome]
            [fukan.common.typing.malli]))

(Module source-phonehome
  "The :phonehome source: one event per message a clutch handed off to the mothership."
  (Operation poll-once!
    "Emit each pending message — its id, origin clutch, kind and body — and acknowledge it once its
     event is admitted, then return the state to persist. An emit the queue did not admit throws
     before its message is acknowledged, leaving it pending for the next pass."
    {:signature [:=> [:catn [:source-config :map] [:emit-fn :any]] :map]
     :delegates [phonehome/pending phonehome/ack!]})
  (Operation start-instance!
    "Start one instance on its deliver function, each event keyed by its message's id: a poller of
     its own runs poll-once! each pass, and the handle answers {:stop!} to the host (and :poll-now!
     to a test)."
    {:signature [:function [:=> [:catn [:source-config :map] [:deliver :any]] :map] [:=> [:catn [:source-config :map] [:deliver :any] [:opts :map]] :map]]
     :delegates [poll-once! source/poller]})
  (Operation register!
    "Register this plugin with the source registry, at load time."
    {:signature [:=> [:catn] :any]
     :delegates [source/register-source! start-instance!]}))
