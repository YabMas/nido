(ns canvas.ui.person-key
  "Self-spec: `nido.ui.person-key` — the browser's half of the clutch's dashboard key."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.runtime :as runtime]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module ui-person-key
  "What a page is handed: an own page of the dashboard the person's key, which it sends with what
   acts; a guest page, a project's or a session's code the dashboard only shows, the one address it is
   shown at.

   HIDES the storage the key is kept in — the page's own, which a browser gives to one origin, where a
   cookie would go to every port of the host name — the script that sends it, the headers that have a
   browser hold a guest as a page of no origin, and how a guest's address is made and read."
  (Claim a-guest-reads-no-key
    "Whatever the dashboard answers from a guest's app, under its own names, a browser holds as a page of no origin: a session's app, the catalog's preview or fukan's explorer, it reads none of the storage the person's key is kept in. An app or a preview opened under its own host name is a page of that name's origin, whose storage is another."
    {:evidence "test" :reads [ui-person-key as-guest] :kind "guarantee" :source "judged"})
  (Claim a-guest-address-stands-for-one-app
    "A guest address cannot be guessed, tells nothing of the person's key, and stands for one app: one of a project's two explorers, one project's session app, or the catalog's preview. Under any other path its token stands for nothing. The guest shown there knows it and can hand it on, and it stands for that app until the dashboard's key changes or, where it has none, until the dashboard restarts."
    {:evidence "test" :reads [ui-person-key guest-address guest-asked] :kind "guarantee" :source "judged"})
  (Claim a-guest-address-is-in-no-referrer
    "Whatever the dashboard answers from a guest's app carries a referrer policy under which a browser tells no other site the guest's address. A guest that sends its address itself, or states another policy in its own page, is not held by this."
    {:evidence "test" :reads [ui-person-key as-guest] :kind "guarantee" :source "judged"})
  (Claim a-guest-page-asks-its-own-address-alone
    "Whatever the dashboard passes on from a guest's app carries a policy under which a browser lets its page connect, post a form and open a frame under the address that app was asked at and nowhere else: the guest's own, or the app's plain path where a person opened that; nowhere at all where that address cannot be told. It is a second fence: what a guest may reach is refused by each server it could ask."
    {:evidence "test" :reads [ui-person-key passed-on] :kind "guarantee" :source "judged"})
  (Claim a-guests-answer-is-held-up-to-a-limit
    "The dashboard holds no more than 32 MB of an answer of a guest's app, a session's app or fukan's explorer, and waits no longer than half a minute for its body: one that is larger or longer is given up and said to be, and never passed on in part."
    {:evidence "test" :reads [ui-person-key whole] :kind "guarantee" :source "judged"})
  (Operation whole
    "The body a guest's app answers with, read whole from its stream; throws, saying why, one it does not hold."
    {:signature [:=> [:catn [:in :any]] :any]})
  (Operation withheld? "Whether what was thrown is an answer not held. Pure."
    {:signature [:=> [:catn [:e :any]] :boolean]})
  (Operation guest-address
    "The address an own page shows a path at: under a guest's app one written in own pages alone, which the guest and a program that can ask the dashboard for a page also know; an own page's path itself."
    {:signature [:=> [:catn [:path :string]] :string]
     :delegates [runtime/ui-key]})
  (Operation guest-asked
    "A request as the one its guest address stands for, marked a guest's; as it is where it has none."
    {:signature [:=> [:catn [:req :map]] :map]
     :delegates [runtime/ui-key]})
  (Operation guest? "Whether a request came under a guest's address. Pure."
    {:signature [:=> [:catn [:req :map]] :boolean]})
  (Operation script "The script element a page of the dashboard sends the key with."
    {:signature [:=> [:catn] :any]})
  (Operation enter-page "The page that keeps the key its own address carries, then goes to the board."
    {:signature [:=> [:catn] :string]})
  (Operation as-guest
    "A response of a guest's app, held by the browser as a page of no origin; nil for nil. Pure."
    {:signature [:=> [:catn [:resp [:maybe :map]]] [:maybe :map]]})
  (Operation passed-on
    "What a guest's app answered to a request, as a guest's: a redirect within the app under the address
     the request came under, one out of it refused; nil for nil."
    {:signature [:=> [:catn [:req :map] [:resp [:maybe :map]]] [:maybe :map]]
     :delegates [as-guest guest-address guest?]})
  (Operation preflight
    "The answer to what a browser asks before a guest's POST, or nil for any other request. Pure."
    {:signature [:=> [:catn [:req :map]] [:maybe :map]]}))
