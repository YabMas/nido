(ns canvas.claims.suite-speed
  "The claims the suite-speed design (ws-20261203-6b2f12) commits nido to: `bb nido:test` runs its
   bb namespaces in shards beside the JVM suite, planned from the times the last run recorded, and
   the production timings its slowest tests waited on in real time are settable by a caller — while
   every test still runs, and every invariant is still checked.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.tasks.nido-test :refer [nido-test run shard-plan home-refusal]]
            [canvas.coordinator.agent :refer [launch!]]
            [canvas.platform.admission :refer [platform-admission wrap-command]]
            [canvas.integration.acp :refer [acp-client]]
            [canvas.ui.surface :refer [ui-server]]
            [canvas.coordinator.reading.activity :refer [reading-activity of Observation Activity]]))

(Claim suite-runs-concurrently
  "One `bb nido:test` runs its JVM suite while its bb shards run, not after them, and each bb shard is a bb process of its own."
  {:evidence "round" :owner run :reads [run] :kind "guarantee" :source "judged"})

(Claim suite-runs-concurrently-each-namespace-once
  "Every bb test namespace one `bb nido:test` selects is run exactly once, in exactly one shard, and no shard runs a namespace the run did not select."
  {:evidence "round" :owner run :reads [run] :kind "guarantee" :source "judged"})

(Claim one-fukan-at-a-time
  "The bb test namespaces that start a real fukan mark their ns name ^:starts-fukan, and one `bb nido:test` runs all of them it selects in one shard, one after another, so no two of its bb shards have a real fukan running at once."
  {:evidence "test" :owner run :reads [run] :kind "guarantee" :source "judged"})

(Claim skip-fukan-leaves-only-those-out
  "A run of nido's own suite given :skip-fukan leaves out exactly the bb test namespaces marked ^:starts-fukan and runs every other test it would run without it."
  {:evidence "test" :owner run :reads [run] :kind "guarantee" :source "judged"})

(Claim shard-plan-longest-first
  "shard-plan weighs each namespace by its recorded time, or, with none, by the median of the recorded times of the others, or by 1 when no namespace has a recorded time — every weight at least 1; it places the namespaces in descending order of weight, ties broken by namespace name, each onto the shard whose total weight is then least, ties to the lowest-numbered such shard; it answers no more shards than namespaces and no empty shard, so the same namespaces, timings and shard count always give the same plan."
  {:evidence "test" :owner shard-plan :reads [shard-plan] :kind "guarantee" :source "judged"})

(Claim timings-recorded
  "Each bb shard records the wall time of every namespace it ran, and once a run's shards have exited the runner writes them to the timings file in the caller's nido home, replacing the times of the namespaces this run ran and keeping every other namespace's; the next run's plan reads that file, and a run with no file plans from no recorded times."
  {:evidence "round" :owner run :reads [run] :kind "guarantee" :source "judged"})

(Claim suite-report-whole
  "A run's output holds each child's output whole and in one piece — no line of one child's interleaved with another's — followed by one summary of the tests, assertions, failures and errors summed over every child, the run's wall time, and each child's."
  {:evidence "round" :owner run :reads [run] :kind "guarantee" :source "judged"})

(Claim facet-invariants-intact
  "nido.coordinator.view.activity-test/the-facets-cannot-disagree applies `of` to every observation of the cartesian product of the Observation's facets — every deliberate wait and the :establish-proposed position among them — and checks every one of its seventeen invariants against every one of them; Activity and Observation are validated by validators compiled once; a violated invariant fails the test naming that invariant and printing at least one violating observation with its activity, and no message is built for an observation that violates nothing."
  {:evidence "round" :owner reading-activity :reads [of Observation Activity] :kind "guarantee" :source "judged"})

(Claim acp-timeout-on-time
  "A request with a timeout that gets no answer, while held? says nothing is still starting, throws its timeout no sooner than its timeout, its wait ended by that deadline rather than by a later poll — late only by what the host's timers add, which a detached process's coalesced timers can make some hundreds of milliseconds, and by the one reading of held? at the deadline, which decides whether a process still starting extends it."
  {:evidence "test" :owner acp-client :reads [acp-client] :kind "guarantee" :source "judged"})

(Claim timing-seams-default-unchanged
  "The grace platform-launch gives launch!'s Attempt between asking it to stop — its clock run out, or its awaiting thread interrupted — and killing its tree is settable by a caller through *kill-grace-ms*; left unset, it is 10000ms, as it was. Where the Attempt's Enclosure is ended by its driver alone, its membership reconstructed from the processes still running, the driver asks and kills in platform-launch's place, after a grace of its own that is the same 10000ms and that no caller sets."
  {:evidence "round" :owner launch! :reads [launch!] :kind "guarantee" :source "judged"})

(Claim timing-seams-default-unchanged-gate-resolve
  "ui-server's running of a gate resolve off the request thread is settable by a caller through a dynamic var or an option; left unset, it is a background future as it was."
  {:evidence "round" :owner canvas.ui.surface/handle-request :reads [canvas.ui.surface/handle-request] :kind "guarantee" :source "judged"})

(Claim wrapper-grace-carried
  "wrap-command given :end-grace-ms puts that grace on the wrapper's command line, and the wrapper ends what it runs that long after being asked to stop; without it the wrapper uses wrapper-end-grace-ms (5000ms)."
  {:evidence "test" :owner wrap-command :reads [wrap-command] :kind "guarantee" :source "judged"})

(Claim wrapper-grace-carried-stop-covers-grace
  "wrapper-stop-ms stays twice the wrapper-end-grace-ms default."
  {:evidence "test" :owner platform-admission :reads [wrap-command platform-admission] :kind "guarantee" :source "judged"})

(Claim repo-template-copied
  "A starting jj/git repository a test takes through nido.test.repos/copy! is built once per test process however many tests take it, and each test gets a copy at a path of its own; in the copy every workspace resolves inside the copy and an origin remote names the copy's own origin, so no test that takes one reads or writes the template or another test's copy."
  {:evidence "round" :owner nido-test :reads [nido-test] :kind "guarantee" :source "judged"})

(Claim await-answer-on-time
  "nido.acp.client/await-answer given a timeout, a promise that gets no answer and a held? that answers false returns ::timeout no sooner than its timeout, its wait ended by that deadline rather than by a later poll — late only by what the host's timers add and by the one reading of held? at the deadline, which decides whether a process still starting extends it."
  {:evidence "test" :owner acp-client :reads [acp-client] :kind "guarantee" :source "judged"})

(Claim home-refusal-cases-tested
  "tasks.nido-test-test/home-refusal checks that home-refusal refuses a blank expected home, a home other than the expected one, the real ~/.nido and a home without the marker, and accepts the marked home made for the run, including when the expected home names it through /tmp and the home through /private/tmp."
  {:evidence "test" :owner home-refusal :reads [home-refusal] :kind "guarantee" :source "judged"})
