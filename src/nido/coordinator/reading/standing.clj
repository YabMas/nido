(ns nido.coordinator.reading.standing
  "Whether a record still holds, derived from the ledger's own citations.

   Nothing marks anything invalid. There is no field, entry or cache recording
   what is currently valid, and so nothing to keep in sync — which is the whole
   shape of this: marking dependents invalid needs an index of dependents kept
   in step with the graph, and that index drifting is the failure this project
   has paid for more than once. A closure computed on every read cannot drift.

   Three things can make a design undecidable and they are not the same.

   A RETRACTION says a record is untrue, and only an explicit one counts. An
   INVALIDATING VERDICT is the review
   round saying the design itself is wrong rather than its execution — the two
   verdicts `report/verdict-invalidates` names, which the round already requires
   a `:needs` and a non-empty `:invariants-broken` on, and which until now
   reached a person only if they were watching the terminal it printed to. A
   SUPERSEDED PREMISE says the baseline this design cites has been re-surveyed
   SINCE the design was written.

   That last one is the narrow reading of a rule this module used to refuse
   outright, and the refusal was right for the reason it gave: a review round
   appends three to six superseding baselines in a normal run, so a rule firing
   on supersession as such would be switched off within a week. Measured across
   the live ledgers, 175 of 275 baselines carry a `:supersedes` and almost all of
   them sit inside an authoring stretch — BEFORE the design that cites them. So
   the rule carries a sequence guard: a replacement only counts when it was
   appended AFTER the design it would unseat. Correction, age and a changed
   working copy still mean nothing here.

   A survey no baseline round reviewed is NOT one of them. It was, while the arc verified a whole
   survey before any design over it could be judged; the design round now checks the survey's
   claims the design rests on — its PREMISES, `model/premises` — and a refuted one re-surveys
   exactly that claim. What a premise's confirmation decides is whether the design is CLEARED: a
   round's clearance counts only once it records every premise confirmed, or ruled out of the
   code's reach.

   Both causes are answerable, and by records this vocabulary already has: a
   superseding design cites the corrected baseline, and a superseding design
   replaces the one a verdict invalidated. An approval appended after an
   invalidating verdict answers it too — a person having granted the design
   anyway — though nothing writes one any more and only older ledgers hold one.

   PURE over the ledger it is handed (`nido.coordinator.reading.ledger`): the workstream's index
   rows and the parsed entries of the kinds `weighs` names for each reading. It reaches no I/O, so
   the core can derive it as a relation; `nido.coordinator.record.standing` fetches the same
   ledger for the work plane's readers and asks the same functions.

   Lives beside the ledger rather than inside it. The store must not know which
   confirmations count toward cleared — that is this module's secret, and the
   ledger's job is to hold entries and resolve numbers.

   Reads the current generation's span and nothing before it: a verdict, an approval or a
   retraction of an earlier generation's design says nothing about this one's. Intents and
   baselines belong to no generation, so what unseats them is read whatever generation it was
   written in."
  (:require
   [nido.coordinator.report :as report]
   [nido.coordinator.report.model :as model]
   [nido.coordinator.reading.ledger :as ledger]))

(def weighs
  "The entry kinds each reading `nido.coordinator.record.standing` fetches for weighs the content of —
   what it is handed, parsed, beside the ledger's index rows, whose kinds and seqs it reads whatever
   they are."
  {:of-design             #{:retraction :design-approved :baseline :design-verdict :intent :design-cleared}
   :survey-predates-merge #{:baseline}
   :proceeding-decision   #{:design-decision}
   :of-baseline           #{:baseline-review :intent :retraction :baseline}
   :of-intent             #{:retraction :intent}
   :open-findings         #{:findings :findings-resolved}
   :newest-findings       #{:findings}
   :newest-choice         #{:stage-set :reopened}
   :chosen-stage          #{:stage-set :reopened}
   :ever-chose?           #{:stage-set :reopened}
   :restored-at           #{:closed}
   :verdict               #{:closed :triage-accepted}
   :person-started-at     #{:stage-set :reopened}})

(defn- span-seqs
  "The seqs of the entries in the ledger's current span, what `readable` reads within."
  [ledger]
  (into #{} (map :seq) (ledger/current-span (:entries ledger))))

(defn- readable
  "Every parsed entry of `kind` in the current span, or ::unreadable when the
   index claims more than parse. `span` is its `span-seqs`, for a reading that asks of several
   kinds.

   Standing FAILS CLOSED, alone among this ledger's readers. Everything else
   degrades to nil on an entry it cannot parse, and that is right for them: a
   pane that cannot render one record should still render the rest. But an
   unreadable retraction that silently does not retract turns a safety check
   into a formality, and the gates that consult this refuse a branch. So a
   missing entry of a kind standing depends on makes standing indeterminate,
   and an indeterminate standing blocks rather than waves through."
  ([ledger kind] (readable ledger (span-seqs ledger) kind))
  ([ledger span kind]
   (let [parsed  (filterv #(span (:seq %)) (ledger/of-kind ledger kind))
         claimed (count (filter #(and (= kind (:kind %)) (span (:seq %))) (:entries ledger)))]
     (if (< (count parsed) claimed) ::unreadable parsed))))

(defn- retraction-index
  "Retracted entry :seq → the :seq of the retraction that says so."
  [retractions]
  (into {} (map (juxt #(get-in % [:retracts :seq]) :seq)) retractions))

(defn- replacement
  "The newest record in `records` reachable from `seq-n` by :supersedes
   citations, or nil.

   Follows only a citation a replacing record WROTE naming what it replaced.
   Every record written before its kind carried that field has none, and those
   yield no replacement — taking the newest of the kind instead is exactly the
   recency the ledger's citations exist to refuse. Bounded by the number of
   records, so a citation cycle cannot spin here.

   Over any one kind, not baselines alone: an intent replaces an intent by the
   same edge and is walked by the same rule, so a goal that moved is found the
   way a re-survey already was. Callers pass one kind's records — a chain must
   not step between kinds."
  [records seq-n]
  (let [by-superseded (into {} (map (juxt #(get-in % [:supersedes :seq]) :seq))
                            (filter #(get-in % [:supersedes :seq]) records))]
    (loop [at seq-n, seen #{seq-n}, found nil, budget (count records)]
      (let [nxt (by-superseded at)]
        (if (or (nil? nxt) (contains? seen nxt) (neg? budget))
          found
          (recur nxt (conj seen nxt) nxt (dec budget)))))))

(defn- goal-replaced
  "The :seq of the intent that replaced the goal at `goal-seq` after the record
   at `record-seq` was written, or nil.

   The one goal walk every rung is unseated by — `replacement` over the intents,
   under the sequence guard a re-survey is held to — so a design and the survey
   beneath it cannot disagree about whether the same goal still holds.
   `replacement` walks forward and every step is a later entry, so the seq it
   returns is the newest: the live goal, and one comparison places it."
  [ins goal-seq record-seq]
  (when goal-seq
    (when-let [r (replacement ins goal-seq)]
      (when (> r record-seq) r))))

(defn- answers?
  "Whether the replacement at `by` answers the retraction at `r`: it exists and
   was appended after it. `replacement` returns the newest record of the chain,
   so a correction restated after the retraction counts however the chain began."
  [by r]
  (boolean (and by (> by r))))

(defn- goal-unseated
  "What unseats the goal at `goal-seq` for a record written at `record-seq`, or nil:
   {:retracted-by r} when a retraction names it and the goal has not been
   restated since, or {:replaced-by r} when an intent replaces it — after the
   record, or, once it is retracted, after the retraction.

   A retraction lifts the sequence guard `goal-replaced` applies, because the guard
   asks whether the record was written before the goal moved, and a retracted goal
   is untrue whenever the record was written. It sets another in its place: only a
   restatement written after the retraction answers it, since one written before
   was written without knowing the goal was false and can carry the falsehood on."
  [retracted ins goal-seq record-seq]
  (when goal-seq
    (if-let [r (retracted goal-seq)]
      (let [by (replacement ins goal-seq)]
        (if (answers? by r) {:replaced-by by} {:retracted-by r}))
      (when-let [by (goal-replaced ins goal-seq record-seq)]
        {:replaced-by by}))))

(defn ^{:malli/schema [:=> [:cat :Ledger :map]
                       [:maybe [:map [:merged :int] [:surveyed :int]]]]}
  survey-predates-merge
  "{:merged m :surveyed n} when `baseline` describes the area as it stood before this
   workstream's own change landed: `m` is the newest :merged on the ledger, and `n` is a baseline in
   `baseline`'s :supersedes chain — the baseline itself included — appended before it. nil when
   the ledger holds no :merged, or the whole chain was written after the newest one.

   The chain, not the record alone, because a survey restated under a new :seq — a new intent's,
   an amender's, a person's \"re-stated unchanged\" — carries its source's reading of the code
   whatever :surveyed-at it is stamped with. After a merge that reading is of a tree the work's
   own landed change has since moved, so a reopened workstream's next design would build again
   what is already built. A survey written fresh after the merge has no pre-merge link, and is
   the way out: it supersedes nothing.

   A fact about the survey, and not yet a defect: what was written BEFORE the merge rests on it
   as it should — the design that landed, a phased design's later phases. The callers ask it of
   a record written after the merge (`post-merge-on-pre-merge`)."
  [ledger baseline]
  (when-let [m (some->> (:entries ledger) (filter #(= :merged (:kind %))) (map :seq) seq (reduce max))]
    (let [by-seq (into {} (map (juxt :seq identity)) (ledger/of-kind ledger :baseline))]
      (loop [b baseline seen #{}]
        (when b
          (let [n (:seq b)
                p (get-in b [:supersedes :seq])]
            (cond
              (and n (< (long n) (long m))) {:merged m :surveyed n}
              (or (nil? p) (seen p))        nil
              :else (recur (by-seq p) (conj seen p)))))))))

(defn- post-merge-on-pre-merge
  "`survey-predates-merge` of `baseline`, for a record at `record-seq`, against the newest merge
   written before that record — nil for a record no merge precedes, which rests on the survey as
   it should. A merge appended after the record is never read, so recording a landing changes no
   standing [recording-a-landing-changes-no-standing]."
  [ledger baseline record-seq]
  (survey-predates-merge
   (update ledger :entries (fn [es] (filterv #(< (long (:seq %)) (long record-seq)) es)))
   baseline))

(defn- predates-merge-detail
  "The sentence a :blocked naming `baseline-seq` and its pre-merge survey says."
  [baseline-seq {:keys [merged surveyed]}]
  (str "the baseline at entry " baseline-seq
       (if (= baseline-seq surveyed)
         " was written"
         (str " restates the survey at entry " surveyed ", written"))
       " before this workstream's own change merged at entry " merged
       " — it describes code the merge has since changed; survey the area again from the"
       " session worktree as a new :baseline that supersedes nothing"))

(defn- invalidating-verdict
  "The :seq of a verdict that put `design-seq` itself in question and that nobody
   has answered, or nil.

   ANSWERED means an approval naming this design appended after the verdict —
   a person shown the invalidation who granted the design regardless, on a ledger
   from before grants stopped being written. Otherwise only a superseding design
   answers it, by no longer being the design this is asked of. Compared by
   :seq rather than by presence, because a design approved BEFORE the round ran is
   exactly the case this exists to catch: that grant was made against a reading
   the verdict has since contradicted.

   Keyed on :design-seq, so a verdict about a design that has since been
   superseded says nothing about the one standing now — the same rule
   `review.stages/discover-prior-verdict` already applies for the same reason."
  [verdicts approvals design-seq]
  (->> verdicts
       (filter #(and (= design-seq (:design-seq %))
                     (report/verdict-invalidates (:verdict %))))
       (remove (fn [v] (some #(and (= design-seq (get-in % [:design :seq]))
                                   (> (:seq %) (:seq v)))
                             approvals)))
       last
       :seq))

(defn- over-premises
  "`of-design`, with the claims the design rests on answered by `derive-premises` from the record of
   its premise (nil when the ledger holds none)."
  [ledger design derive-premises]
  (if (nil? (:entries ledger))
    {:indeterminate? true :blocked {:reason :no-workstream
                                    :detail (str "no workstream " (:id ledger))}}
    (let [span (span-seqs ledger)
          rs   (readable ledger span :retraction)
          oks  (readable ledger span :design-approved)
          bls  (readable ledger span :baseline)
          vs   (readable ledger span :design-verdict)
          ins  (readable ledger span :intent)
          clr  (readable ledger span :design-cleared)]
      (if (some #{::unreadable} [rs oks bls vs ins clr])
        {:indeterminate? true
         :blocked {:reason :unreadable-ledger
                   :detail (str "an entry standing depends on could not be read on "
                                (:id ledger) " — standing cannot be derived, so nothing "
                                "may proceed on it")}}
        (let [retracted   (retraction-index rs)
              design-seq  (:seq design)
              premise-seq (get-in design [:baseline :seq])
              approval    (->> oks
                               (filter #(= design-seq (get-in % [:design :seq])))
                               last)
              ;; A round having found this design implementable without a
              ;; person. Keyed on THIS design's :seq for the reason the grant
              ;; is: a clearance naming a design that has since been superseded
              ;; says nothing about the one standing now.
              clearance   (->> clr
                               (filter #(= design-seq (get-in % [:design :seq])))
                               last)
              replaced-by (replacement bls premise-seq)
              ;; The goal this design was written to serve, and the goal the
              ;; baseline under it was scoped for. Either moving unseats the
              ;; design, and they are asked SEPARATELY because the ledger can
              ;; hold a design whose two edges name different goals. Root
              ;; agreement refuses one on append; it says nothing about the
              ;; records already written, and this is a READING over every
              ;; ledger the base ever admitted.
              goal-seq    (get-in design [:intent :seq])
              premise-rec (->> bls (filter #(= premise-seq (:seq %))) first)
              base-goal   (get-in premise-rec [:intent :seq])
              goal-moved  #(:replaced-by (goal-unseated retracted ins % design-seq))
              goal-gone   #(:retracted-by (goal-unseated retracted ins % design-seq))
              premise {:seq premise-seq
                       :retracted-by (retracted premise-seq)
                       :replaced-by  replaced-by
                       ;; The replacement only unseats the design when it was
                       ;; appended after it. `replacement` walks the citation
                       ;; chain forward and each step is a later entry, so the
                       ;; seq it returns is the newest — one comparison decides
                       ;; whether any replacement postdates the design.
                       :superseded-after (when (and replaced-by
                                                   (> replaced-by design-seq))
                                           replaced-by)
                       ;; Set even where :blocked reports the design's OWN goal
                       ;; first, because only this says whether the survey is
                       ;; owed too. The two are one chain for everything root
                       ;; agreement admitted, and this is the baseline's own
                       ;; edge either way — asking the design's here would
                       ;; report the survey sound on a ledger where it is not.
                       :goal-replaced-by (goal-moved base-goal)}
              invalidated (invalidating-verdict vs oks design-seq)
              pre-merge   (when premise-rec
                            (post-merge-on-pre-merge ledger premise-rec design-seq))
              blocked (cond
                        ;; A retracted goal nothing replaces: there is no
                        ;; goal to move to, so the intent is what is owed —
                        ;; FIRST, ahead even of this design's own retraction
                        ;; or invalidation: a replacement design, or a
                        ;; baseline, written now would serve a goal still
                        ;; retracted, so the restated intent is the repair
                        ;; everything else waits on. Ahead of the moved-goal
                        ;; clauses too, which name a replacement this has not
                        ;; got. Asked of the design's own goal, then of the
                        ;; goal under its baseline.
                        (goal-gone goal-seq)
                        {:reason :goal-retracted :seq (goal-gone goal-seq) :intent goal-seq
                         :detail (str "the design serves the goal at entry " goal-seq
                                      ", retracted by entry " (goal-gone goal-seq)
                                      " and not restated since")}

                        (goal-gone base-goal)
                        {:reason :goal-retracted :seq (goal-gone base-goal) :intent base-goal
                         :baseline premise-seq
                         :detail (str "the baseline at entry " premise-seq
                                      " was scoped for the goal at entry " base-goal
                                      ", retracted by entry " (goal-gone base-goal)
                                      " and not restated since")}

                        (retracted design-seq)
                        {:reason :design-retracted :seq (retracted design-seq)
                         :detail (str "the design at entry " design-seq
                                      " was retracted by entry " (retracted design-seq))}

                        ;; Above the premise clauses on purpose. A round that
                        ;; judged THIS design wrong has read the code against
                        ;; it; a question about the baseline underneath is the
                        ;; less specific answer and would bury the one somebody
                        ;; actually derived.
                        invalidated
                        {:reason :design-invalidated :seq invalidated
                         :detail (str "the review round at entry " invalidated
                                      " found this design invalid rather than its"
                                      " execution — a superseding design answers it")}

                        ;; ABOVE the premise clauses, and the order is the
                        ;; claim. A moved goal is the deeper fact: re-verifying
                        ;; the baseline underneath it answers a question nobody
                        ;; is asking any more, so reporting the premise first
                        ;; would send an author to re-establish footing for work
                        ;; whose point has changed. Below the two clauses that
                        ;; name a judgement about THIS design, for the reason
                        ;; those already give — somebody derived those.
                        (goal-moved goal-seq)
                        {:reason :goal-superseded :seq goal-seq
                         :replaced-by (goal-moved goal-seq)
                         :detail (str "the design serves the goal at entry " goal-seq
                                      ", which was superseded at entry "
                                      (goal-moved goal-seq) " after this design"
                                      " was written — it serves a goal nobody holds")}

                        ;; The same fact reached through the baseline. A survey
                        ;; is scoped FOR a goal, so a design standing on a
                        ;; survey whose goal moved is standing on a boundary
                        ;; drawn for something else.
                        ;;
                        ;; Root agreement does not answer this and cannot stand
                        ;; in for it. It asks which unit a record BELONGS to and
                        ;; it asks it on APPEND, so it makes the two edges one
                        ;; chain for records written under it and says nothing
                        ;; about the ledgers already on disk — where a design
                        ;; citing one goal over a survey scoped for another is a
                        ;; shape the boundary of the day admitted. Dropping this
                        ;; would hand such a design its standing back.
                        (goal-moved base-goal)
                        {:reason :premise-goal-superseded :seq premise-seq
                         :replaced-by (goal-moved base-goal)
                         :detail (str "the baseline at entry " premise-seq
                                      " was scoped for the goal at entry " base-goal
                                      ", superseded at entry " (goal-moved base-goal)
                                      " — the survey bounds an area chosen for a"
                                      " goal nobody holds")}

                        ;; An envisioned design cites no baseline by design: the stage reads the
                        ;; design itself, not a record of it (`nido.review.envision`).
                        (and (nil? premise-seq) (not (:envisioned design)))
                        {:reason :no-premise
                         :detail "the design cites no baseline"}

                        (:retracted-by premise)
                        {:reason :premise-retracted :seq (:retracted-by premise)
                         :replaced-by (:replaced-by premise)
                         :detail (str "the baseline at entry " premise-seq
                                      " was retracted by entry " (:retracted-by premise)
                                      (when-let [r (:replaced-by premise)]
                                        (str "; entry " r " corrects it")))}

                        ;; A survey re-surveyed after the design was written: the
                        ;; design stands on a reading its own survey no longer
                        ;; gives, and a superseding design cites the new one.
                        (:superseded-after premise)
                        {:reason :premise-superseded :seq premise-seq
                         :replaced-by (:superseded-after premise)
                         :detail (str "the baseline at entry " premise-seq
                                      " was re-surveyed at entry " (:superseded-after premise)
                                      ", after this design was written — the design"
                                      " stands on a reading nobody holds any more")}

                        ;; The workstream's own change landed after the survey this design
                        ;; rests on was taken — or after the survey it restates. Last: every
                        ;; clause above names a repair this one would only bury, and none of
                        ;; them is answered by a fresh survey alone.
                        pre-merge
                        {:reason :premise-predates-merge :seq premise-seq
                         :merged (:merged pre-merge) :surveyed (:surveyed pre-merge)
                         :detail (predates-merge-detail premise-seq pre-merge)})
              ;; What the design rests on of its survey, and how much of it the newest
              ;; clearance naming it records as confirmed by the design rounds against that
              ;; same survey. A clearance confirming against another survey confirms nothing
              ;; here; one recording no premises confirms none. A premise it records as out
              ;; of the code's reach is owed by no round: it is named, for the landing.
              derived     (derive-premises premise-rec)
              same-survey (let [p (:premises clearance)]
                            (when (and p (= premise-seq (get-in p [:baseline :seq]))) p))
              confirmed   (set (:confirmed same-survey))
              beyond      (set (:out-of-reach same-survey))
              unconfirmed (filterv (complement (some-fn confirmed beyond)) derived)
              buildable?  (and (nil? blocked) (or (some? approval) (some? clearance)))]
          ;; :blocked answers ONE question — what stops this design being
          ;; DECIDABLE — and the absence of a clearance is deliberately not in
          ;; it. The premise gate reads this before any round has run, and a
          ;; gate that refused an uncleared design would make the design round
          ;; unreachable. What wants both is :cleared? below, and every reader
          ;; that gates on the arc asks that.
          (cond-> {:live?       (nil? (retracted design-seq))
                   :premise     premise
                   :premises    {:derived      derived
                                 :confirmed    (filterv confirmed derived)
                                 :out-of-reach (filterv (every-pred beyond (complement confirmed)) derived)
                                 :unconfirmed  unconfirmed}
                   :approved-by (:seq approval)
                   ;; BESIDE :approved-by, never folded into it. `:decided?`
                   ;; goes on meaning `nothing blocks this and a person granted
                   ;; it`, true only on a ledger holding a grant. What places the
                   ;; work — `place`, a fork, a phase gate — asks :buildable?; what
                   ;; lands — `tasks/nido_land.clj` — and a review's :already-cleared
                   ;; ask :cleared?. Both may, because the append boundary admits a
                   ;; clearance only over a proceeding decision.
                   :cleared-by  (:seq clearance)
                   :decidable?  (nil? blocked)
                   :decided?    (and (nil? blocked) (some? approval))
                   ;; Nothing blocks it, and something said it may be built — its
                   ;; round's clearance, or a person's grant.
                   :buildable?  buildable?
                   ;; What lands, and what no round judges again: buildable, and every
                   ;; premise the design rests on confirmed by a clearance, or ruled by one
                   ;; out of the code's reach. A grant lets a design be built and does not
                   ;; stand in for either.
                   :cleared?    (and buildable? (empty? unconfirmed))}
            blocked (assoc :blocked blocked)))))))

(defn ^{:malli/schema [:=> [:cat :Ledger :map] :Standing]}
  of-design
  "Whether `design` — a stamped :design record — stands, and what stops it.

   :decidable? is the question the design round asks before it will judge:
   nothing retracts this design, the baseline it NAMES, or the goal under either,
   and nothing re-surveyed that baseline after the design was written. Whether a
   baseline round ever reviewed the survey is not asked: the design round checks
   what the design rests on of it.

   :buildable? adds that something said it may be built — the round's clearance,
   or a person's grant. :cleared? asks more of it: a clearance that records, against
   the cited survey's seq, every premise the design rests on (`model/premises`) as
   confirmed by the design rounds, or ruled by them out of the code's reach. A grant
   does not stand in for either, and a clearance recording no premises counts only
   for a design that has none. What lands, and what no round judges again, is
   :cleared?. :premises says which are derived, which confirmed, which out of reach —
   what the landing names for a person to vouch for, since no round can — and which
   still owed. :decided? is the grant alone.

   Supersession never blocks. A baseline corrected but not retracted still
   stands, and a design citing it is decidable. The correction is reported as
   :replaced-by, not enforced."
  [ledger design]
  (over-premises ledger design #(model/premises % design)))

;; ── one design's footing: the part of the ledger its standing reads ──────────

(def ^:private footing-kinds
  "The kinds whose entries place a design's footing, whichever design they name: the designs, what
   they are written over, what retracts one of these, the merges a survey is weighed against, and
   what a span is cut by — a :baseline-review only as the target that keeps its retraction in every
   span."
  #{:design :baseline :intent :retraction :merged :generation :baseline-review})

(def footed-kinds
  "Every kind of entry `of-design` weighs or reads off the index: an entry of another kind is no
   part of any footing."
  (into footing-kinds (:of-design weighs)))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map]] :map]}
  mark
  "The index row `row` of a footed kind with what its `entry` cites that `of-design` follows, and
   none of what it says: :about, the design an approval, a verdict, a clearance or a design is
   about; :premise and :goal, the baseline and the intent it is written over; :supersedes; and
   :retracted, what a retraction names. `entry` is nil when it does not read: :unread then, where
   that makes standing indeterminate, and a design that does not read is :about nothing."
  [row entry]
  (let [base (select-keys row [:seq :kind :at :retracts])
        at   (fn [k] (get-in entry [k :seq]))
        cite (case (:kind row)
               :design                            {:about (when entry (:seq row)) :premise (at :baseline) :goal (at :intent)}
               (:design-approved :design-cleared) {:about (at :design)}
               :design-verdict                    {:about (:design-seq entry)}
               :baseline                          {:supersedes (at :supersedes) :goal (at :intent)}
               :intent                            {:supersedes (at :supersedes)}
               :retraction                        {:retracted (at :retracts)}
               nil)]
    (cond-> (into base (filter (comp some? val)) cite)
      (and (nil? entry) (contains? (:of-design weighs) (:kind row))) (assoc :unread true))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  places?
  "Whether `mark` can move the footing of a design it is not about: every kind but an approval, a
   verdict and a clearance, and any entry that does not read, which every design fails closed on."
  [mark]
  (boolean (or (:unread mark) (contains? footing-kinds (:kind mark)))))

(defn- chain-ids
  "The :supersedes chain each seq the marks of one kind write or cite belongs to, named by the
   lowest seq in it: two records are of one chain when citations join them, in whichever order they
   were written, so every record `replacement` can reach from one is in its chain, and every one its
   own chain reaches back to."
  [marks]
  (reduce (fn [ids {n :seq by :supersedes}]
            (let [a (get ids n n) b (if by (get ids by by) a)
                  lo (min a b) hi (max a b)
                  ids (if (and (not= lo hi) (contains? ids hi)) (update-vals ids #(if (= hi %) lo %)) ids)]
              (cond-> (assoc ids n lo) by (assoc by lo))))
          {} marks))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:sequential :map]]}
  chains
  "The :supersedes chains of `marks`, all baselines or all intents: each as its name (`:chain`) and
   its marks, oldest first."
  [marks]
  (let [ids (chain-ids marks)]
    (for [[c ms] (group-by (comp ids :seq) marks)]
      {:chain c :marks (vec (sort-by :seq ms))})))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:sequential :map]]}
  footings
  "What each design of the current span rests on, from the workstream's marks that place one
   (`places?`): the names of the baseline chain its premise is in and of the goal chains of its own
   goal and of its premise's (:premise-chain :goal-chain :base-goal-chain, 0 where it cites none),
   and in :rows the other marks its standing reads — the retractions naming it, its premise or
   either goal, the newest merge before it, the generation openings and every entry that does not
   read, with what a retraction among them names. A chain is named and not held, so a footing
   changes only with what places that design. A design that does not read has none."
  [marks]
  (let [marks    (sort-by :seq marks)
        by-seq   (into {} (map (juxt :seq identity)) marks)
        of       (group-by :kind marks)
        b-chain  (chain-ids (:baseline of))
        i-chain  (chain-ids (:intent of))
        naming   (group-by :retracted (:retraction of))
        shared   (filter #(or (:unread %) (= :generation (:kind %))) marks)
        chain    (fn [ids n] (if n (get ids n n) 0))]
    (for [{d :seq :keys [about premise goal]} (ledger/current-span marks)
          :let  [m (by-seq d)]
          :when (and (= :design (:kind m)) about)
          :let  [base-goal (let [p (by-seq premise)] (when (= :baseline (:kind p)) (:goal p)))
                 merged    (last (take-while #(< (long (:seq %)) (long d)) (:merged of)))
                 named     (mapcat naming (distinct (remove nil? [d premise goal base-goal])))
                 rows      (cond->> (concat shared named) merged (cons merged))
                 targets   (keep #(by-seq (:retracts %)) (filter #(= :retraction (:kind %)) rows))]]
      {:design-seq      d
       :premise-chain   (chain b-chain premise)
       :goal-chain      (chain i-chain goal)
       :base-goal-chain (chain i-chain base-goal)
       :rows            (into [] (map val) (into (sorted-map) (map (juxt :seq identity)) (concat rows targets)))})))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :int [:sequential :map] [:sequential :string] :any] [:maybe :Standing]]}
  of-design-on
  "`of-design` of the design at `design-seq` of workstream `ws-id` of `project`, over the ledger its
   footing makes: `marks`, in any order, the footing's :rows, the marks of the chains it names and
   the marks about the design. `premises` are the claims it rests on (`model/premises` of its survey
   and it), which only those two records decide. `entry` answers a mark's parsed entry, stamped,
   and is asked only for the design and what is about it; of a baseline, an intent and a retraction
   `of-design` then reads the citation alone, which its mark holds. nil when the design does not
   read."
  [project ws-id design-seq marks premises entry]
  (let [rows    (into (sorted-map) (map (juxt :seq identity)) marks)
        cited   (fn [{:keys [supersedes goal retracted] :as m}]
                  (cond-> (select-keys m [:seq :at])
                    supersedes (assoc :supersedes {:seq supersedes})
                    goal       (assoc :intent {:seq goal})
                    retracted  (assoc :retracts {:seq retracted})))
        whole?  (fn [m] (not (#{:baseline :intent :retraction} (:kind m))))
        weighed (conj (:of-design weighs) :design)
        by-kind (reduce (fn [acc {:keys [kind unread] :as m}]
                          (if (and (weighed kind) (not unread))
                            (if-let [e (if (whole? m) (entry m) (cited m))] (update acc kind conj e) acc)
                            acc))
                        (zipmap weighed (repeat [])) (vals rows))
        l       (ledger/handed project ws-id (vec (vals rows)) by-kind)]
    (when-let [d (ledger/entry-at l :design design-seq)]
      (over-premises l d (constantly (vec premises))))))

(defn ^{:malli/schema [:=> [:cat :Ledger :int] [:maybe :map]]}
  proceeding-decision
  "The newest decision round naming design `design-seq`, stamped, when it lets the design proceed
   (`report/proceeds?`); nil when it does not or no round named it. A round that does not read names
   nothing, so the newest that reads answers."
  [ledger design-seq]
  (when-let [round (ledger/newest-where ledger :design-decision #(= design-seq (:design-seq %)))]
    (when (report/proceeds? round) round)))

(defn ^{:malli/schema [:=> [:cat :Ledger :map] :map]}
  of-baseline
  "Whether `baseline` — a stamped :baseline record — still stands, and whether a
   review found it sufficient: :verified? is both — a round found it sufficient at
   exactly this number, nothing retracts it, and the goal it was scoped for is
   neither retracted nor replaced since. :sufficient? is the review alone, and
   NOTHING ON THE ARC ROUTES ON IT: a design is written over a survey whether or not
   any baseline round reviewed it, and the design round checks what it rests on. What
   the arc reads here is :blocked — the survey's own goal moved or retracted, or the
   survey retracted.

   The baseline rung's own reading of the fact `of-design` reaches through its
   premise, by the same walk. It is asked of the baseline because the case that
   needs it has no design to ask: a goal replaced after its survey was verified
   leaves the arc owing a design, and the append boundary refuses every design
   over that survey, and every review of it — either would stand on the
   replaced goal through it. So :verified? stops counting the sufficient
   verdict, and :blocked says why. What re-opens is the survey, not its
   verification: a reader that routes on :verified? alone asks for the one
   review nothing may write.

   :blocked's :replaced-by is the live goal, and it is the citation a baseline
   written under the amended goal carries; its :baseline is the survey that one
   `:supersedes`. Whoever writes that survey reads both here rather than taking
   the newest intent, which is the recency the intent citation exists to refuse.
   `reentry` sends the arc back to the baseline rung on its :blocked; the card's
   `verified` is `baseline-verified?`, its :verified?.

   Fails closed like `of-design`: a review or an intent the index claims and
   nobody can parse leaves verification indeterminate, never granted."
  [ledger baseline]
  (if (nil? (:entries ledger))
    {:indeterminate? true :verified? false
     :blocked {:reason :no-workstream :detail (str "no workstream " (:id ledger))}}
    (let [revs (readable ledger :baseline-review)
          ins  (readable ledger :intent)
          rs   (readable ledger :retraction)
          bls  (readable ledger :baseline)]
      (if (some #{::unreadable} [revs ins rs bls])
        {:indeterminate? true :verified? false
         :blocked {:reason :unreadable-ledger
                   :detail (str "an entry standing depends on could not be read on "
                                (:id ledger) " — standing cannot be derived, so nothing "
                                "may proceed on it")}}
        (let [retracted   (retraction-index rs)
              seq-n       (:seq baseline)
              goal-seq    (get-in baseline [:intent :seq])
              goal        (goal-unseated retracted ins goal-seq seq-n)
              sufficient? (boolean
                           (some #(and (= seq-n (:baseline-seq %))
                                       (report/review-holds? %))
                                 revs))
              pre-merge   (post-merge-on-pre-merge ledger baseline seq-n)
              blocked     (cond
                            ;; A retracted goal first, as in `of-design`: a
                            ;; survey written now would be scoped for a goal
                            ;; still retracted, so restating it is the repair
                            ;; the survey's own retraction waits on.
                            (:retracted-by goal)
                            {:reason :goal-retracted :seq (:retracted-by goal)
                             :intent goal-seq :baseline seq-n
                             :detail (str "the baseline at entry " seq-n
                                          " was scoped for the goal at entry " goal-seq
                                          ", retracted by entry " (:retracted-by goal)
                                          " and not restated since")}

                            ;; The survey itself found untrue. Its correction,
                            ;; if one was written, is what to start from.
                            (retracted seq-n)
                            {:reason :premise-retracted :seq (retracted seq-n)
                             :baseline seq-n
                             :replaced-by (replacement bls seq-n)
                             :detail (str "the baseline at entry " seq-n
                                          " was retracted by entry " (retracted seq-n))}

                            (:replaced-by goal)
                            {:reason :goal-superseded :seq goal-seq
                             :replaced-by (:replaced-by goal)
                             ;; What the survey under the amended goal
                             ;; `:supersedes` — the two citations it carries are
                             ;; both read here, never taken from recency.
                             :baseline seq-n
                             :detail (str "the baseline at entry " seq-n
                                          " was scoped for the goal at entry " goal-seq
                                          ", superseded at entry " (:replaced-by goal)
                                          " — a baseline under the amended goal cites"
                                          " entry " (:replaced-by goal))}

                            ;; Last, as in `of-design`: a moved goal or a false survey is the
                            ;; deeper repair, and a fresh survey written for it answers this too.
                            pre-merge
                            {:reason :survey-predates-merge :seq seq-n :baseline seq-n
                             :merged (:merged pre-merge) :surveyed (:surveyed pre-merge)
                             :detail (predates-merge-detail seq-n pre-merge)})]
          (cond-> {:seq         seq-n
                   :sufficient? sufficient?
                   :verified?   (and sufficient? (nil? blocked))}
            blocked (assoc :blocked blocked)))))))

(defn ^{:malli/schema [:=> [:cat :Ledger :map] :map]}
  of-intent
  "Whether `intent` — a stamped :intent record — is still a goal work may rest
   on. {:live? true} unless a retraction names it; retracted, :blocked says so,
   as :goal-superseded, naming the replacement, when the goal was restated after
   the retraction, and as :goal-retracted when it was not.

   Asked where nothing cites the goal yet — a workstream with an intent and no
   survey — which is the one place its retraction has no record to unseat and
   would otherwise go unread. Fails closed like the other two."
  [ledger intent]
  (if (nil? (:entries ledger))
    {:indeterminate? true :live? false
     :blocked {:reason :no-workstream :detail (str "no workstream " (:id ledger))}}
    (let [rs  (readable ledger :retraction)
          ins (readable ledger :intent)]
      (if (some #{::unreadable} [rs ins])
        {:indeterminate? true :live? false
         :blocked {:reason :unreadable-ledger
                   :detail (str "an entry standing depends on could not be read on "
                                (:id ledger) " — standing cannot be derived, so nothing "
                                "may proceed on it")}}
        (let [retracted (retraction-index rs)
              seq-n     (:seq intent)]
          (if-let [r (retracted seq-n)]
            {:live? false
             :blocked (if-let [by (let [by (replacement ins seq-n)] (when (answers? by r) by))]
                        {:reason :goal-superseded :seq seq-n :replaced-by by
                         :detail (str "the goal at entry " seq-n " was retracted by entry "
                                      r " and restated at entry " by)}
                        {:reason :goal-retracted :seq r :intent seq-n
                         :detail (str "the goal at entry " seq-n " was retracted by entry "
                                      r " and not restated since")})}
            {:live? true}))))))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:set :string]]}
  open-findings
  "The ids of the newest findings round's items that no later :findings-resolved for that round
   names. Empty when there is no round, or every item of it was resolved.

   What a findings round still owes, read off the ledger: the round is an immutable entry, and
   each resolution is another, so this is a difference of two sets of records and holds nothing
   that could drift from them. Only the newest round counts — a round is filed on a landed change,
   and a newer one supersedes what the older asked of the same work.

   Throws, :reason :unreadable-ledger, when a findings or resolution entry the
   index claims cannot be read: dropping an unreadable newest round would revive
   the one it superseded, and dropping a resolution would re-open what it closed,
   so there is no set this could return that is not a guess."
  [ledger]
  (let [rows   (:entries ledger)
        rounds (if rows (readable ledger :findings) [])
        rs     (if rows (readable ledger :findings-resolved) [])]
    (when (some #{::unreadable} [rounds rs])
      (throw (ex-info (str "a findings entry could not be read on " (:id ledger)
                           " — what its newest round owes cannot be derived")
                      {:reason :unreadable-ledger :project (:project ledger) :ws-id (:id ledger)})))
    (if-let [round (last rounds)]
      (let [resolved (into #{}
                           (comp (filter #(and (> (:seq %) (:seq round))
                                               (= (:round %) (:round round))))
                                 (mapcat :items))
                           rs)]
        (into #{} (comp (map :id) (remove resolved)) (:items round)))
      #{})))

(def lifecycle-stages
  "The stage keywords the board groups by. A stage choice — a :stage-set or :reopened entry —
   places a workstream ONLY when it names one of these (`chosen-stage`); a choice of any other
   stage hands the band back to where status places the work. :incoming is the pre-triage queue
   stage (session-less, awaiting a human promote/dismiss). :shipping is the merge-pipeline stage
   (chosen by the ship handler, never derived)."
  #{:incoming :triage :ready :in-progress :shipping :done})

(def ^:private stage-carried-by
  "Per chosen stage, the kinds that record that choice being carried out rather than the work
   moving past it, so a choice and the act it starts are one stage."
  {:shipping #{:ship-submitted}})

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :map]]}
  newest-choice
  "The newest stage choice on the workstream — its :stage-set or :reopened — as `{:seq n :stage s}`,
   or nil when none was made. Read by its :seq: one whose payload no longer reads chooses nothing
   (:stage nil), rather than an older choice it replaced."
  [ledger]
  (when-let [{:keys [kind seq]} (last (filter #(#{:stage-set :reopened} (:kind %)) (:entries ledger)))]
    {:seq seq :stage (:stage (ledger/entry-at ledger kind seq))}))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :keyword]]}
  chosen-stage
  "The board stage a person or nido chose for the workstream, while that choice still says where
   the work is; nil when none was chosen, the choice names no board stage (a marker stage hands
   the answer back to the position), or work has been recorded since.

   A choice says where the work stood WHEN it was made, so work recorded after it moves it on: a
   workstream put at :ready that has since been blocked or published is not Ready. Not work: a
   status entry, a record that carries the choice out (the ship lane chooses :shipping, then
   records the shipment it started), a :note (an account — notion-sync writes one to explain each
   stage it sets) or an :issue (where the work came from; the backfill appends it after a stage
   chosen long before it). The choice is `newest-choice`."
  [ledger]
  (let [move    (newest-choice ledger)
        chosen  (:stage move)
        carries (get stage-carried-by chosen #{})
        worked  (:seq (last (remove #(or (ledger/status-kinds (:kind %)) (carries (:kind %))
                                         (#{:note :issue} (:kind %)))
                                    (:entries ledger))))]
    (when (and move
               (contains? lifecycle-stages chosen)
               (or (nil? worked) (> (:seq move) worked)))
      chosen)))

(defn ^{:malli/schema [:=> [:cat :Ledger :keyword] :boolean]}
  ever-chose?
  "Whether a person or nido ever chose `stage` for the workstream — a :stage-set or :reopened
   naming it, whatever came after. Where a choice still holds is `chosen-stage`; this is whether
   it was ever made, which is what tells work that was started once from work never started."
  [ledger stage]
  (boolean (some #(= stage (:stage %))
                 (concat (ledger/of-kind ledger :stage-set)
                         (ledger/of-kind ledger :reopened)))))

(def verdict-kinds
  "The reports a person accepts or dismisses: a Notion triage, a Slack proposal, and a Slack
   thread's verdict. Each is answered by the same :triage-accepted, which cites the report's :seq
   whatever its kind — except a thread's, which is never accepted on its own workstream: its
   tickets are, each on theirs."
  #{:triage :proposed-ticket :proposed-tickets})

(defn ^{:malli/schema [:=> [:cat :Ledger] :int]}
  restored-at
  "The :seq of the newest :reopened that undid a dismissal, or 0: what was recorded before it
   was set aside by the person who dismissed it, and restoring returns the ticket to triage as it
   was before anyone looked at it. A reopen undoes a dismissal when the close it follows was a
   :dismissed; read by :seq, so an unreadable close undoes nothing."
  [ledger]
  (or (->> (:entries ledger)
           (filter #(#{:closed :reopened} (:kind %)))
           (partition 2 1)
           (keep (fn [[c r]]
                   (when (and (= :closed (:kind c)) (= :reopened (:kind r))
                              (= :dismissed (:outcome (ledger/entry-at ledger :closed (:seq c)))))
                     (:seq r))))
           last)
      0))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :map]]}
  verdict
  "The newest verdict report on the workstream as `{:seq n :kind k :accepted? bool}` — accepted
   when a :triage-accepted cites that :seq — or nil when it holds none that stands and nobody
   accepted the ticket. A ticket accepted as reported, by an acceptance citing no report, with no
   report written since, is `{:accepted? true}` with no :seq.

   A verdict or acceptance recorded before a dismissal that was later restored does not stand
   (`restored-at`): the next triage writes the one that counts.

   Found on the index rather than by parsing: a triage written as markdown before reports were
   typed parses as nothing, and its number is still what an acceptance would have cited."
  [ledger]
  (let [since    (restored-at ledger)
        newest   (last (filter #(and (verdict-kinds (:kind %)) (> (:seq %) since)) (:entries ledger)))
        accepted (filter #(> (:seq %) since) (ledger/of-kind ledger :triage-accepted))]
    (cond
      newest
      {:seq       (:seq newest)
       :kind      (:kind newest)
       :accepted? (boolean (some #(= (:seq newest) (:triage-seq %)) accepted))}

      (some #(nil? (:triage-seq %)) accepted)
      {:accepted? true})))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :string]]}
  person-started-at
  "When a person last started the workstream, as the ISO instant its ledger stamped — its
   :activated entry, or a :stage-set or :reopened choosing :in-progress by :person, whichever is
   newest — or nil when no person ever did. What a conductor reads, beside a typed prompt, as a
   person's grant to conduct. A choice whose payload no longer reads is no start; nido's own
   choices (a Notion sync's) never are."
  [ledger]
  (let [person-start? (fn [{:keys [kind seq]}]
                        (or (= :activated kind)
                            (let [p (ledger/entry-at ledger kind seq)]
                              (and (= :person (:by p)) (= :in-progress (:stage p))))))]
    (->> (:entries ledger)
         (filter #(#{:activated :stage-set :reopened} (:kind %)))
         reverse
         (filter person-start?)
         first
         :at)))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :map]]}
  newest-findings
  "The newest findings round filed on the workstream, as written, or nil when none was. Throws,
   :reason :unreadable-ledger, when the index claims a round that cannot be read — the round
   number and the phase it belongs to are what its next round and its settling are derived from."
  [ledger]
  (let [rounds (readable ledger :findings)]
    (when (= ::unreadable rounds)
      (throw (ex-info (str "a findings entry could not be read on " (:id ledger))
                      {:reason :unreadable-ledger :project (:project ledger) :ws-id (:id ledger)})))
    (last rounds)))

;; ── QA: the plan the change is walked against, and what its walks say ───────────────────────

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :map]]}
  newest-build
  "The index row of the newest record of the change being built — a kind
   `report/build-kinds` names — or nil when nothing was built. What a review is judged after and a
   QA walk observes: one built since withdraws both."
  [ledger]
  (last (filter #(contains? report/build-kinds (:kind %)) (:entries ledger))))

(defn ^{:malli/schema [:=> [:cat :Ledger [:maybe :map] :any] :map]}
  qa*
  "The QA reading of a workstream, given a ledger holding its current span, its QA yardstick
   `yardstick` (what its plans cite — `qa-yardstick`, or nil) and
   whether its project declares :qa — `declared?`, which the caller reads off the registry,
   because standing reads no registry.

   {:state s :plan <seq> :surface :product|:none :walks [<seq> …] :earlier [<seq> …]}. The plan
   it stands on is the newest :qa-plan citing that yardstick, in every state, and there is
   none when no plan cites it — then :plan and :surface are absent. :walks are that plan's walks
   recorded after the newest build (`newest-build`): a walk observes the build it follows, so one
   recorded before a later build says nothing about the change as it stands. Of those, the NEWEST
   decides: a re-walk of the same build supersedes the walks before it, which stay named in :walks
   as what was found on the way. :earlier names the plan's walks recorded before that build — what
   a report says was found before the last change — and never enters the state. The state is:

     :off             the project declares no :qa
     :not-applicable  the plan is :none — whatever earlier plans or walks say
     :owed            no plan, or no walk of it since the newest build
     :passed          the newest walk since the newest build passed every step
     :failed          the newest walk since the newest build has a step not :pass

   FAILS CLOSED like the rest of standing: where the index claims a plan, or a walk of a :product
   plan, that cannot be read, the reading is :owed with :indeterminate? and :blocked
   {:reason :unreadable-ledger} — never :passed or :not-applicable from the records that remain,
   since the one dropped may be the failed walk or the newest plan. The plan it then names is the
   newest readable one only where the plans all read; otherwise none.

   Derived on every read from the plans, the walks and the builds, and stored nowhere. Every
   reader of a workstream's QA — the fold, the arc, show, the brief — asks this, and takes the
   plan from it."
  [ledger yardstick declared?]
  (let [plans (readable ledger :qa-plan)
        plan  (when (and yardstick (not= ::unreadable plans))
                (->> plans (filter #(= yardstick (select-keys % [:design :recipe :batch]))) last))
        built (or (:seq (newest-build ledger)) 0)
        all   (when (= :product (:surface plan))
                (let [ws* (readable ledger :qa-walk)]
                  (if (= ::unreadable ws*)
                    ws*
                    (filter #(= (:seq plan) (get-in % [:plan :seq])) ws*))))
        lost? (and declared? (or (= ::unreadable plans) (= ::unreadable all)))
        all   (if (= ::unreadable all) [] all)
        walks (filter #(> (:seq %) built) all)
        early (remove #(> (:seq %) built) all)
        state (cond
                (not declared?)               :off
                lost?                         :owed
                (= :none (:surface plan))     :not-applicable
                (empty? walks)                :owed
                (report/walk-passed? (last walks)) :passed
                :else                         :failed)]
    (cond-> {:state state :walks (mapv :seq walks) :earlier (mapv :seq early)}
      plan  (assoc :plan (:seq plan) :surface (:surface plan))
      lost? (assoc :indeterminate? true
                   :blocked {:reason :unreadable-ledger
                             :detail (str "a QA plan or walk could not be read on " (:id ledger)
                                          " — its QA cannot be derived, so it reads owed")}))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  born-scratch?
  "Whether the workstream was born a one-off: its ledger holds the :scratch entry birth appends.
   A ref-less workstream without one — a described intent waiting for its agent — was not."
  [w]
  (boolean (some #(= :scratch (:kind %)) (:entries w))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :boolean]}
  drain?
  "Whether the workstream is a drain: its ledger holds a :drain birth entry."
  [ledger]
  (boolean (some #(= :drain (:kind %)) (:entries ledger))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :boolean]}
  slice?
  "Whether the workstream is a drain's slice: its ledger holds a :slice birth entry."
  [ledger]
  (boolean (some #(= :slice (:kind %)) (:entries ledger))))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :map]]}
  governing-design
  "The design that governs the workstream, stamped — the one `ledger/current-design` names over the
   current span — or nil when the span holds none or it does not read."
  [ledger]
  (some->> (ledger/current-design ledger) (ledger/cited ledger)))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :map]]}
  qa-yardstick
  "What the workstream's QA plans cite and its QA reading counts them by, over its whole ledger: for
   a drain slice its batch, {:batch {:plan p}} — the plan it was started from — so a newer recipe
   version, method under the same claim, withdraws nothing; for every other workstream its governing
   design, {:design {:seq n}}; nil when it has neither. A slice's yardstick is never a :design."
  [ledger]
  (if (slice? ledger)
    (some->> (first (ledger/of-kind ledger :slice)) :plan (hash-map :plan) (hash-map :batch))
    (some->> (governing-design ledger) :seq (hash-map :seq) (hash-map :design))))

;; ── what a person said of the whole workstream ───────────────────────────────

(def closure-kinds
  "The kinds whose newest says whether a workstream stands settled (`closure`)."
  [:closed :reopened :phase-gate])

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :map]]}
  closure
  "How the ledger says the workstream stands settled: the newest :closed entry, unless a
   :reopened or a :phase-gate came after it — then nil, since opening the next phase is a reopen
   by definition. Nil for a workstream that does not exist.

   The newest close is read by its :seq, and when it cannot be read the answer is still closed —
   `{:seq n :unreadable? true}`, with no outcome — never an older close's payload, which would
   report an outcome the workstream has since moved past."
  [ledger]
  (let [newest (last (filter #(some #{(:kind %)} closure-kinds) (:entries ledger)))]
    (when (= :closed (:kind newest))
      (or (ledger/entry-at ledger :closed (:seq newest))
          {:seq (:seq newest) :unreadable? true}))))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe [:enum :activated :deactivated]]]}
  activation
  "The kind of the newest :activated or :deactivated entry on the ledger — whether a person's
   last word on nido's recipe was to run it or to stop it — or nil when neither was ever said."
  [ledger]
  (->> (:entries ledger) (filter #(#{:activated :deactivated} (:kind %))) last :kind))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :map]]}
  pause
  "The person's standing pause: the newest :paused entry's index row when no :resumed came
   after it, else nil. A pause is a person's deliberate choice not to push the workstream forward
   for now — never something nido infers."
  [ledger]
  (let [p (->> (:entries ledger) (filter #(#{:paused :resumed} (:kind %))) last)]
    (when (= :paused (:kind p)) p)))

(def ^:private grant-spent-by
  "The ledger kinds whose append spends each grantable act (report/grantable-kinds): :intent is
   spent by the goal amendment the seat appends; :merge by the landing's :merged — whoever
   records it, the merge poller included — so one grant is one landing, however many times a
   seat must enqueue before a queue takes it — and by a :sent-back, the person's word taking the
   candidate they granted back for rework."
  {:intent #{:intent}
   :merge  #{:merged :sent-back}})

(defn ^{:malli/schema [:=> [:cat :Ledger] [:sequential [:map [:kind :keyword] [:seq :int]]]]}
  unspent-grants
  "The grants a person gave the workstream's sessions that are still unspent, oldest
   first, each as its act (:kind) and the :seq of the entry that gave it: the :grants of its
   :blocker-answered and :grant entries that are the person's own acts — not an answer nido
   recorded for an act (:act), an entry nido wrote (:by :nido), or a grant a design round carried
   forward (:carried) — each unspent until an entry of its act's spending kind follows it. No
   text is read for a grant. The one reading of a grant's spending: the conductor's refusal and
   instruction and the pipeline's position all read it here."
  [ledger]
  (->> (for [a (mapcat #(ledger/of-kind ledger %) [:blocker-answered :grant])
             :when (and (not (:act a)) (not= :nido (:by a)) (not (:carried a)))
             k (:grants a)
             :let [spent-by (grant-spent-by k)]
             :when (and spent-by
                        (not-any? #(> (:seq %) (:seq a)) (mapcat #(ledger/of-kind ledger %) spent-by)))]
         {:kind k :seq (:seq a)})
       (sort-by :seq)
       vec))
