(ns canvas.claims.ui-specialist-mothership
  "The claims the ui-specialist-mothership design commits nido to: a side chat's UI specialist role
   is offered and started only in the clutch that lands nido — the mothership, or the legacy home
   on a machine not yet adopted — and the roles a place offers are the roles it starts.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.clutch :refer [current]]
            [canvas.ui.side-chat :refer [ui-side-chat panel handle!]]))

(Claim ui-offered-only-where-nido-lands
  "The roles the side-chat panel offers at a place include UI specialist only when the clutch the dashboard serves lands nido: clutch/current answers a clutch whose :mothership? is true, or the legacy home. Where it answers any other clutch, or refuses, the panel offers no UI specialist — beside New chat or in the empty panel's composer. Operator is offered everywhere, and Explorer exactly where a place shows one project, in every clutch."
  {:about [ui-side-chat panel current] :evidence "round" :reads [ui-side-chat panel current] :kind "guarantee" :source "judged"})

(Claim a-start-takes-only-an-offered-role
  "Every start reads its role one way, on New chat (/_chat/new) and on the empty panel's first message (/_chat/new/send) alike: ?role= when the request carries it, else the posted choice, else none, which is the operator. A request the start paths already turn away — a first message with neither words nor staged images, or a body the panel's decoder refuses — starts nothing, as today. Any other start appends a started entry in its role exactly when the role is among those the panel offers at the anchor it starts at, and starts nothing otherwise. So UI specialist starts where nido lands, Operator (or no role) starts in every clutch, and Explorer starts where a place shows one project. A role=ui posted where UI specialist is not offered, or an Explorer where no one project is shown, starts nothing."
  {:about [ui-side-chat handle!] :evidence "round" :reads [ui-side-chat handle!] :kind "guarantee" :source "judged"})

(Claim refused-start-redraws-and-logs
  "A start refused because its role is not offered answers as a refused start does today, with the panel redrawn for the place the request names and no chat added, and writes one line to the dashboard's error log naming the role refused and the clutch it was refused in."
  {:about [ui-side-chat handle!] :evidence "round" :reads [ui-side-chat handle!] :kind "guarantee" :source "judged"})

(Claim started-ui-chats-unchanged
  "Whether UI specialist is offered decides only whether one starts: a UI specialist chat whose started entry already names :ui is listed, sent to, published from and closed as before, whichever clutch the dashboard serves."
  {:about [ui-side-chat] :evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})
