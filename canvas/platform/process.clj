(ns canvas.platform.process
  "Self-spec: `nido.platform.process` — child processes, ports, and the numbers a human reads.

   Two responsibilities that share a namespace because they share a subject: what nido has
   spawned, and where it can be reached. Nothing here knows what the process IS."
  (:require [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.vocab.code.module :refer [Module]]
            [canvas.platform.clutch :as clutch :refer [Band]]))

(Module platform-process
  "Spawned children, port allocation, and process measurement. HIDES how the name of a systemd
   scope an older release placed encodes whose it was, so a reader of the history Metrology holds
   recovers the owner from the unit name alone; nido runs in its runtime and places none now."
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
     its band's first port: an app, a preview, a project's REPL, fukan's explorer."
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
  (Operation human-bytes "A byte count as a short human string."
    {:signature [:=> [:catn [:v [:maybe :int]]] :string]})
  (Operation host-boot
    "This boot of the runtime's kernel: its identity and the instant it began, or nil when it
     cannot be read."
    {:signature [:=> [:catn] [:maybe :map]]})
  (Operation load-average
    "The runtime's 1-minute load average, or nil when it cannot be read. What tells a slow
     reading apart from a busy machine."
    {:signature [:=> [:catn] [:maybe :double]]})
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
     :delegates [scope-owner]}))
