(ns canvas.coordinator.lane.drain
  "Self-spec: `nido.coordinator.lane.drain` — running a drain."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.lane.drive :as pipeline]
            [canvas.platform.jj :as jj]
            [fukan.common.typing.malli]))

(Kind ClaimLanding
  "Where a drain's waiting claim stands for approving: `:held`, stated in the design nido holds;
   `:landed`, by the one commit on main that can have landed it; `:several`, more than one can;
   `:missing`, none can; `:unread`, main could not be read. :generics are the claim in its own words,
   known only of a claim held or landed; :commits what main holds of it; :why what kept main from being read."
  [:map
   [:standing [:enum :held :landed :several :missing :unread]]
   [:why {:optional true} :string]
   [:commits {:optional true} [:vector :string]]
   [:generics {:optional true} [:vector [:map [:says :string] [:held-by :string]]]]])

(Module lane-drain
  "A drain's life: how a drain is started, how the coordinator's slice plan is recorded and when a
   slice may start from it, how a slice's brief is composed
   from the drain's current recipe and the coordinator's from the drain's records, how a slice's misfit
   is recorded (from a session of a slice of the drain, naming the site its recipe version does not
   cover) and answered, when the coordinator is woken and what waits for its wake, the drain's mode
   and what nido does under it, who may land a slice, and when the drain may close.

   The coordinator's LEVERS, each a typed append through this lane: plan a slice, withdraw or
   replace an unconsumed plan, order slices by what they rest on, clear a ready slice with the
   residue it leaves and each item's disposition (a carved misfit answer carries its site's the
   same way), return a slice to its own conductor with what it still owes, dispose of a residue item
   again (a follow-up slice now, or the closing residue slice), answer a misfit, and propose a recipe or a change to it — which becomes the drain's
   recipe only by the person's approval. Each slice lands in its own session, in parallel with its
   siblings, once the core grants it the landing.

   ONE COORDINATOR. The drain workstream's conductor in the core coordinates it; a slice's unit is
   opened in the slice's own workstream. The lane reaches the core only through the map of
   functions its caller injects, so it names no core namespace.

   THE MODE. Every drain is supervised until the person grants it autonomy under its current recipe
   version; approving a newer version lapses it. Supervised, landing a slice and closing the drain
   are the person's acts. Autonomous, this lane's advance! — run by the intake host's drain pass,
   never by a turn — grants the landing of each cleared slice the land checks admit, renews such a
   slice's failed landing up to a cap, and closes the drain once its exit holds. Neither mode lets a
   coordinator's or a slice's turn land or close.

   THE GRADUATION (D9). Where a generic of a canvas drain's claim is computed, the drain's exit owes
   a canvas-only commit on main naming the drain that replaces the generic with a law, planned by
   the coordinator as the drain's last slice; no close is taken until it is given or recorded. A
   design nido holds carries no rules, so its drains owe none."
  {:child [ClaimLanding]}
  (Operation answer-misfit!
    "The coordinator answering an open misfit."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:misfit-seq :any] [:answer :any]] :any]})
  (Operation approve!
    "The person approving a recipe proposal. Answers the new version."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:proposal-seq :any]] :any]})
  (Operation approve-claim!
    "The person approving the drain's claim as design, by where the project declares its design: folded into the held design where it has no canvas; in a canvas project, the canvas-only commit on main naming the drain that landed it, checked first — found on main when the approval names none, and refused unless exactly one can be it."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:approval :map]] :any]})
  (Operation claim-landing
    "Whether the drain's claim waiting on the person at a :design seq can be approved as things stand, and in what words it is stated: what a surface shows beside Approve. In a canvas project it is looked for on main once per main."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:design :int]] ClaimLanding]})
  (Operation look-for-claims!
    "Look on a project's main for the claim each of its open drains waits with, and note in the core
     how each stands. `tip` is the commit origin's main was last seen at."
    {:signature [:=> [:catn [:project :project/id] [:core :map] [:tip [:maybe :string]] [:now-ms :int]] :any]
     :delegates [jj/fetch-origin!]}
    (Claim a-waiting-claim-is-looked-for-when-its-answer-can-have-changed
      "look-for-claims! looks for the waiting claim of each open drain when this process has not looked for it, when origin's main was last seen at another commit than at the last look, and, where the last look could not read it, again after a wait that doubles to a bound; it looks for no other."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-claim-is-never-answered-from-an-older-main
      "Where the project's main as its checkout knows it does not hold the commit origin's main was last seen at, look-for-claims! fetches origin first, under a time limit and without snapshotting the working copy, and notes the claim unread, saying why, when that fails."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation canvas-landing-problem
    "Why a commit is not the canvas-only landing of a drain's claim — it changes nothing, changes beyond the spec dirs, or its message does not name the drain — or nil when it is."
    {:signature [:=> [:catn [:paths [:sequential :string]] [:spec-dirs [:sequential :string]] [:message :string] [:drain-id :string]] [:maybe :string]]})
  (Operation clear!
    "The coordinator clearing a slice for landing."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:slice-id :workstream/id]] :any]})
  (Operation close!
    "The person closing the drain — or nido's advance! closing an autonomous one: the exit observed — the newest census reads zero and every residue item is covered by a landed slice, or it is refused — then the drain's workstream closed in the core through `core`'s keyed close, so its conductor runs no more, then the drain closed done on its ledger, the :exit-observed naming who closed it. A canvas drain whose claim has a computed generic owes its graduation to a law at exit (D9): the person's close takes the canvas-only commit on main naming the drain that made it as :graduated, checked as the claim's landing is, unless the coordinator recorded one; until then every close is refused (:graduation-owed), and the :exit-observed and the close name the commit. Answers the :exit-observed seq."
    {:signature [:function
                 [:=> [:catn [:core :map] [:project :project/id] [:drain-id :workstream/id]] :any]
                 [:=> [:catn [:core :map] [:project :project/id] [:drain-id :workstream/id] [:arg3 [:maybe :map]]] :any]]
     :delegates [pipeline/close-held]}
    (Claim no-drain-closes-with-something-open
      "While the core holds a drain open and lane-pipeline's close-held says why it may not close, close! refuses in those words, recording nothing, whoever asks: the person, or advance! on an autonomous drain, which leaves it open and closes it on a later pass once that has settled."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation graduate!
    "The coordinator recording the drain's graduation (D9): the canvas-only commit on main naming the drain that replaced each computed generic its exit owes one for with a law, checked as the claim's landing is. Answers the :graduated seq."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:commit :string]] :any]})
  (Operation coordinator-brief
    "Drain `drain-id`'s coordinator brief, composed from the drain's records — its charter, its recipe and pending proposals, its census series, its plans, its slices and their positions, its misfits and residue, and its open escalations as record-drain reads them — and, through lane-establish, from the charter's origin workstream: the conclusion of the Establish workstream that established its pattern, where one did; and the levers it pulls, each printed runnable from the core's workstream directory. nido's drain brief verb prints it for a conductor turn on the drain."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id]] :any]})
  (Operation return!
    "The coordinator returning a slice to its own conductor with what it still owes, as record-drain's return-slice! refuses it. Answers the :slice-returned seq."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:slice-id :workstream/id] [:note :any]] :any]}
    (Claim only-the-drains-coordinator-returns-a-slice
      "return! is refused (:not-the-coordinator), recording nothing, from anywhere but the conductor turn of the drain it names."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation move!
    "The coordinator moving an instance between batches, as record-drain's move-instance! refuses it."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:move :map]] :any]})
  (Operation handle-fire!
    "Carry out one fire source-drain emitted: start the slice it names, or wake the coordinator with the census failure it reports. A start whose plan is no longer open is logged and answered. One refused for what may yet clear — a wake unheard, a new recipe with no census yet — is thrown, so the envelope stays claimed and is dispatched again: a source fires a plan's start once."
    {:signature [:=> [:catn [:core :map] [:fire :any]] :any]})
  (Operation land!
    "The person asking for slice `slice-id` to land: refused while a slice it rests on has not landed (:rests-unlanded) or its newest review under its recipe version has not passed (:not-ready), or while anything else on it has not settled (:unsettled). Then the landing is granted on the slice in the core, whose conductor lands it in the slice's own session, beside its siblings. A slice whose grant the core already holds has it renewed when its landing failed since the grant was given, and is otherwise refused as a landing under way. A slice the coordinator has not cleared is landed as the person's override. Answers {:slice :override? :granted}."
    {:signature [:=> [:catn [:core :map] [:project :project/id] [:slice-id :workstream/id]] :map]
     :delegates [pipeline/slice-held]}
    (Claim no-slice-lands-unsettled
      "land! asks the core for no :merge grant of a slice while lane-pipeline's slice-held says why it may not be landed, and refuses in those words. A slice its coordinator has not cleared is the one thing it lands all the same, as the person's override."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation misfit!
    "A slice's session recording an instance of its batch its recipe does not establish, on its drain. Refused from any session but one of a slice of the drain it names — or, given none, of the drain its session's slice belongs to. Answers {:drain :misfit}."
    {:signature [:function [:=> [:catn [:project :project/id] [:arg1 :any]] :any] [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:arg2 :any]] :any]]})
  (Operation plan!
    "The coordinator planning a slice. Answers the plan's seq."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:plan :any]] :any]})
  (Operation propose!
    "The coordinator proposing a recipe, or a change to it. Answers the proposal's seq."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:proposal :any]] :any]})
  (Operation slice-brief!
    "Slice `slice-id`'s brief, composed from its drain's current recipe — steps, ready gates and standing orders verbatim — and the plan it was started from, the slice first moved to that recipe with a :slice-rebased when it ran an older version, so every brief a slice session is given is of the version its ledger records."
    {:signature [:=> [:catn [:project :project/id] [:slice-id :workstream/id]] :any]})
  (Operation start-drain!
    "The person starting a drain from a pattern established elsewhere: a commit the project holds,
     or an Establish workstream whose concluded outcome is established — any other workstream is
     refused (:not-established). Answers its ws-id."
    {:signature [:=> [:catn [:project :project/id] [:charter :any]] :any]})
  (Operation wake-pending?
    "Whether drain `drain-id`'s coordinator has not yet heard one of its wakes — its charter, a census, a landing or a failed landing: a wake not posted, or posted and still in its conductor's inbox. While one is pending, no slice of the drain starts."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:core :map]] :any]})
  (Operation wakes!
    "Post to each drain the core holds open the wake for each event its coordinator has not been woken for — a notice to its conductor whose id is the event's key, so each is posted once — and close in the core each drain whose ledger is closed while the core holds it open. Post likewise, to the conductor of each slice neither landed nor closed, each move of an instance onto or off its batch since it started and each answer to a misfit it recorded, and each standing return of it. First of all, withdraw each landing nido granted a slice of a drain given up, and write on its ledger each close the core alone holds. Answers what each post and close answered."
    {:signature [:=> [:catn [:project :project/id] [:core :map]] :any]
     :delegates [pipeline/slice-held]}
    (Claim a-held-slice-is-told-what-it-owes
      "wakes! posts to the conductor of a slice whose rested-on plans landed, while nothing of it is running or waiting, what lane-pipeline's slice-held says holds its landing — QA not planned, not walked or failed, findings open, or, on a slice its drain cleared or whose landing is granted, a review of its batch that has not passed — once per place it stands at and newest review. It posts none for what only the person can settle, which the person is asked, and none that lets the slice land: under a landing granted before, the grant is neither spent nor asked for again."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-returned-slice-hears-the-coordinators-words
      "wakes! posts each standing return of a slice neither landed nor closed to the slice's conductor, once, as a notice carrying the coordinator's note and saying it is the coordinator's word, never the person's, that it grants nothing and that any earlier clearance is withdrawn. The notice needs no session or turn of the slice running. A return a newer clearance withdrew before it was posted is not posted."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-return-is-not-heard-under-a-landing
      "wakes! posts no return of a slice whose landing it reads as under way, whoever gave the grant: it waits until that landing lands or fails. A landing granted after that reading is put first by the notice itself, which tells the slice's conductor to start none of the returned work while a landing is under way. Under a :merge grant whose landing failed it posts one only once no turn of the slice runs, and then by who the core says gave the grant: one it names nido's is spent first, so the returned work starts under no grant nido gave on the withdrawn clearance, and a grant the person gives in the meantime is never the one spent; any other — the person's, or one whose giver the core does not name — is left held, and the notice says that the person's landing grant still stands and that the coordinator's return doesn't take it back."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim wakes-pass-over-what-cannot-be-read
      "Where reading what holds a slice's landing, or whether findings are open on a drain, throws, wakes! says so, posts nothing of that reading and goes on: every other event of that drain, and every other slice and drain of the project, is posted on the same pass."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim no-wake-directs-what-only-the-person-may-run
      "No wake or notice wakes! posts tells a conductor to run a nido task the commit gate leaves to the person, nido:findings:resolve among them: findings left open on a drain whose exit holds are recorded settled by the :findings-resolved entry the coordinator may append itself, as any unit does [canvas.claims.implementation-review/conductor-told-the-findings-open] — told to append it only once the work a finding asks for has landed, or the person said it is not to be done, naming that commit or answer."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-returned-slice-hands-back-anew
      "A slice with a standing return is handed back to its drain's coordinator again once that return was posted to it and nothing of it is running or waiting, whether or not its conductor gave a unit more work: the wake's key names the newest standing return."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation reject!
    "The person rejecting a recipe proposal with their reason; the drain's coordinator is woken with it. Answers the :recipe-rejected seq."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:proposal-seq :any] [:reason :any]] :any]})
  (Operation set-mode!
    "The person setting drain `drain-id`'s mode — `:autonomous`, an :autonomy-granted citing its claim approval and current recipe version, or `:supervised`, an :autonomy-revoked — as record-drain refuses them. Answers the entry's seq."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:mode :keyword]] :any]})
  (Operation advance!
    "nido's acts on each of `project`'s autonomous drains open in the core and on its ledger, through `core`: complete the newest landing request of each cleared slice lane-pipeline's slice-held admits, neither landed nor closed, by making its keyed core writes again under the same keys, then grant the landing of each such slice that holds no grant, renew the failed landing of such a slice — whether nido or the person gave its grant — once no turn of the slice runs, neither path past three grants by nido per slice, and close the drain once its newest census reads zero and every residue item is covered by a landed slice. Nothing on a supervised drain. Answers what each grant and close answered."
    {:signature [:=> [:catn [:project :project/id] [:core :map]] :any]
     :delegates [pipeline/slice-held]}
    (Claim nido-lands-no-slice-unsettled
      "advance! asks the core for no :merge grant of a slice, a request asked again and a renewal included, while lane-pipeline's slice-held says why it may not be landed: an autonomous drain needs no press of Land, and waits for everything a person's Land waits for."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim advance-passes-over-what-cannot-be-read
      "Where reading what holds a slice's landing or a drain's close throws, advance! says so, grants or closes nothing on that reading and goes on to every other slice and drain of the project on the same pass."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim no-landing-granted-on-a-withdrawn-clearance
      "advance! gives a slice's :merge grant, a request asked again included, only while record-drain's cleared? answers the slice cleared, read under the drain's append lock it holds until the core answered the give — so a return and nido's grant fall one before the other, and a slice returned first is not landed by nido until it is cleared again."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation withdraw!
    "The coordinator withdrawing an open plan."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:plan-seq :any] [:why :any]] :any]}))
