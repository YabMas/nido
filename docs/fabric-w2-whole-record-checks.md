# Fabric W2: the whole-record checks, on paper

*2026-12-05. Workstream W2 of `fabric-rollout-plan.md` §7 (phase 1b in §6). Read-only study of nido's code and the phase 0 export of brian's two workstreams. Scripts and brian-content evidence are in `~/Code/notes/fabric-phase-0/w2/`. Numbers are for the large workstream (`ws-20261018-90ecac`) unless a column says otherwise.*

## 1. Verdict

None of the whole-record checks has to stay whole. One is already computed from per-item rulings, three decompose into per-claim or per-stratum justifications with a small residual, and one is a genuine claim of the design as a unit with a small footprint.

| Kind | Recorded (large) | Verdict | Owner of each piece | Footprint of each piece | Realm |
|---|---|---|---|---|---|
| relation rulings | 5,871 | already per item | the design's citation of its baseline | the item's survey statement; the design sentences naming it; its `:breaks` membership | design |
| `relation-honest` | 176 | **computed**, not judged | the design's citation | the per-item rulings and `:breaks` | design |
| premise rulings | 207 | already per claim | the survey claim (the design assumes it) | the claim's statement; the code it cites | implementation evidence, grounding a design assumption |
| `goal-served` | 176 | **decomposed** | per Done-when part: the design, as an obligation from the intent; per claim: that claim | part text plus discharging clauses; claim plus rejected alternatives | intent → design |
| `stratified` | 176 | **decomposed**, plus a unit residual (FIT) | per stratum: the stratum | the stratum entry, the elements its interface names, the claims about them, its baseline entry | design |
| `data-shaped` | 118 | **decomposed** | the claim committing to the data | the claim and the elements it is about | design |
| `routing-coherent` | 176 | **unit claim** of the design | the design | its routes, the health observations they cite, its seams, the intent | design |
| `decomposable` | 0 | not a claim: drop | — | — | — |

Carry, if decomposed this way (method in §9):

| | judgements | would carry (all priors) | prior on an earlier design |
|---|---|---|---|
| large | 6,900 | about 6,100 (89%) | about 3,960 (57%) |

Today none of them carries. Where a carried piece was judged again anyway, the new reading went against it 0.1% to 1.8% of the time, depending on kind (phase 0 found 2.4% for per-claim verdicts).

Three things contradict the plan or v0.7 (§10): `goal-served` is not a unit claim; decomposing it needs the intent as a level in W3, not in phase 5; and v0.7 has no place for a claim that serves nothing, or for a design status that waits on code-checked premises.

## 2. What was measured

- **Read**: nido's prompt and record code — `design-prompt`, `stratified-check`, `decomposable-check`, `data-shaped-check`, `goal-coverage-rule`, `premises-block`, `relation-yardstick`, `relation-prior`, `held-to-prior` in `src/nido/review/record.clj`; `DerivedCheck` and `DesignDecision` in `src/nido/coordinator/report.clj`; `premises` in `src/nido/coordinator/report/model.clj`.
- **Counted**: all judge-read design decisions (176 large, 55 small). Each decision is paired with its **predecessor**: the newest earlier judged decision on the same design or on one it supersedes. That gives 175 pairs (57 on the same design) and 54 pairs (18).
- **Flip**: a check's status differs between a decision and its predecessor. Flips were classed by what moved between the two designs.
- **Carry**: a piece carries when its footprint is equal in both designs and the predecessor's verdict on it was positive. A carried piece is **then negative** when the new decision filed a finding under that check naming it.
- Everything about footprints, owners and realms in §§3–8 is inferred from the prompts and the counts. The counts are measured.

The phase 0 report counts 1,154 relation rulings on the small workstream; counted over judged decisions here it is 1,174. Nothing below depends on the difference.

## 3. Relation rulings

**What the judge reads.** `relation-yardstick` enumerates the ids to rule on: every module and stratum of the cited baseline, and of its claims only the design's premises and those it declares broken. For each id the judge rules `breaks` or `stands`, reading the baseline's statement of it and the design. The prompt shows the previous decision's rulings, each marked by whether the record moved under it (`relation-prior`). An unexplained reversal on an unmoved id is not taken (`held-to-prior`).

**What it depends on.** nido already defines a per-item footprint: `relation-prior`'s `moved?` is true when the baseline's statement of the id changed, the design sentences naming the id changed, or its `:breaks` membership moved away from the earlier ruling.

| Rulings with a predecessor (5,828) | unchanged | changed |
|---|---|---|
| same design, footprint unmoved | 1,859 | 0 |
| earlier design, footprint unmoved | 3,409 | **7** |
| earlier design, footprint moved | 527 | 26 |

And by whether the design mentions the id at all:

| | ruled `stands` | ruled `breaks` |
|---|---|---|
| not mentioned, not under `:breaks` | 2,158 | 12 |
| mentioned, not under `:breaks` | 1,172 | 14 |
| under `:breaks` | 6 | 2,509 |

**Decomposition.** Each ruling is already one judgement on one item. As a v0.7 claim: owned by the design's citation of its baseline; the proposition is "this design's declared status for item X is right"; the footprint is nido's own `moved?` set. Realm: design. The survey item is part of what the design knows of the world (*K*, §6.6). The trace reads two texts and no code.

**What the footprint misses.** 7 changes happened with nothing in the footprint moving. 12 items the design never mentions were ruled broken. A design can break an item without naming it. That is the case v0.7's L9 (footprint) is for: a claim whose `:about` reaches an element the item describes should carry an assumption about it, or name it.

**Most of these are nearly decided by the declaration.** 37% concern items the design never mentions (99.4% ruled `stands`). 43% concern items it lists under `:breaks` (99.8% ruled `breaks`). The judgement that carries information is the 20% that are mentioned and not listed. *Inferred:* defaulting the first two groups from the declaration and asking only about the third would have missed 18 of the 32 disagreements with `:breaks`, the ones that are this check's catches. A computed L9 could recover the 12.

## 4. `relation-honest`

**What the judge reads.** The relation the design declares, its `:breaks`, `:note`, and the baseline's modules and extension points.

**What it depends on.** It is a function of the relation rulings:

| `relation-honest` | rulings agree with `:breaks` | disagree |
|---|---|---|
| held | 162 | 0 |
| broken | 1 | 13 |

19 of its 20 flips coincide with the agreement flipping. nido already enforces this: `relation-held` makes the check broken whenever a ruling contradicts `:breaks`.

**Decomposition.** None needed. It is a computed claim: `honest(d) ⇔ ∀X. ruling(X) = breaks ⇔ X ∈ breaks(d)`. It should not be asked of a judge. The one decision that broke it while every ruling agreed with `:breaks` did so through a single finding filed under it.

## 5. Premise rulings

**What the judge reads.** `model/premises`: the survey's claims that the design rests on, derived (claims about an element the design names, or cited by id), minus those broken or restated. The judge checks each against the CODE and rules `confirmed` with file:line, `refuted` with a finding, or `unchecked` with why. Clearance waits on every premise confirmed (`standing`).

**What it depends on.** On the large workstream the 207 rulings are on **3** survey claims, re-checked in 71 decisions. 52 changed against the previous ruling of the same id, all between `confirmed` and `unchecked`. 46 of those 52 were at an unchanged tree. None was ever refuted on the large workstream. On the small one, 1 of 2 was refuted.

**Decomposition.** Already per claim. Owner: the survey claim. Footprint: its statement and the code its `:checked-at` cites (pessimistically, the tree). Realm: this is evidence in the implementation realm, a statement about the existing code checked against the code. The design holds an assumption grounded in it.

**Carry.** A confirmation whose statement and tree are unchanged: 141 of 207 (68%). Statement alone: 161 (78%). Of the 141, the reading that was made anyway said `confirmed` 120 times and `unchecked` 21 times, never `refuted`.

## 6. `goal-served`

**What the judge reads.** The intent's goal and Done-when lines, every claim, the summary and shape, and the rejected alternatives (`design-prompt`). `goal-coverage-rule` already asks for it per part: for each `;`-separated part of each Done-when line, name the clause key (`<id>#<n>`) that discharges it and rule whether the clause's text agrees. A clause contradicting a line is reported under `goal-served`. A part with no clause under-serves. Over-serving asks whether a strictly smaller design would do. A claim adopting a rejected alternative breaks it.

**What it depends on.**

| | large | small |
|---|---|---|
| decisions / broken | 176 / 53 | 55 / 24 |
| flips / pairs | 37 / 175 (21%) | 19 / 54 (35%) |
| flips on the same design | 5 of 57 (9%) | 3 of 18 |
| broken decisions whose findings name a claim | 51 of 53 | 23 of 24 |
| broken findings naming no claim | 3 of 120 | 3 of 43 |

Flips by what moved (large): the claim the broken side named was edited 14; other claims moved 7; the intent moved 6; only elements, routes or `:open` moved 5; nothing moved 5. The judge's notes are coverage maps: line *i* → clauses. A flip is one line losing or gaining its clause (samples in `~/Code/notes/fabric-phase-0/w2/README.md`).

**Decomposition.**

1. **Each Done-when part is an obligation on the design.** Owner: the design. Met by a fulfilment justification (§8.2) whose premises are the discharging clauses. Judged: "these clauses discharge this part, and their text agrees with it". Footprint: the part's text and the clauses. This is under-serving and contradiction.
2. **Each claim does not adopt a rejected alternative.** Owner: the claim's owner. Footprint: the claim and `:rejected`.
3. **Each claim serves some part.** Computed: the claim is a premise of some fulfilment justification. A claim that is not is over-serving.
4. **Minimality**, judged per justification: no strict subset of its premises discharges the part. Footprint: the justification.

Realm: the obligations come down from the intent, which is a level above the design. The traces read the intent's text and the design's.

**Carry.** As claim units (2 and 3 per claim, intent unchanged): 2,995 of 4,297 (70%); with the prior on an earlier design, 1,568 (36% of all units). Then negative: 21 (0.7%). The residual (intent, rejected list, set of claim ids) was unchanged on 84 of 118 cross-design pairs. Carried whole, with the whole record as the footprint, only 21 of 118 cross-design judgements would carry.

## 7. `stratified`

**What the judge reads.** The strata the design touches, the levels as the baseline reads them (`levels-block`), each stratum's interface and readings, the claims. Four questions: PLACEMENT (each part written in its stratum's vocabulary), BARRIER (a restated stratum grows only with a reason), LEVEL (each declared stratum is a level), FIT (a levelling that would make this change markedly simpler has been answered).

**What it depends on.** 47 flips in 175 pairs (27%); 7 of 57 on the same design (12%). Of the rest: the named claim moved 8; other claims moved 17; only elements moved 10 (strata are elements); the intent moved 3. 33 of 35 broken decisions name a claim or stratum. The notes name one stratum and one interface member or placement.

**Decomposition.** PLACEMENT, BARRIER and LEVEL are per stratum. Owner: the stratum element. Footprint: its entry, its baseline entry, the elements its interface names in brackets, the claims about any of them. nido already has a per-stratum judge for LEVEL (`:strata-read`, `StratumReading`); brian's ledgers contain none. FIT is a **unit claim** of the design over the area it touches. Its footprint: `:strata`, the stratum entries, `:rejected`, `:seams`. Realm: design.

**Carry.** Per stratum: 856 of 1,021 (84%); prior on an earlier design, 517 (51%). Then negative: 15 (1.8%), the highest of any kind. FIT's footprint was unchanged on 62 of 118 cross-design pairs. The small workstream's designs declare no stratum elements, so it has no per-stratum units.

## 8. `data-shaped`, `routing-coherent`, `decomposable`

**`data-shaped`.** Reads the data the design introduces or reshapes, and asks the judge to cite the line of the record committing to it. 26 flips in 117 pairs (22%), 6 on the same design. 13 of 15 broken decisions name exactly one claim. Decomposed per claim: owner, the element holding the data; footprint, the claim and its `:about` elements. Carry 2,678 of 3,357 (80%); earlier design 1,506 (45%); then negative 4 (0.1%).

**`routing-coherent`.** Reads the routes, the health observations they cite in the baseline, and the seams. 2 broken in 176; 4 flips. Its findings name no claim. It is a **unit claim** of the design: "the routes keep this one story". Footprint: routes, the cited observations, seams, the intent. Unchanged and held: 150 of 175 (86%); earlier design 93 (53%); then negative 1.

**`decomposable`.** Asked only of a design without strata; none in either ledger. Its own prompt says it never blocks and does not change the recommendation. It is a reading of the development cut, not a claim. Drop it from the fabric.

## 9. Carry estimate, large workstream

Method. Each recorded judgement counts once. A decomposed check counts as the fraction of its units that carry, applied to its recorded count. Footprints are design text only, as §6.6 says a design's traces are. `relation-honest` counts as carried in full, since it becomes computed.

| Kind | Recorded | Carries, all priors | Carries, prior on an earlier design |
|---|---|---|---|
| relation rulings | 5,871 | 5,275 | 3,416 |
| `relation-honest` | 176 | 176 | 176 |
| premise rulings | 207 | 141 | 69 |
| `goal-served` | 176 | ≈123 | ≈64 |
| `stratified` | 176 | ≈148 | ≈89 |
| `data-shaped` | 118 | ≈94 | ≈53 |
| `routing-coherent` | 176 | 150 | 93 |
| **total** | **6,900** | **≈6,100 (89%)** | **≈3,960 (57%)** |

The second column counts second readings of the same design, which nido's two-readings rule asks for; the third matches the phase 0 convention.

Sensitivity. A whole-tree key, phase 0's R1, would also require the tree to be unchanged. It was unchanged on 71 of the 83 cross-design pairs where both decisions record one; 35 pairs record none.

## 10. What this contradicts

**In the plan.**

- *Risk table: "checks such as goal served read the entire design … they are claims of the design as a unit."* `goal-served` is the most decomposable of them. nido already asks for it per Done-when part, and 51 of 53 broken readings name claims.
- *Phase 5 defers "intent as a third level".* Decomposing `goal-served` needs the Done-when parts as obligations from a level above the design. W3 either carries three levels, or models the intent as something the design is obliged to, from phase 2.
- *§6 item 2 sizes the problem by relation rulings outnumbering per-claim judgements.* They are already per item, they carry under nido's own footprint 90% of the time, and four fifths of them are nearly decided by the declaration.

**In v0.7.**

- *No claim can be unwanted for serving nothing.* `wanted(γ)` follows the owner. Over-serving needs a relevance law: every design claim is a premise of some justification toward an upper obligation. It would be computed over justifications, so it is a law, not a judgement.
- *§6.6 says no status in one level is computed from another's.* nido's clearance waits on premises confirmed against the code. And §8.2's grounding row admits only concept guarantees, while §6.6 grounds *K* "in a survey or a concept". A survey claim checked against the code needs a row, or the survey has to count as a concept.
- *P6, judge determinacy.* Whole-design checks flip on an unchanged design 9% (`goal-served`), 12% (`stratified`) and 15% (`data-shaped`) of the time. A carried unit was overturned 0.1% to 1.8% of the time. *Inferred:* decomposition is also how these judgements become determinate enough to cache.

## 11. Consequences for W3 and phase 2

1. **Make `relation-honest` a computed claim** over the per-item rulings. It costs nothing and removes 176 judgements.
2. **Relation rulings and premise rulings are ready to be fabric evidence now.** Their footprints exist in nido (`relation-prior`, `:checked-at`). Phase 2's ledger producer can take them as they are.
3. **W3 needs intent as a level**, or an equivalent obligation source, for `goal-served`. It also needs the relevance law and a grounding row for survey claims. This widens phase 2 beyond "two realms".
4. **Fulfilment justifications are the first authored justifications** worth having. nido's clause keys (`<id>#<n>`) per Done-when part are already their premise lists.
5. **Per-stratum readings exist** (`:strata-read`) and are unused on brian. Asking PLACEMENT and BARRIER per stratum as well would leave FIT as the one unit judgement of `stratified`.
6. **Two unit claims remain**: FIT and `routing-coherent`. Both have footprints far smaller than the record. Neither needs anything new in the model.
7. **Cost.** All of these are answered in one judge call. Carrying them saves judge attention only if the call is narrowed to what is due. That is W5's concern, and it is not measured.

## 12. Limits

- Two workstreams of one project. Brian declares no canvas, so the footprints are approximations from record text: a claim's `:about`, bracketed names in a stratum's interface, nido's sentence matcher.
- "Then negative" is counted only where the new decision filed a finding naming the unit. A broken check whose findings name no unit (3 of 120 for `goal-served`) is missed.
- The decomposed shapes were not run through a judge. Whether a judge asked per part answers as it does inside the whole is not known. The flip rates on an unchanged design suggest it would be steadier; that is inferred.
- Units are per claim or per stratum. A real decomposition per Done-when part or per data shape would have different counts.
- The phase 0 caveats apply: run reports are missing for some decisions, and `immutable=1` does not read the WAL.
