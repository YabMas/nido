(ns canvas.core.vocab
  "Self-spec: `nido.core.vocab` — the base relations the core's log holds."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module core-vocab
  "nido's vocabulary on Murmur: every family of facts the log holds, and how a path in them is read.

   HIDES how one fact is laid out as a row and how a large value is kept apart from it."
  (Operation path-under
    "The absolute path a kept path names under a home."
    {:signature [:=> [:catn [:home :map] [:path :string]] :string]})
  (Operation kept-path
    "A path as the log keeps it; nil stays nil."
    {:signature [:=> [:catn [:v :any]] [:maybe :string]]})
  (Operation blob-bytes
    "The bytes a blob holding a value keeps."
    {:signature [:=> [:catn [:v :any]] :any]})
  (Operation blob-value
    "The value a blob's bytes hold."
    {:signature [:=> [:catn [:bs :any]] :any]}))
