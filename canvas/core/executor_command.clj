(ns canvas.core.executor-command
  "Self-spec: `nido.executor.command`, the core's executor for a Job that runs a declared command
   line and no agent."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module executor-command
  "The command executor: an Attempt is one run of the argv its Job's spec declares, in the
   directory the spec names, with the environment every core Attempt is given — so a Job the
   command opens through the job client is owned by this one and admitted as any Job is. No agent
   runs, nothing is asked, and an Attempt is never resumed: a second Attempt runs the argv again.

   Its outcome is the process's: exit 0 is :completed and any other exit is :failed. The output
   it carries is the command's report, read from what the command printed: the last line of its
   stdout that starts `NIDO-REPORT ` and reads as an EDN map, kept as it reads — typically a
   :subject naming what the run was about and a :summary — and nothing when it printed none. It
   reads nothing else of the command's output and interprets no report key.

   HIDES how the argv is started and supervised and where its output is kept."
  (Operation executor
    "The command executor, built from the core's options."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation read-report
    "The report a finished command left on its stdout, or nil when it printed none that reads."
    {:signature [:=> [:catn [:stdout :string]] [:maybe :map]]}))
