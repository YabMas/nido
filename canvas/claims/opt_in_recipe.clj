(ns canvas.claims.opt-in-recipe
  "The claims the opt-in-recipe design (ws-20261110-14db67) commits nido to: a session a person
   starts is a plain one until the person activates nido's recipe on its workstream, and every
   review launch, and every review loop, ends inside a wall clock.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.standing :refer [activated?]]
            [canvas.coordinator.lane.start :as start]
            [canvas.coordinator.record.workstream :refer [activate!]]
            [canvas.coordinator.work :as work]
            [canvas.coordinator.agent :refer [launch!]]
            [canvas.platform.process :refer [wait-within!]]
            [canvas.tasks.nido-activate :refer [nido-activate]]
            [canvas.ui.surface :refer [ui-tui]]))

(Claim review-runs-inside-a-wall-clock
  "launch! Aborts every review judge launch at its :budget — 30m by default — and ends it when the review Job owning it ends; an Aborted launch is :timed-out, never retried, never stood in for, and records no verdict."
  {:evidence "test" :owner launch! :reads [launch!] :kind "guarantee" :source "judged"})

(Claim review-runs-inside-a-wall-clock-loop-wall-clock
  "A review loop given a wall clock (2h by default from the review tasks) stops at the top of the first round past it, judging, fixing and launching nothing more: it reads the change once more to route what is owed and ends with status :timed-out, which the pipeline escalates to the person — or :stalled, naming them, while claims the base could not classify still fail, which nobody is owed, or :undecidable when that reading fails."
  {:evidence "test" :owner canvas.coordinator.agent/coordinator-agent :reads [launch! canvas.coordinator.agent/coordinator-agent] :kind "guarantee" :source "judged"})
