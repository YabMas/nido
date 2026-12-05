(ns canvas.platform.kept-run
  "Self-spec: `nido.platform.kept-run` — a verb a long-lived process starts that has to outlive it,
   with its output kept where whoever comes next can read how it went."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.launch :as launch]
            [fukan.common.typing.malli]))

(Module platform-kept-run
  "A command run so that the end of the process that started it — a dashboard the command itself
   restarts — neither ends it nor loses how it went. It starts the command through
   platform-launch's start-owned! in the Enclosure its caller names, which is what takes it out of
   its starter's reach: it lives until it exits or that Enclosure is ended.

   HIDES how its output reaches a file, the exit line appended to that file once the command ends
   — on every way it ends but SIGKILL, and never while the command still runs — and how the
   started process is recorded beside the file so a later reader can tell whether it still runs.

   Its interface: start a command in a named Enclosure with its output kept in a file the caller
   names, under a label; and read a kept file back as how that run went, and whether its process
   still runs."
  (Operation start!
    "Start `:argv` in `:dir` with `:env` through start-owned! in the Enclosure `:enclosure` names, ending with that Enclosure rather than its caller,
     every byte it writes going to the file `:log` names, and answer the started process, recorded
     beside the file; once the command ends, `<label> exited · <code>` is appended to the file on a
     line of its own. A command start-owned! answers it started nothing for — whatever refusal its
     Spawned names, the host's included — writes that refusal and an exit of -1, and answers nil."
    {:signature [:=> [:catn [:spec [:map [:argv [:vector :string]] [:dir :string] [:log :string]
                                    [:label :string] [:enclosure :map]
                                    [:env {:optional true} [:map-of :string :string]]]]]
                 :any]
     :delegates [launch/start-owned!]})
  (Operation outcome
    "How the run kept in a file went: its lines, the exit code its `<label> exited · <code>` line
     records, or nil while no such line is there, and :running, true only while no such line is
     there and the process start! recorded for the file still runs — so a run killed without its
     exit line reads :exit nil and :running false."
    {:signature [:=> [:catn [:log :string] [:label :string]]
                 [:map [:lines [:vector :string]] [:exit [:maybe :int]] [:running :boolean]]]}))
