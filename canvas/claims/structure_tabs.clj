(ns canvas.claims.structure-tabs
  "The claims the Structure-tabs design (ws-20261203-597258) commits nido to: the Structure slice
   as Explore, Establish and Drain; an Explorer chat that reads a project's main and changes
   nothing; an Establish workstream class whose outcome its session proposes and the person
   confirms; and a drain started from a workstream only when that workstream concluded the pattern
   established.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.pipeline :as position]
            [canvas.coordinator.record.establish :refer [record-establish]]
            [canvas.coordinator.lane.establish :refer [lane-establish]]
            [canvas.coordinator.view.establish :refer [view-establish]]
            [canvas.coordinator.lane.drain :refer [lane-drain]]
            [canvas.session.snapshot :refer [session-snapshot]]
            [canvas.session.chat :refer [session-chat]]
            [canvas.tasks.nido-commit-gate :refer [refusal]]
            [canvas.ui.side-chat :refer [ui-side-chat]]
            [canvas.ui.surface :refer [ui-views ui-server structure-page establish-page drains-page]]))

(Claim structure-three-tabs
  "The Structure slice draws exactly three tabs through the house tabs control, in this order: Explore (/structure), Establish (/structure/establish) and Drain (/structure/drains). The declared-design explorer is the Explore tab's body; the drains index and every drain's page are under Drain."
  {:evidence "round" :owner ui-views :reads [ui-views structure-page establish-page drains-page] :kind "guarantee" :source "judged"})

(Claim explorer-reads-main-only
  "An explorer side chat names, in its started entry, the project focused where it was started; its agent runs in a read-only copy of that project's main made for that chat alone, is denied Bash and every file-editing tool on top of the deny list every chat has, so it can read the project's code and change nothing, is not confined to the copy and reads any path named outright, and is told the Explore guideline."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat canvas.ui.side-chat/handle!] :kind "guarantee" :source "judged"})

(Claim explorer-reads-main-only-snapshot
  "checkout! makes, for one chat alone, a read-only copy of a project's main holding no repository, workspace or link into one, and release! deletes it when the chat closes."
  {:evidence "round" :owner session-snapshot :reads [canvas.session.snapshot/checkout! canvas.session.snapshot/release!] :kind "guarantee" :source "judged"})

(Claim explorer-chats-kept-per-project
  "An explorer chat anchors at its Structure-slice page's path together with the project it shows, so it starts pinned to the Explore tab of the project it explores: that project's Explore tab lists it, no other project's does, and it is kept for that project; a workstream anchor is told from a page anchor by its id, never by its project."
  {:evidence "round" :owner ui-side-chat :reads [canvas.ui.side-chat/kept-for canvas.ui.side-chat/AnchorEntry] :kind "guarantee" :source "judged"})

(Claim establish-class-by-birth
  "lane-establish's start! is the one maker of an Establish workstream: from the Establish tab or the establish start verb, it writes the :establish birth naming its candidate pattern and opens the workstream's unit in the core, activated, with session-brief as its first turn."
  {:evidence "round" :owner lane-establish :reads [canvas.coordinator.lane.establish/start! canvas.coordinator.lane.establish/session-brief] :kind "guarantee" :source "judged"})

(Claim establish-class-by-birth-birth-entry
  "establish? holds for a workstream exactly when its ledger holds an :establish birth entry naming its candidate pattern."
  {:evidence "round" :owner record-establish :reads [canvas.coordinator.record.establish/establish? canvas.coordinator.record.establish/birth] :kind "guarantee" :source "judged"})

(Claim outcome-proposed-then-confirmed
  "An Establish workstream's outcome is invalidated or established, never both: its session proposes one with an :establish-proposed — invalidated carrying a counterexample, established carrying the pattern, at least one edge case, what it leverages (its own landing, further commits, or nothing new) and a census counter — and only conclude!, which the person's confirm calls, writes the :establish-concluded citing it; a rejection records the person's reason, and an open workstream's conductor is told it once."
  {:evidence "round" :owner record-establish :reads [canvas.coordinator.record.establish/propose-outcome! canvas.coordinator.record.establish/conclude! canvas.coordinator.record.establish/reject-proposal!] :kind "guarantee" :source "judged"})

(Claim outcome-confirmed-in-no-turn
  "The commit gate refuses the establish confirm verb, nido:establish:confirm, in every turn the core runs: a unit's, the conductor's and a background run's."
  {:evidence "test" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim outcome-proposed-then-confirmed-proposal-first
  "The guideline an Establish session is started with tells it to propose its outcome before it lands anything."
  {:evidence "test" :owner canvas.coordinator.lane.establish/session-brief :reads [canvas.coordinator.lane.establish/session-brief] :kind "guarantee" :source "judged"})

(Claim established-needs-leverage-on-main
  "Confirming an established proposal is refused, naming what is missing, while something it says it leverages is not on main: its workstream's own landing, when it says it leverages that landing, until that ledger records it merged, and each further commit it names until the project's main holds it. A proposal that leverages nothing new is confirmable without either. Confirming either outcome closes the workstream in the core and on its ledger where it is still open."
  {:evidence "round" :owner lane-establish :reads [lane-establish] :kind "guarantee" :source "judged"})

(Claim establish-placed-by-standard-arc
  "reading-pipeline places an Establish workstream by the standard arc, except that it is at :establish-proposed, the person's move, whenever reading-establish's establish-position reads so — a decidable proposal awaits the person — and no blocker or open findings stand, ranked ahead of its close so a landed workstream awaiting confirmation is the person's move rather than shipped, and the board follows that placement, so such a workstream reads in progress and owed by the person, never done or winding down; no other workstream reads that position."
  {:evidence "round" :owner position/of :reads [position/of] :kind "guarantee" :source "judged"})

(Claim drain-needs-established-workstream
  "start-drain! refuses a drain from a workstream (:not-established) unless record-establish reads that workstream's concluded outcome as established; starting from a commit is unchanged, and a drain chartered before this rule reads as it did."
  {:evidence "round" :owner canvas.coordinator.lane.drain/start-drain! :reads [canvas.coordinator.lane.drain/start-drain!] :kind "guarantee" :source "judged"})

(Claim drain-brief-carries-conclusion
  "coordinator-brief, for a drain started from an established Establish workstream, carries that workstream's conclusion as lane-establish's conclusion-text words it: the pattern, its edge cases, the leveraged commits and the census counter."
  {:evidence "round" :owner canvas.coordinator.lane.drain/coordinator-brief :reads [canvas.coordinator.lane.drain/coordinator-brief] :kind "guarantee" :source "judged"})

(Claim establish-tab-reads-the-view
  "The Establish tab shows each Establish workstream of the focused project as view-establish reads it, with its state as a chip — stress-testing, outcome proposed (the person's move), invalidated, established or closed without an outcome — and offers Confirm and Reject only on a row whose proposal awaits the person, and the start of a drain only on an established row."
  {:evidence "round" :owner ui-views :reads [establish-page canvas.ui.surface/establish-fragment] :kind "guarantee" :source "judged"})

(Claim establish-tab-reads-the-view-state-from-position
  "establishes takes each row's state from record-establish's establish-position, a nil position read as stress-testing, and derives none itself."
  {:evidence "round" :owner view-establish :reads [canvas.coordinator.view.establish/establishes view-establish] :kind "guarantee" :source "judged"})

(Claim guidelines-are-what-sessions-are-told
  "What an Establish session's first turn is told is read from the one Establish guideline file nido ships, so the session is told nothing the guideline does not say about what it is for, what it records and how it hands off."
  {:evidence "round" :owner lane-establish :reads [canvas.coordinator.lane.establish/session-brief lane-establish] :kind "guarantee" :source "judged"})

(Claim guidelines-are-what-sessions-are-told-explore
  "What an explorer chat is told is read from the one Explore guideline file nido ships, so the chat is told nothing the guideline does not say about what it is for, what it records and how it hands off."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})

