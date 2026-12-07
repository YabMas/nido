(ns canvas.review.core
  "Self-spec: the review loop's supporting modules — what it queues, caches, digests, reports,
   renders and prompts with."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.control :as control]
            [canvas.coordinator.record.state :refer [Path WorkstreamId]]
            [canvas.design.check :as design]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Kind Finding
  "One thing a review pass says is wrong, identified by what it is about rather than by when it
   was found — so the same finding raised twice by two passes is one finding, and a finding that
   survives a fix is recognisably the same one.")

(Kind ReviewReport
  "The live state of a review run: its layers, its rounds, and what each found. Written
   atomically as it goes, so a crashed run leaves a readable partial rather than nothing.")

(Module review-analysis
  "Queueing a finished review run for retrospective analysis.

   Part of every clutch: in the mothership the analysis is fired at the nido project's
   :review-analysis trigger, and in any other clutch at the reviewed project's, which the intake
   host's built-in triggers supply [daily-report-sweep-at-mothership].

   Best-effort by contract: the coordinator need not be running, because an envelope in the
   queue is picked up on the next drain — so a review run with the daemon down is analysed when
   it comes back rather than lost.

   `worth-analysing?` is the ONLY gate, and a run reaches it from two places — the loop's own
   exit and the reconciler that settles a run whose process died. A second gate at either call
   site is a second place for the exclusion list to be incomplete, which is how an orphan that
   read nothing came to buy a worktree and an hour of budget."
  (Operation payload
    "The envelope payload for one run's analysis, or for a backfill attempt of it, which then
     carries the attempt. Pure."
    {:signature [:=> [:catn [:run :map] [:attempt [:? :int]]] :map]})
  (Operation worth-analysing?
    "Whether a terminated run is worth an analysis session at all. Pure.

     Takes the run rather than its status alone, because three of the exclusions are facts about
     what the run DID: a dry run, an orphan that stopped before a reviewer answered for any
     target, and a record run none of whose rounds launched a judge."
    {:signature [:=> [:catn [:run :map] [:report? :boolean]] :boolean]
     :delegates [refusal]})
  (Operation refusal
    "The clause of the gate that refuses a run, or nil when none does — the gate itself, naming
     its reason, so a reader saying why a run went unanalysed keeps no second copy of the list.
     Pure."
    {:signature [:=> [:catn [:run :map] [:report? :boolean]] [:maybe :keyword]]})
  (Operation enqueue! "Queue one run's analysis."
    {:signature [:=> [:catn [:run :map]] [:maybe :any]]
     :delegates [worth-analysing? payload control/fire!]}))

(Module review-cache
  "What this workstream has already reviewed, keyed by the PATCH.

   Keyed by patch hash rather than by revision, which is the whole point: a rebase changes every
   revision id and changes no code, so a cache keyed on ids would re-review the entire stack
   after every reshape.

   An entry holds two things and only one of them is the skip: `:status`, of which `:converged`
   alone means do not look again, and `:answered`, what was decided about that patch. The second
   is worth recording whatever the status — the patch a next round comes back to is precisely
   the one that still owes something.

   `:status` has a middle value because convergence is earned by TWO readings that each left
   nothing owed: `:read-once` is one such reading, recorded so that a later run at identical
   content pairs with it rather than paying for a second fan-out of its own. It grants no skip."
  (Operation path "Where a workstream's review cache lives."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId]] Path]})
  (Operation read-cache "A workstream's cache, or an empty one."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId]] :map] :delegates [path]})
  (Operation converged? "Whether this exact patch has already converged — the only skip."
    {:signature [:=> [:catn [:cache :map] [:patch-hash :string]] :boolean]})
  (Operation read-quiet?
    "Whether a reading of this exact patch that left nothing owed is already on record — what a
     run asks before it GRANTS convergence, as `converged?` is what it asks before it skips."
    {:signature [:=> [:catn [:cache :map] [:patch-hash :string]] :boolean]})
  (Operation answered "The findings already settled against this patch."
    {:signature [:=> [:catn [:cache :map] [:patch-hash :string]] :any]})
  (Operation record
    "The cache with one patch's result folded in. Pure. The entry carries its own status, so a
     writer that does not say leaves a patch nothing will skip."
    {:signature [:=> [:catn [:cache :map] [:patch-hash :string] [:entry :map]] :map]})
  (Operation reopen
    "One patch's convergence revoked — `:partial`, keeping what the entry holds. Pure. This is
     the only thing that falsifies a convergence without the content moving: a run learning
     that something IS owed of a patch it was about to skip. `record` cannot express it, since
     a skipped target has no review to write an entry from. `:answered` survives, because those
     decisions are about this content and stay true of it."
    {:signature [:=> [:catn [:cache :map] [:patch-hash :string] [:at :string]] :map]
     :delegates [converged?]})
  (Operation write! "Persist the cache. Best-effort — a lost cache costs time, not correctness."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId] [:cache :map]] :any]
     :delegates [path]}))

(Module review-digest
  "Stable short identities for content."
  (Operation sha256-hex "The hex digest of a string."
    {:signature [:=> [:catn [:s :string]] :string]})
  (Operation short-id "The first characters of a digest — long enough to be unique in a stack."
    {:signature [:=> [:catn [:s :string]] :string] :delegates [sha256-hex]}))

(Module review-conformance
  "Design violations as review findings.

   The seam that puts fukan's verdict into the same loop as everything else, so a design
   violation is fixed the way a review finding is rather than through a separate ceremony."
  (Operation reading "The design violations in a worktree, as findings, and the checker's error
    when it could not decide in two attempts — a gap of the round, never a finding."
    {:signature [:=> [:catn [:project ProjectName] [:worktree Path]] :map]
     :delegates [design/check design/design-of]}))

(Module review-provenance
  "Which copy of the review loop's own code a run is executing, and which process is executing it.

   The counterpart of the report's target: the target pins the code under review, this pins the
   code that did the reviewing. Without it a finding about the loop cannot be told from an
   artefact of a stale invocation — a run eleven commits behind main reproduced four record
   defects those commits had already fixed, and nothing in it said so. The process is what a run
   that died is settled by: the settle runs elsewhere, later, and has nothing else naming the
   process that stopped."
  (Operation loaded-from
    "The source root the review namespaces came from, the commit it stands at, a hash of the
     machinery as loaded, how far that copy lags main and whether a commit holds it at all — and,
     given the tree under review, whether the copy predates its fork point and whether the reviewed
     branch changes the loop itself."
    {:signature [:function
                 [:=> [:catn] [:maybe :map]]
                 [:=> [:catn [:target-cwd [:maybe Path]]] [:maybe :map]]]})
  (Operation warning
    "One line saying why a run's machinery should not be trusted to be main's, or nil. Pure over
     `loaded-from`'s answer, so the loop's first line and the analysis headline say the same thing."
    {:signature [:=> [:catn [:machinery [:maybe :map]]] [:maybe :string]]})
  (Operation host
    "The process running the loop — its pid, its parent's pid and command — and what started it:
     the core turn it runs under, else the session it was invoked from."
    {:signature [:function
                 [:=> [:catn] :map]
                 [:=> [:catn [:session [:maybe :map]]] :map]
                 [:=> [:catn [:self [:maybe :map]] [:env [:maybe :map]] [:session [:maybe :map]]] :map]]})
  (Operation host-words
    "`host`'s answer as the words a settle line names a dead run's process by, or nil for a report
     that predates the stamp."
    {:signature [:=> [:catn [:host [:maybe :map]]] [:maybe :string]]}))

(Module review-report
  "The run's own record, built up event by event and written as it goes."
  {:child [ReviewReport]}
  (Operation init "A fresh report for a run about to start."
    {:signature [:=> [:catn [:opts :map]] ReviewReport]})
  (Operation with-judged-tree
    "The report naming the tree a record run's judges read — the directory, and the revision it
     holds — beside the worktree whose ledger the run amends, which is not that tree whenever the
     change is in it. The directory is often gone after the run; the revision is what remains."
    {:signature [:=> [:catn [:report ReviewReport] [:code-cwd Path] [:tree [:maybe :map]]]
                 ReviewReport]})
  (Operation with-working-copy
    "The report carrying what a record run found of its judged tree's working copy as it started —
     stale and healed, or stale and left for a person — or unchanged when it was not stale."
    {:signature [:=> [:catn [:report ReviewReport] [:healing [:maybe :map]]] ReviewReport]})
  (Operation with-subject
    "The report naming what a record run set out to judge, and what stood beside it on the ledger
     as it began — or unchanged when the run had none to name."
    {:signature [:=> [:catn [:report ReviewReport] [:subject [:maybe :map]]] ReviewReport]})
  (Operation with-settlement
    "The report's status and `:reason` read again off the terminal ctx once the design verdict's
     answers are folded in. The rounds and `:ended-at` stand; a report nothing sealed is left
     alone."
    {:signature [:=> [:catn [:report ReviewReport] [:final :map]] ReviewReport]})
  (Operation in-stack-order "Rows in the order the stack has them, bottom first."
    {:signature [:=> [:catn [:rows :any]] :any]})
  (Operation review-layers "One entry per review target."
    {:signature [:=> [:catn [:ctx :map]] :any]})
  (Operation stopped-on
    "What the run stopped ON, off its terminal context — the findings it gave up on, the
     questions it parked, and what was open and handed to nobody: the last warden's list, and
     what the last run left owed that the terminal round could place on no layer — as against
     :status, which is what it stopped AS.

     Public because two readers need the same answer: the report folds it in at
     :run-finalized, and the analysis payload carries it because a run dir is reclaimed
     long before an analysis of it is read."
    {:signature [:=> [:catn [:ctx :map]] [:maybe :map]]})
  (Operation ruled-not-dispatched
    "The terminal round's `fix` rulings no fixer was launched for, with the owning layer and the
     sweep each was ordered with — read off the launch record. A re-run re-rules the finding; the
     order is what it cannot re-derive. Public because the terminal lines read it as well as
     `stopped-on`."
    {:signature [:=> [:catn [:ctx :map]] [:vector :map]]})
  (Operation applied-reshapes
    "Every recut the run actually carried out, in round order.

     Over the report rather than over the terminal context, and that is the whole reason it
     exists: a context is rebuilt each round, so a fold made in round 2 is forgotten by the
     time a round 5 ends. The report is the only value that remembers the run."
    {:signature [:=> [:catn [:report ReviewReport]] [:sequential :map]]})
  (Operation coverage
    "How much of the stack the run READ — targets a reviewer opened, against targets
     carried from an earlier run's convergence.

     What a status is a status OF. `clean` over three targets out of eight and `clean` over
     all eight are the same word and different evidence, and every reader downstream of the
     run dir — a ledger entry, an analysis briefing — had no way to tell them apart.

     Over the report for the same reason `applied-reshapes` is: a skip is decided per round
     and the question is about the run."
    {:signature [:=> [:catn [:report ReviewReport]] :map]})
  (Operation stood-in
    "How many of the run's readings a stand-in made because the configured reviewer could not be
     run, per stand-in — a diff run's review rows and a record run's judge phases alike.

     Public because the run dir is reclaimed and the stand-in is recorded nowhere else: the
     `:review` entry and the analysis payload carry it, beside the unavailability that says no
     reviewer ran at all."
    {:signature [:=> [:catn [:report ReviewReport]] [:vector :map]]})
  (Operation in-flight
    "The round, and the phase within it, a report was still in when it was last written — nil
     for one whose run closed its own rounds.

     `some?` on it is `did this run end`, asked of the value rather than of :status. The phase
     is the part a later claimant acts on: every phase but `fix` reads the tree, and `fix`
     launches agents that rewrite it."
    {:signature [:=> [:catn [:report ReviewReport]] [:maybe :map]]})
  (Operation errored
    "The phase whose throw ended a run the loop closed, and what it said — nil for a run no
     phase of which threw.

     `in-flight`'s counterpart for a run that finalized, asking it the same first question —
     was it reading the branch or rewriting it. Public because two readers need it: the
     `:review` entry carries the message, and the analysis payload titles the run by the phase."
    {:signature [:=> [:catn [:report ReviewReport]] [:maybe :map]]})
  (Operation orphaned
    "The report forced terminal, for a run that stopped without writing one.

     The counterpart of finalizing where there is no terminal context to read: what the run
     stopped ON is the phase it was in rather than a judgement it reached. Dated when the run
     was last OBSERVED, never now — a dead run's ending is a fact about the run, and the
     reconciler's clock would date every orphan to whenever somebody next reviewed the branch."
    {:signature [:=> [:catn [:report ReviewReport] [:at :string]] ReviewReport]
     :delegates [in-flight]})
  (Operation interrupted
    "The report forced terminal BY THE RUN ITSELF, on being stopped — or nothing when it must be
     left to the reconciler instead.

     The other half of `orphaned`, and a different fact. An orphan is a run nobody can account
     for; an interrupt is a run saying it was told to stop, written from the shutdown hook while
     it still knows. Refused for a run that already ended, whose verdict this would discard, and
     for one stopped mid-repair — that one left the tree rewritten and a report still saying
     `running` is the only thing that tells the next claimant so. That one is stamped with the
     stop instead and left open, and `settled` seals it."
    {:signature [:=> [:catn [:report ReviewReport] [:at :string]] [:maybe ReviewReport]]
     :delegates [in-flight]})
  (Operation amend-judged-seq
    "The ledger entry the round's judge read, while the run is in its amend phase — the entry an
     amendment the run may already have appended supersedes, which a stop leaves the phase
     unable to say. nil when no amend is in flight."
    {:signature [:=> [:catn [:report ReviewReport]] [:maybe :int]]
     :delegates [in-flight]})
  (Operation settled
    "The report forced terminal by whoever settles a run that never wrote an ending:
     `interrupted`, at the moment its own hook stamped, when a person stopped it mid-repair, and
     `orphaned` otherwise. The label is the one fact a reader cannot recover afterwards — a
     person's decision and a crash leave the same report."
    {:signature [:=> [:catn [:report ReviewReport] [:observed-at :string]] ReviewReport]
     :delegates [orphaned]})
  (Operation recorded-ending
    "The report closed with the ending its run recorded on the workstream — the run's own
     `:review` — for a run that wrote that record and stopped before its stream ended. Its status,
     rounds and fix attempts are the record's: the report folded only what its stream kept."
    {:signature [:=> [:catn [:report ReviewReport] [:entry :map]] ReviewReport]
     :delegates [in-flight]})
  (Operation as-final
    "The loop's terminal value, rebuilt from the rounds a report folded, for a run that never
     returned its own — rulings joined back onto what they ruled, and the repairs each round
     landed. The shape the verdict's folds read, so a settled run's remainder is the same
     derivation a finished run's is rather than a second one that could disagree."
    {:signature [:=> [:catn [:report ReviewReport]] :map]})
  (Operation account-lost?
    "Whether the fix phase a run is still in kept no account of itself — a report from before
     the stage said what it dispatched as it went. Its dispatch count is unknown, and zero
     would be a count nobody made."
    {:signature [:=> [:catn [:report ReviewReport]] :boolean]
     :delegates [in-flight]})
  (Operation apply-event
    "The report with one event folded in. Pure.

     An interrupted report is FINAL and every later event is dropped: the shutdown hook stamps
     it and then reaps the reviewers, which unblocks the engine's thread to spend the reap's
     grace unwinding — and a finalize out of that would restate the interrupt as a verdict.
     The fix stage's progress is folded as it goes, so a run killed on its fourth fixer still
     names the three repairs that landed and the fixer it died under."
    {:signature [:=> [:catn [:report ReviewReport] [:event :map]] ReviewReport]
     :delegates [interrupted]})
  (Operation with-verdict
    "The report carrying what became of the design-verdict pass.

     Not an event, because the pass judges the finished run and so cannot report
     into a report that is still being built. It is the one thing the report
     learns after :run-finalized."
    {:signature [:=> [:catn [:report ReviewReport] [:outcome :map]] ReviewReport]})
  (Operation verdict-summary
    "What the verdict DECIDED, in the two facts small enough to travel: the verdict itself, and
     how many findings it laid at the implementation's door rather than the design's.

     A reader of the report has `with-verdict`'s whole value and needs none of this. This is for
     the readers who will not have the report — the analysis payload, and a title on a board —
     for whom a run that published `converged · 0 still open` over a `strained` verdict naming
     two unrepaired implementation defects was indistinguishable from one that was finished.

     The count is of repair nobody was dispatched for: implementation findings still `owed`, and
     every defect no round raised. A settled finding is the loop working, not a remainder.

     Beside it, the invariants the judge could not verify and the defects no round raised, each
     counted on its own: both are open — nobody ruled on either — and neither is a finding the
     loop is holding."
    {:signature [:=> [:catn [:report ReviewReport] [:owed :any]] [:maybe :map]]})
  (Operation judged-design-seq
    "The design the run's reviewers last judged against: the :design-seq of the last review phase
     carrying one, or nil when no round captured a design. What a :review entry is attributed to
     when its last round failed before reading one."
    {:signature [:=> [:catn [:report [:maybe :map]]] [:maybe :int]]})
  (Operation answered-rows
    "A reviewer's answers to inherited rows, `{id {:by :round :evidence}}`, as rows sorted by id —
     the shape the report's review phase and the `:review` entry carry them in."
    {:signature [:=> [:catn [:answers [:maybe :map]]] [:vector :map]]})
  (Operation per-refutation
    "A judge phase's finding rows, one per refutation the judgement made: a broken check's row
     becomes one row for each of the judgement's findings filed under it on the same side of the
     person's question, each naming the check and that finding's claim, cites and evidence — so
     the report and the cap's headline count and name what an amendment answered."
    {:signature [:=> [:catn [:rows [:maybe [:sequential :map]]] [:findings [:maybe [:sequential :map]]]]
                 [:vector :map]]})
  (Operation with-review-entry
    "The report carrying what became of the run's own `:review` ledger entry.

     `with-verdict`'s sibling and learned at the same moment, after :run-finalized. The verdict
     is what the run CONCLUDED; this entry is the run's memory — the next run reads its open
     list, its standing needs and the verdict filed beside it — so an entry the ledger would
     not take costs the loop a whole run of history. Its only account was one line on the
     stderr of whoever ran the loop, which the run dir does not keep."
    {:signature [:=> [:catn [:report ReviewReport] [:outcome :map]] ReviewReport]})
  (Operation with-deviations
    "The report carrying which layers the run stamped a `Deviation:` onto.

     The one write of the run's tail that lands on the REVIEWED branch, which is the one place
     a reader of the run may not go and look. What was owed is carried beside what was stamped,
     because the stamp is best-effort per layer: a partial one shows nowhere else."
    {:signature [:=> [:catn [:report ReviewReport] [:outcome :map]] ReviewReport]}))

(Module review-reconcile
  "Settling the review loops that died, so their streams end and a new one can start.

   A loop is dead when its loop stream is unended and no unexpired claim names its run: the
   lapsed claim is the proof, as the daemon's startup reconciliation is for its own runs. Without
   it a dead loop's stream reads as running for ever, and `review-analysis` fires only on a
   terminated run — so the loops that die are the ones never read.

   WHAT THE LEASE DOES NOT COVER is a loop frozen past its lease while agents it launched keep
   running: its claim has lapsed while its fixer may still be rewriting the branch. An orphan
   that stopped in its fix phase therefore refuses the next run rather than letting it read a
   stack mid-edit — and settling that orphan is what clears the refusal, so it fires once. One
   whose fixer is still writing is left unended on purpose, so its refusal repeats until the
   writing stops.

   SETTLING KEEPS WHAT THE RUN WAS HOLDING. Its rulings, landed repairs and parks are read from
   its loop stream and written to the workstream as a `:review-settled` entry the next run
   inherits from. And it does not wait for a claimant: the coordinator settles every run whose
   claim has lapsed."
  (Operation fixing?
    "Whether an orphan stopped in the phase that rewrites the tree. The whole of what a
     claimant decides on: every other phase only reads the branch."
    {:signature [:=> [:catn [:orphan :map]] :boolean]})
  (Operation orphans
    "Every review loop of this tree's workstream whose loop stream is unended and whose run no
     unexpired claim names, oldest first, read from the core. Sound only under the claim, which
     is what makes an unended stream a dead loop; a record round is not one of these, judging a
     ledger entry rather than the tree."
    {:signature [:=> [:catn [:cwd Path] [:own-run-id [:maybe :string]]] [:sequential :map]]})
  (Operation settled-entry
    "Pure: the `:review-settled` entry a run that never finished leaves its workstream — its
     remainder, kept decisions and settled defects by the finished run's own derivation, where
     it stopped and under which fixer, and what the last run left owed, carried unaged because
     a run that stopped did not finish asking about it."
    {:signature [:=> [:catn [:pre :map] [:post :map] [:prior [:sequential :map]]
                  [:run-id [:maybe :string]]] :map]})
  (Operation settle!
    "Force each of them terminal by ending its loop stream, keep what it was holding on the
     workstream, queue its analysis, and say whether the caller may review the tree. Reached only
     by a loop holding its workstream's claim: a loop that resolves no workstream stops before it."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [orphans fixing? settled-entry]})
  (Operation settle-abandoned!
    "The coordinator's half of `settle!`: every tree holding a run nobody settled, each settled
     under its own workstream's claim, so a dead run's inheritance reaches the ledger when it
     dies rather than when somebody next reviews that branch — which may be never. A held claim
     is a live holder's to settle; a tree with no workstream has no claim that could prove its
     runs dead, and is left alone."
    {:signature [:=> [:catn [:opts :map]] [:sequential :map]]
     :delegates [settle!]})
  (Operation end-dead-loops!
    "End every loop stream a dead loop left unended that holds nothing to settle, answering their
     keys. A dead loop is one whose claim lapsed; its stream is ended :abandoned."
    {:signature [:=> [:catn] [:vector :string]]}))

(Module review-retreat
  "What a superseding record gave up, and what it grew.

   A round that replaces a record can quietly drop what the previous one claimed; naming the
   retreat is what makes that a decision rather than an erasure."
  (Operation baseline-retreats
    "What a superseding baseline no longer claims. `:withdrawn` names the claims removed on purpose,
     each with its reason; one the new record no longer makes is reported once, as a withdrawal
     carrying that reason, and not again as the count and evidence that left with it. `:findings`
     are the round's judge findings: a citation re-pointed onto a finding's evidence is not evidence
     lost, and a retreat at a claim a finding named is marked as asked for and linked to it, so a
     narrowing the judge asked for reads apart from one nobody asked for — a dropped citation only
     when the finding's stated repair asks for less or it names the place dropped. A claim, module or shape
     kept by id that commits to less in place is reported as narrowed; the shape under the id
     `shape`, and asked for also by a finding at a claim its new text names as `[id]`."
    {:signature [:=> [:catn [:prev :map] [:curr :map]
                            [:withdrawn [:? [:maybe [:map-of :string :string]]]]
                            [:findings [:? [:maybe [:sequential :map]]]]] :any]})
  (Operation counterexamples
    "A falsifier cut into the counterexamples it names — the one reading of a :falsified-by that
     both the judge's refuted-by clauses and a narrowing's lost disjunct are counted in, so a ruling
     and a retreat are never made on a fragment the other does not see. Cut at sentences,
     semicolons and a comma-led `, or` that no trailing qualifier spans; never at a bare `or`."
    {:signature [:=> [:catn [:falsified-by [:maybe :string]]] [:vector :string]]})
  (Operation claim-ids "The ids of a baseline's claims as the retreats read them."
    {:signature [:=> [:catn [:b :map]] [:set :string]]})
  (Operation design-retreats
    "What a superseding design no longer claims, including a claim, element or shape kept by id
     that commits to less in place, and an id taken off its baseline citation's :breaks. `:findings`
     are the decision round's: a retreat at an id one named, or on a field a broken check judges, is
     marked as asked for; the shape is asked for under the id `shape`, and by a finding at a claim
     its new text names as `[id]`."
    {:signature [:=> [:catn [:prev :map] [:curr :map]
                            [:findings [:? [:maybe [:sequential :map]]]]] :any]})
  (Operation widened
    "The named claims that a superseding baseline or design states more broadly, which is no
     retreat: a spent claim given none of what its amender was offered, or a claim edited between
     runs that no reading has tested."
    {:signature [:=> [:catn [:kind [:enum :baseline :design]] [:prev :map] [:curr :map]
                            [:ids [:maybe [:sequential :string]]]]
                 [:vector :map]]})
  (Operation growth "The prose fields, claims and elements that grew past checking since the record as authored."
    {:signature [:=> [:catn [:as-authored :map] [:curr :map]] :any]})
  (Operation growth-summary "The growth, in a line."
    {:signature [:=> [:catn [:growth :any]] :string]})
  (Operation declared
    "The narrowings an amender stated only as a reason for a subject it put in question, whose text
     the superseding record changed, and no retreat already reports — counted with that reason, so a
     narrowing the text hides is not lost, and a question that names another claim's narrowing is
     not read as one."
    {:signature [:=> [:catn [:kind [:enum :baseline :design]] [:prev :map] [:curr :map]
                            [:stale-because [:maybe [:map-of :string :string]]]
                            [:retreats [:maybe [:sequential :map]]]]
                 [:vector :map]]})
  (Operation attributed
    "The retreats marked asked for by the finding the amender's sweep filed their subject under —
     amended for it, or put in question by it with a reason — and linked to that finding, so a
     knock-on repair reads apart from a narrowing nobody asked for."
    {:signature [:=> [:catn [:retreats [:maybe [:sequential :map]]]
                            [:findings [:maybe [:sequential :map]]]
                            [:swept [:maybe [:sequential :map]]]
                            [:stale-because [:maybe [:map-of :string :string]]]]
                 [:vector :map]]})
  (Operation retreat-class
    "Which of four a retreat is: relocated, requested by a finding, declared by the amender, or
     unasked — the only one a headline calls a weakening."
    {:signature [:=> [:catn [:r :map]] :keyword]})
  (Operation classes "How many retreats are of each class."
    {:signature [:=> [:catn [:retreats [:maybe [:sequential :map]]]] [:map-of :keyword :int]]})
  (Operation unasked "The retreats of the unasked class."
    {:signature [:=> [:catn [:retreats [:maybe [:sequential :map]]]] [:vector :map]]})
  (Operation tally "The class counts as a headline says them: the unasked as weakenings, then the rest."
    {:signature [:=> [:catn [:counts [:map-of :keyword :int]]] :string]})
  (Operation edits
    "What changed in a record between runs as one line, apart from a run's own weakenings: whose
     edits, since which entry, the narrowings, those of subjects readings had confirmed, and the
     claims stated more broadly."
    {:signature [:=> [:catn [:by-hand :map]] :string]})
  (Operation line "One retreat as a line, marked with its class when it is not unasked."
    {:signature [:=> [:catn [:r :map]] :string]})
  (Operation summary "One line per retreat."
    {:signature [:=> [:catn [:retreats :any]] :string]}))

(Module review-render
  "The live display and its final frame."
  (Operation frame "The live block for a review run."
    {:signature [:=> [:catn [:report ReviewReport] [:now :any]] :string]})
  (Operation final "What is printed once at the end."
    {:signature [:=> [:catn [:report ReviewReport]] :string]})
  (Operation plain-line "One line per event, for output that is not a terminal."
    {:signature [:=> [:catn [:report :any] [:event :map]] [:maybe :string]]})
  (Operation record-frame "The live block for a record round."
    {:signature [:=> [:catn [:report ReviewReport] [:now :any] [:opts :map]] :string]})
  (Operation record-final "The final block for a record round."
    {:signature [:=> [:catn [:report ReviewReport] [:opts :map]] :string]}))

(Module review-frontend
  "Driving a terminal that may not be one.

   `plain?` is the fork the whole module turns on: an animated frame in a pipe is noise, so the
   same run renders as one line per event when nobody is watching it live."
  (Operation plain? "Whether output is not an interactive terminal."
    {:signature [:=> [:catn] :boolean]})
  (Operation emit-fn "The emit function: fold each event into the report, append it to the loop's
    stream, and show it."
    {:signature [:=> [:catn [:report-atom :any] [:clock :any] [:plain? :boolean] [:sink [:? :any]]] :any]})
  (Operation within-emit-fn "The emit function of a loop run inside this one — a baseline
    re-survey inside a design review — keeping each event it emits on this loop's stream under the
    nested run's id, unfolded into this loop's report."
    {:signature [:=> [:catn [:report-atom :any]] :any]})
  (Operation report-atom "The atom a loop holds its report in, carrying the sink its records go to."
    {:signature [:=> [:catn [:report :map]] :any]})
  (Operation open-sink! "Give a sink the append its records are written with from now on, after
    the ones it held, and the flush that waits for them to be written — what an interrupted run's
    last record is waited for by from the shutdown hook."
    {:signature [:=> [:catn [:sink :any] [:append [:=> [:cat :map] :any]]
                        [:flush [:? [:maybe [:=> [:cat :int] :any]]]]] :nil]})
  (Operation sink-of "The sink a report atom writes its records through."
    {:signature [:=> [:catn [:ra :any]] :any]})
  (Operation amend! "Change the report in place and append what changed to its loop stream as an
    :report-amended record — a change that is not an event still reaches the stream."
    {:signature [:=> [:catn [:ra :any] [:f [:=> [:cat :any] :any]] [:args [:* :any]]] :any]
     :delegates [sink-of]})
  (Operation event->record "A report event as the loop-stream record that carries it."
    {:signature [:=> [:catn [:event :map]] :map]})
  (Operation round-progress
    "How far a running round has got — its number, the phase running, what its judging raised —
     read off the report it keeps as it goes."
    {:signature [:=> [:catn [:report [:maybe :map]]] [:maybe :map]]})
  (Operation sealed "A report as a reader outside this process holds it — through JSON — so a
    :report-final record and an imported report.json read alike."
    {:signature [:=> [:catn [:report [:maybe :map]]] [:maybe :map]]})
  (Operation seal! "Write the report as it stands to its loop's stream as the report it was sealed
    with, and wait a bounded time for everything the loop emitted to be committed — what a loop
    does before it hands itself to a reader of its stream. Answers whether all of it was."
    {:signature [:=> [:catn [:ra :any] [:timeout-ms :int]] :boolean]
     :delegates [sink-of sealed]})
  (Operation opened-report "The report a loop stream was opened with — its target and identity,
    before any round — or nothing."
    {:signature [:=> [:catn [:k :string]] [:maybe :map]]})
  (Operation tty-size "The terminal's dimensions."
    {:signature [:=> [:catn] :map]})
  (Operation fit "A string bounded to a width and height, eliding the middle."
    {:signature [:=> [:catn [:s :string] [:geom :map]] :string]})
  (Operation with-live-frame "Animate a frame while a body runs."
    {:signature [:=> [:catn [:opts :map]] :any] :delegates [tty-size fit]})
  (Operation read-report "The report a loop's stream in the core folds to, or nothing when it holds
    none."
    {:signature [:=> [:catn [:loop-key :string]] [:maybe :map]]})
  (Operation run-report "The report the run a ledger entry names folds to — its own loop stream's,
    or, for a baseline re-survey run inside a design review, its own re-survey records on that
    review's stream, folded alone — or nothing when the core holds none."
    {:signature [:=> [:catn [:project :any] [:ref :map]] [:maybe :map]] :delegates [read-report]})
  (Operation nested-report
    "A run nested in another review, found by its id alone: the run it ran inside and its own
    events there folded alone, or nothing when no loop holds it."
    {:signature [:=> [:catn [:run-id :string]] [:maybe :map]]})
  (Operation follow!
    "Paint someone ELSE's run until they finish. The same animator over a different frame source:
     the holder appends every event to its loop stream and the renderer is pure over the report
     that stream folds to, so joining a live run is a read rather than a channel. Writes nothing anywhere — a follower
     that touched the report, the ledger or the claim could damage the run it came to watch."
    {:signature [:=> [:catn [:opts :map]] :any] :delegates [read-report with-live-frame]})
  (Operation recording-interruption
    "Run a body with the run recorded as interrupted if the JVM is stopped while it is going.

     A loop unwinds through a `finally` when it throws and through nothing at all when it is
     stopped — which is what SIGINT does, and what a person pressing Ctrl-C does. The report is
     the whole of what such a run leaves behind, so it is written from the shutdown hook — with
     what a note reads, on the way out, of what the run left outside the report."
    {:signature [:function
                 [:=> [:catn [:emit :any] [:clock :any] [:f [:=> [:catn] :any]]] :any]
                 [:=> [:catn [:emit :any] [:clock :any] [:note [:maybe [:=> [:catn] [:maybe :map]]]]
                             [:f [:=> [:catn] :any]]] :any]]})
  (Operation with-live-display "Run a body under the live display, or plainly."
    {:signature [:=> [:catn [:opts :map]] :any]
     :delegates [plain? emit-fn with-live-frame recording-interruption]}))

(Module review-replay
  "Recorded record loops replayed through the engine as it stands, to see where today's stopping
   rules would have ended them. It hides where a recorded loop's rounds are read from and how they
   are driven back through the round loop."
  (Operation replay-recent!
    "The replay of every record loop run in the last `days` days."
    {:signature [:=> [:catn [:days :int]] [:vector :map]]})
  (Operation diverged?
    "Whether today's engine would have ended a run before its recorded end."
    {:signature [:=> [:catn [:r :map]] :boolean]})
  (Operation replay
    "Drive the round loop over one record run's recorded rounds: what was recorded beside what
     today's engine replays, or nothing for a report with no judged round."
    {:signature [:=> [:catn [:run :map]] [:maybe :map]]})
  (Operation replay-line
    "One divergence as a line."
    {:signature [:=> [:catn [:r :map]] :string]}))

(Module review-loop
  "The generic round loop: run the pipeline, judge, repeat until it converges or the cap is hit.

   Capped, for the same reason every agent loop is: convergence decided by the thing being
   judged is not convergence."
  (Operation run-loop
    "Drive one review to convergence or to its cap — on the pipeline, the finding identity and
     any refusals of its own that the program's caller passes.

     A stage ends the RUN by saying stop or escalate and ends the ROUND by saying next-round:
     the stages below it are skipped and the run carries on from the ctx it returns. That is
     how a program says `nothing more to do here, and something still to do next round` — the
     diff review says it of a layer whose patch has been read quiet only once, where the round
     has no finding to rule on and no repair to make. The terminal check is asked first, so a
     run at its cap ends however much a stage would like another round."
    {:signature [:=> [:catn [:opts :map]] :map]}))

(Module review-prompts
  "The prompt blocks each pass is built from.

   Assembled from blocks rather than written per pass, so what bounds a review — its subject,
   its lane, what is out of scope — says the same thing everywhere it appears."
  (Operation design-yardstick-block
    "The design record rendered for a REVIEWER — what the implementation is validated against.

     The same record the warden is given, minus the fields that exist to CLOSE a finding. A
     warden rules and needs everything that could make a finding answered rather than new; a
     reviewer reports, and every closing field is one that can suppress a report. So the
     invariants and the shape are here, the seams are here under the bound that makes them safe
     (a defect the gap does not cover is still the reviewer's), and the refused remedies and the
     claimed decomposition are not. The strata are here too: a require reaching up a level
     survives the collapse, so it is the code's defect and not the cut's. `swept` is the
     claims a sweep was already ruled for this run, handed back as a lens."
    {:signature [:function
                 [:=> [:catn [:design [:maybe :map]]] [:maybe :string]]
                 [:=> [:catn [:design [:maybe :map]] [:swept [:maybe [:sequential :string]]]] [:maybe :string]]]})
  (Operation layer-brief-block "The bounding brief for one layer."
    {:signature [:=> [:catn [:brief :map]] :string]})
  (Operation repairs-phrase
    "A count of repairs in words — one phrasing for the warden's recurrence ground and the gate
     a recurrence park raises, so both say the count the loop's repair budget is spent against."
    {:signature [:=> [:catn [:n :int]] :string]})
  (Operation manifest-block
    "The files a range-bounded review works from, and the mandate to open every one."
    {:signature [:=> [:catn [:manifest :string]] :string]})
  (Operation composition-block "The primer for the pass that reviews the stack as a whole."
    {:signature [:=> [:catn [:opts :map]] :string]})
  (Operation prior-fixes-block
    "What a fixer already did to this target — a repair landed or put back, or an argument
     for writing none — put to the reviewer as a claim to check."
    {:signature [:=> [:catn [:prior-fixes :any]] [:maybe :string]]})
  (Operation standing-needs-block
    "What an earlier run's design verdict left outstanding, put to the reviewer as a question
     about the range in front of it. The verdict read a different tree, so reporting it back
     unverified would launder an old claim into a fresh finding."
    {:signature [:=> [:catn [:standing :any]] [:maybe :string]]})
  (Operation prior-open-block
    "What an earlier RUN left owed against this exact layer, put to the reviewer of the code
     that holds it — the same question `standing-needs-block` asks, about the other half of
     what a run leaves behind. A settled ruling reaches a later run through the workstream
     cache; an UNSETTLED one had no channel at all, so a defect ruled `fix` and never repaired
     was invisible to the reviewer of its own file."
    {:signature [:=> [:catn [:prior-open :any]] [:maybe :string]]})
  (Operation ruled-against-block
    "What is already settled about this layer — closes, declines, deviations, and the parks
     standing on it — and what the layers above it claim, put to its reviewer as decided. A
     reviewer starts blank every round, so a ruling it is not shown is one it re-raises."
    {:signature [:=> [:catn [:ruled :any] [:above :any]] [:maybe :string]]})
  (Operation fix-prompt "The instruction to fix given findings."
    {:signature [:=> [:catn [:opts :map]] :string]})
  (Operation toc-block "The stack's table of contents."
    {:signature [:=> [:catn [:toc :any]] :string]})
  (Operation warden-prompt "The prompt that asks for a per-finding ruling."
    {:signature [:=> [:catn [:opts :map]] :string] :delegates [toc-block]}))
