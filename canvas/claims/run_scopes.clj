(ns canvas.claims.run-scopes
  "The claims the resource-crash-dive design (ws-20261125-16863c) commits nido to: each run the
   core starts on Linux is capped in a scope of its own, a run the host refused resources to is
   :resource-exhausted and a conductor refused so backs off rather than stopping, and the project
   code nido runs never inherits a caller's shell-startup file. Restated by the factory design
   (ws-20261205-0d3cbd) over Attempts and the Enclosure's drivers; it retires a run's owner read
   back from its scope's name and a detached service outliving its run's cancel.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.buffer :as buffer]
            [canvas.core.domain :as domain]
            [canvas.core.executor-claude :as executor-claude]
            [canvas.core.turn :as turn]
            [canvas.platform.process :as process]
            [canvas.platform.enclosure :as enclosure]
            [canvas.platform.launch :as launch]
            [canvas.session.provisioning :as provisioning]
            [canvas.session.service :as service]
            [canvas.session.support :as support]))

(Claim a-run-in-a-scope-of-its-own
  "Each Attempt core-turn executes starts in a :job Enclosure of its own, and no two Attempts share one."
  {:evidence "test" :owner turn/core-turn :reads [turn/core-turn] :kind "guarantee" :source "judged"})

(Claim a-run-in-a-scope-of-its-own-systemd-scope
  "Where the systemd driver encloses, a :job Enclosure is a transient systemd user slice, each process started in it runs in a scope of its own there whose TasksMax is the Enclosure's task cap — 8000 unless its maker gives another — and what runs in it counts against that, not against nido-core.service."
  {:evidence "test" :owner enclosure/enclosure-systemd :reads [enclosure/enclosure-systemd] :kind "guarantee" :source "judged"})

(Claim no-manager-no-scope
  "The systemd driver encloses only on Linux, and only in a process where a probe scope running `true` has exited 0 within 10s; in any other, including where systemd-run is not on PATH, no Enclosure that process makes is kernel-enforced but one whose maker names the container driver, which the probe says nothing of [container-is-opt-in]. A process probes at most once, when it first needs a driver, and keeps the choice; an Enclosure made before its Launcher is loaded, when nothing can be probed, is made without kernel enforcement, with that same exception."
  {:evidence "test" :owner enclosure/enclosure-systemd :reads [enclosure/enclosure-systemd] :kind "guarantee" :source "judged"})

(Claim no-manager-no-scope-darwin-watchdog
  "On macOS the darwin driver encloses with :watchdog enforcement [darwin-is-honest]."
  {:evidence "test" :owner enclosure/enclosure-darwin :reads [enclosure/enclosure-darwin] :kind "guarantee" :source "judged"})

(Claim no-manager-no-scope-driver-logged
  "The driver choice a process's probe settles is logged in exactly one line naming the driver it encloses with, when it is made: at the first Enclosure the process makes or the first listing of the live ones once its Launcher is loaded. A process that never probes logs none."
  {:evidence "test" :owner enclosure/enclosure-systemd :reads [enclosure/enclosure-systemd] :kind "guarantee" :source "judged"})

(Claim a-runs-handle-is-unchanged
  "core-turn starts, watches and ends every Attempt it executes through platform-launch."
  {:evidence "test" :owner turn/core-turn :reads [turn/core-turn] :kind "guarantee" :source "judged"})

(Claim a-runs-handle-is-unchanged-systemd-wrapper
  "Under the systemd driver, platform-launch's wrapper forks the Attempt's process, waits for it, keeps its scope's pids.events max count in the Attempt's kept record, and exits with the process's exit status."
  {:evidence "test" :owner launch/platform-launch :reads [launch/start-attempt! launch/kept-record] :kind "guarantee" :source "judged"})

(Claim a-refused-run-is-resource-exhausted
  "An Attempt the core executes that ended failed, whether it was watched to its end, ended by the reaper or the host refused to start it, is reported as :failed {:reason :resource-exhausted}, with its original detail under :was, when any of three kinds of evidence, each read over the Attempt's whole life from just before its launch to its end, shows the host refused it: (a) its text matches the refusal signature (EAGAIN, Resource temporarily unavailable, errno 11, thread limit, pthread_create, unable to create native thread, fork: retry, Cannot fork), its text being its stderr, anywhere in it, or, for a start the host refused, the refusal's message; (b) its own Enclosure refused it a fork, as the launcher's wrapper keeps in its kept record (a start the host refused has no Enclosure sample); (c) the forks refused at the core's cgroup and at each of its ancestors rose between a count taken just before its launch, kept with its record, and a count taken at its end, when its watch saw it end; an Attempt whose start the host refused, or that ended while no core held it, has no such count, so (c) does not apply to it. Each refusal in that count is counted once, at the level whose limit refused it: where the kernel has pids.events.local, pids.events is hierarchical, so the local count is read at each level; without it, pids.events. A refusal at a sibling's own cap (another Attempt's Enclosure) is not in it. Where there is no cgroup v2 (macOS), only (a) applies. A run that failed with none of this evidence keeps its reason. Bun's abort at start (`panic(main thread): abort() called`) carries no refusal text, so it is :resource-exhausted only when (b) or (c) shows a refusal; on macOS it stays an ordinary failure. The person decided on 2026-11-25, answering round 1 of design-loop-12430750, that a run is reclassified only on evidence the host refused it: a startup abort with no such evidence stays an ordinary failure. An Attempt that completed, asked or was cancelled is never reclassified."
  {:evidence "test" :owner turn/classify-exhaustion :reads [turn/classify-exhaustion] :kind "guarantee" :source "judged"})

(Claim a-refused-start-is-an-outcome
  "When platform-launch answers :host-refused to an Attempt's start, core-turn immediately makes that the Attempt's outcome: :failed {:reason :launch-failed} carrying the refusal's message, which classify-exhaustion classifies [a-refused-run-is-resource-exhausted], so a fork the host refused (error=11, Resource temporarily unavailable) is reported :resource-exhausted and the Job does not stay :running on it."
  {:evidence "test" :owner turn/core-turn :reads [turn/core-turn turn/classify-exhaustion] :kind "guarantee" :source "judged"})

(Claim an-exhausted-conductor-backs-off
  "An Attempt of a conductor's Dispose Job that ends :resource-exhausted does not end that Job, which waits for a later Attempt at the first wake after the backoff. Such an Attempt puts its heard items back in the inbox and does not count toward :conductor-failures, so it never raises the stop ask. It increments :conductor-exhaustions and sets :conductor-retry-at to the detail's :at plus a backoff of 30s, doubling with each consecutive exhaustion and capped at 15m. A Dispose Attempt that succeeds or asks, or an answered stop ask, clears all three counters."
  {:evidence "test" :owner domain/core-domain :reads [domain/evolve domain/exhausted? domain/exhaustion-backoff-ms] :kind "guarantee" :source "judged"})

(Claim nothing-wakes-a-backing-off-conductor
  "While the time is before a workstream's :conductor-retry-at, no wake is issued for it, not even for a person's input. While any backoff is pending, the rules thread waits on its queue no longer than one millisecond past the earliest retry time, so that backoff has ended when it looks, then decides the wakes again over the states it holds."
  {:evidence "test" :owner buffer/core-buffer :reads [buffer/core-buffer buffer/wakes buffer/next-retry-in] :kind "guarantee" :source "judged"})

(Claim an-exhausted-unit-turn-goes-to-its-conductor
  "A UnitOfWork's Job (a seat's) whose Attempt ends :resource-exhausted is handled like any failed Job of it. The conductor hears that Job ended failed, and the :resource-exhausted detail stays on its Attempt. No backoff applies, and no rule starts it again."
  {:evidence "round" :owner domain/core-domain :reads [domain/evolve domain/core-domain] :kind "guarantee" :source "judged"})

(Claim project-shells-run-without-a-callers-startup-file
  "project-shell-env is the calling process's environment, carrying the clutch that process acts for, minus BASH_ENV and ENV, with the variables the call site sets for that command on top, so a BASH_ENV or ENV in a shell run under it is one those variables set, never one inherited from the caller."
  {:evidence "test" :owner process/project-shell-env :reads [process/project-shell-env] :kind "guarantee" :source "judged"})

(Claim project-shells-run-without-a-callers-startup-file-every-project-shell-uses-it
  "project-shell-env is the environment a project command (nido:run), a :process service and a :shell setup step each run `bash -lc` under."
  {:evidence "test" :owner process/platform-process :reads [process/project-shell-env process/platform-process] :kind "guarantee" :source "judged"})

(Claim a-seats-agent-keeps-its-projects-env
  "nido does not clear BASH_ENV or ENV for a seat's agent: no setting nido composes, no executor :env entry and no launch step sets or removes either, so the project's .claude/settings.json env stays among the seat's agent's settings sources unchanged (in a brian seat it includes BASH_ENV=env.sh). How the claude CLI applies those settings to its tool shells is not nido's and is not claimed here (see :open)."
  {:evidence "round" :owner executor-claude/executor-claude :reads [executor-claude/executor-claude] :kind "guarantee" :source "judged"})
