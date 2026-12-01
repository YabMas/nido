(ns canvas.ui.chat-change
  "Self-spec: `nido.ui.chat-change` — a chat's unlanded change as the dashboard holds it, for any
   session a chat edits."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.session.chat :as chat]
            [canvas.coordinator.control :as control]
            [fukan.common.typing.malli]))

(Module ui-chat-change
  "The protocol by which an editing chat's change is shown, published or thrown away, kept per
   session so every chat that edits a worktree of its own runs the same one.

   HIDES, per session: the worktree lock that orders a send's acceptance, a close, a seal and a rejoin; the
   sealed revision a publish holds from its seal until the worktree is back on main; that a rejoin
   found the lock held and is owed to whoever releases it; which conflicted paths were last said in
   the conversation; and, across sessions, that a publish runs, so publishes run one at a time;
   that a turn's end rejoins; that the session's preview is refreshed and the bar redrawn once the
   change moves — at a turn's end, and at a publish's or a revert's end unless a turn runs; and how
   a landing's printed lines become the bar's step, its landing, or its refusal. A caller names the
   session, the conversation notes go to, and what to do when the change or the preview moved; the
   page around the bar is its own."
  (Operation guard
    "Run a function holding the session's worktree lock, waiting for it — what a send's acceptance
     and a ui chat's close run inside."
    {:signature [:=> [:catn [:desk :map] [:f :any]] :any]})
  (Operation after-turn!
    "After a turn on the session: bring the worktree onto main when a landing left it behind,
     refresh the session's preview, and tell the caller the change and the preview moved; a
     refresh that fails is noted in the conversation."
    {:signature [:=> [:catn [:desk :map]] :any]
     :delegates [chat/onto-main! chat/refresh! chat/note! chat/note-error!]})
  (Operation rejoin!
    "Bring the session's worktree onto main when neither a turn nor a publish runs — now, or when
     whoever holds the lock releases it."
    {:signature [:=> [:catn [:desk :map]] :any]
     :delegates [chat/onto-main! chat/note!]})
  (Operation publish!
    "Seal the change the bar showed as a revision and land it through the landing verb, unless a
     turn on the session or a publish of any session runs, or the change is another revision by
     then, and once it ends refresh the session's preview unless a turn runs; true when it started."
    {:signature [:=> [:catn [:desk :map] [:rev [:maybe :string]]] :any]
     :delegates [chat/seal! chat/publish! chat/onto-main! chat/refresh! chat/note! chat/note-error!]})
  (Operation revert!
    "Throw the session's unlanded change away, unless a turn or a publish runs, then refresh the
     session's preview unless a turn runs."
    {:signature [:=> [:catn [:desk :map]] :any]
     :delegates [chat/revert! chat/refresh! chat/note! chat/note-error!]})
  (Operation bar
    "What the session's change bar renders: its unlanded change, and how its last publish went."
    {:signature [:=> [:catn [:desk :map]] :map]
     :delegates [chat/pending chat/landing control/latest-landing]}))
