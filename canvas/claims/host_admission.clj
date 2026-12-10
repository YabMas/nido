(ns canvas.claims.host-admission
  "The claims the host-admission recut (ws-20261203-c4f31e, design seq 37) commits nido to: what
   a start holds is read off the kernel, one rule decides under one lock in class order, nested
   work runs on its allocation, waiting spends no wall clock, and a separate reading judges it.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.agent :as agent]
            [canvas.core.buffer :as buffer]
            [canvas.core.provision :as provision]
            [canvas.core.turn :as turn]
            [canvas.design.check :as check]
            [canvas.design.explorer :as explorer]
            [canvas.tasks.nido-land :as nido-land]
            [canvas.tasks.nido-test :as nido-test]
            [canvas.tasks.nido-work :as nido-work]
            [canvas.integration.acp :as acp]
            [canvas.metrology.sample :as sample]
            [canvas.metrology.throughput :as throughput]
            [canvas.platform.admission :as admission]
            [canvas.platform.process :as process]
            [canvas.session.briefing :as briefing]
            [canvas.session.lifecycle :as lifecycle]
            [canvas.session.misc :as misc]
            [canvas.session.postgres :as postgres]
            [canvas.session.provisioning :as provisioning]
            [canvas.session.service :as service]
            [canvas.strata :as strata]))

(Claim held-is-read-off-the-kernel
  "An admitted start runs as an allocation whose capacity is held exactly while the kernel says its work lives: on a host that places (Linux, systemd --user), while the allocation's cgroup holds a process, its wrapper being the cgroup's first process; on a host that places nothing (macOS), while its wrapper process lives. The only per-start record admission keeps is a description the start writes of itself, read as [one-description-parse] says; it means nothing once its cgroup or wrapper is gone, and any reader may delete it then. Admission writes no end of a start and reads none. A test on Linux kills a start's top process with SIGKILL while a child it started outlives it, and the gate counts the start held until that child exits, with no end recorded by anyone. Prior art: kubelet/cAdvisor (what runs is the cgroups that exist) and systemd's scope lifecycle (a scope ends when its cgroup empties)."
  {:about [admission/platform-admission process/platform-process] :evidence "round" :reads [admission/platform-admission process/platform-process] :kind "guarantee" :source "judged"})

(Claim one-decision-lock
  "Every admission decision is made by a waiting process itself, under one host-wide file lock, from the readings and the live descriptions at that moment; no daemon takes part, the core included. Prior art: make's jobserver, where cooperating processes share an OS object instead of a scheduler process. Kept from ws-20261127-83859e."
  {:about [admission/platform-admission] :evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim admit-on-observed-headroom
  "A start of kind k is admitted when memory pressure is at or below its threshold (Linux PSI memory some avg10; macOS memorystatus level) and MemAvailable, less the sum over admitted live allocations of their request less their cgroup's memory.current (never below zero; on macOS the wrapper tree's resident memory), covers k's request plus a declared headroom. A reading the host will not give waives only its own condition and the status says so. Prior art: kube-scheduler's requests-fit with kubelet's MemoryPressure condition stopping placement, PSI as systemd-oomd reads it. Deviation: Kubernetes fits requests against allocatable alone; nido subtracts observed headroom too, because sessions, the desktop and the kernel are under no request and MemAvailable already counts them."
  {:about [admission/platform-admission] :evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim request-is-the-kinds-peak
  "A kind's request is its entry in the checked-in cost table the bench writes; a kind with no entry requests its allocation's memory cap. No start is refused for want of a measurement, and there is no first-measurement mode. Prior art: Kubernetes LimitRange, which defaults a container's request from its limit."
  {:about [admission/platform-admission misc/bench-memory] :evidence "round" :reads [admission/platform-admission misc/bench-memory] :kind "guarantee" :source "judged"})

(Claim order-is-class-then-arrival
  "Waiters are admitted strictly by class — :person (a person is waiting on it now), then :unit (a workstream's unit needs it), then :background (sweeps, analyses, trigger fires) — then by arrival, and none is admitted while one ahead of it waits. The class is stated by whoever launches the start: the core stamps each turn's class from its committed state when it launches it, a verb a person runs in a terminal is :person, and anything that states none is :background. Prior art: Kubernetes PriorityClass and Slurm QOS, both set by the submitter. Deviation: no backfill (Slurm), which needs run-time estimates nido does not have."
  {:about [admission/platform-admission turn/core-turn] :evidence "round" :reads [admission/platform-admission turn/core-turn] :kind "guarantee" :source "judged"})

(Claim nested-work-runs-on-its-allocation
  "A helper process started inside an allocation (on Linux, one whose cgroup is inside an allocation's; elsewhere, one that inherits its wrapper's marker) — a bounded call, or any process of the allocation's tree that is no Job, such as a test JVM or a browser an agent starts — is never admitted again and is never placed: it runs in its allocation, on that allocation's request and under its memory cap. A Job opened from inside an allocation — a judge or a fukan check among them — is no helper: its Attempt is admitted as an allocation of its own, nested in the one it was opened from, and runs in an Enclosure of its own. Prior art: Slurm job steps running inside their allocation, and the Kubernetes pod. Deviation: helpers do not queue inside their allocation; its cap bounds them."
  {:about [admission/platform-admission process/platform-process agent/coordinator-agent check/design-check] :evidence "round" :reads [admission/platform-admission process/platform-process agent/coordinator-agent check/design-check] :kind "guarantee" :source "judged"})

(Claim admission-at-process-entry
  "A start waits for admission only where a process begins outside any allocation, before it does anything: a launched command waits inside its own wrapper, and a nido verb not declared light, run outside any allocation, enters admission as its process starts, before its first lock. No start waits mid-verb, so nothing unwinds to wait: the admission scope, the in-process bracket and their rethrow signal are gone."
  {:about [admission/platform-admission turn/core-turn provision/core-provision lifecycle/session-lifecycle service/session-service postgres/services-postgresql provisioning/session-engine misc/services-eval briefing/session-launcher] :evidence "round" :reads [admission/platform-admission turn/core-turn provision/core-provision lifecycle/session-lifecycle service/session-service postgres/services-postgresql provisioning/session-engine misc/services-eval briefing/session-launcher] :kind "guarantee" :source "judged"})

(Claim waiting-spends-no-wall-clock
  "Every deadline nido arms over an admitted start counts from its admission, which its wrapper makes visible the moment it happens; while it waits the core reads its run as waiting, not working. A start held in the queue longer than its deadline still runs its full deadline once admitted. Prior art: a batch job's time limit runs from its start, not its submission (Slurm --time)."
  {:about [admission/platform-admission turn/core-turn agent/coordinator-agent check/design-check] :evidence "round" :reads [admission/platform-admission turn/core-turn agent/coordinator-agent check/design-check] :kind "guarantee" :source "judged"})

(Claim core-keeps-no-admission-state
  "The core holds nothing about admission and reads whether a run is waiting from what the run shows. From phase 2 on it launches every turn and provision it has committed through the wrapper, stamped with the turn's class; until then its launches are today's — turns through the ws-20261127-83859e gate, provisions unwrapped. From phase 2 on, stopping, killing or restarting the core changes no admission decision and leaves nothing to rebuild: a test with the core stopped, landing with phase 2, shows a start still admitted or held exactly as its cgroup (on macOS, its wrapper) says."
  {:about [turn/core-turn buffer/core-buffer strata/core-outside] :evidence "round" :reads [turn/core-turn buffer/core-buffer strata/core-outside] :kind "guarantee" :source "judged"})

(Claim never-kills-to-make-room
  "Admission never stops, signals or throttles running work, and nothing in nido stops running work to free memory or make room. Work nido starts may still be stopped for nido's own reasons — its deadline, the core cancelling a turn or ending a run at rest at its final answer, an idle or reset chat closing its agent, a design explorer being closed, the ACP client's close, a person's Ctrl-C — and the kernel ends it at a declared limit (an allocation's memory cap, the jobs slice's ceiling); the core taking a turn back after a restart ends nothing. From phase 2 on, a deadline or the core's ending of a start ends its whole cgroup (on macOS, its wrapper's process tree); until then, cleanup is today's process-tree kill. Kept from ws-20261127-83859e. Prior art followed: systemd resource control's hard limits. Prior art declined: systemd-oomd's kill under pressure, which turns overload into lost and retried work."
  {:about [admission/platform-admission process/platform-process] :evidence "round" :reads [admission/platform-admission process/platform-process] :kind "guarantee" :source "judged"})

(Claim bypass-is-closed
  "No start of a kind the intent names (agent turns, unit/session provisions, on-demand JVMs, review and design runs, fukan checks, tests) can begin around the gate, by declared structure checked by law rather than by a hand-kept list of call sites. Every operation that starts a process of a named kind is a declared launcher — among them the core's turn and provision launches, coordinator-agent's agent call, acp-client's agent adapter process, nido work's interactive agent, design-check's fukan reading, design-explorer's fukan, session-service's runtime start (an on-demand JVM included), nido-test's and nido-land's test processes and bench-memory's samples. Two canvas laws over the call graph keep this true. The first refuses any path to a declared launcher, or to placement in the jobs or sessions slice, that passes neither platform-admission's wrap or enter nor starts inside an allocation [nested-work-runs-on-its-allocation]. The second refuses an operation that reaches the process-starting primitive and is declared neither a launcher nor a tool call (git, jj, systemctl and the like), so a new launch path fails the landing until it is declared, and once declared the first law holds it to the gate. Every nido verb enters admission at its process's start unless bb.edn declares it light. nido's long-running services (the core, the intake host, the dashboard, the TUI) are light and are not admitted themselves: a light verb may reach a declared launcher only through platform-admission, so each chat agent or explorer a service starts queues on its own. The throughput reading counts as unadmitted every process outside an allocation in the jobs slice, and every process of a named kind one of those services starts outside an allocation — one whose command is a form a declared launcher starts; the services' own processes, their tool calls and the light verbs they run are not work of a named kind and are not counted. Prior art: the kubelet as the one way work reaches a cgroup on a node; a fail-closed default for what nobody classified."
  {:about [admission/platform-admission process/platform-process turn/core-turn provision/core-provision agent/coordinator-agent acp/acp-client check/design-check service/session-service nido-work/nido-work nido-test/nido-test nido-land/nido-land explorer/design-explorer misc/bench-memory] :evidence "round" :reads [admission/platform-admission process/platform-process turn/core-turn provision/core-provision agent/coordinator-agent acp/acp-client check/design-check service/session-service nido-work/nido-work nido-test/nido-test nido-land/nido-land explorer/design-explorer misc/bench-memory] :kind "guarantee" :source "judged"})

(Claim throughput-is-a-separate-reading
  "bb nido:throughput :day <d> reports, per kind and class, allocations admitted, ended, killed by the kernel, and of :unknown outcome; wait and run time p50/p95; mean allocations live (L), throughput (λ) and run time (W), so L = λW can be checked; and the day's PSI memory and CPU. It reads metrology's unit records and admission's append-only log; a missing line is :unknown, never an error, and nothing that admits, orders or ends work reads it. Prior art: Little's law for the knee, Gregg's USE method (utilisation, saturation, errors)."
  {:about [throughput/metrology-throughput sample/metrology-sample] :evidence "round" :reads [throughput/metrology-throughput sample/metrology-sample] :kind "guarantee" :source "judged"})

(Claim one-description-parse
  "A start's description is parsed in one place, platform-admission's reading of the descriptions, into one trusted shape: kind (keyword), class (:person, :unit or :background), request bytes (positive integer), arrival, its container (a cgroup path where the host places, else a wrapper pid) and state (:waiting or :admitted); nothing else reads a description file. A file that does not parse is :unparsed — it orders no waiter, adds nothing outstanding beyond its cgroup's current memory, and the gate's status names it; one whose container is gone is :stale and is deleted; a cgroup whose population cannot be read counts as held. Entering admission returns :admitted after the start's description is written and admitted, returns :inside at once when the process is already in an allocation, and otherwise fails before admitting anything, naming why (the description could not be written, the lock could not be taken); a reading the host will not give waives only its own condition, as [admit-on-observed-headroom] says."
  {:about [admission/platform-admission] :evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})
