(ns canvas.claims.chat-place
  "The claims the chat-place design commits nido to: where the person is, as every dashboard chat's
   agent is told it, derived on the server when a message is sent.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.ui.place :refer [ui-place]]
            [canvas.ui.chat-host :refer [ui-chat-host]]
            [canvas.ui.side-chat :refer [ui-side-chat]]
            [canvas.ui.surface :refer [ui-view-state ui-views ui-server]]))

(Claim one-place-declaration
  "ui-place's table has exactly one entry for every surface a ViewState can name, saying what that surface's subject is or that it has none, and a place is read only through that table."
  {:evidence "round" :owner ui-place :reads [canvas.ui.place/place canvas.ui.place/page-place canvas.ui.place/Place] :kind "guarantee" :source "judged"})

(Claim place-is-derived-at-send
  "The place a side-chat message carries is derived on the server while the send is handled, from the location of the page the send came from as the request states it and from the work plane at that moment. That location, with the pane's writes to it, is the one thing held in the browser the place is read from; no posted signal and no value computed when the page was rendered enters it."
  {:evidence "round" :owner ui-side-chat :reads [canvas.ui.side-chat/handle! ui-side-chat] :kind "guarantee" :source "judged"})

(Claim workstream-subject-named
  "On the Workstreams surface with a workstream selected, the place names that workstream by project and id with its title and stage, the gate open on it with its question when one is, and the ledger entry open in its pane when one is."
  {:evidence "round" :owner ui-place :reads [ui-place] :kind "guarantee" :source "judged"})

(Claim deep-link-parses-to-selection
  "ViewState's parse reads a /workstreams/:project/:ws-id path as the Workstreams surface with that workstream selected, as it reads ?sel=, where both are of the form nido registers a project and mints a workstream id in, so a page reached by its deep link parses to the workstream it shows."
  {:evidence "round" :owner ui-view-state :reads [ui-view-state] :kind "guarantee" :source "judged"})

(Claim pane-position-in-location
  "Whenever the workstream pane's reading position changes — an entry opened or closed, a stage, a round fold, the history — the page's location is replaced with the URL of that position, so the location parses through ViewState to what the pane has open."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim host-refs-read-the-request
  "A host computes a sent message's references by calling its :refs function with the send request, its parsed body attached, so a caller can read what the request itself states as well as what the client posted."
  {:evidence "round" :owner ui-chat-host :reads [ui-chat-host] :kind "guarantee" :source "judged"})

(Claim place-never-silent
  "Every message the side chat sends carries a place reference, an unknown place's included."
  {:evidence "round" :owner canvas.ui.side-chat/handle! :reads [canvas.ui.side-chat/handle!] :kind "guarantee" :source "judged"})

(Claim place-never-silent-reference
  "A place is either known — a page, with its subject or none — or unknown, when the request states no location that can be read into a path and query, and an unknown place's reference says the place is unknown, worded apart from a known page with no subject."
  {:evidence "round" :owner ui-place :reads [canvas.ui.place/page-place canvas.ui.place/references canvas.ui.place/Place] :kind "guarantee" :source "judged"})

(Claim operator-resolves-from-place
  "The operator is told that each message's <nido-context> block names the page and the subject open on it, that 'this', 'here' and 'the open one' mean that subject, and that when the block names no subject, or one that does not fit what was asked, it says what it cannot resolve instead of choosing one."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})

(Claim place-is-the-one-reading
  "ui-place is the dashboard's one reading of where the person is for a chat: a chat that tells its agent, or chooses its conversation or its roles by, where the person is reads it from ui-place — the page, the one project it shows where its path names none, and the subject open on it — and no other module derives any of them for a chat."
  {:evidence "round" :owner ui-place :reads [ui-place] :kind "guarantee" :source "judged"})
