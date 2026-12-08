# W5: nido on the fabric, in shadow

*Brief for the mothership, 2026-12-08. Workstream W5 of `fabric-rollout-plan.md` §7 (its phase 3). Repo: nido, plus one pin move. Starts once W3 is merged into fukan with its relations renamed (below).*

## Why

W3 gave fukan a tier that says, per claim, whether it is live, due or moot, and why. nido still decides everything by whole records:
- settlement decides which subjects a judge is shown;
- clearance decides whether a design holds;
- the trail decides which records are owed again.

This workstream has nido keep deciding exactly as it does today, while also:
- writing the fabric's records;
- asking the fabric what it would have decided;
- logging every disagreement.

Nothing nido does changes. At the end, either every disagreement is explained as the fabric being right at a finer grain, or the defect behind it is fixed. Phase 4 then moves the gates over one at a time.

Read first:
- `fabric-model-v0.7.md` §5.2 (claims), §6.6 (realms, surveys, clearance), §7 (records), §10.5 (the design loop);
- `fabric-rollout-plan.md` phase 3;
- fukan's `fabric/fukan/fabric/**` and its commit message, which states the API this brief builds on.

## Before it starts

1. **W3 merged, its relations renamed.** The calculus claims global relation names: `open`, `valid`, `latest`, `root`, `met`, `due`, `live` and the rest, which W3's own message flags. Once nido reads them, renaming them costs a migration. Rename them now under one prefix (for example `fabric-met`, `fabric-due`) in the W3 branch, then merge it.
2. **Move nido's fukan pin once, past W1 and W3.** W1 changed every `:declaration` digest, and nido translates none of them, so settled review subjects are re-checked once. Doing W1 and W3 together means paying that once. Record the pinned revision in the change description, as W0 set up.

## Scope

### 1. Levels

Declare the three `Level`s in nido's canvas:
- `intent`, the top;
- `design`, whose members are the canvas's declared elements;
- `implementation`, with `:produced-on "code"`.

**Intent claims are per workstream, and they do not belong in the canvas.** A workstream's intent (its Done-when parts, after W2's split of `goal-served`) enters as produced `Claim` nodes on an `"intent"` plane. A small nido producer reads them from the workstream's intent record, as facts only (THE TEST: a producer adds facts, never rules). The intent `Level` names that plane.

### 2. Claims move to the fabric's `Claim` (plan 3b)

nido's `canvas.vocab.claim/Claim` becomes a species of `fukan.fabric.claim/Claim` (`(sub …)`). It inherits `:owner`, `:reads`, `:kind` and `:source`, and keeps `:evidence` as its own slot. `:about` is retired: what it held becomes the owner plus the footprint.

**Migrate the 1,121 claims in passes.** Shadow mode tolerates an unassigned claim, so no pass blocks the next.

- **Mechanical pass.**
  - A claim whose `:about` names one element: that element is the owner and the footprint.
  - `:evidence "law"` → `:source "computed"`; everything else → `"judged"`.
  - Baseline claims, which say what the area relies on, are **assumptions**. Design claims are **guarantees** unless they state something about the existing system.
- **Judged pass**, for claims about several elements. A model judge classifies each as collective, distributive or reliant (v0.7 §5.2) and proposes an owner and footprint. A person confirms each batch. Distributive claims wait for concepts: they stay unassigned, with a note, rather than being forced onto one owner.
- **Compound claims.** Each new or changed claim text gets a `:form` verdict (W3's form aspect). Phase 0 sampled 27 of 60 claims as compound, so expect several hundred.
  - A compound claim is split in the canvas when its design is next touched, not in a sweep.
  - The sweep only records the form verdicts, so the fabric's flags show how many remain.

nido's one-claim-per-name law stays. A split claim keeps its id on one half and gives the others new ids. Records citing the old id then cite the half that kept it, and the change description lists every split.

### 3. The ledger (plan 3a)

nido writes a fabric ledger per workstream (W3's format and `append!`), beside its own records and in the same transaction where it can. It always writes both. If the fabric record fails, the run fails, so shadow data has no silent gaps.

| nido event | Fabric record |
|---|---|
| a design-round judgement on a claim (a `Ruling` row: confirmed or not) | `Evidence`, `:aspect :truth`, verdict held or fails |
| a design or baseline finding against a claim, justification or assumption | `Rebuttal`, `:against :truth`, or `:demand` when it says the claim should not be required |
| a finding cleared by a later judgement | `Evidence` on the rebuttal |
| a person accepting a residual risk or an unchecked claim | `Acceptance`, with the digest of what was accepted |
| a judge checking an assumption against the code (a survey) | `Evidence` on the assumption; its trace holds the code it read |
| a form verdict on a new or changed claim text | `Evidence`, `:aspect :form` |

**Traces.** A trace holds every `[identity digest]` the judge read:
- the subject;
- its footprint;
- the premises, for a justification;
- for a survey, the `Fn`/`Ns` source digests of the code read.

Digests come from W1's stored values (the `elements` verb, or a query), at the revision the judge read, never recomputed later. **Narrow traces are the point.** A judge's prompt already names what it was shown. Record that, not the whole tree. Where nido cannot yet say what a judge read beyond the subject and its footprint, record those and mark the record `:trace-partial` in nido's own record. That makes the gap measurable.

**nido's two-readings rule stays nido's.** It is a policy over the fabric's evidence, not part of the calculus. So is the whole reading before a level is ready (v0.7 §10.5): a design round's final whole reading before clearance runs even when every claim would carry.

### 4. Justifications (plan 3e)

Today a design's premises are derived for the whole design. Instead:
- each design claim that rests on baseline claims or on other design claims gets a `Justification`, form `composition`, owned by the claim's owner;
- its premises are in the order the argument uses them;
- the designer writes them, and the design check refuses a design guarantee with no justification and no `:source "computed"` (a nido law, not a fabric one).

Then measure **nido's deepest support chain**. W3 found the report takes about 10 s at depth 10 and 47 s at depth 100. If nido's chains are deep, take the lever W3 named: compute `met` once per report and derive the statuses that negate it from that.

### 5. Trail records carry traces (plan 3d)

W0 gave layer completions, implementation completions, review findings and QA steps a `:claims` field. Add `:read`, the `[identity digest]` pairs of the code and claims the record's author read. The shadow question per trail record is only **is its trace still valid?** It needs W3's `valid`, nothing else.

Obligations from design to implementation need `Realizes` links from code to design. They are out of this workstream: with bridges they come for free, and authoring them by hand for every claim is not worth it.

### 6. Computed and tested claims (plan 3c)

- **`:test` claims** get `Evidence` from a test run: verdict from the result, trace from the test namespace and the `Fn`s it exercises, by source digest.
- **`:law` claims** become computed. Contribute a body to `computed-fails` deriving the claim when its law has an offender, and one to `computed-holds` when it has none, as W3's open heads take. If a law's offender query cannot be stated as a body (it is a check-time law, not a relation), say so per law and leave it judged. Do not build a bridge from `check` into the calculus.

### 7. The disagreement log

For each gate below, compute the fabric's answer next to nido's at the moment nido decides. Write a disagreement row when they differ.

| Gate | nido decides | The fabric's answer |
|---|---|---|
| settlement | which subjects a judge is not shown | those subjects are live, with valid evidence |
| clearance | a design is cleared | every design claim is met and no assumption has an open rebuttal (§6.6) |
| re-judging | which claims a round judges | the claims that are due, plus unformed texts |
| trail | which records are owed again | the records whose trace is invalid |

A row holds:
- the workstream;
- the gate;
- the subject;
- both answers;
- the fabric's root cause;
- nido's reason;
- the fukan revision.

The log is nido's own record kind, read by a figures task that counts by gate and by cause.

Classify rows as they come:
- the **fabric is finer** (it carries what nido re-judges, the expected case);
- the **fabric is wrong** (a fabric defect: fix it in fukan);
- **nido is wrong** (a nido defect);
- **data is missing** (an unassigned claim or a partial trace: a migration gap).

## Out of scope

- Any gate reading the fabric. That is phase 4.
- Concepts, `instantiates`, L11 and the concept trace in L8. Distributive claims stay unassigned until concepts exist.
- Implementation-level obligations and bridges.
- Backfilling old ledgers. Shadow data starts at this change. The phase 0 replay covers history.

## Done when

1. **The pin and the levels.** The pin is past W1 and W3, and the one re-check of settled subjects ran. The three levels are declared, and intent claims are produced per workstream.
2. **Claim migration.** Every claim has a kind and source. At least the single-element claims have an owner. The count of unassigned claims and the number of compound flags are reported, and both fall release over release.
3. **The ledger is written.** Every design round, survey, finding and acceptance since the change writes its fabric record. A replay of one finished workstream's fabric ledger through `liveness` reproduces the statuses the log recorded.
4. **Justifications and depth.** Every design guarantee touched since the change has a justification. nido's deepest support chain is measured and reported, with the `liveness` time at that depth.
5. **The log runs and is read.** The disagreement log has run over at least two weeks of real work, or ten design rounds, whichever is later. Every row is classified. Every "fabric is wrong" and "nido is wrong" row has a fix landed or a reason it stands. The figures task prints the counts by gate and cause.
6. **No behaviour change.** No gate's decision differs from what nido decided before this change on the same input. Show this by replaying one recorded workstream on the old and new releases.
7. **Off the mothership, after:** I rerun the phase 0 replay and the per-element carry measurement on nido's ledger. The mothership only names the revision and where the ledger is.
