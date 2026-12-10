(ns canvas.claims.run-scopes
  "The claims the resource-crash-dive design (ws-20261125-16863c) commits nido to: each run the
   core starts on Linux is capped in a scope of its own, a run the host refused resources to is
   :resource-exhausted and a conductor refused so backs off rather than stopping, and the project
   code nido runs never inherits a caller's shell-startup file. Restated by the factory design
   (ws-20261205-0d3cbd) over Attempts and the Enclosure's drivers; it retires a run's owner read
   back from its scope's name and a detached service outliving its run's cancel.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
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
  "Where the systemd driver encloses, each Attempt the core executes starts in a :job Enclosure of its own, a transient systemd user scope with TasksMax=run-tasks-max (8000), and no two Attempts share one. The Attempt's processes count against that scope, not against nido-core.service."
  {:about [enclosure/enclosure-systemd turn/core-turn] :evidence "test" :reads [enclosure/enclosure-systemd turn/core-turn] :kind "guarantee" :source "judged"})

(Claim no-manager-no-scope
  "The systemd driver encloses only on Linux, and only if at the launcher's start a probe scope running `true` exits 0 within 10s; otherwise, including when systemd-run is not on PATH, no Enclosure there is kernel-enforced, and on macOS the darwin driver encloses with :watchdog enforcement [darwin-is-honest]. The launcher logs one line at start naming the driver it encloses with."
  {:about [enclosure/enclosure-systemd enclosure/enclosure-darwin] :evidence "test" :reads [enclosure/enclosure-systemd enclosure/enclosure-darwin] :kind "guarantee" :source "judged"})

(Claim a-runs-handle-is-unchanged
  "An Attempt the core executes is started, watched and ended through platform-launch. Under the systemd driver the launcher's wrapper forks the Attempt's process, waits for it, keeps its scope's pids.events max count in the Attempt's kept record, and exits with the process's exit status."
  {:about [launch/platform-launch turn/core-turn] :evidence "test" :reads [launch/platform-launch turn/core-turn] :kind "guarantee" :source "judged"})

(Claim a-refused-run-is-resource-exhausted
  "An Attempt the core executes that ended failed, whether it was watched to its end, ended by the reaper or the host refused to start it, is reported as :failed {:reason :resource-exhausted}, with its original detail under :was, when any of three kinds of evidence, each read over the Attempt's whole life from just before its launch to its end, shows the host refused it: (a) its text matches the refusal signature (EAGAIN, Resource temporarily unavailable, errno 11, thread limit, pthread_create, unable to create native thread, fork: retry, Cannot fork), its text being its stderr, anywhere in it, or, for a start the host refused, the refusal's message; (b) its own Enclosure refused it a fork, as the launcher's wrapper keeps in its kept record (a start the host refused has no Enclosure sample); (c) the forks refused at the core's cgroup and at each of its ancestors rose between a count taken just before its launch, kept with its record, and a count taken at its end, when its start was refused or when its watch saw it end; an Attempt that ended while no core held it has no count at its end, so (c) does not apply to it. Each refusal in that count is counted once, at the level whose limit refused it: where the kernel has pids.events.local, pids.events is hierarchical, so the local count is read at each level; without it, pids.events. A refusal at a sibling's own cap (another Attempt's Enclosure) is not in it. Where there is no cgroup v2 (macOS), only (a) applies. A run that failed with none of this evidence keeps its reason. Bun's abort at start (`panic(main thread): abort() called`) carries no refusal text, so it is :resource-exhausted only when (b) or (c) shows a refusal; on macOS it stays an ordinary failure. The person decided on 2026-11-25, answering round 1 of design-loop-12430750, that a run is reclassified only on evidence the host refused it: a startup abort with no such evidence stays an ordinary failure. An Attempt that completed, asked or was cancelled is never reclassified."
  {:about [turn/classify-exhaustion] :evidence "test" :owner turn/classify-exhaustion :reads [turn/classify-exhaustion] :kind "guarantee" :source "judged"})

(Claim a-refused-start-is-an-outcome
  "An Attempt whose start platform-launch answers :host-refused immediately becomes that Attempt's outcome: :failed {:reason :launch-failed} carrying the refusal's message, which [a-refused-run-is-resource-exhausted] then classifies, so a fork the host refused (error=11, Resource temporarily unavailable) is reported :resource-exhausted. The Job does not stay :running on it."
  {:about [turn/core-turn turn/classify-exhaustion launch/start-attempt!] :evidence "test" :reads [turn/core-turn turn/classify-exhaustion launch/start-attempt!] :kind "guarantee" :source "judged"})

(Claim an-exhausted-conductor-backs-off
  "An Attempt of a conductor's Dispose Job that ends :resource-exhausted does not end that Job, which waits for a later Attempt at the first wake after the backoff. Such an Attempt puts its heard items back in the inbox and does not count toward :conductor-failures, so it never raises the stop ask. It increments :conductor-exhaustions and sets :conductor-retry-at to the detail's :at plus a backoff of 30s, doubling with each consecutive exhaustion and capped at 15m. A Dispose Attempt that succeeds or asks, or an answered stop ask, clears all three counters."
  {:about [domain/evolve domain/exhausted? domain/exhaustion-backoff-ms] :evidence "test" :reads [domain/evolve domain/exhausted? domain/exhaustion-backoff-ms] :kind "guarantee" :source "judged"})

(Claim nothing-wakes-a-backing-off-conductor
  "While the time is before a workstream's :conductor-retry-at, no wake is issued for it, not even for a person's input. While any backoff is pending, the rules thread waits on its queue no longer than until the earliest retry time, then decides the wakes again over the states it holds."
  {:about [buffer/core-buffer buffer/wakes buffer/next-retry-in] :evidence "test" :reads [buffer/core-buffer buffer/wakes buffer/next-retry-in] :kind "guarantee" :source "judged"})

(Claim an-exhausted-unit-turn-goes-to-its-conductor
  "A UnitOfWork's Job (a seat's) whose Attempt ends :resource-exhausted is handled like any failed Job of it. The conductor hears that Job ended failed, and the :resource-exhausted detail stays on its Attempt. No backoff applies, and no rule starts it again."
  {:about [domain/evolve] :evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim project-shells-run-without-a-callers-startup-file
  "A project command (nido:run), a :process service and a :shell setup step run as `bash -lc` with the calling process's environment minus BASH_ENV and ENV, plus the variables the call site sets for that command. A BASH_ENV or ENV in one of these shells is therefore one those variables set, never one inherited from the caller."
  {:about [process/platform-process support/run-command! service/start-service! provisioning/session-engine] :evidence "test" :reads [process/platform-process support/run-command! service/start-service! provisioning/session-engine] :kind "guarantee" :source "judged"})

(Claim a-seats-agent-keeps-its-projects-env
  "nido does not clear BASH_ENV or ENV for a seat's agent: no setting nido composes, no executor :env entry and no launch step sets or removes either, so the project's .claude/settings.json env stays among the seat's agent's settings sources unchanged (in a brian seat it includes BASH_ENV=env.sh). How the claude CLI applies those settings to its tool shells is not nido's and is not claimed here (see :open)."
  {:about [executor-claude/executor-claude] :evidence "round" :owner executor-claude/executor-claude :reads [executor-claude/executor-claude] :kind "guarantee" :source "judged"})
