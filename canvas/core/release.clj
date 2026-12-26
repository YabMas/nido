(ns canvas.core.release
  "Self-spec: `nido.core.release`, part of the core cut-over design (workstream ws-20261122-3274ad). Its
   claims are in canvas.claims.core-cutover."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.core :as core]
            [canvas.platform.enclosure :as enclosure]
            [canvas.platform.launch :as launch]
            [fukan.common.typing.malli]))

(Module core-release
  "The core daemon's composition root: store, writer, feed, api, Attempt executor, conductor rules
   and provisioner assembled into one supervised JVM process. What callers depend on is the public
   vars of nido.core.release that its requirers in src/ use, and the daemon, rebuild and
   decode-store entries its -main runs.

   HIDES how the daemon is assembled from its modules, what its health gate checks, how an
   upgrade hands the command socket from one release to the next, and what its start takes of
   what the last stop left in its unit.

   It supplies the conductor rules the readers that ask nido's own verbs in the checkout: what the
   recipe owes a workstream, and a drain's coordinator brief."
  (Operation nido-home
    "The current clutch's home, as platform-clutch resolves it."
    {:signature [:=> [:catn] :string]
     :delegates [clutch/current]})
  (Operation paths
    "The core's paths under a nido home: its store, socket, turns, releases, the live link and the
     dashboard's own link."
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
     calls after it run in that operator's Enclosure with it durable. Never creates the home; throws,
     saying why, when there is none or the setup fails."
    {:signature [:=> [:catn [:home :string] [:dir :string] [:env [:map-of :string :string]]] :nil]})
  (Operation current-release
    "The directory of the release the live link points at, or nil."
    {:signature [:=> [:catn [:paths :map]] [:maybe :string]]})
  (Operation dashboard-release
    "The directory of the release the dashboard runs: the one its own link points at, or, where
     that link is absent — a clutch installed before the dashboard had one — the one the live link
     points at; nil when neither points anywhere."
    {:signature [:=> [:catn [:paths :map]] [:maybe :string]]
     :delegates [current-release]})
  (Operation sessions-lost
    "The keyed commands that record lost, at a host boot, the ready session of every open unit —
     what a start owes once the host booted since the last one, so a session the core records
     ready is one that is up."
    {:signature [:=> [:catn [:boot-id :string] [:wss [:sequential :map]]] [:sequential :map]]})
  (Operation fold-changed?
    "Whether release `b` folds events differently from release `a`: their domains differ."
    {:signature [:=> [:catn [:a [:maybe :string]] [:b :string]] :boolean]})
  (Operation store-format
    "The store format a release writes: the format-version its store declares, or 0 for a release
     from before the store declared one."
    {:signature [:=> [:catn [:dir [:maybe :string]]] :int]})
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
  (Operation make-readings!
    "Make the stores the readings of the nido tree in a directory go on from, in a JVM run from that
     tree beside the core that runs: the name they stand under, or why they do not. Tried once more
     where the cause is not of that tree's own code; each failure is told."
    {:signature [:=> [:catn [:dir :string] [:say! fn?]] :map]
     :delegates [launch/call! clutch/child-env]}
    (Claim readings-are-tried-once-more-for-the-machines-failures
      "Where making the stores a tree's readings go on from fails for a cause that is not of the tree's own code, it is tried once more, and once only; where the tree's own code failed it is not tried again. Every failure is told with its cause."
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
    {:signature [:=> [:catn [:paths :map] [:commit :string]] [:maybe [:map [:groups [:maybe :string]] [:onto [:maybe :string]]]]]})
  (Operation readings-prepared?
    "Whether they were last said to stand for a commit, and do still."
    {:signature [:=> [:catn [:paths :map] [:commit :string]] :boolean]})
  (Operation install-release!
    "Copy a checkout's bb.edn, deps.edn, src/, resources/ and libraries/ into a named release, recording in it,
     through platform-core's mark-source!, the checkout it was copied from, and, when given, its
     base and the release tag naming that base, and answer its directory. Told a tree, it copies the
     files from there instead and still records the checkout, its base the one of the commit that tree
     is of. A release already installed is left as it is."
    {:signature [:=> [:catn [:paths :map] [:from-dir :string] [:rev :string] [:base [:? [:maybe :string]]]
                 [:tag [:? [:maybe :string]]] [:made-of [:? :map]]] :string]
     :delegates [core/mark-source!]})
  (Operation release-source
    "The checkout a release records it was copied from — the mark mark-source! wrote at install —
     or nil when it records none."
    {:signature [:=> [:catn [:release-dir :string]] [:maybe :string]]})
  (Operation release-tag
    "The release tag (`release/<yyyy-mm-dd>-<n>`) naming the base a release recorded at install, or
     nil when it recorded none — its base carried no release tag, or it was installed before
     releases recorded one."
    {:signature [:=> [:catn [:release-dir :string]] [:maybe :string]]})
  (Operation release-base
    "The newest commit of nido's main a release's tree contains, as the release recorded it at
     install, or nil when it recorded none."
    {:signature [:=> [:catn [:release-dir :string]] [:maybe :string]]})
  (Operation release-code-keys
    "Every namespace of a release to its code key, as the release recorded them at install, or nil
     for a release installed before releases recorded them."
    {:signature [:=> [:catn [:release-dir :string]] [:maybe [:map-of :symbol :string]]]})
  (Operation with-upgrade-lock
    "Run a thunk holding the current clutch's upgrade lock, answering what it answers, or
     {:refused <why> :held-by <pid>} without running it while another live process holds the lock;
     a process that holds it already, or one whose environment carries the hold its live holder
     handed down to the children it runs, runs it under that hold, and a lock whose holder is gone
     is taken. The lock is read, reclaimed, made and released only under a guard the kernel
     releases with its holder, so two reclaimers of one dead holder's lock never both hold it.
     Taking or releasing it never throws: a lock that cannot be taken answers {:refused <why>}."
    {:signature [:=> [:catn [:paths :map] [:f :any]] :any]})
  (Operation serving?
    "Whether the daemon answers on its socket within `timeout-ms`, as the named release when given."
    {:signature [:=> [:catn [:paths :map] [:timeout-ms :int]] :boolean]})
  (Operation run!
    "Run the core daemon until the process is killed. Exits 3 without binding the socket when the
     gate refuses, when the old coordinator could run beside it, or when the commit gate every run
     carries cannot be read; hands what it read to the executors it builds."
    {:signature [:=> [:catn [:opts :map]] :any]})
  (Operation -main
    "The process a release is run as, by its first word: the daemon, a rebuild, the gate's answer,
     the making of the stores its readings go on from, or the setup of a clutch's store."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [run!]})
  (Operation upgrade!
    "Make a release of a checkout, or of the tree it is handed (install-release!), live for all three of a clutch's services, or restore the one
     that ran for all three: stop the daemon, rebuild the stored state when the fold changed, point
     the live link and the dashboard's own link at the release, start the core, and, once it serves
     in time, run the caller's :start-others! — the start of the intake host and the dashboard on
     what those links point at — so all three end on one release whatever a dashboard move left
     the dashboard on. The release is kept only when the core serves, goes on from the readings'
     store the caller names, and :start-others! answers that both serve;
     otherwise the core is stopped, the store converted back with the new release's :decode-store!
     when that release writes a later store format than the previous one, the previous release is
     linked back (its state rebuilt when the fold changed) and the dashboard's link put back on the
     release it pointed at before, the core is started on it and the
     caller's :restore-others! puts the intake host and the dashboard back on it. Once the core has
     been stopped, every failure leads to that restore — a core that does not serve in time,
     :start-others! answering why, or an exception from :start!, :rebuild! or :start-others! — and
     each restore step runs even when one before it threw, except that the previous core is not
     started when converting the store back failed. Answers {:live rev}; {:restored previous-rev
     :why} only when the core then serves as the previous release and :restore-others! answers nil;
     otherwise {:unrestored previous-rev :why}, :why naming each step that did not come back. A
     failure before it stops the core — installing the release, a store format it has no way back
     from, a caller's :preflight! answering why the installed release could not serve — it answers
     as {:refused why}, current left on the release that ran and nothing stopped. A restore starts
     the previous core with the caller's :start-previous! when given — as it ran before the
     upgrade, not as :start! writes it now. The options' :base
     and :tag, when given, are recorded in the release it installs."
    {:signature [:=> [:catn [:opts :map]] :map]}
    (Claim a-release-without-its-readings-is-not-kept
      "Where the caller names the readings' store a release goes on from, the release is kept only once its own core process says it goes on from a store that stands. One that makes it anew, fails to open it, or says neither within the time a release has to serve, is put back for that reason, and each reason is told apart. The store named then stands as ready no longer, unless it is the previous release's too. The previous release is started whether or not it has its own, so no upgrade goes back and forth between two releases."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation move-dashboard!
    "Move the dashboard alone onto a release of a checkout, or of the tree it is handed (install-release!) — what follows a Surface-only landing —
     keeping it there only once it serves: install the release, point the dashboard's previous
     link at the release it ran and its own link at the new one, run the caller's :restart!, which
     restarts the dashboard alone, and ask the caller's :serves? whether it serves within the
     bounded wait. {:live rev} when it does; otherwise the dashboard's link is put back on the
     release it ran and :restart! run again: {:restored previous-rev :why} once it serves there,
     else {:unrestored previous-rev :why}. A failure before anything moved — reading the clutch's
     release, installing the release — is {:refused why}. It never stops, restarts or relinks the
     core, the intake host, the live link or the previous one."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [install-release! dashboard-release]})
  (Operation session-claims
    "The processes live sessions claim under a nido home, each with the owner its claiming record
     names: a service pid a session record names as {:kind :service :parts [<instance> <service>]},
     the postmaster of every cluster under the home — state, shared, templates, test-pg — as
     {:kind :pg :parts [<home> <directory>]}. What the upgrade adopts each tree for."
    {:signature [:=> [:catn [:home :string]] [:map-of :int :map]]})
  (Operation session-claimed-pids
    "The processes live sessions claim under a nido home: each service pid a session record names,
     and the postmaster of every cluster under the home."
    {:signature [:=> [:catn [:home :string]] [:set :int]]
     :delegates [session-claims]})
  (Operation leftovers
    "Of the members of the core's unit, those its start takes: all but its own JVM and the claimed
     roots, each with its descendants."
    {:signature [:=> [:catn [:in :map]] [:vector :int]]})
  (Operation sweep!
    "At start, once the Attempts its store records live are read, end every member of the core's
     unit — the current clutch's core service, as platform-clutch names it, read through the
     Enclosure port's members — other than the core's JVM that no live Attempt and no live session
     claims, judged then; a members reading that answers Unavailable ends nothing. Only the unit's
     own main process sweeps."
    {:signature [:=> [:catn [:paths :map] [:attempt-pids [:sequential :int]]] :any]
     :delegates [leftovers session-claimed-pids clutch/service-name enclosure/members launch/call!]}))
