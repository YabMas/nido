(ns canvas.coordinator.record.operator-day
  "Self-spec: `nido.coordinator.record.operator-day` — the operator chat's days as the core accounts them."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.client :as client]
            [fukan.common.typing.malli]))

(Module record-operator-day
  "Which UTC days of this clutch's operator Enclosure have an AccountingRow, and committing the
   row of one that has none [operator-day-row].

   HIDES that the operator is a stream of the core's — opened here if it never was — and that a
   day's row is one keyed command, so a day committed twice keeps one row."
  (Operation accounted
    "The UTC days whose operator row the core holds and the conversations the chats run in its
     operator Enclosure recorded, or why they could not be read."
    {:signature [:=> [:catn] [:or [:map {:closed true} [:days [:set :string]] [:conversations [:set :string]]]
                              [:map {:closed true} [:unreadable :string]]]]
     :delegates [client/state]})
  (Operation account!
    "Commit a clutch's operator row for a finished UTC day from what each conversation spent; the
     core refuses a day not over or one already accounted."
    {:signature [:=> [:catn [:clutch :string] [:day :string] [:conversations :map]] :any]
     :delegates [client/command!]}))
