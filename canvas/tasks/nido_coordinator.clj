(ns canvas.tasks.nido-coordinator
  "Self-spec: `tasks.nido-coordinator` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.coordinator.source.core :as queue]
            [canvas.coordinator.daemon.brakes :as brakes]))

(Module nido-coordinator
  "Bb task entry points for the coordinator daemon."
  (Operation status
    "The `status` entry point. Among the sources it lists every claimed envelope whose dispatch
     has thrown — its source type and source-config, its identity, the last refusal, how often and
     when last; it asks nobody about one. A source whose last pass failed reads as one that could
     not be asked, with why, not as OK. It lists every fire
     a breaker held back that awaits a person's decision."
    {:signature [:=> [:catn [:args [:* :any]]] :any] :delegates [queue/refused brakes/awaiting]})
  (Operation halt
    "bb nido:halt [:note '...'] — pauses coordinator; existing Runs get SIGTERM."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation resume
    "bb nido:coordinator:resume — clears halted.edn so the daemon picks back up."
    {:signature [:=> [:catn [:args [:* :any]]] :any]}))
