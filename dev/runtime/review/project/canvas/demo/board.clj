(ns canvas.demo.board
  "The demo's design: one module, one claim."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [fukan.fabric]
            [fukan.fabric.claim :refer [Claim]]))

(Module demo-board
  "The board: labels the runs it is given."
  {}
  (Claim every-run-is-listed-once
    "`render` answers one label per run it is given, in the order given, each holding that run's `:id`."
    {:reads [demo-board render] :kind "guarantee" :source "judged"})
  (Operation render
    "The labels of `runs`, in their order."
    {:signature [:=> [:catn [:runs [:sequential :map]]] [:sequential :string]]}))
