# Fabric rollout plan

*Draft, 2026-12-04; revised 2026-12-05 after phase 0. Plans the first execution of `fabric-model-v0.7.md`. Section 7 cuts the work into workstreams and is the current order of work.*

## 1. The pilot and why

**Goal of the pilot:** rebuild nido's design → implementation loop on the liveness tier, so that a small change to a reviewed design costs work in proportion to the change.

**Why it is expensive today.** Before a design is cleared, nido already settles per claim. After clearance, everything is keyed on the design's ledger `:seq`: the clearance, the invalidating verdict, every trail record (layers, diff review, PR, QA plan and walks). Any change, even a reworded claim, needs a superseding design, which is a new seq. Then:

- clearance does not carry, and the full design round reruns;
- every trail record under the old seq is superseded and owed again;
- the design verdict reruns, and the prior verdict is not offered to it.

Measured on `brian/ws-20261018-90ecac` (574 entries, 143 designs, 184 decisions):

- of 142 consecutive supersessions, 77% changed at most 2 of roughly 17 to 36 claims, and 16 changed nothing;
- one cleared design had 1 claim reworded "with no change of meaning" and 29 identical: it cost 2 decisions and 1 run, and then the diff review, verdict, implementation-completed, PR, QA plan and QA walk again.

**What the fabric changes.** Nothing is keyed on the design as a whole. A verdict is recorded per claim, with a trace of what it read. A design is cleared when its claims are live, which is derived. A reworded claim invalidates exactly the verdicts whose trace contains it. Trail records become evidence with their own traces, so a review of code that did not move stays valid.

**Two pilot subjects, because no single one has everything.**

| Subject | Has | Lacks | Used for |
|---|---|---|---|
| brian's ledgers (`ws-20261018-90ecac`, and `ws-20261125-c094c2` as a complete arc to merged) | real history at scale | a canvas | replay (phase 0) |
| nido's own canvas (258 modules, 889 claims, `fukan check` green) | claims as fukan instances, a claim vocabulary of its own | its ledger on this machine | live shadow run (phase 3) |

> **Phase 0 is done: see `fabric-phase-0-report.md`.** It corrects this section in three ways. Settlement per claim is not switched off by clearance; what is keyed on the whole design afterwards is the clearance and the trail. The trail was never redone without a change, so its avoidable share cannot be sized from today's ledger. And per-claim keys are the smaller lever: under the pessimistic rule 14% and 20% of post-supersession judgements would have carried, against 56% and 52% keyed on claim content alone. Section 6 lists what follows from it.

## 2. Phases

Each phase has an exit criterion. A phase that fails its criterion changes the model document before the next phase starts.

### Phase 0 — Replay: measure before building

Replay the two brian ledgers through the liveness calculus offline, and count what per-claim liveness would have re-judged against what was actually re-run.

- Map ledger records to fabric records: a design's claims to claims; a decision's `:confirmed` ids with `:checked-at` to evidence; a finding with `:claim-id` to a rebuttal; a retraction to a rebuttal at demand; a superseded intent to a disputed purpose.
- Derive each verdict's trace from what the ledger holds: claim content, the element entries, the cited baseline and intent, the tree identity.
- Report: decisions, runs and trail records that would have stayed valid; and every place where the ledger holds too little to build a trace.

No fukan changes. It can run on the rules from the truth-maintenance spike or on a plain fixpoint in Clojure.

**Exit:** a number for avoidable rework on both workstreams, and a list of trace gaps. The known gap going in: nothing links a diff-review finding, a layer, a test or a QA step to the claims it depended on.

### Phase 1 — Kernel: identity and digests

In fukan.

- A digest per node, stamped at assembly from the instance value, stored outside the `val/` attributes. Substrate relations `identity` and `digest`.
- A source digest per function and namespace from the Clojure extractor.
- Fail loudly on a reference to a missing id and on two roots sharing an id.
- Decide the fate of the CLI's `:declaration` digest, which nido's settlement keys read today: switch it to the stored digest, or keep both.

**Exit:** a rule can compare a recorded digest with the current one for authored and extracted nodes; fukan's and nido's checks stay green; build time on nido's canvas is measured before and after.

### Phase 2 — `fukan.fabric`, liveness only

A new grammar tier in fukan, beside `fukan.common`. It contains only what phase 3 needs.

- Sorts: `Claim` (owner, kind, source), `Justification` (target, ordered premises), and the ledger sorts `Evidence`, `Rebuttal`, `Acceptance`.
- A ledger format and its producer. fukan owns the format; whoever runs sessions stores the records. The producer joins records to nodes by identity string, so a record whose subject is gone surfaces as an orphan.
- The calculus: `valid`, `holds`, `unrebutted`, `met`, and `wanted` for claims whose purpose is disputed or withdrawn; `due`, root cause, activated.
- A verb, separate from `check`, that answers liveness as data: per claim its status and, when due, the root cause. Its own exit code.
- Computed claims as an open relation, so that a claim whose evidence is a law is decided by the model.
- **Three levels (added 2026-12-05).** Intent, design and implementation, as v0.7 §6.6 states them: a claim passes down as an obligation; the level below reaches up only by a rebuttal. Without design and implementation as two levels, nido's commonest positive ruling, "sound, not yet true", has nowhere to go. Without intent as a level, `goal-served` cannot be split per part of the intent (W2).
- Relevance (v0.7 L10): a guarantee that serves no obligation from above is flagged.
- The one-proposition rule (v0.7 §5.2): a compound or unassigned claim is flagged, never live.
- Form judged apart from truth (v0.7 §5.2, added 2026-12-06): a form verdict on each new or changed text, carried with it, so carrying truth verdicts cannot hide a compound claim.

Not in this phase: axes, levels beyond these three, bridges, concepts, minted justifications, groups. The concept trace of L8 and L11 Instantiation (v0.7, added 2026-12-06) arrive with concepts. The whole reading before a level is ready (§10.5) needs no tier support: nido's two-readings rule already does it for implementation, and W5 applies it to design.

**Exit:** the phase 0 replay, rerun through the real tier, gives the same numbers; the verb answers on nido's canvas in a time measured and acceptable for use inside a review round.

### Phase 3 — nido on the fabric, in shadow

nido keeps deciding by its current standing. Beside it, it writes fabric records and reads fabric liveness, and logs every disagreement.

- **3a. Design round.** Each confirmation becomes evidence on one claim, with its trace. Each finding becomes a rebuttal. nido's rule of two independent readings stays nido's policy over that evidence.
- **3b. Claims move to the fabric vocabulary.** nido's `canvas/vocab/claim.clj` becomes a use of `fukan.fabric`'s `Claim`. Its 889 claims are migrated: each gets one owner, and its other elements become its footprint, assumptions, or instances of a concept, by its kind. Until a claim is classified it is unassigned, which shadow mode tolerates and cut-over does not.
- **3c. Evidence kinds become real.** Today no code checks a claim's `:test` or `:law` evidence. A `:law` claim becomes computed. A `:test` claim gets evidence from a test run.
- **3d. Trail records carry traces.** Layer completion, diff-review findings, the design verdict and QA steps record which claims and which code they read.
- **3e. Premises become justifications.** A design claim that rests on baseline claims says so, instead of the premise set being derived for the whole design.

**Exit:** over a few weeks of real work, the disagreement log is explained: every case is either the fabric being right at a finer grain, or a defect fixed.

### Phase 4 — Cut over

One gate at a time, each behind its own switch, in this order:

1. settlement inside a design round reads `met`;
2. clearance is derived, and carries across a superseding design for claims still live;
3. the design round judges only what is due;
4. trail records and the design verdict are owed again only where their traces moved;
5. landing reads liveness.

A design then stops being a record that restates the model. It is a change set on the canvas, and the check that the canvas equals the design's claims disappears.

**Exit:** the tweak measured in section 1 (one claim reworded on a cleared design) costs one judgement of that claim, and nothing in the trail is redone unless its trace contains that claim.

### Phase 5 — The theory tier, pulled by need

Axes, levels, bridges, concepts, obligations and the remaining justification origins from v0.7. Each enters when a concrete case in the pilot asks for it. Likely first cases:

- a level above intent (product, domain), when a pilot asks for one; intent, design and implementation are levels from phase 2;
- a design claim that is an instance of a known pattern, as the first concept.

## 3. Risks

| Risk | Where it bites | Handling |
|---|---|---|
| A wrong trace makes a stale verdict look valid | phases 0, 3 | traces start pessimistic (the whole context nido keys on today) and narrow only with evidence from the shadow log |
| Liveness is too slow to run inside a round | phase 2 | `fukan check` on nido's canvas takes 82 s with extraction; the liveness verb must not need a full check, and is measured at its exit |
| Deep support chains | phase 2 | cost grew quadratically with depth in the spike; replay reports the real depth of nido's claim graphs |
| Classifying nido's claims | phases 0, 3b | Decided: a claim has exactly one owner and a footprint (v0.7 §5.2). 598 of nido's 889 claims name several elements, and each must be classified as collective, distributive or reliant. Phase 0 samples them to size the work; a collective claim with no common whole is a finding about the design, not a migration defect |
| Whole-record checks stay whole | phase 4 | *Largely retired by W2 (`fabric-w2-whole-record-checks.md`).* Relation and premise rulings are already per item; `relation-honest` is computable; `goal-served`, `stratified` and `data-shaped` split per intent part, stratum or claim; only `routing-coherent` and a small fit check stay claims of the design as a unit, each with a narrow footprint. Estimated 57–89% of whole-record judgements would have carried |
| Two digests | phase 1 | nido reads the CLI digest today; changing its value silently unsettles everything |
| nido follows fukan's working copy | all | nido resolves fukan from a local path with no pinned version, so fabric work in progress can break live rounds. Pin before phase 1 |

## 4. Decisions taken (2026-12-04)

1. **Pilot subjects** as in section 1.
2. **One owner, plus a footprint.** Checked against the sources (v0.7 §5.2): responsibility is singular, reference is plural. A claim with no owner is unassigned and cannot be live. Roles do not own claims; groups stay deferred.
3. **Ledger of record.** nido's core database remains the store, and nido projects it into the fabric's ledger format.
4. **Where the replay lives.** A task in nido, since it reads nido's database and its record schemas.

## 6. After phase 0: changes to the phases

1. **Phase 1 carries most of the saving.** A digest per element and per function is what separates the pessimistic rule from the content-only one. Its exit gains a criterion: rerun the replay with per-element identity where a canvas exists, and report how far the pessimistic figure moves.
2. **New phase 1b: the whole-record checks.** They outnumber per-claim judgements (5,871 relation rulings against 4,892 judgements on the large workstream). Establish what each kind reads, and which can become a justification per claim. *Exit:* each kind is either decomposed on paper or accepted as a claim of the design as a unit.
3. **Model work before phase 2.** v0.7 had no verdict for "sound, not yet true", the commonest positive ruling in both ledgers. *Answered 2026-12-05 by v0.7 §6.6:* it is two realms in one ruling. Soundness is the design's own status; "not yet true" is an obligation due in the implementation. Phase 2 therefore carries two levels.
4. **Phase 3b starts with splitting.** 27 of 60 sampled multi-element claims are several claims in one. Split first; owner and kind apply to the pieces. A compound claim is flagged while drafting and refused when live (v0.7 §5.2, Q15).
5. **Record now what cannot be rebuilt later** (mothership, independent of the rest): diff-review findings, layers and QA steps name the claims they bear on; a decision records what it skipped as settled.
6. **Dropped risk:** deep support chains. The longest chain in both ledgers is two.
7. **New designs, not translated ones.** The levels test (`fabric-levels-test.md`) found that restating a finished design in levels loses fidelity. The shadow run judges designs written in the fabric's shape from the start; old design records are replayed, never converted.
8. **W2 done (2026-12-05).** No whole-record check has to stay whole (see the risk table). Two consequences: the intent becomes a level in W3, and v0.7 gains L10 Relevance and a place for surveys and clearance (§6.6).

## 5. Open

- *Closed:* how phase 0 starts. It ran locally against a read-only copy of the brian database (`fabric-phase-0-report.md`).

## 7. Workstreams (2026-12-05)

The phases above say what is built; these say who builds it, where, and in what order. Code changes run on the mothership; experiments and paper studies run beside it.

| # | Workstream | Where | Depends on | Brief |
|---|---|---|---|---|
| W0 | **Record now.** Trail records name the claims they bear on; a decision records what it skipped as settled; nido's fukan dependency is pinned | mothership, nido | nothing | done 2026-12-06; `fabric-w0-record-now.md` |
| W1 | **Kernel identity and digests** (phase 1) | mothership, fukan | W0's pin | done (fukan #54, 2026-12-07); `fabric-w1-kernel-identity.md`. nido's pin not yet moved past it |
| W2 | **Whole-record checks on paper** (phase 1b): what each derived check and relation ruling reads, and which become a justification per claim | local, on the phase 0 data | nothing | done; `fabric-w2-whole-record-checks.md` |
| W3 | **`fukan.fabric`: liveness and three levels** (phase 2 as revised: intent, design, implementation) | mothership, fukan | W1; W2 bounds its scope | built on branch `fabric-w3`, verified 2026-12-08; to merge after its calculus relations are renamed under one prefix; `fabric-w3-fabric-tier.md` |
| W4 | **Levels authoring test:** one new design written in levels from the start, recording per amendment which level changed and what the round read | local, experiment | nothing | done: two runs and a carry replay; `fabric-w4-levels-authoring.md`, `fabric-w4b-design-loop.md` |
| W5 | **nido in shadow** (phase 3): new designs in the fabric's shape; canvas claims split, then owned | mothership, nido | W3 merged, pin moved | brief `fabric-w5-nido-in-shadow.md` |

W0, W2 and W4 start now and run in parallel. W1 starts once W0 has pinned fukan. Phase 4, the cut-over, is not yet a workstream.

