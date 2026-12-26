(ns canvas.core.derivation
  "Self-spec: `nido.core.derivation`, the readings' engine inside the core, and the claims it owns."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.core.latency :as latency]
            [canvas.libraries.murmur :as murmur]
            [canvas.platform.clutch :as clutch]
            [canvas.vocab.claim :refer [Claim]]))

(Module core-derivation
  "Nido's derived relations kept at the log's end inside the core, by one thread beside the writer.
   The writer tells it a position and goes on; it reads the log over a connection of its own.

   HIDES the engine, the store its groups are kept in, the parses its relations read, when they are
   written, what a read must be given, and what is done when any of them fails or memory runs short."
  (Operation start
    "Start deriving over the log under a nido home, on a thread of its own, answering at once."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [murmur/cold-start murmur/server murmur/publish! murmur/cut-off-all! murmur/sweep! murmur/flush! murmur/guard murmur/tick!
                 murmur/soften! murmur/service murmur/declare-readers! murmur/parsed murmur/empty!
                 murmur/close-service! clutch/rehoming clutch/resolve-home-refs
                 latency/window latency/add! latency/turn! latency/summary]})
  (Operation changed!
    "Tell a derivation what the writer published: raise a number and wake its thread."
    {:signature [:=> [:catn [:derivation :map] [:changes [:sequential :map]]] :nil]})
  (Operation read-rel
    "The rows of a relation whose attributes equal a slice's, at the derivation's position; or a failure,
     :unavailable while no engine runs or memory halted it."
    {:signature [:=> [:catn [:derivation :map] [:rel :keyword] [:where :map]] :map]
     :delegates [murmur/read-rel]}
    (Claim a-read-is-given-what-a-step-is
      "Whichever thread reads a relation through core-derivation, a row the read must compute, its stream having left memory or its group being stale, is computed with the same blobs and the same parses of ledger entries the engine's own steps are given."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation subscribe!
    "Subscribe to a slice of a relation every step keeps: the whole as of everything committed when
     asked, or only what came after a view of the same engine, then each change; or a failure, as while
     no engine runs."
    {:signature [:=> [:catn [:derivation :map] [:rel :keyword] [:where :map] [:from [:maybe :map]]] :map]
     :delegates [murmur/subscribe! murmur/take! murmur/unsubscribe!]}
    (Claim a-subscriber-never-delays-a-step
      "However many subscribe to core-derivation and however slowly each reads, no step waits for one to take what it was sent: a subscriber with no room left is cut off, and is then sent what it missed, or the whole, when it subscribes again."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-subscriber-starts-with-what-was-committed
      "What a subscriber to core-derivation is first told of holds everything committed before it asked, or it is told that the engine is behind; and it goes on from a view it held only of the very engine that made that view, so no row made under another release's definitions is taken for one of this release's."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation stop!
    "End a derivation's thread and wait for it, writing nothing first."
    {:signature [:=> [:catn [:derivation :map]] :nil]})
  (Operation status
    "What the derivation under a nido home last said of itself, or nil."
    {:signature [:=> [:catn [:home :string]] [:maybe :map]]})
  (Claim derivation-never-in-the-way
    "core-derivation never delays a commit, nor a read the core serves: what the writer does for it is to raise a number and wake its thread, with no lock, no wait and no I/O, whatever the derivation is doing; it reads the log on a connection of its own, and no read of the core consults it but a subscription to what it derives, which no command, commit or other read waits for, and which is cut off when it falls behind rather than held for."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-starts-after-the-core-serves
    "The core starts core-derivation only once its sockets are bound and it has recorded the release it serves, on a thread nothing waits for, so an upgrade neither waits for the derivation nor fails by it, and a derivation that cannot start leaves the core serving."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-follows-the-log
    "Once core-derivation has caught up with the log, its :ws-state holds of every stream nido's vocabulary admits the state core-store serves, each path in it as the log keeps it, and of no other stream; and it does after any restart."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-goes-on-only-from-its-own-store
    "core-derivation goes on only from a store made under the definitions its vocabulary has now, under the home it runs for and under the same homes its clutch's records can have been carried from, since a row is what its relation's definition made of it and may hold a path as it is under them. Where any of them is another, it folds the whole log into a new store as at a first start, in bounded batches with the heap looked at around each, so no start computes a relation for every stream in one act; the old store it deletes only once it has a vocabulary and a log to make the new one from, and it deletes no file but a store's. Neither another directory of the same release nor the order the machine lists those homes in makes a store another one."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-keeps-its-parses
    "Every ledger entry core-derivation parses is kept parsed under the clutch's home, its paths resolved, so neither a restart nor a new release whose parser is the same parses it again; one parsed under another home or by another parser is never read, and parses that cannot be read are deleted and made again without the log being folded again."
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
    "core-derivation tells, in a file under the clutch's home it writes only once something happened and at most at a bounded rate but for a failure, its state, its position and how far that is behind the log's end, why it last failed, and how long its steps and the writer's commits took, and which relations read an entry without being declared to; bb nido:core:status prints it."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim domain-edits-move-no-base-relation
    "An edit of the core's domain, its fold or its policy moves the definition of no base relation of nido's vocabulary."
    {:evidence "test" :kind "guarantee" :source "judged"}))
