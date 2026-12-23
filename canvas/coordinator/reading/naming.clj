(ns canvas.coordinator.reading.naming
  "Self-spec: `nido.coordinator.reading.naming` — what a workstream is called and where it came from,
   as a pure reading."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.ledger :as ledger]
            [canvas.coordinator.reading.standing :as standing]
            [canvas.coordinator.record.workstream :refer [Workstream]]
            [fukan.common.typing.malli]))

(Module reading-naming
  "A workstream's label, tag, links, source and last activity, read off its record and the sessions
   the caller hands in. It fetches nothing."
  (Operation notion-ref
    "The workstream's Notion ref, or nil."
    {:signature [:=> [:catn [:ws Workstream]] [:maybe :map]]})
  (Operation slack-ref
    "The workstream's Slack message ref, or nil."
    {:signature [:=> [:catn [:ws Workstream]] [:maybe :map]]})
  (Operation github-ref
    "The workstream's GitHub issue ref, or nil."
    {:signature [:=> [:catn [:ws Workstream]] [:maybe :map]]})
  (Operation ref-links
    "The workstream's followable external refs, for display."
    {:signature [:=> [:catn [:ws Workstream]] [:vector :map]]})
  (Operation ledger-ref
    "The external ref whose id keys this workstream's ledger."
    {:signature [:=> [:catn [:ws Workstream]] [:maybe :map]]
     :delegates [notion-ref slack-ref]})
  (Operation ws-source
    "Which source bucket a workstream came from, from its births and refs."
    {:signature [:=> [:catn [:ws Workstream]] :keyword]
     :delegates [standing/drain? standing/slice? standing/born-scratch?]})
  (Operation label
    "A workstream's display label, resolved by fallback — its generated title, then the source's
     title, then an id. Never prefixed with a ticket id; the row carries that separately."
    {:signature [:=> [:catn [:ws Workstream] [:sessions :any]] :string]
     :delegates [notion-ref slack-ref github-ref ledger/newest-record]})
  (Operation tag
    "The identifier a person searches for to find a workstream — its ticket id, else its first
     session's (= worktree's) name, else its ws-id. Unlike the label it never moves for the life of
     the workstream."
    {:signature [:=> [:catn [:ws Workstream] [:sessions :any]] :string]
     :delegates [notion-ref github-ref]})
  (Operation last-activity
    "The latest timestamp across the workstream's creation and its ledger entries."
    {:signature [:=> [:catn [:ws Workstream] [:sessions :any]] [:maybe :string]]}))
