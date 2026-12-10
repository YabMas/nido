(ns canvas.claims.core-oom
  "The claims the core-oom-protection design (ws-20261127-d6c06a, design seq 68) commits nido to:
   a kernel out-of-memory kill lands on the job that caused it, never on nido's core or a
   session's services. Three placements, ranked — the core (rank 100), a :session Enclosure (200,
   uncapped), a :job Enclosure (900, capped, in a shared capped slice) — and the core's unit
   outlives a child's OOM kill. Restated by the factory design (ws-20261205-0d3cbd) over the
   Enclosure and its drivers: kernel-enforced where the systemd driver encloses, never claimed so
   of the darwin driver.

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
            [canvas.platform.enclosure :as enclosure]
            [canvas.session.postgres :as postgres]
            [canvas.session.service :as service]))

(Claim core-outlives-a-childs-oom
  "The unit nido installs for the core carries OOMPolicy=continue, OOMScoreAdjust=100 and MemoryLow=8G, and the intake's and dashboard's units carry OOMPolicy=continue, so a kernel OOM kill of any process in one of these units other than its main process leaves the unit active with the same MainPID."
  {:about [systemd/render-unit lifecycle/install!] :evidence "test" :reads [systemd/render-unit lifecycle/install!] :kind "guarantee" :source "judged"})

(Claim core-stop-takes-its-leftovers
  "The core's unit keeps KillMode=process, so systemd's stop of the core only ever kills its JVM. Leftovers are removed by the core itself: each time the core starts, once it has read which Attempts its store records live, it kills every process in nido-core.service other than its own JVM that is neither a live Attempt's process (the launcher's wrapper with its descendants) nor a live session's (a service its record names, with its descendants), judged at that moment. So the leftovers of any stop — an upgrade, a crash, an OOM kill — go at the core's next start; a core that is stopped and not started again leaves them until it is."
  {:about [release/core-release enclosure/enclosure-systemd systemd/render-unit] :evidence "test" :reads [release/core-release enclosure/enclosure-systemd systemd/render-unit] :kind "guarantee" :source "judged"})

(Claim upgrade-adopts-live-sessions-first
  "Before an upgrade stops the core, it tries to adopt every process a live session's record names as a service, with its descendants at that moment, that is in nido-core.service, the dashboard's or intake's unit, or a Job's Enclosure, into a :session Enclosure of its own through the Enclosure port's adopt!. A process it could not adopt — every one, under a driver that adopts none — stays where it was. If it is in nido-core.service, its session's record still claims it, so the start's sweep spares it. If it is in the dashboard's or intake's unit, that unit's restart ends it. The upgrade's output names each process it could not adopt, and each one a restart then ended."
  {:about [lifecycle/daemon-supervisor enclosure/platform-enclosure] :evidence "test" :reads [lifecycle/daemon-supervisor enclosure/platform-enclosure] :kind "guarantee" :source "judged"})

(Claim units-rewritten-on-upgrade
  "Both bb nido:core:install and bb nido:core:upgrade write the core's, the intake's and the dashboard's unit files as render-unit renders them and reload the user manager before (re)starting each, so an installed unit never lags the checkout that last installed or upgraded it."
  {:about [lifecycle/daemon-supervisor lifecycle/install!] :evidence "test" :reads [lifecycle/daemon-supervisor lifecycle/install!] :kind "guarantee" :source "judged"})

(Claim a-run-is-memory-capped-and-ranked-first
  "Where the systemd driver encloses (a systemd user manager that starts nido's scopes), the Enclosure of each Attempt the core executes sits in nido-jobs.slice and carries MemoryMax=12G, MemorySwapMax=0 and OOMPolicy=kill beside TasksMax, and the driver's probe starts its scope with the same properties. The argv the driver's wrap builds sets oom_score_adj 900 on the process it starts, the launcher's wrapper, before the wrapper forks the Attempt's process. So every process of the Attempt that does not set its own has 900. Under the darwin driver the cap is its watchdog's [darwin-is-honest] and no rank is set."
  {:about [enclosure/enclosure-systemd turn/core-turn] :evidence "test" :reads [enclosure/enclosure-systemd turn/core-turn] :kind "guarantee" :source "judged"})

(Claim jobs-share-a-capped-slice
  "Where the systemd driver encloses, every :job Enclosure — each Attempt the core executes, each fukan check — is placed in nido-jobs.slice, and the driver gives that slice MemoryHigh=40G, MemoryMax=48G and MemorySwapMax=0, with OOMPolicy=kill on each scope in it. No :session Enclosure, no Postgres cluster and no process of the core's is placed in that slice."
  {:about [enclosure/enclosure-systemd check/check] :evidence "test" :reads [enclosure/enclosure-systemd check/check] :kind "guarantee" :source "judged"})

(Claim a-capped-job-dies-alone
  "Where the systemd driver encloses, a Job whose processes allocate past its Enclosure's MemoryMax is ended whole by the kernel's memory-cgroup OOM inside that scope (OOMPolicy=kill): every process in the Enclosure, the launcher's wrapper included. The core and every process outside that Enclosure keep running, session services included. Its launcher sees an ordinary death: an Attempt of the core's ends with the outcome its output already carries, failed when it carries none, as for any Attempt that dies; a fukan check killed so reads as :undecidable."
  {:about [enclosure/enclosure-systemd turn/core-turn check/check] :evidence "test" :reads [enclosure/enclosure-systemd turn/core-turn check/check] :kind "guarantee" :source "judged"})

(Claim session-services-placed-on-their-own
  "Where the systemd driver encloses, each session service Job's Attempt runs in a :session Enclosure of its own — a transient scope in nido-sessions.slice at oom_score_adj 200 with no memory cap — and each Postgres cluster pg-ctl-start! starts, whatever process started it, sits in such a scope too — a project-wide cluster Sessions share in a :session Enclosure of its own owned by its clutch's :operator Owner. So no session JVM or Postgres is started into nido-core.service, a dashboard or intake unit, or a :job Enclosure, and a Job's cap or kill never reaches one. Under the darwin driver none of this is kernel-enforced [darwin-is-honest]."
  {:about [enclosure/enclosure-systemd service/start-service! postgres/pg-ctl-start! provision/core-provision] :evidence "test" :reads [enclosure/enclosure-systemd service/start-service! postgres/pg-ctl-start! provision/core-provision] :kind "guarantee" :source "judged"})

(Claim fukan-runs-as-a-capped-job
  "Where the systemd driver encloses, design-check runs every fukan verb as a Job in a :job Enclosure of its own in nido-jobs.slice with MemoryMax=8G, MemorySwapMax=0, OOMPolicy=kill and oom_score_adj 900, wherever it is called from — a Job, a session briefing in the core, a person's shell — and bb nido:design:check on nido's own tree completes within that cap. Under the darwin driver the cap is its watchdog's [darwin-is-honest]."
  {:about [enclosure/enclosure-systemd check/design-check check/check] :evidence "test" :reads [enclosure/enclosure-systemd check/design-check check/check] :kind "guarantee" :source "judged"})

(Claim a-capped-jvm-sizes-to-its-cap
  "A command started in a capped :job Enclosure runs with JAVA_TOOL_OPTIONS carrying -XX:MaxRAMPercentage=75 (appended to any it already has), so a JVM it starts with no explicit -Xmx sizes its heap to three quarters of the Enclosure's cap rather than the JVM's default quarter; an explicit -Xmx wins."
  {:about [enclosure/platform-enclosure check/check] :evidence "test" :reads [enclosure/platform-enclosure check/check] :kind "guarantee" :source "judged"})

(Claim placement-is-platforms
  "How a command is placed in an Enclosure with its caps and rank, how a live process is adopted into one, which slice each class sits in, and whether the host can, are the Enclosure port's and its drivers' alone: core-turn, session-service, pg-ctl-start!, design-check and the upgrade name the Enclosure they want and start through platform-launch or adopt through the port, and none of them builds a systemd-run argv or a StartTransientUnit call itself."
  {:about [enclosure/platform-enclosure service/start-service! postgres/pg-ctl-start! check/check] :evidence "round" :reads [enclosure/platform-enclosure service/start-service! postgres/pg-ctl-start! check/check] :kind "guarantee" :source "judged"})

(Claim ranks-order-the-host-oom
  "Where the systemd driver encloses, nido sets three ranks and no others: the core's unit renders OOMScoreAdjust=100, a :session Enclosure gives its process oom_score_adj 200, and a :job Enclosure gives its process oom_score_adj 900. So a process in a :job Enclosure, and every descendant that does not set its own, ranks above every process in a :session Enclosure and above the core; the rank follows the Enclosure's class, never whether its process is a Job's Attempt. The darwin driver sets no rank."
  {:about [enclosure/enclosure-systemd systemd/render-unit] :evidence "test" :reads [enclosure/enclosure-systemd systemd/render-unit] :kind "guarantee" :source "judged"})
