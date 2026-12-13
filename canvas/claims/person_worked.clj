(ns canvas.claims.person-worked
  "The claims the person-worked design (ws-20261105-4f661c) commits nido to, declared where they
   live on: a workstream is worked only while a person types in it, a restore needs a person,
   and clearing a breaker keeps a person's pause.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.control :refer [coordinator-control clear-breaker! resume-trigger!]]
            [canvas.coordinator.lane.restore :refer [lane-restore continuation]]
            [canvas.coordinator.record.session :refer [record-session person-prompt? prompted-sessions]]
            [canvas.ui.surface :refer [ui-views ui-tui]]))

(Claim delivered-prompts-are-no-persons
  "person-prompt? is false for a prompt whose text carries a nido send token ([nido-send …]) or a harness delivery wrapper (<cross-session-message, <agent-message, <task-notification, [Cross-session delivery notice]), and true for every other recorded prompt."
  {:evidence "round" :owner person-prompt? :reads [person-prompt?] :kind "guarantee" :source "judged"})

(Claim a-checkout-is-no-sessions
  "prompted-sessions attributes a prompt to the session whose home or real worktree is the deepest directory equal to or containing its cwd, and to no session when that directory is a registered project's own checkout or more than one session owns it."
  {:evidence "round" :owner prompted-sessions :reads [prompted-sessions] :kind "guarantee" :source "judged"})

(Claim restore-needs-a-person
  "continuation withdraws, naming :why :no-person, a failure whose origin is a person's (or absent) when no person-prompt? prompt was attributed to its session in the 24 hours before the failure; a person-origin failure with such a prompt is restored as before. When the prompt log cannot be read, continuation answers :unread — never withdrawn as :no-person."
  {:evidence "round" :owner continuation :reads [continuation] :kind "guarantee" :source "judged"})

(Claim restore-needs-a-person-unread-left-owed
  "When continuation answers :unread, restore-one! leaves the failure :not-restored, still owed, without stopping the restore of the cause's other failures."
  {:evidence "round" :owner lane-restore :reads [continuation lane-restore] :kind "guarantee" :source "judged"})

(Claim clear-keeps-a-pause
  "clear-breaker! clears a trigger's automatic trip and failure count and leaves :disabled-by-user? and its note as they were. A person's pause is lifted only by resume-trigger!, which the dashboard and the TUI call, or by bb nido:trigger:enable, the CLI's explicit resume, which is kept as it is."
  {:evidence "round" :owner coordinator-control :reads [clear-breaker! resume-trigger!] :kind "guarantee" :source "judged"})

(Claim a-pause-shows-its-resume
  "The dashboard's ops panel shows each open breaker's reason, offers clear only for a tripped one and resume only for a paused one."
  {:evidence "round" :owner canvas.ui.surface/ops-panel-fragment :reads [canvas.ui.surface/ops-panel-fragment] :kind "guarantee" :source "judged"})

(Claim a-pause-shows-its-resume-in-the-tui
  "The TUI's ops overlay offers the same two levers: its clear picker (c) lists only tripped triggers and its resume picker (r) only paused ones, each with its reason — for a pause, the note its person left."
  {:evidence "round" :owner ui-tui :reads [ui-tui] :kind "guarantee" :source "judged"})
