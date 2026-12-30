(ns canvas.claims.run-scopes
  "The claims the resource-crash-dive design (ws-20261125-16863c) commits nido to: each run the
   core starts is capped in an Enclosure of its own, a run the host refused resources to is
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
            [canvas.session.support :as support]))

(Claim a-run-in-a-scope-of-its-own
  "Each Attempt core-turn executes starts in a :job Enclosure of its own, and no two Attempts share one."
  {:evidence "test" :owner turn/core-turn :reads [turn/core-turn] :kind "guarantee" :source "judged"})

(Claim a-runs-handle-is-unchanged
  "core-turn starts, watches and ends every Attempt it executes through platform-launch."
  {:evidence "test" :owner turn/core-turn :reads [turn/core-turn] :kind "guarantee" :source "judged"})

(Claim a-runs-handle-is-unchanged-wrapper
  "platform-launch's wrapper forks the Attempt's process, waits for it, keeps its Enclosure's pids.events max count, where the kernel shows one, in the Attempt's kept record, and exits with the process's exit status, or with 128 and the number of the signal that ended it."
  {:evidence "test" :owner launch/platform-launch :reads [launch/start-attempt! launch/kept-record] :kind "guarantee" :source "judged"})

(Claim a-refused-run-is-resource-exhausted
  "An Attempt the core executes that ended failed, whether it was watched to its end, ended by the reaper, or refused by the host or thrown at its start, is reported as :failed {:reason :resource-exhausted}, with its original detail under :was, when any of three kinds of evidence, each read over the Attempt's whole life from just before its launch to its end, shows the host refused it: (a) its text matches the refusal signature (EAGAIN, Resource temporarily unavailable, errno 11, thread limit, pthread_create, unable to create native thread, fork: retry, Cannot fork), its text being its stderr, anywhere in it, or, for a start the host refused or that threw, the refusal's or the exception's message; (b) its own Enclosure refused it a fork, as the launcher's wrapper keeps in its kept record (a start the host refused has no Enclosure sample); (c) the forks refused at the core's cgroup and at each of its ancestors its own process sees — in a container of nido's runtime that cgroup alone — rose between a count taken just before its launch, kept with its record, and a count taken at its end, when its watch saw it end; an Attempt whose start the host refused, that ended while no core held it, or that a later core took back and never saw running, has no such count, so (c) does not apply to it, and for one a later core took back while it ran, the count at its end reads that core's own cgroup in place of the first one's, so refusals may be missing from it. Each refusal in that count is counted once, at the level whose limit refused it: where the kernel has pids.events.local, pids.events is hierarchical, so the local count is read at each level; without it, pids.events. A refusal at a sibling's own cap (another Attempt's Enclosure) is not in it. A run that failed with none of this evidence keeps its reason, and so does one whose await threw once it was begun, or that a core started since held because its start was never answered for: what its run directory kept is not read for it. Bun's abort at start (`panic(main thread): abort() called`) carries no refusal text, so it is :resource-exhausted only when (b) or (c) shows a refusal. The person decided on 2026-11-25, answering round 1 of design-loop-12430750, that a run is reclassified only on evidence the host refused it: a startup abort with no such evidence stays an ordinary failure. An Attempt that completed, asked or was cancelled is never reclassified. A client Job's is its opener's to execute, and is classified only where the reaper ends it, its opener gone and it not taken back."
  {:evidence "test" :owner turn/classify-exhaustion :reads [turn/classify-exhaustion] :kind "guarantee" :source "judged"})

(Claim a-refused-start-is-an-outcome
  "When platform-launch answers :host-refused to an Attempt's start without :may-run, core-turn immediately makes that the Attempt's outcome: :failed {:reason :launch-failed} carrying the refusal's message, which classify-exhaustion classifies [a-refused-run-is-resource-exhausted], so a fork the host refused (error=11, Resource temporarily unavailable) is reported :resource-exhausted and the Job does not stay :running on it. Answered with :may-run, the same outcome waits [an-unanswered-start-holds-its-unit]."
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
  "project-shell-env is the environment a project command (nido:run) runs `bash -lc` under."
  {:evidence "test" :owner process/platform-process :reads [process/project-shell-env process/platform-process] :kind "guarantee" :source "judged"})

(Claim a-seats-agent-keeps-its-projects-env
  "nido does not clear BASH_ENV or ENV for a seat's agent: no setting nido composes, no executor :env entry and no launch step sets or removes either, so the project's .claude/settings.json env stays among the seat's agent's settings sources unchanged (in a brian seat it includes BASH_ENV=env.sh). How the claude CLI applies those settings to its tool shells is not nido's and is not claimed here (see :open)."
  {:evidence "round" :owner executor-claude/executor-claude :reads [executor-claude/executor-claude] :kind "guarantee" :source "judged"})
