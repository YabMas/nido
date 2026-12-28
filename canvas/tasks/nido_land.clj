(ns canvas.tasks.nido-land
  "Self-spec: `tasks.nido-land` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.control.release :as control-release]
            [canvas.coordinator.daemon.lifecycle :as daemon]
            [canvas.coordinator.lane.drive :as pipeline]
            [canvas.design.footprint :as footprint]
            [canvas.tasks.nido-envision :as nido-envision]
            [canvas.coordinator.view.landings :as landings]
            [canvas.core.landing :as core-landing]
            [canvas.core.release :as release]
            [canvas.core.client :as client]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.runtime :as runtime]
            [canvas.platform.test-slot :as test-slot]
            [canvas.review.implementation :as review]
            [fukan.common.typing.malli]))

(Module nido-land
  "The landing gate: refuse a branch whose design does not stand right now, and record the landing
   once main holds it. One path for every landing, whether the queue started it or a person did:
   prepared outside the lane, gated inside it, its end a LandingOutcome. HIDES the landing's
   workspaces, the order of the gate's steps, the push, and how the services are put onto what
   landed."
  (Operation check
    "The landing gate: every question, and a refusal from any is a refusal."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [pipeline/landing-held]}
    (Claim the-landing-check-passes-nothing-unsettled
      "check refuses the change of a workstream while lane-pipeline's landing-held says why it may not be landed, in those words, and the gate asks that again before its push and never after it: a change whose QA fails, or that a finding or a question is raised on, after its Land was pressed is not pushed, and its attempt ends as needing work. A change of no workstream passes this question."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation claims-check
    "Whether the fabric, read on the tree being landed, is clear for this change: every claim the
     change put at stake — its code or its text moved since it left main — is live there, judged at
     what it reads now with no finding open against it, and no public function it added goes
     unaccounted for; and, when its workstream's design was envisioned on the fabric, that design
     still clears. What a review judged is read back from the fabric's ledgers; a judge is asked
     only of claims that passed on this tree and that a finding alone now holds back, and not at
     all where its caller says another check refuses already or that nothing may be asked, as the
     gate does. A reading that cannot be had refuses, and so does a tree whose project cannot be
     told."
    {:signature [:=> [:catn [:files :string] [:cwd :string] [:may-ask? [:? :boolean]]] :int]})
  (Operation cmd
    "bb entry point: exits non-zero on a refusal, so a recipe that runs it before the push stops
     there; a landing of a nido that predates its runtime is refused before anything is read
     (`pre-runtime-landing`)."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [pre-runtime-landing check]})
  (Operation pre-runtime-landing
    "Why a check must refuse before it reads anything: outside nido's runtime, inside a landing
     that did not mark the check as its own — a nido that predates its runtime, whose step after
     the push rebases the host's nido checkout and restarts the host's services from it; nil
     otherwise."
    {:signature [:=> [:catn [:opts [:map-of :keyword :any]]] [:maybe :string]]})
  (Operation record
    "Record the landing of the commit given, else the worktree's tip, once origin's main holds it:
     close the workstream and append a :merged naming that commit and the design that stands, once however often it runs.
     A tip main does not hold, or a design that does not stand, is refused with its way out.
     Given a project, a workstream and a commit, complete that landing's recording from what was kept of it."
    {:signature [:=> [:catn [:args [:* :any]]] :int]})
  (Operation record-cmd
    "bb entry point: exits non-zero when the landing is not recorded, so the recipe's step stops there."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation prepare!
    "Make a change ready outside the lane: refused before anything else unless the clutch it runs
     for is the mothership, or the legacy home on a machine not yet adopted; then fetch, duplicate
     its arc onto origin's main in a jj workspace of its own (the duplicate abandoned on a
     conflict, each copy main's content empties dropped, none left being nothing to land), read the
     landing check over that copy on the cwd's workstream, which may ask its judge again, have the claims main's move left
     unjudged judged once and the check read again, and forget the workspace. It takes no lane, no
     test slot and pushes nothing."
    {:signature [:=> [:catn [:cwd :string] [:rev [:? :string]]] :map]
     :delegates [check review/rejudge! clutch/current]})
  (Claim nothing-unsigned-is-landed
    "In nido's runtime a landing pushes no commit without a good signature of the clutch's signer: a signer that does not sign ends the attempt interrupted before anything is copied, each copy still unsigned is signed before the arc's tip is read, and one that is not then ends the attempt interrupted before its check, its suite and its push, naming the commit, or saying that jj did not tell whether they are signed. Nothing is learnt of the change from either, so the landing is tried again."
    {:evidence "round" :reads [nido-land prepare! gate! unsigned-of] :kind "guarantee" :source "judged"})
  (Operation unsigned-of
    "The commits of a listing that carry no good signature, each with its title and why. Pure."
    {:signature [:=> [:catn [:text [:maybe :string]]] [:maybe [:vector :string]]]})
  (Operation gate!
    "Land a prepared change, or say how the attempt ended: take platform-test-slot's slot, fetch,
     duplicate the arc onto origin's main in a workspace of its own, read the check again where
     main is no longer the commit it was prepared on, asking no judge, run the tests footprint/landing-tests
     answers, rerun once the ones that failed, ask the ledger again, have the core admit the push,
     push, release the slot once origin has answered, and forget the workspace."
    {:signature [:=> [:catn [:cwd :string] [:prepared :map]] [:or core-landing/LandingOutcome [:map [:prepare-again :string]]]]
     :delegates [check footprint/footprint footprint/landing-tests clutch/current
                 test-slot/with-slot test-slot/hold-env]})
  (Operation restart-daemon!
    "Put the mothership's core, intake host, dashboard and cli — never the gates — on the code that
     landed, holding the clutch's upgrade lock while it asks and asking nothing while another
     process holds it: ask the core — by the landed commit alone, never a directory — to move the
     clutch onto the release its data was made by, the dashboard alone where that is all that is owed,
     or, told to prepare, to have that release and its data made; then follow what the core's
     upgrader or maker prints until its verdict. Where the services hold the landing already, or the
     store made for it stands no longer, it moves nothing. {:upgraded <commit>} | {:already <commit>} |
     {:skipped :way-out} | {:failed :way-out}."
    {:signature [:=> [:catn [:landed :string]] :map]
     :delegates [client/runtime! release/with-upgrade-lock]})
  (Operation land
    "bb nido:land: prepare the revision given, else the worktree's tip read once, then land it
     through the gate in a :landing Job, print how it ended, record it on the worktree's
     workstream, and leave the services' upgrade owed."
    {:signature [:=> [:catn [:args [:* :any]]] :int]
     :delegates [prepare! gate! record]})
  (Operation land-cmd
    "bb entry point for land: run in no landing Job and naming no revision, it first sees the
     worktree's change reviewed as it is (review-first!), and stops where that is refused; then it
     lands. Exits non-zero when nothing was landed or the landing was not recorded."
    {:signature [:=> [:catn [:args [:* :any]]] :any] :delegates [land nido-envision/review-first!]})
  (Operation step-cmd
    "bb entry point of a landing step the queue starts: prepare or land the change of the
     workstream and unit named, and submit how it ended to the core. A preparation whose tip is not
     fixed yet first sees the worktree's change reviewed as it is (review-first!)."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [prepare! gate! record nido-envision/review-first!]})
  (Operation upgrade-cmd
    "bb entry point of the upgrade the landings owe: as a :core-upgrade Job holding the merge lane,
     read the upgrade owed, put the services onto it — all three, or the dashboard alone — and
     submit how it went. A run that only settles an unanswered push by hand is a :landing-settle
     Job, holding the same lane. One that only makes what the owed upgrade's release goes on from
     is a :readings-prepare Job, which holds none."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [restart-daemon! release/readings-made release/readings-prepared? runtime/landing-served?]}
    (Claim an-upgrade-names-what-it-pays
      "Where an upgrade is owed, upgrade-cmd prints one line `land · pays <commit> …` naming every landed commit some stream still leaves unpaid that this upgrade stands for, once it has read them holding the merge lane and before it moves any service; the line says `the dashboard alone` where that is all it moves. A run that only makes what the owed upgrade's release goes on from prints that line where it could not, and only there. Where none is owed it prints no such line. A run that only settles pushes by hand (:settle) pays nothing and prints no such line, whether or not an upgrade is owed."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation figures-cmd
    "bb entry point printing a project's landing figures over a window."
    {:signature [:=> [:catn [:args [:* :any]]] :any] :delegates [landings/figures]}))
