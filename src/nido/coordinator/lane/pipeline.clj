;; src/nido/pipeline.clj
(ns nido.coordinator.lane.pipeline
  "Where a workstream is in its life, and what should happen to it next.

   Derived on every read and stored nowhere — the same contract
   `nido.coordinator.record.standing` holds, for the same reason. A stored position is
   an index over a ledger three separate processes append to, and an index that
   drifts is a failure this project has already paid for more than once. There is
   no field here to keep in step, so there is nothing to fall out of step.

   This is NOT a fifth position vocabulary. Four already exist and each keeps its
   job: the board's lifecycle stage, a Run's state, a ticket's status, a session's
   autonomy phase. What was missing is not a better one but a value saying how
   they correspond, and how the ledger's own records relate to all four. So every
   answer carries `:read` — the sources it was derived from — and a reader can see
   which of them spoke rather than having to guess.

   Two questions live here and they are deliberately one secret. Where a
   workstream IS is a fold over its ledger; what happens NEXT is that position
   paired with how the work arrived. Those were one nine-row table in
   continue-ticket/SKILL.md, read by a language model at session start, which is
   the whole reason nothing could act on it: a table is not a value.

   What this does NOT do is decide anything `standing` decides. Whether a design
   is live, whether its premise was verified, whether a human granted it — those
   are asked of standing here exactly as the landing gate and the approval action
   ask them, so there is one answer to that question in the system and not two."
  (:require
   [clojure.string :as str]
   [nido.coordinator.lane.landing :as landing]
   [nido.coordinator.lane.reentry :as reentry]
   [nido.coordinator.report :as report]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.establish :as establish]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.platform.project :as project]))

;; ── The vocabulary ──────────────────────────────────────────────────────────

(def positions
  "Every position a workstream can be at, in the order `position` tests them.

   Closed, and ordered by PRECEDENCE rather than by progress: the first seven are
   halts and terminals that outrank whatever the record trail would otherwise
   say. A workstream whose baseline was retracted is at :premise-retracted even
   though it also holds a design — the retraction is the fact that matters, and
   reporting it as :designed would send the driver forward over a premise
   somebody found untrue.

   :unplaceable is not a position the work reaches; it is this module refusing.
   A ledger it cannot read, or a shape it does not recognise, is reported as
   such and left for a human — never advanced on a default. That refusal is an
   invariant of the design this implements, and it is why the vocabulary needs
   a name for `I do not know`."
  [;; Closed, and not done: a phase landed and the plan has more. A person owes
   ;; the gate — nothing moves until someone has watched the running system.
   :awaiting-gate
   :shipped
   :blocked
   :findings-open
   :design-retracted
   :intent-retracted
   :premise-retracted
   :design-invalidated
   ;; The goal the newest survey was scoped for was replaced — the survey is
   ;; owed again, before anything that stands on it.
   :goal-superseded
   ;; The newest survey — or the one it restates — was taken before the workstream's own change
   ;; merged: a reopened workstream's survey is owed again, written fresh from the worktree.
   :survey-predates-merge
   ;; QA, in a project that declares it. The newest walk of the plan, recorded since the newest
   ;; build, failed a step: the build is owed a fix, which records a build and so owes a walk
   ;; again — or a re-walk of the same build that passes, which supersedes it.
   :qa-failed
   ;; The implementation review passed and QA is owed: the plan is walked, or — where the newest
   ;; plan citing the governing design is no :product plan, because none is recorded — written.
   :qa-owed
   :qa-unplanned
   ;; The newest implementation review, standing and judging the change as built, ended :agent:
   ;; what it found is the workstream's agent's to settle before any landing is offered.
   :review-owed
   ;; The workstream's current landing was refused, and nothing since — another attempt, a grant
   ;; the ledger records — has unseated the refusal. Where it would otherwise be granted, a
   ;; candidate or published: the way back is another attempt, which a unit clears the refusal for.
   :landing-refused
   ;; The person granted the landing of a published PR and it has not landed yet: the seat
   ;; lands it, on nido's instruction.
   :land-granted
   ;; The newest review over the implementation converged, and the change is ready to land as it
   ;; stands — on a PR-landing project, once its PR is open. Nobody owes a move: Land is offered,
   ;; and taking it is the person's whenever they choose.
   :release-candidate
   :published
   :reviewed
   :implemented
   ;; Some layers of the stack built under the design being built now are finished, and the
   ;; implementation is not. A trail position: everything above outranks it.
   :implementing
   ;; A person granted it, on a ledger from before every design was cleared by its own round:
   ;; nothing writes a grant now, and this position only reads the ones already written.
   :design-approved
   ;; A round decided it and wrote the clearance it implies.
   :design-cleared
   ;; The governing design was written before designs were envisioned on the fabric and nothing
   ;; cleared or granted it: nothing converges it now, so the workstream owes a fresh, envisioned
   ;; :design superseding it. ABOVE :designed, which an older design would otherwise reach.
   :design-predates-fabric
   :designed
   :baselined
   :intent-stated
   ;; A triage report or Slack proposal nobody has accepted yet: the verdict is written, and
   ;; taking it — or dismissing it — is a person's. Below every record of the arc, so work that
   ;; went on past it is read by that work.
   :triage-awaiting
   ;; A drain and a slice follow recipes of their own (`class-position`), read after the halts
   ;; above and in place of the standard arc, which neither owes. A drain's claim comes first.
   :claim-owed
   :claim-proposed
   :drain-chartered
   :recipe-proposed
   :awaiting-census
   :draining
   :drain-exhausted
   ;; An exhausted drain the person made autonomous: nido closes it on its observed exit.
   :drain-closing
   :slice-started
   ;; The slice's implementation is complete and no review judged it against the recipe version
   ;; it runs under. Not :implemented: the standard diff review's yardstick is a design, which a
   ;; slice does not owe.
   :slice-implemented
   :slice-reviewed
   :slice-cleared
   ;; A cleared slice nido lands on an autonomous drain (record-drain's `slice-position`), and any
   ;; slice whose landing is under way — the person's grant or nido's: no person's move either.
   :slice-autonomous
   :slice-landing
   ;; An Establish workstream's session proposed an outcome the person can decide now
   ;; (record-establish's `establish-position`): ranked above every halt but a blocker or open
   ;; findings, and above its close, so a landed workstream awaiting confirmation is the person's
   ;; move rather than shipped. Every other Establish position leaves it on the standard arc.
   :establish-proposed
   :intake
   :unplaceable])

(def modes
  "How a stage reaches the session home, and therefore how the driver runs it.

   :mechanical    a task the driver invokes — the record loops, squash, align,
                  the landing check. No agent turn of the driver's own.
   :authoring     a bounded turn that writes RECORDS and may not touch the
                  working copy — the constraint both pre-implementation rounds
                  already enforce by running read-only.
   :working-copy  a bounded turn that may change the tree. Implementation and
                  the draft-PR publication, and nothing else.
   :human         not a stage at all: the next move is a person's. Named rather
                  than left nil so that `nothing can be fired here` and `nothing
                  remains to be done` stay different answers — a terminal
                  position carries no next action, and this carries one nobody
                  but a human can take.
   :release       a release candidate's landing: the person's move, given as
                  Land rather than answered. Owed by the person, so it needs them
                  as a landing (`nido.coordinator.view.activity/needs-categories`);
                  not :human, because it asks no question — the change waits as
                  a candidate."
  #{:mechanical :authoring :working-copy :human :release})

;; ── How the work arrived ────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :Workstream :any] [:maybe :keyword]]}
  intake-kind
  "How this workstream came to exist, which is what decides how its intent gets
   established.

   Split out from `position` because the two questions are orthogonal and were
   collapsed. The routing table's first rows ask this one — a bare pickup, a
   triaged Notion ticket, a Slack proposal each establish intent differently —
   and its later rows ask where to resume. Reading a resume point told you
   nothing about the first, which is why the table needed a row per combination.

   :triaged   a :triage entry states the goal, and a design may cite it directly
   :proposal  a Slack proposal, scoped in twenty minutes by an agent that had
              not baselined — a proposal, never a decision
   :issue     a GitHub issue, whose body is the brief
   :pickup    handed to nido directly, bypassing triage on purpose: the ticket
              body is the only statement of scope anywhere
   :scratch   a one-off with no external ref at all"
  [w kinds]
  (cond
    ;; The birth entry, not a stored stage: a one-off is one because its ledger says it was born
    ;; one. A status entry, so `kinds` does not hold it — asked of the index directly.
    (some #(= :scratch (:kind %)) (:entries w)) :scratch
    (contains? kinds :triage)   :triaged
    (or (contains? kinds :proposed-ticket) (contains? kinds :proposed-tickets)) :proposal
    (contains? kinds :issue)    :issue
    :else                       :pickup))

;; ── Reading the ledger ──────────────────────────────────────────────────────

(defn- kinds
  "The set of entry kinds this ledger holds that record the work. Read from the INDEX rather than
   by parsing every entry: the index is what `append-entry!` maintains, and a presence question
   does not need a payload.

   A status entry — a close, a stage set — is not among them: it records a decision about the
   workstream, not a record the arc is made of, and a ledger holding only one is as empty of the
   work as one holding none."
  [w]
  (into #{} (comp (map :kind) (remove ws/status-kinds)) (:entries w)))

(def ^:private legible-kinds
  "Every entry kind this vocabulary knows how to read — whether it carries a
   position itself, evidences how the work arrived, or records a round taken
   over one of those.

   Its job is to tell an EMPTY ledger from an ILLEGIBLE one, which the fold
   cannot otherwise do: both fall past every clause, and answering `:intake` for
   both means telling a workstream that has already been implemented to go and
   establish its intent. That is advancing on a default, which is the one thing
   the refusal invariant forbids.

   Live ledgers hold kinds from before this vocabulary — `:impl`, `:decision`,
   `:resolution` — stored as verbatim markdown because they are absent from
   report/event-schemas. Almost all of them are on closed workstreams and place
   as :shipped from `:closed` alone, never reaching here. One open workstream
   does not, and it is the reason this set exists rather than a hypothetical."
  #{:ticket :issue :triage :triage-accepted :proposed-ticket :proposed-tickets :intent
    :baseline :baseline-review
    :design :design-decision :design-verdict :design-approved :design-cleared
    :implementation-plan :implementation-completed
    :review :review-analysis :improvement-decision :improvement-landed
    :blocker :blocker-answered :retraction
    :findings :pr-opened :ship-submitted :landing :merged :phase-gate :layer-completed
    :qa-plan :qa-walk :sent-back
    ;; An Establish workstream's records: the standard arc places it while it stress-tests.
    :establish :establish-proposed :establish-rejected :establish-concluded})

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

(def ^:private stage-of-next
  "The spine stage each next action is work IN — where the unit is, read off what
   it is owed rather than off what it last wrote.

   A next action absent here has no spine stage: :publish-draft-pr is past the
   unit, and :answer-blocker is a halt, which `of` sees through to the stage
   underneath it."
  {:establish-intent         :intent
   :write-baseline           :design
   :rebaseline               :design
   :design                   :design
   :decide-design            :design
   :implement                :implementation
   :review-implementation    :implementation
   :address-findings         :implementation
   :review-slice             :implementation
   :walk-qa                  :qa
   :plan-qa                  :qa
   :address-qa               :implementation})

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

(defn- unanswered-blocker
  "The :seq of the newest blocker no :blocker-answered names, or nil.

   An answer names the blocker it answers, and that is the only thing that answers one: not a
   later record of any kind, and not an answer naming another blocker. Answers given in a
   session's chat are recorded with `bb nido:workstream:blocker:answer`, so a halt the work went
   on past without one is a halt nobody recorded answering — which is what this reports.

   Blockers are found on the index, not by parsing them: a blocker whose payload no longer reads
   was still raised, and nothing answered it."
  [project ws-id w]
  (when (contains? (into #{} (map :kind) (:entries w)) :blocker)
    ;; :blocker-seq, flat — an answer names the position it answers, and does not
    ;; nest it the way a design nests its :baseline.
    (let [answered (into #{} (keep :blocker-seq)
                         (ws/entries-of project ws-id :blocker-answered))]
      (->> (:entries w)
           (filter #(= :blocker (:kind %)))
           (remove #(contains? answered (:seq %)))
           last
           :seq))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :int]]}
  owed-blocker
  "The :seq of the blocker `:blocked` places the workstream on — the current generation's
   newest blocker no :blocker-answered names — or nil.

   PUBLIC because the gate has to answer the same blocker the position is halted on. Once
   another record lands on top of the blocker, the gate's latest report is no longer that
   blocker. A gate reading only the latest report then offers nothing for a question that
   still holds the workstream."
  [project ws-id]
  (when-let [whole (ws/read-ws project ws-id)]
    (unanswered-blocker project ws-id (update whole :entries generation/current-span))))

(def ^:private notion-done
  "Notion statuses that are a person settling the ticket as far as nido is concerned. Review is
   among them: a ticket in human review has left nido's hands, and keeping it on the board until
   its ledger catches up would list work nobody here owes."
  #{"Done" "Not Done" "Review"})

(defn- notion-settlement
  "The newest :notion-status entry when it settles the ticket and no stage was chosen since — a
   :stage-set or a :reopened newer than it takes the work back out — else nil. The newer decision
   wins, so a ticket settled in Notion after a stage choice is settled, and one chosen back onto
   a stage after it is not.

   Both are found on the index and the newest status read by its :seq: an unreadable newest status
   settles nothing, rather than letting an older one it replaced settle the ticket, and an
   unreadable stage choice still takes the work back out."
  [project ws-id w]
  (let [newest (fn [kinds] (last (filter #(kinds (:kind %)) (:entries w))))
        seen   (some->> (newest #{:notion-status}) :seq (ws/entry-at-seq project ws-id))
        moved  (or (:seq (newest #{:stage-set :reopened})) 0)]
    (when (and (contains? notion-done (:status seen)) (> (:seq seen) moved))
      seen)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :Workstream] [:maybe :map]]}
  settled-in-notion
  "The :notion-status entry by which a person settled the ticket of `whole` — the workstream as
   read, every generation — in Notion, or nil: nil once it is closed, and while the current
   generation holds an unanswered blocker, since only an answer naming its seq clears one. `of`
   places a workstream this answers for where a close is."
  [project ws-id whole]
  (when-not (or (ws/closure whole)
                (unanswered-blocker project ws-id (update whole :entries generation/current-span)))
    (notion-settlement project ws-id whole)))

(defn- layer-progress
  "{:done :of} for the layers finished under `design` after entry `since`, or nil when none.
   Counted per seat and summed: within a seat, done counts distinct layer indices and :of is what
   the earliest of its layers planned, so two seats' layers at one position are two layers. Layers
   naming no seat are one seat's.

   `since` is 0 for the progress a workstream reports — every layer citing the design, whatever
   came after it — and the newest :phase-gate for placement: a new phase starts its layers afresh.
   A findings round does not: it unbuilds no layer, so it erases neither the count nor the
   :implementing it places once the round's halt clears."
  [project ws-id w design since]
  (when design
    (let [layers (->> (ws/entries-of project ws-id :layer-completed)
                      (filter #(and (= (:seq design) (get-in % [:design :seq]))
                                    (> (:seq %) since))))]
      (when (seq layers)
        (let [seats (vals (group-by :seat layers))]
          {:done (transduce (map #(count (into #{} (map :layer) %))) + seats)
           :of   (transduce (map #(:of (first %))) + seats)})))))

(def ^:private post-layer-kinds
  "Kinds that record the work under a design past its layers: implemented, reviewed, published."
  #{:implementation-completed :review :pr-opened})

(defn- newest-phase-gate
  "The seq of the newest :phase-gate entry, or 0 when there is none."
  [w]
  (->> (:entries w)
       (filter #(= :phase-gate (:kind %)))
       (map :seq) (reduce max 0)))

(defn- retracted-position
  "The retracted position `standing` places a workstream at, or nil — given the
   standing `reentry/current-standing` says answers for its current records.

   Standing decides what a retraction unseats, and a retraction that unseats
   nothing the work rests on places nothing, whichever retraction is newest.
   This names the position whose next stage writes the replacement.

   A retracted baseline corrected AFTER the retraction is not a halt: the work
   owed is the design citing the correction, which re-entry already routes. A
   correction written before it was written without knowing the survey was
   false, and answers nothing."
  [standing]
  (let [{:keys [reason seq replaced-by]} (:blocked standing)]
    (case reason
      :design-retracted  :design-retracted
      :premise-retracted (when-not (and replaced-by (> replaced-by seq))
                           :premise-retracted)
      :goal-retracted    :intent-retracted
      nil)))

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

;; ── The fold ────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:function [:=> [:cat :any] :boolean] [:=> [:cat :any :any] :boolean]]}
  implementation-review-passed?
  "Whether `w`'s newest :review over the implementation written after its newest restart
   (`reentry/restart`) passed — its status :clean or :converged — and no build was recorded
   after it, so it judged the change as it stands. A newer review that ended otherwise withdraws
   an older pass, and a restart withdraws every review before it: a candidate sent back is a
   candidate again only once a review after the send-back passes. Read off the whole workstream,
   so a workstream of several units is ready only once the review over all of their work passed.

   With `reviews`, the review is the newest among those records — the fold passes its clamped
   trail, so only a review that stands counts — while the newest build is still `w`'s, read
   through `standing/newest-build` as the QA reading reads it. A build the trail does not keep,
   such as a layer built to fix a failed walk, still withdraws the pass."
  ([w] (implementation-review-passed? w (:entries w)))
  ([w reviews]
  (let [since  (or (reentry/restart w) 0)
        review (last (filter #(and (= :review (:kind %)) (> (:seq %) since)) reviews))
        built  (standing/newest-build w)]
    (boolean (and review
                  (or (nil? built) (> (:seq review) (:seq built)))
                  (#{:clean :converged} (:status (entry/parsed w (:seq review)))))))))

(defn- implementation-review-owes-agent?
  "Whether `w`'s newest :review over the implementation among `reviews`, written after its newest
   restart and judging the change as it stands (no build recorded after it), ended :agent — it
   found something the design is missing, an unaccounted function, a disputed claim — so the
   workstream's agent owes that before anything is landed. Read as `implementation-review-passed?`
   reads its review."
  [w reviews]
  (let [since  (or (reentry/restart w) 0)
        review (last (filter #(and (= :review (:kind %)) (> (:seq %) since)) reviews))
        built  (standing/newest-build w)]
    (boolean (and review
                  (or (nil? built) (> (:seq review) (:seq built)))
                  (= :agent (:status (entry/parsed w (:seq review))))))))

(defn- qa-declared?
  "Whether recipe binding `b` (`ws/recipe-binding`) takes on the QA stage — it declares :qa. A
   declaration `project/qa` refused when it was bound reads as declared: QA is then owed, and
   nothing lands on a misspelling past a stage nobody switched off."
  [b]
  (some? (:qa b)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :map]}
  qa
  "Workstream `ws-id`'s QA reading — `standing/qa`'s answer, told whether the recipe it is bound to
   declares :qa, as placement reads it beside the landing it is bound to. With :declaration, the
   refusal its binding holds when the registry refused the declaration. A workstream bound to no
   recipe reads owed and blocked (`ws/unbound-why`): whether it takes QA is not known, so no
   reading of it may let it land."
  [project ws-id]
  (if-let [b (ws/recipe-binding project ws-id)]
    (cond-> (standing/qa project ws-id (qa-declared? b))
      (map? (:qa b)) (assoc :declaration (:qa b)))
    (assoc (standing/qa project ws-id true)
           :state :owed :indeterminate? true
           :blocked {:reason :unbound :detail (str ws-id " " ws/unbound-why)})))

(defn- place
  "The position, given everything already read. Pure — every argument is a fact
   the caller gathered, so the precedence order is readable in one screen and
   testable without a ledger on disk.

   The order is the claim. Halts and terminals first, because they outrank the
   record trail underneath them; then implementation backwards from published;
   then the record arc. Each clause names a fact that is true of the ledger, so
   a position is always answerable by pointing at an entry."
  [{:keys [closed? closed-outcome findings-open? blocker-seq retraction ks design-envisioned? approved?
           cleared? re-entry trail-records layers triage-unaccepted? class-position
           merge-granted? review-passed? review-owes-agent? lands-pr? qa-state qa-product? establish-position
           refusal]}]
  ;; THE CLAMP. The four trail clauses below place a stage by whether a kind is
  ;; present in the index, and an index is append-only — so each of them, once
  ;; true, is true for ever. `re-entry` is the reading that says how far up the
  ;; ledger is still good for, and swapping the set those four consult is what
  ;; stops the position outliving the records under it. Everything ABOVE them is
  ;; already a statement about now and is deliberately left alone: a closed
  ;; workstream is closed and a blocked one is blocked, whatever the design
  ;; underneath did.
  ;;
  ;; A SET rather than a flag, because a stage is passed when it holds a record
  ;; of the design being built now — not when every record it holds is current.
  ;; A flag makes the first stale entry permanent: a workstream that redesigned,
  ;; re-approved and re-implemented would still be held at the implementation by
  ;; the record it had just superseded, and could never reach the review again.
  ;;
  ;; THE SECOND CLAMP, one rung down. Re-entry at the design rung says the design
  ;; does not stand, and the two clauses that read the design by presence —
  ;; decided, and merely designed — would still place the workstream on it: a
  ;; design whose premise moved was sent to be decided, or to a grant nothing
  ;; accepts. So neither may speak, and the fold goes on down to whichever rung
  ;; is owed — the verification, or the design that replaces it. Indeterminate
  ;; standing is exempt: nothing is owed on a ledger nobody can read, so the
  ;; position stays where the design put it and the round refuses there.
  (let [;; The kinds of the records the trail clauses read (`trail-records`), so the record
        ;; that placed a trail position is nameable (`placed-by`). Absent, the whole index.
        trail-ks       (if trail-records (into #{} (map :kind) trail-records) ks)
        ;; The passed review, only while it stands in the trail: one under a design since
        ;; superseded passed a change nobody is building now, and advances nothing. The caller
        ;; reads `review-passed?` off these same trail records, so the review that passed is the
        ;; one that stands; the presence check holds a caller that passes the fact bare to it.
        review-stands? (and review-passed? (contains? trail-ks :review))
        ;; Landable as it stands: a PR-landing project lands its open PR, any other its working
        ;; copy — so there a review standing in the trail is the whole of it, passed or not, and
        ;; the arc never asks for a draft PR the landing does not take. Whether the review passed
        ;; only decides which landing position it is.
        landable?      (or (contains? trail-ks :pr-opened)
                           (and (false? lands-pr?) (contains? trail-ks :review)))
        design-stands? (not (and (= :design (:stage re-entry))
                                 (not (:indeterminate? re-entry))))
        ;; QA that holds the landing: owed, or failed. Under :off, :not-applicable or :passed —
        ;; or a caller that read none — the fold places what it always placed.
        qa-holds?      (contains? #{:owed :failed} qa-state)]
    (cond
    ;; An Establish workstream whose decidable proposal awaits the person is theirs to decide,
    ;; whatever else its records say — its own landing closed it, and the proposal waited for
    ;; that — unless a question is already put to them or findings stand open.
    (and (= :establish-proposed establish-position) (not blocker-seq) (not findings-open?))
    :establish-proposed

    ;; :closed is the authority on `done`, and a :merged entry is NOT: every
    ;; :merged stays in the ledger for ever, while a phase plan and a findings
    ;; round both reopen a workstream after one. The close's OUTCOME is what
    ;; tells a plan with more to land from an end.
    (and closed? (= :between-phases closed-outcome)) :awaiting-gate
    closed?                        :shipped
    blocker-seq                    :blocked
    findings-open?                 :findings-open
    ;; A slice its recipe would place to land, whose QA holds the landing — owed or failed — is
    ;; placed by that QA instead, as any workstream is [newest-walk-decides-placement]. A slice
    ;; whose landing is already under way stays there: the grant was given and is being spent.
    ;; As [qa-gates-the-candidate] places any workstream: a review in the trail that no longer
    ;; passes — a build recorded since, as after a failed walk's fix — is owed again before QA,
    ;; whatever the drain's clearance says, on the slice's own recipe (:slice-implemented, next
    ;; :review-slice); one that ended owing the agent is the agent's.
    (and qa-holds? (#{:slice-reviewed :slice-cleared :slice-autonomous} class-position))
    (cond
      (= :failed qa-state)                                    :qa-failed
      (and review-owes-agent? (contains? trail-ks :review))   :review-owed
      (and (contains? trail-ks :review) (not review-stands?)) :slice-implemented
      :else                                                   (if qa-product? :qa-owed :qa-unplanned))

    ;; A drain or a slice is read against its own recipe, never the standard arc it does not owe.
    class-position                 class-position

    ;; Standing's answer, placed: what the retraction unseats decides where the
    ;; work goes back to, and each position's next stage writes its replacement.
    retraction                       retraction

    ;; A round judged the design itself wrong. Not a question for a person: the
    ;; work goes back to the design, and a superseding design answers it — the
    ;; redesign raising a blocker when it needs a person. Below :blocked on
    ;; purpose, so a question already put to a person is answered first.
    (= :design-invalidated (:reason (:because re-entry))) :design-invalidated

    ;; The goal the newest survey was scoped for was replaced. The survey is
    ;; owed again, and before anything written over it: a review of it and a
    ;; design over it would both stand on a goal nobody holds, and the boundary
    ;; refuses both. Below the judgements somebody derived about the design,
    ;; which `reentry` already lets through first.
    ;; The same rung reached because the workstream's own change merged after the survey was
    ;; taken: a reopened workstream surveys the area as its landing left it.
    (and (= :baseline (:stage re-entry))
         (#{:survey-predates-merge :premise-predates-merge} (get-in re-entry [:because :reason])))
    :survey-predates-merge
    (= :baseline (:stage re-entry))      :goal-superseded

    ;; QA THAT HOLDS keeps the workstream off every position whose next action is a landing —
    ;; :land-granted, :release-candidate, :published — and off :reviewed, whatever the review and
    ;; the grants say: a walk is evidence about the change as built, so the landing waits on it.
    ;; A failed walk sends the work back to the build. Owed with the review passed and standing in
    ;; the trail, the plan is walked — or written, while no :product plan is the newest citing the governing design.
    ;; Owed with a review in the trail that no longer passes — a build was recorded since, as
    ;; after a failed walk's fix — the review is owed again.
    (= :failed qa-state)                 :qa-failed
    ;; THE REVIEW OWES THE AGENT: the newest implementation review standing in the trail ended :agent
    ;; — a claim the design is missing, a public function nothing accounts for, a claim disputed —
    ;; and no build since. The agent settles it and reviews again; until then it is placed here,
    ;; above QA owed and every position whose next action is a landing, whatever the grants or the
    ;; landing declaration say. Below a failed walk only: that owes a build, not a landing, and the
    ;; build recorded after the review leaves it owed again, so its gaps are found once more.
    (and review-owes-agent? (contains? trail-ks :review)) :review-owed
    (and (= :owed qa-state) review-stands?) (if qa-product? :qa-owed :qa-unplanned)
    (and qa-holds? (contains? trail-ks :review)) :implemented

    ;; The current landing was refused (`landing-refusal`), and no attempt or ledger grant since
    ;; unseated it: placed wherever a landing position would otherwise be, so nothing reads it as
    ;; ready to land while a refusal stands in the way.
    (and refusal landable? (not qa-holds?)) :landing-refused
    ;; The person granted the landing (`ws/unspent-grants`) and it has not landed since: the next
    ;; move is the seat's, which nido instructs, so no gate offers Land again.
    (and merge-granted? landable? (not qa-holds?)) :land-granted
    (and review-stands? landable? (not qa-holds?)) :release-candidate
    (and landable? (not qa-holds?))      :published
    ;; Only where the landing names a PR: anywhere else a review in the trail is landable.
    (contains? trail-ks :review)         :reviewed
    (contains? trail-ks :implementation-completed) :implemented
    ;; Layer entries cite the design they were built under, and `layers` counts only those
    ;; citing the newest one since the newest phase gate — so a re-designed or reopened workstream
    ;; is not held here by layers of work it has since moved past. A findings round is not such a
    ;; cut: once its halt clears, the layers built under the design still place the work here —
    ;; unless the design was implemented, reviewed or published since, after which the layers
    ;; are progress alone and the caller passes none. And only on a design something said may be
    ;; built: a layer recorded under one its round never cleared does not walk past the decision.
    (and layers design-stands? (or approved? cleared?)) :implementing
    approved?                      :design-approved
    ;; The clearance is READ rather than reached. A clearance is a record a round
    ;; appended, so this is a citation like every other clause here — not a
    ;; declaration being trusted about itself.
    ;;
    ;; Asked of STANDING rather than of the index, because the question is
    ;; whether THIS design is cleared. A bare presence test passes a workstream
    ;; that cleared D1 and then appended a :challenges D2 straight to :implement
    ;; on a clearance that names neither it nor anything it stands on.
    cleared?                       :design-cleared
    ;; An older design nothing cleared: converging reads only an envisioned one, so it is owed
    ;; again in the shape the Design stage writes. A cleared or granted one is built as it stands.
    (and design-stands? (contains? ks :design) (not design-envisioned?)) :design-predates-fabric
    (and design-stands? (contains? ks :design)) :designed
    ;; A survey written owes its design. No review of it stands between: the design round
    ;; checks the survey's claims the design rests on.
    (contains? ks :baseline)       :baselined
    ;; A :triage is NOT a goal. It proposes candidate directions and belongs to
    ;; the workstream; a unit begins where somebody states what this change is
    ;; for. So a triaged workstream owes an :establish-intent it did not owe
    ;; before, which is the price of a goal that can be amended rather than only
    ;; abandoned.
    (contains? ks :intent)         :intent-stated
    triage-unaccepted?             :triage-awaiting

    ;; An empty ledger IS :intake — that is a pickup, and its own row in the
    ;; routing table. A ledger with entries none of which this vocabulary reads
    ;; is a different fact and must not collapse into the same answer.
    (and (seq ks) (empty? (filter legible-kinds ks)))
    :unplaceable

    :else                          :intake)))

(defn- trail-records
  "The records `place`'s trail clauses read, oldest first: what a re-entry says still stands, else
   what stands since the newest restart — a :phase-gate, :findings or :sent-back — else every entry but those
   made under a design older than `design`. With no re-entry no stage is held by such records
   alone, so dropping them changes no kind the clauses see; it changes which record placed one.
   The one selection both the position and the record that placed it (`placed-by`) are read from."
  [w design re-entry]
  (cond re-entry (or (:trail-records re-entry) [])
        :else    (or (reentry/standing-trail-records w design)
                     (let [stale (when design
                                   (into #{} (map :seq) (:stale (reentry/trail-standing w (:seq design)))))]
                       (cond->> (:entries w) (seq stale) (filterv #(not (stale (:seq %)))))))))

(defn- placed-by
  "The :seq of the record `place` read to put the workstream at `pos` when a person owes the move
   it names, or nil: the blocker it halts on, the invalidating verdict re-entry names, the
   verdict nobody accepted, the newest
   publication among the trail records that placed :published (the newest review, where the
   landing names no PR and none was opened), the recipe proposal pending
   approval, the census that read the drain exhausted. :awaiting-gate is placed by a close,
   a status entry; the question it owes is the phase's exit criterion, not a record's. A cleared
   slice is placed by its drain's :slice-cleared, a record on another ledger, so none of its own
   names it.

   Read from the same facts `place` read, so the record a gate asks from is the one that put
   the workstream there — never a second, per-kind reading of the ledger."
  [pos {:keys [blocker-seq re-entry trail-records verdict-seq drain-records lands-pr?
              establish-records refusal]}]
  (case pos
    :blocked            blocker-seq
    ;; The refusal that placed it: what Try again and Send back answer.
    :landing-refused    (:seq refusal)
    :design-invalidated (get-in re-entry [:because :seq])
    :triage-awaiting    verdict-seq
    ;; What lands: the newest PR opened, else — where the landing names no PR — the newest review.
    :published          (:seq (last (or (seq (filter #(= :pr-opened (:kind %)) trail-records))
                                        (when (false? lands-pr?)
                                          (filter #(= :review (:kind %)) trail-records)))))
    ;; The converged review that made it a candidate: what a Land is checked against.
    :release-candidate  (:seq (last (filter #(= :review (:kind %)) trail-records)))
    :recipe-proposed    (:proposal drain-records)
    :claim-proposed     (:claim drain-records)
    :drain-exhausted    (:census drain-records)
    :establish-proposed (:proposal establish-records)
    nil))

(def ^:private next-by-position
  "What each position hands to next: the stage, and the mode that stage runs in.

   A stage's mode is fixed by its position, which is why naming it here asks for
   no derivation the projection was not already making — and why the mode, not
   the disposition, is what the driver stamps onto a Run. Several stages run in
   :mechanical mode and all of them follow an :advance, so a disposition could
   never select one.

   The two terminal positions map to nil, and that is the answer rather than a
   gap: a published draft PR ends this arc — landing it is `nido ship` and stays
   a human's gesture — and a merged workstream is done. Distinguish that from
   :human, which is a next action nobody but a person can take."
  {:intake            {:stage :establish-intent      :mode :authoring}
   ;; A stated goal owes its design — envisioned in one stage, on the fabric, with no survey
   ;; record before it (`nido.review.envision`).
   :intent-stated     {:stage :design                :mode :authoring}
   :triage-awaiting   {:stage :accept-triage         :mode :human}
   :baselined         {:stage :design                :mode :authoring}
   :designed          {:stage :decide-design         :mode :mechanical}
   ;; An older design nothing cleared: envisioned again, superseding it (`place`).
   :design-predates-fabric {:stage :design           :mode :authoring}
   :design-approved   {:stage :implement             :mode :working-copy}
   :design-cleared    {:stage :implement             :mode :working-copy}
   :implementing      {:stage :implement             :mode :working-copy}
   :implemented       {:stage :review-implementation :mode :mechanical}
   :reviewed          {:stage :publish-draft-pr      :mode :working-copy}
   ;; QA: the walk and the plan are records an agent writes, the walk driving agent-browser at the
   ;; session's running app; a failed walk is a build defect, fixed in the working copy.
   :qa-owed           {:stage :walk-qa               :mode :authoring}
   :qa-unplanned      {:stage :plan-qa               :mode :authoring}
   :qa-failed         {:stage :address-qa            :mode :working-copy}
   ;; What the implementation review left owed: settled in the working copy, then reviewed again.
   :review-owed       {:stage :address-findings      :mode :working-copy}
   ;; What a survey record used to be owed for — a retracted premise, an amended goal, the
   ;; workstream's own merge after the design was written — is answered by envisioning the design
   ;; again: the stage reads the design as it is now, so no survey record precedes it.
   :premise-retracted {:stage :design                  :mode :authoring}
   :goal-superseded   {:stage :design                  :mode :authoring}
   :survey-predates-merge {:stage :design              :mode :authoring}
   ;; A retracted DESIGN wants a new design, not a new survey. The premise was
   ;; never in question — somebody found the commitment untrue.
   :design-retracted  {:stage :design                 :mode :authoring}
   ;; A retracted INTENT wants the goal restated: an intent superseding it.
   :intent-retracted  {:stage :establish-intent       :mode :authoring}
   ;; A review found the design itself wrong: it is redesigned, as a retracted
   ;; design is, and the superseding design is decided again. The redesign raises
   ;; a blocker when the verdict leaves it a question only a person can answer.
   :design-invalidated {:stage :design                :mode :authoring}
   :findings-open     {:stage :address-findings      :mode :working-copy}
   ;; A gate is asserted with the evidence a person looked at; nothing nido can
   ;; run observes production, so the stage is theirs.
   :awaiting-gate     {:stage :assert-gate           :mode :human}
   :blocked           {:stage :answer-blocker        :mode :human}
   ;; The arc's last move is a person's: landing a published draft is their gesture, and a
   ;; board that called it nobody's showed a ready PR as finished.
   :published         {:stage :land                  :mode :human}
   ;; Refused: a unit clears the refusal — rebases, resolves, re-checks — and lands again. From the
   ;; third refusal in a row the move is the person's instead (`refusal-next`).
   :landing-refused   {:stage :clear-refusal         :mode :working-copy}
   ;; Granted: the seat lands it by its project's procedure, so nobody owes a person's move.
   :land-granted      {:stage :land                  :mode :working-copy}
   ;; A candidate: Land is the person's move — on Needs you as a landing, offering Land, never a question.
   :release-candidate {:stage :land                  :mode :release}
   ;; A drain's recipe: the coordinator proposes a recipe, the person approves it, nido takes the
   ;; census, the coordinator runs the drain, and the person closes it once the census reads zero.
   ;; The claim first: the coordinator's Design stage envisions what the drain establishes, and the
   ;; person approves it as design, before any recipe.
   :claim-owed        {:stage :establish-claim       :mode :authoring}
   :claim-proposed    {:stage :approve-claim         :mode :human}
   :drain-chartered   {:stage :propose-recipe        :mode :authoring}
   :recipe-proposed   {:stage :approve-recipe        :mode :human}
   :awaiting-census   {:stage :take-census           :mode :mechanical}
   :draining          {:stage :coordinate            :mode :authoring}
   :drain-exhausted   {:stage :close-drain           :mode :human}
   ;; Autonomous: nido's drain pass closes it once its exit holds (`lane-drain/advance!`).
   :drain-closing     {:stage :close-drain           :mode :mechanical}
   ;; A slice's recipe: implemented and reviewed against its recipe version, cleared by its drain's
   ;; coordinator, landed by the person (or under the person's grant).
   :slice-started     {:stage :implement             :mode :working-copy}
   ;; Its own stage: the implementation review run with the slice's batch as :must-hold — every
   ;; instance must hold at its tip — whose :review cites the batch, `{:batch {:plan p :instances
   ;; [...]}}`, what `ws/slice-review-passed?` reads.
   :slice-implemented {:stage :review-slice          :mode :mechanical}
   ;; Reviewed, it is the person's to land: their Land through the drain (`lane-drain/land!`) lands
   ;; it, as an override while its coordinator has not cleared it. The clearance says only whether
   ;; Land is an override — the coordinator is another workstream's conductor, and a slice read as
   ;; owing it read stalled, its Wake reaching the one conductor that cannot clear it.
   :slice-reviewed    {:stage :land                  :mode :human}
   :slice-cleared     {:stage :land                  :mode :human}
   ;; Who owes a cleared slice follows its drain's mode (record-drain's `slice-position`): on an
   ;; autonomous drain nido's drain pass grants its landing; a landing under way is the slice's
   ;; seat's, on its conductor's direction, whoever granted it — neither raises a gate.
   :slice-autonomous  {:stage :land                  :mode :mechanical}
   :slice-landing     {:stage :land                  :mode :working-copy}
   ;; An Establish proposal: the person confirms or rejects it on the Establish tab.
   :establish-proposed {:stage :decide-establish     :mode :human}
   :shipped           nil
   :unplaceable       nil})

(defn ^{:malli/schema [:=> [:cat :any :keyword] [:maybe :map]]}
  next-action
  "The stage to run next and the mode it runs in, or nil at a terminal position.

   `intake-kind` changes only the first step, and only its shape rather than its
   name: establishing intent from a triage entry, a Slack proposal, an issue body
   or a bare ticket are four different readings of the same stage. The stage is
   therefore the same value and the kind rides beside it, so a driver dispatches
   on one thing and the authoring turn is told which reading to make."
  [position kind]
  (when-let [a (get next-by-position position)]
    (cond-> a
      (= :establish-intent (:stage a)) (assoc :from kind))))

(defn- owed-stages
  "The stages `reading` — `ws/goal-amendment`'s — still owes, given whether its newest design is
   cleared: the design envisioned again under the amended goal, then converged. No survey is owed:
   the Design stage reads the design itself."
  [{:keys [goal baseline-stale? design design-stale?]} {:keys [decided?]}]
  (let [design? (or (nil? design) design-stale? baseline-stale?)
        decide? (or design? (not decided?))]
    (cond-> []
      design? (conj (cond-> {:stage :design :intent goal}
                      design (assoc :supersedes design)))
      decide? (conj {:stage :decide-design :intent goal :design (when-not design? design)}))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :int] [:vector :map]]}
  amendment-owed
  "The stages the amendment of the goal at `goal-seq` still owes its unit, in order, each
   carrying the live goal it serves as :intent and the seqs its record cites, supersedes or
   judges: a :rebaseline while the unit's newest survey stands on the replaced goal, a :design
   citing both while the newest design stands on the replaced goal or the survey is still to be
   written, and its
   :decide-design until a round's decision lets that design proceed. [] when the goal was never
   amended, nothing in its unit was built on what it replaced, or every stage is passed.

   ONE FUNCTION OF A GOAL, answered for whichever unit the caller names — the pipeline names
   the unit of its newest survey's goal, a refusal the unit of the goal the refused record
   reached — so two callers asking about one unit cannot get two chains. Which records still
   stand on the replaced goal is the ledger's reading; which verdict decides is standing's, never
   re-derived here. Here rather than in the ledger
   because a review and a decision are stages of the arc. Stages and seqs, no wording: a
   surface says them in its own terms. A seq a stage would cite that is not yet on the ledger
   is nil."
  [project ws-id goal-seq]
  ;; Over the current generation's span, as the fold places the arc: a design an earlier
  ;; generation built on the replaced goal is no record this one still owes a stage over.
  (let [w (some-> (ws/read-ws project ws-id) (update :entries generation/current-span))]
    (if-let [{:keys [baseline design] :as reading} (when w (ws/goal-amendment w goal-seq))]
      (owed-stages reading
                   {:decided? (boolean (when design
                                         (standing/proceeding? project ws-id design)))})
      [])))

;; The positions the record arc places whose next stage is an amendment's own rung. A
;; halt, a terminal or a retraction outranks the amendment there, and some of those name
;; one of its stages too, so matching on the stage alone would hand them its chain.
(def ^:private amendment-positions
  "The positions whose next stage can be an amendment's own: the moved goal's, and the arc's
   ordinary rungs the rest of the chain passes through. A retracted position can name the same
   stage — :premise-retracted a :rebaseline, :design-retracted a :design — and the action it
   chose is the retraction's, so it is not here."
  #{:goal-superseded :baselined :designed})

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

;; ── The arc, at stage granularity ───────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :project/id :any] :any]}
  reviewed-under-version?
  "Whether slice `w`'s newest review judged against the recipe version it runs under passed —
   `ws/slice-review-passed?`, the one reading of a slice's readiness its landing reads too."
  [_project w]
  (ws/slice-review-passed? w))

(defn- class-position
  "The position a drain or a slice is at on its own recipe, or nil for every other workstream,
   which the standard arc places — read by record-drain's `drain-position` and `slice-position`,
   the one reading of each, never derived here."
  [project w]
  (cond
    (drain/drain? w) (drain/drain-position project w)
    (drain/slice? w) (drain/slice-position project w)))

(def ^:private landing-boundary-kinds
  "The kinds that end a landing: what is refused before the newest of them belongs to a landing
   that is over — history, which places nothing."
  #{:merged :phase-gate :reopened :sent-back})

(def ^:private refusals-before-the-person
  "How many refusals in a row nido clears on its own before the move is the person's."
  3)

(defn- ^{:malli/schema [:=> [:cat [:sequential :map] [:sequential :map] [:sequential :int]] [:maybe :map]]}
  landing-refusal
  "The refusal that places workstream `entries` (its index rows) at :landing-refused, given its
   `landings` (its :landing records, parsed, each with :seq) and the seqs of the :merge grants its
   ledger records unspent — or nil.

   Only the current landing counts: its :refused written after the newest :merged, :phase-gate,
   :reopened and :sent-back, and its :ejected that name a PR a :submitted written after that
   boundary names, written after that :submitted. Of those, the newest places the workstream
   when it is newer than the landing's newest :submitted and than every unspent ledger grant.
   The refusals in a row are the current landing's written after its newest :renewed; a
   :submitted does not start them again.

   {:seq :words :in-a-row n :row [{:seq :words} …] :renewed <seq of its newest :renewed, or nil>}
   — :words read by `report/landing-refusal-words`, the one reading every surface quotes."
  [entries landings grant-seqs]
  (let [boundary  (or (->> entries (filter #(landing-boundary-kinds (:kind %))) (map :seq) (apply max 0)) 0)
        current   (filter #(> (:seq %) boundary) landings)
        submitted (filter #(= :submitted (:step %)) current)
        refusal?  (fn [{:keys [step pr] n :seq}]
                    (case step
                      :refused true
                      :ejected (boolean (some #(and (= pr (:pr %)) (< (:seq %) n)) submitted))
                      false))
        refusals  (sort-by :seq (filter refusal? current))
        newest    (last refusals)
        renewed   (apply max 0 (keep #(when (= :renewed (:step %)) (:seq %)) current))
        row       (filter #(> (:seq %) renewed) refusals)
        words     #(report/landing-refusal-words %)]
    (when (and newest
               (> (:seq newest) (apply max 0 (map :seq submitted)))
               (every? #(> (:seq newest) %) grant-seqs))
      {:seq      (:seq newest)
       :words    (words newest)
       :in-a-row (count row)
       :row      (mapv #(hash-map :seq (:seq %) :words (words %)) row)
       :renewed  (when (pos? renewed) renewed)})))

(defn- refusal-next
  "The next action at :landing-refused, by how many refusals stand in a row: a unit clears the
   refusal while fewer than three do; from the third, the move is the person's."
  [{:keys [in-a-row]}]
  (if (< in-a-row refusals-before-the-person)
    {:stage :clear-refusal :mode :working-copy}
    {:stage :answer-refusal :mode :human}))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :map]}
  of
  "Where workstream `ws-id` is, and what should happen to it next.

   Returns {:at <position> :next {:stage :mode (:from) (:owed)} :stage <spine stage>
            :intake <kind> :read {…}} — or {:at :unplaceable :why …} when the ledger cannot be
   read at all. :owed rides on :next only when the amendment's own position chose it and its stage
   is the first the amendment of the newest survey's goal still owes: `amendment-owed`'s stages,
   in order. :settled-in-notion rides only on a ticket a person settled in Notion since its last
   stage choice and holds no unanswered blocker — the Notion status that did it — which is placed
   where a close is.

   `:read` names the sources this answer was derived from, which is the point:
   the four position vocabularies keep their jobs and this relates them, so a
   reader must be able to see which of them spoke. It is diagnostic, never an
   input to anything downstream — a caller that branched on it would be making
   this a fifth vocabulary rather than the function that relates the four."
  [project ws-id]
  (if-let [whole (ws/read-ws project ws-id)]
   (if-let [binding (ws/recipe-binding project ws-id)]
    ;; The arc is placed over the current generation's span: a re-cut's new generation re-enters
    ;; at the design round, and the trail its predecessor built places nothing, a blocker it left
    ;; unanswered included: an answer may not cite across the boundary, so one carried forward
    ;; would halt the new generation for good. Status — a close, a Notion settlement — and how the
    ;; work came in are read off the whole ledger.
    (let [w      (update whole :entries generation/current-span)
          ks     (kinds w)
          design (standing/governing-design project ws-id)
          st     (when design (standing/of-design project ws-id design))
          ;; The newest baseline's own standing: whether the goal it was scoped for
          ;; has moved, or it was retracted. Read once, for the re-entry.
          bl     (ws/latest-entry project ws-id :baseline)
          bst    (when bl (standing/of-baseline project ws-id bl))
          ;; Only where nothing cites the goal yet: once a baseline or design
          ;; exists, its own standing carries the goal's retraction.
          in     (when-not (or design bl) (ws/latest-entry project ws-id :intent))
          ist    (when in (standing/of-intent project ws-id in))
          ;; The pure arity, given what has already been read. `of*` would
          ;; otherwise re-read the workstream and re-run the standing closure —
          ;; the two most expensive things on this path, and the board runs this
          ;; once per rendered row.
          re     (reentry/of* w design st bst)
          closed (ws/closure whole)
          blocker (unanswered-blocker project ws-id w)
          ;; A ticket a person settled in Notion is settled here too: placed where a close is,
          ;; owing nobody, so the board's band and the pane's owed-by are one answer. Not over an
          ;; unanswered blocker: only an answer naming its seq clears one, and a Notion status
          ;; names none.
          settled (settled-in-notion project ws-id whole)
          layers (layer-progress project ws-id w design 0)
          verdict (standing/verdict project ws-id whole)
          decision (when design (standing/proceeding-decision project ws-id (:seq design)))
          ;; The one QA reading, told whether the workstream's recipe binding declares :qa — the
          ;; registry's as it stood at binding — read here beside the landing the binding holds.
          qa     (standing/qa* project ws-id w (standing/qa-yardstick project ws-id whole)
                               (qa-declared? binding))
          trail  (trail-records w design re)
          facts  {:class-position (class-position project whole)
                  ;; The drain records its own positions read: the proposal pending approval and
                  ;; the newest census under the current recipe.
                  :drain-records  (when (drain/drain? whole)
                                    {:proposal (:seq (last (drain/pending-proposals whole)))
                                     :claim    (:seq (drain/pending-claim whole))
                                     :census   (:seq (drain/newest-census whole))})
                  ;; record-establish's one reading of where an Establish workstream stands, and
                  ;; the proposal that placed it there.
                  :establish-position (establish/establish-position whole)
                  :establish-records  (when (establish/establish? whole)
                                        {:proposal (:seq (establish/pending-proposal whole))})
                  :closed?        (some? (or closed settled))
                         :closed-outcome (:outcome closed)
                         :trail-records  trail
                         :verdict-seq    (when (and verdict (not (:accepted? verdict))) (:seq verdict))
                         :decision-seq   (:seq decision)
                         :findings-open? (boolean (seq (standing/open-findings project ws-id)))
                         :layers         (let [gate (newest-phase-gate w)]
                                           ;; Once the design was implemented, reviewed or
                                           ;; published since its gate, layers place nothing.
                                           ;; Only a record citing THIS design says so — work
                                           ;; under an earlier one recorded late says nothing
                                           ;; about this one's layers. A record citing nothing
                                           ;; predates citation, and append order is all it has.
                                           (when-not (and design
                                                          (some #(and (post-layer-kinds (:kind %))
                                                                      (contains? #{nil (:seq design)} (:under %))
                                                                      (> (:seq %) (max gate (:seq design))))
                                                                (:entries w)))
                                             (layer-progress project ws-id w design gate)))
                         :triage-unaccepted? (boolean (and verdict (not (:accepted? verdict))))
                         :blocker-seq    blocker
                         :retraction     (retracted-position
                                          (reentry/current-standing st bst ist))
                         :re-entry       re
                         :ks             ks
                         ;; Approval is standing's answer, never re-derived
                         ;; here: it is a statement about NOW, joining the
                         ;; grant with any retraction since, and a second
                         ;; implementation of it is a second answer.
                         :approved?      (boolean (:decided? st))
                         ;; Standing's answer again, never re-derived: nothing
                         ;; blocks this design, and something said it may be
                         ;; built — a grant, or a round that owed nobody. Its
                         ;; :buildable?, not :cleared?: the arc places the work
                         ;; as before, and only the landing (land:check) and a
                         ;; review's :already-cleared wait on confirmed premises.
                         :cleared?       (boolean (:buildable? st))
                         ;; Whether the governing design is in the shape the Design stage
                         ;; writes, which is the only shape converging reads.
                         :design-envisioned? (boolean (:envisioned design))
                         ;; Read only where something is landable: the grant matters nowhere else.
                         :merge-granted? (boolean (and (or (contains? ks :pr-opened) (contains? ks :review))
                                                       (some #(= :merge (:kind %))
                                                             (ws/unspent-grants project ws-id))))
                         ;; The review from the clamped trail, the build from the span: the review that
                         ;; passed is the newest STANDING one, so a review under a design since
                         ;; superseded passes nothing the fold places — and it is judged after the
                         ;; same newest build `qa` reads, layer builds the trail drops included.
                         :review-passed? (implementation-review-passed? w trail)
                         ;; The newest standing review ended owing the workstream's agent: the
                         ;; agent addresses it before any landing is offered.
                         :review-owes-agent? (implementation-review-owes-agent? w trail)
                         ;; A declaration `landing` refuses reads as PR-landing: nothing then becomes
                         ;; a candidate before a PR is open, and its Land refuses it by name.
                         :lands-pr?      (not (false? (landing/lands-pr? (:landing binding))))
                         :qa-state       (:state qa)
                         :qa-product?    (= :product (:surface qa))
                         ;; Read only where something is landable: a refusal places nothing else.
                         :refusal        (when (or (contains? ks :pr-opened) (contains? ks :review))
                                           (landing-refusal (:entries whole)
                                                            (ws/entries-of project ws-id :landing)
                                                            (keep #(when (= :merge (:kind %)) (:seq %))
                                                                  (ws/unspent-grants project ws-id))))}
          pos    (place facts)
          kind   (intake-kind whole (kinds whole))
          next-of (fn [p]
                    (cond
                      (= :landing-refused p) (refusal-next (:refusal facts))
                      :else (next-action p kind)))
          ;; What an amendment of the newest survey's goal still owes, carried beside the
          ;; stage fired only when the position is one of the arc's and that stage is the
          ;; first owed — the rungs the arc would otherwise name one at a time. Where a
          ;; blocker or a retraction outranks it, the action is theirs and nothing rides
          ;; beside it.
          owed   (some->> (get-in bl [:intent :seq]) (amendment-owed project ws-id))
          nx     (let [n (next-of pos)]
                   (cond-> n
                     (and n (seq owed)
                          (contains? amendment-positions pos)
                          (= (:stage n) (:stage (first owed))))
                     (assoc :owed owed)))]
      (cond->
       {:at     pos
        :next   nx
        ;; The record `place` read to put the workstream here, where a person owes the move: what
        ;; a gate asks from and acts on, whatever was appended after it.
        :placed-by (placed-by pos facts)
        ;; Which move a person owes, as an identity: its stage and the entry that put it there —
        ;; the placing record, or for a phase gate the close that opened it. Two owed moves are
        ;; the same move exactly when these are equal, which is what a note recorded over one is
        ;; bound by.
        :owes   (when (= :human (:mode nx))
                  (when-let [n (or (placed-by pos facts)
                                   (when (= :awaiting-gate pos) (:seq closed)))]
                    {:stage (:stage nx) :seq n}))
        ;; The spine stage the work is IN, which the arc marks current. A halt
        ;; is not one, so a blocked unit reads at the stage it halted in — the
        ;; position the same facts place without the blocker.
        :stage  (get stage-of-next
                     (:stage (if (= :blocked pos)
                               (next-of (place (dissoc facts :blocker-seq)))
                               nx)))
        :intake kind
        ;; The QA reading the position was placed on, so the arc and every surface read the one
        ;; answer rather than a second reading of the plans and walks.
        :qa     qa
        ;; The re-entry point rides on the answer rather than only shaping it.
        ;; A reader shown a workstream clamped back to :design-approved has no
        ;; way to tell that from one that simply got there, and the surfaces and
        ;; the fallback report both need to say WHY — building either on a second
        ;; derivation would be the two-answers defect this change exists to close.
        :read   {:ledger        (count (:entries w))
                 :kinds         ks
                 :sessions      (mapv :name (ws/sessions project ws-id))
                 :standing      (when st (select-keys st [:live? :decidable? :decided?]))}}

        re (assoc :re-entry re)

        layers (assoc :layers layers)

        ;; The refusal that placed it, read once, so the brief and the row quote the same words.
        (= :landing-refused pos) (assoc :refusal (:refusal facts))

        ;; Which settlement placed it, so a surface can tell a ticket Notion settled from one
        ;; nido closed without reading the entry a second time.
        settled (assoc :settled-in-notion (:status settled))

        (= :unplaceable pos)
        (assoc :why (str "this ledger's " (count (:entries w)) " entr"
                         (if (= 1 (count (:entries w))) "y is" "ies are")
                         " all of kinds the pipeline vocabulary does not read ("
                         (str/join ", " (sort (map name ks)))
                         ") — it predates this vocabulary, so where it stands is "
                         "a human's reading, not a derivation"))))
    ;; Bound to no recipe: whether it takes QA and how it lands are not known, so it is not
    ;; placed at all rather than placed as though it declared neither.
    {:at :unplaceable :why (str "workstream " ws-id " " ws/unbound-why)})
    {:at :unplaceable
     :why (str "no workstream " ws-id " under project " (name project))}))

;; ── What every surface shows ───────────────────────────────────────────────

(def ^:private owed-by-mode
  "Who owes a move, by the mode it runs in. A release candidate's landing is the person's: nothing
   but their Land moves it, so a board that read it as nobody's showed it stalled."
  {:human :person :release :person :mechanical :machine :authoring :agent :working-copy :agent})

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :keyword]} owed-by
  "Who owes the next move of `position`, by its mode: :nobody when it names none."
  [position]
  (if-let [mode (get-in position [:next :mode])]
    (owed-by-mode mode :nobody)
    :nobody))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  activated?
  "Whether nido's recipe runs on workstream `w`: its ledger's newer :activated/:deactivated entry
   is :activated — or, for a drain slice, is not :deactivated, since the slice recipe runs on it
   from its start. A person who takes the recipe off a slice is heard as on any workstream."
  [w]
  (or (standing/activated? w)
      (and (drain/slice? w) (not (standing/deactivated? w)))))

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
  (let [position (of project ws-id)
        w        (ws/read-ws project ws-id)]
    {:position   position
     :owed-by    (owed-by position)
     :activated? (boolean (some-> w activated?))
     :paused     (boolean (some-> w standing/paused?))}))
