(ns canvas.claims.implementation-review
  "The claims the implementation review's verb commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.pipeline :as position]
            [canvas.core.buffer :refer [core-buffer]]
            [canvas.coordinator.record.trend]
            [canvas.platform.jj]
            [canvas.review.implementation]
            [canvas.tasks.nido-envision]))

(Claim the-review-runs-the-chosen-reviewer
  "review-cmd has the change judged and its lens run by the reviewer review-launch's reviewer-for chooses from the command line's :reviewer as the override and the project's configured :reviewer, so a project's configured reviewer runs whenever the command line names none."
  {:evidence "round" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim a-passing-review-exits-clean-only-once-recorded
  "review-cmd invoked for a workstream exits 0 only once the workstream has taken its :review entry: an append that is refused or throws ends the verb with exit 1, whatever the review found, so the pipeline never reads a pass it has no record of."
  {:evidence "round" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim an-implementation-review-is-a-diff-run
  "figures reads a finished implementation review on the fabric — a loop stream whose run id begins fabric-review- — as a :diff run, its :agent and :person statuses as handed, its :clean and :converged as converged, and anything else, :undecidable included, as failed; so every such review counts in the review trend beside the diff loops before it."
  {:evidence "round" :owner canvas.coordinator.record.trend/figures :reads [canvas.coordinator.record.trend/figures] :kind "guarantee" :source "judged"})

(Claim the-review-claim-is-held-until-its-entry-is-recorded
  "review-cmd invoked for a workstream appends the review's :review entry while it still holds the workstream's review claim, so no review that starts after it can record its outcome before this one's lands, and the newest :review entry is always the newest review's."
  {:evidence "round" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim a-review-owing-the-agent-holds-the-landing
  "of places a standard workstream whose newest implementation review standing in its trail, written after its newest build, ended :agent at :review-owed, next :address-findings in :working-copy mode — above QA owed and every position whose next action is a landing, whatever its grants or its landing declaration say, and below only what already closes the workstream, has it wait on an answer or on open findings, or sends it back to an earlier stage, a failed QA walk among them, which owes a build and leaves that review to be owed again — so no Land is offered while what the review found is the agent's to settle."
  {:evidence "round" :owner position/of :reads [position/of] :kind "guarantee" :source "judged"})

(Claim a-review-ends-its-stream-whether-it-returns-or-throws
  "review-cmd ends its review's loop stream with a terminal status before it lets the review claim go, whether the review returned — with the review's status — or threw — :failed — trying an end the core refuses again for up to three minutes; past that it says so and lets the claim go, leaving the stream to intake's sweep (a-dead-reviews-stream-is-ended), so it never hangs on a core it cannot reach and no stream it opened reads as running for ever."
  {:evidence "round" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim conductor-told-the-review-owed
  "At :review-owed the conductor is told to have the unit holding the change settle what the :review names — add each missing claim to the design, account for or privatize each public function, amend or argue each disputed claim — then run nido:review:loop again, and to direct no landing; never to record a :findings-resolved. On a drain's slice, which holds no design, what is settled is told instead as recording what its drain's recipe does not cover as a misfit and writing no design of its own; the rest is the same."
  {:evidence "round" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})

(Claim conductor-told-the-findings-open
  "At :findings-open the conductor is told to have the unit holding the change fix each open :findings item and record its resolution — a :findings-resolved naming the round, the items and what resolved them — the workstream held until every item of the round is resolved and the implementation review owed after; never the implementation review's gaps."
  {:evidence "round" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})

(Claim a-claim-goes-to-the-fixer-only-once-the-base-has-answered
  "review-cmd's review sends a claim failing at the tip to the fixer only once the base has answered for it — it held at the base, or the change introduced or redefined it. A claim a drain slice's batch holds the change to [a-slice-is-judged-on-its-batch] is the one exception: mending what already fails on main is that slice's work, so it goes to the fixer whatever the base did, and the base is not asked. Any other claim the base could not classify, its reading failed or its judge silent, is repaired by nobody, asked of the base again the next round, and, while still unanswered when the review can do no more, ends the review :stalled naming it — never treated as a regression, never as main's."
  {:evidence "round" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim an-instance-of-main-s-generic-is-asked-of-main
  "An instance of a generic main states just as the change does, which the reading of main over the change's files does not hold, is not taken for the change's own: review-cmd's review asks main's whole code about it as about any other claim, so one that fails there too is main's, and it is the change's to repair only where it held on main or main's whole code has no such instance. And a failing verdict that read the namespace an instance is about is a refutation the review acts on — it does not go back to the judge as one given before its code existed."
  {:evidence "test" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim a-base-reading-holds-the-base-source
  "materialize-files! writes, beside the files it is named, every file the revision holds under the dirs it is handed, byte for byte, and links nothing in place of a top-level directory among them. Implementation review's base reading hands it the spec dirs and the source-dirs of the base's own deps.edn — the string entries of its top-level :paths, each a directory below the tree's root; an alias keyword among the :paths, an alias's paths, a local dependency and the root itself are outside it — so a base reading holds every file the base holds under those directories beside the change's files, whatever they require and however they write it, and a base reading of a Lexicon vocabulary whose shapes live under them finds every shape its base listed."
  {:evidence "round" :owner canvas.platform.jj/materialize-files! :reads [canvas.platform.jj/materialize-files!] :kind "guarantee" :source "judged"})

(Claim a-judgement-stands-only-under-the-rule-it-read
  "A judge's verdict on a claim it was shown something raised against is traced, beside what the claim reads, at the digest of the judge's rule for what was raised, which every reading carries as a node; the failing evidence that verdict puts on each finding is traced at it too. So when the rule's words change, review-cmd asks the judge again of exactly those claims, and of no claim judged with nothing raised. A verdict recorded with a finding open against the claim when it was given — raised before it and answered by no failing evidence before it — and no such trace does not stand: the claim is the judge's again, live or failed, shown those findings again."
  {:evidence "round" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim a-judge-is-shown-its-own-answers-as-its-own
  "What review-cmd's judge is shown as raised against a claim is what another raised. Its own earlier failing answers that stand open are all shown, newest first and the same words once, named as a judge's earlier answers and no outside objections, each point any of them makes to be checked afresh. So a verdict that the claim holds, which answers every one of them, answers none the judge was not shown."
  {:evidence "test" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim a-ruling-is-weighed-never-obeyed
  "Where the newest answer a drain's coordinator gave to a misfit of a slice disputes the instance, review-cmd's review of that slice shows the judge what the coordinator said beside the claim, whenever it asks the judge of it, as a statement to check in the project files it cites and against the claim as it now reads. The judge's own verdict decides: a ruling passes no claim, clears no finding and settles no status."
  {:evidence "test" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim a-change-owes-the-names-it-took-the-answer-from
  "When main's design could be read at the commit the change left main at — over the source directories below its root that main's own deps.edn names in its top-level :paths there and, in a design nido holds, the code that design names under a directory only an alias's :extra-paths adds, the one choice of code every reading over a design makes, so a directory whose last source the change deleted is read — converge-cmd owes a change, of the names its design mentions that nothing answers to, exactly those main's design answered there — a name whose code the change deleted or moved away among them. Main's design answered a name when its reading there carries code by it — a digest or a realization — or, in a design nido holds, when it mentions the name anywhere and does not leave it unanswered. A name main's design already left unanswered there is main's, printed as such and owed by no change; any other is the change's own, for code not written yet, and waits on the build."
  {:evidence "round" :owner canvas.tasks.nido-envision/converge-cmd :reads [canvas.tasks.nido-envision/converge-cmd] :kind "guarantee" :source "judged"})

(Claim an-argument-at-stake-is-judged
  "review-cmd's review asks the judge of every argument at stake that no verdict answers — one for a claim at stake or the obligation such a claim names, one the change wrote or rewrote, or one a claim at stake is due for — and of one a finding stands against with no failing verdict beside it; a claim due only because such an argument does not stand is never the person's to accept, and the change is not clear while any is unjudged."
  {:evidence "round" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim an-unjudged-premise-waited-on-is-judged
  "review-cmd's review follows every unmet premise from the claims at stake, at any depth, within one reading, and asks the judge of each one it reaches that is due only for want of a verdict, so a claim at stake never waits on a premise nothing asks to be judged."
  {:evidence "round" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim a-refuted-premise-waited-on-is-asked-again
  "review-cmd's review asks the judge again, until it answers and then no more that run, of each claim judged failing or with a finding open against it — a computed one too, but one only its rule answers fails — that a claim at stake which does not itself fail on main waits on, at any depth, where that premise fails on main too or is not at stake: a verdict that it holds lets what waits on it stand, and one that it fails leaves both as they were."
  {:evidence "test" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim a-disputed-claim-goes-back-to-the-judge
  "review-cmd's review asks the judge again, once a run, of a claim the fixer disputed, showing the judge the fixer's why beside what was raised against it, before the claim is the agent's: the judge's verdict on the code as it is now decides, and the claim is routed to the agent as disputed only if the judge refutes it again."
  {:evidence "round" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim a-claim-the-repair-did-not-reach-goes-back-to-the-judge
  "review-cmd's review asks the judge again, once a run, of a claim the fixer was handed and did not dispute whose failing evidence still stands after the repair, whatever the fixer wrote of it or edited for another claim, so a claim the code already bears out never ends a review as failing on a verdict nobody read again."
  {:evidence "test" :owner canvas.tasks.nido-envision/review-cmd :reads [canvas.tasks.nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim a-move-exempts-only-a-name-one-statement-holds
  "agenda, which says what a review's change put at stake, reads a claim the change wrote under another id as main's claim, only moved and not the change's own, only where exactly one statement holds the claim's name in main's design and exactly one in the change's, at the same digest. Statements are counted, not their ids, and a computed obligation is none. A name several statements hold at either end exempts no claim, so a claim the change brought is never left off what it put at stake."
  {:evidence "test" :owner canvas.review.implementation/agenda :reads [canvas.review.implementation/agenda] :kind "guarantee" :source "judged"})
