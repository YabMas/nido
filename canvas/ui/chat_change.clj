(ns canvas.ui.chat-change
  "Self-spec: `nido.ui.chat-change` — a chat's unlanded change as the dashboard holds it, for any
   session a chat edits."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.session.chat :as chat]
            [canvas.session.preview :as preview]
            [canvas.coordinator.control :as control]
            [canvas.coordinator.control.release :as control-release]
            [canvas.vocab.claim :refer [Claim]]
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
   a landing's printed lines become the bar's step, and how the session's newest kept output is
   read, at each read of the bar, into how its last landing run went — each refusal block a verb
   prints read whole, headline, detail and way-out; when a publish's note is owed because its
   publisher ended first; and how the outcome is worded for the conversation's agent. A caller
   names the
   session, the conversation notes go to, and what to do when the change or the preview moved; the
   page around the bar is its own."
  (Operation guard
    "Run a function holding the session's worktree lock, waiting for it — what a send's acceptance
     and a ui chat's close run inside."
    {:signature [:=> [:catn [:desk :map] [:f :any]] :any]})
  (Operation ensure-preview!
    "Start the session's preview, under the worktree lock, where it is only stopped and no turn runs."
    {:signature [:=> [:catn [:desk :map]] :any]
     :delegates [preview/standing preview/ensure! preview/waiting? chat/note! chat/note-error! chat/transcript]})
  (Operation after-turn!
    "After a turn on the session: bring the worktree onto main when a landing left it behind,
     refresh the session's preview, and tell the caller the change and the preview moved; a
     refresh that fails is noted in the conversation."
    {:signature [:=> [:catn [:desk :map]] :any]
     :delegates [chat/onto-main! preview/refresh! chat/note! chat/note-error!]})
  (Operation rejoin!
    "Bring the session's worktree onto main when neither a turn nor a publish runs — now, or when
     whoever holds the lock releases it — and write the note owed for a publish whose publisher
     ended before its landing did. The chat is then watched while it is open in this dashboard: a
     landing that ends later is told within seconds, not at the next open."
    {:signature [:=> [:catn [:desk :map]] :any]
     :delegates [chat/onto-main! chat/note! chat/latest-output chat/transcript]})
  (Operation publish!
    "Seal the change the bar showed as a revision and land it through the landing verb, unless a
     turn on the session or a publish of any session runs, or the change is another revision by
     then, and once it ends refresh the session's preview unless a turn runs; true when it started."
    {:signature [:=> [:catn [:desk :map] [:rev [:maybe :string]]] :any]
     :delegates [chat/seal! chat/publish! chat/onto-main! preview/refresh! chat/note! chat/note-error!]})
  (Operation revert!
    "Throw the session's unlanded change away, unless a turn or a publish runs, then refresh the
     session's preview unless a turn runs."
    {:signature [:=> [:catn [:desk :map]] :any]
     :delegates [chat/revert! preview/refresh! chat/note! chat/note-error!]})
  (Operation bar
    "What the session's change bar renders: its unlanded change, and how its last landing run went —
     its `:outcome`, read at this read from the session's newest kept output: the output's path,
     the exit code once one is recorded (none while the publish is unended), the commit of any
     push, and every refusal block in the order printed."
    {:signature [:=> [:catn [:desk :map]]
                 [:map [:publishing [:map [:outcome {:optional true}
                                           [:map [:log :string] [:exit {:optional true} :int]
                                            [:pushed {:optional true} :string]
                                            [:upgrade {:optional true}
                                             [:map {:closed true} [:words :string] [:log :string]]]
                                            [:blocks [:vector [:vector :string]]]]]]]]]
     :delegates [chat/pending chat/landing control/latest-landing chat/latest-output control-release/landing-upgrade]}
    (Claim published-says-an-upgrade-that-did-not-complete
      "Where the session's last landing run took a push to main and has ended, bar's `:outcome` carries under `:upgrade` what control-release's landing-upgrade answers for that commit at this read: the words the upgrade printed and where its output is kept, when the services were not put onto the landing. It carries none while no upgrade for it has ended, and none once one has put them there."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation outcome-refs
    "How the session's last landing run went, read from its newest kept output as `bar` reads its
     `:outcome`, and worded as the references a send carries to the conversation's agent; empty
     when the session has no kept output."
    {:signature [:=> [:catn [:desk :map]] [:vector :map]]
     :delegates [chat/latest-output control-release/landing-upgrade]}))
