(ns canvas.platform.docker-api
  "Self-spec: `nido.platform.docker-api` — what a request to the Docker Engine API may hold, as
   nido's Docker gates know it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]))

(Module platform-docker-api
  "The endpoints nido's gates pass, the parameters and the body each takes, and every key of that
   body, letter for letter, from the API versions the lists name.

   HIDES the lists, how JSON is read, and how each refusal is worded."
  (Claim what-is-not-known-is-refused-by-name
    "An endpoint, a parameter or a key of a body, at any depth, that is not on the gates' lists letter for letter is refused, naming it; so is a key one object holds twice, and one known but nobody's to ask that holds more than its zero value."
    {:evidence "round" :reads [platform-docker-api read-json body-refusals endpoint param-refusals] :kind "guarantee" :source "judged"})
  (Operation read-json
    "Bytes as the one JSON value they hold, or why they are refused. Pure."
    {:signature [:=> [:catn [:b :any]] :map]})
  (Operation json-bytes
    "A value as the JSON a gate sends on. Pure."
    {:signature [:=> [:catn [:v :any]] :any]})
  (Operation body-refusals
    "Why a JSON value is no body of a kind a gate passes, or none. Pure."
    {:signature [:=> [:catn [:kind :keyword] [:v :any]] [:vector :string]]})
  (Operation split-version
    "A path as its API version and the rest, or why the version is refused. Pure."
    {:signature [:=> [:catn [:path :string]] :map]})
  (Operation endpoint
    "The endpoint a method and a path reach, or nil for one no gate passes. Pure."
    {:signature [:=> [:catn [:method :string] [:path :string]] [:maybe :map]]})
  (Operation param-refusals
    "Why a request's parameters are refused at an endpoint, or none. Pure."
    {:signature [:=> [:catn [:e :map] [:params :map]] [:vector :string]]}))
