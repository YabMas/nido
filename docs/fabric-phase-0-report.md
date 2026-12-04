# Fabric rollout, phase 0: what the replay found

*2026-12-04. Reports on phase 0 of `fabric-rollout-plan.md`. Scripts, rules and the two EDN reports are in `~/Code/notes/fabric-phase-0/`, outside this repo because they contain another project's ledger content.*

## 1. Verdict

Per-claim keys alone save less than the plan assumed. Under the pessimistic rule, 14% (large workstream) and 20% (small) of the per-claim judgements made after a design was superseded were re-judgements of a verdict that would have carried. Keyed on claim content alone the figures are 56% and 52%. The gap between the two is what the later phases have to earn, and it comes from three things the ledger keys on today: the whole tree, the cited baseline, and the cited intent.

Three findings change the plan more than that number does:

1. **The larger part of a round is not per claim at all.** Whole-record checks outnumber per-claim judgements, and no per-claim key touches them.
2. **Most design-review verdicts are about claims that are not yet true.** The model has no place for that verdict.
3. **Almost half of nido's multi-element claims are several claims in one.** Migration is decomposition before it is classification.

## 2. What was measured

Two workstreams of project brian, replayed read-only from the brian clutch's core database: `ws-20261018-90ecac` (587 entries, 143 designs, 186 decisions) and `ws-20261125-c094c2` (337 entries, 49 designs, 56 decisions, a complete arc to merged). The replay calls nido's own settlement and model functions. Two runs gave byte-identical reports.

A **judgement** is one ruling on one subject in one decision. It **carries** under a rule when the newest earlier ruling on that subject, at that rule's key, was positive.

| Rule | Key |
|---|---|
| **R1** (pessimistic) | claim content, its context as settlement defines it, cited intent and baseline, tree identity |
| **R2** | content and context |
| **R3** | content only |

## 3. Results

### 3.1 Supersessions are small

| | large | small |
|---|---|---|
| supersessions | 142 | 48 |
| touching at most 2 claims | 109 (77%) | 41 (85%) |
| touching no claim and no element | 16 | 5 |
| baseline changed / intent changed | 15 / 11 | 8 / 7 |

### 3.2 Per-claim judgements that would have carried

| | large | small |
|---|---|---|
| judgements made | 4,892 | 863 |
| carried under R1, prior on an earlier design | 698 (14%) | 173 (20%) |
| carried under R2, prior on an earlier design | 1,224 (25%) | 202 (23%) |
| carried under R3, prior on an earlier design | 2,717 (56%) | 450 (52%) |

Counting second readings of the same design as well, R1 carries 37% and 52%. Those repeats were not caused by a supersession.

Two qualifications:

- **Most carried priors were "owed", not "confirmed".** 1,397 of 1,786 on the large workstream and 420 of 447 on the small. *Owed* means the claim was judged sound but is not yet true of the tree. nido never banks an owed ruling. A rule that carries confirmations only keeps 389 and 27.
- **Carrying is not free.** Where a verdict would have carried under R1 and nido judged again anyway, the new reading went against the claim 2.4% and 2.2% of the time, at an unchanged key.

### 3.3 Whole-record checks

These read the whole design and carry under no rule.

| | large | small |
|---|---|---|
| derived checks | 822 | 270 |
| relation rulings | 5,871 | 1,154 |
| premise rulings | 207 | 2 |

Relation rulings alone outnumber the per-claim judgements on both workstreams. *Established after the first draft:* each is a ruling on ONE item of the cited baseline (2,422 on a baseline claim, 3,449 on a baseline element, on the large workstream), asking whether the design breaks it. Compared with the same item's ruling in the previous decision, it changed 32 times in about 5,800 (6 in about 1,130 on the small), and 99.5% of rulings agree with the design's own `:breaks` declaration. The other derived checks are genuine whole-design judgements and do move: `goal-served` changed between consecutive decisions 20% of the time on the large workstream, `stratified` 25%. Counts are not cost: all of these are answered inside the same judge call, and time per question is not recorded.

### 3.4 Trail records

The ledger records no dependency of a trail record on particular claims, so no per-claim counterfactual was attempted. Two bounds:

| | large | small |
|---|---|---|
| trail records | 59 | 98 |
| redone under another design | 41 | 53 |
| of those, redone with no claim, no element and no code changed | 0 | 0 |

Nothing was redone for no reason. Every redone record followed a change of at least one claim, and where a code identity was recorded on both sides it had nearly always moved too. Between 40% and 50% of the patch hashes in a redone review or verdict had already been in the previous one.

### 3.5 Calibration

The replay reran nido's settlement over the ledger as it stood before each decision.

- Where a run report exists (5,207 and 1,790 subject readings): 200 skips predicted and 200 observed on the large workstream, none and none on the small. No disagreement.
- For 2,579 readings on the large workstream the run report is gone, and the decision record does not say which subjects were skipped as settled.

### 3.6 Trace gaps

| Record | What it says it depended on | What cannot be rebuilt |
|---|---|---|
| design decision | whole-tree identity; file and line per confirmed or owed claim; judge | code below the whole tree; what was skipped as settled |
| baseline review | whole-tree identity; file and line | code below the whole tree |
| design cleared | confirmed premises (large only) | which decisions it rests on |
| design verdict | patch hashes; a claim id on every ruling | nothing |
| layer completed | commit | claims |
| implementation completed | artifacts | claims |
| diff review | patch hash per layer | claims |
| PR opened, QA plan, QA walk, merged | none | claims and code |

Per-element identities (`:subject-identities`) are recorded on 0 of 242 decisions: brian declares no canvas.

### 3.7 Shape and time

- **Elements per claim.** Two is the commonest (15 of 36 and 13 of 23 in the newest designs); a quarter or fewer are about one.
- **Depth of support.** The longest chain is two: a design claim and a baseline claim. The deep-chain cost seen in the engine spike does not arise here.
- **Time.** Judge time in rounds that followed a supersession touching at most 2 claims: at least 14.8 hours on the large workstream (83 of 149 decisions covered) and 5.0 hours on the small. Median judge phase: 537 s and 380 s.

## 4. Claim kinds

A seeded sample of 60 of the 598 claims in nido's own canvas that name more than one element, classified under a rule fixed before sampling. One classifier; agreement with a second was not measured.

| Outcome | Count |
|---|---|
| compound: several claims in one | 27 |
| reliant | 18 |
| collective | 8 |
| distributive | 4 |
| a module listed beside its own part | 2 |
| owner not among the elements named | 1 |
| unclassifiable | 0 |

- **Compound claims.** Their headline propositions split 12 reliant, 4 collective, 2 distributive, and 9 that fold into none.
- **Collective claims with no whole.** Three of the 8 have no declared element containing what they name. The missing wholes are the system itself, a path across bands, and a grouping of strata.
- **Distributive claims.** None had a declared shared idea for its elements to instantiate.
- **Owner of a reliant claim.** The first element named is the owner in 14 of 18. "The dependent side, else the first" gave 16 of 18.
- **Control.** Of 15 single-element claims, 13 name the element that answers; about a third read elements they do not list.

## 5. What this contradicts

**In the plan.**

- *"After clearance everything is keyed on the design."* Settlement is not switched off by clearance: all 200 skips on the large workstream came after a gate. What is keyed on the design after clearance is the clearance itself and the trail.
- *The example of a reworded claim costing the whole trail.* It is real, but the trail was never redone without a change, and the code had usually moved as well. The avoidable trail work cannot be sized from today's ledger.
- *Per-claim keys as the main lever.* They are the smaller lever. The larger ones are a code identity finer than the whole tree, and the whole-record checks.

**In the model (v0.7).**

- *A claim is either wanted or not, met or not.* Design review mostly produces a third verdict: this claim is sound, and not yet true. It is the commonest positive ruling in both ledgers. The model has `wanted` only as "not disputed", with no way to record that a claim was examined and found sound.
- *Three kinds of multi-element statement.* They hold as kinds of proposition. They miss the **door** claim ("nothing but X does Y"), whose obligated party is everything not named, and they overlap where a claim says "every part of W does P".
- *Judged verdicts are cached judgements.* The cost of that assumption is now a number: 2 to 3% of carried verdicts were overturned on re-reading.

## 6. Consequences for the plan

1. **Phase 1 is where most of the saving is.** A digest per element and per function is what separates R1 from R3. For a project with no canvas, the footprint of a claim has to reach code some other way.
2. **A new question before phase 2: can the whole-record checks be decomposed?** Establish what a relation ruling reads. If it is one claim and its baseline counterpart, it becomes a justification per claim and carries like any other verdict.
3. **The model needs a verdict for "sound, not yet true"** before nido's design round can be put on it.
4. **Migration of nido's claims starts with splitting compounds.** The owner rule and the three kinds apply to the pieces.
5. **Start recording now what cannot be rebuilt later.** Diff-review findings, layers and QA steps should name the claims they bear on, and a decision should record what it skipped as settled. These are small changes to nido that make a later measurement possible.
6. **Keep nido's two-readings rule** as policy over evidence; the overturn rate is its justification.
