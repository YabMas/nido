(ns canvas.platform.plain-http
  "Self-spec: `nido.platform.plain-http` — HTTP/1.1 as nido's Docker gates read it: one way, or not
   at all."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]))

(Module platform-plain-http
  "A request read where its text can be read one way only, and refused otherwise: nothing is
   tolerated, corrected or guessed, since a second reader may guess otherwise.

   HIDES the text of a head, the framing of a body, and how each is refused."
  (Claim a-request-reads-one-way
    "A request two HTTP servers may read differently — in its line, its path, its query, its headers or the framing of its body — is refused with the reason, never mended."
    {:evidence "round" :reads [platform-plain-http read-head parse-head parse-query each-part!] :kind "guarantee" :source "judged"})
  (Operation refuse!
    "Throw the refusal of a request, naming why."
    {:signature [:=> [:catn [:why :string]] :any]})
  (Operation read-head
    "The head of the request on a stream, through its blank line, or why no head is there; nil where
     the stream says nothing."
    {:signature [:=> [:catn [:in :any]] [:maybe :map]]})
  (Operation parse-query
    "A raw query as its parameters, or why it is refused. Pure."
    {:signature [:=> [:catn [:q [:maybe :string]]] :map]})
  (Operation query-string
    "Parameters as a query, escaped. Pure."
    {:signature [:=> [:catn [:params :map]] :string]})
  (Operation header
    "The value of a header of a parsed request or answer, or nil. Pure."
    {:signature [:=> [:catn [:m :map] [:k :string]] [:maybe :string]]})
  (Operation parse-head
    "A request's head as its method, path, parameters, headers and framing, or why it is refused.
     Pure."
    {:signature [:=> [:catn [:head :string]] :map]})
  (Operation each-part!
    "Hand every part of a framed body on a stream to a function as it arrives, reading nothing after
     it; framing that is not plain is refused."
    {:signature [:=> [:catn [:in :any] [:framing [:maybe :map]] [:f :any]] :nil]
     :delegates [refuse!]})
  (Operation read-body
    "A framed body on a stream, whole, up to a limit."
    {:signature [:=> [:catn [:in :any] [:framing [:maybe :map]] [:limit :int]] :any]
     :delegates [each-part! refuse!]})
  (Operation body-writer
    "How to write a body under a framing: a function of each part, and one for its end."
    {:signature [:=> [:catn [:framing [:maybe :map]] [:write! :any]] :map]})
  (Operation read-answer
    "The head of the server's answer on a stream, with how its body is framed; nil where the server
     closed without one."
    {:signature [:=> [:catn [:in :any] [:method :string]] [:maybe :map]]
     :delegates [header]}))
