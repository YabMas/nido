(ns canvas.claims.recipe-activation
  "The claims the recipe-activation design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [coordinator-work activate! deactivate!]]
            [canvas.tasks.nido-land :refer [nido-land check]]
            [canvas.tasks.nido-session :refer [nido-session start]]))

(Claim activation-is-recorded
  "After work/activate! returns, the workstream's ledger activation is :activated, whether or not the core already held its unit; when this activate! opens the unit, the entry precedes that unit's first turn."
  {:evidence "test" :owner coordinator-work :reads [activate!] :kind "guarantee" :source "judged"})

(Claim deactivation-is-recorded
  "After work/deactivate! returns on an activated workstream, its ledger activation is :deactivated."
  {:evidence "test" :owner coordinator-work :reads [deactivate!] :kind "guarantee" :source "judged"})

(Claim start-names-the-recipe
  "The first instruction nido:workstream:start hands the core names intent, baseline and design as owed before code, then the brief verbatim."
  {:evidence "test" :owner nido-session :reads [start] :kind "guarantee" :source "judged"})

(Claim activated-designless-refused
  "land:check's standing check answers 1 on an activated workstream holding no design record, naming the stage the ledger owes; on a plain (never activated or deactivated) workstream with none it still answers 0."
  {:evidence "test" :owner nido-land :reads [check] :kind "guarantee" :source "judged"})
