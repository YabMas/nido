(ns canvas.claims.baseline-on-demand
  "The claims the baseline-on-demand design commits nido to: a survey is written before its design
   and verified by no round of its own; the design round checks, against the code, the survey
   claims the design rests on — derived in report-model — re-surveys only a claim it refutes, and
   the landing waits on premises the design rounds confirmed.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :refer [next-action amendment-owed]]
            [canvas.coordinator.record.standing :refer [of-baseline]]
            [canvas.coordinator.report.model :refer [report-model]]
            [canvas.session.briefing :refer [session-launcher]]
            [canvas.tasks.nido-land :as nido-land]))

(Claim premises-are-derived
  "A design's premises are derived, in one reading in report-model, from the design and the survey it cites. They are the survey claims the design's effective model carries unchanged (neither broken nor restated under their id) that are about an element the design's own model names, or that the design names by id in brackets. The design round and standing both get premises from this reading and compute no set of their own."
  {:evidence "round" :owner report-model :reads [report-model] :kind "guarantee" :source "judged"})

(Claim arc-goes-baseline-to-design
  "The arc owes no :verify-baseline stage: a workstream whose survey stands is placed at :baselined owing :design, every position that outranks that — holds, blockers, closure, triage, retractions and re-entries — is placed as it outranks it, a goal amendment's owed chain is :rebaseline, then :design, then :decide-design, each while still owed, and nothing on the arc routes on whether a review found a survey sufficient."
  {:evidence "round" :owner canvas.coordinator.lane.drive/lane-pipeline :reads [next-action amendment-owed] :kind "guarantee" :source "judged"})

(Claim arc-goes-baseline-to-design-of-baseline
  "of-baseline says whether a survey's goal stands and whether a review found it sufficient."
  {:evidence "round" :owner canvas.coordinator.record.standing/record-standing :reads [of-baseline] :kind "guarantee" :source "judged"})

(Claim acceptance-evidence-recorded
  "The landing carries the change's evidence. bb nido:test holds tests for premises-are-derived, premise-not-gated, judge-checks-only-premises, refuted-premise-narrows-resurvey, clearance-needs-confirmed-premises and arc-goes-baseline-to-design. An after-probe re-judges the frozen rounds of premise-verified-vs-unverified-1 under the new prompt. Its probe id, prompt sizes, rounds and conclusion, beside the before-probe's and the nido:review:replay, nido:review:trend and nido:review:prompts readings, are recorded in the ledger and the landing's description. bb nido:test is green and bb nido:land:check passes at the landed revision."
  {:evidence "round" :owner nido-land/nido-land :reads [nido-land/nido-land] :kind "guarantee" :source "judged"})

(Claim doctrine-states-verify-on-demand
  "What an agent is told matches the order the code enforces. None of these sites tells an agent to run nido:review:baseline before the design: the /design skill's §4 and §7, the /continue-ticket and /nido-pipeline skills (their survey-to-design sequence and their retraction instructions), the activation brief, the conductor's direction while a design is uncleared, attach's owed lines, land:check's and nido:review's refusals, and the briefing's 'Baseline before you decide' doctrine. Each says the survey is written first, its claims are checked on demand inside the design rounds, and landing waits on premises those rounds confirmed."
  {:evidence "round" :reads [session-launcher nido-land/check] :kind "guarantee" :source "judged"})
