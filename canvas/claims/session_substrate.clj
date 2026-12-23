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
  "nido's session event hook — the hook command that appends to a session's event log, not the commit gate the launch baseline installs beside it — only records what the session reported and adds context — the supervisor briefing at session start, and where the session's services now are once they moved [chat-told-new-addresses] — always lets the session proceed, including when recording fails, and makes no decision about a session."
  {:evidence "round" :owner nido-session-hook :reads [canvas.tasks.nido-session-hook/hook* canvas.tasks.nido-session-hook/hook-cmd] :kind "guarantee" :source "judged"})

(Claim chat-told-new-addresses
  "A Claude chat that ran on while its session's runtime moved or restarted is told, with its next prompt, the addresses its services answer at now, once, as from nido and as replacing those it was given; it is told again when its conversation is cleared or compacted, or another is resumed in it, and not where a new process starts or resumes one, whose briefing names them already. Where PostgreSQL answers on another port than it did when the chat's process started — which is so whenever the chat runs on beside a move to another database [runtime-per-workstream], the old one still holding its port — it is told as well that its database tools are still connected to the old one, to change no data, and to have the person stop and resume the chat first. A Codex chat in a terminal runs no such hook and is told nothing: the ports it was given are kept closed for it [chat-keeps-its-ports], so it finds its connection refused, never another session's app — save where other sessions kept the runtime it left running, which still answers on them."
  {:evidence "test" :owner nido-session-hook :reads [nido-session-hook canvas.tasks.nido-session-hook/hook* canvas.tasks.nido-session-hook/addresses-note] :kind "guarantee" :source "judged"})
