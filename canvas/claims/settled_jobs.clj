(ns canvas.claims.settled-jobs
  "The claims bounding what the core's writer holds of its Jobs: a settled Job — ended, no Attempt
   of it awaited — holds only what a reader of a settled Job reads. Before, every Job ever opened
   stayed in its stream's state whole, so the writer's state grew with every test suite and check
   run (5,100 Jobs on the mothership's operator stream, 4,288 of them test suites).

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.agent :as agent]
            [canvas.core.domain :as domain]))

(Claim settled-job-sheds-its-payload
  "Once a Job is settled — ended with no Attempt of it awaited — its stream's state holds no executor payload of it (its spec's instructions, argv and MCP servers), which nothing runs again and no reader outside the core is served; every other field stays as it was."
  {:evidence "test" :owner domain/core-domain :reads [domain/job-settled? domain/settle-events domain/served] :kind "guarantee" :source "judged"})

(Claim settled-clients-bounded
  "Of its settled client Jobs, a Session's service Jobs aside, and the core's own rebases, a stream's state holds the newest hundred to settle, both kinds counted together; an older one leaves it, its AccountingRow its record, and the one a transaction settles is held after it. No other Job of a workstream's conductor or units leaves it. What the stream holds to know which of these settled Jobs it keeps retains those hundred ids and no other, whatever collection backs it, so its memory does not grow with the settled Jobs it has ever had."
  {:evidence "test" :owner domain/core-domain :reads [domain/settle-events domain/evolve] :kind "guarantee" :source "judged"})

(Claim settling-is-the-folds
  "Settling is derived at a transaction's end after its AccountingRows, by step and by the fold over the log's facts alike, and written as no fact: a replay of the log holds what the writer held, an older release replaying it holds every Job whole, and every Job held keeps the :started ordinal it had when none left."
  {:evidence "test" :owner domain/core-domain :reads [domain/settle-events domain/step domain/fold] :kind "guarantee" :source "judged"})

(Claim late-facts-of-a-retired-job
  "A fact moving a Job its stream no longer holds folds to the state unchanged and never makes the Job again; a command reporting on it is refused, save a meter of an Attempt's end, which amends its AccountingRow."
  {:evidence "test" :owner domain/core-domain :reads [domain/evolve domain/decide domain/accounting-events] :kind "guarantee" :source "judged"})

(Claim retired-job-id-never-reused
  "An id a Job on a stream had is never another Job's on that stream, retired or not: opening or starting a Job is refused as :job-exists where the stream holds a Job by that id or the writer finds an AccountingRow of one there, so a row and every late report naming the id stay the first Job's."
  {:evidence "test" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim opener-reads-a-retired-job
  "An opener that finds its Job not held — held when it last read it, or never yet read — reads how it ended from its AccountingRow, and gives up as unreachable only when neither the Job nor a row of it is found."
  {:evidence "test" :owner agent/launch! :reads [agent/launch!] :kind "guarantee" :source "judged"})
