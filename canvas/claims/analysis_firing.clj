(ns canvas.claims.analysis-firing
  "The claims the analysis-firing design (workstream ws-20261130-77d50f) commits nido to, declared
   where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :refer [dispatch-claims!]]
            [canvas.coordinator.source.core :refer [source-queue]]
            [canvas.review.core :refer [enqueue! settle!]]
            [canvas.tasks.nido-review :refer [queue-analysis! queue-record-analysis!]]
            [canvas.tasks.nido-workstream :refer [run-record*]]))

(Claim a-fire-outlives-an-unreachable-core
  "An analysis envelope a dispatch pass claims while the core is unreachable stays claimed, and every later pass dispatches it again until a dispatch of it returns, when it is retired, whether or not that dispatch started a run; every dispatch of it carries the one identity the queue gave it, so once the core admits a run of it, it has started exactly one analysis run, and a dispatch whose answer was lost after the core admitted the run is answered with that run rather than starting another. Nothing is put back into the queue for it."
  {:about [dispatch-claims! source-queue enqueue!] :evidence "round"})

(Claim firing-to-record-is-tested
  "bb nido:test holds a test that begins at a loop's termination: it ends a diff loop and a record loop through their commands with the review engine stubbed to a terminal outcome, and settles an open orphan through settle!; it then runs the intake host's dispatch pass, dispatch-claims!, against the core the suite runs against, records a :review-analysis on each run that started as its turn would through run-record*, and asserts each holds a :review-analysis record naming the terminated loop's run id — once with the core reachable at the first pass, and once with it unreachable at the first pass, after which the test asserts every analysis envelope is still claimed and no analysis run exists, and reachable at a later pass."
  {:about [queue-analysis! queue-record-analysis! settle! dispatch-claims! run-record*] :evidence "round"})
