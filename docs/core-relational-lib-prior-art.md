# A functional-relational library: prior-art survey

*Draft, 2026-12-08. Input to the library's design cycle. It surveys prior art against the requirements in `core-architecture-overview.md` §7. Three areas were surveyed in parallel from primary sources (papers, official docs, design posts). Claims the surveyors could not verify this session are marked as such in their notes and are not relied on here.*

---

## 1. Verdict

**Build, don't adopt.** Nothing surveyed combines a clean log, incremental maintenance and traces in an embedded Clojure library:

| Has | Lacks | Systems |
|---|---|---|
| incremental maintenance at scale | embedding, a JVM, small-workload ergonomics | differential dataflow, DBSP/Feldera, Materialize, Noria, Rama (Rust engines or clusters) |
| traces / truth maintenance | log, positions, catch-up, delta subscriptions | Clara Rules |
| Tar-Pit FRP in Clojure, materialized views, added/deleted deltas | log, time, persistence, traces (self-described experiment, v0.1.7) | relic |
| the log, database-as-value | any maintenance of derived data | Datomic, XTDB, Datalevin, DataScript |
| the Tar-Pit model as a whole | maintenance (re-evaluates and diffs whole expressions), the JVM | Project:M36 |
| Datalog over stored relations | maintenance (hand-written triggers, which don't propagate) | Cozo (also off-limits by the fukan boundary) |

**Read before writing:** relic's operator implementations (the evaluator), and Clara's truth maintenance and accumulators (traces and retraction). **Candidate store** for materializations: Datalevin (embedded, durable, LMDB). Keep it behind the materialization declaration so it can be swapped out.

## 2. Ideas that shape the design

These are grouped by the layer of §4 of the overview they inform.

### Essential: the log
1. **The log position is the clock.** It also serves as Salsa's revision, Datomic's basis-t and a frontier in dataflow systems. Every derived value carries `changed-at` and `verified-at` positions, so checking freshness is an integer comparison (Salsa, Preact signals).
2. **Facts at attribute grain** (Datomic's datom; relic's rows as maps). The unit of *change* is (relation, key, attribute)@position, even when the unit of *recomputation* is coarser.
3. **Persistence is a derivation** (Dedalus). "Current state" is derived from history, and time-windowed readings ("facts after position p", which is the new inbox) are bounded by their definition.

### Essential logic: derived relations
4. **The group key is the unit of recomputation.** Every system whose per-key function is opaque re-evaluates per key: differential dataflow's arrangements, DBSP's indexed Z-sets, Noria's keyed views, Salsa's query keys, Skip's keyed collections, re-frame's subscription vectors. nido's derivations are Clojure functions, so a derived relation declares `(inputs, group-key, f)`, and f runs over one group's slices of its inputs.
5. **Groups that grow with history must be folded incrementally, never recomputed.** This is the lesson of both incidents, and all three surveys reached it independently. A workstream is a group that grows (up to 574 entries); a project board is one that grows with the number of workstreams. Such a derivation must state an incremental step: Clara-style `reduce`/`retract`, or incr_map's `unordered_fold` with an inverse. Readings over many groups are **layered**: small per-key cells with cutoff below, and a fold over their keyed deltas above. They never rescan.
6. **Know which derivations are monotone** (CALM, Bloom). Monotone ones (append-only folds, unions) are maintained by insertion alone and need no retraction. Non-monotone ones (negation, "latest", "not yet heard", aggregates that can decrease) are where retraction, and therefore traces, carry their weight. The library should know which kind each derivation is: declared, or inferred from its operators.
7. **Early cutoff at every cell** (Salsa backdating, the cutoff functions in Incremental and signals). A recomputation whose result is equal propagates nothing.
8. **Durability tiers** (Salsa). Most of nido's 1,419 workstreams are closed and change rarely. Cells that read only cold inputs skip verification entirely when a hot input moves.
9. **No recursion or fixpoints in v1.** Nothing in nido's inventory needs them, and they bring in DRed/FBF and per-round state.

### Accidental: materialization
10. **Materialization is declared as data, beside the logic,** never inside it: relic's `mat`/`demat`, Tar Pit's hints, Materialize's indexes. The policy per derived relation is **eager** (maintained at every position), **lazy per key** (filled on first read and evictable, as in Noria; a missing key means *unknown*, never *empty*), or **unmaterialized** (computed on read).
11. **Snapshots are constructive traces** (Build Systems à la Carte): the key is hash(derivation definition, input `changed-at`s), the value is the materialization. That gives cold start from a snapshot at a position. Changing a derivation invalidates only what its definition hash reaches, which replaces today's source-hash snapshot key.
12. **Changed derivations rebuild blue/green** (Feldera's concurrent bootstrapping, Marten's versioned projections). The new version catches up from a mark beside the old one, which keeps serving, and swaps in atomically. Side effects are gated so a replay does not fire them again.
13. **Cold rebuilds run as one batch** (Feldera's backfill lesson). Folding the whole log as one large delta avoids delete-and-reinsert churn.

### Read model: subscriptions
14. **One change format: weighted deltas** (DBSP Z-sets, Materialize diffs, relic's added/deleted). `{row +1|-1}` keyed by the relation's key, both inside the engine and on the wire. Positional diffs (Electric's incseq) are wrong for relations.
15. **The subscription contract is Materialize's `SUBSCRIBE`:** a snapshot at a position, then deltas, plus **progress markers** that tell "quiet" from "stalled", and resume from any position within retained history. Add Rama's digest check with resync-on-mismatch as a cheap guard against drift.
16. **Push dirty marks, pull repairs, step once per position** (Adapton, signals, Incremental's `stabilize`). When the log advances, materialized and subscribed cells are repaired eagerly and everything else lazily on read. Readers never see a half-updated position.

### Control
17. **Feeders and observers are the effect boundary** (Tar Pit). The RHS-effects of rule engines (Clara, O'Doyle `:then`) are what to avoid. Per-cell concurrency caps and replay gating (Marten) belong in infrastructure.

## 3. Trace granularity: the open question

The surveys disagree on what is **stored**, and agree on everything else.

- **Agreed:** recomputation is scheduled per (derived relation, group key). Deltas are per tuple. Groups that grow with history need an incremental step.
- **Group-level stored traces** (dataflow and incremental-computation surveys). Each derived group records the input (relation, key) groups it read, their positions, and its definition hash. That is exactly what invalidation needs, it stays small, and f cannot be split finer anyway. Per-row "why" is answered on demand by re-running that one group's derivation with read-recording on (backward tracing as a computation, after Chothia et al.). Per-tuple traces kept permanently are self-adjusting computation's memory problem.
- **Per-tuple support traces** (relational-lineage survey). Every derived tuple carries the input tuple keys and positions that justify it, Clara-style. Invalidation and explanation read the same structure and retraction cascades, which matters for non-monotone derivations. It is affordable at nido's size.

**Recommendation for the design cycle.** Store traces at group level by default and answer "why" by replay. Make per-tuple support an opt-in a derivation can declare, for non-monotone derivations whose groups are large enough that replay is expensive. The two compose: a group's trace is the union of its tuples' supports.

Settle this with a prototype measuring three things on nido's real log:
1. memory per tuple of support on the widest aggregates;
2. the cost of replaying a "why" on the largest group;
3. how widely group-level invalidation fans out on cross-group joins.

All three surveyors flagged the same unknown: whether any nido derivation joins across groups finely enough that group-level invalidation fans out widely. Writing the overview's §5 inventory as derivations answers that.

## 4. What to avoid

| Avoid | Seen in | Why |
|---|---|---|
| Re-running a whole group or expression and diffing | Project:M36 notifications, O'Doyle `:then-finally`, re-frame layer-2 | cost ∝ input, not change: incident 1's shape |
| Hand-written delta code | Rama topologies, Cozo triggers, Marten imperative folds | how nido's readings forked into several definitions |
| Every input fully indexed in memory | differential dataflow, Materialize | memory grows with arrangements |
| Per-tuple traces kept permanently for everything | self-adjusting computation | memory proportional to the whole computation |
| Out-of-process engines | clj-3df, Materialize, Feldera | operational weight out of proportion to a small embedded use |
| Effects inside rules | Clara RHS, O'Doyle `:then` | breaks the control split |
| Dynamic graph rewiring | Incremental's `bind` | known source of subtle bugs |
| One global input cell | re-frame app-db | every write wakes every extractor |

## 5. Sketch of the library's shape (for the design cycle to test)

- **Log:** append-only changes to base relations, each change `{relation key attrs op}` at a position. Schema-declared attribute types, paths included.
- **Derived relation:** `{:inputs […] :group-key … :fn f :kind :monotone|:non-monotone :step {:reduce … :retract …}?}`. A `:step` is required when the group grows with history.
- **Trace:** per group: `{input-groups+positions, definition-hash, changed-at, verified-at}`. Per-tuple support is opt-in.
- **Materialization:** `{:relation … :policy :eager|:lazy|:none :store :memory|:datalevin :index […] :snapshot …}`.
- **Engine step:** advance one position: mark dirty, repair eager and subscribed cells in height order, cut off on equal results, and emit Z-set deltas.
- **Subscription:** `(subscribe rel {:from pos})` gives a snapshot, then deltas and progress, resumable, with a digest guard.
- **Rebuild:** by definition hash, blue/green, catching up from a mark.

## 6. Sources

**Dataflow and incremental view maintenance**
- Differential dataflow: [book](https://timelydataflow.github.io/differential-dataflow/), [CIDR'13](https://www.cidrdb.org/cidr2013/Papers/CIDR13_Paper111.pdf); backward tracing, [Chothia et al., VLDB'16](http://www.vldb.org/pvldb/vol9/p1137-chothia.pdf)
- DBSP: [arXiv 2203.16684](https://arxiv.org/abs/2203.16684); Feldera [modifying pipelines](https://docs.feldera.com/pipelines/modifying/), [backfill](https://www.feldera.com/blog/backfill-explained)
- Materialize: [SUBSCRIBE](https://materialize.com/docs/sql/subscribe/), [optimization](https://materialize.com/docs/transform-data/optimization/)
- Noria: [OSDI'18](https://www.usenix.org/conference/osdi18/presentation/gjengset)
- Datalog maintenance: [Gupta, Mumick, Subrahmanian, SIGMOD'93](https://dl.acm.org/doi/10.1145/170035.170066); [Motik et al., AIJ 2019](https://doi.org/10.1016/j.artint.2019.03.002); [DDlog](https://github.com/vmware/differential-datalog) (archived 2026-07)
- Rama: [PStates](https://redplanetlabs.com/docs/~/pstates.html)

**Incremental computation and reactive graphs**
- Salsa: [algorithm](https://salsa-rs.github.io/salsa/reference/algorithm.html), [durable incrementality](https://rust-analyzer.github.io/blog/2023/07/24/durable-incrementality.html)
- Adapton: [PLDI'14](https://www.cs.umd.edu/~hammer/adapton/adapton-pldi2014.pdf), [Nominal Adapton](https://arxiv.org/abs/1503.07792)
- Incremental: [introducing Incremental](https://blog.janestreet.com/introducing-incremental/), [incr_map](https://github.com/janestreet/incr_map)
- [Build Systems à la Carte, JFP](https://www.cambridge.org/core/journals/journal-of-functional-programming/article/build-systems-a-la-carte-theory-and-practice/097CE52C750E69BD16B78C318754C7A4)
- [Acar, self-adjusting computation](https://www.cs.cmu.edu/~rwh/students/acar.pdf)
- [re-frame subscriptions](https://day8.github.io/re-frame/subscriptions/)
- [Electric incseq](https://github.com/hyperfiddle/electric/blob/master/src/hyperfiddle/incseq.cljc)
- Signals: [TC39 proposal](https://github.com/tc39/proposal-signals), [Preact](https://preactjs.com/blog/signal-boosting/)
- [Skip](https://skiplabs.github.io/skip/docs/introduction)

**The functional-relational lineage and relational stores**
- [Out of the Tar Pit](http://curtclifton.net/papers/MoseleyMarks06a.pdf)
- [Project:M36](https://github.com/agentm/project-m36)
- relic: [materialization](https://www.wotbrew.com/relic/materialization), [change tracking](https://www.wotbrew.com/relic/change-tracking)
- Datomic: [data model](https://docs.datomic.com/whatis/data-model.html), [log](https://docs.datomic.com/reference/log.html)
- [XTDB v2](https://www.xtdb.com/blog/launching-xtdb-v2)
- [Datalevin](https://github.com/juji-io/datalevin)
- Clara: [truth maintenance](https://www.clara-rules.org/docs/truthmaint/), [accumulators](https://www.clara-rules.org/docs/accumulators/), [inspection](https://www.clara-rules.org/docs/inspection/)
- [O'Doyle Rules](https://github.com/oakes/odoyle-rules)
- [Cozo stored relations](https://docs.cozodb.org/en/latest/stored.html)
- [Eve, two years](https://chris-granger.com/2016/07/21/two-years-of-eve/)
- [Bloom CALM](http://bloom-lang.net/calm/), [Dedalus](https://dsf.berkeley.edu/papers/datalog2011-dedalus.pdf)
- [Marten rebuilding](https://martendb.io/events/projections/rebuilding.html)
