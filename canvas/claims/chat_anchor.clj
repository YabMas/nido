(ns canvas.claims.chat-anchor
  "The claims the chat-anchor design commits nido to: a side chat belongs to the place it was
   started from unless the person unlinks it, and the panel shows the chats visible where the
   person is.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.chat :refer [session-chat]]
            [canvas.ui.place :refer [ui-place]]
            [canvas.ui.side-chat :refer [ui-side-chat AnchorEntry]]
            [canvas.ui.surface :refer [ui-views ui-components-chat ui-components-row]]))

(Claim anchor-log-is-the-record
  "Where a side chat belongs is read only by folding its anchor log, which is appended to and never rewritten: its first entry is where it was started and never changes, its last says where it is now. The log is kept apart from the transcript, so a restart or a reset of the conversation leaves it whole."
  {:evidence "test" :owner ui-side-chat :reads [ui-side-chat AnchorEntry] :kind "guarantee" :source "judged"})

(Claim anchor-store-is-parsed-once
  "A stored chat becomes a trusted anchor log only through ui-side-chat's one parse, which admits it when every entry is an AnchorEntry and the log is legal — started first and only first, nothing after closed — and otherwise refuses it naming the chat and why; a refused chat is shown in no panel and its stored record is never rewritten. An append that fails to persist fails the action that asked for it and leaves the stored log as it was."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat AnchorEntry] :kind "guarantee" :source "judged"})

(Claim pinned-by-default
  "A side chat's log begins with a started entry naming the anchor of the place it was begun from — by New chat, or by a first message written where no chat was visible — so a new chat is pinned there; one begun from an unknown place names no anchor and follows the person. An Explorer is the exception: whichever of a project's Structure pages it is begun from, its started entry names that project's Explore tab."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat AnchorEntry] :kind "guarantee" :source "judged"})

(Claim anchor-is-the-places-subject
  "A place's anchor is its workstream by project and id when it has one open, else its page's path without the query, with the one project the page shows where ui-place says it shows one, and is read from ui-place's place alone: a chat pinned to a workstream is visible wherever that workstream is the place's subject, and the entry or gate open on it is no part of the anchor."
  {:evidence "test" :owner ui-side-chat :reads [canvas.ui.side-chat/panel canvas.ui.side-chat/handle!] :kind "guarantee" :source "judged"})

(Claim visible-at-a-place
  "The chats a panel shows at a place are exactly those whose last anchor entry pins them to that place's anchor and those that follow the person, a closed chat nowhere; each is its own conversation, so a turn in one never appears in another's transcript."
  {:evidence "round" :owner ui-side-chat :reads [canvas.ui.side-chat/panel AnchorEntry] :kind "guarantee" :source "judged"})

(Claim a-chat-outlives-its-panel
  "A side chat's turn runs to its end whether or not a panel showing it is open, so a chat left mid-turn holds the reply when its place is next shown."
  {:evidence "round" :owner session-chat :reads [canvas.session.chat/send! canvas.session.chat/transcript] :kind "guarantee" :source "judged"})

(Claim panel-follows-the-location
  "A page draws its panel with the chats visible at its own location's place, and every later change of the location — by the pane, by any other script, or by a step back or forward — is followed by the panel showing the chats visible at the new location's place as the server reads it from the request, the same set a page drawn at that location would show."
  {:evidence "round" :owner ui-side-chat :reads [canvas.ui.side-chat/panel canvas.ui.side-chat/handle!] :kind "guarantee" :source "judged"})

(Claim message-names-its-anchor
  "Every message a side chat sends carries, beside the place of its send request, the chat's anchor at the moment of the send: pinned to a named anchor, or following the person."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})

(Claim accordion-of-chats
  "The panel lists the chats visible at a place as full-width rows stacked one under another, those that follow the person first, then those pinned there, each newest first; exactly one is open — the one the person last had open — showing its transcript and composer beneath its row, and each row carries its mark and a pin control drawn in the panel's icon form: a pin on a pinned chat, which unlinks it, and a struck pin on one that follows, which pins it to the place its request is sent from, or is refused where that place is unknown. An Explorer's row has no pin control, since it is neither moved nor unlinked. With none visible, the panel offers a composer whose first message starts a chat, as [pinned-by-default] says."
  {:evidence "round" :owner canvas.ui.side-chat/panel :reads [canvas.ui.side-chat/panel] :kind "guarantee" :source "judged"})

(Claim away-mark-on-the-board
  "unseen names a workstream exactly when a chat pinned to it ended a turn, or began waiting on a permission, after the person last had it open; a chat is had open while the panel is expanded on it as its open row with its stream live, which the panel tells ui-side-chat when it expands or collapses onto its open chat, and ui-side-chat records when each turn ended and each permission request began."
  {:evidence "round" :owner ui-side-chat :reads [canvas.ui.side-chat/unseen canvas.ui.side-chat/open?] :kind "guarantee" :source "judged"})

(Claim away-mark-on-the-board-row
  "Every row listing a workstream, on the board and on Needs you, shows the away mark when ui-side-chat's unseen names that workstream, and only then."
  {:evidence "round" :owner ui-components-row :reads [ui-components-row] :kind "guarantee" :source "judged"})

(Claim side-chat-denied-the-named-push-and-land-forms
  "session-chat starts every conversation, whatever its permission mode, denied the command forms its deny list names — pushes by `jj git push`, `git push` and `command git push`, moving main by `jj bookmark set main` or `jj bookmark move main`, `bb nido:land`, and `bb nido:land:record` or `nido land:record` — so no turn of a side chat runs one of those forms. It claims nothing against a push or a landing written another way."
  {:evidence "round" :owner session-chat :reads [canvas.session.chat/send! canvas.session.chat/started?] :kind "guarantee" :source "judged"})
