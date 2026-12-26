(ns canvas.tasks.nido-test
  "Self-spec: `tasks.nido-test` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.standing :as standing]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.process :as process]
            [canvas.platform.project :as project]
            [canvas.platform.test-slot :as test-slot]
            [canvas.session.misc :as misc]
            [fukan.common.typing.malli]))

(Kind SuiteReport
  "What one run of nido's own suite found, as `:report` writes it: each child's exit (nil for one
   whose Job did not run to an exit, 1 for one that exited 0 before it ran all it was given), and every test a child reported failing or erroring — its
   namespace and its deftest, nil where the namespace failed as a whole (it did not load, or the
   child ended before reporting it). A child that exited non-zero names at least one failing
   namespace, or the report says it named none; one that ended before it ran all it was given is
   marked so whatever it named."
  [:map {:closed true}
   [:exit :int]
   [:children [:vector [:map {:closed true} [:child :string] [:exit [:maybe :int]]
                        [:unnamed-failure :boolean]]]]
   [:failing [:vector [:map {:closed true} [:ns :string] [:test [:maybe :string]]]]]])

(Module nido-test
  "`bb nido:test`, which the shell's `nido test` runs: the verb every full test suite on the
   machine starts through, holding platform-test-slot's slot. Six things, in order: in a suite
   child, its shard; given `--`, the argv after it, holding the slot and run with hold-env's
   environment added to its own, exiting with its code; given
   an :only <ns-prefix> filter or a named set of test namespaces, that narrowed selection of
   nido's own suite of the loaded tree — the bb and the JVM suite alike — taking no slot, wherever
   it is run from; given :suite :own, nido's own full suite of the loaded tree, holding the slot;
   run from a session worktree or session home of any project, nido's own included, that
   session's project's declared :test-command holding the slot and run with hold-env's
   environment added to its own — an argv as a process in the session's worktree, a
   project-command by run-command-in-session! for that session, with its declared :checkout —
   refused by name when the project declares none or one platform-project refuses; otherwise, outside every session, nido's own full suite
   of the loaded tree, holding the slot. A live hold decides only whether a run waits, never which
   of these it does. A run that would hold the slot is refused before it queues in a session whose
   workstream's design may not be built yet, read from record-standing. A suite of
   nido's is the unit tests under test/ and test-jvm/, each child process against a nido home made
   for it — never the caller's — and a slot of its own."
  {:child [SuiteReport]}
  (Operation shard-plan
    "The selected namespaces split into at most `n` shards, `n` a positive shard count, every
     namespace in exactly one and no shard empty: heaviest first, each to the lightest shard so
     far, a namespace weighed by its recorded time, else the median of those recorded, else 1.
     Reads nothing."
    {:signature [:=> [:catn [:nses [:sequential :symbol]] [:timings [:map-of :symbol :int]]
                         [:n [:int {:min 1}]]]
                 [:vector [:vector :symbol]]]})
  (Operation run
    "The `run` entry point, dispatching as the module says. It first registers the
     harness's process-group Enclosure driver (test support, `nido.test.enclosure-driver`) with
     platform-enclosure's register-host-driver!, and names it in every child's environment: outside
     nido's runtime no other driver encloses, and inside it the container driver still wins. For nido's own suite: refuse a :shards
     that is not a positive integer before planning or starting any child; a full run takes the
     slot first, a narrowed run takes none, and each defaults to half of the processors less two
     shards, a narrowed run at most 10; plan the selected bb test namespaces into shards with `shard-plan`,
     those that start a real fukan together in one, or left out with :skip-fukan,
     from the per-namespace timings the previous run recorded, and run every shard and the JVM
     suite at once, each in a child process of its own. Every child is given its own machine
     directory and, in it, the home of the one clutch registered there with platform-clutch's
     register! and the band reserve-band! holds for it, filled before it starts, and that clutch's
     child-env — NIDO_MACHINE that directory, NIDO_HOME that home — and its whole environment is
     the one isolated-env answers for it with a slot inside that directory; in a bb child, refuse a home it
     was not given, then run its shard, recording each namespace's time. Once every child has
     exited, print each one's output whole, record the timings, remove-machine! each machine
     directory with what register! kept beside it, remove each home, release-ports! each band,
     and exit with the worst child's code (`worst-exit`), a child that exited 0 before it ran all
     it was given, or whose tests asked Docker, counting as failed. With :report <file>, a run of nido's own
     suite also writes there, before it exits, a SuiteReport: each child's exit and every test a
     child reported failing or erroring, by namespace and deftest."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [shard-plan worst-exit clutch/register! clutch/home-of clutch/child-env clutch/remove-machine!
                 process/reserve-band! process/release-ports!
                 test-slot/with-slot test-slot/hold-env test-slot/isolated-env
                 standing/governing project/test-command misc/run-command-in-session!]})
  (Operation worst-exit
    "The exit code a run of children answers: 0 only when every child exited 0; else the largest
     positive exit among them, or 1 where none exited positive — a child whose Job did not run to
     an exit is a failure, never read as the absence of a larger code."
    {:signature [:=> [:catn [:exits [:sequential [:maybe :int]]]] :int]})
  (Operation home-refusal
    "Why the suite must not run against a home, or nil when it may: only the home made for this
     run, carrying the marker the run wrote, and never ~/.nido."
    {:signature [:=> [:catn [:expected [:maybe :string]] [:home :string]] [:maybe :string]]}))
