# W0: record now what cannot be rebuilt later

*Brief for the mothership, 2026-12-05. Workstream W0 of `fabric-rollout-plan.md` §7. Repo: nido. Independent of all other fabric work.*

## Why

Phase 0 (`fabric-phase-0-report.md` §3.4, §3.6) could not size the trail's avoidable rework, because nothing in the ledger says which claims a trail record depended on. It also could not check settlement for 2,579 readings, because a decision does not say what it skipped as settled. Every week that passes adds history that a later measurement cannot use. These are small additions to records nido already writes. They change no behaviour.

A second, unrelated item rides here because W1 needs it first: nido must stop following fukan's working copy.

## Scope

### 1. Trail records name the claims they bear on

Add an optional `:claims` field, a vector of claim ids from the cited design, to these records in `src/nido/coordinator/report.clj`:

| Record | Schema | Who fills it |
|---|---|---|
| a review finding | `ReviewFinding` (l. ~2268) | the reviewer, for the claim or claims the defect contradicts or puts at risk |
| a finished layer | `LayerCompleted` (l. ~4313) | the builder, for the claims the layer works toward |
| a finished implementation | `ImplementationCompleted` (l. ~1819) | derived: the union of its layers', when every layer names some |
| a QA step | `QaStep` (l. ~4353) | the planner, for the claims the step exercises |

Rules:

- Optional, and absent on every older record. An empty vector is refused; "bears on no claim" is a different statement from "not said", and only absence means the second.
- Ids must name claims of the design the record cites. Check that at write time, as the other id-citing fields are checked.
- The prompts that produce these records ask for the ids. A finding against "the design as a whole" names no claim and says so in its text; do not invent a catch-all id.
- `DesignVerdict` already carries a claim id per ruling, so it needs nothing.

### 2. A decision records what it skipped as settled

Add to `DesignDecision` (l. ~3464), and to `BaselineReview` (l. ~3285) if it settles the same way, an optional field:

```clojure
[:settled-skips {:optional true}
 [:vector [:map {:closed true}
           [:id string?]            ; the subject not shown to the judge
           [:settled-by int?]]]]    ; the :seq of the decision whose ruling settled it
```

It is written from the same settlement result `nido.review.settled` already computes when it decides what to show the judge. Today that result survives only in the run report, which is not kept. Absent means "not recorded"; `[]` means "nothing was skipped", and is written whenever settlement ran.

### 3. Pin fukan

nido resolves fukan through the user-level `:fukan` alias, which points at fukan's working copy (`{:local/root ".../Code/fukan"}`). W1 and W3 will change fukan for weeks, and every live round would read whatever state it is in.

- Point the alias at a dedicated jj workspace of fukan (for example `~/Code/fukan-pinned`), advanced only on purpose to a named revision.
- Record the pinned revision where nido can report it: the fukan revision a design check ran against goes into the check's output or the record that cites it.
- Document how to advance the pin. Advancing it is a deliberate act, never a side effect of working on fukan.

## Out of scope

- Using any of these fields. Nothing reads them yet. Phase 3d makes them traces.
- Backfilling old records.
- Any change to settlement, carrying or clearance.

## Done when

1. The four trail schemas and `DesignDecision` accept the new fields, refuse malformed values, and every existing ledger in the test fixtures still validates.
2. The producing prompts ask for claim ids, and one real workstream run on the mothership shows them filled on findings, layers and QA steps.
3. A decision written after the change carries `:settled-skips`, and for that run it agrees with the run report's skip count.
4. nido's fukan alias resolves to the pinned workspace. A commit to fukan's working copy does not change what `bb` design checks run against, shown by one check before and after such a commit.
5. nido's own `fukan check` stays green.
