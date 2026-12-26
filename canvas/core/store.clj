(ns canvas.core.store
  "Self-spec: `nido.core.store`, a module of the target coordination core (the
   nido-archetecture-review design). Its claims are in canvas.claims.core-target."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [fukan.common.typing.malli]))

(Module core-store
  "Where committed state lives: the clutch's Murmur log and blob store, and what control keeps
   beside them.

   HIDES the log's layout, the states read from it and what control keeps. Every committed
   command is one transaction of facts, translated from the events step answered by the
   translation the migration wrote history with (core-facts), with a row naming the command's key,
   its stream and when it committed. A stream's state is its facts folded in order: each stream's
   accumulator is held in memory, replayed from the log when the store opens and moved forward by
   each commit from the facts it wrote, so the state the writer decides on is the state a replay
   gives. What control keeps and the log does not — each held review claim's lease as its holder
   renews it, the running sources, each unit's failed provision attempts, every refusal by its key
   — is kept in its own SQLite store and never laid over a fold; a lease a crash left unwritten is
   made again from its claim when the store opens. A command's key is found by the log's own
   index, never held in memory.

   An entry's content and a record's body are read from the blobs their rows name; AccountingRows
   are folded at each transaction's end by the domain's own rule and kept in control, a function
   of the log through the position control names: a transaction control does not hold yet — a
   crash between the log's append and control's write, a write control refused, a release that
   kept them in memory — is written when the store opens or by the next commit, and read pending
   meanwhile, so no amendment is counted twice. Those the old store kept are carried beside the
   log by the migration, and into control once. Paths under the home are kept relative to it and
   read under the home that reads them. A store whose old
   database holds history the log does not is refused when opened, naming the migration."
  (Operation relocation
    "How a blob of the store in a core directory reads since an import carried it here: the moves
     it applied, and a function relocating every string of a value by them; nil where none moved it."
    {:signature [:=> [:catn [:dir :string]] [:maybe [:map [:moves [:map-of :string :string]] [:relocate fn?]]]]})
  (Operation open
    "Open the store for writing — its log, blobs and control store, created when absent — every
     stream replayed from the log; one writer holds it. Refused when the old store beside it holds
     history the log does not."
    {:signature [:=> [:catn [:path :string]] :map]})
  (Operation open-reader
    "Open the store for reading only: the log replayed as it stands when opened, nothing written."
    {:signature [:=> [:catn [:path :string]] :map]})
  (Operation history
    "Reduce a function over every transaction of the streams whose key starts with a prefix, in
     commit order: each one's stream, when it committed, its events and the stream's state after
     it. Reads the log as it stands; nothing is written."
    {:signature [:=> [:catn [:path :string] [:prefix :string] [:f fn?] [:init :any]] :any]})
  (Operation close
    "Close a store."
    {:signature [:=> [:catn [:store :map]] :nil]})
  (Operation commit!
    "Make decided commands durable, each as one transaction of the log decided against the state the log folds to, and answer each one's position; an entry a constraint or the log refuses writes nothing of itself."
    {:signature [:=> [:catn [:store :map] [:batch [:sequential :map]]] [:vector [:maybe :int]]]
     :delegates [clutch/home-refs]})
  (Operation changed-since
    "Every workstream whose last commit is after a position, at that commit, in commit order."
    {:signature [:=> [:catn [:store :map] [:pos :int]] [:sequential :map]]
     :delegates [clutch/resolve-home-refs]})
  (Operation attempt
    "What control keeps of a unit's failed provision attempts since its want last held, or nil."
    {:signature [:=> [:catn [:store :map] [:ws :string] [:unit :string]] [:maybe :map]]})
  (Operation lease
    "The lease of a workstream's held review claim as control keeps it, or nil."
    {:signature [:=> [:catn [:store :map] [:ws :string]] [:maybe :map]]})
  (Operation leases
    "Every held review claim's lease as control keeps it, by workstream."
    {:signature [:=> [:catn [:store :map]] [:map-of :string :map]]})
  (Operation job-recorded?
    "Whether a stream has an AccountingRow of a Job by an id: one it opened, which ended — held
     still, or settled and retired since."
    {:signature [:=> [:catn [:store :map] [:ws :string] [:job :string]] :boolean]})
  (Operation command-outcome
    "The outcome a command key was answered with, or nil if none committed."
    {:signature [:=> [:catn [:store :map] [:key :string]] [:maybe :any]]})
  (Operation command-position
    "Where a command key landed — its stream's stamp — or nil when it committed no transaction."
    {:signature [:=> [:catn [:store :map] [:key :string]] [:maybe :int]]})
  (Operation state
    "A workstream's committed state."
    {:signature [:=> [:catn [:store :map] [:ws :string]] :map]
     :delegates [clutch/resolve-home-refs]})
  (Operation workstreams
    "The key of every stream with committed state."
    {:signature [:=> [:catn [:store :map]] [:sequential :string]]})
  (Operation position
    "The position of the last commit, or of the store's opening before any: a counter floored by the clock and by the last position control kept, so a store opened again never repeats one."
    {:signature [:=> [:catn [:store :map]] :int]})
  (Operation states
    "The committed state of every workstream whose key starts with a prefix, by key — one read for a sweep of a project."
    {:signature [:=> [:catn [:store :map] [:prefix :string]] [:map-of :string :map]]})
  (Operation summaries
    "The summary of every workstream of a project, by key."
    {:signature [:=> [:catn [:store :map] [:project :string]] [:map-of :string :map]]})
  (Operation stamp
    "The position of a stream's last commit, or nil when it has none."
    {:signature [:=> [:catn [:store :map] [:ws :string]] [:maybe :int]]})
  (Operation prefix-stamp
    "The newest stamp of the streams under a key prefix, or nil when none is held: it moves
     whenever any of them does."
    {:signature [:=> [:catn [:store :map] [:prefix :string]] [:maybe :int]]})
  (Operation stamps
    "The position of the last commit of every workstream of a project, by key: it moves whenever
     the state does."
    {:signature [:=> [:catn [:store :map] [:project :string]] [:map-of :string :int]]})
  (Operation asking
    "The committed state of every workstream of a project a person owes a move now — an open ask
     on a workstream not closed, or closed only between phases — by key."
    {:signature [:=> [:catn [:store :map] [:project :string]] [:map-of :string :map]]})
  (Operation project-states
    "Every workstream of a project: the states, optionally their summaries, optionally only the
     open ones, and optionally the content of each one's newest ledger entry of named kinds."
    {:signature [:=> [:catn [:store :map] [:project :string] [:opts :map]] :map]
     :delegates [entry-contents]})
  (Operation entry-contents
    "The content of each named entry of a workstream's ledger, by seq, read from the blob its fact names."
    {:signature [:=> [:catn [:store :map] [:ws :string] [:seqs [:sequential :int]]] [:map-of :int :string]]})
  (Operation records
    "A stream's records by seq, oldest first, narrowed by seq range or kinds, read from the blobs
     their facts name."
    {:signature [:=> [:catn [:store :map] [:ws :string] [:opts [:? :map]]] [:vector :map]]
     :delegates [clutch/resolve-home-refs]})
  (Operation prefix-records
    "The records of every stream whose key starts with a prefix, by key — one read for a reader
     folding many streams."
    {:signature [:=> [:catn [:store :map] [:prefix :string] [:opts [:? :map]]] [:map-of :string [:vector :map]]]
     :delegates [clutch/resolve-home-refs]})
  (Operation accounting
    "Every AccountingRow of a Job, a Session or an operator day that ended in [from, to) — of
     streams whose key starts with `prefix` where one is given — oldest first, each with its
     stream's key and when it ended: folded at the end of the transaction that ended it, or
     carried from the old store for history it kept."
    {:signature [:=> [:catn [:store :map] [:from :int] [:to :int] [:prefix [:? [:maybe :string]]]] [:vector :map]]
     :delegates [clutch/resolve-home-refs]})
  (Operation enclosures
    "Every Enclosure an Attempt recorded whose Job is live now or ended in [from, to), with its
     Job, that Job's stream, JobType and owner chain, and when it ended where it has: the ended
     ones read from the AccountingRows that name them, the live ones from the states of the
     streams holding a Job not yet ended. A read; it keeps nothing of its own."
    {:signature [:=> [:catn [:store :map] [:from :int] [:to :int]] [:vector :map]]
     :delegates [accounting]})
  (Operation live-states
    "The committed state and position of every stream holding a Job not yet ended — a Job waiting
     for admission among them — or a unit open: the streams the dispatcher's catalogue is counted
     over."
    {:signature [:=> [:catn [:store :map]] [:map-of :string :map]]})
  (Operation move-workstreams!
    "Refused: a project group's streams are not carried between logs yet, so a split refuses."
    {:signature [:=> [:catn [:from :map] [:to :map] [:projects [:sequential :string]]] :map]})
  (Operation relocate!
    "Rewrite, in the stopped store under a core directory, every path the moves relocate — in the
     log's keys and rows, each relocated key kept canonical, and in control's columns — answering
     how many rows of each it rewrote."
    {:signature [:=> [:catn [:dir :string] [:moves [:map-of :string :string]]] :map]}))
