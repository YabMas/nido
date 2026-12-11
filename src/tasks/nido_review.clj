(ns tasks.nido-review
  "bb-task entrypoints for the three judgment loops — over a baseline record,
   over a design record, and over a branch diff. All three drive the same engine
   inside a live terminal frontend and append the run to its loop stream in the core.

   The two record loops share `record-loop-cmd*` and differ in four values: the
   pipeline, the finding identity, what each terminal status asks of the reader,
   and whether there is anything to hand over at the end. The diff loop keeps its
   own command because what it does after the engine stops — the design verdict,
   the ledger event, the queued analysis — has no counterpart before there is
   code.

   See docs/superpowers/specs/2026-06-30-review-tui-frontend-design.md."
  (:require
   [nido.core.replica :as replica]
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.control :as control]
   [nido.coordinator.daemon.pid :as daemon-pid]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.report :as creport]
   [nido.coordinator.report.model :as claim-model]
   [nido.design.check :as design-check]
   [nido.review.analysis :as analysis]
   [nido.review.launch :as launch]
   [nido.review.frontend :as frontend]
   [nido.review.layers :as layers]
   [nido.review.pass :as pass]
   [nido.review.prompts :as prompts]
   [nido.review.record :as record]
   [nido.review.loop :as rloop]
   [nido.review.provenance :as provenance]
   [nido.review.reconcile :as reconcile]
   [nido.review.render :as render]
   [nido.review.retreat :as retreat]
   [nido.review.settled :as settled]
   [nido.review.stages :as stages]
   [nido.review.report :as report]
   [nido.review.tree :as tree]
   [nido.review.verdict :as verdict]
   [nido.core.client :as client]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.config :as config]
   [nido.platform.core :as pcore]
   [nido.platform.process :as nprocess]
   [nido.platform.task-args :as task-args])
  (:import
   [java.time Instant]))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  exit-code
  "CLI exit code for a terminal review status. A run that produced no review at
   all is the only failure — whether the review broke or no reviewer could be
   run; escalated is a reported outcome, not an error."
  [status]
  (if (#{:review-failed :reviewer-unavailable
         ;; `no-yardstick`'s refusals. A run that never started produced no
         ;; review either, and the caller most likely to read this is a driver
         ;; deciding whether the stage it asked for happened — which for these
         ;; it did not, and no report was written for it to find out from.
         :no-design-record :design-delivered :no-workstream
         ;; `recently-unavailable`'s refusal, on the same ground.
         :reviewer-recently-unavailable
         ;; `run-clock`'s: a core turn with too little left to run one round.
         :turn-deadline} status)
    1 0))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  refused-repairs
  "The repairs the stack refused that the run is still holding, one row per
   layer, oldest first.

   Off `:carry` rather than off the terminal ctx. A ctx is rebuilt every round,
   so `:rolled-back` on it is the last round's alone — and the run this was
   written for refused a repair in round 1 and converged in round 2, which is
   precisely the shape where the terminal ctx holds nothing. The carry drops a
   layer whose findings a later round settled, so what is left is the refusals
   still standing over findings still open.

   Trimmed to what the ledger's closed schema admits. The fixer's own account is
   not among it and is on the report's fix phase instead: `:commit` is the
   repair as it stood before `jj op restore` put it back, and `jj show` on it is
   the edit rather than a claim about the edit."
  [final]
  (->> (vals (get-in final [:carry :rolled-back] {}))
       (sort-by (juxt #(or (:since %) 0) #(str (:layer %))))
       (mapv (fn [{:keys [layer since commit conflicted findings]}]
               (cond-> {:conflicted (vec conflicted)
                        :handed (into [] (comp (map :id) (remove nil?) (map str))
                                      findings)}
                 layer       (assoc :layer (str layer))
                 (int? since) (assoc :round since)
                 commit      (assoc :commit (str commit)))))))

(defn- launch-failures
  "The layers whose last fixer launch never started, as the ledger's closed
   schema admits them — see `stages/unstarted-fixers`. Off the carry, like
   `refused-repairs`, because a ctx holds only the round it ended in."
  [final]
  (mapv (fn [{:keys [layer round exit-code handed]}]
          (cond-> {:round round :handed (mapv str handed)}
            layer          (assoc :layer (str layer))
            (int? exit-code) (assoc :exit-code exit-code)))
        (stages/unstarted-fixers (get-in final [:carry :fixer-launches]))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  review-event
  "Pure: build a :review ledger payload from the loop's terminal value `final`
   ({:status :findings :history}) and the folded review `report`
   ({:summary :target}).

   The remaining findings are carried whole, not just counted. The count was the
   entry's only account of what a run left behind, and a count cannot be acted
   on: a run that ends with one parked finding — the case where the loop is
   explicitly asking a human for a decision — recorded that request as the
   integer 1, with the request itself reachable only inside the loop's report.

   `:fix-attempts` and `:defects-settled` are two different questions: how much
   repair work the run dispatched, and how many defects came off the branch
   because of it. A handle handed out in three rounds is three attempts and at
   most one defect, so the first can be nearly double the second — and only the
   second has a later reviewer's silence behind it.

   `:remaining-handed` says how many of the remaining a fixer already landed a
   repair for that no round checked. It overlaps `:fix-attempts`, and stating the
   overlap is the point: without it a run reads as `1 dispatched · 11 remaining`
   out of eleven findings, and the arithmetic is only wrong until you know one
   finding is in both numbers.

   `:targets-reviewed` and `:targets-skipped` say how much of the stack the
   verdict above is a verdict ON. A skipped target was converged in an earlier
   run and not re-opened, so a `clean` over three of eight targets and one over
   all eight are the same status and very different evidence.

   `:remaining-parked` splits the rest of it. A remainder is one of three
   things and they ask opposite things of whoever picks it up: a park is a
   question only a human can answer, a handed finding needs checking, and what
   is left is work the run was cut off before it reached. A run that STOPS on a
   park reported that question in the same integer as the fixes it never got
   to.

   `:kept` is the other half, and it is not part of the remainder at all: a
   declined defect and a deviated claim were DECIDED, so nobody owes anything
   and `:findings-remaining` does not count them. They still have to be written
   down — a decision to ship a known defect is the kind a record exists to hold
   — so they go in their own list, under their own count.

   `:drift` and `:reshaped` are what the run did and had done to it, and the
   entry is where they have to be durable: the workstream's reader reads its ledger, not the
   loop's report, and both facts were reachable only inside that report. A
   `workspace-drifted` entry named neither revision, and a run that folded two
   layers reported no work at all about a branch it had rewritten.

   `:errored` is the phase a throw ended the run in and what the throw said.
   Every count above is read off the round as far as it got, so on such a run
   they say how far that was, and this says why it went no further — the one
   thing a reader needs before deciding whether to re-run, and otherwise
   reachable only inside the loop's report.

   `:standing` is what the terminal warden knew was open and was handing to
   nobody — no finding covers it, so it appears in no other list here, and until
   the warden had a slot for it the only copy was a sentence in a run dir that
   is routinely reclaimed. It is not part of `:findings-remaining`: nothing was
   raised, ruled or dispatched, and counting it would claim the loop had an
   answer it declined to give. The one exception is an inherited row the last
   round could place on no layer, which is in `:open` and counted, and is named
   here as well because no reviewer was handed it.

   `:open` also carries what the LAST run left owed that this one never answered,
   each row marked `:inherited`. Without it a run whose reviewers were handed a
   prior obligation and said nothing about it writes an entry holding nothing —
   and that entry is the whole of what the run after gets, so the obligation
   disappears at the first quiet run rather than at the run that settled it.
   The list is `verdict/owed-rows`, which the analysis payload counts too.

   `:inherited-answered` is each of those rows a reviewer of this run answered repaired, with the
   evidence: it is why the row is not in `:open`, and without it a row settled by a reading leaves
   the ledger with `defects-settled 0` and nothing saying who closed it."
  [final report]
  (let [refused  (refused-repairs final)
        unstarted (launch-failures final)
        open     (verdict/owed-rows final)
        kept     (verdict/ledger-findings #{} (verdict/kept-across-run final))
        repaired (count (filter :handed open))
        parked   (count (filter #(= :park (:disposition %)) open))
        cover    (report/coverage report)
        ;; Narrowed to what the ledger's closed schema admits. The phase entry
        ;; also carries the warden's handle and the finding's kind, which are
        ;; the report's business — this list exists to say the stack moved.
        reshaped (mapv #(select-keys % [:round :outcome :title :lower :upper :file])
                       (report/applied-reshapes report))
        ;; Through the report's `:reason` rather than off the terminal ctx, so
        ;; the entry, the artifact and the analysis payload are three readings
        ;; of one value — `report/stopped-on` — and cannot disagree about what
        ;; the run left behind.
        standing (get-in report [:reason :standing])
        errored  (report/errored report)
        stood-in (report/stood-in report)
        made     (verdict/settled-the-loop-made final)
        ;; Which content the run ended over, per layer, for the next run to read its stack
        ;; against — the one fact a report comparison needed that no entry kept.
        layers   (stages/layer-identities final)]
    (cond-> {:format             :review-report
             :status             (:status final)
             :base               (get-in report [:target :base])
             :base-rev           (get-in report [:target :base-rev])
             :rounds             (or (get-in report [:summary :rounds]) 0)
             :fix-attempts       (or (get-in report [:summary :fix-attempts]) 0)
             :defects-settled    (count (verdict/settled-by-fixing final))
             :findings-remaining (count open)}
      (:run-id report) (assoc :run-id (str (:run-id report)))
      (seq open)      (assoc :open open)
      (seq (get-in final [:carry :inherited-answers]))
      (assoc :inherited-answered (report/answered-rows (get-in final [:carry :inherited-answers])))
      (seq layers)    (assoc :layers layers)
      (seq kept)      (assoc :kept kept :findings-kept (count kept))
      (seq made)      (assoc :defects-introduced (count made))
      (pos? repaired) (assoc :remaining-handed repaired)
      (pos? parked)   (assoc :remaining-parked parked)
      ;; Both or neither, and `0 skipped` is worth saying: it is the entry
      ;; asserting the whole stack was read this run, which is exactly what a
      ;; reader cannot otherwise tell from a clean verdict. Only a run that
      ;; resolved no targets at all — it died before the first fan-out — has
      ;; nothing to claim here.
      (pos? (+ (:reviewed cover) (:skipped cover)))
      (assoc :targets-reviewed (:reviewed cover) :targets-skipped (:skipped cover))
      (:converged-then-found cover)
      (assoc :targets-converged-then-found (:converged-then-found cover))
      ;; Why no reviewer ran, when that is how the run ended. The status names
      ;; the condition and this is the only durable copy of what to do about it:
      ;; the report lives in a run dir that is routinely gone by the time anyone
      ;; reads the workstream, and the reviewer's own log is gone with it.
      (:unavailable final) (assoc :unavailable (:unavailable final))
      ;; The reset time is the whole of what to do about it, durable here for
      ;; :unavailable's reason.
      (:usage-limit final) (assoc :usage-limit (:usage-limit final))
      ;; Readings a stand-in made, on a run that completed without the reviewer it chose: durable
      ;; for the reason :unavailable is, and the only place a run with no independent reviewer
      ;; says so once the run dir is gone.
      (seq stood-in)       (assoc :stood-in stood-in)
      errored              (assoc :errored errored)
      ;; Only a run that ended on a conflicted stack has these, and it is the
      ;; run whose status a reader cannot act on without them: the conflict is
      ;; mid-stack, so `jj resolve --list` reports the branch clean and the ids
      ;; are the only pointer at what to open.
      (seq (:conflicted final)) (assoc :conflicted (vec (:conflicted final)))
      (seq (:stratum-undeclared final))
      (assoc :stratum-undeclared (vec (:stratum-undeclared final)))
      ;; A repair the stack refused is the reason one of the findings above is
      ;; still open, and it is a reason nothing else in the entry states: the
      ;; branch is unchanged, so the counts read exactly like a round no fixer
      ;; was launched for. It has to be durable here for the reason `:drift` and
      ;; `:reshaped` are — a reader of the workstream reads its ledger, not the
      ;; loop's report.
      (seq refused)   (assoc :rolled-back refused)
      ;; The other reason a finding above can be open with nothing tried on it:
      ;; its fixer never started. On :fix-launch-failed this is the layer the
      ;; status is about, and the run dir holding its err.log is routinely gone
      ;; before anyone reads the entry.
      (seq unstarted) (assoc :launch-failed unstarted)
      (:drift final)  (assoc :drift (:drift final))
      (seq standing)  (assoc :standing (vec standing))
      (seq reshaped)  (assoc :reshaped reshaped))))

(defn- refusal-reason
  "Why the ledger would not take a record, in one line a reader can act on.

   malli's :explain is the full diagnosis and cannot travel with the record — a
   single error embeds the whole branch schema, which is larger than the report
   it would sit in. What identifies the bug is the path and the error type
   together: `[:needs] :malli.core/extra-key` says the writer emits a key the
   write contract does not admit, and that is a defect in nido rather than a bad
   record.

   Shared by the run's two post-loop appends, so a `:review` entry the ledger
   refused is diagnosed from the report exactly as a verdict is."
  [e]
  (let [errs (:errors (:explain (ex-data e)))]
    (cond-> (ex-message e)
      (seq errs)
      (str " — "
           (str/join ", " (map #(str (pr-str (vec (:in %))) " " (:type %)) errs))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  append-review-entry!
  "Resolve cwd → session → workstream (the tasks.nido-ship path) and append one
   :review entry. Answers what became of it, in the shape `report/with-review-entry`
   records: `:ledger` (`:appended`, `:refused`, `:no-design`, `:no-workstream`),
   `:ws-id` where one resolved, and `:because` on the two answers that owe a reason.

   Best-effort: a ledger-write failure must never turn a completed review into a
   failure exit — visibility is a side record, not part of the review. Nothing
   here throws and nothing here prints. It used to say its own refusals on
   stderr, which is a stream the run dir does not keep, so a run whose entry was
   refused looked from every durable artifact exactly like one that landed —
   while the next run inherited the open list of the run before it. The answer
   goes back to the caller instead, which puts it in the report."
  [cwd final report]
  (if-let [[project ws-id] (stages/project+ws-from-cwd cwd)]
    (try
      ;; The design the run's last round JUDGED against, which it read at the
      ;; round's start — not the newest at append time, which a design written
      ;; mid-run would make one no reviewer saw. A last round that failed
      ;; before reading one leaves the judgement under the design of the last
      ;; round that did (`report/judged-design-seq`): the rounds before it
      ;; judged under that design, and dropping them as :no-design lost every
      ;; ruling they made. That is the only citation: attribution is read,
      ;; never inferred, so a run no round of which captured a design on a
      ;; workstream holding one has a judgement nobody can attribute, and it
      ;; is reported rather than filed under whichever design is newest.
      (let [d (or (get-in final [:design :seq]) (report/judged-design-seq report))
            ;; A drain slice is judged against its recipe version (`stages/slice-yardstick`),
            ;; which the entry cites as the version it was reviewed under.
            r (get-in final [:design :recipe])]
        (if r
          (do (ws/append-entry! project ws-id {:kind :review}
                                (pr-str (verdict/cut-row-claims
                                         (assoc (review-event final report) :recipe r) #{})))
              {:ledger :appended :ws-id ws-id})
        (if (and (nil? d) (ws/holds-design? (ws/read-ws project ws-id)))
          {:ledger  :no-design :ws-id ws-id
           :because (str "no round of the run captured a design, and the workstream holds one,"
                         " so there is no design this judgement was made under")}
          (do (ws/append-entry! project ws-id {:kind :review}
                                (pr-str (verdict/cut-row-claims
                                         (if d
                                           (assoc (review-event final report)
                                                  :design {:seq d})
                                           (assoc (review-event final report)
                                                  :yardstick :none))
                                         (ws/design-claim-ids (ws/read-ws project ws-id) d))))
              {:ledger :appended :ws-id ws-id}))))
      (catch Exception e
        {:ledger :refused :ws-id ws-id :because (refusal-reason e)}))
    {:ledger :no-workstream}))

(defn- classified-as
  "What `verdict` classified the parked finding `f` as — `:implementation`,
   `:design`, `:stance`, `:baseline` — or nil when it did not classify it. The
   judge names a finding by the handle it was shown, which is the row's id."
  [verdict f]
  (some #(when (= (str (:id f)) (str (:finding %))) (some-> (:as %) name keyword))
        (:findings-classified verdict)))

(defn- verdict-supports
  "What this run's design verdict says about the design record, given the
   `parked` findings the gate is over, or nil when there is no verdict to read.

   A lookup rather than a judgment: it reads the verdict's own vocabulary and
   nothing else. One that invalidates the record says it should be superseded;
   one that leaves it standing says the findings against it are answered; one
   that leaves it standing AND names a repair says neither, and that third
   answer is the one the gate could not express.

   Its `:needs` is a repair only when a fixer could make it. Where the verdict
   classifies a parked finding as anything but implementation, `:needs` speaks
   to the record, the survey or the stance — and on a park it opens with the
   very decision the gate is asking for. Offered as a repair, that decision was
   recommended to a person as a patch, and a workstream merged with the
   question still open. `:amend` names that answer: the record moves, not the
   code.

   Whether any of it bears on the question the gate is asking is `gate-question`
   and `gate-options`' business — on a park made on recurrence the verdict is an
   answer to a question nobody asked."
  [v parked]
  (when v
    (cond (verdict/decision? v) :supersede
          (and (:needs v)
               (some #(contains? #{:design :stance :baseline} (classified-as v %)) parked))
          :amend
          (:needs v)            :repair
          :else                 :stands)))

(defn- recommend
  "Flag a branch as the one the run's own reading supports. Added rather than set
   false on the rest, because `:recommended? false` on a branch reads as a
   judgment against it, and a run with no verdict has made none."
  [branch supported?]
  (cond-> branch supported? (assoc :recommended? true)))

(defn- park-ground
  "Which decision a set of parked findings is asking a human for.

   `:recurrence` when every one of them carries `same-as` — the warden's mark
   that this defect was already fixed in an earlier round and is back, which
   `prompts/disposition-vocabulary` states needs no design record at all: it is
   a fact about the run's own history and the warden is holding it. `:design`
   otherwise, because one finding raised against a named invariant is a design
   question however many recurrences stand beside it, and it is the question no
   other branch can express.

   A run with no design record parks on recurrence and nothing else, so reading
   the ground off the ruling is what keeps the gate from asking whether a record
   that does not exist still stands.

   `same-as` is a recurrence only where a repair was tried — `:attempts`, or a
   repair `:handed` and unread. A park re-found under its own earlier id carries
   `same-as` with no repair ever aimed at it, and a gate reading that as `fixed
   in an earlier round and came back` tells a person something that did not
   happen."
  [parked]
  (if (every? #(and (:same-as %) (or (pos? (or (:attempts %) 0)) (:handed %))) parked)
    :recurrence
    :design))

(defn- implementation-only?
  "Whether `verdict` classifies every one of `parked` as an implementation
   finding — its own answer that the design is not what they question."
  [parked verdict]
  (boolean (and (seq (:findings-classified verdict))
                (every? #(= :implementation (classified-as verdict %)) parked))))

(defn- own-because
  "The warden's `because` for parking `p`, without `stages/escalated-park` where `verdict`
   classifies `p` as implementation: that sentence is the escalation's count calling it a
   design question, and the verdict read the code and called it otherwise. Left in, the
   gate says both. Nil when nothing is left."
  [verdict p]
  (let [b (cond-> (str/trim (str (:because p)))
            (= :implementation (classified-as verdict p))
            (-> (str/replace stages/escalated-park "") str/trim))]
    (when-not (str/blank? b) b)))

(defn- parked-detail
  "The parked findings as the gate shows them — each title with the warden's own
   sentence for stopping there.

   `because` is the only text in the run that says what is actually being
   decided; a title says which defect. It reaches the loop's report and the `:review`
   entry, and both of those are read by someone who already went looking — this
   artifact is the one that arrives.

   An inherited park is dated by `creport/raised-mark`: its `because` is the
   reading of the run that raised it, kept as it was, and a person shown it
   undated took a premise a later verdict had refuted as current."
  [parked verdict]
  (str/join "\n"
            (for [{:keys [title] :as p} parked]
              (str "- **" (or title "(untitled finding)") "**"
                   (when-let [m (creport/raised-mark p)] (str " _(" m ")_"))
                   (when-let [because (own-because verdict p)] (str " — " because))))))

(defn- returned-repairs
  "How many landed repairs the recurrence parks in `parked` came back from, in
   words — their `:attempts`, which `verdict/still-owed` counts off the fix rows'
   `:repaired`, so a partial or residual hand-off is no repair here. A park whose
   only repair is still unread (`:handed`, no `:attempts`) came back from none
   yet that anyone read, and is said as `a repair`."
  [parked]
  (let [ns (distinct (keep :attempts parked))]
    (cond
      (empty? ns)      "a repair"
      (= 1 (count ns)) (prompts/repairs-phrase (first ns))
      :else            (str "up to " (prompts/repairs-phrase (apply max ns))))))

(defn- gate-question
  "The `:needs` — what the human is being asked, in one paragraph.

   The ground fixes the question and the verdict says how much of it is already
   answered. On the design ground the verdict IS that question's answer, so the
   gate states it rather than asking again. On the recurrence ground it answers
   a different one, and only two of its three readings bear on this: a record
   that does not stand says the remedy is a decision, and a repair the verdict
   names is a move neither attempt made. A record that stands says nothing about
   whether a third patch would hold, so it is not mentioned."
  [ground supports verdict parked]
  (case ground
    :design
    (cond
      (not supports)
      (str "Each of these says the design is in question rather than its "
           "execution, so the loop stopped rather than patching it away. "
           "Does the design stand?")

      ;; The verdict read the code and classified each one. Framing the gate
      ;; as a design question over its own answer that none is a design
      ;; question asks the person to overrule the judge without saying so.
      (implementation-only? parked verdict)
      (str "The loop parked these, but this run's design verdict — "
           (name (:verdict verdict)) " — classifies each as implementation: "
           "the design is not what they question. "
           (case supports
             :repair    "It names the repair. Is that repair owed here?"
             :amend     "What it names is a change to the record. Is the record amended?"
             :stands    "It names no repair. Are these findings declined?"
             :supersede "It still puts the record in question. Is the record superseded?"))

      :else
      (str "Each of these says the design is in question rather than its "
           "execution. This run's design verdict answers that — "
           (name (:verdict verdict)) ". "
           (case supports
             :repair    (str "The design stands and the verdict names the "
                             "repair. Is that repair owed here?")
             :amend     (str "The verdict classifies a parked finding as more "
                             "than implementation, so what it names is a change "
                             "to the record, not a repair. Is the record amended?")
             :stands    (str "The design stands and the verdict names no "
                             "repair. Are these findings declined?")
             :supersede (str "The design does not stand. Is the record "
                             "superseded?"))))

    :recurrence
    (str "Each of these was fixed in an earlier round and came back after "
         (returned-repairs parked) ", so the loop stopped rather than making "
         "another attempt at it. Is the remedy a decision rather than another patch?"
         (case supports
           :repair    (str " This run's design verdict — " (name (:verdict verdict))
                           " — names a repair no attempt made.")
           :amend     (str " This run's design verdict — " (name (:verdict verdict))
                           " — classifies one as more than implementation: what it"
                           " names is a decision on the record.")
           :supersede (str " This run's design verdict — " (name (:verdict verdict))
                           " — puts the design record itself in question.")
           ""))))

(defn- split-question
  "`gate-question`'s paragraph as the blocker's two parts: `[question reasoning]` — its one
   sentence ending in '?', and every other sentence in order, nil when there is none. The
   paragraph reads as an argument; a blocker is asked as its question with the argument as
   context (report/enforce-blocker-parts)."
  [paragraph]
  (let [sentences (str/split (str/trim paragraph) #"(?<=[.?])\s+")
        q         (last (filter #(str/ends-with? % "?") sentences))
        rest      (remove #{q} sentences)]
    [q (when (seq rest) (str/join " " rest))]))

(defn- named-repair
  "The repair the third branch hands a fixer, or nil when nothing names one.

   `:pressure` when `verdict` classifies every park as implementation — where the verdict
   says which structure the parks are symptoms of, and so what to change. Otherwise the
   parks' own `because`, the warden's reading of each. Never the verdict's `:needs`: that
   is its advice to a person, already shown as the run's design asks, and it is as often
   what to do before landing as what to repair: under the repair label, a person choosing
   the repair orders the chores."
  [verdict parked]
  (let [pressure (str/trim (str (:pressure verdict)))]
    (if (and (implementation-only? parked verdict) (not (str/blank? pressure)))
      pressure
      (some->> (seq (keep #(own-because verdict %) parked))
               (str/join "\n\n")))))

(defn- gate-options
  "The branches, in the order the gate letters them.

   Two from the ground, plus a third when the verdict names a repair — the
   answer neither of the first two can express, since on either ground they are
   `leave it as it is` and `stop patching it`. Its summary is `named-repair`
   verbatim: `option-input` replays a chosen branch in full, so that is how the
   remedy survives the click. With no repair to name there is no third branch.

   On `:amend` there is no third branch: the verdict's `:needs` is a change to
   the record, which is the second branch's move, so it is that branch —
   recommended, carrying the verdict's words — rather than a repair promising
   the record stays untouched."
  [ground supports verdict parked]
  (let [repair (when (= :repair supports) (named-repair verdict parked))]
    (cond-> (case ground
              :design
              [(recommend
                {:label "The design stands"
                 :summary "The findings are answered by the design as written."
                 :consequence (str "They are declined on the record and stop being "
                                   "re-raised. If that is wrong, the next round has "
                                   "no way to tell.")}
                (= :stands supports))
               (recommend
                {:label "The design is wrong"
                 :summary (if (= :amend supports)
                            (str "Amend the design record as this run's design verdict "
                                 "names, then re-run the review:\n\n" (:needs verdict))
                            "Supersede the design record, then re-run the review.")
                 :consequence (str "Everything judged against the old record is "
                                   "judged again, including work already fixed.")}
                (contains? #{:supersede :amend} supports))]

              :recurrence
              [{:label "It is still a repair"
                :summary (str "Hand it back with the reason above and let a fixer make "
                              "another attempt.")
                :consequence (let [n (returned-repairs parked)]
                               (str (str/upper-case (subs n 0 1)) (subs n 1)
                                    " already came back. Another attempt differs from "
                                    "what came back only by what the reason above says "
                                    "it missed."))}
               (recommend
                {:label "It is a decision, not a patch"
                 :summary (str "Settle what the code should do here, then re-run the "
                               "review against that.")
                 :consequence (str "The defect stays on the branch until the decision "
                                   "lands, and the rounds already spent narrowing it "
                                   "bought nothing.")}
                (contains? #{:supersede :amend} supports))])
      repair
      (conj {:label "Take the repair the verdict names"
             :summary repair
             :consequence (case ground
                            :design     (str "The design record is untouched, so nothing "
                                             "already fixed is judged again — but the "
                                             "findings stay open until the repair lands.")
                            :recurrence (str "It is the one move no attempt made, so "
                                             "it is another attempt with something behind "
                                             "it — but the findings stay open until it "
                                             "lands."))
             :recommended? true}))))

(def ^:private park-statuses
  "The statuses a run ends on BECAUSE of what it is holding — the ones a
   blocker over its parks can be read as the reason for."
  #{:unresolved :unfixable :escalated :converged :clean})

(declare diff-remedies)

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  parked-blocker
  "Pure: the halt a run holding parked findings owes a human, or nil.

   A park is the one disposition whose answer is not the loop's to give: it is a
   decision rather than a repair. Until now that ended as a status the task
   printed and a report nobody was told to open; a run that takes hours and
   finishes while nobody is watching has told no one anything.

   WHICH decision is `park-ground`'s answer, and the gate is a different question
   on each. A finding raised against a named invariant asks whether the design
   stands; one that its repairs did not settle asks whether the remedy is a
   decision at all, on a run that may well have no design record to stand or
   fall. Asking the first question about the second is how a gate offers to
   supersede a record the run itself recorded as missing.

   The warden's `because` goes in the summary under either question, because it
   is the only sentence in the run that says what is being decided rather than
   which defect is being decided about.

   The branches are stated as what taking each COSTS rather than as their names:
   a gate answered on a name alone is how the wrong branch gets taken by a click.
   `:options` rather than prose because the ledger refuses a choice written as an
   essay, and rightly — an essay can only be answered by typing one back.

   `findings` is what the run is still owed — `verdict/owed-rows` — and never the last
   round's findings. A park is never raised twice, so the round a run ends on
   is the one least likely to hold it: read there, a run that ended clean over a
   park from round 1 raised no gate, and a gate named only the latest of two
   parks. The last run's parks nobody answered are in it, marked inherited.

   `verdict` is this run's design verdict, or nil when the pass found nothing to
   judge against, was skipped, or produced no answer. Its `:recommendation` is the
   branch the verdict supports, and absent when it supports none: a recommendation
   only when there is a genuine one.

   `status` is how the run ended. One that ended on something other than its
   parks — a usage limit, a fixer that would not start — says so: the parks
   are still the question, but a gate that read as the reason the run stopped
   sent a person to settle a design while the run was waiting on a quota."
  ([findings verdict] (parked-blocker findings verdict nil))
  ([findings verdict status]
   (when-let [parked (seq (filter #(= :park (:disposition %)) findings))]
     (let [supports          (verdict-supports verdict parked)
           ground            (park-ground parked)
           ids               (into (sorted-set) (keep #(some-> (:id %) str)) parked)
           options           (gate-options ground supports verdict parked)
           [question reason] (split-question (gate-question ground supports verdict parked))
           recommended       (first (filter :recommended? options))]
       (cond-> {:format  :blocker
                :summary (str "The review loop is holding " (count parked)
                              (if (= 1 (count parked)) " finding" " findings")
                              " it has no move for:\n\n"
                              (parked-detail parked verdict)
                              (when reason (str "\n\n" reason))
                              (when (and status (not (park-statuses status)))
                                (str "\n\nThe run itself ended `" (name status)
                                     "`, not on these: " (diff-remedies status))))
                :needs   question
                :after   (str "Your answer is recorded on the ledger and the next review run "
                              "is judged against it; the parked findings stay open until then.")
                :options options}
         recommended (assoc :recommendation (str (:label recommended) " — " (:consequence recommended)))
         (seq ids)   (assoc :parks (vec ids)))))))

(defn- already-asked
  "The unanswered blocker among `standing` that already asks what `blocker`
   would, or nil when `blocker` is a new question.

   It asks the same thing when it parks every finding `blocker` parks and offers
   the same branches: the parked set and the verdict-backed options are the
   only two things a re-ask could change. A blocker written before halts named
   their parks is matched on its text instead, which is all it carries.

   A second copy of an unanswered question is not a louder one. The person
   answers one of them and the other dangles, read by every later gate as a
   decision still owed."
  [blocker standing]
  (let [labels (comp (partial mapv :label) :options)
        ;; What a blocker asks, in either form: its context and each question with its branches.
        asks   (fn [b] [(:summary b) (creport/asked-questions b)
                        (mapv :options (creport/blocker-questions b))])
        covers (fn [b]
                 (if-let [prior (seq (:parks b))]
                   (and (seq (:parks blocker))
                        (every? (set prior) (:parks blocker))
                        (= (labels b) (labels blocker)))
                   (= (asks b) (asks blocker))))]
    (some #(when (covers %) %) (reverse standing))))

(defn- unanswered-blockers
  "This workstream's blockers of its current generation no :blocker-answered names, oldest first.
   One an earlier generation left is no halt of this one — the position reads blockers over the
   current span, and no answer may cite across the boundary — so it asks nothing a new halt would
   repeat."
  [project ws-id]
  (let [answered (into #{} (keep :blocker-seq) (ws/entries-of project ws-id :blocker-answered))
        span     (into #{} (map :seq) (generation/current-span (:entries (ws/read-ws project ws-id))))]
    (into [] (filter #(and (contains? span (:seq %)) (not (contains? answered (:seq %)))))
          (ws/entries-of project ws-id :blocker))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  append-blocker!
  "Append the halt, if there is one and no unanswered blocker already asks it —
   see `already-asked`. Best-effort for the same reason `append-review-entry!`
   is: a finished review must not become a failure because a side record could
   not be written. Returns the blocker standing on the ledger, or nil."
  [cwd final verdict]
  (try
    (when-let [blocker (parked-blocker (verdict/owed-rows final) verdict (:status final))]
      (when-let [[p ws-id] (stages/project+ws-from-cwd cwd)]
        (or (already-asked blocker (unanswered-blockers p ws-id))
            (do (ws/append-entry! p ws-id {:kind :blocker} (pr-str blocker))
                blocker))))
    (catch Exception e
      (binding [*out* *err*]
        (println (str "review-loop: could not append the :blocker — " (ex-message e))))
      nil)))

(defn- ws-closure
  "`{:outcome :seq}` of `ws-id`'s closure when it is closed — :seq its newest :closed entry — or nil
   when it is open or cannot be read."
  [project ws-id]
  (try
    (when (and project ws-id)
      (when-let [c (ws/closure (ws/read-ws (keyword (name project)) ws-id))]
        {:outcome (some-> (:outcome c) name) :seq (:seq c)}))
    (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  queue-analysis!
  "Queue this run for nido-side analysis. Best-effort, for the same reason
   `append-review-entry!` is: the review is over, and a missing side record must
   not turn a finished review into a failed one.

   Everything the analysis is told about the reviewed branch is a NAME —
   project, session, workstream id. The path is deliberately not passed: the
   analysis runs on nido's side and has no business in the worktree the loop
   just reviewed.

   What the run STOPPED ON is merged in whole, from the same reading the report
   gets. The run dir being gone by the time an analysis opens it is the normal
   end state, so an analysis of an unfixable run had a status, three counts, and
   no way to name the findings the loop had given up on.

   The design verdict is merged the same way and on the same argument, and it is
   the one fact here the run's own status cannot carry: the pass judges the whole
   run, so it answers after the rounds have ended. Read back off the report rather
   than passed down from `design-verdict`, because the report is where
   `record-verdict!` has already put it and is the copy that survives a ledger
   that would not take it.

   `:findings-kept` is what the ROUNDS decided to live with and nothing else.
   The verdict's `:unraised` rows are nobody's decision, so `verdict-summary`
   puts them on the open side as `:verdict-unraised`.

   `:standing` is the last warden's list less what the verdict answered from
   the code (`:standing-answered`), for the same reason: the warden asked
   before the judge read, and publishing its question beside the answer told a
   person to do what had already been done. `verdict/settled` has already taken
   those off a `final` that went through it; this applies the same predicate to
   one that did not.

   `:review-entry` is what became of that ledger entry, read off the report for
   the verdict's reason: the report is the copy that survives a ledger which
   would not take it. An analysis that cannot tell a recorded run from an
   unrecorded one grades the next run's inherited open list as the loop's
   judgement, when it is the last run's.

   `:ws-closed` is the reviewed workstream's closure when it is closed — a run
   over a workstream already closed `:done` writes its entries after the close,
   and nothing else in the run says so."
  [cwd final report config ws-id]
  (let [{:keys [project session]} (or (lifecycle/session-from-cwd cwd) {})
        open   (verdict/owed-rows final)
        cover  (report/coverage report)
        owed   (into #{} (comp (mapcat (juxt :id :handle)) (remove nil?) (map str))
                     (verdict/still-owed final))
        stop   (report/stopped-on final)
        answered (get-in report [:design-verdict :verdict :standing-answered])
        standing (into [] (remove #(verdict/answers-standing? answered %)) (:standing stop))]
    (analysis/enqueue!
     (merge
      {:run-id             (:run-id config)
       :status             (:status final)
       :dry-run?           (:dry-run? config)
       :base               (get-in report [:target :base])
       :rounds             (or (get-in report [:summary :rounds]) 0)
       :fix-attempts       (or (get-in report [:summary :fix-attempts]) 0)
       :repairs-unverified (or (get-in report [:summary :repairs-unverified]) 0)
       :defects-settled    (count (verdict/settled-by-fixing final))
       :defects-introduced (count (verdict/settled-the-loop-made final))
       :findings-remaining (count open)
       :findings-kept      (count (verdict/kept-across-run final))
       :remaining-handed   (count (filter :handed open))
       :remaining-parked   (count (filter #(= :park (:disposition %)) open))
       :targets-reviewed   (:reviewed cover)
       :targets-skipped    (:skipped cover)
       :targets-paired     (:paired cover)
       :targets-converged-then-found (:converged-then-found cover)
       ;; Where a throw ended the run, which the payload titles as `died in` —
       ;; see `analysis/payload`.
       :errored            (report/errored report)
       :stood-in           (report/stood-in report)
       :machinery          (:machinery report)
       :reviewed-project   project
       :reviewed-session   session
       :reviewed-ws-id     ws-id
       :review-entry       (:review-entry report)
       :previous-stack     (get-in report [:target :previous])
       :run-stack          (stages/stack-across-run report)
       :ws-closed          (ws-closure project ws-id)}
      (cond-> (dissoc stop :standing)
        (seq standing) (assoc :standing standing))
      (report/verdict-summary report owed)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  verdict-worth-running?
  "Whether the verdict pass has anything to judge.

   It makes two different kinds of check, and only one of them needs findings.
   Classifying what the review found does; confirming the design's invariants
   held, and testing what it assumed, does not — that pass runs with tools and
   reads the code, so it can answer against a clean review as well as a noisy
   one. Gating the whole pass on findings meant a run that found nothing never
   compared the change to the design it committed to, which is the case where
   the comparison is the only evidence there is.

   So: a design stating claims is enough on its own. A review that did not
   happen has nothing to judge — whether it broke or no reviewer could be run —
   and a dry run changed nothing to judge. A run that ended because jj refused
   a step on the stack has a review and no branch it can vouch for: the refusal
   stopped it part-way through a step on the working copy, so what the pass
   would read is wherever jj left it.

   Every status named here is a fact about the RUN. Whether the tree is legible
   is a fact about the WORKING COPY, no status answers it, and `unreadable-tree`
   asks the tree instead."
  [status final design]
  (and (not (#{:review-failed :reviewer-unavailable :stack-unmovable :dry-run} status))
       (boolean (or (seq (:findings final))
                    (seq (:history final))
                    (seq (claim-model/claims design))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  unreadable-tree
  "Conflict markers in `base..@`: the change ids holding them, or nil for none.

   The verdict pass gives an agent tools and points it at the working copy, so
   committed markers arrive as source: it judges a design against a namespace
   that does not parse, and its answer is appended to the ledger and printed as
   a decision for a human. Asking the tree is the only thing that settles it —
   a status list had `:stack-conflicted` in it and not `:fix-conflicted`, which
   leaves markers by a different route, so what the pass read was decided by
   which files happened to conflict.

   A workspace that cannot be asked reads as legible. `layers/conflicted`
   throws whenever jj will not answer, and the case that decides the reading is
   jj not running at all — a branch with no jj holds none of jj's markers.
   Refusing there would cost every plain-git project the run's most valuable
   artifact to guard against a state it cannot be in."
  [cwd base]
  (try (seq (layers/conflicted cwd base))
       (catch Throwable _ nil)))

(defn- append-verdict-to-ledger!
  "Offer the verdict to this cwd's workstream, and say what happened:
   `{:ledger :appended | :refused | :no-workstream}`, with `:because` on a
   refusal.

   Nothing here throws. A ledger the verdict cannot reach is a fact about the
   ledger, and the verdict itself is unharmed by it — the caller records the
   value either way, so a refusal is diagnosis rather than loss."
  [cwd v]
  (let [[project ws-id] (stages/project+ws-from-cwd cwd)]
    (if-not ws-id
      {:ledger :no-workstream}
      (try
        (ws/append-entry! project ws-id {:kind :design-verdict} (pr-str v))
        {:ledger :appended}
        (catch Exception e
          {:ledger :refused :because (refusal-reason e)})))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  design-verdict
  "Run the design verdict and say what became of it, as the outcome map
   `report/with-verdict` folds — `:outcome` (`:answered` / `:no-answer` /
   `:skipped` / `:launch-failed` / `:usage-limited`) and the verdict itself when
   there was one — before any ledger has been offered it. nil when there was
   nothing to judge against at all.

   Apart from the ledger write because the two happen at different moments: the
   verdict has to be folded into the run (`verdict/settled`) before the `:review`
   entry publishes the status, and the verdict entry has to follow that entry.
   See `review-branch!`.

   Best-effort, for the same reason append-review-entry! is: a completed review
   must not turn into a failure because a side record could not be produced.
   Best-effort is not the same as untraceable, and this is the pass
   where the difference showed: it costs minutes of an agent reading code with
   tools, and its answer reached exactly one channel that three separate
   conditions could swallow — a cwd belonging to no workstream, a schema that
   refused the value, an agent whose answer carried no verdict. Each left one
   stderr line in a stream nobody keeps. The outcome is returned so it can be
   recorded where the run's other evidence already is.

   A missing design record is the one absence with no outcome to record: report
   init's `:context` already says the run had nothing to judge against, and the
   pass never launches, so nothing was spent and nothing was lost."
  [cwd final report config]
  (try
    ;; Read here to answer `is there anything to judge`; verdict/run! resolves it
    ;; again for the prompt. One extra ledger read, against not handing run! a
    ;; record it is the authority on finding.
    (let [design (stages/discover-design-record cwd)]
      (cond
        (not design) nil
        ;; A slice's recipe version is its yardstick, not a design this pass could find standing
        ;; or invalidated: whether the recipe holds is its drain's coordinator's and person's.
        (:recipe design) nil

        ;; The account that refused the run's own agent refuses this one too.
        (= :usage-limited (:status final))
        {:outcome :skipped
         :because (str "the run ended on the account's usage limit, which this pass would meet"
                       " as well"
                       (when-let [at (get-in final [:usage-limit :resets-at])]
                         (str " — it resets " at)))}

        (verdict-worth-running? (:status final) final design)
        (if (:off-yardstick final)
          ;; The run already said the record names none of what this stack
          ;; changes, as a standing item on its :review entry. Judged anyway,
          ;; every invariant holds vacuously and the answer is :sound.
          {:outcome :skipped
           :because (str "the design record names none of the files this stack changes,"
                         " so it is not this change's yardstick — see the run's standing")}
          (if-let [markers (unreadable-tree cwd (:base config))]
            ;; Recorded rather than dropped. Every other reason this pass does not
            ;; run is legible from the status sitting beside it in the report; a
            ;; conflicted tree is legible from nothing the run wrote, so a reader
            ;; would find the field the pass exists to fill simply absent.
            {:outcome :skipped
             :because (str "the branch is holding conflict markers on "
                           (str/join ", " markers)
                           " — resolve them and re-run; the pass reads the worktree"
                           " with tools and would judge the design against them")}
            (let [v (verdict/run! {:cwd cwd
                                   :run-id (:run-id config)
                                   :budget (:budget config)
                                   :final final
                                   :report report})]
              (cond
                ;; The launch failed, and run! says how: that is the outcome.
                (:outcome v) v
                v            {:outcome :answered :verdict v}
                :else        {:outcome :no-answer
                              :because (str "the pass ran and its answer carried no verdict"
                                            " — the transcript is agent.log in this run dir")}))))))
    (catch Exception e
      (binding [*out* *err*]
        (println (str "review-loop: design verdict skipped — " (ex-message e))))
      nil)))

(defn- record-design-verdict!
  "`outcome` — `design-verdict`'s — with where the ledger put its verdict, when
   it has one to offer."
  [cwd outcome]
  (if (= :answered (:outcome outcome))
    (merge (append-verdict-to-ledger! cwd (:verdict outcome)) outcome)
    outcome))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  append-design-verdict!
  "`design-verdict`, then `record-design-verdict!`: the pass and its ledger write
   in one step, for a caller with nothing to fold between them."
  [cwd final report config]
  (some->> (design-verdict cwd final report config) (record-design-verdict! cwd)))

(defn- record-verdict!
  "Fold the verdict pass's outcome into the loop's report, and say on the terminal when
   the verdict never happened or went somewhere other than where it should have.

   The report is written even when the ledger took the verdict. The two records
   answer to different readers — the ledger entry is what someone reading the
   WORKSTREAM gets, the report is what someone reading the RUN gets — and only
   the second is guaranteed to exist, since a review outside a session has no
   ledger to write to at all."
  [outcome report-atom]
  (when outcome
    (frontend/amend! report-atom report/with-verdict outcome)
    (binding [*out* *err*]
      (case (:outcome outcome)
        :no-answer (println (str "review-loop: the design verdict pass returned no verdict — "
                                 (:because outcome)))
        (:launch-failed :usage-limited)
        (println (str "review-loop: the design verdict pass could not run — "
                      (:because outcome)
                      (when-let [at (get-in outcome [:usage-limit :resets-at])]
                        (str " (usage limit; resets " at ")"))))
        ;; Said here as well as in the report because the reader who most needs
        ;; it is the one sitting in front of a conflicted branch deciding
        ;; whether resolving it buys them anything.
        :skipped   (println (str "review-loop: the design verdict pass did not run — "
                                 (:because outcome)))
        :answered  (when (= :refused (:ledger outcome))
                     (println (str "review-loop: the design verdict was REFUSED by the ledger — "
                                   (:because outcome)))
                     (println (str "  it is in `" (records/report-command (:run-id @report-atom)) "`"
                                   " — this is a bug in nido, not a bad verdict")))
        nil))))

(defn- print-verdict!
  "Report the verdict on the terminal. An :invalidated / :standing-challenged
   verdict is a decision for the human, and `nido review:loop` is human-invoked —
   they are sitting in front of this — so it is stated loudly rather than filed
   somewhere they might not look.

   A verdict can now point at two different remedies, and saying the wrong one is
   worse than saying nothing: a broken load-bearing property means the change did
   not do what it said, while a finding classified :baseline means the baseline was
   wrong and the design may be fine. Redesign and re-survey are not the same
   instruction.

   A carried verdict says so on the line under it. Read as a fresh judgment it
   would tell the human the code was looked at again and came back the same,
   which is the one thing a carry does not establish."
  [v]
  (when v
    (println (str "review-loop: design verdict — " (name (:verdict v))))
    (when-let [n (:carried-from v)]
      (println (str "  (carried from entry " n " — nothing this run gave it to revisit)")))
    (println (str "  " (:reason v)))
    (when-let [broken (seq (:load-bearing-broken v))]
      (println "  ⚠ load-bearing properties broken without being declared:")
      (doseq [{:keys [invariant finding]} broken]
        (println (str "      " invariant))
        (println (str "        by: " finding)))
      (println "  → the change is not what the design said it was: either declare
      the break (:relation :revisit, naming it in :breaks) or undo it"))
    (when (some #(= :baseline (:as %)) (:findings-classified v))
      (println "  ⚠ a finding says the BASELINE was wrong, not the design")
      (println "  → re-survey the area; the design may be sound on a bad premise"))
    (when (verdict/decision? v)
      (println "  ⚠ this is a decision, not a fix — the design itself is in question")
      (when-let [n (:needs v)] (println (str "  needs: " n)))
      (println "  → supersede the design record (/design §5) — nido sends the work back to the design stage, and nothing approves it past the verdict"))))

(def default-launch-budget
  "The wall clock a review loop's agent launches are sized from, when the caller
   names none.

   A DEFAULT, not a cap on the run: the loops are deliberately uncapped in
   ROUNDS — they end when they converge, escalate, retreat or stall — and this
   bounds one launch inside a round. The two are not substitutes. With rounds
   uncapped, a single hung claude is the one failure the loop cannot detect on
   its own merits, because a round that never returns never reports anything to
   stall on.

   Sized from rather than spent by, because one stage does not take it as given:
   the reviewers, the warden and the verdict read and report, while the fixer
   also edits and verifies, and `nido.review.stages/fix-budget` scales this by
   the findings that fixer was handed. This figure is what a report-only launch
   needs, which is the floor the fixer's is built on and not a wall it shares.

   It exists because agent/launch! now refuses an undeclared budget. Before that,
   omitting it here meant every warden, fixer and amender ran with no timer at
   all. It bounds one launch; `default-run-wall-clock` bounds the run."
  "30m")

(def default-run-wall-clock
  "The wall clock a whole review loop runs under when its caller names none (`:wall-clock`).
   Rounds stay uncapped in NUMBER — the run ends on its own merits — but not in time: a round
   that would start past this does not, and every launch inside the run is cut to what is left
   (`nido.review.loop/run-loop`'s :wall-clock-ms), so the run ends :timed-out within it."
  "2h")

(def ^:private finalisation-margin-ms
  "What a loop run inside a core turn leaves of the turn's deadline for what follows the loop: its
   report, and the turn recording the review in the ledger."
  (* 10 60 1000))

(defn- minutes [ms] (quot (max 0 ms) 60000))

(defn- run-clock
  "The clock a loop runs under, as `{:wall-clock-ms :wall-clock-source}`: `wall-clock` (or
   `default-run-wall-clock`) as milliseconds, source `:own` — or, when the loop runs inside a core
   turn whose deadline (`env`'s NIDO_CORE_DEADLINE, epoch milliseconds) less
   `finalisation-margin-ms` leaves less, that remainder, source `:turn-deadline`. Refuses a wall
   clock that does not parse.

   A remainder below `need-ms`, what one round needs, is `{:refused :turn-deadline :lines}`
   instead: a run opened on it would take the review claim and launch a judge the turn kills,
   recording no verdict, and a seat told only `:timed-out` relaunches into the same clock. The
   lines name the minutes the turn has left, so the caller hands back rather than retrying.

   The turn kills its run at that deadline; a loop whose own clock outlasts it is killed mid-round
   and its run is left for the orphan settler, with no status and its round's work unrecorded.
   The report's `:launch` records this map, not the clock asked for: a run cut to twenty minutes
   reads as inexplicable beside a requested two hours."
  ([wall-clock need-ms] (run-clock wall-clock need-ms (System/getenv) (System/currentTimeMillis)))
  ([wall-clock need-ms env now]
   (let [own       (launch/budget-ms! (or wall-clock default-run-wall-clock))
         turn-left (some-> (get env "NIDO_CORE_DEADLINE") parse-long (- now))
         left      (some-> turn-left (- finalisation-margin-ms))]
     (cond
       (not (and left (< left own)))
       {:wall-clock-ms own :wall-clock-source :own}

       (< left need-ms)
       {:refused :turn-deadline
        :lines [(str "refused: this loop's core turn has " (minutes turn-left) " minutes left;"
                     " less the " (minutes finalisation-margin-ms) " it keeps to record the review,"
                     " that leaves " (minutes left) ", short of the " (minutes need-ms)
                     " minutes one round needs, so no judge was launched")
                "  hand the turn back and run the loop in a fresh turn"]}

       :else
       {:wall-clock-ms left :wall-clock-source :turn-deadline}))))

(def ^:private record-loop-kinds
  "The record loops name themselves with a string that reaches the terminal and
   the run id; the claim's vocabulary is keywords. Mapped here rather than
   built with (keyword (str kind \"-round\")), so that adding a loop whose claim
   nobody enumerated fails loudly instead of writing a kind no surface renders."
  {"baseline" :baseline-round
   "design"   :design-round})

(def ^:private kind-labels
  "What each activity is called on a terminal. The claim's :kind is a keyword and
   a person is not reading keywords, so the two are kept apart here rather than
   printing (name kind) at the point of refusal."
  {:diff-review    "a branch review"
   :baseline-round "a baseline round"
   :design-round   "a design round"})

(defn- target-words
  "What a claim says it is judging, in words. Empty of named options is not
   nothing — it is the command's default target — so it says so rather than
   printing an empty map at a person."
  [target]
  (let [named (->> target
                   (remove (comp nil? val))
                   (map (fn [[k v]] (str (name k) " " v)))
                   sort)]
    (if (seq named) (str/join ", " named) "the default")))

(defn ^{:malli/schema [:=> [:cat :any :any [:? :any]] :string]}
  refusal-lines
  "What to tell someone whose workstream is already busy with something else —
   a different round, or the same round of a different thing.

   Pure in the arity that takes `daemon-pid`, and it says what is running rather
   than that something is: `refused` with no subject is the message that sends a
   person to `ps`. The command that prints the holder's report goes on the line
   because it is the thing they will want next. The pid is the one its loop stream
   names (`with-their-process`); a holder whose stream names none is waited for.

   The pid is display, and the LAST line is where that distinction bites. A
   mechanical round runs inside the coordinator daemon, which hosts every other
   workstream it is driving, so `kill` there ends all of them — the instruction
   would be the most destructive thing on the screen. Compared against the
   daemon's own pid file rather than guessed at from the kind: a round is
   daemon-hosted because of WHO ran it, and the same stage run by hand is an
   ordinary process a person may end."
  ([mine their] (refusal-lines mine their (daemon-pid/read)))
  ;; `coordinator-pid` rather than `daemon-pid`, which is this namespace's alias
  ;; for the pid file reader — a local of that name reads as a shadow of it.
  ([mine their coordinator-pid]
   (str "refused: this workstream is already running "
        (get kind-labels (:kind their) (str (:kind their)))
        (if (:pid their) (str " (pid " (:pid their) ", since " (:started-at their) ")") "")
        ".\n"
        (if (= (:kind mine) (:kind their))
          ;; Same round, different subject. Naming both is the whole line: the
          ;; reader asked for one baseline and something else is verifying
          ;; another, which reads as `busy` and is not.
          (str "  it is judging " (target-words (:target their))
               " and you asked for " (target-words (:target mine))
               " — one tree cannot answer both.\n")
          (str "  " (get kind-labels (:kind mine) (str (:kind mine)))
               " would review the same tree from underneath it.\n"))
        (when-let [id (:run-id their)] (str "  its report: " (records/report-command (str id)) "\n"))
        (cond
          (nil? (:pid their))
          "  wait for it to finish."

          (and coordinator-pid (= (long coordinator-pid) (:pid their)))
          (str "  the coordinator daemon is running it (pid " (:pid their)
               ") — ending that process would take down every other workstream"
               " it is driving, so wait for this one to finish.")

          :else
          (str "  end it with `kill " (:pid their) "`, or wait for it to finish.")))))

(defn- orphan-line
  "One dead run, named by how it ended, where it stopped, what it left on the
   workstream, and the report a reader opens next."
  [{:keys [run-id in-flight report recorded]}]
  (let [status (:status report)
        how    (case status
                 "interrupted" "was stopped by a person"
                 "orphaned"    "died — no nido code saw it end"
                 "stopped")
        where  (or in-flight (get-in report [:reason :interrupted]))
        died   (when (= "orphaned" status)
                 (provenance/host-words (:host report)))]
    (str "  " run-id " " how
         (when where
           (str " in round " (:round where)
                (if-let [ph (:phase where)] (str "'s " ph " phase") ", between phases")))
         (when died (str " — its process was " died))
         (case (some-> (:ledger recorded) name)
           "appended"   (str "; what it was holding is on " (:ws-id recorded))
           "superseded" "; a later run's record stands in its place"
           nil          ""
           (str "; ⚠ what it was holding reached no ledger ("
                (name (:ledger recorded)) ")"))
         "\n    " (records/report-command run-id))))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :string]]}
  orphans-settled-lines
  "What this run closed on its way in. Nothing when nothing died, which is the
   overwhelming majority of runs.

   Said out loud rather than left in the run dirs because it is the only notice
   the analyses get queued: several sessions can appear on nido's board from one
   `review:loop` invocation, and a reader who was not told why reads them as the
   coordinator having invented work."
  [{:keys [settled]}]
  (if (empty? settled)
    []
    (cons (str "review-loop: " (count settled) " earlier review run"
               (when (not= 1 (count settled)) "s")
               " on this tree never finished — settled from "
               (if (= 1 (count settled)) "its run dir" "their run dirs"))
          (map orphan-line settled))))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :string]]}
  repair-left-lines
  "What one run stopped mid-repair left the branch as, from its settled entry
   and the transcript of the fixer it stopped under — never from what such a
   stop usually does. A report from before the fix stage said what it was doing
   supports no sentence about the fixer, and says so.

   The operation is named because it is the one remedy the tree cannot suggest
   for itself: a fixer stopped before its repair landed leaves its edits on an
   undescribed commit above its layer, outside every layer's range, and
   `jj op restore` to the op taken before it launched puts the stack back."
  [{:keys [report entry wrote?]}]
  (let [{:keys [fixing landed]} (:stopped entry)
        who   (if (= "interrupted" (:status report))
                "a person stopped it"
                "it died — nothing recorded why")
        layer (fn [l] (or (:layer l) "the branch"))]
    (remove
     nil?
     (concat
      [(str "  " (:run-id report) ": " who ".")]
      (if (seq landed)
        (map #(str "  landed before the stop, read by no reviewer: " (layer %)
                   (when (:commit %) (str " (" (:commit %) ")"))
                   " — for " (str/join ", " (:handed %)))
             landed)
        ["  no repair had landed in that round."])
      (cond
        fixing
        [(str "  in flight: the " (layer fixing) " fixer, handed " (str/join ", " (:handed fixing))
              (case wrote?
                true  " — it had written to the tree, so its edits may sit on an undescribed commit above that layer."
                false " — it had only read; nothing of it reached the tree."
                :unknown " — it ran shell commands, which may have written, so its edits may sit on an undescribed commit above that layer."
                " — its transcript is gone, so whether it wrote is unknown."))
         (when (and wrote? (:op fixing))
           (str "  → to put the stack back as it was before that fixer: jj op restore " (:op fixing)))]

        (nil? (:fix-attempts entry))
        ["  the report predates the fix stage saying what it was doing, so which fixer was running, and whether it wrote, is unknown."]

        :else
        ["  no fixer was in flight when it stopped."])))))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :string]]}
  orphans-refusal-lines
  "Why nothing was reviewed, when a dead run stopped in its fix phase.

   Two refusals, and the difference is whether the dead run's agents are still
   going. One that has gone quiet is history and its report has just been closed
   by `orphans-settled-lines`' own subject, so this fires once and the next
   invocation reviews the branch as it now stands — the reader is being told what
   the branch IS, not asked to do anything. One still writing is not history: its
   fixers outlived the loop, nothing is supervising them, and reviewing now would
   read a tree they are part-way through rewriting.

   The quiet one is described from its run dir and from nothing else — see
   `repair-left-lines`."
  [{:keys [settled writing]}]
  (cond
    (seq writing)
    (concat [(str "refused: " (count writing) " review run"
                  (when (not= 1 (count writing)) "s")
                  " died on this tree and the agents they launched are still"
                  " running.")]
            (map orphan-line writing)
            [(str "  nothing supervises them and nothing holds the claim — they are"
                  " still rewriting the branch, and reviewing it now reads it mid-edit.")
             "  → wait for them to finish, or end them, then run this again."])

    (seq (filter reconcile/fixing? settled))
    (concat ["refused: a review run stopped while repairing this branch."]
            (mapcat repair-left-lines (filter reconcile/fixing? settled))
            [(str "  → nothing was reviewed. Run this again to review the branch as it"
                  " now stands.")])

    :else []))

(def ^:private verb-stages
  "The pipeline stage each of these verbs runs, so a verb can be compared with
   the position that would have chosen for it. The baseline round has no entry: it
   runs on demand and is no stage of the arc, so there is no position to compare it with."
  {:diff-review    :review-implementation
   :design-round   :decide-design})

(defn ^{:malli/schema [:=> [:cat :any :keyword] [:maybe :string]]}
  off-position-line
  "One line when the stage a verb was told to run is not the stage the ledger
   says is due, or nil when they agree or there is nothing to compare against.

   NOT A REFUSAL, and that is the point of it being a line. Every legitimate use
   of these verbs is a person who knows the position and means something else —
   re-judging a superseded record with `:seq`, judging against another tree with
   `:code-cwd`. Refusing would take the override away at the moment it is most
   wanted; saying nothing leaves the caller unable to tell an override from a
   mistake, which is what a verb naming its own stage has always done."
  [cwd kind]
  (when-let [stage (verb-stages kind)]
    (when-let [[project ws-id] (stages/project+ws-from-cwd cwd)]
      (let [due (:stage (:next (pipeline/of project ws-id)))]
        (when (and due (not= due stage))
          (str "note: this workstream is owed " (name due) ", not " (name stage)
               " — running it because you named it."
               " `bb nido:attach` runs whatever the ledger chooses."))))))

(defn- their-loop
  "The key of the loop stream `their` claim's run writes."
  [project their]
  (records/loop-key project (:run-id their)))

(defn- with-their-process
  "`their` claim with the :pid and :started-at its loop stream names, when it names them — what a
   refused or joining caller is shown of the process holding the workstream. The claim alone when
   the stream cannot be read."
  [project their]
  (merge (some-> (try (records/loop-of (their-loop project their)) (catch Exception _ nil))
                 :loop (select-keys [:pid :started-at]))
         their))

(defn ^{:malli/schema [:=> [:cat :map :any :ProjectName :WorkstreamId] :any]}
  join-or-refuse!
  "What a run does when the workstream is already claimed: JOIN the holder when
   it is doing the same work, refuse when it is doing something else.

   The split is about what the second caller wanted. Asking for the review that
   is already running means you want to see it — so you are shown it, live, and
   Ctrl-C leaves it running. Asking for DIFFERENT work means you want something
   the holder is not doing, and running it anyway would put two agents on one
   tree; that is the case where a person has to choose, so it is handed back to
   them rather than guessed at.

   SAME WORK IS KIND AND TARGET, and the target half is not a refinement. A
   baseline round names which baseline with :seq and which tree with :code-cwd,
   a diff review names its :base — so a joiner that compared kinds alone would
   attach to a round verifying a different entry, watch it finish, and report a
   review of the thing it asked about that nobody performed.

   `mine` is what the caller asked for: {:kind :target :render-fn}. `render-fn`
   is the frame it would have painted, and it is the right one to follow with
   precisely because a join happens only when the kinds agree — a baseline round
   joined by a baseline round is painted by the record frame, not by a diff
   review's.

   Returns the holder's own terminal status after a join, or :refused.

   A JOINER'S RETURN IS A WORK OUTCOME, not a description of what it did: the
   record loops' in-process caller, `lane.drive/run-stage!`, reads it through
   `pipeline/disposition`, so it is the status the holder's stream ended with as
   `follow!` saw it end — :abandoned for a holder `reconcile` settled — and
   :detached only when the holder never opened a stream."
  [{:keys [kind target render-fn] :as mine} their project ws-id]
  (let [their (with-their-process project their)]
  (if (and (= kind (:kind their)) (= target (:target their)))
    (do
      (println (str "attached to " (:run-id their) " (pid " (:pid their)
                    ", since " (:started-at their) ")"
                    " — Ctrl-C detaches, the run keeps going"))
      (let [status
      (frontend/follow!
       (cond-> {:loop-key    (their-loop project their)
                ;; Followed until its stream ends — a holder that died leaves it for `reconcile`
                ;; to end, and that end is this request's answer. Asked only while the holder has
                ;; opened no stream: whether THIS holder still has the claim, not whether anybody
                ;; does, since a replacement's claim says nothing about this run.
                :stop? #(not= (:run-id their)
                              (:run-id (try (activity/read-live project ws-id)
                                            (catch Exception _ their))))}
         render-fn (assoc :render-fn render-fn)))]
      ;; The holder is the one the core's own decision named when it refused this take, so
      ;; the terminal status `follow!` saw its stream end with answers this request — never a
      ;; re-read afterwards, of the claim or of the stream, which a holder that finished and
      ;; let go, or a core restarting meanwhile, would leave empty.
        (println (str "detached — " (:run-id their)
                      (if (= :detached status)
                        " is no longer running, and left no terminal status"
                        (str " ended " (name status)))))
        status))
    (do (binding [*out* *err*] (println (refusal-lines mine their)))
        :refused))))

(def ^:private loop-end-flush-ms
  "How long a loop waits, as it ends, for the records it emitted to reach its stream."
  180000)

(defn- sealed-for-readers?
  "Seal loop `run-id`'s report on its stream and wait for everything it emitted to reach it
   (`frontend/seal!`) — before the loop hands itself to a reader that folds the stream as a
   finished run. False, said on stderr, when the stream did not take it all: such a hand-off
   would publish a run missing rounds or its verdict, so it is not made."
  [report-atom run-id]
  (or (frontend/seal! report-atom loop-end-flush-ms)
      (do (binding [*out* *err*]
            (println "review-loop: some of what" run-id "emitted did not reach its stream —"
                     "its analysis was not queued"))
          false)))

(defn- no-workstream-lines [cwd]
  (str "refused: no workstream resolves from " cwd " — a review loop runs on a workstream's"
       " session, and its claim and its stream are that workstream's.\n"
       "  nothing was reviewed — run it from the session's worktree (nido work, or cd worktree)."))

(defn- with-loop-stream
  "Run `f` with loop `run-id`'s stream open in the core: opened naming the workstream it claimed,
   its kind and target, written first with the report as it stands (`:report-opened`), then with
   every record `sink` was sent — its run directory made beside it, for the artifacts the loop
   keeps — last with the report as it was sealed (`:report-final`, which a
   reader below the review band reads whole rather than folding the stream), and ended once `f`
   returns or throws with the status the report reached, once everything it emitted is committed.
   A loop a person interrupted, one whose report is still running when `f` ends — it threw before
   finishing — or one whose records did not all reach the core in time is left unended: what it
   was holding is kept by whoever settles it (`reconcile/settle-abandoned!`, or
   `end-dead-loops!` for a record round), which ends it once that is done."
  [{:keys [project ws-id kind target run-id report-atom sink]} f]
  ;; The run directory its artifacts — prompts, schemas, agent logs — are kept in, made with the
  ;; stream rather than by a lock or report writer, which a loop no longer has.
  (fs/create-dirs (cstate/run-dir run-id))
  (let [k (records/open-loop! project run-id {:ws (client/ws-key project ws-id) :kind kind
                                              :target target :started-at (:started-at @report-atom)
                                              ;; Display only, for a refused caller deciding
                                              ;; whether to end it: the lease is the liveness.
                                              :pid (.pid (java.lang.ProcessHandle/current))})
        {:keys [append! flush! close!]} (records/loop-appender k)]
    (append! {:kind :report-opened :report @report-atom})
    (when sink (frontend/open-sink! sink append! flush!))
    (try
      ;; Every launch the loop makes keeps its record on this stream (`launch/*loop-launch*`).
      (binding [launch/*loop-launch* {:project project :loop run-id}]
        (f))
      (finally
        (append! {:kind :report-final :report (frontend/sealed @report-atom)})
        (let [drained? (flush! loop-end-flush-ms)
              st       (:status @report-atom)
              ;; A body that threw before its report reached a terminal status did not finish its
              ;; work: its stream is left unended, as an interrupted one is, so `reconcile` finds it
              ;; once the claim is let go and settles what it was holding before ending it.
              status   (if (or (nil? st) (= "running" (name st))) :unfinished (keyword (name st)))]
          ;; Ended only once everything it emitted is committed: an end sent while a record is still
          ;; queued could commit first and get that record — the sealed report among them — refused
          ;; for good. Not drained, the stream is left unended for `reconcile` to seal and end.
          (when-not drained?
            (binding [*out* *err*]
              (println "review-loop: some of what" run-id "emitted did not reach its stream — left unended")))
          (when (and drained? (not (#{:interrupted :unfinished} status)))
            (try (records/end-loop! k status (str (java.time.Instant/now)) (count (:rounds @report-atom)))
                 (catch Exception e
                   (binding [*out* *err*]
                     (println "review-loop: could not end the stream of" run-id "-" (.getMessage e))))))
          (close!))))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe [:tuple :keyword :string]]]}
  claimed-workstream
  "The workstream a loop run at `cwd` claims, as [project ws-id], or nil when none resolves —
   `stages/project+ws-from-cwd`, asked once per loop: by `claiming`, or by a record loop that reads
   its ledger before the claim and hands what it resolved to `claiming` as `:ws`."
  [cwd]
  (stages/project+ws-from-cwd cwd))

(defn ^{:malli/schema [:=> [:cat :map [:=> [:cat] :any]] :any]}
  claiming
  "Run `f` holding this workstream's review claim, or hand the caller to
   whoever already has it.

   The workstream is resolved ONCE, here — or handed in as `:ws` by a caller
   that resolved it already, which is then the one claimed — and every round
   appends only to the one whose claim it holds: `f` runs with it bound as
   `stages/*claimed-ws*`, which is what every round's lookup answers. Where none resolves — a cwd outside any session, or
   a core that cannot answer — nothing runs: a loop's claim and its stream are a
   workstream's, so a loop with none would exclude nobody and record its
   progress where no reader of a workstream looks. Losing the claim is not a
   failure of the run — it is the run finding out that the work is already being
   done — so the caller gets :detached or :refused rather than an exception.

   `:target` says WHAT this run is judging, in the caller's own terms, and it is
   published with the claim because a second caller cannot otherwise tell the
   round it asked for from another round of the same kind.

   Under the claim the loop's stream is open (`with-loop-stream`) when
   `:report-atom` is given: the records `:sink` holds and receives reach it.

   A refusal is read from `refused?`, and the holder it carries is the one the
   core's decision named — joined or refused as it is, and followed until its
   stream ends even when it lets the claim go first."
  [{:keys [cwd kind target run-id render-fn report-atom sink] :as opts} f]
  (if-let [[project ws-id :as claimed] (if (contains? opts :ws) (:ws opts) (claimed-workstream cwd))]
    (let [;; The one identity the claim was taken on is the one every round resolves.
          ;; Under the core-restart wait, like every core read and append the loop itself makes
          ;; (`rloop/run-loop`), so what the run writes after its loop — the :review entry, the
          ;; verdict, the blocker — pauses through a restart too rather than being refused by it.
          f   #(binding [stages/*claimed-ws* claimed] (records/awaiting-core-restart f))
          res (activity/with-claim project ws-id
                {:kind kind :target target
                 :run-id run-id}
                (if report-atom
                  #(with-loop-stream {:project project :ws-id ws-id :kind kind :target target
                                      :run-id run-id :report-atom report-atom
                                      :sink (or sink (frontend/sink-of report-atom))}
                     f)
                  f))]
      (if-not (activity/refused? res)
        res
        ;; The holder the core's refusal named, acted on as named: re-read, a holder that let go
        ;; in between would leave nothing to join, and this caller would take the claim again.
        (join-or-refuse! {:kind kind :target target :render-fn render-fn}
                         (activity/refused res) project ws-id)))
    (do (binding [*out* *err*] (println (no-workstream-lines cwd)))
        :refused)))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  run-context
  "What this run can and cannot reach, as {:has [..] :missing [..]}.

   A review outside a nido session still runs, and should — but it runs WITHOUT
   the convergence cache, the ledger, the design record and the project stance,
   and every one of those absences changes what the loop does. It skips nothing,
   judges against no invariants, writes no entry, and reports exactly as a full
   run does. The loss was recorded nowhere at all, so a thin run and a complete
   one produced indistinguishable reports and only the second was trustworthy.

   `:repl` is `stages/session-repl`, resolved once for the run: the fixers and the verdict judge
   read it from here rather than each looking for a REPL of their own."
  [cwd]
  (let [repl    (stages/session-repl cwd)
        ws      (stages/project+ws-from-cwd cwd)
        design  (when ws (stages/discover-design-record cwd))
        stance  (when ws (stages/read-stance (first ws)))
        checks  [["workstream ledger" (boolean ws)]
                 ["convergence cache" (boolean ws)]
                 ["design record"     (boolean design)]
                 ["project stance"    (boolean stance)]
                 ["session nREPL"     (boolean (:port repl))]]]
    {:has     (mapv first (filter second checks))
     :missing (mapv first (remove second checks))
     :repl    repl}))

(defn- missing-line
  "The line a run prints for what `run-context` found missing, or nil when nothing is.

   Two lines, because the two absences cost different things. Outside a workstream the run
   has no cache, ledger or design. Inside one, only the design (and perhaps the stance) is
   missing: that is a plain workstream's design-less review, and it still skips converged
   layers and records its entry. A missing session nREPL costs neither, only the tests a fixer
   or the verdict judge could have run, and is said on a line of its own."
  [{:keys [missing repl]}]
  (let [records (remove #{"session nREPL"} missing)]
    (some->> [(when (seq records)
                (str "review-loop: running WITHOUT " (str/join ", " records)
                     (if (some #{"workstream ledger"} records)
                       " — this run cannot skip converged layers, judge against a design, or record what it found"
                       (str " — a design-less review: no invariant is checked, and a structural finding"
                            " is parked for you rather than handed to a fixer"))))
              (when-let [why (:none repl)]
                (str "review-loop: no session nREPL — " why "; no test runs over a REPL in this run"))]
             (remove nil?)
             seq
             (str/join "\n"))))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  no-yardstick
  "Why this cwd may not have its implementation reviewed, as `{:reason :lines}`,
   or nil when it may.

   The diff loop exists to judge an implementation against what it was supposed
   to be, and the design record is that yardstick: `prompts/design-block` renders
   it to the warden, and the warden's park grounds are written against its
   invariants. Without one the warden is told the OPPOSITE of what the loop is
   for — \"do NOT park anything for contradicting an invariant: with no stated
   invariant there is nothing for a finding to contradict\" — so the one clause
   that keeps a design question away from a fixer cannot fire.

   What that cost, measured before this refused: of 108 workstreams that ran a
   review, 36 held a design record. Of the findings a reviewer marked
   `structural` — its own word for \"this is about where a boundary sits and I
   have not been given the design to judge it against\" — and that carried no
   composition kind to route them, 10 of 13 went to a fixer and not one was ever
   parked. A design question patched into invisibility is the exact outcome
   `review_prompt.md` names as the thing the `reach` field exists to prevent.

   So a workstream that runs nido's recipe (`standing/activated?`) is REFUSED
   rather than degraded: it owes a design, and a review without one is the
   failure above.

   A PLAIN workstream owes none, and its review runs design-less instead. Both
   of the costs above are answered there by something other than a refusal:
   `stages/designless-ruling` parks the structural finding a fixer would have
   patched, and the `:review` entry says `:yardstick :none`, so the run cannot
   be mistaken for one judged against a design.

   Two grounds, because they have different remedies. A cwd belonging to no
   workstream has nowhere for a record to live at all. An activated workstream
   without one is owed a stage, and the ledger already knows which — `pipeline/of` is asked
   rather than the remedy being guessed, so a workstream that never got a
   baseline is not told to go and write a design.

   A third ground shares the second's check: a workstream whose design has
   LANDED holds a record and no yardstick — `stages/delivered-design` — and the
   diff on it is other work. Its remedy is a design for that work, never the
   stage the ledger says is owed, which for a closed workstream is nothing. It
   refuses a plain workstream too: the design is still there, so the `:review`
   entry would have no design to cite and be refused as `:no-design`.

   The record loops are not gated by this and must not be: `bb nido:review:baseline`
   and `bb nido:review:design` are how a workstream comes to HAVE a record, and
   they run through `record-loop-cmd*`, not here."
  [cwd]
  (if-let [[project ws-id] (stages/project+ws-from-cwd cwd)]
    (when-not (stages/discover-design-record cwd)
      (if-let [spent (stages/delivered-design cwd)]
        {:reason :design-delivered
         :lines  [(str "review-loop: REFUSED — this workstream's design record (entry "
                       (:seq spent) ") has already landed.")
                  ""
                  "  A :merged follows it, so its code is on main and the diff here is"
                  "  other work. Judged against it, every invariant it names holds"
                  "  vacuously over files it never mentions, and the verdict is :sound"
                  "  for a change nobody designed."
                  ""
                  "  Give this work its own workstream (bb nido:workstream:fork), or"
                  "  write a design record for it here, then review."]}
        (when (some-> (ws/read-ws project ws-id) standing/activated?)
          (let [due (:stage (:next (pipeline/of project ws-id)))]
            {:reason :no-design-record
             :lines  (cond-> ["review-loop: REFUSED — this workstream holds no design record."
                              ""
                              "  The loop judges an implementation against the design it"
                              "  committed to. With no record the warden holds no invariant to"
                              "  weigh a finding against, so a finding that puts the DESIGN in"
                              "  question is handed to a fixer as an ordinary defect — which"
                              "  settles it by making it invisible."
                              ""]
                       due       (conj (str "  This workstream is owed " (name due)
                                            " — run that, then review."))
                       (nil? due) (conj "  Write the design record first, then review."))}))))
    {:reason :no-workstream
     :lines  ["review-loop: REFUSED — this directory belongs to no nido workstream."
              ""
              "  There is no ledger here, so there is no design record to judge"
              "  against and nowhere to write what the review found. Run this from"
              "  a session worktree."]}))

(def diff-remedies
  "The ways a diff run can end, and what each one asks of the reader.

   `nido.review.loop/engine-statuses` and `nido.review.stages/stage-statuses`
   are together the diff loop's whole terminal vocabulary, and every member of
   them needs a line here: a status with none arrives as the bare word this map
   exists to replace. Neither of those sets can see this one — they are declared
   two bands down — so a test is what holds the three together.

   Data rather than a cond, for the reason `shared-remedies` is: no two of these
   may collapse onto a shared line, and what separates them is what a reader
   does next rather than how the run felt. `:clean`, `:nothing-to-review` and
   `:review-failed` all end a run reporting no finding, and they mean a verdict,
   an empty diff and no verdict at all."
  {;; ── the run reached the end of what it can do ──
   :converged "the warden stopped with nothing still owed and every layer read quiet twice — every finding was fixed, closed or declined"
   :clean "two readings of the same diff each reported nothing"
   :dry-run "nothing was fixed"

   ;; ── it stopped holding something only you can settle ──
   :unresolved "the warden stopped the round with findings still owed — no fixer was asked for them"
   :escalated "a finding contradicts an invariant the design names, so what is in question is the design rather than its execution"
   :unfixable "raised round after round and never moved, or a park that has stood too long — the loop has nothing further to offer them"
   :no-progress "the round changed nothing the reviewers can see — the findings it left are what you get"
   :fix-declined "every fixer read what it was handed and said no — the findings stand, with their reasons beside them in the report"
   :fix-timed-out "a fixer was killed on its budget with the tree untouched — nothing was decided, so the findings stand for want of time and the run wants more room rather than a re-run"
   :fix-launch-failed "a fixer was launched and claude refused it before a turn — nothing was attempted there, so the findings are untried rather than resisted; what is broken is the machinery, and the layer's fix-<layer>-round-N.err.log in the run dir says how"
   :fix-unrouted "no finding reached a layer a fixer can touch — what is in question is the routing, not any repair"
   :fix-rolled-back "every repair was refused by the rebase and put back, so the branch is exactly what was reviewed — a re-run earns the same refusal; what is in question is the layer order"
   :max-iters "the cap you passed was reached with findings open — this is not convergence; the last round's findings were handed to fixers and no round read what they did"
   :owed-second-reading "the cap you passed was reached with no finding open, only layers read quiet once and owed the second reading convergence takes — re-run to read them, there is nothing to repair"
   :stalled "rounds kept finding nothing while leaving the same things open — the loop was circling, and a re-run circles the same way"

   ;; ── the branch is holding conflict markers ──
   ;; Named apart because they say different things about what put the markers
   ;; there, and one of them costs a round's work: on :fix-conflicted the
   ;; repairs below the conflict have landed and the fixers above it never ran.
   :fix-conflicted "a repair conflicted the layers above it and would not roll back, so the branch is holding markers — resolve them and re-run; the repairs that did land are kept"
   :stack-conflicted "the branch was already holding markers before a reviewer read a line — resolve them and re-run; nothing was reviewed"
   :stratum-undeclared "a layer names a stratum the governing design does not declare — amend the design or correct the layer's Stratum:, and re-run; nothing was reviewed"

   ;; ── nothing was learned about the branch ──
   :nothing-to-review "every diff was empty — nothing was read, so this is not a clean bill; check the base you passed"
   :review-failed "the reviewer broke, or the round could not be prepared for one (the error above says which) — this is not a clean bill, and the branch is unjudged"
   :reviewer-unavailable "the reviewer could not be run — every target it did not read is unjudged, and a loop launched in the next five minutes is refused rather than sent to the same wall"
   :claim-lapsed "a reviewer, or the run between rounds, was stopped because the run's review claim lapsed — the line above says why: the core refused a renewal because another run took the workstream while this one was not renewing (a host suspend or freeze the line names, or a core outage); no clock was reached, so more :wall-clock changes nothing — re-run once the holder is done"
   :timed-out "a clock stopped the run, and the line above names it — every target not read by then is unjudged; where it names a core turn's deadline, more :wall-clock buys nothing"
   :warden-indeterminate "the warden returned no decision, so nothing was attributed and no repair was attempted — re-run"
   :workspace-drifted "the working copy moved after the reviewers read it, so no further repair could land on the tree they judged — the repairs that landed first are kept; re-run"
   :usage-limited "the account's usage limit refused an agent the run needed, so nothing past that point was decided — no relaunch was attempted, since it meets the same limit; re-run after the reset named above"

   ;; ── the branch was judged, and jj would not let the loop act on it ──
   :stack-unmovable "jj refused a step the loop needed on the stack after the review and the rulings, which both stand, as do the repairs that landed first — the error above names the step and what jj said, or every layer still owed a repair is immutable and `never attempted` says why; clear that before re-running, or the re-run reviews whatever jj left"})

(defn ^{:malli/schema [:=> [:cat :map :map :any] [:sequential :string]]}
  outcome-lines
  "What a finished run says on the terminal: the status, the particulars only
   this run holds, and the sentence saying what the status asks of you.

   Returned rather than printed so the sentences can be asserted on — this is
   the whole of what an operator gets when the run is over, and the report it
   points at is read from the loop's stream by the command it names.

   `final` is the terminal ctx and `report` is the whole run; both are needed
   because a ctx is rebuilt every round, so anything a middle round did is
   remembered by the report alone."
  [final report run-id]
  (let [status (:status final)
        {:keys [unavailable conflicted drift]} final
        refused  (refused-repairs final)
        unstarted (stages/unstarted-fixers (get-in final [:carry :fixer-launches]))
        reshaped (report/applied-reshapes report)]
    (cond-> [(str "review-loop: " (name status) " · report " (records/report-command (str run-id)))]
      ;; A reviewer that refused said what it wants — credits, a login, an hour
      ;; to come back at — and a reader standing here has nowhere else to have
      ;; got that from.
      unavailable
      (conj (str "  " (:message unavailable)))

      ;; Which clock stopped the run, or why its claim lapsed: the loop's sentence when it stopped
      ;; between rounds, the stopped launch's otherwise. The remedy line leans on it.
      (and (#{:timed-out :claim-lapsed} status) (or (:stopped final) (:error final)))
      (conj (str "  " (or (:stopped final) (:error final))))

      ;; What the reviewer DID read before it became unavailable, which the
      ;; remedy line cannot say: a run that lost its reviewer in round two had
      ;; read and ruled on targets, and read alone it claims the whole branch
      ;; was left unjudged.
      (and unavailable (pos? (:reviewed (report/coverage report))))
      (conj (str "  " (:reviewed (report/coverage report))
                 " target(s) read before the reviewer became unavailable"))

      ;; The ids `jj resolve` takes. The conflict is mid-stack, so
      ;; `jj resolve --list` answers that the branch is clean and these are the
      ;; only pointer at what to open.
      (seq conflicted)
      (conj (str "  conflicted: " (str/join ", " conflicted)))

      ;; The repairs that were written and put back. On :fix-rolled-back the
      ;; remedy line below says the branch is unchanged and a re-run earns the
      ;; same refusal — which layer collided with which is what turns that into
      ;; something to do, and it is what a reorder would have to be aimed at.
      (seq refused)
      (conj (str "  refused: "
                 (str/join ", "
                           (for [{:keys [layer conflicted]} refused]
                             (str (or layer "the branch")
                                  (when (seq conflicted)
                                    (str " (conflicted "
                                         (str/join ", " conflicted) ")")))))))

      ;; The two revisions the refusal is ABOUT. The remedy line below says the
      ;; tree moved; without these the operator cannot tell a rebase they did
      ;; themselves from one another session made, which decides whether a
      ;; re-run is the whole answer.
      drift
      (conj (str "  " (when (:reviewed-at drift) (str "reviewed at " (:reviewed-at drift) ", "))
                 "tree now at " (or (:now drift) "a revision jj would not name")))

      ;; What to do before the re-run the remedy line asks for, when that is
      ;; not the whole answer: on a stale working copy the re-run cannot start,
      ;; and a fixer's uncommitted edits exist only in the patch it names.
      (:recover drift)
      (conj (str "  " (:recover drift)))

      ;; Who staled it, when another operation did: the newest operation since
      ;; the copy's last update, by its command line where jj kept one.
      (seq (:moved-by drift))
      (conj (let [{:keys [op args description at]} (first (:moved-by drift))]
              (str "  moved by operation " op (when at (str " at " at)) ": "
                   (or args description))))

      ;; When the run can next be answered, and which agent met the limit.
      (:usage-limit final)
      (conj (let [{:keys [agent type resets-at]} (:usage-limit final)]
              (str "  usage limit" (when type (str " (" type ")")) " refused the " agent
                   (if resets-at (str "; resets " resets-at) "; no reset time given"))))

      ;; The loop rewrote the branch. Said here because the status is about the
      ;; REVIEW and this is about the code the operator is standing in — a run
      ;; that folded two layers otherwise ends on a line about findings, with
      ;; the fold recorded in a JSON file nobody was told to open.
      (seq reshaped)
      (conj (str "  reshaped: "
                 (str/join ", "
                           (for [{:keys [outcome lower upper round]} reshaped]
                             (str outcome
                                  (when (and lower upper) (str " " lower "…" upper))
                                  " (round " round ")")))))

      ;; The layers a fixer was owed and never launched for. On an abort the
      ;; fix phase is otherwise indistinguishable from a round with no work in
      ;; it — same empty fix list, same silence.
      ;; `nil` is the plan's own name for a branch with no layers, which is most
      ;; sessions — printed bare it is an empty gap where a name should be.
      (seq (:unattempted final))
      (conj (str "  never attempted: "
                 (str/join ", " (map #(str (or (:layer %) "the branch")
                                          (when (:reason %) (str " (" (:reason %) ")")))
                                     (:unattempted final)))))

      ;; The layers claude would not start a fixer on. The remedy line says the
      ;; machinery failed; which layer, and the exit it failed with, is what
      ;; says which err.log to open.
      (seq unstarted)
      (conj (str "  never started: "
                 (str/join ", "
                           (for [{:keys [layer round exit-code]} unstarted]
                             (str (or layer "the branch") " (round " round
                                  (when (some? exit-code) (str ", exit " exit-code))
                                  ")")))))

      ;; The layers a cap left on one quiet reading, which is all :owed-second-reading is
      ;; waiting on and so all a re-run will read.
      (seq (get-in final [:owed-reading :read-once]))
      (conj (str "  owed a second reading: "
                 (str/join ", " (map #(or % "the branch")
                                     (get-in final [:owed-reading :read-once])))))

      ;; The parks the run stopped on. Read under :unfixable alone they are
      ;; findings repaired and re-raised, and no repair was ever aimed at one:
      ;; a park dispatches nothing, so what ran out is the time it may stand.
      (seq (:parks-stood final))
      (conj (str "  parks stood unanswered: "
                 (str/join ", "
                           (for [k (:parks-stood final)
                                 :let [since (get-in final [:carry :parks k :since])]]
                             (str k (when since
                                      (str " (parked round " since ", stopped round "
                                           (:iter final) ")")))))))

      ;; Rulings the last warden made that no fixer was launched for — see
      ;; `report/ruled-not-dispatched`. A re-run re-reads and re-rules them, so the sweep
      ;; each was ordered with is said here or lost.
      (seq (report/ruled-not-dispatched final))
      (conj (str "  ruled, never dispatched: "
                 (str/join ", "
                           (for [{:keys [id owner-layer sweep]} (report/ruled-not-dispatched final)]
                             (str id " (" (or owner-layer "the branch")
                                  (when sweep ", sweep") ")")))))

      :always
      (conj (str "  → " (or (diff-remedies status)
                            (str "unrecognised terminal status: " status)))))))

(defn- record-deviations!
  "Stamp the run's deviations onto their layers — see
   `layers/record-deviations!` — and answer what became of them, in the shape
   `report/with-deviations` records: `:owed` is every layer a kept deviation
   belongs to, `:stamped` the ones whose commit message took the line, and
   `:because` a failure that took the whole pass.

   Here rather than in a stage because it REWRITES layer commits, and a stage
   doing that mid-run would move the tree out from under the round's own drift
   guard, exactly as a reshape does; the reshape stage carries a re-pin for it
   and this needs none, because the loop has ended. A dry run stamps nothing and
   owes nothing.

   Two kinds: the warden's, and the broken intermediates its routing left —
   see `stages/broken-intermediates`, derived here from the run's final
   rulings. Each is stamped on the layer whose claim its `of` quotes — see
   `layers/claim-layer` — and on its `owner-layer` when no layer's claims hold
   that sentence. A deviation on an unlayered branch has no such commit and is
   left to the ledger.

   Best-effort, and SAYS SO when it fails. A throw here would take the run's
   whole tail with it — the design verdict, the halt, the queued analysis — for
   a line in a commit message; but swallowing it silently would leave a claim
   the loop knows is false shipping to the PR with nothing anywhere saying the
   stamp was attempted. The ledger entry is already written by this point and
   still holds the finding, so the warning names what a reader has to do by
   hand.

   The two lists rather than one because the stamp is best-effort PER LAYER as
   well: a `jj describe` that fails drops its label from `:stamped` and changes
   nothing else, so a partial stamp is legible only as the difference."
  [cwd config final]
  (let [ruled  (when-not (:dry-run? config)
                 (into [] (filter #(= :deviation (:disposition %)))
                       (verdict/kept-across-run final)))
        rounds (conj (mapv :findings (:history final)) (vec (:findings final)))
        owed   (into [] (distinct) (keep :owner-layer ruled))]
    (try
      (if-let [stack (when-not (:dry-run? config) (not-empty (stages/session-stack cwd (:base config))))]
        (let [claims (layers/layer-claims cwd stack (pass/merge-base cwd (:base config)))
              devs   (into (mapv #(assoc % :owner-layer (layers/claim-layer claims %)) ruled)
                           (stages/broken-intermediates
                            (mapv stages/layer-label stack)
                            (into {} (map (juxt :label :claim)) claims)
                            rounds))]
          {:owed    (into [] (distinct) (keep :owner-layer devs))
           :stamped (if (seq devs) (layers/record-deviations! cwd stack devs) [])})
        {:owed owed :stamped []})
      (catch Throwable e
        (println (str "review-loop: ⚠ could not record this run's deviations on their"
                      " layers — " (ex-message e)
                      "\n  the findings are in the :review ledger entry; the layer"
                      " commits still carry the claims they qualify"))
        {:owed owed :stamped [] :because (ex-message e)}))))

(defn- record-post-loop-writes!
  "Fold what the run's two post-loop writes did into the loop's report, and say on the
   terminal what each of them changed or failed to.

   Beside `record-verdict!` and on its argument. All three are records written
   after the run has ended, each can fail without failing the run, and each used
   to account for itself in a `println` alone — which the run dir does not keep,
   so a `:review` entry the ledger refused and one it took left identical
   evidence. What the next run inherits turns on which of the two happened."
  [entry deviations report-atom]
  (frontend/amend! report-atom #(-> %
                                    (report/with-review-entry entry)
                                    (report/with-deviations deviations)))
  (when (seq (:stamped deviations))
    (println (str "review-loop: recorded a Deviation on "
                  (str/join ", " (:stamped deviations))
                  " — it ships in the layer's commit message and in the PR"
                  " /squash generates from it")))
  ;; A side record that fails invisibly is how a whole class of run came to
  ;; leave no ledger entry at all: the ledger's status enum did not admit
  ;; :unfixable, every append on that status was refused, and the refusal went
  ;; to a stderr stream nobody keeps. Said here whether the workstream would not
  ;; take the entry or there was no workstream to take it — either way the
  ;; report is the only copy of this run.
  (when-not (= :appended (:ledger entry))
    (println (str "review-loop: ⚠ no :review entry reached a ledger"
                  (when-let [b (:because entry)] (str " — " b))
                  "\n  this run is recorded in its loop stream alone — `"
                  (records/report-command (:run-id @report-atom)) "`"))))

(def unavailable-window-ms
  "How long after a run ended with its reviewer unavailable a new diff loop on the
   same reviewer is refused.

   Fixed, and short, because it is not the vendor's estimate and must not become
   one. Codex's `try again at` named a date four days out on a quota that had
   cleared inside twenty-four minutes, so a gate that waited for it would report
   a working reviewer as absent for days. What this catches is the replay: the
   two observed relaunches onto the same refusal came 56s and 70s after the run
   before them ended, and each spent a round of refused launches plus an
   analysis session."
  (* 5 60 1000))

(defn- unavailable-path
  "Where the last unavailability of `reviewer` is kept. One file per reviewer and
   none per workstream: a quota is the account's, and the third replay on
   2026-09-15 was a different project from the run that met it."
  [reviewer]
  (str (fs/path (cstate/nido-root) "review" "unavailable" (str (name reviewer) ".edn"))))

(defn- remember-unavailable!
  "Keep `unavailable` — `launch/run-reviewer!`'s :unavailable — as `reviewer`'s latest,
   stamped with when this run met it. Best-effort: a record that cannot be written
   costs the next launch its refusal, never this run its ending."
  [reviewer unavailable at]
  (try
    (let [path (unavailable-path reviewer)]
      (fs/create-dirs (fs/parent path))
      (spit path (pr-str (assoc unavailable :observed-at (str at)))))
    (catch Throwable _ nil)))

(defn- recently-unavailable
  "Why a diff loop judged by `reviewer` may not start at `now` (an Instant), as
   `{:reason :lines}`, or nil when it may: nil unless a run met the reviewer
   unavailable less than `unavailable-window-ms` ago. The stored sentence is
   printed whole, since it names the remedy, but its `:retry-at` decides nothing."
  [reviewer now]
  (when-let [{:keys [message observed-at]}
             (try (edn/read-string (slurp (unavailable-path reviewer)))
                  (catch Throwable _ nil))]
    (when-let [seen (try (Instant/parse observed-at) (catch Throwable _ nil))]
      (let [age (- (.toEpochMilli ^Instant now) (.toEpochMilli seen))]
        (when (< -1 age unavailable-window-ms)
          {:reason :reviewer-recently-unavailable
           :lines  ["review-loop: REFUSED — the reviewer was unavailable moments ago."
                    ""
                    (str "  " (name reviewer) " at " observed-at ": " message)
                    ""
                    (str "  A run launched now would meet the same refusal on every target."
                         " Retry after " (.plus seen (java.time.Duration/ofMillis unavailable-window-ms)) ",")
                    "  or pass :ignore-unavailable? true if you know it has lifted."]})))))

(defn- review-branch!
  "Drive the loop over the branch and record what it found, returning the
   terminal status.

   Split from `loop-cmd*` for the same reason `record-loop-body` is split from
   its command: what happens once the claim is held is a story of its own, and
   the command in front of it is now two decisions rather than one — take the
   claim, and settle what died on this tree before anything reads it."
  [{:keys [cwd config clock report-atom]}]
  (let [ended  (frontend/with-live-display
                 {:report-atom report-atom :clock clock}
                 (fn [emit] (rloop/run-loop (assoc config :emit emit))))
        ;; A degenerate reply is one bad sample, not the vendor away: no later run waits on it.
        _      (when (and (= :reviewer-unavailable (:status ended)) (:unavailable ended)
                          (not= :degenerate-output (get-in ended [:unavailable :signal])))
                 (remember-unavailable! (:reviewer config) (:unavailable ended) (clock)))
        ;; The verdict BEFORE the :review entry, because what it answers changes
        ;; what the run is owed and so the status that entry publishes — see
        ;; `verdict/settled`. A quiet run whose only debts the verdict answers
        ;; from the code ends as its rounds read, not `unresolved` with a gate
        ;; asking a person the same thing.
        ;;
        ;; A pass killed mid-reading still leaves the entry and the halt the run
        ;; had before it started: the pass is an agent reading code for minutes,
        ;; and a stop there used to leave an escalated run with no gate after it,
        ;; which the next run repaid a whole round to rebuild.
        judged (nprocess/with-exit-note
                 #(do (append-review-entry! cwd ended @report-atom)
                      (append-blocker! cwd ended nil))
                 #(design-verdict cwd ended @report-atom config))
        final  (verdict/settled ended (:verdict judged))
        status (:status final)
        _      (frontend/amend! report-atom report/with-settlement final)
        entry  (append-review-entry! cwd final @report-atom)
        ;; After the ledger entry, because the entry is the record everything
        ;; downstream reads and this rewrites commits. Before the outcome lines,
        ;; so what the run says it did includes it.
        devs   (record-deviations! cwd config final)]
    ;; The status names the condition and `diff-remedies` says what it asks
    ;; of whoever ran this. A coordinator-driven round says it a second
    ;; time, through the lane's disposition and a gate entry; a round a
    ;; person ran themselves says it here or nowhere.
    (run! println (outcome-lines final @report-atom (:run-id config)))
    (record-post-loop-writes! entry devs report-atom)
    ;; The verdict's entry BEFORE the halt, because it is the answer to the question
    ;; the halt asks: a halt filed first is a gate offering to decline findings the
    ;; run already knew how to repair.
    ;;
    ;; The halt survives a verdict pass that fails, because that pass catches its
    ;; own exceptions and answers nil — the only loss is the third branch.
    (let [outcome (some->> judged (record-design-verdict! cwd))]
      (record-verdict! outcome report-atom)
      (print-verdict! (:verdict outcome))
      (when-let [b (append-blocker! cwd final (:verdict outcome))]
        (println (str "review-loop: ⚠ " (:summary b)))
        (println "  → answer it at the workstream gate; the loop has no move for it")))
    ;; Last, so the analysis session finds everything this run wrote — the
    ;; report, the :review ledger entry and the design verdict are all on
    ;; disk by the time the envelope exists. The verdict is also IN the
    ;; envelope, read back off the report `record-verdict!` just folded it
    ;; into, so moving this line above that one would publish a headline
    ;; that silently drops it.
    ;; Sealed and flushed first: the analysis reads the run back off its stream, and a record
    ;; still queued when it opens it is a round or a verdict it never sees.
    (when (sealed-for-readers? report-atom (:run-id config))
      (queue-analysis! cwd final @report-atom config (:ws-id entry)))
    status))

(defn- reviewer-of
  "Who judges this run's rounds: `override`, else the `:reviewer` of the
   project `cwd` is a session of — see `launch/reviewer-for`.

   Once, as the run starts, and carried on its config from there. Read per round,
   a projects.edn edited mid-run would put two reviewers on one run. A cwd in no
   nido session has no project to ask, and the default stands."
  [cwd override]
  (launch/reviewer-for override
                      (some->> (lifecycle/session-from-cwd cwd) :project
                               (get (config/read-projects)) :reviewer)))

(defn- host
  "The process running a loop over `cwd`, as its report's `:host` — see
   `provenance/host` — naming the session `cwd` is a worktree of, when it is one."
  [cwd]
  (provenance/host (try (lifecycle/session-from-cwd cwd) (catch Exception _ nil))))

(defn- diff-cap-warning
  "A line for a diff-loop cap under 3, or nil. Round 1's repairs are read by round 2, and that
   reading is the one most likely to find what round 1 missed; under 3, whatever it finds is
   repaired with no round left to read it, and the run ends :max-iters on code nobody read."
  [max-iters]
  (when (and max-iters (< max-iters 3))
    (str "⚠ :max-iters " max-iters " ends the run on a repair no round reads whenever the reading"
         " after round 1's repairs finds anything — pass 3 or more, or none")))

(defn- owed
  "What the run still owes, for the status it stops as: `verdict/still-owed`, and the round's
   undecided design check when it has one. The second is no row of the ledger's — the next run
   checks the design again, and a row would hand it to reviewers that cannot run a checker — but
   a run holding it has not converged."
  [ctx]
  (cond-> (vec (verdict/still-owed ctx))
    (:design-undecided ctx) (conj (:design-undecided ctx))))

(defn- loop-cmd-run!
  "The diff loop proper, on a cwd `no-yardstick` has already cleared. Split from
   `loop-cmd*` so the refusal reads as one branch rather than as a guard buried
   inside a forty-line binding."
  [{:keys [cwd base max-iters dry-run? budget fixer-model reviewer clock-ran]}]
  (let [base       (or base "main")
        run-id     (str "review-" (random-uuid))
        clock      #(Instant/now)
        context    (run-context cwd)
        config     {:cwd cwd :base base
                    :repl (:repl context)
                    ;; No default cap: the loop runs until it converges,
                    ;; escalates, or stops making progress. :max-iters only
                    ;; caps it when the caller explicitly asks for a cap.
                    :max-iters max-iters
                    :wall-clock-ms (:wall-clock-ms clock-ran)
                    :wall-clock-source (:wall-clock-source clock-ran)
                    ;; No run of the diff loop is read for how long its rounds take, so round 1
                    ;; is held to what one launch is given.
                    :round-need-ms (launch/budget-ms! (or budget default-launch-budget))
                    ;; The per-launch wall clock, which is a different thing and
                    ;; DOES default — see default-launch-budget.
                    :budget    (or budget default-launch-budget)
                    :dry-run?  (boolean dry-run?)
                    ;; The FIXER's model, and nobody else's. It is here rather
                    ;; than defaulted because the fixer is the one launch whose
                    ;; cost is dominated by generation: measured over 81 launches
                    ;; its wall is 69% API time, and 62% of what it generates is
                    ;; thinking. Nothing else in the loop has that shape — the
                    ;; reviewers are codex and the warden answers in one turn.
                    :fixer-model fixer-model
                    ;; Who judges each target: codex unless the run or its
                    ;; project says otherwise, with claude standing in for a
                    ;; codex out of quota. See `launch/run-reviewer!`.
                    :reviewer  (reviewer-of cwd reviewer)
                    :run-id    run-id
                    :clock     clock
                    ;; What the engine cannot ask for itself: it never looks
                    ;; inside a finding, so the pipeline that knows what a
                    ;; disposition means is the one that says whether anything
                    ;; is still owed — by the one derivation the entry and the
                    ;; headline count, so a status cannot say `converged` over
                    ;; a remainder they publish.
                    :owed      owed
                    ;; Also what the engine cannot ask for itself: whether the
                    ;; round moved the code. Without it a repeated finding set
                    ;; is read as a stall, and a defect class the fixers are
                    ;; still narrowing repeats its handles by construction — one
                    ;; run ended that way on the round after it landed two
                    ;; repairs, throwing away a ruling that named two untried
                    ;; remedies.
                    :changed?  stages/round-changed?
                    ;; A repair is aimed at a layer, so a finding the warden
                    ;; re-attributes has not been attempted where it now points.
                    ;; Without this the give-up counter reads three attempts at
                    ;; the wrong layer as three failures and stops the run on
                    ;; the round that first aimed it correctly.
                    :attempt-key (stages/default-attempt-key stages/default-finding-key)
                    ;; And a park aims no repair anywhere, so the round it was
                    ;; ruled in is not an attempt at all. Without this the
                    ;; counter gives up on a defect the loop tried once and then
                    ;; put to a human, ahead of the rule that governs a standing
                    ;; park and outside the one that decides which parks stop a
                    ;; run.
                    :attempted?  stages/repair-attempted?
                    ;; The warden is the stage that judges; everything after it
                    ;; repairs. A run whose terminal condition is already
                    ;; decided must not go on to spend fixer launches and land
                    ;; commits that no round will ever review — which is exactly
                    ;; what the last round of an :unfixable run was doing.
                    :judged-after :warden
                    ;; A round sent on only to read a quiet layer a second time
                    ;; is not counted against the cap, and a cap that falls
                    ;; there says so — see `stages/owed-reading`.
                    :owes-reading stages/owed-reading
                    ;; What the last warden ruled is dispatched before the cap
                    ;; ends the run, and beside an escalation, so a ruling is
                    ;; never answered by hand between runs for want of a round.
                    :repair-at-cap? true
                    :repair-before-escalate? stages/repair-before-escalate?
                    ;; The diff loop's own program, how its findings are told
                    ;; apart, and the refusal of its stack that ends a run. The
                    ;; engine names none of them.
                    :pipeline     stages/diff-pipeline
                    :finding-key  stages/default-finding-key
                    :terminal-reasons stages/terminal-reasons}
        report-atom (frontend/report-atom (report/init (cond-> {:run-id run-id :cwd cwd :base base
                                                                :started-at (str (clock))
                                                                :context context
                                                                :machinery (provenance/loaded-from cwd)
                                                                :host (host cwd)}
                                                         ;; So a reader of the report alone — the
                                                         ;; analysis backfill — refuses a dry run as
                                                         ;; the run's own exit did, whatever status
                                                         ;; it ended on.
                                                         dry-run? (assoc :launch {:dry-run? true}))))
        _ (some-> (provenance/warning (:machinery @report-atom)) println)
        _ (some-> (diff-cap-warning max-iters) println)
        _ (some-> (missing-line context) println)
        _ (some-> (off-position-line cwd :diff-review) println)]
    ;; Everything from here runs under the claim, which is what makes a second
    ;; invocation join this run instead of reviewing the same tree from
    ;; underneath it. A caller that could not take it never reaches the engine.
    (claiming
     {:cwd cwd :kind :diff-review :run-id run-id
      :report-atom report-atom
      ;; WHAT this reviews, so a second invocation against another base is
      ;; refused rather than attached to a review of a different diff.
      :target {:base base}}
     (fn []
       ;; Under the claim and before a reviewer reads a line, which is the only
       ;; moment either half of this is sound: holding the claim is what makes
       ;; every other `running` report on this tree a dead process, and a
       ;; refusal after the reviewers have run is one that already paid for
       ;; itself. A review outside a nido session takes no claim, has excluded
       ;; nothing, and settles nothing — see `reconcile/orphans`.
       (let [orphaned (reconcile/settle! {:cwd cwd :run-id run-id})]
         (run! println (orphans-settled-lines orphaned))
         (if (:proceed? orphaned)
           (review-branch! {:cwd cwd :config config :clock clock
                            :report-atom report-atom})
           (do (binding [*out* *err*]
                 (run! println (orphans-refusal-lines orphaned)))
               :refused)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  loop-cmd* [{:keys [cwd base max-iters dry-run? budget fixer-model reviewer ignore-unavailable?
                     wall-clock]}]
  (let [;; Through the home-aware resolution WHETHER OR NOT a cwd was named. A
        ;; session home is a place an agent legitimately stands, and passing one
        ;; explicitly used to skip worktree-from-cwd entirely — so the run
        ;; resolved no workstream, took the claimless fallback, and two
        ;; invocations given the same home both reviewed the same worktree with
        ;; neither able to see the other. The record loops already resolve this
        ;; way; the diff loop did not.
        given      (or cwd (System/getProperty "user.dir"))
        cwd        (or (lifecycle/worktree-from-cwd given) given)
        clock-ran  (run-clock wall-clock (launch/budget-ms! (or budget default-launch-budget)))]
    ;; BEFORE the run id, the report and the claim, because a refusal that has
    ;; already minted those leaves a run directory and an activity record for a
    ;; review nobody performed — and `reconcile/orphans` then has to tell that
    ;; from a run that died. Nothing has been spent at this point and nothing is
    ;; left behind.
    (if-let [refusal (or (no-yardstick cwd)
                         (when-not ignore-unavailable?
                           (recently-unavailable (reviewer-of cwd reviewer) (Instant/now)))
                         (when (:refused clock-ran)
                           {:lines (:lines clock-ran) :reason (:refused clock-ran)}))]
      (do (binding [*out* *err*] (run! println (:lines refusal)))
          (:reason refusal))
      (loop-cmd-run! {:cwd cwd :base base :max-iters max-iters :clock-ran clock-ran
                      :dry-run? dry-run? :budget budget
                      :fixer-model fixer-model :reviewer reviewer}))))

(def ^:private review-job-margin-ms
  "What a review Job's :budget allows past the run's own wall clock: the run ends itself at its
   wall clock, and this is its report's and its ledger entry's time after that."
  (* 15 60 1000))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :any] fn?] :any]}
  as-review-job
  "Run review verb `task` with `args` — `run`, which runs it here — as a person runs it by hand:
   in no Job (no `NIDO_CORE_JOB`), the verb opens a :review Job owned by the workstream its cwd
   resolves, through coordinator-agent, and runs itself again as that Job's Attempt, so every
   judge, warden, fixer and amender it opens is a Job owned by the review's
   [judges-are-child-jobs]. Its :budget is the run's wall clock (`:wall-clock`, else
   `default-run-wall-clock`) and `review-job-margin-ms`. Inside a Job — a core turn, or that
   Attempt — and for a dry run, `run` runs here and its answer is answered. Otherwise this process
   exits with the exit of the Attempt that ran the verb — 2 when no workstream owns it or no Job
   could be run, saying why. The verbs' bb tasks call it; the verbs themselves run where called."
  [task args run]
  (let [[_ opts] (task-args/split-args args)]
    (if (or (System/getenv "NIDO_CORE_JOB") (:dry-run? opts))
      (run)
      (let [cwd       (str (or (:cwd opts) (System/getProperty "user.dir")))
            [p ws-id] (stages/project+ws-from-cwd (or (lifecycle/worktree-from-cwd cwd) cwd))]
        (if-not (and p ws-id)
          (do (binding [*out* *err*]
                (println (str "nido: a review runs as a Job its workstream owns, and " cwd
                              " resolves none — run it from a session's worktree or home")))
              (System/exit 2))
          (let [wall   (launch/budget-ms! (or (some-> (:wall-clock opts) str) default-run-wall-clock))
                config (or (System/getProperty "babashka.config")
                           (str (fs/path (pcore/nido-source-dir) "bb.edn")))
                answer (agent/launch! {:argv (into ["bb" "--config" config task] (map str args))
                                       :job-type :review
                                       :owner {:kind :workstream :id (client/ws-key p ws-id)}
                                       :budget (str (quot (+ wall review-job-margin-ms 999) 1000) "s")
                                       :cwd cwd})]
            (System/exit
             (case (:answer answer)
               :succeeded 0
               :ended (let [{:keys [ended exit]} (:outcome answer)] (if (= :exited ended) exit 1))
               (do (binding [*out* *err*]
                     (println "nido: the review's Job did not run —" (pr-str answer)))
                   2)))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  loop-cmd [& args]
  (let [[_ opts] (task-args/split-args args)]
    (loop-cmd* opts)))

;; ── Loops over a record, before there is any code ───────────────────────────

(defn- record-loop-title
  "What this loop is judging, for the frame's one title line. The session name
   when there is one — that is what the human running this calls the branch —
   and the workstream id when there is not."
  [cwd kind]
  (let [{:keys [project session]} (or (lifecycle/session-from-cwd cwd) {})
        [p ws-id] (stages/project+ws-from-cwd cwd)]
    (str kind " loop · "
         (cond
           session (str project "/" session)
           ws-id   (str (name (or p "?")) "/" ws-id)
           :else   cwd))))

(def ^:private shared-remedies
  "The ways any record loop can end, and what each one asks of the reader.

   Kept as data rather than a cond, because the one rule this surface has is
   that no two of these may collapse into a shared line: a round that could not
   run and a round that ran and found nothing look identical on a terminal
   unless something insists otherwise."
  {:retreated  "the record was amended below what its own round would check — read the weakenings above before accepting any of it"
   :no-progress "the amender stopped changing anything the judge cares about — the findings below are what it left"
   ;; See `shared-remedy`: :no-progress has two causes and they ask different
   ;; things of a reader. This is the one where nothing was amended.
   ::still-refuted "the same claims are refuted again after being corrected — the amender did its work and the judge found another way each one is false, so these are not going to be settled by wording"
   :unfixable "everything fixable was fixed; what remains was raised three rounds running and did not move — these are for you"
   ;; :unfixable reached at a cap rather than by the give-up counter: see `shared-remedy`.
   ::spent    "the cap ended the run owing an amendment to what is named above, and each has been reworded and refuted again across runs — another rewording at the same strength, by hand or by a re-run, is the circle; weaken it to what the code guarantees, withdraw it, or decide it"
   :disputed   "the judge restated a finding the amender objected to twice — neither can settle it, so you do"
   :stalled    "four rounds running found nothing and left open exactly what the round two before them did — the judges were circling, not converging. What they left open is under :stalled-on: subjects confirmed on one reading that no second reading would pair (a judge that cannot rule them, typically), or subjects one judge keeps leaving unruled. Decide those yourself, or grant the record as it stands; a re-run circles the same way"
   :amend-noop "the amender completed and produced no record and no declaration edit — nothing was appended"
   :amend-launch-failed "the amender never completed — it exited or was killed before answering, so the round's findings are still unanswered and nothing was appended; read its transcript, then re-run"
   :usage-limited "the account's usage limit refused the judge or the amender — nothing was appended and nothing was decided; re-run after the reset named above"
   :amend-unreadable "the amender's answer would not parse as EDN"
   :amend-invalid "the ledger refused the amended record, and refused the amender's repairs of it too — or the amender's answer kept naming finding numbers no numbered line carries"
   :canvas-unverified "the declaration's listing timed out over the amender's canvas edit, or gave no answer twice — the edit was put back and nothing was appended; its canvas as it left it is kept in the run dir, the case to list again against fukan"
   :declaration-moved "the declaration this run amended in its own tree changed in the worktree since the run laid it over, so carrying the amendment's canvas edit back would overwrite someone else's — nothing was appended and the amender's edit was put back; settle the worktree's canvas/ and re-run"
   :declaration-uncarried "the amendment was appended, but its canvas edit did not reach the worktree — a write failed, or someone changed a path there after the run laid it over, which was left as it stands — the paths still owed there are named above, with where the run dir keeps them; settle them into the worktree's canvas/ before the next run, which otherwise reads a declaration without the amendment's edit"
   :amend-touched-code "the amender wrote to the paths named above; whatever it wrote is still there, and its answer was not appended — if the answer is right, append it with the command above rather than re-typing it"
   :dry-run    "nothing was amended"
   :no-workstream "run this from a nido session — its worktree or its session home"
   :goal-superseded "a later intent replaced the goal this record stands on while the round read it, so the ledger refused the judgement — nothing was banked; survey against the live goal (the judge phase's :append-refused names it) and judge that record"
   :ledger-lost "the workstream this run was judging stopped resolving from its worktree mid-run — the session was restarting under it; nothing is missing, so re-run once the session is back up"
   :codex-failed "the judge did not run — this is NOT a clean result"
   :reviewer-unavailable "the judge's vendor would not run it, retries included — the judge phase's detail quotes why; NOT a clean result"
   :claim-lapsed "the judge, or the run between rounds, was stopped because the run's review claim lapsed — the line above says why: the core refused a renewal because another run took the workstream while this one was not renewing (a host suspend or freeze the line names, or a core outage); no :budget or :wall-clock was reached, so more of either changes nothing — re-run once the holder is done; nothing was recorded as verified; NOT a clean result"
   :timed-out "a clock stopped the run, and the line above names it — where it names a core turn's deadline, more :wall-clock buys nothing; nothing was recorded as verified; NOT a clean result"
   :no-output  "the judge ran and wrote nothing — NOT a clean result"
   :unusable-answer "the judge answered, but not in a form a record accepts"
   :round-crashed "the round threw before it could degrade"
   :subjects-undeclared "a claim is about something the declared design does not hold — declare it in canvas/ or correct the record's element; no judge was launched"
   :declaration-unreadable "fukan could not list the declared design, so no subject was resolved and no judge was launched — `bb nido:design:check` shows why"})

(defn- shared-remedy
  "The shared line, plus the one status whose meaning depends on what the round
   actually did.

   :no-progress means the finding set repeated, and with a record loop's
   identity that has two causes. An amender that produced nothing is the one the
   default line describes. The other is an amender that corrected exactly what
   was named, and a judge that came back with a DIFFERENT way the same claim is
   false — measured: two rounds on one baseline, shape and composition both
   refuted twice, each time by a distinct counterexample, the record amended
   both times. Telling that reader the amender stopped working is false and
   points them at the wrong thing: what they have is a claim that cannot be made
   true by re-wording, which is a decision about the code."
  [status final]
  ;; From the HISTORY, not the terminal ctx: a run that ends on a judgement
  ;; never reaches an amend stage, so the ctx cannot say whether earlier rounds
  ;; repaired anything and would report every such run as an amender that quit.
  (cond
    (and (= :no-progress status) (some :amended? (:history final)))
    (shared-remedies ::still-refuted)

    ;; The two ways to :unfixable name different things: findings this run tried and failed to
    ;; repair, or — at a cap — subjects earlier runs already did.
    (and (= :unfixable status) (record/spent-at-cap final))
    (str (shared-remedies ::spent)
         (when (:amended? final)
           (str "; round " (:iter final) "'s amendment"
                (when-let [s (get-in final [:carry :under-repair :seq])] (str " (entry " s ")"))
                " answers the round's other findings and has not been read — re-run to judge it"))
         (when-let [p (:amend-prompt final)] (str " — the amend prompt the round did not reach is " p)))

    ;; Only reachable when a caller asked for a cap, so it is the reader's own bound coming back.
    ;; Read off the ctx, because what the cap fell between — findings left open, an amendment not
    ;; yet read, a sufficient verdict owed its second reading — is what the reader does next.
    (#{:max-iters :owed-second-reading} status)
    (record/cap-account final)

    :else
    (shared-remedies status)))

(defn- finding-name
  "What to call a finding that is only known here by its identity key.

   The key is the pipeline's own value and its shape is its business, not a
   reader's — but every shape it takes names its subject somewhere inside. A
   claim key carries the id as a string; the two closed-vocabulary keys, a
   design check and a baseline gap, carry it as the keyword after the tag. The
   tag is skipped: `blocks` and `check` say which KIND of handle this is, and
   printing that instead of `decomposable` names the mechanism rather than the
   thing the run could not resolve."
  [k]
  (let [parts (flatten [k])]
    (or (some #(when (string? %) %) parts)
        (some #(when (keyword? %) (name %)) (rest parts))
        (pr-str k))))

(defn- subject-names
  "`record/outstanding` keys as a headline names them: checks first, then each claim as `claim <id>`."
  [ks]
  (concat (sort (keep (fn [[kind v]] (when (= :check kind) (name v))) ks))
          (sort (keep (fn [[kind v]] (when (= :claim kind) (str "claim " v))) ks))))

(declare judge-variance)

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  queue-record-analysis!
  "Queue a finished baseline or design run for nido-side analysis, through the gate a diff run
   passes. Best-effort, as `queue-analysis!` is.

   What it tells the analysis is what the run DID, counted off its report and final state: how many
   rounds launched a judge — the gate refuses a run with none — and how many of those a verdict was
   parsed from, how many amended, what was given up
   and argued, the record it judged and, for a design run, the checks its last decision still marks
   broken. The figures per check are not counted here: `bb nido:review:figures` derives them from
   the ledger, which holds what this run's report drops.

   The workstream it names is `ledger`, the one the run pinned at start, and never a fresh reading
   of `cwd`: a run that ended because its session was restarting would otherwise be reported as
   having reviewed nothing. The session falls back to the worktree's directory name, which is the
   session's name, for the same reason."
  [cwd ledger kind final report {:keys [run-id dry-run?]}]
  (let [{:keys [session]} (or (lifecycle/session-from-cwd cwd) {})
        [project ws-id] ledger
        session   (or session (when project (str (fs/file-name cwd))))
        history   (:history final)
        rec       (:record final)
        ;; The amendments appended after the decision the run ended on — by seq, since a round
        ;; that reuses a ledger judgement (a person's Stop, a standing ask) ends on an older one.
        later     (filter #(and (:amended? %)
                                (if-let [s (:seq rec)]
                                  (some-> (:appended-seq %) (> s))
                                  (= (:iter final) (:iter %))))
                          history)
        design?   (= :design-decision (:format rec))
        broken    (when design? (:broken (record/outstanding rec)))
        rewritten (when (and design? project (not dry-run?))
                    (into #{} (mapcat #(some->> (:appended-seq %) (record/amendment-changed project ws-id)))
                          later))
        amended   (when (seq later) (record/amended-keys rec (set broken) rewritten))
        ;; What the run's own re-survey confirmed after the decision it ended on: a premise that
        ;; decision refuted and a baseline review then confirmed was repaired and judged.
        confirmed (when (and design? project ws-id (:seq rec) (not dry-run?))
                    (try
                      (into #{} (comp (filter #(and (= (str run-id) (str (:within-run %)))
                                                    (some-> (:seq %) (> (long (:seq rec))))))
                                      (mapcat :confirmed))
                            (ws/entries-of project ws-id :baseline-review))
                      (catch Exception _ nil)))
        resurveyed (when (seq confirmed)
                     (record/resurveyed-keys rec (set (remove (set amended) broken)) confirmed))]
    (analysis/enqueue!
     {:loop             (keyword kind)
      :run-id           run-id
      :status           (:status final)
      :dry-run?         (boolean dry-run?)
      :rounds           (or (get-in report [:summary :rounds]) 0)
      :launched         (record/judges-launched report)
      :judged           (record/rounds-judged report)
      :amended          (count (filter :amended? history))
      :unappended       (:amend-unappended final)
      :judge-unappended (when (and project (not dry-run?)) (not-empty (record/judgements-unappended report)))
      ;; This run's amenders' retreats alone, by class: the headline calls only the unasked
      ;; weakenings (`retreat/tally`), and says what was edited before the run on its own line.
      :retreat-classes  (retreat/classes (mapcat :retreats history))
      :disputed         (count (mapcat :disputes history))
      :record-seq       (or (:design-seq rec) (:baseline-seq rec))
      ;; A claim refuted with no check broken is as broken at the end as a check is, and is the
      ;; whole defect of a run whose checks all held. What the last decision asked a person about
      ;; is outstanding too, but is theirs to answer rather than broken (`record/outstanding`).
      ;; Split by whether an amendment no judge read rewrote it (`record/amended-keys`): one left
      ;; in the words the judge refuted — put back, held for a person — is still broken.
      :still-broken     (when design? (subject-names (remove (into (set amended) resurveyed) broken)))
      :amended-unjudged (not-empty (vec (subject-names amended)))
      :resurveyed       (not-empty (vec (subject-names resurveyed)))
      :still-asked      (when (= :design-decision (:format rec))
                          (subject-names (:asked (record/outstanding rec))))
      :stood-in         (report/stood-in report)
      :machinery        (:machinery report)
      :asks             (when (= :design-decision (:format rec)) (:asks rec))
      ;; The repair that :asks waits on, and whether this run made it after the decision that asks.
      :repair           (when (= :design-decision (:format rec)) (creport/repair-before-asking rec))
      :repaired?        (boolean (seq later))
      ;; The entry that amendment became — the newest design, which no judge has read.
      :amended-seq      (some->> (seq (keep :appended-seq later)) (apply max))
      :split-ask        (record/owed-split-ask final)
      :spent            (:spent final)
      :spent-awaiting   (record/awaiting-at-end final)
      :cap              (record/cap-account final)
      :unreadable       (record/unreadable-rounds report)
      :readable-from    (record/readable-from report)
      :moved-rounds     (record/moved-rounds report)
      :variance         (judge-variance ledger run-id)
      :continued        (record/continued report)
      :stale-at-start   (get-in report [:target :stale-working-copy])
      :subject          (get-in report [:target :subject])
      :amend-prompt     (:amend-prompt final)
      :amender          (some-> (:amend-launch final) record/amender-account)
      :unrecorded       (:unrecorded final)
      :unposed          (:unposed final)
      :reviewed-project project
      :reviewed-session session
      :reviewed-ws-id   ws-id})))

(defn- texts-read
  "A fn from a judgement on `project`'s ledgers to the subjects of the record it read
   (`settled/subjects`), or nil when that record cannot be read back — what `record/run-figures`
   compares readings of one text by. `ws-of` names the workstream a judgement was read from."
  [project ws-of]
  (let [subjects (memoize (fn [w n] (some-> (ws/entry-at-seq project w n) settled/subjects)))]
    (fn [j]
      (let [n (if (= :design-decision (:format j)) (:design-seq j) (:baseline-seq j))
            w (ws-of j)]
        (when (and w n) (subjects w n))))))

(defn- figures-of-run
  "`record/run-figures` of the entries on `ledger`, the one the run pinned at start, that name
   `run-id` — or nil when there is no ledger or its entries cannot be read."
  [[project ws-id] run-id]
  (try
    (when (and project run-id)
      (let [es (for [kind [:design-decision :baseline-review]
                     e    (ws/entries-of project ws-id kind)
                     :when (= (str run-id) (or (:within-run e) (:run-id e)))]
                 e)]
        (record/run-figures (vec es) nil (texts-read project (constantly ws-id)))))
    (catch Exception _ nil)))

(defn- flip-rate
  "A run's flip rate as a headline says it — `flip rate 1/7`, the readings that disagreed with the
   last reading of the same text at the same tree over those that had one, then the same over clause
   rulings as `clause flips 1/40` — or nil when the run read nothing twice at one tree, or its
   entries cannot be read."
  [ledger run-id]
  (let [f    (figures-of-run ledger run-id)
        rate (fn [label {:keys [flips pairs]}] (when pairs (str label " " flips "/" pairs)))]
    (some->> [(rate "flip rate" (:flip-rate f)) (rate "clause flips" (:clause-flip-rate f))]
             (remove nil?) seq (str/join " · "))))

(defn- judge-variance
  "How often the run's judges disagreed with themselves on one record at one tree, as the analysis
   headline counts it: `:splits`, refutations after a sound reading of the same record and tree;
   `:reading-flips`, holds/owed reversals; `:check-flips`, derived checks ruled held then broken or
   the reverse; and `:relation-flips`, baseline relations ruled stands then breaks or the reverse —
   or nil when none happened or the entries cannot be read. Beside weakenings and disputes because
   a reading that flips on an unchanged record is what a reader weighs an ask against, and the
   run's last ruling hides it."
  [ledger run-id]
  (let [f       (figures-of-run ledger run-id)
        flips   (fn [k] (reduce + 0 (mapcat vals (vals (get f k)))))
        counts  {:splits         (reduce + 0 (vals (:splits f)))
                 :reading-flips  (flips :reading-flips)
                 :check-flips    (flips :check-flips)
                 :relation-flips (flips :relation-flips)}]
    (when (pos? (reduce + (vals counts)))
      counts)))

(defn- record-loop-body
  "One record round, from the engine to the last printed line. Split out of
   `record-loop-cmd*` only so the claim can wrap it — everything here is what the
   command always did."
  [{:keys [cwd code-cwd survey-cwd kind run-id clock title report-atom
           plain emit pipeline finding-key changed? max-iters dry-run? budget baseline
           remedies epilogue reviewer judged-tree read-at in-place-design declaration-home ledger ran-under]}]
  (let [final  (try
                 (frontend/with-live-frame
                   {:frame-fn #(render/record-frame @report-atom % {:title title})
                    :clock clock :plain? plain}
                   ;; A record round is stopped the same way a diff review is and
                   ;; leaves the same `running` report behind. No reconciler ever
                   ;; reads one — it names no base — so nothing else would ever
                   ;; close it, and a joiner polls a report that says the round is
                   ;; still going for as long as the run dir lasts.
                   #(frontend/recording-interruption
                     emit clock
                     (fn []
                       (some->> (report/amend-judged-seq @report-atom)
                                (record/appended-amendment-delta ledger run-id)
                                (hash-map :amend-delta)))
                     (fn []
                       (rloop/run-loop
                        (cond-> {:cwd cwd :code-cwd code-cwd
                                 :ledger ledger
                                 :run-id run-id
                                 :max-iters max-iters
                                 :wall-clock-ms (:wall-clock-ms ran-under)
                                 :wall-clock-source (:wall-clock-source ran-under)
                                 :round-need-ms (:round-need-ms ran-under)
                                 :dry-run? (boolean dry-run?)
                                 :budget budget
                                 :reviewer reviewer
                                 :clock clock :emit emit
                                 ;; A baseline re-survey this round runs is part of this run: its
                                 ;; events go to this loop's stream (`record/resurvey!`).
                                 :emit-within (frontend/within-emit-fn report-atom)
                                 :pipeline pipeline
                                 ;; Both record pipelines judge in their first
                                 ;; stage. The diff loop passes none: its last
                                 ;; stage does work rather than reporting, and
                                 ;; nothing has shown the same cost there.
                                 :judged-after :judge
                                 :finding-key finding-key
                                 :attempt-key (record/attempt-key finding-key)
                                 :spent record/spent-at-cap
                                 :unspent record/unspent-at-cap
                                 :owes-reading record/owed-reading
                                 :open record/round-open
                                 :repair-at-cap? true}
                          changed?    (assoc :changed? changed?)
                          baseline    (assoc :baseline baseline)
                          survey-cwd  (assoc :survey-cwd survey-cwd)
                          judged-tree (assoc :judged-tree judged-tree)
                          read-at     (assoc :read-at read-at)
                          in-place-design (assoc :in-place-design true)
                          declaration-home (assoc :declaration-home declaration-home))))))
                 (finally
                   (println (render/record-final @report-atom {:title title}))))
        ;; Best-effort, like the analysis queue: a prompt that could not be written leaves the run's
        ;; account of itself to print without it.
        final  (if-let [p (try (record/write-owed-amend-prompt! final) (catch Exception _ nil))]
                 (assoc final :amend-prompt p)
                 final)
        ;; A run's end whose questions the ledger refused to record parked nothing: it ends
        ;; :unrecorded, naming them, as a stop whose decision was refused does.
        ;; One whose questions no design judge could pose for the person asked no one: it ends
        ;; :unposed, naming them.
        final  (let [settled (record/settle-run-asks! ledger run-id final)]
                 (cond
                   (:unrecorded settled)
                   (assoc final :status :unrecorded
                          :unrecorded (assoc (:unrecorded settled) :would-have-ended (:status final)))
                   (:unposed settled)
                   (assoc final :status :unposed :control :escalate
                          :unposed (assoc (:unposed settled) :would-have-ended (:status final)))
                   :else final))
        status (:status final)]
    (println (str kind "-loop: " (name status)
                  (when (= :person (:asked-by final))
                    (str " · stopped by a person at entry " (:asked-seq final) "'s question"))
                  (when (= :amend-stage (:asked-by final))
                    (str " · asked by the amend stage, not the judge"
                         (some->> (:asked-seq final) (str ", at entry "))))
                  (when (= :standing (:asked-by final))
                    (str " · entry " (:asked-seq final) "'s question still stands, unanswered — no judge"
                         " or amender launched"))
                  (some->> (flip-rate ledger run-id) (str " · "))
                  " · report " (records/report-command (str run-id))))
    ;; Before anything below can throw: the run is over, and how it went is worth reading whatever
    ;; the rest of this prints.
    (when (sealed-for-readers? report-atom run-id)
      (queue-record-analysis! cwd ledger kind final @report-atom {:run-id run-id :dry-run? dry-run?}))
    ;; :amend-error is one of two ways a run explains itself. The other is the
    ;; :detail on a no-verdict outcome, and it was never printed — so a run that
    ;; stopped because the design cites an unverified baseline said which status it
    ;; ended in and never said WHICH baseline, which is the only part a reader
    ;; needs to act.
    (when-let [detail (or (:amend-error final) (:stopped final) (get-in final [:record :detail])
                          (when (#{:timed-out :claim-lapsed} status) (:error final)))]
      (println (str "  " detail)))
    (when-let [asks (when (= :standing (:asked-by final)) (not-empty (str (get-in final [:record :asks]))))]
      (println (str "  " (str/replace (str/trim asks) "\n" "\n  "))))
    (when-let [path (:amend-unappended final)]
      (println (str "  the refused amendment, not appended: " path)))
    (when (= :amend-touched-code status)
      (println (str "  to append its answer as written and judge it: bb nido:review:amend:append :run "
                    run-id)))
    (let [spent (:spent final)]
      (doseq [k (:unfixable final)]
        (println (str "  ↯ " (finding-name k)
                      (if-let [n (get spent k)]
                        (str " — refuted " n " readings running")
                        " — raised and re-raised, never resolved")))))
    ;; The other way an amendment costs something, and the one the Weakened
    ;; section cannot report: it answers "did the record claim LESS", and a
    ;; record talked out of checkability claims more. A run reported that it had
    ;; given nothing up while its composition went from four sentences to a page.
    (when-let [g (retreat/growth-summary (get-in final [:carry :growth]))]
      (println "  Grown past checking — a claim this long is one nobody can check:")
      (println g))
    ;; The pipeline's own remedies first, then the ones every record loop shares.
    ;; A lookup FN rather than a map, because a nested loop's terminal status
    ;; comes through prefixed and the set is open by construction.
    (println (str "  → " (or (and remedies (= :asked status) (= :standing (:asked-by final))
                                  (remedies :asked-standing))
                             (and remedies (remedies status))
                             (shared-remedy status final)
                             (str "unrecognised terminal status: " status))))
    (when epilogue (epilogue final))
    status))

(defn- cap-warning
  "A line for a record-loop cap too short to judge what the run itself amends, or nil. A round's
   amendment is read by the round after it; a cap of 1 has no such round, so a run launched to
   verify a record — a hand amendment, typically — that finds anything ends with its own repair
   unread."
  [max-iters]
  (when (and max-iters (< max-iters 2))
    (str "⚠ :max-iters " max-iters " leaves no round to read an amendment this run makes — if round 1"
         " finds anything, the run ends with its amendment unread; pass 2 or more, or none")))

(defn- unanswered-ask-line
  "A launch line for a design run started over a question a person has not answered, or nil: the
   run stops at entry when nothing it would judge has moved (`record/unanswered-ask`), and
   otherwise re-judges before they answer — either way a choice made over their question."
  [ledger]
  (when-let [{n :seq r :run-id} (record/unanswered-ask ledger)]
    (str "⚠ entry " n " asks a person and nobody has answered (run " r "): unless the tree moved"
         " since, this run stops at entry and repeats the question")))

(defn- record-loop-cmd*
  "Drive a record pipeline through the engine inside the live frame.

   No default cap, for the same reason the diff loop has none: the run ends when
   it converges, escalates, retreats, stalls or fails. `:max-iters` only caps it
   when a caller asks. `:budget` bounds each judge and amender launch, `launch/judge-idle`
   each judge's silence, and `:wall-clock` (`default-run-wall-clock`) the whole run: with
   the iteration count uncapped, those clocks are what stands between a hung
   agent and a loop that never returns.

   Two working directories, and keeping them apart is the whole of `:code-cwd`.
   `:cwd` anchors the LEDGER — it resolves the session and so the workstream
   whose records this run reads and amends. `:code-cwd` is where the agents
   read.

   They are not the same tree once the change is in the worktree. A baseline is
   supposed to be fillable without knowing the fix; judged against a worktree
   that carries the fix, the round reports the change's new modules as things
   the baseline failed to mention, and an amender asked to repair that folds the
   change INTO the baseline it was supposed to be judged against. So with no
   `:code-cwd` the tree is `nido.review.tree`'s reading for the round's kind —
   the revision the baseline was surveyed at for a baseline, that revision under
   the worktree's declaration for a design, main's fork point where the record
   names none — produced for the run and removed after it, and refused when it
   cannot be produced. A
   `:code-cwd` the caller names is read as given, the design round's re-survey
   included; a default re-survey asks for its own baseline reading.

   The final block prints from a `finally`, so a loop that throws still leaves
   its rounds, its weakenings and its objections on screen."
  [{:keys [kind pipeline finding-key changed? remedies epilogue]}
   ;; `seq-n`, not `seq` — see baseline-cmd*. Read here only to publish it as
   ;; the claim's target; which entry it names is baseline-at's business.
   {:keys [cwd code-cwd max-iters dry-run? budget baseline reviewer caller wall-clock] seq-n :seq
    :or   {budget default-launch-budget}}]
  (let [;; Through the home-aware union whether the caller named a directory or
        ;; not. A session home is a place an agent legitimately stands — it is
        ;; where the briefing and the MCP config are, and every other cwd-based
        ;; verb accepts one — but `project+ws-from-cwd` resolves only inside the
        ;; worktree. Passing :cwd explicitly used to skip the union entirely, so
        ;; naming a home that the no-argument form would have accepted failed as
        ;; :no-workstream, advising the caller to go somewhere they already were.
        given  (or cwd (System/getProperty "user.dir"))
        cwd    (or (lifecycle/worktree-from-cwd given) given)
        reviewer (reviewer-of cwd reviewer)
        ;; The workstream every round reads and appends to, resolved here and nowhere after: a
        ;; session resolved again mid-run can answer nothing, and a round would then judge a
        ;; workstream it could not write its decision to.
        ledger (claimed-workstream cwd)
        ;; Before the run id, the report and the claim, as the diff loop's refusals are: a run
        ;; opened on a clock too short for a round leaves a run nobody performed.
        need   (record/round-need-ms ledger (keyword kind) (launch/budget-ms! budget))
        ran-under (let [c (run-clock wall-clock need)]
                    (when (:refused c)
                      (throw (ex-info (str/join "\n" (:lines c))
                                      {:refused (:refused c) :kind kind :round-need-ms need})))
                    (assoc c :round-need-ms need))
        run-id (str kind "-loop-" (random-uuid))
        clock  #(Instant/now)
        title  (record-loop-title cwd kind)
        report-atom (frontend/report-atom (report/init {:run-id run-id :cwd cwd :base nil
                                        :started-at (str (clock))
                                        :machinery (provenance/loaded-from cwd)
                                        :host (host cwd)
                                        :launch (cond-> (merge {:caller (or caller "cli")
                                                                :max-iters max-iters
                                                                :budget budget}
                                                               ran-under)
                                                  seq-n     (assoc :seq seq-n)
                                                  code-cwd  (assoc :code-cwd (str code-cwd))
                                                  reviewer  (assoc :reviewer (name reviewer))
                                                  dry-run?  (assoc :dry-run? true))}))
        ;; What the run is pointed at, read against the ledger before any round reads it: a
        ;; round records the entry it judged, and nothing else records that a newer one stood
        ;; beside it, or that the standing design cites an older one.
        _      (frontend/amend! report-atom report/with-subject
                      (record/subject-at-start ledger (keyword kind) baseline))
        plain  (frontend/plain?)
        emit   (frontend/emit-fn report-atom clock plain)
        surveyed (when-not code-cwd (record/surveyed-revision ledger (keyword kind) baseline))
        reading (if code-cwd
                  {:dir code-cwd}
                  (tree/reading (keyword kind) (first ledger) cwd surveyed))]
    (some-> (provenance/warning (:machinery @report-atom)) println)
    (some-> (cap-warning max-iters) println)
    (when (= "design" kind) (some-> (unanswered-ask-line ledger) println))
    (some-> (off-position-line cwd (record-loop-kinds kind)) println)
    (some-> (tree/line reading) println)
    ;; No judge, no claim, no tree: what the record describes cannot be produced, and judging any
    ;; other tree is the mismatch the reading exists to rule out.
    (when-let [why (:refused reading)]
      (throw (ex-info (str "refused: " why) {:refused why :kind kind})))
    ;; Under the claim from here, exactly as the diff loop is: two record rounds
    ;; amending one workstream's ledger at once would each judge a record the
    ;; other is rewriting.
    (claiming
     {:cwd cwd :ws ledger
      :kind (or (record-loop-kinds kind)
                (throw (ex-info "Record loop has no activity kind"
                                {:kind kind :known (vec (keys record-loop-kinds))})))
      :run-id run-id :report-atom report-atom
      ;; The two axes a record round is aimed along: WHICH record, and which
      ;; tree it is judged against. A round of the same kind on either other
      ;; value is different work, and joining it would report a verification of
      ;; the entry nobody verified.
      ;; The READING, not the directory it is produced in: a produced tree is a
      ;; fresh path per run, so two default rounds at one fork point would look
      ;; like different work and the second would be refused rather than joined.
      ;; A round given its own worktree and one reading the worktree in place
      ;; publish the same {:dir …}.
      :target {:seq seq-n :tree (select-keys reading [:dir :rev :overlay])}
      ;; The frame this loop paints for itself, so an invocation that finds the
      ;; round already running watches it in the record frame rather than
      ;; through a diff review's header.
      :render-fn (fn [report now] (render/record-frame report now {:title title}))}
     (fn []
       (tree/with-reading!
        cwd reading run-id (str (fs/path (cstate/run-trees-dir run-id) "tree"))
        (fn [dir]
          ;; Healed first, since a stale copy refuses the read that stamps the tree. Once per run:
          ;; a copy that goes stale mid-run is healed, or explained, round by round as its
          ;; identity is read.
          (let [healing     (tree/heal-stale! dir)
                ;; Which tree the judges read, on the report and on every judgement the run
                ;; appends: `dir` is often produced for this run and gone after it, and :cwd is the
                ;; worktree, which is exactly the tree a baseline must not be judged against.
                judged-tree (tree/stamp reading dir)]
            (some->> (:line healing) (str (if (:healed healing) "note: " "⚠ ")) println)
            (frontend/amend! report-atom report/with-working-copy healing)
            (frontend/amend! report-atom report/with-judged-tree dir judged-tree)
            (record-loop-body
             {:cwd cwd :code-cwd dir :survey-cwd code-cwd :kind kind :run-id run-id
              :judged-tree judged-tree
              ;; The revision the tree was chosen for, once: a judge whose record names another
              ;; stops rather than judging it here (`record/switched-reading`).
              :read-at (when-not code-cwd {:rev surveyed})
              :in-place-design (and (= "design" kind) (not code-cwd)
                                    (not (:rev reading)))
              ;; A design reading a produced tree: what its kept amendments edit in the
              ;; declaration there is carried back to the worktree, or the next run reads none of it.
              :declaration-home (when (and (= "design" kind) (not code-cwd) (:rev reading))
                                  (record/declaration-home cwd dir (:overlay reading)))
              :clock clock :title title
              :report-atom report-atom :plain plain :emit emit :pipeline pipeline
              :finding-key finding-key :changed? changed? :max-iters max-iters :dry-run? dry-run?
              :budget budget :reviewer reviewer :ledger ledger :ran-under ran-under
              :baseline baseline :remedies remedies :epilogue epilogue}))))))))

(def ^:private baseline-remedies
  "Only :sufficient ends a run. :insufficient is a VERDICT and never a status —
   a gap is something an amender can answer, so the round that reports one keeps
   going. It had a line here, which said the loop can end that way; it cannot."
  {:sufficient "the baseline holds against the code, and a decision can be made against it"
   :no-record "author the baseline first"
   :nothing-to-check "nothing in the baseline is refutable yet"})

(defn- baseline-at
  "The baseline named by :seq, or nil for `whichever is newest`.

   A workstream can hold baselines of DIFFERENT areas — a narrow follow-up beside
   the broad one it came out of — and a design cites one of them specifically.
   Without this the only baseline reachable from the command line is the newest,
   so a survey judged on demand would be the other one, not the one the design
   rests on — a round over a survey no premise of the design comes from.

   A :seq naming no entry is refused rather than silently falling back to the
   newest, which would be the same wrong baseline with no way to tell."
  [cwd n]
  (when n
    (let [n (long n)
          [project ws-id] (or (stages/project+ws-from-cwd cwd)
                              (throw (ex-info (str "no nido session at " cwd) {})))]
      ;; A readable entry is not enough — an entry of the wrong KIND is the
      ;; likelier typo, since a workstream's baselines and their reviews
      ;; interleave and sit one apart. Handing the loop a review to verify is
      ;; not a smaller mistake than handing it nothing.
      (let [e (ws/entry-at-seq project ws-id n)]
        (or (when (= :baseline (:format e)) e)
            (throw (ex-info (str "entry " n " is not a readable :baseline on this workstream"
                                 (when-let [f (:format e)] (str " — it is a " f)))
                            {:seq n :format (:format e)})))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  baseline-cmd*
  "Verify a baseline against the code, and keep correcting it until the code
   stops refuting it. :seq names WHICH baseline; the default is the newest."
  ;; `seq-n`, not `seq` — destructuring the key by its own name would shadow
  ;; clojure.core/seq for the whole body.
  [{:keys [cwd] seq-n :seq :as opts}]
  (record-loop-cmd* {:kind "baseline"
                     :pipeline    record/baseline-pipeline
                     :finding-key record/baseline-finding-key
                     :changed?    record/baseline-round-changed?
                     :remedies    baseline-remedies}
                    (cond-> opts
                      seq-n (assoc :baseline
                                   (baseline-at (or (some-> cwd lifecycle/worktree-from-cwd)
                                                    cwd
                                                    (lifecycle/worktree-from-cwd))
                                                seq-n)))))

(def ^:private design-remedies
  {:cleared "the round proceeded and wrote the clearance — the design may be built"
   :asked-standing "an earlier run asked this question, nobody has answered it, and nothing it judged has moved since, so this run stopped at entry rather than derive it again; answer it as the blocker it is parked on (bb nido:workstream:blocker:answer), grant, or amend the design or its intent, then re-run"
   :asks-settled "the judge found the design wrong at its root, and every question this run raised was settled or ordered by what you already said — nothing is asked; amend the design or its intent as that decision says, then re-run"
   :asked "the judge found something only you can repair — answer the question below as the blocker it is parked on (bb nido:workstream:blocker:answer), or amend the design or its intent; the next round reads the answer, and only a round that proceeds lets the design be built"
   :clearance-contended "the decision stands, but its clearance is not written yet — the clearance stage writes it, and no round re-runs"
   :underivable "a check has no yardstick to derive against, which is not a defect an amender can repair"
   :nothing-to-amend "the round would not proceed and named nothing an amender could repair — read its reason on the ledger and decide by hand"
   :unposed "the run stopped for you, but what it would ask was in words no design judge could pose for a person in two answers — nothing was recorded or parked; read the questions below and run the round again"
   :unrecorded "the round reached its end, but its decision could not be written to the ledger — no answer, later round or figure can read it; run the round again once this worktree resolves to its workstream"
   :resurvey-carried "the judge called the survey wrong, but no finding named by its [id] a baseline claim or element a judge can rule on, so the re-survey launched no judge and carried an earlier review — the baseline was not re-checked; re-survey it by hand (`bb nido:review:baseline :seq <that entry>`) naming the claim or element the findings below say is wrong, then re-run"
   :premise-unconfirmed "the decision proceeds and its clearance is written, but a premise the design rests on was neither confirmed nor ruled out of the code's reach — confirmed citing nothing, or left unchecked with no reason — run bb nido:review:design again: its round checks what is left, and the landing waits on it"
   :tree-switched "the record this round would judge names another surveyed revision than the one this run's tree was produced for — another baseline or design was appended mid-run — so it was not judged against the wrong tree; re-run, and the run reads the revision it names"
   :worktree-outgrew "this run read the worktree in place, as a design whose worktree held only its declaration, and code has since appeared there beside it — re-run: a run started now judges the fork point with the worktree's spec dirs laid over it"
   :already-cleared "the design was already let be built, with every premise it rests on confirmed, so no round judges it again — write a superseding design to have it decided again"
   :no-record "author the design first"})

(defn- design-remedy
  "A re-survey that did not hold reports under the nested loop's own terminal
   status, so the outcomes are open-ended by construction. Naming the nested
   status is the whole value of the line — collapsing them to 'the re-survey
   failed' would throw away which loop stopped and why."
  [status]
  (or (design-remedies status)
      (when-let [nested (some->> (name status) (re-find #"^resurvey-(.+)$") second)]
        (str "the baseline loop this round started ended " nested
             " — the premise is still wrong, so nothing here can be decided on it"))))

(defn- design-epilogue
  "What the round could not settle, printed last because it is what the reader
   is actually being handed."
  [final]
  (doseq [{:keys [check note]} (:underivable final)]
    (println (str "  — " (name check) " could not be derived: " note)))
  ;; A cleared round's :asks reach nobody, so they are not put to the reader as theirs.
  (when-let [asks (when-not (= :cleared (:status final)) (get-in final [:record :asks]))]
    (if-let [repair (creport/repair-before-asking (:record final))]
      ;; Posed over the record as the repair leaves it, so it is not yet a question to answer.
      (println (str "\n  WILL ASK YOU ONCE REPAIRED — the " (name repair) " recommended above comes first:"))
      (println "\n  FOR YOU TO DECIDE:"))
    (println (str "  " asks))
    (when-let [{was :was now :now n :seq} (record/relation-moved-under-ask final)]
      (let [line (fn [{r :relation b :breaks}]
                   (str (some-> r name) (when (seq b) (str ", breaking " (str/join "; " b)))))]
        (println (str "\n  THE DESIGN'S STANDING MOVED SINCE THIS WAS ASKED — its relation to the baseline was "
                      (line was) ", and design entry " n " declares " (line now)
                      ". Answer the question about the design as it now stands."))))
    ;; Named here because an answer has exactly the records a later round reads: the blocker's
    ;; answer, or a record the person rewrites. Written anywhere else it is prose, the judge
    ;; reports the question unanswered, and the next round asks it again.
    (when (= :ask (get-in final [:record :recommend]))
      (println (str "\n  Answer it as the blocker it is parked on, in the person's words — the next round\n"
                    "  reads the answer, and the design is built only once a round proceeds:\n"
                    "  bb nido:workstream:blocker:answer :answer \"<what the person said>\"")))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  design-cmd*
  "Decide, against the latest design record, whether this should be executed —
   repairing what is derivable and escalating what is not."
  [opts]
  (record-loop-cmd* {:kind "design"
                     :pipeline    record/design-pipeline
                     :finding-key record/design-finding-key
                     :changed?    record/design-round-changed?
                     :remedies    design-remedy
                     :epilogue    design-epilogue}
                    opts))

(defn ^{:malli/schema [:=> [:cat :map] :keyword]}
  clear-cmd*
  "Write the clearance a proceeding decision already on the ledger implies — the
   clear-design stage. No round, so no claim and no report: the write compares
   its position inside the append lock, which is all the exclusion it needs."
  [{:keys [cwd]}]
  (let [given  (or cwd (System/getProperty "user.dir"))
        status (record/clear! (or (lifecycle/worktree-from-cwd given) given))]
    (println (str "clearance: " (name status)))
    status))

(def ^:private record-loop-options
  "The options a person may give a record loop on the command line — what `record-loop-cmd*`
   reads, less what only another command passes (:caller, :baseline)."
  #{:cwd :code-cwd :max-iters :budget :dry-run? :reviewer :wall-clock})

(defn- refuse!
  "Print why the command line was refused and exit 2, before any round runs."
  [why]
  (println why)
  (System/exit 2))

(defn- loop-opts
  "`args` as the record loop's options, or a refusal when any key is one the loop does not read:
   a mistyped option would otherwise be dropped, and the round would run as though it had never
   been typed — a judge-only round asked for as `:dry-run` amends."
  [args known]
  (let [[_ opts] (task-args/split-args args)]
    (if-let [why (task-args/unknown-opts-refusal opts known)]
      (refuse! why)
      opts)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  baseline-cmd
  [& args]
  (baseline-cmd* (loop-opts args (conj record-loop-options :seq))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  design-cmd
  [& args]
  (design-cmd* (loop-opts args record-loop-options)))

;; ── A stopped run's answer, appended as written ─────────────────────────────

(defn- run-ref
  "Review run `run-id` as a reader of what it did finds it in the core: `{:project :ref :kind}`,
   `:ref` the `{:run-id :within-run}` `frontend/run-report` reads it by and `:kind` :baseline or
   :design, or nil for a loop of neither — or nil when nothing names the run. A loop with its own
   stream is found by that stream, its kind the one it opened with. A baseline re-survey inside a
   design review has none: it is found by the ledger entries its rounds appended, which name the
   review it ran inside (`:within-run`), its kind the entry's. Never read off the run-id, whose
   prefix names the run it was nested in."
  [run-id]
  (or (when-let [[_ sm] (try (records/loop-of-run run-id) (catch Exception _ nil))]
        {:project (keyword (str (get-in sm [:loop :project])))
         :ref     {:run-id run-id}
         :kind    ({"baseline-round" :baseline "design-round" :design}
                   (some-> (get-in sm [:loop :kind]) name))})
      (try (replica/within
            #(first (for [p   (map keyword (keys (config/read-projects)))
                        id  (ws/list-ids p)
                        [fmt kind] [[:baseline-review :baseline] [:design-decision :design]]
                        e   (ws/entries-of p id fmt)
                        :when (= run-id (some-> (:run-id e) str))]
                    {:project p :ref (select-keys e [:run-id :within-run]) :kind kind})))
           (catch Exception _ nil))))

(defn- stopped-answer
  "What `run-id`'s report says its stop left unappended, or `{:refused why}`:

     {:kind :cwd :iter :answer :judged-seq}

   Only an :amend-touched-code stop qualifies. It is the one stop that sets aside a readable
   amendment the ledger never saw — an :amend-invalid answer is one the ledger already refused,
   and appending it again is refused again. `:judged-seq` is the record the round's judge read,
   which is the record the answer amends."
  [run-id]
  (let [{:keys [project ref kind]} (run-ref (str run-id))
        report (when ref (try (frontend/run-report project ref) (catch Exception _ nil)))
        round  (last (:rounds report))
        phase  #(some (fn [ph] (when (= % (:phase ph)) ph)) (:phases round))
        amend  (get-in (phase "amend") [:tree :amendment])
        ;; A sealed report reads its keywords back as strings; a re-survey's, folded off its
        ;; records, keeps them as the loop emitted them.
        nm     #(some-> % name)]
    (cond
      (nil? kind)   {:refused (str run-id " is not a baseline or design loop run")}
      (nil? report) {:refused (str "no readable report for " run-id)}
      (not= "amend-touched-code" (nm (:status report)))
      {:refused (str run-id " ended " (nm (:status report)) ", not amend-touched-code — it set nothing aside")}
      (not= "record" (nm (:state amend)))
      {:refused (str "its answer " (or (:path amend) "(unnamed)") " was "
                     (or (nm (:state amend)) "not recorded") ", not an amendment")}
      (nil? (:judged-seq (phase "judge")))
      {:refused (str "its report does not name the record the stopped round judged, so which one"
                     " the answer amends is a guess — append it by hand")}
      :else
      {:kind kind :cwd (get-in report [:target :cwd]) :iter (:round round)
       :answer (:path amend) :judged-seq (:judged-seq (phase "judge"))})))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  amend-append-cmd*
  "Append the amendment an :amend-touched-code stop left unappended, verbatim, then run the round
   again from it, so the record is judged like any other amendment. The loop options
   (:max-iters :budget :reviewer) pass through.

   Refuses, appending nothing, when the ledger holds a newer record of the kind than the one the
   answer amends: that is the answer re-typed by hand already, or another run's, and appending
   over it would fork the lineage."
  [{:keys [run] :as opts}]
  (let [run    (some-> run str)
        {:keys [refused kind cwd iter answer judged-seq]}
        (if run (stopped-answer run) {:refused ":run <run-id> is required"})
        [project ws-id] (when cwd (stages/project+ws-from-cwd cwd))
        prev   (when ws-id (ws/entry-at-seq project ws-id judged-seq))
        latest (when ws-id (:seq (ws/latest-entry project ws-id kind)))
        {:keys [err record retreats]}
        (cond
          refused              {:err refused}
          (nil? ws-id)         {:err (str "no nido workstream at " cwd)}
          (not= kind (:format prev))
          {:err (str "entry " judged-seq " is not a readable " (name kind))}
          (not= judged-seq latest)
          {:err (str "entry " latest " is a newer " (name kind) " than entry " judged-seq
                     ", the one this answer amends — nothing appended")}
          :else
          (record/append-stopped-answer! {:project project :ws-id ws-id :kind kind :prev prev
                                          :answer answer :run-id run :iter iter}))]
    (if err
      (do (println (str "amend:append: " err)) 1)
      (let [loop-opts (-> (select-keys opts [:max-iters :budget :reviewer :wall-clock])
                          (assoc :cwd cwd :caller "amend:append"))]
        (println (str "amend:append: " answer " appended as entry " (:seq record)))
        (some-> (retreat/summary retreats) println)
        (if (= :design kind)
          (design-cmd* loop-opts)
          (baseline-cmd* (assoc loop-opts :seq (:seq record))))
        0))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  amend-append-cmd
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (System/exit (amend-append-cmd* opts))))

;; ── What record runs did, read back off the ledger ──────────────────────────

(defn- runs-on-ledgers
  "Every baseline review and design decision on `project`'s ledgers that names a run, grouped by the
   run it is read as: its own, or — for a design run's re-survey — the design run it was nested in.
   Each group is in ledger order, kind by kind, which is all `record/run-figures` reads order from.
   Each entry carries the workstream it was read from as `::ws` metadata, for `final-subjects`."
  [project]
  (replica/within
   #(group-by (fn [e] (or (:within-run e) (:run-id e)))
              (for [id   (ws/list-ids project)
                    kind [:design-decision :baseline-review]
                    e    (ws/entries-of project id kind)
                    :when (:run-id e)]
                (vary-meta e assoc ::ws id)))))

(defn- final-subjects
  "The ids of every subject of the records one run's entries `es` last judged — the design its last
   decision read, the baseline its last review read — or nil when one of them cannot be read back,
   which `record/run-figures` takes as not knowing rather than as a record with no subjects."
  [project es]
  (let [records (for [[kind at] [[:design-decision :design-seq] [:baseline-review :baseline-seq]]
                      :let [j (last (sort-by :seq (filter #(= kind (:format %)) es)))]
                      :when (and j (at j))]
                  (some-> (::ws (meta j)) (as-> w (ws/entry-at-seq project w (at j)))))]
    (when (and (seq records) (every? map? records))
      (into #{} (mapcat (comp keys settled/subjects)) records))))

(defn- amended-by
  "The records `run-id` appended as amendments, on the workstreams its entries `es` were read from
   — the index's :amended-by stamp — as `{seq changed-ids}` (`record/amendment-changed`). Empty
   when none can be read."
  [project es run-id]
  (try
    (into {} (for [w  (distinct (keep (comp ::ws meta) es))
                   e  (:entries (ws/read-ws project w))
                   :when (= (str run-id) (str (:amended-by e)))]
               [(:seq e) (record/amendment-changed project w (:seq e))]))
    (catch Exception _ {})))

(defn- summed
  "Many runs' figures, per check, per check-less refuted claim and per derivation: in how many runs
   it was broken, in how many rounds, in how many of those alone, and in how many runs it was still
   broken at the end — and for a check, in how many rounds it was derived, held and underivable.
   A subject a person was asked about also carries :asked, in how many rounds, and :asked-at-end, in
   how many runs the last decision asked about it, and :amended-unjudged, in how many runs an
   amendment no judge read followed the decision that broke it, and :resurveyed, in how many runs
   a baseline review of the run's re-survey confirmed it after that decision; :asks is the runs that asked, the
   decisions carrying a question on any recommendation, those that recommended :ask, how many runs
   ended on a question, the proceeds among the carrying, those backed by a broken check, and how
   many runs ended proceeding
   with a question for a person. :contradicted sums the read-once confirmations a later reading
   denied, and :amended-after counts the runs that ended on an amendment no judge read. Per
   stratum, its level judges' readings summed; per claim found false, per subject confirmed, left
   unruled, declared unchecked or found against while settled, and per reviewer that answered, the
   runs' counts summed, and likewise per claim held owed; per subject, in how many runs it was still unchecked at the end — and per
   baseline id, the decisions leaving it with no relation ruling, its relation-ruling flips
   each way and its reversals not taken; per subject, its holds/owed flips each way at one tree
   and its splits. Per subject spent at a run's end, `{:runs n :max n}`: in
   how many runs, and the longest refutation run any of them ended on — the second is not a sum,
   because each run's count already spans the runs before it.

   A check also sums :filed, its rounds ruled held over a finding filed under it, and :cleared, per
   way it came to be clear in a run (`record/run-figures`), in how many runs; a claim sums :under,
   per check, the rounds it was filed there. Per check, its held/broken flips at one tree each way.

   Per subject, its reading sequence in each run, the runs' joined by ` | `; every refuted-after
   count, concatenated; its overturned confirmations — and of them those of words unchanged since
   the run first read them — its refutations of a text two independent confirmations had paired,
   and its same-text splits summed. :flip-rate sums
   both halves across runs, so it is the rate over every comparable reading, not a mean of rates.
   Per subject its reversals, the rounds they held, and repairs of an earlier run's finding, per clause its contradicted
   holdings, summed; :clause-flip-rate is summed as :flip-rate is. Per pair of judges, each measure
   of who held what the other refuted, and each ordered pair's flips and pairs, summed — so whether
   one judge's sound readings are systematically the other's refutations is read across runs."
  [figures]
  (letfn [(add [acc tallies]
            (reduce-kv (fn [a k {:keys [broken alone at-end asked asked-at-end cleared
                                        amended-unjudged resurveyed] :as t}]
                         (update a k (fn [m]
                                       (cond-> (-> (or m {:runs 0 :rounds 0 :alone 0 :at-end 0})
                                                   (update :runs + (if (pos? broken) 1 0))
                                                   (update :rounds + broken)
                                                   (update :alone + alone)
                                                   (update :at-end + (if at-end 1 0)))
                                         asked (update :asked (fnil + 0) asked)
                                         asked-at-end (update :asked-at-end (fnil + 0) 1)
                                         amended-unjudged (update :amended-unjudged (fnil + 0) 1)
                                         resurveyed (update :resurveyed (fnil + 0) 1)
                                         (:derived t) (update :derived (fnil + 0) (:derived t))
                                         (:held t) (update :held (fnil + 0) (:held t))
                                         (:underivable t) (update :underivable (fnil + 0) (:underivable t))
                                         (:filed t) (update :filed (fnil + 0) (:filed t))
                                         cleared (update-in [:cleared cleared] (fnil inc 0))
                                         (:under t) (update :under #(merge-with + (or % (sorted-map)) (:under t)))))))
                       acc tallies))
          (counts [k] (reduce #(merge-with + %1 %2) (sorted-map) (keep k figures)))]
    {:runs        (count figures)
     :checks      (reduce add (sorted-map) (keep :checks figures))
     :claims      (reduce add (sorted-map) (keep :claims figures))
     :asks        (reduce #(-> %1 (update :runs inc) (update :recommended-ask + (or (:recommended-ask %2) 0))
                               (update :at-end + (if (:at-end %2) 1 0))
                               (update :carried + (or (:carried %2) 0))
                               (update :proceeding + (or (:proceeding %2) 0))
                               (update :backed + (or (:backed %2) 0))
                               (update :end-proceeding + (if (:question %2) 1 0)))
                          {:runs 0 :carried 0 :recommended-ask 0 :at-end 0 :proceeding 0 :backed 0
                           :end-proceeding 0}
                          (keep :asks figures))
     :derivations (reduce add (sorted-map) (keep :derivations figures))
     :falsified   (counts :falsified)
     :confirmed   (counts :confirmed)
     :contradicted (counts :contradicted)
     :amended-after (count (keep :amended-after figures))
     :owed        (counts :owed)
     :unruled     (counts :unruled)
     :unchecked   (counts :unchecked)
     :still-unchecked (into (sorted-map) (frequencies (mapcat :still-unchecked figures)))
     :relation-unruled (counts :relation-unruled)
     :settled-then-found (counts :settled-then-found)
     :judged-by   (counts :judged-by)
     :relation-flips     (reduce #(merge-with (partial merge-with +) %1 %2) (sorted-map) (keep :relation-flips figures))
     :relation-reversals (counts :relation-reversals)
     :reading-flips      (reduce #(merge-with (partial merge-with +) %1 %2) (sorted-map) (keep :reading-flips figures))
     :check-flips        (reduce #(merge-with (partial merge-with +) %1 %2) (sorted-map) (keep :check-flips figures))
     :splits             (counts :splits)
     :readings           (reduce #(merge-with (fn [a b] (str a " | " b)) %1 %2) (sorted-map) (keep :readings figures))
     :refuted-after      (reduce #(merge-with into %1 %2) (sorted-map) (keep :refuted-after figures))
     :overturned         (counts :overturned)
     :overturned-unchanged (counts :overturned-unchanged)
     :would-settle-refuted (counts :would-settle-refuted)
     :text-splits        (counts :text-splits)
     :flip-rate          (reduce #(merge-with + %1 %2) {:flips 0 :pairs 0} (keep :flip-rate figures))
     :reversals          (counts :reversals)
     :reversal-rounds    (counts :reversal-rounds)
     :answered           (counts :answered)
     :repairs            (counts :repairs)
     :contradicted-clauses (counts :contradicted-clauses)
     :clause-flip-rate   (reduce #(merge-with + %1 %2) {:flips 0 :pairs 0} (keep :clause-flip-rate figures))
     :overturned-by      (reduce #(merge-with (partial merge-with +) %1 %2) {} (keep :overturned-by figures))
     :flip-rate-by       (reduce #(merge-with (partial merge-with +) %1 %2) {} (keep :flip-rate-by figures))
     :spent       (reduce (fn [acc [id n]]
                            (update acc id #(-> (or % {:runs 0 :max 0})
                                                (update :runs inc)
                                                (update :max max n))))
                          (sorted-map) (mapcat :spent figures))
     :strata      (reduce (fn [acc t] (merge-with #(merge-with + %1 %2) acc t))
                          (sorted-map) (keep :strata figures))}))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  figures-cmd*
  "Print what record runs' rounds did, derived from the ledger on every call and stored nowhere: one
   run's figures with :run-id, or every attributable run on the project's ledgers summed per check
   and per derivation. Only entries that name their run are read; a run appended before rounds
   named theirs is not attributed, and its figures are the ones counted by hand. Each run's
   :still-unchecked is held to the record it ended on (`final-subjects`)."
  [{:keys [project run-id]}]
  (let [project (keyword (or project (some-> (stages/project+ws-from-cwd (System/getProperty "user.dir"))
                                             first name)
                             "nido"))
        runs    (runs-on-ledgers project)
        texts   (texts-read project (comp ::ws meta))]
    (if run-id
      (if-let [es (get runs (str run-id))]
        (prn (record/run-figures (vec es) (final-subjects project es) texts
                                 (amended-by project es run-id)))
        (println (str "no entry on " (name project) "'s ledgers names run " run-id)))
      (prn (summed (map (fn [[id es]]
                          (record/run-figures (vec es) (final-subjects project es) texts
                                              (amended-by project es id)))
                        runs))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  figures-cmd
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (figures-cmd* opts)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  hot-areas-cmd*
  "Print the hot areas of a workstream's newest design: per area its heat — refuting decisions since
   its last carried-out step-back — the claims about it, how many decisions refuted it in all and
   since the reset, and how many step-backs were carried out on it. Derived from the ledger on every
   call. The workstream is :ws-id on :project, else the one the cwd's session is on."
  [{:keys [project ws-id]}]
  (let [[p w]   (stages/project+ws-from-cwd (System/getProperty "user.dir"))
        project (keyword (name (or project p "nido")))
        ws-id   (some-> (or ws-id w) str)]
    (if-let [design (and ws-id (ws/latest-entry project ws-id :design))]
      (let [areas (record/hot-areas design (record/lineage-entries project ws-id design))]
        (println (str (name project) "/" ws-id " — design " (:seq design) ": "
                      (if (seq areas) (str (count areas) " hot area(s)") "no hot area")))
        (doseq [{:keys [area heat claims history stepped]} areas]
          (println (str "  " area "  heat " heat
                        " · refuted by " (count history) " decision(s), "
                        (count (filter :since-reset history)) " since the last step-back"
                        " · step-backs carried out " stepped))
          (println (str "    claims: " (str/join ", " claims)))))
      (println (str "no design record on " (name project) "/" (or ws-id "<no workstream for this cwd>"))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  hot-areas-cmd
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (hot-areas-cmd* opts)))

(defn ^{:malli/schema [:=> [:cat :map] :int]}
  amend-check*
  "Dry-run an amender's answer file against the ledger it will be appended to: 0 and `ok` when the
   append would take its :record, 1 and the refusal when it would not, 2 when there is neither a
   record nor a declaration edit to check. Writes nothing, and asks fukan nothing: whether the
   declaration loads and lists is the round's canvas gate to say after the amender answers, and a
   listing can outlast the amender's shell.

   Given the round's `guard` file, a :design answer is held as well to the guards the round's
   append applies (`record/design-guard-refusal`) and to its claims agreeing with their Claims as
   the canvas text under `worktree` (the cwd, which is where an amender runs it) declares them
   (`record/design-drift-refusal`).

   A :design answer with no :record over a declaration that moved since the round wrote `guard`
   (its `:canvas-before`) is a canvas-only amendment, which the round keeps over the newest design
   unchanged: it is held to the same drift guard, with that design as the record."
  [{:keys [project ws-id kind file worktree guard]}]
  (let [answer   (try (edn/read-string (slurp (str file))) (catch Exception _ nil))
        guard    (when guard (try (edn/read-string (slurp (str guard))) (catch Exception _ nil)))
        project  (keyword (name project))
        kind     (keyword (name kind))
        worktree (str (or worktree (System/getProperty "user.dir")))
        design   (when (= :design kind) (design-check/design-of project worktree))
        drift    (fn [r]
                   (record/design-drift-refusal
                    project (str ws-id) r (or (:declared-before guard) {})
                    (record/declared-claim-statements worktree (vec (:spec-dirs design)))))
        canvas-only? (and answer (nil? (:record answer)) design (:canvas-before guard)
                          (not= (:canvas-before guard)
                                (record/canvas-digest worktree (vec (:spec-dirs design)))))]
    (cond
      canvas-only?
      (if-let [refusal (drift nil)]
        (do (println (str "refused — " refusal)) 1)
        (do (println (str "ok — no :record: the declaration's Claims agree with the record as it"
                          " stands, so the round keeps the canvas edit as your answer"))
            0))

      (:record answer)
      (let [r (:record answer)]
        (if-let [refusal (or (record/amendment-refusal project (str ws-id) kind r)
                             (when (and (= :design kind) guard)
                               (record/design-guard-refusal
                                project (str ws-id) r
                                (assoc (select-keys guard [:scope :findings])
                                       :standing (keep #(some-> (:id %) str) (:standing-ask answer)))))
                             (when (and design guard)
                               (drift r)))]
          (do (println (str "refused — " refusal)) 1)
          (do (println "ok — the ledger would take this record") 0)))

      :else
      (do (println (str "nothing to check — " file " holds no readable {:record ...} and no"
                        " declaration edit")) 2))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  amend-check-cmd
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (System/exit (amend-check* opts))))

;; ── the analysis backfill ────────────────────────────────────────────────────
;;
;; A fire lost before the intake kept what the core did not answer, and an analysis run that ended
;; without recording, each left a terminated loop analysed nowhere: a finished run takes no record.
;; The backfill offers such a loop again through the one gate, under a queue key of its own per
;; attempt — a start of its own, since a start is keyed by the envelope's identity — and accounts
;; for every loop it considered. Two attempts that end unrecorded are the most it spends on one
;; loop: most of the failures were a usage limit, and a retry is budget spent against it.

(def ^:private backfill-attempts
  "How many backfill runs of one loop may end without a record before the backfill stops offering
   it and lists it as skipped — the person's answer (ws-20261130-77d50f, entry 29)."
  2)

(defn- backfill-loop-kind
  "The kind of loop run `run-id` names — :diff, :baseline or :design — or nil for a run that is no
   review loop's (an analysis run's, a review-queue run's)."
  [run-id]
  (let [id (str run-id)]
    (cond (str/starts-with? id "design-loop-")   :design
          (str/starts-with? id "baseline-loop-") :baseline
          (re-matches #"review-[0-9a-f]{8}-[0-9a-f]{4}-.*" id) :diff)))

(defn- instant-ms [s]
  (when s (try (.toEpochMilli (Instant/parse (str s))) (catch Exception _ nil))))

(defn- died-in
  "The phase a settled run's report says it stopped in — its last round's last phase, stamped
   orphaned or interrupted when the run was settled — as the reconciler's `:in-flight` reads it."
  [report]
  (let [ph (last (:phases (last (:rounds report))))]
    (when (#{"orphaned" "interrupted"} (some-> (:status ph) name))
      {:phase (some-> (:phase ph) name)})))

(defn- report-run
  "The run map the gate and the payload read, as far as `report` — the one the loop was sealed
   with — alone can say it: what a loop's exit or the reconciler would have offered, less what only
   its final state held."
  [run-id report]
  (let [kind    (backfill-loop-kind run-id)
        session (get-in report [:host :session])
        base    {:run-id           (str run-id)
                 :status           (some-> (:status report) name keyword)
                 ;; Both loops record a dry run under :launch; an older diff loop's says so only
                 ;; by ending `dry-run`, which every dry run that reached its fix stage did.
                 :dry-run?         (boolean (or (get-in report [:launch :dry-run?])
                                                (= "dry-run" (some-> (:status report) name))))
                 :rounds           (or (get-in report [:summary :rounds]) 0)
                 :machinery        (:machinery report)
                 :reviewed-project (some-> (:project session) name)
                 :reviewed-session (:session session)}]
    (if (#{:baseline :design} kind)
      (assoc base :loop kind
             :launched (record/judges-launched report)
             :judged   (record/rounds-judged report))
      (let [cover (report/coverage report)]
        (merge base
               {:fix-attempts     (or (get-in report [:summary :fix-attempts]) 0)
                :targets-reviewed (:reviewed cover)
                :targets-skipped  (:skipped cover)
                :errored          (report/errored report)
                :in-flight        (died-in report)
                :review-entry     (:review-entry report)}
               (report/verdict-summary report #{}))))))

(def ^:private backfill-key-prefix "review-analysis-backfill-")

(defn- backfill-key
  "The queue key backfill attempt `attempt` of `run-id`'s analysis is fired under — the envelope's
   identity, which the analysis run's start is keyed by."
  [run-id attempt]
  (str backfill-key-prefix run-id "-" attempt))

(def ^:private backfill-settle-ms
  "How long after a loop's termination the backfill leaves it to the live offer: the reconciler
   offers a settled orphan only after ending its stream, under no lock the backfill takes, so a loop
   it ended more recently may still be offered — and a backfill fire beside it would be a second
   run. (The two loop exits offer their run before their stream ends.) A reconciler stalled longer
   than this can still race the backfill; that rare duplicate run is accepted."
  (* 10 60 1000))

(defn- backfill-now-ms
  "When this invocation of the backfill began, as the plan's `:now-ms` reads it."
  []
  (System/currentTimeMillis))

(defn- backfill-plan
  "Pure: what the backfill does with each loop it considered, one decision per loop, oldest
   termination first. `facts`:

   - `:loops` — run id → `{:ended-ms n :report r}`, every loop that terminated since the instant,
     `:report` the one it was sealed with, nil when the core holds none;
   - `:held` — run id → where a :review-analysis record naming it is held (a run, an archived
     holder, a workstream ledger);
   - `:runs-of` — run id → its analysis runs, each `{:id :open? :recorded? :attempt :status
     :detail}`;
   - `:keys` — each backfill key the queue has taken → :pending, :claimed or :retired;
   - `:waiting` — run id → the identity of an analysis envelope naming it still pending or claimed
     in the queue, whatever its key or attempt (the live fire's among them, which a backfill fire
     would not be answered by, and an earlier attempt's still claimed);
   - `:held-fires` — run id → the identity of a :review-analysis fire naming it that a breaker
     held and that awaits a person's decision or its release;
   - `:now-ms` — when the invocation began.

   A decision is `{:run-id … :state s}`: `:analysed` with `:by`; `:in-flight` with `:run`, or with
   `:key` and `:queued` (:pending or :claimed) for a fire the intake has not finished dispatching,
   or with `:envelope` for another analysis envelope of it not yet dispatched, or with `:held-fire`
   for a fire of it a breaker holds for a person, or with `:settling` when it terminated less than
   `backfill-settle-ms` before `:now-ms`;
   `:skipped` with `:reason` — `:report-gone`, `[:gate clause]`, `:attempts-spent` with
   `:attempts`, or `:retired-no-run` with `:key` (the attempt's fire was dispatched and never
   became a run: the attempt is spent, and the loop is not fired again); or `:fire` with
   `:attempt` and `:key`."
  [{:keys [loops held runs-of keys waiting held-fires now-ms]}]
  (vec
   (for [[run-id {:keys [report ended-ms]}] (sort-by (juxt (comp :ended-ms val) key) loops)
         :let [runs    (get runs-of run-id)
               open    (first (filter :open? runs))
               spent   (filterv #(and (:attempt %) (not (:open? %)) (not (:recorded? %))) runs)
               clause  (when report (analysis/refusal (report-run run-id report) true))
               attempt (inc (count spent))
               k       (backfill-key run-id attempt)]]
     (merge
      {:run-id run-id :ended-ms ended-ms}
      (cond
        ;; The order is the account's: analysed is final whatever still waits, since an
        ;; envelope dispatched again is answered by the run its identity started; anything still
        ;; pending or claimed is in flight, never skipped (the person's ruling, entries 40 and 80).
        (contains? held run-id) {:state :analysed :by (get held run-id)}
        open                    {:state :in-flight :run (:id open)}
        (#{:pending :claimed} (get keys k)) {:state :in-flight :queued (get keys k) :key k}
        (contains? waiting run-id) {:state :in-flight :envelope (get waiting run-id)}
        (contains? held-fires run-id) {:state :in-flight :held-fire (get held-fires run-id)}
        (and now-ms ended-ms (< (- now-ms ended-ms) backfill-settle-ms)) {:state :in-flight :settling true}
        (nil? report)           {:state :skipped :reason :report-gone}
        clause                  {:state :skipped :reason [:gate clause]}
        (>= (count spent) backfill-attempts)
        {:state :skipped :reason :attempts-spent :attempts spent}
        (= :retired (get keys k)) {:state :skipped :reason :retired-no-run :key k}
        :else {:state :fire :attempt attempt :key k :offer (report-run run-id report)})))))

;; ── the facts it reads ───────────────────────────────────────────────────────

(def ^:private naming-kinds
  "The ledger entries that name the loop run they record — :review-settled being what the
   reconciler leaves for an orphan it settled."
  #{:review :review-settled :baseline-review :design-decision})

(defn- core-projects
  "Every project the core holds a workstream of, read off its keys rather than the project
   registry — so a project removed from the registry still has its ledgers read. Throws when the
   core does not answer."
  []
  (->> (client/value! (client/workstreams) :workstreams)
       (remove client/loop-key?)
       (keep #(first (client/split-key %)))
       distinct sort))

(defn- ledger-facts
  "What the workstream ledgers of every project the core holds say: `:named` — each loop run a
   :review, :review-settled, :baseline-review or :design-decision entry written since `since-ms`
   names, with when — and `:held` — run id → the ledger entry holding a :review-analysis naming it,
   whenever written."
  [since-ms]
  (reduce
   (fn [acc p]
     (let [states (client/value! (client/project-states p {}) :states)]
       (reduce-kv
        (fn [acc k st]
          (let [rows (filterv (fn [{:keys [kind at]}]
                                (let [kind (keyword (name kind))]
                                  (or (= :review-analysis kind)
                                      (and (naming-kinds kind) (>= (or (instant-ms at) 0) since-ms)))))
                              (:ledger st))
                texts (when (seq rows) (client/value! (client/entry-contents k (mapv :seq rows)) :entries))]
            (reduce (fn [acc {:keys [seq kind at]}]
                      (let [kind (keyword (name kind))
                            e    (try (edn/read-string (get texts seq)) (catch Exception _ nil))
                            rid  (when (map? e) (records/entry-loop-id e))]
                        (cond
                          (nil? rid) acc
                          (= :review-analysis kind)
                          (update acc :held #(if (contains? % rid) % (assoc % rid (str "ledger " k " entry " seq))))
                          :else (update acc :named conj {:run-id rid :ended-ms (instant-ms at)}))))
                    acc rows)))
        acc states)))
   {:named [] :held {}}
   (core-projects)))

(defn- held-by-holders
  "Run id → the holder of a :review-analysis record naming it: a run, or an archived holder."
  []
  (into {}
        (for [h   (reverse (records/holders :nido))
              rec (:records h)
              :when (= :review-analysis (:kind rec))
              :when (:run-id rec)]
          [(str (:run-id rec)) (str (if (:archived? h) "archived holder " "run ") (:id h))])))

(defn- analysis-runs
  "Every :review-analysis run of nido, as `backfill-plan` reads one, with the run it analyses and
   when it was fired — read whole when called, so it is a snapshot of that instant."
  []
  (vec
   (for [r (records/runs :nido)
         :when (= (name (:trigger analysis/target)) (str (get-in r [:run :trigger])))
         :let [pl (get-in r [:run :payload])]]
     {:id        (:id r)
      :analysed  (str (or (:run-id pl) (:id pl)))
      :fired-ms  (instant-ms (get-in r [:run :fired-at]))
      :attempt   (:attempt pl)
      :open?     (not (:closed? r))
      :recorded? (boolean (some #(= :review-analysis (:kind %)) (:records r)))
      :status    (:status r)
      :detail    (:detail r)})))

(defn- loop-streams
  "Run id → `{:project :closed? :ended-ms}` for every review loop stream the core holds."
  []
  (into {}
        (for [[_ sm] (records/all-loops)
              :let [id (get-in sm [:loop :id])]
              :when (backfill-loop-kind id)]
          [id {:project  (or (get-in sm [:loop :project]) (:project sm))
               :closed?  (boolean (:closed? sm))
               :ended-ms (instant-ms (:ended-at sm))}])))

(defn- backfill-facts
  "Every loop the backfill can learn of that terminated since `since-ms` — from the core's loop
   streams, from the run each analysis run analyses, from the run each naming ledger entry names —
   with the report it was sealed with, what holds an analysis of it, its analysis runs and where
   each backfill key stands in the queue. A loop with an ended stream is dated by its stream; one
   with no stream by the analysis run or entry naming it; one whose stream is still open has not
   terminated and is left out."
  [since-ms]
  ;; Each state is read before the one it moves into, so a concurrent dispatch or record cannot
  ;; fall between two reads: the queue (an envelope is pending, then claimed, then retired only
  ;; once its run is committed) before the runs, and the runs (a run is opened, then recorded)
  ;; before what holds a record.
  (let [now-ms  (backfill-now-ms)
        streams (loop-streams)
        keys-st (queue/key-states backfill-key-prefix)
        waiting (into {}
                      (for [e (queue/waiting)
                            :when (= analysis/target (:target e))
                            :let [pl (:payload e)]
                            :when pl]
                        [(str (or (:run-id pl) (:id pl))) (:id e)]))
        ;; A held fire is read before the runs too: releasing one is what makes it a run.
        hfires  (into {}
                      (for [h (control/held-fires)
                            :when (= (name (:trigger analysis/target)) (name (:trigger h)))
                            :when (= (name (:project analysis/target)) (name (:project h)))
                            :let [pl (:payload h)]
                            :when (map? pl)]
                        [(str (or (:run-id pl) (:id pl))) (:identity h)]))
        runs    (analysis-runs)
        ledger  (ledger-facts since-ms)
        held    (merge (:held ledger) (held-by-holders))
        named   (concat (for [[id {:keys [closed? ended-ms]}] streams :when closed?]
                          {:run-id id :ended-ms ended-ms :stream? true})
                        (map (fn [r] {:run-id (:analysed r) :ended-ms (:fired-ms r)}) runs)
                        (:named ledger))
        loops   (reduce
                 (fn [acc {:keys [run-id ended-ms]}]
                   (let [s (get streams run-id)]
                     (cond
                       (or (contains? acc run-id) (not (backfill-loop-kind run-id))) acc
                       (and s (not (:closed? s))) acc
                       :else
                       (let [ended (if s (:ended-ms s) ended-ms)]
                         (if (and ended (>= ended since-ms))
                           (assoc acc run-id {:ended-ms ended :project (:project s)})
                           acc)))))
                 {} named)]
    {:loops   (into {}
                    (map (fn [[id {:keys [project] :as l}]]
                           [id (cond-> (dissoc l :project)
                                 ;; Read only where the plan can reach the gate: a loop already
                                 ;; held analysed needs no report, and each read is a core request.
                                 (and project (not (contains? held id)))
                                 (assoc :report (records/sealed-report project id)))]))
                    loops)
     :held    held
     :runs-of (group-by :analysed runs)
     :keys       keys-st
     :waiting    waiting
     :held-fires hfires
     :now-ms     now-ms}))

;; ── the account ──────────────────────────────────────────────────────────────

(defn- account-line
  "One loop's line of the account."
  [{:keys [run-id state by run reason attempts key queued envelope held-fire settling]}]
  (str (case state
         :analysed  "analysed   "
         :in-flight "in flight  "
         :skipped   "skipped    "
         :fire      "would fire ")
       run-id "  "
       (case state
         :analysed  (str "held by " by)
         :in-flight (case queued
                      nil              (cond
                                         run      (str "analysis run " run " is open")
                                         envelope (str "an analysis envelope of it, " envelope
                                                       ", waits in the queue to be dispatched")
                                         held-fire (str "a breaker holds a fire of it, " held-fire
                                                        ", for a person to fire or discard")
                                         settling "it terminated under ten minutes ago — its live analysis may not be queued yet"
                                         :else    (str "fired under key " key))
                      :pending         (str "its fire waits in the queue under key " key)
                      :claimed         (str "its fire under key " key " is claimed, its dispatch not yet returned")
                      :already-queued  (str "already queued under key " key)
                      (str "fired under key " key))
         :skipped   (cond
                      (= :report-gone reason) "the core holds no report of it"
                      (= :retired-no-run reason)
                      (str "its backfill fire under key " key " was dispatched and never became an analysis run")
                      (vector? reason) (str "the gate refuses it: " (name (second reason)))
                      :else (str "two backfill runs ended without a record: "
                                 (str/join ", " (for [a attempts]
                                                  (str (:id a) " (" (some-> (:status a) name)
                                                       (some->> (:detail a) (str ": ")) ")")))))
         :fire      (str "under key " key))))

(defn- cut-over-at
  "When the core took over, as `~/.nido/core/cut-over.edn` records it, or nil."
  []
  (try (:at (edn/read-string (slurp (str (fs/path (pcore/nido-root) "core" "cut-over.edn")))))
       (catch Exception _ nil)))

(defn- fire-attempt!
  "Fire decision `d`'s attempt at nido's :review-analysis trigger under its key: in flight under
   that key — fired, or `:already-queued` when the key was taken since the plan read the queue."
  [{:keys [offer attempt key] :as d}]
  (let [r (control/fire! (:project analysis/target) (:trigger analysis/target)
                         (analysis/payload offer attempt) key)]
    (cond-> (assoc (dissoc d :offer) :state :in-flight)
      (not (:queued r)) (assoc :queued :already-queued))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  analysis-backfill*
  "Offer for analysis, again, every loop that terminated since `:since` (an ISO instant; default the
   core's cut-over) and is held analysed nowhere — each through the one gate, under a backfill key
   of its own per attempt — and print, for every loop it considered, whether it is analysed, in
   flight, or skipped and why. `:dry-run? true` fires nothing and prints what it would fire.
   Answers the decisions.

   Re-runnable: a loop it already fired is in flight while its fire is pending or claimed in the
   queue and while its run is open, and so is a loop whose live analysis envelope still waits, one
   a breaker holds a fire of for a person, and one that terminated under ten minutes ago; a loop whose two backfill runs ended without a record is
   skipped, and so is one whose fire the intake dispatched without making a run of it. An account
   with no in-flight line is the one to keep as the backfill's record."
  [{:keys [since dry-run?]}]
  (let [since    (or since (cut-over-at))
        since-ms (or (instant-ms since)
                     (throw (ex-info "the backfill needs :since <ISO instant> — no core cut-over to default to"
                                     {:since since})))
        plan     (backfill-plan (backfill-facts since-ms))
        done     (if dry-run?
                   plan
                   (do (cstate/ensure-dirs!)
                       (mapv #(if (= :fire (:state %)) (fire-attempt! %) %) plan)))
        tally    (frequencies (map :state done))]
    (println (str "analysis backfill since " since (when dry-run? " (dry run — nothing fired)")))
    (run! (comp println account-line) done)
    (println (str (count done) " loop(s): "
                  (str/join ", " (for [[st n] (sort-by key tally)]
                                   (str n " " (case st :fire "would fire" (name st)))))))
    done))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  analysis-backfill-cmd
  "bb nido:review:analysis:backfill — the entry point for `analysis-backfill*`."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:since})]
    (if-let [why (task-args/unknown-opts-refusal opts #{:since :dry-run?})]
      (do (println why) (System/exit 2))
      (do (analysis-backfill* opts) nil))))
