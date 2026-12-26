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
     ledger cannot say (:unreadable), with the card the core's ask makes all the same."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/only workstream/split-key workstream/ledger-of workstream/answered board/entry board/unread-gate standing/of-design]})
  (Operation shown?
    "`:board`: whether a board row is one of the board's."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation workers
    "`:finished-worker`: each session of a finished workstream."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/only]})
  (Operation winding-down
    "`:winding-down`: a finished workstream's row of the winding-down band, while a session of it is up."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/only board/still-live]})
  (Claim a-finished-workstream-winds-down-while-a-session-is-up
    "After any commit, reading-relation-board holds a winding-down row of a workstream exactly while it is finished and one of its sessions is among those core-aspects holds as up, naming those that are."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim board-rows-say-what-the-readings-say
    "After any commit, the relations of reading-relation-board hold of each workstream the status reading-pipeline's status answers and the row, card, settledness and rest reading-board's entry answers over its whole state and ledger — of one whose ledger cannot be read, that it cannot, with the card its ask keeps [unreadable-ledger-keeps-its-ask] as reading-board's unread-gate answers it — the place its change has in the landing queue and whether its failed start is held."
    {:evidence "test" :kind "guarantee" :source "judged"}))
