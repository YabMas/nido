(ns canvas.claims.landing-under-way
  "The claims that keep a landing handed to GitHub from being made, failed or pushed over again.
   nido's own rebase moves a working copy and pushes nothing, so a pull request nido submitted can
   lack the copy's finished commit while it is in the merge queue: landing it again would refuse it
   for that commit, and the push that clears such a refusal would throw it out of the queue."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.landing :refer [on-its-way]]
            [canvas.core.buffer :refer [brief]]
            [canvas.core.domain :refer [evolve]]
            [canvas.integration.github :refer [merge-state]]
            [canvas.tasks.nido-workstream :refer [pr-land*]]))

(Claim merge-state-unread-is-an-error
  "merge-state answers :merged, :queued, :auto or :none only off an answer of GitHub's that gives the pull request's state and the commit its branch is at, which it answers as :head, and, for an open one, says whether it is in the merge queue; a request that fails, or an answer that does not say, is an :error."
  {:evidence "test" :owner merge-state :reads [merge-state] :kind "guarantee" :source "judged"})

(Claim on-its-way-by-the-record-and-github
  "on-its-way answers a landing as on its way only when both say so: the workstream's record — its newest :landing :submitted of that PR written after its newest :merged, :phase-gate, :reopened or :sent-back, with no :refused step and no :ejected of that PR written after it — and GitHub, which has the PR in the merge queue, set to auto-merge or merged; one set to auto-merge also has to hold the finished commit [a-commit-left-out-is-never-a-plain-success]. Where the record does not say so it answers nil without asking GitHub; where GitHub holds the PR no more it answers nil, so it is landed anew though nido never recorded its removal."
  {:evidence "test" :owner on-its-way :reads [on-its-way] :kind "guarantee" :source "judged"})

(Claim a-merged-pr-answers-only-for-itself
  "With no PR named, on-its-way answers a merged PR only on a workstream that records no other PR."
  {:evidence "test" :owner on-its-way :reads [on-its-way] :kind "guarantee" :source "judged"})

(Claim an-unread-queue-is-undecided
  "Where the record says a PR is on its way and GitHub's answer cannot be had, on-its-way answers :undecided, naming the PR and saying that nothing was done and nothing is to be pushed to it — never that it is on its way, and never nil."
  {:evidence "test" :owner on-its-way :reads [on-its-way] :kind "guarantee" :source "judged"})

(Claim a-commit-left-out-is-never-a-plain-success
  "Where the working copy has a finished commit the PR lacks, on-its-way answers :undecided for a PR only set to auto-merge, naming the commit and saying to push it and run the landing again, and answers a PR in the merge queue or merged as on its way with that commit as :left-out. Where whether the PR holds it cannot be read, the first is :undecided too, and the second carries why as :unread."
  {:evidence "test" :owner on-its-way :reads [on-its-way] :kind "guarantee" :source "judged"})

(Claim a-landing-under-way-is-not-made-again
  "Where the landing names a PR, pr-land* asks on-its-way before it reviews or reaches land!, and answers what on-its-way answers, :undecided included, having reviewed, landed and recorded nothing."
  {:evidence "test" :owner pr-land* :reads [pr-land*] :kind "guarantee" :source "judged"})

(Claim late-removal-fails-no-landing
  "The fold of a :landing entry whose step is ejected, appended while the :merge grant is held, adds the step to each open unit's :landing-refusals but does not mark the unit :landing-refused-under when a :queued step of the same PR, recorded while the unit was open, has a GitHub time (:event-at) later than the ejection's: a removal that a recorded add followed leaves the landing as it stood, however late the removal is recorded. An ejection with no time, or one of the add's own second, marks it."
  {:evidence "test" :owner evolve :reads [evolve] :kind "guarantee" :source "judged"})

(Claim submitted-clears-the-failures-before-it
  "The fold of a :landing entry whose step is submitted, or queued — its PR added to the merge queue, at a GitHub time (:event-at) no recorded ejection under :landing-refusals is later than, nor lacks —, appended while the :merge grant is held, takes off every mark that names that grant's landing failed — a unit's :landing-refused-under and a turn's :merge-occurrence — and keeps the unit's :landing-refusals and the turn's :ended-under-merge?; a queued step whose add a recorded ejection is later than takes off nothing, as late as it is recorded; a step refused or ejected, or a turn ended other than completed, after it marks the landing failed again, but for the ejection [late-removal-fails-no-landing] names."
  {:evidence "test" :owner evolve :reads [evolve] :kind "guarantee" :source "judged"})

(Claim an-opened-pr-is-pushed-in-the-landing-job
  "Where the landing a workstream is bound to is a pull request's and its ledger records one opened, a conductor's brief that directs a landing on hearing it granted, or as what the recipe owes, says to have the unit, in the same job and before pr:land, push the working copy's finished commit to the PR's branch where the PR lacks it and GitHub says the PR is not in the merge queue, and never to push to a PR in the merge queue or while that cannot be read. The direction that clears a refused landing has the push and pr:land in one job too, and never pushes to a queued PR. Bound to a landing that names no PR, no brief says to push one."
  {:evidence "test" :owner brief :reads [brief] :kind "guarantee" :source "judged"})
