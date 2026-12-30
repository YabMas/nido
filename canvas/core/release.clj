(ns canvas.core.release
  "Self-spec: `nido.core.release`, part of the core cut-over design (workstream ws-20261122-3274ad). Its
   claims are in canvas.claims.core-cutover."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.domain :as domain]
            [canvas.core.store :as store]
            [canvas.platform.clutch :as clutch]
            [fukan.common.typing.malli]))

(Module core-release
  "The core daemon's composition root: store, writer, feed, api, Attempt executor, conductor rules
   and provisioner assembled into one JVM process, the core container of its clutch. What callers depend on is the public
   vars of nido.core.release that its requirers in src/ use, and the daemon, rebuild and
   decode-store entries its -main runs.

   HIDES how the daemon is assembled from its modules and what its health gate checks.

   It supplies the conductor rules the readers that ask nido's own verbs in the checkout: what the
   recipe owes a workstream, and a drain's coordinator brief."
  (Operation nido-home
    "The current clutch's home, as platform-clutch resolves it."
    {:signature [:=> [:catn] :string]
     :delegates [clutch/current]})
  (Operation paths
    "The core's paths under a nido home: its store, sockets, turns and the live link a host release
     directory left."
    {:signature [:=> [:catn [:home [:? :string]]] :map]})
  (Operation operator-of
    "Its clutch's :operator Owner as the store under a nido home holds it, read in this process from
     the record the core writes once its store holds it, or nil: what a verb run while no core
     answers confirms that Owner durable by, without starting a process."
    {:signature [:=> [:catn [:home :string]] [:maybe [:map [:id :string] [:at :int]]]]})
  (Operation set-up!
    "The act a verb setting up the clutch under a nido home makes before its first bounded call:
     where that home's store records no operator yet, open the store — in a JVM, from a nido
     checkout, acting for the clutch an environment names — and record its :operator Owner, so the
     calls after it run in an Enclosure of that operator's with it durable. Never creates the home; throws,
     saying why, when there is none or the setup fails."
    {:signature [:=> [:catn [:home :string] [:dir :string] [:env [:map-of :string :string]]] :nil]})
  (Operation sessions-lost
    "The keyed commands that record lost, at a host boot, the ready session of every open unit —
     what a start owes once the host booted since the last one, so a session the core records
     ready is one that is up."
    {:signature [:=> [:catn [:boot-id :string] [:wss [:sequential :map]]] [:sequential :map]]})
  (Operation presence-lost
    "The keyed commands that take down, at a host boot, every session a Session holds up."
    {:signature [:=> [:catn [:boot-id :string] [:wss [:sequential :map]] [:at :int]] [:sequential :map]]
     :delegates [domain/session-members-up]})
  (Operation on-path
    "The executable a command names as a process with a given PATH would find it, or nil."
    {:signature [:=> [:catn [:cmd :string] [:path-env :string]] [:maybe :string]]})
  (Operation gate
    "Why a store and this release may not serve, as data; empty when they may: the store opens at
     its schema, a sample of workstreams folds to the state stored for them, and each executor and
     the session verb answer. Given a PATH, each probe runs as a process with that PATH would run
     it — its command found on it, or named as not on it — which is how an upgrade asks, before it
     stops anything, whether the services' PATH reaches what the gate asks for."
    {:signature [:=> [:catn [:store :any] [:checks :map]] [:sequential :map]]
     :delegates [on-path]})
  (Operation gate-probes
    "The probes the gate of a core run from a nido checkout asks: the check of each provider that runs Turns,
     the session verb and the verb that prints the commit gate's settings."
    {:signature [:=> [:catn [:nido-dir [:maybe :string]] [:bb-bin [:maybe :string]]] :map]})
  (Operation commit-gate-hooks
    "The hook entries that put nido's commit gate on a run, as nido's own verb in the checkout
     prints them, or nil when they cannot be read."
    {:signature [:=> [:catn [:nido-dir [:maybe :string]] [:bb-bin [:maybe :string]]] [:maybe :map]]})
  (Operation record-release-facts!
    "Record in a release image's own copy of nido's source, as the image is built, every
     namespace's code key and, when given, the release tag naming the commit it was built from; a
     tag of another shape is refused, and so is a tree whose declared readings reach I/O or an
     unfollowed resolve — it throws, naming what was found, and no image is built. Answers the
     directory."
    {:signature [:=> [:catn [:dir :string] [:tag [:? [:maybe :string]]]] :string]})
  (Operation relocate-store!
    "Rewrite, in the store of a clutch a move between machines carried to a nido home, every path the
     moves relocate, holding that store's lock: what store's relocate! answers. Throws, rewriting nothing,
     where another process has the store open to write."
    {:signature [:=> [:catn [:home :string] [:moves [:map-of :string :string]]] :map]
     :delegates [store/relocate!]})
  (Operation while-swapping
    "Call a function that puts a release in place of another: no store of the readings is deleted
     meanwhile, one being deleted as it is called waited for, and the kernel ends the hold with the process."
    {:signature [:=> [:catn [:paths :map] [:f fn?] [:wait-ms [:? :int]]] :any]})
  (Operation make-readings!
    "Make the stores the readings of a release go on from, in a JVM of that release's own code beside
     the core that runs, which the function given runs in a container of its image: the name they stand
     under, or why they do not and whether that says nothing of the release. Tried once more where the
     cause is not of that release's own code; each failure is told."
    {:signature [:=> [:catn [:run fn?] [:say! fn?]] :map]}
    (Claim readings-are-tried-once-more-for-the-machines-failures
      "Where making the stores a release's readings go on from fails for a cause that is not of the release's own code, it is tried once more, and once only, and a second such failure is answered as none of the release's; where the release's own code failed it is not tried again. Every failure is told with its cause."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation readings-ms
    "How long make-readings! may take, both tries included."
    {:signature [:=> [:catn] :int]})
  (Operation readings-stand?
    "Whether the readings' store of a name stands whole in the clutch."
    {:signature [:=> [:catn [:paths :map] [:groups :string]] :boolean]})
  (Operation readings-made
    "How often what is said to stand for a commit was made: once, and once more for each time what was
     said before no longer stood."
    {:signature [:=> [:catn [:paths :map] [:commit [:maybe :string]]] :int]})
  (Operation readings-prepared!
    "Say that the readings' stores a release of a commit goes on from stand; of no commit, that none do.
     Told that what was said of the commit stood when this making began, it counts no further one."
    {:signature [:=> [:catn [:paths :map] [:commit [:maybe :string]]] :nil]
     :delegates [readings-made]})
  (Operation readings-prepared
    "The store they were last said to stand in for a commit, with the commit it was made of, while it stands still; nil where they were
     not, or it does not."
    {:signature [:=> [:catn [:paths :map] [:commit :string]] [:maybe [:map [:groups [:maybe :string]] [:onto [:maybe :string]] [:image {:optional true} :string] [:release {:optional true} [:maybe :string]]]]]})
  (Operation readings-prepared?
    "Whether they were last said to stand for a commit, and do still."
    {:signature [:=> [:catn [:paths :map] [:commit :string]] :boolean]})
  (Operation readings-refusal
    "Why a release whose core serves is not kept for want of the readings' store it was to go on from,
     or nil once that core says it goes on from it."
    {:signature [:=> [:catn [:paths :map] [:timeout-ms :int]] [:maybe :string]]}
    (Claim what-a-core-goes-on-from-is-told-by-its-mark
      "Whether the core of a release goes on from the readings' store named for it is told by the mark that core made at its start and wrote both in its release file and beside what its engine says of itself, never by its pid, which two cores in containers share. That it makes the store anew, that it fails to open it, and that it says neither within the time a release has to serve are three reasons told apart."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation forget-readings!
    "Have a readings' store stand as ready no longer: deleted, and no commit said to have its made."
    {:signature [:=> [:catn [:paths :map] [:groups :string]] :any]})
  (Operation release-tag
    "The release tag (`release/<yyyy-mm-dd>-<n>`) naming the commit a release was built from, as
     it recorded it, or nil when it recorded none."
    {:signature [:=> [:catn [:release-dir :string]] [:maybe :string]]})
  (Operation release-code-keys
    "Every namespace of a release to its code key, as the release recorded them when it was built,
     or nil for a release built before releases recorded them."
    {:signature [:=> [:catn [:release-dir :string]] [:maybe [:map-of :symbol :string]]]})
  (Operation with-upgrade-lock
    "Run a thunk holding the current clutch's upgrade lock, answering what it answers, or
     {:refused <why> :held-by <holder>} without running it while another process holds the lock.
     The lock is an OS file lock the kernel releases the moment its holder ends, in whichever
     container of the clutch it runs, so it is never stale and names no pid; a process that holds
     it already runs the thunk under its hold. Taking it never throws: a lock that cannot be taken
     answers {:refused <why>}."
    {:signature [:=> [:catn [:paths :map] [:f :any]] :any]})
  (Operation serving?
    "Whether the daemon answers on its socket within `timeout-ms`, as the named release when given."
    {:signature [:=> [:catn [:paths :map] [:timeout-ms :int]] :boolean]})
  (Operation store-refusal?
    "Whether what opening the store threw is a refusal it names, which another try only meets again.
     Pure."
    {:signature [:=> [:catn [:e :any]] :boolean]})
  (Operation run!
    "Run the core daemon until the process is killed. Exits 3 without binding the socket when the
     gate refuses, when the old coordinator could run beside it, or when the commit gate every run
     carries cannot be read; hands what it read to the executors it builds."
    {:signature [:=> [:catn [:opts :map]] :any]})
  (Operation -main
    "The process a release is run as, by its first word: the daemon, a rebuild, the gate's answer,
     the making of the stores its readings go on from, or the setup of a clutch's store."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [run!]}))

