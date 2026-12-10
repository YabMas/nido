(ns canvas.claims.chat-roles
  "The claims the chat-roles design commits nido to: a side chat is an operator or a UI specialist,
   chosen when it starts; a UI specialist edits a worktree of its own, shows its change in a
   preview, and lands it only when the person publishes it.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.chat :refer [session-chat session-preview]]
            [canvas.ui.catalog-chat :refer [ui-catalog-chat]]
            [canvas.ui.chat-change :refer [ui-chat-change]]
            [canvas.ui.side-chat :refer [ui-side-chat AnchorEntry]]
            [canvas.ui.surface :refer [ui-components-chat]]))

(Claim role-fixed-at-start
  "A side chat's role is operator or ui, chosen by the person when the chat starts — by New chat, or by the first message written in the empty panel — and written in its started AnchorEntry; a started entry that names no role is an operator. No later entry names a role, so a chat's role never changes."
  {:about [AnchorEntry ui-side-chat] :evidence "round" :reads [AnchorEntry ui-side-chat] :kind "guarantee" :source "judged"})

(Claim role-decides-the-agent
  "A side chat's role alone decides its conversation: an operator is told the operator's instructions and runs in the nido operator session's home; a ui chat is told the UI specialist's instructions — change nido's dashboard code in its worktree, following the UI principles — and runs, with no :dir, in its own session's worktree. Every side chat of either role is a session-chat conversation, started under session-chat's one deny list."
  {:about [ui-side-chat session-chat] :evidence "round" :reads [ui-side-chat session-chat] :kind "guarantee" :source "judged"})

(Claim ui-chat-owns-its-worktree
  "A ui chat's session is named from its chat id alone, so no two ui chats share a session or a worktree; operator chats keep sharing the nido operator session as today, each a conversation of its own, and none runs in a worktree."
  {:about [ui-side-chat] :evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})

(Claim one-publish-protocol
  "ui-chat-change holds, per session, the protocol by which an editing chat's change is shown, published or thrown away — the worktree lock, the sealed revision, the owed rejoin, the preview refresh after a turn and the bar's value — and ui-catalog-chat and every ui side chat show, publish, rejoin and throw away a change only through it."
  {:about [ui-chat-change ui-catalog-chat ui-side-chat] :evidence "round" :reads [ui-chat-change ui-catalog-chat ui-side-chat] :kind "guarantee" :source "judged"})

(Claim ui-chat-previews-at-its-place
  "When a ui chat's turn ends its session's preview is refreshed, and its open row offers the page its latest message was sent from as that preview serves it, opened in a tab of its own at the preview's loopback URL; the dashboard the person browses serves no code of the session's until a Publish lands it."
  {:about [ui-side-chat session-preview] :evidence "round" :reads [ui-side-chat session-preview] :kind "guarantee" :source "judged"})

(Claim preview-hosts-no-chat
  "A dashboard serving a preview of a session's code renders no side chat panel and answers no request under /_chat, so no side chat's conversation is driven from a preview process."
  {:about [ui-side-chat] :evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})

(Claim ui-chat-bar-acts-on-its-own
  "A ui chat's open row shows the change bar of its own session — its unlanded change, with Publish and Cancel — and both act on that session alone; neither starts while that chat's turn runs, and Publish does not start while a publish ui-chat-change started for any session runs, so no two of them set and push main at once. An operator chat shows no change bar."
  {:about [ui-side-chat ui-chat-change ui-components-chat] :evidence "round" :reads [ui-side-chat ui-chat-change ui-components-chat] :kind "guarantee" :source "judged"})

(Claim ui-chat-closes-clean
  "Closing a ui chat is decided inside ui-chat-change's guard for its session, so no send is accepted while it is decided, and is refused while its session holds an unlanded change or a publish runs, or when session-chat's reset! refuses to end its conversation because a turn runs or a send has not begun its turn; a close that is taken has ended that conversation, stops its session's preview through session-preview's stop! and destroys its session, worktree included."
  {:about [ui-side-chat ui-chat-change session-chat session-preview] :evidence "round" :reads [ui-side-chat ui-chat-change session-chat session-preview] :kind "guarantee" :source "judged"})

(Claim drain-strip-acceptance
  "From a ui chat whose latest message was sent from a drain's overview, a turn that removes the overview's status strip — its stage progress row and its 'Next move' line — ends with the chat's preview link opening that drain's overview as the preview draws it, without the strip, while the dashboard the person browses still draws it; once a Publish lands the change, the dashboard's own drain overview is drawn without it."
  {:about [ui-side-chat session-preview] :evidence "round" :reads [ui-side-chat session-preview] :kind "guarantee" :source "judged"})

(Claim chat-block-offers-roles
  "The chat block shows each listed chat's role on its row and offers the role as a choice wherever a chat starts — New chat and the empty panel's composer — through the house controls; what a role does is decided outside it."
  {:about [ui-components-chat] :evidence "round" :owner ui-components-chat :reads [ui-components-chat] :kind "guarantee" :source "judged"})
