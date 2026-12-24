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
            [canvas.tasks.nido-workstream :refer [entry-add* pr-land*]]))

(Claim merge-grant-lands-own-pr
  "In a unit turn the core runs, refusal admits nido:workstream:pr:land when the turn's workstream holds an unspent :merge grant in its core state, read through core-api, run in the unit's own working copy, when the command names no PR or names one own-pr answers for that workstream; refusal reads no landing procedure — whether a landing needs a PR is pr-land*'s to decide [pr-land-lands-only-own]. Without that grant, when the core state cannot be read, in a conductor turn, run in any other directory or one the gate cannot read, or naming a PR own-pr does not answer, refusal refuses it as the person's act; and refusal reads no ledger entry for the grant."
  {:evidence "round" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim pr-land-lands-only-own
  "pr-land* lands, through lane-landing's land!, only for the workstream of the session it runs in — in a turn the core runs, refusing a directory that is no session of the turn's own workstream — and where names-pr? answers true only a PR record-workstream's own-pr answers for that workstream; a session on no workstream, or where a PR is required one that workstream has no :github ref for — another number, another repository — is refused, and nothing reaches land!; where a PR is required and the command names none while the workstream records no :github ref, land! is reached with no PR and refuses it, changing nothing, as having nothing to land."
  {:evidence "test" :owner pr-land* :reads [pr-land*] :kind "guarantee" :source "judged"})

(Claim raw-merge-never-granted
  "No grant admits a :gh-pr act: in a turn the core runs, refusal refuses a gh pr merge, a gh or gh pr verb the gate cannot read, and a gh api write that may merge a pull request whatever grants the workstream's core state holds, and names nido:workstream:pr:land when that state, read through core-api, holds an unspent :merge grant."
  {:evidence "round" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim grant-spent-by-its-landing
  "Whether a grant is held, and when it is spent, is core state core-domain decides from core events, never from the report vocabulary and never by reading ledger entries: a :merge grant is spent when the core records a unit of its workstream merged, and any grant is spent by a :spend-grant command naming it, refused where it is not held — which the intent verb sends for the :intent grant [grant-spent-by-its-intent]."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim grant-spent-by-its-intent
  "An :intent that entry-add* appends in a unit's turn on that workstream spends the :intent grant that admitted it: entry-add* sends the core one :spend-grant, keyed by the intent's ledger seq. A core that does not answer leaves the grant held, and entry-add* says so."
  {:evidence "round" :owner entry-add* :reads [entry-add*] :kind "guarantee" :source "judged"})

(Claim grant-spent-by-its-landing-closed-set
  "What may be granted is one closed set in the report vocabulary, which both the option and the answer schema enumerate."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim grants-from-the-persons-words
  "core-domain admits a grant into a workstream's state only from a :give-grant core command naming a kind that workstream does not already hold; it reads no ledger entry and no text for a grant. Who may send that command is not the domain's to check: the commit gate refuses the verbs that send it in a turn the core runs, and nido's own passes send it only as [autonomous-pass-grants-cleared-landings] and, for a landing that failed, [failed-landing-renewed-to-a-cap] (canvas.claims.drain-autonomy) say."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide core-domain] :kind "guarantee" :source "judged"})
