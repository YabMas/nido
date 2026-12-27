(ns nido.coordinator.reading.pipeline
  "Where a workstream is in its life, and what should happen to it next, derived from the ledger it
   is handed and the few facts the ledger does not hold.

   This is NOT a fifth position vocabulary. Four already exist and each keeps its
   job: the board's lifecycle stage, a Run's state, a ticket's status, a session's
   autonomy phase. What was missing is not a better one but a value saying how
   they correspond, and how the ledger's own records relate to all four. So every
   answer carries `:read` — the sources it was derived from — and a reader can see
   which of them spoke rather than having to guess.

   Two questions live here and they are deliberately one secret. Where a
   workstream IS is a fold over its ledger; what happens NEXT is that position
   paired with how the work arrived.

   What this does NOT do is decide anything `nido.coordinator.reading.standing` decides. Whether a
   design is live, whether its premise was verified, whether a human granted it — those
   are asked of standing, so there is one answer to that question in the system and not two.

   PURE over the ledger (`nido.coordinator.reading.ledger`) and what `of` calls `held`: the recipe
   the workstream is bound to, how its designs stand, where a drain or a slice stands on its own
   recipe, and its sessions' names. It reaches no I/O, so the core can derive it as a relation;
   `nido.coordinator.lane.pipeline` fetches the same for the work plane's readers and asks the same
   functions."
  (:require
   [clojure.string :as str]
   [nido.coordinator.reading.establish :as establish]
   [nido.coordinator.reading.goals :as goals]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.reentry :as reentry]
   [nido.coordinator.reading.standing :as standing]
   [nido.coordinator.report :as report]))

;; ── The vocabulary ─────────────────────────────────────────────────────────────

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

;; ── What binding a recipe says ─────────────────────────────────────────────────

(def ^{:malli/schema :string} unbound-why
  "Why a workstream bound to no recipe is neither placed nor landed: not knowing whether it takes
   QA or lands a pull request is not the same as declaring neither."
  (str "is bound to no recipe yet — the intake host binds it at its next start, or "
       "bb nido:workstream:bindings :backfill true binds it now"))

(defn- qa-declared?
  "Whether recipe binding `b` ({:qa :landing}) takes on the QA stage — it declares :qa. A
   declaration `project/qa` refused when it was bound reads as declared: QA is then owed, and
   nothing lands on a misspelling past a stage nobody switched off."
  [b]
  (some? (:qa b)))

(defn ^{:malli/schema [:=> [:cat :any] [:or :boolean [:map [:error :keyword]]]]}
  lands-pr?
  "Whether landing declaration `l` — what `project/landing` answers — lands a pull request, without
   saying which procedure it is: true for :pr-auto and :pr-squash, false for :push-main. A refusal
   is answered as that refusal, so a caller cannot read it as either."
  [l]
  (if (map? l) l (not= :push-main l)))

;; ── How the work arrived ───────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :Ledger :any] [:maybe :keyword]]}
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
  [ledger kinds]
  (cond
    ;; The birth entry, not a stored stage: a one-off is one because its ledger says it was born
    ;; one. A status entry, so `kinds` does not hold it — asked of the index directly.
    (some #(= :scratch (:kind %)) (:entries ledger)) :scratch
    (contains? kinds :triage)   :triaged
    (or (contains? kinds :proposed-ticket) (contains? kinds :proposed-tickets)) :proposal
    (contains? kinds :issue)    :issue
    :else                       :pickup))

;; ── Reading the ledger ─────────────────────────────────────────────────────────

(defn- kinds
  "The set of entry kinds this ledger holds that record the work. Read from the INDEX rather than
   by parsing every entry: the index is what `append-entry!` maintains, and a presence question
   does not need a payload.

   A status entry — a close, a stage set — is not among them: it records a decision about the
   workstream, not a record the arc is made of, and a ledger holding only one is as empty of the
   work as one holding none."
  [ledger]
  (into #{} (comp (map :kind) (remove ledger/status-kinds)) (:entries ledger)))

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

(defn- span-of
  "The ledger cut to its current generation's rows."
  [ledger]
  (update ledger :entries ledger/current-span))

(defn- unanswered-blocker
  "The :seq of the newest blocker of `span` — the ledger cut to its current generation — that no
   :blocker-answered of the ledger names, or nil.

   An answer names the blocker it answers, and that is the only thing that answers one: not a
   later record of any kind, and not an answer naming another blocker. Answers given in a
   session's chat are recorded with `bb nido:workstream:blocker:answer`, so a halt the work went
   on past without one is a halt nobody recorded answering — which is what this reports.

   Blockers are found on the index, not by parsing them: a blocker whose payload no longer reads
   was still raised, and nothing answered it."
  [ledger span]
  (when (contains? (into #{} (map :kind) (:entries span)) :blocker)
    ;; :blocker-seq, flat — an answer names the position it answers, and does not
    ;; nest it the way a design nests its :baseline.
    (let [answered (into #{} (keep :blocker-seq)
                         (ledger/of-kind ledger :blocker-answered))]
      (->> (:entries span)
           (filter #(= :blocker (:kind %)))
           (remove #(contains? answered (:seq %)))
           last
           :seq))))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :int]]}
  owed-blocker
  "The :seq of the blocker `:blocked` places the workstream on — the current generation's
   newest blocker no :blocker-answered names — or nil.

   PUBLIC because the gate has to answer the same blocker the position is halted on. Once
   another record lands on top of the blocker, the gate's latest report is no longer that
   blocker. A gate reading only the latest report then offers nothing for a question that
   still holds the workstream."
  [ledger]
  (unanswered-blocker ledger (span-of ledger)))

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
  [ledger]
  (let [newest (fn [kinds] (last (filter #(kinds (:kind %)) (:entries ledger))))
        seen   (ledger/newest ledger :notion-status)
        moved  (or (:seq (newest #{:stage-set :reopened})) 0)]
    (when (and (contains? notion-done (:status seen)) (> (:seq seen) moved))
      seen)))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :map]]}
  settled-in-notion
  "The :notion-status entry by which a person settled the ticket in Notion, or nil: nil once the
   workstream is closed, and while its current generation holds an unanswered blocker, since only
   an answer naming its seq clears one. `of` places a workstream this answers for where a close
   is."
  [ledger]
  (when-not (or (standing/closure ledger) (owed-blocker ledger))
    (notion-settlement ledger)))

(defn- layer-progress
  "{:done :of} for the layers finished under `design` after entry `since`, or nil when none.
   Counted per seat and summed: within a seat, done counts distinct layer indices and :of is what
   the earliest of its layers planned, so two seats' layers at one position are two layers. Layers
   naming no seat are one seat's.

   `since` is 0 for the progress a workstream reports — every layer citing the design, whatever
   came after it — and the newest :phase-gate for placement: a new phase starts its layers afresh.
   A findings round does not: it unbuilds no layer, so it erases neither the count nor the
   :implementing it places once the round's halt clears."
  [ledger design since]
  (when design
    (let [layers (->> (ledger/of-kind ledger :layer-completed)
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
  [ledger]
  (->> (:entries ledger)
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

(defn ^{:malli/schema [:function [:=> [:cat :Ledger] :boolean] [:=> [:cat :Ledger :any] :boolean]]}
  implementation-review-passed?
  "Whether the ledger's newest :review over the implementation written after its newest restart
   (`reentry/restart`) passed — its status :clean or :converged — and no build was recorded
   after it, so it judged the change as it stands. A newer review that ended otherwise withdraws
   an older pass, and a restart withdraws every review before it: a candidate sent back is a
   candidate again only once a review after the send-back passes. Read off the whole workstream,
   so a workstream of several units is ready only once the review over all of their work passed.

   With `reviews`, the review is the newest among those records — the fold passes its clamped
   trail, so only a review that stands counts — while the newest build is still the
   ledger's, read through `standing/newest-build` as the QA reading reads it. A build the trail does not keep,
   such as a layer built to fix a failed walk, still withdraws the pass."
  ([ledger] (implementation-review-passed? ledger (:entries ledger)))
  ([ledger reviews]
  (let [since  (or (reentry/restart ledger) 0)
        review (last (filter #(and (= :review (:kind %)) (> (:seq %) since)) reviews))
        built  (standing/newest-build ledger)]
    (boolean (and review
                  (or (nil? built) (> (:seq review) (:seq built)))
                  (#{:clean :converged} (:status (ledger/entry-at ledger :review (:seq review)))))))))

(defn- standing-review
  "The newest :review over the implementation among `reviews`, whole, while it judges the change as it
   stands: written after the newest restart, no build recorded after it — or nil. Read as
   `implementation-review-passed?` reads its review."
  [ledger reviews]
  (let [since  (or (reentry/restart ledger) 0)
        review (last (filter #(and (= :review (:kind %)) (> (:seq %) since)) reviews))
        built  (standing/newest-build ledger)]
    (when (and review (or (nil? built) (> (:seq review) (:seq built))))
      (ledger/entry-at ledger :review (:seq review)))))

(defn- implementation-review-owes-agent?
  "Whether the review that judges the change as it stands (`standing-review`) ended :agent — it
   found something the design is missing, an unaccounted function, a disputed claim — so the
   workstream's agent owes that before anything is landed."
  [ledger reviews]
  (= :agent (:status (standing-review ledger reviews))))

(defn- review-asks
  "The ids of the assumptions the review that judges the change as it stands (`standing-review`) left the
   person to accept or reject, or nil: only their answer moves it on, so running it again first ends the
   same."
  [ledger reviews]
  (let [{:keys [status person]} (standing-review ledger reviews)]
    (when (= :person status) (not-empty (vec person)))))

(defn- slice-review-owed-again?
  "Whether the slice was reviewed in the phase it is in and its newest :review of its batch no longer
   lets it land, however the slice is cleared: a build or a restart (`reentry/restart`: a findings
   round, a send-back) came after it, or `passed?` — `reading.drain/slice-review-passed?`'s answer
   over the batch as its drain holds it now, nil where that is not known — is false: it ended
   otherwise, or an instance joined the batch since. False for one never reviewed, which its recipe
   places. Read off the whole ledger, since the trail keeps nothing from before a restart."
  [ledger passed?]
  (let [review (last (filter #(and (:batch %) (> (:seq %) (newest-phase-gate ledger)))
                             (ledger/of-kind ledger :review)))]
    (boolean (and review
                  (or (false? passed?)
                      (> (max (or (reentry/restart ledger) 0) (:seq (standing/newest-build ledger) 0))
                         (:seq review)))))))

(defn- qa-over
  "The QA reading of the current generation (`standing/qa*`), told whether the project declares :qa."
  [ledger declared?]
  (standing/qa* (span-of ledger) (standing/qa-yardstick ledger) declared?))

(defn ^{:malli/schema [:=> [:cat :Ledger [:maybe :map]] :map]}
  qa
  "The workstream's QA reading — `standing/qa*`'s answer, told whether `binding`, the recipe it is
   bound to, declares :qa, as placement reads it beside the landing it is bound to. With
   :declaration, the refusal its binding holds when the registry refused the declaration. A
   workstream bound to no recipe reads owed and blocked (`unbound-why`): whether it takes QA is not
   known, so no reading of it may let it land."
  [ledger binding]
  (if binding
    (cond-> (qa-over ledger (qa-declared? binding))
      (map? (:qa binding)) (assoc :declaration (:qa binding)))
    (assoc (qa-over ledger true)
           :state :owed :indeterminate? true
           :blocked {:reason :unbound :detail (str (:id ledger) " " unbound-why)})))

;; ── The fold ───────────────────────────────────────────────────────────────────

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
           refusal slice-review-owed-again?]}]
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
        ;; decides whether Land is offered (:release-candidate) or the review is owed (:published).
        landable?      (or (contains? trail-ks :pr-opened)
                           (and (false? lands-pr?) (contains? trail-ks :review)))
        design-stands? (not (and (= :design (:stage re-entry))
                                 (not (:indeterminate? re-entry))))
        ;; QA that holds the landing: owed, or failed. Under :off, :not-applicable or :passed —
        ;; or a caller that read none — the fold places what it always placed.
        qa-holds?      (contains? #{:owed :failed} qa-state)
        ;; Where a slice's own recipe leaves it nothing but its landing.
        to-land?       (contains? #{:slice-reviewed :slice-cleared :slice-autonomous :slice-landing} class-position)]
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
    ;; A slice whose newest walk failed owes that fix wherever its recipe would place it, as any
    ;; workstream does: a batch that also owes its review again is reviewed after the build.
    (and (= :failed qa-state)
         (#{:slice-started :implementing :slice-implemented :slice-reviewed :slice-cleared
            :slice-autonomous :slice-landing} class-position))
    :qa-failed
    ;; A slice its recipe would place to land — one whose landing is granted included: the grant
    ;; stands, no landing would be let through, and what is owed is told, so the landing goes on under
    ;; that grant once it has settled. Its review comes first, whatever its QA reads: one that ended
    ;; owing the agent is the agent's; one that does not stand as passed is owed again on the slice's
    ;; own recipe (:slice-implemented, next :review-slice), whatever the drain's clearance says.
    (and to-land? review-owes-agent? (contains? trail-ks :review)) :review-owed
    (and to-land? (or slice-review-owed-again?
                      (and (contains? trail-ks :review) (not review-stands?))))
    :slice-implemented
    ;; Then its QA, as [newest-walk-decides-placement] places any workstream.
    (and to-land? qa-holds?) (if qa-product? :qa-owed :qa-unplanned)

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
  [span design re-entry]
  (cond re-entry (or (:trail-records re-entry) [])
        :else    (or (reentry/standing-trail-records span design)
                     (let [stale (when design
                                   (into #{} (map :seq) (:stale (reentry/trail-standing span (:seq design)))))]
                       (cond->> (:entries span) (seq stale) (filterv #(not (stale (:seq %)))))))))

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
  [pos {:keys [blocker-seq re-entry trail-records verdict-seq recipe-position lands-pr?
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
    :recipe-proposed    (:proposal recipe-position)
    :claim-proposed     (:claim recipe-position)
    :drain-exhausted    (:census recipe-position)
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
   ;; Landable but for a review that passed: the review is owed, and no Land is offered until it
   ;; passes and the change is a release candidate. A Land the core already holds goes on from
   ;; here, which the brief and the row say, since only they see it.
   :published         {:stage :review-implementation :mode :mechanical}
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

(def ^:private unsettled-words
  "What each position that holds a landing back says of the workstream it places."
  {:blocked       "a question on it waits for an answer"
   :findings-open "findings are open on it"
   :qa-failed     "its QA failed"
   :qa-owed       "its QA has not been walked"
   :qa-unplanned  "it has no QA plan yet"
   :review-owed   "its review left something to settle"
   :awaiting-gate "its next phase waits for its gate"
   ;; A review may have passed before any of these: what is missing is the goal or the design, not a
   ;; review. A goal restated under an envisioned design places the work at :intent-stated again.
   :intake                 "its goal has not been stated"
   :triage-awaiting        "its triage waits for the person's decision"
   :intent-stated          "its goal has no design that stands for it"
   :baselined              "its goal has no design that stands for it"
   :designed               "nothing has cleared its design"
   :design-predates-fabric "nothing has cleared its design"
   :premise-retracted     "what its design rests on was retracted"
   :design-retracted      "its design was retracted"
   :intent-retracted      "its goal was retracted"
   :design-invalidated    "its design was found wrong"
   :goal-superseded       "its goal was replaced since its design"
   :survey-predates-merge "its design predates its own last merge"
   :establish-proposed    "the outcome its session proposed waits for the person's decision"
   :unplaceable   "where it stands cannot be read"})

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :string]]}
  unsettled
  "What has not settled on the workstream placed at `position` (`of`'s answer), in words, or nil when
   nothing is left but its landing: its review passed, its QA passed or is not owed, and neither
   findings nor a question stand open. THE one rule of when a workstream may be landed: whatever
   offers, gives or runs a landing asks it here and holds no condition of its own beside it. A closed
   workstream has nothing unsettled; an open one whose ticket is settled in Notion has whatever its own
   records leave (:beneath), since a ticket's status says nothing of its review or its QA. QA its
   project does not ask for, or a plan saying nothing a user sees changes, holds nothing: it reads :off
   or :not-applicable, and no position waits on it."
  [{:keys [at refusal review-passed? beneath] :as position}]
  (cond
    (= :shipped at)                          (some-> beneath unsettled)
    (unsettled-words at)                     (unsettled-words at)
    (= :land (:stage (next-action at nil)))  nil
    ;; A refused landing nobody's Land is held for is placed with :land next only once its
    ;; review passed; the pipeline's own answer says so beside the refusal.
    (and (= :landing-refused at)
         (or (:review-passed? refusal)
             (= :land (get-in position [:next :stage])))) nil
    ;; Its review passed, and its project lands a pull request none of its standing records names.
    (and (= :reviewed at) review-passed?)    "no pull request is recorded for the change its review passed"
    :else                                    "its review has not passed"))

(defn- owed-stages
  "The stages `reading` — `goals/amendment`'s — still owes, given whether its newest design is
   cleared: the design envisioned again under the amended goal, then converged. No survey is owed:
   the Design stage reads the design itself."
  [{:keys [goal baseline-stale? design design-stale?]} {:keys [decided?]}]
  (let [design? (or (nil? design) design-stale? baseline-stale?)
        decide? (or design? (not decided?))]
    (cond-> []
      design? (conj (cond-> {:stage :design :intent goal}
                      design (assoc :supersedes design)))
      decide? (conj {:stage :decide-design :intent goal :design (when-not design? design)}))))

(defn ^{:malli/schema [:=> [:cat :Ledger :int] [:vector :map]]}
  amendment-owed
  "The stages the amendment of the goal at `goal-seq` still owes its unit, in order, each
   carrying the live goal it serves as :intent and the seqs its record supersedes or judges: a
   :design while there is none, or while the newest design or the survey it holds stands on the
   replaced goal, and its :decide-design until a round's decision lets that design proceed. [] when the goal was never
   amended, nothing in its unit was built on what it replaced, or every stage is passed.

   ONE FUNCTION OF A GOAL, answered for whichever unit the caller names — the pipeline names
   the unit of its newest survey's goal, a refusal the unit of the goal the refused record
   reached — so two callers asking about one unit cannot get two chains. Which records still
   stand on the replaced goal is the ledger's reading; which verdict decides is standing's, never
   re-derived here. Here rather than in the ledger
   because a review and a decision are stages of the arc. Stages and seqs, no wording: a
   surface says them in its own terms. A seq a stage would cite that is not yet on the ledger
   is nil."
  [ledger goal-seq]
  ;; Over the current generation's span, as the fold places the arc: a design an earlier
  ;; generation built on the replaced goal is no record this one still owes a stage over.
  (if-let [{:keys [design] :as reading} (goals/amendment (span-of ledger) goal-seq)]
    (owed-stages reading
                 {:decided? (boolean (when design
                                       (standing/proceeding-decision ledger design)))})
    []))

(def ^:private retraction-positions
  "The positions a retraction chose. One can name the stage an amendment owes first —
   :premise-retracted and :design-retracted both a :design — but the action is the retraction's,
   which outranks the amendment, so none carries what the amendment owes. A blocker's needs no
   naming here: :blocked asks for an answer, a stage no amendment owes."
  #{:premise-retracted :design-retracted :intent-retracted})

(def landing-boundary-kinds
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

(defn- standing-handed
  "The standing `standings` holds of design `n`. Throws, :reason :standing-not-handed, when it holds
   none: a position read past a missing standing would place the work on a design nobody graded."
  [ledger standings n]
  (or (get standings n)
      (throw (ex-info (str "the position of " (:id ledger) " asks how the design at entry " n
                           " stands, which its caller did not hand it")
                      {:reason :standing-not-handed :design n :ws-id (:id ledger)}))))

(defn ^{:malli/schema [:=> [:cat :Ledger :map] :map]}
  of
  "Where the ledger's workstream is, and what should happen to it next.

   `held` is what the ledger does not say: :binding, the recipe the workstream is bound to ({:qa
   :landing}), or nil; :standings, each design's standing by its :seq (`standing/of-design`), the
   governing one's at least; :recipe-position, for a drain or a slice, its :position on its own
   recipe, with the seqs of the drain records a person may owe a move over (:proposal, :claim,
   :census), and for a slice :review-passed?, whether its newest review of its batch passed against
   the batch as it is held now (`drain/slice-placement`) — absent, that is not known; and :sessions, the
   names of its units' sessions.

   Returns {:at <position> :next {:stage :mode (:from) (:owed)} :stage <spine stage>
            :intake <kind> :read {…}} — or {:at :unplaceable :why …} when the ledger cannot be
   read at all. :review-asks rides where a review is owed again, at a refused landing included, and the last ended owing the person:
   the ids of the assumptions it left them. :owed rides on :next when its stage is the first the amendment of the newest
   survey's goal still owes and no retraction chose it: `amendment-owed`'s stages, in order. :settled-in-notion rides only on a ticket a person settled in Notion since its last
   stage choice and holds no unanswered blocker — the Notion status that did it — which is placed
   where a close is.

   `:read` names the sources this answer was derived from, which is the point:
   the four position vocabularies keep their jobs and this relates them, so a
   reader must be able to see which of them spoke. It is diagnostic, never an
   input to anything downstream — a caller that branched on it would be making
   this a fifth vocabulary rather than the function that relates the four."
  [ledger {:keys [binding standings recipe-position sessions]}]
  (if (:entries ledger)
   (if binding
    ;; The arc is placed over the current generation's span: a re-cut's new generation re-enters
    ;; at the design round, and the trail its predecessor built places nothing, a blocker it left
    ;; unanswered included: an answer may not cite across the boundary, so one carried forward
    ;; would halt the new generation for good. Status — a close, a Notion settlement — and how the
    ;; work came in are read off the whole ledger.
    (let [span   (span-of ledger)
          ks     (kinds span)
          design (standing/governing-design ledger)
          st     (when design (standing-handed ledger standings (:seq design)))
          ;; The newest baseline's own standing: whether the goal it was scoped for
          ;; has moved, or it was retracted. Read once, for the re-entry.
          bl     (ledger/newest ledger :baseline)
          bst    (when bl (standing/of-baseline ledger bl))
          ;; Only where nothing cites the goal yet: once a baseline or design
          ;; exists, its own standing carries the goal's retraction.
          in     (when-not (or design bl) (ledger/newest ledger :intent))
          ist    (when in (standing/of-intent ledger in))
          re     (reentry/of* span design st bst)
          closed (standing/closure ledger)
          blocker (unanswered-blocker ledger span)
          ;; A ticket a person settled in Notion is settled here too: placed where a close is,
          ;; owing nobody, so the board's band and the pane's owed-by are one answer. Not over an
          ;; unanswered blocker: only an answer naming its seq clears one, and a Notion status
          ;; names none.
          settled (settled-in-notion ledger)
          layers (layer-progress ledger design 0)
          verdict (standing/verdict ledger)
          decision (when design (standing/proceeding-decision ledger (:seq design)))
          ;; The one QA reading, told whether the workstream's recipe binding declares :qa — the
          ;; registry's as it stood at binding — read here beside the landing the binding holds.
          qa     (qa-over ledger (qa-declared? binding))
          trail  (trail-records span design re)
          facts  {:class-position  (:position recipe-position)
                  :recipe-position recipe-position
                  :slice-review-owed-again? (when recipe-position
                                              (slice-review-owed-again? ledger (:review-passed? recipe-position)))
                  ;; reading-establish's one reading of where an Establish workstream stands, and
                  ;; the proposal that placed it there.
                  :establish-position (establish/establish-position ledger)
                  :establish-records  (when (establish/establish? ledger)
                                        {:proposal (:seq (establish/pending-proposal ledger))})
                  :closed?        (some? (or closed settled))
                         :closed-outcome (:outcome closed)
                         :trail-records  trail
                         :verdict-seq    (when (and verdict (not (:accepted? verdict))) (:seq verdict))
                         :decision-seq   (:seq decision)
                         :findings-open? (boolean (seq (standing/open-findings ledger)))
                         :layers         (let [gate (newest-phase-gate span)]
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
                                                                (:entries span)))
                                             (layer-progress ledger design gate)))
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
                                                             (standing/unspent-grants ledger))))
                         ;; The review from the clamped trail, the build from the span: the review that
                         ;; passed is the newest STANDING one, so a review under a design since
                         ;; superseded passes nothing the fold places — and it is judged after the
                         ;; same newest build `qa` reads, layer builds the trail drops included.
                         :review-passed? (implementation-review-passed? span trail)
                         ;; The newest standing review ended owing the workstream's agent: the
                         ;; agent addresses it before any landing is offered.
                         :review-owes-agent? (implementation-review-owes-agent? span trail)
                         ;; A declaration the registry refused reads as PR-landing: nothing then becomes
                         ;; a candidate before a PR is open, and its Land refuses it by name.
                         :lands-pr?      (not (false? (lands-pr? (:landing binding))))
                         :qa-state       (:state qa)
                         :qa-product?    (= :product (:surface qa))
                         ;; Read only where something is landable: a refusal places nothing else.
                         :refusal        (when (or (contains? ks :pr-opened) (contains? ks :review))
                                           (landing-refusal (:entries ledger)
                                                            (ledger/of-kind ledger :landing)
                                                            (keep #(when (= :merge (:kind %)) (:seq %))
                                                                  (standing/unspent-grants ledger))))}
          pos    (place facts)
          ;; Where its own records place an open workstream a Notion status settled.
          beneath (when (and settled (not closed) (= :shipped pos)) (place (assoc facts :closed? false)))
          kind   (intake-kind ledger (kinds ledger))
          next-of (fn [p]
                    (cond
                      (= :landing-refused p) (refusal-next (:refusal facts))
                      :else (next-action p kind)))
          ;; What `unsettled` reads beside a position. The refusal that placed it rides whole, so the
          ;; brief and the row quote the same words, with whether the review passed: with no Land held,
          ;; Land is offered only then. At :reviewed no pull request stands, and whether the review
          ;; passed too says which of the two holds the landing.
          read-beside (fn [p]
                        (merge
                         (cond
                           (= :landing-refused p) {:refusal (assoc (:refusal facts) :review-passed? (boolean (:review-passed? facts)))}
                           (= :reviewed p)        {:review-passed? (boolean (:review-passed? facts))})
                         ;; What the review left the person, which goes to them before it is run again. A
                         ;; refused landing owes that review too, whatever clearing the refusal takes.
                         (when (or (= :landing-refused p)
                                   (#{:review-slice :review-implementation} (:stage (next-action p kind))))
                           (when-let [asks (review-asks span trail)] {:review-asks asks}))))
          ;; What an amendment of the newest survey's goal still owes, carried beside the
          ;; stage fired whenever that stage is the first owed — the rungs the arc would
          ;; otherwise name one at a time, a design a review invalidated included. Where a
          ;; blocker or a retraction outranks it, the action is theirs and nothing rides
          ;; beside it.
          owed   (some->> (get-in bl [:intent :seq]) (amendment-owed ledger))
          nx     (let [n (next-of pos)]
                   (cond-> n
                     (and n (seq owed)
                          (not (retraction-positions pos))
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
        :read   {:ledger        (count (:entries span))
                 :kinds         ks
                 :sessions      (vec sessions)
                 :standing      (when st (select-keys st [:live? :decidable? :decided?]))}}

        re (assoc :re-entry re)

        layers (assoc :layers layers)

        true (merge (read-beside pos))

        beneath (assoc :beneath (merge {:at beneath :next (next-of beneath)} (read-beside beneath)))

        ;; Which settlement placed it, so a surface can tell a ticket Notion settled from one
        ;; nido closed without reading the entry a second time.
        settled (assoc :settled-in-notion (:status settled))

        (= :unplaceable pos)
        (assoc :why (str "this ledger's " (count (:entries span)) " entr"
                         (if (= 1 (count (:entries span))) "y is" "ies are")
                         " all of kinds the pipeline vocabulary does not read ("
                         (str/join ", " (sort (map name ks)))
                         ") — it predates this vocabulary, so where it stands is "
                         "a human's reading, not a derivation"))))
    ;; Bound to no recipe: whether it takes QA and how it lands are not known, so it is not
    ;; placed at all rather than placed as though it declared neither.
    {:at :unplaceable :why (str "workstream " (:id ledger) " " unbound-why)})
    {:at :unplaceable
     :why (str "no workstream " (:id ledger) " under project " (name (:project ledger)))}))

;; ── What every surface shows ───────────────────────────────────────────────────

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

(defn ^{:malli/schema [:=> [:cat :Ledger] :boolean]}
  activated?
  "Whether nido's recipe runs on the workstream: its ledger's newer :activated/:deactivated entry
   is :activated — or, for a drain slice, is not :deactivated, since the slice recipe runs on it
   from its start. A person who takes the recipe off a slice is heard as on any workstream."
  [ledger]
  (let [said (standing/activation ledger)]
    (or (= :activated said)
        (and (standing/slice? ledger) (not= :deactivated said)))))

(defn ^{:malli/schema [:=> [:cat :Ledger :map] :WorkstreamStatus]}
  status-at
  "What a workstream's records say about where it stands and who owes it: its position, who owes
   the next move, and whether a person's pause stands. Whether anything runs is not here: that is
   the core's, and `nido.coordinator.view.activity/of` reads these facts beside it as one value.

   :owed-by follows the move `of` names, by its mode, and nothing else: a person for a :human
   or :release move, the machine for a :mechanical one, an agent for an authoring or working-copy one,
   nobody when no move is owed. :paused is a person's standing pause — their choice not to push
   the workstream forward. :activated? is whether nido's recipe runs on it (`activated?`): one not
   activated — a scratch session a person started by hand — owes nothing, so its position never
   puts it on Needs you. :drain? is whether it is a drain, whose blocker asks the person though
   nobody activates a drain."
  [ledger position]
  {:position   position
   :owed-by    (owed-by position)
   :activated? (activated? ledger)
   :drain?     (standing/drain? ledger)
   :paused     (some? (standing/pause ledger))})

(defn ^{:malli/schema [:=> [:cat :Ledger :map] :WorkstreamStatus]}
  status
  "`status-at` the position `of` answers over the same `held`."
  [ledger held]
  (status-at ledger (of ledger held)))
