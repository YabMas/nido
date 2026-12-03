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
  "Run unit tests under test/ and test-jvm/, each child process against a nido home made for it
   — never the caller's.
   Optional :only <ns-prefix> filter, or a named set of test namespaces; either narrows the bb
   and the JVM suite alike."
  (Operation shard-plan
    "The selected namespaces split into at most `n` shards, `n` a positive shard count, every
     namespace in exactly one and no shard empty: heaviest first, each to the lightest shard so
     far, a namespace weighed by its recorded time, else the median of those recorded, else 1.
     Reads nothing."
    {:signature [:=> [:catn [:nses [:sequential :symbol]] [:timings [:map-of :symbol :int]]
                         [:n [:int {:min 1}]]]
                 [:vector [:vector :symbol]]]})
  (Operation run
    "The `run` entry point: refuse a :shards that is not a positive integer before planning or
     starting any child; plan the selected bb test namespaces into shards with `shard-plan`,
     from the per-namespace timings the previous run recorded, and run every shard and the JVM
     suite at once, each in a child process of its own. Every child is given its own machine
     directory and, in it, the home of the one clutch registered there with platform-clutch's
     register! and the band reserve-band! holds for it, filled before it starts, and that clutch's
     child-env — NIDO_MACHINE that directory, NIDO_HOME that home; in a bb child, refuse a home it
     was not given, then run its shard, recording each namespace's time. Once every child has
     exited, print each one's output whole, record the timings, remove-machine! each machine
     directory with what register! kept beside it, remove each home, release-ports! each band,
     and exit with the worst child's code."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [shard-plan clutch/register! clutch/home-of clutch/child-env clutch/remove-machine!
                 process/reserve-band! process/release-ports!]})
  (Operation home-refusal
    "Why the suite must not run against a home, or nil when it may: only the home made for this
     run, carrying the marker the run wrote, and never ~/.nido."
    {:signature [:=> [:catn [:expected [:maybe :string]] [:home :string]] [:maybe :string]]}))
