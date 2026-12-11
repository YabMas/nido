(ns canvas.claims.review-in-core
  "The claims the review-in-core design (workstream ws-20261126-da4bc4, design at entry 99) commits nido to:
   a review loop's claim, stream and history live in the core. Each Claim's name is the claim's id,
   its docstring the statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.view.activity :refer [view-activity]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.feed :refer [core-feed]]
            [canvas.core.store :refer [core-store]]
            [canvas.review.core :refer [review-frontend review-reconcile]]
            [canvas.review.tree :refer [review-tree]]
            [canvas.tasks.nido-review :refer [nido-review]]))

(Claim review-claim-in-core
  "A workstream's review claim is a fact of its core state, decided by the core's one writer: at most one unexpired claim at a time; a taker whose kind and target equal the holder's is answered with the holder's run-id; any other taker is refused; a claim not renewed before its lease ends no longer holds."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide canvas.core.domain/review-claim] :kind "guarantee" :source "judged"})

(Claim same-work-joins-other-refused
  "A loop verb resolves its workstream once, takes that workstream's review claim before its first round, and its rounds append only to the workstream whose claim it holds; where no workstream resolves, or the core cannot answer the resolution or the claim, it stops without running a round. A loop reckons its deadline as one lease from the moment it sent its last take or renewal the core granted, so its deadline never falls after the expiry the core granted, however late the answer arrived; once that deadline passes it ends the agents it launched and runs no further round. A caller answered with the holder's run-id follows that loop's stream until it ends and answers the status its stream ends with; a refused caller runs nothing. One case is accepted outside this promise: a loop process frozen past its lease while agents it launched keep running."
  {:evidence "round" :owner nido-review :reads [nido-review canvas.tasks.nido-review/claiming canvas.tasks.nido-review/join-or-refuse!] :kind "guarantee" :source "judged"})

(Claim generation-waits-for-no-review
  "Opening a generation is decided against the same workstream state as the review claim, and is refused while a claim holds."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide canvas.core.domain/review-claim] :kind "guarantee" :source "judged"})

(Claim loop-has-its-own-stream
  "A loop opens a loop stream of its own before its first round and appends there as a record every event it emits while the core can be reached. It ends the stream with its terminal status once everything it emitted has reached the stream; a loop some of whose events did not reach it, because the core could not be reached, leaves it unended for [dead-loop-ends-by-lapse]. A baseline re-survey run inside a design review is part of that review's run: it opens no stream, and every event it emits while the core can be reached is appended to the design review's stream as a re-survey record, which the design review's own report does not fold."
  {:evidence "round" :owner review-frontend :reads [review-frontend canvas.review.core/open-sink! canvas.review.core/seal!] :kind "guarantee" :source "judged"})

(Claim loop-has-its-own-stream-admits
  "A loop stream admits nothing but its own commands."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim append-cost-bounded
  "A record append writes the record's content once, by (stream, seq), and the stream's stored state and summary carry no record content — a reader fetches it from the records table — so neither grows with the number or the size of the records already on the stream."
  {:evidence "round" :owner core-store :reads [core-store canvas.core.store/commit! canvas.core.store/records] :kind "guarantee" :source "judged"})

(Claim append-cost-bounded-state
  "A stream's state holds of its records only their count and the seq of its newest record of each kind."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim append-cost-bounded-feed
  "A stream's feed message carries no record content, so it does not grow with the number or the size of the records on the stream."
  {:evidence "round" :owner core-feed :reads [core-feed canvas.core.feed/publish!] :kind "guarantee" :source "judged"})

(Claim row-label-from-core
  "A row's working label and round progress come from the workstream's review claim and its loop stream's newest progress record, and the row is recomputed when the core's position for either moves or the holding claim's lease ends; no run-directory file, and no mtime of the workstream directory, its runs/ directory or a run directory, enters it."
  {:evidence "round" :owner view-activity :reads [view-activity canvas.coordinator.view.activity/of canvas.coordinator.view.activity/Activity] :kind "guarantee" :source "judged"})

(Claim entries-name-the-loop
  "A ledger entry a loop appends names its loop by run-id and never by a run-directory path, so what a reader shows of that entry beyond its content it reads from the loop's stream."
  {:evidence "round" :owner nido-review :reads [nido-review canvas.tasks.nido-review/append-review-entry! canvas.tasks.nido-review/review-event] :kind "guarantee" :source "judged"})

(Claim dead-loop-ends-by-lapse
  "A loop stream left unended, by a dead loop or by a loop that ended while the core could not be reached, is ended as abandoned only once no unexpired claim names its run."
  {:evidence "round" :owner review-reconcile :reads [review-reconcile canvas.review.core/end-dead-loops!] :kind "guarantee" :source "judged"})

(Claim dead-loop-ends-by-lapse-tree
  "A reading tree is removed only once the loop stream of the run it was read for has ended and no unexpired claim names that run; a re-survey run inside a design review reads for the design review's run."
  {:evidence "round" :owner review-tree :reads [review-tree canvas.review.tree/reap-ended!] :kind "guarantee" :source "judged"})

(Claim no-loop-lock-files
  "A review loop, and every agent it launches, writes no run.edn and no report.json, takes no lock under ~/.nido/runs and takes no activity lock file. Its run directory keeps artifacts its agents write — each round's prompt, schema, output and log, and the reading tree — and no reader takes a loop's status, progress or history from them; what is read there is the agents' own work: a recent agent write and a fixer's transcript when settling a dead loop, recorded prompts and schemas, a round's own output, and a log tail."
  {:evidence "round" :owner nido-review :reads [nido-review canvas.tasks.nido-review/loop-cmd canvas.tasks.nido-review/run-context] :kind "guarantee" :source "judged"})

(Claim old-loops-imported
  "core-domain opens a loop stream that names no workstream only for the import of loop runs from before the switch: a new loop that resolves no workstream is refused."
  {:evidence "round" :owner core-domain :reads [core-domain] :kind "guarantee" :source "judged"})
