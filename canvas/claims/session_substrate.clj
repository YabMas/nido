(ns canvas.claims.session-substrate
  "The claims the session-substrate design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.agent :refer [launch!]]
            [canvas.coordinator.record.session :refer [record-session]]
            [canvas.coordinator.record.session-events :refer [record-session-events]]
            [canvas.tasks.nido-session-hook :refer [nido-session-hook]]
            [canvas.boot.attention :refer [boot-attention]]
            [canvas.session.briefing :refer [session-launcher]]))

(Claim one-shot-calls-stay-calls
  "A one-shot agent call is an agent process that code in nido.review — the review reviewers, warden, fixer and amender, the design-verdict judge among them — or the board-title generator in nido.coordinator.lane.titles starts through launch! and waits on for a value its caller consumes. It runs as that process, never as a session dispatched to the substrate; only the loop that started it may continue it, as a review run resumes its fixer across its repair rounds, and conduct never drives it. Its adapter starts it loading none of a session's local settings, so neither nido's session event hook nor the supervisor briefing reaches it, whatever directory it runs in."
  {:about [launch!] :evidence "round" :owner launch! :reads [launch!] :kind "guarantee" :source "judged"})

(Claim hooks-record-never-decide
  "nido's session event hooks — the hook command that appends to a session's event log, not the commit gate the launch baseline installs beside them — only record what the session reported, add the supervisor briefing as context at session start, and always let the session proceed, including when recording fails; they make no decision about a session."
  {:about [nido-session-hook record-session-events] :evidence "round" :reads [nido-session-hook record-session-events] :kind "guarantee" :source "judged"})
