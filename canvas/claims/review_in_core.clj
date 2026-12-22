(ns canvas.claims.review-in-core
  "The claims the review-in-core design (workstream ws-20261126-da4bc4, design at entry 99) commits nido to:
   a review loop's claim, stream and history live in the core. Each Claim's name is the claim's id,
   its docstring the statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.view.activity :refer [view-activity]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.feed :refer [core-feed]]
            [canvas.core.store :refer [core-store]]
            [canvas.review.tree :refer [review-tree]]))

(Claim review-claim-in-core
  "A workstream's review claim is a fact of its core state, decided by the core's one writer: at most one claim holds at a time; its holder taking it again is granted a renewal; any other taker is refused :claim-held, naming the holder and whether its kind and target equal the taker's (:same-work?), so a taker doing the same work can wait on the holder's run; and a claim holds until it is released or lapsed. Its lease is control's: control lapses a claim whose lease passed more than a grace ago by a :lapse-review-claim the writer decides against the lease control holds then, so a holder that renews before that lapse — even after its lease ran out — still holds it, and one that never renews loses it."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide canvas.core.domain/review-claim] :kind "guarantee" :source "judged"})

(Claim generation-waits-for-no-review
  "Opening a generation is decided against the same workstream state as the review claim, and is refused while a claim holds."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide canvas.core.domain/review-claim] :kind "guarantee" :source "judged"})

(Claim loop-has-its-own-stream-admits
  "A loop stream admits nothing but its own commands."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim append-cost-bounded
  "A record append writes the record's content once, content-addressed in the blob store, and the stream's folded state keeps only an index from each record's seq to its digest — a reader fetches the content by that digest — so the state and its summary carry no record content and grow with the number of records by one index entry each, not with their size."
  {:evidence "round" :owner core-store :reads [core-store canvas.core.store/commit! canvas.core.store/records] :kind "guarantee" :source "judged"})

(Claim append-cost-bounded-state
  "A stream's state holds of its records only their count and the seq of its newest record of each kind."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim append-cost-bounded-feed
  "A stream's feed message carries no record content: of the records on the stream it carries, for each distinct kind of them, the sequence number of the newest alone, so appending another record of a kind the stream already holds does not grow it, whatever that record's size."
  {:evidence "round" :owner core-feed :reads [core-feed canvas.core.feed/publish!] :kind "guarantee" :source "judged"})

(Claim row-label-from-core
  "A row's working label and round progress come from the workstream's review claim and its loop stream's newest progress record, and the row is recomputed when the core's position for either moves or the holding claim's lease ends; no run-directory file, and no mtime of the workstream directory, its runs/ directory or a run directory, enters it."
  {:evidence "round" :owner view-activity :reads [view-activity canvas.coordinator.view.activity/of canvas.coordinator.view.activity/Activity] :kind "guarantee" :source "judged"})

(Claim dead-loop-ends-by-lapse-tree
  "reap-ended! removes a reading tree only once the loop stream of the run it was read for has ended and no unexpired claim names that run; a re-survey run inside a design review reads for the design review's run. The one other removal is by hand, remove-reading!, which checks neither and is run only by a clutch's adopt or split, each refusing while any turn or session of the projects it moves runs, so no live loop's tree is taken from under it."
  {:evidence "round" :owner review-tree :reads [review-tree canvas.review.tree/reap-ended!] :kind "guarantee" :source "judged"})

(Claim old-loops-imported
  "core-domain opens a loop stream that names no workstream only for the import of loop runs from before the switch: a new loop that resolves no workstream is refused."
  {:evidence "round" :owner core-domain :reads [core-domain] :kind "guarantee" :source "judged"})
