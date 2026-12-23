(ns canvas.coordinator.report.ask-guidance
  "Self-spec: `nido.coordinator.report.ask-guidance` — how an author of a question for the person is
   told to word it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.report.ask :as ask]
            [fukan.common.typing.malli]))

(Module report-ask-guidance
  "The guidance an author of a question is briefed with, read from resources/asking/.

   Apart from report-ask because it reads files: what builds an Ask reads nothing, so a reading may
   reach it."
  (Operation guidance
    "The guidance an author of a kind's question is briefed with: the generic asking guidance
     followed by that kind's addendum."
    {:signature [:=> [:catn [:kind :keyword]] :string]
     :delegates [ask/addendum]}))
