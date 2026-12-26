(ns canvas.tasks.nido-session
  "Self-spec: `tasks.nido-session` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.work :as work]
            [fukan.common.typing.malli]))

(Module nido-session
  "Bb task entry points for the bundled session lifecycle. Every command"
  (Operation exit!
    "Redefable wrapper around System/exit, so tests capture the exit code."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation budget-report
    "The lines shown before a session boots. Pure — takes the facts, returns"
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation interactive?
    "Whether a human is on the other end. Public because it and `confirm?` are the"
    {:signature [:=> [:catn] :any]})
  (Operation confirm?
    "Ask, defaulting to no. Any answer but an explicit yes leaves the fleet alone."
    {:signature [:=> [:catn] :any]})
  (Operation up
    "Bring the named session up, on the workstream `:ws-id` names when given — refused before
     anything is provisioned when it cannot join it. Given a brief, the workstream is activated
     with the session as its unit's and the brief as its first turn, which the core runs."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation revive
    "Bring back the workstreams that died with the host: plan from those owed a revive, bring the
     admitted ones up in order on the session a person works in, and reopen its latest
     conversation where it ran. A dry run prints the plan and changes nothing."
    {:signature [:=> [:catn [:args [:* :any]]] :any] :delegates [work/owed-revivals]})
  (Operation running-conversations
    "The conversations taken up again since their session was lost — their transcript written
     since the casualty's own instant (the host boot, its container's stop, or the export that
     carried it here), never the kernel's boot — keyed by id; empty where that instant is unknown,
     so every conversation is offered. Pure."
    {:signature [:=> [:catn [:convs [:sequential :map]] [:lost-ms [:maybe :int]]] :map]})
  (Operation resume-command
    "The command a person types to reopen a session's conversation where it ran: in nido's runtime
     the host's `nido shell` into the session's container, whose `nido work` asks for the Claude
     account in use now; elsewhere nido's work verb against this clutch. Pure."
    {:signature [:=> [:catn [:runtime? :boolean] [:conv :map]] :string]})
  (Operation containers
    "The clutch's containers and their state, asked of the core — narrowed to a project, and to a
     session — one line each; what a Job, which reaches no runtime, reads in place of the
     runtime's own listing."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation exec
    "What a verb container runs: one session verb of a request, in this process, its answer or
     its failure printed on a marked line for whoever asked."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation down
    "Stop the named session. Worktree and on-disk state are preserved."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation shell
    "In nido's runtime, where a shell in a session's container is — its container, worktree and
     user — which the host's `nido shell` execs into with the person's own runtime CLI."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation claude-token
    "In nido's runtime, print for a shell to capture the Claude token an agent started now runs
     under; refuses a terminal."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation service-advance
    "Replace a project service's container with one on the image its declaration names now,
     keeping its data."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation service-refresh
    "Renew a project service's data by its declaration's refresh steps."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation reset
    "Recovery: stop the session's container, release its copies of its project's services, then
     bring it up with fresh copies."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation destroy
    "Bring the named session down and remove its worktree."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation start
    "Start work on a goal from anywhere: a workstream minted for it and handed to the core, whose
     unit's session the core provisions under the given name and whose first turn is the brief.
     Adopts no session; refuses a name a session already has."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [work/start-goal!]})
  (Operation status
    "Print status for the named session."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation list-sessions
    "List every session for a project."
    {:signature [:=> [:catn [:args [:* :any]]] :any]}))
