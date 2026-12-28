(ns canvas.claims.surface-read-model
  "The claims the surface read-model design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.board :as board]
            [canvas.coordinator.work :refer [coordinator-work list-workstreams all-gates board-stamp grouped winding-down gates all-grouped facet-values]]
            [canvas.ui.surface :refer [ui-server ui-tui]]))

(Claim row-follows-own-stamp
  "When a refresh reaches a held row, as [refresh-paths] says, the row is recomputed from its records when replica/moved? says something it was derived from has moved, and is kept otherwise. What a row was derived from is traced as it is computed (replica/traced) and held with it: every stream of the core it read, at the stamp it read it at, and every input outside the core it read, so nothing it depends on is listed by hand."
  {:evidence "round" :owner coordinator-work :reads [list-workstreams board-stamp] :kind "guarantee" :source "judged"})

(Claim refresh-paths
  "Held rows are refreshed by the sweep, by the core feed, and by request where a surface acts or the TUI board renders. A list refresh reaches every workstream not at rest [at-rest-defined]. It also takes the project's membership from over-project, the one read of the project through this process's copy of the core (replica/project), which the copy's one rule keeps current: answered from the copy where the followed feed is caught up or the enclosing view already read the project, save for the streams this process wrote since, each asked for on its own; and otherwise by asking for the project's stamps and, only where one moved, for the streams that did — or for all of the project's in one read, when more moved than are worth asking for one by one — which every row's fold in the refresh answers from [records-read-from-core], so a workstream the core newly holds is reached at once. A selection refresh reaches its selected workstream alone, asking the liveness of its own sessions only, found among the project's Session records as this process's copy of the core holds them, and leaves the rest as held. The core feed makes a selection refresh of each workstream a commit changes, re-reads which of a held project's sessions are up when one of its Sessions moves, recomputing no row, and makes a list refresh after a catch-up. On the dashboard no render makes a refresh [renders-make-no-refresh], and a POST that acts on a workstream makes a selection refresh of it [acting-post-refreshes]. On the TUI, the board and its tick make a list refresh, and the detail screen makes none. The sweep runs on its own thread, starting a run 10s after the previous run started, or as soon as it ends when it took longer. A sweep run that finds a project already held computes a refresh of it outside the project's lock, reaching every held row, then installs it under the lock: whole when the held value is still the one the run read; otherwise, of the rows, one for a workstream it found new among them, and each session's liveness, it takes its own reading of every one no refresh re-read after the run read it, and keeps the held reading of every one a refresh did, whatever that refresh found, a workstream gone included, keeping the held order with what the run found new after it; so every install of a sweep run carries what that run read wherever nothing read it later. A run that finds a project not yet held builds or seeds it [cold-start-from-snapshot], and refreshes none of its rows. Each run then re-reads the held casualty reading whole. Every other read of the model returns what is held."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work list-workstreams] :kind "guarantee" :source "judged"})

(Claim settled-off-the-render-path
  "Once a process holds its rows, the refreshes the gate inbox, the Workstreams overview, a dashboard selection request and the TUI board make, and their polls, reach a workstream at rest [at-rest-defined] only where a list refresh holds no row for it yet, or a selection refresh reaches its selected workstream. Two reads of such a workstream come off its row. One is of a workstream its ledger closed while the core still holds it open with an ask: read-gates reads the close that says so and nothing further of it, and cards it only when it closed between phases, which still owes the person a move. The other is a stall card: read-gates reads each workstream the core holds as a stall candidate from its own records and the core's state (stall-gates), never from a held row, so a process holding no rows still cards every stall. Of each such workstream a list refresh reads only what the request that gives its membership answers [refresh-paths]. Every other such workstream is reached by the core feed's selection refresh when a commit changes it, and otherwise by the sweep alone, by every sweep run, so a record committed into one — a proposal decision, a reopening — shows at the feed's refresh or, failing that, once the next sweep run installs its refresh whole. One the sweep finds no longer at rest is reached by list refreshes from then on. A process with no usable snapshot, or that has discarded its rows, builds them by reading every workstream once, which is how it learns which are at rest."
  {:evidence "test" :owner coordinator-work :reads [list-workstreams coordinator-work] :kind "guarantee" :source "judged"})

(Claim passes-read-held-rows
  "grouped, all-grouped, winding-down and gates answer from selections coordinator-work updates whenever a held row is recomputed: each band's members, the gates, the finished workstreams holding a live session. None of them visits a held row it does not return, or reads a record other than through a refresh of [refresh-paths]. facet-values keeps no selection: it computes its values on each call from every non-done held row. all-gates reads the core's asks and, of the held rows, the gates alone [gates-from-the-core]."
  {:evidence "round" :owner coordinator-work :reads [grouped all-grouped winding-down gates facet-values] :kind "guarantee" :source "judged"})

(Claim detail-derives-one
  "Once a process holds its rows, handle-request answers a dashboard selection request — /workstreams/<project>/<id>, /workstreams?sel=<project>:<id>, or the pane fragment — refreshing no held row: it reads the pane's detail from the selected workstream's own records and draws the list beside the detail, where it draws one, from what is held, takes its gates from coordinator-work's read-gates, the top bar's counts from those gates and, for unread side chats, from ui-side-chat's unseen, and its pane's question card from gate, and draws a project whose rows are not held yet as loading, never waiting on it."
  {:evidence "round" :owner canvas.ui.surface/handle-request :reads [canvas.ui.surface/handle-request] :kind "guarantee" :source "judged"})

(Claim tui-detail-reads-one
  "Rendering the TUI's detail screen, and each refresh tick while it is shown, reads no workstream's records but the selected one's: the screen shows the state of that workstream's current session, which it finds by what the core holds of that workstream alone."
  {:evidence "round" :owner ui-tui :reads [ui-tui] :kind "guarantee" :source "judged"})

(Claim board-stamp-skips-settled
  "Once a process holds a project's rows, board-stamp, which the TUI board's refresh tick takes, reads no file and is the held rows' version; what the tick reads is the list refresh it makes just before, which reaches what [refresh-paths] says a list refresh reaches."
  {:evidence "round" :owner coordinator-work :reads [board-stamp canvas.coordinator.work/refresh-list!] :kind "guarantee" :source "judged"})

(Claim casualties-held
  "coordinator-work holds a copy of owed-revivals' reading of the casualties across every recorded host boot, for renders, and a dashboard render shows the held copy. Each sweep run whose owed-revivals answers replaces the copy whole, after the sweep's projects. While the copy is unset — before a sweep's first such answer — a render computes owed-revivals itself, reading the casualty files and the workstreams they name, and holds what it answers unless a sweep has held one meanwhile, which it then shows. So, while the sweep's owed-revivals answers, a casualty written, settled, newly owed or no longer owed shows once a sweep run started after it has ended, and an older boot's outstanding one keeps showing. owed-revivals itself stays a direct computation for its other callers, the daemon's attention notifier and the revive command, which never read the held copy."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim cold-start-from-snapshot
  "A process starting cold seeds its held rows from the project's snapshot only when the snapshot parses, conforms to the snapshot schema coordinator-work declares, and was written by the same nido source revision, any other snapshot being discarded whole and every row recomputed; seeding refreshes no row, so a seeded row is held, and shown, as it was written until a refresh reaches it, as [refresh-paths] says which refresh does, and is otherwise held as [row-follows-own-stamp] says."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim held-rows-are-disposable
  "The held rows, their selections, the held casualty reading and the snapshot hold no record: everything in them that comes from a record can be recomputed from the records, and nothing that writes a ledger entry, session or run reads them."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim at-rest-defined
  "A held workstream is at rest when entry answers its row :settled? or its workstream :finished? [at-rest-defined-settled-or-finished]. A workstream closed while its person still owes a decision on it — the gate of one closed between phases, the proposal of an Establish workstream — is answered neither, whatever closed it, and so is not at rest. Being at rest is decided each time its row is recomputed, from that row alone, and decides nothing but which refreshes reach the row: a row's gate and its band are derived exactly as when nothing is at rest, and an at-rest row's gate is held as its row was last recomputed until a refresh reaches it."
  {:evidence "test" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim at-rest-defined-settled-or-finished
  "entry answers a row :settled? when its engagement is :settled and no run on it is stuck, and its workstream :finished? when its ledger reads it finished, no Establish proposal of it awaits the person and no run on it is stuck: a row whose process will not exit is neither, though its engagement reads :settled."
  {:evidence "test" :owner board/entry :reads [board/entry] :kind "guarantee" :source "judged"})
