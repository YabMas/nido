(ns canvas.design.explorer
  "Self-spec: `nido.design.explorer` — fukan's explorer, run as a process nido owns."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [canvas.design.check :as check]
            [fukan.common.typing.malli]))

(Module design-explorer
  "fukan's explorer over a declaration in a directory: started, located, stopped.

   HIDES how the explorer is asked for — the project's fukan command with the `explore` verb — and
   that it listens on a port platform-process picked for it in the clutch's band and holds until
   the explorer stops, passed as fukan's --port; the one line it announces once listening is the
   only readiness signal there is; and that it runs as an :explorer Job of its own, capped as
   every fukan verb is, through the job port a composition root binds. Like `design-check` it never reads the model;
   fukan draws it.
   A directory rather than a revision, for the reason `diff` takes one: the caller holds the
   revision and materializes it."
  (Claim an-explorer-ends-when-unused-or-its-room-is-wanted
    "An explorer, which holds no work and is drawn again when its page is used, is ended by the process that started it once no request was forwarded to it, nor made of it while it starts, for fifteen minutes, or within seconds of the machine's gate saying that a waiting start would be let in by its room, and says which; it is not given up in its first two minutes, so one just started for a person serves them before it can be ended. One whose starting process no longer runs, which nothing can use or end for its room any more, is ended by the core once it reads that process gone. It asks the gate for what one was measured to use — its memory with a model built and drawn, one core — which it holds idle or not, and not for what a fukan check peaks at."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim an-ended-explorer-is-told-from-a-failed-one
    "Whoever draws through an explorer can tell one that ended after serving, or was ended, from one that never served: the first it may start again without a person asking, so a page left open on it recovers at its next use, and the second it shows with its reason. A page open on an explorer asks it for nothing on its own, so a page nobody uses starts none."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Operation start!
    "Start an explorer over a directory's declaration and answer its handle at once, or nil when
     the directory declares no design. Its Job ends with the process that started it. Given a
     plane, the model is built with that plane as well, read from the code the directory holds,
     so a request may draw it."
    {:signature [:=> [:catn [:project-name :project/id] [:dir :string] [:opts [:? [:maybe :map]]]]
                 [:maybe :map]]
     :delegates [check/design-of check/fukan-argv]})
  (Operation address
    "Where an explorer is as far as it has said: starting, serving on a port, failed with why, or
     ended, and for what."
    {:signature [:=> [:catn [:handle [:maybe :map]]] :map]})
  (Operation used!
    "Say that an explorer is being used now, so it stays up for as long again."
    {:signature [:=> [:catn [:handle [:maybe :map]]] :nil]})
  (Operation stop!
    "Stop an explorer; one that already exited is a no-op."
    {:signature [:=> [:catn [:handle [:maybe :map]]] :nil]}))
