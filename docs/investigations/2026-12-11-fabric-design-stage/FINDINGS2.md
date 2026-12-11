# Re-envision Design stage on the fabric — simulation round 2 (2026-12-11)

fukan: workspace ~/Code/fukan-worktrees/fabric-cutover (main 59624555 + patches below).
Harness: sim/harness/sim/{h2,fixture}.clj; scenarios2/; lab/lab1.clj. Run: ./runall2.sh

## Results
T1 intent↔design 10/10, T2 begin state 4/4, T3 two workstreams 8/8 — identical in both homes
(design in canvas/ vs design held by nido as facts). Lab 1: trace granularity.

## The design stage (one loop, no Baseline)
1. affirm    the fabric reports which scope namespaces a design element covers (realization
             links code→element). Uncovered ones are established from the code. No flag: a
             project on fukan covers its scope already, one that is not establishes it once and
             later workstreams reuse it (T2: w2 established 1 of 2, reused the board).
2. envision  the designer edits the design and links it to the Done-when: each part is an intent
             element; an element serving it realizes it formally; a fulfilment justification
             names the design claims that meet it.
3. converge  liveness → judge (root-cause due claims, forms, stale arguments), person
             (assumptions), designer (compound, failing rules, refuted arguments, unserved
             parts); only what SERVES this workstream's parts is asked.

## Reconvergence measured (T1)
part reworded → 1 argument asked · argument refuted → designer, then 1 claim + 1 argument ·
new part → designer places it → 1 claim + 1 argument · code breaks a claim → 1 claim, and exactly
the Done-when part it serves is shown at risk.

## Traces (lab 1, 10 edits)
module 30 wasted/0 missed · public fns 8/3 · public+private callees 11/1 · SPLIT 2/1.
Claims name modules/operations only; the trace follows public fns + the private fns they call.
Contracts (signatures, op lists) are declarations checked by correspondence, not judged.

## fukan patches (made)
- facts references resolve: an id the model holds is a real reference (Ref), so cancels,
  obligation link/claim, justification target/premises, child all read facts like canvas.
  fabric-resolves accepts any node, not only authored ones.
- fabric-irrelevant: "below the top" as documented (top-level parts were flagged).
## fukan patches (still owed)
- leave the docstring out of a fn's source digest (lab e8);
- flag a public fn in a covered module that no design op accounts for → designer (lab e7);
- (maybe) a relation for unserved intent parts (harness computes it today).

## Decisions surfaced
- the design stage asks only what serves this workstream; the module's other claims broken by
  this workstream's code are the LANDING gate's to re-confirm.
- an accepted guarantee does not exist: residual risk = assumption accepted with its finding.
- clearance with unaccepted assumptions (open from round 1).

## Checks
fukan suite on the patched workspace: 646 tests, 2283 assertions, 0 failures.
Liveness over nido's whole canvas + code: cold CLI 36s (pin and patched alike — the patch costs
nothing); warm in one JVM 18s per read (build 9s + report 9s). 784 claims unassigned.
The sim's small models read in ~4s. A design loop needs the read SCOPED to the workstream's area.
