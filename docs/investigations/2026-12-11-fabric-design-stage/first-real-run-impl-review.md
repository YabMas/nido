# The implementation review's first real run (2026-12-11)

The change under review: this stack (L1 materialize-files, L3 the implementation review, L4 the
fabric landing gate, L5 deleting the pre-fabric loop) on nido main 1a787bfa, no workstream, fukan
pin 10c5b0e4 (#59). `NIDO_HOME=~/.nido/homes/mothership bb nido:review:loop` in the worktree.

## Attempt 0 — never judged (pin 24d05cf9, before the fixes)

- 2m46s wall, exit 2: "agent after 1 reading — 684 claims at stake, 0 live, 0 judgements".
- 684 at stake was an artefact: the tip read the whole src, the base only the change's files, and a
  node's digest counts its outgoing relations — the same function read with and without its
  callees extracted digests differently. Fixed: the agenda is read off base and tip over the SAME
  files; the tip is read again over the whole src to route and judge.
- The judge and lens prompts were 2.0 MB each (every footprint listed whole); neither launch ran.
  Fixed: a footprint is listed to 12 members; judging is batched (20 claims, 4 launches at once).
- The loop said :agent, blaming the workstream's agent. Fixed: a round whose judge was asked and
  recorded nothing ends :stalled, saying so; every launch keeps a `-launch.edn`.
- The namespace node in every module claim's footprint moved with any edit in its file. Fixed in
  fukan #59 (a namespace is digested by its own forms). The agenda stayed 176: genuine for this
  change (35 claims via `nido.core.buffer/owed-direction`, 28 via `nido.ui.views/report-body`, …).

## Attempt 1 — refused before it ran (pin 10c5b0e4)

- 1m05s wall, exit 1, :stalled: all 9 judge launches `{:exit -1}`, no log. The review of a worktree
  no workstream owns runs in no Job, and `agent/launch!` refuses a call with no owner. Fixed: a
  reviewer launch opens under its clutch's operator (`:or-operator? true`), as a person's verb
  does; a launch that ran nothing now keeps its `:why`.

## Attempt 2 — ran to the end (run fabric-review-1797019228446)

- 62m56s wall (2123 s user CPU), exit 2, status :agent after 5 readings (4 acting rounds).
- At stake: 176 at round 1, 268 by the end — the fixer's edits moved more code, and moved code puts
  its claims at stake.
- Judge: 21 launches (round 1: 10 batches, 179 verdicts in ~9 min; round 2: 11 batches, 216
  verdicts in ~6 min; rounds 3–4 asked nothing new). 395 evidence records: 305 :holds and 78 :fails
  on claims, and 12 :fails on rebuttals (how a confirmed claim clears what was raised against it).
  268 distinct claims judged, 115 more than once (re-asked after the fixer moved their code). Last
  verdict per claim: 213 holds, 55 fails. Traces: mean 119, max 388 entries; the run's ledger file
  is 5.2 MB.
- Lens: 5 defects — 3 breaks, 2 missing, 0 dropped. All five are about this change's own code:
  - BREAKS `spend/loop-launches-recorded-loop-hands-it`: the review's judge, lens and fixer
    launches carry no `:loop-launch`, so accounting loses loop, round, role and attempt.
  - BREAKS `opt-in-recipe/review-runs-inside-a-wall-clock`: the new loop checks no wall clock
    between rounds and returns no :timed-out.
  - BREAKS `unit-of-work/declared-claims-land-with-the-design`: replacing the declared-vs-judged
    comparison drops a check that claim still states (the claim is the pre-fabric rule L4
    deliberately retires — a design decision, not a defect).
  - MISSING: land:check routes with an empty run, so a review's missing-claim gaps do not hold
    the landing.
  - MISSING: a lens call that throws or writes nothing reads as no defects, so a review can be
    :clean with no defect search.
- Fixer: 3 launches. Round 1 "fixed" 18 and disputed 14; round 2 fixed 2, disputed 1; round 3
  fixed 7, disputed 31. Its edits reached 35 files across the codebase (core domain, session
  engine and lifecycle, the stylesheet, clutch, recovery, …), and `jj absorb` folded parts of them
  into this stack's L3, L4 and L5, leaving L3 and L4 conflicted. All of it was reverted: the four
  layers were restored to their pre-run trees (verified identical) and the rest abandoned. The
  diffs are kept beside this run's artefacts.
- Owed to the workstream's agent at the end: 31 disputed claims (most stale on main —
  `qa-stage-drawn-or-greyed` predates the one-stage Design; `records-read-from-core-sweep` predates
  the replica; `workstream-status/index-is-rebuildable` predates the core cutover) and the 2 gaps.
  Still broken after the fixer: the two wall-clock and loop-launch claims, and two pre-existing UI
  and QA claims. Nothing was routed to the person.
- Tokens: not captured — the launch records keep no `:usage`.

## What the run says about the loop

1. **A first review judges the backlog, not the change.** Almost every canvas claim has never been
   judged, so "at stake" — the change moved its footprint — reaches claims that were already false
   on main. 78 fails; the lens's five findings were this change's, the judge's were mostly main's.
   The loop cannot tell "the change broke it" from "it was never true" without the claim's verdict
   at the base, and it sent main's backlog to the fixer.
2. **The fixer is unbounded.** It edited 35 files far outside the change to repair main's claims,
   and `jj absorb` put those edits into the change's own layers. A fixer should repair only what
   the change broke, in code the change touched; anything else is a finding for the person.
3. **fix! loses the working copy.** `jj new` from an empty undescribed working copy abandons it, so
   `jj edit orig` returns to nothing; the fixer's later edits were snapshotted into the stack's own
   commits.
4. **Cost.** 63 minutes and 21 judge launches for a 176-claim change; traces of ~120 entries make
   the ledger grow ~10 KB a verdict.
5. **What works.** Batching, launch records and the operator owner made the judge answer; the lens
   found five real gaps in the change itself and dropped nothing; routing sent each item to one
   actor; disputes came back with reasons.

## After attempt 2: what changed (in L3 and L4)

- A claim failing at the tip goes to the fixer only if it held at the change's base
  (`base-verdicts!`, read over the whole base tree with the ledgers; asked of the judge there once,
  recorded as evidence traced at the base's digests). One failing at the base too is pre-existing:
  never the fixer's, never owed, no hold on the landing — counted, and listed with its reason in
  `<run>/pre-existing.edn`.
- The fixer edits the change's own files alone (anything else is undone) and keeps a blank working
  copy as its own; a lens that answers nothing ends the review :stalled; the review runs within a
  wall clock and ends :timed-out; launches carry their loop launch and `:usage`; the landing reads
  the newest review of the change as it is and refuses on its gaps or a silent lens.

## Attempt 3 — the base split working (run fabric-review-1797090922613, main 2c8d117c)

- 30m40s wall (1982 s user CPU), exit 2, :agent after 5 readings.
- 178 claims at stake, 143 live, 112 judgements recorded; 33 found failing on main too, reported as
  a count and `pre-existing.edn`, never owed and never sent to the fixer.
- Launch usage now recorded (codex estimates): judge launches 36k–149k tokens, the lens 179k.
- Owed: one dispute — `trail-record/trail-claims-optional` still described review finding rows,
  which a fabric review no longer has (restated in L5). Still broken after the fixer:
  `catalog-publish/landing-names-its-revision` — the landing gate compared a keyword project name
  with the registry's string and dropped the workstream (fixed in L5).
- Fixer: 4 launches, every edit inside the change's files (the bound held, nothing reverted). Its
  net edits were small and mostly right (the name comparison, the base reading deleted files, the
  lens looking again after a fix) and were ported by hand; one was wrong (re-adding the ledger's
  check of review rows' :claims, which no longer exist) and one was a policy change (an unaccepted
  assumption holding the change), left out: as in the Design stage, an assumption the person has
  not yet accepted is theirs to answer and does not hold the change. But `jj absorb` folded the
  edits into four commits and left L4 conflicted, so the stack was restored to its pre-run trees;
  the fixer now keeps its repair as one commit of its own for the author to fold.

## Attempt 4 — stalled on a fix the fabric could not see (run fabric-review-1797103845369)

- 32m30s wall, exit 1, :stalled. 8 judge launches, 4 fixer launches; the lens answered.
- `catalog-publish/landing-names-its-revision` stayed failing through every round. Its failing
  evidence (attempt 3, `impl-e1850a0d-ev-1797091904215-33`) blamed `claims-check`'s project-name
  comparison, but its 36-entry trace held only what `[gate! land]` reaches, and `claims-check` is
  not among them: the landing runs the check as a process (`bb nido:land:check`), not a call. The
  fix (in `claims-check`) moved nothing the evidence was traced at, so the evidence stayed valid,
  and the fixer, three times, answered "already fixed, edited nothing". Loop fix (L3): a claim the
  fixer reports as holding while writing nothing for it goes back to the judge once, for a fresh
  verdict at the current digests.
- One fixer launch also (i) recorded the lens-raised claims in the outcome so the landing routes
  them (kept, in L3/L4) and (ii) made an unaccepted assumption hold the change (dropped, as in
  attempt 3; the claim `unit-of-work/landing-holds-what-the-change-put-at-stake` restated to say an
  unaccepted assumption does not hold the landing). Its "Review repairs" commit was folded by hand
  and abandoned.
- Second defect: when the final tip reading failed, the review routed nothing and read as clear.
  Fixed in L3: `read-change!` returns the reading's error and the review ends :undecidable.

**Follow-up (not in this stack): the claim's reads are incomplete.** The judge was right to look at
`claims-check`: the claim's text commits to it ("the check takes its workstream from the landing's
cwd"). Its `:reads [gate! land]` do not reach it, because the reach is a subprocess the call graph
cannot follow. So the evidence was in scope and the footprint short. Either the claim reads
`claims-check` too, or the sentence moves to a claim owned by the check. The fabric did not notice
a judgement leaning on code outside its trace — the same gap as the Claim<T> spec's open Q-c (a
footprint that gains members after judgement is not noticed); the rejudge only papers over it.

## Attempts 5–14 — to a converged review

Each attempt ran on the stack as the previous one's findings left it; each finding was fixed in the
layer it belonged to, a fixer's "Review repairs" commit read and folded by hand. Attempt 9 is the
run the thread also called attempt 10.

| # | run | ended | at stake / live | judgements | pre-existing |
|---|---|---|---|---|---|
| 5 | fabric-review-1797113247452 | :agent | 178 / 144 | 6 launches | 33 |
| 6 | fabric-review-1797153856756 | :stalled — the core was down | 183 / 142 | 0 | — |
| 7 | fabric-review-1797164453825 | :agent | 184 / 144 | 35 | 34 |
| 8 | fabric-review-1797171552617 | :undecidable — the core was down | 0 / 0 | 0 | — |
| 9 | fabric-review-1797183809353 | :agent | 197 / 158 | 87 | 37 |
| 11 | fabric-review-1797198473974 | :agent | 239 / 182 | 195 | 51 |
| 12 | fabric-review-1797200528579 | :stalled | 241 / 187 | 62 | 53 |
| 13 | fabric-review-1797201621358 | :agent | 241 / 184 | 10 | 53 |
| 14 | fabric-review-1797203026798 | **:converged** | 242 / 189 | 11 | 53 |

What each found, and what changed for it:

- **5** — the lens: the new verb ignored the project's configured `:reviewer`, and exited 0 when its
  :review entry was refused. Both fixed, each a claim owned by `review-cmd`
  (`tasks.nido-envision` adopted as Module nido-envision for it). A loop defect seen in the run: a
  claim the lens raised that the base does not declare was sent to the base's judge with an empty
  statement (three launches answering "the named Claim is absent"); a claim with no base row is
  now the change's own. The fixer read source roots from `deps.edn :paths`.
- **6** — every launch refused: the core was being upgraded by other sessions' landings (about ten
  releases that day). The run still printed some 30 claims "still broken after the fixer's rounds"
  — stale evidence nobody had looked at again. A launch the core never ran (`launch/*refused*`)
  now ends the round :undecidable naming the outage, routing nothing; the fixer is not launched.
- **7** — the lens: fabric reviews were missing from the review trend (`fabric-review-` run ids),
  and the review claim was released before the :review entry was appended. Both fixed and
  claimed. The fixer: the base read against main@origin as well as local main; `change-key`
  counting presence, kind and mode; outcomes written atomically and an unreadable one refusing
  the landing; gaps surviving a later failed reading.
- **8** — the core was down again; the new outage path reported it as designed.
- **9** — an undeclared public `append-entry-holding-claim!`; an `:agent` review still offered
  Land (`pipeline/of` ignored the disposition — now `:review-owed`, next `:address-findings`); a
  review that threw or died left its stream :running (ended :failed on a throw; intake ends
  dead streams :abandoned again, the sweep the deleted reconcile used to run); the claim fence
  was a read then a write — the core now decides `:append-entry :holding <run>` in one step.
  Between 9 and 11 the suite went red on the host's `:fukan-pin` alias being renamed to `:fukan`;
  the fabric tests now fall back to `design/default-design`'s command.
- **11** — the conductor brief gave `:findings-open` the review's direction (one direction per
  position now); `qa-stage/qa-gates-the-candidate` "still broken" with no reason recorded: the
  fixer had moved `:qa-failed` above `:review-owed` and back again, between two claims that
  contradicted each other. Decided: a failed walk first, `:review-owed` above owed QA; both
  claims restated. The fixer: a claim the change redefined is never pre-existing.
- **12** — a forked workstream's tip overlaid only its own delta, not the parent's unlanded one
  (`ev/design-delta` now). The fixer had turned the bounded stream-end retry into retry-forever;
  dropped, the claim restated: past three minutes the stream is left to intake's sweep.
- **13** — a claim whose base classification went unanswered was still sent to the fixer; it is
  now nobody's to repair, asked of the base again, and the review ends :stalled naming it. The
  fixer bounded each end and the claim's release on a daemon thread.
- **14** — converged. Its fixer extended the unanswered-base rule to the round cap and the wall
  clock. land:check on the exact tree it reviewed, before anything was folded:
  `land:check ok · the code obeys nido's declared design` and `land:check ok · the fabric holds
  every claim this change put at stake (242 — 53 failing on main already) on this tree`. Full
  suite 4650 tests, 0 failures.

**The landing went past a review-key refusal.** Rebased onto main 8592f147, the stack conflicted
only with main's vocabulary renames (`:ProjectName` → `:project/id`, `:WorkstreamId` →
`:workstream/id`) and a fix main had made to the same test fallback; resolving them edited files
of the change, so attempt 14's outcome no longer matched the tree, and land:check refused —
`what this change put at stake is not clear on this tree — no review has seen the change as it
is`, listing 85 claims, most moved by main's own renames. The suite (4650 tests, 0 failures) and
design:check were green. The stack landed as aa92379b under the person's waiver of that gate,
because the rebase renamed vocabulary and changed no behaviour.

What the runs say about the loop:

- **The fixer ran tests through raw `bb -e` three times** (attempts 5, 11 and 14), believing
  `bb nido:test` refuses. Bare `bb nido:test` from a session worktree runs that project's
  declared `:test-command`, and the nido project declares none, so it refuses there; only
  `:suite :own` or `:namespaces '[…]'` run nido's own suite. The fixer's prompt names neither.
- **A fixer facing two claims that contradict each other flip-flops** between them and leaves one
  "still broken" with no reason; only a person can say which claim gives.
- **Any rebase that touches the change's files voids the review**, by design of the change key; a
  vocabulary rename on main is enough.

## The backlog: the 55 claims whose last verdict failed in attempt 2

Seed for the work that follows this stack. Each with the judge's reason as it was recorded. Most
were judged on main's code as the change left it untouched; a verdict from rounds 2–4 was read on
a tree the (reverted) fixer had edited, so a few reasons cite code that is not on main.

- `auto-rebase/rebase-owed-is-state` — The state, rebase eligibility and paired ledger events are implemented, but domain.clj:2247 also refuses a non-string or blank :commit with :note-needs-project-and-commit. This contradicts the unqualified assertion that nothing about the commit causes refusal.
- `background-boot/a-failed-boot-is-kept-and-cleared` — The guarantee excludes no throwable, but ordinary Errors escape its cleanup: engine.clj:507 rolls back only Exceptions or admission lease signals; lifecycle.clj:616 records only Exceptions, and up! likewise clears placeholders only for Exceptions or lease signals.
- `background-boot/addressable-before-services` — lifecycle.clj:917 open! calls start-session! synchronously for an already-live runtime; joining can restart its services when the requested profile needs missing services. Also, up! writes a profile snapshot only for a newly created worktree, leaving existing unprofiled worktrees without one.
- `background-boot/blocking-up-is-the-default` — The blocking default holds, but the stated TUI call paths are stale: tui.clj:589–600 routes both up and add through work/start!. work/new! no longer exists.
- `baseline-on-demand/acceptance-evidence-recorded` — The raised objection remains true: the current review implementation and tests lack judge-checks-only-premises and refuted-premise-narrows-resurvey machinery, and bb.edn exposes neither review:replay nor review:prompts. The complete claimed evidence contract is absent.
- `clutch/split-conserves-workstreams` — The declaration promises the split without its current storage limitation. nido_clutch.clj:1093 refuses any source home containing core/murmur.db because streams cannot yet move between clutches, even when the stated running-process and source-sharing conditions are satisfied.
- `component-catalog/blocks-are-addressable` — The raised objection remains true: views.clj publicly defines shell, fleet-card, pickup-bar and workstream-pane beyond the claimed export set. src/nido/ui/catalog/chat.clj:196 calls views/shell in production.
- `component-catalog/one-token-block` — nido.ui.stylesheet holds neither the token declarations nor a :root block: stylesheet.clj:783–791 reads resources/nido/tokens.edn, and libraries/ui/style.clj emits :root. Class rules also live elsewhere, including components/dialog.clj:50 and components/ask.clj:381.
- `core-cutover/arrivals-open-units` — work/enqueue-inbox! creates an identity and appends :stage-set :incoming, but never issues :record-arrival. Thus queue-mode fires put no arrival in the conductor's inbox. expire-stale! also determines expiry from ledger stage and creation time, rather than core inbox state (src/nido/coordinator/work.clj:3949–4003).
- `core-cutover/handover-wakes-are-capped` — The reported sorted-name counterexample is fixed: buffer/start appends owed workstreams per change. However, buffer/wakes additionally withholds wakes during backoff, including personal input, and wake withholds a missing spec. Thus eligible wakes are not invariably issued immediately or whenever cap room exists.
- `core-cutover/one-coordination-writer-work-records` — The raised objection remains true: core/domain.clj:224 reads design, clearance and retraction ledger rows in code-held, and job-start applies that restriction. core/buffer.clj also directs execution from the recorded arc.
- `core-cutover/person-acts-by-command` — Person actions still append coordination entries: work.clj:4114 renew-refused-landing! and :4430 answer-refusal! append :landing :renewed directly, outside the person's keyed core command.
- `core-target/workstream-composes-units` — domain/empty-state and the :unit-opened fold give units jobs and goals but no ledger of their own; :entry-appended writes the workstream's single :ledger. The landing-order, closure and consolidated-ask mechanisms exist, but the per-unit-ledger assertion does not.
- `dash-sidebar/sidebar-width-stated-once` — The widths are declared in resources/nido/tokens.edn under :layout, not in ui-stylesheet. The intended state-following behavior does hold: stylesheet.clj:314,352,381–385 makes the base and side-chat grids read the shared width variables.
- `dashboard-read-path/history-read-once-per-request` — records.clj:97 uses replica/derived. replica.clj:29 retains derived values in a process-wide atom, and :481 reuses them across requests when the prefix stamp is unchanged, contradicting the prohibition on retaining earlier request values.
- `factory/factory-vocabulary` — The live core uses Job, Attempt and UnitOfWork rather than Run/Turn entities, but its commands, events, store and API provide no Recipe or Pipeline entities. Those names appear in declarations or explanatory prose, not the claimed core interfaces.
- `factory/flow-snapshot-and-lookback` — The raised objection remains true. Factory entry 184 records the December 9 snapshot and December 23 due date, but no matching executable look-back schedule or landing check was found in the watches, local schedules or landing implementation.
- `factory/whole-request-admission` — The raised objection is true. buffer/machine-scope? recognizes only memory and CPU; platform/test_slot.clj explicitly keeps its gate separate. Conductor wakes and review claims are also decided separately from Job Request admission.
- `jj-floor/jj-on-the-floor` — The landing also runs jj through independent wrappers: change/one-commit uses src/nido/session/change.clj:67's jj!, and lifecycle/advance-remote! uses src/nido/session/lifecycle.clj's own jj!.
- `no-pr-landing-arc/landable-is-the-landings-question` — Its stated exceptions omit landing refusal. At pipeline.clj:772, a current refusal places an otherwise landable standard workstream at :landing-refused, even with none of the listed exceptions deciding and an unspent merge grant.
- `no-pr-landing-arc/no-pr-step-without-a-pr-landing` — The no-draft-PR guarantee holds, but the promised :land next stage does not always hold. A current landing refusal with a standing review yields :clear-refusal or :answer-refusal, despite none of this claim's listed overriding conditions deciding.
- `opt-in-recipe/review-runs-inside-a-wall-clock` — The raised deadline gap remains true. In src/nido/review/implementation.clj:524, review! neither checks a wall-clock deadline between rounds nor returns :timed-out. src/tasks/nido_envision.clj:317–334 neither forwards :wall-clock nor binds launch/*deadline-ms*. Its as-review-job instead budgets the outer Job for the requested clock (default 2h) plus 15 minutes. Further rounds can therefore start after the review clock expires, without the promised :timed-out result for escalation.
- `project-landing/land-gate-grants-never-ships` — work.clj:600 also offers Land at an ungranted :landing-refused position. core-resolve! at :4203 appends :landing :renewed before granting merge, contradicting both the stated position restriction and no-ledger-entry guarantee.
- `qa-stage/qa-is-readable` — The governing-design condition is outdated for drain slices. src/nido/coordinator/record/standing.clj:837–915 selects their plans by recipe version, even with no governing design; show* then prints :product or :none and that plan instead of unclassified. slice_qa_test.clj explicitly covers this behavior.
- `qa-stage/qa-stage-drawn-or-greyed` — The raised objection remains true: pipeline/unit-stages is [:intent :design :implementation :qa], not the claimed five-stage spine. stage-of-kind groups :baseline and :baseline-review under :design (src/nido/coordinator/lane/pipeline.clj:254,320).
- `qa-walk-report/screenshots-owned-by-record` — The raised direct-fetch/store bypass is fixed: src/tasks/nido_clutch.clj:170–188 uses the record wrappers for QA screenshots. However, its kept-binary declaration at line 1387 still names "qa/screenshots", contradicting sole ownership of the root's name.
- `reboot-revive/revive-owed-per-workstream` — work.clj:4820 person-session prefers the runtime's registered session, then the workstream's activation session, and otherwise only a sole candidate. It neither selects the newest eligible session nor guarantees a revive when several eligible sessions exist, contrary to the claim.
- `records-in-core/checks-before-the-command-core` — domain.clj:2570 rejects :append-entry with kind :generation as :a-generation-opens-by-its-own-command, even with valid identity, shape and seq. That is an additional semantic check.
- `records-in-core/records-read-from-core-sweep` — work/refresh-project uses over-project, but core/replica.clj sync! can issue a stamps request followed by individual state requests or a bulk request. Reading a project's states is no longer guaranteed to take one request.
- `retraction-model/retracted-position-advises-its-own-repair` — pipeline.clj:900 maps :premise-retracted to :design in :authoring mode, rather than a stage that writes a replacement baseline.
- `review-in-core/dead-loop-ends-by-lapse-tree` — reap-ended! checks ended streams and live claims, including the parent run for re-surveys. But src/nido/review/tree.clj:35's remove-reading! removes trees without either check; clutch migration calls this unrestricted removal path.
- `review-in-core/review-claim-in-core` — src/nido/core/domain.clj:1404 returns the stored claim regardless of expiry; :renew-review-claim at 1436 permits renewal after expiry until an explicit lapse commits. Expiry alone does not end ownership.
- `send-back/send-back-withdraws-the-asks-verb-hands-asks` — send-back* returns a refusal map rather than exiting non-zero (src/tasks/nido_workstream.clj:928). Only send-back-cmd prints the refusal and exits 1.
- `send-back/the-conductor-decides-and-records` — buffer/brief contains the required rules, but drain-brief omits both send-back-before-rework and never-ask-whether-to-land. conductor-spec-fn selects that alternate brief for drains, contradicting 'Every brief'. tell* and person-says! do append no ledger entries.
- `session-recovery/restore-says-what-happened` — restore.clj:130–136 excludes held failures from outcomes and throws when every owed failure is held. A mixed cause therefore records no outcome for some still-owed failures; restore_test explicitly covers that omission.
- `silent-stall/recorded-events-fold-as-before` — src/nido/core/domain.clj:1112 also calls landing-refused-under. That function at 532 updates open units' :landing-refused-under and :landing-refusals for refused or ejected landing entries, beyond changing the ledger index.
- `silent-stall/stall-needs-you-as-error-four-waits` — src/nido/coordinator/work.clj:669 assigns :waits-on :watch when the core holds an open watch. Observations therefore carry a fifth deliberate wait.
- `slack-ticket-filing/one-text-per-reader` — The filed page does not remain product-only: work.clj:3169 appends analysis-sections to its engineering-notes toggle when apply-proposed! accepts a product proposal.
- `spend/loop-launches-recorded-loop-hands-it` — src/nido/review/envision.clj:501 and src/nido/review/implementation.clj:377 call run-reviewer! without :loop-launch. implementation/fix! likewise calls agent/launch! without it. Their loop, round, role and attempt metadata therefore never reaches launch!.
- `strata-seats/generation-opened-by-person` — src/nido/coordinator/record/workstream.clj:2389 accepts no caller-supplied guard. open-generation! directly observes execution state through activity/held? and activity/read-live, contrary to the claim.
- `strata-seats/generation-opened-by-person-verb` — src/tasks/nido_workstream.clj:804 calls open-generation! with only project, workstream and payload; it hands down no guard. The live-review refusal is instead implemented directly under the ledger's append lock in src/nido/coordinator/record/workstream.clj:2389.
- `strata-seats/inherited-record-names-crossing` — The raised objection remains true. workstream.clj:1855 enforces first-design supersession, but tasks/nido_envision.clj:48 reads only the governing design and intent; envision/read! builds no supersession-lineage reading carrying earlier designs, decisions or grants.
- `strata-seats/recut-proposed-by-anyone` — src/nido/coordinator/record/workstream.clj:2487 also permits :recut through appending!'s :append! callback, accepting caller-stamped :by. Therefore append-stamped! is not its exclusive writer.
- `strata-seats/running-sessions-join-at-landing` — The current landing path in src/tasks/nido_land.clj:1148 reloads or upgrades nido without migrating every running session. engine.clj:251 preserves registry instance ids, and lifecycle.clj:586 reuses recorded runtime keys; legacy runtimes are not universally moved.
- `strata-seats/runtime-per-workstream` — Automatic adoption and immediate migration of an existing session are absent. core/domain.clj:1228 refuses :session-cwd on :open-unit; lifecycle.clj:574 selects the supplied key, existing runtime key or session name. Moving runtimes requires an explicit start with the destination key.
- `strata-seats/session-own-working-copy` — src/nido/session/engine.clj:622 excludes members requesting no services from code-members. Checkout creation, joins, departures and sync merge only that subset, contradicting the promise to merge every member's working copy and propagate every member's changes.
- `surface-read-model/casualties-held` — The held copy and fallback exist, but the 30-second bound does not. work/sweep! refreshes and persists every project sequentially before reading casualties; a long project refresh delays casualty replacement beyond 30 seconds.
- `surface-read-model/refresh-paths` — work/refresh-project* refreshes core membership, entries and session liveness, but maintains no project Notion-facts value, watched-page rows or coverage selection. refresh-selected! accepts a workstream id, with no bare-page refresh path. over-project also no longer guarantees one core request.
- `trail-record/trail-claims-name-cited-design` — src/nido/coordinator/record/workstream.clj:1209 limits claims checks to :layer-completed, :implementation-completed and :qa-plan. Review finding rows permit :claims, but :review is excluded and named-claims never examines its rows.
- `ui-library/stylesheet-assembled-at-registry-time-one-owner` — Rules outside block registrations have additional owners. components/control.clj owns its control rules, which stylesheet.clj:791 merely appends; canvas.ui.surface/ui-stylesheet explicitly describes that ownership. libraries/ui/style.clj also supplies its own layout rule, and libraries/ui/catalog_page.clj:217 emits its own catalog chrome rules.
- `ui-principles/prose-is-proportional` — The raised objection is fixed: .hold .hb and .md now use --measure. However, error-block's explanatory paragraph (views.clj:679) has no reading measure, and pane environment errors (views.clj:1784) use .error-msg, which explicitly truncates text (stylesheet.clj:61–63).
- `watches/every-watch-lapses` — The duration bounds hold, but src/nido/core/domain.clj:1614 checks the condition before the lapse. If both hold at the lapse, watch-fires returns :fired rather than :lapsed.
- `watches/retry-sets-watch` — src/nido/core/domain.clj:1809 accepts retries whose desired session state is :stopped or :destroyed with only :provision-retried, even without an existing readiness watch. The claim omits this exception.
- `workstream-status/answers-are-recorded` — The raised objection remains true: pipeline.clj:1413 restricts placement to generation/current-span before unanswered-blocker runs. Earlier-generation blockers disappear from placement without an answer.
- `workstream-status/index-is-rebuildable` — The raised objection remains true: workstream.clj:117 reads index rows from core state, and index-row/commit-entry! at 1762 and 2097 commit metadata through core events. No entry-directory reconstruction or frozen-row arrangement remains.
