(ns canvas.tasks.nido-commit-gate
  "Self-spec: `tasks.nido-commit-gate` — a bb task entry point, run as a host PreToolUse hook."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.session.commit-gate :as gate]
            [fukan.common.typing.malli]))

(Module nido-commit-gate
  "Answer the host's PreToolUse call the way it is heard: exit 2 with the reason on stderr to
   block the command, 0 to let it run, with a note where the project's hook could not judge it. The project's convention is the session commit gate's to
   judge; whether a command run in a turn the core runs is a person's act is its own refusal's,
   which moves here when the conductor lane is deleted (core cut-over, ws-20261122-3274ad).

   HIDES how a command is judged, and that a grant is read from the turn's workstream's core
   state through core-api."
  (Operation gate-cmd
    "The `gate-cmd` entry point."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [gate/judgement gate/job-refusal refusal]})
  (Operation settings-cmd
    "Print the settings document that installs the gate, which the core asks for once at start and
     writes into the settings of every run."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [gate/settings-json]})
  (Operation refusal
    "Why a command must not run, or nil: a person's act — a design grant, a triage
     acceptance, a phase gate, an answer, a landing, a PR merge or a close — run in a turn the core
     runs, a unit's or the conductor's, judged over what the commit gate reads the command to do,
     and admitted only as an unspent grant in the turn's workstream's core state, read through
     core-api, admits it — or, for approving a drain's claim, the person's answer there that
     approves it. An agent nido starts outside any workstream is refused every one. A turn
     whose environment names no stream of the core is the person's, and its acts are allowed.
     Starting the run that writes a review-queue plan to the project's tickets is refused whatever
     is granted.
     Writing down the goal of the turn's own workstream, pushing, whatever the branch, and opening
     or readying a PR are not a person's act."
    {:signature [:=> [:catn [:input :map] [:env [:? [:maybe :map]]]] [:maybe :string]]
     :delegates [gate/acts]}))
