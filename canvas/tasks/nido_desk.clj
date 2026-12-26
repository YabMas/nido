(ns canvas.tasks.nido-desk
  "Self-spec: `tasks.nido-desk` — a bb task entry point.

   A COMPOSITION ROOT for the desk's CLI verbs: running it on the person's machine, streaming
   effects to it from nido's host, and declaring where the person sits."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.desk :as desk]
            [canvas.session.state :as state]
            [fukan.common.typing.malli]))

(Module nido-desk
  "Bb task entry points for the desk: parse the args, call the desk, report."
  (Operation run-cmd
    "`bb nido:desk [:host <ssh-host>] [:container nido-<c>-cli :dashboard-port <p>]`: hold the
     desk's connection — to a host, to this machine's runtime, or to another machine's runtime — and
     perform what it asks."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [desk/run!]})
  (Operation stream-cmd
    "`bb nido:desk:stream`: what a desk runs on nido's host over ssh, announcing the app port of
     every session up on this host for the desk to forward."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [desk/stream! state/read-registry state/session-live?]})
  (Operation person-cmd
    "`bb nido:desk:person :here|:elsewhere`: declare where the person sits relative to this host."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [desk/set-person!]})
  (Operation real-bb
    "Of the bbs on PATH, the first that is babashka itself rather than a version manager's shim:
     what a LaunchAgent, which has none of the shell's activation, runs."
    {:signature [:=> [:catn [:candidates [:sequential :string]]] [:maybe :string]]})
  (Operation install-cmd
    "`bb nido:desk:install :clutch <c> [:host <h> :dashboard-port <p>]`: on the person's Mac, write
     the LaunchAgent that keeps the clutch's desk in nido's runtime running, and print the commands
     that load it and the checks that it took. Loads nothing itself; refused in nido's runtime."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [real-bb desk/write-launch-agent!]}))
