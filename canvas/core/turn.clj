(ns canvas.core.turn
  "Self-spec: `nido.core.turn`, a module of the target coordination core (the
   nido-archetecture-review design). Its claims are in canvas.claims.core-target."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.process :as process]
            [fukan.common.typing.malli]))

(Module core-turn
  "The Turn: one bounded stretch of agent work, run for a unit of work
   in that unit's project (or, for the conductor's own reasoning, for its workstream), and
   the executor port. An adapter may also hold a live session open for a
   resident conductor — open, send, stream back, close — and one that cannot gives
   the same meaning as one turn per message, resumed.

   HIDES which provider runs a turn. An executor runs a turn from instructions and context
   and returns exactly one outcome — completed, asked (a pending call carrying nido's ask),
   failed or cancelled — cancels a running turn, resumes an asked turn with a
   resolution, and takes back a turn by the handle recorded when it started (a turn
   outlives the daemon that started it). A spec that names no executor runs on the
   default the runner was started with. The port is where an executor's output is parsed: output
   that is not one of the four outcomes is the outcome failed.

   Every run waits for memory inside its own launched process, under an agent-run lease from
   platform-admission, after its directory, lock and pid exist — so every committed :running turn
   is still launched at once and take-back still reads an absent directory as never started. The
   run's deadline counts the wait, and the runner tells the core when a run starts and stops
   waiting (:record-waiting), so the core reads it as waiting for memory, not as working."
  (Operation parse-outcome
    "An executor's report as one of the four outcomes; anything else is failed."
    {:signature [:=> [:catn [:report :any]] :map]})
  (Operation stderr-tail
    "The last a run wrote to its stderr, or nothing: kept on a turn whose run ended without an
     outcome, as the only word on why an agent that crashed died."
    {:signature [:=> [:catn [:run-dir :string]] [:maybe :string]]})
  (Operation turn-dir
    "The directory of a turn under the runs root — a workstream's or a trigger run's, named by its
     stream's key."
    {:signature [:=> [:catn [:root :string] [:stream :string] [:turn :string]] :string]})
  (Operation run-dir
    "The directory of one run of a turn: the run's handle, fixed before launch."
    {:signature [:=> [:catn [:turn-dir :string] [:run :int]] :string]})
  (Operation run-facts
    "Any turn's runs — a workstream's turn's or a trigger run's, its directory named by its stream's
     key — as its directory holds them, for a reader of what the turn spent: each run's
     number, when it was launched, when its stream was last written and whether it ended asking;
     and the conversation the executor ran the turn in, as the executor recorded it — nil where
     it recorded none — nil only where it is known not to exist; and every path in the directory,
     the directory itself included, that could not be looked at or does not read, with why."
    {:signature [:=> [:catn [:root :string] [:stream :string] [:turn :string]]
                 [:map [:conversation [:maybe :string]]
                  [:runs [:vector [:map [:run :int] [:launched-ms [:maybe :int]] [:last-write-ms [:maybe :int]]
                                   [:asked? :boolean]]]]
                  [:unreadable [:vector [:map [:file :string] [:why :string]]]]]]})
  (Operation start
    "Start a runner that starts and cancels runs as committed state says, after the commit."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation changed!
    "Hand the runner a commit's changes without blocking."
    {:signature [:=> [:catn [:runner :map] [:changes [:sequential :map]]] :nil]})
  (Operation take-back!
    "Take back the turns a workstream records running, as a starting daemon does; starts nothing."
    {:signature [:=> [:catn [:runner :map] [:ws :string] [:state :map]] :nil]})
  (Operation classify-exhaustion
    "A finished run's outcome as resource-exhausted when it failed and the host refused it a
     process or thread — its stderr says so, or forks were refused it while it ran, at its own
     scope's cap or in the cgroups beside it. A launch the host refuses is that run's outcome,
     classified the same way."
    {:signature [:=> [:catn [:outcome :map] [:err [:maybe :string]] [:refused [:maybe :int]]
                         [:now :int]] :map]})
  (Operation pid-refusals-above
    "The forks the pids controller refused at a cgroup and at each of its ancestors, each refusal
     counted once, at the level whose limit refused it — not once more at every slice above it,
     whose hierarchical counters already hold it, and not when a sibling's own cap refused it."
    {:signature [:=> [:catn [:root :string] [:cgroup :string]] [:maybe :int]]})
  (Operation scope-argv
    "What runs in front of a run so it is placed as a job in a transient scope of its own, under
     the scope's process and memory caps — the placement platform-process gives, the run naming
     its limits, with the systemd-run the scope's probe answered among them, and its owner through
     place, never the scope's name; nothing without a scope."
    {:signature [:=> [:catn [:scope [:maybe :map]] [:run-dir :string] [:turn :string] [:run :int]]
                 [:sequential :string]]
     :delegates [process/place]})
  (Operation probe-scope
    "A scope for runs when a user systemd manager places a job with every property a run's scope
     carries; none when it cannot, and runs start in the core's own cgroup as before."
    {:signature [:=> [:catn [:systemd-run [:maybe :string]] [:tasks-max :int] [:memory-max [:? :string]]]
                 [:maybe :map]]
     :delegates [process/placement-available?]})
  (Operation live-run-pids
    "The wrapper pids of the runs still live under a turn root — their locks held — for the core's
     start sweep to spare, each with its descendants."
    {:signature [:=> [:catn [:root :string]] [:vector :int]]})
  (Operation stop!
    "Stop converging; runs keep running for the next daemon to take back."
    {:signature [:=> [:catn [:runner :map]] :nil]}))
