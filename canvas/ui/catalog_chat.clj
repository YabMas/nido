(ns canvas.ui.catalog-chat
  "Self-spec: `nido.ui.catalog.chat` — the component catalog's chat."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.session.chat :as chat]
            [canvas.session.preview :as preview]
            [canvas.ui.chat-host :as host]
            [canvas.ui.chat-change :as change]
            [canvas.libraries.ui :refer [patch-signals-event]]
            [canvas.libraries.ui :refer [render]]
            [canvas.ui.person-key :as person-key]
            [canvas.ui.surface :refer [catalog-page chat-page shell]]
            [fukan.common.typing.malli]))

(Module ui-catalog-chat
  "The catalog's chat: the page around the scene frame, and the routes its panel posts to.

   HIDES which conversation the catalog talks to (one design session, made on the first send),
   how a picked element is worded for the agent and labelled for the person, that the frame's
   requests are forwarded to the design session's preview, and that the frame reloads whenever
   that preview is refreshed. The panel's markup is the chat block's, keeping it live is the
   chat host's, and how the session's unlanded change is published or thrown away is
   ui-chat-change's; the conversation and the preview are the Session band's."
  (Operation page
    "/_catalog: the scene page alone when it is the frame, else the catalog with its chat —
     closed unless the query string opens it — inside the dashboard's page chrome."
    {:signature [:=> [:catn [:query-string [:maybe :string]] [:chrome [:=> [:catn] :map]]] :string]
     :delegates [catalog-page chat-page shell render chat/transcript chat/started? change/bar person-key/frame-address]})
  (Operation handle!
    "One request under /_catalog/chat: the stream, a send, a cancel, a permission answer, the
     picks posted for their chips or one removed, starting the preview, a publish or a revert; or one of the frame's own
     requests — the scene page, /_catalog?embed=1, or a scene's post under /_catalog/nowhere, each
     asked at the frame's own address —
     forwarded to the design session's preview once the conversation exists; nil for
     any other."
    {:signature [:=> [:catn [:req :map]] [:maybe :map]]
     :delegates [host/host host/handle! host/broadcast! host/sse host/html host/router host/part
                 host/signals-patch host/decode patch-signals-event render preview/forward!
                 change/guard change/ensure-preview! change/after-turn! change/rejoin! change/publish! change/revert! change/bar
                 change/outcome-refs]}))
