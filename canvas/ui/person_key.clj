(ns canvas.ui.person-key
  "Self-spec: `nido.ui.person-key` — the browser's half of the clutch's dashboard key."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.runtime :as runtime]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module ui-person-key
  "How a page of the dashboard holds the key the person was handed and sends it with what acts.

   HIDES the storage the key is kept in — the page's own, which a browser gives to one origin, where a
   cookie would go to every port of the host name — the script that sends it, and the headers that
   have a browser hold a page a session's code wrote as an origin of its own, and how the address
   such a page is framed at is made and read."
  (Claim a-framed-page-reads-no-key
    "A page the dashboard forwards from a session's app or preview, or from fukan's explorer, is answered so that a browser holds it as an origin of its own: it reads none of the storage the dashboard's key is kept in."
    {:evidence "test" :reads [ui-person-key framed] :kind "guarantee" :source "judged"})
  (Claim a-frames-address-reaches-one-page
    "The address the dashboard frames an explorer, a session's app or the catalog's scene page at cannot be guessed, tells nothing of the dashboard's key, and is taken for a frame's only for that one project's explorer or app, or for the scene page and what its controls post to: under any other project's or page's path its token is no frame's. The page framed there knows it and can hand it on, and whoever has it can ask of that one explorer, app or scene page until the dashboard's key changes, and of nothing else."
    {:evidence "test" :reads [ui-person-key frame-address unframed] :kind "guarantee" :source "judged"})
  (Claim a-framed-page-sends-no-address
    "A page the dashboard forwards from a session's app or preview, or from fukan's explorer, is answered with a referrer policy under which a browser tells no other site the address the page is framed at. A page that sends its address itself is not held by this."
    {:evidence "test" :reads [ui-person-key framed] :kind "guarantee" :source "judged"})
  (Operation frame-address
    "The address a page of the dashboard frames a path at: an explorer's, a session app's or the catalog scene page's under one written in its own pages alone, which the page framed there and a program that can ask the dashboard for a page also know; any other path itself."
    {:signature [:=> [:catn [:path :string]] :string]
     :delegates [runtime/ui-key]})
  (Operation unframed
    "A request as one for the address its frame's stands for, marked so; as it is where it is no frame's."
    {:signature [:=> [:catn [:req :map]] :map]
     :delegates [runtime/ui-key]})
  (Operation of-a-frame?
    "Whether a request may be answered to a page of no origin: one under a frame's address, or one for Datastar's script, which any site can load. Pure."
    {:signature [:=> [:catn [:req :map]] :boolean]})
  (Operation script "The script element a page of the dashboard sends the key with."
    {:signature [:=> [:catn] :any]})
  (Operation enter-page "The page that keeps the key its own address carries, then goes to the board."
    {:signature [:=> [:catn] :string]})
  (Operation framed
    "A response a session's code or fukan's explorer wrote, held by the browser as a page of no origin; nil for nil. Pure."
    {:signature [:=> [:catn [:resp [:maybe :map]]] [:maybe :map]]})
  (Operation framed-post? "Whether a request is a POST a framed page makes, which needs no key. Pure."
    {:signature [:=> [:catn [:req :map]] :boolean]})
  (Operation preflight
    "The answer to what a browser asks before a framed page's POST, or nil for any other request. Pure."
    {:signature [:=> [:catn [:req :map]] [:maybe :map]]}))
