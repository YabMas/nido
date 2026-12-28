(ns canvas.claims.hanging-turn
  "The claims the hanging-turn design commits nido to: a turn that has given its final answer ends,
   whatever its agent left running, and one that cannot be ended reads stuck rather than working.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.activity :refer [reading-activity]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.executor-claude :refer [executor-claude]]
            [canvas.core.turn :refer [core-turn]]
            [canvas.ui.surface :refer [ui-components-row ui-components-state]]))

(Claim claude-asks-about-left-running-work
  "Every run the Claude executor launches for a turn, its first and each one after it, hooks Stop; a one-shot call, whose command line call-argv builds, is no run of a turn. When the model ends a response in a run of a turn while a background task it started is still running, the hook blocks once per such task, naming it, and asks the model to stop it with TaskStop if the response was its final answer, or to end again to wait for it; a task still running when the model ends again over it is recorded as awaited in the run's directory and is not asked about again. Every run of a turn sets CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS to Claude's default."
  {:evidence "test" :owner executor-claude :reads [executor-claude] :kind "guarantee" :source "judged"})

(Claim a-settled-run-is-ended
  "A run whose executor has read it settled — at rest at a final answer, held by no task it awaits — for the runner's settle window is ended by the runner, whatever is written to its output meanwhile: its Attempt's Enclosure is ended — it and every descendant of it that Enclosure holds — and the outcome recorded is the one its output carries, so the conductor hears the turn's end as for any turn that ends; a descendant another Enclosure holds is that Enclosure's to end, and a run whose executor has no settled reading is never ended this way."
  {:evidence "test" :owner core-turn :reads [core-turn canvas.core.turn/parse-outcome] :kind "guarantee" :source "judged"})

(Claim a-run-that-will-not-end-reads-stuck
  "A run the runner ended — settled, past its deadline, or cancelled by the store — that is still alive after the runner's kill grace is reported with :record-stuck, once per run, and its outcome is still recorded when its process ends, a store-cancelled run's included, which clears it."
  {:evidence "test" :owner core-turn :reads [core-turn] :kind "guarantee" :source "judged"})

(Claim a-run-that-will-not-end-reads-stuck-activity
  "While a turn's current run is stuck, the core's activity on its workstream is :stuck, outranking working and deciding, or an open ask carrying the stuck run."
  {:evidence "test" :owner core-domain :reads [canvas.core.domain/activity canvas.core.domain/stuck? canvas.core.domain/stuck-attempt] :kind "guarantee" :source "judged"})

(Claim a-run-that-will-not-end-reads-stuck-surface
  "A workstream whose core activity is :stuck, or whose open ask carries a stuck run, reads as stuck and never live."
  {:evidence "test" :owner canvas.coordinator.reading.activity/of :reads [canvas.coordinator.reading.activity/of] :kind "guarantee" :source "judged"})

(Claim a-run-that-will-not-end-reads-stuck-board-row
  "A board row of a stuck workstream carries the stuck mark, titled that its process will not exit, beside the mark of the category the person is needed in when an ask is open — the raised hand for a question, the system-error octagon for a stopped conductor."
  {:evidence "test" :owner ui-components-row :reads [ui-components-row] :kind "guarantee" :source "judged"})
