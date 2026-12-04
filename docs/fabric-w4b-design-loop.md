# W4b: the design loop with its five rules

*2026-12-05. Second run of W4 (`fabric-w4-levels-authoring.md`), on the same feature. Protocol, design, surveys, reviews and scoring are in `~/Code/notes/fabric-phase-0/w4b/`, outside this repo because they hold another project's content.*

## Question

W4 found three problems:

- level 1 never converged, and it kept growing;
- every round re-read the code;
- standing concerns of the project were missed.

v0.7 §10.5 answers with five rules. Do they fix what W4 found?

## Method

The feature, base code, intent, 16-round cap and reference were all the same as W4. Five things were new:

- **Scout.** A scout first catalogued the concepts the existing system already realizes, under seven generic categories fixed in advance.
- **Bounds.** A part's contract was capped at 12 claims of at most two sentences each. Level 1 was capped at 25 KB.
- **Severity.** Every finding was marked blocking or refining. A focus area was sound when no blocking finding was open.
- **Surveys.** Each assumption that names code was checked once by a surveyor. Reviewers got the verdicts and read no code.
- **Sequence.** Rounds ran one at a time.

The flat control used the levelled reviewers' prompt word for word. Scoring reused W4's 31 reference items. Agents in this run saw nothing of W4 except its protocol and the base code.

## Results

### Convergence

| | W4 | W4b |
|---|---|---|
| rounds | 16, none sound | 16; level 1 sound three times (rounds 4, 7, 13) |
| level-1 rounds | 10, in 4 visits | 10, in 3 visits |
| times level 1 was reopened from below | 3 | 2 |
| parts opened | 4 of 4 | 4 of 8 |
| parts reaching sound | 0 | 0 |
| level 1 size | 21 → 70 KB | 20 → 23 KB |
| concepts size | — | 18 → 23 KB |

### What was read

| | W4 | W4b |
|---|---|---|
| design text given per round | ~60 KB (28% of final) | ~35 KB (33% of final) |
| survey verdicts given per round | — | 25 → 79 KB |
| code read by reviewers per round | 0.4–1.6 MB | 0 |
| code read in total | 19.7 MB | 18.3 MB (surveyors 14.5, scout 2.5, designer 1.3) |
| surveys finding an assumption false | — | 13 of 118 |

### Findings

| | W4 | W4b |
|---|---|---|
| total | 85 | 135 (33 blocking, 102 refining) |
| fixed where found | 69 | 67 |
| new or changed concept | 11 | 27 |
| moved up | 5 | 2 |
| deferred | — | 37 |
| rejected | 0 | 2 |
| share of part findings that moved up | 18% | 4% |

### Flat control

The flat control had 11 findings, 2 of them blocking. Five were inconsistencies between parts that no single round's material contained. It raised none of the reference items. W4's flat review, with a wider prompt, raised 5.

### Against what shipped

| | W4 | W4b |
|---|---|---|
| addressed | 5 | 9 |
| would have caught | 3 | 2 |
| missed | 23 | 20 |

The scorer read four items as partly addressed. Counting those leniently gives 13, 2 and 16.

- **Gains.** Three items moved to addressed: a deadline on the list read, logging of failed reads, and the failure behaviour of the list. Keyboard access became partly addressed, and one interaction state moved to would have caught.
- **Losses.** Two items dropped from would have caught to missed.
- **The scout's catalogue** covered 6 of W4's 23 misses, and the design used 5 of them. It found the anonymisation policy that W4 never found.
- **A defect carried forward.** The catalogue also carried an existing rule forward: reading from the replica. The design wrote it into a concept, and the reference later changed it.

## Reading

*My reading, from one run of each.*

- **The bounds worked.** Level 1 stayed under its bound, reached sound three times, and was reopened from below only twice. Part findings moving up fell from 18% to 4%. Contracts stayed contracts.
- **Reviews no longer read code.** Total code read did not fall, because the reading moved to the surveyors. A survey read whole files, and rewording an assumption meant surveying it again. A survey needs a narrow footprint, and it should be keyed on what the assumption means, not on its wording.
- **Finding existing concepts improves coverage and also inherits defects.** A found concept is an assumption about the world, and should be reviewed as one, not adopted as settled.
- **Severity is not stable between fresh reviewers.** One matter was refining in one round and blocking in the next. A stopping rule built on severity needs a severity that holds across readers, or one reviewer who sees the previous round.
- **Throughput did not improve.** The rounds ran out with half the parts unopened. There were many refining findings, and each part round ended with blocking ones, so no part became sound. Every round judged its whole focus area from scratch, including the re-reviews of level 1 after a small change. The fabric's main lever was not in this test: carrying a verdict per claim until its trace moves. With it, a re-review judges only what changed.
- **Focus areas miss inconsistencies between parts' insides.** The flat review found five that no round could see. In the model this means a claim missing from a contract: two parts that must agree should do so through a contract or a concept. These findings say where contracts are incomplete.
- **Much of the reference is not design.** Focus handling, log fields and sort collation are implementation and code-review matters. Scoring should separate the reference items a design should own from the rest, before coverage is read as a design measure.

## Consequences

- **Keep the contract and level bounds (§10.5).** They did what they were meant to.
- **Surveys** need a footprint and a key on meaning. W1's digests then let them carry across rounds and designs.
- **Found concepts are assumptions.** They are reviewed, and they can be rebutted.
- **Severity** needs a definition that holds across reviewers, or the reviewer sees the previous verdicts on the same claims.
- **Measure per-claim carry on this run's data.** It is the next measurement, and it needs no new run. How many claim judgements would each round have needed if only claims whose traces moved were judged?

## Addendum: per-claim carry, replayed on this run

*Added 2026-12-05. The recorded review packages of all 16 rounds were replayed under the carry rule. No new design work was done. The details are in `~/Code/notes/fabric-phase-0/w4b/carry.md`.*

**Rule.** A claim or justification is due when one of these holds:
- it was never judged;
- its text changed since its last judgement;
- for an assumption, its survey changed;
- for a justification, its target or one of its premises changed.

The pessimistic variant also makes a justification due when a concept that its premises' owners instantiate changed.

| | Judged | Due under carry | Pessimistic |
|---|---|---|---|
| all rounds | 2,630 | 822 (31%) | 917 (35%) |
| level-1 rounds | — | 18% | — |
| part rounds | — | 67% (a first opening is 88–92% due) | — |
| rounds with 10% or less due | — | 5 of 16 | 4 of 16 |

**What carry would have lost.** Of the 135 findings, 47 were on units that carry would not have shown the reviewer again: 9 blocking and 38 refining. The 9 blocking ones break down as follows:

| Cause | Count | What would catch it |
|---|---|---|
| compound or form breaches | 3 | a computed check |
| a change to a concept the premises' owners instantiate | 2 | the pessimistic trace |
| a part's claim, after a concept the part instantiates changed | 1 | a trace from a claim to those concepts |
| a missing instantiation | 1 | a computed check |
| a fresh reading of unchanged text | 2 | nothing but reading again |

**Budget.** Assume a round's cost scales with what is due, which gives an upper bound since it ignores fixed overhead. Carry would then have freed room for about 15 more part reviews. The four parts never opened would all have fit.

**Reading.**
- The saving is in re-reviews: level 1 after a small change was about 5% due.
- Most of what carry would have lost is recoverable. 7 of the 9 blocking findings need a computed check or a slightly wider trace.
- 2 blocking findings of 33 came from simply reading unchanged text again. That is the residual cost of carrying, as phase 0's 2–3% overturn rate was. A whole reading before a level is declared ready recovers them, and the flat control showed that such a reading also finds inconsistencies between parts.

**Folded into v0.7 (2026-12-06).** L8 now traces the concepts a claim's owner, or a justification's premises' owners, instantiate. L11 Instantiation flags a part that touches a concept without instantiating it. Form is judged apart from truth, once per text. §10.5 gains one whole reading before a level is ready.

## Limits

- One run of each, one feature, model reviewers.
- The cap ended the run with four parts unopened. P1–P3's last changes were never reviewed again.
- The reference mixes design and implementation matters.
- The flat controls of W4 and W4b had different prompts, by design, so they cannot be compared with each other.
