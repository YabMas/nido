(ns canvas.claims.core-oom
  "The claims the core-oom-protection design (ws-20261127-d6c06a, design seq 68) commits nido to:
   a kernel out-of-memory kill lands on the job that caused it, never on nido's core or a
   session's services. Three placements, ranked — the core (rank 100), a session's services (200,
   uncapped), a job (900, capped, in a shared capped slice) — and the core's unit outlives a
   child's OOM kill.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares. The
   five the person accepted unchecked are proved by host tests in nido.platform.oom-host-test."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.daemon.lifecycle :as lifecycle]
            [canvas.coordinator.daemon.systemd :as systemd]
            [canvas.core.provision :as provision]
            [canvas.core.release :as release]
            [canvas.core.turn :as turn]
            [canvas.design.check :as check]
            [canvas.platform.process :as process]
            [canvas.session.postgres :as postgres]
            [canvas.session.service :as service]))

(Claim core-outlives-a-childs-oom
  "The unit nido installs for the core carries OOMPolicy=continue, OOMScoreAdjust=100 and MemoryLow=8G, and the intake's and dashboard's units carry OOMPolicy=continue, so a kernel OOM kill of any process in one of these units other than its main process leaves the unit active with the same MainPID."
  {:about [systemd/render-unit lifecycle/install!] :evidence "test"})

(Claim core-stop-takes-its-leftovers
  "The core's unit keeps KillMode=process, so systemd's stop of the core only ever kills its JVM. Leftovers are removed by the core itself: each time the core starts, once it has read which runs its store records running, it kills every process in nido-core.service other than its own JVM that is neither a running run's process (the run's wrapper with its descendants) nor a live session's (a service its record names, with its descendants), judged at that moment. So the leftovers of any stop — an upgrade, a crash, an OOM kill — go at the core's next start; a core that is stopped and not started again leaves them until it is."
  {:about [release/core-release process/platform-process systemd/render-unit] :evidence "test"})

(Claim upgrade-adopts-live-sessions-first
  "Before an upgrade stops the core, it tries to adopt every process a live session's record names as a service, with its descendants at that moment, that is in nido-core.service, the dashboard's or intake's unit, or a run's scope, into a session scope of its own at rank 200 through platform-process. A process it could not adopt stays where it was, as it would today. If it is in nido-core.service, its session's record still claims it, so the start's sweep spares it. If it is in the dashboard's or intake's unit, that unit's restart ends it, as today's restarts do. The upgrade's output names each process it could not adopt, and each one a restart then ended."
  {:about [lifecycle/daemon-supervisor process/platform-process] :evidence "test"})

(Claim units-rewritten-on-upgrade
  "Both bb nido:core:install and bb nido:core:upgrade write the core's, the intake's and the dashboard's unit files as render-unit renders them and reload the user manager before (re)starting each, so an installed unit never lags the checkout that last installed or upgraded it."
  {:about [lifecycle/daemon-supervisor lifecycle/install!] :evidence "test"})

(Claim a-run-is-memory-capped-and-ranked-first
  "Where platform-process can place jobs (a systemd user manager that starts nido's job scopes), a run's scope sits in nido-jobs.slice and carries MemoryMax=12G, MemorySwapMax=0 and OOMPolicy=kill beside TasksMax, and the probe starts its scope with the same properties. The job placement argv platform-process gives sets oom_score_adj 900 on the process it starts, the run's wrapper, before the wrapper forks the run. So every process of the run that does not set its own has 900. Where placement is unavailable, runs start as they do today."
  {:about [turn/scope-argv turn/probe-scope turn/core-turn] :evidence "test"})

(Claim jobs-share-a-capped-slice
  "Where platform-process can place jobs, every job scope — each run, each fukan verb — is placed in nido-jobs.slice, and platform-process gives that slice MemoryHigh=40G, MemoryMax=48G and MemorySwapMax=0, with OOMPolicy=kill on each job scope in it. No session's or the core's process is placed in that slice."
  {:about [process/platform-process turn/scope-argv check/check] :evidence "test"})

(Claim a-capped-job-dies-alone
  "Where platform-process can place jobs (a systemd user manager that starts nido's job scopes), a job that allocates past its scope's MemoryMax is ended whole by the kernel's memory-cgroup OOM inside that scope (OOMPolicy=kill): every process in the scope, the run's wrapper included. The core and every process outside that scope keep running, session services included. Its caller sees an ordinary death: a run ends with the outcome its output already carries, :failed when it carries none, as for any run that dies; a fukan verb killed so reads as :undecidable."
  {:about [turn/core-turn check/check] :evidence "test"})

(Claim session-services-placed-on-their-own
  "Where platform-process can place jobs (a systemd user manager that starts nido's job scopes), each :process service a session engine starts, and each Postgres cluster pg-ctl-start! starts, runs in a transient scope of its own in nido-sessions.slice at oom_score_adj 200 with no memory cap, whatever process started it. So no session JVM or Postgres is started into nido-core.service, a dashboard or intake unit, or a run's scope, and a job's cap or kill never reaches one. Where it cannot, they start as they do today."
  {:about [service/start-service! postgres/pg-ctl-start! provision/core-provision] :evidence "test"})

(Claim fukan-runs-as-a-capped-job
  "Where platform-process can place jobs (a systemd user manager that starts nido's job scopes), design-check runs every fukan verb in a transient scope of its own in nido-jobs.slice with MemoryMax=8G, MemorySwapMax=0, OOMPolicy=kill and oom_score_adj 900, wherever it is called from — a run, a session briefing in the core, a person's shell — and bb nido:design:check on nido's own tree completes within that cap. Where it cannot, fukan starts as it does today."
  {:about [check/design-check check/check] :evidence "test"})

(Claim a-capped-jvm-sizes-to-its-cap
  "A command placed as a job runs with JAVA_TOOL_OPTIONS carrying -XX:MaxRAMPercentage=75 (appended to any it already has), so a JVM it starts with no explicit -Xmx sizes its heap to three quarters of the job's cap rather than the JVM's default quarter; an explicit -Xmx wins."
  {:about [process/platform-process turn/scope-argv check/check] :evidence "test"})

(Claim placement-is-platforms
  "How a command is placed in a transient user scope with properties and an oom_score_adj, how a live process is adopted into one, which slice each placement sits in, and whether the host can, are platform-process's alone: core-turn, session-service, pg-ctl-start!, design-check and the upgrade name the placement and limits they want and call it, and none of them builds a systemd-run argv or a StartTransientUnit call itself."
  {:about [process/platform-process turn/scope-argv service/start-service! postgres/pg-ctl-start! check/check] :evidence "round"})

(Claim ranks-order-the-host-oom
  "Where platform-process can place jobs, nido sets three ranks and no others: the core's unit renders OOMScoreAdjust=100, a session placement gives its process oom_score_adj 200, and a job placement gives its process oom_score_adj 900. So a process nido starts as a job, and every descendant that does not set its own, ranks above every session service and above the core."
  {:about [process/platform-process systemd/render-unit] :evidence "test"})
