(ns canvas.coordinator.view.activity
  "Self-spec: `nido.coordinator.view.activity` — a workstream's activity as the work plane's readers
   ask for it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.activity :as reading :refer [Activity Observation]]
            [canvas.coordinator.record.activity :as claims]
            [canvas.coordinator.record.records :as records]
            [fukan.common.typing.malli]))

(Module view-activity
  "A workstream's activity, answered by reading-activity over its observation, and the read of the
   claim that says what a running turn is doing. Pure read model — NO WRITES."
  (Operation of
    "Every facet of a workstream's activity, from its observation alone, as reading-activity reads
     it. Reads nothing."
    {:signature [:=> [:catn [:obs Observation]] Activity]
     :delegates [reading/of]})
  (Operation owed-regardless?
    "Whether a workstream's move is owed though the recipe was never activated on it, as reading-activity
     says."
    {:signature [:=> [:catn [:placed [:map [:at [:maybe :keyword]] [:person? :any] [:drain? :any]]]] :boolean]
     :delegates [reading/owed-regardless?]})
  (Operation observe
    "The activity claim held on a workstream now, with its round's progress — the newest :progress
     record of its loop's stream — what a turn the core runs is doing. Never evidence that anything runs."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]
     :delegates [claims/read-live records/newest-record]}))
