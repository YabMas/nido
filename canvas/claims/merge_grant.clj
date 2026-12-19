(ns canvas.claims.merge-grant
  "The claims the merge-grant design commits nido to: a person can hand a seat the landing of its
   workstream's own pull request, once, and the seat lands it instead of escalating.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.landing :refer [land!]]
            [canvas.coordinator.record.workstream :refer [own-pr record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.core.api :refer [core-api]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.tasks.nido-commit-gate :refer [nido-commit-gate refusal]]
            [canvas.tasks.nido-workstream :refer [pr-land*]]))

(Claim merge-grant-lands-own-pr
  "In a unit turn the core runs, refusal admits nido:workstream:pr:land when the turn's workstream holds an unspent :merge grant in its core state, read through core-api, run where the task takes that workstream for its own, when the command names no PR or names one own-pr answers for that workstream; refusal reads no landing procedure — whether a landing needs a PR is pr-land*'s to decide [pr-land-lands-only-own]. Without that grant, when the core state cannot be read, in a conductor turn, run in another workstream's directory or one the gate cannot read, or naming a PR own-pr does not answer, refusal refuses it as the person's act; while that grant is unspent, refusal also refuses nido:workstream:ref:add in a turn the core runs; and refusal reads no ledger entry for the grant."
  {:evidence "round" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim pr-land-lands-only-own
  "pr-land* lands, through lane-landing's land!, only for the workstream of the session it runs in, and where names-pr? answers true only a PR record-workstream's own-pr answers for that workstream; a session on no workstream, or where a PR is required one that workstream has no :github ref for — another number, another repository — is refused, and nothing reaches land!; where a PR is required and the command names none while the workstream records no :github ref, land! is reached with no PR and refuses it, changing nothing, as having nothing to land."
  {:evidence "test" :owner pr-land* :reads [pr-land*] :kind "guarantee" :source "judged"})

(Claim raw-merge-never-granted
  "No grant admits a :gh-pr act: in a turn the core runs, refusal refuses a gh pr merge, a gh or gh pr verb the gate cannot read, and a gh api write that may merge a pull request whatever grants the workstream's core state holds, and names nido:workstream:pr:land when that state, read through core-api, holds an unspent :merge grant."
  {:evidence "round" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim grant-spent-by-its-landing
  "Whether a grant is held, and when it is spent, is core state core-domain decides from core events, never from the report vocabulary and never by reading ledger entries: a :merge grant is spent when the core records a unit of its workstream merged, and an :intent grant is spent by the keyed core command the intent verb sends through core-api when it appends the intent that grant admitted."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim grant-spent-by-its-landing-closed-set
  "What may be granted is one closed set in the report vocabulary, which both the option and the answer schema enumerate."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim grants-from-the-persons-words
  "core-domain admits a grant into a workstream's state only from a core command [person-acts-by-command] carrying a person's act — their pick of an option carrying it, :grants they pass beside their words, the gate's Land, or a drain slice's Land through its drain (lane-drain's land!) — or, for a cleared slice of an autonomous drain, nido's drain pass (lane-drain's advance!) as [autonomous-pass-grants-cleared-landings] (canvas.claims.drain-autonomy) says; it reads no ledger entry and no text for a grant."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide core-domain] :kind "guarantee" :source "judged"})
