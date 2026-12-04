# W4: authoring a design in levels from the start

*2026-12-05. One feature, one designer, a fresh reviewer per round. Protocol, design, reviews and scoring are in `~/Code/notes/fabric-phase-0/w4/`, outside this repo because they hold another project's content.*

## Question

The levels test (`fabric-levels-test.md`) translated a finished design into levels and lost fidelity. Here a design is written in levels from the start, as v0.7 describes it (§5.2, §6.6). Can each round then work in a small focus area? What does each round read, and where do findings land?

## Method

- **Subject:** one brian feature ticket, three requested changes to admin analytics plus a dependency fix about who counts as teaching staff. It shipped for real outside nido's design flow, so what shipped and its follow-up fixes serve as a reference.
- **Base:** the codebase at the revision the real implementation started from. The designer and reviewers saw nothing later.
- **Design:** a designer agent wrote level 1 (intent claims, four parts with contracts, seven concepts), then opened each part. Claims followed v0.7: one proposition, one owner, guarantee or assumption, footprint, justifications with premises.
- **Review:** a fresh reviewer per round, given only the protocol's focus package. For level 1 that was the intent, level 1 and the concepts. For a part, it was its contract, its inside, and the contracts it relies on. Reviewers could read code only to check an assumption that names it. The cap was 16 rounds.
- **Flat control:** after the freeze, one reviewer read the whole design at once.
- **Reference scoring:** the frozen design was compared item by item with what shipped and with the follow-up fixes.

The protocol was fixed before design work began.

## Results

### Rounds

| | Value |
|---|---|
| review rounds | 16 (the cap), every one "amend" |
| of which level 1 | 10, in four visits |
| part rounds | P1 2, P2 1, P3 1, P4 2 |
| level 1 size | 21 KB at round 1, 70 KB at the freeze |
| final design | 215 KB |

Level 1 never reached "sound". Changes made in answer to the last round were never reviewed.

### What a round read

| | Value |
|---|---|
| design text given, share of the final design | 13–46%, mean 28% |
| level-1 rounds | rose from 16% to 41% as level 1 grew |
| code read per round to check assumptions | 0.4–1.6 MB, about 20 times the design text given |

The focus rule bounded the design text. It did not bound the code, which was most of what a round read, and the same files were read again in round after round.

### Where findings landed

| Landed | Findings |
|---|---|
| fixed at the level where found | 69 |
| as a new or changed concept | 11 |
| moved up (a part's contract amended) | 5 |
| rejected | 0 |
| **total** | **85** (57 on level 1, 28 in parts) |

18% of part findings moved up. Rebuttals from below reopened level 1 three times. About 30 findings across 9 rounds came from one root: showing that the KPI card and its drilldown count the same people, which three parts and a concept all touched.

### Flat control

| | Levelled round (mean) | Flat review |
|---|---|---|
| design text given | ~60 KB | 222 KB |
| code read | same order | same order |
| findings | 5.3 | 9 |

Only 1 of the flat review's 9 findings had been raised in the levelled rounds. 7 of the 9 could have been seen inside a single levelled focus package. Most concerned product, performance or interaction matters. The flat prompt asked about those and the levelled prompts did not, so this comparison is confounded.

### Against what shipped

| Verdict | Reference items |
|---|---|
| the design addressed it | 5 |
| the design would have caught it | 3 (2 weakly) |
| missed | 23 |
| **scored** | **31** |

The flat review raised 5 of the 23 misses. The misses fall into four groups:

- who may see a person's identity, including an anonymisation policy that already existed in the base code and was never found;
- reading from the primary database rather than a lagging replica;
- deadlines, and what a reader sees when a list read fails;
- interaction states in the interface.

14 design decisions differ from what shipped. The design was ahead on two of them, which later fixes moved toward.

## Reading

*My reading; not tested beyond this one run.*

- **Level 1 became the place where detail lived.** Its contracts grew until they held most of the argument. Nothing in the method bounds a contract, and a reviewer of level 1 judges every justification in it, so a growing top level is a growing review. The levels test assumed iterating at the top is cheap. That holds only if contracts stay contracts.
- **The cross-part argument had no home.** The most expensive thread was a consistency proof across three parts and a concept. A concept was declared, but the proof that the parts used it alike was argued at level 1, again and again. A concept's claims should carry that proof once, so that each part only shows it instantiates the concept (v0.7 §5.2, distributive).
- **No round said "sound".** A fresh reviewer always finds something. Without a severity that separates blocking findings from refinement, the algorithm has no stopping rule. nido already has one: severities and its two-readings rule. The fabric design loop needs the same.
- **Code reading dominated, and it is the cost the fabric is meant to remove.** In v0.7 terms, each code check was a survey of an assumption, done again every round. With surveys as evidence carried by digest (§6.6, W1), they would be done once per assumption, until the code they read moves.
- **The misses are concerns nobody asked about, not failures of levels.** Privacy, data freshness, failure behaviour and accessibility were missed by the levelled rounds, and mostly by the flat review too. They are standing concerns of the project, which v0.7 places in frameworks (§5.3): vocabularies with their own checks, applied to every design. One of them existed in the code as a concept the design should have reused. Finding the existing concepts a new part must use is a step the method does not yet have.

## Consequences

- **v0.7 §6.6 and the levels test.** Iterating at the top is cheap only with a bound on contracts. Opening a part must not mean restating its inside in its contract.
- **The design loop needs a stopping rule.** A level is sound when no blocking finding is open, not when a reviewer finds nothing.
- **Surveys carried by digest** are the largest single saving this run points at, and they depend on W1.
- **Frameworks and concept discovery** are needed for quality, not for cost. They decide what a review asks, at any level.

## Limits

- One feature, one designer, one run. Reviewers are a model, and each round's reviewer was fresh.
- Some rounds ran in parallel (rounds 9–13 and 14–15), so a part was sometimes reviewed against a level 1 that was changing.
- The cap cut the run off before level 1 converged. The last answers were never reviewed.
- The prompts for the flat review and the levelled reviews differed in what they asked about.
- The reference is one team's implementation and review, not ground truth. Items about features the intent did not ask for were not scored.
