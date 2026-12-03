(ns canvas.tasks.nido-test
  "Self-spec: `tasks.nido-test` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.process :as process]
            [fukan.common.typing.malli]))

(Module nido-test
  "Run unit tests under test/, against a nido home made for the run — never the caller's.
   Optional :only <ns-prefix> filter, or a named set of test namespaces; either narrows the bb
   and the JVM suite alike."
  (Operation run
    "The `run` entry point: make a machine directory for the run and its test clutch's home,
     <that directory>-<name>, fill the home, then register the clutch there with platform-clutch's
     register! given that directory and the band reserve-band! holds for it, and run the suite in
     a child bb given that clutch's child-env — NIDO_MACHINE that directory, NIDO_HOME that home;
     in the child, refuse a home it was not given, then run the suite. Once the child has exited,
     remove-machine! removes the machine directory, with what register! kept beside it, then the
     home is removed and release-ports! drops the band."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/register! clutch/home-of clutch/child-env clutch/remove-machine!
                 process/reserve-band! process/release-ports!]})
  (Operation home-refusal
    "Why the suite must not run against a home, or nil when it may: only the home made for this
     run, carrying the marker the run wrote, and never ~/.nido."
    {:signature [:=> [:catn [:expected [:maybe :string]] [:home :string]] [:maybe :string]]}))
