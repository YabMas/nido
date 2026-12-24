(ns canvas.claims.core-oom
  "The claims the core-oom-protection design (ws-20261127-d6c06a, design seq 68) commits nido to:
   a kernel out-of-memory kill lands on the job that caused it, never on nido's core or a
   session's services. Three placements, ranked — the core (rank 100), a :session Enclosure (200,
   uncapped), a :job Enclosure (900, capped, in a shared capped slice) — and the core's unit
   outlives a child's OOM kill. Restated by the factory design (ws-20261205-0d3cbd) over the
   Enclosure and its drivers: kernel-enforced where the systemd driver encloses, never claimed so
   of the darwin driver.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares. The
   five the person accepted unchecked are proved by host tests in nido.platform.oom-host-test."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.daemon.lifecycle :as lifecycle]
            [canvas.coordinator.daemon.systemd :as systemd]
            [canvas.core.provision :as provision]
            [canvas.core.release :as release]
            [canvas.core.turn :as turn]
            [canvas.design.check :as check]
            [canvas.platform.enclosure :as enclosure]
            [canvas.session.postgres :as postgres]
            [canvas.session.service :as service]))

(Claim core-outlives-a-childs-oom
  "render-unit gives the core's unit OOMPolicy=continue, OOMScoreAdjust=100 and MemoryLow=8G, and the intake's and dashboard's units OOMPolicy=continue, so a kernel OOM kill of any process in one of these units other than its main process leaves the unit active with the same MainPID."
  {:evidence "test" :owner systemd/render-unit :reads [systemd/render-unit] :kind "guarantee" :source "judged"})

(Claim core-stop-takes-its-leftovers
  "The core removes its own leftovers: each time it starts it kills every process in nido-core.service other than its own JVM and what that JVM has started since, sparing only a live session's (a service its record names, with its descendants), judged at that moment. No Attempt is spared, for none a stopped core launched is taken back [start-is-recovery-ends-running-turns]. So the leftovers of any stop — an upgrade, a crash, an OOM kill — go at the core's next start, and a core that is stopped and not started again leaves them until it is."
  {:evidence "test" :owner release/core-release :reads [release/sweep! release/leftovers release/session-claimed-pids] :kind "guarantee" :source "judged"})

(Claim core-stop-takes-its-leftovers-kill-mode
  "render-unit keeps the core's unit at KillMode=process, so systemd's stop of the core only ever kills its JVM."
  {:evidence "test" :owner systemd/render-unit :reads [systemd/render-unit] :kind "guarantee" :source "judged"})

(Claim upgrade-adopts-live-sessions-first
  "Before an upgrade stops the core, it tries to adopt every process a live session's record names as a service, with its descendants at that moment, that is in nido-core.service, the dashboard's or intake's unit, or a Job's Enclosure, into a :session Enclosure of its own through the Enclosure port's adopt!; a process it could not adopt — every one, under a driver that adopts none — stays where it was: in nido-core.service its session's record still claims it, so the start's sweep spares it, and in the dashboard's or intake's unit that unit's restart ends it. The upgrade's output names each process it could not adopt and, however the upgrade ended once it had stopped a service, each one that restart then ended."
  {:evidence "test" :owner lifecycle/daemon-supervisor :reads [lifecycle/daemon-supervisor lifecycle/restart!] :kind "guarantee" :source "judged"})

(Claim units-rewritten-on-upgrade
  "Both bb nido:core:install and bb nido:core:upgrade write the core's, the intake's and the dashboard's unit files as render-unit renders them and reload the user manager before (re)starting each, so an installed unit never lags the checkout that last installed or upgraded it."
  {:evidence "test" :owner lifecycle/daemon-supervisor :reads [lifecycle/daemon-supervisor lifecycle/install!] :kind "guarantee" :source "judged"})

(Claim a-run-is-memory-capped-and-ranked-first
  "Where the systemd driver encloses (a systemd user manager that starts nido's scopes), the Enclosure of each Attempt the core executes sits in nido-jobs.slice and holds the Attempt in one scope, which carries MemoryMax=12G, MemorySwapMax=0 and OOMPolicy=kill beside TasksMax, and in which every bounded call made inside the Attempt runs too, the driver's probe starting its scope with every one of those properties, at a memory cap of its own, and the argv the driver's wrap builds sets oom_score_adj 900 on the process it starts, the launcher's wrapper, before the wrapper forks the Attempt's process, so every process of the Attempt that does not set its own has 900; under the darwin driver the cap is its watchdog's [darwin-is-honest] and no rank is set."
  {:evidence "test" :owner enclosure/enclosure-systemd :reads [enclosure/enclosure-systemd] :kind "guarantee" :source "judged"})

(Claim jobs-share-a-capped-slice
  "Where the systemd driver encloses, every :job Enclosure — each Attempt the core executes, each fukan check — is placed in nido-jobs.slice, which the driver gives MemoryHigh=40G, MemoryMax=48G and MemorySwapMax=0, with OOMPolicy=kill on each scope in it, and no :session Enclosure, no Postgres cluster and no process of the core's is placed in that slice."
  {:evidence "test" :owner enclosure/enclosure-systemd :reads [enclosure/enclosure-systemd enclosure/adopt-live!] :kind "guarantee" :source "judged"})

(Claim a-capped-job-dies-alone
  "Where the systemd driver encloses, a Job whose processes allocate past its Enclosure's MemoryMax is ended whole by the kernel's memory-cgroup OOM (OOMPolicy=kill): each Attempt has an Enclosure of its own and is placed in it once, as the one scope everything it starts stays in, so every process in the Enclosure, the launcher's wrapper included, ends together — while the core and every process outside that Enclosure, session services included, keep running, so its launcher sees an ordinary death. A verb that makes itself an allocation is no Job: its Enclosure holds a scope for it and one for each bounded call it makes, its slice holds them all to the one cap, and the kernel ends the scope it picks among them."
  {:evidence "test" :owner enclosure/enclosure-systemd :reads [enclosure/enclosure-systemd] :kind "guarantee" :source "judged"})

(Claim a-capped-job-dies-alone-attempt-outcome
  "An Attempt of the core's that dies, its Enclosure ended by the kernel's OOM included, ends with the outcome its output already carries, failed when it carries none."
  {:evidence "test" :owner turn/core-turn :reads [turn/parse-outcome turn/changed!] :kind "guarantee" :source "judged"})

(Claim a-capped-job-dies-alone-check-undecidable
  "A fukan check whose Job the kernel's OOM ended reads as :undecidable."
  {:evidence "test" :owner check/check :reads [check/check] :kind "guarantee" :source "judged"})

(Claim session-services-placed-on-their-own
  "Where the systemd driver encloses, each session service Job's Attempt runs in a :session Enclosure of its own — a transient slice under nido-sessions.slice, its processes in a scope inside it, with no memory cap and the rank its class asks for [ranks-order-the-host-oom] — and each Postgres cluster pg-ctl-start! starts, whatever process started it, sits in such an Enclosure too, a project-wide cluster Sessions share in a :session Enclosure of its own owned by its clutch's :operator Owner, so no session JVM or Postgres is started into nido-core.service, a dashboard or intake unit, or a :job Enclosure, and a Job's cap or kill never reaches one; under the darwin driver none of this is kernel-enforced [darwin-is-honest]."
  {:evidence "test" :owner enclosure/enclosure-systemd :reads [enclosure/enclosure-systemd] :kind "guarantee" :source "judged"})

(Claim fukan-runs-as-a-capped-job
  "Where the systemd driver encloses, design-check runs every fukan verb as a Job in a :job Enclosure of its own in nido-jobs.slice with MemoryMax=8G, MemorySwapMax=0, OOMPolicy=kill and the rank its class asks for [ranks-order-the-host-oom], wherever it is called from — a Job, a session briefing in the core, a person's shell. A verb that needs more than the cap is ended alone [a-capped-job-dies-alone], and a check so ended is undecidable, never satisfied [a-capped-job-dies-alone-check-undecidable]: bb nido:design:check exits 2, saying nobody could tell, and bb nido:land:check refuses the landing. Under the darwin driver the cap is its watchdog's [darwin-is-honest]."
  {:evidence "test" :owner check/design-check :reads [check/check check/fukan-argv] :kind "guarantee" :source "judged"})

(Claim a-capped-jvm-sizes-to-its-cap
  "Where the systemd driver encloses, a command started in a :job Enclosure with a memory cap runs with JAVA_TOOL_OPTIONS carrying a -XX:MaxRAMPercentage (appended to any it already has): 30 where the cap equals the :job class's default, which every process a Job starts shares, so two JVMs with no explicit -Xmx fit in it together, and 75 under any other memory cap, which its caller sizes for the one command it starts; an explicit -Xmx wins."
  {:evidence "test" :owner enclosure/platform-enclosure :reads [enclosure/make enclosure/wrap] :kind "guarantee" :source "judged"})

(Claim placement-is-platforms
  "How a command is placed in an Enclosure with its caps and rank, how a live process is adopted into one, which slice each class sits in, and whether the host can, are decided by the Enclosure port and its drivers alone: its callers — core-turn, session-service, pg-ctl-start!, design-check and the upgrade — name the Enclosure they want and start through platform-launch or adopt through adopt!."
  {:evidence "round" :owner enclosure/platform-enclosure :reads [enclosure/platform-enclosure enclosure/make enclosure/wrap enclosure/adopt! enclosure/Capabilities] :kind "guarantee" :source "judged"})

(Claim ranks-order-the-host-oom
  "Where the systemd driver encloses, a :session Enclosure gives its process oom_score_adj 200 and a :job Enclosure gives its process oom_score_adj 900, the rank following the Enclosure's class, never whether its process is a Job's Attempt, so a process in a :job Enclosure, and every descendant that does not set its own, ranks above every process in a :session Enclosure and above the core's unit at 100. A process started in an Enclosure whose rank the kernel refuses runs all the same, at the rank it was started with, and nothing records the refusal; an adopted one is answered failed, the refusal its reason. The darwin driver sets no rank."
  {:evidence "test" :owner enclosure/enclosure-systemd :reads [enclosure/enclosure-systemd] :kind "guarantee" :source "judged"})

(Claim ranks-order-the-host-oom-core-rank
  "render-unit gives the core's unit OOMScoreAdjust=100 and gives no unit any other rank."
  {:evidence "test" :owner systemd/render-unit :reads [systemd/render-unit] :kind "guarantee" :source "judged"})
