(ns canvas.coordinator.lane.notion-sync
  "Self-spec: `nido.coordinator.lane.notion-sync` — keeping workstreams in step with their Notion
   tickets."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [WorkstreamId]]
            [canvas.coordinator.record.workstream :as workstream :refer [Workstream]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Module lane-notion-sync
  "Keep each Notion-linked workstream in step with its ticket, from the Notion adapters' page
   events: it orders and records each report as [lane-settles-by-version] states, and acts on it.

   `sync-action` is PURE and separate from the event, which is what makes the decision — status,
   ball holder, whether it is mine — testable without a Notion."
  (Operation sync-action
    "What to do about a ticket, from its status and who holds the ball. Pure."
    {:signature [:=> [:catn [:facts :map]] [:maybe :map]]})
  (Operation load-config
    "A project's sync configuration, defaults merged, or nil when the sync is off for it."
    {:signature [:=> [:catn [:project ProjectName]] [:maybe :map]]})
  (Operation page-status "A retrieved page's status option, or nil."
    {:signature [:=> [:catn [:page :map]] [:maybe :string]]})
  (Operation page-ballholder-ids "The Notion user ids holding the ball."
    {:signature [:=> [:catn [:page :map]] :any]})
  (Operation page-ballholder-name "The display name of the first ball holder who is not me."
    {:signature [:=> [:catn [:page :map] [:me :any]] [:maybe :string]]})
  (Operation ref-page-id
    "The page id a :notion ref names — its stored page id, else the one its URL carries: the one
     reading of it, so the page the Notion adapters watch, the page a report is matched to and the
     page a merge's nudge is written to are one page."
    {:signature [:=> [:catn [:ref :map]] [:maybe :string]]})
  (Operation notion-page-id "A workstream's Notion page id (ref-page-id of its :notion ref), or nil."
    {:signature [:=> [:catn [:ws Workstream]] [:maybe :string]] :delegates [ref-page-id]})
  (Operation open-notion-workstreams "Every open workstream carrying a Notion ref — a page id, or only its BR: open as the core says when `core` is given, else as the ledger's closure does. The intake host composes from it the linked-pages reading it hands the Notion adapters."
    {:signature [:=> [:catn [:project ProjectName] [:core [:? [:maybe :map]]]] [:sequential Workstream]]
     :delegates [notion-page-id workstream/project-records]})
  (Operation newer-report?
    "Whether a report is admitted: its edit time later than the newest recorded by another
     event — its own event id's earlier record never counted against it — as
     [lane-settles-by-version] states."
    {:signature [:=> [:catn [:ws Workstream] [:event :map]] :boolean]})
  (Operation record-status!
    "Append a :notion-status carrying the report's status, event id and edit time to a
     workstream, for a report newer-report? admits and not yet recorded — whatever status it
     names, the status absent where the page shows none; its only writer."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId] [:event :map]] :any]
     :delegates [newer-report? workstream/append-entry!]})
  (Operation on-page-status!
    "Consume a Notion view's page-status event of a project — a linked page's report of its
     status and ball holders at an edit, the same sync facts the :notion-pages report of that
     edit carries: for a report newer-report? admits, record it and, sync being on, apply
     `sync-action` to its status and ball holders — on a replay of its own recorded report too,
     as [lane-settles-by-version] states. So whichever watcher's report of an edit is recorded
     first, the edit's sync action is the one both reports call for, and it is applied."
    {:signature [:=> [:catn [:project ProjectName] [:event :map] [:cfg [:maybe :map]] [:core [:? [:maybe :map]]]] :any]
     :delegates [open-notion-workstreams record-status! sync-action page-ballholder-ids page-ballholder-name workstream/advance-stage!]})
  (Operation on-page-changed!
    "Consume a linked page's status-or-ball-holder change, which the :notion-pages adapter
     delivers: for a report newer-report? admits, record it and, sync being on, apply
     `sync-action` — on a replay of its own recorded report too, as [lane-settles-by-version]
     states."
    {:signature [:=> [:catn [:project ProjectName] [:event :map] [:cfg [:maybe :map]] [:core [:? [:maybe :map]]]] :any]
     :delegates [open-notion-workstreams record-status! sync-action page-ballholder-ids page-ballholder-name workstream/advance-stage!]}))
