# W1: kernel identity and digests

*Brief for the mothership, 2026-12-05. Workstream W1 of `fabric-rollout-plan.md` §7 (its phase 1). Repo: fukan. Starts once W0 has pinned nido's fukan dependency.*

## Why

A verdict carries across a change only if what it read did not move. Phase 0 measured the stakes on brian's ledger. A verdict keyed on claim content alone would have carried in 56% of post-supersession judgements. Keyed the way nido keys it today, it carries in 14%, because nido keys on the whole tree. Per-element identity is most of that gap.

Spike V2 (`fabric-model-v0.7.md` §15) established what exists and what does not:

- Every node has a stable `:entity/id`, readable by a rule. Authored ids are the declaring namespace plus the var symbol.
- **No digest is stored.** The only digest is the CLI's `:declaration`, which is computed by printing each instance (`src/fukan/cli.clj` l. ~473). That costs about 6 ms per node and would roughly double fukan's own build if done at assembly.
- **Code has no body digest.** The extractor keeps no source text, location or hash, so a function's identity today moves with its name, flags and calls, not its body.
- **Two silent failures.** A reference to a missing id builds without error. Two roots with one id merge into one node (`src/fukan/cozo/build.clj`, the `node-by-id` merge).

## THE TEST

| Mechanism | Kernel form | Semantics? |
|---|---|---|
| a digest per node | **fact**, stamped at assembly | none: no law reads it until W3 |
| `identity` and `digest` substrate relations | **rule** over stored attributes, definitional | none: conservative views |
| a source digest per function and namespace | **fact**, from the producer | none |
| refusing a dangling ref or an id collision | not a form: a load-time error, like the existing duplicate-symbol refusal | removes a silently wrong model |

## Scope

1. **Digest of an authored node, at assembly.** In `src/fukan/canvas/core/assemble.clj`, compute a SHA-256 over a canonical value of the instance:
   - its sort tag, name and doc;
   - its scalars;
   - its slot targets, by `:entity/id`, keeping order where the slot is ordered and sorting where it is a `[:set …]`.

   Store it as `:digest/self`, outside the `val/` attributes, so no law or print-dual mistakes it for authored content. Do not compute it by printing the form.
2. **Digest of a produced node.** The same function, applied in `build.clj` to produced nodes, so authored and extracted nodes answer the same question.
3. **Source digest for code.** In `common/fukan/common/extraction/`, hash the source text of each function's form and of each namespace file. clj-kondo's analysis gives the row and column span. Store it as `:digest/source` on `Fn` and `Ns`. A function whose body changed and whose name, flags and calls did not must get a new digest.
4. **Substrate relations.** `(identity ?n ?id)` and `(digest ?n ?d)` (self or source, whichever the node has), compiled to direct stored-relation access as `cozo/query.clj` requires. No view.
5. **Fail loudly.**
   - A `[:entity/id x]` reference with no node `x` throws at build, naming the referring node and slot.
   - Two distinct roots with one `:entity/id` throw at build, naming both. Content-deduped `^:value` nodes are exempt: merging them is their meaning.
6. **One digest, one function.** The CLI's `:declaration` digest hashes the printed instance form: named targets by symbol, anonymous values inline. That is the same content as item 1, so the CLI reads the stored digest and the printing digest is deleted. There is one function that computes a node's digest, and everything that reports one calls it.

   The value changes once. nido's settlement keys hold today's values, so on nido's side the switch must translate, never simply unsettle. Deliver with this workstream:
   - a CLI mode, for one release, that prints both values per element on the same tree;
   - a note to nido: when it advances its fukan pin past this change, it rewrites each recorded `:declaration` digest that equals the old value of that element on the pinned tree to the new value of that element. A recorded digest that does not match was stale already and stays as it is.

## Out of scope

- Any fabric sort, ledger or liveness rule. That is W3.
- Digests of individual claims inside a nido canvas claim vocabulary, beyond what item 1 gives every node.
- Per-block digests inside a function (v0.7 Q10).

## Done when

1. Every authored and every extracted node in fukan's own model and in nido's canvas carries a digest. Two builds of an unchanged tree give identical digests. On a scratch copy:
   - changing one function's body changes exactly that `Fn`'s and its `Ns`'s source digests;
   - rewording one instance's doc changes exactly that node's self digest.
2. A rule can compare a recorded digest with the current one. A test does this through `q`, for one authored and one extracted node.
3. The two refusals throw with the stated messages, each with a test. fukan's and nido's canvases still build, or every case they surface is fixed and listed in the change description.
4. `fukan check` stays green on fukan and on nido. The CLI `elements` output keeps its shape. `:declaration` now comes from the stored digest. The both-values mode exists and is documented.
5. Build time on nido's canvas, with extraction, is measured before and after, three runs each, and reported. A growth above 10% is explained before landing.
6. **Replay rerun, after landing.** How far per-element digests move the pessimistic carry figure is measured outside the mothership, with the phase 0 replay, which lives off the repo because it reads another project's ledger. brian declares no canvas, so the rerun needs a canvas-bearing project's ledger with enough history. The mothership's part is only to record, in the change description, the revision that carries the digests.
