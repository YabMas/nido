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

(Claim order-is-class-then-arrival-core-stamps-class
  "The core stamps each turn's admission class from its committed state when it launches it: its dispatcher asks the machine's gate for each Job's start in the class the Job's stream's committed state gives it — a Job opened from inside another, its owner's; a conductor's hearing a person's input, or a Job the operator owns, :person; a workstream's Job, :unit; a UnitOfWork's, a loop's or a Session's, :background."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer buffer/start] :kind "guarantee" :source "judged"})

(Claim order-is-class-then-arrival-own-places-never-block
  "A place in line a dispatcher keeps for a Job it holds Starved never holds back a Job of its own that the gate's order puts ahead of it: the dispatcher states each Job's place in line as its arrival — its opening, or the place of the Job before it on its UnitOfWork where an operator ask cancelled that one before it was ever admitted — and asks for its own Jobs in the gate's order — nested first, then class, then arrival, then the key it asks under — so a Job of its own refused only because another of its own waited is admitted once everything it requests fits, and no exception to the order is made for any caller. The merge lane alone is outside this: landings share that one lane, and Jobs waiting for it are admitted to it in the order they were opened, whatever their class."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer] :kind "guarantee" :source "judged"})

(Claim order-is-class-then-arrival-queues-show-the-order
  "The queues list the waiting Jobs, and number their positions, in the order the dispatcher goes through them — nested first, then by admission class, then by arrival — each with its class, and after all of those the Jobs it asks nothing for yet, a conductor's waiting out its backoff, a unit's whose unknowns have not settled and a unit's that decide refuses to admit in the state the queues are read from. A position is a place in that order, not a promise of being admitted next: a Job whose counted resource is full keeps its place while the dispatcher passes it over for a later one that fits."
  {:evidence "round" :owner buffer/queues :reads [buffer/queues] :kind "guarantee" :source "judged"})

(Claim waiting-spends-no-wall-clock-turn
  "Every deadline the core arms over a turn's start counts from after its admission — from the Attempt it admits, which is recorded and launched only once its admission is held — so a start held in the queue longer than its deadline still runs its full deadline once admitted, and while it waits the core reads its run as waiting for memory (:waiting-memory), not working: a Job whose admission the machine's gate no longer covers before its Attempt is recorded gives that admission back and waits Starved, its budget counting none of the wait. What the run itself is told of that deadline (NIDO_CORE_DEADLINE) is an estimate the core arms nothing on: reckoned just before the Attempt is recorded, it is never later than the deadline that ends the run, and it is reckoned anew at each start, so it counts no wait in the queue either."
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

(Claim never-kills-to-make-room-stops-for-own-reasons
  "Nothing in nido stops running work to free memory or make room for other work. What nido starts is ended only for a reason of its own — a deadline, a cancellation, its work being over, a close or a stop someone asked for, the core that ran it stopping — or at a declared memory limit, by the kernel or, where the kernel enforces none, by the watchdog holding that limit. Ending a start never ends a process in another's Enclosure: with it go the processes still running beneath it that are read as members of its own, and what that leaves in the Enclosure of a Job the core holds goes when the core ends that Enclosure whole, once the Job is over [reap-converges]. What a bounded call's deadline ends is the launcher's guarantee, not this one's [bounded-call-in-caller-enclosure]."
  {:evidence "round" :owner process/platform-process :reads [process/stop-process! process/stop-process-group!] :kind "guarantee" :source "judged"})

(Claim deadline-ends-the-whole-pg-start
  "A pg_ctl start run-in-enclosure! ends at its deadline is ended through its Enclosure's own end, never by its wrapper alone, so pg_ctl and every process in its tree — the postmaster it forked among them — end with it; where the driver cannot confirm that end, the tree read before it is killed directly and the driver asked again until it confirms, and until then the end is reported unconfirmed in its error. A process that deliberately leaves the tree, its group and its Enclosure's markers is outside this guarantee: pg_ctl starts none."
  {:evidence "round" :owner postgres/run-in-enclosure! :reads [postgres/run-in-enclosure!] :kind "guarantee" :source "judged"})

(Claim bypass-is-closed-undeclared-launch-refused
  "Every operation that reaches platform-launch's process-starting primitive is declared either a launcher or a tool call (git, jj, systemctl and the like), so a new launch path fails the landing until it is declared: the seam's every entry — a public function of it reaching the primitive through its private ones, by a call or by a value it reads — is declared one or the other by its SpawnSeam; no method of the seam, by a function its body calls or only names, and no form of it outside its functions reaches the primitive but through an entry; and any other operation reaches the primitive only through an entry, which classifies it, since starting a process anywhere else is refused [one-spawn-seam], and so is naming there a private function of the seam: a law refuses the function or method that does, and a test the var named anywhere in another namespace's source, save those of the seam's that start nothing."
  {:evidence "law" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "computed"})

(defrelation :host-admission-undeclared-launch-breached
  "The claim `?c`, bypass-is-closed-undeclared-launch-refused, and something breaks it: a spawn
   seam's entry its seam declares neither a launcher nor a tool call, a form or a method of the
   seam's that reaches the spawn through no entry, or a function or method outside the seam that calls
   a private function of it that does — what the SpawnSeam laws :launch/entry-undeclared,
   :launch/spawn-held-by-form and :launch/spawn-past-entries find, read again here so a rule answers
   the claim."
  [?c]
  [(identity ?c "canvas.claims.host-admission/bypass-is-closed-undeclared-launch-refused")
   (spawn-entry-undeclared ?_f)]
  [(identity ?c "canvas.claims.host-admission/bypass-is-closed-undeclared-launch-refused")
   (spawn-held-by-form ?_ns ?_what)]
  [(identity ?c "canvas.claims.host-admission/bypass-is-closed-undeclared-launch-refused")
   (spawn-past-entries ?_ns ?_what)])

(defrelation :host-admission-undeclared-launch-fails
  "bypass-is-closed-undeclared-launch-refused fails: a spawn seam's entry is undeclared, or a
   form or a method of the seam's, or one outside it, reaches the spawn through no entry."
  (:sub :fabric-computed-fails)
  [?c ?c]
  [(host-admission-undeclared-launch-breached ?c)])

(defrelation :host-admission-undeclared-launch-holds
  "bypass-is-closed-undeclared-launch-refused holds: every spawn seam's entry is declared, and
   no form or method of the seam's, or outside it, reaches the spawn but through an entry."
  (:sub :fabric-computed-holds)
  [?c ?c]
  [(identity ?c "canvas.claims.host-admission/bypass-is-closed-undeclared-launch-refused")
   (not (host-admission-undeclared-launch-breached ?c))])

(Claim throughput-is-a-separate-reading
  "bb nido:throughput :day <d> reports, per kind and class, allocations admitted, ended, killed by the kernel, and of :unknown outcome; wait and run time p50/p95; mean allocations live (L), throughput (λ) and run time (W), so L = λW can be checked; and the day's PSI memory and CPU. It reads metrology's unit records and admission's append-only log; a missing line is :unknown, never an error. Prior art: Little's law for the knee, Gregg's USE method (utilisation, saturation, errors)."
  {:evidence "round" :owner throughput/day :reads [throughput/day] :kind "guarantee" :source "judged"})

(Claim throughput-is-a-separate-reading-read-by-nothing
  "Nothing that admits, orders or ends work reads the throughput reading."
  {:evidence "round" :owner throughput/metrology-throughput :reads [throughput/day throughput/metrology-throughput] :kind "guarantee" :source "judged"})

