(ns canvas.claims.review-in-core
  "The claims the review-in-core design (workstream ws-20261126-da4bc4, design at entry 99) commits nido to:
   a review loop's claim, stream and history live in the core. Each Claim's name is the claim's id,
   its docstring the statement, and its :about the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.agent :refer [coordinator-agent]]
            [canvas.coordinator.record.activity :refer [record-activity]]
            [canvas.coordinator.record.trend :refer [record-trend]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.view.activity :refer [view-activity]]
            [canvas.coordinator.view.runs :refer [view-runs]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.feed :refer [core-feed]]
            [canvas.core.store :refer [core-store]]
            [canvas.review.core :refer [review-frontend review-reconcile review-replay]]
            [canvas.review.tree :refer [review-tree]]
            [canvas.tasks.nido-review :refer [nido-review]]
            [canvas.tasks.nido-runs :refer [nido-runs]]))

(Claim review-claim-in-core
  "A workstream's review claim is a fact of its core state, decided by the core's one writer: at most one unexpired claim at a time; a taker whose kind and target equal the holder's is answered with the holder's run-id; any other taker is refused; a claim not renewed before its lease ends no longer holds. A test against a core store opened in a temporary directory has two concurrent callers take one workstream's claim and finds one granted and the other answered with its run-id or refused."
  {:about [core-domain record-activity] :evidence "round" :reads [core-domain record-activity] :kind "guarantee" :source "judged"})

(Claim same-work-joins-other-refused
  "A loop verb resolves its workstream once, takes that workstream's review claim before its first round, and its rounds append only to the workstream whose claim it holds; where no workstream resolves, or the core cannot answer the resolution or the claim, it stops without running a round. A loop reckons its deadline as one lease from the moment it sent its last take or renewal the core granted, so its deadline never falls after the expiry the core granted, however late the answer arrived; once that deadline passes it ends the agents it launched and runs no further round. A caller answered with the holder's run-id follows that loop's stream until it ends and answers the status its stream ends with; a refused caller runs nothing. One case is accepted outside this promise: a loop process frozen past its lease while agents it launched keep running."
  {:about [nido-review record-activity] :evidence "round" :reads [nido-review record-activity] :kind "guarantee" :source "judged"})

(Claim generation-waits-for-no-review
  "Opening a generation is decided against the same workstream state as the review claim, and is refused while a claim holds."
  {:about [core-domain record-workstream] :evidence "round" :reads [core-domain record-workstream] :kind "guarantee" :source "judged"})

(Claim loop-has-its-own-stream
  "A loop opens a loop stream of its own before its first round and appends there as a record every event it emits while the core can be reached. It ends the stream with its terminal status once everything it emitted has reached the stream; a loop some of whose events did not reach it, because the core could not be reached, leaves it unended for [dead-loop-ends-by-lapse]. A baseline re-survey run inside a design review is part of that review's run: it opens no stream, and every event it emits while the core can be reached is appended to the design review's stream as a re-survey record, which the design review's own report does not fold. A loop stream admits nothing but its own commands."
  {:about [core-domain review-frontend nido-review] :evidence "round" :reads [core-domain review-frontend nido-review] :kind "guarantee" :source "judged"})

(Claim append-cost-bounded
  "A record append writes the record's content once, by (stream, seq); the stream's stored state, its summary and its feed message carry no record content — only its record count and the seq of its newest record of each kind, which a reader fetches from the records table — so none of them grows with the number or the size of the records already on the stream. A test or measurement appends a record of fixed size after progressively more and larger records and shows the commit's size flat."
  {:about [core-store core-domain core-feed] :evidence "round" :reads [core-store core-domain core-feed] :kind "guarantee" :source "judged"})

(Claim row-label-from-core
  "A row's working label and round progress come from the workstream's review claim and its loop stream's newest progress record, and the row is recomputed when the core's position for either moves or the holding claim's lease ends; no run-directory file, and no mtime of the workstream directory, its runs/ directory or a run directory, enters it."
  {:about [view-activity coordinator-work] :evidence "round" :reads [view-activity coordinator-work] :kind "guarantee" :source "judged"})

(Claim history-read-from-core
  "What a loop did is read back from its loop stream in the core by every reader of it: the runs list, runs:show, trend, replay, prompt-shape's variants, the record judge's account of the earlier runs it continues, amend:append's reading of a stopped loop, the diff loop's reading of the last review's layers, the analysis hand-off's test that a loop left something to analyse, the dashboard's review detail, a joined or attaching caller's reading of the holder's terminal status, and probe's choice of a past loop's target; once the old loops are imported, nothing but that one-time import reads run.edn or report.json, and neither a harness skill nor a line nido prints points a reader at a report.json."
  {:about [view-runs nido-runs review-frontend record-trend review-replay] :evidence "round" :reads [view-runs nido-runs review-frontend record-trend review-replay] :kind "guarantee" :source "judged"})

(Claim old-loops-imported
  "Every loop run directory that held a report.json before the switch, whose recorded worktree belongs to a registered project, is imported once, in one commit, as an ended loop stream of that project carrying its report's kind, status, rounds and end time. It names the workstream whose ledger cites the run, and names none where no ledger does: the import is the only opener of a loop stream that names no workstream, and a new loop that resolves none is refused. Importing again adds nothing."
  {:about [core-domain view-runs] :evidence "round" :reads [core-domain view-runs] :kind "guarantee" :source "judged"})

(Claim entries-name-the-loop
  "A ledger entry a loop appends names its loop by run-id and never by a run-directory path, and what a reader shows of that entry beyond its content it reads from the loop's stream."
  {:about [nido-review record-workstream] :evidence "round" :reads [nido-review record-workstream] :kind "guarantee" :source "judged"})

(Claim dead-loop-ends-by-lapse
  "A loop stream left unended, by a dead loop or by a loop that ended while the core could not be reached, is ended as abandoned only once no unexpired claim names its run. A reading tree is removed only once the loop stream of the run it was read for has ended and no unexpired claim names that run; a re-survey run inside a design review reads for the design review's run."
  {:about [review-reconcile review-tree] :evidence "round" :reads [review-reconcile review-tree] :kind "guarantee" :source "judged"})

(Claim no-loop-lock-files
  "A review loop, and every agent it launches, writes no run.edn and no report.json, takes no lock under ~/.nido/runs and takes no activity lock file. Its run directory keeps artifacts its agents write: each round's prompt, schema, output and log, and the reading tree. No reader takes a loop's status, progress or history from them. The reads kept on purpose are reads of the agents' own work: reconcile, settling a dead loop, takes a recent agent write there as a fixer still at work and reads the fixer's transcript; probe reads recorded prompts and schemas; a round reads its own output; runs:show shows a log tail."
  {:about [nido-review coordinator-agent record-activity] :evidence "round" :reads [nido-review coordinator-agent record-activity] :kind "guarantee" :source "judged"})
