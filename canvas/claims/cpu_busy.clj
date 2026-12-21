(ns canvas.claims.cpu-busy
  "The claims measuring macOS's CPU busy commits nido to: the admission gate judges CPU on what the
   processors did, because macOS's load average counts more than CPU-runnable work — on 2026-12-14
   it read 12-19 on a 14-core host whose nido processes used 4-5 cores, and held every fukan
   reading 200-260s — and Metrology records the same figure.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.metrology.sample :as sample]
            [canvas.platform.admission :as admission]))

(Claim metrology-records-cpu-busy
  "On macOS every :fast pass records the host's CPU busy, in cores, as host/cpu-busy — the same reading the gate admits on — beside the load averages, and no point where it could not be measured."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/darwin-host-points sample/sample!] :kind "guarantee" :source "judged"})
