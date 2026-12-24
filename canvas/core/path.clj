(ns canvas.core.path
  "Self-spec: `nido.core.path` — how a path the core's log keeps is read."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module core-path
  "How a path the core's log keeps is read, apart from the vocabulary that names it: what reads a path
   is part of the definition of every base relation holding one. It requires nothing of nido."
  (Operation path-under
    "The absolute path a kept path names under a home."
    {:signature [:=> [:catn [:home :map] [:path :string]] :string]}))
