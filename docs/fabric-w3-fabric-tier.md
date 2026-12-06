# W3: `fukan.fabric`, liveness on three levels

*Brief for the mothership, 2026-12-06. Workstream W3 of `fabric-rollout-plan.md` §7 (its phase 2). Repo: fukan. Starts once W1 has landed: every node carries a digest, and `identity`/`digest` are readable by rules.*

## Why

nido decides what to re-check by whole records: a design, a review, a clearance. One reworded claim can make a whole cleared design be judged again. The fabric keeps a verdict per claim, with a trace of what it read, and derives from the model which claims are **due**. A verdict is reused until something in its trace moves.

Phase 0 and W4b measured the stakes:
- carrying per claim leaves 31–35% of design-round judgements due;
- nido's current keying leaves far more due than per-element keying would.

This workstream builds the tier that computes that. nido starts using it only in W5, in shadow.

The model is `fabric-model-v0.7.md`. Its §9 is the formal statement. This brief says which part of it to build now, and how it must sit in fukan.

## What is known already

Spike V1 (v0.7 §15) ran the core of the calculus on a toy model in fukan's engine:

- **`met` must be a walk** along the ordered premises. "No premise is unmet" is refused as unstratifiable, and a law reading it makes the whole check undecidable.
- **No arithmetic.** fukan's datalog has none, so "the next premise" needs either a registered successor predicate or a helper relation ("nothing in between").
- **Comparisons in a negation.** A negation whose variable is only compared, never bound, is refused. "No later evidence" must go through a named helper.
- **Cost grows with the depth of support**, quadratically, and the cause is not diagnosed. 2,000 shallow claims evaluate in 1–2 s. A chain 1,000 justifications deep takes 8 s for `met` and 28 s for `due`.
- **Not tested:** obligations as pairs, and the unit statuses.

Spike V2 found two things for this workstream:

- **Producer references by id string work.** A record whose subject is gone fails to join, and a law can find it as an orphan.
- **Not tested:** a trace stored as nested (id, digest) pairs.

fukan's own notes in `CLAUDE.md` on query cost apply in full. Read the ones on inlining, orientation and negation before writing a rule. The `signature-differs` case is the warning: a relation reached from a negation was evaluated over its whole domain and cost 114 s. `valid`, `latest`, `cleared` and `unrebutted` are all negations over the ledger.

## THE TEST

| Mechanism | Kernel form | Semantics? |
|---|---|---|
| `Level`, `Claim`, `Justification`, the `Realizes` link | **declaration** | new sorts, so a growth of Σ |
| `Evidence`, `Rebuttal`, `Acceptance`, read from the ledger | **fact**, from one producer | none beyond the facts |
| the calculus: `valid` … `due`, `rootcause` | **rule**, closed derived relations | definitional |
| `computed`, the answer of a computed claim | **rule** with an open head | accumulative: a vocabulary adds bodies |
| justification form, well-founded support, footprint (L5, L6, L9) | **denial** | constraint refinement |
| flags: unassigned, compound, L10 relevance, orphan records | **rule**, read by the verb | none: readings, not laws, in this phase |
| the liveness verb | none: a printer, like `describe` | none |

If a piece of the design does not fit one of these rows, stop and say so in the change description. Do not build it.

## Scope

### 1. The tier

- **Placement.** A new shipped tier `fukan.fabric.*` beside `fukan.common.*`. It has its own index namespace, which is loaded by require, never discovered.
- **Dependencies.** It depends on the kernel and on `fukan.common.vocab.grouping` at most. The kernel names nothing of it.
- **Organisation.** As in `fukan.common`, one file per element, holding its structure and its laws.

### 2. Sorts (v0.7 §9.1–9.2, cut to this phase)

**`Level`.** The tier fixes no levels; a project authors them. Phase 2 supports exactly one ladder of three: intent, design, implementation. Each level names the level directly above it. A law refuses any other shape.

**Level membership.** An element's level must be readable for authored and produced nodes alike, and the producer must not learn about levels. One way that meets this:
- an authored node belongs to a level by a membership slot on `Level`;
- produced nodes belong to a level by their plane label, for example `"code"` for implementation.

Choose and document. An element in no level owns no claim (a law).

**`Claim`.** It has:
- text (its doc);
- `:owner`, exactly one element, though it may be absent: unassigned (§8.3);
- `:reads`, the footprint, one or more elements;
- `:kind`, guarantee or assumption;
- `:source`, computed or judged.

A claim's level is its owner's level.

**`Justification`.** It has an owner, a target node, and `:premises`, an ordered slot of nodes. There is a justification form for each authored origin of §8.2: composition, fulfilment and grounding. Grounding cites concepts, which arrive later, so here it is only declared.

**`Realizes`.** An authored link with `:lower`, `:upper`, `:formal` and `:cancels` (claims of the upper element). L2 holds:
- the lower element's level is directly below the upper's;
- a formal link passes every claim of `:upper` that it does not cancel to `:lower` as an obligation ω(ℓ, γ).

**Obligations.** An obligation needs an identity, because evidence, rebuttals and justifications name it. Derive it from the pair: a stable string from the link's and the claim's identities. Its digest combines theirs. Obligations as pairs are untested (V1). Spike them first, and settle the encoding before any calculus rule is written over them.

**Out of this phase:** concepts and `instantiates`, `contains` as a fabric axis, bridges, minted justifications (adoption, permission) and groups. nido's own `contains`, through `fukan.common`'s genus, is what `interior(u)` reads.

### 3. The ledger and its producer (v0.7 §7)

**Format.** fukan owns the format; whoever runs sessions stores it. Records are appended, never edited: one EDN map per line, in one or more files the caller names. The three kinds:

- **Evidence**
  - `:id`, a string;
  - `:subject`, an identity string: a claim, an obligation, a justification or a rebuttal;
  - `:aspect`, `:truth` or `:form`;
  - `:verdict`, `:holds` or `:fails`;
  - `:by`, the judge;
  - `:at`, an instant;
  - `:trace`, a vector of `[identity digest]` pairs, which always includes the subject.
- **Rebuttal**
  - `:id`;
  - `:aim`, an identity string;
  - `:against`, `:truth` or `:demand`;
  - `:by`, `:at`, `:text`.
- **Acceptance**
  - `:id`;
  - `:of`, a rebuttal or node identity;
  - `:read`, the digest accepted;
  - `:by`, `:at`.

Write the format as malli schemas. Refuse a malformed record at read time, naming its file and line. Do not skip it.

**Producer.** A model producer (facts only) on its own plane, for example `"ledger"`. It joins records to nodes by identity string, never by entity reference. A record whose subject or aim is gone builds fine and surfaces as an **orphan** (a reading). A trace pair naming a missing identity makes that evidence invalid.

**Time.** "Later" must be decidable without arithmetic. Use the registered comparator, or a helper relation, as V1 found. The record id breaks ties between two records at one instant. State the rule.

### 4. The calculus (v0.7 §9.5, cut to this phase)

**Relations.** Build these as closed derived relations:
- `valid`, `latest`, `holds`;
- `accepted`, `cleared`, `open`, `unrebutted`, `undisputed`;
- `wanted`, for elements, claims and obligations;
- `met`, for justifications, guarantees, assumptions and obligations (fulfilment and justification only: no adoption or permission);
- `justified`;
- `unassigned`, `live`, `due`, `moot`;
- `waiting`, `rootcause`;
- `activated`, `exposed`, `reoriented`.

**Rules for writing them:**
- Only `:aspect :truth` evidence feeds `holds`.
- Keep the stratification §9.5 states:
  - `valid` … `undisputed` read no `wanted` or `met`;
  - `wanted` and `met` are each positive in themselves;
  - statuses sit above both.
- `met(j)` is a walk over the premise order.
- Every relation reachable from a negation leads each body with what restricts it.

**Root.** `root(e)` reads the top level: an element of the intent level with nothing above it is a root.

**Computed claims.** Declare an open relation `(computed ?claim ?verdict)`. A vocabulary adds bodies for the claims its laws decide. A computed claim with no body answering it is neither held nor failed, and the verb says so.

**Form, apart from truth (§5.2).**
- A claim is **compound** when its latest valid `:form` evidence fails.
- It is **unformed** when it has no valid form evidence.
- A compound claim is never live: it is due, and its root cause is its form.
- Unformed is a flag. The verb also shows the mechanical signs for a judge to look at: several sentences, or clauses joined by a conjunction. These are a reading computed from the text, never a verdict.

### 5. Laws and flags

**Laws** (denials, in `check`):
- L2, as cut above;
- L5, justification form;
- L6, well-founded support;
- L9, footprint within the owner's interior or its assumptions;
- the level-shape law of §2.

L7 (encapsulation) needs `refers`, which nido's canvas does not produce yet. Leave it out and say so.

**Flags** (readings that the verb reports and `check` does not):
- unassigned claims;
- compound and unformed claims;
- L10 relevance;
- orphan records.

v0.7 says these are flagged while forming and refused once live. Refusal is a cut-over decision (phase 4), so here they stay flags, and nido's `check` cannot go red because of them.

### 6. The verb

Add `fukan.cli liveness`, separate from `check`:

```
clojure -M:fukan -m fukan.cli liveness [--src src] [--spec-dirs canvas] --ledger <file>… [--format edn|text]
```

**Answer.** Per wanted node:
- its status: live, due or moot;
- when it is due, whether it is a root cause and why: no valid evidence, failed, rebutted (naming the rebuttal), a premise not met, or compound.

Then the unit statuses, and the flags.

**Conventions.** The same as `check`:
- stdout is the report, stderr is narration;
- names are resolved and tuples kept as data.

**Exit codes:**
- 0: nothing is due and no flag is raised;
- 1: something is due, or a flag is raised;
- 2: undecidable.

Being due is normal and 1 is not an error, but a consumer must still be able to tell 1 apart from 2.

**`--src`.** It is optional. Without it, implementation-level claims about code have nothing to read, and the verb says that, rather than reporting them due.

## Out of scope

- Concepts and `instantiates`. These are also what the L8 concept trace and L11 Instantiation need (v0.7, added 2026-12-06).
- Minted justifications, bridges, groups, conjunction, levels beyond three.
- Any change to nido. W5 writes nido's ledger and reads the verb.
- Refusing flags in `check`.
- Writing the ledger: fukan only reads it. A small append helper with the schema is fine, as a library function.

## Done when

1. **The tier loads.** `fukan.fabric` loads by require. `fukan check` stays green on fukan and on nido with the tier loaded and no fabric instances authored, and nothing in either model changes.
2. **The calculus has a reference model.** A test canvas and ledger, committed under `test/`, cover every row of §9.5 this phase builds. They include at least:
   - alternative justifications;
   - a zero-premise justification;
   - a cleared rebuttal and an accepted one;
   - an acceptance that lapses when its subject is reworded;
   - a regression;
   - a two-claim cycle, where neither is met;
   - an obligation met by fulfilment, and one cancelled;
   - a moot claim whose purpose was disputed;
   - a compound claim;
   - an orphan record.

   Each expected status is written in the test, not read back from the engine.
3. **Carrying works on digests.** In a test:
   - rewording one claim makes exactly its evidence invalid, and the claims it supports become due through it, each with the reworded claim as root cause;
   - changing one function body invalidates exactly the evidence whose trace holds that function.
4. **The verb answers** on the reference model and on nido's canvas, where it reports every claim unassigned or unjudged and exits 1, without error.
5. **Cost is measured and stated.** On nido's canvas, and on a synthetic model of 2,000 claims at support depth 10, 100 and 1,000, report the verb's wall time over three runs each.
   - Target: nido's canvas under 10 s, with no relation over 120 s at any measured depth.
   - V1's quadratic growth is either explained and fixed, or explained and shown not to matter at depths nido has (report nido's deepest support chain once W5 migrates it; until then, the depth of its premise sets).
6. **Replay rerun, after landing.** The phase 0 replay is rerun through the real tier outside the mothership, because it reads another project's ledger. The mothership's part is to record, in the change description, the revision that carries the tier and the ledger schema.

## Hints

- V1's encodings are the starting point, not the design. Re-derive them against §9.5. The spike skipped obligations and unit statuses, and those are where it can break.
- For a new derived relation, ask whether it filters on a var its head does not expose (fukan's `CLAUDE.md`, "when not to inline"). `latest` does.
- Rules over the ledger should restrict by the subject's identity string first. Evidence is the largest sort the tier will hold.
