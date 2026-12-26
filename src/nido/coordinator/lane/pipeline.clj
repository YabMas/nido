;; src/nido/coordinator/lane/pipeline.clj
(ns nido.coordinator.lane.pipeline
  "Where a workstream is in its life, and what should happen to it next, answered for a workstream
   the core holds.

   Derived on every read and stored nowhere — the same contract
   `nido.coordinator.record.standing` holds, for the same reason. A stored position is
   an index over a ledger three separate processes append to, and an index that
   drifts is a failure this project has already paid for more than once. There is
   no field here to keep in step, so there is nothing to fall out of step.

   The position is derived by `nido.coordinator.reading.pipeline`, pure over a ledger and the facts
   the ledger does not hold. `of`, `status` and `qa` here fetch both — the workstream's rows and
   entries, the recipe it is bound to, how its governing design stands, where a drain or a slice
   stands on its own recipe, its sessions — and answer what that reading answers.

   What stays here is the arc a ledger travelled (`arc`), and what a finished stage means
   (`disposition`): the driver's and the surfaces', which no position is read from."
  (:require
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.pipeline :as reading]
   [nido.coordinator.reading.standing :as standing-reading]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]))

;; ── The ledger, fetched ─────────────────────────────────────────────────────

(defn- ledger-of
  "The ledger of record `w` of workstream `ws-id` — nil when there is no such workstream — each
   entry read as the reading asks for it."
  [project ws-id w]
  (ledger/read-by project ws-id (when w (vec (:entries w))) #(entry/parsed w %)))

(defn- of-record
  "`ledger-of` a record the caller holds."
  [w]
  (ledger-of (:project w) (:id w) w))

;; ── The vocabulary ──────────────────────────────────────────────────────────

(def positions
  "Every position a workstream can be at, in the order of precedence they are tested in
   (`reading/positions`)."
  reading/positions)

(def modes
  "How a stage reaches the session home, and therefore how the driver runs it (`reading/modes`)."
  reading/modes)

(defn ^{:malli/schema [:=> [:cat :Workstream :any] [:maybe :keyword]]}
  intake-kind
  "How this workstream came to exist — :triaged, :proposal, :issue, :pickup or :scratch — which is
   what decides how its intent gets established (`reading/intake-kind`)."
  [w kinds]
  (reading/intake-kind (of-record w) kinds))

(def ^:private stage-of-kind
  "Which stage of the arc each entry kind belongs to.

   The same correspondence `place` folds over, read the other way round: `place`
   asks what the newest records make true NOW, this asks which stage a given
   record was part of. Both are the one secret this module keeps, so they live
   together — a second copy elsewhere would be a second answer to `is a
   baseline-review part of the baseline stage`, and the two would drift.

   A kind absent here has no stage, and `arc` drops it rather than inventing one.
   That is the same refusal `:unplaceable` makes, at row granularity."
  {:ticket          :intent
   :triage          :intent
   :triage-accepted :intent
   :issue           :intent
   :proposed-ticket :intent
   :proposed-tickets :intent
   :intent          :intent
   ;; A survey an older ledger holds was the design stage's work before it was one stage.
   :baseline        :design
   :baseline-review :design
   :design          :design
   :design-decision :design
   :design-verdict  :design
   ;; A grant an older ledger holds is part of the design's standing, not a rung of its own.
   :design-approved :design
   ;; The round's clearance: what lets a design be built.
   :design-cleared  :design
   :retraction      :retraction
   :blocker         :halt
   :blocker-answered :halt
   :implementation-plan      :implementation
   :layer-completed          :implementation
   :implementation-completed :implementation
   ;; A plan is the design's in product terms, whichever action wrote it; a walk is the QA
   ;; stage's own record.
   :qa-plan                  :design
   :qa-walk                  :qa
   ;; A stage's review belongs to the stage it reviews. `:baseline-review` and
   ;; `:design-decision` already folded that way; `:review` was the one held out,
   ;; and the only reason it was is that its subject is a working copy rather
   ;; than a record. That is a fact about what the round READS, not about where
   ;; on the arc the round happened.
   :review          :implementation
   ;; NOT the implementation's review, despite the name. This judges a RUN of the
   ;; review loop rather than a rung of the arc, stands on no record here, and
   ;; belongs beside the arc rather than on it.
   :review-analysis :analysis
   :findings        :findings
   ;; THE WORKSTREAM'S STAGES, and they keep their own names because whose they
   ;; are is a fact about the SUBJECT rather than about the vocabulary. A landing
   ;; is never one unit's work: `/land` collapses a reviewed stack into a single
   ;; PR, so one :pr-opened and one :merged can carry several units, and `reopen!`
   ;; clears :closed for the next landing while every earlier :merged stays in the
   ;; ledger for ever. What keeps them out of a unit is that `unit-stages` does
   ;; not run this far, not a stage that hides which of them happened — a reader
   ;; of the workstream still wants Publication and Shipping apart.
   :pr-opened       :publication
   :ship-submitted  :shipping
   ;; A landing's observed steps lie where its merge does: the Land rung past the arc is the
   ;; work plane's projection of them, never a stage of this arc.
   :landing         :shipping
   :merged          :shipping
   ;; Opens the next landing, so it belongs where landings do.
   :phase-gate      :shipping})

(defn ^{:malli/schema [:=> [:cat :keyword] [:maybe :keyword]]}
  stage-of
  "The arc stage an entry of `kind` belongs to, or nil for one this vocabulary
   does not place.

   Two callers, asking it for different reasons. `arc` groups a ledger by stage so
   a reader sees the trail at the granularity work actually moves in.
   `unanswered-blocker` asks whether anything since a halt was a stage rather than
   another halt, which is how it decides that work moved on without the gate ever
   being clicked.

   An earlier single-line rendering of the arc was removed for telling a reader
   less than the index beneath it. That was a fact about one line, not about the
   grouping: what failed was restating the position in different words, and what
   a stage carries — its records, its re-entries, whether it was skipped — is
   nowhere else on the page."
  [kind]
  (get stage-of-kind kind))

(def unit-stages
  "The stages ONE UNIT OF WORK travels, from the goal to the change that serves it
   — the spine the pane draws.

   A unit ends at the implementation, each stage's own review folded into the
   stage it reviews, because a LANDING is not one unit's — one :pr-opened and one
   :merged can carry several units — so :publication and :shipping lie off this
   spine. Clearance is not on it either: it is the design round's answer, written by
   the round, so its records fold into :design.

   What ARRIVES before a unit still reads at :intent: a ticket or a triage report
   is the workstream's record, but the stage it belongs to is the one it produced.

   No list of what is off the spine: off is everything the spine does not name.
   That is why this is a vector rather than the key set of `stage-of-kind` — a
   halt is something that happens TO a unit, not a place it got to, and a line
   that put it in sequence would say a blocked unit had advanced to blocked."
  [:intent :design :implementation :qa])

(def ^:private stage-of-claim
  "The spine stage each round that takes a claim is work in."
  {:diff-review    :implementation
   :baseline-round :design
   :design-round   :design})

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] [:maybe :keyword]]}
  stage-active
  "The spine stage something is running in right now, or nil: a claim-holding
   round's own stage, or — for a turn the core runs — the stage the position has
   the work in, since it is doing its next action. Nothing running names none.

   A separate answer from the position's `:stage`, never folded into it. A round
   appends its record only when it ends, so while it runs the position still
   reads the ledger as it was: a diff review over an implementation the latest
   design unseated runs IN the implementation while the work is back AT the
   design, and one marker for both would call the design done.

   `doing` is a workstream's activity as `view.workstreams` reports it."
  [position doing]
  (case (:source doing)
    :claim   (get stage-of-claim (:kind doing))
    :core    (:stage position)
    nil))

(defn ^{:malli/schema [:=> [:cat :any [:? :map]] :any]}
  arc
  "One workstream's ledger read as the unit's arc:

     {:stages     [{:stage :entries :visits :state (:last-seq :last-at :seqs)} …]
      :excursions [{:stage :entries :last-seq :last-at :seqs} …]}

   Pure over the entry index the ledger already keeps — the same `{:kind :seq
   :at}` maps the pane lists one per row. Entries of a kind this vocabulary does
   not place are dropped; entries whose stage `unit-stages` does not name — a
   landing, a halt, an analysis — fall to `:excursions`.

   `:at` is the spine stage the work is in NOW — the `:stage` of `of`'s answer —
   and it is the whole of what decides the states. It is passed rather than read
   off the records because the newest record is not where the work is: a verdict
   appended after a review, or a baseline re-reviewed after a decision, would put
   the marker on a stage the position has long left. nil means the work is past
   the spine, or somewhere nothing on it describes.

   `:state` is what a stage cell renders:

     :done     below `:at`, holding records
     :skipped  below `:at`, holding none — the work went past it without one
     :current  `:at` itself
     :stale    above `:at`, holding records: they happened, and the work has
               come back beneath them, so they no longer stand
     :ahead    above `:at`, holding none
     :off      the :qa stage of a workstream whose QA reads :off or :not-applicable
               (`:qa-off?`): QA is no stage this workstream travels, which is neither
               skipped nor ahead

   :stale follows from the position rather than from a second derivation of what
   moved: `place` reads a stage as passed only while a record of the current
   design stands there, so a position below a stage that holds records says
   exactly that those records stand for nothing now. Deriving it here from
   anything else is how the heading and the arc under it came to disagree.

   `:now` is what is happening at a stage this moment, beside its state rather than
   in place of it, because where the work IS and what is happening there are two
   facts that come apart. `:awaiting` names the stage whose next move is a
   person's, and that facet's `:now` is :awaiting; otherwise the stage `:active`
   names (`stage-active`) has `:now` :running. A person's move outranks a running
   session: an agent still finishing an instruction does not make a design that
   waits on its approval a design in progress. Every other facet has no `:now`.

   `:visits` counts how many times the workstream ENTERED a stage, across the
   spine alone so that a halt in the middle of a design does not read as having
   left design and come back. A design its decision round sent back to the
   baseline shows two visits to baseline."
  ([entries] (arc entries {}))
  ([entries {:keys [at active awaiting qa-off?]}]
   (let [staged    (keep (fn [e]
                           (when-let [st (stage-of (:kind e))]
                             (assoc e :stage st)))
                         entries)
         on-spine? (set unit-stages)
         spine     (filter #(on-spine? (:stage %)) staged)
         idx       (zipmap unit-stages (range))
         here      (idx at)
         visits    (frequencies (map first (partition-by identity (map :stage spine))))
         held      (group-by :stage staged)
         facet     (fn [st es]
                     (cond-> {:stage st :entries (count es) :visits (get visits st 0)}
                       (seq es) (assoc :last-seq (:seq (last es))
                                       :last-at  (:at (last es))
                                       :seqs     (mapv :seq es))))]
     {:stages (mapv (fn [st]
                      (let [es (get held st)
                            i  (idx st)]
                        (cond-> (assoc (facet st es)
                               :state (cond
                                        (and qa-off? (= :qa st))    :off
                                        (= i here)                  :current
                                        (and here (> i here))       (if (seq es) :stale :ahead)
                                        (seq es)                    :done
                                        :else                       :skipped))
                          (= st awaiting)                         (assoc :now :awaiting)
                          (and (= st active) (not= st awaiting))  (assoc :now :running))))
                    unit-stages)
      :excursions (->> (remove #(on-spine? (:stage %)) staged)
                       (group-by :stage)
                       (mapv (fn [[st es]] (facet st es)))
                       (sort-by :last-seq)
                       vec)})))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :int]]}
  owed-blocker
  "The :seq of the blocker `:blocked` places the workstream on — the current generation's
   newest blocker no :blocker-answered names — or nil (`reading/owed-blocker`)."
  [project ws-id]
  (reading/owed-blocker (ledger-of project ws-id (ws/read-ws project ws-id))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :Workstream] [:maybe :map]]}
  settled-in-notion
  "The :notion-status entry by which a person settled the ticket of `whole` — the workstream as
   read, every generation — in Notion, or nil (`reading/settled-in-notion`)."
  [project ws-id whole]
  (reading/settled-in-notion (ledger-of project ws-id whole)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :boolean]}
  baseline-verified?
  "True when the workstream's newest baseline is still footing a design may be
   written on: a review found it sufficient, and the goal it was scoped for has
   not been replaced since.

   STANDING'S ANSWER — `standing/of-baseline`'s :verified? — and never a presence
   test of its own. A sufficient review of a survey whose goal has since moved
   verifies nothing: a design over it, and a review of it, are both refused at
   the boundary, so reading the review alone sends the arc to write the one
   record nobody may. It fails closed with standing, too: a ledger it cannot read
   is never verified.

   A reading for the surface — the card's `verified` — and nothing on the arc
   routes on it: a design is written over a survey whether or not any review
   found it sufficient, and the design round checks what it rests on.

   Keyed on the baseline's :seq, never on recency: a workstream can hold several
   baselines and several reviews of them, and the review that matters is the one
   naming the baseline you are standing on."
  [project ws-id]
  (boolean (when-let [b (ws/latest-entry project ws-id :baseline)]
             (:verified? (standing/of-baseline project ws-id b)))))

;; ── The position ────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:function [:=> [:cat :any] :boolean] [:=> [:cat :any :any] :boolean]]}
  implementation-review-passed?
  "Whether `w`'s newest :review over the implementation written after its newest restart passed,
   with no build recorded after it — the review the newest among `reviews` when they are given
   (`reading/implementation-review-passed?`)."
  ([w] (reading/implementation-review-passed? (of-record w)))
  ([w reviews] (reading/implementation-review-passed? (of-record w) reviews)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :map]}
  qa
  "Workstream `ws-id`'s QA reading, told whether the recipe it is bound to declares :qa
   (`reading/qa`)."
  [project ws-id]
  (reading/qa (ledger-of project ws-id (ws/read-ws project ws-id)) (ws/recipe-binding project ws-id)))

(defn ^{:malli/schema [:=> [:cat :any :keyword] [:maybe :map]]}
  next-action
  "The stage to run next and the mode it runs in, or nil at a terminal position
   (`reading/next-action`)."
  [position kind]
  (reading/next-action position kind))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :int] [:vector :map]]}
  amendment-owed
  "The stages the amendment of the goal at `goal-seq` still owes its unit, in order, each carrying
   the live goal it serves as :intent and the seqs its record supersedes or judges
   (`reading/amendment-owed`)."
  [project ws-id goal-seq]
  (reading/amendment-owed (ledger-of project ws-id (ws/read-ws project ws-id)) goal-seq))

;; What the fold is made of, where its own tests ask one clause of it at a time.

(def ^:private place
  "The position, given everything already read (`reading/place`)."
  @#'reading/place)

(def ^:private next-by-position
  "What each position hands to next (`reading/next-by-position`)."
  @#'reading/next-by-position)

(def ^:private owed-stages
  "The stages an amendment reading still owes (`reading/owed-stages`)."
  @#'reading/owed-stages)

(def ^:private qa-declared?
  "Whether a recipe binding takes on the QA stage (`reading/qa-declared?`)."
  @#'reading/qa-declared?)

(def ^:private landing-refusal
  "The refusal that places a workstream at :landing-refused (`reading/landing-refusal`)."
  @#'reading/landing-refusal)

(def ^:private stage-of-next
  "The spine stage each next action is work in (`reading/stage-of-next`)."
  @#'reading/stage-of-next)

(def ^:private owed-by-mode
  "Who owes a move, by the mode it runs in (`reading/owed-by-mode`)."
  @#'reading/owed-by-mode)

;; ── What a finished stage means ─────────────────────────────────────────────

(def dispositions
  "What a driver may do about a stage that has finished.

   :advance     the stage did its job — take the next position
   :retry       the machinery failed, not the work; the same stage again
   :route-back  an EARLIER record is at fault, and that stage is where to go
   :escalate    a human has to decide; nothing further is derivable

   Four, and the classification into them must be total: this is the join that
   turns a terminal status into a cause. Before it there was exactly one place in
   the tree where a status became something that happened next — analysis.clj
   enqueuing an envelope — and everywhere else a loop reported to a human's
   terminal and stopped."
  #{:advance :retry :route-back :escalate})

(def ^:private disposition-of-status
  "Every terminal a stage can end on, and what it means for the workstream.

   The set is not invented here. It is what the loops actually produce: the diff
   engine's statuses, the record pipelines', and the round outcomes that become
   statuses when a round could not run at all. Keeping them in ONE table is the
   point — a reader can see that :sufficient and :codex-failed are not the same
   kind of silence, which is the distinction `outcome-tagged` exists to preserve
   and which a driver would otherwise have to re-derive at every call site."
  {;; ── the work succeeded ──
   :sufficient           :advance   ; the baseline holds; a design may be decided against it
   :clean                :advance   ; the diff review found nothing
   :converged            :advance   ; it found things and they were all fixed
   :census-taken         :advance   ; a drain's census reading was taken

   ;; ── the machinery failed, not the work ──
   :codex-failed         :retry
   :no-output            :retry
   :round-crashed        :retry
   :unusable-answer      :retry
   :review-failed        :retry
   ;; the implementation review: fukan answered no reading
   :undecidable          :retry
   ;; The tree changed while a design round's judge read it, with claims outside
   ;; its checks: nothing was appended, and the same round on a tree that holds
   ;; still is the whole of the remedy.
   :code-moved           :retry
   ;; A design run reading its worktree in place saw code appear there beside the
   ;; declaration. The same round run again reads the fork point with the spec dirs laid
   ;; over it, which is the remedy.
   :worktree-outgrew     :retry
   ;; A record naming another surveyed revision appeared mid-run: a run started now reads its tree.
   :tree-switched        :retry

   ;; ── an earlier record is at fault, and it is nameable ──
   ;; No round reports it now — a survey no baseline round reviewed no longer stops a design
   ;; round — but a run started before that still ends on it, and its terminal is classified.
   :premise-unverified   :route-back
   :premise-retracted    :route-back
   ;; Standing's reasons, which the round returns when the design stopped standing
   ;; under it. The fold no longer places a design that does not stand, so the
   ;; next tick reads the rung that is owed — the survey for a moved goal, the
   ;; verification or the new design for a re-survey — and never the round again.
   :premise-superseded   :route-back
   :premise-goal-superseded :route-back
   ;; The design's survey, or the one it restates, predates the workstream's own merge.
   :premise-predates-merge :route-back
   :survey-predates-merge :route-back
   :goal-superseded      :route-back
   :goal-retracted       :route-back
   :design-retracted     :route-back
   :no-premise           :route-back  ; the design cites no baseline at all
   :nothing-to-check     :route-back  ; the baseline recorded nothing checkable; it is too thin
   ;; The review's exact analogue: every diff was empty, so no reviewer read a
   ;; line. Not :advance — advancing would spend the loop's clean bill on a
   ;; review that never happened, which is the one reading the status exists to
   ;; prevent.
   :nothing-to-review    :route-back
   ;; The diff warden's escalate: a finding CONTRADICTS a named invariant, so the
   ;; design is in question rather than its execution. That derivation was being
   ;; made every round already and consumed by nothing — this is the wire.
   :escalated            :route-back
   ;; The implementation review on the fabric: what the change needs of the design is missing
   ;; from it — a claim, an account of a public function, a disputed claim's amendment. The
   ;; workstream's agent adds it to the design and reviews again.
   :agent                :route-back
   ;; A design run stopped by a finding that invalidates the design, every question of which the
   ;; person's own entries already settled or ordered: nothing is asked of them, and the design
   ;; is what is wrong. Not :escalate — there is no question to put.
   :asks-settled         :route-back

   ;; ── only a human can settle it ──
   :cleared              :advance   ; a proceeding decision, and the clearance it implies written
   :already-cleared      :advance   ; the design was let be built before this round; nothing to judge
   ;; A decision round's stop for a person. The driver parks it as a blocker, and the next round
   ;; reads the answer — answering never lets the design proceed by itself.
   :asked                :escalate
   :person               :escalate  ; the implementation review rests on assumptions only a person accepts
   :disputed             :escalate  ; judge and amender deadlocked
   ;; A record round that would have held, asked twice, and left checks without a ruling both
   ;; times. The record does not hold over them, and another round re-reads the same judge.
   :unruled              :escalate
   :underivable          :escalate  ; no yardstick to derive against
   ;; A design round that would not proceed, derived every check, broke none, and made no
   ;; finding an amender could act on. Not :retry: the decision is already on the ledger,
   ;; and re-running the round re-reads the same record to the same end. What a person is
   ;; being asked is whether the judge or the record is the thing that is wrong.
   :nothing-to-amend     :escalate
   ;; A design round's terminal decision the ledger never took. Not :retry: whatever kept the
   ;; write out is not known to lift, and the decision — a person's question, often — exists
   ;; only in the run's report until someone reads it there.
   :unrecorded           :escalate
   ;; A design run's stop whose questions no design judge could pose for a person in two
   ;; answers: nothing was parked, and what it would ask is in its report.
   :unposed              :escalate
   ;; A claim names something the declared design does not hold. Not :route-back: the
   ;; refusal writes nothing, so the next tick reads the position that fired this round
   ;; and fires it again. The record or the declaration has to move, and which one is an
   ;; author's call.
   :subjects-undeclared  :escalate
   ;; fukan could not list the declaration. Machinery, and still not :retry, for the
   ;; reason :fix-launch-failed is not: a canvas or source file that will not parse, or a
   ;; fukan without the verb, does not lift inside a backoff.
   :declaration-unreadable :escalate
   :unfixable            :escalate  ; raised every round and never moved
   :no-progress          :escalate
   ;; Quiet rounds circling over what they leave open, or an implementation review whose judge or
   ;; fixer answered nothing it was asked: what is open is a person's to decide.
   :stalled              :escalate
   :unresolved           :escalate  ; the run ended still holding findings
   :retreated            :escalate  ; the record shrank below its own worth
   :amend-touched-code   :escalate  ; a record round wrote code; whatever it wrote is still there
   :amend-noop           :escalate
   ;; The amender's agent died, timed out or exited non-zero before answering. Not :retry, for
   ;; the reason :fix-launch-failed is not: what killed it is not known to lift in a backoff.
   :amend-launch-failed  :escalate
   :amend-invalid        :escalate
   ;; The listing over the amender's canvas edit did not finish, or did not answer when asked twice.
   ;; Not :retry: what makes fukan slow is fukan's to fix, and the edit was already put back.
   :canvas-unverified    :escalate
   ;; The worktree's declaration moved under a run that amended it in a produced tree: whose edit
   ;; stands is a person's call, and the amender's was put back.
   :declaration-moved    :escalate
   ;; The amendment stands but its canvas edit did not reach the worktree — a write failed, or a
   ;; path was changed there since the run laid it over: only a person can settle what is owed.
   :declaration-uncarried :escalate
   :amend-unreadable     :escalate
   ;; Split from the single :fix-noop, which meant three different things. No
   ;; finding reached a fixable layer; and fixers ran and every one left the tree
   ;; alone. Both stop the run and both want a human, but they want different
   ;; things from one — the first is a routing question, the second is a fixer
   ;; saying no with a reason now recorded beside it.
   :fix-noop             :escalate
   :fix-unrouted         :escalate
   :fix-declined         :escalate
   ;; A fixer was killed on its budget having written nothing. Not :retry with
   ;; the machinery failures above, and the split is the same one
   ;; :reviewer-unavailable draws: re-running unchanged spends another thirty
   ;; minutes reaching the same wall, and the one thing that changes the outcome
   ;; is a person deciding whether this repair is worth more room.
   :fix-timed-out        :escalate
   ;; A fixer launch claude refused before a turn. Machinery, and still not
   ;; :retry, for the reason :reviewer-unavailable is not: what refuses a launch
   ;; — a credential, a quota, a flag — does not lift inside a five-second
   ;; backoff, and every retry buys a fresh round of reviewers to reach the same
   ;; door. Someone has to read the layer's err.log.
   :fix-launch-failed    :escalate
   ;; The fix stage's own rebase left the stack conflicted. A human has to
   ;; resolve it — nothing here can, and a retry would land more fixes onto a
   ;; branch that already does not parse.
   :fix-conflicted       :escalate
   ;; The stack was conflicted before the run started, so a retry re-reads the
   ;; same markers and stops in the same second. Escalating is the only move
   ;; that changes anything, and it is cheap here: the run stopped before it
   ;; spent a reviewer.
   :stack-conflicted     :escalate
   ;; A layer names a stratum the design does not declare. Only a design
   ;; amendment or a corrected brief changes that, and both are a person's.
   :stratum-undeclared   :escalate
   ;; Every repair was refused by the rebase and put back, so the branch is
   ;; clean and a retry would produce the same refusal against the same code.
   ;; What is wanted is a human deciding whether the layers are in the right
   ;; order at all.
   :fix-rolled-back      :escalate
   ;; codex could not be run: a quota, a rate limit, a credential. Not :retry
   ;; with the machinery failures above it, and the split is the point. Three
   ;; attempts on a five-second backoff cannot outwait a quota window that lifts
   ;; in two days, and arriving at the park through them reports the repetition
   ;; — "the review stage failed to run 3 times" — where the condition and its
   ;; remedy are the whole content of the outcome. The one thing a person can do
   ;; about it is the only thing that changes anything.
   :reviewer-unavailable :escalate
   ;; A judge killed on its budget, or a run that reached its wall clock. Not :retry: the same
   ;; launch meets the same clock, and whether the work is worth more room is a person's call.
   :timed-out            :escalate
   ;; A judge stopped with the run's review claim, which the core let lapse unrenewed — a host
   ;; under load or a core that did not answer. Not :retry: another loop may hold the workstream
   ;; now, and a re-run is a person's call once the host has room.
   :claim-lapsed         :escalate
   ;; The account's usage limit refused an agent the run needed — the warden, a
   ;; fixer, an amender. :reviewer-unavailable's reasoning, for a different
   ;; agent: a five-second backoff cannot outwait a window that resets in hours
   ;; or days, and each retry spends a round of reviewers to meet the wall again.
   ;; The run records `:resets-at`; the person decides when to re-run.
   :usage-limited        :escalate
   ;; The diff loop refusing to launch minutes after one met that wall, and for
   ;; its reason: the launch would meet it again. It writes nothing, so this is
   ;; `:no-design-record`'s case too — anything but a park re-fires it.
   :reviewer-recently-unavailable :escalate
   ;; Somebody moved the working copy under a round in flight. Nothing is wrong
   ;; with the branch; the round just reviewed a state that stopped being
   ;; current, so the answer is to run it again, not to ask a human anything.
   :workspace-drifted    :retry
   ;; jj refused a step on the stack after the review had run. Machinery, and
   ;; not :retry, for :fix-launch-failed's reason and one of its own. What jj
   ;; refuses — a stale copy, a bookmark it will not move — does not lift inside
   ;; a five-second backoff, and every retry buys a round of reviewers to reach
   ;; it. And the refusal can strand the working copy mid-stack, where a re-run
   ;; reviews a truncated branch and reports it as the whole one.
   :stack-unmovable      :escalate
   ;; A proceeding decision whose clearance the ledger kept moving under. Not
   ;; :escalate — contention is not a person's question. Not :retry either: that
   ;; re-runs the round whose decision is already on the ledger, and parks when
   ;; the attempts run out. The next tick reads :design-decided, whose next action
   ;; is the clearance stage — which writes the clearance and nothing else, as
   ;; often as it takes.
   :clearance-contended  :advance
   ;; A proceeding round whose clearance is written and short of a premise it could not confirm:
   ;; the design may be built, and the next tick places it past the clearance. The landing waits
   ;; on the premise, and names bb nido:review:design as the round that confirms it.
   :premise-unconfirmed  :advance
   ;; The clearance stage found no proceeding decision on the newest design: the
   ;; ledger moved on after the stage was fired. The next tick reads where.
   :nothing-to-clear     :advance

   ;; The stage attached to a holder doing its work, and that run ended without
   ;; a readable terminal. Nothing was answered and the claim is gone, so the
   ;; next attempt runs the stage itself — machinery, like every other :retry
   ;; here. Defaulted, it would escalate, and a blocker written because somebody
   ;; else was reviewing is the wrong fact stated in the most believable place.
   ;;
   ;; :refused is deliberately NOT here. A refusal means somebody else is
   ;; holding the workstream RIGHT NOW, which no amount of retrying inside one
   ;; stage can change — a review runs for many minutes and the whole retry
   ;; budget is fifteen seconds, so spending it on contention parks a blocker
   ;; against a perfectly healthy round.
   :detached             :retry
   :max-iters            :escalate  ; a cap somebody asked for was reached
   :owed-second-reading  :escalate  ; a cap fell between a reading and the second it owes
   :warden-indeterminate :escalate
   :arbiter-indeterminate :escalate  ; pre-rename, still readable in old ledgers
   :judge-indeterminate  :escalate
   :no-record            :escalate  ; misconfigured: nothing of that kind to judge
   :no-workstream        :escalate
   ;; A record run whose session stopped resolving under it mid-run. The workstream is there and
   ;; nothing about it is wrong; the run just could not read it for a round, so it is run again.
   :ledger-lost          :retry
   ;; The diff loop's own refusal: it will not review an implementation with no
   ;; design record to judge it against. NOT :route-back, which is the reading
   ;; the neighbours above invite — the earlier record IS at fault and the stage
   ;; to go back to is nameable. But route-back derives its target by re-reading
   ;; the ledger on the next tick, and this refusal WRITES NOTHING, so the
   ;; position it would re-read is the one that just fired the review: the
   ;; driver would fire it, be refused, and fire it again forever. Escalating
   ;; parks a blocker, `fireable` then skips the workstream, and a person
   ;; decides whether the answer is to write the design or to stop driving it.
   :no-design-record     :escalate
   ;; The same refusal over a design that has already landed: the workstream
   ;; holds a record, and it is not this diff's. It writes nothing either, and
   ;; the answer — a design for the new work, or a workstream of its own — is a
   ;; person's.
   :design-delivered     :escalate
   :unreadable-ledger    :escalate  ; standing is indeterminate, so nothing may proceed
   ;; A driver never asks for one, so a dry run reaching this table means
   ;; something upstream is misconfigured — which is a human's to see, not a
   ;; thing to advance past.
   :dry-run              :escalate
   ;; ── a drain's census could not be read: its claim is not approved, or the fabric's reading of
   ;; main did not complete — a person's to look at ──
   :no-claim             :escalate
   :reading-failed       :escalate
   :no-recipe            :escalate})

(defn ^{:malli/schema [:=> [:cat :keyword] :keyword]}
  disposition
  "What `status` means for the workstream it finished on.

   An unrecognised status is :escalate, and that is the fail-safe direction: a
   terminal nobody classified is exactly one a person should look at. The
   alternative — treating it as :advance — would step the pipeline forward on an
   outcome no one has understood."
  [status]
  (get disposition-of-status status :escalate))

;; ── A workstream's position, fetched ────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :project/id :any] :any]}
  reviewed-under-version?
  "Whether slice `w`'s newest review judged against the recipe version it runs under passed —
   `ws/slice-review-passed?`, the one reading of a slice's readiness its landing reads too."
  [_project w]
  (ws/slice-review-passed? w))

(defn- recipe-position
  "Where drain or slice `w` stands on its own recipe, as `reading/of` is handed it, or nil for every
   other workstream, which the standard arc places: a drain's `drain/drain-placement`, a
   slice's `drain/slice-position`, with whether its review passed against its batch as it is now."
  [project w]
  (cond
    (drain/drain? w) (drain/drain-placement w)
    (drain/slice? w) {:position       (drain/slice-position project w)
                      :review-passed? (delay (ws/slice-review-passed? w))}))

(defn- held
  "What `reading/of` is handed beside the ledger `l` of record `w`. A workstream bound to no recipe
   is not placed, so nothing more is read for it."
  [project ws-id w l]
  (when-let [binding (when w (ws/recipe-binding project ws-id))]
    {:binding         binding
     :standings       (when-let [d (standing-reading/governing-design l)]
                        {(:seq d) (standing/of-design project ws-id d)})
     :recipe-position (recipe-position project w)
     :sessions        (mapv :name (ws/sessions project ws-id))}))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :map]}
  of
  "Where workstream `ws-id` is, and what should happen to it next.

   Returns {:at <position> :next {:stage :mode (:from) (:owed)} :stage <spine stage>
            :intake <kind> :read {…}} — or {:at :unplaceable :why …} when the ledger cannot be
   read at all. :owed rides on :next when its stage is the first the amendment of the newest
   survey's goal still owes and no retraction chose it: `amendment-owed`'s stages, in order. :settled-in-notion rides only on a ticket a person settled in Notion since its last
   stage choice and holds no unanswered blocker — the Notion status that did it — which is placed
   where a close is.

   `:read` names the sources this answer was derived from, which is the point:
   the four position vocabularies keep their jobs and this relates them, so a
   reader must be able to see which of them spoke. It is diagnostic, never an
   input to anything downstream — a caller that branched on it would be making
   this a fifth vocabulary rather than the function that relates the four.

   `reading/of`, over what is fetched here."
  [project ws-id]
  (let [w (ws/read-ws project ws-id)
        l (ledger-of project ws-id w)]
    (reading/of l (held project ws-id w l))))

(defn- unsettled-refusal
  "The refusal of what `who` may not do yet, `act`, because `why` has not settled on it."
  [who act why]
  {:reason :unsettled :message (str who " may not " act " yet: " why)})

(defn- asked-in-core
  "In words, that the core holds a question on workstream `ws-id` the person has not answered, or nil."
  [project ws-id]
  (when (ws/asked-in-core? project ws-id)
    "a question on it waits for the person's answer"))

(defn- unsettled
  "What holds workstream `ws-id`, placed at `position`, from its landing, in words, or nil: what
   `reading/unsettled` says of the position, else, while it is not closed, a question the core alone
   holds (`asked-in-core`). A ticket settled in Notion is placed :shipped with where its own records
   leave it (:beneath), and closes nothing."
  [project ws-id position]
  (or (reading/unsettled position)
      (when (or (not= :shipped (:at position)) (:beneath position)) (asked-in-core project ws-id))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  slice-held
  "Why drain slice `ws-id` may not be landed now, as {:reason :message}, or nil when it may, and nil
   for a workstream that is no slice: `ws/slice-unlandable` while what it rests on or its review of its
   batch holds it, else :unsettled, saying what `unsettled` says of where it stands."
  [project ws-id]
  (let [w (ws/read-ws project ws-id)]
    (when (and w (drain/slice? w))
      (or (ws/slice-unlandable project w)
          (some->> (unsettled project ws-id (of project ws-id)) (unsettled-refusal ws-id "land"))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  landing-held
  "Why workstream `ws-id` may not be landed now, as {:reason :message}, or nil when it may: a drain's
   slice as `slice-held` says, any other one nido's recipe runs on (`reading/activated?`) as
   `unsettled` says of where it stands. A workstream the recipe does not run on is held by
   nothing here: it owes none of what the recipe asks, so having recorded none of it is not
   unsettled. What every landing is run on: lane-drain's, by the person or by nido, the landing
   verb's and the landing check's."
  [project ws-id]
  (when-let [w (ws/read-ws project ws-id)]
    (if (drain/slice? w)
      (slice-held project ws-id)
      (when (reading/activated? (of-record w))
        (some->> (unsettled project ws-id (of project ws-id)) (unsettled-refusal ws-id "land"))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  close-held
  "Why drain `drain-id` may not be closed now though its exit holds, as {:reason :message}, or nil when
   nothing on it is open: a question on it waits for an answer, its coordinator's in the core
   included, or findings are open on it."
  [project drain-id]
  (let [{:keys [at] :as position} (of project drain-id)]
    (some->> (if (#{:blocked :findings-open} at)
               (reading/unsettled position)
               (asked-in-core project drain-id))
             (unsettled-refusal "The drain" "close"))))

;; ── What every surface shows ───────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :keyword]} owed-by
  "Who owes the next move of `position`, by its mode: :nobody when it names none
   (`reading/owed-by`)."
  [position]
  (reading/owed-by position))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  activated?
  "Whether nido's recipe runs on workstream `w`: a person's newer word on it is to run it, or — for
   a drain slice — is not to stop it (`reading/activated?`)."
  [w]
  (reading/activated? (of-record w)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :WorkstreamStatus]}
  status
  "What a workstream's records say about where it stands and who owes it: its position, who owes
   the next move, and whether a person's pause stands. Whether anything runs is not here: that is
   the core's, and `nido.coordinator.view.activity/of` reads these facts beside it as one value.

   :owed-by follows the move `of` names, by its mode, and nothing else: a person for a :human
   or :release move, the machine for a :mechanical one, an agent for an authoring or working-copy one,
   nobody when no move is owed. :paused is a person's standing pause — their choice not to push
   the workstream forward. :activated? is whether nido's recipe runs on it (`activated?`): one not
   activated — a scratch session a person started by hand — owes nothing, so its position never
   puts it on Needs you."
  [project ws-id]
  (let [position (of project ws-id)]
    (reading/status-at (ledger-of project ws-id (ws/read-ws project ws-id)) position)))
