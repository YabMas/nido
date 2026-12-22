(ns canvas.claims.side-chat
  "The claims the side-chat design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.chat :refer [session-chat]]
            [canvas.ui.chat-host :refer [ui-chat-host]]
            [canvas.ui.side-chat :refer [ui-side-chat]]
            [canvas.ui.catalog-chat :refer [ui-catalog-chat]]
            [canvas.ui.surface :refer [ui-catalog ui-components-chat ui-server ui-views]]))

(Claim one-toggle-rides-the-edge
  "A side panel is opened and closed by one toggle, the first thing in its bar at the panel's top-left; closed, the panel shows that toggle and nothing else, so the toggle sits at the panel's left edge open or closed and moves with it."
  {:evidence "round" :owner canvas.ui.side-chat/panel :reads [canvas.ui.side-chat/panel] :kind "guarantee" :source "judged"})

(Claim one-toggle-rides-the-edge-no-other-control
  "No on-page control other than the side panel's toggle opens or closes it, save the Explore tab's start, which opens it on the Explorer it starts."
  {:evidence "round" :owner ui-side-chat :reads [canvas.ui.side-chat/panel ui-side-chat] :kind "guarantee" :source "judged"})

(Claim one-way-to-serve-a-panel
  "Keeping a chat panel live — its stream, a send, a stop, a permission answer — is ui-chat-host's alone: the catalog's chat and the dashboard's chat each name a host for their conversation and answer none of those four themselves."
  {:evidence "round" :owner ui-chat-host :reads [ui-chat-host canvas.ui.chat-host/host canvas.ui.chat-host/handle!] :kind "guarantee" :source "judged"})

(Claim chat-on-every-shell-page
  "Every page ui-server draws through the shell with the dashboard's context, other than the component catalog — Needs, Workstreams with or without a workstream selected, Operations and its subpages, Development, and the Domain, Functionality and Structure slices — carries the dashboard chat's side panel, which ui-server puts into that context; the catalog carries its own chat and not the dashboard's."
  {:evidence "round" :owner ui-server :reads [ui-server canvas.ui.surface/handle-request] :kind "guarantee" :source "judged"})

(Claim message-names-its-page
  "Every message the dashboard chat sends carries a reference the agent reads with it, saying which page it was sent from by title and path, or, where the request did not say, that the page is unknown."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})

(Claim open-follows-the-person
  "Whether the dashboard chat is open is written to a cookie whenever it changes, and open? reads that cookie for the next page the server renders, so the panel is already open or closed as the person left it when the page loads."
  {:evidence "round" :owner ui-side-chat :reads [canvas.ui.side-chat/handle! canvas.ui.side-chat/open? canvas.ui.side-chat/panel] :kind "guarantee" :source "judged"})

(Claim operator-not-editor
  "The dashboard chat's agent is told it operates nido through nido's own bb verbs: it reads freely, takes an action that changes something when the person asked for that action, proposes one of its own and waits rather than taking it, and does not edit nido's code."
  {:evidence "round" :owner ui-side-chat :reads [ui-side-chat canvas.ui.side-chat/write-operator!] :kind "guarantee" :source "judged"})

(Claim operator-not-editor-denied-the-named-push-and-land-forms
  "Every chat session-chat runs is denied the push and landing command forms session-chat's common deny list names; the claim covers those forms and no other way of writing a push or a landing."
  {:evidence "round" :owner session-chat :reads [session-chat] :kind "guarantee" :source "judged"})

(Claim one-design-conversation
  "The catalog chat talks to one conversation, in nido's catalog-design session, whose agent is told to edit nido's dashboard code and that a finished turn refreshes the preview it is looking at."
  {:evidence "round" :owner ui-catalog-chat :reads [ui-catalog-chat canvas.ui.catalog-chat/handle!] :kind "guarantee" :source "judged"})
