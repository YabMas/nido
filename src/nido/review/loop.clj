;; src/nido/review/loop.clj
(ns nido.review.loop
  "Review-loop engine: run a stage pipeline over an immutable iteration context
   until terminal, emitting typed lifecycle events to an injected `emit` fn.
   Pure control logic; stages and emit are injectable for tests. The engine
   never prints and never builds the report — it only emits."
  (:require
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.review.launch :as launch])
  (:import
   [java.time Instant]))

(def engine-statuses
  "Every status this ENGINE can end a run on, whichever pipeline it drives.

   Declared as data because the ledger's ReviewReport enum has to admit each one
   and cannot read it: `nido.coordinator.report` is the shared-vocabulary band,
   it may depend on nothing above it, so the two lists live apart and a test in
   `tasks.nido-review-test` is what holds them together. Nothing held them
   together before, and `:unfixable` is what fell through — the closed enum
   refused the `:review` entry of every run that ended on it, and refusing a
   best-effort side record costs nothing a reader can see.

   A pipeline's stages end on their own statuses beside these, and so do the
   reasons its caller passes as `run-loop`'s :terminal-reasons; for the diff
   review both are `nido.review.stages/stage-statuses`. The record pipelines end on statuses of
   their own too, and those are NOT here: they reach a different ledger event,
   under no enum this one can drift from.

   `:owed-second-reading` is reachable only by a pipeline that passes `run-loop` an
   :owes-reading. Both the diff loop and the record loops pass one, so it is here.
   `:stalled` likewise only by one that passes an :open (`stalled?`)."
  #{:converged :unresolved :escalated :unfixable :no-progress :max-iters
    :owed-second-reading :stalled :review-failed :reviewer-unavailable :timed-out
    :claim-lapsed})

(def ^:private terminal-reasons
  "The `:reason`s a stage throws with that END the run rather than crash it —
   each of which is also the status the run ends on — whichever pipeline runs.

   Both are about the judge: a review stage that produced no review, split by
   whether the REVIEWER could be run at all, which is the difference between a
   diff someone should open and a quota or a credential they must clear first;
   `nido.review.launch/run-reviewer!` derives the second and carries the
   sentence that said so. `:timed-out` is the third: the reviewer ran and was
   killed on its wall clock, so nothing about the diff was learned. `:claim-lapsed` is the
   fourth: the reviewer was stopped because the run's review claim went unrenewed, which no wall
   clock would have changed. A refusal that belongs to one program — the diff
   review's `:stack-unmovable` — is that program's to name, and its caller
   passes it as `run-loop`'s :terminal-reasons.

   Read at two moments for one throw — the phase event that records what stopped
   the round, and the run's own terminal status — so a reason admitted by one and
   not the other would emit an error the report keeps and then crash the loop out
   from under it. Both read the one set `run-loop` builds from this and the
   caller's."
  #{:review-failed :reviewer-unavailable :timed-out :claim-lapsed})

(def ^:private failure-keys
  "What a terminal throw's ex-data says about the command that refused, carried
   onto its phase event beside the message: the exit code, the command's own
   stderr, and the base it was asked about. The message is the stage's summary
   of the refusal and the stderr is the refusal — a stale copy and a missing
   base read the same in the first and nothing alike in the second. Opaque here,
   as `:unavailable` is."
  [:exit :err :base])

(defn- no-progress?
  "The same findings again, by whatever identity this pipeline keys on, on a
   round that also moved nothing.

   A repeated finding set is not on its own a stall. A defect CLASS narrows
   across rounds — a fixer closes two of its instances and the reviewers report
   what is left — and every instance is filed under the handle the class was
   first given, so the round that repaired the most looks identical to the round
   before it. Watched: a run ended here holding a ruling that named two untried
   remedies, on the round after one that had landed two repairs and moved every
   layer's patch hash.

   `changed?` is the pipeline's own evidence that something moved, and it VETOES
   the stall rather than establishing it: a pipeline that cannot tell says
   nothing, and the set equality stands alone as it always did.

   Ending an uncapped run that is getting nowhere rests on this AND on
   `unfixable`, which is what bounds a veto: a finding set that repeats is one
   whose every member is being raised again, which is what that counter reads.
   The identity fn is load-bearing to both — one that never collides turns
   `:max-iters` from a cap into the sole terminator."
  [finding-key prev-findings curr-findings changed?]
  (and (seq prev-findings)
       (not changed?)
       (= (set (map finding-key curr-findings))
          (set (map finding-key prev-findings)))))

(def repair-budget
  "How many repairs one defect is given before the run stops repairing it — the
   one retry policy of the review loops.

   Three, and every one of them judged. Two was the budget once, and twice in one
   day the third attempt was the one that worked: a baseline's reading corrected
   on the third try was reported as never resolved, and a re-run found it clean.
   A convergence loop must not stop while it is still making progress, and the
   evidence says the third attempt is often where progress is.

   Two readers spend it, and each counts the repairs its own way. The give-up
   counter below counts rounds a fixer ran on the finding, and ends the run.
   The warden's recurrence park (`nido.review.prompts/disposition-vocabulary`,
   ground (b)) counts repairs that LANDED, off the fix rows' `:repaired`, and
   puts the defect to a person instead — so a warden that parks on the budget
   spends it in the round the counter would have ended the run in, and the
   person hears the question rather than reading a status."
  3)

(def class-history-members
  "How many earlier swept members make a class a history rather than a finding:
   at this count the class has been swept twice and comes back a third time,
   and the warden's ruling on it is escalated (`nido.review.stages/repair-history`).

   Two. Replayed over the diff runs recorded since 2026-10-15, three cut the
   same clean runs at the same rounds and only delayed the runs that escalated
   anyway, or let one run out its clock."
  2)

(def ^:private unfixable-after
  "How many rounds a finding may be raised in before the run gives up on it: the
   raising that follows `repair-budget` judged repairs."
  (inc repair-budget))

(defn- unfixable
  "Findings raised in `unfixable-after` consecutive rounds and never resolved.

   Whole-set repetition is too coarse to end a run that is nearly done. A loop
   that fixes four findings and cannot fix the fifth produces a DIFFERENT set
   every round — so `no-progress?` never fires, while the one finding that
   matters is raised, amended, and raised again indefinitely.

   Watched: a baseline reached two findings, resolved one, and re-raised the other
   under the same key three rounds running. That is not a loop making progress
   and it is not a loop going nowhere; it is a loop that has finished everything
   it can and is stuck on the rest, which is a different thing to report and the
   only one a human can act on.

   Counted per finding rather than per round, and by the pipeline's own identity
   — the same handle the stall check uses, so a finding that cannot be told apart
   from round to round cannot silently accumulate here either.

   And counted on ATTEMPTS rather than appearances. A round that ruled a finding
   and aimed no repair at it has not tried and failed; it decided to try nothing,
   and whatever governs that decision is what should end the run over it.
   Watched: a defect repaired once and then parked in three consecutive rounds
   was read as three failed repairs, which stopped the run a round ahead of the
   rule that governs a standing park — and discarded, on the way out, a
   first-appearance P1 the same round had ordered fixed."
  [finding-key attempt-key attempted? prior curr-findings]
  ;; `prior` is the history NOT counting this round, and the caller says what
  ;; that is: after a judgement the round has appended nothing yet, after a
  ;; whole pipeline it has. Computing it here — with a `butlast` that is right
  ;; for one caller and wrong for the other — is how this came to make three
  ;; rounds out of two.
  ;;
  ;; Counted on the ATTEMPT key and reported on the finding key. The count is
  ;; about how many repairs were tried and failed, so a re-attribution restarts
  ;; it; what a reader is handed is the defect, which did not become a different
  ;; defect by being routed somewhere else.
  ;;
  ;; `attempted?` is the pipeline's own reading of whether a round aimed a repair
  ;; at a finding — the engine must not look inside one, which is what keeps it
  ;; shared with the record loops — and it is applied to the current round as
  ;; well as the prior ones: a round that attempts nothing must not be the round
  ;; the run gives up on either.
  ;;
  ;; A `:quiet` round is not one of them: it read again what the round before it read once, judged
  ;; nothing worth handing on, and repaired nothing, so it neither extends a run of attempts nor
  ;; breaks one. It is in the history only so a reader sees it happened.
  (let [runs  (map #(into #{} (comp (filter attempted?) (map attempt-key))
                          (:findings %))
                   (take-last (dec unfixable-after) (remove :quiet prior)))]
    (when (= (count runs) (dec unfixable-after))
      (seq (distinct (keep (fn [f]
                             (when (and (attempted? f)
                                        (every? #(contains? % (attempt-key f)) runs))
                               (finding-key f)))
                           curr-findings))))))

(def ^:private stall-after
  "How many quiet rounds running, each leaving open exactly what the round two before it left open,
   end a run as :stalled.

   Calibrated by replaying the rule over every recorded record run (1530, to 2026-10-22). At four
   it fires on six, every one a circle: design-loop-7d596499 alternated two judges over one
   unchanged design for 25 rounds, baseline-loop-9b33bab5 read one claim once per round for
   thirteen. At three it also ends baseline-loop-671e1eee one round before that circle happened to
   break."
  4)

(defn- stalled?
  "Whether the last `stall-after` rounds went nowhere: `opens` holds, per round, the pipeline's
   :open reading of what the round left open, or nil for a round that held findings or that the
   pipeline cannot read.

   Compared with the round TWO before rather than the one before, because record judges alternate:
   a subject one judge cannot rule and the other can leaves the run in a two-round cycle, and no
   two neighbouring rounds of it look alike. A round that finds nothing and moves nothing is how
   every earlier stop is evaded — `no-progress?` needs findings to repeat, the give-up counter
   needs repairs to attempt, and the cap has no default — so this is the stop for that shape."
  [opens]
  (let [n (count opens)]
    (and (>= n (+ stall-after 2))
         (every? (fn [i]
                   (let [o (nth opens i)]
                     (and (some? o) (= o (nth opens (- i 2))))))
                 (range (- n stall-after) n)))))

(defn- terminal
  "The status this round ends on, or nil to keep going — or, at a cap over a spent subject, the
   round's ctx without a status: the rest of its pipeline runs on that ctx and repairs what is not
   spent, and the check after the pipeline ends the run.

   `prior` is every round before this one. Split out of `run-loop` because it is
   now asked at two moments — after the stage that produces the judgement
   (`judged?`), and after the whole pipeline — and the two disagree about what
   history holds.

   The cap is read against `counted`, not :iter: a round entered only to read again what the
   round before read once (`rereading?`) is not counted, so a cap never falls between a reading
   and the second reading it owes.

   The stall checks read `held` — the round's findings the run still owes — and `prev-findings`
   is the previous round's `held`. A finding the round settled is no stall however often it is
   raised: read over every finding, a round whose only finding is ruled a deviation would end
   :no-progress naming a finding the remainder says is not open."
  [{:keys [finding-key attempt-key attempted? prev-findings counted max-iters
           changed? spent unspent owes-reading repair-at-cap? rereading? held]} ctx prior judged?]
  (let [findings (held ctx)]
    (cond
      ;; BEFORE no-progress?, because both are true of a run that ends holding the
      ;; same findings and only this one says which. :no-progress sends a reader
      ;; to look at everything; :unfixable names the two or three that did not
      ;; move, which on a converged baseline is the whole of what is left.
      (seq (unfixable finding-key attempt-key attempted? prior findings))
      (assoc ctx :status :unfixable
             :unfixable (vec (unfixable finding-key attempt-key attempted?
                                        prior findings)))

      ;; Reached when the round changed nothing AND no single finding has yet
      ;; survived long enough to be called stuck — an amender that stopped working
      ;; rather than one that ran out of things it could fix.
      (no-progress? finding-key prev-findings findings (changed? ctx prior))
      ;; Naming what is still open, like :unfixable does. A run that stops holding
      ;; findings should say which; the two statuses differ in how long they
      ;; persisted, not in whether a reader is told what they were.
      (assoc ctx :status :no-progress
             :unfixable (vec (distinct (map finding-key findings))))

      ;; A cap ends the run whatever it holds, and :max-iters reads as "the bound you passed came
      ;; back", which sends a reader to amend and run again. Over a subject the pipeline reads as
      ;; spent that is the one thing not to do: the count runs across runs, so a chain of capped
      ;; runs amended by hand between them is the loop that no single run sees. What the judgement
      ;; found against anything else is still repaired first, at the judgement (`unspent`): one
      ;; spent subject otherwise left every other finding to be reapplied by hand. After the repair
      ;; this branch is reached again, from the pipeline's end, and ends the run.
      (and max-iters (>= counted max-iters) (seq (spent ctx)))
      (or (when (and judged? repair-at-cap?)
            (when-let [c (unspent ctx)] (when (seq (:findings c)) c)))
          (assoc ctx :status :unfixable :unfixable (vec (spent ctx))))

      ;; A round owing a second reading at the cap gets it, uncounted — once. A second reading that
      ;; itself owes another is a judge ruling one subject two ways, and the cap ends it under its own
      ;; name: what is owed is a reading, not a repair, and :max-iters would send a reader to amend.
      (and max-iters (>= counted max-iters) (owes-reading ctx))
      (when rereading?
        (assoc ctx :status :owed-second-reading :owed-reading (owes-reading ctx)))

      ;; A judgement holding findings is followed by its repair before the cap ends the run, so
      ;; what the last judgement found is answered in the ledger rather than by hand between runs.
      (and max-iters (>= counted max-iters) judged? repair-at-cap? (seq (:findings ctx)))
      nil

      (and max-iters (>= counted max-iters))
      (assoc ctx :status :max-iters)

      :else nil)))

(defn- run-pipeline
  "Run stages in order over ctx, emitting phase-started before each stage and
   phase-finished (or phase-errored) after. Short-circuits (reduced) on a
   terminal :status or terminal :control — and on `:control :next-round`, which
   ends the round without ending the run: the stages after it are skipped, and
   `run-loop` carries on from the ctx it returns as it would from a pipeline
   that ran out. That is what lets a stage say `there is nothing more to do
   here, and something still to do next round` — the diff loop's review stage
   says it of a layer whose patch has been read quiet only once, where the round
   has no findings to rule on and no repair to make, and the run may not end
   until a second reading has paired with the first.

   Stage-agnostic still: it never names a stage, it is TOLD one. `judged-after`
   is the pipeline saying which of its stages produces the judgement a run may
   end on, and a run that ends there ends on a judgement rather than on a
   repair — so every repair it reports as failed was actually tested, and it
   spends no round repairing a finding it is about to report as immovable.

   A throw on one of `ends-run?` leaves carrying the round it was in, as
   `:ctx` on its ex-data: the ctx the stage put there itself, or else the one
   the stage was handed — which holds everything the stages before it did this
   round. Only the first reaches the phase event, because it is the stage's own
   account of itself and the second is not: folded as one, it would overwrite
   what the phase had already recorded with what the phase was given. The
   throw's `failure-keys` ride beside it as `:failure`.

   An `:escalate` from the judging stage ends the round there unless
   `repair-before-escalate?` says the judgement also ruled repairs that do not wait on the
   question it escalates. Then the stages after it run, still under `:control :escalate`, and the
   round ends :escalated when they are done — unless one of them ends it on a status of its own.
   No terminal check runs in between: an escalation outranks the cap and the stall checks
   whether or not its repairs run, so letting them run must not hand the run to one of those."
  [ctx pipeline emit clock judged-after end? owed ends-run? repair-before-escalate?]
  (reduce
   (fn [ctx stage]
     (emit {:event :phase-started :iter (:iter ctx) :phase (:name stage)
            :at (str (clock))})
     (let [ctx' (try
                  ;; Every launch the stage makes is the loop's at this stage and round.
                  (binding [launch/*loop-launch* (some-> launch/*loop-launch*
                                                         (assoc :stage (:name stage) :round (:iter ctx)))]
                    ((:run stage) ctx))
                  (catch clojure.lang.ExceptionInfo e
                    (let [data (ex-data e)]
                      (if (ends-run? (:reason data))
                        (do (emit (cond-> {:event :phase-errored :iter (:iter ctx)
                                           :phase (:name stage) :error (ex-message e)
                                           :at (str (clock))}
                                    (:ctx data) (assoc :ctx (:ctx data))
                                    (seq (select-keys data failure-keys))
                                    (assoc :failure (select-keys data failure-keys))))
                            (throw (ex-info (ex-message e) (update data :ctx #(or % ctx)) e)))
                        (throw e)))))]
       (emit {:event :phase-finished :iter (:iter ctx') :phase (:name stage)
              :ctx ctx' :at (str (clock))})
       (cond
         (:status ctx')                (reduced ctx')
         ;; A stop is a convergence only if the RUN is not still holding
         ;; something. `owed` is the pipeline's own reading of that, over the
         ;; whole ctx — the engine must not look inside a finding, which is
         ;; what keeps it shared with the record loops — and it defaults to
         ;; "nothing is owed", so a pipeline that does not answer the question
         ;; keeps the old behaviour.
         (= :stop (:control ctx'))
         (reduced (assoc ctx' :status (if (seq (owed ctx'))
                                        :unresolved
                                        :converged)))
         (= :escalate (:control ctx'))
         (cond
           (::escalating ctx') ctx'
           (and judged-after (= judged-after (:name stage)) (repair-before-escalate? ctx'))
           (assoc ctx' ::escalating true)
           :else (reduced (assoc ctx' :status :escalated)))

         :else
         ;; `prior` is the history without this round. The stage that appends
         ;; a repaired round runs after the judgement, but a round that ends
         ;; here with `:next-round` enters itself — and counted as its own
         ;; prior it would be one of the rounds `unfixable` asks about.
         (let [final (when (and judged-after (= judged-after (:name stage)))
                       (end? ctx' (filterv #(not= (:iter ctx') (:iter %)) (:history ctx'))
                             true))]
           (cond
             (:status final) (reduced final)

             ;; The cap's repair of what is not spent (`terminal`): the round goes on, on the ctx
             ;; the check handed back.
             final final

             ;; This ROUND is over and the run is not: a stage with nothing
             ;; further to do here and something still to do next round. The
             ;; stages after it are skipped and the round's carry is what the
             ;; next one starts from, exactly as if the pipeline had run out.
             ;;
             ;; Asked after the terminal check rather than before it, because a
             ;; run at its cap or going nowhere ends however much a stage would
             ;; like another round — a control that could outrank `end?` would
             ;; be an uncapped loop with one more way in. A round owing a second
             ;; reading is let through by `end?` itself, which bounds it.
             (= :next-round (:control ctx')) (reduced ctx')

             :else ctx')))))
   ctx
   pipeline))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  run-loop
  "Drive the pipeline until terminal. config:
   {:cwd :base :run-id :max-iters :wall-clock-ms :pipeline :finding-key :emit :clock :budget
    :dry-run?}.
   :wall-clock-ms caps the RUN: every launch inside it is cut to what is left
   (`agent/*deadline-ms*`), and a round does not start past it, nor with less left
   than the shortest round this run has finished took — the run ends :timed-out. :round-need-ms
   stands in for that shortest until round 1 has finished, so round 1 is held to the same test;
   nil leaves round 1 untested. Each round's ctx carries the
   shortest so far as :shortest-round-ms, for a stage that launches an agent past a long nested
   step (a design round's re-survey) to apply the same test. A run whose
   review claim lapsed starts no round after it, and ends :claim-lapsed. Either stop between
   rounds puts the loop's sentence on the terminal ctx as `:stopped`, which no stage sets.
   :wall-clock-source names what set :wall-clock-ms — `:own`, or `:turn-deadline` when the
   hosting core turn's deadline cut it — and the sentence and `agent/*deadline-source*` say so.
   A round that could not finish would only be killed mid-step, recording no
   verdict. nil leaves the run uncapped.
   :pipeline and :finding-key are REQUIRED: the engine runs what its caller
   passes and names no program of its own — the diff loop's are
   `nido.review.stages/diff-pipeline` and `nido.review.stages/default-finding-key`.
   :max-iters is OPTIONAL and has no default — nil means run until the loop
   terminates on its own merits (converged / escalated / clean / no-progress /
   error). A round that changes nothing still ends the run via `no-progress?`,
   so unbounded does not mean non-terminating. Pass :max-iters only to cap it.
   :emit / :clock / :attempt-key / :attempted? / :owed / :spent / :unspent / :owes-reading /
   :open / :repair-before-escalate? are injection seams.
   :open is what a round left open, off its ctx, as a value equal across two rounds exactly when
   neither moved anything — or nil when the pipeline cannot say. A run whose findings-free rounds
   keep leaving the same thing open ends :stalled (`stalled?`). It defaults to \"cannot say\",
   which never stalls.
   :repair-before-escalate? is asked of a judgement that escalates: truthy runs the rest of the
   round's pipeline — its repairs — before the run ends :escalated. It defaults to \"never\", which
   ends the run on the judgement. See `run-pipeline`.
   :owes-reading is what a round that ends `:control :next-round` still owes as a READING rather
   than a repair, off its ctx, or nil: the round after it is not counted against :max-iters, and
   a cap reached on a round that owes one ends :owed-second-reading carrying it as :owed-reading.
   It defaults to \"never\", which counts every round. :repair-at-cap? lets a round holding
   findings at the cap run the rest of its pipeline — the repair — before the run ends
   :max-iters; without it the cap ends the run on the judgement.
   :finding-key decides what \"the same finding again\" means and so what
   no-progress? can detect; only the program knows what its findings are.
   :attempt-key decides what \"we already tried this\"
   means, which is a different question — a finding re-routed to another layer
   is the same finding and a fresh attempt — and it defaults to :finding-key,
   the reading a pipeline that routes nothing wants. :attempted? decides
   whether a round aimed a repair at a finding at all, and so whether that
   round counts against the give-up counter — a ruling that dispatches nothing
   is a decision to try nothing rather than a repair that failed. It defaults
   to \"every appearance is an attempt\", which is what a pipeline with no way
   to rule on a finding wants. :changed? decides whether a round moved anything,
   and so whether a repeated finding set is a stall or a defect class the loop
   is still narrowing; it defaults to \"not known to have changed anything\",
   which leaves the set equality standing alone. :spent is what a round still owes a repair
   on that rewording has already failed to settle, off its ctx: a run that reaches its cap
   holding any ends :unfixable naming them rather than :max-iters. It defaults to \"nothing is
   spent\". :unspent is that round's ctx holding only the :findings a repair may still answer —
   those against no spent subject — or nil: with :repair-at-cap?, the rest of the pipeline runs on
   it before the run ends :unfixable. It defaults to \"nothing\", which ends the run at the
   judgement. :owed is what the RUN still owes, off a round's ctx, and so
   whether a pipeline saying stop has CONVERGED or merely stopped: a run that
   ends holding something reports :unresolved instead. The whole ctx rather
   than the round's findings, because what a run holds is not all in its last
   round — a park raised in round 1 is never raised again, and what an earlier
   run left owed was raised by nobody here. It defaults to \"nothing is owed\",
   which is the reading a pipeline with no notion of an unactioned finding
   wants. A pipeline that passes :owed also has its stall checks — no-progress
   and the give-up counter — read only the round's findings :owed holds, keyed
   by :finding-key; one that passes none has them read every finding.

   A round's ctx is rebuilt from scratch. `:carry` is the only channel a stage
   has to reach the next round, and it survives onto the terminal ctx too — see
   the comment on ctx0.

   A stage that throws on one of `terminal-reasons`, or on one of the set its
   caller passes as :terminal-reasons, ends the run on that status and on the
   round as far as it got: the ctx it puts on the ex-data as `:ctx`, if it has
   an account of its own partial work to give — see `run-pipeline`. Any other
   throw crashes the run, because finalizing on it would publish a verdict
   nobody reached.

   Every core read and append the run makes waits out a core restart
   (`records/awaiting-core-restart`): a landing elsewhere upgrades the core
   under a running loop, and the loop pauses through it rather than crashing
   on it. A core gone for longer than that window still crashes the run."
  [{:keys [run-id max-iters pipeline emit clock finding-key attempt-key
           attempted? judged-after owed changed? spent unspent owes-reading repair-at-cap?
           repair-before-escalate? open] :as config
    :or   {emit (fn [_]) clock #(Instant/now)
           attempted? (constantly true)
           repair-before-escalate? (constantly false)
           owed (constantly nil)
           changed? (constantly false)
           spent (constantly nil)
           unspent (constantly nil)
           owes-reading (constantly nil)
           open (constantly nil)}}]
  (records/awaiting-core-restart
   (fn []
     (let [pipeline (or pipeline
                        (throw (ex-info "run-loop needs a :pipeline — the engine runs what its caller passes and names no program of its own" {})))
           finding-key (or finding-key
                           (throw (ex-info "run-loop needs a :finding-key — only the program knows what makes two of its findings one" {})))
           ends-run? (into terminal-reasons (:terminal-reasons config))
           ;; Defaults to the identity itself, which is what a pipeline with no
           ;; notion of routing wants: every appearance is an attempt.
           attempt-key (or attempt-key finding-key)
           held (if (:owed config)
                  (fn [ctx]
                    (let [owing (into #{} (map finding-key) (owed ctx))]
                      (filterv #(contains? owing (finding-key %)) (:findings ctx))))
                  :findings)
           impl-session-id (str (random-uuid))
           deadline (when-let [ms (:wall-clock-ms config)] (+ (System/currentTimeMillis) ms))
           clock-of (str "the run's wall clock of " (:wall-clock-ms config) "ms"
                         (when (= :turn-deadline (:wall-clock-source config))
                           " (cut to its core turn's deadline)"))]
       (emit {:event :run-started :run-id run-id
              :cwd (:cwd config) :base (:base config) :at (str (clock))})
       (loop [iter 1, counted 1, rereading? false, history [], prev-findings nil, carry nil, opens []
              shortest (:round-need-ms config)]
         (if-let [[status stop]
                  (let [now (System/currentTimeMillis)]
                    (cond
                      (activity/lapsed?)
                      [:claim-lapsed (str "the run's review claim lapsed before round " iter " — "
                                          (or (activity/lapse-cause) "the core refused its renewal"))]

                      (and deadline (>= now deadline))
                      [:timed-out (str clock-of " ran out before round " iter)]

                      (and deadline shortest (< (- deadline now) shortest))
                      [:timed-out (str clock-of " leaves " (- deadline now) "ms, less than the "
                                       shortest "ms "
                                       (if (= 1 iter)
                                         "a round needs (the shortest round of the run it continues, or one launch's budget)"
                                         "its shortest round took")
                                       ", so round " iter " did not start")]))]
           (let [final {:config config :iter iter :history history :carry carry
                        :findings (or prev-findings []) :status status
                        :error stop :stopped stop}
                 final (assoc final :owed (vec (owed final)))]
             (emit {:event :run-finalized :status status :ctx final :at (str (clock))})
             final)
         (let [started (System/currentTimeMillis)
               ctx0 {:config (assoc config :impl-session-id impl-session-id)
                     :iter iter :history history :control :continue
                     ;; The one thing a round may hand to the next one. Everything
                     ;; else a stage puts on the ctx is scratch for that round: the
                     ;; ctx is rebuilt here from :config, :iter, :history and
                     ;; nothing more, so a stage that stores a value for later and
                     ;; does not put it here is storing it nowhere.
                     ;;
                     ;; Watched: the record pipelines kept "the record this run is
                     ;; repairing" on the bare ctx. It was dropped every round, so
                     ;; each judge fell through to its "or the latest entry" default
                     ;; — the exact re-read that key exists to prevent. The loop
                     ;; still converged, because on a workstream with one baseline the
                     ;; latest entry IS the amended one, which is why nothing showed
                     ;; it. The fix belongs here rather than in either pipeline:
                     ;; there was no seam to put it through.
                     :carry carry
                     :shortest-round-ms shortest}
               cfg  {:finding-key finding-key :attempt-key attempt-key
                     :attempted? attempted?
                     :prev-findings prev-findings :changed? changed? :spent spent
                     :unspent unspent :owes-reading owes-reading :repair-at-cap? repair-at-cap?
                     :rereading? rereading? :held held
                     :iter iter :counted counted :max-iters max-iters}
               end? (fn [c prior judged?] (terminal cfg c prior judged?))
               ctx  (try
                      (binding [agent/*deadline-ms* (or deadline agent/*deadline-ms*)
                                agent/*deadline-source* (if deadline
                                                          (:wall-clock-source config :own)
                                                          agent/*deadline-source*)]
                        (run-pipeline ctx0 pipeline emit clock judged-after end? owed ends-run?
                                      repair-before-escalate?))
                      (catch clojure.lang.ExceptionInfo e
                        (let [{:keys [reason] :as data} (ex-data e)]
                          (if (ends-run? reason)
                            ;; On the round the throw came out of, not on ctx0.
                            ;; ctx0 is this round before any stage ran: finalized
                            ;; on it, a fix stage that throws after three fixers
                            ;; have reported success ends the run holding none of
                            ;; the round's findings, rulings, repairs or standing,
                            ;; and publishes `fix-attempts 0` over a branch they
                            ;; rewrote.
                            ;;
                            ;; `:unavailable` rides across opaque. The engine is
                            ;; told what stopped the run and carries the words
                            ;; without reading them, which is what keeps it shared
                            ;; with pipelines that have no reviewer at all.
                            (merge (assoc (or (:ctx data) ctx0)
                                          :status reason :error (ex-message e))
                                   (select-keys data [:unavailable]))
                            (throw e)))))
               opens (conj opens (when (and (not (:status ctx)) (empty? (:findings ctx)))
                                   (open ctx)))
               final (or (when (:status ctx) (dissoc ctx ::escalating))
                         ;; An escalating round whose repairs ran out the pipeline — see
                         ;; `run-pipeline`. Before the terminal check, which the escalation outranks.
                         (when (::escalating ctx)
                           (assoc (dissoc ctx ::escalating) :status :escalated))
                         ;; The whole pipeline ran without ending. `butlast`
                         ;; because a stage after the judgement has since appended
                         ;; this round to the history. A pipeline that named a
                         ;; judged-after stage has already asked and been told no,
                         ;; on the same findings and the same prior — so this
                         ;; cannot contradict it.
                         (terminal cfg ctx (butlast (:history ctx)) false)
                         (when (stalled? opens)
                           (assoc ctx :status :stalled :stalled-on (peek opens))))]
           (if final
             ;; What the run still owes rides on the terminal ctx, read once by
             ;; the reading that decided the status, so the report states the
             ;; remainder the status was decided on rather than deriving its own.
             (let [final (assoc final :owed (vec (owed final)))]
               (emit {:event :run-finalized :status (:status final)
                      :ctx final :at (str (clock))})
               final)
             (let [reread-next? (and (not rereading?)
                                     (= :next-round (:control ctx))
                                     (boolean (owes-reading ctx)))]
               (recur (inc iter) (if reread-next? counted (inc counted)) reread-next?
                      (:history ctx) (held ctx) (:carry ctx) opens
                      (let [took (- (System/currentTimeMillis) started)]
                        ;; The run's own first round replaces :round-need-ms, which only
                        ;; stood in for a round this run had not yet measured.
                        (if (= 1 iter) took (min shortest took)))))))))))))
