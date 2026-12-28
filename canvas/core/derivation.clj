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
  (Operation prepare!
    "Make the stores this release's derivation goes on from, beside a core that runs another release."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [murmur/cold-start murmur/server murmur/publish! murmur/sweep! murmur/flush! murmur/guard murmur/tick!
                 murmur/soften! murmur/service murmur/declare-readers! murmur/empty! murmur/close-service!
                 clutch/rehoming clutch/resolve-home-refs]}
    (Claim a-store-made-half-is-never-taken-over
      "A store of groups stands for whole only once the log was folded into it to the end the log then had: a start of core-derivation takes over a store prepare! made only then, in the place of one of its own that never was whole, and prepare! makes one wherever none stands whole. The next prepare! of the same definitions goes on from where a stopped one last flushed; what a stopped one left otherwise goes with the next prepare! or once a core has started on its own store."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-damaged-half-made-store-fails-one-preparation-at-most
      "A prepare! that fails deletes the store it was making before it ends, unless what failed it is known to leave that store as it was last written whole: memory or the disk ran out, a file was locked, or the log lacks what it names. The next prepare! of the same definitions then folds the log from its start, so a store left half made and damaged fails no more than one."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim preparing-disturbs-no-running-derivation
      "prepare! writes to and deletes no store of groups a core's derivation goes on from, and says nothing in its place. Its parses it keeps where a core keeps them, in the one file for its parser: it adds those that are missing, writes again one whose text does not read, and deletes none; where that file cannot be read it leaves it to the core and parses the entries again."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-store-that-stands-is-answered-at-once
      "Whenever the store its release goes on from already stands whole under the home, prepare! answers so, waiting for no other preparation under way and deleting nothing."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim preparing-leaves-the-disk-room
      "prepare! makes no store where the disk has less free than such a store takes, judged by the largest one the clutch holds, and the spare core-policy states: it fails with that reason before it writes one, and what fails so is a failure of the machine's."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim stores-kept-beside-the-running-one-are-bounded
      "Of the stores of groups, beside the one the running release goes on from, the clutch keeps at most the last one prepare! made whole, for an upgrade may still go to its release, and the one being made or whose making was cut short, and of the parses another parser's only while a store is being made or waits for its release, each once the core's next look has deleted the rest; from the moment an upgrader begins to put one release in place of another until it is over none that reads is deleted but one its own release could not go on from, by a deletion decided before that moment as little as by one after, and once it is over the store of the release before is, at the core's next look."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation stands?
    "Whether a store of groups stands whole under a nido home."
    {:signature [:=> [:catn [:home :string] [:groups :string]] :boolean]})
  (Operation of-the-machine?
    "Whether what prepare! threw is of the machine and not of the release's own code."
    {:signature [:=> [:catn [:t :any]] :boolean]})
  (Operation changed!
    "Tell a derivation what the writer published: raise a number and wake its thread."
    {:signature [:=> [:catn [:derivation :map] [:changes [:sequential :map]]] :nil]})
  (Operation read-rel
    "The rows of a relation whose attributes equal a slice's, at the derivation's position; or a failure,
     :unavailable while no engine runs, memory halted it or its store is still being made from the log."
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
    "core-derivation never delays a commit, nor a read the core serves: what the writer does for it is to note how far the log is and when it got there, and to wake its thread, with no lock, no wait and no I/O, whatever the derivation is doing; it reads the log on a connection of its own, and no read of the core consults it but a subscription to what it derives, which no command, commit or other read waits for, and which is cut off when it falls behind rather than held for."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-starts-after-the-core-serves
    "The core starts core-derivation only once its sockets are bound and it has recorded the release it serves, on a thread nothing in the core waits for: the core serves whether or not the derivation starts, and goes on serving without one that cannot. What an upgrade asks of the derivation before it keeps a release is core-release's to say [a-release-without-its-readings-is-not-kept]."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-follows-the-log
    "Once core-derivation has caught up with the log, its :ws-state holds of every stream nido's vocabulary admits the state core-store serves, each path in it as the log keeps it, and of no other stream; and it does after any restart."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-goes-on-only-from-its-own-store
    "core-derivation goes on only from a store made under the definitions its vocabulary has now, under the home it runs for, under the same homes its clutch's records can have been carried from and under the same moves an import applied to them, since a row is what its relation's definition made of it and may hold a path as it is under them. Where any of them is another, it folds the whole log into a new store as at a first start, in bounded batches with the heap looked at around each, so no start computes a relation for every stream in one act; a store another release went on from it deletes only once it goes on from one of its own and no release is being put in place of another, so a release that is put back by that upgrade finds the one it had; one of its own that cannot be read it deletes and makes again; and it deletes no file but a store's, the mark that says it whole and what SQLite keeps beside it. Neither another directory of the same release nor the order the machine lists those homes in makes a store another one."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derivation-keeps-its-parses
    "Every ledger entry core-derivation parses is kept parsed under the clutch's home, its paths resolved, in one file for each parser, which prepare! writes to as well, so neither a restart nor a new release whose parser is the same or whose store was prepared parses it again. A parse is only a saving: one that is lost, that another process's lock kept off the disk, whose text does not read or whose file cannot be read costs that entries are parsed again when next needed, and neither a fold of the log from its start nor a failed prepare!. One parsed under another home or by another parser is never read."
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
    "core-derivation tells, in a file under the clutch's home it writes only once something happened and at most at a bounded rate but for a failure and for the opening of its store, its state, its position and how far that is behind the log's end, why it last failed, and how long its steps and the writer's commits took, and which relations read an entry without being declared to; bb nido:core:status prints it. Whoever asks for rows it cannot serve yet is told at once whether it is making them from the log, and how much of the log that has taken in, or why it last failed; while it has no store to go on from it serves none, rather than those of a log half read."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim domain-edits-move-no-base-relation
    "An edit of the core's domain, its fold or its policy moves the definition of no base relation of nido's vocabulary."
    {:evidence "test" :kind "guarantee" :source "judged"}))
