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
  "Reconcile each open Notion-linked workstream against what its ticket now says.

   `sync-action` is PURE and separate from the poll, which is what makes the decision — status,
   ball holder, whether it is mine — testable without a Notion. The poll is the part that cannot
   be, so it is kept as small as the decision allows."
  (Operation sync-action
    "What to do about a ticket, from its status and who holds the ball. Pure."
    {:signature [:=> [:catn [:facts :map]] [:maybe :map]]})
  (Operation load-config "A project's sync configuration, defaults merged."
    {:signature [:=> [:catn [:project ProjectName]] :map]})
  (Operation page-status "A retrieved page's status option, or nil."
    {:signature [:=> [:catn [:page :map]] [:maybe :string]]})
  (Operation page-ballholder-ids "The Notion user ids holding the ball."
    {:signature [:=> [:catn [:page :map]] :any]})
  (Operation page-ballholder-name "The display name of the first ball holder who is not me."
    {:signature [:=> [:catn [:page :map] [:me :any]] [:maybe :string]]})
  (Operation notion-page-id "A workstream's Notion page id, or nil."
    {:signature [:=> [:catn [:ws Workstream]] [:maybe :string]]})
  (Operation open-notion-workstreams "Every open workstream carrying a Notion page: open as the core says when `core` is given, else as the ledger's closure does."
    {:signature [:=> [:catn [:project ProjectName] [:core [:? [:maybe :map]]]] [:sequential Workstream]]
     :delegates [notion-page-id workstream/project-records]})
  (Operation record-status!
    "Append a :notion-status to a workstream when its newest one names another status — the
     only way a Notion edit reaches a workstream, and its only writer; whether it appended."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId] [:page-id [:maybe :string]] [:status [:maybe :string]]] :boolean]
     :delegates [workstream/append-entry!]})
  (Operation on-page-status!
    "Consume a Notion view's page-status event of a project, by recording it."
    {:signature [:=> [:catn [:project ProjectName] [:event :map]] :any]
     :delegates [record-status!]})
  (Operation on-page-changed!
    "Consume a linked page's status-or-ball-holder change, which the :notion-pages adapter
     delivers: record its status and, sync being on, apply `sync-action`. Idempotent."
    {:signature [:=> [:catn [:project ProjectName] [:event :map] [:cfg [:maybe :map]] [:core [:? [:maybe :map]]]] :any]
     :delegates [open-notion-workstreams record-status! sync-action page-ballholder-ids page-ballholder-name workstream/advance-stage!]}))
