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
            [canvas.coordinator.view.activity :refer [view-activity of Observation Activity]]))

(Claim suite-runs-concurrently
  "One `bb nido:test` runs its JVM suite while its bb shards run, not after them, and each bb shard is a bb process of its own."
  {:evidence "round" :owner run :reads [run] :kind "guarantee" :source "judged"})

(Claim suite-runs-concurrently-each-namespace-once
  "Every bb test namespace one `bb nido:test` selects is run exactly once, in exactly one shard, and no shard runs a namespace the run did not select."
  {:evidence "round" :owner run :reads [run] :kind "guarantee" :source "judged"})

(Claim shard-plan-longest-first
  "shard-plan weighs each namespace by its recorded time, or, with none, by the median of the recorded times of the others, or by 1 when no namespace has a recorded time; it places the namespaces in descending order of weight, ties broken by namespace name, each onto the shard whose total weight is then least, ties to the lowest-numbered such shard; it answers no more shards than namespaces and no empty shard, so the same namespaces, timings and shard count always give the same plan."
  {:evidence "test" :owner shard-plan :reads [shard-plan] :kind "guarantee" :source "judged"})

(Claim timings-recorded
  "Each bb shard records the wall time of every namespace it ran, and once a run's shards have exited the runner writes them to the timings file in the caller's nido home, replacing the times of the namespaces this run ran and keeping every other namespace's; the next run's plan reads that file, and a run with no file plans from no recorded times."
  {:evidence "round" :owner run :reads [run] :kind "guarantee" :source "judged"})

(Claim suite-report-whole
  "A run's output holds each child's output whole and in one piece — no line of one child's interleaved with another's — followed by one summary of the tests, assertions, failures and errors summed over every child, the run's wall time, and each child's."
  {:evidence "round" :owner run :reads [run] :kind "guarantee" :source "judged"})

(Claim facet-invariants-intact
  "nido.coordinator.view.activity-test/the-facets-cannot-disagree applies `of` to every observation of the same cartesian product as before (51,840 observations) and checks every one of its seventeen invariants against every one of them; Activity and Observation are validated by validators compiled once; a violated invariant fails the test naming that invariant and printing at least one violating observation with its activity, and no message is built for an observation that violates nothing."
  {:evidence "round" :owner view-activity :reads [of Observation Activity] :kind "guarantee" :source "judged"})

(Claim acp-timeout-on-time
  "A request with a timeout that gets no answer, while held? says nothing is still starting, throws its timeout no sooner than its timeout and at most 100ms after it — a 200ms request throws by 300ms."
  {:evidence "test" :owner acp-client :reads [acp-client] :kind "guarantee" :source "judged"})

(Claim timing-seams-default-unchanged
  "launch!'s wait for its stream after the agent exits, its grace between asking the agent to stop at its budget or idle and killing its tree, and the admission lease its command runs under are each settable by a caller through a dynamic var or an option; left unset, each is what it was: a 10000ms drain, a 10000ms kill grace, and the :agent-run lease its Job was admitted on before its budget runs [budget-counts-admitted-time]."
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
  "A test namespace that needs a jj/git repository builds each distinct starting repository once and gives each test a copy of it at a path of the test's own; in the copy every workspace resolves inside the copy and an origin remote names the copy's own origin, so no test reads or writes the template or another test's copy."
  {:evidence "round" :owner nido-test :reads [nido-test] :kind "guarantee" :source "judged"})

(Claim settle-waits-on-outcome
  "In nido.session.front-test, nido.session.chat-test, nido.platform.process-child-test, nido.session.lifecycle-lock-test and nido.coordinator.record.activity-test, a fixed sleep that waits for an outcome the test then checks is replaced by a wait on that outcome — a latch, a promise, or a poll bounded by a deadline — or shortened through a timing the code under test lets its caller set."
  {:evidence "round" :owner nido-test :reads [nido-test] :kind "guarantee" :source "judged"})

(Claim suite-green
  "A full `bb nido:test` over the change exits 0."
  {:evidence "round" :owner nido-test :reads [run nido-test] :kind "guarantee" :source "judged"})

(Claim suite-under-two-minutes
  "A full `bb nido:test` over the change, on the 14-core host where the 425s baseline was measured on 2026-12-03 (bb suite 391s, then JVM suite 34s), takes under 120s of wall time, and the wall time its summary reports is stated against that baseline in the message of the commit that lands the sharded runner."
  {:evidence "round" :owner nido-test :reads [run nido-test] :kind "guarantee" :source "judged"})

(Claim await-answer-on-time
  "nido.acp.client/await-answer given a timeout, a promise that gets no answer and a held? that answers false returns ::timeout no sooner than its timeout and at most 100ms after it — given 200ms, by 300ms."
  {:evidence "test" :owner acp-client :reads [acp-client] :kind "guarantee" :source "judged"})

(Claim home-refusal-cases-tested
  "tasks.nido-test-test/home-refusal checks that home-refusal refuses a blank expected home, a home other than the expected one, the real ~/.nido and a home without the marker, and accepts the marked home made for the run, including when the expected home names it through /tmp and the home through /private/tmp."
  {:evidence "test" :owner home-refusal :reads [home-refusal] :kind "guarantee" :source "judged"})

(Claim every-test-still-runs
  "Every deftest of the suite as it stood on 2026-12-03 still exists and runs in a full `bb nido:test`, and every case and check it made is still made, no weaker; a test may gain cases or checks. The facet test's per-observation checks are gathered as facet-invariants-intact says, and a test moved to another namespace keeps its name."
  {:evidence "round" :owner nido-test :reads [nido-test] :kind "guarantee" :source "judged"})
