(ns canvas.claims.review-first
  "A change is reviewed as it is before its landing starts, whoever starts it.

   The landing's gate has always refused a change no review saw, but the order was kept by the
   conductor alone: a landing run by hand, from a session on no recipe or a worktree that is no
   session's, met the gate first and the review afterwards. The verb that lands now keeps it."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.review.implementation :refer [unsearched]]
            [canvas.tasks.nido-envision :refer [review-first!]]
            [canvas.tasks.nido-land :refer [land-cmd step-cmd]]
            [canvas.tasks.nido-workstream :refer [pr-land*]]))

(Claim a-landing-is-reviewed-before-it-starts
  "land-cmd given no revision, run in no landing Job and in a clutch that may land, asks review-first! of its worktree before it prepares the change or opens the :landing Job, so a landing waits for no slot of the merge lane while its review runs; what review-first! refuses prepares nothing, opens no Job and exits non-zero. A landing given a :rev, which the worktree need not hold, asks nothing and is the gate's to refuse."
  {:evidence "test" :owner land-cmd :reads [land-cmd] :kind "guarantee" :source "judged"})

(Claim a-workstreams-change-is-reviewed-before-it-lands
  "pr-land*, where the landing its workstream is bound to names a PR, the workstream records one, and the PR the command names, when it names one, is the workstream's own, and no landing handed to GitHub before is under way or undecided [a-landing-under-way-is-not-made-again], asks review-first! before it reads the working copy's finished commit and before land!; what review-first! refuses reaches no land!, and pr-land* throws it. Where that landing names no PR, pr-land* asks review-first! of the session's worktree before land!, which puts the change in the landing queue; what review-first! refuses reaches no land! and is thrown in the same way. In either case the refusal is appended as the landing's :refused step, save one made of a drain's slice while lane-pipeline's slice-held says it may not be landed, whose landing waits under its grant [a-held-slices-landing-waits-under-its-grant]; an append that is refused or throws is warned about, and changes neither the refusal nor that land! is not reached."
  {:evidence "test" :owner pr-land* :reads [pr-land*] :kind "guarantee" :source "judged"})

(Claim a-queued-change-is-reviewed-before-it-is-prepared
  "The :prepare step of step-cmd, in a clutch that may land, asks review-first! of the worktree before it reads the tip it lands, whenever no tip is fixed for that landing yet, so a review the change still needs runs outside the merge lane and what its fixer adds is part of what lands. What review-first! refuses prepares nothing: it ends the attempt :interrupted where review-first! says nothing was found out about the change, else :needs-work. A landing whose tip is already fixed asks nothing, and is the landing check's to refuse."
  {:evidence "test" :owner step-cmd :reads [step-cmd] :kind "guarantee" :source "judged"})

(Claim review-first-reviews-only-what-no-review-searched
  "review-first! answers nil without running anything when the outcome outcome-of answers for the change the worktree holds is one unsearched finds nothing missing in, and for a directory of no project. Otherwise it runs bb nido:review:loop on that worktree once, and answers nil only when that exits 0 and the outcome read again, for the change as the review left it, is one unsearched finds nothing missing in; anything else it refuses, with the way out, saying that nothing was found out about the change where no outcome can be read or the review ended short of a search of it with no item owed. It judges no claim and reads no verdict: whether the change is clear stays the gate's."
  {:evidence "test" :owner review-first! :reads [review-first!] :kind "guarantee" :source "judged"})

(Claim only-an-answered-lens-is-a-search
  "unsearched answers nil only for an outcome that is not :unreadable and whose lens answered, whatever that review found or left owed; for every other, no outcome included, it answers why."
  {:evidence "test" :owner unsearched :reads [unsearched] :kind "guarantee" :source "judged"})
