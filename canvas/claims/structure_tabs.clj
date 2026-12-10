(ns canvas.claims.structure-tabs
  "The claims the Structure-tabs design (ws-20261203-597258) commits nido to: the Structure slice
   as Explore, Establish and Drain; an Explorer chat that reads a project's main and changes
   nothing; an Establish workstream class whose outcome its session proposes and the person
   confirms; and a drain started from a workstream only when that workstream concluded the pattern
   established.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.establish :refer [record-establish]]
            [canvas.coordinator.lane.establish :refer [lane-establish]]
            [canvas.coordinator.view.establish :refer [view-establish]]
            [canvas.coordinator.lane.drain :refer [lane-drain]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline]]
            [canvas.session.snapshot :refer [session-snapshot]]
            [canvas.session.chat :refer [session-chat]]
            [canvas.ui.side-chat :refer [ui-side-chat]]
            [canvas.ui.surface :refer [ui-views ui-server structure-page establish-page drains-page]]))

(Claim structure-three-tabs
  "The Structure slice draws exactly three tabs through the house tabs control, in this order: Explore (/structure), Establish (/structure/establish) and Drain (/structure/drains). The declared-design explorer is the Explore tab's body; the drains index and every drain's page are under Drain."
  {:about [ui-views structure-page establish-page drains-page] :evidence "round" :reads [ui-views structure-page establish-page drains-page] :kind "guarantee" :source "judged"})

(Claim explorer-reads-main-only
  "An explorer side chat names, in its started entry, the project focused where it was started. Its agent runs in a read-only copy of that project's main that session-snapshot makes for that chat alone and deletes when the chat closes, a copy holding no repository, workspace or link into one; it is denied Bash and every file-editing tool on top of the deny list every chat has, so it can read the project's code and change nothing; it is not confined to the copy, and reads any path named outright; and it is told the Explore guideline."
  {:about [ui-side-chat session-snapshot session-chat] :evidence "round" :reads [ui-side-chat session-snapshot session-chat] :kind "guarantee" :source "judged"})

(Claim explorer-chats-kept-per-project
  "A page of the Structure slice anchors at its path together with the project it shows, so an explorer chat starts pinned to the Explore tab of the project it explores: that project's Explore tab lists it, no other project's does, and it is kept for that project. A workstream anchor is told from a page anchor by its id, never by its project."
  {:about [ui-side-chat ui-views] :evidence "round" :reads [ui-side-chat ui-views] :kind "guarantee" :source "judged"})

(Claim establish-class-by-birth
  "A workstream is an Establish workstream exactly when its ledger holds an :establish birth entry naming its candidate pattern, and lane-establish's start is the one maker of one: from the Establish tab or the establish start verb, it writes the birth and opens the workstream's unit in the core, activated, with session-brief as its first turn."
  {:about [record-establish lane-establish] :evidence "round" :reads [record-establish lane-establish] :kind "guarantee" :source "judged"})

(Claim outcome-proposed-then-confirmed
  "An Establish workstream's outcome is invalidated or established, never both. Its session proposes one with an :establish-proposed before it lands anything — invalidated carrying a counterexample, established carrying the pattern, at least one edge case, what it leverages (its own landing, further commits, or nothing new) and a census counter — and only the person's confirm writes the :establish-concluded citing it, which the commit gate refuses from every turn. A rejection records the person's reason; an open workstream's conductor is told it once."
  {:about [record-establish lane-establish] :evidence "round" :reads [record-establish lane-establish] :kind "guarantee" :source "judged"})

(Claim established-needs-leverage-on-main
  "Confirming an established proposal is refused, naming what is missing, while something it says it leverages is not on main: its workstream's own landing, when it says it leverages that landing, until that ledger records it merged, and each further commit it names until the project's main holds it. A proposal that leverages nothing new is confirmable without either. Confirming either outcome closes the workstream in the core and on its ledger where it is still open."
  {:about [lane-establish] :evidence "round" :owner lane-establish :reads [lane-establish] :kind "guarantee" :source "judged"})

(Claim establish-placed-by-standard-arc
  "lane-pipeline places an Establish workstream by the standard arc, except that it is at :establish-proposed, the person's move, whenever record-establish's establish-position reads so — a decidable proposal awaits the person — and no blocker or open findings stand, ranked ahead of its close so a landed workstream awaiting confirmation is the person's move rather than shipped; the board follows that placement, so such a workstream reads in progress and owed by the person, never done or winding down. No other workstream reads that position."
  {:about [lane-pipeline record-establish] :evidence "round" :reads [lane-pipeline record-establish] :kind "guarantee" :source "judged"})

(Claim drain-needs-established-workstream
  "lane-drain's start of a drain from a workstream refuses (:not-established) unless record-establish reads that workstream's concluded outcome as established. Starting from a commit is unchanged, and a drain chartered before this rule reads as it did."
  {:about [lane-drain record-establish] :evidence "round" :reads [lane-drain record-establish] :kind "guarantee" :source "judged"})

(Claim drain-brief-carries-conclusion
  "The coordinator brief of a drain started from an established Establish workstream carries that workstream's conclusion as lane-establish's conclusion-text words it: the pattern, its edge cases, the leveraged commits and the census counter."
  {:about [lane-drain lane-establish] :evidence "round" :reads [lane-drain lane-establish] :kind "guarantee" :source "judged"})

(Claim establish-tab-reads-the-view
  "The Establish tab shows each Establish workstream of the focused project as view-establish reads it, with its state as a chip — stress-testing, outcome proposed (the person's move), invalidated, established or closed without an outcome — and offers Confirm and Reject only on a row whose proposal awaits the person, and the start of a drain only on an established row. view-establish takes each row's state from record-establish's establish-position, a nil position read as stress-testing, and derives none itself."
  {:about [view-establish ui-views ui-server] :evidence "round" :reads [view-establish ui-views ui-server] :kind "guarantee" :source "judged"})

(Claim guidelines-are-what-sessions-are-told
  "The Explore and Establish guidelines are each one file nido ships, and what an explorer chat is told and what an Establish session's first turn is told are read from those files, so a session is told nothing the guideline does not say about what it is for, what it records and how it hands off."
  {:about [ui-side-chat lane-establish] :evidence "round" :reads [ui-side-chat lane-establish] :kind "guarantee" :source "judged"})

(Claim structure-tabs-test-suite-passes
  "bb nido:test and bb nido:land:check pass on the change, nido.ui.controls-test among nido:test's tests."
  {:about [ui-views ui-server lane-establish record-establish] :evidence "round" :reads [ui-views ui-server lane-establish record-establish] :kind "guarantee" :source "judged"})
