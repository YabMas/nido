(ns canvas.claims.drain-plan-holds
  "The claims the plan-holds design (ws-20261218-38ee24) commits nido to: an open plan of a drain
   that nido is not starting is read with what holds it, the scheduler starts from that reading,
   and the coordinator's brief prints it. Reported from clutch brian, where a plan sat behind the
   in-flight cap with nothing saying so.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.source.drain :refer [next-start plan-holds]]
            [canvas.coordinator.lane.drain :refer [coordinator-brief]]))

(Claim plan-holds-covers-open-plans
  "plan-holds answers every open plan of the drain and no other plan."
  {:owner canvas.coordinator.source.drain/plan-holds :reads [plan-holds] :kind "guarantee" :evidence "round" :source "judged"})

(Claim plan-hold-precedence
  "plan-holds reads an open plan's hold as the first that applies of :refused (lane-drain refused its start), :unstartable (the drain could start no slice), :rests and :cap, and as nil when none applies."
  {:owner canvas.coordinator.source.drain/plan-holds :reads [plan-holds] :kind "guarantee" :evidence "round" :source "judged"})

(Claim a-closed-drain-holds-its-plans
  "plan-holds reads every open plan of a drain the core or its ledger holds closed as held, so none of them is started."
  {:owner canvas.coordinator.source.drain/plan-holds :reads [plan-holds] :kind "guarantee" :evidence "test" :source "judged"})

(Claim rests-hold-names-unmet-rests
  "A :rests hold names each rested-on plan whose slice does not stand as the plan's :start asks: started and not closed short of landing for :on-top, landed for :after-landing, and in either case not reopened since it last landed."
  {:owner canvas.coordinator.source.drain/plan-holds :reads [plan-holds] :kind "guarantee" :evidence "round" :source "judged"})

(Claim cap-hold-applies-at-the-cap
  "A plan is read with a :cap hold only when at least as many of the drain's slices as the cap take a slot."
  {:owner canvas.coordinator.source.drain/plan-holds :reads [plan-holds] :kind "guarantee" :evidence "round" :source "judged"})

(Claim a-slice-awaiting-its-merge-takes-no-slot
  "A slice takes one of its drain's slots from its start until it lands or closes — none between phases, and one again once its next phase is open — except while it awaits its merge: cleared by the drain, or its landing under way, with no granted landing of it failed since the grant."
  {:owner canvas.coordinator.source.drain/plan-holds :reads [plan-holds] :kind "guarantee" :evidence "round" :source "judged"})

(Claim a-started-slice-never-waits-for-a-slot
  "The unit lane-drain opens a slice with declares no limit, so a slice once started, one that comes back from its merge among them, goes on at once, past its drain's cap where the slots are taken."
  {:owner canvas.coordinator.lane.drain/lane-drain :reads [canvas.coordinator.lane.drain/lane-drain] :kind "guarantee" :evidence "round" :source "judged"})

(Claim cap-hold-names-in-flight
  "A :cap hold names every slice of the drain that takes a slot, and no other."
  {:owner canvas.coordinator.source.drain/plan-holds :reads [plan-holds] :kind "guarantee" :evidence "round" :source "judged"})

(Claim next-start-is-the-oldest-unheld-plan
  "next-start answers the oldest open plan that plan-holds reads with no hold, and nil when every open plan is held, so what holds a plan is what the source decides on."
  {:owner canvas.coordinator.source.drain/next-start :reads [next-start] :kind "guarantee" :evidence "round" :source "judged"})

(Claim brief-prints-each-plan-hold
  "The coordinator brief prints, beside each open plan, the hold plan-holds reads for it under the cap of the source that polls the drain."
  {:owner canvas.coordinator.lane.drain/coordinator-brief :reads [coordinator-brief] :kind "guarantee" :evidence "round" :source "judged"})

(Claim brief-lists-a-batch-only-while-its-plan-counts
  "The coordinator brief prints the batch of each open or started plan, and names a replaced or withdrawn plan by its number and state alone."
  {:owner canvas.coordinator.lane.drain/coordinator-brief :reads [coordinator-brief] :kind "guarantee" :evidence "round" :source "judged"})

(Claim brief-names-cap-slices-with-positions
  "Where the coordinator brief prints a :cap hold, it names each slice filling the cap with that slice's position on the slice recipe."
  {:owner canvas.coordinator.lane.drain/coordinator-brief :reads [coordinator-brief] :kind "guarantee" :evidence "round" :source "judged"})
