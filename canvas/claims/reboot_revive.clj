(ns canvas.claims.reboot-revive
  "The claims the reboot-revive design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.attention :refer [boot-attention]]
            [canvas.coordinator.record.session-events :refer [record-session-events]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.session.casualties :refer [session-casualties]]
            [canvas.session.fleet :refer [session-fleet]]
            [canvas.session.lifecycle :refer [session-lifecycle]]
            [canvas.session.misc :refer [session-reclaim]]
            [canvas.session.revive :refer [session-revive]]
            [canvas.session.state :refer [session-state]]
            [canvas.tasks.nido-session :refer [nido-session]]))

(Claim casualty-outlives-housekeeping
  "A casualty record is kept outside the per-instance state root, so no reclaim deletes it."
  {:evidence "round" :owner session-casualties :reads [session-casualties canvas.session.casualties/record!] :kind "guarantee" :source "judged"})

(Claim a-casualty-is-one-sessions
  "A casualty is one session's, held, settled and counted as back up by its project and session name — by its instance only for an entry that names no session — so of the sessions of one workstream, which can share an instance, each one lost with the host or stopped by the runtime is held, and one that came back, was revived or was dismissed settles no other. What a record from before settled by instance stays settled, for every session of that instance lost by then, in that record or an older one."
  {:evidence "test" :owner session-casualties :reads [session-casualties canvas.session.casualties/record! canvas.session.casualties/record-stopped! canvas.session.casualties/unsettled canvas.session.casualties/settle!] :kind "guarantee" :source "judged"})

(Claim reclaim-spares-a-down-session
  "Neither the daemon's reclaim sweep nor the CLI reclaim deletes an instance state dir whose worktree record names a directory that exists, whatever cleared its registry entry; a dir whose worktree is gone, or that records none, is reclaimed under their existing guards."
  {:evidence "round" :owner session-reclaim :reads [session-reclaim canvas.session.misc/reclaim-orphans! canvas.session.misc/reclaim!] :kind "guarantee" :source "judged"})

(Claim reclaim-spares-a-down-session-worktree-record
  "Writing an instance's session record also writes its worktree record, a file of its own to which each writing adds and from which none takes away — one that no longer reads is written anew, with what that writing names —, so an instance state dir still names its sessions' worktrees once its session record is gone."
  {:evidence "round" :owner session-state :reads [session-state canvas.session.state/write-session! canvas.session.state/read-instance-worktrees] :kind "guarantee" :source "judged"})

(Claim revive-plan-ranked-and-budgeted
  "The revive plan is a pure function of what it is handed. Unsettled casualties are ranked by last agent activity, newest first, those never seen after them by registration time; each is admitted to :revive while the machine's committed memory plus the estimated cost of every session admitted so far stays within the fleet budget fraction of physical RAM, and the rest are :resumable. :only restricts the casualties considered; :all admits every one regardless of budget; a casualty whose worktree is gone is :gone; one whose worktree holds unresolved conflicts is :conversation-only and costs nothing. When physical RAM or committed memory is unknown, nothing is admitted without :all, and each row left out says that the budget could not be read."
  {:evidence "round" :owner session-revive :reads [session-revive canvas.session.revive/plan canvas.session.revive/estimated-bytes canvas.session.revive/PlanRow] :kind "guarantee" :source "judged"})

(Claim dry-run-changes-nothing
  "A dry run of revive prints the plan and writes, starts and opens nothing."
  {:evidence "round" :owner nido-session :reads [nido-session] :kind "guarantee" :source "judged"})

(Claim conflicted-worktree-never-started
  "Revive never calls a lifecycle start on a casualty whose worktree holds unresolved jj conflicts, so it keeps no start failure for it and fires no recovery; it still reopens that casualty's conversation, or in nido's runtime, where that runs in the container left down, says how to bring it up [conversation-reopened-where-it-ran], and says why its services stay down."
  {:evidence "round" :owner nido-session :reads [nido-session canvas.tasks.nido-session/revive] :kind "guarantee" :source "judged"})

(Claim conversation-reopened-where-it-ran
  "For every :revive and :conversation-only row whose session it can name, revive takes the conversation whose last recorded event is newest among those whose recorded cwd is the session's home or lies within its worktree, and runs nido's `bb nido:work :resume <id>` against the session's clutch — which records the conversation on the Session and starts it in the Session's chat Enclosure — from that recorded cwd: in nido's runtime in a tab it asks the person's desk to open in that session's container, printing the command as well; elsewhere as a typed command in a new tab, inside Warp or, where the person is declared to sit at another machine, one asked of their desk there, or, where neither holds, opening nothing and printing the command with its directory. A row with no such conversation, or whose conversation was taken up again since its session was lost, opens no tab and says so. In nido's runtime neither does one whose container is not up — a :conversation-only row, or a :revive one whose start failed —: revive says that the conversation opens once the session is up, and leaves the casualty owed."
  {:evidence "round" :owner nido-session :reads [nido-session canvas.tasks.nido-session/revive] :kind "guarantee" :source "judged"})

(Claim revive-owed-per-workstream
  "A casualty is owed a revive while the workstream that has its session — an open one with a unit of that session, whatever runtime the session was registered on, or, where there is none, the one its runtime key names — is open, is no drain's slice (which its drain accounts for) and holds a session a person works in — one of an open unit no trigger opened, so neither its conductor's nor a Run's — and is owed at most once per workstream at a time; one held for another session of that workstream is owed nothing while the person's own is up, or was revived or dismissed since that other was registered; one whose workstream cannot be read, or that names none, or whose session's own worktree cannot be told, is owed nothing. An owed casualty brings back one such session, in its own worktree: the one the runtime was last registered under when it is one, else the workstream's own (its activation's unit's), else the only one; where several qualify and none of those picks one, the casualty is owed nothing, so a revive offered is never a guess. The revive plan, the daemon's attention item and the dashboard's Operations notice each take only owed casualties from owed-revivals, one per workstream."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work canvas.coordinator.work/owed-revivals] :kind "guarantee" :source "judged"})
