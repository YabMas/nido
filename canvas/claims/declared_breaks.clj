(ns canvas.claims.declared-breaks
  "The claims the declared-breaks design commits nido to: what a design says it breaks is not
   carried as true by any model derived from it.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.workstream :refer [append-entry!]]
            [canvas.coordinator.report.model :refer [effective unrestated-elements]]
            [canvas.review.record :refer [review-record]]))

(Claim one-effective-model
  "A design's effective model is report-model/effective over the baseline it cites: the overlay, with every baseline claim its :baseline :breaks names — read through report/break-id — and its model does not state taken out, and nothing else changed; with nothing declared broken it is the overlay exactly. The design round's subject resolution derives it that way and no other."
  {:evidence "test" :reads [effective review-record] :kind "guarantee" :source "judged"})

(Claim broken-elements-are-restated
  "No derived model describes an element its design declared broken as the baseline described it. The ledger refuses a design listing under :breaks an element of its cited baseline that its overlay leaves exactly as the baseline describes it, naming the entry and the element ids."
  {:evidence "test" :reads [append-entry! unrestated-elements] :kind "guarantee" :source "judged"})
