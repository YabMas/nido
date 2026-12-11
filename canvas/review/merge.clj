(ns canvas.review.merge
  "Self-spec: `nido.review.merge` — bringing a forked unit's design back into its parent."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.fork :as fork]
            [canvas.coordinator.record.workstream :as workstream]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Kind MergeProposal
  "What a merge found: the merged design it would append — the parent's current envisioned design,
   with both scopes and the combined design delta, superseding it — every conflict, by element or
   claim name, and the two designs combined. A proposal with conflicts appends nothing."
  [:map [:design :map] [:conflicts [:vector :map]]])

(Module review-merge
  "The merge of a child unit's design into its parent's, as a proposal.

   The merged design is DERIVED, never authored: the parent's current envisioned design, its delta
   the three-way combination by name of the delta the child was forked from, the parent's and the
   child's. Appended, it supersedes the parent's current design and is converged like any other,
   which judges what the combination reads. A design written before the Design stage combines
   with nothing and is envisioned again first."
  {:child [MergeProposal]}
  (Operation proposal
    "Combine the fork's base delta, the parent's current design and the child's design, refusing
     a fork base outside the parent's current generation and a design that is not envisioned."
    {:signature [:=> [:catn [:project ProjectName] [:child-ws :string]] MergeProposal]
     :delegates [fork/lineage workstream/inherited-delta]})
  (Operation conflicts-text
    "The conflicts for a person, each named by element or claim."
    {:signature [:=> [:catn [:proposal MergeProposal]] :string]})
  (Operation merge!
    "Append to the parent the merged design while no conflict stands, its summary, rejected options,
     open questions, effort and :supersedes :why optionally reworded; nothing else is authored."
    {:signature [:=> [:catn [:project ProjectName] [:child-ws :string] [:authored [:maybe :map]]] :map]
     :delegates [proposal]}))
