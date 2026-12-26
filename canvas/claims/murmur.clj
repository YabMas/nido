(ns canvas.claims.murmur
  "The claims the Murmur design commits nido to — Murmur, a functional-relational library in the
   Library band, nido.libraries.murmur — declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.libraries.murmur :as lib]
            [fukan.common.typing.malli]))

(Claim murmur-reaches-no-band
  "No namespace under nido.libraries.murmur requires a namespace outside nido.libraries.murmur, nor any third-party library but sqlite-jdbc, which only the log, blob, groups, parse, store and replay modules reach; a test in nido's suite reads every Murmur namespace's requires and fails on any other."
  {:evidence "round" :reads [lib/murmur-log lib/murmur-blob lib/murmur-vocab lib/murmur-zset lib/murmur-engine lib/murmur-ops lib/murmur-trace lib/murmur-groups lib/murmur-guard lib/murmur-parse lib/murmur-store lib/murmur-serve lib/murmur-client lib/murmur-replay] :kind "guarantee" :source "judged"})

(Claim log-is-the-only-essential-state
  "The log and the blobs its transactions name are the only state Murmur cannot rebuild: every derived row, trace, index and group the per-group store keeps is a function of a log prefix, the vocabulary and the keys a read has named under an :admission — a set the store keeps, whose loss costs no fact, since a key is admitted again when next read — and the engine's flush! keeps that store apart, never in the log's database."
  {:evidence "round" :owner lib/murmur-store :reads [lib/cold-start lib/rebuild!] :kind "guarantee" :source "judged"})

(Claim changes-net-by-key
  "step! applies its transaction's changes in order to the rows their keys held at the position before it — an assert sets its key's row, a retract removes it — and emits, per relation, a delta keyed by row key holding one entry for each key whose row before the step differs from its row after: :added with the row after, :removed with the row before, or :changed with the [before after] pair; a key whose changes leave it holding the row it held before has no entry."
  {:evidence "round" :owner lib/step! :reads [lib/step!] :kind "guarantee" :source "judged"})

(Claim incremental-equals-recompute
  "At every log position, every derived relation the engine maintains step by step — cold groups included — equals the same relation computed from scratch over the log prefix up to that position. It equals, too, what batch! gives over that prefix, which folds it as one batch over a vocabulary that declares no :admission; a property test generates transaction sequences over such vocabularies holding folds, group functions, a tier predicate, broadcast reads and unions a transaction moves a key between the inputs of, and checks both at every position. Under an :admission the equality is over the keys the engine has admitted, and stepping alone defines them: a step admits the keys its derivations name at its position, which netting several steps would never see where a later fact names one no more, so batch! and a start fold such a log step by step, a start past a step that failed too, where it steps on without the relations that failed and those that read them until each holds again: every relation then equals what an engine that never met the failing facts holds of the same log, save that a key only a relation that had failed, or one reading it, would have named meanwhile is not read by it. A failure nothing after it mends fails the start, named at the step that met it. The admission and residency tests check an admitting engine, stepped and by batch!, against a plain one over the keys it read, and a start past generated stretches of failures against an engine that met none."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/step! lib/batch!] :kind "guarantee" :source "judged"})

(Claim step-cost-bounded-by-change
  "step! does work only for the groups whose input slices its net delta, or an upstream group's emitted delta, touched; a fold costs O(c log c) per touched group for the c rows that changed — the changed operations put in the fold's order, then the :add and :retract of each, or O(log n) per changed row, added or retracted, with :needs-rows, and the extraction and diff of only the output keys those rows touch — save one case: history admitted late, behind what an ordered fold was already handed, recomputes and diffs that fold's whole group, as folding the log restricted to the keys read would; and a group function runs only over slices declared bounded or derived by a fold."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/step! lib/murmur-engine] :kind "guarantee" :source "judged"})

(Claim fold-output-by-touched-keys
  "A fold's :extract answers the group's row at one output key from its accumulator, or none, and its :touches names the output keys a row's arrival or departure can change: a step extracts and diffs only the keys its rows touch — except where an admission hands an ordered fold a row ordered at or before one it was already handed: that group is recomputed whole and its whole output diffed — recomputing a group extracts each key a row of its input touches, and a fold whose relation's key is its group key answers at most one row, at the group key, and needs no :touches."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/step! lib/fold-accumulator] :kind "guarantee" :source "judged"})

(Claim fold-output-by-touched-keys-refused-without-touches
  "vocabulary refuses at definition time a fold whose relation's key is wider than its group key and declares no :touches, with an error naming the relation; a test asserts it."
  {:evidence "round" :owner lib/vocabulary :reads [lib/vocabulary] :kind "guarantee" :source "judged"})

(Claim fold-retraction-declared
  "Declaring a fold whose input can retract — any input but a base relation declared append-only, or a union or :select of such — without :retract is refused at definition time with an error naming the relation, whether or not it declares :needs-rows; so is a group function over a slice neither declared bounded nor derived by a fold. Tests assert each refusal, that a retraction on a fold's input is undone by its :retract, and that a :needs-rows fold stays correct under retraction."
  {:evidence "round" :owner lib/murmur-vocab :reads [lib/murmur-vocab] :kind "guarantee" :source "judged"})

(Claim early-cutoff
  "A group step! repairs whose output equals its previous output emits no delta, keeps its changed-at in the trace, and dirties nothing downstream; a test asserts it. Where a transaction names a key not read yet, the admission that reads it and the transaction applied again are two applications at one position, each cut off on its own: a group the first moves and the second moves back emits no delta for the position, though its changed-at is that position."
  {:evidence "round" :owner lib/step! :reads [lib/step!] :kind "guarantee" :source "judged"})

(Claim whole-positions-only
  "step! repairs eager and subscribed groups in height order, each at most once in the application it keeps — a transaction that names a key not read yet is applied again from the position before it once that key is read — and publishes its result atomically: every reader and subscriber sees the derived state of a whole log prefix, and a step that fails — answering the failed position, relation and rule, or throwing — leaves the engine at the position before it."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/step! lib/murmur-engine] :kind "guarantee" :source "judged"})

(Claim derivations-see-only-declared-inputs
  "The engine calls a derivation with its group key and the declared input slices as values, and nothing else: no clock, no position, no handle on the log, the store or another relation; time enters only as facts the caller posts, and a time-dependent reading is a derived due-at."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/step! lib/murmur-engine] :kind "guarantee" :source "judged"})

(Claim definitions-hashed-from-declarations
  "vocabulary gives every relation a definition hash that is the SHA-256 of its whole canonical declaration: everything the vocabulary declares of it, with each function named by qualified symbol and each relation it reads standing as that relation's hash, so a base relation's hash enters every hash that reads it; its materialization policy, declared apart, is no part of it; an anonymous function in a declaration is refused. Under a declared :code — a code key per namespace — the hash also holds the code key of the namespace of every function the relation names (its :path-resolver's, for a base relation holding a path), a function whose namespace has none is refused, and a declared :version is hashed beside the code keys, so moving it forces a rebuild and it never keeps changed code from moving the hash; without :code the code behind a named function moves no hash unless its declared :version moves with it."
  {:evidence "round" :owner lib/vocabulary :reads [lib/vocabulary] :kind "guarantee" :source "judged"})

(Claim definitions-hashed-from-declarations-rebuilt-on-change
  "A derived relation whose definition hash changed is rebuilt, with what reads it and nothing else — in a running engine by rebuild!, at a restart over the state the store's cut restores — while a base relation whose hash changed is taken up only by a cold start, which folds the log again under it."
  {:evidence "round" :owner lib/murmur-store :reads [lib/rebuild! lib/cold-start] :kind "guarantee" :source "judged"})

(Claim traces-are-group-level
  "Each group a maintained derived relation holds keeps one trace — the position of every input slice it read, its definition hash, changed-at and verified-at — and is stale exactly when a slice it read has moved past that position or its hash changed; a group restored from the store holds its changed-at alone until a step or a read computes it again, and is reported stale until then, though its rows are current at the store's cut; a pass-through union, whose rows are its inputs' own, holds no group and keeps none. explain answers why a row holds by re-running its group's derivation with read-recording on, a pass-through union's over its inputs, returning the rows of each slice it read, and fails as :explain-diverged only where that run does not reproduce the row."
  {:evidence "round" :owner lib/murmur-trace :reads [lib/murmur-trace] :kind "guarantee" :source "judged"})

(Claim cold-groups-skip-broadcasts
  "The engine withholds a read declared :broadcast from a group the relation's tier predicate reads as cold: its derivation is handed that slice as absent, in maintenance and in recomputation alike, and the group's trace records no position for it. A broadcast's change therefore dirties only hot groups and cannot change a cold group's output, which moves only when one of its own keyed inputs — its tier among them — does; a relation that needs a broadcast's value while cold reads it as an ordinary keyed input and is repaired by it. Tests show a broadcast skipping a cold group, and a fact of a cold group's own waking it to the broadcast's current value."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/step! lib/murmur-engine] :kind "guarantee" :source "judged"})

(Claim materialization-declared-apart
  "Each derived relation's policy is declared apart from the vocabulary and never changes a definition hash: :eager groups, and every group of a relation another relation reads whatever its policy, are maintained at every step; on a relation nothing reads, :lazy groups are filled on first read and evictable by group count, and :none is computed on read and never kept; a lazy group absent from the materialization is unknown and computed when read, never read as empty."
  {:evidence "round" :owner lib/murmur-store :reads [lib/murmur-store] :kind "guarantee" :source "judged"})

(Claim snapshots-and-blue-green
  "Derived state is kept in a per-group store, one row per group keyed by relation and group key and holding the definition key it was computed under, written by the library with no eval, incrementally — what a step repaired, at each flush, and what a key owns, when it is evicted — and only when it reads back holding every value as the engine holds it: a state that would come back merely = to it is refused before anything is written, naming its relations. A cold start reads back what must be resident from the store's last cut, folds only the log after it and steps as the engine that wrote it would; a store holding any base relation, the :admission or the :residency under another declaration, or one the log does not reach, is cleared and the whole log folded; a derived relation whose hash moved — its declaration, or under :code the code it reaches — keeps the cut, unless a moved relation that must stay resident newly reads a base relation no key owns, whose rows no key away holds in the store, which folds the log: every other relation's groups load from the store where their key matches, the engine answers at once, the moved relation is rebuilt by whoever next takes the engine's lock (reads of it waiting) — computed for every owner, keys away read from the store and staying away, or, for one whose groups leave with their owner, for the keys resident with its away owners :stale — and the next flush replaces what the store held of it under the old key; a derived relation whose hash changed in a running engine is rebuilt beside the old one, which keeps serving, computed whole from the state the engine held and caught up before the two are swapped atomically; a base relation whose hash changed is refused there and needs a cold start."
  {:evidence "round" :owner lib/murmur-store :reads [lib/murmur-store] :kind "guarantee" :source "judged"})

(Claim admission-derives-what-is-read
  "Under a vocabulary's :admission, a base relation keyed first by its attribute holds rows only for a key the predicate admits or a read has named, and a base relation no derived relation reads holds none; a read that slices by the attribute at a key not yet read — while a step is applied, or a keyed read — admits it, and the engine reads that key's history from the log and applies it as one transaction at its position, so at every position an admitting engine derives what a plain one derives over the log restricted to the keys read."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/admit! lib/step! lib/read-rel] :kind "guarantee" :source "judged"})

(Claim residency-evicts-and-faults-in
  "Under a :residency, sweep! evicts every key whose newest end fact ends it or that is idle past :idle-ms of the log's clock: after a flush, every group it owns whose every reader slices it by its owner, or reads it only as a fold keeping no rows, and whose broadcasts name it or whose tier reads it cold, leaves memory for the store with its base rows and moved positions, and every other is pinned; a fact landing in an evicted key, or a read naming it, restores it before the step or read goes on, and a whole read answers the evicted groups' rows from the store — so at every position, under any eviction and after any cold start, the engine answers every read as one that never evicted would."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/sweep! lib/evict! lib/due lib/flush! lib/from-store] :kind "guarantee" :source "judged"})

(Claim pass-through-union
  "A union whose inputs are all base relations keyed as it is, attribute for attribute in order, holds no group: its delta at each step is its inputs' deltas merged, its rows are its inputs', and two inputs holding one key fail the step as :duplicate-key; a :select keeps a group only while its predicate admits the row, and a :select over an append-only relation is append-only."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/step! lib/read-rel] :kind "guarantee" :source "judged"})

(Claim subscription-contract
  "A subscription answers a snapshot at a position, then the deltas of each step that changed its slice stamped with that step's position, and progress markers between; it resumes from any position within retained history and otherwise sends a fresh snapshot, and every N steps it sends the digest of the subscribed set, computed once per relation, slice, position and definition within a publish and shared by every subscriber it is due to. Snapshot builds are bounded, and identical snapshot builds — same relation, slice, position and definition hash — are coalesced into one; live subscriptions are served each apart; a subscriber whose bounded queue fills is cut off with the position to resume from."
  {:evidence "round" :owner lib/murmur-serve :reads [lib/subscribe! lib/publish!] :kind "guarantee" :source "judged"})

(Claim subscription-contract-client-resyncs
  "A client whose view disagrees with a subscription's digest of the subscribed set resyncs."
  {:evidence "round" :owner lib/murmur-client :reads [lib/digest lib/apply-message] :kind "guarantee" :source "judged"})

(Claim subscription-messages-are-of-the-declared-kind
  "Every message murmur-serve queues for a subscriber is of the declared Message kind, whichever of its types."
  {:evidence "test" :owner lib/murmur-serve :reads [lib/subscribe! lib/publish! lib/cut-off-all!] :kind "guarantee" :source "judged"})

(Claim subscription-messages-are-of-the-declared-kind-client-refuses-none
  "apply-message answers :malformed for no message of the declared Message kind, whichever of its types."
  {:evidence "test" :owner lib/apply-message :reads [lib/apply-message] :kind "guarantee" :source "judged"})

(Claim client-is-portable
  "The client namespace is .cljc, defines no records, protocols or deftypes, requires nothing babashka does not bundle, and holds the one canonical serialization the server's digest is computed by; a test runs it under babashka over messages a JVM engine produced and checks the view and digest equal the server's."
  {:evidence "round" :owner lib/murmur-client :reads [lib/murmur-client] :kind "guarantee" :source "judged"})

(Claim replay-is-read-only
  "replay opens the foreign SQLite store it is pointed at read-only, so it can never write it, steps an engine over the rows a caller's query and translator give, and reports each step's cost by position; it ships no translator."
  {:evidence "round" :owner lib/replay :reads [lib/replay] :kind "guarantee" :source "judged"})

(Claim broadcast-reads-need-a-tier
  "A read declared :broadcast is accepted only on a relation that names a tier predicate — a derived relation over the same group key, below it in height, that reads no :broadcast input itself; any other :broadcast read is refused at definition time with an error naming the relation, and a test asserts it. Whether a read is :broadcast, and which predicate tiers it, are part of the declaration its definition hash is computed from."
  {:evidence "round" :owner lib/murmur-vocab :reads [lib/murmur-vocab] :kind "guarantee" :source "judged"})


(Claim heap-guard-halts-and-restarts
  "A guard trips when the old generation's usage after a collection crosses its hard threshold; at the next step boundary tick! halts the engine — it drops its derived state, refuses to step and answers every read :unavailable — and runs every halt hook; derivation stays halted until the old generation after a collection is under the soft budget and a backoff doubling at each trip has passed, then restarts from the engine's store and answers as an engine that never halted; soften! evicts the coldest resident keys while the heap after a collection is over the soft budget."
  {:evidence "round" :owner lib/murmur-guard :reads [lib/guard lib/tick! lib/soften! lib/after-collection-mb] :kind "guarantee" :source "judged"})

(Claim parse-service-kept-by-digest
  "A parse is kept by [digest kind] under its parser's hash: in memory bounded by charged bytes, the least recently read evicted; on disk too when given a store, where a parse evicted from memory or lost to a restart is read back instead of parsed again; one whose file another process keeps locked for longer than a write waits is answered all the same, counted as not kept, and kept once it is parsed again with the file free, since the parse is right all the same and refusing it would end the engine's life for a file that is free again a moment later, and leave every follower without rows until the engine has started anew; one on disk whose text no longer reads is parsed again and written over, the host told of it; and a parse under another parser's hash is never read; every read is counted under the relation the engine repairs, a read by an undeclared relation counted apart."
  {:evidence "round" :owner lib/murmur-parse :reads [lib/parsed lib/declare-readers! lib/metrics lib/empty!] :kind "guarantee" :source "judged"})

(Claim code-keys-name-functions-not-data
  "Under :code a relation needs a code key for the namespace of each function it names — a :fn, a fold's :add, :retract, :touches, :extract and :order, a :select's :where — and for nothing else: a qualified symbol a declaration holds as data, such as one in a fold's :init, is hashed with the declaration and needs no code key; a test asserts it."
  {:evidence "round" :owner lib/vocabulary :reads [lib/vocabulary] :kind "guarantee" :source "judged"})

(Claim residency-keyed-by-its-code
  "Under :code the code keys of a :residency's :ends and :clock namespaces are part of what a store's cut is compared by, so a cut whose residency directory was computed by other code is not reused and the log is folded again; a test asserts the comparison moves with them while no relation's hash does."
  {:evidence "round" :owner lib/vocabulary :reads [lib/vocabulary] :kind "guarantee" :source "judged"})

(Claim redefinition-restart-keeps-the-cut
  "A restart after a landing that moved a derived relation's hash reads back the store's cut instead of folding the log again — save where a moved relation that must stay resident newly reads a base relation no key owns, whose rows the cut does not hold, and the log is folded: every unchanged relation's groups load where their key matches, the moved relations are rebuilt (settle!) without making keys away resident, and the engine answers every read as a fresh one over the same log would, at the restart and at every later restart; a rebuild! in a running engine and a restart's rebuild of one redefinition over keys away answer alike; a test asserts it for a relation that must stay resident, for one whose groups leave with their owner, and for one others read, and over random interleavings of steps, evictions, sweeps and restarts under redefinitions."
  {:evidence "round" :owner lib/cold-start :reads [lib/cold-start] :kind "guarantee" :source "judged"})

(Claim stale-keys-are-residency-state
  "A key away in the store is :stale when a relation whose groups leave and return with their owner, and that no rebuilt relation which must stay resident reads, was redefined after its groups were stored: :stale is part of the residency's state, kept in the store's cut with the directory, and a stale key comes back only where a fact lands in it, a read names it, a whole read needs it or a start under an :admission goes past a step that failed, which brings back every stale key first — always by recomputing its groups from the log, never by restoring what the store holds of them; the keys away in a state handed to an engine whose store's cut it is not are :stale too, and all brought back so as that engine is made; a rebuild computes such a relation for the keys resident alone, and every other rebuilt relation for every owner over what the store holds of the keys away, which stay away."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/step! lib/read-rel] :kind "guarantee" :source "judged"})

(Claim pending-rebuild-never-answers-old
  "After a restart that keeps the store's cut while a derived relation's definition moved, the engine answers as soon as the cut is restored: a read of an unchanged relation answers at the cut, and a read of a moved relation never answers from its old definition — it waits on the engine's lock while whoever took it first runs the pending rebuild and the catch-up (settle!), then answers from the new definition; a step, a flush or a rebuild! runs that pending work first, and a halt drops it; a test asserts each."
  {:evidence "round" :owner lib/murmur-engine :reads [lib/settle! lib/read-rel lib/step!] :kind "guarantee" :source "judged"})
