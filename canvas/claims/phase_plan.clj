(ns canvas.claims.phase-plan
  "The claims tracking a phase plan on the running system commits nido to, declared where they
   live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline next-action of]]
            [canvas.coordinator.lane.github :refer [on-merged!]]
            [canvas.coordinator.lane.reentry :refer [lane-reentry]]
            [canvas.coordinator.lane.work :refer [advance! file! resolve!]]
            [canvas.coordinator.record.phase :refer [record-phase landing-outcome progress]]
            [canvas.coordinator.record.generation :refer [current-design]]
            [canvas.coordinator.record.standing :refer [governing-design]]
            [canvas.coordinator.record.workstream :refer [append-entry! open-phase! reopen!]]
            [canvas.coordinator.view.workstreams :refer [workstream-rows]]
            [canvas.coordinator.work :refer [advance-phase! board-bands restore!]]
            [canvas.review.passes :refer [review-verdict build-prompt]]
            [canvas.tasks.nido-land :refer [record]]
            [canvas.ui.surface :refer [ui-tui ui-views]]))

(Claim phase-read-from-gates
  "record-phase/progress answers, for a workstream whose standing design carries :phases, that the current phase is the furthest phase of that plan a :phase-gate entry opens, the first when none does, and that it has landed when a :merged was appended after the newest :phase-gate; the number of :merged entries never decides which phase is current."
  {:evidence "round" :owner record-phase :reads [progress] :kind "guarantee" :source "judged"})

(Claim gate-checked-on-append
  "open-phase! is a :phase-gate's only writer: append-entry!, append-entry-at! and append-entry-once! each refuse a :phase-gate outright on entry, so entry:add and every other caller of them cannot write one, and open-phase!, under the workstream's append lock it takes itself, refuses unless the workstream is closed :between-phases, the evidence is not blank, and record-phase's progress over the design that close names says the gate opens the phase immediately after the current one, and otherwise appends the gate and reopens the workstream. Whether the landing's :merged is on the ledger is not asked: the close is the landing's record for the gate."
  {:evidence "round" :owner canvas.coordinator.record.workstream/record-workstream :reads [open-phase! append-entry! canvas.coordinator.record.workstream/append-entry-at! canvas.coordinator.record.workstream/append-entry-once!] :kind "guarantee" :source "judged"})

(Claim landing-closes-by-plan
  "on-merged! closes the workstream with the outcome record-phase's landing-outcome gives over the design the landing is attributed to — :between-phases while that plan has a phase after the one that landed, naming that design, :done otherwise — and appends its :merged before it closes, never after: the append is attempted once and is best-effort, so a failed one leaves no :merged and the close still happens, and nothing waits on it or retries it. Because open-phase! requires that close, every :merged it writes precedes the :phase-gate that opens the next phase."
  {:evidence "round" :owner canvas.coordinator.lane.github/lane-github-merge :reads [on-merged!] :kind "guarantee" :source "judged"})

(Claim landing-closes-by-plan-push-main
  "record closes the workstream with the outcome record-phase's landing-outcome gives over the design the landing is attributed to — :between-phases while that plan has a phase after the one that landed, naming that design, :done otherwise — and appends its :merged before it closes, never after: the append is attempted once and is best-effort, so a failed one leaves no :merged and the close still happens, and nothing waits on it or retries it."
  {:evidence "round" :owner canvas.tasks.nido-land/nido-land :reads [record] :kind "guarantee" :source "judged"})

(Claim advance-opens-next-phase
  "advance! is the only operation that opens a phase: it refuses a workstream not closed :between-phases and blank evidence, and otherwise has record-workstream's open-phase!, the one writer of a :phase-gate, append a :phase-gate for the next phase of the design the close names and reopen the workstream."
  {:evidence "round" :owner canvas.coordinator.lane.work/lane-phase :reads [advance!] :kind "guarantee" :source "judged"})

(Claim advance-opens-next-phase-restore-refuses
  "restore! refuses a workstream closed :between-phases."
  {:evidence "round" :owner canvas.coordinator.work/coordinator-work :reads [restore!] :kind "guarantee" :source "judged"})

(Claim advance-opens-next-phase-findings-reclose
  "A findings round file! files on a workstream closed :between-phases keeps the design its close named on the round's tracker, and when resolve! resolves the round's last open item with no fix published since the round, it closes the workstream :between-phases under that design again; a fix published since closes it so when it lands."
  {:evidence "round" :owner canvas.coordinator.lane.work/lane-findings :reads [file! resolve!] :kind "guarantee" :source "judged"})

(Claim awaiting-gate-owed-by-person
  "lane-pipeline places a workstream closed :between-phases at :awaiting-gate, whose next action is a person's :assert-gate, and there is no :phase-landed position."
  {:evidence "round" :owner lane-pipeline :reads [of next-action] :kind "guarantee" :source "judged"})

(Claim trail-restarts-at-gate
  "A trail record appended before the newest :phase-gate or :findings entry does not stand. A workstream that has just opened a phase owes that phase's implementation again, and one reopened by a findings round, once the round's items resolve, is placed only by what was written since the round was filed — :published by its fix's own PR, and with no implementation since, owing :implement — so the route back to implementation that :phase-landed gave a reopened workstream survives its removal. That route is for a round on a workstream with no phase still to come: one whose round was filed between phases is closed :between-phases by resolve! before the fold can read it as owing implementation, so it reads :awaiting-gate."
  {:evidence "round" :owner lane-reentry :reads [lane-reentry] :kind "guarantee" :source "judged"})

(Claim awaiting-gate-on-the-board
  "board-bands carries an :awaiting-gate band holding every workstream closed :between-phases, whether or not it holds a live session."
  {:evidence "round" :owner canvas.coordinator.work/coordinator-work :reads [board-bands] :kind "guarantee" :source "judged"})

(Claim awaiting-gate-on-the-board-row-progress
  "Every row workstream-rows draws of a workstream whose standing design is phased carries its phase progress."
  {:evidence "round" :owner canvas.coordinator.view.workstreams/view-workstreams :reads [workstream-rows] :kind "guarantee" :source "judged"})

(Claim surfaces-show-progress
  "The dashboard shows a phased row's current phase out of its total and, while it awaits a gate, that gate's criterion, and offers asserting the gate, with a field for its evidence, on an :awaiting-gate row."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim surfaces-show-progress-in-the-tui
  "The TUI shows a phased row's current phase out of its total and, while it awaits a gate, that gate's criterion."
  {:evidence "round" :owner canvas.ui.surface/board-rows :reads [canvas.ui.surface/board-rows] :kind "guarantee" :source "judged"})

(Claim verdict-told-current-phase
  "The verdict prompt for a phased design names the current phase and whether it is the last, and asks that an :on-completion claim be judged as required on the last phase and excused before it."
  {:evidence "round" :owner review-verdict :reads [build-prompt] :kind "guarantee" :source "judged"})

(Claim plan-governed-by-its-close
  "current-design answers which design's plan governs a workstream, over its current generation's span: the one its :between-phases close names while it waits on a gate; once a gate opens, the one that :phase-gate cites, until a :design is appended after it; and the span's newest design when no gate or close applies — so a design written before the gate governs only if the gate cites it."
  {:evidence "round" :owner canvas.coordinator.record.generation/record-generation :reads [current-design] :kind "guarantee" :source "judged"})

(Claim plan-governed-by-its-close-standing
  "governing-design reads the design record-generation's current-design names."
  {:evidence "round" :owner canvas.coordinator.record.standing/record-standing :reads [governing-design] :kind "guarantee" :source "judged"})

(Claim plan-governed-by-its-close-no-design-while-waiting
  "The ledger refuses to append a :design to a workstream closed :between-phases, so no design is written while it waits on a gate."
  {:evidence "round" :owner canvas.coordinator.record.workstream/record-workstream :reads [append-entry!] :kind "guarantee" :source "judged"})

(Claim plan-governed-by-its-close-advance
  "advance! reads phase progress over the design record-generation's current-design names and no other, so the phase it opens is the phase every reader then reports as current."
  {:evidence "round" :owner canvas.coordinator.lane.work/lane-phase :reads [advance!] :kind "guarantee" :source "judged"})

(Claim plan-governed-by-its-close-rows
  "The rows workstream-rows draws read phase progress over the design record-generation's current-design names and no other."
  {:evidence "round" :owner canvas.coordinator.view.workstreams/view-workstreams :reads [workstream-rows] :kind "guarantee" :source "judged"})

(Claim plan-governed-by-its-close-facade-gate
  "The facade's gate and advance-phase! read phase progress over the design record-generation's current-design names and no other, so the gate a person is shown is the gate that opens."
  {:evidence "round" :owner canvas.coordinator.work/coordinator-work :reads [canvas.coordinator.work/gate advance-phase!] :kind "guarantee" :source "judged"})

(Claim plan-governed-by-its-close-verdict-prompt
  "build-prompt reads phase progress over the design record-generation's current-design names and no other."
  {:evidence "round" :owner review-verdict :reads [build-prompt] :kind "guarantee" :source "judged"})
