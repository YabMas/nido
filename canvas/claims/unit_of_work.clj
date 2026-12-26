(ns canvas.claims.unit-of-work
  "The claims the unit-of-work design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.fork :refer [record-fork]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.review.merge :refer [review-merge]]
            [canvas.tasks.nido-land :refer [nido-land]]))

(Claim one-shared-model-old-shapes-refused
  "The ledger's append refuses a baseline or design record written in the survey or invariant shape."
  {:evidence "round" :owner canvas.coordinator.report/validate-event :reads [canvas.coordinator.report/validate-event] :kind "guarantee" :source "judged"})

(Claim landing-holds-what-the-change-put-at-stake
  "The landing check refuses unless every claim the change put at stake — what it moved, and what its review's lens found it broke — is, on the fabric read on the tree being landed, live there, failed at the change's base already, or an assumption that only waits for the person to accept it."
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-holds-while-anything-is-owed
  "The landing check refuses while anything the change put at stake is owed to the judge, the fixer or the workstream's agent."
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-wants-no-claim-missing
  "The landing check refuses while the review outcome that stands for the change names a claim the design is missing."
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-refuses-what-it-cannot-read
  "The landing check refuses when it cannot have a reading of the fabric on the tree being landed."
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-asks-only-what-a-finding-alone-blocks
  "The landing check asks a judge only when all that holds the change back is claims it put at stake whose newest judgement valid on the tree being landed holds and against which a finding stands; it then asks of exactly those claims, on that tree, showing the judge each finding that stands against them. When anything else holds the change back, or its caller has it ask nothing, as gate! does inside the merge lane, it asks no judge and refuses."
  {:evidence "test" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-asks-main-of-what-its-own-tree-fails
  "A claim the landing check's judge finds failing on the tree being landed refuses the landing unless it failed already where the change left main and the change did not rewrite it. Where no judgement valid on main's tree there answers that, the check asks the judge of the claim on that tree."
  {:evidence "test" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-refuses-what-its-judge-leaves-open
  "A claim the landing check asked a judge of and got no verdict on, at the landing's tree or at main's, for whatever reason, refuses the landing."
  {:evidence "test" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-records-what-its-judge-answers
  "Every verdict the landing check's judge gives is recorded in the project's fabric ledger, traced at what it read: one that holds with failing evidence on each finding it was shown, one that fails as evidence alone, with no new finding. The landing whose check recorded a verdict never counts it as an objection made since that check."
  {:evidence "test" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-waits-for-no-acceptance
  "An assumption the change put at stake that the person has not yet accepted, and that no part of the goal waits on [landing-waits-for-the-acceptance-its-design-needs], does not by itself make the landing check refuse."
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-waits-for-the-acceptance-its-design-needs
  "The landing check refuses the change of a workstream whose governing design was envisioned on the fabric while a part of its goal is argued only through an assumption the person has not accepted, unless a person deactivated nido's recipe on that workstream; a part another argument carries without that assumption waits on nobody. The refusal names each such assumption with what it says and the command that records the person's acceptance: as all that is owed where the design would clear once they are accepted, else beside what the judge and the workstream's agent owe."
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim older-eras-stay-readable
  "Records written before the current era stay readable and are judged as they are today; nothing rewrites them, and a merge refuses a design written before the Design stage envisioned designs, naming it."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim fork-writes-nothing-on-parent
  "fork! writes nothing on the parent: the parent's ledger and workstream record are identical before and after, and a fork is always a separate workstream."
  {:evidence "round" :owner canvas.coordinator.record.fork/fork! :reads [canvas.coordinator.record.fork/fork!] :kind "guarantee" :source "judged"})

(Claim merge-combines-by-id
  "A merge appends to the parent only an envisioned design that is the parent's current design with both scopes and, as its design delta, the three-way combination by name of the delta the child was forked from, the parent's current delta and the child's, only when no conflict stands; it names every conflict."
  {:evidence "round" :owner review-merge :reads [canvas.review.merge/merge! canvas.review.merge/proposal canvas.review.merge/MergeProposal] :kind "guarantee" :source "judged"})

(Claim merge-combines-by-id-ledger-refuses
  "append-entry! refuses a merged design that is not the three-way combination by name of the delta the child was forked from, the parent's current delta and the child's."
  {:evidence "round" :owner canvas.coordinator.record.workstream/append-entry! :reads [canvas.coordinator.record.workstream/append-entry!] :kind "guarantee" :source "judged"})

(Claim child-envisions-over-its-fork
  "fork! mints a child unit with its goal and a :fork entry citing the parent's governing design, and nothing else."
  {:evidence "round" :owner canvas.coordinator.record.fork/fork! :reads [canvas.coordinator.record.fork/fork!] :kind "guarantee" :source "judged"})

(Claim child-envisions-over-its-fork-delta-overlaid
  "A child unit envisions its own design over what its parent established: inherited-delta gives the composed delta of the design the child was forked from and of that design's own ancestors, and it is what the child's own delta is laid over wherever the child's design is read, so the child's reading of the design nido holds includes what its parent established."
  {:evidence "round" :owner record-workstream :reads [canvas.coordinator.record.workstream/inherited-delta record-workstream] :kind "guarantee" :source "judged"})
