(ns canvas.claims.merge-grant
  "The claims the merge-grant design commits nido to: a person can hand a seat the landing of its
   workstream's own pull request, once, and the seat lands it instead of escalating.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.agent :refer [launch!]]
            [canvas.coordinator.lane.landing :refer [land!]]
            [canvas.coordinator.record.workstream :refer [own-pr record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.core.api :refer [core-api]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.turn :refer [core-turn]]
            [canvas.tasks.nido-commit-gate :refer [nido-commit-gate refusal]]
            [canvas.tasks.nido-workstream :refer [entry-add* pr-land*]]
            [fukan.fabric.claim :refer [Rely]]
            [fukan.fabric.justification :refer [Justification]]))

(Claim merge-grant-lands-own-pr
  "In a unit turn the core runs, refusal admits nido:workstream:pr:land when the turn's workstream holds an unspent :merge grant in its core state, read through core-api, only as the command's one landing, written plainly and run in the unit's own working copy — `nido workstream:pr:land`, the program by its name or as /usr/local/bin/nido and the verb with or without `nido:`, or `bb nido:workstream:pr:land`, with `--config`; its own options written out, nothing set for it but NIDO_HOME and NIDO_MACHINE as the clutch's own, opened by nothing or by one `cd` to a directory written in full and `&&`, and followed by nothing but what keeps its output or shows it again (a file, tee, tail, cat, an echo of its exit code), the whole on one line in a fixed set of characters — when it names no other workstream, and no PR or one own-pr answers for its own; refusal reads no landing procedure — whether a landing needs a PR is pr-land*'s to decide [pr-land-lands-only-own]. Without that grant, when the core state cannot be read, in a conductor turn, run in any other directory, or naming another workstream or a PR own-pr does not answer, refusal refuses a landing written in that form as the person's act, and one that begins with one of these and the verb but goes on in any other way too; and refusal reads no ledger entry for the grant. Where a landing it admits really runs, pr-land* checks for itself [pr-land-lands-only-own]. An act written any other way is outside this promise: the gate stops an agent's slip, it is no wall against one that hides an act."
  {:evidence "round" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim pr-land-lands-only-own
  "pr-land* lands, through lane-landing's land!, only for the workstream of the session it runs in — in a turn the core runs, refusing a directory that is no session of the turn's own workstream, and in a unit's turn one that is not that unit's own working copy as the core records it — and where names-pr? answers true only a PR record-workstream's own-pr answers for that workstream; a session on no workstream, or where a PR is required one that workstream has no :github ref for — another number, another repository — is refused, and nothing reaches land!; where a PR is required and the command names none while the workstream records no :github ref, land! is reached with no PR and refuses it, changing nothing, as having nothing to land."
  {:evidence "test" :owner pr-land* :reads [pr-land*] :kind "guarantee" :source "judged"})

(Claim raw-merge-never-granted
  "In a turn the core runs, whatever grants the workstream's core state holds, a pull request merge written out as a command of its own in one of these forms is refused by refusal: `gh pr merge` with its options, `-R <repository>` before `pr` or after `merge` among them; `gh api` with `-X PUT` or `--method PUT` on a pull request's `/merge` path; and `gh api graphql` with a query that holds mergePullRequest, enqueuePullRequest or enablePullRequestAutoMerge. A command of its own stands on a command line that is one line of simple commands joined by nothing but `;` and `&&`, a `cd <directory>` among them. Each begins with its program and is made of nothing but plain words, of letters, digits and the characters `- _ . / : = @ , +`, and of strings in single or double quotes, each a word or part of one, that hold no `$`, backquote, backslash or `#`; the words that name the program and its act stand unquoted. A command line with anything else in it is outside this promise. The refusal names `nido workstream:pr:land` when that state, read through core-api, holds an unspent :merge grant. An act written any other way is outside this promise: the gate stops an agent's slip, it is no wall against one that hides an act."
  {:evidence "round" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim an-agent-lands-only-under-its-workstreams-grant
  "An agent nido launches, other than the person's own chat, lands or merges only under an unspent grant of its workstream. refusal reads what the agent runs as from the stream its environment names [agents-are-told-their-stream]: it admits a landing on a grant of the workstream named there and on nothing else, so an agent told a stream that is no workstream, or a background run's, is refused them. Only an environment that names no stream is read as the person's own. The landings it speaks of are those written in the form [merge-grant-lands-own-pr] gives, the merges those [raw-merge-never-granted] promises to refuse. An act written any other way is outside this promise: the gate stops an agent's slip, it is no wall against one that hides an act."
  {:evidence "test" :owner refusal :reads [refusal launch! core-turn] :kind "guarantee" :source "judged"})

(Rely agents-are-told-their-stream
  "Every agent nido launches, in a turn of the core or by a call of launch!, finds in its environment
   the stream its Job is on: its workstream's or its background run's, or its clutch's operator
   where it was started outside both."
  {:owner refusal :reads [launch! core-turn] :source "judged"})

(Claim a-called-agent-is-told-its-stream
  "launch! names the stream its Job is on in the environment of every agent it starts — NIDO_CORE_WORK for a UnitOfWork's, NIDO_CORE_WS for any other, a workstream's or its clutch's operator's — whatever the caller's :env says; only a call that says :tell-job? false, which a test suite's command does and no agent call, is told none."
  {:evidence "test" :owner launch! :reads [launch!] :kind "guarantee" :source "judged"})

(Claim a-turns-agent-is-told-its-stream
  "Every turn the core starts, whatever its executor, finds in its environment the stream it runs on: NIDO_CORE_WORK for a UnitOfWork's, NIDO_CORE_WS for a workstream's."
  {:evidence "test" :owner core-turn :reads [core-turn] :kind "guarantee" :source "judged"})

(Justification discharge-agents-are-told-their-stream
  "An agent nido launches is one launch! starts or one a turn of the core runs, and each is told the
   stream its Job is on, so every one finds it in its environment."
  {:owner refusal :form "discharge" :target agents-are-told-their-stream
   :premises [a-called-agent-is-told-its-stream a-turns-agent-is-told-its-stream]})

(Claim grant-spent-by-its-landing
  "Whether a grant is held, and when it is spent, is core state core-domain decides from core events, never from the report vocabulary and never by reading ledger entries: a :merge grant is spent when the core records a unit of its workstream merged, and any grant is spent by a :spend-grant command naming it, refused where it is not held — which the intent verb sends for the :intent grant [grant-spent-by-its-intent]."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim grant-spent-by-its-intent
  "An :intent that entry-add* appends to a workstream that states a goal already, in a unit's turn on it that holds the person's :intent grant, spends that grant: entry-add* sends the core one :spend-grant, keyed by the intent's ledger seq. An :intent admitted without the grant spends none. A core that does not answer after the append leaves the grant held, and entry-add* says so."
  {:evidence "test" :owner entry-add* :reads [entry-add*] :kind "guarantee" :source "judged"})

(Claim the-persons-goal-is-changed-by-the-person
  "In a turn the core runs, entry-add* replaces a workstream's goal without the person's :intent grant only in a turn of that workstream, and only a goal whose index row says an agent wrote it and nobody approved it, and which the person has not made theirs since. They make an agent's goal theirs by approving it: by any grant given there, a Land included, or in their own words, which count as an approval only where they name the goal, then whatever they say of it, or where the core no longer holds what an answer said. Anything else they say there does not make it theirs: the agent works it into the goal, and asks for no grant to do so. A goal they wrote or approved, one whose row does not say who wrote it, and a second goal beside the first need the grant, held by the unit whose turn it is; without it, or when the core does not answer, entry-add* refuses and appends nothing. What the person said and granted is what the core held when entry-add* read it, before the append. The goal replaced stays on the ledger, named by the new one's :supersedes."
  {:evidence "test" :owner entry-add* :reads [entry-add*] :kind "guarantee" :source "judged"})

(Claim an-agents-goal-says-so
  "entry-add* marks an :intent on its index row as an agent's and unapproved exactly when a turn the core runs writes it without the person's :intent grant. The goal's text cannot carry the mark, so no writer sets it or leaves it out."
  {:evidence "test" :owner entry-add* :reads [entry-add*] :kind "guarantee" :source "judged"})

(Claim grant-spent-by-its-landing-closed-set
  "What may be granted is one closed set in the report vocabulary, which both the option and the answer schema enumerate; what answering a question may hand over is that set without :merge. The write contract refuses a blocker or a conductor's escalation with an option whose :grants holds :merge, and a :blocker-answered whose own does; one written before that rule still reads."
  {:evidence "test" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim grants-from-the-persons-words
  "core-domain admits a grant into a workstream's state only from a :give-grant core command naming a kind that workstream does not already hold; it reads no ledger entry and no text for a grant. Who may send that command is not the domain's to check: the commit gate refuses the verbs that send it in a turn the core runs, and nido's own passes send it only as [autonomous-pass-grants-cleared-landings] and, for a landing that failed, [failed-landing-renewed-to-a-cap] (canvas.claims.drain-autonomy) say."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide core-domain] :kind "guarantee" :source "judged"})
