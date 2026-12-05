(ns canvas.core.turn
  "Self-spec: `nido.core.turn`, the core's Attempt executor (the factory design,
   ws-20261205-0d3cbd). Its claims are in canvas.claims.factory."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.launch :as launch]
            [fukan.common.typing.malli]))

(Module core-turn
  "The Attempt executor: it executes the Attempt of a Job the dispatcher opened — agent, command
   or bring-up — through platform-launch, starting it with start-attempt! and awaiting its one
   Outcome with await-outcome!, and reports one outcome with its executor state. Placement, the
   Enclosure, the run directory and every reading of it (kept-record), and the start-to-close and
   heartbeat watch are platform-launch's;
   admission is the dispatcher's, so nothing here waits for memory or counts a deadline.

   HIDES which provider runs an agent Attempt and how its conversation is continued, the argv a
   :command Attempt runs and the session provision verb a :bring-up Attempt runs, and how each
   Attempt's output is parsed to its JobType's output schema: output that does not parse is the
   outcome failed."
  (Operation parse-outcome
    "An executor's report as the Attempt's outcome, its output parsed to its JobType's output
     schema; anything else is failed."
    {:signature [:=> [:catn [:report :any]] :map]})
  (Operation start
    "Start an executor that starts the Attempts committed state says the dispatcher started, after
     the commit, each through platform-launch, and submits each one's outcome."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [launch/start-attempt! launch/await-outcome! launch/kept-record]})
  (Operation changed!
    "Hand the executor a commit's changes without blocking."
    {:signature [:=> [:catn [:runner :map] [:changes [:sequential :map]]] :nil]})
  (Operation classify-exhaustion
    "A finished Attempt's outcome as resource-exhausted when it failed and the host refused it a
     process or thread — its whole stderr says so, or the forks refused it say so, each as
     kept-record reads them back. A launch the host refuses is that Attempt's outcome, classified
     the same way."
    {:signature [:=> [:catn [:outcome :map] [:err [:maybe :string]] [:refused [:maybe :int]]
                         [:now :int]] :map]})
  (Operation stop!
    "Stop executing; a Job whose Attempt this process launched is ended by the reaper once this
     process no longer runs."
    {:signature [:=> [:catn [:runner :map]] :nil]}))
