# Can a design be reviewed level by level? A first test

*2026-12-05. One design, one restater, one reviewer. Files in `~/Code/notes/fabric-phase-0/levels/`.*

## Question

Phase 0 found that a design round is expensive because it reads the whole design and the code. The proposal: design in levels — a compact top level of parts with contracts, then open one part at a time (Mills's box structures, Suh's level-by-level decomposition, contract refinement). It saves review only if:

1. a level can be judged from its parts' contracts, without their internals;
2. changes tend to stay inside a part.

## Method

- **Subject:** the newest design (seq 573) of `brian/ws-20261018-90ecac`: 36 claims, 20 elements, 129 KB, after 142 supersessions.
- **Restate (blind).** One agent restated it as a top level of five parts with contracts, plus one part (P3) opened. It mapped all 83 claim ids the design ever stated to a place in those levels. It did not see the amendment history.
- **Review (blind).** A second agent reviewed the top level alone, 27 KB, with no other file and no code.
- **Score.** A script placed every claim and element change in the 142 supersessions into the levels, using the restater's mapping.
- **Fidelity check.** I compared the reviewer's two blocking findings with the original design text.

## Results

### 1. The top level was reviewable from contracts alone

| Level-1 claims | Count |
|---|---|
| decided from the top level: justification follows | 3 |
| decided from the top level: justification does not follow | 6 |
| needed a part opened | 2 |
| not design claims (process, deliverable) | 2 |

From a fifth of the text and no code, the reviewer produced a substantive review:

- 7 assumptions no part guarantees;
- 5 couplings between parts;
- answers to the stratified and data-shaped checks, and partly to goal-served.

Only `relation-honest` needed something outside the level. The verdict was amend, not reject.

**Contracts were the weak point.** One of five was precise enough to reason from.

### 2. The restatement lost fidelity

Both blocking findings trace to the restatement, not the design:

- **W4, "no silent loss".** The restater summarised it as "unmapped verdicts are surfaced". The original says model verdicts on a non-core name are inert and listed nowhere, which the intent permits.
- **W5, "separation holds".** The restater wrote "flagged, never re-joined". The original and the intent both say the names may be held as one entity, flagged for review.

In both, the reviewer was right that the level as written contradicted itself. The contradiction came from turning careful prose into crisp contracts. The other four "does not follow" findings were not checked.

### 3. Most amendments changed the top level

Of 142 supersessions:

| Outcome | Splits count all their pieces | Splits count only their inner pieces |
|---|---|---|
| no model change | 16 | 16 |
| inside one part | 23 | |
| inside several parts | 12 | |
| reopens the top level | 86 | 65 |
| (of which: one part's contract) | 19 | 22 |
| (of which: a claim of the whole or an interaction) | 43 | 39 |
| other | 5 element / 2 unmappable | |

Counting claims only, without elements, just 6 supersessions stayed inside one part.

### 4. The design is organised by concern, not by part

- **Split claims.** 11 of 36 current claims cross parts, and they hold 44% of the claim text.
- **No single owner.** What a verdict means is spread over three parts: P2 stores it, P3 gives it effect, P4 decides what is asked. The person's amendments targeted exactly these concerns.

### 5. Rescored by review cost (added after discussion)

Section 3 asked whether a change below disturbs what is above. The cost question is different: what does a levelled round have to read again? Reopening the top level is cheap, because the reviewer reads only the top. What costs is reopening a part's inside, which happens when its contract or its inside changes. Scored that way, assuming every part had already been opened:

| Re-read per supersession | Count of 142 |
|---|---|
| nothing | 21 |
| the top level only | 4 |
| one part's inside (with or without the top) | 43 |
| two or three parts | 49 |
| four or five parts | 25 |

On average about 2 of the 5 parts are re-read, against the whole design today. The 13 that reach all five parts are the amendments to what a verdict means, the concern no part owns.

## Framing (settled 2026-12-05)

The aim is neither cheap top levels nor few internal findings. It is a structure that admits a recursive design algorithm: work in a small focus area at one level, move down once it is promising, move back up when a finding says so, and let the fabric's algebra say what a change touches. Read that way, this test asks only whether such focus areas can exist, and what the structure must provide for them.

## Reading

- **Condition 1 holds, conditionally.** Review from contracts works, and it is a fifth of the reading. It fails exactly where contracts are prose a reviewer has to imagine the inside of.
- **Condition 2 was the wrong yardstick for cost.** A top-level amendment is the cheap case; the cost is in parts whose contracts move (section 5). Read as locality, the history is still not neutral:
  - The design was worked out flat, and most of its 142 amendments were the central concept being found: what a verdict means.
  - In a levelled process that would have been iteration at the top level, which is the cheap place to iterate.
  - What this data cannot show is how many of those amendments a levelled process would have needed.
- **Converting an existing design into levels is lossy.** A design must be authored in levels, not translated into them afterwards.
- **The cut exposed a missing owner.** *My reading, not tested:* verdict meaning is a concept in its own right, used by three parts. In fabric terms that is a distributive claim with no declared concept for its parts to instantiate. Phase 0 found the same gap in nido's own claims. A cut that gives that concept a home might have kept the amendments inside one part.

## Limits

- One design, one restater, one reviewer.
- The mapping is the restater's, and split claims were scored both ways.
- The restater saw the 47 claims no longer in the design, so it could infer some history from them.

## Next test, if wanted

Author a new design in levels from the start, and record per amendment which level it changed and what the round read. That measures the process instead of a translation.
