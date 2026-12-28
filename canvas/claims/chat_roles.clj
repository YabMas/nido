(ns canvas.claims.chat-roles
  "The claims the chat-roles design commits nido to: a side chat is an operator or a UI specialist,
   chosen when it starts; a UI specialist edits a worktree of its own, shows its change in a
   preview, and lands it only when the person publishes it.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.chat :refer [session-chat]]
            [canvas.session.preview :refer [session-preview]]
            [canvas.ui.catalog-chat :refer [ui-catalog-chat]]
            [canvas.ui.chat-change :refer [ui-chat-change]]
            [canvas.ui.side-chat :refer [ui-side-chat AnchorEntry]]
            [canvas.ui.surface :refer [ui-components-chat]]))

(Claim role-fixed-at-start
  "A side chat's role is operator, ui or explorer, asked for when the chat starts — by New chat, by the first message written in the empty panel, or by the Explore tab's start — and written in its started AnchorEntry; a started entry that names no role is an operator. No later entry names a role, so a chat's role never changes."
  {:evidence "round" :owner ui-side-chat :reads [AnchorEntry ui-side-chat] :kind "guarantee" :source "judged"})

(Claim role-decides-the-agent
  "A side chat's role alone decides what its agent is told and where it runs: an operator is told the operator's instructions and runs in the clutch's operator directory, in no session; a ui chat is told the UI specialist's instructions — change nido's dashboard code in its worktree, following the UI principles — and runs in its own session's worktree; an Explorer is told the Explore guideline and runs in a read-only copy of its project's main made for it alone. Every side chat of any role is a session-chat conversation under session-chat's one deny list, which an Explorer's own denials add to."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat canvas.ui.side-chat/write-operator!] :kind "guarantee" :source "judged"})

(Claim ui-chat-owns-its-worktree
  "A ui chat's session is named from its chat id alone, so no two ui chats share a session or a worktree; an operator chat has no session and runs in no worktree: every one runs in the clutch's one operator directory, each a conversation of its own."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})

(Claim one-publish-protocol
  "ui-chat-change holds, per session, the protocol by which an editing chat's change is shown, published or thrown away — the worktree lock, the sealed revision, the owed rejoin, the preview refresh after a turn and the bar's value — and it is the one way ui-catalog-chat and every ui side chat show, publish, rejoin and throw away a change."
  {:evidence "round" :owner ui-chat-change :reads [ui-chat-change canvas.ui.chat-change/guard canvas.ui.chat-change/after-turn! canvas.ui.chat-change/rejoin! canvas.ui.chat-change/publish! canvas.ui.chat-change/revert! canvas.ui.chat-change/bar] :kind "guarantee" :source "judged"})

(Claim ui-chat-previews-at-its-place
  "When a ui chat's turn ends its session's preview is refreshed, unless the session has ended; a refresh that fails, or waits for memory, is said in the conversation. Until its close is taken, its open row offers the page its latest message naming one was sent from, as that preview serves it, opened in a tab of its own at the preview's own URL. So the dashboard the person browses serves none of the session's code until a Publish lands it."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat canvas.ui.side-chat/panel] :kind "guarantee" :source "judged"})

(Claim preview-hosts-no-chat
  "A dashboard serving a preview of a session's code renders no side chat panel and answers no request under /_chat, so no side chat's conversation is driven from a preview process."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})

(Claim ui-chat-bar-acts-on-its-own
  "A ui chat's open row shows the change bar of its own session — its unlanded change, with Publish and Cancel — and both act on that session alone; an operator chat shows no change bar."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat canvas.ui.side-chat/panel] :kind "guarantee" :source "judged"})

(Claim ui-chat-bar-acts-on-its-own-one-publish-at-a-time
  "ui-chat-change starts neither a publish nor a revert of a session's change while that session's chat turn runs, and starts no publish while a publish it started for any session runs, so no two of them set and push main at once."
  {:evidence "round" :owner ui-chat-change :reads [canvas.ui.chat-change/guard canvas.ui.chat-change/publish! canvas.ui.chat-change/revert!] :kind "guarantee" :source "judged"})

(Claim ui-chat-closes-clean
  "A ui chat's close is decided inside ui-chat-change's guard for its session, so no send is accepted while it is decided, and is refused while its session holds an unlanded change, its worktree stands and cannot be read, or a publish of it runs, or when session-chat's reset! refuses to end its conversation because a turn runs or a send has not begun its turn; a close that is taken has ended that conversation, stops its session's preview through session-preview's stop!, which the destroy does again where that failed, and destroys its session, worktree included, and the chat is closed only once that is done. Until then it is shown and accepts no send, publish, revert or preview. A close taken again after a destroy that left the worktree partly removed looks for no change: what is missing is no edit. A dashboard that ends before the destroy does forgets the close: the chat is then open as before, unless its worktree is partly removed, and is closed again to go on."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat canvas.ui.side-chat/handle!] :kind "guarantee" :source "judged"})

(Claim ui-chat-says-a-refused-destroy
  "Where the destroy of a ui chat's session, its close taken, is refused or fails, the chat stays open and says in its conversation why, with the refusal's own way out and the command that destroys the session. While that destroy left the worktree partly removed, the chat accepts no send, publish, revert or preview and shows no change, and closing it again goes on with the destroy. A destroy that has not ended within a fixed bound is said there the same way, with the command, and the chat may then be closed again; it goes on accepting nothing until a destroy ends, a late one that succeeds still closes the chat, and one whose close was superseded reports no failure. All of this is said by the dashboard that took the close: one that ends before the destroy does says nothing, and the next one finds the chat open."
  {:evidence "test" :owner ui-side-chat :reads [ui-side-chat canvas.ui.side-chat/handle!] :kind "guarantee" :source "judged"})

(Claim chat-block-offers-roles
  "The chat block shows each listed chat's role on its row and offers the roles it is given as one choice, beside New chat, through the house controls; the empty panel draws no choice of its own, and its first message starts a chat in the role chosen there. What a role does is decided outside the block."
  {:evidence "round" :owner ui-components-chat :reads [ui-components-chat] :kind "guarantee" :source "judged"})
