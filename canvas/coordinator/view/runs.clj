(ns canvas.coordinator.view.runs
  "Self-spec: `nido.coordinator.view.runs` — the runs screen, read-only.

   Pure read model: read, classify, render. NO WRITES — which is what lets a surface show the
   work plane without being able to disturb it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.daemon.brakes :as brakes]
            [canvas.coordinator.record.records :as records]
            [canvas.coordinator.record.state :as state]
            [fukan.common.typing.malli]))

(Module view-runs
  "The runs screen: every run the core holds, grouped and rendered, plus the alerts bar above it.

   What it hides is how runs and loop streams in the core are read and grouped, and how breaker
   and coordinator-status lines are worded."
  (Operation read-all-runs
    "Every run the core holds for every registered project, in the shape the screen reads, its
     state the core's run status. A project the core cannot answer for contributes none rather
     than blanking the screen that would have shown you the other forty."
    {:signature [:=> [:catn] [:vector :map]]
     :delegates [records/runs]})
  (Operation classify
    "Which display group a run belongs to, from its state."
    {:signature [:=> [:catn [:run :map]] :keyword]})
  (Operation grouped-runs
    "Runs partitioned into display groups."
    {:signature [:=> [:catn [:all-runs [:sequential :map]]] :map]
     :delegates [classify]})
  (Operation run-subject
    "A recognisable label for a run — the ticket it is about, not its id."
    {:signature [:=> [:catn [:run :map]] :string]})
  (Operation format-row
    "One run as a display line."
    {:signature [:=> [:catn [:run :map]] :string]
     :delegates [run-subject]})
  (Operation format-age
    "How long ago, in words."
    {:signature [:=> [:catn [:iso-ts [:maybe :string]]] :string]})
  (Operation breaker-reason
    "Why a breaker is open, in words — a deliberate pause and a failure streak read differently
     and must not render alike."
    {:signature [:=> [:catn [:breaker :map]] :string]
     :delegates [format-age]})
  (Operation read-alerts
    "What the status bar should say: open breakers and anything else demanding attention."
    {:signature [:=> [:catn] :map]
     :delegates [brakes/tripped-triggers breaker-reason]})
  (Operation read-coordinator-status
    "What the daemon last reported, and whether that reading is still current."
    {:signature [:=> [:catn] :map]
     :delegates [state/status-path]}))
