(ns canvas.ui.session-route
  "Self-spec: `nido.ui.session-route` — the dashboard as the front door to every session's app in
   nido's runtime (the runtime design, §6)."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module ui-session-route
  "A connection whose first request's Host is <session>.<project>.localhost, on any port, is joined
   to the app port of that session's container on the clutch's network, as its registry entry
   records it, for that one request and its answer: the browser's request reaches the app as the browser sent
   it — its Host, so a redirect the app builds names the session's URL; a WebSocket handshake with
   its subprotocols — and the app's answer reaches the browser as the app wrote it, an event stream
   event by event. Both are told that the connection ends with the answer, the one thing changed in
   either; a WebSocket's stays, its handshake unchanged. A host naming no session that is up with an app is answered 404; every other
   connection is the dashboard's own server's. Only the dashboard's port is published, so this is
   how a browser reaches a session's app.

   A Host <session>.<project>.preview.localhost is joined the same way to the running
   preview of that session's code, a container of its own whose port is not published; it starts none.

   The request of a connection joined to an app or a preview is read before the app gets it, and nothing
   sent behind it passes: who may ask is this module's to say, since an app's own server cannot be counted on to.

   HIDES the host-name parsing, the registry lookup, how a request is read of a connection, and the
   joining of connections and their end."
  (Claim an-app-is-asked-by-no-page-elsewhere
    "No request that a browser says a page of another origin sent reaches a session's app or preview through its host name, but one that opens it whole in a tab, as a followed link does; a WebSocket's handshake is one as any other. A connection carries one request: what its client sends behind it reaches the app only where the app took it up as a WebSocket. Another origin is any but the host the connection names, port included, so another session's page is one. It is refused with 403 and the connection ends, the app told nothing of it. So is one for another host, with 421, and one that two readers could take for different requests, with 400. A request that carries neither an Origin nor a Sec-Fetch-Site is passed on, so this holds against web pages in browsers that send them, not against a program, and not against a link a page has the person's browser open."
    {:evidence "test" :reads [ui-session-route front! refused] :kind "guarantee" :source "judged"})
  (Claim a-joined-connection-ends-with-either-side
    "Once one side of a joined connection has ended, both are closed as soon as the other has ended too, or has said nothing for half a minute. A side whose request body or answer head nido cannot follow counts as ended. While both are open it is never closed for being silent."
    {:evidence "test" :reads [ui-session-route front! join!] :kind "guarantee" :source "judged"})
  (Operation preview-of-host
    "The session and project whose preview a Host header names, or nil. Pure."
    {:signature [:=> [:catn [:host [:maybe :string]]] [:maybe [:tuple :string :string]]]})
  (Operation session-of-host
    "The session and project whose app a Host header names, or nil. Pure."
    {:signature [:=> [:catn [:host [:maybe :string]]] [:maybe [:tuple :string :string]]]})
  (Operation route-in
    "Where a registry routes a session's app, or nil. Pure."
    {:signature [:=> [:catn [:registry :map] [:s :string] [:p :string]] [:maybe :map]]})
  (Operation host-of-head
    "The Host a request head names, or nil. Pure."
    {:signature [:=> [:catn [:head :any]] [:maybe :string]]})
  (Operation join!
    "Join two connections, what was read of the first sent on first: each way copied as it arrives
     until both have ended, or one has and the other stays silent; then both closed."
    {:signature [:=> [:catn [:client :any] [:upstream :any] [:first-bytes :any]] :nil]})
  (Operation refused
    "What a request to an app a host names is refused with, its status, reason and why, or nil where it
     goes on. Pure."
    {:signature [:=> [:catn [:head :string] [:host :string]] [:maybe [:tuple :int :string :string]]]})
  (Operation front!
    "Listen on the dashboard's published port, joining each connection to the session's app its
     first request names, else to the dashboard's own server; answers a fn that stops listening."
    {:signature [:=> [:catn [:opts :map]] fn?]})
  (Operation wrap
    "A handler with a request for a session's app that reached it answered 421: ask again on a
     connection of its own."
    {:signature [:=> [:catn [:handler fn?]] fn?]}))
