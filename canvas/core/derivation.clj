(ns canvas.core.derivation
  "Self-spec: `nido.core.derivation`, the readings' engine inside the core, and the claims it owns."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.core.latency :as latency]
            [canvas.libraries.murmur :as murmur]
            [canvas.vocab.claim :refer [Claim]]))

(Module core-derivation
  "Nido's derived relations kept at the log's end inside the core, by one thread beside the writer.
   The writer tells it a position and goes on; it reads the log over a connection of its own.

   HIDES the engine, the store its groups are kept in, when both are written, and what is done when
   either fails or memory runs short."
  (Operation start
    "Start deriving over the log under a nido home, on a thread of its own, answering at once."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [murmur/cold-start murmur/step! murmur/sweep! murmur/flush! murmur/guard murmur/tick!
                 murmur/soften! latency/window latency/add! latency/turn! latency/summary]})
  (Operation changed!
    "Tell a derivation what the writer published: raise a number and wake its thread."
    {:signature [:=> [:catn [:derivation :map] [:changes [:sequential :map]]] :nil]})
  (Operation stop!
    "End a derivation's thread and wait for it, writing nothing first."
    {:signature [:=> [:catn [:derivation :map]] :nil]})
  (Operation status
    "What the derivation under a nido home last said of itself, or nil."
    {:signature [:=> [:catn [:home :string]] [:maybe :map]]})
  (Claim derivation-never-in-the-way
    "core-derivation never delays a commit, nor a read the core serves: what the writer does for it is to raise a number and wake its thread, with no lock, no wait and no I/O, whatever the derivation is doing; it reads the log on a connection of its own, and no read of the core consults it."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-starts-after-the-core-serves
    "The core starts core-derivation only once its sockets are bound and it has recorded the release it serves, on a thread nothing waits for, so an upgrade neither waits for the derivation nor fails by it, and a derivation that cannot start leaves the core serving."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-follows-the-log
    "Once core-derivation has caught up with the log, its :ws-state holds of every stream nido's vocabulary admits the state core-store serves, each path in it as the log keeps it, and of no other stream; and it does after any restart."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-restarts-itself
    "Whatever ends core-derivation's engine — a start, a step or a flush that fails — stops nothing else in the core: it says why and starts again from its store after a wait that doubles while it fails at the same place, to a bound; a store that cannot be read is deleted and made again from the log."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-resumes-from-its-last-flush
    "A kill at any point costs core-derivation at most what it stepped since its last flush, and it flushes after a bounded number of positions of a long fold and a bounded time after a step at the log's end, so a fold of the whole log that is killed goes on from where it was last flushed."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-gives-way-on-memory
    "Whenever core-derivation has stepped and the core's heap after a collection is over its soft budget, it lets its coldest streams leave memory, and once the heap is over the hard one, idle or not, it drops everything it holds and derives nothing until a collection leaves less than the soft budget: memory over budget stops the derivation, never the core."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-says-where-it-is
    "core-derivation tells, in a file under the clutch's home it writes only once something happened and at most at a bounded rate but for a failure, its state, its position and how far that is behind the log's end, why it last failed, and how long its steps and the writer's commits took; bb nido:core:status prints it."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim domain-edits-keep-the-cut
    "An edit of the core's domain, its fold or its policy moves the definition of no base relation of nido's vocabulary, so core-derivation rebuilds the streams' states over the cut it holds and does not fold the log again."
    {:evidence "test" :kind "guarantee" :source "judged"}))
