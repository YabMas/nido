(ns canvas.coordinator.reading.relation.board
  "Self-spec: `nido.coordinator.reading.relation.board` — a workstream's status and board row, kept by relations."
  (:require [canvas.coordinator.reading.board :as board]
            [canvas.coordinator.reading.pipeline :as pipeline]
            [canvas.coordinator.reading.relation.workstream :as workstream]
            [canvas.coordinator.reading.standing :as standing]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module reading-relation-board
  "A workstream's status and its board row, kept by relations.

   HIDES which rows make up what the pipeline's status and the board's row are asked over."
  (Operation status
    "`:pipeline`: the workstream's :status (`pipeline/status`), or why its ledger cannot say
     (:unreadable)."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/answered pipeline/status workstream/ledger-of workstream/only]})
  (Operation row
    "`:board-row`: the workstream's board row, whole (`board/entry`), as :entry — the row, whether it is
     settled, its card, its winding-down row, its sessions' names, and whether it is at rest — or why its
     ledger cannot say (:unreadable).
     No relation holds two of the reading's inputs yet, and they are handed as not known: a queued change
     carries no place in the queue, and no failed start reads as held on a nido defect."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/only workstream/split-key workstream/ledger-of workstream/answered board/entry standing/of-design]})
  (Claim board-rows-say-what-the-readings-say
    "After any commit, the relations of reading-relation-board hold of each workstream the status reading-pipeline's status answers and the row, card, settledness and rest reading-board's entry answers over its whole state and ledger, but for two inputs no relation holds: a queued change carries no place in the queue, and no failed start reads as held on a nido defect."
    {:evidence "test" :kind "guarantee" :source "judged"}))
