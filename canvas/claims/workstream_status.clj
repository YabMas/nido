(ns canvas.claims.workstream-status
  "The claims the workstream-status design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :refer [intake-kind lane-pipeline of status]]
            [canvas.coordinator.lane.github-issue-intake :refer [on-assignment!]]
            [canvas.coordinator.lane.notion-sync :refer [lane-notion-sync]]
            [canvas.coordinator.record.records :refer [record-records]]
            [canvas.coordinator.record.session :refer [record-session]]
            [canvas.coordinator.record.standing :refer [record-standing open-findings]]
            [canvas.coordinator.record.tickets :refer [record-tickets status-of]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.view.activity :as activity]
            [canvas.coordinator.view.workstreams :refer [workstream-row]]))

(Claim one-status
  "Every surface's position for a workstream comes from status, and its owed-by and live from the one activity `of` reads over status's facts and the core's state of the workstream; no row, pane or TUI line decides any of the three from session phase, ticket status, a stored :stage or a cached Notion status."
  {:evidence "round" :reads [status activity/of workstream-row] :kind "guarantee" :source "judged"})

(Claim owed-by-from-mode
  "Owed-by is read off the mode of the next move status names, the action of's answer carries as :next, and off nothing else: :person when that move runs in :human mode — :published among the positions owing one, whose next move is landing — :machine for :mechanical, :agent for :authoring or :working-copy, :nobody when the position is terminal and no move is owed."
  {:evidence "round" :owner status :reads [status] :kind "guarantee" :source "judged"})

(Claim answers-are-recorded
  "An open workstream holding any blocker that no answer entry names is placed at :blocked, ahead of open findings and every arc position, and only closure outranks it; the question it waits on is the newest such blocker. Each blocker is cleared by an answer entry naming its seq and by nothing else: not a later entry of any kind, and not an answer naming another blocker — so answering a newer halt leaves an older unanswered one still holding the workstream at :blocked."
  {:evidence "round" :owner lane-pipeline :reads [lane-pipeline] :kind "guarantee" :source "judged"})

(Claim index-is-rebuildable
  "The index splits at this change. Rows for entries written before it are frozen as part of the ledger, because their :at and :amended-by exist nowhere else; every entry written after it carries those facts in its own file. The index is a cache rebuilt from the directory plus the frozen rows: a record that lost it reads the rebuilt one, and deleting it changes no answer."
  {:evidence "round" :owner record-workstream :reads [record-workstream] :kind "guarantee" :source "judged"})

(Claim notion-edits-are-entries
  "A status change a person makes in Notion reaches a workstream only as a ledger entry: a :notion-status that notion-sync appends as it consumes a Notion adapter's page event — a :notion-view page-status or a :notion-pages page change — or, for a status cached before such entries were recorded, once by the status backfill; or the close or stage choice notion-sync makes for a report it recorded."
  {:evidence "round" :owner lane-notion-sync :reads [canvas.coordinator.lane.notion-sync/on-page-status! canvas.coordinator.lane.notion-sync/on-page-changed! canvas.coordinator.lane.notion-sync/record-status!] :kind "guarantee" :source "judged"})

(Claim notion-edits-are-entries-status-reads-no-cache
  "status reads no Notion cache."
  {:evidence "round" :owner status :reads [status] :kind "guarantee" :source "judged"})

(Claim layers-are-entries
  ":implementing is a trail position, placed where the fold places the trail: every clause ahead of the trail outranks it — closure, open findings, an unanswered blocker, a retraction, an invalidated design, a superseded goal — exactly as each outranks every other arc position. Beneath those, a workstream whose current design still stands and was approved or cleared, and has layer entries recorded since its newest phase gate with no implementation, review or draft-PR entry under it recorded since that gate, is at :implementing, owing :implement in :working-copy mode. A layer under a design not yet approved or cleared places nothing, and once any of those records exists in the phase, layer entries move nothing until the next gate. The position carries progress: done is the number of distinct layer identities — a seat with an index, or an index naming no seat — among all the layer entries citing that design, in any phase, and planned the sum, over each seat and over the layers naming none, of the count the earliest of its entries names; so recording a finished layer twice changes nothing, and two seats' layers at one index are two layers."
  {:evidence "round" :owner lane-pipeline :reads [of canvas.coordinator.lane.drive/WorkstreamStatus] :kind "guarantee" :source "judged"})

(Claim layers-are-entries-entry-shape
  "A finished stack layer is a ledger entry citing the design it was built under and naming its index and the count planned; a seat's layer names its seat too, its index being its position among that seat's layers and its count that seat's."
  {:evidence "round" :owner coordinator-report :reads [canvas.coordinator.report/validate-event canvas.coordinator.report/EntryKind] :kind "guarantee" :source "judged"})

(Claim findings-from-ledger
  "Open findings are the items of the newest findings entry of the current generation's span that no later resolution entry names, answered by record-standing at the record-status level; the position and the board's count both ask it and compute neither themselves."
  {:evidence "round" :owner record-standing :reads [open-findings record-standing] :kind "guarantee" :source "judged"})

(Claim no-stored-status
  "No workstream record holds a value status derives — no stored :stage, findings tracker or :closed, and no ticket :status: close, reopen, a person's choice of stage, and a ticket's acceptance or dismissal are ledger entries, and that a one-off was born disposable is the :scratch entry its birth appends."
  {:evidence "round" :owner record-workstream :reads [canvas.coordinator.record.workstream/Workstream canvas.coordinator.record.workstream/LedgerEntry] :kind "guarantee" :source "judged"})

(Claim no-stored-status-session
  "A session record holds no autonomy phase."
  {:evidence "round" :owner canvas.coordinator.record.session/Session :reads [canvas.coordinator.record.session/Session] :kind "guarantee" :source "judged"})

(Claim issue-is-an-intake-entry
  "The position vocabulary reads an :issue entry as an intake record, as it reads :triage and :scratch: :issue is a member of the kinds of tells an empty ledger from an illegible one by, belongs to the intent stage, and carries no position of its own, so a workstream whose only entry is its :issue places at :intake, and intake-kind answers :issue from that kind."
  {:evidence "round" :owner lane-pipeline :reads [of intake-kind] :kind "guarantee" :source "judged"})

(Claim issue-is-an-intake-entry-no-external-ref
  "The position level reads no external ref of a workstream and calls no view function: intake-kind and of's diagnostic :read read neither a workstream's source nor a ticket status reached through its Notion ref."
  {:evidence "round" :owner lane-pipeline :reads [of intake-kind] :kind "guarantee" :source "judged"})

(Claim issue-is-an-intake-entry-minted
  "A workstream raised from a GitHub issue holds an :issue entry naming the issue, which on-assignment! appends as it mints the workstream."
  {:evidence "round" :owner on-assignment! :reads [on-assignment!] :kind "guarantee" :source "judged"})

(Claim issue-is-an-intake-entry-minted-backfill
  "For a workstream raised from a GitHub issue minted before :issue was recorded, the backfill appends the :issue entry naming the issue."
  {:evidence "round" :owner canvas.coordinator.lane.github-issue-intake/lane-github-issue-intake :reads [on-assignment! canvas.coordinator.lane.github-issue-intake/lane-github-issue-intake] :kind "guarantee" :source "judged"})

(Claim issue-is-an-intake-entry-registered
  ":issue is a registered ledger entry kind."
  {:evidence "round" :owner canvas.coordinator.report/EntryKind :reads [canvas.coordinator.report/EntryKind] :kind "guarantee" :source "judged"})

(Claim control-reads-runs
  "The coordinator's control decisions — the trigger budget, resume's precondition, the review sweep, the driver's park — read run records and status, never a session phase."
  {:evidence "round" :reads [record-records status] :kind "guarantee" :source "judged"})

(Claim ticket-status-derived
  "status-of reads a ticket's triage status off the workstream carrying it — dismissed while a dismissal stands; planning while a plan run is open or a choice to put it in progress holds; implementing once it is closed otherwise or records work past its triage; triaged once a person accepted its newest verdict, or the ticket as reported; investigating while an investigating run is open; awaiting input while a verdict waits — and nil otherwise, which is what makes it re-triable. A reopen that undoes a dismissal sets aside everything recorded before it."
  {:evidence "round" :owner status-of :reads [status-of] :kind "guarantee" :source "judged"})

(Claim ticket-status-derived-never-stored
  "A ticket's triage status is derived, never stored."
  {:evidence "round" :owner record-tickets :reads [status-of record-tickets] :kind "guarantee" :source "judged"})

(Claim board-stage-from-records
  "of, over a non-bare row's observation, answers needs-you off and engagement :settled for a row whose ledger closure settles it — any outcome but :between-phases — or that the core closed; on any other non-bare row needs-you is whether the activity names a category the person is needed in — an ask, a landing or a system error — and engagement is read off that same activity."
  {:evidence "round" :owner activity/view-activity :reads [activity/of activity/Activity] :kind "guarantee" :source "judged"})

(Claim board-stage-from-records-one-activity
  "A non-bare board row's needs-you, the category it needs the person in, engagement, live and what is underway are fields of one activity, of over the row's one observation."
  {:evidence "round" :owner canvas.coordinator.view.workstreams/view-workstreams :reads [workstream-row canvas.coordinator.view.workstreams/WorkstreamRow] :kind "guarantee" :source "judged"})
