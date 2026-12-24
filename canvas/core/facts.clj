(ns canvas.core.facts
  "Self-spec: `nido.core.facts` — how a command's events become the facts the log keeps."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module core-facts
  "A command's events as rows of core-vocab's families.

   HIDES the translation of an event into rows, and the rulings on what is not written because
   other facts derive it."
  (Operation kept
    "The digest of a value kept as a blob, nil for nothing."
    {:signature [:=> [:catn [:v :any]] [:maybe :string]]})
  (Operation prune
    "A row without the attributes it holds nothing for."
    {:signature [:=> [:catn [:row :map]] :map]})
  (Operation translate
    "The rows one transaction's events are kept as, with the state they leave."
    {:signature [:=> [:catn [:state :map] [:ws :string] [:tx :int] [:events [:sequential :map]] [:opts :any]] :map]}))
