(ns canvas.coordinator.reading.entry
  "Self-spec: `nido.coordinator.reading.entry` — a ledger entry read by its content's digest, as a pure
   reading."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.report :as report]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module reading-entry
  "A ledger entry as a reading over the log is handed it: a digest, read as the entry its content
   says. Where contents and their parses are kept belongs to whoever binds the reader."
  (Operation parsed
    "The entry of a kind whose content is kept under a digest, by the read contract, or nil."
    {:signature [:=> [:catn [:kind :keyword] [:digest [:maybe :string]]] [:maybe :map]]
     :delegates [report/parse-event]}
    (Claim an-unfetched-entry-is-not-an-empty-one
      "parsed answers nil only for an entry with no content or one the read contract does not parse: a content that cannot be fetched, or one read with no reader bound, throws, so no reading takes it for an entry that says nothing."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation text
    "The content kept under a digest as it was written, its paths resolved; nil where there is none."
    {:signature [:=> [:catn [:digest [:maybe :string]]] [:maybe :string]]})
  (Operation progress
    "The progress of the loop's record whose body is kept under a digest, as it was appended, or nil."
    {:signature [:=> [:catn [:digest [:maybe :string]]] :any]})
  (Operation record-read
    "A run's or a journal's record read against its kind's read contract, with its time and what it came
     from; nil when it does not read."
    {:signature [:=> [:catn [:r :map]] [:maybe :map]]
     :delegates [report/parse-event]})
  (Operation record
    "The record whose body is kept under a digest, as record-read reads it."
    {:signature [:=> [:catn [:digest [:maybe :string]]] [:maybe :map]]
     :delegates [record-read]})
  (Operation value
    "The value kept under a digest as it was recorded, its paths resolved; nil where there is none."
    {:signature [:=> [:catn [:digest [:maybe :string]]] :any]}))
