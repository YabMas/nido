(ns canvas.claims.slice-brief-moved
  "The claims the slice-brief-moved design (workstream ws-20261211-12e6e9, a nido defect the brian
   clutch phoned home) commits nido to: a drain slice's brief names each instance its drain's
   coordinator moved off the slice's batch with where it went. Each Claim's name is the claim's id,
   its docstring the statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drain :refer [slice-brief!]]))

(Claim a-slice-brief-names-where-a-moved-instance-went
  "slice-brief! names each instance of the slice's plan that batch-held does not answer for that plan together with its newest destination as moved-to reads it — the plan it went to, the closing batch, or out of every batch."
  {:evidence "test" :owner slice-brief! :reads [slice-brief!] :kind "guarantee" :source "judged"})

(Claim a-slice-brief-is-unchanged-with-nothing-moved
  "When batch-held answers every instance of the slice's plan, slice-brief! renders the brief exactly as it did before it named where moved instances went."
  {:evidence "test" :owner slice-brief! :reads [slice-brief!] :kind "guarantee" :source "judged"})
