(ns canvas.libraries.murmur
  "Self-spec: `nido.libraries.murmur.*` — Murmur, a functional-relational library: derived
   relations kept up to date over an append-only log of facts, at a cost proportional to the
   change. Its design is docs/relational-lib-design.md §3–§7.

   It knows nothing of nido. A user declares a vocabulary of base and derived relations as data,
   and the library maintains, explains, materializes and publishes them. The engine runs on the
   JVM (its log is SQLite, through sqlite-jdbc); the subscription client is portable .cljc that
   babashka runs unchanged.

   Every module name carries the `murmur-` prefix because fukan pairs a Module to a namespace by
   a dotted suffix: `murmur-log` answers to `nido.libraries.murmur.log` and to nothing else."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind Change
  "One change to a base relation, tagged by :op. A row's identity is its declared key, never its
   value: an :assert carries the row it asserts at that key, and a :retract carries only the
   relation and the key it retracts."
  [:multi {:dispatch :op}
   [:assert [:map {:closed true} [:op [:= :assert]] [:rel :keyword] [:key :any] [:row :map]]]
   [:retract [:map {:closed true} [:op [:= :retract]] [:rel :keyword] [:key :any]]]])

(Kind DeltaEntry
  "What one row key's row did in a step, comparing the row it held before the step with the row
   it holds after, tagged by :op: :added carries the row it holds after, :removed the row it held
   before, and :changed the [before after] pair, two rows that differ. A key whose row is the same
   before and after has no entry, so an entry whose rows are both absent cannot be written."
  [:multi {:dispatch :op}
   [:added [:map {:closed true} [:op [:= :added]] [:after :map]]]
   [:removed [:map {:closed true} [:op [:= :removed]] [:before :map]]]
   [:changed [:and [:map {:closed true} [:op [:= :changed]] [:change [:tuple :map :map]]]
              [:fn {:error/message "a changed entry's before and after rows differ"}
               (fn [{[before after] :change}] (not= before after))]]]])

(Kind Delta
  "A net Z-set delta of one relation: row key to the DeltaEntry of the one key whose row changed,
   so a changed value at a key is one entry."
  [:map-of :any DeltaEntry])

(Kind Vocabulary
  "A checked vocabulary: the declaration's relations, each relation's height in the DAG, and every
   relation's definition hash, base and derived. Only murmur-vocab's vocabulary produces one."
  [:map [:relations [:map-of :keyword :map]] [:heights [:map-of :keyword :int]]
   [:hashes [:map-of :keyword :string]]])

(Kind VocabResult
  "What checking a declaration answers, one arm per outcome: :ok carries the Vocabulary; :refused
   carries the rule the declaration breaks, the relation it names and why."
  [:or [:map {:closed true} [:ok Vocabulary]]
   [:map {:closed true} [:refused :keyword] [:rel :keyword] [:why :string]]])

(Kind Failure
  "Why a workflow over the log failed: the position it failed at, the relation, the rule it broke
   and why."
  [:map {:closed true} [:pos :int] [:rel :keyword] [:rule :keyword] [:why :string]])

(Kind AppendResult
  "What appending a transaction answers, one arm per outcome: :ok carries the position it was
   appended at; :failed carries the Failure naming the position it would have taken, the relation
   and the rule a change breaks, and nothing is appended."
  [:or [:map {:closed true} [:ok :int]]
   [:map {:closed true} [:failed Failure]]])

(Kind StepResult
  "What stepping the engine answers, one arm per outcome: :ok carries the derived deltas each
   applied position emitted, stamped with it; :failed carries the Failure naming the position that
   failed, the relation and the rule, beside the deltas of the positions applied before it, and the
   engine stays at the position before the failed one."
  [:or [:map {:closed true} [:ok [:sequential :map]]]
   [:map {:closed true} [:failed Failure] [:applied [:sequential :map]]]])

(Kind ReadResult
  "What reading a derived relation answers, one arm per outcome: :ok carries its rows by row key;
   :failed carries the Failure naming the engine's position, the relation and the rule computing a
   group broke, and the materialization is left as it was."
  [:or [:map {:closed true} [:ok :map]]
   [:map {:closed true} [:failed Failure]]])

(Kind ExplainResult
  "What explaining a derived row answers, one arm per outcome: :ok carries the rows of each input
   slice its group's derivation read; :absent carries the row key when no row holds at it;
   :failed carries the Failure re-running the group met."
  [:or [:map {:closed true} [:ok :map]]
   [:map {:closed true} [:absent :any]]
   [:map {:closed true} [:failed Failure]]])

(Kind ReplayResult
  "What a replay answers, one arm per outcome: :ok carries the per-step costs and the engine at the
   end; :failed carries the Failure a step met beside the costs of the steps applied before it;
   :unopened carries why the foreign store could not be opened read-only."
  [:or [:map {:closed true} [:ok [:map [:costs [:sequential :map]] [:engine :any]]]]
   [:map {:closed true} [:failed Failure] [:costs [:sequential :map]]]
   [:map {:closed true} [:unopened :string]]])

(Kind View
  "A subscriber's view of a derived relation: the position it reflects, its rows by row key and, once
   a snapshot brought them, their digest."
  [:map {:closed true} [:pos :int] [:rows [:map-of :any :map]] [:digest {:optional true} :string]])

(Kind Message
  "One subscription message, tagged by :type: a :snapshot of the subscribed rows at a position with their digest, a
   :delta of one step stamped with that step's position, a :progress marker, a :digest of the
   subscribed set at a position, or a :cut-off naming the position to resume from."
  [:multi {:dispatch :type}
   [:snapshot [:map {:closed true} [:type [:= :snapshot]] [:pos :int] [:rows [:map-of :any :map]] [:digest :string]]]
   [:delta [:map {:closed true} [:type [:= :delta]] [:pos :int] [:delta Delta]]]
   [:progress [:map {:closed true} [:type [:= :progress]] [:pos :int]]]
   [:digest [:map {:closed true} [:type [:= :digest]] [:pos :int] [:digest :string]]]
   [:cut-off [:map {:closed true} [:type [:= :cut-off]] [:resume-from :int]]]])

(Kind ApplyResult
  "What applying a message answers, one arm per outcome: :ok carries the updated View; :resync
   says why the view must be fetched again and from where — :now after a digest disagreed, with the
   :view a snapshot's rows as read make where it was the snapshot's own, the resume position after a cut-off; :malformed carries why the message is not a Message."
  [:or [:map {:closed true} [:ok View]]
   [:map {:closed true} [:resync [:= :digest-mismatch]] [:from [:= :now]] [:view {:optional true} View]]
   [:map {:closed true} [:resync [:= :cut-off]] [:from :int]]
   [:map {:closed true} [:malformed :string]]])

(Module murmur-log
  "The log: transactions of changes at strictly increasing positions, and the blobs kept beside
   them.

   HIDES where and how transactions are kept — the SQLite schema, the WAL and durability settings,
   how a change's attributes are encoded, which blobs lie in the log's own database — behind a
   storage protocol whose other implementation is in memory. One writer appends a transaction
   atomically; readers, in this process or another JVM, read from a position."
  (Operation append!
    "Append one transaction, its attributes parsed against the vocabulary's declared types, at the
     next position; answers that position, or a failure naming the change that does not parse."
    {:signature [:=> [:catn [:log :any] [:changes [:sequential Change]]] AppendResult]})
  (Operation of-key
    "Every change to some relations whose key's first value is one value, up to a position, in log
     order: what a reader that starts reading one key late reads its history from."
    {:signature [:=> [:catn [:log :any] [:rels [:set :keyword]] [:v :any] [:upto :int]] [:sequential :map]]})
  (Operation read-from
    "The transactions after a position, in position order, up to an optional limit."
    {:signature [:=> [:catn [:log :any] [:from :int] [:opts [:? :map]]] [:sequential :map]]})
  (Operation position-of
    "The position of the transaction that first asserted a key of a relation, or nil when none
     did — read off the log's one index, on a change's relation and key."
    {:signature [:=> [:catn [:log :any] [:rel :keyword] [:key :any]] [:maybe :int]]})
  (Operation in-memory
    "A log held in memory over a checked vocabulary, optionally naming the blob store its :blob
     attributes' digests must be held by."
    {:signature [:=> [:catn [:vocab :map] [:opts [:? :map]]] :map]})
  (Operation open
    "The log kept in a SQLite database, created when absent; opened read-only, it must exist and
     takes no appends. The blob store it is given, read behind the blobs its own database keeps, is
     the one it answers with."
    {:signature [:=> [:catn [:path :string] [:vocab :map] [:opts [:? :map]]] :map]})
  (Operation close!
    "Release the log's storage."
    {:signature [:=> [:catn [:log :map]] :nil]})
  (Operation admitted
    "A value as its canonical serialization reads it back, or nil when that serialization does not
     write it faithfully. Every row the log keeps or a derivation answers, and every key or slice a
     caller asks the engine for, is taken through it, so it has one identity in every store."
    {:signature [:=> [:catn [:x :any]] :any]})
  (Claim a-blob-is-found-wherever-it-is-kept
    "A blob kept in the log's own database is found by its digest, and lets a row naming it be appended, as one kept in the blob store the log was given does; a row naming a blob neither keeps is refused. Finding one waits on no transaction being appended, and a log whose database has no place for blobs is read as one that keeps none there."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim a-log-of-a-newer-format-is-refused-untouched
    "A log whose database says it is of a format newer than the running code reads is opened by neither a writer nor a reader: the open fails, naming both formats and that the release which wrote it or a newer one is to be started, and leaves the database as it was. A log that says no format, or one the code reads, is opened, and opening it changes nothing of what it says."
    {:evidence "test" :kind "guarantee" :source "judged"}))

(Module murmur-blob
  "Content-addressed blobs.

   HIDES where a large value's bytes live and how they are named: a :blob attribute is held in the
   log as a SHA-256 digest, and its bytes are written, durably, before any transaction naming the
   digest is appended. Reading a blob by digest is pure: the digest fixes the bytes."
  (Operation put!
    "Store bytes, answering their digest; storing the same bytes again is a no-op."
    {:signature [:=> [:catn [:blobs :any] [:bytes :any]] :string]})
  (Operation sync!
    "Force to disk every blob a bulk store wrote since it last did, and their entries."
    {:signature [:=> [:catn [:blobs :any]] :nil]})
  (Operation fetch
    "The bytes a digest names, or nil when the store holds none."
    {:signature [:=> [:catn [:blobs :any] [:digest :string]] :any]})
  (Operation memory
    "A blob store held in memory."
    {:signature [:=> [:catn] :map]})
  (Operation directory
    "A blob store kept in a directory, created when absent; its ancestors are forced to disk up
     to the `:root` its options name, or to the filesystem's root."
    {:signature [:=> [:catn [:path :string] [:opts [:? :map]]] :map]}))

(Module murmur-vocab
  "The vocabulary, declared as data and checked once.

   HIDES how a declaration is validated, how every relation's definition hash is computed from its
   whole canonical declaration — functions named by qualified symbol, each relation it reads
   standing as that relation's hash — how the DAG of relations is ordered into heights, and how a
   group's tier is read. A :broadcast read is
   withheld from a group its tier predicate reads as cold. Every refusal a definition can earn is
   raised here, at definition time."
  (Operation vocabulary
    "A checked vocabulary from its declaration, or a refusal naming the relation and the rule it
     breaks."
    {:signature [:=> [:catn [:decl :map]] VocabResult]})
  (Operation path-attrs
    "The attributes of a relation's rows that hold paths: a base relation's typed :path, a derived
     relation's as its :paths declares."
    {:signature [:=> [:catn [:vocab :map] [:rel :keyword]] [:set :keyword]]})
  (Operation resolve-paths
    "A row with every path it holds resolved under a reader's context by the vocabulary's
     :path-resolver; a log keeps a path as written and a derivation is handed it as kept."
    {:signature [:=> [:catn [:vocab :map] [:rel :keyword] [:row [:maybe :map]] [:ctx :any]] [:maybe :map]]}))

(Module murmur-zset
  "Keyed deltas.

   HIDES the arithmetic of deltas keyed by row key: applying a transaction's changes in order to
   the rows their keys held before it and keeping the keys whose row differs, the delta between
   two sets of rows, and applying a delta to a relation's rows."
  (Operation net
    "A transaction's changes applied in order to the rows their keys held before it, given per
     relation as row key to row, answering per relation an entry for each key whose row before
     differs from its row after."
    {:signature [:=> [:catn [:vocab Vocabulary] [:before [:map-of :keyword [:map-of :any :map]]]
                      [:changes [:sequential Change]]]
                 [:map-of :keyword Delta]]})
  (Operation diff
    "The delta that takes one set of rows, row key to row, to another."
    {:signature [:=> [:catn [:old [:map-of :any :map]] [:new [:map-of :any :map]]] Delta]})
  (Operation apply-delta
    "A set of rows with a delta applied."
    {:signature [:=> [:catn [:rows [:map-of :any :map]] [:delta Delta]] [:map-of :any :map]]}))

(Module murmur-engine
  "The maintenance step.

   HIDES how a position is applied: which groups the net delta dirties, the height-ordered repair
   of eager and subscribed groups — each at most once per step — the cutoff on equal output, how a
   fold's :add, :retract and sorted multiset are driven, and how a group function is re-run over
   its slices. A step applies whole or not at all, so state is always a whole prefix of the log."
  (Operation settle!
    "Run the engine's pending work now, once, holding its lock: a restart's rebuild of the relations
     whose definition moved, then the catch-up over the log after the cut. Steps, flushes and reads
     of a pending relation run it first; anything else answers at the cut meanwhile. Answers nil,
     or the failure."
    {:signature [:=> [:catn [:engine :any]] :any]})
  (Operation step!
    "Apply the transactions after the engine's position, at most as many as the options' :limit
     where given, answering the derived deltas each position emitted, stamped with it, or the
     failed position, relation and rule."
    {:signature [:=> [:catn [:engine :any] [:opts [:? :map]]] StepResult]})
  (Operation fold-accumulator
    "The accumulator of a maintained fold's group at an engine value, read whole: for a host that
     reads a group whole, where extracting it as rows would cost its size at every step."
    {:signature [:=> [:catn [:v :map] [:rel :keyword] [:gkey :any]] :any]})
  (Operation read-rel
    "A derived relation's rows at the engine's position, filtered by a keyed slice; a lazy group
     absent from the materialization is computed, never read as empty, and a computation that
     fails answers the failure."
    {:signature [:=> [:catn [:engine :any] [:rel :keyword] [:where [:? :map]]] ReadResult]})
  (Operation value
    "The engine's value now — vocabulary, policies and the state of one whole position — so a
     reader takes rows and the position they reflect from one value however the engine steps."
    {:signature [:=> [:catn [:engine :any]] :map]})
  (Operation read-value
    "A derived relation's rows at one engine value's position, as read-rel answers them at the
     engine's; a lazy group it computes is kept only while the engine still holds that value's
     position, vocabulary and policies."
    {:signature [:=> [:catn [:engine :any] [:v :map] [:rel :keyword] [:where :map]] ReadResult]})
  (Operation engine
    "An engine over a log maintaining a checked vocabulary under the materialization policies
     declared apart from it, from the empty state or from one another engine or a snapshot held."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation batch!
    "Apply every transaction after the engine's position as one batch — their changes netted
     together and every group they reach repaired once — as one step stamped with the last
     position. Under an admission each is a step of its own, so every key one of them names is read."
    {:signature [:=> [:catn [:engine :any]] StepResult]})
  (Operation rebuilt
    "A state computed under one set of definition hashes made the state of a checked vocabulary:
     every relation whose hash is unchanged kept, every other one computed whole from its inputs
     as one batch beside them; refused when a base relation's hash differs."
    {:signature [:=> [:catn [:vocab :map] [:policies :map] [:state :map] [:hashes :map]] :map]})
  (Operation persisted
    "What of an engine state is kept beyond memory: everything but what is derived from its rows —
     indexes, hot groups, each fold group's sorted rows — which the engine rebuilds whenever it is
     handed a state, so a state restored is held exactly as the state persisted from."
    {:signature [:=> [:catn [:state :map]] :map]})
  (Operation adopt!
    "Swap in a vocabulary, policies and a state built beside the engine, first stepping that state
     over every position the engine applied since; reads are answered from the old state until
     the swap. Given the value the state was built from, the swap is refused as :adopt-conflict
     when another adoption replaced the vocabulary or policies since."
    {:signature [:=> [:catn [:engine :any] [:opts :map]] :map]})
  (Operation admit!
    "Start reading keys of the vocabulary's admission attribute — a reading that newly reads them:
     each not yet resident is restored from the engine's store or recomputed from the log."
    {:signature [:=> [:catn [:engine :any] [:ks [:sequential :any]]] :nil]})
  (Operation flush!
    "Write to the engine's per-group store every group a step repaired since the last write, the
     base rows of every key whose facts it held since, and what the engine keeps of itself — one
     cut, at its position."
    {:signature [:=> [:catn [:engine :any]] :int]})
  (Operation evict!
    "Evict resident keys to the engine's store: a flush, then every group they own that the
     readers rule lets go dropped from memory with its rows, base rows and moved positions; the
     groups it does not let go pinned."
    {:signature [:=> [:catn [:engine :any] [:ks [:sequential :any]]] :map]})
  (Operation due
    "The resident keys the vocabulary's residency ends now: those whose newest end fact ends them,
     and those idle past :idle-ms of the log's clock."
    {:signature [:=> [:catn [:engine :any]] :map]})
  (Operation sweep!
    "Evict every key the residency ends now."
    {:signature [:=> [:catn [:engine :any]] :map]})
  (Operation halt!
    "Drop everything the engine holds of its derived state, keeping its position: a halted engine
     refuses to step and answers every read :unavailable until restarted."
    {:signature [:=> [:catn [:engine :any]] :nil]})
  (Operation halted?
    "Whether the engine is halted."
    {:signature [:=> [:catn [:engine :any]] :boolean]})
  (Operation restart!
    "Restart a halted engine from its store's last cut, the same engine to whoever holds it."
    {:signature [:=> [:catn [:engine :any]] :map]})
  (Operation charges
    "Per resident key, a structural estimate of the bytes its groups and base rows hold, with its
     newest position: what a soft budget evicts by, coldest first."
    {:signature [:=> [:catn [:engine :any]] :map]})
  (Operation from-store
    "An engine started from its per-group store's last cut: what must be resident read back, every
     other key left in the store to be faulted in, the log after the cut folded as one batch; a
     store under another declaration of a resident relation or a base relation cleared and the
     whole log folded. Given a position to fold to, the rest is left to be stepped, a cut at or past
     it folding nothing."
    {:signature [:=> [:catn [:opts :map]] :map]}))

(Module murmur-guard
  "The heap guard.

   HIDES how an engine's heap is watched and what derivation gives back: a hard collection-usage
   threshold on the old generation that halts the engine at its next step boundary and runs its halt
   hooks, the hysteresis that keeps it halted until the heap after a collection is under the soft
   budget, the doubling backoff, the restart from the store, and the soft eviction of the coldest
   keys while the heap is over the soft budget."
  (Operation guard
    "A guard over an engine, armed: the threshold set and its listener registered."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation disarm!
    "Unregister the guard's listener."
    {:signature [:=> [:catn [:g :map]] :nil]})
  (Operation tick!
    "At a step boundary: halt on a trip, restart once under the soft budget and past the backoff."
    {:signature [:=> [:catn [:g :map]] :keyword]})
  (Operation soften!
    "While the heap after a collection is over the soft budget, evict the coldest resident keys."
    {:signature [:=> [:catn [:g :map]] :map]})
  (Operation after-collection-mb
    "The old generation's usage after its last collection."
    {:signature [:=> [:catn] [:maybe :int]]}))

(Module murmur-parse
  "The parse service.

   HIDES how what derivations parse out of blobs is kept: by [digest kind] under the parser's hash,
   bounded by bytes in memory with the least recently read evicted, and kept on disk too, keyed
   [digest kind parser-hash], so a parse evicted or lost to a restart is read back rather than
   parsed again; reads counted under the relation the engine repairs, an undeclared reader apart."
  (Operation service
    "A parse service bounded at a byte budget in memory, with an optional disk store and parser hash."
    {:signature [:=> [:catn [:budget :int] [:opts [:? :map]]] :map]})
  (Operation close-service!
    "Release the service's disk store."
    {:signature [:=> [:catn [:svc :map]] :nil]})
  (Operation declare-readers!
    "Declare the relations whose derivations read parsed blobs."
    {:signature [:=> [:catn [:svc :map] [:rels [:sequential :keyword]]] :map]})
  (Operation parsed
    "A blob's parse as a kind: from memory, else from disk under the parser's hash, else parsed and
     kept in both."
    {:signature [:=> [:catn [:svc :map] [:kind :any] [:digest :any] [:parse :any]] :any]})
  (Operation empty!
    "Empty the service's memory, keeping its disk store."
    {:signature [:=> [:catn [:svc :map]] :nil]})
  (Operation metrics
    "What the engine reports of the service."
    {:signature [:=> [:catn [:svc :map]] :map]})
  (Operation counts
    "The service's counters so far."
    {:signature [:=> [:catn [:svc :map]] :map]})
  (Operation since
    "What the service did since some counts."
    {:signature [:=> [:catn [:svc :map] [:before :map]] :map]})
  (Operation charge
    "An estimate of the heap bytes a value holds, by a walk of its structure."
    {:signature [:=> [:catn [:x :any]] :int]}))

(Module murmur-groups
  "The per-group store.

   HIDES how derived state is kept beyond the engine's memory: a SQLite table of groups keyed by
   relation and group key, each holding its definition key, its owner and its state as printed EDN
   that reads back holding every value as it is held — a batch holding one that would not is
   refused whole — and a table of what the engine keeps of itself beside them. Never in the log's
   database."
  (Operation open-store
    "The store in a SQLite database, created when absent."
    {:signature [:=> [:catn [:path :string]] :map]})
  (Operation close-store!
    "Release the store."
    {:signature [:=> [:catn [:g :map]] :nil]})
  (Operation write!
    "Write groups, delete groups and keep the engine's own record, in one transaction, refusing a
     state that does not read back as held."
    {:signature [:=> [:catn [:g :map] [:puts [:sequential :map]] [:deletes [:sequential :any]] [:meta [:maybe :map]]] :int]})
  (Operation clear!
    "Remove every group and the engine's record."
    {:signature [:=> [:catn [:g :map]] :nil]})
  (Operation delete-owner!
    "Remove every group a key owns."
    {:signature [:=> [:catn [:g :map] [:owner :any]] :nil]})
  (Operation of-owner
    "Every group a key owns, read back."
    {:signature [:=> [:catn [:g :map] [:owner :any]] [:sequential :map]]})
  (Operation of-rel
    "Every group of a relation, read back, or still printed for a caller reading keys and owners."
    {:signature [:=> [:catn [:g :map] [:rel :keyword] [:parse? [:? :boolean]]] [:sequential :map]]})
  (Operation reduce-entries
    "Reduce over every group one row at a time, its state still printed."
    {:signature [:=> [:catn [:g :map] [:f :any] [:init :any]] :any]})
  (Operation meta-of
    "What the engine kept of itself at its last write."
    {:signature [:=> [:catn [:g :map]] :map]})
  (Operation copy-to!
    "A consistent copy of the store, as of its last write, in a new database."
    {:signature [:=> [:catn [:g :map] [:path :string]] :nil]})
  (Operation size
    "How many groups the store holds, and their printed bytes."
    {:signature [:=> [:catn [:g :map]] :map]})
  (Operation printed
    "A value as the EDN the store keeps."
    {:signature [:=> [:catn [:x :any]] :string]})
  (Operation same-representation?
    "Whether one value holds every value another holds as it holds it, at every depth."
    {:signature [:=> [:catn [:x :any] [:y :any]] :boolean]})
  (Operation reads-back?
    "Whether EDN reads back as a value, held as it holds it."
    {:signature [:=> [:catn [:x :any] [:s :string]] :boolean]}))

(Module murmur-ops
  "Keyed relational operators across groups.

   HIDES how :union, :join, :anti-join, :group-by and :select are maintained from their inputs'
   deltas, and the per-key indexes a join or an anti-join keeps of its two sides. Cross-group
   structure lives here, as data a reader of the vocabulary can see; opaque functions stay inside
   one group."
  (Operation plan
    "What the engine maintains for an operator's relation: the attributes grouping its rows, the
     keyed slices each group reads, and a derivation over them or a fold; refused, naming the
     rule, when the operator is malformed or a slice it needs is unbounded."
    {:signature [:=> [:catn [:rel :keyword] [:decl :map] [:relations :map]] :map]}))

(Module murmur-trace
  "Traces and explanation.

   HIDES what a derived group's trace records — the position of each input slice it read, its
   definition hash, changed-at and verified-at — how staleness is read from it, and how explain
   re-runs one group with read-recording on."
  (Operation explain
    "Why a derived row holds: the rows of each input slice its group's derivation read, at the
     engine's position; or that no row holds at the key, or the failure re-running the group met."
    {:signature [:=> [:catn [:engine :any] [:rel :keyword] [:k :any]] ExplainResult]})
  (Operation record
    "The trace of a group just computed: the position each slice it read last moved at, its
     definition hash, changed-at — kept where it was when the output did not change — and
     verified-at."
    {:signature [:=> [:catn [:reads :map] [:def-hash :string] [:pos :int] [:prior [:maybe :map]]
                      [:changed? :boolean]]
                 :map]})
  (Operation stale?
    "Whether a group must be computed again: a slice it read moved past the position its trace
     holds, or its relation's hash is no longer the one it was computed under."
    {:signature [:=> [:catn [:trace [:maybe :map]] [:moved :map] [:def-hash :string]] :boolean]}))

(Module murmur-store
  "Materialization.

   HIDES where derived state is kept and for how long: the declared :eager, :lazy and :none
   policies, eviction, the secondary indexes a policy declares, the per-group store a cold start
   reads back from its last cut, and the blue/green rebuild that brings a changed definition up
   beside the old one before swapping. Its store lives apart, never in the log's database."
  (Operation cold-start
    "An engine from its per-group store's last cut, with the log after it folded as one batch;
     with a store under another declaration of a resident relation or a base relation, the whole
     log folded as one batch."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation rebuild!
    "Move a running engine onto a changed vocabulary blue/green: the relations whose hash moved
     computed beside the old, which keep serving, then caught up and swapped in at once."
    {:signature [:=> [:catn [:engine :any] [:vocab :map]] :map]}))

(Module murmur-serve
  "Subscriptions.

   HIDES how a subscription is served: the snapshot at a position, the per-step deltas, progress
   markers, resume within retained history, the periodic digest, the bound on concurrent snapshot
   builds, the coalescing of identical subscriptions and each subscriber's bounded queue. The
   transport is the caller's: a subscription is a sequence of messages as data."
  (Operation subscribe!
    "Subscribe to a derived relation, filtered by a keyed slice, from a position or :now."
    {:signature [:=> [:catn [:server :any] [:rel :keyword] [:opts :map]] :any]})
  (Operation server
    "A subscription server over an engine, with its retention, digest interval, queue bound and
     bound on concurrent snapshot builds."
    {:signature [:=> [:catn [:engine :any] [:opts [:? :map]]] :map]})
  (Operation publish!
    "Step the server's engine, by the engine step's own options, and publish every position it applied
     to every subscriber."
    {:signature [:=> [:catn [:server :map] [:opts [:? :map]]] :map]})
  (Operation take!
    "A subscription's next message, waiting a bounded time for one."
    {:signature [:=> [:catn [:sub :map] [:timeout-ms :int]] [:maybe :map]]})
  (Operation cut-off-all!
    "Cut every subscriber off with the position to resume from, and drop what the server retains."
    {:signature [:=> [:catn [:server :map]] :int]})
  (Operation unsubscribe!
    "Stop serving a subscription."
    {:signature [:=> [:catn [:server :map] [:sub :map]] :nil]}))

(Module murmur-client
  "The portable subscription client, .cljc, which babashka runs unchanged.

   HIDES how messages are applied to a subscriber's view and how the view's digest is computed:
   the one canonical serialization — sorted keys — that the server's digest is computed by too.
   Plain maps only: no records, protocols, deftypes or Java collections."
  (Operation apply-message
    "A subscriber's view with one subscription message applied. The message arrives untrusted and
     is read against Message here: a snapshot replaces the view, a delta updates it, progress
     advances its position, a digest is checked, a snapshot's against the rows as they were read,
     answering resync when it disagrees, and a cut-off answers resync from its resume position."
    {:signature [:=> [:catn [:view View] [:msg :any]] ApplyResult]})
  (Operation digest
    "The digest of a set of rows: the sum of their SHA-256s in the canonical serialization."
    {:signature [:=> [:catn [:rows :map]] :string]})
  (Operation digest-moved
    "A set's digest once some rows left it and others arrived, computed from those rows alone."
    {:signature [:=> [:catn [:d :string]
                      [:gone [:sequential [:tuple :any :map]]] [:came [:sequential [:tuple :any :map]]]] :string]})
  (Operation canonical
    "A value's canonical serialization — map entries and set members in the order of their own
     serializations — so values equal however they were built serialize equal; the log keys its
     rows' identities by it too."
    {:signature [:=> [:catn [:x :any]] :string]})
  (Operation representable?
    "Whether canonical writes a value faithfully: as EDN that reads back = to it, and the same as
     every value = to it. The log and the engine refuse a value it does not."
    {:signature [:=> [:catn [:x :any]] :boolean]})
  (Operation read-back
    "A value as its canonical serialization reads back, or nil when that does not write it
     faithfully: what the log and the engine hold for it."
    {:signature [:=> [:catn [:x :any]] :any]}))

(Module murmur-replay
  "The replay harness.

   HIDES how a foreign SQLite store is opened read-only and paged through, and how each step's cost
   is measured. A caller supplies the query, a translator from a foreign row to transactions and a
   vocabulary; the harness steps an engine over them and reports, and ships no translator of its
   own."
  (Operation replay
    "Step an engine over a foreign store's rows, translated by the caller, answering per-step cost
     and the engine at the end, or the failure it met beside the costs of the steps before it."
    {:signature [:=> [:catn [:opts :map]] ReplayResult]}))
