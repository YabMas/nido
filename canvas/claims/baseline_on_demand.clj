(ns canvas.claims.baseline-on-demand
  "The claims the baseline-on-demand design commits nido to: a survey is written before its design
   and verified by no round of its own; the design round checks, against the code, the survey
   claims the design rests on — derived in report-model — re-surveys only a claim it refutes, and
   the landing waits on premises the design rounds confirmed.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.report.model :refer [report-model]]
            [canvas.coordinator.record.standing :refer [of-design of-baseline]]
            [canvas.coordinator.lane.drive :refer [next-action amendment-owed]]
            [canvas.review.record :refer [unverified-premise design-prompt design-decision!
                                          baseline-review!]]
            [canvas.session.briefing :refer [session-launcher]]
            [canvas.tasks.nido-land :as nido-land]))

(Claim premises-are-derived
  "A design's premises are derived, in one reading in report-model, from the design and the survey it cites. They are the survey claims the design's effective model carries unchanged (neither broken nor restated under their id) that are about an element the design's own model names, or that the design names by id in brackets. The design round and standing both get premises from this reading and compute no set of their own."
  {:about [report-model] :evidence "round" :owner report-model :reads [report-model] :kind "guarantee" :source "judged"})

(Claim premise-not-gated
  "A cited survey with no holding :baseline-review is no reason a design cannot be judged. of-design reports no blocking reason for it, and design-decision! launches its judge over such a design. A retracted survey, a superseded goal and a survey superseded after the design still block it, as before."
  {:about [of-design unverified-premise design-decision!] :evidence "round" :reads [of-design unverified-premise design-decision!] :kind "guarantee" :source "judged"})

(Claim judge-checks-only-premises
  "The design prompt shows the cited survey's elements, extension points, strata, health observations and unknowns as before. Of the survey's claims it shows the premises, each with the instruction to check it against the code and rule it confirmed, refuted by a finding naming its id, or unchecked with the reason, plus the claims the design says it breaks, as context for the relation and not to be checked. It shows no other survey claim."
  {:about [design-prompt] :evidence "round" :owner design-prompt :reads [design-prompt] :kind "guarantee" :source "judged"})

(Claim refuted-premise-narrows-resurvey
  "A finding that names a premise's id refutes the premise, and the round's next step is a :resurvey of the cited survey, not an amendment of the design. The nested baseline round puts to its judge exactly the refuted premise ids, settled or not, and no other survey claim. On a sufficient end the design is amended against the corrected survey; any other end stops the design run."
  {:about [design-decision! baseline-review!] :evidence "round" :reads [design-decision! baseline-review!] :kind "guarantee" :source "judged"})

(Claim unrefuted-resurvey-narrows-to-named-subjects
  "A :resurvey whose round refuted no premise is narrowed to the cited survey's subjects its findings name, under their claim id or quoted by [id] in their cites: claims and elements alike. The nested baseline round puts to its judge exactly those, settled or not, and no other survey subject. A subject stating nothing a judge can rule on is not one of them. A round whose findings name none is not narrowed, and if that re-survey launches no judge the design run stops :resurvey-carried, saying that none was named."
  {:about [design-decision! baseline-review!] :evidence "round" :reads [design-decision! baseline-review!] :kind "guarantee" :source "judged"})

(Claim clearance-needs-confirmed-premises
  "A round's clearance records, against the cited survey's seq, the premises the design rounds confirmed, whether in the proceeding round or settled before it. Standing counts it toward cleared only when that record covers every premise the reading derives for the design; a design with no premises needs none. A person's grant still lets a design be built, but it does not stand in for the confirmation at landing. A granted design with an unconfirmed premise is refused at land:check like any other, and bb nido:review:design runs a round over it rather than answering :already-cleared. A clearance with no premise record counts only for a design that has no premises. A design cleared before this change, whose premises its clearance does not record, is not cleared, so its next bb nido:review:design runs a round that confirms them. Not cleared is not unbuildable: standing's :buildable? — nothing blocks the design, and a clearance or a grant let it be built — is what the arc, a fork and a phase gate read, so such a design is placed where it was and only the landing waits on the confirmation. A round's own clearance short of a premise it could not confirm is read the same way. Unless a person has deactivated nido's recipe, land:check and land:record pass a governing design only when standing calls it cleared, and they refuse an unconfirmed premise by name, with bb nido:review:design as the way out. No baseline round's verdict enters this reading."
  {:about [of-design nido-land/check design-decision!] :evidence "round" :reads [of-design nido-land/check design-decision!] :kind "guarantee" :source "judged"})

(Claim arc-goes-baseline-to-design
  "The arc owes no :verify-baseline stage. Where the arc placed a workstream at :baselined or :baseline-verified, it now places it at :baselined owing :design. Every position that outranks those is placed as before: holds, blockers, closure, triage, retractions and re-entries. A goal amendment's owed chain is :rebaseline, then :design, then :decide-design, each while still owed. of-baseline still says whether a survey's goal stands and whether a review found it sufficient, and nothing on the arc routes on the second."
  {:about [next-action amendment-owed of-baseline] :evidence "round" :reads [next-action amendment-owed of-baseline] :kind "guarantee" :source "judged"})

(Claim acceptance-evidence-recorded
  "The landing carries the change's evidence. bb nido:test holds tests for premises-are-derived, premise-not-gated, judge-checks-only-premises, refuted-premise-narrows-resurvey, clearance-needs-confirmed-premises and arc-goes-baseline-to-design. An after-probe re-judges the frozen rounds of premise-verified-vs-unverified-1 under the new prompt. Its probe id, prompt sizes, rounds and conclusion, beside the before-probe's and the nido:review:replay, nido:review:trend and nido:review:prompts readings, are recorded in the ledger and the landing's description. bb nido:test is green and bb nido:land:check passes at the landed revision."
  {:about [nido-land/nido-land] :evidence "round" :owner nido-land/nido-land :reads [nido-land/nido-land] :kind "guarantee" :source "judged"})

(Claim doctrine-states-verify-on-demand
  "What an agent is told matches the order the code enforces. None of these sites tells an agent to run nido:review:baseline before the design: the /design skill's §4 and §7, the /continue-ticket and /nido-pipeline skills (their survey-to-design sequence and their retraction instructions), the activation brief, the conductor's direction while a design is uncleared, attach's owed lines, land:check's and nido:review's refusals, and the briefing's 'Baseline before you decide' doctrine. Each says the survey is written first, its claims are checked on demand inside the design rounds, and landing waits on premises those rounds confirmed."
  {:about [session-launcher nido-land/check] :evidence "round" :reads [session-launcher nido-land/check] :kind "guarantee" :source "judged"})
