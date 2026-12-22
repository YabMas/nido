(ns canvas.claims.headless-launch
  "The claims the headless-launch design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.agent :refer [coordinator-agent launch! parse-budget-ms]]
            [canvas.core.executor-claude :refer [executor-claude]]))

(Claim headless-agents-run-in-the-foreground
  "Every claude one-shot call that executor-claude builds the command line for runs with CLAUDE_CODE_DISABLE_BACKGROUND_TASKS=1 and CLAUDE_CODE_DISABLE_CRON=1 in its environment whatever the caller passes, and with --disallowedTools ScheduleWakeup on its command, so its agent is offered no run_in_background parameter, no Cron tool and no ScheduleWakeup."
  {:evidence "round" :owner executor-claude :reads [executor-claude] :kind "guarantee" :source "judged"})

(Claim budget-is-the-only-clock
  "Every claude one-shot call whose command line executor-claude builds runs with CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS=0, so claude sets no ceiling of its own on waiting for work its agent is still running."
  {:evidence "round" :owner canvas.core.executor-claude/call-argv :reads [canvas.core.executor-claude/call-argv] :kind "guarantee" :source "judged"})

(Claim budget-is-the-only-clock-budget-only-limit
  "Two clocks alone end a claude one-shot call coordinator-agent's launch! runs: the budget it runs under and, where its caller sets one, a limit on how long it may stay silent. Apart from them the process ends by itself, or because the work it does was cancelled."
  {:evidence "round" :owner executor-claude :reads [canvas.core.executor-claude/call-argv executor-claude] :kind "guarantee" :source "judged"})

(Claim interactive-sessions-keep-claudes-defaults
  "A session a person drives never passes through launch! and is started with none of the headless settings."
  {:evidence "round" :owner coordinator-agent :reads [launch! coordinator-agent] :kind "guarantee" :source "judged"})
