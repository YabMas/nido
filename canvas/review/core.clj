(ns canvas.review.core
  "Self-spec: what review shares — stable short identities for content."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module review-digest
  "Stable short identities for content."
  (Operation sha256-hex "The hex digest of a string."
    {:signature [:=> [:catn [:s :string]] :string]})
  (Operation short-id "The first characters of a digest — long enough to be unique in a stack."
    {:signature [:=> [:catn [:s :string]] :string] :delegates [sha256-hex]}))
