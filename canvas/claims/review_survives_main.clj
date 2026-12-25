(ns canvas.claims.review-survives-main
  "The claims that keep an implementation review standing when main moves under the change it saw,
   declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.review.implementation :refer [review-implementation]]
            [canvas.tasks.nido-land]))

(Claim a-change-is-the-commits-it-was-read-at
  "change answers a change as two commits, the one it left main at and the one its working copy is once jj has snapshotted it, so an edit nobody has committed is part of the change it answers."
  {:evidence "round" :owner canvas.review.implementation/change :reads [canvas.review.implementation/change] :kind "guarantee" :source "judged"})

(Claim an-outcome-names-the-commits-its-review-read
  "review! keeps its outcome with the two commits of the change as its last reading took them."
  {:evidence "round" :owner canvas.review.implementation/review! :reads [canvas.review.implementation/review!] :kind "guarantee" :source "judged"})

(Claim a-lens-answers-only-for-the-tree-it-searched
  "The outcome review! keeps says the lens answered only when the lens's last answered search was of the tree of the tip that outcome names, on the base it names."
  {:evidence "round" :owner canvas.review.implementation/review! :reads [canvas.review.implementation/review!] :kind "guarantee" :source "judged"})

(Claim a-review-stands-where-its-replay-gives-the-change
  "outcome-of takes a readable outcome for one of the change it is asked about exactly when jj, replaying the commits that outcome names onto the commit the change left main at, meets no conflict at the replayed tip and leaves there the very tree the change's tip has: every path, its content byte for byte, its executable bit and its symlink target."
  {:evidence "round" :owner canvas.review.implementation/outcome-of :reads [canvas.review.implementation/outcome-of] :kind "guarantee" :source "judged"})

(Claim the-newest-standing-outcome-answers
  "Of the readable outcomes that stand for the change, outcome-of answers the newest, unless an unreadable one stands in its way [an-outcome-that-may-be-newer-is-never-skipped]."
  {:evidence "round" :owner canvas.review.implementation/outcome-of :reads [canvas.review.implementation/outcome-of] :kind "guarantee" :source "judged"})

(Claim an-outcome-that-may-be-newer-is-never-skipped
  "outcome-of answers :unreadable, with no lens and no verdict, when an outcome no older than the newest that stands for the change cannot be read, or names commits jj could not replay while the paths it touched include every path the change touches. The answer carries :unanswered, what jj said, exactly when every outcome it names is one whose commits jj was not found to have lost, so that asking again may tell."
  {:evidence "round" :owner canvas.review.implementation/outcome-of :reads [canvas.review.implementation/outcome-of] :kind "guarantee" :source "judged"})

(Claim a-replay-is-seen-by-nobody
  "The replay outcome-of makes leaves the repository's operation log, its visible commits, its bookmarks and every workspace's working copy as they were."
  {:evidence "round" :owner canvas.review.implementation/outcome-of :reads [canvas.review.implementation/outcome-of] :kind "guarantee" :source "judged"})

(Claim the-landing-asks-by-the-change-it-lands
  "claims-check takes the review outcome it holds a landing to from outcome-of, asked with the change the tree being landed holds."
  {:evidence "round" :owner canvas.tasks.nido-land/claims-check :reads [canvas.tasks.nido-land/claims-check] :kind "guarantee" :source "judged"})

(Claim the-landing-wants-an-answered-lens
  "claims-check answers 0 only when outcome-of answers it an outcome whose lens answered, which no outcome and an :unreadable one are not. Without one it refuses the change, save where the outcome is :unanswered and nothing else refuses the change: there it answers 2, a question not answered."
  {:evidence "round" :owner canvas.tasks.nido-land/claims-check :reads [canvas.tasks.nido-land/claims-check] :kind "guarantee" :source "judged"})

(Claim a-review-standing-answers-for-no-claim
  "Whatever outcome stands for the change, claims-check refuses while a guarantee the change put at stake is, at the digests it has on the tree being landed, unjudged, or failing without having failed at the change's base already."
  {:evidence "round" :owner canvas.tasks.nido-land/claims-check :reads [canvas.tasks.nido-land/claims-check] :kind "guarantee" :source "judged"})

(Claim a-defect-only-newer-main-makes-is-the-tests-to-find
  "A defect that exists only in a reviewed change together with main's code newer than the review read, and that no claim reads, is left to the landing's test run: the review's lens searched the change on an older main and is not asked again because main moved."
  {:evidence "round" :owner review-implementation :reads [review-implementation] :kind "assumption" :source "judged"})
