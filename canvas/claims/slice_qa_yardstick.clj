(ns canvas.claims.slice-qa-yardstick
  "The claims the slice-qa-yardstick design (workstream ws-20261201-a8ea7a) commits nido to: a
   drain slice's QA plan cites its batch — the plan on its drain it was started from — and the QA
   reading counts plans by that yardstick, so a slice
   records a QA plan without any :design being written on its ledger. It restates
   qa-has-one-reading (canvas.claims.qa-walk-supersede). Each Claim's name is the claim's id, its
   docstring the statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.standing :refer [reading-standing qa-yardstick]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]))

(Claim qa-yardstick-per-class
  "reading-standing's qa-yardstick names the one citation a workstream's QA plans are counted by: for a slice (record-drain's slice?) its batch, {:batch {:plan p}}, p the plan on its drain it was started from, whatever its own ledger holds — so a newer recipe version withdraws nothing; for every other workstream {:design {:seq n}}, n the seq of its governing design; nil when there is neither. governing-design itself is unchanged and reads only the workstream's own ledger."
  {:evidence "round" :owner reading-standing :reads [qa-yardstick reading-standing] :kind "guarantee" :source "judged"})

(Claim qa-plan-cites-yardstick
  "A :qa-plan carries exactly one of {:design {:seq N}}, {:recipe …} and {:batch {:plan P}}; record-workstream accepts its append on a slice only citing {:batch {:plan P}} with P the plan on its drain the slice was started from, and on any other workstream only citing {:design {:seq N}} with N a :design on its own ledger, each refusal naming the citation that workstream's plan must carry."
  {:evidence "round" :owner record-workstream :reads [record-workstream canvas.coordinator.record.workstream/check-entry] :kind "guarantee" :source "judged"})
