(ns canvas.core.api
  "Self-spec: `nido.core.api`, a module of the target coordination core (the
   nido-archetecture-review design). Its claims are in canvas.claims.core-target."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]))

(Module core-api
  "How anything outside the daemon changes or reads nido: commands over a local socket,
   each carrying its sender's key and answered with the outcome committed under that key;
   reads of committed state.

   HIDES the wire format and the socket. CLIs, surfaces and agents' tools are its clients;
   none of them writes the store."
  (Operation serve!
    "Listen on a Unix socket and serve what it is given — the core commands, the read model reads
     and subscriptions — one virtual thread per connection."
    {:signature [:=> [:catn [:daemon :map]] :map]})
  (Operation close!
    "Stop listening and remove the socket."
    {:signature [:=> [:catn [:server :map]] :nil]})
  (Operation connect
    "Open a client connection to a daemon socket."
    {:signature [:=> [:catn [:socket :string]] :map]})
  (Operation read-socket-of
    "The read model's socket beside a core's socket."
    {:signature [:=> [:catn [:socket :string]] :string]})
  (Operation request
    "Send one request and answer its reply."
    {:signature [:=> [:catn [:conn :map] [:req :map]] :any]})
  (Operation answer-of
    "What a daemon replies when asked for its position, or nil where none listens or none replies
     within a few seconds: a question that always ends."
    {:signature [:=> [:catn [:socket :string]] :any]
     :delegates [connect request disconnect]})
  (Operation subscribe
    "Turn a connection into a feed subscription from a position."
    {:signature [:=> [:catn [:conn :map] [:from :int]] :nil]})
  (Operation follow
    "Turn a connection into a subscription to a slice of a derived relation, going on from a view held
     where it still can."
    {:signature [:=> [:catn [:conn :map] [:rel :keyword] [:where :map] [:from [:maybe :map]]] :nil]})
  (Operation next-message
    "The next message of a subscription stream, or nil once it ended."
    {:signature [:=> [:catn [:conn :map]] :any]}
    (Claim a-message-cut-off-is-an-ended-connection
      "next-message answers no part of a message: where the connection ended within one, as when the core was killed while it wrote, it throws an IOException, never what reading that part would make of it; where it ended between messages, it answers nil."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation disconnect
    "Close a client connection."
    {:signature [:=> [:catn [:conn :map]] :nil]}))
