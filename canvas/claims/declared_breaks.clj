(ns canvas.claims.declared-breaks
  "The claims the declared-breaks design commits nido to: what a design says it breaks is not
   carried as true by any model derived from it.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.fork :refer [record-fork fork!]]
            [canvas.coordinator.record.workstream :refer [append-entry!]]
            [canvas.coordinator.report.model :refer [effective unrestated-elements]]
            [canvas.review.merge :refer [review-merge]]))

(Claim broken-elements-are-restated
  "No model report-model derives describes an element its design declared broken as the baseline described it; unrestated-elements names each element a design lists under :breaks that its overlay leaves exactly as its cited baseline describes it."
  {:evidence "test" :owner canvas.coordinator.report.model/report-model :reads [unrestated-elements effective] :kind "guarantee" :source "judged"})

(Claim broken-elements-are-restated-ledger-refuses
  "append-entry! refuses a design listing under :breaks an element of its cited baseline that its overlay leaves exactly as the baseline describes it, naming the entry and the element ids."
  {:evidence "test" :owner canvas.coordinator.record.workstream/record-workstream :reads [append-entry!] :kind "guarantee" :source "judged"})
