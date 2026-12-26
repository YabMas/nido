(ns canvas.claims.activity-model
  "The claims the activity-model design commits nido to, declared where they live on.
   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.board :as board]
            [canvas.coordinator.lane.drive :refer [status]]
            [canvas.coordinator.reading.activity :refer [Activity of owed-regardless?]]
            [canvas.tasks.nido-owed :refer [owed-line]]
            [canvas.coordinator.work :refer [coordinator-work core-resolve! gates read-gates]]
            [canvas.tasks.nido-workstream :refer [list*]]
            [canvas.ui.surface :refer [needs-words position-chip state-mark status-heading ui-components-state ui-tui]]))

(Claim owed-by-the-person-is-needs-you
  "An open workstream's activity answers :needs-you exactly when it names, as :needs, one of the categories the person is needed in, chosen in this order: :system-error while a failure only the person clears stands — the core holding its conductor stopped and asking them, or a unit's session that failed to start with the core idle and no pause standing; else :ask while the core holds an operator ask open; else :landing while the position the row is placed at, on an unpaused workstream whose move is theirs — an activated one, one at :landing-refused, which its observation takes as activated since a refused landing owes its moves whether or not the recipe runs, a drain at :blocked, which it takes so too since its coordinator escalates to the person though nobody activates a drain, or one at a position only the person can decide, activated or not: :establish-proposed, or a drain's :claim-proposed, :recipe-proposed or :drain-exhausted — is one the person's Land lands — :release-candidate or a refused landing whose implementation review passed, with no :merge grant the core holds unspent, or on a slice :slice-reviewed or :slice-cleared, its :merge grant not held, or held with its landing failed, which is the person's to make again — which the observation's :landing? says; else :ask while it owes them any other :human move, on those same terms; else :system-error while it is stalled. Exactly one category is named, so a release candidate whose conductor the core stopped needs the person as a :system-error, and one the core asks about as an :ask. Its :owed-by is :person exactly when :needs-you holds — with no exception, a release candidate's landing included — and a position's move for the person that nothing makes theirs, on a workstream paused, or not activated and at neither :landing-refused, a drain's :blocked nor any of those positions, reads :nobody, activation being what lane-pipeline's status says."
  {:evidence "test" :owner canvas.coordinator.reading.activity/reading-activity :reads [of canvas.coordinator.reading.activity/Observation] :kind "guarantee" :source "judged"})

(Claim what-is-owed-unactivated
  "owed-regardless? answers whether a workstream's move is owed though nido's recipe was never activated on it, and answers yes of exactly these: any move at :landing-refused; a move of the person's at :establish-proposed, :claim-proposed, :recipe-proposed or :drain-exhausted; and a move of the person's at :blocked on a drain."
  {:evidence "test" :owner owed-regardless? :reads [owed-regardless?] :kind "guarantee" :source "judged"})

(Claim what-is-owed-unactivated-on-the-board
  "observation takes a workstream as activated exactly when its record facts say it is or owed-regardless? answers yes of its position, whether its move is the person's and whether it is a drain; it names no such position itself."
  {:evidence "test" :owner board/observation :reads [board/observation] :kind "guarantee" :source "judged"})

(Claim what-is-owed-unactivated-in-the-line
  "Of an unactivated workstream nothing holds, owed-line says that nothing is owed because it is a plain session exactly when owed-regardless? answers no of its position, whether its move is the person's and whether it is a drain; it names no such position itself."
  {:evidence "test" :owner owed-line :reads [owed-line] :kind "guarantee" :source "judged"})

(Claim owed-by-the-person-is-needs-you-placed-position
  "The observation's :owed-by and :landing? are both read off the position the row is placed at, so a candidate whose Land the core already holds, placed :land-granted, is the seat's move, owed by the agent and no landing."
  {:evidence "test" :owner board/reading-board :reads [board/with-status board/observation] :kind "guarantee" :source "judged"})

(Claim needs-you-list-is-the-activity
  "Needs you is one classification followed by card construction: reading-activity's `of` classifies each row, and gates and read-gates card exactly the rows whose activity answers :needs-you, one card per row, each its own workstream's (a slice's as any other's, never folded into its drain's), and each the card [needs-you-list-is-the-activity-card] says its row makes. core-resolve! sends a Retry on one to the core as its :retry-provision of the failed unit. Beside those, read-gates answers one card per red scheduled trigger, which is no workstream's and no row's [red-schedule-asks-the-person]. read-gates cards every stall without depending on the rows its process holds. No other list holds release candidates."
  {:evidence "test" :owner coordinator-work :reads [gates read-gates canvas.coordinator.work/all-gates core-resolve!] :kind "guarantee" :source "judged"})

(Claim unreadable-ledger-keeps-its-ask
  "An ask the core holds on a workstream no close settled is carded by read-gates and by gate though an entry of that workstream's ledger cannot be read. An unreadable ledger costs no other workstream of its project the card its own ask or stall makes, nor puts the project among read-gates' :unavailable; whether its own workstream is stalled is then not said."
  {:evidence "test" :owner coordinator-work :reads [read-gates canvas.coordinator.work/gate] :kind "guarantee" :source "judged"})

(Claim withdrawn-ask-is-not-shown
  "On a workstream its ledger closed for good while an Establish proposal awaits the person, neither the row entry answers nor its card says anything of an ask the core still holds, which that close withdraws, and the card is the proposal's."
  {:evidence "test" :owner board/entry :reads [board/entry] :kind "guarantee" :source "judged"})

(Claim needs-you-list-is-the-activity-card
  "row-gate makes one card of a row whose activity answers :needs-you and none of any other, built for that activity's :needs and carrying it — the core's ask where it holds one, a stopped conductor's before any other, save where [withdrawn-ask-is-not-shown] holds; else for a :landing a card offering Land, for a :system-error a card offering Retry, where a unit's session failed to start, and otherwise, for a stall, a card offering Wake, and for an :ask the move the row's position owes."
  {:evidence "test" :owner board/row-gate :reads [board/row-gate] :kind "guarantee" :source "judged"})

(Claim needs-you-list-is-the-activity-arc
  "The pane's arc says the person is awaited, titled with the category, exactly while the row's activity answers :needs-you — on the spine stage the work is in, or, where the position names none (a move past the implementation, a landing among them), past the spine — and marks a stage :running only while it answers :live."
  {:evidence "test" :owner coordinator-work :reads [canvas.coordinator.work/workstream coordinator-work] :kind "guarantee" :source "judged"})

(Claim unlanded-claim-is-no-ask
  "A drain whose claim waits on the person while the project's main does not state it yet, or could not be read, owes the person nothing: its next move is landing the claim, an agent's (or, unread, the machine's), so it is never an :ask — and, that move being nido's like any other, it reads :stalled, on Needs you and carded with Wake, when nothing is making it on a drain the core holds that is activated or has an open unit no person holds. A claim nobody has looked for on main yet owes the person nothing either, and rests on that look rather than reading :stalled. Once main states the claim, or where nido holds the project's design, the row needs the person as an :ask, activated or not, and its card offers Approve claim — except while several commits on main could be the claim, when the card offers no Approve and says to name one on the command line."
  {:evidence "test" :owner board/reading-board :reads [board/place-claim board/with-status board/observation board/row-gate] :kind "guarantee" :source "judged"})

(Claim landing-is-a-card-not-a-question
  "`of` reads a release candidate on an activated, unpaused workstream whose Land the core does not already hold as an unspent :merge grant, on which no failure only the person clears stands and the core holds no ask, as :owed-by :person, :needs-you true in the :landing category, never :stalled and, with the core idle, not :live; where a failure or a core ask does stand, the earlier category is the one the person is needed in."
  {:evidence "test" :owner of :reads [of] :kind "guarantee" :source "judged"})

(Claim landing-is-a-card-not-a-question-card
  "A row needed in the :landing category makes a card offering Land, over a :release-candidate position and over a refused landing no Land of the person's is held for and whose implementation review passed, and with no question and no core ask, so nothing is raised in the core until the person lands; for a slice at :slice-reviewed or :slice-cleared the card offers Land slice instead; a row needed in an earlier category makes that category's card."
  {:evidence "test" :owner board/row-gate :reads [board/row-gate] :kind "guarantee" :source "judged"})

(Claim system-error-is-a-failure-the-person-clears
  "`of` reads a failure only the person clears as needing them as a :system-error: a conductor the core stopped after it failed, whose stop is the operator ask its card offers; or a unit whose session failed to start, which nobody holds, the core does nothing on and no pause holds — carded with Retry [needs-you-list-is-the-activity], and reading needing the person, never :stalled. While the conductor is still owed the failure the core is deciding, and the person is not needed for it. A stall is the other :system-error: no failure stands, yet nothing will make the move an agent or the machine owes, and its card offers Wake."
  {:evidence "test" :owner canvas.coordinator.reading.activity/reading-activity :reads [of canvas.coordinator.reading.activity/reading-activity] :kind "guarantee" :source "judged"})

(Claim merge-queued-is-underway-not-live
  "`of` reads a workstream in the :shipping band the core does nothing on as underway as a merge waiting its turn — :doing {:source :merge :phase :queued} — and not :live."
  {:evidence "test" :owner canvas.coordinator.reading.activity/reading-activity :reads [of canvas.coordinator.reading.activity/QueuedMerge] :kind "guarantee" :source "judged"})

(Claim merge-queued-is-underway-not-live-mark
  "A queued merge reads `merging · queued` in the board row's mark, in the mark in the pane's status heading and in the arc past its spine, where :shipping lies and the arc carries it as its :past :doing, while the heading's words stay the position; no surface lights the working dot or marks an arc stage running for it."
  {:evidence "test" :owner ui-components-state :reads [state-mark status-heading canvas.ui.surface/arc-mark] :kind "guarantee" :source "judged"})

(Claim one-mark
  "state-mark is the one mark a workstream's activity is said in, on the board row and in the pane's status heading alike, read off the activity alone: while :needs-you, the mark of the category the person is needed in — the category's own where it has one, else the needs-you dot — titled with that category, and the merge badge while a merge is underway — both, side by side, when both hold, a stuck turn's warning between them; where neither holds, that warning, else the pause, else the working dot while :live, else nothing. A stall needs the person as a :system-error, so it carries that category's mark, its title saying it is stalled. The position chip lights for the person on that same :needs-you, never on its position's mode, and is titled with the category; the pane's status heading says the person is needed, with the category, whenever that :needs-you holds — but where the position is itself the core asking them, whose own words say it already, it adds only a category other than that ask, by itself (needs-category, the words needs-words says it in) — and says what a merge is doing in the merge badge's words; and the mark, the chip, the heading, the arc's awaiting mark and the Needs you card all word the category through needs-words, but for that heading. The rows say no state in words of their own: a needs-you card's standing (working…, parked on a session, or its category) and a winding-down row's (closed and how, stopping…) are worded by ui-components-state."
  {:evidence "round" :owner ui-components-state :reads [state-mark position-chip status-heading needs-words ui-components-state] :kind "guarantee" :source "judged"})

(Claim facets-cannot-disagree
  "Over every combination of closure, activation, pause, owed-by, whether the core holds it, core activity, band, open unit, deliberate wait, landing, failure and claim, `of`'s answer is an Activity — a shape that admits only consistent facets, one closed variant per engagement — that keeps the model's invariants: underway exactly when live, except a merge waiting its turn or a pause; a merge is underway only while the core does nothing; owed-by :person exactly when needs-you exactly when :needs names a category, with no exception; a landing is said only of a :land move and a system error only of a failure or a stall; waiting on the person with the core idle lights no working dot; a stall runs nothing, has nothing underway, is unpaused, rests on no deliberate wait and is an agent's or the machine's move, and needs the person as a :system-error; nothing not activated needs the person but the core — an ask, a failed start or a stall of an open unit nobody holds — or a decision only the person can make, theirs whatever activation says: an Establish proposal (:establish-proposed), or a drain's claim, recipe or close (:claim-proposed, :recipe-proposed, :drain-exhausted); settled is settled; engagement is read off the rest. So a blocker at an idle workstream reads owed by the person, not live and needing the person as an ask, and is awaited in the arc and carded on Needs you, as every row that needs the person is."
  {:evidence "test" :owner canvas.coordinator.reading.activity/reading-activity :reads [of Activity] :kind "guarantee" :source "judged"})

(Claim brian-blockers-read-as-asks
  "For a ledger cut at an unanswered :blocker — placed :blocked, its next move :human — on an activated, unpaused workstream the core does nothing on and holds no ask or failure about, `of` answers :needs-you in the :ask category and lights no working dot, so the row is carded as [needs-you-list-is-the-activity] says of every row that needs the person."
  {:evidence "test" :owner canvas.coordinator.reading.activity/reading-activity :reads [of Activity] :kind "guarantee" :source "judged"})

(Claim land-is-a-grant-not-a-landing
  "The person's Land is a grant, not a landing: core-resolve! answers it by recording a :merge grant by the person in the core — first renewing a refused landing, at :landing-refused — and lands nothing itself; the landing is made by whatever runs the project's landing: under that grant the core's landing queue where the project pushes main and the seat where it lands a PR, or an agent or person running bb nido:land or the manual recipe in CLAUDE.md."
  {:evidence "round" :owner coordinator-work :reads [core-resolve! coordinator-work] :kind "guarantee" :source "judged"})

(Claim terminal-rows-say-the-category
  "The CLI board's line for a row says, beside who owes the next move, the category the row's activity names as :needs while its :needs-you holds — read off the row, re-derived from nothing — and names none while it does not."
  {:evidence "round" :owner canvas.tasks.nido-workstream/nido-workstream :reads [list* canvas.tasks.nido-workstream/nido-workstream] :kind "guarantee" :source "judged"})

(Claim terminal-rows-say-the-category-in-tui
  "The TUI board's status for a row says, beside who owes the next move, the category the row's activity names as :needs while its :needs-you holds — read off the row, re-derived from nothing — and names none while it does not."
  {:evidence "round" :owner canvas.ui.surface/board-rows :reads [canvas.ui.surface/board-rows] :kind "guarantee" :source "judged"})
