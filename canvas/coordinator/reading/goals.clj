(ns canvas.coordinator.reading.goals
  "Self-spec: `nido.coordinator.reading.goals` — which goal a record serves, as a pure reading."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.ledger :as ledger :refer [Ledger]]
            [fukan.common.typing.malli]))

(Module reading-goals
  "Which goal a record serves, read off the citations of the ledger it is handed: the goals it rests
   on, the one root that makes it a unit's, and how far the amendment of a goal has got.

   Citation facts and nothing about what to do with them. The append checks and the position ask the
   same walk, so a record the boundary admits and the arc places is never read as two units'."
  (Operation goals-reached
    "Every goal a record of a kind rests on, by following what it cites."
    {:signature [:=> [:catn [:ledger Ledger] [:kind :keyword] [:record [:maybe :map]]] [:set :int]]
     :delegates [ledger/cited]})
  (Operation live-tip
    "The live goal of the chain an intent is on: the one nothing supersedes."
    {:signature [:=> [:catn [:ledger Ledger] [:goal-seq :int]] :int]
     :delegates [ledger/cited]})
  (Operation roots-of
    "Every root a record of a kind reaches: the goals whose units it belongs to."
    {:signature [:=> [:catn [:ledger Ledger] [:record [:maybe :map]] [:kind :keyword] [:memo [:? :any]]] [:set :int]]
     :delegates [ledger/cited]})
  (Operation roots-at
    "Every root the entry at a seq reaches; none when no entry is there."
    {:signature [:=> [:catn [:ledger Ledger] [:seq-n :int] [:memo [:? :any]]] [:set :int]]
     :delegates [roots-of ledger/cited]})
  (Operation amendment
    "How far the amendment of a goal has got within that goal's unit: the live goal, the goal it
     replaced, and the unit's newest baseline and newest design in the current span with whether each
     still reaches a replaced goal. nil when nothing in the unit was built on a replaced goal."
    {:signature [:=> [:catn [:ledger Ledger] [:goal-seq :int]] [:maybe :map]]
     :delegates [live-tip roots-at goals-reached ledger/current-span ledger/cited]}))
