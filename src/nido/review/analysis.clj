;; src/nido/review/analysis.clj
(ns nido.review.analysis
  "Hand a finished review loop to nido for analysis.

   The review loop is machinery that reviews other people's code; nothing was
   watching whether IT works. This enqueues one coordinator envelope per
   terminated run, targeting nido's own `:review-analysis` trigger, so a session
   on nido's side reads the run afterwards and says what the loop did well and
   what it got wrong. A baseline or design loop is handed over the same way, once
   a round of it has launched a judge.

   Two boundaries make this safe to fire from inside a review:

   It never touches the reviewed branch. The envelope is a file under
   ~/.nido/coordinator/queue/, the run it points at lives under ~/.nido/runs/,
   and the session the coordinator spawns for it belongs to project `nido`. The
   worktree the loop just reviewed is named here — as `:reviewed-session`, never
   as a path — so the analysis can say WHICH branch it is talking about without
   being handed a way to go and edit it.

   And it never fails the review. A review that finished is finished; an
   analysis that could not be queued is a missing side record, and turning that
   into a non-zero exit would mean the loop reports failure for work that
   succeeded. Every failure here is swallowed to stderr, exactly as
   `tasks.nido-review/append-review-entry!` does for the ledger."
  (:require
   [clojure.string :as str]
   [nido.coordinator.control :as control]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.record.workstream :as ws]
   [nido.platform.project :as project]
   [nido.review.provenance :as provenance]
   [nido.review.retreat :as retreat]))

(def target
  "Where an envelope is aimed in a clutch whose registry holds the nido project — the mothership,
   or the legacy home before adoption: the nido project's `:review-analysis` trigger, whatever the
   loop reviewed."
  {:project :nido :trigger :review-analysis})

(defn- target-for
  "Where the envelope for `run` is aimed: `target` in a clutch whose registry holds the nido
   project, and in any other clutch the reviewed project's `:review-analysis` trigger, which the
   intake host's built-in triggers supply there. A run that died before it named its reviewed
   project is filed under the registered project holding the workstream it reviewed; where none
   does, it is aimed nowhere (nil) — never at a project the clutch does not hold, whose envelope no
   intake host could route."
  [{:keys [reviewed-project reviewed-ws-id]}]
  (let [projects (project/list-projects)]
    (if (contains? projects "nido")
      target
      (when-let [p (or (some-> reviewed-project name keyword)
                       (when reviewed-ws-id
                         (some #(when (try (ws/read-ws (keyword %) reviewed-ws-id) (catch Exception _ nil))
                                  (keyword %))
                               (sort (keys projects)))))]
        (assoc target :project p)))))

(defn- evidence-ref
  "How a payload names `path`, a run's evidence: as a reference the home rendering the analysis
   resolves under itself (`triggers/home-ref`), so a payload carried to another clutch's home with
   its run names the evidence there. nil stays nil."
  [path]
  (some-> path triggers/home-ref))

(declare record-payload diff-payload)

(defn ^{:malli/schema [:=> [:cat :map [:? :int]] :map]}
  payload
  "Pure: the envelope payload for one terminated run — a diff run's, described below, or a baseline
   or design run's (`record-payload`). Every envelope carries a :headline, rendered here for its
   kind of run, and the trigger template renders that line whole rather than naming any kind's
   fields; a diff envelope still carries each field below, so a template that names them renders a
   diff run as it always did.

   `:id` is the analysed run's id. It names no `:adapter`: the fire is a run, which mints no
   workstream and so claims no ref. The analysis run's start is keyed by the envelope's identity,
   not by `:id`, so an envelope dispatched again is answered rather than run twice.

   Given an `attempt`, the payload is the analysis backfill's: `:attempt` carries it, and the
   headline says the figures were read off the sealed report alone.

   The counts are duplicated out of the report on purpose. They are the whole
   story of the run if the run dir has been reclaimed by the time the analysis
   gets there — which is the normal end state of a run dir, not an edge case.
   A run that was settled rather than finished — `orphaned` or `interrupted` —
   has the counts its settled entry derived, and one it could not derive is
   published as `unknown`: a run killed holding a P1 read as `0 still open`.

   `:fix-attempts` and `:defects-settled` are two different questions: how much
   repair work the run sent out, and how many defects a later reviewer's silence
   confirms came off the branch. A handle handed out in three rounds is three of
   the first and at most one of the second, so one number for both overstates
   what the loop achieved by roughly its own persistence.

   `:repairs-unverified` is how many landed repairs their fixer says it ran
   nothing to check — `report/repairs-unverified` — and is said in the headline
   only when non-zero.

   `:defects-introduced` is the part of `:defects-settled` the loop made itself —
   see `verdict/settled-the-loop-made`. Carried at zero, since it is a warden's
   attribution and not a derivation, so a settled run's entry that predates it
   reads the same as one where nothing was attributed.

   `:targets-reviewed` and `:targets-skipped` say what the status is a status
   OF. A skipped target was converged in an earlier run and not re-opened, so a
   `clean` over three of eight targets is mostly a memory — and an analysis
   grading the loop on a report it may not be able to open cannot recover that
   from anything else here.

   `:remaining-handed` and `:remaining-parked` are the only counts carried just
   when non-zero, so a converged run says nothing rather than 0. They split the
   remainder into the three things it can be: a repair already in the branch that
   no round checked, a question put to a human that only a human can answer, and
   — what is left over — findings no fixer was ever launched for.

   `:findings-kept` is beside them rather than inside them, and unlike them it is
   carried at zero. A declined defect and a deviated claim were decided, so they
   are not owed and not part of the remainder; an analysis still needs to know
   the run left some, because a run that declines its way to `converged` and one
   that fixes its way there are the same status and different behaviour. Zero is
   the sentence that says which — and a trigger template renders a missing value
   as the empty string, so an omitted key reaches the analysis as ` · kept`
   rather than as silence.

   It counts rulings and only rulings. A defect the design judge found that no
   round raised was decided by nobody, so it is `:verdict-unraised` below.

   The title carries four of these out of all of it, and each one changes what
   the rest of them MEAN. It is what a human reads off the board without opening
   anything. A park is the one count that asks them for something. `died in fix`
   says the branch may have been left mid-rewrite, which nothing else in an
   orphan's title tells apart from a run that died reading. And a design verdict
   other than `sound` says the status is not the last word on the run —
   `converged · 0 still open · design strained` is a run whose own headline the
   judge went on to contradict. A `sound` verdict is left off because it agrees
   with the status, and this line is read by someone scanning for the ones that
   do not. `not recorded` is the fourth, and it qualifies every count before it:
   they describe a run the workstream does not hold.

   `:unfixable` and `:parked` are what the run stopped ON, and they are here for
   the same reason the counts are: a status names the KIND of ending, and an
   analysis asked to say whether the loop stopped for the right reason needs the
   findings themselves. Both omitted when the run had nothing to hand over.

   `:drift` is the third of them, and the analysis is the reader it costs most:
   establishing why one drifted run stopped meant reading the fix stage's source
   against the reshape phase, because the two revisions the refusal is about
   were computed and dropped.

   `:standing` is the fourth and the one no count above touches at all: what the
   last warden knew was open and raised as nothing, so a run reports `0 still
   open` over a list of it — and, beside it, the inherited rows the last round
   could place on no layer, which are counted and were handed to nobody. An
   analysis asked whether the loop stopped for the right reason is the reader
   that most needs it, and the reader least able to go and look.

   `:unavailable` is the fifth, on a run no reviewer could be run for: the
   reviewer's own sentence and nido's reading of it. It goes in the headline as
   well, because the headline is the whole of the analysis session's briefing
   and the log that sentence came from is in the run dir.

   `:design-verdict` and `:verdict-implementation` are the design judge's answer,
   and they are here on the counts' own argument carried further. The pass judges
   the whole run, so it answers AFTER the status is fixed and nothing the loop
   published knows what it said: one run reached the analysis as `converged · 0
   still open` over a verdict of `strained` with three contradicted invariants and
   two findings classified as implementation defects — repair the loop dispatched
   nobody for and named nowhere. The count is of `:implementation` alone because
   those are the ones that are work on the BRANCH. Both or neither, the count at
   zero, because a `sound` verdict over no implementation findings is the
   sentence that says the run is genuinely done.

   `:verdict-unverified` is the invariants that verdict could not confirm, and it
   sits on the open side of the headline, after `still open`: each is evidence a
   person owes before merge. Beside `kept` it read as a decision already made,
   and one run published `0 still open · 1 kept` over a verdict whose own
   `:needs` said the Linux path was never run. Carried only when non-zero.

   `:verdict-unraised` is the located defects that verdict found and no round
   raised, on the open side for the same reason: nobody ruled on them, and the
   next run's reviewers are handed them. Counted as kept, they made `2 kept` out
   of a run whose every ruling was `fix` — and a carried verdict published the
   same two as kept in two consecutive runs. Not inside `still open` either,
   which is the loop's own derivation and what the ledger entry agrees with.
   Carried only when non-zero.

   `:verdict-advice` is a standing verdict's `:needs`, on the open side on the
   same argument: advice addressed to a person that no gate routes is owed until
   someone answers it. Carried only when true; its first sentence is said under
   the `Design:` line, as the question the verdict leaves.

   `:targets-paired` is how many of the targets read converged by pairing with an
   earlier run's reading, and `:targets-converged-then-found` how many raised something new at
   a patch the run held converged, both said in the Coverage line, and `:ws-closed` a closure
   the reviewed workstream already carried: a run's entries land after it.

   A `Design:` line says the verdict in the headline too, and that it was
   carried when it was: the unraised count may be an earlier judge's, and a
   reader has to know whether a judge read THIS run's code to weigh it.

   `:review-entry` is what became of the run's own `:review` ledger entry —
   `report/with-review-entry`'s answer, carried whole. It is the one field here
   that is about the RECORD rather than about the run, and it is in the title
   because an unrecorded run is invisible from the workstream while its
   successor inherits the open list of the run before it: the loop's memory
   skips a run, and every count the analysis is given describes a judgement
   nothing downstream will ever read. `no-workstream` is not that — a review
   outside a session had no ledger to reach, which the `Reviewed:` line says.

   `:died-in` is the phase a run stopped in without finishing it, and it is the
   whole of what separates a harmless stop from a dangerous one: a run stopped
   while its fixers were rewriting the branch left a tree nobody vouched for,
   and one stopped while a reviewer was reading left the tree exactly as it
   found it. Two ways to get there, and both are read. An ORPHAN's is
   `reconcile/settle!`'s `:in-flight`, which refuses the next claimant on it; a
   run the loop closed on a throw names its own, as the report's errored phase
   (`report/errored`) — without which a run whose `fix` phase threw under three
   fixers is titled like one that ended on a judgement."
  ([{:keys [loop] :as run}]
   (if (#{:baseline :design} loop)
     (record-payload run)
     (diff-payload run)))
  ([run attempt]
   (-> (payload run)
       (assoc :attempt attempt)
       (update :headline #(str "Backfill attempt " attempt " of this run's analysis — its figures are"
                               " read off its sealed report alone; open the report for the rest.\n" %)))))

(defn- reviewed-line
  [{:keys [reviewed-project reviewed-session]} tail]
  (str "Reviewed: " (some-> reviewed-project name) " / " reviewed-session tail))

(def ^:private settled-statuses
  "The two ends a run never reaches itself, stamped by whoever settled it — see
   `nido.review.reconcile`. A count such a run could not derive is unknown, not
   zero, and the two are opposite instructions to whoever reads the board."
  #{"orphaned" "interrupted"})

(defn- stood-in-line
  "What a run's stand-ins judged, as a headline line — `report/stood-in`'s rows — or nil when every
   reading was the configured reviewer's. A run with no independent reviewer must not read like one
   that had it."
  [stood-in]
  (when (seq stood-in)
    (str "Stood in: "
         (str/join ", " (for [{:keys [reviewer instead-of readings]} stood-in]
                          (str (name reviewer) " for " (name instead-of) " on " readings
                               " reading" (when (not= 1 readings) "s")))))))

(defn- diff-payload
  [{:keys [run-id status rounds fix-attempts repairs-unverified defects-settled defects-introduced
           findings-remaining findings-kept remaining-handed remaining-parked
           targets-reviewed targets-skipped unfixable parked standing
           drift unavailable stood-in base in-flight errored design-verdict verdict-implementation
           verdict-unverified verdict-unraised verdict-advice
           design-carried-from review-entry reviewed-project reviewed-session reviewed-ws-id
           machinery owed-reading ruled-not-dispatched previous-stack run-stack ws-closed targets-paired
           targets-converged-then-found] :as run}]
  ;; `:in-flight` is the reconciler's reading of an orphan's report and is the
  ;; same value `worth-analysing?` gates on; the phase is the half of it that
  ;; means something to a reader, so it is published and the round is not.
  ;; `:errored` is the same half of a finished run's own report.
  (let [died-in (or (:phase in-flight) (:phase errored))
        settled? (contains? settled-statuses (some-> status name))
        ;; A finished run's counts are facts it produced, and an absent one is
        ;; nothing to report. A settled run's are derived from its run dir, and
        ;; an absent one is a count nobody could make.
        n       (fn [v] (cond (some? v) v settled? "unknown" :else 0))
        verdict (some-> design-verdict name)
        ;; Shape-agnostic for `verdict-summary`'s reason: the same value is a
        ;; keyword in the process that folded it and a string once the report
        ;; has been through JSON.
        ledger  (some-> (:ledger review-entry) name)
        ;; A ledger that was there and did not take this run's entry.
        ;; `no-workstream` is not an unrecorded run — there was no ledger for it
        ;; to reach, which the `Reviewed:` line already says. `superseded` is a
        ;; settled run a later record already replaced, which is not the loop's
        ;; memory skipping a run and is said in its own words.
        unrecorded (when (and ledger (not (#{"appended" "no-workstream" "superseded"} ledger)))
                     review-entry)]
    (cond-> {:id                 (str run-id)
             :title              (str "review-loop " (name (or status :unknown))
                                      (when reviewed-session (str " · " reviewed-session))
                                      " · " (or rounds 0)
                                      " round" (when (not= 1 rounds) "s")
                                      (when died-in (str " · died in " died-in))
                                      (when (and verdict (not= "sound" verdict))
                                        (str " · design " verdict))
                                      (when (pos? (or remaining-parked 0))
                                        (str " · " remaining-parked " parked"))
                                      (when unrecorded " · not recorded"))
             :run-id             (str run-id)
             :run-dir            (evidence-ref (cstate/run-dir (str run-id)))
             :report             (records/report-command (str run-id))
             :status             (name (or status :unknown))
             :rounds             (or rounds 0)
             :fix-attempts       (n fix-attempts)
             :defects-settled    (n defects-settled)
             :defects-introduced (or defects-introduced 0)
             :findings-remaining (n findings-remaining)
             :findings-kept      (n findings-kept)
             :targets-reviewed   (or targets-reviewed 0)
             :targets-skipped    (or targets-skipped 0)
             :headline           (str "Status: " (name (or status :unknown)) " · " (or rounds 0)
                                      " rounds · " (n defects-settled) " defects settled ("
                                      (when (pos? (or defects-introduced 0))
                                        (str defects-introduced " made by the loop's own repairs; "))
                                      (n fix-attempts) " repairs dispatched"
                                      ;; Repaired as against repaired-and-verified:
                                      ;; a fixer's own VERIFIED line, so the debt
                                      ;; of an unrun repair does not depend on the
                                      ;; design judge restating it.
                                      (when (pos? (or repairs-unverified 0))
                                        (str ", " repairs-unverified " landed unverified"))
                                      ") · "
                                      (n findings-remaining) " still open · "
                                      (when (pos? (or verdict-unraised 0))
                                        (str verdict-unraised " unraised by the verdict · "))
                                      ;; The judge's sample, not the code's debt: an
                                      ;; invariant it confirmed once and skipped the
                                      ;; next time moves this over an unmoved tree.
                                      (when (pos? (or verdict-unverified 0))
                                        (str verdict-unverified " verification"
                                             (when (not= 1 verdict-unverified) "s")
                                             " owed by the verdict's reading · "))
                                      (when verdict-advice
                                        "verdict advice owed a person · ")
                                      (n findings-kept) " kept\n"
                                      "Coverage: " (or targets-reviewed 0) " targets read this run"
                                      ;; Read once here and paired with an earlier run's reading:
                                      ;; converged, but not on two readings of this run's.
                                      (when (pos? (or targets-paired 0))
                                        (str " (" targets-paired " paired with an earlier run's reading)"))
                                      ", " (or targets-skipped 0) " carried from an earlier run"
                                      ;; A convergence a later reading at the same patch falsified.
                                      (when (pos? (or targets-converged-then-found 0))
                                        (str ", " targets-converged-then-found
                                             " read again at a converged patch and found something new"))
                                      "\n"
                                      ;; What the stack is against the last run's entry, so a
                                      ;; clean reading of a layer put back to content an earlier
                                      ;; run fixed is read as that rather than as a second pass.
                                      (when previous-stack
                                        (str "Stack since entry " (:seq previous-stack) ": "
                                             (or (:line previous-stack) "that entry kept no layers")
                                             "\n"))
                                      ;; The other end: what the stack did between this run's first
                                      ;; reading and its last, which the line above, read before any
                                      ;; repair, cannot show.
                                      (when-let [line (:line run-stack)]
                                        (str "Stack across this run: " line "\n"))
                                      (reviewed-line run (str " (base " base ")"))
                                      ;; A closed workstream still takes the run's entries, after its
                                      ;; close, so a run that reviewed one says it did.
                                      (when ws-closed
                                        (str "\nReviewing a closed workstream ("
                                             (or (:outcome ws-closed) "closed")
                                             (when (:seq ws-closed) (str ", entry " (:seq ws-closed)))
                                             ")"))
                                      ;; What a cap left read quiet once — on :owed-second-reading
                                      ;; the whole of what the run stopped on.
                                      (when-let [owed (seq (:read-once owed-reading))]
                                        (str "\nOwed a second reading: "
                                             (str/join ", " (map #(or % "the branch") owed))))
                                      (when (seq ruled-not-dispatched)
                                        (str "\nRuled, never dispatched: "
                                             (str/join ", "
                                                       (for [{:keys [id owner-layer sweep]} ruled-not-dispatched]
                                                         (str id " (" (or owner-layer "the branch")
                                                              (when sweep ", sweep") ")")))))
                                      (when verdict
                                        (str "\nDesign: " verdict
                                             (when design-carried-from
                                               (str ", carried from entry " design-carried-from
                                                    " — not read again"))))
                                      ;; The question a standing verdict leaves a person, beside the
                                      ;; verdict it qualifies: a clean run otherwise reads as finished.
                                      (when (string? verdict-advice)
                                        (str "\nDesign asks: " verdict-advice))
                                      (when unavailable
                                        (str "\nReviewer unavailable: " (:message unavailable)))
                                      (some->> (stood-in-line stood-in) (str "\n"))
                                      (some->> (provenance/warning machinery) (str "\n"))
                                      (when (= "superseded" ledger)
                                        (str "\nNot recorded: settled after a later run on "
                                             (or reviewed-ws-id "this workstream")
                                             " had already written its own record, which stands"))
                                      (when unrecorded
                                        (str "\nNot recorded: this run's :review entry did not"
                                             " reach the ledger (" ledger ")"
                                             (when-let [b (:because unrecorded)] (str " — " b))
                                             "; the next run on "
                                             (or reviewed-ws-id "this workstream")
                                             " inherits the one before it")))}
      (pos? (or remaining-handed 0)) (assoc :remaining-handed remaining-handed)
      (pos? (or remaining-parked 0)) (assoc :remaining-parked remaining-parked)
      (seq unfixable)  (assoc :unfixable (mapv str unfixable))
      (seq parked)     (assoc :parked (vec parked))
      (seq standing)   (assoc :standing (vec standing))
      drift            (assoc :drift drift)
      unavailable      (assoc :unavailable unavailable)
      (seq stood-in)   (assoc :stood-in (vec stood-in))
      review-entry     (assoc :review-entry review-entry)
      base             (assoc :base base)
      died-in          (assoc :died-in died-in)
      verdict          (assoc :design-verdict verdict
                              :verdict-implementation (or verdict-implementation 0))
      (pos? (or verdict-unverified 0)) (assoc :verdict-unverified verdict-unverified)
      (pos? (or verdict-unraised 0)) (assoc :verdict-unraised verdict-unraised)
      verdict-advice   (assoc :verdict-advice true)
      design-carried-from (assoc :design-carried-from design-carried-from)
      reviewed-project (assoc :reviewed-project (name reviewed-project))
      reviewed-session (assoc :reviewed-session reviewed-session)
      reviewed-ws-id   (assoc :reviewed-ws-id reviewed-ws-id))))

(def ^:private repair-owed
  {:amend "amendment" :recut "recut" :resurvey "re-survey"})

(defn- record-payload
  "The envelope for a baseline or design run. Its headline says what a record run DID — how many of
   its rounds judged, amended, gave something up, or were argued with — and, for a design run, which
   checks were still broken when it ended, what its last decision asked of a person and which
   subjects it asked about (`still-asked` — outstanding, but not broken); the figures
   per check are the ledger's, read by `bb nido:review:figures`, never carried here.

   `judge-unappended` is `nido.review.record/judgements-unappended`: each round whose judgement the
   ledger did not take, said beside a refused amendment in the one `refused by the ledger` count.
   Without it the figures count a review fewer than the headline's `judged`, and nothing says why.

   `spent` is `nido.review.record/spent` of the run's last judgement, `{id n}`: what it ended still
   refuted, rewording after rewording, counted across runs. Named in the headline because it is the
   one figure no single run's counts show — a capped run reports `1 round, 0 amended` over a claim
   refuted for the eleventh time, and the hand amender reads this before writing the twelfth.
   `spent-awaiting` is those of them the last judgement held only as a person's question, an :ask on
   the ledger still holds, or the run's amend stage held for a person: their count
   stopped when it was asked, so they are named as awaiting a person, never as a rewording to stop.

   `repair` is `nido.coordinator.report/repair-before-asking` of that judgement, and `repaired?`
   whether the run amended after it: `asks` on a repair is conditional on it, and is never shown as
   a question open now.

   `continued` is `nido.review.record/continued` of the report: which earlier runs round 1 read,
   which single readings the run paired and which it denied. In the headline because a 1-round
   run that stopped sufficient is otherwise one the analysis has to explain from the ledger.

   `subject` is `nido.review.record/subject-at-start` off the report's target. Two of its facts
   reach the headline, since each asks something of a person that the run's rounds do not say: a
   newer entry superseding the one judged was skipped, and a judged baseline the standing design
   does not cite — its premise has moved, and its re-citation or re-survey is owed.

   `still-broken` is what the last judgement left broken in the words it read, and
   `amended-unjudged` what it left broken that an amendment after it rewrote and no judge read —
   `amended, not re-judged`, since called broken at the end a repaired claim reads as still open.
   A claim the amendment put back or held for a person is the first: it is known broken.
   `amended-seq` is the entry that amendment became, named beside the judged one: the record entry
   is the superseded design, and the head of the ledger is one no judge has read.

   `out-of-reach` is each `{:claim :because}` the amender said no record it may write repairs, which
   is what an :asked stop on them stopped to ask; said under `Asked of a person`, since the judge's
   `asks` does not hold it. `split-ask` is `nido.review.record/owed-split-ask`: the question a
   reading refuted an owed claim with, which the reading after it — whose `asks` is the closing
   one — does not carry.

   `variance` is the run's `{:splits n :reading-flips n :check-flips n :relation-flips n}` — its
   judges disagreeing with themselves on one record at one tree — each nonzero count said beside
   weakenings and disputes. `readable-from` is the round
   after the unreadable ones that read a tree identity, which retires their `until then`.

   `moved-rounds` is each round whose tree moved while its judge read it (`nido.review.record/
   moved-rounds`): the run judged a tree under construction, and what those rounds confirmed banked
   only where the elements it rests on did not move — said, or a run that settled nothing while the
   session built reads as judges that never agreed."
  [{:keys [loop run-id status rounds launched judged amended unappended judge-unappended weakened unasked retreat-classes disputed
           record-seq still-broken amended-unjudged still-asked asks stood-in reviewed-project reviewed-session reviewed-ws-id
           machinery unrecorded spent spent-awaiting cap amend-prompt unreadable stale-at-start repair repaired?
           amender continued subject variance readable-from moved-rounds amended-seq out-of-reach split-ask]
    :as run}]
  (let [kind   (name loop)
        broken (seq (map name still-broken))
        unjudged (seq (map name amended-unjudged))]
    (cond-> {:id          (str run-id)
             :loop        kind
             :title       (str kind "-loop " (name (or status :unknown))
                               (when reviewed-session (str " · " reviewed-session))
                               " · " (or rounds 0) " round" (when (not= 1 rounds) "s")
                               (when broken (str " · " (str/join ", " broken) " still broken"))
                               (when unjudged (str " · " (str/join ", " unjudged) " amended, not re-judged")))
             :run-id      (str run-id)
             :run-dir     (evidence-ref (cstate/run-dir (str run-id)))
             :report      (records/report-command (str run-id))
             :status      (name (or status :unknown))
             :rounds      (or rounds 0)
             :headline    (str "Status: " (name (or status :unknown)) " · " (or rounds 0) " rounds, "
                               (or judged 0) " judged"
                               ;; A judge that ran and left no verdict judged nothing, and counted
                               ;; as judged it is a codex failure read as a round that passed.
                               (when (> (or launched 0) (or judged 0))
                                 (str " (" (- launched (or judged 0)) " launched, no verdict)"))
                               " · " (or amended 0) " amended · "
                               (let [refused (+ (count judge-unappended) (if unappended 1 0))]
                                 (when (pos? refused) (str refused " refused by the ledger · ")))
                               ;; A run queued before retreats were classed carries only the total
                               ;; and the unasked count, which is still what `weakenings` names.
                               (retreat/tally (or retreat-classes
                                                  {:unasked (or unasked weakened 0)
                                                   :requested (if unasked (- (or weakened 0) unasked) 0)}))
                               " · " (or disputed 0) " disputed"
                               ;; Each flip series named by what it flips: the figures also count
                               ;; claim and clause flips, and a bare "reading flips" reads as theirs.
                               (apply str (for [[k label] [[:splits "split"]
                                                           [:reading-flips "holds/owed flip"]
                                                           [:check-flips "check flip"]
                                                           [:relation-flips "relation flip"]]
                                                :let [n (get variance k 0)]
                                                :when (pos? n)]
                                            (str " · " n " " label (when (not= 1 n) "s"))))
                               "\n"
                               (when unappended (str "Refused amendment, not appended: " unappended "\n"))
                               (apply str (for [{:keys [round why]} judge-unappended]
                                            (str "Refused judgement, not appended: round " round
                                                 " — " (or why "the ledger's reason was not kept") "\n")))
                               "Record: the " kind (when record-seq (str " at entry " record-seq))
                               (when (and repaired? amended-seq)
                                 (str " · amended since: entry " amended-seq ", unjudged"))
                               (when broken (str " · broken at the end: " (str/join ", " broken)))
                               (when unjudged (str " · amended, not re-judged: " (str/join ", " unjudged)))
                               (when (seq still-asked)
                                 (str " · asked at the end: " (str/join ", " still-asked)))
                               " · figures: bb nido:review:figures"
                               (when reviewed-project (str " :project " (name reviewed-project)))
                               " :run-id " run-id "\n"
                               ;; What a cap ended the run between, from its terminal ctx: an
                               ;; amendment not yet read, a sufficient verdict owed its second
                               ;; reading, a second reading that overturned one.
                               (when cap (str "Cap: " cap "\n"))
                               (when (and amend-prompt (not (str/includes? (str cap) amend-prompt)))
                                 (str "Amend prompt the run did not reach: " amend-prompt "\n"))
                               ;; Said beside the counts, which read the same for a run that
                               ;; settled normally and one whose every confirmation was lost.
                               (when stale-at-start
                                 (str "Working copy at start: " (:line stale-at-start) "\n"))
                               (when-let [sk (:skipped subject)]
                                 (when (:supersedes-subject? sk)
                                   (str "Skipped: entry " (:seq sk) " supersedes entry " (:seq subject)
                                        ", the one judged"
                                        (when (:named? subject) " (named by the caller)")
                                        ", and was the newest " kind " when the run started\n")))
                               (when-let [p (:premise subject)]
                                 (when (:moved? p)
                                   (str "Premise moved: the standing design (entry " (:design-seq p)
                                        ") cites baseline entry " (:cites p) "; this run judged entry "
                                        (:seq subject) "\n")))
                               (when (seq unreadable)
                                 (str "Unsettled: tree identity unreadable in round"
                                      (when (next unreadable) "s") " "
                                      (str/join ", " (map :round unreadable))
                                      ", so what they confirmed could not settle — "
                                      (if readable-from
                                        (str (str/replace (str (:why (last unreadable))) #";\s*until then.*$" "")
                                             "; readable from round " readable-from)
                                        (:why (last unreadable)))
                                      "\n"))
                               (when (seq moved-rounds)
                                 (str "Judged a tree under construction: it moved under the judge in round"
                                      (when (next moved-rounds) "s") " " (str/join ", " moved-rounds)
                                      ", so what "
                                      (if (next moved-rounds) "they" "it")
                                      " confirmed settles only where its own grounds held still\n"))
                               ;; Why a short run was allowed to stop: it finished readings and
                               ;; runs that came before it, which only the ledger otherwise joins.
                               (when-let [runs (seq (:continues continued))]
                                 (str "Continues: "
                                      (str/join ", " (for [{:keys [run-id status]} runs]
                                                       (str run-id " (" status ")")))
                                      "\n"))
                               (some-> (:by-hand continued) retreat/edits (str "\n"))
                               (when-let [paired (seq (:paired continued))]
                                 (str "Paired: "
                                      (str/join ", " (for [[n ids] paired]
                                                       (str (count ids) " single reading"
                                                            (when (not= 1 (count ids)) "s")
                                                            " from entry " n)))
                                      "\n"))
                               (when-let [denied (seq (:contradicted continued))]
                                 (str "Contradicts read-once: "
                                      (str/join ", " (for [{:keys [id] n :seq} denied]
                                                       (str id " (entry " n ")")))
                                      " — one reading each way at one tree\n"))
                               (let [asked   (set spent-awaiting)
                                     refuted (remove (comp asked key) (sort spent))]
                                 (str
                                  (when (seq refuted)
                                    (str "Spent: "
                                         (str/join ", " (for [[id n] refuted]
                                                          (str id " refuted " n " readings running")))
                                         " — rewording has not settled "
                                         (if (= 1 (count refuted)) "it" "them")
                                         "; weaken, withdraw or decide, not reword again\n"))
                                  (when-let [waiting (seq (filter (comp asked key) (sort spent)))]
                                    (str "Awaiting a person: "
                                         (str/join ", " (for [[id n] waiting]
                                                          (str id " refuted " n " readings running"
                                                               " before it was asked")))
                                         " — since then held only as a question for you; answer it,"
                                         " rewording is not what is owed\n"))))
                               ;; The figures count from the ledger, which this decision never reached —
                               ;; said here, or a reader takes the run for its would-be status.
                               (when unrecorded
                                 (str "Unrecorded: the run would have ended "
                                      (some-> (:would-have-ended unrecorded) name)
                                      ", but its decision reached no ledger"
                                      (when-let [l (:ledger unrecorded)] (str " (" l ")"))
                                      " — the figures and the ledger do not hold it\n"))
                               ;; A repair the run never reached is what is owed first, and the
                               ;; question after it is posed over the repaired record, so it is
                               ;; labelled as one nobody can answer yet.
                               (when (and repair (not repaired?))
                                 (str (str/capitalize (repair-owed repair)) " owed — "
                                      (cond (= :max-iters status) "cap reached before the amend stage"
                                            amender (str "the amend stage ran and the run ended "
                                                         (name (or status :unknown)))
                                            :else   (str "the run ended " (name (or status :unknown))
                                                         " before the amend stage"))
                                      "\n"))
                               ;; How the last round's amender ended, from its agent and not from
                               ;; whether a file appeared: a dead amender and one that declined both
                               ;; leave none.
                               (when amender (str "Amender: " amender "\n"))
                               ;; A cleared run stops nobody, so this line is the only place its
                               ;; question surfaces outside the ledger.
                               (when-not (str/blank? (str asks))
                                 (str (if repair "Will ask once repaired: " "Asked of a person: ") asks "\n"))
                               (when (seq out-of-reach)
                                 (str "Asked of a person, by the amender — no record it may write repairs "
                                      (str/join "; " (for [{:keys [claim because]} out-of-reach]
                                                       (str claim ": " because)))
                                      "\n"))
                               (when-let [{n :seq :keys [asks about]} split-ask]
                                 (str "Split over a person's question: "
                                      (if n (str "entry " n) "a reading") " refuted "
                                      (str/join ", " about) " and asked: " asks
                                      " — the other reading confirmed it; which stands is a person's"
                                      " decision, not a re-run's\n"))
                               (some-> (stood-in-line stood-in) (str "\n"))
                               (reviewed-line run (when reviewed-ws-id (str " (workstream " reviewed-ws-id ")")))
                               (some->> (provenance/warning machinery) (str "\n")))}
      record-seq       (assoc :record-seq record-seq)
      (seq stood-in)   (assoc :stood-in (vec stood-in))
      reviewed-project (assoc :reviewed-project (name reviewed-project))
      reviewed-session (assoc :reviewed-session reviewed-session)
      reviewed-ws-id   (assoc :reviewed-ws-id reviewed-ws-id))))

(defn- orphan-worth-reading?
  "Whether a run whose process vanished left anything an analysis could read.

   Two answers, and they are different questions. It read something: at least
   one target reached a terminal read state, so there is reviewer behaviour in
   the run to grade. Or it died in `fix`: that one left agents rewriting a
   branch nobody was supervising, and what an analysis has to say about it is
   not about coverage at all — it is the most important run in the record to
   read, at any count.

   `:targets-reviewed` is `report/coverage`'s `:reviewed`, which counts a target
   only once a reviewer answered for it — a reviewer that failed or was refused
   answered nothing. Read off the count of ROUNDS instead —
   which is what `reconcile/settle-one!` gated on — this says yes to every run
   that got as far as opening a round, and a round opens on `:phase-started`,
   before a reviewer is launched."
  [{:keys [targets-reviewed in-flight]}]
  (or (= "fix" (:phase in-flight))
      (pos? (long (or targets-reviewed 0)))))

(defn ^{:malli/schema [:=> [:cat :map :boolean] [:maybe :keyword]]}
  refusal
  "Pure: the clause of `worth-analysing?` that refuses `run`, or nil when none does — so a reader
   that has to say WHY a run was not analysed (the analysis backfill's account) names the gate's
   own reason rather than keeping a second copy of the list. The clauses, in the order they are
   asked:

   `:no-status`, `:nothing-to-read` (nothing to review, a conflicted stack, an undeclared
   stratum), `:dry-run`, `:no-report`, `:settled-having-read-nothing` (an orphan or interrupted
   run that read no target and did not die in fix), `:reviewer-unavailable-having-read-nothing`,
   `:clean-on-a-carried-verdict` and `:no-judge-launched` (a record run none of whose rounds
   launched a judge). Each is argued in `worth-analysing?`."
  [{:keys [status dry-run? loop launched targets-reviewed design-carried-from] :as run} report?]
  (cond
    (not status) :no-status
    (#{:nothing-to-review :stack-conflicted :stratum-undeclared} (keyword status)) :nothing-to-read
    dry-run? :dry-run
    (not report?) :no-report
    (and (contains? settled-statuses (name status))
         (not (orphan-worth-reading? run)))
    :settled-having-read-nothing
    (and (= :reviewer-unavailable (keyword status))
         (not (#{:baseline :design} loop))
         (not (pos? (long (or targets-reviewed 0)))))
    :reviewer-unavailable-having-read-nothing
    (and (= :clean (keyword status))
         design-carried-from
         (zero? (long (or targets-reviewed 0))))
    :clean-on-a-carried-verdict
    ;; A record run that launched no judge has nothing a loop did to read. Its count decides,
    ;; never its status: :premise-unverified ends runs that judged and runs that never started
    ;; alike.
    (and (#{:baseline :design} loop)
         (not (pos? (long (or launched 0)))))
    :no-judge-launched))

(defn ^{:malli/schema [:=> [:cat :map :boolean] :boolean]}
  worth-analysing?
  "Pure. Every terminal outcome is worth a look EXCEPT a dry run, a run that
   reviewed nothing, an orphan that stopped before it read anything, a run whose
   reviewer was unavailable before any target was answered, a clean run that
   read no target and only carried an earlier verdict, a record run none of
   whose rounds launched a judge, and a run that left no report to read.

   `:nothing-to-review` is the cheapest of all to exclude and the most obviously
   right: no reviewer read anything, so there is no loop behaviour in the run to
   analyse. Left in, every empty-diff review — a re-run on an unchanged branch,
   a stack whose layers were all folded away — provisions a worktree and an hour
   of budget to report that the loop did nothing, correctly.

   `:stack-conflicted` is excluded on the same ground and for a sharper reason:
   the run exists to stop in a second instead of spending six agents on a branch
   it cannot read, and queueing an analysis session would spend an hour of
   budget to say so. What that run found is a fact about the BRANCH, and it
   reaches a human already — through the :review ledger entry that names the
   change ids, and through the lane escalating on the status.
   `:stratum-undeclared` is the same: refused before a reviewer read a line.

   An ORPHAN is excluded on exactly that ground and judged by `:targets-reviewed`
   — see `orphan-worth-reading?` — and so is a run a person interrupted, whose
   first seconds are no more worth reading. `orphaned` is not a status the loop
   reaches; it is stamped from outside, by whoever settles the run, and a
   process killed seconds into its first review phase reaches this having read
   nothing at all. Two such runs on one tree, alive 2.6s and 6.7s, each bought a
   worktree and an hour of Opus to report that nothing happened.

   A dry run drove the stages without letting a fixer touch anything, so what it
   produced says how the loop behaves under a flag rather than how it behaves;
   analysing it would fill the record with runs that were never trying.

   `report?` is the load-bearing one. Queueing is cheap, but what it queues is
   an agent session with a worktree and an hour of budget, and the first thing
   that session does is open the report. Enqueueing a run whose report does not
   exist provisions all of that to read a file that is not there. This gate was
   added after exactly that happened: a test suite drove the real command
   against a fake cwd, and the daemon spawned a session per test.

   Notably still included: `:review-failed`. A loop that could not review at all
   is the outcome most worth reading, and it still writes a report — the
   frontend persists one as the events arrive, so the failure is in it.

   `:reviewer-unavailable` is judged by `:targets-reviewed`, like an orphan, and
   not by its status. Refused at the door on every target it is a vendor quota
   or a credential, not loop behaviour, and it reaches a human already — the
   `:review` entry carries the vendor's sentence and the lane escalates on the
   status; six such runs in one week each bought a worktree and an hour of Opus
   to say so. But the status alone would also drop a run that read three
   targets, raised a P1 and lost its reviewer in round two, which is as worth
   reading as any. A record run carries no target count, so the same question
   is put to it as `:launched`: `record/judges-launched` does not count a judge
   its vendor refused, and a round that judged before the refusal still does.

   A `:clean` run that read no target and whose design verdict is CARRIED from
   an earlier run has nothing of its own: every target was skipped on an
   unchanged patch hash, no judge read the code, and the findings and verdict
   it reports are the earlier run's, which that run's own analysis already
   read. Any one of the three missing and the run did something — a target
   read, a verdict judged afresh, or a status the carried verdict changed.

   Takes the run map the enqueue site already holds rather than the status
   alone, because three of the exclusions are facts about the run. That
   is also what keeps this the ONLY gate: an orphan reaches the analysis through
   `reconcile/settle-one!` and a finished one through `tasks.nido-review`, and a
   second gate at either call site is a second place for the list above to be
   incomplete."
  [run report?]
  (nil? (refusal run report?)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :any]]}
  enqueue!
  "Queue the analysis for one terminated run. Returns the envelope path, or nil
   when the run was not worth analysing or the write failed.

   Best-effort by contract: see the namespace docstring. The coordinator need
   not be running — an envelope sitting in the queue dir is picked up on the
   next drain, so a review run with the daemon down is analysed when it comes
   back up rather than lost."
  [{:keys [run-id] :as run}]
  (when (worth-analysing? run (boolean (and run-id (try (records/loop-of-run (str run-id))
                                                        (catch Exception _ nil)))))
    (try
      (cstate/ensure-dirs!)
      (if-let [{p :project t :trigger} (target-for run)]
        (control/fire! p t (payload run))
        (binding [*out* *err*]
          (println (str "review-loop: not queued for analysis — run " run-id
                        " names no project this clutch holds"))))
      (catch Exception e
        (binding [*out* *err*]
          (println (str "review-loop: could not queue the run for analysis — "
                        (ex-message e))))
        nil))))
