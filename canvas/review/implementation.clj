(ns canvas.review.implementation
  "Self-spec: the implementation review — what a change put at stake in the design, judged into the
   fabric — and which review's outcome is an outcome of the change a landing holds."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.jj :as jj]
            [canvas.session.commit-gate :as commit-gate]
            [fukan.common.typing.malli]))

(Module review-implementation
  "The implementation review on the project's fabric: the readings of a change's base and tip, what
   differs between them and so is at stake, who must act on each item, the judge, lens and fixer it
   runs, and the outcome it leaves for the landing to read.

   A change is the pair of commits it was read at, the one it left main at and its tip, and a
   review's outcome is kept under the pair it read. HIDES how an outcome is matched to a change
   that has since been moved onto a newer main — a replay of the reviewed commits, in jj, that
   nothing else in the repository sees — and the files outcomes are kept in."
  (Operation change
    "The change a worktree holds, read at one instant: the commit it left main at, the commit its
     working copy is once snapshotted, and every path that differs between the two."
    {:signature [:=> [:catn [:worktree :string]]
                 [:map [:base :string] [:tip :string] [:files [:vector :string]]]]
     :delegates [jj/jj!]})
  (Operation path-ns
    "The namespace a source file declares by its place under a source root, or nil."
    {:signature [:function [:=> [:catn [:path :string]] [:maybe :string]]
                 [:=> [:catn [:roots [:sequential :string]] [:path :string]] [:maybe :string]]]})
  (Operation file-ns
    "The namespace a Clojure file declares by its place, under a source root or outside every one,
     or nil when it is no Clojure file."
    {:signature [:function [:=> [:catn [:path :string]] [:maybe :string]]
                 [:=> [:catn [:roots [:sequential :string]] [:path :string]] [:maybe :string]]]})
  (Operation goal-id
    "The id of a change's goal on the intent plane: that what it touched is kept true."
    {:signature [:=> [:catn [:worktree :string]] :string]})
  (Operation change-facts
    "The facts that make the claims given wanted for the change."
    {:signature [:=> [:catn [:worktree :string] [:keeps [:sequential :string]]]
                 [:map-of :string [:vector :map]]]})
  (Operation agenda
    "What the change put at stake, off its base and tip readings: the claims whose digests differ,
     and the public functions it leaves unaccounted for."
    {:signature [:=> [:catn [:base :map] [:tip :map] [:changed-nss [:sequential :string]]
                      [:code-nss [:set :string]]]
                 [:map [:claims [:vector :string]] [:unaccounted [:vector :string]]]]})
  (Operation read-change!
    "The change in a worktree read on the fabric at both ends, with its agenda, or why it could not
     be read."
    {:signature [:=> [:catn [:ctx :map]] :map]}
    (Claim a-routed-tip-was-read-over-the-ledger
      "The tip read-change! answers was read over the project's fabric ledger, and the workstream's
       when it is given one, whether or not the change put anything at stake. The readings its
       agenda is taken from, at the base and at the tip, are read over none, and nothing they say of
       a claim's status is answered."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim code-a-held-design-names-is-read-wherever-it-lives
      "When a design nido holds names code that no top-level :paths root of the project's deps.edn
       holds and a root only an alias's :extra-paths adds does — a test, say — read-change! reads
       that code's file at the tip and, as main held it, at the base. A file of such code the change
       edited or deleted is read at the base too, so every claim that read its functions is on the
       agenda, as it is for code under a :paths root. No other file of such a root is read, and none
       of that code's functions is owed an element."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation route
    "Who must act on each item at stake: the judge, the fixer, the workstream's agent or the person."
    {:signature [:=> [:catn [:reading :map] [:agenda :map] [:run :map]] :map]}
    (Claim every-reason-the-agent-is-owed-one-can-be-recorded
      "Every :why that route can give an item it routes to the workstream's agent is one the :review
       entry's contract accepts, so no review is refused its record for the reason it names."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation lens-prompt
    "What the lens is asked about the change."
    {:signature [:=> [:catn [:reading :map] [:agenda :map] [:base :string]] :string]})
  (Operation lens-findings
    "The lens's defects read against the tip: the claims it raised, the claims it found missing, and
     how many named neither."
    {:signature [:=> [:catn [:reading :map] [:defects [:sequential :map]] [:at :any] [:token :string]] :map]})
  (Operation lens!
    "The defects the lens finds in the change, or nil when it answered nothing."
    {:signature [:=> [:catn [:ctx :map] [:reading :map] [:agenda :map]] [:vector :map]]})
  (Operation fix-prompt
    "What the fixer is asked to repair, and in which files."
    {:signature [:=> [:catn [:reading :map] [:items [:sequential :map]] [:allowed [:sequential :string]]
                      [:project :any]] :string]})
  (Operation fix!
    "Have the fixer repair what the change broke, in the change's own files, kept as one commit."
    {:signature [:=> [:catn [:ctx :map] [:reading :map] [:items [:sequential :map]]] :map]
     :delegates [commit-gate/with-gate]})
  (Operation base-verdicts!
    "Whether each claim failing at the tip held where the change left main."
    {:signature [:=> [:catn [:ctx :map] [:ids [:sequential :string]] [:judge [:maybe fn?]]] :map]})
  (Operation held-by-findings
    "The at-stake claims a finding alone holds back, when they are all that keeps the change from
     being clear; else none."
    {:signature [:=> [:catn [:reading :map] [:routed :map]] [:vector :string]]})
  (Operation judge-again!
    "Ask the judge of claims a finding alone holds back, showing it those findings, and record what
     it answers as evidence: the ids of what was recorded, and the claims it gave no verdict on."
    {:signature [:=> [:catn [:ctx :map] [:reading :map] [:ids [:sequential :string]]]
                 [:map [:recorded [:vector :string]] [:unanswered [:vector :string]]]]})
  (Operation pre-existing-path
    "Where a review lists the claims it found failing on main too."
    {:signature [:=> [:catn [:project :project/id] [:run :string]] :string]})
  (Operation outcome-of
    "The review outcome that stands for a change, read in a worktree whose repository holds it: the
     newest whose reviewed commits, replayed onto the commit the change left main at, give the
     change's tree; :unreadable when a newer one could be the change's and cannot be read, told
     apart where asking jj again may tell; nil when
     no review has seen the change."
    {:signature [:=> [:catn [:project :project/id] [:worktree :string] [:change :map]] [:maybe :map]]
     :delegates [jj/jj!]})
  (Operation unsearched
    "Why a review outcome, as outcome-of answers it, shows no defect search of the change as it is —
     there is none, a newer one cannot be read, or its lens answered nothing — or nil when it does."
    {:signature [:=> [:catn [:outcome [:maybe :map]]] [:maybe :string]]})
  (Operation rejudge!
    "Judge the claims a change's copy on a newer main leaves unjudged, once, and answer what stands
     open after it: the claims refuted, the claims the judge gave no verdict on, and whether the
     judge could be run at all."
    {:signature [:=> [:catn [:ctx :map]] :map]})
  (Operation review!
    "Review the change until it is clear or nothing more can be done here, and keep the outcome
     under the commits it read."
    {:signature [:=> [:catn [:ctx :map]] :map]
     :delegates [change read-change! route lens! fix! base-verdicts! lens-findings]})
  (Operation end-dead-loops!
    "End every review stream whose process is gone, answering the run ids ended."
    {:signature [:=> [:catn] [:vector :string]]}))
