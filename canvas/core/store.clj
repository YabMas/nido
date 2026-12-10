(ns canvas.core.store
  "Self-spec: `nido.core.store`, a module of the target coordination core (the
   nido-archetecture-review design). Its claims are in canvas.claims.core-target."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [fukan.common.typing.malli]))

(Module core-store
  "Where committed state lives: the ledger of events and the state rows derived from
   it, held in one SQLite database in WAL mode with synchronous=FULL.

   HIDES the schema, the transaction boundary and the durability settings. A batch's events and the
   rows they produce commit as one transaction, so stored state is always the fold
   of the ledger and can be rebuilt from it; the rows are a declared
   cache over the ledger, not a second truth. A workstream's work-record entries are among them:
   an entry's content is carried by the event that appends it and kept by seq in the same
   transaction, so state carries only the ledger's index and a reader asks for content by seq.
   Each workstream's summary is kept beside its state in the same transaction, so a whole
   project is read as one small row per workstream, and the workstreams a person owes a move are
   found by an index rather than by reading every state.

   What it keeps names its own home's files relative to that home — the directory its database
   lies two levels under: every event, state, record and entry body is encoded by platform-clutch's
   home-refs and written as EDN when written, and read as EDN and resolved by resolve-home-refs
   when read, so a body reads back as exactly the text appended and a workstream split moves into
   another store names them where it now is [records-name-their-home-relatively]. The store's
   user_version names that format; a store whose entries were kept as raw text before it is
   refused when opened, never converted — the one store that predates it was converted once by a
   job outside the code — and a rollback onto a release from before it converts the store back
   first."
  (Operation open
    "Open the store for writing, creating it and its schema if absent, at the format it writes;
     one writer holds it. A store at an earlier format is refused, naming the job that converts it."
    {:signature [:=> [:catn [:path :string]] :map]})
  (Operation open-reader
    "Open the store for reading only; under WAL it never waits on the writer."
    {:signature [:=> [:catn [:path :string]] :map]})
  (Operation close
    "Close a store."
    {:signature [:=> [:catn [:store :map]] :nil]})
  (Operation commit!
    "Make a batch of decided commands durable as one transaction, events and derived state together, and answer each entry's last event position; a batch a constraint refuses writes nothing."
    {:signature [:=> [:catn [:store :map] [:batch [:sequential :map]]] [:vector [:maybe :int]]]
     :delegates [clutch/home-refs]})
  (Operation scan
    "Reduce a function over every event after a position, in commit order, in today's names but as
     stored, streamed off the database: what the migration onto Murmur reads."
    {:signature [:=> [:catn [:store :map] [:from :int] [:f :any] [:init :any]] :any]})
  (Operation changed-since
    "Every workstream whose last commit is after a position, at that commit, in commit order."
    {:signature [:=> [:catn [:store :map] [:pos :int]] [:sequential :map]]
     :delegates [clutch/resolve-home-refs]})
  (Operation command-outcome
    "The outcome a command key was answered with, or nil if none committed."
    {:signature [:=> [:catn [:store :map] [:key :string]] [:maybe :any]]})
  (Operation command-position
    "The position of the last event a command key committed, or nil when it committed none."
    {:signature [:=> [:catn [:store :map] [:key :string]] [:maybe :int]]})
  (Operation state
    "A workstream's committed state."
    {:signature [:=> [:catn [:store :map] [:ws :string]] :map]
     :delegates [clutch/resolve-home-refs]})
  (Operation workstreams
    "The ids of every workstream with committed events."
    {:signature [:=> [:catn [:store :map]] [:sequential :string]]})
  (Operation events
    "A workstream's events in commit order."
    {:signature [:=> [:catn [:store :map] [:ws :string]] [:sequential :map]]
     :delegates [clutch/resolve-home-refs]})
  (Operation position
    "The position of the last committed event."
    {:signature [:=> [:catn [:store :map]] :int]})
  (Operation verify
    "Every way the stored state disagrees with the fold of the ledger; reads all of history, so only on request."
    {:signature [:=> [:catn [:store :map]] [:sequential :map]]})
  (Operation rebuild!
    "Recompute every stored state and its rows from the ledger, as a release that changes the fold does."
    {:signature [:=> [:catn [:store :map]] :int]})
  (Operation decode-store!
    "Convert the store at a path back to format 0 — plain EDN with absolute paths in every column,
     each entry body its raw text — for a rollback onto a release from before it named paths
     relatively; a store already at 0 is left as it is. Answers how many values it rewrote."
    {:signature [:=> [:catn [:path :string]] :int]})
  (Operation states
    "The committed state of every workstream whose key starts with a prefix, by key — one read for a sweep of a project."
    {:signature [:=> [:catn [:store :map] [:prefix :string]] [:map-of :string :map]]})
  (Operation summaries
    "The summary of every workstream of a project, by key: one small row each, never a state."
    {:signature [:=> [:catn [:store :map] [:project :string]] [:map-of :string :map]]})
  (Operation stamp
    "The position of the last event applied to one workstream, or nil when it has none."
    {:signature [:=> [:catn [:store :map] [:ws :string]] [:maybe :int]]})
  (Operation stamps
    "The position of the last event applied to every workstream of a project, by key: it moves
     whenever the state does."
    {:signature [:=> [:catn [:store :map] [:project :string]] [:map-of :string :int]]})
  (Operation asking
    "The committed state of every workstream of a project a person owes a move now — an open ask
     on a workstream not closed — by key, found through the summaries' index."
    {:signature [:=> [:catn [:store :map] [:project :string]] [:map-of :string :map]]})
  (Operation project-states
    "Every workstream of a project in one read over the summaries' index: the states, optionally
     their summaries, optionally only the open ones (read off the summary), and optionally the
     content of each one's newest ledger entry of named kinds."
    {:signature [:=> [:catn [:store :map] [:project :string] [:opts :map]] :map]
     :delegates [entry-contents]})
  (Operation entry-contents
    "The content of each named entry of a workstream's ledger, by seq; an entry is kept once, by the commit that appends it, and never rewritten."
    {:signature [:=> [:catn [:store :map] [:ws :string] [:seqs [:sequential :int]]] [:map-of :int :string]]})
  (Operation records
    "A stream's records by seq, oldest first, narrowed by seq range or kinds; kept by the commit
     that appends each."
    {:signature [:=> [:catn [:store :map] [:ws :string] [:opts [:? :map]]] [:vector :map]]
     :delegates [clutch/resolve-home-refs]})
  (Operation prefix-records
    "The records of every stream whose key starts with a prefix, by key — one read for a reader
     folding many streams."
    {:signature [:=> [:catn [:store :map] [:prefix :string] [:opts [:? :map]]] [:map-of :string [:vector :map]]]
     :delegates [clutch/resolve-home-refs]})
  (Operation accounting
    "Every AccountingRow kept for a Job, a Session or an operator day that ended in [from, to) — of
     streams whose key starts with `prefix` where one is given — oldest first, each with its
     stream's key, when it ended and, for a row naming a review loop, the terminal status that
     loop's stream recorded at its end, where it has ended. A row is kept by the commit whose event carries it, and moves with its stream."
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
     over, read without a scan of every stream."
    {:signature [:=> [:catn [:store :map]] [:map-of :string :map]]})
  (Operation move-workstreams!
    "Move everything the store keeps for the named projects from one store to another: every
     workstream's events in their order, the command outcomes, the entries and the records, with
     the state and rows their fold gives, and the projects' runs, journals and review loops. The
     destination takes them in one transaction, at positions after its own, and is checked to hold
     them before the source drops them in another; a re-run completes a move cut between the two.
     Refuses, changing neither store, when the destination holds one of them otherwise. Only split
     calls it, while neither clutch's core runs, in a JVM, where alone a store opens."
    {:signature [:=> [:catn [:from :map] [:to :map] [:projects [:sequential :string]]] :map]}))
