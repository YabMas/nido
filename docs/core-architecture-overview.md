# The coordination core: architecture overview

*Draft, 2026-12-08. Written after two incidents on the brian clutch, from a survey of the core's store, its control flow, and its readers. It is the frame for two later pieces of work: a prior-art survey and design cycle for a generic functional-relational library (§7 states what that library must meet), and nido's migration onto it (§8). A separate defect bundle (phonehome `1796737341587-5acf6024`, "step 0") covers the urgent fixes, which do not wait for this.*

---

## 1. Why

On 2026-12-08 the brian clutch's core spent four days at 600–920% CPU. Then, after restarts, it ran at up to 2,600%. The machine was close to idle in terms of real work. The two causes were different but had one shape: **work per operation grew with history, not with the size of the change.**

- **Incident 1.** A unit destroy failed every time (root-owned files). It was retried on every commit, about 41k times. Each failure added a `:session-failed` item to the inbox of a closed workstream, which nothing drains. The state blob reached 13.4 MB, of which 12.9 MB was inbox. Every event re-parsed it, re-encoded it, and published all of it to every subscriber.
- **Incident 2.** After a restart the dashboard rebuilt the board cold. Every reading it needs is computed client-side from ledger entry bodies, and each body is decoded through a path codec that pretty-prints EDN on every read. About 28 parallel reads, with no admission control, used 26 cores.

The fixes in step 0 stop both. They do not change why such failures are easy to write. That is what this document is about.

## 2. Principles

From Moseley and Marks, *Out of the Tar Pit*:

- **Essential state** is only what came from the outside world and cannot be derived again.
- **Essential logic** is derived data, written as pure functions or relations over essential state.
- **Accidental state** is materialization and caching, kept only for performance. It is declared, maintained by infrastructure, and can always be rebuilt.
- **Control** (sequencing, retry, concurrency, effects) is kept apart from all three. Policy is data, and effects happen at the boundary.

Two rules for nido follow:

- **Cost proportional to change.** No operation on the hot path may cost work that grows with a stream's history.
- **One definition per reading.** Any reading the system relies on (asking, held, closed, owed, position, gate) is defined once and read everywhere from that definition.

## 3. The core as it is (measured on the brian clutch)

### 3.1 Store

| Table | Size | What it is |
|---|---|---|
| `events` | 128.7k rows, 486 MB | the log, and the only essential table, though it also holds derived and control facts (§3.3) |
| `commands.outcome` | 269k rows, 501 MB | a full copy of the accepted events by command key, plus 153k refusals (152,994 of them from one drain-notice loop) |
| `entries` | 16.6k rows, 246 MB | ledger bodies, repeated from `:entry-appended` and escaped twice (`pr-str` of a pprinted string) |
| `records` | 7.6k rows, 197 MB | run/loop records, repeated from `:record-appended` |
| `workstreams.state` | 1,402 blobs, 36 MB | a fold of the events per workstream, and **purely a cache**: every key can be rebuilt by replaying (`rebuild!`, `verify`) |
| `units`, `turns`, `operator_asks`, `ask_binds` | a few hundred rows each | rows exploded from the state, read only by constraint triggers and `verify` |
| `summaries` | 1,402 rows | `d/summary(state)`, a view built from the state, itself a view |

Essential data is under a third of what is stored. Every commit rewrites the whole state blob, deletes and reinserts that workstream's rows, rewrites its summary, and runs `home-refs` (realpath syscalls, a pprint round-trip test) over every string.

### 3.2 Logic

The reducer (`domain.clj`, decide → events → evolve) is pure and well bounded. But:

- **Derived facts are frozen into events,** for example `:unit-ready?` and `:ended-under-merge?`.
- **Some things grow without limit:** `:turns` keeps every turn's full prompt spec (about 11 KB each); `:chat`, `:ledger` index, `:notices` and `:operator-asks` accumulate too.
- **Most of the logic people rely on lives outside the core,** in the readers. Pipeline position, standing, band, gates and needs-you are computed in `coordinator.lane.pipeline`, `coordinator.record.standing` and `coordinator.work`. They are pure in principle but reach the core through hidden caches, dynamic passes and TTL windows.
- **Several readings are computed in two or more places:**
  - asking: core summary, feed `:awaiting`, `wcore/of-state`, `wcore/asking`
  - held: summary and `wcore/held-units?`
  - activation: `ws/activation`, and again inline in `stall-candidate?`
  - closed: core `:closed?` against ledger `cws/closure`, reconciled ad hoc
  - row status: five call paths through different caches
  - "what changed": four different stamp keys

### 3.3 Control

- **Reconciliation is a feedback loop with no policy layer:** commit → publish → buffer rule → command → commit. `sessions-owed` stops owing a session after a failure only for `:up`. Attempt keys include the commit position, so the writer's duplicate check cannot catch a semantic repeat.
- **Policies are literals in five namespaces,** about ten of them. The one good backoff (conductor exhaustion) cannot be reused.
- **Control data sits in the essential log and the state:**
  - provision attempts, about 84k events
  - review-claim lease renewals, 9.5k events
  - the conductor `:inbox`, a work queue held inside the fold
  - retry counters and leases
- **The buffer runs I/O on its single rules thread,** shelling to `bb` for up to 30 s, which stalls rules for every workstream.
- **Concurrency is unbounded** for API connections, provision attempts and run watchers.
- `reconcile.clj` declares a disciplined observer model, and nothing uses it.

### 3.4 Read side

- **Up to five client copies of each whole state:** the feed mirror, `project-cache`, `by-stamp`, `swept`, `*pass*`. On top of these sit a derived board model and its disk snapshot.
- **Bodies fetched for a few fields.** About 15 fields drive the board (citations, `:status`, `:outcome`, `:stage`, `:goal`, `:accepted?`, `:grants`, `:artifacts`, `:phases`, `:confirmed`). A miss fetches and decodes every body of that kind on the workstream.
- **The entry cache is too small.** Its cap (2 × 8,192) is just below the store's 16.6k entries.
- **The board snapshot is keyed by a hash of all source,** so every landing forces a cold rebuild.
- **No single-flight and no admission limit anywhere,** and a new socket is opened per request.

## 4. Target architecture

```
                 ┌──────────────────────────────────────────────┐
  people,        │ CORE (single writer)                         │
  agents,  ───▶  │   commands → decide (pure) → events          │
  observers      │   essential log  ── append-only, normalized  │
                 │   control layer  ── reconcilers + policies   │
                 │   control-side derived relations (owed, …)   │
                 └───────────────┬──────────────────────────────┘
                                 │ log (position-ordered)
                 ┌───────────────▼──────────────────────────────┐
                 │ READ MODEL (separate process)                │
                 │   derived relations (one library of them)    │
                 │   declared materializations, rebuildable     │
                 │   subscriptions: deltas of derived relations │
                 └───────────────┬──────────────────────────────┘
                                 │ deltas
                     dashboard · TUI · review · tasks
```

Decisions taken (2026-12-08):

1. **The read model is a separate process.** A heavy reading can never stall the writer, and the stampede in incident 2 cannot reach the core. The derivations the control layer needs (what is owed) are evaluated in the core from the same definitions.
2. **The event log stays the essential record, pragmatically.** Events record what was accepted. `decide` stays as it is, and commands are not promoted to the essential layer. Events stop carrying derived facts.
3. **The engine is a generic library, built clean.** nido moves onto it with a one-time migration (§8) and no compatibility layer inside the library.
4. **fukan stays independent of nido.** nido uses fukan, fukan knows nothing of nido, and no nido concept (workstream, unit, turn, gate) crosses into it (§6).

### 4.1 Essential: the log

- **One append-only log of accepted facts:** what a person or agent did or wrote, and what the world reported.
- **No derived facts.** `:unit-ready?` and similar become derivations.
- **No control bookkeeping.** Attempts, leases and backoff live in the control layer's own bounded store (§4.4). An observation enters the log only when it adds information: the first failure, a changed reason, an escalation. 41k identical failures are one fact and a counter.
- **Bodies are structured data, not text.** Fields the system reasons over are attributes; prose stays opaque.
- **Paths are a typed attribute the schema knows,** resolved under the reading home where they are used. No codec walks every value.
- **`commands` becomes key → position** for idempotency. Refusals are answered and not kept.
- **Unbounded payloads leave the log.** Turn prompt specs go to content-addressed blobs, referenced by digest.

### 4.2 Essential logic: one library of derived relations

Every reading in §3.2 and §3.4 becomes a named derived relation, defined once, as a pure function of base relations and other derived ones. It is evaluated by the library (§7) and read by everyone. Two consequences:

- **Duplicated readings go away,** because there is only one place to write one.
- **The conductor's inbox becomes a derivation:** "facts this conductor has not heard", meaning facts after its last turn's position. It is bounded by definition, and empty on a closed workstream. The failure class behind incident 1 disappears.

### 4.3 Accidental: declared materializations

- Which derived relations are stored, where (memory or SQLite) and how they are indexed is **declared beside the logic,** never mixed into it.
- Every materialization **can be rebuilt from the log.**
- **Caches are keyed by data identity** (log position, content digest) plus a derivation-schema version, never by code identity.
- **Subscribers receive deltas** of derived relations, never whole states.

### 4.4 Control: reconcilers with policy as data

- **One generic reconciler** covers provisioning, conductor wakes, drain notices and turn deadlines. Each is a *desire* (a derived relation: what is owed), an *effect*, and a *policy*, for example `{:backoff {:base "30s" :cap "15m"} :max-attempts 5 :escalate :blocker}`. `reconcile.clj`'s observer model is the seed.
- **Semantic attempt keys:** (subject, want, generation).
- **A bounded control store** for attempts, leases and timers, kept out of the essential log.
- **No I/O in rules or derivations.** Effects run in feeders and observers, each kind with a bounded pool. API reads are admission-controlled.

## 5. nido's vocabulary, in outline

The log today has 43 event kinds, 65 ledger entry kinds and 21 record kinds. A first grouping into base relations:

| Base relation (sketch) | From events today | Notes |
|---|---|---|
| workstream | created, closed, discarded, identity-revised, handed-over | identity, project, title, lifecycle facts |
| ledger entry | entry-appended (65 kinds) | header (kind, seq, at, by) plus structured body; citations as their own relation |
| citation | inside entry bodies today | (entry → cited entry, role: design, baseline, intent, supersedes, retracts, plan) |
| record | record-appended (21 kinds) | run and loop records; same split of header, body and references |
| loop, run | loop-opened/ended, run-started | |
| unit | unit-opened, unit-held | desired session state (`:want`) is a fact; its status is derived from observations |
| session observation | provision-recorded | **observations only**; attempts move to control |
| turn | turn-started, -ended, -asked, -resumed, -waiting | spec by digest |
| operator ask | operator-ask-raised, -answered, ask binds | |
| chat | chat-posted, chat-replied | |
| grant | grants | |
| ~~review claim~~ | review-claim-taken/renewed/released | **a lease, which is control**, moved out of the log (9.5k renewals today) |

Derived relations, an initial inventory from what is computed today:

- **Session readiness and status per unit; sessions owed.** Today `sessions-owed`; becomes the control desire.
- **Facts unheard per conductor.** Replaces `:inbox`.
- **Asking, held, running, closed, activated per workstream.** One definition each.
- **Pipeline position and next move** (`pipeline/of`), **standing** (settlement, clearance), and **band, activity and needs-you** (`with-status`).
- **Board row and gates per project.** Today `compute-entry`, `project-gates`, `stall-gates`.
- **Review figures and trends.**
- **Fabric liveness, read in** (§6). Until fabric phase 4, standing is derived as today.

## 6. The fukan boundary

```
fukan   generic theory-building kernel, including the fabric
  ↑ uses
nido    the workbench
  ↓ uses
lib     generic functional-relational engine (Library band)
```

- **nido → fukan, outward.** nido records evidence, rebuttals and acceptances into the fabric's ledger, in fukan's own vocabulary, referring to canvas nodes by fukan identity. Decision 3 of the fabric rollout plan already says this.
- **fukan → nido, inward.** A liveness answer enters nido's log as an **observation**, like a process exit: "claim X due, root cause Y, as of canvas digest D". It is asked for by the control layer, and derived readings (cleared, owed) are computed over it.
- **fukan and the library do not depend on each other.** Both are generic, and nido combines them. The resemblance between fabric liveness and view maintenance (a derived thing is valid while what it read has not moved) is a resemblance in the calculus, not a shared engine. They have different latency, write rate, failure cost and rate of change.

## 7. Requirements for the library

This is the input to its prior-art survey and design cycle.

**Shape**

- **Vocabulary-agnostic.** The user declares base relations (name, attributes, key) and derived relations (pure functions over other relations, with declared inputs). The vocabulary evolves: adding a relation or changing a derivation rebuilds only the affected materializations from the log.
- **Essential state is the library's own clean log** of changes to base relations, with a monotonic position. No adapter over foreign logs; nido migrates once (§8).
- **Incremental maintenance:** cost proportional to the change, never to history.
- **Every derived value carries a trace,** naming what it read, from day one, even before anything consumes it. Traces drive invalidation, and they are what a later consumer (audit, explanation, a liveness-like use) would need.
- **Materialization is declared separately** from the logic (store, index, where), and can be rebuilt.
- **Subscription to deltas** of derived relations, from a position, with catch-up.
- **Runs embedded** in a JVM process, Clojure-native. Must be usable from the core (control-side relations) and from the read model.
- **Readable by machines and people.** Readings can be explained: why a row holds, from what.

**Workload today (brian clutch)**

| Measure | Value |
|---|---|
| Streams (workstreams) | 1,419 total, about 86 open |
| Meaningful events | median 88/day over 101 days; recent days 350–2,000/day, bursty. Loops excluded, which reached about 41k on one unit |
| Events per command | mean 1.11, max 452 (an import) |
| Ledger entries | 16.6k, 65 kinds; largest about 142 KB |
| Records | 7.6k, 21 kinds; largest about 478 KB |
| Largest single stream | 574 ledger entries, 143 designs (`ws-20261018-90ecac`) |
| Readers | dashboard, TUI, intake, review loops, tasks; a burst of 28 concurrent reads observed |

**Throughput was never the problem.** The requirement is **bounded cost per change and per read** under bursts, with a cold start that does not depend on history size: a materialization loaded from a snapshot keyed by position, or rebuilt in the background while the old one serves.

**Open, for the survey to settle:** the granularity of traces and invalidation. Candidates are (relation, group key), meaning derived relations grouped by a key they declare, or individual tuples. Which nido's derivations need will show when §5's inventory is written as derivations, and the vocabularies beyond coordination may need something different again.

**Prior art to survey (starting list):** Out of the Tar Pit's FRP; differential dataflow and DBSP; Noria and Materialize; Salsa and Adapton (demand-driven incremental computation); Datalog view maintenance (counting, DRed); O'Doyle and Clara rules; Datomic, XTDB and DataScript; Eve and Bloom; re-frame and Electric/Missionary reactive graphs.

## 8. Migration path

Every table except the event log can be rebuilt, so the move can run in **shadow**: built beside the live core and compared before the switch.

0. **Step 0 (sent):** stop the runaway loops and read stampedes.
1. **The library,** through its own survey and design cycle (§7).
2. **nido's vocabulary:** base relations and the derived inventory of §5, written against the library.
3. **One-time log migration:** translate the existing events into the library's log. Normalize bodies, drop derived facts, move control bookkeeping out, put specs in blobs. Prove it by replaying, then compare the derived readings against today's states, summaries and client readings.
4. **Read model in shadow:** the separate process maintains the derived relations, beside today's readers, with every disagreement logged and explained.
5. **Readers move over:** dashboard, TUI and review subscribe to derived relations. Delete the client caches and duplicated readings.
6. **Control moves over:** the generic reconciler and policies; retire the per-site loops, the inbox, and the attempt and lease events.
7. **Fabric liveness enters as observations** as fabric phases 3–4 land.

## 9. Open questions

1. Trace granularity (§7). For the library's design cycle.
2. Where the control-side derived relations are evaluated: in the core from the shared definitions (assumed here), or read from the read model with the core tolerating its lag.
3. Whether the generic reconciler (§4.4) belongs in the library, or is nido code built on it.
4. Blob storage for unbounded payloads (prompt specs, large record bodies): in the store, or content-addressed files.
5. The migration's cut: one switch, or per relation family behind switches like the fabric's phase 4.
