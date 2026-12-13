(ns canvas.claims.admission
  "The claims the memory-admission design (ws-20261127-83859e, design seq 114) commits nido to:
   memory-heavy starts — agent runs, session bring-ups, fukan readings — are admitted through one
   host-wide gate in Platform, against measured costs, and never kill what already runs.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.view.machine :as machine-view]
            [canvas.core.turn :as turn]
            [canvas.design.check :as check]
            [canvas.design.explorer :as explorer]
            [canvas.platform.admission :as admission]
            [canvas.platform.host :as host]
            [canvas.session.chat :as chat]
            [canvas.session.fleet :as fleet]
            [canvas.session.lifecycle :as lifecycle]
            [canvas.session.misc :as misc]
            [canvas.session.postgres :as postgres]
            [canvas.strata :as strata]))



(Claim admission-demonstrated
  "The change lands with tests that drive the gate with stubbed readings — a start held while MemAvailable less outstanding amounts is below its cost and admitted once enough is released, and a start held while pressure is above the threshold and admitted once it falls back, no running process signalled — and with the on-host record docs/records/2026-11-28-admission-on-host.*: two fukan checks, the second waiting until the first ended, with no OOM kill. That record's shortage was simulated, by raising the gate's headroom to 44.6 GiB for its two processes, and it is no evidence about swap growth, because swap was already full when it ran."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim admission-is-host-wide
  "Every start of an admitted kind — an agent run [agent-launches-take-leases], a start of a session's services or JVM or a fukan reading [fukan-and-bringup-take-leases] — takes a lease and is admitted against one host-wide set of leases; a caller's own bound in front of the gate may only hold a start back longer, never admit one the gate has not."
  {:evidence "round" :owner admission/platform-admission :reads [admission/admit! admission/wrap-command admission/Lease] :kind "guarantee" :source "judged"})

(Claim admission-is-host-wide-preview-exempt
  "session-preview's dashboard process is the one heavy start declared outside the admission gate: it takes no lease."
  {:evidence "round" :owner chat/session-preview :reads [chat/session-preview chat/refresh!] :kind "guarantee" :source "judged"})

(Claim admit-only-when-it-fits
  "Where MemAvailable can be read, a start of kind k is admitted only when MemAvailable, less every live lease's outstanding amount, covers k's cost plus a declared headroom — whether or not pressure can be read; a lease's outstanding amount is its cost less the resident memory of the processes it covers, each process counted only for the innermost live lease covering it, and less the costs of starts nested in it [nested-starts-draw-on-their-lease], never below zero; a lease ends when its holder's process ends."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim agent-launches-take-leases
  "Every agent session nido starts or reopens — claude, codex or an ACP adapter, whether nido spawns the process, execs into it, or hands its command to a person's terminal tab, the cost bench's agent sample among them — runs inside a command launched through wrap-command with the agent-run kind, admitted as [admit-only-when-it-fits] says while the kind has a measured cost and as [first-cost-on-idle-machine] says while it has none. A claude or codex invocation that runs no agent session, such as a version probe or an agent listing, is not an agent run and takes no lease."
  {:evidence "round" :reads [admission/platform-admission turn/core-turn] :kind "guarantee" :source "judged"})

(Claim costs-are-measured
  "Each admitted job kind's cost is one JobCost entry of a single checked-in cost table, and every entry carries the bench measurement it came from; a kind without a measured entry is never given a default — an ordinary start of it is refused, naming the bench verb that measures it, and its first cost comes only from that bench [first-cost-on-idle-machine]."
  {:evidence "round" :owner admission/platform-admission :reads [admission/JobCost admission/admit! admission/refusal-message] :kind "guarantee" :source "judged"})

(Claim first-cost-on-idle-machine
  "A start of a kind with no measured cost is admitted only as the cost bench's sample of that kind, and only when the machine is idle: no live lease, no waiter ahead of it, pressure not above the threshold and MemAvailable covering the headroom (an unreadable reading waiving its own condition [unreadable-admits-and-says-so]). Its lease carries no cost and reserves nothing; while it holds, nothing is admitted except starts nested in it."
  {:evidence "round" :owner admission/platform-admission :reads [admission/with-first-measurement admission/admit! admission/Lease] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases
  "Every fukan process design-check starts runs under a lease of its kind held for the process's duration and does not start before admission, admitted as [admit-only-when-it-fits] says while the kind has a measured cost and as [first-cost-on-idle-machine] says while it has none."
  {:evidence "round" :owner check/design-check :reads [check/check check/elements check/fukan-argv] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-explorer
  "Every fukan process design-explorer starts runs under a lease of its kind held for the process's duration and does not start before admission, admitted as [admit-only-when-it-fits] says while the kind has a measured cost and as [first-cost-on-idle-machine] says while it has none."
  {:evidence "round" :owner explorer/design-explorer :reads [explorer/start! explorer/design-explorer] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-lifecycle
  "Every start of a session's services or JVM a session-lifecycle verb makes, and an on-demand JVM's start on its first connection, runs under a session-start lease held for the start's duration and does not start before admission, admitted as [admit-only-when-it-fits] says while the kind has a measured cost and as [first-cost-on-idle-machine] says while it has none."
  {:evidence "round" :owner lifecycle/session-lifecycle :reads [lifecycle/up! lifecycle/restart! lifecycle/reset!] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-bench
  "Every fukan process and session sample the cost bench starts runs under a lease of its kind and does not start before admission, and a bench sample's measured peak covers only the job's own processes, never the admission wrapper it runs under."
  {:evidence "round" :owner misc/bench-memory :reads [misc/measure-costs! misc/run-all!] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-postgres
  "Every Postgres cluster start services-postgresql makes, whoever asks for it, runs under the session-start lease of the start covering it, or one with-start-admission takes, and does not start before admission."
  {:evidence "round" :owner postgres/services-postgresql :reads [postgres/pg-ctl-start! postgres/with-start-admission] :kind "guarantee" :source "judged"})

(Claim idle-sessions-offered-never-stopped
  "The dashboard's Machine page lists the gate's status and every session up and idle past a declared period, with its service scopes' current memory, as a candidate to stop."
  {:evidence "round" :owner machine-view/view-machine :reads [machine-view/model machine-view/gather] :kind "guarantee" :source "judged"})

(Claim idle-sessions-offered-never-stopped-never-stopped
  "A session-fleet stop candidate is only offered: nido never stops a session itself for being one."
  {:evidence "round" :owner fleet/session-fleet :reads [fleet/candidates fleet/candidate?] :kind "guarantee" :source "judged"})

(Claim nested-starts-draw-on-their-lease
  "A start made from inside a process a live lease holds or covers is nested in that lease: while it waits or holds, the enclosing lease's outstanding amount is reduced by the nested start's cost, and it waits ahead of every start that is not nested, whatever priority either was given."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim pressure-pauses-never-kills
  "While memory pressure (/proc/pressure/memory 'some' avg10) is above a declared threshold, nothing new is admitted; admission never stops, signals or throttles a running process to make room for memory — a stop its wrapper passes on to the job it runs is its caller's."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim runs-wait-inside-themselves
  "An agent run waits for admission inside its own launched process, after its directory, lock and pid exist, so the runner still launches every committed :running turn at once and take-back still reads an absent directory as never started; the run's deadline counts its wait, and a run that is waiting reads as waiting for memory, not as agent working."
  {:evidence "round" :owner turn/core-turn :reads [turn/start turn/core-turn] :kind "guarantee" :source "judged"})

(Claim unreadable-admits-and-says-so
  "A host reading the gate cannot take waives only its own condition: an unreadable MemAvailable never by itself holds a start back, nor does an unreadable pressure reading, while a reading that was taken still refuses as [admit-only-when-it-fits] and [pressure-pauses-never-kills] say; the status then says the gate is unmeasured, naming the readings it could not take."
  {:evidence "round" :owner admission/platform-admission :reads [admission/admit! admission/status admission/GateStatus] :kind "guarantee" :source "judged"})

(Claim waiters-in-order
  "Waiters are admitted strictly in one order: every start nested in a live lease before every start that is not [nested-starts-draw-on-their-lease], then by the caller's priority within each of those two groups, then by arrival; a waiter is never admitted while one ahead of it in that order still waits, so a large start is not starved by starts after it."
  {:evidence "round" :owner admission/platform-admission :reads [admission/platform-admission] :kind "guarantee" :source "judged"})
