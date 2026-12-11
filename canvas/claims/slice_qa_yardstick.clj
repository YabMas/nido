(ns canvas.claims.slice-qa-yardstick
  "The claims the slice-qa-yardstick design (workstream ws-20261201-a8ea7a) commits nido to: a
   drain slice's QA plan cites the recipe version it runs under on its drain — the yardstick its
   review already judges it against — and the QA reading counts plans by that yardstick, so a slice
   records a QA plan without any :design being written on its ledger. It restates
   qa-has-one-reading (canvas.claims.qa-walk-supersede). Each Claim's name is the claim's id, its
   docstring the statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.standing :refer [record-standing qa-yardstick]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]))

(Claim qa-yardstick-per-class
  "record-standing's qa-yardstick names the one citation a workstream's QA plans are counted by: for a slice (record-drain's slice?) {:recipe {:seq v}}, v the recipe version it runs under (record-drain's slice-version), whatever its own ledger holds; for every other workstream {:design {:seq n}}, n the seq of its governing design; nil when there is neither. governing-design itself is unchanged and reads only the workstream's own ledger."
  {:evidence "round" :owner record-standing :reads [qa-yardstick record-standing] :kind "guarantee" :source "judged"})

(Claim qa-plan-cites-yardstick
  "A :qa-plan carries exactly one of {:design {:seq N}} and {:recipe {:seq V}}; record-workstream accepts its append on a slice only citing {:recipe {:seq V}} with V the recipe version the slice runs under, a :recipe entry on its drain's ledger, and on any other workstream only citing {:design {:seq N}} with N a :design on its own ledger, each refusal naming the citation that workstream's plan must carry."
  {:evidence "round" :owner record-workstream :reads [record-workstream canvas.coordinator.record.workstream/check-entry] :kind "guarantee" :source "judged"})
