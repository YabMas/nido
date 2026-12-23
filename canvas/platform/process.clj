(ns canvas.platform.process
  "Self-spec: `nido.platform.process` — child processes, ports, and the numbers a human reads.

   Two responsibilities that share a namespace because they share a subject: what nido has
   spawned, and where it can be reached. Nothing here knows what the process IS."
  (:require [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.vocab.code.module :refer [Module]]
            [canvas.platform.clutch :as clutch :refer [Band]]))

(Module platform-process
  "Spawned children, port allocation, and process measurement — and where a process sits in the
   host's memory. HIDES how a command is placed in, or a live process adopted into, a transient
   systemd user scope in a nido slice with properties and an oom_score_adj, whether this host
   has a user manager that can, and how a scope's name encodes whose it is: a caller names a
   placement (job or session), its limits and its owner, and runs the prefix it is given; any
   reader recovers the owner from the unit name alone."
  (Operation stop-live-children!
    "Stop every registered child still running, returning how many. Called from the shutdown
     hook AND directly by tests — a reaper that only runs at JVM exit is one nothing can check."
    {:signature [:=> [:catn] :int]})
  (Operation wait-within!
    "Wait for a process to exit, killing it once its budget has passed; says whether it did."
    {:signature [:=> [:catn [:proc :any] [:budget-ms [:maybe :int]]] :map]})
  (Operation with-child-registered
    "Run `f` with `proc` registered for shutdown, deregistering however f ends."
    {:signature [:=> [:catn [:proc :any] [:f [:=> [:catn] :any]]] :any]})
  (Operation run-exit-notes!
    "Run every registered exit note, returning how many returned without throwing. A note that
     throws is dropped: at shutdown an exception costs more than what it was reporting, because
     the hook thread dies with the children still running."
    {:signature [:=> [:catn] :int]})
  (Operation with-exit-note
    "Run `f` with `note!` registered to run at JVM shutdown, deregistering however f ends. What
     lets a caller put something on the record at the moment a person stops the command — SIGINT
     runs shutdown hooks, and until the hook returns this process's memory is the only account
     of what was interrupted."
    {:signature [:=> [:catn [:note! [:=> [:catn] :any]] [:f [:=> [:catn] :any]]] :any]})
  (Operation at-exit!
    "What the shutdown hook does: the notes, THEN the reap. The order is the point — destroying
     a child unblocks the thread that was reading it, and everything that thread does while
     unwinding would land on top of a note written afterwards."
    {:signature [:=> [:catn] :any]
     :delegates [run-exit-notes! stop-live-children!]})
  (Operation process-alive? "Is this pid alive?"
    {:signature [:=> [:catn [:pid :int]] :boolean]})
  (Operation process-started
    "When the process now running under a pid started, in epoch milliseconds; :gone when nothing
     runs under it; :unknown when something does and the OS will not say when it started."
    {:signature [:=> [:catn [:pid :int]] [:or :int [:enum :gone :unknown]]]})
  (Operation stop-process! "Stop one pid, if it is alive."
    {:signature [:=> [:catn [:pid :int]] :any]
     :delegates [process-alive?]})
  (Operation stop-process-group!
    "SIGTERM a whole process group, escalating to SIGKILL."
    {:signature [:=> [:catn [:pgid :int]] :any]})
  (Operation awake-ms
    "Milliseconds on a clock that stands still while the host sleeps — the clock a timeout on a
     process nido waits for belongs on, since a spawned process makes no progress asleep."
    {:signature [:=> [:catn] :int]})
  (Operation port-free? "Can this port be bound?"
    {:signature [:=> [:catn [:port :int]] :boolean]})
  (Operation tcp-open? "Is something listening on this port?"
    {:signature [:=> [:catn [:port :int]] :boolean]})
  (Operation deterministic-port
    "A deterministic port from a seed string within [low, high) clipped to the rest of the current
     clutch's band — the band without its first port, which the clutch's dashboard binds and no
     pick answers; the whole of that rest where the two share no port, so a range a project's
     session.edn declares is honoured only inside it — so a session's ports are the same every
     time it comes up. On a machine not yet adopted there is no band, and [low, high) stands."
    {:signature [:=> [:catn [:seed :string] [:low :int] [:high :int]] :int]
     :delegates [clutch/current]})
  (Operation find-available-port
    "The first port at or above `preferred-port`, and within the rest of the current clutch's band
     — the band without its first port, the dashboard's — where the machine is adopted, that is
     free AND reachable by a browser, searched within `:range` where one is given — the range a
     project declares, clipped to that rest — and never outside it. Free
     is not sufficient: a browser refuses its restricted-port list, and the failure looks like a
     dead session rather than an unusable port. Free is bindable, or — `:probe :listen` — that
     nothing listens there, for a server that rebinds a TIME_WAIT port and keeps its preferred
     one so. Nor is it, within a runtime start (`*picked-ports*`), a port it already handed out,
     nor, ever, one another owner holds in the port ledger: every pick reads the ledger, and one
     made for an owner (`*port-owner*`) is published to it, under one cross-process lock, and held there until
     release-ports! of its owner, so a server that is handed a port never finds it let go before it
     binds. A pick for an owner the ledger already holds a usable port for takes that one again
     before any search, and one pick outside a runtime start lets go of the owner's other held
     ports nothing holds open, so a restarted server never strands its old reservation. The one way nido chooses a port for any server it starts but the dashboard, which binds
     its band's first port: an app, an on-demand JVM, a preview, a project's REPL, fukan's explorer, a Postgres cluster."
    {:signature [:=> [:catn [:preferred-port :int] [:max-attempts :int]
                  [:opts [:? [:map [:probe {:optional true} [:enum :bind :listen]]
                                  [:range {:optional true} [:tuple :int :int]]]]]] :int]
     :delegates [port-free? tcp-open? clutch/current]})
  (Operation port-holder
    "Who the current clutch's port ledger holds a port for, or nil."
    {:signature [:=> [:catn [:port :int]] :any]})
  (Operation held-port!
    "A port a server is handed by its caller, when the current clutch's port ledger holds it for
     `owner`; else a refusal. The one check for a port a server does not pick itself."
    {:signature [:=> [:catn [:port :any] [:owner :any]] :int]
     :delegates [port-holder]})
  (Operation release-ports!
    "Drop every port the port ledger holds for `owner` — a runtime whose start failed or which
     was stopped, a child that has exited, or a cluster split moved to another clutch — but any
     one a server still listens on, which stays held until it is free, so a release that races
     the end of the process it was for never hands out a port in use."
    {:signature [:=> [:catn [:owner :string]] :any]
     :delegates [tcp-open?]})
  (Operation keep-ports-for-chat!
    "Hold the ports the ledger holds for `owner`, a runtime that stopped, for the chat still
     running in the Enclosures `chats` instead, but those of `except`, which its runtime came up on
     again: nobody else is handed one while that chat, which may still name it, runs. The reaper
     lets go of them (`chat-ports`)."
    {:signature [:=> [:catn [:owner :string] [:chats [:sequential :string]] [:except [:set :int]]] :any]})
  (Operation chat-ports
    "Who the ledger holds ports for on a chat's behalf: each owner, as release-ports! takes it,
     with the ids of the Enclosures its chat runs in."
    {:signature [:=> [:catn] [:sequential [:map [:owner :string] [:chats [:vector :string]]]]]})
  (Operation reserve-band!
    "Hold `n` consecutive ports for `owner`, the machine directory of a child the caller runs,
     and answer them as a Band, [lo hi] with both ends held: the band of that child's clutch, so
     every port of the band registered for the child is one this ledger holds. They lie in the rest of the
     current clutch's band, without its first port, which its dashboard binds; on a machine not yet adopted
     there is no band, and any range will do. Each is free and held by nobody when reserved, and is
     published to the port ledger under the lock every pick takes, so neither a pick nor another
     reservation of this clutch answers one until release-ports! of `owner`. An owner whose
     directory is gone holds nothing, so a verb killed before it released leaves none held."
    {:signature [:=> [:catn [:owner :string] [:n :int]] Band]
     :delegates [port-free? clutch/current]})
  (Operation quoted "Shell-quote a string."
    {:signature [:=> [:catn [:s :string]] :string]})
  (Operation inherited-env "This process's environment, as a map."
    {:signature [:=> [:catn] [:map-of :string :string]]})
  (Operation child-env
    "The environment of a process nido starts: this process's, with the clutch it acts for, so a
     child running outside the home acts for the clutch its parent does."
    {:signature [:=> [:catn] [:map-of :string :string]]
     :delegates [inherited-env clutch/child-env]})
  (Operation project-shell-env
    "The environment for a shell that runs a project's own code: this process's, minus the
     shell-startup variables (BASH_ENV, ENV) a caller exported, plus `extra`. A project command
     runs the same whether a person or an agent started it; an agent's inherited BASH_ENV once
     made a git stub recurse until the core's cgroup ran out of tasks."
    {:signature [:=> [:catn [:extra [:maybe [:map-of :string :string]]]] [:map-of :string :string]]
     :delegates [child-env]})
  (Operation log-tail "The last n lines of a file, or empty when it does not exist."
    {:signature [:=> [:catn [:path :string] [:lines :int]] :string]})
  (Operation rss-bytes "Resident set size of a pid in bytes, or nil."
    {:signature [:=> [:catn [:pid :int]] [:maybe :int]]})
  (Operation human-bytes "A byte count as a short human string."
    {:signature [:=> [:catn [:v [:maybe :int]]] :string]})
  (Operation host-boot
    "This host boot: its identity and the instant it began, or nil when it cannot be read."
    {:signature [:=> [:catn] [:maybe :map]]})
  (Operation load-average
    "The machine's 1-minute load average, or nil when it cannot be read. What tells a slow
     reading apart from a busy machine."
    {:signature [:=> [:catn] [:maybe :double]]})
  (Operation scope-name
    "A unit name for a transient scope of one owner — a kind and the owner's key parts — unique
     to the call: the full encoding where it fits the unit-name limit, else a marked shortened form."
    {:signature [:=> [:catn [:owner [:map [:kind :keyword] [:parts [:vector :string]]]]] :string]})
  (Operation scope-owner
    "The owner a unit name was built for — its kind and key parts — or, for a name shortened to fit
     the unit-name limit, its kind marked :shortened with the part prefixes and digest and no
     parts; nil for a unit name nido did not build. Pure: the name alone; never a wrong owner."
    {:signature [:=> [:catn [:unit :string]] [:maybe :map]]})
  (Operation run-scope?
    "Whether a unit name is a run's scope: one scope-owner reads as a :run, full or shortened, or
     the nido-run-<16 hex> form runs' scopes carried before they were named for their owner, which
     scope-owner answers nil for. Pure: the name alone."
    {:signature [:=> [:catn [:unit :string]] :boolean]
     :delegates [scope-owner]})
  (Operation legacy-session-scope?
    "Whether a unit name is a session-service or Postgres scope placed before scopes were named for
     their owner (nido-session-<32 hex>, nido-pg-<32 hex>), whose name scope-owner cannot give an
     owner back from. Pure: the name alone."
    {:signature [:=> [:catn [:unit :string]] :boolean]})
  (Operation placement-argv
    "What runs in front of a command so it is placed: a job in nido-jobs.slice with a hard memory
     cap, no swap, OOMPolicy=kill and rank 900, its JVMs sized to the cap; a session in
     nido-sessions.slice, uncapped, OOMPolicy=continue, at rank 200. The command reaches it verbatim.
     The scope is named for `owner` by scope-name; only the availability probe, inside this
     namespace, passes none, and systemd names its scope."
    {:signature [:=> [:catn [:systemd-run :string] [:placement [:enum :job :session]] [:limits :map]
                      [:owner [:maybe [:map [:kind :keyword] [:parts [:vector :string]]]]]]
                 [:vector :string]]
     :delegates [scope-name]})
  (Operation ensure-jobs-slice!
    "Give nido-jobs.slice its ceiling — MemoryHigh=40G, MemoryMax=48G, MemorySwapMax=0 — at runtime."
    {:signature [:=> [:catn] :boolean]})
  (Operation placement-available?
    "Whether a user manager places jobs here: the slice takes its ceiling and a job scope with
     every property a job is placed with starts `true`. None where there is no systemd-run."
    {:signature [:=> [:catn [:systemd-run [:maybe :string]] [:limits :map]] :boolean]
     :delegates [ensure-jobs-slice! placement-argv]})
  (Operation host-systemd-run
    "systemd-run's path on a Linux host that has one; nil elsewhere."
    {:signature [:=> [:catn] [:maybe :string]]})
  (Operation place
    "The prefix placing a command at a placement on this host: through the systemd-run the limits
     carry, where a caller probed one itself, else the host's, probed once per process; empty where
     neither places, and the command starts where its caller is, as before."
    {:signature [:=> [:catn [:placement [:enum :job :session]] [:limits :map]
                      [:owner [:map [:kind :keyword] [:parts [:vector :string]]]]]
                 [:vector :string]]
     :delegates [host-systemd-run placement-available? placement-argv]})
  (Operation adopt!
    "Move live processes into a session scope of their own at rank 200, naming each the manager
     would not move."
    {:signature [:=> [:catn [:pids [:sequential :int]] [:placement [:enum :session]] [:owner :map]] :map]
     :delegates [scope-name process-alive?]})
  (Operation cgroup-of
    "The cgroup a pid is in."
    {:signature [:=> [:catn [:pid :int]] [:maybe :string]]})
  (Operation cgroup-pids
    "The processes in a cgroup, its own members only."
    {:signature [:=> [:catn [:cgroup :string]] [:vector :int]]})
  (Operation unit-cgroup
    "The cgroup of a user unit as the user manager names it, or nil."
    {:signature [:=> [:catn [:unit :string]] [:maybe :string]]})
  (Operation memory-floor-blocker
    "Why a cgroup's MemoryLow does not hold in full now — the first ancestor holding less than it
     asks for, and what it holds, derived as the kernel derives effective protection — or nil
     when it does."
    {:signature [:=> [:catn [:cgroup :string] [:root [:? :string]] [:recursive? [:? :boolean]]]
                 [:maybe :map]]}))
