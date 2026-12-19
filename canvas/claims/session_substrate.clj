(ns canvas.claims.session-substrate
  "The claims the session-substrate design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.agent :refer [coordinator-agent launch!]]
            [canvas.coordinator.record.session :refer [record-session]]
            [canvas.coordinator.record.session-events :refer [record-session-events]]
            [canvas.tasks.nido-session-hook :refer [nido-session-hook]]
            [canvas.boot.attention :refer [boot-attention]]
            [canvas.session.briefing :refer [session-launcher]]))

(Claim one-shot-calls-stay-calls
  "A one-shot agent call is an agent process that code in nido.review — the review reviewers, warden, fixer and amender, the design-verdict judge among them — or the board-title generator in nido.coordinator.lane.titles starts through launch! and waits on for a value its caller consumes. It runs as that process, never as a session dispatched to the substrate; only the loop that started it may continue it — a review run's fixer is launched afresh for each repair round, told that round's claims — and conduct never drives it. Its adapter starts it loading none of a session's local settings, so neither nido's session event hook nor the supervisor briefing reaches it, whatever directory it runs in."
  {:evidence "round" :owner coordinator-agent :reads [launch! coordinator-agent] :kind "guarantee" :source "judged"})

(Claim hooks-record-never-decide
  "nido's session event hook — the hook command that appends to a session's event log, not the commit gate the launch baseline installs beside it — only records what the session reported and adds the supervisor briefing as context at session start, always lets the session proceed, including when recording fails, and makes no decision about a session."
  {:evidence "round" :owner nido-session-hook :reads [canvas.tasks.nido-session-hook/hook* canvas.tasks.nido-session-hook/hook-cmd] :kind "guarantee" :source "judged"})
