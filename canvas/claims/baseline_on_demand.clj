(ns canvas.claims.baseline-on-demand
  "The claims the baseline-on-demand design commits nido to: a survey is written before its design
   and verified by no round of its own; the design round checks, against the code, the survey
   claims the design rests on — derived in report-model — re-surveys only a claim it refutes, and
   the landing waits on premises the design rounds confirmed.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :refer [next-action amendment-owed]]
            [canvas.coordinator.reading.standing :refer [of-baseline]]
            [canvas.coordinator.report.model :refer [report-model]]
            [canvas.session.briefing :refer [session-launcher]]
            [canvas.tasks.nido-land :as nido-land]))

(Claim premises-are-derived
  "The premises of a design that cites a survey are derived, in one reading in report-model, from the design and that survey. They are the survey claims the design's effective model carries unchanged (neither broken nor restated under their id) that are about an element the design's own model names, or that the design names by id in brackets. Standing gets them from this reading and computes no set of its own. A design that cites no survey has none here."
  {:evidence "round" :owner report-model :reads [report-model] :kind "guarantee" :source "judged"})

(Claim arc-goes-baseline-to-design
  "The arc owes no survey stage — neither :verify-baseline nor :rebaseline: a workstream whose survey stands is placed at :baselined owing :design, every position that outranks that — holds, blockers, closure, triage, retractions and re-entries — is placed as it outranks it, a goal amendment's owed chain is :design, then :decide-design, each while still owed, and nothing on the arc routes on whether a review found a survey sufficient."
  {:evidence "round" :owner canvas.coordinator.lane.drive/lane-pipeline :reads [next-action amendment-owed] :kind "guarantee" :source "judged"})

(Claim arc-goes-baseline-to-design-of-baseline
  "of-baseline says whether a survey's goal stands and whether a review found it sufficient."
  {:evidence "round" :owner of-baseline :reads [of-baseline] :kind "guarantee" :source "judged"})

(Claim doctrine-states-verify-on-demand
  "What an agent is told matches the order the code enforces. None of these sites tells an agent to run nido:review:baseline before the design: the /design skill's §4 and §7, the /continue-ticket and /nido-pipeline skills (their survey-to-design sequence and their retraction instructions), the activation brief, the conductor's direction while a design is uncleared, attach's owed lines, land:check's and nido:review's refusals, and the briefing's 'Baseline before you decide' doctrine. Each says the survey is written first, its claims are checked on demand inside the design rounds, and landing waits on premises those rounds confirmed."
  {:evidence "round" :reads [session-launcher nido-land/check] :kind "guarantee" :source "judged"})
