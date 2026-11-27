(ns canvas.coordinator.record.records
  "Self-spec: `nido.coordinator.record.records` — the records the core holds for a stream that is
   not a workstream's ledger."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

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
  (Operation of
    "A stream's records in append order, each parsed against its kind."
    {:signature [:=> [:catn [:k :string]] [:vector :map]]})
  (Operation runs
    "Every run of a project with its records."
    {:signature [:=> [:catn [:project :any]] [:vector :map]]})
  (Operation with-request-read
    "Call a function with one request read open across it, so every read of a project's runs inside
     it answers from one read of them."
    {:signature [:=> [:catn [:f :any]] :any]})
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
     :delegates [journal]}))
