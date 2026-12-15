(ns canvas.platform.verdict
  "Self-spec: `nido.platform.verdict` — what the full verification of a commit of nido's main
   found, kept per commit where every reader of it looks: `bb nido:release`, which releases only a
   commit whose verdict is green, the nightly scheduled job, which runs the verification and reads
   what it recorded, and the verification itself, which bisects back to the newest green commit.

   On the floor because both a task and the core's scheduled job read it, and a record about a
   commit knows nothing of workstreams, clutches' services or how the suite runs."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [fukan.common.typing.malli]))

(Kind FailingTest
  "One test the full run failed: its namespace, the deftest when the suite's report named one
   (nil for a namespace that failed as a whole — it did not load, or its run did not finish), and,
   once bisected, the first commit between the newest green commit and the verified one at which it
   fails, or why it was not bisected.

   Later work keeps beside it whether a landing's selection skipped it, and the reason the selector
   gave; the map is open to that and to nothing else yet."
  [:map
   [:ns :string]
   [:test [:maybe :string]]
   [:first-failing {:optional true} [:maybe :string]]
   [:unbisected {:optional true} :string]])

(Kind Verdict
  "What one full verification of commit `:commit` of nido's main found, recorded at `:at`.
   :green — the full suite and the design check both exited 0. :red — the suite reported a failing
   test or exited non-zero, or the design check found a violation (exit 1); :failing names each
   failing test the suite reported. :undecided — the verification could not answer: its workspace
   could not be made, the suite ran out of its budget or did not run to an exit, or the design check
   could not decide (exit 2); :why says which. Only :green ever permits a release.
   :green-base is the newest commit before `:commit` holding a green verdict, the lower bound a red
   verdict's failing tests were bisected from — nil when none is recorded."
  [:map {:closed true}
   [:commit :string]
   [:at :int]
   [:verdict [:enum :green :red :undecided]]
   [:suite [:map {:closed true} [:exit [:maybe :int]] [:wall-ms [:maybe :int]]]]
   [:design [:map {:closed true} [:exit [:maybe :int]]]]
   [:failing [:vector FailingTest]]
   [:green-base [:maybe :string]]
   [:why {:optional true} :string]])

(Module platform-verdict
  "The verdicts of commits of nido's main: one per commit, the newest verification's, kept under
   the home of the clutch that verified it. A later verification of the same commit replaces its
   verdict whole.

   HIDES where a verdict is kept (one EDN file per commit under the home's verdicts/), how it is
   written so a reader never sees half of one (a temp file renamed into place), and how a commit
   given by any prefix of its id is resolved — it is not: a verdict is keyed by the full commit id."
  {:child [Verdict FailingTest]}
  (Operation record!
    "Keep `verdict` as the verdict of its commit, in the current clutch's home, replacing any
     earlier one; answer it."
    {:signature [:=> [:catn [:verdict Verdict]] Verdict]
     :delegates [clutch/current]})
  (Operation verdict-of
    "The verdict kept for full commit id `commit` in the current clutch's home, or nil when it has
     none or what is kept for it does not read as a Verdict."
    {:signature [:=> [:catn [:commit :string]] [:maybe Verdict]]
     :delegates [clutch/current]}))
