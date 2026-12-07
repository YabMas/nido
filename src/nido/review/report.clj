(ns nido.review.report
  "The review report: a single immutable value that is BOTH the defined report
   shape and the per-round ledger. Built by folding the engine's typed events
   (apply-event). Pure — the report is kept as its loop stream's records, never as a file."
  (:require
   [clojure.string :as str]
   [nido.coordinator.report :as creport]
   [nido.review.retreat :as retreat]))

(def schema-version 1)

(defn ^{:malli/schema [:=> [:cat :map] :ReviewReport]}
  init
  "The empty report a run folds its events into.

   `:context` on the target says what this run could reach — the ledger, the
   cache, a design record, a stance. A review outside a nido session runs
   without any of them and reports exactly as a complete one does, so a thin run
   and a full one were indistinguishable from their reports and only the second
   was worth trusting.

   `:machinery` is the counterpart of `:target`: the target pins the code under
   review, this pins the code that did the reviewing. Beside rather than inside,
   because a run over nido's own repo would otherwise read as one fact where
   there are two. Not `:reviewer` — that word is already the process that judges
   a range, codex or claude, and `:reviewer-unavailable` is a status about it. Supplied by the caller — see
   `nido.review.provenance/loaded-from` — because this namespace is pure and
   answering it means reading the classpath and asking jj.

   `:launch`, when given, is what started the run and with which arguments — `{:caller ...}` plus
   the options it was given, :max-iters among them. Two runs over one record minutes apart read
   the same from everything else here, and which of them was a person, a driver tick or a retry,
   and whether either was capped, is what tells a duplicate from a re-run somebody wanted.

   `:host`, when given, is the process running the loop — `nido.review.provenance/host`. A run
   that dies leaves this report saying `running`, and the code that later settles it is another
   process; this is what lets that one say which process it is pronouncing dead."
  [{:keys [run-id cwd base started-at context machinery launch host]}]
  (cond->
   {:schema     schema-version
    :run-id     run-id
    :status     "running"
    :target     (cond-> {:cwd cwd :base base :base-rev nil :files []}
                  context (assoc :context context))
    :machinery  machinery
    :started-at started-at
    :ended-at   nil
    :rounds     []
    :summary    nil
    ;; Filled by `finalize` from the terminal ctx; nil while the run is going and
    ;; nil at the end of one whose status is the whole story. See `stopped-on`.
    :reason     nil}
    launch (assoc :launch launch)
    host   (assoc :host host)))

(defn ^{:malli/schema [:=> [:cat :ReviewReport :Path [:maybe :map]] :ReviewReport]}
  with-judged-tree
  "`report` naming the tree a record run's judges read: `:code-cwd`, the directory — often one
   produced for the run and removed after it, so it identifies nothing once the run is over — and
   `:tree`, the revision it holds as `nido.coordinator.report/JudgedTree` names it, which outlives
   the directory. `:cwd` stays the worktree whose ledger the run reads and amends, which is not
   the tree judged whenever the change is in it."
  [report code-cwd tree]
  (cond-> (assoc-in report [:target :code-cwd] code-cwd)
    (seq tree) (assoc-in [:target :tree] tree)))

(defn ^{:malli/schema [:=> [:cat :ReviewReport [:maybe :map]] :ReviewReport]}
  with-working-copy
  "`report` carrying what a record run found of its judged tree's working copy as it started —
   `nido.review.tree/heal-stale!`'s answer, under `[:target :stale-working-copy]` — or unchanged
   when it was not stale. A stale copy left unhealed is why every round after it banks nothing, and
   the report is where the run's analysis reads that."
  [report healing]
  (cond-> report
    healing (assoc-in [:target :stale-working-copy] healing)))

(defn ^{:malli/schema [:=> [:cat :ReviewReport [:maybe :map]] :ReviewReport]}
  with-subject
  "`report` naming what a record run set out to judge, under `[:target :subject]` —
   `nido.review.record/subject-at-start`'s answer — or unchanged when the run had none to name.
   The rounds record which entry each judgement was of; this records what the run was pointed at
   and what stood beside it as it began, which is where a run that judged past a newer entry, or
   judged a baseline the standing design no longer cites, is read."
  [report subject]
  (cond-> report
    subject (assoc-in [:target :subject] subject)))

(defn- last-warden
  "The warden of the last round in `ctx` that ran one: the terminal round's own,
   else the newest in `:history`, or nil. A round the read-once hold carried on
   from is entered in the history with its warden, and the review-only round
   after it has none of its own."
  [ctx]
  (or (:warden ctx) (some :warden (rseq (vec (:history ctx))))))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]}
  ruled-not-dispatched
  "The terminal round's `fix` rulings that no fixer was launched for, each as
   `{:id :title :owner-layer :sweep :because}` — named by handle where the warden gave one.

   A run that ends on a judgement — an escalation's parked subjects, a stall, a give-up — ends
   before its repairs, and the next run re-reads and re-rules those findings from scratch. What it
   cannot re-derive is the order: which layer owns the repair and whether the fixer was to sweep
   the class. `:because` is where the warden scoped a sweep.

   Read off the launch record (`:carry :fixer-launches`), which every fixer launch enters with
   the ids it was handed, so a ruling a fixer was handed and declined is not one of these. The
   launches matched are the round the findings were ruled in: the terminal round's, or — for a
   run the loop stopped between rounds (`:stopped`), whose `:iter` is the round that never
   started — the last round in its history."
  [ctx]
  (let [hid      #(or (:handle %) (:id %))
        round    (if (:stopped ctx)
                   (:iter (last (:history ctx)))
                   (:iter ctx))
        launched (into #{} (comp cat (filter #(= round (:round %))) (mapcat :handed))
                       (vals (get-in ctx [:carry :fixer-launches])))]
    (into [] (comp (filter #(= :fix (:disposition %)))
                   (remove #(contains? launched (hid %)))
                   (map #(-> (select-keys % [:title :owner-layer :sweep :because])
                             (assoc :id (str (hid %)))))
                   (distinct))
          (:findings ctx))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  stopped-on
  "What the run stopped ON, read off its terminal ctx — as against `:status`,
   which is what it stopped AS. nil when the status says everything.

   `:unfixable` is what the loop gave up on, by the identity the pipeline tells
   findings apart with; `:parked` is every question still unanswered when it
   ended, oldest first, each with the round it was raised in. Both were on the
   ctx and reached nothing durable: the artifact for a run whose entire point
   was that it had something specific to hand over said `unfixable` and left the
   rest to be inferred from the last warden's prose.

   A park's identity is its handle, so it is the key of the carried map and is
   folded back into each entry — a list of anonymous questions is not a
   handover.

   `:drift` is the same failure caught earlier: the fix stage computes the
   revision the reviewers read and the one it found, refuses on the difference,
   and until this key existed neither number left the ctx. Which revision moved
   is the whole of what a reader can act on, and reconstructing it meant reading
   the stage source. A stale working copy has no second revision to name, so
   the record says `:stale?` instead, and `:recover` is the stage's sentence on
   what to do — present whenever a re-run alone is not the answer.

   `:standing` is the last warden's own list of what it knows is open and handed
   to nobody — no finding covers it, no fixer was launched at it, so nothing
   else in the run mentions it. The last round that RAN a warden, which is not
   the terminal round when the run ends on a review-only re-reading: that round
   has no warden, and its empty list would drop every item. The last
   warden's list rather than the union over the run, and that is the accurate
   reading: a standing item carries no id
   and no handle, so nothing in the loop can settle one and a union could only
   grow. Which is why the warden is asked for the whole list every round, and
   why a later round dropping an item is that warden's answer rather than a
   loss.

   Beside it, what the LAST run left standing that no warden of this one was
   shown — `nido.review.stages/prior-standing`, emptied by the first warden that
   answers it. A standing item is addressed to a person, so a quiet run is no
   answer to it.

   And `:design-undecided`, when the terminal round's design check could not decide —
   `nido.review.stages/design-undecided`.

   And `:off-yardstick`, when the design record names places in the code and
   the stack changes none of them — `nido.review.stages/off-yardstick`. That is
   the run's own finding about its yardstick rather than a warden's, and it is
   here because a verdict judged against such a record holds vacuously.

   Beside the warden's list, `:unplaced`: what the last run left owed that the
   terminal round could place on no layer of this stack — see
   `nido.review.stages/placed-on`. The loop's own entries rather than a
   warden's, because no warden is shown those rows, and a run that ends on a
   quiet round has no warden at all; they are still counted open, and without
   them here a row counted open would be named nowhere a person reads.

   `:inherited` is what the LAST run left owed that this one never answered —
   the rows of `:owed`, the remainder the engine stamped on the terminal ctx,
   that are marked inherited. They are why a run whose every round was quiet
   ends `unresolved`, and no round of this report mentions them.

   `:unavailable` is why no reviewer could be run, as the reviewer said it —
   `nido.review.launch/run-reviewer!`'s :unavailable `{:signal :message :retry-at}`. The
   status names the condition; this is the remedy and the hour to come back,
   whose only other copies are the `:review` entry and a log in the run dir.

   `:usage-limit` is the account limit that refused an agent the run needed, on the run that ended
   `usage-limited` — `nido.review.stages/usage-limited`'s map, whose `:resets-at` is when a re-run
   can next be answered.

   `:unrecorded` is what a record run that ended `unrecorded` would otherwise have ended as, and
   the ledger it could not write to: the decision it reached is in this report and nowhere else.
   `:unposed` is what a design run that ended `unposed` would have asked — the questions and the
   design summary no design judge could pose for a person (`nido.review.record/pose-the-rest`).

   `:owed-reading` is what a run that ended :owed-second-reading still owed a second reading of —
   the whole of what it stopped on, since it stopped holding no finding. And
   `:ruled-not-dispatched` is the last warden's `fix` rulings no fixer was launched for, with the
   sweep each was ordered with — see `ruled-not-dispatched`.

   `:outgrew` is the fork-point reading a design run that ended `worktree-outgrew` would read
   if started now — `nido.review.tree/reading`'s `{:rev :overlay :ahead}`, `:ahead` counting the
   paths outside the spec dirs that differ from the fork point.

   `:stopped` is the loop's own sentence on a run it stopped between rounds — a wall clock that
   ran out or left less than a round, or a review claim that lapsed — which no round's phase
   records, since no round was running.

   `:judge-reason` is a record run's last judgement's own reason — a proceed's included, which no
   status names — so the report says why the run ended where it did without opening the answer
   file of its last round."
  [ctx]
  (let [parks    (get-in ctx [:carry :parks])
        standing (into [] (distinct) (concat (:standing (last-warden ctx))
                                             (get-in ctx [:carry :inherited-standing])
                                             (:unplaced ctx)
                                             (some-> (:off-yardstick ctx) vector)
                                             (some-> (:design-undecided ctx) vector)))
        inherited (into [] (comp (filter :inherited)
                                 (map #(select-keys % [:id :title :where :disposition :layer])))
                        (:owed ctx))]
    (not-empty
     (cond-> {}
       (:stopped ctx)
       (assoc :stopped (:stopped ctx))

       (:unavailable ctx)
       (assoc :unavailable (:unavailable ctx))

       (:usage-limit ctx)
       (assoc :usage-limit (:usage-limit ctx))

       (:unrecorded ctx)
       (assoc :unrecorded (:unrecorded ctx))

       (:unposed ctx)
       (assoc :unposed (:unposed ctx))

       (:outgrew ctx)
       (assoc :outgrew (:outgrew ctx))

       (not (str/blank? (str (get-in ctx [:record :reason]))))
       (assoc :judge-reason (str (get-in ctx [:record :reason])))

       (:owed-reading ctx)
       (assoc :owed-reading (:owed-reading ctx))

       (seq (ruled-not-dispatched ctx))
       (assoc :ruled-not-dispatched (ruled-not-dispatched ctx))

       (seq (:unfixable ctx))
       (assoc :unfixable (vec (:unfixable ctx)))

       (:drift ctx)
       (assoc :drift (:drift ctx))

       (seq standing)
       (assoc :standing standing)

       (seq inherited)
       (assoc :inherited inherited)

       (seq parks)
       (assoc :parked (->> parks
                           (map (fn [[handle p]] (assoc p :handle (str handle))))
                           (sort-by (juxt #(or (:since %) 0) :handle))
                           vec))))))

(defn ^{:malli/schema [:=> [:cat :ReviewReport] [:sequential :map]]}
  applied-reshapes
  "Every recut this run actually carried out, in round order, each carrying the
   round it happened in.

   Read off the folded report rather than off the terminal ctx, because a ctx is
   rebuilt every round: a run that folded two layers in round 2 and ended in
   round 5 holds nothing about the fold by the time it stops. The report is the
   only value that remembers the whole run.

   Applied ones alone. A reshape the stage refused becomes a park and travels
   with the other open findings, so what is missing everywhere outside
   the loop's report is the one that succeeded — the loop rewriting the branch under
   the person who asked it to review one."
  [report]
  (into []
        (comp (mapcat (fn [r] (map (fn [ph] [(:round r) ph]) (:phases r))))
              (filter (fn [[_ ph]] (= "reshape" (:phase ph))))
              (mapcat (fn [[round ph]]
                        (->> (:reshapes ph)
                             (filter :applied?)
                             (map #(assoc % :round round))))))
        (:rounds report)))

;; ---- round/phase helpers -------------------------------------------------

(defn- round-status
  "Derive a closed round's status from its phases. Order matters."
  [round]
  (let [phases (:phases round)
        ph     (fn [n] (last (filter #(= n (:phase %)) phases)))
        review (ph "review") warden (ph "warden") fix (ph "fix") reshape (ph "reshape")
        judge  (ph "judge")  amend  (ph "amend")
        ;; Rows a reviewer actually opened. A skipped row is a converged layer
        ;; deliberately not re-read, which says nothing about whether the rest
        ;; of the round had anything in it.
        read-rows (remove #(= "skipped" (:status %)) (:layers review))
        nothing?  (and (seq read-rows)
                       (every? #(= "nothing-to-review" (:status %)) read-rows))]
    (cond
      (some #(= "error" (:status %)) phases)                       "failed"
      ;; Before "clean", which a judge phase with no findings otherwise falls
      ;; into: an outcome with no verdict is a round nothing judged — `standing`
      ;; refused the premise before a judge launched, or the judge left no usable
      ;; answer — and its findings are empty because nobody looked.
      (and judge (:outcome judge) (nil? (:verdict judge)))         "unjudged"
      ;; Before "clean" and "read-once" too: a judgement the ledger refused banked nothing, so the
      ;; round is not the one its verdict would make it.
      (and judge (:append-refused judge))                          "judge-refused"
      ;; A record round, whose two stages tell the same story the review's three
      ;; do: nothing left to say, something given up, or another round earned.
      ;; A design round is clean only when it proceeds: one that asked a person, or found a check
      ;; it could not derive, hands an amender no findings and is not clean for it.
      ;; Before "clean" for the reason the diff review's read-once row is: a round that held only on
      ;; a first reading settled nothing, and called clean it reads as the round that ended the run.
      (and judge (= "ok" (:status judge)) (empty? (:findings judge))
           (or (seq (:read-once judge)) (:amendment-read-once judge))) "read-once"
      (and judge (= "ok" (:status judge)) (empty? (:findings judge))
           (contains? #{nil "proceed"} (:recommend judge)))        "clean"
      (and amend (= "failed" (:status amend)))                     "amend-failed"
      (and amend (:unappended amend))                              "amend-refused"
      ;; The headline's weakenings, and only those: a retreat a finding ordered, one the amender
      ;; declared or one that relocated is counted beside them, never as one, and a round of
      ;; only those reads as the round that continued.
      (and amend (seq (retreat/unasked (:retreats amend))))        "weakened"
      (and judge amend)                                            "continued"
      judge                                                        "ended"

      ;; Before both readings below, which are the ones a round with no findings
      ;; and no warden otherwise falls into. This round has neither because it
      ;; never fanned out: the stack was holding conflict markers when it was
      ;; asked, so nothing was reviewed and "clean" would be the report asserting
      ;; a clean bill nobody issued.
      (seq (:conflicted review))                                   "stack-conflicted"
      ;; The same shape again: refused before fan-out, because a layer named a
      ;; stratum the design does not declare.
      (seq (:stratum-undeclared review))                           "stratum-undeclared"
      ;; The same shape: a park that stood too long ended the run before the
      ;; round read a line, and it is not a round that found nothing.
      (seq (:parks-stood review))                                  "unfixable"

      ;; Before "clean", because the two are indistinguishable by findings
      ;; alone — both have none — and only this one had no reviewer read a line.
      (and review (= "ok" (:status review)) (nil? warden) nothing?) "nothing-to-review"

      ;; Before "clean" for the same reason and the other direction: a round
      ;; that read a patch nothing had read quiet before found nothing AND
      ;; settled nothing, because convergence is earned by two such readings.
      ;; Called clean, it is a round that went back for a second reading
      ;; reported as the round that ended the run.
      (and review (= "ok" (:status review)) (nil? warden)
           (seq (:read-once review)))                              "read-once"
      (and review (= "ok" (:status review))
           (empty? (:findings review)) (nil? warden))              "clean"

      ;; Before both of the warden's own decisions, because the stage can end
      ;; the run over the warden's head: a park that has stood long enough stops
      ;; it whatever the warden returned. Read from the decision alone, the
      ;; round that ended a run printed `escalated` while the run printed
      ;; `unfixable`, and the two words came out of the same phase.
      (seq (:unfixable warden))                                    "unfixable"
      ;; The same overruling one stage on: the warden's round ruled, and the
      ;; park it carries would stop the next round, so the run ends before the
      ;; repairs that round would not read.
      (seq (:unfixable reshape))                                   "unfixable"
      (= "escalate" (:decision warden))                            "escalated"

      ;; Before "continued", which is what a round holding a landed fix reads as
      ;; and what this one used to be called. A round that stopped on a conflict
      ;; it could not roll back continued nothing: the stack is holding markers,
      ;; and the fixers above the conflict were never launched.
      (seq (:conflicted fix))                                      "fix-conflicted"
      (and fix (seq (:fixes fix)))                                "continued"
      ;; A round whose fixers all answered instead of repairing, under a warden
      ;; that sent the run on: it landed nothing, and the run did not end here.
      (and fix (seq (:declined fix)) (= "continue" (:decision warden))) "declined"

      ;; Before "stopped", which is what the warden said and not what became of
      ;; it: a stop over a layer on its first reading ends the round and sends
      ;; the run back for the second. The run did not stop here, and this is the
      ;; only phase that holds both halves of why.
      (seq (:read-once warden))                                    "read-once"
      (= "stop" (:decision warden))                                "stopped"
      :else                                                       "ended")))

(defn- close-current-round
  "Close the last round if still running. ended-at is the last phase's ended-at
   (when the round actually finished) and falls back to `at` (the closing
   event's time) for a round with no completed phase."
  [report at]
  (let [idx (dec (count (:rounds report)))]
    (if (and (>= idx 0) (= "running" (get-in report [:rounds idx :status])))
      (let [round (get-in report [:rounds idx])
            end   (or (some-> (last (:phases round)) :ended-at) at)]
        (-> report
            (assoc-in [:rounds idx :status] (round-status round))
            (assoc-in [:rounds idx :ended-at] end)))
      report)))

(defn- open-round
  [report iter at]
  (if (some #(= iter (:round %)) (:rounds report))
    report
    (-> (close-current-round report at)
        (update :rounds conj {:round iter :status "running"
                              :started-at at :ended-at nil :phases []}))))

(defn- append-phase
  [report ph]
  (let [idx (dec (count (:rounds report)))]
    (update-in report [:rounds idx :phases] conj ph)))

(defn- update-current-phase
  [report phase-name f]
  (let [ridx   (dec (count (:rounds report)))
        phases (get-in report [:rounds ridx :phases])
        pidx   (last (keep-indexed (fn [i ph] (when (= phase-name (:phase ph)) i)) phases))]
    (if pidx (update-in report [:rounds ridx :phases pidx] f) report)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  in-stack-order
  "Rows as the stack has them: layers bottom→top by :index, the composition pass
   last.

   Ordering belongs here rather than in the renderer because the report is the
   durable artifact — a renderer that sorted would leave every other reader of
   the file holding an order nobody chose. And the order nobody chose is what
   was there: rows arrived split into reviewed-then-skipped simply because
   `to-review` returns two vectors, so a layer appeared to leave the stack in
   the round it converged.

   `sort-by` is stable, so rows with no :index keep the order they came in —
   which is what a report written before :index existed relies on, and what
   keeps an unnumbered orphan next to its neighbours instead of at the front."
  [rows]
  (vec (sort-by (juxt #(if (:stack? %) 1 0) #(or (:index %) 0)) rows)))

(defn- row
  "A display row for `target`: its identity, its kind, its place in the stack,
   the change it sits on and the patch it is identified by, plus whatever this
   particular row reports.

   :index is OMITTED rather than nil when the target has none — the composition
   pass, and anything from a stack too short to have layers — so an unnumbered
   row is exactly the map it was before numbering existed. :change, :patch-hash
   and :range-hash are omitted the same way, so a target the cache cannot key
   says nothing rather than nil.

   :change is the layer's jj change id, which is what `layers/conflicted`
   reports a conflicted stack under. It is the only join between the two, and
   without it a fix-conflicted report names twelve-character ids and holds
   nothing that maps them to layers — so the ids can be resolved only against a
   branch the reader has not opened. The composition row has none, being no
   layer.

   :patch-hash is on every row that has one, REVIEWED as much as skipped. A
   skipped row needs it to justify the skip; a reviewed row needs it to explain
   why there was no skip, and that is the direction that costs agents — the
   report could prove a hit and said nothing about a miss. With it on both, `why
   didn't this skip?` is a comparison of two numbers across rounds, rather than
   an excavation of review-cache.edn, which lives outside the run and is
   overwritten by the next run on the same branch.

   :range-hash is the composition row's only other component: its :patch-hash is
   not a patch hash at all but a key derived from the range's patch and the cut
   (see stages/composition-key), and every layer's half of that cut is now the
   :patch-hash of its own row. Carrying the range's makes the derived key
   re-derivable from the report — so a composition that failed to skip names the
   component that moved instead of leaving a reader to infer it. Not carrying it
   is why a key that missed on every rebase survived fourteen review runs."
  [target extra]
  (let [change (get-in target [:layer :change])]
    (merge (cond-> {:label  (:label target)
                    :stack? (boolean (:stack? target))}
             (:index target)      (assoc :index (:index target))
             (contains? target :brief?) (assoc :brief? (:brief? target))
             change               (assoc :change change)
             (:patch-hash target) (assoc :patch-hash (:patch-hash target))
             (:range-hash target) (assoc :range-hash (:range-hash target)))
           extra)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  review-layers
  "One entry per review target this round: what it found, that its reviewer
   failed, or that it was not looked at because its patch had already converged.
   This is what makes the round legible per layer instead of as one number.

   A reporter that contributed findings but is no layer of the stack — the
   mechanical design reviewer — gets a row too. It is not in `:reviews`,
   because it reviews the worktree rather than a range and has neither a brief
   nor a manifest to put in the warden's table of contents. Without a row here
   its findings would still be listed while every counted row read zero, which
   is the one way a summary can be worse than no summary."
  [ctx]
  (let [counts   (frequencies (keep :from-layer (:findings ctx)))
        reviewed (into #{} (map (comp :label :target)) (:reviews ctx))
        skipped  (into #{} (map :label) (:skipped ctx))
        ;; Which rows the round left at ONE reading of their patch. A layer
        ;; that reported nothing and one that has been read quiet twice both
        ;; row as `reviewed · 0 findings`, and only the second is a layer this
        ;; run is done with — establishing that from a report took a reader
        ;; through three rounds of reviewer prompts and the workstream cache.
        read-once (set (:read-once ctx))
        accounted (-> reviewed (into skipped) (into (map :label) (:failed ctx)))]
    (in-stack-order
     (-> (mapv (fn [{:keys [target] :as r}]
                 ;; A target whose diff was empty is rowed as what it was, not
                 ;; as a review that found nothing: "reviewed · 0" is the same
                 ;; two words a genuinely clean layer earns, and the reader who
                 ;; most needs them apart is the one asking why a run was free.
                 (if (= :nothing-to-review (:status r))
                   (row target {:status "nothing-to-review"})
                   ;; Who judged it. A row naming nobody reads as codex, and
                   ;; on a project configured for claude that reading is wrong.
                   (row target (cond-> {:status   "reviewed"
                                        :findings (get counts (:label target) 0)}
                                 (:judged-by r) (assoc :judged-by (:judged-by r))
                                 (contains? read-once (:label target))
                                 (assoc :read-once true)))))
               (:reviews ctx))
         ;; On top of the patch every row carries, a skipped row says WHEN the
         ;; convergence it is standing on was recorded — a timestamp, and often
         ;; from a run hours before this one, since the cache outlives any single
         ;; run. Without it the report asserts a layer needed no review and
         ;; offers nothing to check that against, and a wrongly cached
         ;; convergence is precisely the failure that hides a finding for as long
         ;; as the layer sits unchanged.
         ;; A layer skipped because its park answers it is not converged: it is
         ;; still owed, and `:park-held` is what keeps the row from saying
         ;; otherwise. See `stages/answered-by-park`.
         (into (mapv (fn [t] (row t (cond-> {:status "skipped"}
                                      (:converged-at t) (assoc :converged-at (:converged-at t))
                                      (:park-held t)    (assoc :park-held true))))
                     (:skipped ctx)))
         ;; A round that aborted names the targets it lost a reviewer on, and
         ;; they are rowed as the fan-out already moved them.
         (into (mapv #(row % (cond-> {:status "error"}
                               (:last-line %) (assoc :last-line (:last-line %))))
                     (:failed ctx)))
         (into (for [[label n] counts
                     :when (and label (not (contains? accounted label)))]
                 (row {:label label} {:status "reported" :findings n})))))))

(def ^:private ruling-keys
  "What one per-finding ruling keeps in the report.

   :handle and :same-as are the run's cross-round identity — what `no-progress?`,
   `unfixable` and the answered cache all key on. Without them a reader can see
   the same defect ruled on in four rounds and has nothing saying the loop knew
   it was one defect.

   :sweep is whether the warden read this finding as one instance of a class and
   ordered the fixer to audit for siblings. It is the difference between a round
   that repaired a line and a round that repaired a shape, so it is what the
   round after it has to be read against — a sibling reported next round is the
   sweep's scope being wrong, and an instance reported next round is the sweep
   not having happened.

   :class-of is the handle of the finding the warden named this one a sibling
   of — the class a sweep's scope is read against. Without it, which findings
   the warden counted as one class is recoverable only from its prompt.

   :duplicate-of is the finding a `duplicate` close repeats. The close holds its
   layer open for as long as that finding is owed, so whether the layer should
   have converged is answered by the target's ruling, and this is how a reader
   gets from one to the other.

   :introduced-by-round is the round whose repair the warden says created this
   defect. A settled count read off a rebuilt report needs it to tell defects the
   branch arrived with from ones the loop made — see
   `verdict/settled-the-loop-made`."
  [:id :handle :same-as :owner-layer :disposition :authority :of :duplicate-of
   :because :sweep :class-of :introduced-by-round])

(defn- rulings
  "One entry per finding the warden's decision was applied to, projected to
   `ruling-keys`.

   Read off the RULED findings rather than off the parsed decision, because the
   parsed decision is only the INPUT to a ruling: `stages/apply-rulings` is what
   assigns the handle, and what rules a finding the warden passed over as :fix
   with a `:because` saying nobody ruled on it. Both are decisions this phase is
   the record of, and neither is on the answer the warden returned.

   A finding carries a disposition only once that merge has run, so a warden
   that could not answer — rate-limited, unparseable — reports no rulings here
   rather than a list of bare ids."
  [findings]
  (into [] (comp (filter :disposition) (map #(select-keys % ruling-keys))) findings))

(def ^:private fix-account-keys
  "Every key `fix-account` writes, so a re-fold replaces the account rather than
   layering a later one over rows an earlier one held — a `:stranded` row the
   next step landed must leave the phase when it lands."
  [:fixes :fixed-count :partial-landed :declined :launch-failed :rolled-back :stranded
   :conflicted :unattempted :fixing])

(defn- fix-account
  "The fix phase's account of its round, off a ctx the fix stage built.

   Folded twice over one phase: on every `:fix-progress` the stage emits while
   it runs, and once more when it finishes. The first is what an orphan keeps —
   a run killed on its fourth fixer still names the three repairs that landed
   and the layers it never reached — and the second replaces it whole."
  [ph ctx]
  (let [h (last (filter #(= (:iter ctx) (:iter %)) (:history ctx)))]
    (cond-> (assoc (apply dissoc ph fix-account-keys)
                   :fixes (vec (:fixes h)) :fixed-count (:fixed-count h))
      (pos? (long (or (:partial-landed h) 0))) (assoc :partial-landed (:partial-landed h))
      (seq (:declined ctx))    (assoc :declined (vec (:declined ctx)))
      (seq (:launch-failed ctx)) (assoc :launch-failed (vec (:launch-failed ctx)))
      (seq (:rolled-back ctx)) (assoc :rolled-back (vec (:rolled-back ctx)))
      (seq (:stranded ctx))    (assoc :stranded (vec (:stranded ctx)))
      (seq (:conflicted ctx))  (assoc :conflicted (vec (:conflicted ctx)))
      (seq (:unattempted ctx)) (assoc :unattempted (vec (:unattempted ctx))))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:sequential :map]] [:maybe [:sequential :map]]] [:vector :map]]}
  per-refutation
  "A judge phase's finding `rows`, one per refutation the judgement made: a row standing for a
   broken check — it has a :status, which only a check row does — becomes one row for each of its
   own filings among the judgement's `findings`, carrying the check, its status and note, and that
   finding's claim, cites and evidence. A row with nothing filed under it, and every other row,
   stays as it is.

   A row's own filings are those under its check on the same side of the person's question that
   it names: the person's half is one row and owns every filing on its side; on the derivable side
   a row naming claims (:claim-ids) owns the filings of those claims, and a row naming none owns
   one claimless filing, the first not yet taken whose evidence is the row's. The design round
   hands the derivable half on as one row per claim and one per claimless filing, so a row
   expanded into every filing of its check would report n filings as n² rows."
  [rows findings]
  (let [indexed (map-indexed vector findings)
        claim   #(not-empty (str (:claim-id %)))
        own     (fn [row taken]
                  (let [side (filter (fn [[_ f]]
                                       (and (= (:check row) (:check f))
                                            (= (boolean (:for-person row)) (boolean (:for-person f)))))
                                     indexed)
                        ids  (set (keep (comp not-empty str) (:claim-ids row)))]
                    (cond
                      (:for-person row) side
                      (seq ids)         (filter (fn [[_ f]] (contains? ids (claim f))) side)
                      :else             (take 1 (filter (fn [[i f]]
                                                          (and (nil? (claim f)) (not (taken i))
                                                               (= (vec (distinct (:evidence f)))
                                                                  (vec (:evidence row)))))
                                                        side)))))]
    (first
     (reduce (fn [[out taken] row]
               (let [filed (when (and (:check row) (:status row)) (own row taken))]
                 (if (seq filed)
                   [(into out (for [[_ f] filed]
                                (-> (dissoc row :evidence)
                                    (merge (select-keys f [:claim-id :claim :cites :evidence]))
                                    (assoc :claim-ids (into [] (keep (comp not-empty str)) [(:claim-id f)])))))
                    (into taken (map first) filed)]
                   [(conj out row) taken])))
             [[] #{}]
             rows))))

(defn- claim-rows
  "A design judge phase's finding `rows` with each that is a claim refutation — it names no check,
   so carries no :status or :note of one — given status \"refuted\" and its claim as the note, so a
   reader scanning the rows by status and note does not read a refutation as an empty row."
  [rows]
  (mapv (fn [row]
          (cond-> row
            (and (nil? (:check row)) (nil? (:status row)))
            (assoc :status "refuted" :note (:claim row))))
        rows))

(defn- made
  "Every finding `decision` holds, marked by whose it was: \"advisory\" when the decision proceeds —
   or would, but for being a first reading — so nothing was handed on and the finding is what the
   proceed waived; \"for-person\" when it is the person's to answer; \"derivable\" when it is an
   amender's to repair. The phase's :findings hold only what the round handed on, which on an :ask
   is the derivable part and on a proceed is nothing, so this is the one place a report shows what
   a round asked over or waived. :judge-marked false is kept where the judge's no to the person
   overrode what the question would have taken (`nido.review.record/person-marked`)."
  [decision]
  (let [advisory? (creport/proceeds? (dissoc decision :read-once :amendment-read-once))]
    (mapv (fn [f]
            (assoc (select-keys f [:check :claim-id :claim :cites :evidence :judge-marked])
                   :as (cond advisory?        "advisory"
                             (:for-person f) "for-person"
                             :else           "derivable")))
          (:findings decision))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :map]]}
  answered-rows
  "A reviewer's answers to inherited rows, `{id {:by :round :evidence}}`, as rows sorted by id."
  [answers]
  (vec (for [[id a] (sort-by key answers)]
         (cond-> {:id (str id) :evidence (str (:evidence a))}
           (:by a)    (assoc :by (str (:by a)))
           (:round a) (assoc :round (:round a))))))

(defn- finish-phase
  [ph phase ctx at]
  (let [ph (assoc ph :status "ok" :ended-at at)]
    (case phase
      ;; A record loop's two stages. What each keeps is what a reader of the
      ;; finished report has to be able to reconstruct: what the judge decided
      ;; and against what, and what the amendment cost.
      ;; :outcome as well as :verdict, and they are not alternatives to each
      ;; other: a verdict is what the judge decided, an outcome is why there is
      ;; no verdict. A phase that kept only the first renders a codex failure
      ;; exactly like a clean round.
      ;; :settled is what the judge was NOT asked to check, each with the judgement
      ;; that settled it — its entry, and the workstream whose ledger holds it, since a
      ;; fork's or a merge's confirmations are on another ledger — the one account of a
      ;; skip a reader can check against the ledger, rather than a quiet round that
      ;; looked at less.
      ;; :claims is how many subjects the judge WAS asked about — not :derived, its derivations — :unruled which of them it left
      ;; without a ruling, :incomplete-clauses per subject the clauses that left it so, and
      ;; :unchecked-over-held which it held clause by clause and called unreadable for a tool
      ;; failure — the round's out.json is the only other place either can be read —
      ;; :relation-unruled which baseline ids it gave no relation ruling, :read-once which it confirmed on a first reading and
      ;; :amendment-read-once whether it was the first reading of a record the run amended — why a
      ;; clean round did not end the run — and :unbanked why what it confirmed cannot settle, when it
      ;; confirmed something that cannot — a round whose confirmations bank looks exactly like one
      ;; whose confirmations are lost, unless the report says which. :identity-unreadable is why the
      ;; tree had no identity, when that is the reason: jj's exit and stderr, or the stale working
      ;; copy nobody could heal.
      ;; :code-identity-before/-after and :moved-paths are what a round whose tree moved under its
      ;; judge saw move — the paths absent when either listing could not be compared — so a person
      ;; editing the live worktree can be told from an agent the loop launched. In place of
      ;; -after, :identity-after-unreadable is why no tree could be read as the judge returned, and
      ;; beside -after :identity-after-incomparable says the return was read the other way — from a
      ;; stale copy's files, or from jj — so neither reads as a move.
      ;; :detail and :answer are what an outcome carries in place of a review, and
      ;; the ledger holds neither: :detail says why there is no verdict, :answer is
      ;; a judgment that was made and refused (`:code-moved`, or an :unusable-answer
      ;; whose :refused names the rule it broke), findings and all.
      ;; The report is the only place either can be read, so a fold that drops
      ;; them loses them.
      ;; A design decision carries no :verdict; what it decided is :recommend, with :asks for a
      ;; person and each derived check's status under :derived — held and underivable included,
      ;; which :findings never holds — so a proceed over four held checks is not read as a round
      ;; that answered nothing. :findings-made is how many findings the decision itself holds, since
      ;; :findings carries only what the round handed on, and a broken check no finding was filed
      ;; under as one row. :made is every finding the decision holds, each marked
      ;; advisory, for-person or derivable (`made`) — :findings is only what the round handed on — and
      ;; :asked the round's findings it held for the person rather than handing on, as the stage
      ;; carried them (`:asked-findings`). :reads-again is why the next round runs on nothing amended:
      ;; what this one read once (`nido.review.record/second-reading`), the record and its ids.
      ;; :confirmed is what the round kept of the judge's confirmations, and :owed each claim it held
      ;; sound but not yet met at this tree — without it a round that read every claim owed reads
      ;; like one that read none. :overturns is each earlier run's finding this judgement reversed,
      ;; :restated? when what it found against has been reworded since, :answered? when only its
      ;; intent or a person's answer has moved.
      ;; :rejudged is why round 1 asked a judge again over a judgement of the same record already on
      ;; the ledger (`nido.review.record/why-judged-again`), naming that entry and what it recommended.
      ;; :judged-by is who answered — a stand-in's judgement is not the configured reviewer's,
      ;; on a phase or on the ledger — and :code-identity the tree its confirmations are keyed on.
      ;; :carried-from is the review whose verdict a round restated with no judge launched.
      ;; :refuted-running is how many readings in a row have refuted each subject of the judged record
      ;; whose newest reading refuted it, over that record's own lineage and counted AFTER this
      ;; round's judgement — a subject the round confirmed is absent: a claim refuted every round by a
      ;; different counterexample is one no rewording is settling, and nothing else in a round says so.
      ;; :overrides-settled is each subject the judge was shown as settled and found against anyway —
      ;; a confirmation settlement was shielding, caught. :splits and :unpaired are where it disagreed
      ;; with the reading before it at the same tree, which is otherwise only the later ruling;
      ;; :unpaired-recommend is where it recommended otherwise than an :ask that reading made, and
      ;; :paired-ask where it asked too, in other words, so its :asks holds both questions — or, :agreed,
      ;; only its own, where both asked about the same claims under the same checks.
      ;; :carried-questions is each open question of the standing ask the judge neither kept nor
      ;; settled, carried into :asks anyway; :widens each question it added to that ask.
      ;; :paired-with is each single confirmation or :owed ruling on the ledger this round's reading completed,
      ;; and :contradicts-read-once each it denied — the entry and (paired) the run, since the first
      ;; reading is often another run's and a 1-round run that stopped is otherwise unexplained.
      ;; :contradicts-held-clause is each clause this run had held, in the same words, that this
      ;; judgement ruled false — the earlier holding withdrawn where the subject's id shows nothing.
      ;; :knock-ons is each id asked again only because an amendment moved what sits around it — the
      ;; confirmation of the same words at the same tree it was asked past, and the sibling claims and
      ;; element entries that moved (`nido.review.settled/knock-ons`) — so its refutation reads as the
      ;; amendment's knock-on rather than a judge disagreeing with that confirmation.
      ;; :continues is every earlier run whose judgements round 1 read — paired with, inherited a
      ;; refutation count from — with the status each ended in, so a run that picked up where an
      ;; interrupted one died says so instead of leaving the join to the ledger's :run-id stamps.
      ;; :by-hand is what round 1's record gave up and widened against the entry it supersedes, when
      ;; none of those runs wrote it (`nido.review.record/by-hand`) — never this run's retreats.
      ;; :relation-rulings is the per-id relation-honest ruling :breaks was held to, round by round —
      ;; a reversal between rounds is otherwise readable only in the raw decision output — and
      ;; beside it the judge's inconsistencies the round recorded rather than enforced
      ;; (:relation-reversals, :relation-contradicted, :relation-misread). :self-contradicted is each
      ;; id the judge both confirmed and found against, asked again; :judge-recommended is a :recut
      ;; nido read as the :amend its checks support.
      ;; :judged-seq is the entry the judge read and :appended-seq the entry its judgement became —
      ;; absent when the round appended none — so a round is joined to the ledger by number rather
      ;; than by filtering the ledger on :run-id and counting. :reused-seq is instead the entry an
      ;; earlier run appended that this round took as its judgement, launching no judge: everything
      ;; else on the phase is that entry's, not this run's. :append-refused is what the ledger said
      ;; when it would not take the judgement (`nido.review.record/refusal`) — a judged round with
      ;; neither seq and no refusal was never offered to a ledger.
      ;; A broken check is one row per finding it owns — see `per-refutation`.
      ;; :veto is what the stall check was handed for a round repeating the last one's findings
      ;; (`nido.review.record/record-round-veto`): per repeated identity whether it moved, the sites
      ;; both rounds share and the anchors taken out first, and which spent subjects made it yield.
      ;; A :no-progress round is otherwise one whose veto failed for a reason nobody can recompute.
      ;; :spent-awaiting is the spent subjects the judgement held only as a person's question, or
      ;; an :ask on the ledger still holds for one.
      ;; :disputes-ended is how this round ended each dispute the round before raised — re-reported,
      ;; unchecked or withdrawn (`nido.review.record/dispute-endings`): a withdrawal is otherwise only
      ;; a finding's absence, and an unchecked ruling hides that the judge agreed with the amender.
      ;; :status is "unjudged" when the round has an outcome and neither a verdict nor a
      ;; recommendation: no judgement was parsed, whether or not a judge was launched, and an "ok"
      ;; beside a codex failure reads as a round that judged.
      :judge  (cond-> (assoc ph :verdict (some-> (get-in ctx [:record :verdict]) name)
                                :outcome (some-> (get-in ctx [:record :outcome]) name)
                                :findings (per-refutation (:findings ctx) (get-in ctx [:record :findings])))
                (:judged-seq ctx)   (assoc :judged-seq (:judged-seq ctx))
                (:appended-seq ctx) (assoc :appended-seq (:appended-seq ctx))
                (:reused-seq ctx)   (assoc :reused-seq (:reused-seq ctx))
                (:append-refused ctx) (assoc :append-refused (:append-refused ctx) :status "refused")
                (get-in ctx [:record :recommend])
                (assoc :recommend (name (get-in ctx [:record :recommend]))
                       :findings (claim-rows (per-refutation (:findings ctx) (get-in ctx [:record :findings])))
                       :findings-made (count (get-in ctx [:record :findings])))
                (seq (get-in ctx [:record :findings]))
                (assoc :made (made (:record ctx)))
                (not (str/blank? (str (get-in ctx [:record :asks]))))
                (assoc :asks (get-in ctx [:record :asks]))
                (seq (get-in ctx [:record :checks]))
                (assoc :derived (mapv (fn [{:keys [check status held?]}]
                                        {:check  (some-> check name)
                                         :status (cond status        (name status)
                                                       (false? held?) "broken"
                                                       :else          "held")})
                                      (get-in ctx [:record :checks])))
                (seq (get-in ctx [:record :confirmed]))
                (assoc :confirmed (vec (get-in ctx [:record :confirmed])))
                (seq (get-in ctx [:record :owed]))
                (assoc :owed (vec (get-in ctx [:record :owed])))
                (seq (get-in ctx [:record :overturns]))
                (assoc :overturns (vec (get-in ctx [:record :overturns])))
                (:rejudged ctx) (assoc :rejudged (:rejudged ctx))
                (or (get-in ctx [:record :judged-by]) (get-in ctx [:record :answer :judged-by]))
                (assoc :judged-by (or (get-in ctx [:record :judged-by])
                                      (get-in ctx [:record :answer :judged-by])))
                (get-in ctx [:record :code-identity])
                (assoc :code-identity (get-in ctx [:record :code-identity]))
                (get-in ctx [:record :carried-from])
                (assoc :carried-from (get-in ctx [:record :carried-from]))
                (seq (:settled ctx))
                (assoc :settled (mapv (fn [[id {:keys [ws-id seq]}]] {:id id :by seq :ws-id ws-id})
                                      (sort-by key (:settled ctx))))
                (:claims ctx)                           (assoc :claims (:claims ctx))
                (seq (:asked-findings ctx))
                (assoc :asked (mapv #(select-keys % [:check :claim-id :claim-ids :claim :cites :evidence :note])
                                    (:asked-findings ctx)))
                (:owes-reading ctx)                     (assoc :reads-again (:owes-reading ctx))
                (seq (get-in ctx [:record :unruled]))   (assoc :unruled (get-in ctx [:record :unruled]))
                (seq (get-in ctx [:record :incomplete-clauses]))
                (assoc :incomplete-clauses (get-in ctx [:record :incomplete-clauses]))
                (seq (get-in ctx [:record :unchecked-over-held]))
                (assoc :unchecked-over-held (get-in ctx [:record :unchecked-over-held]))
                (seq (get-in ctx [:record :relation-unruled]))
                (assoc :relation-unruled (get-in ctx [:record :relation-unruled]))
                (seq (get-in ctx [:record :read-once])) (assoc :read-once (get-in ctx [:record :read-once]))
                (get-in ctx [:record :amendment-read-once]) (assoc :amendment-read-once true)
                (seq (get-in ctx [:record :overrides-settled]))
                (assoc :overrides-settled (get-in ctx [:record :overrides-settled]))
                (seq (get-in ctx [:record :splits]))   (assoc :splits (get-in ctx [:record :splits]))
                (seq (get-in ctx [:record :unpaired])) (assoc :unpaired (get-in ctx [:record :unpaired]))
                (get-in ctx [:record :unpaired-recommend])
                (assoc :unpaired-recommend (get-in ctx [:record :unpaired-recommend]))
                (get-in ctx [:record :paired-ask])
                (assoc :paired-ask (get-in ctx [:record :paired-ask]))
                (seq (get-in ctx [:record :carried-questions]))
                (assoc :carried-questions (get-in ctx [:record :carried-questions]))
                (seq (get-in ctx [:record :widens])) (assoc :widens (get-in ctx [:record :widens]))
                (seq (get-in ctx [:record :paired-with]))
                (assoc :paired-with (vec (get-in ctx [:record :paired-with])))
                (seq (get-in ctx [:record :contradicts-read-once]))
                (assoc :contradicts-read-once (vec (get-in ctx [:record :contradicts-read-once])))
                (seq (get-in ctx [:record :contradicts-held-clause]))
                (assoc :contradicts-held-clause (vec (get-in ctx [:record :contradicts-held-clause])))
                (seq (:continues ctx))                  (assoc :continues (vec (:continues ctx)))
                (:by-hand ctx)                          (assoc :by-hand (:by-hand ctx))
                (seq (:knock-ons ctx))                  (assoc :knock-ons (vec (:knock-ons ctx)))
                (seq (get-in ctx [:record :unchecked])) (assoc :unchecked (get-in ctx [:record :unchecked]))
                ;; A design round's ruling on each premise, with its reason: what a status of
                ;; :premise-unconfirmed, or a premise the landing names as out of the code's reach,
                ;; is explained by.
                (seq (get-in ctx [:record :premise-rulings]))
                (assoc :premise-rulings (get-in ctx [:record :premise-rulings]))
                (seq (get-in ctx [:record :relation-rulings]))
                (assoc :relation-rulings (get-in ctx [:record :relation-rulings]))
                (seq (get-in ctx [:record :relation-reversals]))
                (assoc :relation-reversals (get-in ctx [:record :relation-reversals]))
                (seq (get-in ctx [:record :relation-contradicted]))
                (assoc :relation-contradicted (get-in ctx [:record :relation-contradicted]))
                (seq (get-in ctx [:record :relation-misread]))
                (assoc :relation-misread (get-in ctx [:record :relation-misread]))
                (seq (get-in ctx [:record :self-contradicted]))
                (assoc :self-contradicted (get-in ctx [:record :self-contradicted]))
                (get-in ctx [:record :judge-recommended])
                (assoc :judge-recommended (name (get-in ctx [:record :judge-recommended])))
                (:unbanked ctx)                         (assoc :unbanked (:unbanked ctx))
                (:identity-unreadable ctx)              (assoc :identity-unreadable (:identity-unreadable ctx))
                (:tree-moved ctx)                       (merge (:tree-moved ctx))
                (seq (:refuted-running ctx))            (assoc :refuted-running (into (sorted-map) (:refuted-running ctx)))
                (:veto ctx)                             (assoc :veto (:veto ctx))
                (seq (:disputes-ended ctx))             (assoc :disputes-ended (vec (:disputes-ended ctx)))
                (seq (:spent-awaiting ctx))             (assoc :spent-awaiting (:spent-awaiting ctx))
                (and (get-in ctx [:record :outcome]) (get-in ctx [:record :detail]))
                (assoc :detail (get-in ctx [:record :detail]))
                (get-in ctx [:record :refused])
                (assoc :refused (name (get-in ctx [:record :refused])))
                (get-in ctx [:record :answer])
                (assoc :answer (get-in ctx [:record :answer]))
                (and (get-in ctx [:record :outcome]) (nil? (get-in ctx [:record :verdict]))
                     (nil? (get-in ctx [:record :recommend])))
                (assoc :status "unjudged"))
      ;; What the stage actually DID, not what its name suggests. An amend phase
      ;; that spent its round re-surveying and never reached an amendment must
      ;; not report itself as having amended anything.
      ;; :amend-error is why an amendment the ledger refused was not appended —
      ;; the judge phase's :detail, for this stage, and held nowhere else either.
      ;; :refusals is every refusal the amender was handed back to repair, so an
      ;; amendment appended on a re-ask does not read as one accepted first time.
      ;; :tree is what moved in the code tree while the amender ran, which of it
      ;; its own writes reached, and where its answer is — present whenever
      ;; anything moved, since a tree moved under an amender and an amender that
      ;; wrote look alike from every other field, and the tree itself will have
      ;; moved on by the time anyone reads this.
      ;; :unappended is the answer file holding an amendment the ledger refused
      ;; past every repair, and marks the phase refused rather than ok: that
      ;; amendment is a complete answer to the round, held nowhere else.
      ;; :stale is the subjects the amender put in question — made false by an accepted finding or
      ;; its repair, or holding a clause it added and could not verify — and :stale-because its
      ;; reason for each, put back to the next judge as its question and recorded nowhere else. :swept is what its sweep of each accepted finding
      ;; reported, by the finding's number: a sibling it passed over is visible only here.
      ;; :delta is the subjects the appended amendment added, changed and dropped, by id: what the
      ;; next judge is asked about again, which otherwise takes diffing two ledger entries.
      ;; :unswept is each id of :delta that :swept and :stale name nowhere — an edit the
      ;; amender's own report of what it touched left out.
      ;; :record-size is the characters of the record this round's amendment appended, and
      ;; :growth each prose field and subject grown past checking since the record as authored (`nido.review.retreat/growth`): read down the rounds, the arc of a record
      ;; growing, which no single amendment's retreats show.
      ;; :out-of-reach is each line the amender said only a record it may not write repairs, with
      ;; the line itself — what the run then stopped to ask the person. :asked-seq is the :ask
      ;; entry that question became on the ledger, :ask-refused what the ledger said instead.
      ;; :held-for-person is each claim an amendment was refused for changing what a person granted
      ;; or wrote (`nido.review.record/person-moves`), {:id :held :why}: the round asked over it
      ;; whatever the amender then wrote, and the refusal text alone does not say which claim.
      ;; :standing-ask is the amender saying the person's question still stands, with the asked
      ;; claim its repair bears on where it named one — kept apart from :out-of-reach, since it
      ;; leaves every line it repaired answered.
      ;; :widened-spent is each spent claim — one its amender was offered weakening, splitting or
      ;; withdrawal for — that the amendment states more broadly instead (`nido.review.retreat/
      ;; widened`): none of the three it was offered, no retreat, and reported nowhere else.
      ;; :resurvey-run is what a re-survey's nested baseline loop did — its rounds, the baselines
      ;; it appended, the readings and :spent of the subjects it was narrowed to, :unfixable and its
      ;; last :veto (`nido.review.record/resurvey-summary`): beside :resurveyed, its one status.
      ;; :launch is how the amender's agent ended — exit code, turns, transcript, and `:failed`
      ;; when it never completed (`nido.review.record/amender-launch`) — and marks the phase failed
      ;; when the round stopped on it: an amender that died and one that declined both leave no
      ;; answer file, and nothing else on the phase separates them.
      :amend  (cond-> (assoc ph :retreats (vec (:retreats ctx))
                                :disputes (vec (:disputes ctx))
                                :amended? (boolean (:amended? ctx))
                                :resurveyed (some-> (:resurveyed ctx) name))
                (:amend-error ctx) (assoc :amend-error (:amend-error ctx))
                (:resurvey-run ctx) (assoc :resurvey-run (:resurvey-run ctx))
                (seq (:amend-refusals ctx)) (assoc :refusals (vec (:amend-refusals ctx)))
                ;; Each answer handed back for naming a finding number no line carries.
                (seq (:amend-renumbered ctx)) (assoc :renumbered (vec (:amend-renumbered ctx)))
                (seq (:stale ctx)) (assoc :stale (vec (:stale ctx)))
                (seq (:stale-because ctx)) (assoc :stale-because (into (sorted-map) (:stale-because ctx)))
                (seq (:swept ctx)) (assoc :swept (vec (:swept ctx)))
                (:amend-delta ctx) (assoc :delta (:amend-delta ctx))
                (seq (:unswept ctx)) (assoc :unswept (vec (:unswept ctx)))
                (seq (:held-for-person ctx)) (assoc :held-for-person (vec (:held-for-person ctx)))
                (:record-size ctx) (assoc :record-size (:record-size ctx))
                (seq (:growth ctx)) (assoc :growth (vec (:growth ctx)))
                (seq (:out-of-reach ctx)) (assoc :out-of-reach (vec (:out-of-reach ctx)))
                (:asked-seq ctx) (assoc :asked-seq (:asked-seq ctx))
                (:ask-refused ctx) (assoc :ask-refused (:ask-refused ctx))
                (seq (:standing-ask ctx)) (assoc :standing-ask (vec (:standing-ask ctx)))
                (seq (:widened-spent ctx)) (assoc :widened-spent (vec (:widened-spent ctx)))
                (:amend-tree ctx) (assoc :tree (:amend-tree ctx))
                ;; The listing over the amender's canvas edit that did not answer (its cause, limit
                ;; and where the canvas it was taken over is kept), and what of the amender's
                ;; declaration edits was put back because its amendment was not kept.
                (:canvas-check ctx) (assoc :canvas-check (:canvas-check ctx))
                (:canvas-put-back ctx) (assoc :canvas-put-back (:canvas-put-back ctx))
                (:amend-launch ctx) (assoc :launch (:amend-launch ctx))
                (#{:amend-launch-failed :usage-limited} (:status ctx)) (assoc :status "failed")
                (:amend-unappended ctx) (assoc :status "refused"
                                               :unappended (:amend-unappended ctx)))

      ;; :conflicted is what ended THIS round, where the copy on the target is
      ;; what the stack looked like when the run last asked. A round that stopped
      ;; on it has no findings and no warden, so without it here the only two
      ;; facts left about the round say a reviewer read the branch and liked it.
      ;; :unplaced is what the last run left owed that this round could place on
      ;; no layer — handed to no reviewer, so it is in none of the rows above.
      ;; Per round for the reason the warden's `standing` is: the terminal
      ;; round's is what the run leaves, and the stack can move under the rest.
      ;; :read-once is the layers this round left at one reading of their patch,
      ;; which is what a second reading is owed of. It is on the phase as well
      ;; as on the rows because it is what the ROUND did: a round that found
      ;; nothing and did not end the run is otherwise a clean round the report
      ;; cannot explain.
      ;; :design-seq is the design this round's reviewers judged against. A
      ;; finished run cites it from its terminal ctx; a run that never finished
      ;; has only this, and the ledger refuses a :review that cites none on a
      ;; workstream holding a design.
      ;; :paired-with-earlier is each layer whose quiet reading this round paired with an earlier
      ;; run's, naming that run (`stages/paired-with-earlier`) — on the warden phase instead when
      ;; the round had one.
      ;; :inherited-answered is each row the last run left owed that this round's reviewers
      ;; answered repaired, with who answered and the evidence (`stages/reviewer-answers`): the row
      ;; leaves the open list on that answer, and without it here it leaves silently.
      ;; :design-check is the round's design check, `{:status :ms}`, on every round that ran
      ;; one — a satisfied one included, which raises no finding and so has no row, and
      ;; would otherwise leave its two minutes on no line of the report. A phase field
      ;; rather than a row because every reader of :layers takes a non-stack row for a
      ;; layer of the stack.
      :review (cond-> (assoc ph :overall-correctness (:overall-correctness ctx)
                             :findings (vec (:findings ctx))
                             :layers (review-layers ctx))
                (:design-check ctx) (assoc :design-check (:design-check ctx))
                (get-in ctx [:design :seq]) (assoc :design-seq (get-in ctx [:design :seq]))
                (seq (:conflicted ctx)) (assoc :conflicted (vec (:conflicted ctx)))
                (seq (:stratum-undeclared ctx))
                (assoc :stratum-undeclared (vec (:stratum-undeclared ctx)))
                (seq (:read-once ctx))  (assoc :read-once (vec (:read-once ctx)))
                (seq (:unplaced ctx))   (assoc :unplaced (vec (:unplaced ctx)))
                (seq (:inherited-answered ctx))
                (assoc :inherited-answered (answered-rows (:inherited-answered ctx)))
                (seq (:paired-with-earlier ctx))
                (assoc :paired-with-earlier (vec (:paired-with-earlier ctx)))
                ;; The parks that ended the run before this round read anything:
                ;; the only fact about a round with no rows and no warden.
                (seq (:parks-stood ctx)) (assoc :parks-stood (vec (:parks-stood ctx))))
      ;; :cause as well as :reason, and they are not alternatives: a reason says
      ;; what was wrong with the answer, a cause says whether there WAS one. A
      ;; phase that kept only the first renders a 429 exactly like a malformed
      ;; ruling.
      ;; :rulings come off the round's ruled findings; see `rulings`.
      ;; :unfixable is the stage overruling the warden — a park that has stood
      ;; too long ends the run whatever the warden decided. It belongs on this
      ;; phase because the phase is the only place both facts sit, and a round
      ;; carrying only the overruled decision is the report contradicting the
      ;; run in its own words.
      ;; :promoted is what the warden RAISED, as against what it ruled. It is on
      ;; this phase because this is the only phase that can carry it: the review
      ;; phase folded before these findings existed, and a ruling row is an id
      ;; and a disposition — enough to say what was decided about a finding, not
      ;; enough to say what the finding was. Without the title, file and line
      ;; here, a defect the run raised, repaired and reported reads out of the
      ;; report as a ruling on nothing.
      :warden (let [a (:warden ctx)]
                 (cond-> (assoc ph :decision (some-> (:decision a) name)
                                :cause (some-> (:cause a) name)
                                :reason (:reason a)
                                :rulings (rulings (:findings ctx)))
                   (seq (:promoted ctx)) (assoc :promoted (vec (:promoted ctx)))
                   ;; The answer itself, cut short, on a round that could not
                   ;; use it: the reason says only what the parser objected to,
                   ;; and a malformed answer can hold a whole set of rulings
                   ;; that otherwise survive only in agent.log.
                   (:result-text a) (assoc :result-text (:result-text a))
                   ;; Why the first answer was refused, when this phase is the
                   ;; second asking. Without it a retried round reads as one
                   ;; launch, and the failure that cost the retry is nowhere.
                   (:relaunched a) (assoc :relaunched
                                          {:cause (some-> (:cause (:relaunched a)) name)
                                           :reason (:reason (:relaunched a))})
                   ;; Per round, because it is a judgement that round made and a
                   ;; later one may not repeat: only the terminal round's list is
                   ;; what the run leaves behind, and a reader asking why an item
                   ;; stopped being named needs the round it was last named in.
                   (seq (:standing a)) (assoc :standing (vec (:standing a)))
                   (seq (:unfixable ctx)) (assoc :unfixable (vec (:unfixable ctx)))
                   ;; The stage overruling the warden the other way: a stop over
                   ;; a layer on its first reading ends the round and sends the
                   ;; run back for the second. Here for the reason :unfixable is
                   ;; — the phase is the only place the decision and what became
                   ;; of it both sit.
                   (seq (:read-once ctx)) (assoc :read-once (vec (:read-once ctx)))
                   ;; Every layer the round left at its first quiet reading, held or not: a
                   ;; continuing round goes back for them too, and without this the read of an
                   ;; unchanged layer the round after is explained only by matching patch hashes.
                   (seq (:first-reading ctx)) (assoc :first-reading (vec (:first-reading ctx)))
                   ;; The layers read at a patch this run held converged whose reviewer raised
                   ;; something new — what `coverage` counts the two-reading rule's misses by.
                   (seq (:converged-then-found ctx))
                   (assoc :converged-then-found (vec (:converged-then-found ctx)))
                   (seq (:paired-with-earlier ctx))
                   (assoc :paired-with-earlier (vec (:paired-with-earlier ctx)))))
      ;; The finding ids a fixer was handed, not only how many. It is the join
      ;; every cross-round question needs — did this fix stop that finding coming
      ;; back — and the report held one side of it and threw the other away.
      ;; :declined comes off the ctx rather than the history entry, because a
      ;; round in which EVERY fixer declined writes no history entry unless one
      ;; of them settled a finding — which is exactly the round whose reasons a
      ;; reader needs.
      ;; :rolled-back beside them, because a repair the stack refused leaves no
      ;; trace anywhere else: the commit is gone, the fixer's log says it
      ;; succeeded, and the findings come back next round looking untouched.
      ;; :conflicted and :unattempted are the account of an abort: what the stack
      ;; is holding, and which layers the stage was still going to reach. Without
      ;; the second, the only record of a fixer that never ran is the ABSENCE of
      ;; its fix-<layer>-round-N.err.log from the run dir — so the lists together
      ;; are what makes the phase add up to every :fix ruling it held.
      ;; :launch-failed is a layer whose fixer was launched and never started,
      ;; with the exit code — that and its err.log are all anyone has of why.
      ;; :stranded is a fixer that ran and was never settled — the workspace
      ;; moved while it did, or jj refused a step before its repair landed: the
      ;; repair is on no layer, so the row's :patch is the one copy of it the run
      ;; keeps.
      :fix    (fix-account ph ctx)
      ;; What the stage decided about each recut, whether or not it could act.
      ;; Kept because a reshape is the only remedy a recut has — the warden
      ;; withholds it from the fixers — so an empty reshape phase is the report
      ;; saying nothing about the one path the finding was left.
      ;; :parks-stood when the stage ended the run instead — see `stages/run-reshape-stage`.
      :reshape (cond-> (assoc ph :reshapes (vec (:reshapes ctx)))
                 (seq (:parks-stood ctx)) (assoc :unfixable (vec (:unfixable ctx))
                                                 :parks-stood (vec (:parks-stood ctx))))
      ph)))

(def ^:private briefless-context
  "What `run-context` names, on the run's target, when not one layer of the stack carries a
   brief: no reviewer is told what a layer claims or leaves out, and no warden can close a
   finding as out of scope."
  "layer briefs")

(defn- briefless?
  "Do `targets` hold layers, none of which carries a brief? A target from before `:brief?` was
   recorded says nothing either way."
  [targets]
  (let [layer-rows (filter #(contains? % :brief?) (remove :stack? targets))]
    (and (seq layer-rows) (not-any? :brief? layer-rows))))

(defn- resolve-target
  "Record what the round is about to review, and seed one row per target on the
   running review phase.

   This replaces deriving the same three values from the whole-stack target's
   RESULT. They were never results: the fork point, the target list and the
   manifest are all known before an agent starts, and reading them off the
   slowest target of the round meant a watcher learned what was under review
   only once it no longer mattered — and an interrupted run never learned it.

   The seeded rows are put in stack order here, the same way the finished
   payload is, so a target sits in the same place from the moment it is named to
   the moment it reports.

   `:previous`, when the round carries one, is the stack read against the last :review entry on
   the workstream — `nido.review.stages/stack-since-last-review` — and goes on the target as it
   came: round 1 is the only round that sends it, since what a later round's stack differs by
   is this run's own repairs, which the rounds already record."
  [report {:keys [base-rev files targets previous]}]
  (-> report
      (cond-> (briefless? targets)
        (update-in [:target :context]
                   (fnil #(update % :missing (fn [m] (into [] (distinct) (conj (vec m) briefless-context))))
                         {:has [] :missing []})))
      (assoc-in [:target :base-rev] base-rev)
      (assoc-in [:target :files] (vec files))
      (assoc-in [:target :layers] (count (remove :stack? targets)))
      (cond-> previous (assoc-in [:target :previous] previous))
      (update-current-phase
       "review"
       (fn [ph] (assoc ph :layers (in-stack-order targets))))))

(defn- record-conflicts
  "Put the round's conflict preflight on the target, whatever it said.

   Written even when it is empty, and that is the point: `[]` is the stack read
   and found clean, and an ABSENT key is a run that never got an answer — a
   review outside a jj workspace, or a report written before this was asked.
   Four consecutive runs on one branch ended holding the same two change ids
   with no artifact saying whether they had been standing since the run before,
   which is the question that decides whether anything upstream can help."
  [report {:keys [conflicted]}]
  (assoc-in report [:target :conflicted] (vec conflicted)))

(def ^:private row-rank
  "How far along a row is. A row only ever moves forward: events cross threads
   and can be folded out of order, and a target that flickered back to `running`
   after reporting would be the display lying about work that is done.

   Rank 2 is `this row has stopped`, and it is four different endings — an
   answer, a cache hit, a failure, an empty diff — plus the two stamps no event
   produces: `close-unfinished-round` writes `orphaned-status` on a row whose run
   died and `interrupted-status` on one whose run was stopped. Which of them mean
   the run ANSWERED for the target is `read-statuses`, a narrower question this
   map deliberately does not answer."
  {"pending" 0 "running" 1
   "reviewed" 2 "skipped" 2 "error" 2 "nothing-to-review" 2
   "orphaned" 2 "interrupted" 2})

(defn- terminal-row?
  "Whether a target row has stopped moving.

   A status `row-rank` does not name reads as still in flight, which is the safe
   direction: the fold only ever moves a row forward, so an unknown status is
   treated as one an answer may still overwrite."
  [row]
  (<= 2 (row-rank (:status row) 0)))

(defn- move-target
  "Advance one target's row on the running review phase.

   Rows are matched by label, which is unique within a round: it is the layer's
   bookmark slug, or `stack` for the composition pass."
  [report {:keys [label status findings]}]
  (update-current-phase
   report "review"
   (fn [ph]
     (update ph :layers
             (fn [rows]
               (mapv (fn [row]
                       (if (and (= label (:label row))
                                (> (row-rank status 0) (row-rank (:status row) 0)))
                         (cond-> (assoc row :status status)
                           findings (assoc :findings findings))
                         row))
                     (vec rows)))))))

(defn- fix-rows-with-a-fixer
  "Every row of a fix phase that names a fixer which RAN.

   The phase's lists are one account of the round's `:fix` rulings, and four of
   them are a fixer that ran: `:fixes` and `:rolled-back` are repairs it wrote —
   kept and refused — `:declined` is one that wrote nothing, and `:stranded` is
   one the stage stopped on before it could tell which, because the workspace
   moved or jj refused a step. The other two name no fixer. `:launch-failed` is
   a launch claude refused before a turn, and `:unattempted` is what a layer was
   OWED when the stage aborted below it.

   The same line `nido.review.stages/repair-attempted?` draws for the give-up
   counter, off the same reading in the fix stage: the count a run publishes and
   the count that ends it are of one set of attempts.

   A `:declined` row carrying `:ran? false` is a launch that never started, in a
   report written before those had a list of their own — and such a report
   is still re-summarized, when a later run settles it as an orphan."
  [ph]
  (concat (:fixes ph) (:rolled-back ph) (:stranded ph)
          (remove #(false? (:ran? %)) (:declined ph))))

(defn- fix-attempts
  "How many repairs the run DISPATCHED — one per finding per round it was handed
   to a fixer in, so a finding handed out in three rounds counts three times.

   Counted off `:handed`, which every row naming a launched fixer carries and
   which is the same list the fixer's prompt was built from. `:fixed-count` is
   the wrong source and cannot be made right: only a LANDED fix carries it, so a
   round whose fixer wrote nothing — because it refused, because the stack
   rolled its repair back, or because its budget killed it mid-verification —
   sums to zero, and two findings handed to a fixer that ran for thirty minutes
   publish as `0 repairs dispatched`. That is the same conflation the naming
   rule below guards against, reached from the other side: this field means
   asked-for, and a source that only a completed repair writes can only ever
   mean finished.

   Not how many defects were removed, which is a fact no stage in the loop
   produces. A fixer reporting success is a fixer's claim about its own work;
   what turns that into evidence is the next round re-reviewing the layer and
   not raising the finding again, and a run's LAST fix round has no such round
   after it. `verdict/settled-by-fixing` is the count with that evidence behind
   it.

   The name is load-bearing, and the obvious one is a lie: anything with `fixed`
   in it reads as defects removed, and this is nearly double that on any run
   whose findings took more than one round to settle. Publish it under such a
   name and every reader downstream — a ledger entry, a dashboard card, an
   analysis — states it as work the run finished.

   A row with NO `:handed` key is a report written before rows carried one, and
   it counts its `:fixed-count` instead — a floor, since only a landed repair
   wrote that, but the only count such a row holds. Absent and empty are the
   discriminator: an empty `:handed` is a fixer handed nothing, a genuine zero."
  [report]
  (->> (:rounds report)
       (mapcat :phases)
       (filter #(= "fix" (:phase %)))
       (mapcat fix-rows-with-a-fixer)
       (map #(if (contains? % :handed) (count (:handed %)) (or (:fixed-count %) 0)))
       (reduce + 0)))

(defn- repairs-unverified
  "How many repairs the run LANDED whose fixer says it ran nothing to check
   them — the repaired ids on every kept fix row whose `:verified` says so (see
   `nido.review.stages/fixer-verified`). The report's split between repaired
   and repaired-and-verified: without it a repair nobody executed and a
   REPL-checked one publish as the same count, and the debt reached a reader
   only when the design judge happened to restate it.

   A row with no `:verified` predates the field and is not counted either way.
   Put on the summary only when non-zero, as the headline says it."
  [report]
  (->> (:rounds report)
       (mapcat :phases)
       (filter #(= "fix" (:phase %)))
       (mapcat :fixes)
       (filter #(and (map? (:verified %)) (not (:ran? (:verified %)))))
       (map #(count (if (contains? % :repaired) (:repaired %) (:handed %))))
       (reduce + 0)))

(def ^:private read-statuses
  "The row statuses that say THIS run answered for the target: a reviewer came
   back, or the diff was empty and there was nothing to come back about.

   Every other status is a target this run did not answer for, for one of three
   reasons. `skipped` is the convergence cache answering instead. `error` is a
   reviewer that produced nothing — no findings, no answer file — and that
   includes one the vendor refused at the door before it took a turn: counted
   as read, a run whose every launch was refused for quota published `6 targets
   read` and bought a full analysis session on the strength of it. `pending`,
   `running`, `orphaned` and `interrupted` are a run that stopped before it
   could — and reading them as read is what `not= \"skipped\"` did, which held
   only for as long as every row reaching `coverage` had finished."
  #{"reviewed" "nothing-to-review"})

(defn ^{:malli/schema [:=> [:cat :ReviewReport] :map]}
  coverage
  "How much of the stack this run READ, as `{:reviewed n :skipped n}` over
   distinct target labels — the composition pass included, since it is a target
   like any other.

   A skipped target is one the convergence cache already held at this exact
   patch, so the loop declined to re-open it: the verdict on it is remembered
   from an earlier run rather than reached in this one. Skipped in EVERY round
   is what counts as skipped, because a layer re-read once and converged after
   was read here.

   THE TWO DO NOT PARTITION THE TARGETS, and a run that stopped is where the gap
   opens: a target left `pending`, `running`, `orphaned` or `interrupted` was
   neither read here nor remembered from before, so it is counted in neither
   number — and so is one whose reviewer ended in `error`, which answered
   nothing about it. `:reviewed` is the load-bearing one — two gates spend an agent session
   on the strength of it being positive — and inflating it with rows nobody ever
   opened is a claim about work that did not happen.

   The pair is what separates a branch reviewed clean from one mostly remembered
   clean. Without it a `clean` verdict over three targets out of eight is
   recorded identically to one over all eight, and the difference is the whole of
   what the verdict is worth. It is derived from the report rather than from the
   terminal ctx for the same reason `applied-reshapes` is — a ctx holds the round
   it is in, and this is a question about the run.

   `:paired`, when any, is how many of the reviewed converged on one reading here paired with an
   earlier run's (`:paired-with-earlier`): read here once, so not read twice by this run.

   `:converged-then-found`, when any, is how many targets were read at a patch the run held
   converged and raised a defect the run had not met there (`stages/converged-then-found`) — a
   convergence the evidence later falsified, which nothing else in a run counts."
  [report]
  (let [by-label (->> (:rounds report)
                      (mapcat :phases)
                      (filter #(= "review" (:phase %)))
                      (mapcat :layers)
                      (group-by :label))
        statuses (fn [[_ rows]] (map :status rows))
        read?    (fn [group] (boolean (some read-statuses (statuses group))))
        skipped? (fn [group] (every? #(= "skipped" %) (statuses group)))
        paired   (into #{} (comp (mapcat :phases) (mapcat :paired-with-earlier) (keep :label))
                       (:rounds report))
        found    (into #{} (comp (mapcat :phases) (mapcat :converged-then-found))
                       (:rounds report))]
    (cond-> {:reviewed (count (filter read? by-label))
             :skipped  (count (filter skipped? by-label))}
      (seq paired) (assoc :paired (count paired))
      (seq found)  (assoc :converged-then-found (count found)))))

(defn ^{:malli/schema [:=> [:cat :ReviewReport] [:vector :map]]}
  stood-in
  "How many of this run's readings a stand-in made because the configured reviewer could not be
   run, one `{:reviewer :instead-of :readings n}` per pair, over every round's review rows and
   judge phases — a diff run's and a record run's alike. Empty when every reading was the
   reviewer's the run chose.

   A reading, not a target: a layer read in three rounds by the stand-in is three readings, since
   each round's verdict on it was the stand-in's. Read off the report rather than the terminal ctx
   for the reason `coverage` is."
  [report]
  (->> (:rounds report)
       (mapcat :phases)
       (mapcat (fn [ph]
                 (case (some-> (:phase ph) name)
                   "review" (keep :judged-by (:layers ph))
                   "judge"  (some-> (:judged-by ph) vector)
                   nil)))
       (filter :instead-of)
       (map (fn [{:keys [reviewer instead-of]}] [(keyword (name reviewer)) (keyword (name instead-of))]))
       frequencies
       (sort-by key)
       (mapv (fn [[[reviewer instead-of] n]] {:reviewer reviewer :instead-of instead-of :readings n}))))

(defn- counted-rounds
  "How many of `rounds` counted against the cap: all but each round entered only to read again what
   the round before it left at a first reading — a \"read-once\" round — and not the round after
   that one too, since a re-reading round is never itself re-read for free. Mirrors the engine's
   count (`nido.review.loop/run-loop`), off the folded rounds."
  [rounds]
  (first (reduce (fn [[n rereading?] r]
                   [(if rereading? n (inc n))
                    (and (not rereading?) (= "read-once" (:status r)))])
                 [0 false]
                 rounds)))

(defn- finalize
  "`report` sealed on the terminal ctx.

   `:summary` carries `:max-iters`, the cap, when the run had one. The loop has no default, so a
   cap is always the number whoever invoked the run passed; without it a `max-iters` status names
   the stop and not how short the leash was. `:owed-reading` is what a run that ended
   :owed-second-reading still owed a second reading of, so the report names it too. `:counted` is
   the rounds that counted against it (`counted-rounds`), present when a cap was: `rounds 5` beside
   `max-iters 4` is otherwise a cap that did not hold.
   `:repairs-unverified` is there when any landed repair was — see `repairs-unverified`."
  [report status ctx at]
  (let [s   (name status)
        cap (get-in ctx [:config :max-iters])]
    (assoc report
           :status   s
           :ended-at at
           :reason   (stopped-on ctx)
           :summary  (cond-> {:rounds       (count (:rounds report))
                              :fix-attempts (fix-attempts report)
                              :final-status s}
                       cap (assoc :max-iters cap :counted (counted-rounds (:rounds report)))
                       (pos? (repairs-unverified report))
                       (assoc :repairs-unverified (repairs-unverified report))
                       (:owed-reading ctx) (assoc :owed-reading (:owed-reading ctx))))))

(defn ^{:malli/schema [:=> [:cat :ReviewReport :map] :ReviewReport]}
  with-settlement
  "`report` with its status and `:reason` read again off `final`, the terminal
   ctx once the design verdict's answers are folded in — see
   `nido.review.verdict/settled`. The rest of the seal stands: the rounds and
   `:ended-at` are the review's, and the verdict changed none of them. A report
   no `:run-finalized` sealed is left alone, since there is no status to amend."
  [report final]
  (if-not (:summary report)
    report
    (let [s (name (:status final))]
      (-> report
          (assoc :status s :reason (stopped-on final))
          (assoc-in [:summary :final-status] s)))))

(def orphaned-status
  "What a run whose process vanished is recorded as.

   Not one of the loop's own terminal statuses — `nido.review.loop/engine-statuses`
   and `nido.review.stages/stage-statuses` are what a run REACHES, and a run that
   reaches nothing is what this names. It is assigned from outside, by whoever
   settles the run — the workstream's next claimant, or the coordinator's sweep —
   and the `:review` entry settling writes carries it. The ledger's enum admits
   it for that reason alone; no run returns it."
  "orphaned")

(def interrupted-status
  "What a run a person stopped is recorded as.

   States a different fact from `orphaned-status`. An orphan is a run nobody can
   account for, stamped later by whoever settled it; an interrupt is the run
   itself saying it was told to stop, written from the shutdown hook while it
   still knows. Kept apart so a reader can tell a decision from an accident — a
   crash, a SIGKILL and a closed lid all still arrive as `orphaned`, because none
   of them runs any nido code on the way out.

   Sealed by the hook, except in the `rewriting-phase`: there the hook only
   stamps `:interrupted-at` and leaves the report `running`, and whoever settles
   the run seals it as this — see `settled`."
  "interrupted")

(def rewriting-phase
  "The one phase that REWRITES the tree rather than reading it.

   Named rather than spelled twice because two readers turn on it and they are
   one decision: `interrupted` refuses to close a run stopped here, and
   `nido.review.reconcile/fixing?` is what then refuses the next claimant. A
   repair in flight is the one thing a stopped run leaves behind that the next
   run has to be told about, and a report still saying `running` is the only
   channel that tells it."
  "fix")

(defn ^{:malli/schema [:=> [:cat :ReviewReport] [:maybe :map]]}
  in-flight
  "The round, and the phase within it, this report was still in when it was last
   written — nil for a report whose run closed its own rounds.

   `some?` on it is the question `did this run end`, asked of the value rather
   than of `:status`: a run finalizes by closing its round and stamping a status
   in one fold, so the two cannot disagree, and this is the half that also says
   WHERE it stopped.

   The phase is the part a later claimant acts on. Every phase but `fix` reads
   the tree; `fix` launches agents that rewrite it, and those agents outlive the
   process that launched them — so a report stopped there is the branch having
   been left mid-repair by nobody.

   A round between phases has no phase in flight, and a run that died before its
   first phase-started has no round: both say `nothing was in progress`, which is
   what a caller needs to hear.

   `:fixing` is the fixer a `fix` phase had launched and not yet settled — its
   layer, what it was handed, and the operation that undoes it — absent when no
   fixer was mid-flight, and absent from every report written before the stage
   said so."
  [report]
  (let [round (last (:rounds report))]
    (when (= "running" (:status round))
      (let [ph (last (:phases round))
            running? (= "running" (:status ph))]
        (cond-> {:round (:round round)}
          running?                  (assoc :phase (:phase ph))
          (and running? (:fixing ph)) (assoc :fixing (:fixing ph)))))))

(defn ^{:malli/schema [:=> [:cat :ReviewReport] [:maybe :map]]}
  errored
  "The phase whose throw ended this run, as `{:round :phase :message}` — nil
   for a run no phase of which threw.

   `in-flight`'s counterpart for a run that finalized: that one names where a
   run stopped when nothing closed it, this one where it stopped when the loop
   closed it on an error. Both answer the question a reader of either asks
   first — was it READING the branch or rewriting it — and a run the loop
   closed on a crash in `fix` leaves a branch its fixers rewrote and no later
   round read.

   The last round alone, because an error that reaches a phase ends the run in
   the round it happened in."
  [report]
  (let [{:keys [round phases]} (last (:rounds report))]
    (some (fn [ph]
            (when (= "error" (:status ph))
              {:round round :phase (:phase ph) :message (str (:error ph))}))
          phases)))

(defn- close-unfinished-round
  "Close a round whose run never came back — every phase still open in it, and
   every target row still in flight inside those phases, stamped `status`.

   Nothing is left saying `running`, because `running` is what the renderer
   draws a spinner for: left alone, the final frame of a terminal report
   animates a stage that stopped hours ago. That argument reaches the rows as
   well as the phases, and it is not the only one that does. A row is also a
   COUNT: `coverage` reads the rows to say how much of the stack this run
   answered for, and a `pending` row inside a terminal report is a target
   claimed as covered by a run that never opened it.

   Restamped, not dropped. The round named every target before it reviewed any
   of them, so the rows are what say what this run set out to read — which is
   the one thing a run that stopped can still tell anybody.

   `host` is the process that was running the round, stamped on it as `:host`
   when the round is closed because that process died — nil when the report
   predates the stamp, or when the run closed its own round on being stopped."
  [round status at host]
  (letfn [(close-row [row]
            (cond-> row
              (not (terminal-row? row)) (assoc :status status)))
          (close-phase [ph]
            (if (= "running" (:status ph))
              (cond-> (assoc ph :status status :ended-at at)
                (seq (:layers ph)) (update :layers #(mapv close-row %)))
              ph))]
    (cond-> (-> round
                (assoc :status status :ended-at at)
                (update :phases #(mapv close-phase %)))
      host (assoc :host host))))

(defn- forced-terminal
  "`report` stamped terminal as `status`, for a run there is no terminal ctx to
   read.

   The counterpart of `finalize` for such a run: what it stopped ON is not a
   judgement it reached but the phase it was in, so `:reason` carries `in-flight`
   under the status's own key where a finished run carries `stopped-on`.
   Everything else is derived from the rounds already folded, which is all the
   evidence there is.

   Applied to a report that already ended it would overwrite a real verdict, so
   every caller establishes first that the run never wrote one.

   An `orphaned` run is one whose process died, so the process the report names
   as its `:host` is the one that stopped, and the reason and the closed round
   both name it. An `interrupted` one wrote its own stop and names nobody."
  [report status at]
  (let [host   (when (= orphaned-status status) (:host report))
        flight (cond-> (in-flight report) host (assoc :host host))]
    (cond-> (assoc report
                   :status   status
                   :ended-at at
                   :reason   (when flight {(keyword status) flight})
                   :summary  (cond-> {:rounds       (count (:rounds report))
                                      :fix-attempts (fix-attempts report)
                                      :final-status status}
                               (pos? (repairs-unverified report))
                               (assoc :repairs-unverified (repairs-unverified report))))
      flight (update-in [:rounds (dec (count (:rounds report)))]
                        close-unfinished-round status at host))))

(defn ^{:malli/schema [:=> [:cat :ReviewReport :string] :ReviewReport]}
  orphaned
  "`report` forced to a terminal state, for a run that stopped without writing
   one and left nobody to say so.

   `at` is when the run was last OBSERVED — the newest write in its run dir, not
   now. A dead run's `:ended-at` is a fact about the run rather than about the
   process that noticed, and stamping the reconciler's clock would date every
   orphan to whenever somebody next reviewed the branch.

   Idempotent in the sense that matters: applied to a report that already ended,
   it would overwrite a real verdict, so the caller asks `in-flight` first."
  [report at]
  (forced-terminal report orphaned-status at))

(defn ^{:malli/schema [:=> [:cat :ReviewReport :string] [:maybe :ReviewReport]]}
  interrupted
  "`report` forced to a terminal state by the run itself, on being stopped — or
   nil when it must be left to the reconciler instead.

   `at` is now, and unlike `orphaned`'s that is the run's own clock: this is a
   live process recording its own end, so there is no gap between when it
   stopped and when anyone noticed.

   nil in the two cases where writing would say something false. A report
   already carrying a terminal status belongs to a run that finished and is
   doing its post-processing, and stamping over it would discard the verdict it
   reached. A run stopped in its `rewriting-phase` left the tree mid-repair, and
   the report saying `running` is what tells the next claimant so — closing it
   here would hand that claimant a branch nobody signed off, silently. That run
   is stamped instead; see `stamp-interrupt`."
  [report at]
  (when (and (= "running" (:status report))
             (not= rewriting-phase (:phase (in-flight report))))
    (forced-terminal report interrupted-status at)))

(defn- stamp-interrupt
  "`report` marked as stopped by a person at `at`, and left `running`.

   For the run `interrupted` refuses to seal. The stamp is what lets whoever
   settles it tell a person's stop from a crash — the report alone reads the
   same either way — while `running` keeps the refusal that protects the tree
   exactly where it was, since that refusal keys on the phase in flight."
  [report at]
  (cond-> report
    (= "running" (:status report)) (assoc :interrupted-at at)))

(defn ^{:malli/schema [:=> [:cat :ReviewReport :string] :ReviewReport]}
  settled
  "`report` forced terminal by whoever settles a run that never wrote an ending:
   `interrupted` at the moment its own hook stamped, when one did, and
   `orphaned` at `observed-at` otherwise — see `orphaned` for why that is the
   run's last observed write rather than now."
  [report observed-at]
  (if-let [at (:interrupted-at report)]
    (forced-terminal report interrupted-status at)
    (orphaned report observed-at)))

(defn ^{:malli/schema [:=> [:cat :ReviewReport :map] :ReviewReport]}
  recorded-ending
  "`report` closed with the ending its run recorded on the workstream — `entry`, the run's own
   `:review` — for a run that wrote that record and stopped before its stream ended.

   The status, the round count and the fix attempts are the entry's. The report folded only what
   its stream kept, which can stop rounds short of the end the run reached and wrote down."
  [report entry]
  (let [{:keys [rounds fix-attempts]} entry
        status (name (:status entry))
        at     (str (:at entry))]
    (cond-> (assoc report
                   :status   status
                   :ended-at at
                   :summary  (cond-> {:rounds rounds :final-status status}
                               fix-attempts (assoc :fix-attempts fix-attempts)))
      (in-flight report) (update-in [:rounds (dec (count (:rounds report)))]
                                    close-unfinished-round status at nil))))

(defn- phase-named [round n] (last (filter #(= n (:phase %)) (:phases round))))

(def ^:private amend-phase "amend")

(defn ^{:malli/schema [:=> [:cat :ReviewReport] [:maybe :int]]}
  amend-judged-seq
  "The ledger entry the round's judge read, when this report's run is still in its amend phase —
   the entry an amendment the stopped amender may already have appended supersedes. nil when no
   amend is in flight, or its round's judge read no ledger entry."
  [report]
  (when (= amend-phase (:phase (in-flight report)))
    (:judged-seq (phase-named (last (:rounds report)) "judge"))))

(defn- with-interrupted-delta
  "`report` with `delta` on the amend phase in flight, for a run stopped after its amender's
   amendment was appended: the phase never finished, so nothing else would record what it moved."
  [report delta]
  (if (and delta (= amend-phase (:phase (in-flight report))))
    (update-current-phase report amend-phase #(assoc % :delta delta))
    report))

(defn- round-as-ctx
  "One folded round as the loop's ctx held it: the findings the warden ruled,
   with the ruling on each, and the repairs its fix phase landed.

   Rulings are joined back onto what was raised — the review's findings and the
   warden's promotions — because a ruling row is an id and a disposition, and
   everything downstream reads titles and files. A round whose warden never
   finished contributes its review's findings unruled, which is what they were.
   Dispositions come back as keywords: the report stores them as the strings
   JSON left, and every reader of a ruling compares keywords.

   The fix phase can rule too: a finding its fixer found already absent at its
   head is settled there, and the declined row carries that ruling under
   `:absent`. It is laid over the warden's, as it was over the loop's copy.
   `:absent` is the round's list of them, which is what enters a round that
   landed nothing into the history."
  [round]
  (let [review (phase-named round "review")
        warden (phase-named round "warden")
        fix    (phase-named round "fix")
        by-id  (into {} (map (juxt :id identity))
                     (concat (:findings review) (:promoted warden)))
        absent (into {} (map (juxt :id #(dissoc % :id))) (mapcat :absent (:declined fix)))
        ruled  (fn [r] (cond-> (merge (by-id (:id r)) r)
                         (:disposition r) (update :disposition keyword)))
        settle (fn [f] (if-let [a (get absent (or (:handle f) (:id f)))]
                         (merge f (update a :disposition keyword))
                         f))]
    {:iter     (:round round)
     :read?    (and (= "ok" (:status review)) (empty? (:parks-stood review)))
     :findings (mapv settle
                     (if (= "ok" (:status warden))
                       (mapv ruled (:rulings warden))
                       (vec (:findings review))))
     :fixes    (vec (:fixes fix))
     :absent   (vec (keys absent))
     :ruled?   (boolean (and (= "ok" (:status warden)) (seq (:rulings warden))))}))

(defn ^{:malli/schema [:=> [:cat :ReviewReport] :map]}
  as-final
  "The loop's terminal value as far as `report` can rebuild one, for a run that
   never returned its own: `:findings` and `:fixes` of the round it stopped in,
   `:history` of every earlier round whose warden ruled, that landed a repair
   or that settled a finding absent, and
   `:review-aborted?` when the stopping round's review never finished.

   The shape `nido.review.verdict` folds, so a settled run's remainder, kept
   decisions and settled defects are the same derivation a finished run's are
   rather than a second one that could disagree. It holds no `:carry`: what the
   last run left is the settler's to add, since this run may not have finished
   asking about it.

   Only what was folded. A round's warden that never finished ruled nothing,
   and a fix phase from before the stage reported as it went holds no repair —
   see `account-lost?`."
  [report]
  (let [rounds (mapv round-as-ctx (:rounds report))]
    (if-let [stop (peek rounds)]
      {:history         (into [] (comp (filter #(or (:ruled? %) (seq (:fixes %)) (seq (:absent %))))
                                       (map #(select-keys % [:iter :fixes :findings])))
                              (pop rounds))
       :findings        (:findings stop)
       :fixes           (:fixes stop)
       :iter            (:iter stop)
       :review-aborted? (not (:read? stop))}
      {:history [] :findings [] :fixes [] :review-aborted? true})))

(defn ^{:malli/schema [:=> [:cat :ReviewReport] :boolean]}
  account-lost?
  "Whether the fix phase this run is still in kept no account of itself — a
   report written before the stage said what it dispatched as it went.

   The stage now names its owed layers before the first fixer launches, so a
   running fix phase with nothing on it is one whose dispatches nobody recorded.
   Its count is unknown, and a caller publishing it as zero states a count
   nobody made. False for every run not stopped in `fix`."
  [report]
  (boolean
   (when (= rewriting-phase (:phase (in-flight report)))
     (let [ph (phase-named (last (:rounds report)) rewriting-phase)]
       (and (empty? (:fixes ph))
            (not-any? #(contains? ph %) [:unattempted :fixing :declined :launch-failed
                                         :rolled-back :stranded :conflicted]))))))

;; ---- fold ----------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :ReviewReport :map] :ReviewReport]}
  apply-event
  "Fold one engine event into the report.

   AN INTERRUPTED REPORT IS FINAL and every later event is dropped. It is the
   one status written from off the engine's own thread: the shutdown hook stamps
   it and then destroys the reviewer children, which unblocks that thread to
   spend the reap's five-second grace unwinding. Everything that unwinding emits
   describes a run already stopped — and `:run-finalized` among it would restate
   the interrupt as a verdict the loop reached, which is the one reading the
   status exists to prevent. A report stamped `:interrupted-at` is final on the
   same argument: the reap turns the fixer it killed into a launch that never
   started, and folding that would publish the stop as a machinery failure.

   A `:fix-progress` refolds the running fix phase's account from the stage's
   ctx, as `:phase-finished` will, and keeps it running. `:fixing` on it is the
   fixer just launched; an event without one says none is in flight."
  [report {:keys [event] :as ev} _clock]
  (if (or (= interrupted-status (:status report)) (:interrupted-at report))
    report
    (case event
      :run-started
      ;; Constructs the report when nothing seeded it — `report` is nil for a
      ;; caller that folds from scratch — but must not discard what did. The
      ;; loop that emits this event knows only what `init` takes from it; the
      ;; caller's stamps — `:machinery`, `:launch`, `:host`, and on `:target` the
      ;; `:context`, `:subject`, `:code-cwd`, `:tree` a record run puts there
      ;; before its engine starts — survive under init's fields. A key both
      ;; write is the event's.
      (let [fresh (init {:run-id     (:run-id ev)
                         :cwd        (:cwd ev)
                         :base       (:base ev)
                         :started-at (:at ev)
                         :machinery  (:machinery report)})]
        (assoc (merge report fresh)
               :target (merge (:target report) (:target fresh))))

      :phase-started
      (-> report
          (open-round (:iter ev) (:at ev))
          (append-phase {:phase (name (:phase ev)) :status "running"
                         :started-at (:at ev) :ended-at nil}))

      :phase-finished
      (let [ctx (assoc (:ctx ev) :iter (:iter ev))]
        (update-current-phase report (name (:phase ev))
                              #(finish-phase % (:phase ev) ctx (:at ev))))

      :fix-progress
      (let [ctx (assoc (:ctx ev) :iter (:iter ev))]
        (update-current-phase report "fix"
                              #(cond-> (fix-account % ctx)
                                 (:fixing ev) (assoc :fixing (:fixing ev)))))

      :stack-conflicts
      (record-conflicts report ev)

      :targets-resolved
      (resolve-target report ev)

      :target-moved
      (move-target report ev)

      ;; With the account the stage gave of itself on the way out, where it gave
      ;; one, folded exactly as a finished phase is — so a fix phase that threw
      ;; on its third layer still lists the two before it and the one it never
      ;; reached. An errored phase with no account is just the error: the
      ;; engine hands none over rather than the ctx the stage was given, which
      ;; would overwrite the rows the phase already holds. What the refusing
      ;; command said — `:exit`, `:err`, `:base` — goes on the phase beside the
      ;; message, which is the run dir's only copy of jj's own words.
      :phase-errored
      (let [ctx (some-> (:ctx ev) (assoc :iter (:iter ev)))]
        (update-current-phase report (name (:phase ev))
                              #(cond-> %
                                 ctx  (finish-phase (:phase ev) ctx (:at ev))
                                 true (assoc :status "error" :error (:error ev)
                                             :ended-at (:at ev))
                                 (:failure ev) (merge (:failure ev)))))

      :run-finalized
      (-> report
          (close-current-round (:at ev))
          (finalize (:status ev) (:ctx ev) (:at ev)))

      ;; The one event no stage emits: it arrives from the shutdown hook, on the
      ;; hook's own thread, and is folded here so that it is serialized with the
      ;; engine's events and persisted by the same writer. `interrupted` answers
      ;; nil for a run that must be left to the reconciler, which is stamped
      ;; rather than sealed — unsealed, still `running`, and saying who stopped it.
      :run-interrupted
      (let [report (with-interrupted-delta report (:amend-delta ev))]
        (or (interrupted report (:at ev)) (stamp-interrupt report (:at ev))))

      report)))

;; ---- the design verdict --------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :ReviewReport :map] :ReviewReport]}
  with-verdict
  "The report, carrying what became of the design-verdict pass.

   Applied to an already-finalized report rather than folded as an event,
   because the pass judges the whole run and so cannot start until the run has
   ended. `:ended-at` is deliberately left where it was — it is when the REVIEW
   ended, and moving it would silently redefine the field for every report ever
   written.

   `outcome` describes the pass and not what it decided. `:outcome` is what the
   pass returned (`:answered`, `:no-answer`, `:skipped` — the pass never
   launched, and `:because` says what stopped it — or `:launch-failed` /
   `:usage-limited`, the agent refused, with its words as `:because` and the
   limit as `:usage-limit`), `:ledger` is whether the
   workstream took the verdict (`:appended`, `:refused`, `:no-workstream`), and
   either half can be the one that went wrong: a verdict the ledger refuses is
   as lost as a verdict that was never produced, and both used to leave one
   stderr line. The verdict value is carried whole, byte-identical to what the
   ledger is offered, so a refusal can be diagnosed from the report alone.

   Keywords are written out as strings to match the rest of the report, whose
   statuses have been strings since it was a JSON document."
  [report {:keys [outcome ledger because verdict usage-limit]}]
  (assoc report :design-verdict
         (cond-> {:outcome (name outcome)}
           ledger      (assoc :ledger (name ledger))
           because     (assoc :because because)
           usage-limit (assoc :usage-limit usage-limit)
           verdict     (assoc :verdict verdict))))


(defn- first-sentence
  "`text`'s first sentence, trimmed, at most 240 characters — the whole text when it has no sentence
   break."
  [text]
  (let [t (str/trim (str text))
        s (or (second (re-find #"^(.+?[.!?])(\s|$)" t)) t)]
    (if (> (count s) 240) (str (subs s 0 239) "…") s)))

(defn ^{:malli/schema [:=> [:cat :ReviewReport :any] [:maybe :map]]}
  verdict-summary
  "What the design verdict DECIDED, in the facts that fit somewhere a reader
   who cannot open the report will look: `{:design-verdict \"strained\"
   :verdict-implementation 2}`, and `:design-carried-from` when no judge read
   this run's code and the verdict is an earlier one standing. nil when the pass
   produced no verdict at all.

   `with-verdict` beside it records what became of the PASS, which is a different
   question and a longer answer — the verdict travels whole so a ledger refusal
   can be diagnosed from the report alone. This is the headline.

   The count is of repair the loop dispatched nobody for: a finding STILL OWED
   that the judge laid at the implementation's door, plus every located defect
   no round raised (`:unraised`). `owed` is the ids and handles of what the run
   still owes, and a classified finding counts when its text names one — the
   judge names a finding by its handle. A finding the run already settled is
   the loop working, and counting it made `sound + 0`, the sentence that says a
   run is genuinely done, unreachable for any run that found and fixed
   something. `:design`, `:stance` and `:baseline` name work on the record or
   the survey rather than on the code.

   Shape-agnostic on the classification and the verdict alike, because the same
   value is a keyword in the process that folded it and a string once the report
   has been through JSON, and a reader that silently answered 0 for the second
   would be wrong exactly where the report outlived its process.

   `:verdict-unverified` counts the invariants the judge could not confirm, only
   when there are any. Each is evidence somebody owes before the branch ships —
   open work the rounds never saw, since no finding stands for it. Those not owed
   yet, `:invariants-pending`, are not counted.

   `:verdict-advice` is the first sentence of `:needs` when a verdict that leaves
   the design standing carries one. That advice is addressed to a person and
   nothing else routes it: no gate opens on a sound verdict, and a branch merged
   with two unverified wire premises named there and no entry ever answering
   them. A sentence rather than a count because `:needs` is prose, and a number of
   paragraphs measures nothing; the first, because the headline that carries it
   is one line and the whole is in the verdict.

   `:verdict-unraised` counts the `:unraised` rows, only when there are any, and
   is open on the same argument: a located defect no round raised and nobody
   ruled on is not a decision to ship it. It is owed to the next run, whose
   reviewers `stages/standing-needs` seeds with it — and a CARRIED verdict's
   rows are the earlier run's, re-offered rather than decided twice."
  [report owed]
  (let [v     (get-in report [:design-verdict :verdict])
        owed? (fn [text] (some #(and (not (str/blank? (str %))) (str/includes? (str text) (str %)))
                               owed))]
    (when-let [k (:verdict v)]
      (cond-> {:design-verdict         (name k)
               :verdict-implementation (+ (count (filter #(and (= "implementation" (some-> (:as %) name))
                                                               (owed? (:finding %)))
                                                         (:findings-classified v)))
                                          (count (:unraised v)))}
        (seq (:invariants-unverified v)) (assoc :verdict-unverified (count (:invariants-unverified v)))
        (seq (:unraised v)) (assoc :verdict-unraised (count (:unraised v)))
        (and (not (str/blank? (str (:needs v))))
             (not (creport/verdict-invalidates (keyword (name k)))))
        (assoc :verdict-advice (first-sentence (:needs v)))
        (:carried-from v) (assoc :design-carried-from (:carried-from v))))))

;; ---- the rest of what the run's tail wrote -------------------------------

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :int]]}
  judged-design-seq
  "The design the run's reviewers last judged against: the :design-seq of the last review phase
   that carries one, or nil when no round captured a design. Not the last round's — a round that
   failed before reading a design leaves the run's judgement under the design of the round before
   it, which the report names."
  [report]
  (some->> (:rounds report) (mapcat :phases)
           (filter #(= "review" (some-> (:phase %) name))) (keep :design-seq) last))

(defn ^{:malli/schema [:=> [:cat :ReviewReport :map] :ReviewReport]}
  with-review-entry
  "The report, carrying what became of the `:review` ledger entry.

   Beside `:design-verdict` and shaped like it, because the two are the same
   kind of fact: a record the run writes after it has ended, which can fail
   without the run failing, and whose whole account used to be one line on the
   stderr of whoever ran the loop. The verdict's outcome has been here since a
   refusal cost a pass nobody could diagnose; this one cost more, because the
   `:review` entry is what the NEXT run reads — its prior open list, its
   standing needs, the design verdict it inherits. Establishing that a run's
   entry never landed meant re-deriving the ledger's own checks by hand.

   `:ledger` is `:appended`, `:refused` (the ledger would not take it, and
   `:because` says what it objected to), `:no-design` (the run captured none on
   a workstream that holds one, so there is nothing to attribute the judgement
   to) or `:no-workstream`. `:ws-id` names the workstream the entry went to, or
   would have.

   Keywords are written out as strings, as `with-verdict` writes its own."
  [report {:keys [ledger ws-id because]}]
  (assoc report :review-entry
         (cond-> {:ledger (name ledger)}
           ws-id   (assoc :ws-id ws-id)
           because (assoc :because because))))

(defn ^{:malli/schema [:=> [:cat :ReviewReport :map] :ReviewReport]}
  with-deviations
  "The report, carrying which layers the run stamped a `Deviation:` onto.

   The stamp rewrites a commit on the REVIEWED branch, which is the one place
   an analysis of the run may not go and look — and it decides what the next
   run's reviewer is shown about a claim this run agreed was too strong. Its
   only record was a `println`.

   `:owed` is every layer a kept deviation belongs to; `:stamped` is the layers
   whose commit message took the line. The stamp is best-effort per layer, so a
   partial one is legible only as the difference between the two lists, and
   `:because` carries a failure that took the whole pass.

   Absent, rather than empty, for a run with no deviation to stamp: a report
   that says nothing about them is a run that had none."
  [report {:keys [owed stamped because]}]
  (if (and (empty? owed) (empty? stamped) (not because))
    report
    (assoc report :deviations
           (cond-> {:owed (vec owed) :stamped (vec stamped)}
             because (assoc :because because)))))


