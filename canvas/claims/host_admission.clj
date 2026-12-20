(ns canvas.claims.host-admission
  "The claims the host-admission recut (ws-20261203-c4f31e, design seq 37) commits nido to: what
   a start holds is read off the kernel, one rule decides under one lock in class order, nested
   work runs on its allocation, waiting spends no wall clock, and a separate reading judges it.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.canvas.core.structure :refer [defrelation]]
            [canvas.vocab.launch]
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
            [canvas.platform.launch :as launch]
            [canvas.platform.process :as process]
            [canvas.session.briefing :as briefing]
            [canvas.session.lifecycle :as lifecycle]
            [canvas.session.misc :as misc]
            [canvas.session.postgres :as postgres]
            [canvas.session.provisioning :as provisioning]
            [canvas.session.service :as service]
            [canvas.strata :as strata]))

(Claim held-is-read-off-the-kernel
  "An admitted start runs as an allocation whose capacity is held exactly while the kernel says its work lives: on a host that places (Linux, systemd --user), while the allocation's cgroup holds a process, its wrapper being the cgroup's first process; on a host that places nothing (macOS), while its wrapper process lives. The only per-start record admission keeps is a description the start writes of itself, read as [one-description-parse] says; it means nothing once its cgroup or wrapper is gone, and any reader may delete it then; a Job's start, admitted before its Attempt's process runs, holds from its Attempt's record while the process that will start it lives, and from that process's start only while it or the Job's Enclosure lives, whatever the core that took it does; admission writes no end of a start and reads none, so a start whose top process is killed while a child outlives it is held until that child exits. Prior art: kubelet/cAdvisor (what runs is the cgroups that exist) and systemd's scope lifecycle (a scope ends when its cgroup empties)."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission admission/Lease] :kind "guarantee" :source "judged"})

(Claim one-decision-lock
  "Every admission decision is made under one host-wide file lock, from the readings and the live records at that moment, by the process the start is for — the one exception a `bb nido:test` run, which hands its children a gate of their own (`NIDO_ADMISSION_ROOT`, with a declared reading) so a test's stand-in starts neither wait behind nor hold up a real one; every start outside a test run decides under the host's lock: a waiting process deciding for itself, or the core's dispatcher deciding, without waiting, for the Jobs it dispatches [whole-request-admission], keeping one it cannot admit Starved; no other daemon takes part. Prior art: make's jobserver, where cooperating processes share an OS object instead of a scheduler process. Kept from ws-20261127-83859e; the core's part is the factory design's (ws-20261205-0d3cbd), settled after this recut, whose core sequences the Jobs it runs."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission admission/try-admit!] :kind "guarantee" :source "judged"})

(Claim admit-on-observed-headroom
  "A start of kind k is admitted when memory pressure is at or below its threshold (Linux PSI memory some avg10; macOS memorystatus level) and MemAvailable, less the sum over admitted live allocations of their request less their cgroup's memory.current (never below zero; on macOS the wrapper tree's resident memory), covers k's request plus a declared headroom. A reading the host will not give waives only its own condition and the status says so. Prior art: kube-scheduler's requests-fit with kubelet's MemoryPressure condition stopping placement, PSI as systemd-oomd reads it. Deviation: Kubernetes fits requests against allocatable alone; nido subtracts observed headroom too, because sessions, the desktop and the kernel are under no request and MemAvailable already counts them."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim request-is-the-kinds-peak
  "A kind's request is its entry in the checked-in cost table bench-memory writes; a kind with no entry requests its allocation's memory cap; no start is refused for want of a measurement, and there is no first-measurement mode. Prior art: Kubernetes LimitRange, which defaults a container's request from its limit."
  {:evidence "round" :owner admission/platform-admission :reads [admission/JobCost admission/valid-cost?] :kind "guarantee" :source "judged"})

(Claim order-is-class-then-arrival
  "Waiters are admitted strictly by class — :person (a person is waiting on it now), then :unit (a workstream's unit needs it), then :background (sweeps, analyses, trigger fires) — then by arrival, and none is admitted while one ahead of it waits, so a large start is not starved by starts after it; a start nested in a live allocation — one made from inside a process that allocation's lease holds or contains, or naming it as the lease it is nested in — whose parent holds its memory and waits on it, goes ahead of every start that is not, whatever either's class. The class is the one the launcher states, a verb a person runs in a terminal is :person, and a start that states none is :background. Prior art: Kubernetes PriorityClass and Slurm QOS, both set by the submitter; Slurm job steps, which run inside an allocation already granted rather than queue behind new jobs. Deviation: no backfill (Slurm), which needs run-time estimates nido does not have."
  {:evidence "round" :owner admission/platform-admission :reads [admission/Waiter admission/admit!] :kind "guarantee" :source "judged"})

(Claim order-is-class-then-arrival-core-stamps-class
  "The core stamps each turn's admission class from its committed state when it launches it: its dispatcher asks the machine's gate for each Job's start in the class the Job's stream's committed state gives it — a Job opened from inside another, its owner's; a conductor's hearing a person's input, or a Job the operator owns, :person; a workstream's Job, :unit; a UnitOfWork's, a loop's or a Session's, :background."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer buffer/start] :kind "guarantee" :source "judged"})

(Claim order-is-class-then-arrival-queues-show-the-order
  "The queues list the waiting Jobs, and number their positions, in the order the dispatcher asks the machine's gate for them — nested first, then by admission class, then by arrival — each with its class, so what the dashboard and nido:queues:show call next is what is asked next."
  {:evidence "round" :owner buffer/queues :reads [buffer/queues] :kind "guarantee" :source "judged"})

(Claim order-is-class-then-arrival-own-places-never-block
  "A place in line a dispatcher keeps for a Job it holds Starved never holds back a Job of its own that the gate's order puts ahead of it: the dispatcher states each Job's place in line as its arrival — its opening, or the place of the Job before it on its UnitOfWork where an operator ask cancelled that one before it was ever admitted — and asks for its own Jobs in the gate's order — nested first, then class, then arrival, then the key it asks under — so a Job of its own refused only because another of its own waited is admitted once everything it requests fits, and no exception to the order is made for any caller."
  {:evidence "round" :owner admission/try-admit! :reads [admission/try-admit!] :kind "guarantee" :source "judged"})

(Claim nested-work-runs-on-its-allocation
  "A helper process started inside an allocation (on Linux, one whose cgroup is inside an allocation's; elsewhere, one that inherits its wrapper's marker) — a bounded call, or any process of the allocation's tree that is no Job, such as a test JVM or a browser an agent starts — is never admitted again and is never placed: it runs in its allocation, on that allocation's request and under that allocation's memory cap where it has one — an allocation of Job work (a Job's Attempt, an admitted verb, a wrapper started outside any Session) is a :job Enclosure's and always capped, while a Session's chat, which is Session work and never a Job, is an allocation held where it runs in its Session's chat Enclosure and uncapped as that Enclosure is [session-enclosure], so work a chat starts that needs a cap is a Job of its own, capped where it is admitted; a Job opened from inside an allocation — a judge or a fukan check among them — is no helper: its Attempt is admitted by the core's dispatcher as an allocation of its own and runs in an Enclosure of its own, nested in its parent's lease when a Job owns it (a Job's Attempt opening another), so it is asked for first; one a verb's own process opens is admitted as any Job is, its opener awaiting it while holding its own allocation. Prior art: Slurm job steps running inside their allocation, and the Kubernetes pod. Deviation: helpers do not queue inside their allocation; its cap bounds them. Deviation: the recut nested a Job a verb opens in that verb's allocation; the factory's dispatcher admits Jobs on what the core holds, which names no verb's allocation, so such a Job is not nested and can wait behind other waiters while its opener holds its lease."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission admission/allocation] :kind "guarantee" :source "judged"})

(Claim admission-at-process-entry
  "A start waits for admission only where a process begins outside any allocation, before it does anything: a launched command waits inside its own wrapper, and a nido verb bb.edn declares neither light nor :self, run outside any allocation, enters admission as its process starts, before its first lock, as a :self verb does once it knows it brings something up; a :self verb's stop, destroy or probe takes no lease before it frees its own, except where the Session's departure restarts a runtime others are still on, and a start it makes afterwards (bringing the test cluster up to drop a test database) waits on a lease of its own, taken once its own locks are left and before the locks that start needs; a long-lived light process (the dashboard, the TUI, an on-demand front) that starts a session's services in its own process takes that start's lease before the start's first lock instead, since it has no entry of its own to wait at; no start a process makes in itself waits under a lock — one nothing covers there is refused, naming why — so nothing unwinds to wait; a Job it opens (a fukan reading among them) is no such start: it is admitted by the core's dispatcher as an allocation of its own [nested-work-runs-on-its-allocation], and its opener awaits it as it awaits any Job. Deviation: the recut's design launched those in-process starts as wrapped verbs; they keep running in the light process, leased before their locks."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission admission/enter! admission/enter-verb! admission/wrap-command admission/with-lease admission/under-lock] :kind "guarantee" :source "judged"})

(Claim waiting-spends-no-wall-clock
  "A start's wrapper makes its admission visible the moment it happens, so a deadline armed over an admitted start can count from its admission. Prior art: a batch job's time limit runs from its start, not its submission (Slurm --time)."
  {:evidence "round" :owner admission/platform-admission :reads [admission/wrap-command admission/with-lease] :kind "guarantee" :source "judged"})

(Claim waiting-spends-no-wall-clock-turn
  "Every deadline the core arms over a turn's start counts from after its admission — from the Attempt it admits, which is recorded and launched only once its admission is held — so a start held in the queue longer than its deadline still runs its full deadline once admitted, and while it waits the core reads its run as waiting for memory (:waiting-memory), not working: a Job whose admission the machine's gate no longer covers before its Attempt is recorded gives that admission back and waits Starved, its budget counting none of the wait."
  {:evidence "round" :owner turn/core-turn :reads [turn/core-turn] :kind "guarantee" :source "judged"})

(Claim waiting-spends-no-wall-clock-agent
  "The budget launch! arms over an agent call counts from the call's admission, so a call held in the queue longer than its budget still runs its full budget once admitted."
  {:evidence "round" :owner agent/launch! :reads [agent/launch!] :kind "guarantee" :source "judged"})

(Claim waiting-spends-no-wall-clock-fukan
  "The deadline a fukan check arms counts from the check's admission, so a check held in the queue longer than its deadline still runs its full deadline once admitted."
  {:evidence "round" :owner check/check :reads [check/check] :kind "guarantee" :source "judged"})

(Claim core-keeps-no-admission-state
  "The core keeps no record of the machine's gate of its own: its dispatcher asks the gate for each Job it dispatches as one more start, under a key naming its clutch's home and the Job's stream, Job and admission, stamped with the Job's class, and keeps the leases it took only in memory; what its committed state records is each Job's own JobState — admitted, Starved, given back — which its clocks count. Stopping, killing or restarting the core therefore changes no decision of the gate and rebuilds nothing from a record: a core that starts again reads its leases back off the gate by their keys, a start stays admitted or held exactly as its Enclosure's cgroup (on macOS, its process tree) says [held-is-read-off-the-kernel], and a Job whose lease the gate no longer holds before its Attempt is recorded asks the gate again, never starting unadmitted [bypass-is-closed]. Deviation: the recut had the core take no part in admission, launching every turn through the admission wrapper; the factory design (ws-20261205-0d3cbd) admits each Job on all of its Requests at once [whole-request-admission], so the core's dispatcher is the gate's caller for the Jobs it dispatches."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer] :kind "guarantee" :source "judged"})

(Claim never-kills-to-make-room
  "Admission never stops, signals or throttles running work to free memory or make room for another start: the only work it ends is an allocation's own helper processes once they exceed that allocation's declared memory cap, where no kernel enforces the cap (the darwin watchdog) — the hard limit the cap declares, never a choice among running work under pressure. Prior art followed: systemd resource control's hard limits. Prior art declined: systemd-oomd's kill under pressure, which turns overload into lost and retried work."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim never-kills-to-make-room-stops-for-own-reasons
  "Nothing in nido stops running work to free memory or make room: work nido starts is stopped only for nido's own reasons — its deadline, the core cancelling a turn or ending a run at rest at its final answer, an idle or reset chat closing its agent, a design explorer being closed, the ACP client's close, a person's Ctrl-C — or by the kernel at a declared limit (an allocation's memory cap, the jobs slice's ceiling); the core taking a turn back after a restart ends nothing, and from phase 2 on a deadline or the core's ending of a start ends its whole cgroup (on macOS, its wrapper's process tree)."
  {:evidence "round" :owner process/platform-process :reads [process/stop-process! process/stop-process-group!] :kind "guarantee" :source "judged"})

(Claim bypass-is-closed
  "No start of a kind the intent names (agent turns, unit and session provisions, on-demand JVMs, review and design runs, fukan checks, tests) begins around the gate: every operation that starts a process of such a kind is a declared launcher, reached only through platform-admission's wrap or enter or from inside an allocation [nested-work-runs-on-its-allocation]; every nido verb enters admission at its process's start unless bb.edn declares it light or :self — a :self verb enters admission itself before it starts anything of such a kind — and a light verb — nido's long-running services (the core, the intake host, the dashboard, the TUI) among them, which are not admitted themselves — reaches a declared launcher only through platform-admission, so each chat agent or explorer a service starts queues on its own. Prior art: the kubelet as the one way work reaches a cgroup on a node; a fail-closed default for what nobody classified."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission admission/wrap-command admission/admit!] :kind "guarantee" :source "judged"})

(Claim deadline-ends-the-whole-pg-start
  "A pg_ctl start run-in-enclosure! ends at its deadline is ended through its Enclosure's own end, never by its wrapper alone, so pg_ctl and every process in its tree — the postmaster it forked among them — end with it; where the driver cannot confirm that end, the tree read before it is killed directly and the driver asked again until it confirms, and until then the end is reported unconfirmed in its error. A process that deliberately leaves the tree, its group and its Enclosure's markers is outside this guarantee: pg_ctl starts none."
  {:evidence "round" :owner postgres/run-in-enclosure! :reads [postgres/run-in-enclosure!] :kind "guarantee" :source "judged"})

(Claim bypass-is-closed-undeclared-launch-refused
  "Every operation that reaches platform-launch's process-starting primitive is declared either a launcher or a tool call (git, jj, systemctl and the like), so a new launch path fails the landing until it is declared: the seam's every entry — a public function of it reaching the primitive through its private ones — is declared one or the other by its SpawnSeam, and any other operation reaches the primitive only through an entry, which classifies it, since starting a process anywhere else is refused [one-spawn-seam]."
  {:evidence "law" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "computed"})

(defrelation :host-admission-undeclared-launch-breached
  "The claim `?c`, bypass-is-closed-undeclared-launch-refused, and something breaks it: a spawn
   seam's entry its seam declares neither a launcher nor a tool call — what the SpawnSeam law
   :launch/entry-undeclared finds, read again here so a rule answers the claim."
  [?c]
  [(identity ?c "canvas.claims.host-admission/bypass-is-closed-undeclared-launch-refused")
   (spawn-entry-undeclared ?_f)])

(defrelation :host-admission-undeclared-launch-fails
  "bypass-is-closed-undeclared-launch-refused fails: a spawn seam's entry is undeclared."
  (:sub :fabric-computed-fails)
  [?c ?c]
  [(host-admission-undeclared-launch-breached ?c)])

(defrelation :host-admission-undeclared-launch-holds
  "bypass-is-closed-undeclared-launch-refused holds: every spawn seam's entry is declared."
  (:sub :fabric-computed-holds)
  [?c ?c]
  [(identity ?c "canvas.claims.host-admission/bypass-is-closed-undeclared-launch-refused")
   (not (host-admission-undeclared-launch-breached ?c))])

(Claim bypass-is-closed-unadmitted-reading
  "The throughput reading counts as unadmitted every process outside an allocation in the jobs slice, and every process of a named kind one of nido's long-running services starts outside an allocation — one whose command is a form a declared launcher starts; the services' own processes, their tool calls and the light verbs they run are not counted."
  {:evidence "round" :owner admission/platform-admission :reads [admission/admissions admission/census! admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim throughput-is-a-separate-reading
  "bb nido:throughput :day <d> reports, per kind and class, allocations admitted, ended, killed by the kernel, and of :unknown outcome; wait and run time p50/p95; mean allocations live (L), throughput (λ) and run time (W), so L = λW can be checked; and the day's PSI memory and CPU. It reads metrology's unit records and admission's append-only log; a missing line is :unknown, never an error. Prior art: Little's law for the knee, Gregg's USE method (utilisation, saturation, errors)."
  {:evidence "round" :owner throughput/day :reads [throughput/day] :kind "guarantee" :source "judged"})

(Claim throughput-is-a-separate-reading-read-by-nothing
  "Nothing that admits, orders or ends work reads the throughput reading."
  {:evidence "round" :owner throughput/metrology-throughput :reads [throughput/day throughput/metrology-throughput] :kind "guarantee" :source "judged"})

(Claim one-description-parse
  "A start's description is parsed in one place, platform-admission's reading of the descriptions, into one trusted shape: kind (keyword), class (:person, :unit or :background), request bytes (positive integer), arrival, its container (a cgroup path where the host places, an Enclosure, else a wrapper pid), named once its work runs there, and state (:waiting or :admitted); nothing else reads a description file. A start whose container already exists names it from its first description, waiting or admitted — a wrapper's own process, the process of a verb entering admission; one whose work runs nowhere yet — a start a light process leases before its first lock, a Job admitted before its Attempt is recorded — names none and is held by the process that took it; a Job's, from its Attempt's record on, as [held-is-read-off-the-kernel] says. Deviation: the recut's every description names its container; the factory's dispatcher admits a Job before its Attempt, and so its Enclosure, exists. A file that does not parse is :unparsed — it orders no waiter, adds nothing outstanding beyond its cgroup's current memory, and the gate's status names it; one whose container is gone is :stale and is deleted; a cgroup whose population cannot be read counts as held. Entering admission returns :admitted after the start's description is written and admitted, returns :inside at once when the process is already in an allocation, and otherwise fails before admitting anything, naming why (the description could not be written, the lock could not be taken); a reading the host will not give waives only its own condition, as [admit-on-observed-headroom] says."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})
