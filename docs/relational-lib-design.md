# Murmur: a functional-relational library — design

*v0.1, 2026-12-08; updated 2026-12-10 as built. The design cycle for the library that `core-architecture-overview.md` §7 calls for, informed by `core-relational-lib-prior-art.md` and by three inquiries run for it (§9): nido's readings written as derivations, the internals of relic and Clara, and measurements on the brian store. The library comes before nido's larger migration onto it. Where building v0.1 (`nido.libraries.murmur`, workstream ws-20261208-f09436) found this document wrong, the text below says what the library does; §12 lists those findings in one place.*

---

## 1. What it is

A small, embedded, Clojure-native library for keeping **derived relations** up to date over an **append-only log of facts**, at a cost proportional to the change. It is generic. It knows nothing of nido, workstreams or fukan: a user declares a vocabulary of base and derived relations, and the library maintains, explains, materializes and publishes them.

It lives in nido's **Library** band (`nido.libraries.murmur`). That band depends on no other band, so the library can later move to its own repository.

**In scope:** log, vocabulary, maintenance, traces, materialization, snapshots, subscriptions.
**Out of scope:** control and effects (retries, timers, processes), domain logic, a query language for ad-hoc analytics, recursion and fixpoints, distribution.

## 2. What the inquiries settled

| Question | Finding | Consequence |
|---|---|---|
| How local are changes? | Every one of 22,895 commands since cutover touched exactly **one** group. Zero citations cross a workstream. | Groups are partitions. Cross-group work is limited to declared, keyed joins. |
| How big are groups? | Entries per workstream p50 3, p99 250, max 592, but up to **27 MB of content** in one group. Turns per workstream up to 273. | Recomputing a group is cheap by count and expensive by bytes, so bodies are parsed once per immutable entry and never re-read. |
| How do readings behave? | Almost every per-group reading is "latest of", "unanswered" or "unspent": **non-monotone output over append-only input**. Retraction appears only at derived-on-derived levels (position → band → gate). | The core primitive is a **forward fold over append-only input**. Retraction is needed only where a derived input changes, and there weighted deltas handle it. |
| How deep does it go? | About 3 levels on the core side, about 9 on the read side (ledger index → … → `pipeline/of` → status → row → project gates). | Propagation in height order, one step per log position, with early cutoff at every node. |
| Cross-group joins? | All keyed equi-joins with small fan-out (slice↔drain, ws→loop by run id, ws↔Notion page). Two broadcasts: project main → about 60–80 open units, registry → every pipeline of a project (rare). | Keyed joins are first-class. Broadcasts are cut off by **tiers**: closed groups don't take part. |
| Hot versus cold? | **94% of workstreams are closed**; about 11 were touched in the last week. | Durability tiers: broadcasts skip cold groups, which a fact of their own repairs (§3.5). |
| Trace granularity? | Per-tuple support is affordable (single-digit MB), but no derivation needs it. Group-level traces already exist by hand and work (`compute-entry`'s `entry-stamp`). | **Group-level traces.** "Why" is answered by re-running one group with read-recording on. Per-tuple support is a later opt-in. |
| Time and outside state? | Leases, watch lapses, retry-at, trend windows (`now`); Notion snapshots, projects.edn, session registry, failures, git main. | Derivations never read the clock or the world. Both enter as facts, and deadlines are **derived** (`due-at`) for the control layer to observe. |
| Runtimes? | The core runs on the JVM; the dashboard and intake run on **babashka**. | The engine is JVM `.clj`. The subscription client is pure `.cljc` that babashka can run. |

## 3. The model

### 3.1 Log

- The log is an append-only sequence of **transactions** at strictly increasing **positions**. A transaction is a set of changes to base relations.
- A change is `{:op :assert :rel r :key k :row attrs}` or `{:op :retract :rel r :key k}`. A row's identity is its declared **key** — a vector of one value per key attribute — never its value. An asserted row is kept with its key attributes in it.
- A transaction is the unit of atomicity and of a maintenance step. A bulk sweep (the 737-close on 11-25) is one transaction, or a batch of them stepped as one.
- **Large values go out of line.** An attribute may be declared `:blob`. The log then holds the SHA-256 digest of its bytes, and the bytes live in a content-addressed blob store, written durably before any transaction naming them is appended — the log refuses a digest its blob store does not hold. Prompt specs and 100–500 KB record bodies never enter hot state.
- Attribute types are declared (`:string :keyword :int :number :boolean :inst :uuid :map :any :ref :blob`, and `[:vector t]`, `[:set t]`, `[:maybe t]`) and checked when a transaction is appended; a change that does not parse appends nothing and is answered as a failure naming the relation and the rule. Nothing walks values looking for structure. A `:path` attribute holds a path string, kept as written; a vocabulary may name a `:path-resolver`, and `resolve-paths` applies it, under the reader's context, to every attribute a row holds paths in (a base relation's `:path`-typed ones, a derived relation's declared `:paths`). Resolving is a reader's act: a derivation is handed a path as the log keeps it, a key never holds one (a key is an identity, and a resolved one would name a row the log does not hold), and neither the resolver nor a relation's `:paths` is part of any definition hash.
- A base relation may be declared `:append-only`. The log then refuses a retract, and a second assert at a key, so a fold over it never needs a `:retract`.

### 3.2 Vocabulary (data)

```clojure
{:base
 {:entry  {:key [:stream :seq] :attrs {:stream :string :seq :int :kind :keyword :body :blob :cites [:vector :ref]}
           :append-only true}
  :unit   {:key [:stream :unit] :attrs {:stream :string :unit :string :want :keyword}}
  :lapse  {:key [:subject :deadline] :attrs {:subject :string :deadline :keyword :at :inst}}}   ; posted by control when a due-at passes

 :derived
 {:design-standing
  {:group  [:stream :design-seq]                 ; the unit of recomputation and of trace
   :reads  {:entries {:rel :entry-parsed :by [:stream] :on [:stream]}}   ; declared inputs, each a keyed slice
   :fn     standing/of-design                    ; opaque, pure: (fn [group-key inputs] rows)
   :version 1                                    ; moved by hand when the code behind the symbol changes meaning
   :key    [:stream :design-seq]}

  :open-asks
  {:group [:stream]
   :key   [:stream :ask]
   :reads {:asks {:rel :ask}}                    ; :by and :on default to the group's attributes
   :fold  {:init {} :add asks/add :retract asks/retract
           :touches asks/touches :extract asks/extract}}   ; incremental step, output by key

  :project-gates
  {:union [:row-gate :pipeline-gate] :key [:project :gate]}}}   ; keyed union; one row in, one row out
```

A read `{:rel r :by [a …] :on [g …]}` hands each group the rows of `r` whose `:by` attributes equal the group's `:on` attributes. An ordinary read is `:on` the whole group key, so each of its rows belongs to exactly one group. A read may declare `:bounded n`, and one of more than `n` rows fails the step that meets it (§11). The group key a derivation receives is a map of the group's attributes; each slice is a map of row key to row. A derived relation's `:key` holds every attribute of its `:group`, and every row a derivation returns lies in its group.

**Two kinds of derived relation.** This split follows from what the inquiries found:

1. **Group function** (`:fn`). An opaque pure function over the declared input slices of one group. Recomputed whole when any of its input slices moves. Every slice it reads is either declared `:bounded` or the output of a fold (so recomputing reads parsed values, never bodies); any other read is a **definition-time error**.
2. **Fold** (`:fold`). `{:init :add :retract? :touches? :extract}` over the one relation it reads, whose group **grows with history**. Each change costs O(change): a row that arrives is `:add`ed, one that leaves is `:retract`ed, a changed row is both. `:extract` answers the group's row at one output key from the accumulator, or none, and `:touches` names the output keys a row can change: adding or retracting a row may change the output only at the keys it touches, so a step extracts and diffs only those keys and never the group's whole output. A fold whose relation's `:key` is its `:group` answers at most one row, at the group key, and needs no `:touches`; one whose `:key` is wider **must** declare it, and a missing `:touches` there is a **definition-time error**. Recomputing a fold group adds every row of its input and extracts each key a row touches. A fold over a base relation declared `:append-only` needs no `:retract`. One over any other input — a retractable base relation, or any derived relation — **must** declare it. A missing `:retract` there is a **definition-time error**, never a silent whole-group re-reduce (incident 1's shape), whether or not the fold declares `:needs-rows`. Folds that cannot be inverted (min, max, latest over a retractable input) declare `:needs-rows true` and an `:order` function; the engine keeps the group's rows in a map sorted by `[(order row) row-key]` and hands it to `:add` and `:retract` as a third argument, so a retraction costs O(log n). `:add` must reach the same accumulator whatever order rows arrive in: steps add them as they arrive, a batch in any order.

**Keyed relational operators** connect groups as data. That is where cross-group structure lives and what a reader of the vocabulary can see. Opaque functions stay inside one group. v0.1 has four, each maintained in the same group shape as a group function or a fold:

- `{:select {:from r :where ns/pred}}` — the rows of `r` the predicate holds of; grouped and keyed by `r`'s key.
- `{:union [r …] :key [a …]}` — the rows of every input at each key; two inputs holding one key fail the step.
- `{:join {:left l :right r :on [[la ra] …] :bounded {:left n :right m}} :key [a …]}` — an equi-join, grouped by the left side's join attributes, each output row the right row merged under the left. Each side is either sliced by its own key or declares a bound.
- `{:group-by {:from r :by [a …] :agg {name :count | [:sum attr]}}}` — a fold whose aggregates retract exactly as they add. Building found that a float `:sum` kept by `+` and `-` does not: subtraction does not undo a rounded addition (1.0e16 and 1.0, then retract the first, leaves 0.0). Each sum is kept as an exact rational with counts of the floats and decimals summed (and of NaNs and infinities apart), answering the type `+` would, so a retraction undoes its addition.

v0.1 does not share structure between operators (relic's prefix identity); each relation is maintained on its own.

**What a derivation may read:** only declared inputs, in the order of a DAG: base relations and other derived relations. Never the clock, the filesystem, or another process. A function is named by a qualified symbol, so a declaration holding an anonymous function is refused.

**Definition hashes.** Each relation's hash is the SHA-256 of its whole declaration in a canonical serialization, together with the hash of each relation it reads (its tier included), so a base relation's hash enters every hash that reads it. Functions enter by symbol: the code behind one moves no hash unless the relation's `:version` moves with it. The materialization policy (§4) is no part of it. Time never enters a derivation. A time-dependent reading produces a `due-at`, and when it passes the control layer posts a fact (a lease lapsed, a watch lapsed), which the reading then folds like any other.

### 3.3 Traces

- A trace is kept per derived group: `{:reads {[relation by-attrs values] position} :def <definition hash> :changed-at p :verified-at p}`, each position the one at which that slice last moved.
- It records exactly what invalidation needs. A group is stale when any slice it read has a newer position, or its definition hash changed.
- **Early cutoff.** If a recomputation's output is equal to the previous output, `changed-at` doesn't move, and nothing downstream runs (Salsa's backdating; Clara's converted-value check).
- **Why.** `(explain engine rel key)` re-runs that group's derivation with read-recording on and returns the rows of each input slice it was handed — a slice handed to a derivation counts as read — and, for a relation with a tier, the tier's rows in the group under `:murmur/tier`: building found that the trace records the tier as read (a move of it makes the group stale) while explain left it out, so a reader could not see what withheld a broadcast. No read may take that name. This is cheap because groups are bounded. Per-tuple support is reserved as an opt-in (`:support true`); v0.1 does not build it and refuses a declaration that asks for it.

### 3.4 Maintenance step

For each transaction at position p:

1. Apply the transaction's changes in order to the rows their keys held before it, and keep, per relation, one entry for each key whose row differs between the two endpoints: `{:op :added :after row}`, `{:op :removed :before row}` or `{:op :changed :change [before after]}`. A key that ends where it started has no entry, so an assert and retract of the same row cancel as a consequence and nothing leaks as a no-op add (relic's flaw).
2. Mark the dependent groups dirty: base delta → the slices it touches → the groups whose traces read those slices.
3. Repair **eager** and **subscribed** groups in **height order** (Incremental's `stabilize`), each once per step, cutting off on equal output. Lazy groups stay dirty until read.
4. Emit derived deltas per relation, stamped with p. The engine's state is one value swapped in whole once p has applied, so readers never see a half-applied position, and a position that fails — a derivation throwing, a bound exceeded, two rows at a key — leaves the engine at p − 1, answered as the position, the relation and the rule.

### 3.5 Tiers

- A group is **hot** or **cold**, decided by a tier predicate the relation names: `:tier t`, a derived relation over the same group key, below it, that reads no broadcast itself. A group is cold exactly when `t` holds a row in it (for nido: closed or discarded means cold).
- A read declared `:broadcast` (a project's main moving, a registry change) is `:on` part of the group key — possibly none of it — and is **withheld** from a cold group: its derivation is handed no such slice, in maintenance and in recomputation alike, and its trace records no position for it. A broadcast's change therefore repairs only hot groups and cannot change a cold group's output.
- A cold group's rows are not frozen at the position it went cold: they are a function of the current log prefix — its own keyed inputs, its tier among them, with the broadcast withheld — so recomputation, the one-batch rebuild and snapshots reproduce it with no history. It is repaired by a fact of its own, still without the broadcast, and when its tier lets go of it, it wakes holding the broadcast's current value. A relation that needs a broadcast's value while cold reads it as an ordinary keyed input.
- Only a group function may declare a tier and broadcast reads; a `:broadcast` read on a relation with no valid tier is a definition-time error.

## 4. Materialization (declared separately)

```clojure
{:design-standing {:policy :lazy :evict {:max-groups 2000}}
 :board-row       {:policy :eager}
 :open-asks       {:policy :eager}}
```

- **`:eager`** (the default) is maintained at every step. **`:lazy`** is computed per group when read and kept, evictable down to `:max-groups`; a group it does not hold, or holds stale by its trace, is computed when read — its absence means *unknown*, never *empty* (Noria). **`:none`** is computed on read and never kept.
- **A relation another relation reads is maintained at every step whatever its policy**, because its readers' traces and repairs need its emitted deltas. `:lazy` and `:none` therefore take effect on relations nothing else reads (the parse memo of the original example, read by `design-standing`, would be maintained). Subscribing to a relation makes it maintained (§5).
- **State per derived relation:** `{gkey {:out {row-key row} :acc … :n … :ms … :trace …}}`. The engine keeps each relation's rows indexed by the attributes some declared read slices it by — and only those — so a slice is a lookup. Eviction by bytes (`:max-bytes`) and declared secondary indexes (`:index`) are not built in v0.1.
- **Snapshots** are plain EDN, one file per snapshot in a directory of their own (never the log's database), holding the engine's state at a position keyed by every relation's definition hash, base relations' included, and written and read by the library itself — no `eval`, no runtime-specific serialization (Clara's durability). Indexes are not written; they are rebuilt from the rows on load, and so are the hot groups and each fold group's sorted rows (`:needs-rows`). Building found that a snapshot reading back `=` to the state it holds is not enough: three times a value came back `=` and behaving otherwise — a Float as the double it equals, a record as a plain map, a fold accumulator kept as a sorted map as a plain one, whose next `rseq` failed after a cold start where a replay succeeded. So a snapshot is written only when its EDN reads back holding every value as the engine holds it — the same kind of collection (a sorted one stays sorted, a seq a list), the same number class and scale, the same metadata, at every depth — and is otherwise refused before anything is written, naming the relations whose state would come back otherwise. The engine says what of its state is kept (`engine/persisted`) and rebuilds the rest whenever it is handed a state, so a state restored is held exactly as the state persisted from, which a property test checks part by part at every generated position. An accumulator is not admitted on every step: re-serializing it would cost a fold O(group) per step, against [step-cost-bounded-by-change]; refusing the snapshot costs only the snapshot, and a fold whose accumulator a snapshot cannot hold simply cold-starts by replay. What no representation check reaches is the order of a map's entries, which is not part of the value: a rebuilt index lists a slice's rows in another order than the one built step by step, as a batch already does, so a derivation must answer alike whatever order a slice's rows come in, as a fold must whatever order its rows are added in. A cold start loads the newest snapshot whose definition hashes, base and derived, all still match the vocabulary's, and folds the log after the snapshot as **one batch**; with no such snapshot it folds the whole log as one batch. A changed definition is taken up by the blue/green rebuild below, never by patching a snapshot at start.
- **Changing a derivation** changes its definition hash. Only that relation and what is downstream of it are rebuilt, **blue/green**: the new relations are computed beside the old from the state the engine held when the rebuild began, while the old keep serving reads and steps continue; the new state is then stepped over the positions the engine applied meanwhile and swapped in atomically (Feldera, Marten). Redefining a base relation in a running engine is refused: the log has to be read again under the new declaration, which is a cold start.
## 5. Subscriptions

**The contract** (Materialize's `SUBSCRIBE`):

```
(subscribe! server :board-row {:where {:project "brian"} :from <position | :now>})
→ {:type :snapshot :pos p :rows {row-key row}}
→ {:type :delta :pos p' :delta {row-key entry}}   ; per step that changed the slice, entries as in §3.4
→ {:type :progress :pos p''}                      ; per step that did not: quiet, not stalled
→ {:type :digest :pos p :digest "<sha-256>"}      ; every N steps
→ {:type :cut-off :resume-from p}                 ; the subscriber fell behind
```

- **Resume:** from any position within retained history (the last `:retain` positions' deltas), only the deltas after it. Before that, a fresh snapshot. Building found that retained positions are not retained deltas: a relation the engine did not maintain over a span — a lazy one until a subscription promoted it — or whose definition changed within it, emitted none of its deltas there, so the server keeps, per relation, its span — the position its deltas start at and the definition hash they were emitted under — the one key every judgement of a view reads, and a resume from before it is a fresh snapshot too. A position alone does not say which definition a view at that very position was computed under, so a client's resume from the position its relation was last made maintained or redefined at is answered with a fresh snapshot as well; a snapshot the server built itself carries its definition hash and is carried forward from there only when that hash is still the relation's. A live subscriber whose relation's span changes — redefined at whatever position, or no longer maintained — is cut off with the position to resume from, which answers it that fresh snapshot — the deltas after the change would carry forward a view the old definition computed.
- **Digest guard:** every N steps — each one's digest sent after that step's own delta or progress, computed over the slice at its position, however many steps one publish applies, and counting the steps a resume or a snapshot catches up on as any others — the server sends a SHA-256 of a canonical serialization of the subscribed set (sorted keys, and every number in the one form of every number `=` to it, so 1 and 1N, 1.0M and 1.00M serialize alike — the same serialization the SQLite log keys and stores rows by and the vocabulary hashes; building found that a key holding a NaN or a Float has no one identity, since a NaN equals nothing and a Float is `=` to a Double it hashes apart from, so the log refuses one in a key — and that a Float anywhere else split an index, a group or a derived row key over it from the Double SQLite and a snapshot read it back as, so every row the log keeps or a derivation answers, every key a fold's :touches names and every slice a read or a subscription asks for holds its Floats as the doubles they are `=` to — building found too that checking a row's attribute values leaves the row itself unchecked (a record of plain values passed, and the memory log kept a record SQLite reads back as a plain map), so each of those values is admitted whole, as exactly what its canonical serialization reads back as; and the log admits only values `canonical` writes faithfully — plain maps, sets and sequences of numbers, strings, keywords, symbols, characters, UUIDs and dates — so a record, which it would write as the plain map it is not `=` to, is refused, in the log and in a derivation's rows alike), computed by the client namespace's own `digest`. A mismatch makes the client resync from `:now` (Rama).
- **Admission:** the server bounds concurrent snapshot builds and coalesces identical ones — same relation, slice, position and definition hash (single-flight). Each subscriber has a bounded queue; a subscriber whose queue fills is cut off with the position to resume from, and no step waits on it.
- **Transport is the caller's.** The server steps the engine (`publish!`) and publishes each applied position; a subscriber takes its messages as data (`take!`).
- **The client is a pure `.cljc` namespace** with no records, protocols, deftypes or Java collections: `apply-message` over plain maps, `java.security.MessageDigest` for the digest. It runs unchanged under babashka.

## 6. What the library does not do, and where it goes instead

| Not in the library | Where |
|---|---|
| Retries, backoff, timers, effects | the user's control layer, reading derived "owed" and `due-at` relations and posting facts back. nido's generic reconciler is built on top, not inside |
| Reading the clock or the world | feeders that post observation facts, and control's scheduler, which posts a lapse fact when a derived `due-at` passes |
| Recursion and fixpoints | not in v1. Chain walks within one bounded group (supersedes chains) stay inside a group function |
| Ad-hoc query language | not a goal. Readers subscribe to declared relations, and the vocabulary grows as needs do |
| Distribution | single process per engine instance. nido runs two (core: control-side relations; read model: the rest) over the same log |

## 7. Shape of the code

```
nido.libraries.murmur.log        ; transactions, positions, append, read-from; storage protocol (SQLite first)
nido.libraries.murmur.blob       ; content-addressed blobs
nido.libraries.murmur.vocab      ; declaration validation, definition hashes, the DAG and its heights, tiers
nido.libraries.murmur.zset       ; net deltas: fold, add, negate, apply
nido.libraries.murmur.engine     ; step: dirty marking, height-ordered repair, cutoff, folds, group fns
nido.libraries.murmur.ops        ; keyed union / join / group-by / select over groups
nido.libraries.murmur.trace      ; traces, staleness, explain (replay with read-recording)
nido.libraries.murmur.store      ; materialization policies, eviction, snapshots, blue/green rebuild
nido.libraries.murmur.serve      ; subscriptions: snapshot, deltas, progress, digest, admission
nido.libraries.murmur.client     ; .cljc, babashka-compatible: apply-message, digest check
nido.libraries.murmur.replay     ; steps an engine over a foreign SQLite store, read-only, and reports each step's cost
```

The log and the blob store are maps of storage capabilities rather than a protocol, so the library defines no protocol a caller must extend; their implementations are SQLite (the log, through plain JDBC — no next.jdbc), a directory (blobs), and memory (both).

## 8. Prototype and its exit criteria

Before nido's migration (overview §8, step 2), the prototype proves the library on **nido's real log, read-only**:

1. A throwaway translator from today's events into base relations. It is not the migration; it exists only to feed the prototype.
2. A slice of the vocabulary that covers every pattern in §2:
   - entry index and parse memo
   - open asks (fold)
   - activation and closure (latest-of folds)
   - standing per (ws, design) (group function)
   - board row (layered)
   - project gates (keyed union)
   - one cross-group join (slice → drain)
   - one broadcast (main → open units)
   - one derived `due-at` (review lease) with its lapse fact

v0.1 leaves the harness for this: `nido.libraries.murmur.replay/replay` opens a store read-only, pages through the rows a caller's query selects, hands each to a caller's translator, steps an engine over the transactions it answers, and reports each step's position, time, groups repaired and bytes allocated. It ships no translator.

**Exit criteria:**

| Measure | Target |
|---|---|
| Correctness | Every derived row equals today's reading for the same position (compared against the live dashboard model and core summaries); every disagreement explained |
| Cost per step | Bounded by the touched groups: p99 step time and allocations independent of history (replaying ws-20261018-90ecac's 83k loop events costs the same per event at the end as at the start) |
| Cold start | From snapshot: proportional to the log tail. Full rebuild of the brian log: measured and stated |
| Read stampede | 28 concurrent subscribers to the board: snapshot work done once (single-flight), core-side CPU flat |
| Memory | Hot tier for the brian store measured; cold groups cost only their snapshot |
| Explain | `explain` on the largest standing group answers in well under a second |
| Babashka | The client namespace loads and applies deltas under bb |

## 9. Inquiries this design rests on

- **nido's readings as derivations:** about 60 readings across `core/domain`, `core/buffer`, `record/workstream`, `record/standing`, `lane/pipeline`, `record/drain`, `coordinator/work`, `view/*`, `record/records`, `record/trend`. Each classified by group key, growth, monotonicity, cross-group reads, how it could be maintained, and purity.
- **relic and Clara internals,** read from source. relic: prefix-identity sharing, seeding from materialized ancestors, its aggregate trees; also its leaks (no cutoff, unchanged rows emitted as adds, depth-first propagation without a step boundary, row-value keys). Clara: whole-token support keys, accumulators that keep all facts and scan linearly even with `retract-fn`, cutoff on the converted value, `eval`-bound durability.
- **Measurements on the brian store:**
  - group sizes and body sizes by kind
  - one group per command
  - peak about 45 events per minute and about 25 workstreams per hour (with a 737-close bulk sweep)
  - 94% of workstreams closed
  - zero cross-workstream citations
  - per-tuple support for design standing at about 0.7–1 MB raw
  - cold scan under half a second before parsing

## 10. Decisions (2026-12-08)

0. **Name: Murmur**, after a murmuration: a flock that moves as one body because each bird follows local rules. That is local deltas, global consistency. It sits beside nido (nest) and fukan (bird's-eye view).

1. **Log storage: SQLite**, behind the storage protocol. nido already depends on it, and transactions, a position index, range reads and WAL readers in other processes come built in.
2. **Derivations: the mix.** Keyed relational operators as data across groups; opaque pure functions and folds within one bounded group. nido's existing readings move almost as they are, and "why" is answered by re-running the group.
3. **Time: derived `due-at` only.** Derivations never see the clock. Control's scheduler posts a lapse fact when a deadline passes, so every change caused by time is an explicit fact in the log.

## 11. Open

1. ~~**Where it is built:** a workstream on the mothership, in nido's Library band.~~ Built there, ws-20261208-f09436.
2. **A slice over its declared bound** fails the step in v0.1, leaving the engine where it was. The replay against the brian store is what can say whether that is too strict.

## 12. What building v0.1 found

- **A change and a delta are keyed maps, not weighted tuples** (§3.1, §3.4). A keyed delta has to carry a changed value at a key, so an entry is `:added`, `:removed` or `:changed [before after]`, and a transaction is netted by applying its changes in order and comparing endpoints.
- **Tiers keep recomputation equality** (§3.5). Freezing a cold group's values against a moved broadcast would have been a historical answer recomputation over the current prefix cannot reproduce; the broadcast is withheld from cold groups instead, which makes a cold group a function of the current prefix.
- **Reads are declared as `{:rel :by :on :bounded :broadcast}`** (§3.2), group keys reach derivations as maps, and a relation's key covers its group.
- **A relation another relation reads is always maintained** (§4); `:lazy` and `:none` take effect on leaves. Eviction is by group count only; declared secondary indexes are not built — the engine indexes each relation by the attributes its readers slice it by.
- **Snapshots are EDN files** in a directory of their own (§4); a base relation redefined in a running engine is refused rather than rebuilt in place, and a cold start loads only a snapshot whose every definition hash matches — a changed derived relation is not patched in at start.
- **Explain returns every slice the derivation was handed** (§3.3); per-tuple support is refused at definition time.
- **Operators do not share structure** (§3.2); v0.1 has `:count` and `:sum` aggregates only.
- **A slice over its bound fails the step** (§11).
- **A fold's output is extracted by key** (§3.2). A fold that turned its whole accumulator into rows made every step re-extract and diff the group's whole output, O(group output) rather than O(change); `:extract` answers one output key and `:touches` names the keys a row can change, so a step pays only for the keys its rows touch.

