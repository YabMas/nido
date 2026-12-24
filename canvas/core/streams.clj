(ns canvas.core.streams
  "Self-spec: `nido.core.streams`, which of the log's streams the readings keep, and until when."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module core-streams
  "The streams of the core's log by their keys, what nido's vocabulary declares its admission and
   residency with: the streams an engine over the log derives, the facts that end one, and the log's
   clock. A stream that ended, or that no fact reached for a week, leaves the engine's memory and is
   loaded again by the next fact or read that names it.

   HIDES how a key spells its stream's kind, and which facts end a stream of each kind."
  (Operation kind
    "The kind of stream a key names: a workstream's, a unit of work's, a journal's, a review loop's,
     a Session's, the operator's, one of the core's own, or none of these."
    {:signature [:=> [:cat :any] :keyword]})
  (Operation read?
    "Whether the readings derive the stream a key names."
    {:signature [:=> [:cat :any] :boolean]
     :delegates [kind]}
    (Claim read-streams-are-named-by-kind
      "read? admits, by a stream's key alone, every workstream's, unit of work's, review loop's, journal's and Session's stream, and the release and the triggers streams by their own names. It leaves out the operator's stream and the running sources', so a whole read of :ws-state over nido's vocabulary answers the admitted streams only."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation ends
    "What one fact says of its stream's life, read off its row alone: that it ended, that it is open
     again, or nothing."
    {:signature [:=> [:cat :keyword :map] [:maybe [:enum :end :reopen]]]
     :delegates [kind]}
    (Claim a-stream-ends-on-the-facts-that-end-it
      "ends answers :end for a workstream closed or discarded and for a loop ended, and, on a unit of work's stream alone, for a Job ended, a Job expired and an :up that failed. It answers :reopen for a workstream reopened. It answers nil for every other fact, a :unit-end on a workstream's stream among them."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim an-early-end-costs-a-load-not-an-answer
      "A client Job that ends on a unit of work's stream while the unit's own Job runs reads as the stream's end: the stream may leave memory then, and is loaded again by its next fact or by a read naming it, with the same answers as if it had stayed."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation clock
    "When a transaction of the log committed, as its own record of itself says."
    {:signature [:=> [:cat [:sequential :map]] [:maybe :int]]}))
