(ns canvas.coordinator.record.records
  "Self-spec: `nido.coordinator.record.records` — the records the core holds for a stream that is
   not a workstream's ledger."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.core.replica :as replica]))

(Module record-records
  "Records the core holds for a run, a journal or a loop: one shape, `{:kind k …}`, whose kinds are
   the ledger's own event kinds, checked against that kind's schema before the core sees them.

   It hides that a record is a ledger event under another key, how a stream is reached through
   core-client, and how an append is ordered against the others on its stream; its callers name a
   stream and hand it records."
  (Operation ->record
    "A ledger event, `:format`-tagged as written, as a record of its kind."
    {:signature [:=> [:catn [:e :map]] :map]})
  (Operation journal
    "The core key of a project's named journal."
    {:signature [:=> [:catn [:project :any] [:jname :string]] :string]})
  (Operation running-release
    "The release the clutch's core runs, as it recorded it when it last started, read again once it
     records another; nothing when no core recorded one."
    {:signature [:=> [:catn] [:maybe :string]]
     :delegates [replica/state]})
  (Operation project-triggers
    "A project's triggers as the intake host last loaded them, built-ins included, read again once
     a set changes; nothing when none were recorded for it."
    {:signature [:=> [:catn [:project :project/id]] [:maybe [:vector :map]]]
     :delegates [replica/state]})
  (Operation awaiting-core-restart
    "Call a function with every core read and append made inside it waiting out a core restart
     rather than failing on it."
    {:signature [:=> [:catn [:f :any]] :any]})
  (Operation of
    "A stream's records in append order, each parsed against its kind."
    {:signature [:=> [:catn [:k :string]] [:vector :map]]})
  (Operation journal-records
    "A project's journal's records, read again only once it moved, so a reader deriving from them
     is told when one is appended."
    {:signature [:=> [:catn [:project :any] [:jname :string]] [:vector :map]]
     :delegates [journal of]})
  (Operation runs
    "Every run of a project with its records, read again only once a run of it moved."
    {:signature [:=> [:catn [:project :any]] [:vector :map]]
     :delegates [replica/derived]})
  (Operation run-work
    "Every run of a project with its turns and without its records: each its id, identity, status
     and turns, each turn's id and status. A run's summary carries no turn."
    {:signature [:=> [:catn [:project :any]] [:vector :map]]})
  (Operation with-request-read
    "Call a function inside one view of the core, so every read of a project's runs, archive and
     workstreams inside it asks the core once."
    {:signature [:=> [:catn [:f :any]] :any]
     :delegates [replica/within]})
  (Operation holders
    "Everything that holds autonomous work's records in a project: archived holders, then runs."
    {:signature [:=> [:catn [:project :any]] [:vector :map]]
     :delegates [runs]})
  (Operation append-to-run!
    "Append a record to a stream, answering its seq."
    {:signature [:=> [:catn [:k :string] [:r :map]] :int]})
  (Operation decide-and-append!
    "Append to a journal what a decision makes of its records as they stand, ordered against every
     other author."
    {:signature [:=> [:catn [:k :string] [:decide :any]] :any]
     :delegates [of]})
  (Operation archive!
    "Append records as their holders wrote them to the holders' archive journals."
    {:signature [:=> [:catn [:project :any] [:rs [:sequential :map]]] :int]
     :delegates [journal]})
  (Operation loop-key
    "The core key of a project's review loop."
    {:signature [:=> [:catn [:project :any] [:run-id :string]] :string]})
  (Operation open-loop!
    "Open a review loop's stream, naming its workstream, kind and target, and answer its key."
    {:signature [:=> [:catn [:project :any] [:run-id :string] [:ident :map]] :string]
     :delegates [loop-key]})
  (Operation end-loop!
    "End a loop stream with a terminal status; a stream already ended is left as it is."
    {:signature [:=> [:catn [:k :string] [:status :keyword] [:at [:maybe :string]]
                            [:rounds [:? [:maybe :int]]]] :any]})
  (Operation loop-records
    "A loop stream's records, oldest first, each with its seq."
    {:signature [:=> [:catn [:k :string] [:opts [:? :map]]] [:vector :map]]})
  (Operation loop-of
    "A loop stream's summary — its identity, status and record count — or nothing when no such
     loop was opened."
    {:signature [:=> [:catn [:k :string]] [:maybe :map]]})
  (Operation newest-record
    "A loop stream's newest record of a kind, or nothing."
    {:signature [:=> [:catn [:k :string] [:kind :keyword]] [:maybe :map]]
     :delegates [loop-records]})
  (Operation loops
    "Every review loop of a project, by run id, each its summary."
    {:signature [:=> [:catn [:project :any]] [:map-of :string :map]]})
  (Operation all-loops
    "Every review loop the core holds, whatever its project, by core key."
    {:signature [:=> [:catn] [:map-of :string :map]]})
  (Operation loop-of-run
    "The loop stream whose run is a run id, whatever its project, as [key summary], or nothing."
    {:signature [:=> [:catn [:run-id :string]] [:maybe [:tuple :string :map]]]
     :delegates [all-loops]})
  (Operation within-run
    "The loop a run ran inside — a re-survey, which opens no stream of its own — as [key, the events
    it emitted there], or nothing when no loop holds one naming it."
    {:signature [:=> [:catn [:run-id :string]] [:maybe [:tuple :string [:vector :map]]]]})
  (Operation report-command
    "The command that prints a loop's report — what a reader is pointed at, in place of a file."
    {:signature [:=> [:catn [:run-id :string]] :string]})
  (Operation sealed-report
    "The report a loop was sealed with, as a reader outside its process holds it, or nothing."
    {:signature [:=> [:catn [:project :any] [:run-id :string]] [:maybe :map]]
     :delegates [loop-key newest-record]})
  (Operation entry-loop-id
    "The loop a ledger entry names: its run id, or the run its older report path names."
    {:signature [:=> [:catn [:entry [:maybe :map]]] [:maybe :string]]})
  (Operation import-loop!
    "Bring a loop run before loops were streams into the core whole, in one commit. The only
     writer of a loop stream that names no workstream."
    {:signature [:=> [:catn [:project :any] [:run-id :string] [:ident :map] [:rs [:sequential :map]]
                            [:status :keyword] [:at [:maybe :string]] [:rounds [:? [:maybe :int]]]]
                 :keyword]
     :delegates [loop-key]})
  (Operation loop-appender
    "An ordered appender for a loop stream this process alone writes: append queues, flush waits
     until the queue is committed, close stops it."
    {:signature [:=> [:catn [:k :string]] :map]})
  (Operation append-loop!
    "Append records to a loop stream in order from a process that is not the loop's own — the
     settling of a loop that died — answering whether every one was committed in time."
    {:signature [:=> [:catn [:k :string] [:rs [:sequential :map]] [:timeout-ms [:? :int]]] :boolean]}))
