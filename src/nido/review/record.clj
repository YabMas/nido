(ns nido.review.record
  "Judgment passes over a LEDGER RECORD rather than over a diff.

   The engine in nido.review.loop already runs a stage pipeline until terminal,
   and it names no stage — the pipeline is injected. So a round of a different
   kind is a different pipeline, not a different engine. What differs here is
   what is judged and against what:

     baseline round — VERIFICATION. Is this baseline true, and complete enough to
       decide against? Near-mechanical: every property and health observation
       carries file:line evidence, so checking one is 'go read it'.

     design round — DECISION. Given that baseline, the goals of the task and the
       work-distribution guidelines, should we execute on this? The only point in
       the lifecycle where 'don't build this' is cheap, and the only round that
       ends at a human.

   Three properties hold of both, and each is enforced rather than requested:

   1. NO WRITES. Both run through the diff review's reviewer, under its
      read-only posture — `codex exec -s read-only`, or claude restricted to
      reading (see `nido.review.claude`). A pre-implementation round producing
      edits would make it a fix loop, which is the thing the design round must
      not be.

   2. EVERY FINDING CITES. The schema requires :cites non-empty. A round with no
      diff to be wrong about will otherwise produce fluent, unfalsifiable
      findings forever.

   3. NO EVIDENCE, NO ROUND — for the baseline. `baseline-round-worth-running?`
      refuses a baseline that recorded nothing checkable — the same rule
      verdict-worth-running? already applies, for the same reason: paying an agent
      to conclude nothing makes the answer noise rather than signal. The decision
      round is never skipped: a design's declarations decide whether a person's
      grant is additionally owed, never whether the round runs.

   The design round is deliberately SINGLE-PASS. It emits a decision, not
   findings to iterate on, so it never reaches the engine's no-progress check —
   which identifies a finding by [:file :line-start :title] and could not judge
   one that carries neither."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.java.io :as jio]
   [clojure.string :as str]
   [clojure.walk :as walk]
   [malli.core :as m]
   [malli.error :as me]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.report :as report]
   [nido.coordinator.report.ask :as ask]
   [nido.coordinator.report.model :as model]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.design.check :as design-check]
   [nido.platform.core :as core]
   [nido.review.frontend :as frontend]
   [nido.review.launch :as launch]
   [nido.review.layers :as layers]
   [nido.review.loop :as rloop]
   [nido.review.report :as rreport]
   [nido.review.retreat :as retreat]
   [nido.review.settled :as settled]
   [nido.review.stages :as stages]
   [nido.review.tree :as tree]))

;; ── Whether a round is worth running ────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  baseline-round-worth-running?
  "A baseline is worth verifying when there is something checkable in it. That is
   any claim — a load-bearing property, or a claim of its model — or any health
   observation: each names what would refute it, so each is something the code can
   refute.

   A baseline with none is not a baseline that passed; it is one that recorded
   nothing to check, and a round over it could only produce prose."
  [baseline]
  (boolean (and baseline
                (or (seq (:load-bearing baseline))
                    (seq (get-in baseline [:model :claims]))
                    (seq (:health baseline))))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:tuple :keyword :string]] :map] [:maybe :map]]}
  discover-intent
  "The intent the design CITED, projected to what a goal may contain. nil when
   the design cites none — a pre-intent record — which the prompt states rather
   than papering over.

   Only an :intent entry is a goal. The append boundary refuses a design whose
   :intent names any other kind, so a citation resolving to something else was
   never written through it, and it projects nothing.

   Never throws. The prompt is built as an argument to run-round!, so anything
   that throws here escapes the round's only catch and takes the task down
   instead of degrading."
  [[project ws-id] design]
  (try
    (when-let [n (get-in design [:intent :seq])]
      (when project
        (let [e (ws/entry-at-seq project ws-id n)]
          (when (= :intent (:format e))
            {:goal (:goal e) :done-when (:done-when e)}))))
    (catch Throwable _ nil)))

;; ── Prompt construction ─────────────────────────────────────────────────────

(defn- bullets [xs] (str/join "\n" (map #(str "- " %) xs)))

(defn- invariant-lines
  "Invariants, each with the moment it holds. A record written before phasing
   carries plain strings and means :always by them; a phased one carries the
   Invariant map.

   The distinction has to reach the round, because an :on-completion invariant is
   deliberately false for the whole middle of a plan. A judge shown it without the
   qualifier reads a designed intermediate state as a broken design and escalates
   a decision that was already made — which is the reason :holds exists at all."
  [invariants]
  (bullets (map (fn [i]
                  (if (string? i)
                    i
                    (str (:invariant i)
                         (case (:holds i)
                           :on-completion "  [holds ON COMPLETION — not yet true mid-plan, and NOT a finding]"
                           "  [holds always]"))))
                invariants)))

(defn- readings-lines
  [readings indent]
  (apply str (for [{:keys [lens verdict because]} readings]
               (str "\n" indent "read as " (namespace lens) "/" (name lens)
                    " = " (name verdict) " — " because))))

(defn ^{:malli/schema [:=> [:cat :map :map] :string]}
  settled-block
  "The subjects of `record` that `settled` names, in front of the judge as part of
   the record and not as checks.

   Shown at all because the record-level derivations are made against the whole
   record, and a judge cannot derive against what it was not shown. Shown WITHOUT
   the counterexample each claim carries, because that is what a judge is sent
   looking for. And shown without a word about why a subject is here: a judge told
   a subject was checked before, or that the rest are what changed, is judging a
   delta — the reason `judged-alone` exists. The bracketed id stays, so a finding
   about one can still name it."
  [settled record]
  (let [ids   (set (keys settled))
        pick  #(filter (comp ids :id) %)
        lines (concat
               (when (ids "shape") [(str "[shape] " (:shape record))])
               (for [{:keys [id module hides interface readings]} (pick (:modules record))]
                 (str "[" id "] " module "\n    hides:     " hides
                      "\n    interface: " interface (readings-lines readings "    ")))
               (when (ids "composition") [(str "[composition] " (:composition record))])
               (for [{:keys [id property readings]} (pick (:load-bearing record))]
                 (str "[" id "] " property (readings-lines readings "    ")))
               ;; A baseline in the shared model: its elements and claims, as the checks show
               ;; them less the counterexample and what checks them.
               (for [{:keys [id sort hides interface plays readings]} (pick (get-in record [:model :elements]))]
                 (str "[" id "] (" (name sort) ")"
                      (when (seq plays) (str "\n    played by: " (str/join ", " plays)))
                      (when hides (str "\n    hides:     " hides))
                      (when interface (str "\n    interface: " interface))
                      (readings-lines readings "    ")))
               (for [{:keys [id statement about readings]} (pick (get-in record [:model :claims]))]
                 (str "[" id "] " statement "\n    about:      " (str/join ", " about)
                      (readings-lines readings "    ")))
               (for [{:keys [id axis observation]} (pick (:health record))]
                 (str "[" id "] [" (name axis) "] " observation)))]
    (when (seq lines)
      (str "\nOUTSIDE THIS ROUND'S CHECKS. These are part of the record, and the four\n"
           "derivations are made against them as much as against anything else in this\n"
           "prompt, so read them. They are not what you are checking: do not go looking for\n"
           "counterexamples to them, and do not list them in confirmed. If making a\n"
           "derivation shows you one of them is false, report it like any other\n"
           "finding, naming its id.\n"
           (str/join "\n" (map #(str "- " %) lines)) "\n"))))

(defn- executed-block
  "What the reading before this one observed by running commands, put in front of a judge that
   cannot run any: `executed` is `{:trace <log path> :read {id {:ruling :holds|:owed :at [ref …]}}}`,
   or nil for no block.

   This judge is otherwise cold, and that is what makes its agreement a second reading. The
   exception is a reader without a shell meeting an executing one's observation: it has nothing to
   weigh the observation with but the text, and from the text it refuted a clause the first reader
   had seen hold by running it. So it is shown the sites and the transcript, and told that an
   inference does not refute an observation — not told to agree."
  [executed]
  (when (seq (:read executed))
    (str "\nOBSERVED BY RUNNING COMMANDS. The reading before yours was made by a reviewer\n"
         "whose sandbox runs commands; yours does not. It ruled these sound, at the sites\n"
         "below"
         (when (:trace executed)
           (str ", and its transcript — every command it ran and what it printed — is\n"
                (:trace executed) ", which you can Read"))
         ".\n"
         "Check them as you would any claim. But a clause it observed by running a\n"
         "command is not refuted by reasoning from the text alone: refute it only with a\n"
         "counterexample you can cite in the code or in that transcript. What you could\n"
         "only have settled by running something, leave unchecked.\n"
         (str/join (for [[id {:keys [ruling at]}] (sort-by key (:read executed))]
                     (str "- [" id "] " (name ruling)
                          (when (seq at) (str ": " (str/join "; " at)))
                          "\n"))))))

(defn ^{:malli/schema [:=> [:cat :any] :string]}
  disputes-block
  "What an earlier round's amender said back, put in front of the judge.

   This is the whole appeal channel. Without it a dispute is a note in a file
   nobody reads and the judge repeats itself forever; with it the judge has to
   do one of exactly two things, and both of them move.

   Never phrased as a correction. The amender is not an authority here — it may
   be the one that is wrong — so what crosses is its counter-evidence, and the
   judge is told to go look rather than to defer."
  [disputes]
  (when (seq disputes)
    (str "\nDISPUTED — an earlier round of yours produced these, and the pass that\n"
         "would have acted on them says they are wrong about the code. It is not an\n"
         "authority and may itself be mistaken. Go and look, then do ONE of:\n"
         "  - withdraw the finding, by not reporting it again; or\n"
         "  - report it again with evidence that answers the objection.\n"
         "Reporting it again unchanged is the one answer that helps nobody.\n\n"
         (str/join
          "\n\n"
          (map (fn [{:keys [claim because evidence]}]
                 (str "- you found: " claim "\n"
                      "  objection: " because
                      (when (seq evidence)
                        (str "\n  they cite: " (str/join ", " evidence)))))
               disputes))
         "\n")))

(defn ^{:malli/schema [:=> [:cat :any] :string]}
  prior-findings-block
  "The last finding an earlier run made against each subject this round checks, put in front of
   the judge — `nido.review.settled/prior-findings`, less the subjects the round does not ask.

   A judge reading a record cold has reversed its own held/broken on text nobody touched, and the
   reversal was recorded as if nothing had been said before. Shown, a confirmation is judged
   against the finding it overturns. Shown as a finding and not as a verdict: it may be the one
   that was wrong, so the judge is told to look, not to defer. Whether the record was
   restated anywhere since — any subject, or its relation to its baseline and :breaks — is said,
   and how it was is not — the judge still reads the record as it stands
   (`judged-alone`)."
  [prior]
  (when (seq prior)
    (str "\nFOUND AGAINST BEFORE — an earlier run's judge found against these subjects, and\n"
         "no judge has confirmed them past it since. That finding is not an authority and may\n"
         "have been wrong. But confirming one of them now overturns it, so confirm one only\n"
         "when what you read answers the finding, and cite what answers it in that id's\n"
         "evidence. If the finding still holds, report it again under the same id.\n\n"
         (str/join
          "\n\n"
          (for [[id {n :seq :keys [finding restated?]}] (sort-by key prior)]
            (str "- [" id "] found at entry " n
                 (if restated? " — the record has been restated since" " — the record reads the same now")
                 "\n  it found: " (:claim finding)
                 (when (seq (:cites finding)) (str "\n  citing: " (str/join ", " (:cites finding))))
                 (when (seq (:evidence finding)) (str "\n  evidence: " (str/join ", " (:evidence finding)))))))
         "\n")))

(defn- gist
  "A finding's, question's or answer's text as one line: its first sentence, cut at 200 characters.
   An area's history is read for the pattern it makes, and whole it ran to 170K characters on one
   prompt."
  [s]
  (let [one (first (str/split (str/trim (str s)) #"(?<=[.!?])\s+|\n"))]
    (if (> (count one) 200) (str (subs one 0 199) "…") one)))

(defn- hot-area-lines
  "Each of `hot` — `hot-areas`' maps — whole: its claims, every decision that refuted it with the
   findings since its last carried-out step-back marked, the approaches given up under it, and what
   a person was asked about it and answered — each finding, question and answer as its `gist`."
  [hot]
  (str/join
   "\n"
   (for [{:keys [area heat claims history rejected answers stepped]} hot]
     (str "- [" area "] refuted by " heat " decision(s) since its last step-back"
          (when (pos? stepped) (str " (stepped back on " stepped " time(s) before)"))
          "\n  claims in it: " (if (seq claims) (str/join " " (map #(str "[" % "]") claims)) "none")
          "\n  what was found against it, oldest first:"
          (str/join (for [{n :seq :keys [findings since-reset]} history
                          f findings]
                      (str "\n    entry " n (if since-reset " (since the last step-back)" " (before it)")
                           (when (:claim-id f) (str " [" (:claim-id f) "]"))
                           ": " (gist (:claim f)))))
          (when (seq rejected)
            (str "\n  approaches already given up for it:"
                 (str/join (for [r rejected] (str "\n    " (:alternative r) " — because " (:why-not r))))))
          (when (seq answers)
            (str "\n  asked of a person about it:"
                 (str/join (for [{n :seq :keys [asks answer]} answers]
                             (str "\n    entry " n ": " (gist asks)
                                  (if answer
                                    (str "\n      answered at entry " (:seq answer) ": " (gist (:text answer)))
                                    "\n      not answered"))))))
          "\n"))))

(defn- hot-area-block
  "What a design judge is told about `hot` — `hot-areas`' maps, those holding a claim the round
   checks — or nil with none: each area whole, and that findings repeating in one area say its
   approach is off, so the judge steps back on the area rather than repair or ask about the newest
   finding, and records the step under step_back. It changes no rule of what the round may
   recommend: a :restate is an amend, and each other step is the recommendation of that name."
  [hot]
  (when (seq hot)
    (str "\nHOT AREAS — findings keep landing in these parts of the design, across its rounds\n"
         "and runs. Findings repeating in one area say the area's APPROACH is off, not that\n"
         "its newest claim needs one more repair: each repair so far was followed by another\n"
         "finding there. For an area you find against again, do not repair or ask about the\n"
         "newest finding alone. Step back on the area and take ONE of:\n"
         "  restate  — the approach can be restated within the record: recommend amend,\n"
         "             and in your findings say what the area's approach should become.\n"
         "  recut    — the area is cut wrong: recommend recut.\n"
         "  resurvey — the area rests on a premise the baseline got wrong: recommend\n"
         "             resurvey.\n"
         "  ask      — choosing the approach is the person's: recommend ask, with ONE\n"
         "             question about the area that states its accumulated findings, the\n"
         "             approaches already given up and the trade-off between what is left.\n"
         "Record the step under step_back: the area's id, the step, and the classes of\n"
         "finding that kept landing there. An area you now find nothing against needs no\n"
         "step and no entry.\n\n"
         (hot-area-lines hot))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] [:set :string]] [:maybe :string]]}
  hot-area-section
  "What a design judge is shown about `hot` (`hot-areas`' maps): the areas holding a claim in
   `checked`, the claims its round checks (`hot-area-block`), or nil when none does."
  [hot checked]
  (hot-area-block (filterv #(some checked (:claims %)) hot)))

(declare withdrawable-after judge-refutations-block)

(defn- spent-needs-block
  "What the judge is told about the claims of `running` — `refuted-running` over the lineage before
   this round, `{id n}` — counted at `withdrawable-after` or more, or nil with none.

   Claims only, since only a claim can be withdrawn (`withdrawable`). A judge's :needs is what the
   amender writes, and one asked what a spent claim 'would have to say' prescribes the stronger
   universal that answers its own counterexample — which the next reading refutes, extending the
   run instead of ending it."
  [running]
  (when-let [spent (seq (filter #(>= (val %) withdrawable-after) running))]
    (str "\nREFUTED READING AFTER READING — each rewording of these was refuted in turn:\n"
         (bullets (for [[id n] (sort-by key spent)] (str "[" id "] refuted " n " readings running")))
         "\nIf you find one false again, its `needs` narrows it to the paths you read —\n"
         "name them — or proposes its withdrawal. Never ask it to cover more: a\n"
         "quantifier extended to answer your counterexample is the next reading's finding.\n")))

(defn- stale-block
  "What the last amender said of the subjects it named :stale, put to the judge as the question to
   rule on, or nil with none. `stale` is `{id reason}`, a reason nil where none was given — at a
   run's first round, the questions the run before it left unread (`inherited-stale`) as well.

   The id alone only unsettles the subject, and a judge re-reading it cold confirmed a claim the
   amender had said, with a reason, was false — the suspected defect never ruled on."
  [stale]
  (when (seq stale)
    (str "\nQUESTIONED BY THE LAST AMENDMENT — an amender of this record says a finding it\n"
         "accepted, or its repair of one, made these subjects false and it repaired them\n"
         "or could not; that it added a clause to one it could not verify against the\n"
         "code, quoted after `unverified:`; or that a finding narrowing another claim to\n"
         "some paths may reach it, asked after `unaffected?:`. Read these first, and rule\n"
         "on each against exactly that: confirm one only when what you read answers the\n"
         "question, and cite what answers it in that id's evidence.\n\n"
         (str/join "\n" (for [[id because] (sort-by key stale)]
                          (str "- [" id "] " (or because "no reason given"))))
         "\n")))

(defn ^{:malli/schema [:=> [:cat] :string]}
  lens-block
  "The perspectives in play, with their verdicts and where each comes from.

   Put in front of the judge rather than assumed, because a verdict is only
   checkable if both sides are reading it the same way: `accidental` in Out of
   the Tar Pit's sense is a claim about what the PROBLEM required, not a
   criticism of the code."
  []
  (str "\nTHE PERSPECTIVES THIS BASELINE IS READ THROUGH. Each is one source's view\n"
       "of one subject, with a closed set of verdicts. A reading is checkable: it\n"
       "says which verdict holds and why, and you can go and find out.\n\n"
       (str/join
        "\n"
        (for [[lens {:keys [source question verdicts applies-to]}] (sort-by key report/lenses)]
          (str "  " (namespace lens) "/" (name lens) " — " question "\n"
               ;; WHICH SUBJECT, stated first. The registry has always known a
               ;; lens reads either a claim or a module and the prompt never said
               ;; so, and an amender that guesses wrong has its whole record
               ;; refused: a claim lens on a module is an invalid dispatch, not a
               ;; bad field.
               "    reads: " (case applies-to
                               :claim   "a LOAD-BEARING CLAIM (never a module)"
                               :module  "a MODULE (never a claim)"
                               :stratum "a STRATUM (never a module or a claim)"
                               (name applies-to)) "\n"
               "    from " source "\n"
               (str/join "\n"
                         (for [[v d] (sort-by key verdicts)]
                           (str "    " (name v) ": " d))))))
       "\n"))

(def ^:private interface-rule
  "The one definition of an :interface that the record judges and both amenders are given, word for
   word — and /design's SKILL.md states for the person writing one. Each side used to hold its own:
   the judge ruled every interface clause a closed list over every requirer in the tree, tests
   included, while the amender of a spent one was told to restate it by category. The category was
   then refuted member by member, and no wording could settle. A rule only one side reads is a
   disagreement the loop pays for in rounds."
  (str "WHAT AN :interface STATES, AND HOW IT IS JUDGED — one rule for the judge and the\n"
       "amender alike. An element's :interface is what is DEPENDED ON FROM OUTSIDE it —\n"
       "Parnas's `what others may assume` — not what its namespace makes public: a public\n"
       "var nothing outside calls is a visibility choice, not interface.\n"
       "  - ACCURACY FIRST. It is ruled on what it states. A member it names that nothing\n"
       "    outside depends on is false, and so is one stated as receiving, returning or\n"
       "    doing what the code does not.\n"
       "  - A CATEGORY IS RULED BY ITS CATEGORY. An :interface stated as a kind of var —\n"
       "    `the lifecycle fns a worker is started and stopped by` — is refuted only by a\n"
       "    member depended on from outside that falls OUTSIDE the kind it names, never by\n"
       "    one the kind already describes, however that member is spelled.\n"
       "  - COMPLETENESS WITHIN SCOPE. A member a list omits refutes it only when the\n"
       "    caller depending on it is inside the record's declared scope, or when the\n"
       "    omission falsifies a load-bearing reading — a depth verdict, a claim that\n"
       "    rests on the list.\n"
       "  - A TEST IS NOT OUTSIDE. A var only tests reach — a private one a test takes by\n"
       "    #', or a public one nothing but tests calls — is test coupling, not a member.\n"
       "    Search tests to find callers; never to widen the interface.\n"))

(defn- module-block
  [modules]
  (when (seq modules)
    (str "\nMODULES — the decomposition claimed. A module is what it HIDES; its\n"
         "interface is what is depended on from outside, ruled as WHAT AN :interface\n"
         "STATES says below.\n"
         (str/join "\n"
                   (map (fn [{:keys [id module hides interface readings]}]
                          (str "- " (when id (str "[" id "] ")) module "\n"
                               "    hides:     " hides "\n"
                               "    interface: " interface
                               (readings-lines readings "    ")))
                        modules))
         "\n")))

(defn- claim-block
  [load-bearing]
  (str/join
   "\n"
   (map (fn [{:keys [id property falsified-by readings evidence]}]
          (str "- " (when id (str "[" id "] ")) property
               ;; Only when there is one. A baseline written before counterexamples
               ;; were required carries none, and printing the label with nothing
               ;; after it tells the judge a claim is refutable in a way its
               ;; author never committed to.
               (when-not (str/blank? (str falsified-by))
                 (str "\n    refuted by: " falsified-by))
               (readings-lines readings "    ")
               (when (seq evidence)
                 (str "\n    read from:  " (str/join ", " evidence)))))
        load-bearing)))

(defn- evidence-line
  "What checks a claim, as a judge reads it."
  [{:keys [by tests law]}]
  (case by
    :round "a round's judgement"
    :test  (str "tests " (str/join ", " tests))
    :law   (str "the law " law)
    (str by)))

(defn- model-block
  "A record's shared model as a judge reads it: the elements, then every claim with the ids it is
   about, the counterexample that would refute it and what checks it. Every subject carries its
   bracketed id, because an id the judge is never shown is one it cannot confirm or refute by.

   `holds` is a phased design's map of claim id to when it holds. A claim false ON PURPOSE mid-plan
   says so beside it, or a judge reads a designed intermediate state as a broken design."
  [{:keys [elements claims]} holds]
  ;; Each section headed only when it lists something: a round whose claims are all settled
  ;; has none left here, and a header over an empty list reads as a record that claims nothing.
  (str (when (seq elements)
         (str "\nELEMENTS — what the claims below are about, by the ids the declared design gives\n"
              "them. A module is what it HIDES; its interface is what is depended on from outside,\n"
              "ruled as WHAT AN :interface STATES says below:\n"
              (str/join "\n"
                        (map (fn [{:keys [id sort hides interface plays readings read-at defines-generation]}]
                               (str "- [" id "] (" (name sort) ")"
                                    (when defines-generation
                                      "\n    DEFINES THE GENERATION — what it hides is fixed within it")
                                    (when (seq plays) (str "\n    played by: " (str/join ", " plays)))
                                    (when hides (str "\n    hides:     " hides))
                                    (when interface (str "\n    interface: " interface))
                                    (readings-lines readings "    ")
                                    (when (seq read-at)
                                      (str "\n    read from: " (str/join ", " read-at)))))
                             elements))
              "\n"))
       (when (seq claims)
         (str "\nCLAIMS — each with the elements it is about and the counterexample that would\n"
              "refute it:\n"
              (str/join "\n"
                        (map (fn [{:keys [id about statement falsified-by evidence readings read-at]}]
                               (str "- [" id "] " statement
                                    "\n    about:      " (str/join ", " about)
                                    "\n    refuted by: " falsified-by
                                    "\n    checked by: " (evidence-line evidence)
                                    (when (= :on-completion (get holds id))
                                      "\n    holds ON COMPLETION — not yet true mid-plan, and NOT a finding")
                                    (readings-lines readings "    ")
                                    (when (seq read-at)
                                      (str "\n    read from:  " (str/join ", " read-at)))))
                             claims))
              "\n"))))

(defn- level-reminder
  "The last thing in the window before control passes back.

   Every one of these prompts states its level near the top — and by the time a
   record with eight modules and six claims has been printed after it, that
   statement is thousands of tokens back. What an agent is holding when it
   starts is the end of the prompt, so the level is repeated there. Short on
   purpose: it is a tone-setter, not a second specification, and anything long
   enough to re-teach the rules is long enough to be skimmed."
  ([] (level-reminder :decomposition))
  ([variant]
   (str "\n\n---\n"
        (case variant
          :decomposition
          (str "Before you start: the subject is the DECOMPOSITION — which modules\n"
               "exist, what design decision each hides, what the rest may assume of\n"
               "it, and how they compose to produce the behaviour. Not the\n"
               "correctness of any line. A true statement that does not change one\n"
               "of those is not for this round.\n")
          :decision
          (str "Before you start: the subject is the COMMITMENT — what this change\n"
               "claims about structure, and whether that claim stands against the\n"
               "area as the baseline describes it — and THE PREMISES it rests on,\n"
               "each checked against the code and ruled. Not whether the code is\n"
               "right otherwise, and not the rest of the baseline: a defect in\n"
               "either beyond a premise is a different round's finding.\n")
          ;; The amender's: it checks no premise. A refuted one was repaired by the re-survey
          ;; before it was handed the design, and the next judge checks the premises again.
          :commitment
          (str "Before you start: the subject is the COMMITMENT — what this change\n"
               "claims about structure, and whether that claim stands against the\n"
               "area as the baseline describes it. Not whether the code is right,\n"
               "and not whether the baseline is: a defect in either is a different\n"
               "round's finding.\n")))))

(defn- judged-alone
  "A record with its provenance taken off, for a prompt that JUDGES it.

   A judging round is shown the current record and the current foundation, and is
   never shown that either replaced an earlier one. A round told it is looking at
   an amendment judges the delta — it reads a small change as a small change, and
   stops asking whether the whole record still serves the goal that moved. The
   delta is what an AUTHORING handler needs and exactly what a judging one must
   not see, which is why `amend-prompt` and `design-amend-prompt` do not go
   through here — and why the loop, not either author, sets `:supersedes`.

   By NAME, and that is the whole of what this adds: both judging prompts already
   omitted the field, but they omitted it by transcribing a record field by field
   and never reaching for it. Two independent transcriptions of one shape keep a
   rule only until someone adds a field to both, and an amendment is the first
   thing on this arc that carries a delta at all."
  [record]
  (dissoc record :supersedes))

(defn- checks-of
  "`record` without the subjects `ids` names — what a round still puts to its judge
   as checks. A field the record never had stays absent, so a baseline from before
   the decomposition renders exactly as it did."
  [record ids]
  (let [unnamed (fn [xs] (vec (remove (comp ids :id) xs)))]
    (cond-> record
      (contains? record :modules)      (update :modules unnamed)
      (contains? record :load-bearing) (update :load-bearing unnamed)
      (contains? record :health)       (update :health unnamed)
      (contains? record :model)        (update :model #(-> % (update :elements unnamed)
                                                             (update :claims unnamed)))
      (ids "shape")                    (dissoc :shape)
      (ids "composition")              (dissoc :composition))))

(defn- outside-checks
  "What a round holds outside its judge's checks, by id, as the prompt and the owed rulings read it:
   `settled`, and each id of `excluded` (`narrowed-to`) with no settlement of its own. Read only
   there — `settled` stays what was settled."
  [settled excluded]
  (merge (zipmap excluded (repeat {})) settled))

(defn- owed-rulings
  "The ids of `record` a round owes its judge's ruling on: every subject `settled` does not name,
   less those carrying nothing a judge could check (`settled/nothing-to-check?`). Sorted, because
   the prompt restates them to the judge as the list its answer is drawn from."
  [record settled]
  (let [subjects (settled/subjects record)]
    (into (sorted-set)
          (remove #(or (contains? settled %) (settled/nothing-to-check? (subjects %))))
          (keys subjects))))

(defn- subject-text
  "What carries a subject id, in a line: a claim's statement, a module's name, an observation, an
   element's sort, or the text of [shape] and [composition]."
  [content]
  (str/join " / " (map #(if (string? %)
                          %
                          (or (:statement %) (:property %) (:module %) (:observation %)
                              (some-> (:sort %) name)))
                       content)))

(defn- moved-block
  "What a record whose every subject is settled differs by from the last verified one — the
   question its round asks, since nothing in it is a check. `moved` is {:from :dropped :fields}, or
   nil when no verified record precedes it on the ledger."
  [{:keys [from dropped fields] :as moved}]
  (if moved
    (str "\nWHAT MOVED — this record reads as the one at entry " from ", which was\n"
         "checked and found sufficient, except for:\n"
         (if (or (seq dropped) (seq fields))
           (bullets (concat (for [[id content] dropped]
                              (str "dropped [" id "] " (subject-text content)))
                            (for [k fields] (str (name k) " reads differently"))))
           "- nothing a subject id or a field names: only how its lists are arranged")
         "\n")
    (str "\nNo verified record precedes this one on the ledger, so there is nothing\n"
         "narrower to ask than the whole record.\n")))

(def ^:private decomposable-check
  "The decomposition check put to a design written before strata: the cut it states, held to the
   level test, and never blocking — the cut does not survive the landing."
  (str
   "  decomposable      — can the cut be stated, and does it follow the levels\n"
   "                      of abstraction? A layer is a LEVEL: it provides\n"
   "                      something — a function, a type, a schema — that the\n"
   "                      layers above are written in, by its interface alone,\n"
   "                      and the baseline's modules and composition say which\n"
   "                      levels the area already has. For each layer, name what\n"
   "                      it provides to a layer above. Three boundaries are\n"
   "                      legitimate although they are not levels: removing what\n"
   "                      a new abstraction replaces (always on top), a\n"
   "                      behaviour-preserving refactor below the change it\n"
   "                      enables, and a mechanical sweep kept apart from\n"
   "                      judgment. Any other split — by size, by review mode,\n"
   "                      by pipeline stage, or one module's secret across two\n"
   "                      layers — is a cut against the grain of the area.\n"
   "                      Vertically: layers ordered by dependency, one claim\n"
   "                      each with no \"and\". Temporally, IF the design is\n"
   "                      phased: each phase a state the system can be left in,\n"
   "                      with an exit criterion that is an observation rather\n"
   "                      than a to-do.\n"
   "                      A design whose cut cannot be stated is not decomposed\n"
   "                      yet, and there is nothing to approve. A design with no\n"
   "                      phase plan is the ordinary case and is NOT a finding.\n"
   "                      Hold the layers to the level test BOTH ways. A layer\n"
   "                      that provides nothing — one that only forwards what\n"
   "                      the layer below already accepts — or a level cut in\n"
   "                      two is a defect in the cut, not a small layer; a large\n"
   "                      layer that builds a level AND writes the program in it\n"
   "                      has hidden a boundary. The test does not ratchet the\n"
   "                      way `can it be separated?` does, so if the layer count\n"
   "                      rose while the levels did not, say so.\n"
   "                      AND IT NEVER BLOCKS. Layers are a development-time\n"
   "                      device: the stack is collapsed into one commit before\n"
   "                      it lands, and the code lands whole whichever way it\n"
   "                      was cut, so a cut that misreads the levels costs only\n"
   "                      the reading it was drawn for.\n"
   "                      So whatever you conclude here, it does not change your\n"
   "                      recommendation: say it in `asks`, mark the check, and\n"
   "                      recommend on the other three. `amend` and `recut` are\n"
   "                      for a defect in the COMMITMENT. There is no exception\n"
   "                      for a cut you cannot state at all — `:layers` is an\n"
   "                      optional field, a record without it is valid, and what\n"
   "                      you are approving is the commitment, not the\n"
   "                      packaging. Two soft bars against over-splitting have\n"
   "                      already failed here; this one is not a matter of\n"
   "                      degree.\n"))

(def ^:private stratified-check
  "The decomposition check put to a design that names its strata. It judges where the change sits
   among levels that survive the landing, so unlike the cut it replaced it can hold a design: a
   misplaced change is what trunk keeps.

   FIT is the question that keeps a round from accepting today's levels by default. It is bounded
   twice — to a levelling the judge can state concretely, and to one that bears on THIS change — and
   a reasoned rejection settles it, so it asks for a decision about restructuring, never for the
   restructuring itself."
  (str
   "  stratified        — does the change sit where its levels say it should? Four\n"
   "                      questions of the COMMITMENT, none of how the work will be\n"
   "                      cut into layers:\n"
   "                      PLACEMENT — each part of the change is written in the\n"
   "                      vocabulary of the stratum it sits in. A part that has to\n"
   "                      reach past the stratum below it, or that says in one\n"
   "                      level what belongs to another, is placed wrong.\n"
   "                      BARRIER — a stratum's interface grows only where the\n"
   "                      design says why combining what it already provides could\n"
   "                      not express the need. Compare each stratum the design\n"
   "                      restates with the baseline's; growth with no such reason\n"
   "                      is broken.\n"
   "                      FIT — is there a levelling of this area that would make\n"
   "                      THIS change markedly simpler? If you can state one\n"
   "                      concretely — which strata, what each would provide, what\n"
   "                      in this change it removes — the design must already have\n"
   "                      answered it: adopted it, rejected it with a reason that\n"
   "                      still holds, or deferred it as a seam with a ref. If it\n"
   "                      has not, the check is broken; if it has, it is held — a\n"
   "                      reasoned decision not to restructure is a decision, not\n"
   "                      a defect. Only a levelling that bears on THIS change\n"
   "                      counts: the area's other tensions are the baseline's\n"
   "                      health, and the routes above already answer them.\n"
   "                      LEVEL — every stratum the design declares or restates is\n"
   "                      a level: something resting on it is written in its\n"
   "                      vocabulary, or it is the one level the program is written\n"
   "                      at. A feature split off the top level, a helper, an\n"
   "                      output sink, or a cut made only to satisfy a dependency\n"
   "                      law is no level, and declaring it one is broken. A level\n"
   "                      judge's not-a-level is evidence you weigh here.\n"
   "                      A design touching no declared stratum is judged on FIT\n"
   "                      alone. Temporally, IF the design is phased: each phase a\n"
   "                      state the system can be left in, with an exit criterion\n"
   "                      that is an observation rather than a to-do; a design with\n"
   "                      no phase plan is the ordinary case and is NOT a finding.\n"
   "                      This check blocks like the others.\n"))

(def data-shaped-check
  "The stance's synthesis — the shape of the data is the design — put to a design as a check. The
   other checks carry Tar Pit (goal-served), Parnas (relation-honest) and stratified design and
   Ousterhout (stratified); none asked about the data, so a design admitting the very states its
   goal rules out was caught only when it happened to break a claim. Public for `nido.review.probe`,
   which puts it to rounds recorded before it existed."
  (str
   "  data-shaped       — does the data carry the reasoning? Three questions of
"
   "                      the data this design introduces or reshapes:
"
   "                      REGISTER — a value in motion admits only the states the
"
   "                      goal allows: alternatives are a tagged union, not
"
   "                      optional keys a reader must check together. State at
"
   "                      rest stays flat, normalized and declaratively
"
   "                      constrained. A union persisted as a discriminator beside
"
   "                      nullable columns, or a stored row travelling into domain
"
   "                      logic unparsed, is broken.
"
   "                      BOUNDARY — untrusted shape becomes trusted at one place
"
   "                      the design names, past which nothing re-checks; a
"
   "                      workflow states its input and output shape, with its
"
   "                      failures named in the output rather than thrown.
"
   "                      DERIVED — what can be derived from stored data is
"
   "                      derived, not stored beside it.
"
   "                      Cite the line of the record that commits to the data.
"
   "                      A design that introduces or reshapes no data holds it.
"))

;; ── Clauses a judge rules one by one ─────────────────────────────────────────

(defn- clauses
  "`statement` cut at each sentence or semicolon, trimmed — the unit a grant is compared in, and
   the unit a judge rules a subject in."
  [statement]
  (into [] (comp (map str/trim) (remove str/blank?))
        (str/split (str statement) #"(?<=[.;])\s+")))

(def ^:private search-words
  "What marks a clause as true only of the whole tree: exclusivity (only, nothing, no other) and
   universality (every, never). A judge confirming one on the sites its subject cites has confirmed
   the sites, not the clause — an `only X reserves room` claim was confirmed three times by judges
   who never read the global rule that also reserved it."
  #"(?i)\b(only|solely|exclusively|no other|nothing|none|never|nowhere|every|no (?:caller|callers|code|module|namespace|other|one|path|site|reader|writer|write|read|call))\b")

(defn- subject-clauses
  "What one subject says, as the clauses a judge rules one by one — `content` being what carries
   its id (`settled/subjects`). Each is {:field :text :search?}: the sentences of a statement,
   property, observation or [shape]/[composition] text; each counterexample its :falsified-by
   names; the sentences of what a module hides and of its interface; each reading. :search? marks
   a clause only a search of the whole tree can hold: every counterexample (held means it exists
   nowhere), every sentence of an :interface (what is depended on from outside: whether a list or a
   category, the member that refutes it is found only by searching the requirers, `interface-rule`),
   and every clause
   asserting exclusivity or universality (`search-words`)."
  [content]
  (into []
        (comp (mapcat (fn [part]
                        (if (string? part)
                          (for [s (clauses part)] [:text s])
                          (concat
                           (for [s (clauses (or (:statement part) (:property part) (:observation part)))]
                             [:statement s])
                           (for [s (retreat/counterexamples (:falsified-by part))] [:refuted-by s])
                           (for [s (clauses (:hides part))] [:hides s])
                           (for [s (clauses (:interface part))] [:interface s])
                           (for [{:keys [lens verdict because]} (:readings part)]
                             [:reading (str (namespace lens) "/" (name lens) " = " (name verdict)
                                            " — " because)])))))
              (map (fn [[field text]]
                     {:field   field
                      :text    text
                      :search? (or (contains? #{:refuted-by :interface} field)
                                   (boolean (re-find search-words text)))})))
        content))

(defn- keyed
  "`clauses` of the subject `id`, each given the key a judge rules it by: `<id>#<n>`, from 1."
  [id clauses]
  (into [] (map-indexed (fn [i c] (assoc c :key (str id "#" (inc i))))) clauses))

(defn- clauses-owed
  "Per id of `asked` in `record`, the clauses its judge owes a ruling one by one (`keyed`) —
   sorted by id, and only for a subject saying more than one thing or holding a clause only a
   search can hold (:search?). A subject of one plain clause is ruled by its id alone.

   Some clauses are owed besides, each marked :cross?: a phase's :habitable sentences under
   `phase-<n>`, numbered from 1 in plan order; each :open note's sentences under `open-<n>`, the
   same way; and, in a record with claims to hold them against, the :shape's sentences under
   `across-shape` and each model element's :interface sentences under `across-<element id>`.
   None of these ids is a subject — nothing confirms or refutes one — so those clauses are ruled
   for what they are held against (`cross-rules`), and their omissions recorded, never counted as
   an unruled subject. All are listed whatever `asked` holds: the claim one contradicts may be
   settled, and still be false. The shape and an element are subjects too, and when asked their
   own clauses are listed under their own ids as well: there they are ruled against the code."
  [record asked]
  (let [subjects (settled/subjects record)
        cross    (fn [id field ss]
                   (let [cs (for [s ss] {:field field :text s :search? false :cross? true})]
                     (when (seq cs) [id (keyed id cs)])))
        claims?  (seq (concat (:load-bearing record) (get-in record [:model :claims])))]
    (into (sorted-map)
          (concat
           (keep (fn [id]
                   (let [cs (subject-clauses (subjects id))]
                     (when (or (next cs) (some :search? cs)) [id (keyed id cs)])))
                 asked)
           (keep-indexed (fn [i {:keys [habitable]}]
                           (let [id (str "phase-" (inc i))
                                 cs (for [s (clauses habitable)]
                                      {:field :habitable :text s :cross? true
                                       :search? (boolean (re-find search-words s))})]
                             (when (seq cs) [id (keyed id cs)])))
                         (:phases record))
           ;; Not :search? whatever its words, nor is a cross-ruled shape or interface sentence:
           ;; each is held against the record's claims, not the tree, and a note says what is left
           ;; open on purpose. The search an :interface owes is its subject listing's.
           (keep-indexed (fn [i note] (cross (str "open-" (inc i)) :open (clauses note)))
                         (:open record))
           (when claims?
             (remove nil?
                     (cons (cross (str settled/cross-mark "shape") :shape (clauses (:shape record)))
                           (for [{:keys [id interface]} (get-in record [:model :elements])]
                             (cross (str settled/cross-mark id) :interface (clauses interface))))))))))

(defn- clause-lines
  "`owed` (`clauses-owed`, or any part of it) as the prompt lists clauses: each subject's id, then
   each clause under the key a judge rules it by."
  [owed]
  (str/join
   (for [[id cs] owed]
     (str "[" id "]\n"
          (str/join (for [{:keys [key field text search?]} cs]
                      (str "  " key "  " (str/replace (name field) "-" " ") ": " text
                           (when search? "  (search owed)") "\n")))))))

(defn- cross-rules
  "What the cross-ruled clauses in `owed` (`clauses-owed`, :cross?) are ruled against, or nil when
   `owed` lists none. Each is shown beside the claims it can contradict, and a judge reading clause
   by clause rules it as a sentence on its own: a phase admitting a weaker live state than an
   always-claim, an open note stating the exception to a claim covering that path unconditionally,
   and a shape and an interface keeping together what a claim says is separate, were each ruled
   held on identical text until a later reading found the pair. So each such clause is ruled only
   by being held against every claim, and its ruling has to name the claims it was held against —
   a held ruling citing nothing is open (`open-clauses`)."
  [owed]
  (let [kinds (into #{} (comp (mapcat val) (filter :cross?) (map :field)) owed)]
    (when (seq kinds)
      (str "A PHASE, AN OPEN NOTE, THE SHAPE OR AN INTERFACE IS RULED AGAINST THE CLAIMS,
"
           "never as a sentence alone.
"
           "Hold each one against EVERY claim, not the one it sits beside, and name the claim
"
           "keys you held it against in its ruling's evidence — held citing none is unruled.
"
           (when (kinds :habitable)
             (str "A phase-<n> clause states what is live while that phase stands. It is false
"
                  "where that live state breaks a clause of any claim NOT marked holds ON
"
                  "COMPLETION — such a claim holds at every phase boundary, so a phase admitting
"
                  "less is a contradiction, not a plan.
"))
           (when (kinds :open)
             (str "An open-<n> clause is a note the record leaves open. It is false where it
"
                  "states an exception — a path, a case, an input — that a claim's statement
"
                  "covers unconditionally: the note is what the record says, so the claim
"
                  "overstates.
"))
           (when (or (kinds :shape) (kinds :interface))
             (str "An across-shape clause is the record's own account of how the parts fit, and\n"
                  "an across-<element> clause is what that element offers the rest. Either is\n"
                  "false where it joins what a claim keeps separate, routes what a claim says\n"
                  "goes elsewhere, or offers what a claim says the element withholds — two\n"
                  "statements of one record that cannot both be true.\n"))
           "Whatever its kind, the contradiction is a PAIR, and both halves are ruled false: the
"
           "claim's clause, with a finding against the claim naming this clause's key, and
"
           "this clause, naming the claim's key. The finding is the claim's, because the
"
           "claim is what the amender repairs.\n\n"))))

(defn- clause-rules
  "What a record judge owes a subject that says several things, as rules a schema field carries
   rather than prose a judge may skim. A judge left to itself stops at the first counterexample it
   finds, the amender repairs exactly what the finding names, and a clause the judge had already
   read false becomes the next round's finding on text it was shown — a whole round spent on
   nothing new, and the same rule in prose did not stop it. So every clause is listed by key
   (`clauses-owed`) and each needs a ruling in clause_rulings; a subject ruled with one of its
   clauses open is no ruling (`held-to-clauses`).

   One finding per subject, not one per clause: findings are keyed on the subject, so a second
   finding against the same id would be the same identity. A cross-ruled clause in `owed` adds
   what it is held against (`cross-rules`). `decision?` adds what only a decision
   round derives: every subject against every check, and a baseline id's clauses under
   relation-honest."
  [owed decision?]
  (str "A SUBJECT THAT SAYS SEVERAL THINGS IS RULED CLAUSE BY CLAUSE, in clause_rulings.\n"
       "Every clause listed under THE CLAUSES below gets one ruling by its key: held,\n"
       "with the file:line you read it at, or false, with the counterexample's site. A\n"
       "`refuted by` clause is held when the counterexample it names exists NOWHERE.\n"
       "A subject you confirm or find against while any of its clauses is unruled is an\n"
       "incomplete judgment: it is not counted, and the next round rules it. Confirm a\n"
       "subject only when every clause held. When any is false, report ONE finding for\n"
       "the subject naming EVERY clause you found false, each with its counterexample:\n"
       "the amender repairs what the finding names, so a false clause you saw and did\n"
       "not report costs a whole round to find again. Hold each stated counterexample\n"
       "against the record's own text as well — one the record itself already\n"
       "satisfies is a contradiction, and so is a subject another subject of this\n"
       "record denies: both are false clauses like any other.\n\n"
       "A CLAUSE MARKED (search owed) is true only of the whole tree: it says something\n"
       "exists nowhere, only in one place, or everywhere. Held, its ruling's search names\n"
       "the search you ran over the WHOLE tree, tests included — the pattern and the\n"
       "root it ran from — not the sites the subject cites or the bound the record\n"
       "names. Held with no search is unruled. A counterexample that exists only in\n"
       "code no caller reaches is held only with that site in the ruling's evidence,\n"
       "marked unreached; never park it in reason, where nothing reads it.\n"
       ;; The data-state twin of the unreached rule: a judge refuted a claim with a row the schema
       ;; admits but only a raw-SQL test fixture writes, and it cost an amend and a round to withdraw.
       "A counterexample that is a STORED STATE — a row, a column value, a file a\n"
       "record holds — names the production write that produces it. A state the schema\n"
       "admits but no writer outside test fixtures produces is no counterexample: the\n"
       "clause is held, with the writers you searched and that absence in the ruling's\n"
       "evidence.\n\n"
       "AN ENUMERATION IS RULED MEMBER BY MEMBER. A clause listing N things — a set of\n"
       "writes, an inventory, an :interface written as a list — is false at every member\n"
       "that is wrong and at every one missing that the clause's own scope covers. Name\n"
       "every one in the one finding, not the first ones you reached. A clause stating\n"
       "an exact count is ruled by the structure it stands for; an off-by-one whose\n"
       "structure holds is not a finding.\n\n"
       interface-rule
       "An :interface clause owes a search whatever its words: held, its search\n"
       "enumerates the namespace's public vars and every requirer of it across the\n"
       "tree. A finding against one says which rule above it breaks — a member\n"
       "mis-stated, a member outside the category, or one missing within scope — and\n"
       "names each such member with the site that depends on it.\n\n"
       "REFUTE THE CLASS, NOT THE INSTANCE. When you find a subject false on a ground\n"
       "that is a class — a conformance over every caller, an omission, a count — hold\n"
       "every other subject of this record that rests on the same ground to it before\n"
       "you confirm one.\n\n"
       "A CONFIRMATION MAY NOT DENY WHAT YOUR OWN FINDINGS CITE. Before you answer, hold\n"
       "each subject you confirm against every site your findings in this answer cite.\n"
       "A confirmation saying a call, read or write does not happen, where one of your\n"
       "own findings cites it happening, is a finding against that subject instead.\n"
       "nido records each confirmation reading a site your findings cite.\n\n"
       (when decision?
         (str "RULE EVERY SUBJECT AGAINST EVERY CHECK, not until the first falls. Before\n"
              "you recommend, hold each claim to each of the checks, and report one finding\n"
              "per subject a check breaks — every one, not the first: each one left for the\n"
              "next round costs an amendment and a reading. Under relation-honest, `stands`\n"
              "means EVERY clause of that baseline id's statement still holds, not its\n"
              "outcome alone, and its reason names the clause most at risk. A fact you cite\n"
              "to break one id, hold against every id whose statement names the same module\n"
              "or decision.\n\n"))
       (cross-rules owed)
       (if (seq owed)
         (str "THE CLAUSES — each subject below is ruled one clause at a time, by the key\n"
              "before the clause; a subject not listed here says one thing and is ruled\n"
              "by its id:\n"
              (clause-lines owed)
              "\n")
         "THE CLAUSES — none: every subject here says one thing, and clause_rulings\nstays empty.\n\n")))

(defn- strata-era?
  "Whether `record` names its strata — the field that marks a record written since strata entered
   the model, and so the one a round reads to pick the yardstick it holds the record to."
  [record]
  (contains? record :strata))

(defn- about-strata
  "The strata a health observation names, as the suffix a judge reads it with; empty for one that
   names none."
  [{:keys [about]}]
  (if (seq about) (str " [about " (str/join ", " about) "]") ""))

(defn- strata-block
  "The strata a baseline lists, with what the round checks of each: the reading of its level is a
   claim like any other, and a tension it finds has to reach the design as health."
  [strata]
  (str "\nSTRATA — the levels this area declares, floor first"
       (if (seq strata) (str ":\n" (bullets strata) "\n") ": none declared within the bound.\n")
       "Each is an element listed in this prompt, saying what it provides and read through\n"
       "stratified/level. That reading is refutable like any other: `sound` is\n"
       "refuted by one of its modules written in another's vocabulary (mixed), by code\n"
       "resting on it that reaches past it (bypassed), by an interface offering\n"
       "what nothing above is written in, or could build by combining (wide), or by\n"
       "nothing resting on it being written in it at all when it is not the level the\n"
       "program is written at (not-a-level). Any verdict but sound is a tension, and a health observation names that stratum\n"
       "under :about so the design has to route it. A declared stratum holding a\n"
       "module this area lists, which the survey does not list, blocks stratified.\n"))

(defn- derivation-round?
  "Whether a baseline round holding `settled` outside its checks and owing rulings on `owed`
   (`owed-rulings`) checks no subject and asks only whether the derivations can still be made. A
   record with nothing settled and nothing owed claims nothing, and is asked as any other."
  [settled owed]
  (boolean (and (seq settled) (empty? owed))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  baseline-prompt
  "The verification prompt.

   Pitched at the decomposition, and deliberately so. Asked to check a baseline
   against a large subsystem, a judge will find true things about it forever —
   an implementation has no fixed point to converge on, while a decomposition
   does. What makes that bound real is that each claim arrives with the
   counterexample that would refute it, so the question is never `is this any
   good` but `does that specific thing exist`.

   Only what `settled` does not name is put to the judge as a check, and the checks come LAST,
   after the settled subjects (`settled-block`) and ahead of the instructions that restate them by
   id: a judge shown the settled block after its checks confirmed ten of those ids and skipped one
   of its two checks. The settled subjects are shown at all because the record-level derivations
   are made against the whole record. Below, `full` is the record and `baseline` is its checks.

   A round over a record whose every subject is settled owes no ruling at all, and is asked only
   whether the four derivations can still be made — against what `moved` names, the difference
   from the last verified record (`moved-block`). That is the one prompt told what changed: with no
   subject to judge there is no delta to read a subject through, and the delta is the question.

   `running` is `refuted-running` over the lineage before this round; what a judge asks of a claim
   it counts as spent is held to narrowing (`spent-needs-block`). nil names none. `refuted-with` is
   `refutations` over the same lineage, shown against every subject the judge reads
   (`judge-refutations-block`)."
  [{:keys [baseline disputes settled stance prior moved stale running executed refuted-with]}]
  (let [full     (judged-alone baseline)
        baseline (checks-of full (set (keys settled)))
        owed     (owed-rulings full settled)
        derive?  (derivation-round? settled owed)]
   (str
   (if derive?
     (str "You are checking whether a BASELINE of an area is ENOUGH. None of it is put\n"
          "to you as a check of whether it is TRUE, so you are not verifying any claim,\n"
          "module or observation against the code. You are NOT designing anything, you\n"
          "are not reviewing the code for defects, and you are not judging whether the\n"
          "area is good.\n\n")
     (str "You are checking whether a BASELINE of an area is TRUE, and whether it is\n"
          "ENOUGH. You are NOT designing anything, you are not reviewing the code for\n"
          "defects, and you are not judging whether the area is good.\n\n"))
   "ENOUGH FOR WHAT — this is the whole of the second question, and it is not\n"
   "completeness. A baseline exists so a later round can derive four things about a\n"
   "proposed change:\n"
   "  relation-honest   does the change stand where it says it stands, against\n"
   "                    this area's modules and load-bearing properties?\n"
   "  goal-served       does it serve the goal and only the goal — would a\n"
   "                    smaller change do?\n"
   (if (strata-era? full)
     (str "  stratified        does each part of the change sit in the level whose\n"
          "                    vocabulary expresses it, against the strata this area\n"
          "                    declares and the reading of each?\n")
     (str "  decomposable      can its cut be stated, and does it follow the levels\n"
          "                    this area's modules compose into?\n"))
   "  routing-coherent  do this area's health observations belong to one story?\n\n"
   "The baseline is ENOUGH when those can be derived against it. It does not have\n"
   "to be everything true about the area, and it never will be: measured against\n"
   "a real system there is always another true thing to add, so a round that\n"
   "reports what is missing rather than what is BLOCKED never finishes and never\n"
   "helps. If you notice something true that blocks none of the four, it is not a\n"
   "finding. Leave it.\n\n"
   "THE LEVEL THIS OPERATES AT. The baseline describes the area as a DECOMPOSITION:\n"
   "which modules exist, what design decision each one hides, and how their\n"
   "composition produces the required behaviour. Judge it there. A defect in one\n"
   "line of SQL is not a finding here however real it is — that belongs to code\n"
   "review, and reporting it here is how a round finds true things forever\n"
   "without ever answering the question that was asked.\n\n"
   (when-not derive?
     (str "EVERY CLAIM CARRIES WHAT WOULD REFUTE IT. That is what you go looking for.\n"
          "Not `does this feel right` — `does that specific counterexample exist in the\n"
          "code`. Report a finding only when you found one, and say what it is.\n\n"
          "A COUNTEREXAMPLE THAT NEEDS AN AUDIT OF EVERY CALLER IS THE WRONG ONE, and\n"
          "when a claim you are checking names one, that is itself the finding — never\n"
          "for a subject outside this round's checks, which only a counterexample you\n"
          "actually found can refute. A property about what a\n"
          "MODULE promises is checked by reading that module. A property phrased as\n"
          "`every client does X` is not a decomposition claim at all — it is a\n"
          "conformance claim over N implementations, it has a counterexample for every\n"
          "client that deviates, and chasing those is how this round finds true things\n"
          "forever. Where a client deviates from a contract the baseline states, the\n"
          "deviation belongs in HEALTH — :implementation when the contract is right and\n"
          "the code drifted, :design when the deviation shows the contract itself is\n"
          "wrong. Say which, and say it once.\n\n"))
   ;; Gated on the baseline being ABLE to carry readings, not on it having any.
   ;; Gating on presence hid the vocabulary from exactly the baseline that needed
   ;; it — one with a decomposition and no analysis — so nothing ever told anyone
   ;; the perspectives existed. The first real baseline written in this shape
   ;; carried five modules and zero readings.
   (when (or (contains? baseline :modules) (contains? baseline :model))
     (str (if (some (comp seq :readings)
                    (concat (model/claims full) (model/elements full)))
            (when-not derive?
              (str "A READING IS A CLAIM TOO, and refutable on its own terms. State read\n"
                   "as essential is refuted by a derivation that computes it. An ordering\n"
                   "read as required is refuted by showing the two things commute. A module\n"
                   "read as deep is refuted by an interface that costs about what it hides.\n"
                   "A dependency read as on-interface is refuted by a caller reaching past\n"
                   "it. Check the readings as well as the properties.\n"))
            (str "THIS BASELINE READS NOTHING THROUGH ANY PERSPECTIVE. It could — the\n"
                 "vocabulary is below and the record is in a shape that carries readings.\n"
                 "A decomposition recorded with no reading of it is structure without\n"
                 "analysis: it says what the parts are and never says whether the problem\n"
                 "required them, whether an ordering was imposed, or whether a boundary pays.\n"
                 "Report that as INSUFFICIENT, blocking relation-honest — whether a change\n"
                 "stands where it says cannot be derived from structure nobody has read —\n"
                 "and name the claims most worth reading and through which lens.\n"))
          (lens-block)))
   "AREA: " (:area baseline) "\n"
   "BOUNDED BY: " (:bounded-by baseline) "\n"
   ;; What the record says that no id names — context for the checks, never one of them — ahead
   ;; of the settled subjects, so that everything after those is a check.
   (when (strata-era? full)
     (strata-block (:strata full)))
   (when-let [u (seq (:unknowns baseline))]
     (str "\nDECLARED NOT DETERMINED — already honest, not findings:\n" (bullets u) "\n"))
   (settled-block (if derive?
                    ;; Every subject, bare elements included: the derivations are made against them all.
                    (merge (zipmap (keys (settled/subjects full)) (repeat {})) settled)
                    settled)
                  full)
   (if derive?
     (str (moved-block moved)
          "\nTHE QUESTION THIS ROUND ANSWERS: can the four derivations still be made\n"
          "against this record as it stands"
          (when moved ", without what it dropped and with what moved")
          "? Every\n"
          "subject listed in this prompt is part of the record and none is a check.\n\n"
          "Return sufficient when all four can be made. Return INSUFFICIENT when one\n"
          "cannot: say WHICH (`blocks`) and what the baseline would have to say for it\n"
          "to be makeable (`needs`) — the specific missing claim, not `more detail`.\n"
          "Return FALSIFIED only when making a derivation showed you a subject is\n"
          "false: name it by id and show the counterexample, with where it is.\n\n"
          "Every finding MUST cite what it is about — the exact property, module or\n"
          "composition text. A finding that cites nothing is not a finding.\n\n"
          "Leave confirmed and unchecked empty. Nothing here is put to you as a check,\n"
          "so a confirmation is not asked for and is not counted.")
     (str
      "\nWHAT YOU ARE CHECKING — every subject from here to the instructions below, and\n"
      "no other:\n"
      ;; Bracketed like every other subject. An id the judge is never shown is one
      ;; it cannot cite back, and these two are the ones a decomposition round
      ;; challenges most.
      (when-let [s (:shape baseline)] (str "SHAPE: [shape] " s "\n"))
      (module-block (:modules baseline))
      (when-let [c (:composition baseline)]
        (str "\nCOMPOSITION — how those are claimed to produce the behaviour:\n"
             "[composition] " c "\n"))
      ;; A baseline in the shared model states its properties as claims about its elements, shown
      ;; for what is still to check; the survey shape it replaces lists load-bearing properties,
      ;; headed only while there are claims to check — a record whose every claim is settled has
      ;; none here, and a header over an empty list reads as a baseline that claims nothing.
      (if (contains? baseline :model)
        (model-block (:model baseline) nil)
        (when (or (seq (:load-bearing baseline)) (empty? (:load-bearing full)))
          (str "\nLOAD-BEARING — what is claimed to break if violated"
               (if (some :falsified-by (:load-bearing full))
                 ", each with the\ncounterexample that would refute it:\n"
                 (str ".\n\nThis baseline predates the rule that a claim must name its own\n"
                      "counterexample, so none of them do. Judge the claims as stated, and treat\n"
                      "a claim you cannot see any way to refute as a finding in its own right.\n"))
               (claim-block (:load-bearing baseline)) "\n")))
      (when-let [h (seq (:health baseline))]
        (str "\nHEALTH — claimed about whether what holds is sound. :design means a\n"
             "weak design cleanly executed; :implementation means a strong design\n"
             "shakily executed. A mis-axed observation is a finding:\n"
             ;; Its id first, and it was the one subject with an id that the prompt
             ;; never printed — so a judge asked to confirm by id could not confirm
             ;; a health observation at all.
             (bullets (map #(str (when (:id %) (str "[" (:id %) "] "))
                                 "[" (name (:axis %)) "] " (:observation %)
                                 " [" (str/join ", " (:evidence %)) "]"
                                 (about-strata %))
                           h))
             "\n"))
      "\nTwo distinct failures, and they have different remedies:\n"
      "1. FALSIFIED — a claim's own counterexample EXISTS. The module hides a\n"
      "   decision something outside depends on; the `essential` fact is derivable\n"
      "   from something else the system holds; the `derived` value is also stored\n"
      "   and edited independently; the composition does not produce the behaviour\n"
      "   claimed. Show the counterexample, with where it is. Its `needs` says what a\n"
      "   narrowing must EXCLUDE — the cases your counterexample shows the claim does\n"
      "   not cover, by where they are — and supplies no wording: the amender writes\n"
      "   wording you supply as it stands, and nobody reads it before the next round.\n"
      "2. INSUFFICIENT — one of the four derivations cannot be made against this\n"
      "   baseline. Say WHICH (`blocks`) and what the baseline would have to say for it\n"
      "   to be makeable (`needs`) — the specific missing claim, not `more detail`.\n"
      "   A gap that blocks none of the four is not a finding here; at most it is a\n"
      "   health observation, and more often it is the next baseline's business.\n\n"
      "SUFFICIENT IS THE EXPECTED OUTCOME on any baseline that has done its job. It is\n"
      "not a high bar and it is not praise — it means a decision can be made against\n"
      "this, which is all a baseline is for.\n\n"
      "Every finding MUST cite what it is about — the exact property, module or\n"
      "composition text. A finding that cites nothing is not a finding; do not\n"
      "report it. Neither is a finding that reports a bug in code the baseline\n"
      "correctly describes.\n\n"
      "Populate confirmed with what you actually went and checked and found to hold —\n"
      "each by its id, the bracketed slug without the brackets, drawn only from the\n"
      "ids listed below, with the file:line references you read that show it holds.\n"
      "A confirmation citing nothing you read is not counted.\n\n"
      ;; Two judges called a cost claim unverifiable, a third confirmed it on the baseline's own
      ;; measurements, and the pair that followed settled it with nothing from the tree behind it.
      "THE RECORD IS NOT ITS OWN EVIDENCE. A claim whose only support is figures the\n"
      "baseline itself supplies — a measurement, a size, a timing it states — is\n"
      "unchecked, cause out-of-code, not confirmed: repeating the record's number back\n"
      "to it checks nothing. Confirm it only on what you read in the tree.\n\n"
      "CONFIRMED MEANS EVERY SENTENCE HELD. A clause of a subject that you found\n"
      "false is a finding against that subject's id — a falsification — even when\n"
      "the counterexample the subject states does not name that clause. Leave the id\n"
      "out of confirmed, and do not park the correction in reason: nothing reads it\n"
      "there.\n\n"
      (clause-rules (clauses-owed full owed) false)
      "Ids, not sentences. A confirmation worded differently each round cannot be\n"
      "matched to the claim it is about, so the next round cannot tell what is\n"
      "settled and checks it again instead of checking what nobody has looked at\n"
      "yet.\n\n"
      "Return sufficient when they held and the four derivations are makeable. Do\n"
      "not manufacture findings to look thorough — on this round, thoroughness is\n"
      "checking the claims that are there, not finding more to say.\n\n"
      ;; Restated by id, last among the instructions: the list the judge's answer is drawn from,
      ;; and the thing it is holding when it begins.
      "RULE ON EVERY SUBJECT YOU ARE ASKED TO CHECK, and on no other. They are exactly\n"
      "these ids:\n"
      (if (seq owed) (bullets owed) "- none: this record names no subject a judge could check")
      "\nEach one ends up confirmed, named by a finding, or in unchecked with why it\n"
      "cannot be checked here: its evidence is not in the code (production data, a\n"
      "deploy history). A subject you leave without a ruling is not counted as held:\n"
      "the next round rules it, and a sufficient verdict over it does not stand."))
   (when-not derive?
     (prior-findings-block (apply dissoc prior (keys settled))))
   (when-not derive?
     (judge-refutations-block refuted-with owed (apply dissoc prior (keys settled))))
   (when-not derive?
     (spent-needs-block (select-keys running (filter (retreat/claim-ids full) owed))))
   (when-not derive?
     (stale-block (apply dissoc stale (keys settled))))
   (when-not derive?
     (executed-block (update executed :read #(apply dissoc % (keys settled)))))
   (disputes-block disputes)
   ;; Last thing in the window before the judge starts work. The level is stated
   ;; near the top, thousands of tokens back by the time the record has been
   ;; printed; restating it here is what the judge is holding when it begins.
   (when stance
     (str "\n\nPROJECT STANCE — the yardstick this area was designed under, framing\n"
          "only. It tells you what the project considers essential versus\n"
          "accidental and what a boundary is FOR. Read the decomposition through\n"
          "it; never cite it against a line of code.\n\n" stance "\n"))
   (level-reminder))))

(defn- premises-block
  "The cited survey's claims the design rests on (`model/premises`), each put to the judge to check
   against the code and rule on under premise_rulings. Says so when there are none, so a judge never
   reads an empty list as a survey it was not shown."
  [claims]
  (if (seq claims)
    (str "\nTHE PREMISES — the survey's claims this design rests on: each is about an\n"
         "element the design names, or the design cites it by id. CHECK EACH AGAINST THE\n"
         "CODE and rule on it under premise_rulings, one ruling per id, every id:\n"
         "  confirmed — you read the code and it is true; give the file:line you read.\n"
         "  refuted   — it is false of the code. File a finding naming its id under\n"
         "              claim-id, and recommend resurvey: the premise is wrong, and the\n"
         "              survey is repaired before the design is.\n"
         "  unchecked — no reading of the code can decide it: what it adds to the code\n"
         "              is a measurement, a production record, a past revision or the\n"
         "              host's behaviour. Say which in the reason. No later round is\n"
         "              asked it again; the landing names it for the person to vouch for.\n"
         "A design that is sound over a false premise is still standing on a false\n"
         "premise. Nothing else checks these against the code: a premise you can read\n"
         "is confirmed or refuted here, never left unchecked.\n"
         (str/join "\n"
                   (map (fn [{:keys [id about statement falsified-by]}]
                          (str "- [" id "] " statement
                               (when (seq about) (str "\n    about:      " (str/join ", " about)))
                               (when-not (str/blank? (str falsified-by))
                                 (str "\n    refuted by: " falsified-by))))
                        claims))
         "\n")
    (str "\nTHE PREMISES — none: this design names no element the survey makes a claim\n"
         "about and cites none of its claims. premise_rulings is empty.\n")))

(defn- broken-block
  "The cited survey's claims the design declares it breaks, shown as the context the relation is
   ruled in. Not checked: a claim the change is about to make false is no premise of it."
  [claims]
  (when (seq claims)
    (str "\nCLAIMS THIS DESIGN SAYS IT BREAKS — context for relation-honest, NOT to be\n"
         "checked against the code and not ruled under premise_rulings:\n"
         (str/join "\n" (map (fn [{:keys [id statement]}] (str "- [" id "] " statement)) claims))
         "\n")))

(defn- baseline-block
  "The baseline the design was made against, at the level the design round needs it.

   Three of the four derivations are made AGAINST this record: relation-honest
   reads the modules and the extension points, decomposable reads the module
   boundaries — stratified the strata and their readings — and routing-coherent
   reads the health observations the design's routes cite by id. So it is printed the way the baseline round prints it, rather than
   summarised.

   It used to print :bounded-by and the load-bearing properties and nothing else,
   while the derivations below asked for module boundaries, extension points and
   health observations by name. A judge cannot tell `the baseline does not say`
   from `I was not shown it`, and the only recommendation that fits the first is
   :resurvey — so every round recommended :resurvey, and one of them reported a
   module missing that the baseline had named all along.

   Of the baseline's CLAIMS it shows only two kinds. `premises` — the claims the design rests on
   (`model/premises`) — each to be checked against the code and ruled, which is the whole of the
   survey's verification now: nothing checks a survey before its design is judged, so a claim the
   design rests on is checked here or nowhere. `broken` — the claims the design says it breaks —
   as context for the relation, never to be checked. No other claim is shown: one the design neither
   rests on nor breaks is no premise of this decision, and printing it asks the judge to read the
   whole survey for a design that touches a corner of it."
  [baseline premises broken]
  (when baseline
    (str "\nTHE AREA AS BASELINED, before this was designed. Three of the four\n"
         "derivations are made against THIS. Where the baseline states something,\n"
         "derive against what it states — a baseline that is wrong about the area is\n"
         "a finding, but a baseline you did not read is not one. Nobody has checked\n"
         "this survey against the code before you: its claims this design rests on are\n"
         "listed under THE PREMISES, and you check them.\n\n"
         "AREA: " (:area baseline) "\n"
         "BOUNDED BY: " (:bounded-by baseline) "\n"
         (when-let [s (:shape baseline)] (str "SHAPE: " s "\n"))
         (module-block (:modules baseline))
         ;; A composition the survey's era reads as a claim (`model/claims`, under the id
         ;; `composition`) is shown as every claim is, below, and only if selected there.
         (when-let [c (when-not (some #(= "composition" (:id %)) (model/claims baseline))
                        (:composition baseline))]
           (str "\nCOMPOSITION — how those are claimed to produce the behaviour:\n" c "\n"))
         (when-let [e (seq (:extension-points baseline))]
           (str "\nEXTENSION POINTS — where the design already admits extension. A\n"
                "change landing on one of these EXTENDS the design; one that needs a\n"
                "point not listed here is asking for the design to be revisited. This\n"
                "is the yardstick for the declared relation:\n"
                (bullets (map #(str (:at %) " — " (:how %)) e)) "\n"))
         ;; The claims are read through `model/claims` whichever era wrote the survey, so they are
         ;; the very claims `model/premises` derived the premises from — an older survey's
         ;; composition included, which is a claim there under the id `composition`.
         (let [premise? (set premises)
               broken?  (set broken)
               claims   (model/claims baseline)]
           (str (when (contains? baseline :model)
                  (model-block {:elements (get-in baseline [:model :elements])} nil))
                (premises-block (filterv #(premise? (:id %)) claims))
                (broken-block (filterv #(and (broken? (:id %)) (not (premise? (:id %)))) claims))))
         (when-let [h (seq (:health baseline))]
           (str "\nHEALTH OBSERVED — the design's routes cite these BY ID, and\n"
                "routing-coherent is derived against them. :design means a weak design\n"
                "cleanly executed; :implementation means a strong design shakily\n"
                "executed. An observation marked invisibly-incomplete cannot leave the\n"
                "branch that touches it:\n"
                (str/join
                 "\n"
                 (map (fn [{:keys [id observation axis evidence invisibly-incomplete?] :as h}]
                        (str "- " id
                             (when axis (str " [" (name axis) "]"))
                             (when invisibly-incomplete? " [invisibly incomplete]")
                             (about-strata h) "\n"
                             "    " observation
                             (when (seq evidence)
                               (str "\n    read from: " (str/join ", " evidence)))))
                      h))
                "\n"))
         (when-let [u (seq (:unknowns baseline))]
           (str "\nDECLARED NOT DETERMINED by the baseline. Already honest — not a\n"
                "finding, and not on its own grounds to call the premise wrong:\n"
                (bullets u) "\n")))))

(defn- qualifiers
  "The fields that make a declared relation checkable, under the relation that
   names it.

   A relation is a one-word claim and the fields beside it are the whole of its
   substance: a :revisit says WHICH load-bearing properties it breaks, an
   :extends says WHERE it lands, and both carry the note that argues for it. The
   prompt rendered the keyword alone — so `relation-honest`, the check that is
   entirely about these two declarations, derived over a word.

   Watched: a design declared :revisit and named the two properties it breaks,
   in the field the closed schema requires them in — it could not have been
   appended without them. The round reported it as failing to name them, three
   times, and sent the amender to write the same two strings into the field they
   already occupied. Four rounds, partly spent on an artifact of this function
   not existing.

   Third time today this shape has cost a round: health observations were shown
   by their axis rather than their id, :shape and :composition carried no id at
   all, and now this. A pass asked to derive something over a prompt that does
   not show it reports the record as missing what the record contains."
  [m]
  (apply str
         (concat
          (when-let [b (seq (:breaks m))]
            [(str "\n    breaks: " (str/join "; " b))])
          (when-let [a (:at m)] [(str "\n    at: " a)])
          (when-let [p (seq (:principles m))]
            [(str "\n    principles: " (str/join "; " p))])
          (when-let [n (:note m)] [(str "\n    because: " n)]))))

(defn- relation-subjects
  "Every id relation-honest is ruled on, as `[kind id]` with kind `:claim`, `:module` or
   `:stratum`, in that order: the baseline's claims (load-bearing properties, in either shape), its
   modules and its strata. Each once; empty for no baseline.

   An enumeration and not a description, because a judge asked to sweep `each claim and each module`
   sweeps what it happens to read: one design's :breaks grew six, eight, twelve over three rounds,
   each round finding ids the last had not, and strata were never named to it at all."
  [baseline]
  (let [m      (:model baseline)
        of     (fn [sort] (keep #(when (= sort (:sort %)) (:id %)) (:elements m)))
        tagged (concat (map #(vector :claim %) (keep :id (concat (:claims m) (:load-bearing baseline))))
                       (map #(vector :module %) (concat (of :module) (keep :id (:modules baseline))))
                       (map #(vector :stratum %) (concat (of :stratum) (:strata baseline))))]
    (first (reduce (fn [[acc seen] [k id]]
                     (let [id (str id)]
                       (if (or (str/blank? id) (seen id))
                         [acc seen]
                         [(conj acc [k id]) (conj seen id)])))
                   [[] #{}]
                   tagged))))

(defn- relation-yardstick
  "The ids `design` is ruled on per id: `baseline`'s (`relation-subjects`), when the design declares
   a relation to it. A design from before the baseline event declares none and has no :breaks to hold
   to them, so it gets none.

   Of the survey's CLAIMS, only those the design rests on (`model/premises`) and those it declares
   broken, whatever era wrote the design: the judge is shown no other survey claim (`baseline-block`),
   and a claim about nothing the design names or cites is not one it can be asked to rule on. Every
   module and stratum is ruled on as before."
  [design baseline]
  (if (get-in design [:baseline :relation])
    (let [keep? (into (set (model/premises baseline design)) (report/broken-ids design))]
      (filterv (fn [[k id]] (or (not= :claim k) (keep? id))) (relation-subjects baseline)))
    []))

(defn- relation-ids-lines
  "`subjects` (`relation-subjects`) as a judge or an amender reads them: one line per kind, each
   prefixed by `indent`. `rulings`, by id, is printed beside each id when given."
  [subjects indent rulings]
  (str/join
   (for [[k label] [[:claim "claims"] [:module "modules"] [:stratum "strata"]]
         :let [ids (keep (fn [[kind id]] (when (= k kind) id)) subjects)]
         :when (seq ids)]
     (str indent label ":\n"
          (str/join (for [id ids
                          :let [{:keys [ruling reason]} (get rulings id)]]
                      (str indent "  [" id "]"
                           (when ruling (str " " (name ruling) (when-not (str/blank? reason) (str " — " reason))))
                           "\n")))))))

(defn- levels-block
  "What each named stratum's own judge concluded, for the deciding judge: the level's declared
   vocabulary beside its verdict, or the outcome that stood in for one. Evidence, never the decision."
  [levels]
  (when (seq levels)
    (str "WHAT EACH LEVEL SAID — before you, each declared stratum above was read by a judge given\n"
         "only that level: its vocabulary, its modules, its neighbours, and what this design asks of\n"
         "it. Weigh these under the stratified check; they are evidence, not verdicts you inherit, and\n"
         "a level judge that failed tells you nothing about its level:\n"
         (bullets (for [{:keys [stratum vocabulary reading]} levels]
                    (str stratum " — provides: " (str/replace (str vocabulary) #"\s+" " ")
                         (if (:verdict reading)
                           (str "\n    its judge: " (name (:verdict reading)) " — " (:reason reading))
                           (str "\n    its judge did not answer (" (name (:outcome reading)) ")")))))
         "\n")))

(defn- clause-delta
  "What one claim's text and :about lost and gained between `was` and `is` — {:granted :now}, each
   only the clauses, or :about ids, the other side lacks — and :whole, `was`'s statement entire. A
   clause both sides carry is in no delta: it reads as it did when granted. :whole is there because
   the clause that bounds a claim's scope is often the one a repair has not changed yet, and a
   judge shown only the changed ones weighs the repair against a grant with its scope cut out."
  [was is]
  (let [only (fn [a b] (let [b (set b)] (vec (remove b a))))
        [wc ic] [(clauses (:statement was)) (clauses (:statement is))]
        [wa ia] [(:about was) (:about is)]]
    (cond-> {:granted (only wc ic) :now (only ic wc) :whole (str (:statement was))}
      (not= (set wa) (set ia)) (assoc :about {:granted (only wa ia) :now (only ia wa)}))))

(defn- claim-delta
  "Which claims `design` adds, changes and drops against `granted`, by id, with :clauses holding
   `clause-delta` per changed id — nil when either lists invariants with no ids, which leave
   nothing to compare by."
  [granted design]
  (let [by-id   (fn [d] (into {} (map (juxt :id #(select-keys % [:statement :about])))
                              (get-in d [:model :claims])))
        was     (by-id granted)
        is      (by-id design)
        changed (vec (sort (filter #(and (was %) (not= (was %) (is %))) (keys is))))]
    (when (and (seq was) (seq is))
      (cond-> {:added   (vec (sort (remove was (keys is))))
               :changed changed
               :dropped (vec (sort (remove is (keys was))))}
        (seq changed) (assoc :clauses (into (sorted-map)
                                            (map (fn [id] [id (clause-delta (was id) (is id))]))
                                            changed))))))

(def ^:private grant-fields
  "The whole-record fields of a design a grant decided along with its claims: what was built and
   how, what was turned down, what was left open, at what cost. A grant of a design whose :shape
   or :rejected has moved since is a grant of something else, though no claim changed."
  [:shape :standing :rejected :open :effort :seams :strata :routes :phases :holds])

(defn- grant-delta
  "What `design` changes against `granted`, the design a person granted: `claim-delta`'s :added
   :changed :dropped :clauses (absent when either lists claims with no ids), plus :fields, the
   `grant-fields` whose value differs, and :relation {:granted :now}, the baseline citation's
   :relation :breaks :at on each side, when those differ. A move of the declared relation — an
   :extends become a :revisit breaking more — is the move a person was asked to grant. nil when
   there is nothing to compare by and nothing moved."
  [granted design]
  (let [relation #(select-keys (:baseline %) [:relation :breaks :at])
        fields   (filterv #(not= (get granted %) (get design %)) grant-fields)]
    (not-empty
     (cond-> (or (claim-delta granted design) {})
       (seq fields)                                     (assoc :fields fields)
       (not= (relation granted) (relation design))      (assoc :relation {:granted (relation granted)
                                                                          :now     (relation design)})))))

(def ^:private subject-fields
  "The record fields `subject-delta` reads as subjects rather than as :also-changed — what
   `settled/subjects` reads, and the baseline citation. :model counts only for its claims and
   elements; the rest of it is compared like any other field."
  #{:load-bearing :modules :health :shape :composition :baseline})

(def ^:private unauthored-fields
  "Record fields every amendment changes whatever it repaired: the ledger's stamps and the
   :supersedes the loop writes. In :also-changed they would name every amendment alike."
  #{:seq :at :supersedes})

(defn- field-changes
  "Per field, `{:was :now}` where subject content `was` and `is` differ: field by field when each
   side is one map, else the whole content under :value — a :shape is a string, and an id a claim
   and an element share is two things at once."
  [was is]
  (if (and (= 1 (count was) (count is)) (map? (first was)) (map? (first is)))
    (let [[a b] [(first was) (first is)]]
      (into (sorted-map)
            (keep (fn [k] (when (not= (get a k) (get b k)) [k {:was (get a k) :now (get b k)}])))
            (distinct (concat (keys a) (keys b)))))
    {:value {:was (if (= 1 (count was)) (first was) was)
             :now (if (= 1 (count is)) (first is) is)}}))

(defn- subject-delta
  "Which subjects (`settled/subjects`) an amendment `record` adds, changes and drops against `prev`,
   the record it repairs, by id, and what else it rewrote — only the non-empty keys, and nil when it
   moves nothing. A subject whose text an amendment left alone is still settled next round; :added
   :changed and :dropped are the ones the next judge is asked about again.

   A design's :baseline citation — its relation and :breaks — counts as one more subject, keyed
   \"baseline\", because extending :breaks is how an amendment repairs relation-honest and a delta
   without it reports that repair as no change. It is here and not in `settled/subjects`, which
   decides what a judge owes a ruling on: the citation is judged by relation-honest, never by id.

   :fields is each changed subject's `field-changes` — the clause an amendment dropped from an
   :interface is otherwise found by diffing two answer files. :also-changed is every other
   record-level field whose value moved (:phases, :rejected, :seams, :routes, :open, :summary, the
   rest of :model), sorted: an amendment whose substance is there moves no subject, and a delta
   without it reports that repair as no change. Neither is a subject — no judge owes them a ruling.

   :open is each :open note the amendment added, rewrote or dropped, `{open-<n> {:was :now}}`
   under the id its clauses are ruled by (`clauses-owed`), a side nil where it has no note: a note
   can state a fact about the code, and its text is what says whether one was written."
  [prev record]
  (let [with-citation #(cond-> (settled/subjects %)
                         (some? (:baseline %)) (update "baseline" (fnil conj []) (:baseline %)))
        was     (with-citation prev)
        is      (with-citation record)
        changed (vec (sort (filter #(and (was %) (not= (was %) (is %))) (keys is))))
        rest-of (fn [r] (let [m (not-empty (dissoc (:model r) :claims :elements))]
                          (cond-> (apply dissoc r :model :open (concat subject-fields unauthored-fields))
                            m (assoc :model m))))
        [rp rr] [(rest-of prev) (rest-of record)]
        also    (vec (sort (filter #(not= (get rp %) (get rr %))
                                   (distinct (concat (keys rp) (keys rr))))))
        [ow on] [(vec (:open prev)) (vec (:open record))]
        open    (into (sorted-map)
                      (keep (fn [i] (let [[a b] [(get ow i) (get on i)]]
                                      (when (not= a b) [(str "open-" (inc i)) {:was a :now b}]))))
                      (range (max (count ow) (count on))))]
    (not-empty
     (into {} (filter (comp seq val))
           {:added        (vec (sort (remove was (keys is))))
            :changed      changed
            :dropped      (vec (sort (remove is (keys was))))
            :fields       (into (sorted-map) (map (fn [id] [id (field-changes (was id) (is id))])) changed)
            :open         open
            :also-changed also}))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:sequential :any]] :any [:maybe :int]] [:maybe :map]]}
  appended-amendment-delta
  "The `subject-delta` of the amendment run `run-id`'s amender appended superseding the entry at
   `judged-seq` — the newest, when it appended more than one — against that entry; nil when it
   appended none, or the ledger cannot be read.

   For a run stopped in its amend phase, which may have appended before it was stopped: the
   phase's own account of the amendment is written only when it finishes. Read off the index's
   :amended-by stamp, so an amendment another run or a person wrote is never counted as this
   run's."
  [[project ws-id] run-id judged-seq]
  (when (and project ws-id judged-seq)
    (when-let [w (ws/read-ws project ws-id)]
      (let [prev (ws/entry-at-seq project ws-id judged-seq)]
        (some->> (:entries w)
                 (filter #(= (str run-id) (:amended-by %)))
                 (sort-by :seq >)
                 (keep #(ws/entry-at-seq project ws-id (:seq %)))
                 (filter #(= judged-seq (get-in % [:supersedes :seq])))
                 first
                 (subject-delta prev))))))

(defn ^{:malli/schema [:=> [:cat :keyword :string :int] [:set :string]]}
  amendment-changed
  "The ids of the subjects the record at `n` on `ws-id` rewrote against the entry it supersedes
   (`subject-delta`'s :changed) — none when it supersedes nothing or either cannot be read."
  [project ws-id n]
  (or (try (let [is  (ws/entry-at-seq project ws-id n)
                 was (some->> (get-in is [:supersedes :seq]) (ws/entry-at-seq project ws-id))]
             (when (and (map? is) (map? was))
               (set (:changed (subject-delta was is)))))
           (catch Exception _ nil))
      #{}))

(declare lineage-of loop-why-prefix hot-areas lineage-entries)

(defn- in-span
  "`entries` the current generation's span (`generation/current-span`) holds — every intent,
   baseline and baseline review among them, which belong to none. A ledger that cannot be read
   holds no generation to cut by, so `entries` are kept whole. Every reader here that must not
   see an earlier generation's designs or decisions cuts through this."
  [project ws-id entries]
  (if-let [span (try (some-> (ws/read-ws project ws-id) :entries generation/current-span)
                     (catch Exception _ nil))]
    (let [seqs (into #{} (map :seq) span)]
      (filterv #(contains? seqs (:seq %)) entries))
    (vec entries)))

(defn- in-current-generation
  "`entry` when the current generation's span holds it (`in-span`), else nil. nil `entry` is nil."
  [project ws-id entry]
  (when entry (first (in-span project ws-id [entry]))))

(defn- commitment
  "What claim `c` commits to: its statement and what would falsify it. Its :read-at and the rest
   say where the code shows it, which a judge re-reads, so a guard holding a person's claim or the
   person's question compares this and nothing else."
  [c]
  (select-keys c [:statement :falsified-by]))

(defn- written-by-person?
  "Whether the design `d` was written by somebody other than a review loop's amender — a person, or
   a session acting for one. `amended` is `ws/amended-seqs` of its ledger.

   The :why test is what still recognises an amender's record appended before the index stamp
   existed: the loop writes the :why on every record it leaves the amender to cite, and tells the
   amender to omit its own."
  [amended d]
  (and (not (amended (:seq d)))
       (not (some-> (get-in d [:supersedes :why]) (str/starts-with? loop-why-prefix)))))

(defn- grant-answered
  "What the grant of design `g` answered, as [{:seq :asks}] oldest first, one per distinct question:
   the asks of the `decisions` that put a question about `g` before it was granted. Granted by
   `approval`, that is every decision on `g` written before the approval; carried — a design a
   person wrote with its :supersedes :granted, and no approval — every decision on the design it
   replaced, written before it. A grant given with no note names nothing else it answered, and a
   judge shown only the grant re-poses the question it settled."
  [g approval decisions]
  (let [on    (if approval (:seq g) (get-in g [:supersedes :seq]))
        until (long (or (:seq approval) (:seq g) 0))]
    (reduce (fn [acc d]
              (if (and on (= on (:design-seq d))
                       (not (str/blank? (:asks d)))
                       (< (long (or (:seq d) 0)) until)
                       (not-any? #(= (:asks d) (:asks %)) acc))
                (conj acc (select-keys d [:seq :asks]))
                acc))
            []
            decisions)))

(declare run-gate-pick? clause-ref named-clauses)

(defn- chain-head
  "The entry that names the question decision `d` asks: the first of the chain it re-poses."
  [d]
  (or (:reasks d) (:seq d)))

(defn- text-under
  "What `record` says under `id`, an id or clause key an ask is about: a subject, the subject a
   cross-ruled id (`clauses-owed`) belongs to, or the :open note or phase it numbers. The whole
   claim, for a clause key. nil when it says nothing there."
  [record id]
  (let [[id _]   (clause-ref id)
        subjects (settled/subjects record)
        nth-of   (fn [prefix coll]
                   (when-let [n (some-> (re-matches (re-pattern (str prefix "-(\\d+)")) id) second parse-long)]
                     (get (vec coll) (dec n))))]
    (or (subjects id)
        (when (str/starts-with? id settled/cross-mark)
          (subjects (subs id (count settled/cross-mark))))
        (nth-of "open" (:open record))
        (nth-of "phase" (:phases record)))))

(defn- ask-ids
  "The ids the ask `ask` is about: its :asks-about and its :for-person findings' claims."
  [ask]
  (distinct (concat (:asks-about ask)
                    (keep #(when (:for-person %) (some-> (:claim-id %) str)) (:findings ask)))))

(defn- asked-text-moved?
  "Whether `is` says something else than `was` under an id the ask `ask` is about (`ask-ids`). An
   ask that names none is moved by any other record."
  [ask was is]
  (let [ids (ask-ids ask)]
    (if (empty? ids)
      (not= (:seq was) (:seq is))
      (boolean (some #(not= (text-under was %) (text-under is %)) ids)))))

(defn- answers-ask?
  "Whether `r`, a person's reply (`answered`), answers `ask`. `entry` reads an entry by seq.

   A reply that names what it answers (:answers) answers exactly that, whichever entry of an ask's
   chain it names. One that names nothing is read by what it did: an intent answers; a blocker's
   answer does when its blocker was parked after the ask; and a design only when it changed
   something the ask is about, because a session writes one for its own repairs too.

   An ask whose questions carry ids (`questions-carried`) is answered by no reply's arrival: each of
   its questions leaves the chain only by a settlement naming the person's entry that answers it,
   or a stop ordering it (`answered-never-reposed`), so a reply that answers one of them — a note,
   a blocker answer, a design — leaves the rest standing. Only an ask written before ids is read
   whole by the reply."
  [entry {:keys [kind answers blocker-seq] :as r} ask]
  (boolean
   (and (empty? (:questions ask))
        (> (long (:seq r)) (long (or (:seq ask) 0)))
        (cond
          (seq answers)      (some #(= (chain-head ask) (some-> (entry (:seq %)) chain-head)) answers)
          (= :blocker kind)  (> (long (or blocker-seq 0)) (long (or (:seq ask) 0)))
          (= :design kind)   (let [d (entry (:seq r))]
                               (asked-text-moved? ask (entry (get-in d [:supersedes :seq])) d))
          :else              true))))

(defn- answer-words
  "What a person answered, off a :blocker-answered: its :summary, or each question of a blocker that
   asked several with its answer. nil when it says nothing."
  [blocker {:keys [summary answers]}]
  (let [asked (into {} (map (juxt :id :question)) (when (seq answers) (report/blocker-questions blocker)))
        words (if (seq answers)
                (str/join "\n    "
                          (for [{:keys [question-id label summary]} answers
                                :let [said (str/join " — " (remove str/blank? [label summary]))]
                                :when (not (str/blank? said))]
                            (str (get asked question-id question-id) " → " said)))
                (str summary))]
    (when-not (str/blank? words) words)))

(declare names-id?)

(defn- grant-holds
  "What the grants `grants` (nearest first) hold against an amender: {claim id → the clauses of its
   statement it is held at}. A design a person approved holds each claim its approval's note does
   not name, at the text approved — a claim the note names is one it ordered changed. A design a
   person wrote holds only what it decided: the clauses it added or changed against the design it
   supersedes (`superseded`) — every clause of a claim it added, and of a claim it changed the
   clauses the superseded text did not hold. Recording an answer there holds nothing more: the
   rest of the claims its question was about, and the clauses it only carried, are held by
   whatever grant further up held them. Grants merge clause by clause: a nearer grant that holds
   some clauses of a claim leaves every other clause an older grant holds of it held.

   A clause is held only while the claim still states it: changed since by anyone, it is no longer
   the text a person decided, and the amender's to repair — the claim's other held clauses stay
   held (`grant-held`)."
  [grants approved note-of superseded]
  (reduce
   (fn [acc g]
     (let [note    (note-of g)
           claims  (model/claims g)
           decided (if (approved (:seq g))
                     (fn [{:keys [id statement]}]
                       (when-not (names-id? note id) (clauses statement)))
                     (let [was (into {} (map (juxt :id (comp clauses :statement)))
                                     (some-> (superseded g) model/claims))]
                       (fn [{:keys [id statement]}]
                         (let [had (set (get was id))]
                           (not-empty (filterv #(not (had %)) (clauses statement)))))))]
       (reduce (fn [acc {:keys [id] :as claim}]
                 (let [had (set (get acc id))
                       cs  (when id (filterv #(not (had %)) (decided claim)))]
                   (cond-> acc (seq cs) (update id (fnil into []) cs))))
               acc claims)))
   {}
   grants))

(defn- person-notes
  "Every :note on the ledger, as [{:seq :text}] oldest first: a note is written in a person's words —
   by them, or relayed verbatim by the session they answered — and is read as their reply like any
   other (`answered`). Notes are prose, so they are read as written rather than through the typed
   read contract, which drops them. Empty when the ledger cannot be read."
  [project ws-id]
  (try
    (let [w (ws/read-ws project ws-id)]
      (into [] (keep (fn [{n :seq kind :kind}]
                       (when (= :note kind)
                         (when-let [t (some-> (ws/entry-text w n) str str/trim not-empty)]
                           {:seq n :text t}))))
            (sort-by :seq (:entries w))))
    (catch Exception _ [])))

(def ^:private question-words
  "The parts a question is asked in, beside its :id and :claim: the words a judge posed it in
   (`posed-question`) — :text, :context, :options — and :posed, whether a judge posed them under
   that rule. What a reconciling read keeps and a stop asks, carried whole and never rewritten."
  [:text :context :options :posed])

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :map [:? [:maybe :string]]] :map]}
  answered
  "What a person has already answered about `design`, read off the ledger for its judge's `asks`:

     :grant  the nearest design in its :supersedes chain a person granted, itself included —
             {:seq :self? :note :delta :carried? :answered :earlier} — or absent when nobody has
             granted any of them. A :design-approved grants the design it names; a design a person
             wrote grants itself with its :supersedes :granted, and is then :carried? — unless the
             note is word for word an older grant's on the chain with an :ask on the chain written
             between them, a grant copied past the question it would settle. :delta is
             `grant-delta` against the granted design. :answered is what the grant answered, as
             [{:seq :asks}] (`grant-answered`). :earlier is every grant further up the chain,
             nearest first, as {:seq :note :carried? :answered}: a newer grant is often narrower,
             and does not withdraw the scope an older one decided. :since is every reply a person
             wrote after the grant, as [{:seq :kind :why}] like :answered-since's :by — what an
             added claim is checked against, rather than the record's word that a person asked
     :asked  {:seq :of :asks :questions :moved?}, the newest decision on this workstream — at :seq,
             of the design at :of — when it asked and neither a grant nor a reply that answers it
             (`answers-ask?`) has been written since; a question put to a person and not yet
             answered. :questions is its open questions by id (`questions-carried`), absent on an
             ask appended before asks carried ids. :moved? when `design` changed what it is about
             (`asked-text-moved?`)
     :answered-since  [{:seq :kind :why :to}], the newest replies a person wrote — a design in the
             chain they wrote, or the intent the design cites, each by its :supersedes :why, or
             their answer to a blocker parked after a decision on the chain (:kind :blocker, :why
             the answer's words): every one since the newest ask before the last of them, and with
             no ask before them their blocker answers. :to is what each answered, as
             [{:seq :asks}] — the asks it cites (:supersedes :answers), or its blocker's question
             — absent on a record citing none, which is never paired with an ask by position
     :rewritten  {:seq :why :supersedes :approved?}, the nearest design in the chain a person
             wrote, by its :supersedes :why, when that is not already a reply above — and whether
             the design it replaced was approved
     :asked-for  the :findings entries a person filed after the design they last granted (after
             the chain's root, when nothing was granted), oldest first — {:seq :round :note :items}
     :authored   the ids of the claims of `design` a person wrote: each whose `commitment` equals
             that of the same id in a design of its chain a person wrote. Read per claim, so a
             claim an amender's record carries as the person wrote it — a put-back among them —
             is still theirs
     :asked-of  per claim `design` carries, each earlier :ask decision in its lineage that filed a
             finding under it, oldest first — {id [{:seq :asks :questions :granted {:seq :note}
             :answered {:seq :why}}]}, :granted the first approval written after that ask and
             :answered, when there is none, the first reply that answers it
     :grant-holds  `grant-holds` of the grants on the chain: {claim id → clauses}, what an
             amendment may not change without a person (`grant-held`, `grant-covered`)
     :words  the person's entries, the one definition `person-entries` and `person-words` read:
             every design on the chain a person wrote (by its authorship alone), every approval at
             its own entry, the intent the design cites (its goal and done-when, and as :rewrote
             what a rewrite of it said), the findings they filed (:asked-for), and every
             note and every answer to a blocker a person wrote in this generation, as
             [{:seq :kind :why}] oldest first, whenever written — before the chain's first
             question as much as after it: a person's entry answers a question whether written
             before or after it was posed. Those already shown above as a reply are among them.
             A design a person wrote is shown by its :why or :summary and the clauses it added or
             changed against the design it supersedes, each under its claim id
     :pending-settlements  the settlements the newest decision on the chain holds from a judge that
             name no design entry carrying the answer's change (`unapplied-settlements`), as
             [{:id :settled-by :by … question-words}], the question whole — :text, :context,
             :options, :posed — as the nearest decision posing that id posed it: questions the chain still holds until a reconciling read accounts for
             them, which the next decision carries (`questions-carried`)
     :design-entries  the seqs of `design` and every design up its chain — the entries a settlement's
             :applied-in may name (`applied-in-of`)

   The grant chain stops at the first record citing another intent or baseline than `design` does:
   a grant decided a change against one premise, and a change against the next is not the one it
   granted. A reply stands whatever is decided after it — an asking decision written after a reply
   does not unmake it.

   `run-id`, when given, is the run judging `design`: a decision it appended on a first reading
   (:read-once, :amendment-read-once) is the reading under test, not a question put to anyone, and
   is not read as one.

   Only what bears on the ask. The judge still derives every check over the whole record, and is
   told so beside this: a grant or a reply is evidence that a person decided, never that a claim
   holds."
  ([project ws-id design] (answered project ws-id design nil))
  ([project ws-id design run-id]
   (let [amended   (ws/amended-seqs project ws-id)
         person?   #(written-by-person? amended %)
         chain     (loop [d design, seen #{}, acc []]
                     (if (or (nil? d) (seen (:seq d)))
                       acc
                       (recur (some->> (get-in d [:supersedes :seq]) (ws/entry-at-seq project ws-id))
                              (conj seen (:seq d)) (conj acc d))))
         premise   (juxt #(get-in % [:intent :seq]) #(get-in % [:baseline :seq]))
         ;; The grants, and what each answered, are the one reading that follows the chain into
         ;; an earlier generation. Every question, reply and filing put to the judge as still open
         ;; is this generation's: an earlier one's crosses only as a grant answered it.
         this-gen  (partial in-span project ws-id)
         every-approval (ws/entries-of project ws-id :design-approved)
         approvals (this-gen every-approval)
         approved  (into {} (map (juxt #(get-in % [:design :seq]) identity)) every-approval)
         note-of   #(if-let [a (approved (:seq %))]
                      (:note a)
                      (get-in % [:supersedes :granted]))
         own-read? #(and run-id (= run-id (:run-id %))
                         (or (seq (:read-once %)) (:amendment-read-once %)))
         every-decision (into [] (remove own-read?) (ws/entries-of project ws-id :design-decision))
         on-chain  (into #{} (keep :seq) chain)
         granting  (filterv #(or (approved (:seq %))
                                 (and (person? %) (get-in % [:supersedes :granted])))
                            (take-while #(= (premise design) (premise %)) chain))
         ;; A carried note word for word an older grant's, with a question put on the chain between
         ;; the two, is that grant copied forward: it was given before the question it would settle.
         given-at  #(long (or (:seq (approved (:seq %))) (:seq %) 0))
         copied?   (fn [g]
                     (and (not (approved (:seq g)))
                          (some (fn [older]
                                  (and (< (given-at older) (given-at g))
                                       (= (str/trim (str (note-of older))) (str/trim (str (note-of g))))
                                       (some #(and (= :ask (:recommend %)) (on-chain (:design-seq %))
                                                   (< (given-at older) (long (or (:seq %) 0)) (given-at g)))
                                             every-decision)))
                                granting)))
         grants    (filterv (complement copied?) granting)
         granted   (first grants)
         note      (note-of granted)
         decisions (this-gen every-decision)
         asks?     #(and (not (str/blank? (:asks %))) (not (:asks-settled %)))
         answers   (fn [g] (grant-answered g (approved (:seq g)) every-decision))
         holds     (grant-holds grants approved note-of
                                #(some->> (get-in % [:supersedes :seq]) (ws/entry-at-seq project ws-id)))
         earlier   (mapv #(cond-> {:seq (:seq %)}
                            (note-of %) (assoc :note (note-of %))
                            (not (approved (:seq %))) (assoc :carried? true)
                            (seq (answers %)) (assoc :answered (answers %)))
                         (rest grants))
         ;; The intent is no amender's to write: a review loop amends baselines and designs.
         intent    (some->> (get-in design [:intent :seq]) (ws/entry-at-seq project ws-id))
         entry     (memoize (fn [n] (when n (ws/entry-at-seq project ws-id n))))
         reply     (fn [kind r]
                     (cond-> {:seq (:seq r) :kind kind :why (get-in r [:supersedes :why])}
                       (seq (get-in r [:supersedes :answers]))
                       (assoc :answers (get-in r [:supersedes :answers]))))
         ;; A run's own blocker names the ask it parks, and a review's is about the findings it
         ;; parks; any other is about what was asked before it was parked.
         from-blocker (fn [{n :blocker-seq :as a}]
                        (let [b (entry n)
                              ask-seq (or (get-in b [:design-ask :decision-seq])
                                          (get-in b [:standing-ask :decision-seq]))]
                          (cond-> {:seq (:seq a) :kind :blocker :why (answer-words b a) :blocker-seq n}
                            ask-seq         (assoc :answers [{:seq ask-seq}])
                            (seq (:parks b)) (assoc :answers [{:seq n}]))))
         written   (this-gen (filterv #(and (:seq %) (person? %) (get-in % [:supersedes :why])) chain))
         ;; A question a round stops on reaches the person as a blocker the driver parks over the
         ;; decision, and their answer to it is a reply like a record they rewrite. Only a blocker
         ;; parked after a decision on this chain was one of its questions; one nido answered
         ;; itself (:by :nido), recorded for an act of the person's (:act), or a pick about the run
         ;; that asked (`run-gate-pick?`) is no reply.
         asked-at  (some #(when (on-chain (:design-seq %)) (:seq %)) every-decision)
         answered-blockers (when asked-at
                             (filterv #(and (> (long (or (:blocker-seq %) 0)) (long asked-at))
                                            (not= :nido (:by %))
                                            (not (:act %))
                                            (answer-words (entry (:blocker-seq %)) %)
                                            (not (run-gate-pick? project ws-id %)))
                                      (this-gen (ws/entries-of project ws-id :blocker-answered))))
         ;; A note a person wrote after the chain's first question is a reply in their words.
         notes     (when asked-at
                     (into [] (comp (filter #(> (long (:seq %)) (long asked-at)))
                                    (map (fn [{n :seq t :text}] {:seq n :kind :note :why t})))
                           (this-gen (person-notes project ws-id))))
         replies   (sort-by :seq (cond-> (-> (mapv #(reply :design %) written)
                                             (into (map from-blocker) answered-blockers)
                                             (into notes))
                                   (and (:seq intent) (get-in intent [:supersedes :why]))
                                   (conj (reply :intent intent))))
         after     (fn [n] (filterv #(> (long (:seq %)) (long (or n 0))) replies))
         said      #(select-keys % [:seq :kind :why])
         ;; A cited entry that asked nothing pairs the reply with no question: its own words say
         ;; what it answers.
         to        (fn [{:keys [kind answers blocker-seq]}]
                     (into [] (keep (fn [n]
                                      (let [e (entry n)
                                            q (if (= :blocker (:format e))
                                                (str/join "\n" (report/asked-questions e))
                                                (:asks e))]
                                        (when-not (str/blank? (str q)) {:seq n :asks q}))))
                           (or (seq (map :seq answers))
                               (when (= :blocker kind) [blocker-seq]))))
         answering #(some (fn [r] (when (answers-ask? entry r %) r)) replies)
         last-ask  (peek decisions)
         asking?   (and last-ask (asks? last-ask))
         replied   (when-let [r (peek (vec replies))]
                     (last (filter #(and (asks? %) (< (long (or (:seq %) 0)) (long (:seq r))))
                                   decisions)))
         since-ask (if replied (after (:seq replied)) (filterv #(= :blocker (:kind %)) replies))
         ;; An approval written after an ask answers it whole only as a reply does (`answers-ask?`):
         ;; an ask whose questions carry ids loses each only to a settlement naming the entry.
         grant-after (fn [ask] (when (empty? (:questions ask))
                                 (some #(when (> (long (or (:seq %) 0)) (long (or (:seq ask) 0))) %) approvals)))
         approved? (grant-after last-ask)
         rewrite   (first written)
         asked-for (let [from (long (or (:seq granted) (:seq (peek chain)) 0))]
                     (into [] (comp (filter #(> (long (or (:seq %) 0)) from))
                                    (map #(select-keys % [:seq :round :note :items])))
                           (this-gen (ws/entries-of project ws-id :findings))))
         ;; The person's entries — the one definition every reader of who said what draws on
         ;; (`person-entries`, `person-words`): each design on the chain a person wrote, by its
         ;; authorship alone; each approval, at the approval's own entry; each note; each answer to
         ;; a blocker that is their own word; the intent the design cites; and the findings they filed.
         ;; Whenever written: what a question is settled against, not what pairs a reply with the
         ;; ask it answers, so no :asked-at bound.
         words     (->> (concat
                         ;; A design they wrote says what it decided in the clauses it added or
                         ;; changed against the design it supersedes, as well as in its :why.
                         (for [d (this-gen (filterv #(and (:seq %) (person? %)) chain))
                               :let [was     (into {} (map (juxt :id (comp set clauses :statement)))
                                                   (some->> (get-in d [:supersedes :seq]) entry model/claims))
                                     decided (for [{:keys [id statement]} (model/claims d)
                                                   :let [cs (remove (get was id #{}) (clauses statement))]
                                                   :when (seq cs)]
                                               (str (or id "claim") ": " (str/join " " cs)))]]
                           {:seq (:seq d) :kind :design
                            :why (str/join "\n" (remove str/blank?
                                                        (cons (str (or (get-in d [:supersedes :why]) (:summary d) ""))
                                                              decided)))})
                         (for [a approvals :when (:seq a)]
                           {:seq (:seq a) :kind :approval
                            :why (str (or (:note a) (str "approved the design at entry " (get-in a [:design :seq]))))})
                         (map (fn [{n :seq t :text}] {:seq n :kind :note :why t})
                              (this-gen (person-notes project ws-id)))
                         (keep #(when-let [w (and (not= :nido (:by %))
                                                  (not (:act %))
                                                  (not (run-gate-pick? project ws-id %))
                                                  (answer-words (entry (:blocker-seq %)) %))]
                                  {:seq (:seq %) :kind :blocker :why w})
                               (this-gen (ws/entries-of project ws-id :blocker-answered)))
                         ;; The goal is theirs whether or not they rewrote it: a question whether
                         ;; the design or the goal gives way is set against it. :rewrote is what a
                         ;; rewrite said, the only part of it the judge, already shown the goal, is
                         ;; shown here.
                         (when (= :intent (:format intent))
                           (let [rewrote (get-in intent [:supersedes :why])]
                             [(cond-> {:seq (:seq intent) :kind :intent
                                       :why (str/join "\n" (remove str/blank?
                                                                   (concat [(str rewrote) (str (:goal intent))]
                                                                           (when-let [d (seq (:done-when intent))]
                                                                             (cons "Done when:" (map #(str "- " %) d))))))}
                                rewrote (assoc :rewrote rewrote))]))
                         (for [{n :seq :keys [note items]} asked-for]
                           {:seq n :kind :findings
                            :why (str/join "\n" (remove str/blank? (cons (str note) (map #(str (or (:summary %) %)) items))))}))
                        (reduce (fn [m e] (update m (:seq e) #(or % e))) (sorted-map))
                        vals)
         ;; A judge's settlement naming no design entry that carries its answer's change stays in
         ;; the chain until a reconciling read accounts for it (`one-reconciled-ask`): the newest
         ;; decision on the chain holds every such one still pending, each decision carrying its
         ;; predecessor's on (`questions-carried`), so the next decision is handed them here.
         pending   (let [on-ds  (filterv #(on-chain (:design-seq %)) decisions)
                         newest (peek on-ds)
                         posed  (fn [id] (some (fn [d] (some #(when (= id (:id %)) %) (:questions d)))
                                               (rseq on-ds)))]
                     (into [] (keep (fn [{:keys [id source applied-in settled-by by]}]
                                      (when (and (= :judge source) (not (on-chain applied-in)) (not (str/blank? (str id))))
                                        (cond-> (merge {:id id :settled-by settled-by}
                                                       (select-keys (posed id) question-words))
                                          (not (str/blank? (str by))) (assoc :by by)))))
                           (:settled-questions newest)))
         carried   (set (keys (settled/subjects design)))
         authored  (let [wrote (into #{} (comp (filter #(and (:seq %) (person? %)))
                                               (mapcat model/claims)
                                               (map (juxt :id commitment)))
                                     chain)]
                     (into (sorted-set) (comp (filter #(wrote [(:id %) (commitment %)])) (map :id))
                           (model/claims design)))
         asked-of  (reduce (fn [acc {n :seq :as d}]
                             (let [grant (grant-after d)
                                   reply (when-not grant (answering d))
                                   ask   (cond-> {:seq n :asks (str (:asks d))}
                                           (seq (:questions d)) (assoc :questions (:questions d))
                                           grant (assoc :granted (select-keys grant [:seq :note]))
                                           reply (assoc :answered (select-keys reply [:seq :why])))]
                               (reduce #(update %1 %2 (fnil conj []) ask) acc
                                       (into (sorted-set)
                                             (comp (keep #(not-empty (str (:claim-id %)))) (filter carried))
                                             (:findings d)))))
                           (sorted-map)
                           (filter #(and (= :ask (:recommend %)) (:seq %) (not (own-read? %)))
                                   (lineage-of project ws-id :design-decision :design-seq design)))]
     (cond-> {}
       (seq holds) (assoc :grant-holds holds)
       (seq words) (assoc :words (vec words))
       (seq authored) (assoc :authored authored)
       (seq asked-of) (assoc :asked-of asked-of)
       granted (assoc :grant (cond-> {:seq (:seq granted) :self? (= (:seq granted) (:seq design))}
                               note (assoc :note note)
                               (not (approved (:seq granted))) (assoc :carried? true)
                               (grant-delta granted design)
                               (assoc :delta (grant-delta granted design))
                               (seq (answers granted)) (assoc :answered (answers granted))
                               (seq (after (:seq granted))) (assoc :since (mapv said (after (:seq granted))))
                               (seq earlier) (assoc :earlier earlier)))
       (seq since-ask)
       (assoc :answered-since (mapv #(cond-> (said %) (seq (to %)) (assoc :to (to %))) since-ask))
       (and asking? (not approved?) (not (answering last-ask)))
       (assoc :asked (cond-> {:seq (:seq last-ask) :asks (:asks last-ask)}
                       (:design-seq last-ask)    (assoc :of (:design-seq last-ask))
                       (and (:seq design) (:design-seq last-ask)
                            (not= (:seq design) (:design-seq last-ask))
                            (asked-text-moved? last-ask (entry (:design-seq last-ask)) design))
                       (assoc :moved? true)
                       (seq (:questions last-ask)) (assoc :questions (:questions last-ask))))
       (and rewrite (not-any? #(= (:seq rewrite) (:seq %)) since-ask))
       (assoc :rewritten {:seq        (:seq rewrite)
                          :why        (get-in rewrite [:supersedes :why])
                          :supersedes (get-in rewrite [:supersedes :seq])
                          :approved?  (boolean (approved (get-in rewrite [:supersedes :seq])))})
       (seq asked-for) (assoc :asked-for asked-for)
       (seq pending) (assoc :pending-settlements pending)
       (seq on-chain) (assoc :design-entries on-chain)))))

(defn- person-entries
  "The seqs of the person's entries `answers` (`answered`) carries as :words — the one definition of
   what a settlement may name."
  [{:keys [words]}]
  (into #{} (keep :seq) words))

(defn- answered-questions
  "Each question of `answers` (`answered`) a person has granted or answered, as `{<entry>.<id>
   {:seq :id}}` — the name a judge asking it again gives it."
  [{:keys [asked-of]}]
  (into {} (for [a (mapcat val asked-of), :when (or (:granted a) (:answered a))
                 {:keys [id]} (:questions a)]
             [(str (:seq a) "." id) {:seq (:seq a) :id id
                                     :settled-by (:seq (or (:granted a) (:answered a)))}])))

(def ^:private why-vs-claims
  "The rule for a person's :supersedes :why that says more, or other, than the claims of the same
   record. Both are theirs, written together, so neither is the error the other proves: a judge that
   read the :why as authority filed a widening of a granted claim as a derivable repair."
  (str "Where a person's :why and the claim text of the record carrying it disagree — the\n"
       ":why says every response, a claim names two routes — neither is the error:\n"
       "the person wrote both. The disagreement goes to asks, never to amend, and no\n"
       "repair cites the :why as its authority over a claim.\n"))

(declare grant-held held-change-decls heavier)

(defn- held-changes-block
  "The grant-held clauses `design`'s amendment changed and declared (:held-changes), each with what
   the grant holds of its claim (`answers`' :grant-holds) and the claim now — for the judge to rule,
   one held_change_rulings entry each. Nil when it declares none."
  [design answers]
  (when-let [decls (seq (vals (into (sorted-map) (held-change-decls design))))]
    (let [now (into {} (map (juxt :id :statement)) (model/claims design))]
      (str "\nHELD CHANGES THIS AMENDMENT DECLARED — rule each one, by its clause, under\n"
           "held_change_rulings:\n"
           (str/join (for [{:keys [clause as answer]} decls
                           :let [id (first (clause-ref clause))]]
                       (str "  " clause " — declared " (name as) (when answer (str ", applying entry " answer))
                            (str/join (for [c (get-in answers [:grant-holds id])] (str "\n      granted: " c)))
                            "\n      now:     " (get now id "(dropped)") "\n")))
           "holds: the change keeps the meaning the person granted, or applies the answer it\n"
           "names as that answer orders — what they decided still stands. refuted: it does\n"
           "not, and the clause goes back as granted — the amender's to do, not a question.\n"
           "alters_grant: it changes what the person granted — their question, filed in asks\n"
           "and weighed (invalidating or detail) like any other finding for the person. A\n"
           "declaration you leave without a ruling is unruled, which stops a proceed.\n"))))

(defn- ^{:malli/schema [:=> [:cat [:maybe [:sequential :map]]] :string]}
  branch-lines
  "The branches `options` of a question shown to a judge, each whole — its label, its summary, its
   consequence and whether it is the recommended one — so a judge reading them reads every cost and
   the recommendation the question carries."
  [options]
  (str/join (for [{:keys [label summary consequence recommended?]} options]
              (str "      option" (when recommended? " (recommended)") ": " label " — " summary "\n"
                   (when-not (str/blank? (str consequence)) (str "        consequence: " consequence "\n"))))))

(defn- answered-block
  "Who reads `asks`, and what is already off the table for it: the design's :open notes, a grant a
   person gave, a reply they wrote into the record, what they asked for, a question already put to
   one, and the claims the amend guard holds — `granted`, held by a grant at their text, and the
   ones a person wrote (:authored). `judged` is the design's :seq — nil on a record not
   yet on the ledger, which no earlier ask can have been of."
  [judged open granted {:keys [grant asked answered-since rewritten asked-for asked-of authored words] :as answers}]
  (str
     (str "\nWHO READS asks: NOBODY, on a proceed. A proceed clears the design and the build\n"
          "starts; asks is recorded and no one is stopped to read it. A question the build\n"
          "must not start without — what the intent means, whether this scope is the one\n"
          "wanted, whether it is worth its cost — is recommend ask, never a proceed with the\n"
          "question in asks. An ask is the person's: it reaches them as a blocker when the\n"
          "run stops for them — at once when it is invalidating, otherwise once the run stops —\n"
          "and a later round reads their answer before anything is built.\n")
     ;; Write asks the way every question for a person is written: on an ask it leads their
     ;; needs-you card.
     (str "\nHOW TO WRITE asks, when a person reads it — it leads their needs-you card:\n"
          (ask/guidance :design-question) "\n")
     (when (seq open)
       (str "\nTHE RECORD'S OPEN NOTES — what its author states is decided, or left open on purpose:\n"
            (bullets open) "\n"
            "A note stating a decision is answered: asks does not pose it again. A finding\n"
            "that sets the intent against one is a question for a person — ask, not amend.\n"))
     (when grant
       (str "\nALREADY GRANTED. "
            (cond
              (:carried? grant)
              (str "A person wrote "
                   (if (:self? grant) "this design" (str "entry " (:seq grant) ", which this design replaces"))
                   ", carrying what they had already granted")
              (:self? grant) "A person approved this design"
              :else (str "A person approved entry " (:seq grant) ", which this design replaces"))
            (when (:note grant) (str " — \"" (:note grant) "\""))
            ".\nThe grant is not evidence for any structural check: derive every one over the\n"
            "whole record as if it were new. What it does answer is a finding whose substance\n"
            "is the decision it made — that a person has not chosen this scope, this cost or\n"
            "this move. It bears on asks, which poses only what the grant does not already cover"
            (if-let [{:keys [added changed dropped clauses fields relation]} (:delta grant)]
              (str " — what changed since it:"
                   (when (seq added) (str "\n  claims added: " (str/join ", " added)))
                   (when (seq changed) (str "\n  claims changed: " (str/join ", " changed)))
                   (str/join (for [[id {g :granted n :now about :about whole :whole}] clauses]
                               (str "\n    [" id "]"
                                    (when-not (str/blank? whole) (str "\n      as granted, whole — " whole))
                                    (str/join (for [c g] (str "\n      granted: " c)))
                                    (str/join (for [c n] (str "\n      now:     " c)))
                                    (when about
                                      (str "\n      about, granted: " (str/join ", " (:granted about))
                                           "\n      about, now:     " (str/join ", " (:now about)))))))
                   (when (seq dropped) (str "\n  claims dropped: " (str/join ", " dropped)))
                   (when (seq fields)
                     (str "\n  fields changed: " (str/join ", " (map name fields))))
                   (when relation
                     (let [line (fn [{r :relation b :breaks at :at}]
                                  (str (some-> r name) (when (seq b) (str ", breaking " (str/join "; " b)))
                                       (when at (str ", at " at))))]
                       (str "\n  relation to the baseline, granted: " (line (:granted relation))
                            "\n  relation to the baseline, now:     " (line (:now relation)))))
                   (when-not (or (seq added) (seq changed) (seq dropped) (seq fields) relation) " none")
                   "\n"
                   (when (seq clauses)
                     (str "A changed claim's clauses not listed under it as granted or now read as\n"
                          "they did when granted: asks does not reopen them, and calls no claim\n"
                          "\"revised\" without naming the clause that changed. Its whole granted text\n"
                          "is the scope the person granted: weigh every repair to it against that.\n"))
                   (when (or (seq added) (seq changed) (seq fields) relation)
                     (str "A question raised by an added or changed claim, a changed field or a moved\n"
                          "relation names it by what it commits to, never by its id, so the person can\n"
                          "tell the change raised it and their grant was complete when given. A change\n"
                          "the grant's note ordered is said to be that only by quoting the words of the\n"
                          "note that order it; a change the note does not name is posed, not attributed.\n"))
                   (when (or (seq added) (seq changed))
                     (str "A record's own word that a person asked for a claim is not a grant: the\n"
                          "record's author wrote it, not the person. Check an added or changed claim\n"
                          "against what a person wrote after the grant — the findings under WHAT A\n"
                          "PERSON HAS ASKED FOR SINCE, when listed, and "
                          (if-let [since (seq (:since grant))]
                            (str "these entries:\n"
                                 (str/join (for [{n :seq kind :kind why :why} since]
                                             (str "  entry " n " (" (name kind) "): " why "\n")))
                                 "An ask on a claim one of them decided quotes what the person wrote\n"
                                 "there and says why it does not cover the question (SHOWN WORDS).\n")
                            (str "no record or answer: a person\n"
                                 "wrote none after entry " (:seq grant) ".\n")))))
              ".\n")
            (when-let [answered (seq (:answered grant))]
              (str "The grant answered what was asked before it:\n"
                   (str/join (for [{n :seq q :asks} answered] (str "  entry " n ": " q "\n")))
                   "asks poses only what lies outside those answers.\n"))
            (when-let [earlier (seq (:earlier grant))]
              (str "Earlier grants up the same chain, nearest first. A newer grant is often\n"
                   "narrower and withdraws nothing an older one decided — a scope one of these\n"
                   "settled is still settled unless this record retracts it:\n"
                   (str/join (for [{n :seq :keys [note carried? answered]} earlier]
                               (str "  entry " n (when carried? " (written by a person, carrying a grant)")
                                    (when note (str " — \"" note "\"")) "\n"
                                    (str/join (for [{a :seq q :asks} answered]
                                                (str "    answering entry " a ": " q "\n"))))))))))
     (when (seq granted)
       (str "\nHELD BY A GRANT, at their text: " (str/join ", " (map #(str "[" % "]") granted)) ".\n"
            "An amender changes these only as a person's answer orders. Where an answer a\n"
            "person gave orders a change to one of them, the finding is the amender's,\n"
            "for_person false, citing that answer's entry: the person already decided it.\n"
            "Ask only where the change goes beyond what the answer ordered. A change that\n"
            "keeps the meaning the person granted is the amender's too: it declares the\n"
            "change, and the next judge rules the declaration. Only a change that alters\n"
            "what the person granted goes to the person, with your needs as the change\n"
            "proposed: say in needs what it would be.\n"))
     (when (seq authored)
       (str "\nWRITTEN BY A PERSON: " (str/join ", " (map #(str "[" % "]") authored)) ".\n"
            "Narrowing one — a clause, a disjunct or a quantifier lost, an exception or a\n"
            "scope condition added — or dropping it is their scope: for_person.\n"))
     (when answered-since
       (str "\nANSWERED SINCE. What a person has answered in their own words — a record they\n"
            "wrote, or their answer to a blocker — each with the question it answers, where it\n"
            "names one. One naming none answers what its own words say it does:\n"
            (str/join (for [{n :seq kind :kind why :why to :to} answered-since]
                        (str (str/join (for [{a :seq q :asks} to] (str "  asked at entry " a ": " q "\n")))
                             "  entry " n " (" (name kind) "): " why "\n")))
            "Do not pose again what one of these answers; asks poses only what they leave\n"
            "open. An ask that poses it anyway quotes the words of the answer it\n"
            "contradicts (SHOWN WORDS) — a decision written since does not unmake the\n"
            "answer.\n"
            "Scope a blocker answer drops or moves to a follow-up is decided, though the\n"
            "intent still states it: that gap breaks no check and is no question.\n"
            "The answer is evidence that a person decided, never that a claim holds. A record\n"
            "still inconsistent with it — a claim, an open note or a field written before it —\n"
            "is a defect the amender repairs by carrying the answer in: amend, not ask. A\n"
            "finding that a person has not chosen what the answer chose is answered.\n"
            "That is for text written BEFORE the answer. A design answer's own claims were\n"
            "written with it, and are not text the answer corrects.\n" why-vs-claims))
     ;; Each entry of the person's reaches the judge in its full words: one shown above in fewer
     ;; — a design they wrote, shown there by its :why alone, not the clauses it decided — is
     ;; listed here as well.
     (when-let [more (seq (let [shown (into (if rewritten {(:seq rewritten) (str (:why rewritten))} {})
                                            (map (juxt :seq (comp str :why))) answered-since)]
                            (remove #(= (shown (:seq %)) (str (:why %)))
                                    (keep #(if (= :intent (:kind %))
                                             (when-let [w (:rewrote %)] (assoc % :why w))
                                             %)
                                          words))))]
       (str "\nWHAT ELSE THE PERSON HAS SAID — the designs they wrote, their approvals, notes,\nblocker answers and filings, written before or\n"
            "after any question here:\n"
            (str/join (for [{n :seq kind :kind why :why} more] (str "  entry " n " (" (name kind) "): " why "\n")))
            "One that answers a question is that question's answer, whenever it was written:\n"
            "do not pose again what it answers, and name it where you settle the question.\n"))
     (when rewritten
       (str "\nWHY ITS AUTHOR LAST REWROTE THIS RECORD — entry " (:seq rewritten)
            ", replacing entry " (:supersedes rewritten)
            (when (:approved? rewritten) ", which a person approved") ":\n  "
            (:why rewritten) "\n"
            why-vs-claims
            "Every check is still derived over the whole record. This bears on asks: a\n"
            "question the reason already settles is not asked again"
            (if (:approved? rewritten)
              (str ", and with its predecessor\napproved, asks is about what changed since — not "
                   "the worth of the whole change.\n")
              ".\n")))
     (when (seq asked-for)
       (str "\nWHAT A PERSON HAS ASKED FOR SINCE — findings they filed on this workstream:\n"
            (str/join
             (for [{n :seq :keys [round note items]} asked-for]
               (str "  entry " n (when round (str " (round " round ")")) (when note (str ": " note)) "\n"
                    (str/join (for [{:keys [id summary]} items]
                                (str "    - [" id "] " summary "\n"))))))
            "It bears on asks alone and is evidence for no check: scope a person asked for is\n"
            "not a question to put back to them.\n"))
     (when asked
       (str "\nASKED BEFORE, AND NOT ANSWERED SINCE — at entry " (:seq asked)
            (when (:of asked) (str ", of entry " (:of asked))) ":\n  " (:asks asked) "\n"
            (when (and judged (:of asked) (not= judged (:of asked)))
              (str "The record has changed since: this round judges entry " judged ", not entry "
                   (:of asked) ".\nPose only what entry " judged " still leaves open — drop a "
                   "precondition it already\nmeets and any clause it retracted, and never carry "
                   "the question forward word\nfor word.\n"))
            (when-let [open (seq (:questions asked))]
              (str "STILL OPEN — its questions, each by id:\n"
                   (str/join (for [{:keys [id text context options]} open]
                               (str "  " id ": " text "\n"
                                    (when-not (str/blank? (str context)) (str "      context: " context "\n"))
                                    (branch-lines options))))
                   "Account for every one. Keep it — list it in questions under its id, in new\n"
                   "words where the record moved under it — or put it in settled_questions, naming\n"
                   "the person's entry shown here that answers it (entry, and their words), and,\n"
                   "where the design now carries the change applying that answer, the design entry\n"
                   "carrying it (applied_in). Only a person's entry settles one: a change to the\n"
                   "record that no answer of theirs ordered settles nothing — keep the question.\n"
                   "One you neither keep nor settle still reaches the person, in its old words.\n"
                   "A question none of these asks gets an empty id, unless it repeats an answered\n"
                   "one shown with an id of its own.\n"))
            "If what you find can only be repaired by answering this, recommend ask: an\n"
            "amender handed it answers it without the person, and the next round refutes\n"
            "the answer. A proceed clears the design and stops for nobody: if this question\n"
            "is still open, recommend ask.\n"))
     (when (seq asked-of)
       (str "\nCLAIMS A PERSON HAS ALREADY BEEN ASKED ABOUT, AND WHAT THEY GRANTED:\n"
            ;; One entry per ask, with every claim it was filed under: an ask filed under three
            ;; claims is one question, and copied out per claim it reads as three.
            (str/join
             (for [[{n :seq question :asks qs :questions granted :granted reply :answered} ids]
                   (sort-by (comp :seq key)
                            (reduce (fn [acc [id earlier]]
                                      (reduce #(update %1 %2 (fnil conj []) id) acc earlier))
                                    {} asked-of))]
               (str "  [" (str/join ", " ids) "] entry " n ": "
                    ;; By id in place of the prose that joins them, which says the same.
                    (if (and (seq qs) (or granted reply))
                      (str "\n" (str/join (for [{:keys [id text]} qs]
                                            (str "      " n "." id ": " text "\n"))))
                      (str question "\n"))
                    (cond
                      granted
                      (str "      granted at entry " (:seq granted)
                           (when (:note granted) (str " — \"" (:note granted) "\"")) "\n")
                      reply
                      (str "      answered at entry " (:seq reply) " — \"" (:why reply) "\"\n")
                      :else "      not answered since\n"))))
            "A question about one of these claims is not a new question, and asking for one\n"
            "more exception to it spends the person on the same decision again. If asks has to\n"
            "raise one, pose it at the CLASS level — what kind of case the claim admits or\n"
            "excludes, named so that one answer also covers the next instance — saying what\n"
            "was asked and answered above in its own words (SHOWN WORDS).\n"
            (when (seq (answered-questions answers))
              (str "A question of yours that asks again one answered above takes its id there\n"
                   "(<entry>.q<n>) as its id in questions, never in its words, which follow SHOWN\n"
                   "WORDS: the person is told it repeats what they answered.\n"))))))

(declare decision-asked)

(def ^:private goal-coverage-rule
  "The pass that holds each Done-when line to the clause meant to discharge it. A judge ruling claim
   by claim reads each clause against the code and never against the goal, so a clause saying the
   opposite of a Done-when line word for word was affirmed :owed by two judges — a sound commitment
   the code does not meet yet — and refuted by a third on unchanged text. Owed says the code will
   come to agree with the clause; it cannot also come to agree with a goal the clause denies.
   Coverage is held per ';'-separated part of a line, by clause key: a line named as discharged by
   a claim id was ticked off whole by a claim serving one of its parts.

   A part waiting on a person's answer is not held, or the ruling turns on the judge: on one record
   and tree, one judge held goal-served while listing the very scope questions its discharge waited
   on, and another broke it for the person. And an answer contradicting a line is a choice between
   two of the person's own entries, posed as such — re-asked as a fresh choice, it never names the
   intent, which no amender may write, as what has to move for the answer to stand. It is posed in
   what the two entries say, under the one rule for shown words (`report/shown-words-rule`), which
   the decision parse enforces (`report/posed-question-problems`)."
  (str "GOAL COVERAGE — before you rule on any claim, hold each Done-when line above\n"
       "to the record: for EACH ';'-separated part of the line, name the clause that\n"
       "discharges it by its clause key — <id>#<n>, as the clause rulings list it; a\n"
       "claim of one plain clause is <id>#1 — and rule whether that clause's TEXT\n"
       "agrees with that part. A claim id alone discharges no part. A clause whose\n"
       "text contradicts a Done-when line is false, never owed and never holds,\n"
       "whatever the code does: report it under goal-served, quoting both. A part no\n"
       "clause discharges leaves its line under-serving, a goal-served finding too.\n"
       "A part whose discharge waits on a question only a person can answer — one\n"
       "you list in questions, or one still open from an earlier ask — is NOT held:\n"
       "goal-served is broken, the finding for_person, and the recommendation ask.\n"
       "A person's answer that contradicts a Done-when line is not a fresh product\n"
       "choice to put back to them, and no amender may write the intent. Pose it as\n"
       "one question with two branches — relax that goal line, or reverse that answer —\n"
       "each saying what the line and the answer say (SHOWN WORDS).\n"))

(defn- fixed-block
  "What the generation's defining elements hide as the design that fixed them states it (`fixed`,
   `generation-fixed`'s), and what the judge does about one this design moves: nothing derives that
   by comparing text, so the judge reads both and rules — and a moved secret is a :recut, which no
   amendment within the generation repairs. Empty when nothing is fixed."
  [{n :seq :keys [elements]}]
  (when (seq elements)
    (str "\nFIXED IN THIS GENERATION — the elements marked as defining it, and what each hid\n"
         "in the design that fixed them (entry " n "):\n"
         (str/join (for [{:keys [id hides]} elements]
                     (str "- [" id "] hid: " (or hides "(nothing stated)") "\n")))
         "Within a generation these hold: an element may grow its interface by an operation or\n"
         "a data type, but what it HIDES may not move. Read each against what this design says it\n"
         "hides. Where one now hides a different secret, recommend recut, name it in\n"
         "secrets_moved with what moved, and file the finding — no amendment of this design\n"
         "repairs it; the generation has to be re-cut. Leave secrets_moved empty otherwise.\n")))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  design-prompt
  "The decision prompt. Derives what can be derived; hands the rest over.

   `:relation-prior` is `relation-prior`'s: the last decision's rulings, shown beside the ids to rule
   on with whether the record moved under each since. `:fixed` is `generation-fixed`'s: the
   generation's defining elements as the design that fixed them hid them (`fixed-block`)."
  [{:keys [design baseline stance intent disputes settled levels prior answers relation-prior stale
           executed hot fixed premises]}]
  (let [checked      (into #{} (map :id) (get-in (checks-of design (set (keys settled))) [:model :claims]))
        premises     (or premises (model/premises baseline design))
        broken       (report/broken-ids design)
        design       (judged-alone design)
        baseline     (judged-alone baseline)
        relation-ids (relation-yardstick design baseline)]
   (str
   "You are deciding whether a change should be EXECUTED, before any code is\n"
   "written. This is the last cheap moment to say it should not be.\n\n"
   "You do not make the decision. A human does. Your job is to derive\n"
   "everything derivable so that what reaches them is only the judgement that\n"
   "cannot be derived — is this worth doing, now, at this cost.\n\n"
   "Read the code where you need to.\n\n"
   (if intent
     (str "WHAT THE TASK IS FOR"
          (when-let [n (get-in design [:intent :seq])] (str " — entry " n))
          " — stated before this was designed:\n"
          (:goal intent) "\n"
          (when-let [d (seq (:done-when intent))]
            (str "Done when:\n" (bullets d) "\n" goal-coverage-rule))
          "\n")
     (str "NO STATED INTENT. This design cites none — it predates the intent\n"
          "record. You cannot derive goal-served against a goal nobody wrote\n"
          "down: report that check as UNDERIVABLE, say the record is missing,\n"
          "and do NOT infer the goal from the design. An inferred goal is the\n"
          "one the design serves, so the check could never fail.\n\n"))
   "THE DESIGN" (when (:seq design) (str " — entry " (:seq design))) ":\n"
   "Summary: " (:summary design) "\n"
   "Shape: " (:shape design) "\n"
   "Effort: " (name (:effort design)) "\n"
   ;; A design in the shared model commits to claims, each about the elements it names; the
   ;; shape it replaces lists bare invariants.
   ;; Settled claims follow the checks rather than standing among them, as a baseline
   ;; round shows its settled subjects: the four derivations are still made against the
   ;; whole design.
   (if (contains? design :model)
     (str "Claims — what this design commits to, by id:"
          (model-block (:model (checks-of design (set (keys settled)))) (:holds design))
          (fixed-block fixed)
          (settled-block settled design))
     (str "Invariants:\n" (invariant-lines (:invariants design)) "\n"))
   "Declared against the stance: " (name (get-in design [:standing :relation]))
   (qualifiers (:standing design)) "\n"
   ;; A design written before the baseline event existed carries no :baseline at
   ;; all, and it still qualifies for a round — its absent relation is not
   ;; :within. Saying so is the degrade this area takes everywhere else; calling
   ;; `name` on the nil would throw HERE, while building the prompt, which is
   ;; outside run-round!'s catch and so would take the whole task down.
   (if-let [r (get-in design [:baseline :relation])]
     (str "Declared against the baseline: " (name r)
          (qualifiers (:baseline design)) "\n")
     (str "Declared against the baseline: NOTHING. This design predates the\n"
          "baseline event, so it was judged against no baseline. Weigh its claims\n"
          "on their own merits; the absence is not itself a finding.\n"))
   (when-let [r (seq (:rejected design))]
     (str "\nALREADY REJECTED. A finding re-proposing one of these is ANSWERED,\n"
          "not evidence — unless you can show the stated reason no longer holds:\n"
          (bullets (map #(str (:alternative %) " — because " (:why-not %)) r)) "\n"))
   (if (strata-era? design)
     (str "\nSTRATA THIS CHANGE TOUCHES, floor first — the levels it is written in or\n"
          "adds to, each an element above. It states no cut: how the work is split\n"
          "into layers is drawn from these later, and is not yours to judge.\n"
          (if (seq (:strata design)) (bullets (:strata design)) "  none declared\n") "\n"
          (levels-block levels))
     (when-let [l (seq (:layers design))]
       (str "\nCLAIMED DECOMPOSITION, VERTICAL — one claim per layer, ordered by\n"
            "dependency; all of it lands in one go:\n"
            (bullets (map #(str (:claim %) " (" (name (:mode %)) ")") l)) "\n")))
   (when-let [ph (seq (:phases design))]
     (str "\nCLAIMED DECOMPOSITION, TEMPORAL — each of these is a separate landing\n"
          "the running system has to live in, so judge them as states rather than\n"
          "as steps:\n"
          (bullets (map #(str (:claim %)
                              " — habitable: " (:habitable %)
                              " — exit: " (get-in % [:exit :criterion])) ph))
          "\n"))
   (when-let [rt (seq (:routes design))]
     (str "\nHEALTH OBSERVATIONS ROUTED:\n"
          (bullets (map #(str (:health-id %) " → " (name (:to %))
                              (when (:ref %) (str " (" (:ref %) ")"))
                              (when (:why %) (str " — " (:why %)))) rt)) "\n"))
   ;; routing-coherent asks whether a spin-out names its follow-up, and a seam's closure is
   ;; often where that ref lives. A judge shown no seams rules the routing broken and asks a
   ;; person for a ref the record already holds.
   (when-let [ss (seq (:seams design))]
     (str "\nSEAMS — what this change leaves open on purpose, each with how a reader\n"
          "sees it and what closes it:\n"
          (bullets (map #(str (:what %) " — visible as: " (:visible-how %)
                              (when-let [c (report/seam-closure %)] (str "; " c)))
                        ss)) "\n"))
   (baseline-block baseline premises broken)
   (when stance (str "\nPROJECT STANCE — framing only:\n" stance "\n"))
   "\nDERIVE THESE. Each is decidable; none is a matter of taste:\n\n"
   "  relation-honest   — does it stand where it says it stands? A design\n"
   "                      declaring :within whose own shape needs a load-bearing\n"
   "                      property to move is not what it says it is. Read this\n"
   "                      against the baseline's MODULES: a change that moves a\n"
   "                      module boundary, or asks a module to stop hiding what\n"
   "                      it hides, is :revisit however small its diff — and\n"
   "                      the baseline line it moves (that module's interface\n"
   "                      or what it hides, or the property) is what the\n"
   "                      :revisit names under :breaks. Say which line.\n"
   (if (seq relation-ids)
     (str "                      Derive it PER BASELINE ID, never as one reading of\n"
          "                      the relation and its note. Rule on EVERY id below in\n"
          "                      relation_rulings: `breaks` when this design stops it\n"
          "                      being true, `stands` with why it is still true.\n"
          "                      Every id ruled breaks belongs under :breaks, whatever\n"
          "                      the relation is called, and an id under :breaks you\n"
          "                      rule stands is a :breaks claiming too much; either\n"
          "                      is relation-honest broken, and nido holds the check\n"
          "                      to your rulings. A note that itself says the design\n"
          "                      moves something the baseline records is that id\n"
          "                      broken, not a lenient reading to hold.\n"
          (relation-ids-lines relation-ids "                        " nil)
          (when (seq relation-prior)
            (str "                      THE LAST DECISION RULED THEM SO, each marked by whether\n"
                 "                      the record moved under it since — its baseline\n"
                 "                      statement, this design's text naming it, or :breaks\n"
                 "                      moving away from that ruling. Rule afresh; a ruling\n"
                 "                      that differs from the last says in `cause` what moved\n"
                 "                      and makes the last one wrong. On an UNMOVED id a\n"
                 "                      reversal with no cause is not taken: the last ruling\n"
                 "                      stands, and the reversal is reported as yours.\n"
                 (relation-ids-lines (filterv (comp relation-prior second) relation-ids)
                                     "                        "
                                     (update-vals relation-prior
                                                  (fn [{:keys [moved? reason] :as p}]
                                                    (assoc p :reason (str (if moved? "(moved since) " "(unmoved) ")
                                                                          reason))))))))
     (str "                      The baseline names no ids to rule on one by one, so\n"
          "                      relation_rulings stays empty; derive it from the\n"
          "                      relation and what the baseline states.\n"))
   "  goal-served       — does it serve the goal, and ONLY the goal? Under-\n"
   "                      serving is easy to see. OVER-serving is the common\n"
   "                      one: the goal plus a good deal more, every piece\n"
   "                      individually defensible. Check whether a strictly\n"
   "                      smaller design would do, including one already\n"
   "                      rejected for a reason that no longer holds.\n"
   ;; ALREADY REJECTED reads as a key for dismissing findings, so judges let a claim carrying
   ;; a rejected alternative's substance pass round after round.
   (when (seq (:rejected design))
     (str "                      Read every claim against ALREADY REJECTED as well:\n"
          "                      a claim that adopts an alternative the record\n"
          "                      rejected, under any wording, is goal-served broken\n"
          "                      — quote the claim and the alternative, for_person\n"
          "                      false, since the record already decided it.\n"))
   (if (strata-era? design) stratified-check decomposable-check)
   "  routing-coherent  — do the routed health observations keep this ONE story?\n"
   "                      Observations routed to fix-here that belong to a\n"
   "                      different story make this two changes.\n"
   data-shaped-check "\n"
   "Then recommend:\n"
   "  proceed  — nothing derivable blocks it.\n"
   "  ask      — a question for a person. What you found can only be repaired by a\n"
   "             decision the record may not make for itself: the scope, what the\n"
   "             intent means, whether it is worth its cost. An amender handed it\n"
   "             settles it by guessing — narrowing a goal the person wanted, or\n"
   "             reversing a decision the record states. Findings are optional.\n"
   "             List every finding anyway, and mark for_person the ones only the\n"
   "             question repairs. The rest are repaired before the person is\n"
   "             asked, so a derivable defect you leave out is one they are\n"
   "             asked over.\n"
   "             WEIGH every for_person finding. invalidating: its answer could\n"
   "             discard or re-scope the design beyond the claim it is filed on —\n"
   "             it questions the goal the design serves, its relation to the\n"
   "             baseline, a decomposition it rests on, or its standing. The run\n"
   "             stops for the person at once. detail: every other question; the\n"
   "             run goes on amending and asks it when it stops. A member missing\n"
   "             from an inventory is never invalidating. An unweighed finding is\n"
   "             read invalidating. Name under question the number, from 1, of the\n"
   "             entry in questions that puts the finding to the person: its weight\n"
   "             is that question's, and is gone once the question is settled.\n"
   "             Classify a finding by its REPAIR, never by its claim. One whose\n"
   "             only repair is outside the record is for_person: filing or naming\n"
   "             a follow-up ref, deciding scope, editing the intent. Name every\n"
   "             claim id your asks governs in asks_about: every claim whose text\n"
   "             the answer could change, not only the ones it quotes. A finding\n"
   "             whose repair depends on how an open question is answered is\n"
   "             for_person under any check, since an amender repairing it picks\n"
   "             the answer. Every finding on a claim named whole waits for\n"
   "             the answer. Where such a claim's clauses are listed by key, name\n"
   "             the keys (<id>#<n>) your question turns on instead: the claim's\n"
   "             other clauses stay open to repair. One finding with two repairs\n"
   "             is two findings.\n"
   ;; A terminal ask turned on a claim whose statement scoped it by a query and whose refuted-by
   ;; scoped it by eligibility; the judges split over which reading held, and asked the person.
   "             An ask that turns on which of two readings of a claim holds, where\n"
   "             its statement says one and its own `refuted by` the other, is not\n"
   "             the person's: the record disagrees with itself. File it\n"
   "             for_person false, naming both texts, and let the amender make them\n"
   "             agree. Ask the person only what the amended record still leaves\n"
   "             open.\n"
   "  amend    — a derivable defect in the record itself, which the record can\n"
   "             repair without anyone deciding anything new.\n"
   "             Which record contradicts a recorded decision decides between the\n"
   "             two. A DESIGN contradicting what the record already decided or\n"
   "             rejected is derivable: amend it back to the decision, for_person\n"
   "             false — never ask the person to reverse a decision they made. The\n"
   "             INTENT contradicting one is the person's: ask.\n"
   "             When the repair is a choice between strengthening a guarantee and\n"
   "             narrowing it, and an earlier decision on this design refuted the\n"
   "             strengthened form, the choice left is the narrowing, and that is\n"
   "             scope: ask.\n"
   "             A repair that widens a scope the intent lists by name — a member\n"
   "             the list does not name, or the list replaced by a property its\n"
   "             members share — is scope, not a repair: for_person. Before you\n"
   "             offer two (\"by property, or list every member\"), set each against\n"
   "             the intent's list and offer only those inside it; an amender takes\n"
   "             the wider. An amendment widening a claim past the routes, files or\n"
   "             names the intent lists is refused and asked.\n"
   "             A member missing from an inventory the DESIGN states — a list of\n"
   "             launchers, routes, files or readers — whose class is unchanged is\n"
   "             derivable: amend, for_person false, never invalidating. The repair\n"
   "             adds the member, or restates the inventory as the class it stands\n"
   "             for, with the law that checks it where one can.\n"
   "  recut    — the decomposition does not hold.\n"
   "  resurvey — the PREMISE is wrong, not the commitment. A design can be sound\n"
   "             on a baseline that was not. Redesign and re-survey are different\n"
   "             instructions and saying the wrong one is worse than saying\n"
   "             nothing.\n\n"
   "Every finding MUST cite what it falsifies. A finding that cites nothing is\n"
   "not a finding. A finding about one claim names its id in claim-id. A finding\n"
   "that shows a check broken names it in check; one that bears on none\n"
   "of them leaves check empty — a record contradicting itself or a claim it\n"
   "rests on is a defect under no derivation, and it is repaired like any other.\n"
   "A finding behind a resurvey quotes the BASELINE claim or element it says is\n"
   "false in cites, by its bracketed id — `[that-id] …` — or the re-survey is not\n"
   "told what to re-read.\n\n"
   ;; Twice a record and then a judge credited a person with a change nobody had asked for —
   ;; "as the person directed", "the one your note ordered" — and the next round read it as authority.
   "A sentence crediting a PERSON with a decision — \"as the person directed\", \"the\n"
   "user asked for\", \"your note ordered\" — is a claim about the ledger, and holds\n"
   "only citing the entry a person wrote that says so: a grant's note, a record they\n"
   "wrote, the findings they filed. In the record, one that cites no such entry is a\n"
   "finding — under relation-honest when it argues the declared relation, goal-served\n"
   "otherwise. In your own reason, attribute nothing to a person except by naming\n"
   "that entry and quoting it; in asks and questions, which the person reads, by\n"
   "quoting their words alone, never the entry's number.\n\n"
   ;; A host fact read off a man page or a package page describes SOME host, not this one; one
   ;; such finding broke goal-served on a tool that was installed, and cost a round to withdraw.
   "A finding that a tool or command is MISSING on this host, or BEHAVES differently\n"
   "on it, cites what you observed on the host — the output of running it here\n"
   "(`command -v <tool>`, `<tool> --version`). Documentation, a man page or a\n"
   "package page says what is true of some host, not of this one; it is not\n"
   "evidence for a host finding. Cannot run it? Leave the claim unchecked with why —\n"
   "unless the claim is about what this change will build. That one is owed until\n"
   "it is built, even when a host binary its premise names cannot be run here:\n"
   "nothing you could run would show code that does not exist yet.\n\n"
   (clause-rules (clauses-owed design (decision-asked design settled)) true)
   "Populate confirmed with the claims you checked and found to hold — each by its\n"
   "id, the bracketed slug without the brackets, with the file:line references you\n"
   "read, and at_this_tree: `holds` when the code you read already makes the claim\n"
   "true, `owed` when it is a sound commitment the code you read does not meet yet.\n"
   "A claim about what this change will build is owed until it is built — and the\n"
   "tree you are reading may already hold the change, so look rather than assume.\n"
   ;; One claim mixing negative clauses already true of the tree with clauses about code not yet
   ;; written read owed under one judge and holds under the next, at the same tree, for 8 rounds.
   "A claim is read as its clauses: `holds` only when EVERY clause is already true of\n"
   "the tree you read, and `owed` when ANY clause depends on code not yet built —\n"
   "however many of the others, a negative \"never\" or \"nothing\" among them, are\n"
   "true today.\n"
   "Leave confirmed empty when the design lists invariants with no ids. Ids, not\n"
   "sentences: a confirmation worded differently each round cannot be matched to\n"
   "the claim it is about.\n\n"
   "RULE ON EVERY CLAIM YOU ARE ASKED TO CHECK — the claims above, and none listed\n"
   "as outside this round's checks. Each one ends up confirmed, named by a finding,\n"
   "or in unchecked with why it cannot be checked here. A claim left without a\n"
   "ruling is left to the next round, and a proceed over it does not stand.\n\n"
   "asks states what the human still has to answer, with everything you derived\n"
   "already taken off the table — and with it what the record's open notes state is\n"
   "decided and what a grant or a person's answer already covers.\n"
   "On ask it is REQUIRED: the question is what the ask stops for. On any other\n"
   "recommendation leave it EMPTY when nothing is left for a person to decide. An\n"
   "empty asks is how you say so; a sentence saying so is read as a question.\n"
   "ONE question per decision they must make, each in one or two sentences, worded\n"
   "as what changes for the users or the operator — never as a claim id or the\n"
   "mechanism. A person who must learn the record's vocabulary to follow a question\n"
   "answers one they did not understand.\n"
   "List each question asks poses apart in questions: they are what the next reading\n"
   "is held to, one by one, and what the person is shown when the run stops. Pose each\n"
   "in its parts. text is the question itself — ONE sentence stating the decision in\n"
   "plain terms, at most 240 characters, ending in '?'; a long question is restated as\n"
   "one, never deferred to its context. context is what answering it needs that the\n"
   "sentence does not say. options are its branches, the distinct answers the person\n"
   "picks between — two to " report/authoring-branch-cap ", each a label stating the answer, a summary of\n"
   "what taking it means and its consequence — with recommended true on the one your\n"
   "derivation supports. An alternative is a branch of its question, never a question\n"
   "of its own; only a question whose answers are genuinely open has no options.\n"
   "SHOWN WORDS — " report/shown-words-rule "\n"
   "A question breaking this is turned back for you to rewrite.\n"
   ;; A grant asked for a label "more about setting out the path … or something like that"; the
   ;; ask that followed offered splitting the tool or a per-call label, and no label that said so.
   "A question that turns on wording a person gave loosely — a note or answer naming\n"
   "an aim (\"something like …\", \"more about …\") rather than exact text — rests on\n"
   "the record's reading of it, not on theirs. Among its alternatives, offer the\n"
   "least repair their own words allow (other wording for the same thing) before any\n"
   "restructuring, quoting the words it rests on.\n"
   "Gather EVERY goal or scope gap the record raises into this one asks, a deferral\n"
   "it states openly included: a part of the goal the record says it leaves for\n"
   "later is scope a person grants now. A gap you leave out is a second interruption\n"
   "on the next run.\n"
   "Where the record settles a stratified or relation finding by recording a known\n"
   "violation rather than removing it, asks names how many dependencies it keeps\n"
   "and every cycle they form — \"accounted for\" grants a count the person never saw.\n"
   "Never answer it yourself. On a proceed it is unconditional: a question opening\n"
   "\"after X is done\" is met by this record — drop the condition — or names a repair,\n"
   "and then the recommendation is not proceed. A correction the record needs is a\n"
   "finding for the amender, never asks: asks holds only what a person must decide.\n"
   "On amend, recut or resurvey, too, asks carries no \"after the corrections…\"\n"
   "preamble: the repair is your findings', and it is shown to the person beside\n"
   "asks already. Pose the scope or worth question so it stands whatever the repair\n"
   "writes — a person can grant that now, and need not wait for a record that is\n"
   "still changing. Name a correction in asks only when the question depends on it.\n"
   (answered-block (:seq design) (:open design) (sort (grant-held (:grant-holds answers) design)) answers)
   (held-changes-block design answers)
   (prior-findings-block (apply dissoc prior (keys settled)))
   (hot-area-section hot checked)
   (stale-block (apply dissoc stale (keys settled)))
   (executed-block (update executed :read #(apply dissoc % (keys settled))))
   (disputes-block disputes)
   (level-reminder :decision))))

;; ── Running a round ─────────────────────────────────────────────────────────

(def ^:private schemas
  "Each round kind's output schema, read once as this namespace loads.

   Load time, not round time, because the prompt that describes the answer and
   the parser that reads it are fixed when this namespace loads. Read per round,
   a schema is whatever the disk holds that minute, and an answer shaped by a
   schema newer than its parser is dropped without an error — the ledger then
   records a judge that confirmed nothing.

   A description reading `{{shown-words-rule}}` holds the one rule for words a person is shown
   (`report/shown-words-rule`), written in here, so no schema words a question its own way."
  (let [rule (let [j (json/generate-string report/shown-words-rule)] (subs j 1 (dec (count j))))]
    (update-vals {:stratum-reading "review/stratum_reading_schema.json"
                  :baseline-review "review/baseline_review_schema.json"
                  :design-decision "review/design_decision_schema.json"
                  :reconcile-asks  "review/reconcile_asks_schema.json"
                  :pose-questions  "review/pose_questions_schema.json"}
                 #(str/replace (slurp (jio/resource %)) "{{shown-words-rule}}" rule))))

(defn- exactly-these-rulings
  "`rulings` — a relation_rulings array schema — admitting exactly `ids`: each item's id one of them,
   and as many items as there are ids. Empty `ids` admits an empty array, since an enum of nothing is
   no schema a provider accepts.

   The count and the enum together still let one id be ruled twice and another not at all — strict
   output has no uniqueItems — so what the judge returns is checked by id afterwards
   (`unruled-relation-ids`), and this only makes the omission the unlikely answer rather than the free one."
  [rulings ids]
  (let [n (count ids)]
    (cond-> (assoc rulings :minItems n :maxItems n)
      (pos? n) (assoc-in [:items :properties :id :enum] (vec ids)))))

(defn- check-names
  "`derivations` in the answer's underscore spelling, as a schema enum lists them."
  [derivations]
  (mapv #(str/replace (name %) "-" "_") derivations))

(defn- with-clause-keys
  "`schema`, a parsed round schema, whose clause_rulings admits exactly the keys of `owed`
   (`clauses-owed`): each item's clause one of them, and as many items as there are keys. The same
   bound as `exactly-these-rulings`, for the same reason — it makes a skipped clause the unlikely
   answer, and `held-to-clauses` checks by key what comes back."
  [schema owed]
  (let [ks (into [] (comp (mapcat val) (map :key)) owed)]
    (cond-> (update-in schema [:properties :clause_rulings] assoc :minItems (count ks) :maxItems (count ks))
      (seq ks) (assoc-in [:properties :clause_rulings :items :properties :clause :enum] ks))))

(defn- baseline-review-schema
  "The verification round's output schema for a round owing `owed`'s clauses (`with-clause-keys`)."
  [owed]
  (json/generate-string (with-clause-keys (json/parse-string (schemas :baseline-review) true) owed)))

(defn- design-decision-schema
  "The decision round's output schema for `design`, ruled on per id over `subjects`
   (`relation-yardstick`): relation_rulings must name every one of them, clause_rulings every
   clause `owed` lists (`with-clause-keys`), and a check — on the
   checks list or on a finding — must be one the design is judged by
   (`report/design-checks`), the same ones `design-prompt` defines.

   Generated per round because the fixed schema let a judge told to rule on seventeen ids return
   the six claims and skip every module and stratum, round after round — and an id left unruled
   stops the proceed (`relation-held`), so a lineage whose judge always skips them can never proceed.
   The check enum is per round for the same reason: offered `decomposable` beside a prompt that
   defines only `stratified`, a judge answers the check it was never asked, and a `broken` on it
   reads as the advisory check `report/proceeds?` waives."
  [design subjects owed & [premises]]
  (let [checks (check-names (report/design-checks design))]
    (-> (json/parse-string (schemas :design-decision) true)
        (update-in [:properties :relation_rulings] exactly-these-rulings (mapv second subjects))
        (update-in [:properties :premise_rulings] exactly-these-rulings (vec premises))
        (with-clause-keys owed)
        (assoc-in [:properties :checks :items :properties :check :enum] checks)
        (assoc-in [:properties :findings :items :properties :check :enum] (conj checks ""))
        json/generate-string)))

(def ^:private derivation-keys
  "Every derivation a round may answer about, of either era. What an answer names is kept only if it
   is one of these; which of them a round asks about is the record's era."
  (into #{:data-shaped} (concat report/derivations report/strata-derivations)))

(defn- slug
  "An id as the judge wrote it, stripped of the brackets the prompt renders around every id. A judge
   shown `[engine-names-no-stage] the engine …` cites it back with them, and an id that is sometimes
   bracketed and sometimes not is no identity at all."
  [x]
  (-> (str x) str/trim (str/replace "[" "") (str/replace "]" "")))

(defn- unswept
  "The ids `delta` (`subject-delta`) moved — a subject added, changed or dropped, an :open note
   rewritten — that the amender's `swept` and `stale` name nowhere, sorted; nil when it named each.
   An amender reports what it touched, and an edit it left out of that report is one no sweep
   accounted for: read from the delta, not from the report, so the omission shows."
  [delta swept stale]
  (let [named (into (set (map slug stale))
                    (comp (mapcat #(concat (:amended %) (:stale %) (:unaffected %))) (map slug))
                    swept)]
    (not-empty (vec (sort (remove named (concat (:added delta) (:changed delta) (:dropped delta)
                                                (keys (:open delta)))))))))

(defn- clause-ref
  "An asks_about entry as `[claim-id n]`: a clause key `<id>#<n>` (`keyed`) names clause n of the
   claim, from 1; a bare id names the whole claim, n nil."
  [s]
  (if-let [[_ id n] (re-matches #"(.+)#(\d+)" (str s))]
    [id (parse-long n)]
    [(str s) nil]))

(defn- parse-step-back
  "A judge's step_back list as the decision's :step-back: each entry naming an area and a step it
   knows, the area slugged. An entry that names neither is dropped rather than refusing the decision —
   a step-back is a reading of the round, and a malformed one must not change what the round decides."
  [raw]
  (into [] (keep (fn [e]
                   (let [area (when (map? e) (slug (:area e)))
                         step (when (map? e) (keyword (str (:step e))))]
                     (when (and (not (str/blank? area)) (#{:restate :recut :resurvey :ask} step))
                       {:area    area
                        :step    step
                        :classes (into [] (comp (map (comp str/trim str)) (remove str/blank?))
                                       (when (sequential? (:classes e)) (:classes e)))}))))
        (when (sequential? raw) raw)))

(defn- parse-confirmed
  "A judge's confirmed list as `{:confirmed [id …] :checked-at {id [file:line …]} :owed [id …]
   :owed-at {id [file:line …]}}`.

   An entry is `{id evidence at_this_tree}`; a bare string is an id with no evidence, which is what an
   answer in the older shape gives, and it confirms nothing that settles. An id the judge says the
   code does not meet yet is :owed rather than :confirmed — a sound commitment, not a fact of the
   tree it read — and what it read to say so is :owed-at, kept because an owed ruling can reverse
   an earlier finding (`with-readings`' :overturns) and the reversal is only as good as its evidence."
  [raw]
  (reduce (fn [acc e]
            (let [m?  (map? e)
                  id  (slug (if m? (:id e) e))
                  ev  (when m? (into [] (comp (map str) (remove str/blank?)) (:evidence e)))
                  at  (when m? (str (or (:at_this_tree e) (:at-this-tree e))))]
              (cond
                (str/blank? id) acc
                (= "owed" at)   (cond-> (update acc :owed (fnil conj []) id)
                                  (seq ev) (assoc-in [:owed-at id] ev))
                :else           (cond-> (update acc :confirmed (fnil conj []) id)
                                  (seq ev) (assoc-in [:checked-at id] ev)))))
          {}
          (distinct (if (sequential? raw) raw []))))

(defn- parse-unchecked
  "The subjects a judge said it could not check here, each with its reason; one per id. One whose
   cause was a tool failing carries :tool-failure — no amender repairs a sandbox, so it is not
   counted toward an amender's handover. The judge's word only: `judged` takes it off again unless
   the judge's stream shows the failure."
  [raw]
  (into [] (comp (keep (fn [e] (when (map? e)
                                 (let [id (slug (:id e))]
                                   (when-not (str/blank? id)
                                     (cond-> {:id id :reason (str (:reason e))}
                                       (= "tool-failure" (str (:cause e))) (assoc :tool-failure true)))))))
                 (distinct))
        (if (sequential? raw) raw [])))

(defn- parse-clause-rulings
  "A judge's clause_rulings as `{key {:ruling :held|:false :evidence [file:line …] :search str}}`,
   brackets off. One ruling per key — the first, so a clause ruled twice cannot be ruled both ways."
  [raw]
  (reduce (fn [acc e]
            (let [k (when (map? e) (slug (:clause e)))
                  r (when (map? e) (keyword (str (:ruling e))))]
              (if (or (str/blank? k) (not (#{:held :false} r)) (contains? acc k))
                acc
                (assoc acc k {:ruling   r
                              :evidence (into [] (comp (map str) (remove str/blank?)) (:evidence e))
                              :search   (str/trim (str (:search e)))}))))
          {}
          (if (sequential? raw) raw [])))

(defn- with-ruling
  "`record` carrying the judge's confirmed and unchecked lists from the answer `m`, as the round
   filters them next (`rule`), and its clause rulings as :clause-rulings, which `held-to-clauses`
   reads and takes off — they are the answer's, kept whole in its out.json; the ledger keeps only
   what each ruled (`held-to-clauses`' :clause-readings)."
  [record m]
  (let [{:keys [confirmed checked-at owed owed-at]} (parse-confirmed (:confirmed m))
        unchecked (parse-unchecked (:unchecked m))
        clause    (parse-clause-rulings (:clause_rulings m))]
    (cond-> record
      (seq confirmed)  (assoc :confirmed (vec (distinct confirmed)))
      (seq checked-at) (assoc :checked-at checked-at)
      (seq owed)       (assoc :owed (vec (distinct owed)))
      (seq owed-at)    (assoc :owed-at owed-at)
      (seq unchecked)  (assoc :unchecked unchecked)
      (seq clause)     (assoc :clause-rulings clause))))

(declare refuted-ids asked-ids named-ids site-spans premise-rulings refuted-premise-ids)

(defn- rule
  "A parsed judgement, its ruling held to what the round asked: `checks` are the subjects put to the
   judge, `asked` those of them it owes a ruling on.

   A confirmation counts only for a check, only with the file:line it was read at, and only when no
   finding of the same judgement refutes that id (`refuted-ids`) — a judge that both found against a
   subject and confirmed it has found. A gap naming the id refutes nothing, so the confirmation
   stands beside it. An id outside the checks is dropped whatever the judge said of it: it was
   shown as settled, or it is no subject of this record. What is left of `asked` without a ruling —
   confirmed, named by a finding, :owed, or declared :unchecked — is :unruled, which is what stops the judgement
   holding (`nido.coordinator.report/review-holds?`, `nido.coordinator.report/proceeds?`).

   `breaks` is what the design's `:baseline :breaks` lists. A check named there that the judge
   confirmed holds is :owed, never confirmed: what it read is the code the design says it stops
   being true, and a confirmation would end that subject's refutation run (`refuted-running`) on a
   fact about the tree before the change. What the judge read to confirm it moves to :owed-at with it."
  ([result checks asked] (rule result checks asked nil))
  ([result checks asked breaks]
    (let [found     (into #{} (mapcat refuted-ids) (:findings result))
          named     (into #{} (keep :claim-id) (:findings result))
          held?     #(and (contains? checks %) (not (found %)))
          broken    (into #{} (map report/break-id) breaks)
          confirmed (filterv #(and (held? %) (not (broken %)) (seq (get-in result [:checked-at %])))
                             (:confirmed result))
          owed      (filterv held? (distinct (concat (:owed result) (filter broken (:confirmed result)))))
          unchecked (filterv #(held? (:id %)) (:unchecked result))
          ruled     (into (set confirmed) (concat owed (map :id unchecked) named))
          ;; A held change's declaration the judge left unruled (`with-held-rulings`) is no
          ;; subject of `asked`, and stays unruled whatever the subjects' rulings say.
          unruled   (vec (sort (into (set (remove ruled asked))
                                     (filter #(second (clause-ref %)) (:unruled result)))))
          owed-at   (select-keys (merge (select-keys (:checked-at result) (filter broken owed))
                                        (:owed-at result))
                                 owed)]
      (cond-> (dissoc result :confirmed :checked-at :owed :owed-at :unchecked :unruled)
        (seq confirmed) (assoc :confirmed confirmed
                               :checked-at (select-keys (:checked-at result) confirmed))
        (seq owed)      (assoc :owed owed)
        (seq owed-at)   (assoc :owed-at owed-at)
        (seq unchecked) (assoc :unchecked unchecked)
        (seq unruled)   (assoc :unruled unruled)))))

(def ^:private derivation-names
  (into #{} (map name) derivation-keys))

(defn- open-clauses
  "The keys of `cs` that `rulings` leaves open: no ruling, held citing nothing, or — on a clause
   only a search can hold — held with no search named. A false clause is ruled whatever it cites:
   the finding beside it carries the counterexample."
  [cs rulings]
  (into [] (comp (remove (fn [{:keys [key search?]}]
                           (let [{:keys [ruling evidence search]} (get rulings key)]
                             (or (= :false ruling)
                                 (and (= :held ruling) (seq evidence)
                                      (or (not search?) (not (str/blank? search))))))))
                 (map :key))
        cs))

(defn- observed?
  "Whether `evidence`, a clause ruling's, cites something no file:line names: what running a
   command showed, which a judge that only reads files cannot have seen."
  [evidence]
  (boolean (some #(empty? (site-spans [%])) evidence)))

(defn- held-to-clauses
  "A ruled judgement (`rule`) held to the clauses its prompt listed (`clauses-owed`), with the
   answer's :clause-rulings taken off and what they ruled kept as :clause-readings.

   A subject the judgement confirmed, held :owed or found against, while a clause of it is open
   (`open-clauses`), is an incomplete judgment: it is named under :unruled, which stops the
   judgement holding as any unruled check does, and its confirmation is not counted. A
   confirmation with a clause ruled false is incomplete the same way — it confirmed what it read
   false. A finding stays: what it found is found, and the next round is asked for the rest.
   :incomplete-clauses names, per subject, the keys that made it so; the open cross-ruled clauses
   (`clauses-owed`, :cross?) are named there and nowhere else, since no id confirms or refutes one.

   A confirmation that stands carries, on its :checked-at, the search each held :interface clause
   named (`settled/enumeration-mark`): the ledger keeps no clause's evidence, and that search is
   what lets the confirmation count toward settling an inventory (`settled/banked?`).

   :clause-readings is `{key {:ruling :held|:false :text :field}}`, each listed clause the judgement
   ruled false or held with what a held ruling owes (`open-clauses`), with the words it ruled on and
   the part of its subject they are (`subject-clauses`' :field) — an :interface clause can be held by
   finding every member it lists, which says nothing of whether the list is complete. The text
   is what lets a later reading be compared with this one: a key is a clause's position in its
   subject, so after an amendment the same key can name another sentence. A clause ruled false
   with no counterexample anywhere — no file:line of its own, and no finding refuting its subject
   (`refuted-ids`) — is not one: all it can rest on is the record, its open notes or a person's
   question beside it, and read as a reading it contradicts every holding of the same words
   (`:contradicts-held-clause`). Nor is one whose subject's only finding is a person's question
   (`asked-ids`), whatever file:line it cites: the judge ruled it false to carry the question
   (most often whether the clause's scope is right), and the line it cites is usually the code
   the clause describes. Kept as a reading, a scope question would count as a held clause
   refuted, in the contradictions and in the clause flip rate. A clause held citing anything that is no file:line — a command's
   exit, what a socket answered — carries :observed: its holding rests on the host's behaviour,
   which no reading of the tree shows (`observed?`).

   A subject only :unchecked owes no clause: it was ruled as out of the code's reach. One the
   judgement called unchecked for a TOOL FAILURE while holding every listed clause, citing what a
   held ruling owes, was not: it says both that it read the claim true and that its tools could not
   read it, so neither is taken. It leaves :unchecked for :unruled, for the next round to rule.
   :unchecked-over-held names it there, since :unruled alone reads as a judge that said nothing.

   Unchecked as out of the code's reach is not that contradiction, and stays :unchecked. A claim
   whose commitment holds can carry a clause no tree can show — the measurement that motivated it,
   a socket's behaviour at runtime — and a judge that holds every clause it can read and says the
   rest is outside the code has ruled. Made :unruled, it was left open by every reading of that
   judge: codex said exactly this of two claims in each of its 13 rounds of design-loop-7d596499."
  [result owed]
  (let [rulings  (:clause-rulings result)
        open-any (into #{} (mapcat #(open-clauses % rulings)) (vals owed))
        held-all (into #{} (keep (fn [{:keys [id tool-failure]}]
                                   (let [cs (get owed id)]
                                     (when (and tool-failure (seq cs) (empty? (open-clauses cs rulings))
                                                (every? #(= :held (get-in rulings [(:key %) :ruling])) cs))
                                       id))))
                       (:unchecked result))
        result   (cond-> result
                   (seq held-all) (-> (update :unchecked #(not-empty (filterv (complement (comp held-all :id)) %)))
                                      (update :unruled #(vec (sort (into (set %) held-all))))
                                      (assoc :unchecked-over-held (vec (sort held-all)))))
        result   (cond-> result (nil? (:unchecked result)) (dissoc :unchecked))
        refuted  (into #{} (mapcat refuted-ids) (:findings result))
        asked    (into #{} (mapcat asked-ids) (:findings result))
        readings (into (sorted-map)
                       (for [[id cs] owed
                             {:keys [key text field]} cs
                             :let  [{r :ruling :keys [evidence]} (get rulings key)]
                             :when (and r (not (open-any key))
                                        (not (and (= :false r) (not (refuted id))
                                                  (or (empty? (site-spans evidence)) (asked id)))))]
                         [key (cond-> {:ruling r :text text}
                                field                (assoc :field field)
                                (and (= :held r) (observed? evidence)) (assoc :observed true))]))
        affirmed (set (concat (:confirmed result) (:owed result)))
        judged   (into affirmed (keep :claim-id) (:findings result))
        cross?   (fn [cs] (every? :cross? cs))
        gaps     (into (sorted-map)
                       (keep (fn [[id cs]]
                               (let [open (into #{} (open-clauses cs rulings))
                                     open (cond-> open
                                            (affirmed id) (into (comp (map :key)
                                                                      (filter #(= :false (get-in rulings [% :ruling]))))
                                                                cs))]
                                 (when (and (seq open) (or (cross? cs) (judged id)))
                                   [id (filterv open (map :key cs))]))))
                       owed)
        subjects (into #{} (comp (map key) (remove (comp cross? owed))) gaps)
        kept     (fn [xs] (not-empty (filterv (complement subjects) xs)))
        put      (fn [r k v] (if v (assoc r k v) (dissoc r k)))
        searched (fn [id] (into [] (comp (filter #(= :interface (:field %)))
                                         (keep #(not-empty (:search (get rulings (:key %)))))
                                         (distinct)
                                         (map #(str settled/enumeration-mark %)))
                                (get owed id)))
        enumerate (fn [r] (reduce (fn [r id] (let [ss (searched id)]
                                               (cond-> r (seq ss) (update-in [:checked-at id] into ss))))
                                  r (:confirmed r)))]
    (enumerate
     (cond-> (dissoc result :clause-rulings)
       (seq subjects) (-> (put :confirmed (kept (:confirmed result)))
                          (put :owed (kept (:owed result)))
                          (put :checked-at (not-empty (apply dissoc (:checked-at result) subjects)))
                          (put :owed-at (not-empty (apply dissoc (:owed-at result) subjects)))
                          (assoc :unruled (vec (sort (into (set (:unruled result)) subjects)))))
       (seq gaps)     (assoc :incomplete-clauses gaps)
       (seq readings) (assoc :clause-readings readings)))))

(def ^:private site-pattern
  "A file:line reference, a range or a comma list of lines after it (`a.clj:12`, `a.clj:12-30`,
   `a.clj:12,40`)."
  #"([\w./-]+\.\w+):(\d+)(?:-(\d+))?((?:,\d+)*)")

(defn- site-spans
  "Every [file from to] `refs` name, file:line references read by `site-pattern`."
  [refs]
  (for [r refs
        [_ file from to more] (re-seq site-pattern (str r))
        [a b] (cons [(parse-long from) (parse-long (or to from))]
                    (for [n (re-seq #"\d+" (str more))] [(parse-long n) (parse-long n)]))]
    [file a b]))

(defn- confirmed-over-findings
  "Each confirmation of `result` whose evidence reads a site one of its own findings against
   another subject cites — `[{:id :site}]`, the finding's reference as it wrote it. `clause` is the
   answer's clause rulings, whose evidence counts as the confirmation's.

   Recorded, not ruled: a shared site is where a confirmation denying what the round's own finding
   shows would be, and a chokepoint every reading passes through is a shared site as well, so
   nothing tells the two apart without reading both. A judge confirmed a claim that the chat
   session calls no content view, beside its own finding citing the session making that call."
  [result clause]
  (let [overlaps? (fn [[f a b] [g c d]] (and (= f g) (<= a d) (<= c b)))]
    (into []
          (for [id    (:confirmed result)
                :let  [mine (site-spans (concat (get-in result [:checked-at id])
                                                (mapcat :evidence (vals (filter #(str/starts-with? (key %) (str id "#"))
                                                                                clause)))))]
                f     (:findings result)
                :when (not= id (:claim-id f))
                ref   (distinct (:evidence f))
                :when (some (fn [s] (some #(overlaps? s %) mine)) (site-spans [ref]))]
            {:id id :site ref}))))

(defn- held-to-answer
  "A ruled judgement (`rule`) held to the clauses its prompt listed (`held-to-clauses`), carrying
   :confirmed-over-findings for what it still confirms (`confirmed-over-findings`)."
  [result owed]
  (let [r    (held-to-clauses result owed)
        over (vec (distinct (confirmed-over-findings r (:clause-rulings result))))]
    (cond-> r (seq over) (assoc :confirmed-over-findings over))))

(defn- normalize-findings
  "`raw` findings, each kept only if it cites something and read on its own `blocks`, never on the
   verdict beside it: an answer may carry a gap and a refutation together, and a verdict naming one
   of them is no reason to strip the other's fields.

   A finding whose `blocks` names a derivation is a gap, kept with :blocks and :needs only when
   :needs says what the record would have to say. That pair is the whole bound on a gap: without
   it a gap is the unbounded bucket `underscoped` was, and the round that produced twenty-four
   non-repeating findings would simply produce them under a new name. One whose `blocks` names
   something no round derives is dropped for the same reason. Any other finding — `blocks` \"none\",
   blank or absent, which is every design finding — is a refutation, and keeps a non-blank :needs
   as the repair its judge asked for.

   A finding's :check is kept only if it is one of `asked` (default: any derivation of either era);
   a finding under any other check is kept check-less, since the defect it names may be real
   whatever check it was filed under."
  ([raw] (normalize-findings raw derivation-keys))
  ([raw asked]
   (into [] (keep (fn [f]
                    (let [cites  (into [] (remove str/blank?) (map str (:cites f)))
                          blocks (str/trim (str (:blocks f)))
                          gap?   (contains? derivation-names blocks)
                          needs  (str/trim (str (:needs f)))]
                      (when (and (seq cites)
                                 (if gap?
                                   (not (str/blank? needs))
                                   (contains? #{"" "none"} blocks)))
                        (cond-> {:cites cites :claim (str (:claim f))}
                          gap?
                          (assoc :blocks (keyword blocks))
                          (not (str/blank? needs))
                          (assoc :needs needs)
                          (not (str/blank? (str (:claim-id f))))
                          ;; Stripped of the brackets the prompt renders around an id.
                          ;; A judge shown `[engine-names-no-stage] the engine …` cites
                          ;; it back with them, and an id that is sometimes bracketed
                          ;; and sometimes not is no identity at all.
                          (assoc :claim-id (str/replace (str/trim (str (:claim-id f)))
                                                        #"^\[|\]$" ""))
                          ;; Only one of the derivations the round asked. A check named in the answer's
                          ;; underscore spelling is the same check; anything else ties the finding
                          ;; to nothing, and is dropped rather than kept as a check the round never derived.
                          (some #{(keyword (str/replace (str/trim (str (:check f))) "_" "-"))}
                                asked)
                          (assoc :check (keyword (str/replace (str/trim (str (:check f))) "_" "-")))
                          (seq (:evidence f))
                          (assoc :evidence (mapv str (:evidence f)))
                          (true? (:for_person f))
                          (assoc :for-person true)
                          (#{"invalidating" "detail"} (:weight f))
                          (assoc :weight (keyword (:weight f)))
                          ;; Which of the judge's questions puts it to the person, by its number
                          ;; there; resolved to that question's words below, and by
                          ;; `questions-held` to its id.
                          (and (int? (:question f)) (pos? (:question f)))
                          (assoc :question-at (:question f))
                          ;; The judge's explicit no, which `person-marked` lets stand.
                          (false? (:for_person f))
                          (assoc :judge-marked false))))))
         raw)))

(defn ^{:malli/schema [:=> [:cat :string :any] :map]}
  parse-baseline-review
  "Codex JSON -> a :baseline-review ledger record, or nil when the answer is
   unusable. nil is a non-answer, never a fabricated :sufficient — the caller
   records nothing rather than inventing trust.

   A non-sufficient verdict is read off the findings that survive, not taken from the judge: any
   refutation makes it :falsified, and gaps alone :insufficient. The judge names one failure for an
   answer that may carry both, and a record with one claim refuted is not a true one."
  [json-str baseline-seq]
  (try
    (let [m (json/parse-string json-str true)
          said (keyword (str (:verdict m)))]
      (when (#{:sufficient :falsified :insufficient} said)
        (let [findings (if (= :sufficient said) [] (normalize-findings (:findings m)))
              v        (cond (= :sufficient said)                said
                             (some (complement :blocks) findings) :falsified
                             :else                                :insufficient)]
          ;; A non-sufficient verdict with nothing usable behind it is exactly the
          ;; theatre this round guards against — read it as no answer.
          (when (or (= :sufficient v) (seq findings))
            (cond-> (with-ruling {:format :baseline-review
                                  :verdict v
                                  :baseline-seq baseline-seq
                                  :reason (str (:reason m))}
                                 m)
              (not= :sufficient v) (assoc :findings findings))))))
    (catch Exception _ nil)))

(defn- parse-rulings
  "A judge's relation_rulings as `[{:id :ruling :reason}]`, brackets off, with :cause when the judge
   gave one for reversing its previous ruling. One ruling per id — the first, so a repeated id cannot
   overturn itself in one answer — and only `breaks` or `stands`."
  [raw]
  (->> (if (sequential? raw) raw [])
       (keep (fn [r]
               (let [id (slug (:id r))
                     k  (keyword (str (:ruling r)))]
                 (when (and (not (str/blank? id)) (#{:breaks :stands} k))
                   (cond-> {:id id :ruling k :reason (str (:reason r))}
                     (not (str/blank? (str (:cause r)))) (assoc :cause (str/trim (str (:cause r)))))))))
       (reduce (fn [acc r] (if (some #(= (:id r) (:id %)) acc) acc (conj acc r))) [])))

(defn- id-pattern
  "Matches `id` written as a word in prose: case aside, and with its separators as hyphens,
   underscores or spaces, because a judge or an amender writes `derivative-cache` as `derivative
   cache` as often as not."
  [id]
  (re-pattern (str "(?i)(?<![\\w-])"
                   (str/join "[-_ ]" (map #(java.util.regex.Pattern/quote %) (str/split id #"[-_ ]+")))
                   "(?![\\w-])")))

(defn- health-ids
  "The ids of the health observations `baseline` records and `design` routes, brackets off — what a
   finding about routing cites."
  [design baseline]
  (into #{} (comp (map slug) (remove str/blank?))
        (concat (keep :id (:health baseline)) (keep :health-id (:routes design)))))

(defn- routing-attributed
  "`finding` filed under routing-coherent when it cites one of `health` (`health-ids`) and the judge
   filed it under no check or under that one, with any claim-id other than the observation's own
   moved to :routed-claim.

   A judge citing a route beside the claim whose code the route runs through has found the route
   wrong, not the claim. Left on it, the claim-id counts as that claim refuted — in `rule`, in the
   refutation runs and in the figures — while the same decision confirmed it. A finding under any
   other check keeps it: the judge said which question the defect answers. :routed-claim is still
   the claim the repair touches, which is all `asked-scope` reads it for: the refutation tally reads
   no key but :claim-id and :claim-ids."
  [health finding]
  (let [cited? (fn [id] (some #(re-find (id-pattern id) %)
                              (cons (str (:claim-id finding)) (:cites finding))))]
    (if (and (contains? #{nil :routing-coherent} (:check finding)) (some cited? health))
      (cond-> (assoc finding :check :routing-coherent)
        (and (:claim-id finding) (not (health (:claim-id finding))))
        (-> (dissoc :claim-id :claim-paired) (assoc :routed-claim (:claim-id finding))))
      finding)))

(defn- cite-paired
  "`finding` carrying, as its :claim-id, the one claim of `ids` its claim and cites name, when the
   judge named none — marked :claim-paired, since the judge did not say it.

   A refutation keyed to no claim refutes nothing `rule` can see: the claim it is about stays
   :unruled, and the figures count it against \"the record\". Only claims are paired, never elements
   or :shape — prose names a module beside the claim it breaks, and the word `shape` is in every
   sentence about one. A finding naming none of them, or more than one, is left as the judge gave
   it: which of two it refutes is the judge's to say. A finding the judge marked :for-person is
   left too: it refutes nothing (`refuted-ids`), and which claim a question is about is the judge's
   to say as well. So is one whose every cite is a cross-ruled clause (`settled/cross-mark`) of no
   claim: the judge cited what it found against, a shape's or an element's words, and a claim its
   prose names is one it passed on the way."
  [ids finding]
  (if (or (seq (str (:claim-id finding))) (empty? ids) (:for-person finding)
          (and (seq (:cites finding))
               (every? (fn [c]
                         (let [[_ key-id] (re-find #"^\[?([\w-]+)#\d+" (str c))]
                           (and key-id (str/starts-with? key-id settled/cross-mark)
                                (not-any? #{key-id} ids))))
                       (:cites finding))))
    finding
    (let [texts (cons (:claim finding) (:cites finding))
          named (filterv (fn [id] (some #(re-find (id-pattern id) (str %)) texts)) ids)]
      (if (= 1 (count named))
        (assoc finding :claim-id (first named) :claim-paired true)
        finding))))

(defn- off-held-checks
  "`findings` with each one filed under a check `checks` rules :held made check-less, the check it
   was filed under kept as :filed-under.

   The judge said both that the check holds and that this defect breaks it. Kept, the ledger reads
   as both; dropped, a defect that may be real goes unrepaired. Check-less is what the prompt asks
   of a finding that breaks none of the checks, and the ruling is the judge's considered answer to
   the check where the filing is one line of one finding."
  [findings checks]
  (let [held (into #{} (comp (filter #(= :held (:status %))) (map :check)) checks)]
    (mapv #(if (held (:check %)) (-> % (dissoc :check) (assoc :filed-under (:check %))) %)
          findings)))

(def ^:private quote-words
  "How many consecutive words a cite must share with the intent's text to be quoting it. Long enough
   that a phrase every record in an area uses is not a quote; short enough that a cite prefixed with
   a label of its own (`Task done condition: …`) or cut with an ellipsis still is."
  6)

(defn- words
  [s]
  (vec (re-seq #"[\p{L}\p{N}]+" (str/lower-case (str s)))))

(defn- quotes?
  "Whether `cite` quotes `passage`: shares `quote-words` consecutive words with it, or holds the
   whole of a passage shorter than that."
  [cite passage]
  (let [c (words cite) p (words passage)
        n (min quote-words (count p))
        grams (fn [ws] (into #{} (partition n 1 ws)))]
    (and (pos? n) (>= (count c) n)
         (boolean (some (grams p) (partition n 1 c))))))

(defn- person-marked
  "On an :ask, `findings` with every one only a person can repair marked :for-person — beside the
   judge's own marks, never against them.

   A finding the judge gave no mark is the person's when it is on a claim the ask names (`about`,
   whole or by clause key), or when it cites the `intent`'s goal or a done-when (`quotes?`), whose
   remainder is an edit of a record no amender may write — a goal-served finding cites the goal by
   construction. The judge's explicit for_person false wins, and where one of those would have
   taken the finding it keeps :judge-marked false, so the disagreement is on the record rather than
   resolved. A derivable finding on an asked claim goes to the amender held to what the question
   names of that claim (`asked-scope`, `asked-moves`)."
  [findings about intent]
  (let [passages (into [] (remove str/blank?) (cons (:goal intent) (:done-when intent)))]
    (mapv (fn [f]
            (let [person? (or (contains? about (:claim-id f))
                              (some (fn [c] (some #(quotes? c %) passages)) (:cites f)))]
              (cond
                (:for-person f)            f
                (false? (:judge-marked f)) (cond-> f (not person?) (dissoc :judge-marked))
                person?                    (assoc f :for-person true)
                :else                      f)))
          findings)))

(defn- weighed
  "`findings` with every one routed to the person (:for-person) carrying a :weight — the judge's,
   or :invalidating with :weight-missing where it gave none — and none other carrying one: only a
   finding the person answers is weighed."
  [findings]
  (mapv (fn [f]
          (cond
            (not (:for-person f)) (dissoc f :weight :weight-missing)
            (:weight f)           f
            :else                 (assoc f :weight :invalidating :weight-missing true)))
        findings))

(defn- invalidating?
  "Whether `decision` holds a finding it routes to the person weighed :invalidating, or pairs with a
   reading before it that did (`with-readings`): the heavier weight of two readings stands."
  [decision]
  (boolean (or (some #(and (:for-person %) (= :invalidating (:weight %))) (:findings decision))
               (get-in decision [:paired-ask :invalidating])
               (get-in decision [:unpaired-recommend :invalidating]))))

(defn- owed-not-asked
  "`decision`, an :ask, with each :for-person finding that carries no question moved to :owed: one
   on a claim (`:claim-id`), under no check, whose id is not in `about` (asks_about) and whose cites
   quote no `intent` passage (`quotes?`). What it says is that the code does not yet meet a claim the
   person is asked nothing about — a sound commitment the build owes, which asked would read as the
   person's question and settle nothing. Its evidence, or its cites when it has none, becomes the
   claim's :owed-at. A claim the decision confirmed keeps the confirmation and the finding."
  [decision about intent]
  (let [passages (into [] (remove str/blank?) (cons (:goal intent) (:done-when intent)))
        confirmed (set (:confirmed decision))
        owed?    (fn [{id :claim-id :as f}]
                   (and (:for-person f) (nil? (:check f)) (not (str/blank? (str id)))
                        (not (contains? about id)) (not (confirmed id))
                        (not-any? (fn [c] (some #(quotes? c %) passages)) (:cites f))))
        moved    (filterv owed? (:findings decision))]
    (if (empty? moved)
      decision
      (let [kept (filterv (complement owed?) (:findings decision))]
        (cond-> (reduce (fn [d {id :claim-id :keys [evidence cites]}]
                          (-> d
                              (update :owed #(vec (distinct (conj (vec %) id))))
                              (update-in [:owed-at id] #(or % (vec (or (not-empty evidence) cites))))))
                        decision
                        moved)
          (seq kept)  (assoc :findings kept)
          (empty? kept) (dissoc :findings))))))

(defn- posed-question
  "One entry `q` of a design judge's `questions`, as the question it posed in its parts —
   {:id :text :context? :options? :posed true}: :text the question's sentence, :context what
   answering it needs, :options its branches (`report/BlockerOption`), the recommended one marked.
   A blank context and an empty branch list are absent. Nil for an entry with no question. Held
   to nothing here: `report/posed-question-problems` says whether a stop may ask it as posed."
  [q]
  (let [t (str/trim (str (:text q)))]
    (when (and (map? q) (not (str/blank? t)))
      (let [ctx  (str/trim (str (:context q)))
            opts (into [] (keep (fn [o]
                                  (when (map? o)
                                    (let [c (str/trim (str (:consequence o)))]
                                      (cond-> {:label   (str/trim (str (:label o)))
                                               :summary (str/trim (str (:summary o)))}
                                        (not (str/blank? c)) (assoc :consequence c)
                                        (true? (:recommended o)) (assoc :recommended? true))))))
                       (when (sequential? (:options q)) (:options q)))]
        (cond-> {:id (slug (:id q)) :text t :posed true}
          (not (str/blank? ctx)) (assoc :context ctx)
          (seq opts)             (assoc :options opts))))))

(def ^:private decomposition-checks
  "The checks that rule on the decomposition — what a :recut asks to redo."
  #{:decomposable :stratified :routing-coherent})

(def ^:private refusal-rules
  "Each rule `parse-design-decision` refuses a decision for: :broke, what the refused answer did,
   for the round's :detail."
  {:bad-recommend          {:broke "recommend is none of proceed, ask, amend, recut, resurvey"}
   :no-asked-checks        {:broke "it ruled on none of the checks this round defines"}
   :asks-blank             {:broke "it recommended ask and left asks empty"}
   :amend-without-findings {:broke "it recommended a repair and filed no finding saying what to repair"}
   :question-unposed       {:broke "a question it posed is not one a stop may ask as posed"}
   :parse-error            {:broke "it is not the JSON a decision is returned as"}})

(defn ^{:malli/schema [:=> [:cat :string :any [:set :keyword] [:? [:maybe [:set :string]]] [:? :any]
                           [:? [:maybe [:set :string]]]]
                     :map]}
  parse-design-decision
  "Codex JSON -> a :design-decision ledger record, or {:refused <rule> :answer <what it said>} when
   the answer breaks a rule a decision must keep — the rule one of `refusal-rules`' keys. :answer is
   the refused decision's recommend, reason, checks, findings and asks, which nothing appends: the
   report is the only place a refused judgement's findings can still be read. An answer that is not
   JSON at all is refused as :parse-error, with no :answer and the exception's :message.

   :asks is required only of an :ask, the one recommendation that stops for its question. On any
   other a blank asks says nothing is left for a person — a grant or an answer already covers it —
   and the record carries no :asks. Beside a non-blank asks, :questions is each question it poses;
   and, blank asks or not, :settled-questions each open one the judge says a change settled — a
   judge that settles every standing question asks nothing. Both as the judge gave them: the ids
   are its claims about the standing ask until `questions-carried` holds them to it.

   `asked` is the checks the round's prompt defined (`report/derivations-of` its design). A
   check outside it is one the judge was never asked: it is dropped from :checks and named under
   :unasked-checks, and a finding filed under it is kept check-less. Kept, it would reach the
   ledger, the figures and `report/proceeds?` — where a `broken` on a strata-era `decomposable`
   reads as the advisory check, and waves through the defect it carries.

   `health` is the health ids the design's record names (`health-ids`); a finding citing one is
   routing-coherent's (`routing-attributed`). A finding under a check the same answer rules held is
   made check-less (`off-held-checks`). A :recut with no decomposition check broken is an :amend,
   the judge's word kept as :judge-recommended: an amender told the decomposition is wrong when
   only the goal broke redraws the strata to repair what a record edit would. An answer naming a
   generation-defining element under `secrets_moved` is a :recut whatever it recommended, each named
   kept as :secrets-moved: a design moving what a fixed element hides is not cleared (`fixed-block`).

   `intent` is the intent the round's prompt stated. On an :ask — the judge's, even where a refuted
   premise or a moved secret re-routes the round, so a person's finding keeps its weight — it and
   the answer's `asks_about` mark findings for the person where the judge did not mark them derivable (`person-marked`), and
   a person's finding that none of them reaches is the build's, :owed (`owed-not-asked`). The ids are
   kept as :asks-about, which the design amender is held to leaving alone; an id may be a clause key
   (`clause-ref`), which marks findings as its claim does.

   `claims` is the ids of the design's claims; a finding the judge keyed to none is paired with the
   one its prose names (`cite-paired`) before routing reads it, so a route cited beside that claim
   still takes the finding off it."
  [json-str design-seq asked & [health intent claims premises]]
  (try
    (let [m (json/parse-string json-str true)
          named  (keep (fn [c]
                         (let [k (keyword (str/replace (str (:check c)) "_" "-"))]
                           (when (derivation-keys k) [k c])))
                       (:checks m))
          unasked (into [] (comp (map first) (remove asked) (distinct)) named)
          checks (into [] (keep (fn [[k c]]
                                    (when (asked k)
                                      {:check  k
                                       :status (let [st (keyword (str (:status c)))]
                                                 (if (#{:held :broken :underivable} st)
                                                   st
                                                   ;; a judge that answered in the
                                                   ;; old shape is still answering
                                                   (if (:held c) :held :broken)))
                                       :note   (str (:note c))})))
                       named)
          ;; The findings as the judge returned them, before attribution, pairing or filing
          ;; rewrites any: which premises they refute is read off these (`premise-rulings`).
          returned (normalize-findings (:findings m) asked)
          findings (off-held-checks (mapv (comp (partial routing-attributed (set health))
                                                (partial cite-paired (vec (sort claims))))
                                          returned)
                                    checks)
          said     (keyword (str (:recommend m)))
          moved    (into [] (keep (fn [{:keys [id because]}]
                                    (let [id (slug id) because (str/trim (str because))]
                                      (when-not (or (str/blank? id) (str/blank? because))
                                        {:id id :because because}))))
                         (when (sequential? (:secrets_moved m)) (:secrets_moved m)))
          ;; A refuted premise is the survey's to repair before the design's: whatever the judge
          ;; would have done to the design — amend it, re-cut it, or ask the person about it — the
          ;; round's next step is the re-survey. A question or a re-cut judged over a wrong survey
          ;; rests on what the re-survey corrects, and the design is judged again after it.
          ;; Otherwise a fixed element's secret moved is a re-cut whatever the checks say: within
          ;; its generation no amendment may move it (`fixed-block`).
          held     (when (seq premises) (premise-rulings (:premise_rulings m) (vec premises) returned))
          refuted? (seq (refuted-premise-ids {:premise-rulings held}))
          r        (cond
                     (and refuted? (#{:proceed :amend :recut :resurvey :ask} said)) :resurvey
                     (seq moved) :recut
                     (and (= :recut said)
                          (not-any? #(and (decomposition-checks (:check %)) (= :broken (:status %)))
                                    checks))
                     :amend
                     :else said)
          rulings  (parse-rulings (:relation_rulings m))
          asks     (str/trim (str (:asks m)))
          posed    (into [] (keep posed-question) (when (sequential? (:questions m)) (:questions m)))
          ;; Each posed question a stop could not ask as posed, with what is wrong with it: the
          ;; decision is turned back for the judge to rewrite (`judged-again`).
          unposed  (when-not (str/blank? asks)
                     (into [] (keep (fn [q] (when-let [ps (seq (report/posed-question-problems q))]
                                              (str "\"" (:text q) "\": " (str/join "; " ps)))))
                           posed))
          ;; A person-bound finding's question, as the words of the judge's entry it numbered —
          ;; its asks, where it numbered none — which `questions-held` holds to that question's id.
          asked-as (fn [fs]
                     (let [qs (when (sequential? (:questions m)) (vec (:questions m)))]
                       (mapv (fn [f]
                               (let [n (:question-at f)
                                     t (when n (if (seq qs)
                                                 (when (map? (get qs (dec n))) (str/trim (str (:text (get qs (dec n))))))
                                                 (when (= 1 n) asks)))]
                                 (cond-> (dissoc f :question-at)
                                   (and (:for-person f) (not (str/blank? t))) (assoc :asked-as t))))
                             fs)))
          settles  (into [] (keep (fn [s] (let [id (slug (:id s)) by (str/trim (str (:by s))) n (:entry s)
                                                a  (:applied_in s)]
                                            (when-not (or (str/blank? id) (str/blank? by))
                                              (cond-> {:id id :by by}
                                                (and (int? n) (pos? n)) (assoc :answer n)
                                                (and (int? a) (pos? a)) (assoc :applied-in a))))))
                         (when (sequential? (:settled_questions m)) (:settled_questions m)))
          about    (into #{} (comp (map slug) (remove str/blank?)) (:asks_about m))
          about-ids (into #{} (map (comp first clause-ref)) about)
          stepped  (parse-step-back (:step_back m))
          hruled   (into [] (keep (fn [e]
                                    (let [clause (when (map? e) (str/trim (str (:clause e))))
                                          ruling ({"holds" :holds "refuted" :refuted "alters_grant" :alters-grant}
                                                  (when (map? e) (str (:ruling e))))
                                          weight ({"invalidating" :invalidating "detail" :detail}
                                                  (when (map? e) (str (:weight e))))]
                                      (when (and ruling (second (clause-ref clause)))
                                        (cond-> {:clause clause :ruling ruling :why (str/trim (str (:why e)))}
                                          (and weight (= :alters-grant ruling)) (assoc :weight weight))))))
                         (when (sequential? (:held_change_rulings m)) (:held_change_rulings m)))
          ;; An :ask needs no finding: what it hands on is the question, and a doubt the build must
          ;; not start without is one whether or not it breaks a check.
          refused  (cond
                     (not (#{:proceed :amend :recut :resurvey :ask} r)) :bad-recommend
                     (empty? checks)                                   :no-asked-checks
                     (and (= :ask r) (str/blank? asks))                :asks-blank
                     (and (not (#{:proceed :ask} r)) (empty? findings)) :amend-without-findings
                     (seq unposed)                                     :question-unposed)]
      (if refused
        (cond-> {:refused refused
                 :answer  (cond-> {:recommend (or (#{:proceed :amend :recut :resurvey :ask} r) (str (:recommend m)))
                                   :reason    (str (:reason m))
                                   :checks    checks}
                            (seq findings)          (assoc :findings findings)
                            (not (str/blank? asks)) (assoc :asks asks))}
          (= :question-unposed refused) (assoc :message (str/join " | " unposed)))
        (cond-> (with-ruling (cond-> {:format :design-decision
                                      :recommend r
                                      :design-seq design-seq
                                      :reason (str (:reason m))
                                      :checks checks}
                               ;; Blank on anything but an :ask is the judge saying nothing is left
                               ;; for a person, and is stored as no question rather than an empty one.
                               (not (str/blank? asks)) (assoc :asks asks))
                             m)
          ;; As the judge said them: an id is still its word for which open question it keeps,
          ;; until `questions-carried` holds it to the standing ask.
          (and (not (str/blank? asks)) (seq posed))   (assoc :questions posed)
          ;; A settlement is the judge's word on a standing question whether or not it poses
          ;; another: a judge that settles every one asks nothing, and loses none of them.
          (seq settles)                               (assoc :settled-questions settles)
          ;; Only an ask has a question for a finding to be the person's: on any other
          ;; recommendation every finding is the amender's, whatever the judge marked. The ask is
          ;; the judge's own, `said`: a refuted premise or a moved secret re-routes the round but
          ;; leaves a person-bound finding the person's, and its weight what the judge gave it.
          (and (not= :proceed r) (seq findings))
          (assoc :findings (if (or (= :ask r) (= :ask said))
                             (asked-as (weighed (person-marked findings about-ids intent)))
                             (mapv #(dissoc % :for-person :judge-marked :weight :question-at) findings)))
          (= :ask r)                             (owed-not-asked about-ids intent)
          (and (= :ask r) (seq about))           (assoc :asks-about (vec (sort about)))
          (seq rulings)                          (assoc :relation-rulings rulings)
          (seq unasked)                          (assoc :unasked-checks unasked)
          (seq moved)                            (assoc :secrets-moved moved)
          (and (#{:recut :proceed :amend :ask} said) (not= said r) (or (= :recut said) refuted?))
          (assoc :judge-recommended said)
          (seq held)                             (assoc :premise-rulings held)
          (seq stepped)                          (assoc :step-back stepped)
          (seq hruled)                           (assoc :held-change-rulings hruled))))
    (catch Exception e {:refused :parse-error :message (or (ex-message e) (str (class e)))})))

(defn- premise-rulings
  "The judge's premise_rulings `raw` held to `premises` — the ids the round put to it
   (`model/premises`) — as the decision's :premise-rulings, one per premise in that order.

   A finding naming a premise's id refutes it, whatever the judge ruled beside it: a ruling is the
   judge's word, a finding is what it found. Whatever repair it is filed for, too — a finding marked
   for a person names the premise as surely as one for an amender, and the survey is repaired
   before anyone is asked over it — so it is read through `named-ids`, never `refuted-ids`. A
   relation-honest finding names an id to say the design breaks it and :breaks does not list it:
   it argues the declared relation over a premise it takes as true, and refutes nothing. These
   rulings are the ONE reading of which premises a round refuted: the recommendation, the proceed,
   the stage's routing and the re-survey's narrowing all read them. `findings` are the judge's as it
   returned them (`normalize-findings`), before `routing-attributed`, `cite-paired` or
   `off-held-checks` rewrites any: a premise a finding names is refuted whatever check or route
   it is then filed under. A confirmation citing nothing it read is no
   confirmation, a refutation no finding names is the judge's word only, and a premise left
   without a ruling is unchecked — each said in its :reason, so a later round sees why it is asked
   again.

   A premise the judge itself ruled unchecked, saying why, is :out-of-reach: ruled as beyond what
   any reading of the code decides — a measurement, a production record, a past revision — as a
   subject only :unchecked is (`held-to-clauses`). No later round can confirm it, so no round owes
   it; the clearance carries it and the landing names it (`standing/of-design`). One ruled
   unchecked with no reason is not ruled out of reach, and is asked again."
  [raw premises findings]
  (let [by-id    (reduce (fn [acc e]
                           (let [id (when (map? e) (slug (:id e)))]
                             (if (or (str/blank? id) (contains? acc id)) acc (assoc acc id e))))
                         {} (if (sequential? raw) raw []))
        found    (into #{} (comp (remove #(or (:blocks %) (:unsettled %) (= :relation-honest (:check %))))
                                 (mapcat named-ids))
                       findings)]
    (mapv (fn [id]
            (let [e      (get by-id id)
                  ruling (keyword (str (:ruling e)))
                  reason (str/trim (str (:reason e)))
                  ev     (into [] (comp (map (comp str/trim str)) (remove str/blank?)) (:evidence e))]
              (cond
                (found id)
                {:id id :ruling :refuted
                 :reason (if (str/blank? reason) "a finding of this decision names it" reason)}

                (and (= :confirmed ruling) (seq ev))
                {:id id :ruling :confirmed :reason reason :checked-at ev}

                (= :confirmed ruling)
                {:id id :ruling :unchecked :reason "confirmed citing nothing it read"}

                (= :refuted ruling)
                {:id id :ruling :unchecked
                 :reason (str "ruled refuted with no finding naming it"
                              (when-not (str/blank? reason) (str ": " reason)))}

                (and (= :unchecked ruling) (not (str/blank? reason)))
                {:id id :ruling :unchecked :reason reason :out-of-reach true}

                (= :unchecked ruling)
                {:id id :ruling :unchecked :reason "the judge gave no reason"}

                :else
                {:id id :ruling :unchecked :reason "left without a ruling"})))
          premises)))

(defn- refuted-premise-ids
  "The premises `decision` refuted, in order: its :premise-rulings ruled :refuted (`premise-rulings`).
   Every reader of which premises a round refuted reads them here, never off the findings — whose
   check status and repair classification say how a defect is repaired, not whether the survey is
   wrong."
  [decision]
  (into [] (comp (filter #(= :refuted (:ruling %))) (map :id)) (:premise-rulings decision)))

(defn- mismatched
  "The ids of `ids` whose ruling in `ruled` (by id) disagrees with `breaks`, the ids :breaks lists:
   `[omitted overclaim]` — ruled breaks and not listed, and listed but ruled stands. An id not ruled
   is in neither."
  [ruled breaks ids]
  [(filterv #(and (= :breaks (get-in ruled [% :ruling])) (not (breaks %))) ids)
   (filterv #(and (= :stands (get-in ruled [% :ruling])) (breaks %)) ids)])

(defn- mentions
  "Every part of `x` that names `id` (`id-pattern`), as a sorted set of strings: a map carrying an
   :id — a claim, an element — whole, and of any other string the sentences that name it. Sentences
   rather than whole strings, because :shape is one paragraph and a rewrite of one sentence in it is
   not a rewrite of what it says about every id."
  [x id]
  (let [pat (id-pattern id)]
    (letfn [(walk [x]
              (cond (and (map? x) (contains? x :id)) (when (re-find pat (pr-str x)) [(pr-str x)])
                    (map? x)    (mapcat walk (vals x))
                    (coll? x)   (mapcat walk x)
                    (string? x) (filter #(re-find pat %) (str/split x #"(?<=[.;])\s+|\n+"))
                    :else       nil))]
      (into (sorted-set) (walk x)))))

(defn- baseline-statement
  "What `baseline` states about its id `id`: every claim, property, module, element or stratum it
   lists under that id, as a sorted set of strings."
  [baseline id]
  (let [m (:model baseline)]
    (into (sorted-set)
          (concat (keep #(when (= id (slug (:id %))) (pr-str %))
                        (concat (:claims m) (:elements m) (:load-bearing baseline) (:modules baseline)))
                  (keep #(when (= id (slug %)) id) (:strata baseline))))))

(defn- relation-prior
  "The previous decision's relation rulings, by id, each `{:ruling :reason :moved? bool}`: whether
   the record that ruling read moved under that id before the record being ruled on now. `then` and
   `now` are each `[design baseline]`; `rulings` the earlier decision's :relation-rulings.

   An id moved when the baseline's statement of it changed, when the design's text naming it changed
   (`mentions`, :breaks and the citation's bookkeeping aside), or when its :breaks membership moved
   AWAY from the earlier ruling. Moving toward it is the amender doing what that ruling asked, and is
   no ground for reversing it: counted as a move, every ruling an amender obeyed could be undone the
   next round for free, which is the ping-pong this exists to stop."
  [rulings [then then-baseline] [now now-baseline]]
  (let [text     #(-> (ws/unstamp %) (dissoc :supersedes) (update :baseline dissoc :breaks))
        listed   #(into #{} (map report/break-id) (get-in % [:baseline :breaks]))
        then-txt (text then)
        now-txt  (text now)
        then-in  (listed then)
        now-in   (listed now)]
    (into {}
          (for [{:keys [id ruling reason]} rulings]
            [id {:ruling ruling
                 :reason (str reason)
                 :moved? (boolean
                          (or (not= (baseline-statement then-baseline id) (baseline-statement now-baseline id))
                              (not= (mentions then-txt id) (mentions now-txt id))
                              (and (not= (contains? then-in id) (contains? now-in id))
                                   (not= (contains? now-in id) (= :breaks ruling)))))}]))))

(defn- relation-prior!
  "`relation-prior` for `design`, ruled on against `baseline`, from the newest decision of the
   current generation and the design it read. nil when there is none, or it ruled on no id: a
   decision of an earlier generation ruled on a design this generation's re-cut replaced."
  [project ws-id design baseline]
  (let [prior (in-current-generation project ws-id (ws/latest-entry project ws-id :design-decision))
        then  (when-let [n (:design-seq prior)] (ws/entry-at-seq project ws-id n))]
    (when (and then (seq (:relation-rulings prior)))
      (relation-prior (:relation-rulings prior)
                      [then (stages/cited-baseline [project ws-id] then)]
                      [design baseline]))))

(defn- held-to-prior
  "`decision` with every ruling that reverses `prior` (`relation-prior`) on an id the record did not
   move, and gives no :cause, replaced by the prior ruling — and the reversal not taken kept under
   :relation-reversals.

   The ruling is the judge's reading of a record, and a record that did not move cannot be read two
   ways by a judge with both readings in front of it. Taken, a reversal on an unmoved id is judge
   variance that `relation-held` turns into an amend round, and the next round's variance undoes it.
   Not taken, it is still recorded: a reversal is the judge's inconsistency, and a reader of the run
   is owed it."
  [decision prior]
  (let [unexplained (fn [{:keys [id ruling cause]}]
                      (when-let [p (get prior id)]
                        (and (not= ruling (:ruling p)) (not (:moved? p)) (str/blank? cause))))
        rulings     (:relation-rulings decision)
        reversed    (filterv unexplained rulings)
        already     (into #{} (map :id) (:relation-reversals decision))]
    (if (empty? reversed)
      decision
      (-> decision
          (assoc :relation-rulings
                 (mapv #(if (unexplained %)
                          (select-keys (assoc (get prior (:id %)) :id (:id %)) [:id :ruling :reason])
                          %)
                       rulings))
          (update :relation-reversals (fnil into [])
                  (comp (remove (comp already :id)) (map #(select-keys % [:id :ruling :reason])))
                  reversed)))))

(defn- relation-misread
  "The ids `breaks` lists that `decision`'s relation-honest reading says are absent from it: a
   sentence of the check's note, or of a finding filed under it, naming the id beside words of
   absence. Only when the check is broken — a held one claims no omission."
  [decision breaks]
  (when (some #(and (= :relation-honest (:check %)) (= :broken (:status %))) (:checks decision))
    (let [absent    #"(?i)\babsent\b|\bomit|\bmissing\b|\bnot (?:listed|named|included|under|in)\b|\bleaves? out\b|\black|does not (?:list|name|include)"
          sentences (->> (concat (keep #(when (= :relation-honest (:check %)) (:note %)) (:checks decision))
                                 (keep #(when (= :relation-honest (:check %)) (:claim %)) (:findings decision)))
                         (mapcat #(str/split (str %) #"(?<=[.;])\s+|\n+"))
                         (filter #(re-find absent %)))]
      (filterv (fn [id] (some #(re-find (id-pattern id) %) sentences)) breaks))))

(defn- mismatch-why
  "Why :breaks disagrees with the per-id rulings: the ids ruled breaks that it omits, the ids it lists
   that were ruled standing, and — when it omits some under a relation that admits no :breaks — that
   the repair is the move to :revisit."
  [omitted overclaim declared]
  (str "ruled per baseline id"
       (when (seq omitted)
         (str "; ruled breaks, absent from :breaks: " (str/join ", " omitted)))
       (when (seq overclaim)
         (str "; under :breaks, ruled standing: " (str/join ", " overclaim)))
       (when (and (seq omitted) (#{:extends :within} declared))
         (str "; :baseline :relation is " declared ", which admits no :breaks — listing"
              " them means moving the relation to :revisit, a change of the design's"
              " standing and not only of its list"))))

(defn- fold-mismatch
  "`findings` with the :breaks-vs-rulings mismatch on `omitted` and `overclaim` filed once per id.
   An id a relation-honest finding of the judge's already cites (`id-pattern` over its :cites) is
   added to the first such finding — its claim carries the mismatch, its evidence the judge's reason
   — because a second finding on the same id is one defect the amender reads as two. The ids no
   finding cites get one finding of their own."
  [findings ruled omitted overclaim declared]
  (let [findings (vec findings)
        cites?   (fn [f id] (and (= :relation-honest (:check f))
                                 (some #(re-find (id-pattern id) (str %)) (:cites f))))
        owner    (fn [id] (first (keep-indexed #(when (cites? %2 id) %1) findings)))
        by-owner (group-by owner (concat omitted overclaim))
        reasons  (fn [ids] (seq (keep #(when-let [r (:reason (ruled %))] (str % ": " r)) ids)))
        mismatch (fn [ids] (mismatch-why (filterv (set ids) omitted) (filterv (set ids) overclaim) declared))
        folded   (reduce-kv (fn [fs i ids]
                              (if (nil? i)
                                fs
                                (update fs i #(cond-> (update % :claim str
                                                              " — nido: :breaks does not match the per-id rulings — "
                                                              (mismatch ids))
                                                (reasons ids) (update :evidence (fnil into []) (reasons ids))))))
                            findings by-owner)
        alone    (get by-owner nil)]
    (cond-> folded
      (seq alone) (conj (cond-> {:check :relation-honest
                                 :cites (vec alone)
                                 :claim (str ":breaks does not match the per-id rulings — " (mismatch alone))}
                          (reasons alone) (assoc :evidence (vec (reasons alone))))))))

(defn- relation-held
  "`decision` held to its own per-id rulings on relation-honest, against the design's `:breaks`.

   An id it never ruled on is :relation-unruled, and stops the proceed as an :unruled claim does.
   Its own key, because the same id can also be a design element `rule` read — confirmed, :owed or
   :unruled there — and one list holding both questions cannot say which one an id left open. An id ruled `breaks` that :breaks omits, or named under :breaks and ruled
   `stands`, is relation-honest broken whatever the judge called the check — the ruling and the
   check are its two answers to one question, and the ruling is the one made id by id. A :proceed
   over such a mismatch becomes :amend. The mismatch on an id a relation-honest finding of the
   judge's already cites is folded into that finding (`fold-mismatch`); the ids none cites get one
   finding of their own, listing them and the judge's reasons.

   Rulings and :breaks agreeing, a relation-honest the judge broke for omitting an id :breaks already
   lists (`relation-misread`) keeps its status — what else it says is the judge's — but its note says
   the record lists the id, so the amender disputes the line rather than re-adding what is there.

   `subjects` empty — a design with no baseline relation, or a baseline naming no ids — leaves the
   decision as it is, and so does a relation-honest the judge could not derive: its rulings answer a
   check with no yardstick, and holding them would turn the :underivable it reported into :unruled.

   `declared` is the design's :baseline :relation. Only :revisit admits :breaks, so an id ruled
   `breaks` under :extends or :within cannot be repaired by listing it: the finding says the repair
   is the move to :revisit, which changes the design's standing and not only its list."
  [decision subjects breaks declared]
  (if (or (empty? subjects)
          (some #(and (= :relation-honest (:check %)) (= :underivable (:status %))) (:checks decision)))
    decision
    (let [ruled     (into {} (map (juxt :id identity)) (:relation-rulings decision))
          breaks    (into #{} (map report/break-id) breaks)
          ids       (mapv second subjects)
          unruled   (remove ruled ids)
          [omitted overclaim] (mismatched ruled breaks ids)
          wrong     (concat omitted overclaim)
          misread   (when (and (empty? wrong) (empty? unruled))
                      (relation-misread decision (filter breaks ids)))
          why       (mismatch-why omitted overclaim declared)
          check     {:check :relation-honest :status :broken :note why}
          checks    (if (some #(= :relation-honest (:check %)) (:checks decision))
                      (mapv #(if (= :relation-honest (:check %))
                               (update check :note (fn [n] (str (:note %) " — " n)))
                               %)
                            (:checks decision))
                      (conj (vec (:checks decision)) check))]
      (cond-> decision
        (seq unruled) (assoc :relation-unruled (vec unruled))
        (seq misread) (-> (assoc :relation-misread misread)
                          (update :checks
                                  (partial mapv #(if (= :relation-honest (:check %))
                                                   (update % :note str
                                                           " — nido: :baseline :breaks already lists "
                                                           (str/join ", " misread)
                                                           ", and every per-id ruling agrees with :breaks;"
                                                           " a line resting only on their absence is a misreading to dispute")
                                                   %))))
        (seq wrong)   (-> (assoc :checks checks)
                          (update :findings fold-mismatch ruled omitted overclaim declared))
        (and (seq wrong) (= :proceed (:recommend decision))) (assoc :recommend :amend)))))

(defn- judge-reading
  "How a record judge of round `kind` runs jj, ahead of every prompt `run-round!` sends. A judge
   reads the predecessor revision with jj unprompted; without the flag jj snapshots the working copy
   first, the read-only sandbox denies that lock write, and the claim it was reading for comes back
   unchecked for a reason that has nothing to do with the claim. First rather than last, because
   the prompts end on the list the judge's answer is drawn from.

   No REPL for the same reason: a judge handed a claim about runtime behaviour reaches for
   `clj-nrepl-eval`, which fails creating its temp file in the sandbox, and it then demoted a claim
   whose every clause it had held. What a claim only a running process could settle is differs: of
   a survey it is out-of-code; of a design (:design-decision) it is what the change will build, which
   its prompt rules owed."
  [kind]
  (str "Run every jj command with --ignore-working-copy (`jj --ignore-working-copy log …`,\n"
       "`jj --ignore-working-copy file show -r <rev> -- <path>`), or jj tries to snapshot\n"
       "the working copy and the read-only sandbox denies the lock write.\n\n"
       "No REPL is reachable from this review: `clj-nrepl-eval` and every other nREPL\n"
       "client fail in the read-only sandbox. Do not reach for one. Rule from the code"
       (if (= :design-decision kind)
         ".\n\n"
         ";\na claim only a running process could settle is unchecked, cause out-of-code.\n\n")))

(defn- usage-limit-line
  "`stages/usage-limited`'s map as the phrase a reader acts on: which limit, and when it resets."
  [{:keys [type resets-at]}]
  (str "usage limit" (when type (str " (" type ")"))
       (if resets-at (str ", resets " resets-at) ", no reset time given")))

(defn- run-round!
  "One read-only reviewer pass over a record — `:reviewer`, or codex, with
   codex's stand-in when codex has run out of quota (`launch/run-reviewer!`).
   Returns {:ok <json-string> :judged-by <map> :log-path <str>} or {:outcome <kw> :detail <str>} —
   never nil, and never throws. `:usage-limited` carries the limit as `:usage-limit`
   (`stages/usage-limited`): the amender, the warden and the fixers stop on the same status, and a
   judge the account refused is the same wait for the same reset. :judged-by is `launch/run-reviewer!`'s, naming a stand-in when one
   answered, and :log-path the stream of whoever did.

   The outcome is tagged rather than collapsed because a judgment surface cannot
   afford one confusion above all others: a round that never ran must not read
   like a round that ran and found nothing to say. Silence from a judge is
   evidence; silence from a missing binary is not, and a reader who cannot tell
   them apart draws the wrong conclusion from the same blank line.

   `:schema`, the schema's JSON text, replaces `kind`'s for a round whose answer is shaped by what it
   was shown; `kind` still names the parse. `:budget` is the judge's wall clock, the run's own.

   The prompt goes beside the answer as `<label>-prompt.txt`: the judge is handed it on stdin, so
   neither transcript holds it, and what a judge was told about grants and earlier asks is otherwise
   only re-derivable from the source at the machinery's revision."
  [{:keys [cwd run-id kind prompt label reviewer schema budget]}]
  (try
    (let [dir (cstate/run-dir run-id)
          _   (fs/create-dirs dir)
          ;; :label names the ARTIFACTS, :kind selects the schema and the parse.
          ;; They are the same thing for a one-shot round and must not be for a
          ;; loop: every iteration is the same :kind, and sharing a basename
          ;; would leave each round reading the previous round's answer after a
          ;; codex failure that wrote nothing.
          n   (or label (name kind))
          schema-path (str (fs/path dir (str n "-schema.json")))
          out-path    (str (fs/path dir (str n "-out.json")))
          log-path    (str (fs/path dir (str n ".log")))
          prompt      (str (judge-reading kind) prompt)]
      (spit schema-path (or schema (schemas kind)))
      (spit (str (fs/path dir (str n "-prompt.txt"))) prompt)
      (let [{:keys [exit judged-by unavailable timed-out lapsed stalled killed-on] ran-log :log-path :as launched}
            (launch/run-reviewer! {:reviewer reviewer :cwd cwd :schema-path schema-path
                                  :out-path out-path :log-path log-path
                                  :prompt prompt :budget budget
                                  :loop-launch (some-> launch/*loop-launch* (assoc :role :review-judge))})
            who   (name (:reviewer judged-by))
            limit (stages/usage-limited "judge" launched)
            ;; A judge stopped before it wrote anything leaves no log to send a reader to.
            see   (when (and ran-log (fs/exists? ran-log)) (str " — see " ran-log))]
        ;; :codex-failed names the outcome whichever reviewer ran: it is the
        ;; lanes' vocabulary for a judge that did not answer, and the detail is
        ;; where the reviewer is named. A judge its vendor would not run is
        ;; told apart, with the vendor's line verbatim — the wait or the login
        ;; it calls for is in that line and nowhere else — save one the
        ;; account's usage limit refused, whose wait the launch states as data.
        (cond
          ;; Before the others: a killed judge also exited non-zero and wrote nothing, and what
          ;; stopped it was the claim or the clock, which neither of those outcomes says.
          lapsed                      {:outcome :claim-lapsed
                                       :detail (str who " was stopped when the run's review claim"
                                                    " lapsed, not on its budget — "
                                                    (or (activity/lapse-cause) "the core refused its renewal")
                                                    see)}
          timed-out                   {:outcome :timed-out
                                       :detail (str (or stalled (launch/killed-line who killed-on))
                                                    see)}
          ;; Before :reviewer-unavailable, which a refused account also is: re-running before the
          ;; reset meets the same refusal, so the remedy is to wait, not to clear a vendor fault.
          limit                       {:outcome :usage-limited :usage-limit limit
                                       :detail (str who " was refused by the account's "
                                                    (usage-limit-line limit)
                                                    " — nothing was judged; re-run after the reset — see "
                                                    ran-log)}
          unavailable                 {:outcome :reviewer-unavailable
                                       :detail (str who " could not be run: " (:message unavailable))}
          (not (zero? exit))          {:outcome :codex-failed
                                       :detail (str who " exited " exit see)}
          (not (fs/exists? out-path)) {:outcome :no-output
                                       :detail (str who " wrote no answer to " out-path)}
          :else                       (cond-> {:ok (slurp out-path) :log-path ran-log}
                                        judged-by (assoc :judged-by judged-by)))))
    (catch Throwable t
      {:outcome :round-crashed :detail (or (ex-message t) (str (class t)))})))

(defn- judge-round!
  "`run-round!` over `round`, its answer naming who gave it. `run-round!` names whoever answered;
   anything bound in its place that does not is taken to be the reviewer `round` asked, because a
   judgement naming nobody pairs with nothing (`settled/independent?`)."
  [round]
  (let [result (run-round! round)]
    (cond-> result
      (and (:ok result) (nil? (:judged-by result)))
      (assoc :judged-by {:reviewer (or (:reviewer round) (launch/reviewer-for nil nil))}))))

(defn- judged
  "Apply `parse` to a round result, keeping the outcome tagged the whole way.
   An answer that will not parse is its own outcome — the judge spoke and was
   unusable, which is a different fact from the judge never speaking.

   A judgement — a parse carrying :format — keeps who answered as :judged-by, so a stand-in's
   ruling is appended and reported as the stand-in's. Its :unchecked keeps :tool-failure only where
   that judge's stream (`result`'s :log-path) shows a call of its denied or errored
   (`launch/tool-failed?`): the cause exempts a subject from its second reading and its amender, and
   a judge has claimed it for a refusal it only predicted. Every path that stream shows a file tool
   refused is kept as :refused-reads (`launch/refused-paths`), whatever the judge ruled.

   A parse that refused the answer by name (`parse-design-decision`'s :refused) is still
   :unusable-answer, carrying the rule as :refused and in :detail, and the refused judgement as
   :answer."
  [result parse]
  (if-let [json (:ok result)]
    (if-let [parsed (parse json)]
      (if-let [rule (:refused parsed)]
        (cond-> {:outcome :unusable-answer
                 :refused rule
                 :detail  (str "the answer was refused (" (name rule) "): "
                               (get-in refusal-rules [rule :broke])
                               (when (:message parsed) (str " — " (:message parsed))))}
          (:answer parsed) (assoc :answer (:answer parsed)))
      (let [{:keys [reviewer instead-of because executes?]} (:judged-by result)]
        ;; Only the shape the ledger's closed schema admits: an append it refuses is lost whole.
        (cond-> parsed
          (and (:format parsed) (keyword? reviewer))
          (assoc :judged-by (cond-> {:reviewer reviewer}
                              (boolean? executes?)  (assoc :executes? executes?)
                              (keyword? instead-of) (assoc :instead-of instead-of)
                              (string? because)     (assoc :because because)))

          (and (:format parsed) (some :tool-failure (:unchecked parsed))
               (not (launch/tool-failed? reviewer (:log-path result))))
          (update :unchecked #(mapv (fn [u] (dissoc u :tool-failure)) %))

          ;; Whatever it ruled: a read the judge was refused is a hole in the grant, not in the
          ;; claim, and a judge that worked around it may say nothing of it.
          (:format parsed)
          (as-> p (let [refused (launch/refused-paths reviewer (:log-path result))]
                    (cond-> p (seq refused) (assoc :refused-reads refused)))))))
      {:outcome :unusable-answer
       :detail "the answer did not satisfy what a round must return"})
    result))

(defn- judged-again
  "The design judge's decision over `round` asked `prompt`, parsed by `parse` (`judged`) — and,
   where the parse turned back a question it posed (`parse-design-decision`'s :question-unposed:
   one a stop could not ask as posed, a part of it citing the ledger by coordinate included),
   asked once more with what was wrong put first, so the judge rewrites the question rather than
   the run stopping on words it may not show. A second answer that is turned back again is the
   round's :unusable-answer."
  [round prompt parse]
  (let [r (judged (judge-round! (assoc round :prompt prompt)) parse)]
    (if (= :question-unposed (:refused r))
      (judged (judge-round! (assoc round :prompt
                                   (str "YOUR LAST ANSWER WAS TURNED BACK: a question it posed is not one the\n"
                                        "person may be asked as posed. Rewrite each one named, keeping its decision:\n"
                                        (:detail r) "\n\n" prompt)
                                   :label (str (:label round) "-reposed")))
              parse)
      r)))

(defn- contradicted-relation-ids
  "The ids of `subjects` whose ruling `decision` contradicts its own relation-honest reading: it
   called the check held, and ruled them so `breaks` does not match (`mismatched`). None unless the
   check was called held."
  [decision subjects breaks]
  (if (some #(and (= :relation-honest (:check %)) (= :held (:status %))) (:checks decision))
    (into [] cat (mismatched (into {} (map (juxt :id identity)) (:relation-rulings decision))
                             (into #{} (map slug) breaks)
                             (mapv second subjects)))
    []))

(defn- contradicted-relations-open
  "`decision` with the rulings that contradict its own held relation-honest
   (`contradicted-relation-ids`) taken off, so `relation-held` names those ids :relation-unruled,
   and the ids kept as :relation-contradicted. nido has no ground to prefer the check or the
   rulings; both are the judge's, so the ids are left open for the next round's judge."
  [decision subjects breaks]
  (let [ids (when (:format decision) (contradicted-relation-ids decision subjects breaks))]
    (if (empty? ids)
      decision
      (-> decision
          (assoc :relation-contradicted ids)
          (update :relation-rulings (partial filterv #(not ((set ids) (:id %)))))))))

(defn ^{:malli/schema [:=> [:cat :map :DeclaredElements] [:vector :string]]}
  unresolved-subjects
  "The subjects `record`'s claims are about that `listing` does not hold under the sort the record
   gives them, each once, in the order the claims name them. Empty when every subject resolves.

   Only a record written in the shared model has subjects to resolve. An older record read as
   claims still names things — a composition is about every module — but by the prose names its
   survey gave them, which no declaration was ever asked to hold, so it is judged as it always was.

   The SORT is part of resolving. A record describing `canvas.order/total` as a module where the
   declaration holds an operation by that id describes something the design does not declare, and
   a judge handed it would check a claim about the wrong thing. An id the listing holds more than
   once keeps every sort it is listed under, and resolves under any of them — keeping one row per
   id would drop the others silently, and a subject declared as exactly what the record says would
   read as undeclared.

   The strata a record names are subjects too, after its claims' — a record saying which levels it
   touches names levels the declaration has to hold, whether or not a claim is about them.

   Given the listing rather than reading it, so the round that reads it once can say why when it
   could not be read. A listing that is not `:listed` holds nothing, so nothing resolves against it."
  [record listing]
  (let [{:keys [elements claims]} (:model record)
        recorded (into {} (map (juxt :id :sort)) elements)
        declared (when (= :listed (:status listing))
                   (reduce (fn [m {id :id s :sort}]
                             (update m id (fnil conj #{}) (keyword (str/lower-case (name s)))))
                           {} (:elements listing)))]
    (into []
          (comp (distinct)
                (remove #(contains? (get declared % #{}) (recorded %))))
          (concat (mapcat :about claims) (:strata record)))))

(defn ^{:malli/schema [:=> [:cat :map :DeclaredElements] [:vector :string]]}
  misplayed-roles
  "The roles `record`'s model holds that `listing` declares as a Role with other players, in the
   order the model lists them. Empty when every declared role is played as recorded.

   A role's membership is authored twice — in the record a round judges and in the declaration
   the claim lives on in — and a judge checking a claim about a role whose two memberships differ
   checks it against players the design does not declare. Compared as sets: players have no
   order. A role the listing does not declare at all is `unresolved-subjects`' to name, not this;
   a listing that is not `:listed` declares no Role, so nothing here is misplayed against it."
  [record listing]
  (let [declared (when (= :listed (:status listing))
                   (into {} (keep (fn [{:keys [id sort refs]}]
                                    (when (= "role" (str/lower-case (name sort)))
                                      [id (set (:plays refs))])))
                         (:elements listing)))]
    (into []
          (comp (filter #(= :role (:sort %)))
                (filter #(contains? declared (:id %)))
                ;; A role written before players were authored has none to compare: its
                ;; absence is not an empty membership, and reading it as one stops a round
                ;; over a record that was reviewable before.
                (filter #(contains? % :plays))
                (remove #(= (set (:plays %)) (get declared (:id %))))
                (map :id))
          (get-in record [:model :elements]))))

(defn ^{:malli/schema [:function
                       [:=> [:cat :map :DeclaredElements] [:vector :map]]
                       [:=> [:cat :map :DeclaredElements [:set :string]] [:vector :map]]]}
  drifted-statements
  "A finding for each claim of `record` that `listing` declares under the same id with another
   statement, in the order the model lists them — compared as `bb nido:land:check` compares them
   (`design-check/claim-text`), so a mismatch the landing would refuse is found in the round that
   could first repair it. Empty when every declared claim states what the record does.

   A claim lives on in canvas/ as a Claim whose docstring is its statement. The two are authored
   apart, and a judge reads the record: drift in a claim no amendment touches stays invisible to it
   until some reading happens to open the declaration. Each finding is the
   amender's to repair in whichever of the two is wrong — the record's own claim, so it names no
   check. A claim the listing does not declare is no drift: an amendment may add one before its
   declaration, and the landing holds that apart. Each is marked :drift, which keys it apart from a
   refutation of the same claim (`design-finding-base-key`).

   A claim of `held` (`grant-held`) is one a person's grant holds at the record's text, so the only
   repair is canvas/'s, and its finding says so: a judge or amender reading the declaration as the
   design's own word would otherwise move the record to it, which is the person's to decide."
  ([record listing] (drifted-statements record listing #{}))
  ([record listing held]
   (let [declared (design-check/declared-claims listing)]
     (vec (for [{:keys [id statement]} (get-in record [:model :claims])
                :let [canvas (get-in declared [id :statement])]
                :when (and canvas (not= canvas (design-check/claim-text statement)))]
            {:claim-id id
             :claim    (str "[" id "] is declared in canvas/ with a docstring that is not its statement"
                            " here, and a landing refuses the two disagreeing. canvas/ declares: \""
                            canvas "\"; the record states: \"" (design-check/claim-text statement)
                            (if (contains? held id)
                              (str "\", the statement a person's grant holds. Bring canvas/ to the granted"
                                   " statement: that is the repair the grant allows, and the record's"
                                   " claim is not the amendment's to change.")
                              "\". Make them one statement, in whichever of the two is wrong."))
             :drift    true
             :cites    []})))))

(defn- generation-fixed
  "The current generation's defining elements as the design that fixed them states them —
   `{:seq <that design> :elements [{:id :hides}]}` — read within the span (`generation/fixing-design`,
   `generation/fixed-ids`); nil when nothing is fixed yet, when `design` is the fixing design itself,
   or when the ledger cannot be read. What `design` is judged against for a moved secret."
  [project ws-id design]
  (try
    (let [w     (ws/read-ws project ws-id)
          n     (some-> w generation/fixing-design)
          ids   (some-> w generation/fixed-ids)
          fixer (when (and n (seq ids) (not= n (:seq design))) (ws/entry-at-seq project ws-id n))]
      (when fixer
        {:seq      n
         :elements (into [] (comp (filter #(ids (:id %))) (map #(select-keys % [:id :hides])))
                         (get-in fixer [:model :elements]))}))
    (catch Throwable _ nil)))

(defn- newest-design
  "The newest :design of the current generation's span, read whole, or nil — the design a round
   reviews when none is named. Never one of an earlier generation: a re-cut's first round has
   nothing to review until its generation holds a design. Not the governing design, which a plan
   paused between phases holds at the design its close names while an amendment is reviewed."
  [project ws-id]
  (in-current-generation project ws-id (ws/latest-entry project ws-id :design)))

(defn- undeclared-subjects
  "Why a round over `record` launches no judge because of what its claims are about, or nil when
   nothing stops it. A claim about something the design does not declare is not one a judge can
   check, and the listing that says so is in reach before a judge is paid for.

   Only a project that declares a design is held to it. One that declares none writes the same
   model under element ids of its own, and its claims name the elements its record lists — which
   the append already holds them to — so there is no declaration left to resolve them against.

   Two outcomes, kept apart for the reason every outcome here is tagged: a subject the listing does
   not hold says something about the record, and a listing fukan could not produce says nothing
   about it. A record with no subject to resolve — every record from before the shared model —
   asks fukan nothing, so a round over one starts no JVM to learn nothing. The strata a record
   names are subjects whether or not any claim carries an :about, so a design naming a stratum the
   declaration lacks stops its round before any judge launches.

   A role the declaration plays differently stops the round under the first outcome, named apart
   from an undeclared subject: both say the record describes what the design does not declare.

   `listing` is the one a stage already read at this tree, when it read one; nil reads it here."
  [project worktree record listing]
  (when (or (seq (mapcat :about (get-in record [:model :claims]))) (seq (:strata record)))
    (let [listing (or listing (design-check/elements project worktree))]
      (case (:status listing)
        :unmodelled nil

        :undecidable
        {:outcome :declaration-unreadable
         :detail  (str "the declared design could not be listed at " worktree ": "
                       (:error listing))}

        (let [missing   (seq (unresolved-subjects record listing))
              misplayed (seq (misplayed-roles record listing))]
          (when (or missing misplayed)
            {:outcome :subjects-undeclared
             :detail  (str "the declared design at " worktree " "
                           (str/join "; "
                                     (cond-> []
                                       missing   (conj (str "holds no element of the recorded sort for: "
                                                            (str/join ", " missing)))
                                       misplayed (conj (str "declares other players for the roles: "
                                                            (str/join ", " misplayed))))))}))))))

(defn- stale-by
  "`; moved by operation <op> at <at>: <command>` for the newest operation since `worktree`'s stale
   copy was last updated (`layers/staleness`), or nil when the copy is not stale or the op log
   cannot be read."
  [worktree]
  (when-let [{:keys [op at args description]} (first (:moved-by (layers/staleness worktree)))]
    (str "; moved by operation " op (when at (str " at " at)) ": " (or args description))))

(defn- reading-for
  "What a judge about to read `worktree` would read `record` against: the tree's identity, and — in
   a project that declares a design, over a record whose claims name subjects — each declared
   element's identity, from a listing read once here and handed on, so resolving the record's
   subjects asks fukan nothing more.

   The tree is read FIRST. A declaration edited while the listing is read then moves the tree the
   round compares against as its judge returns, instead of pairing an old digest with a tree that
   already holds the new one.

   A tree with no identity, or one read from a stale copy's files (`settled/read-from-disk?`), is
   read again once the copy is healed (`tree/heal-stale!`). One with none keeps why under
   `:unreadable` — what `banking` tells the report — and on a stale copy, which operation since its
   last update rewrote it (`stale-by`), because nothing the run does names who."
  [project worktree record]
  (let [read    (settled/code-identity worktree)
        healing (when (or (nil? read) (settled/read-from-disk? read)) (tree/heal-stale! worktree))
        tree    (if (:healed healing) (settled/code-identity worktree) read)
        why     (when-not tree
                  (str (if (false? (:healed healing))
                         (:line healing)
                         (:unreadable (settled/tree-reading worktree)))
                       (stale-by worktree)))
        listing (when (and project (seq (mapcat :about (get-in record [:model :claims]))))
                  (design-check/elements project worktree))]
    {:listing listing
     :reading (cond-> {:code-identity      tree
                       :subject-identities (settled/subject-identities listing worktree)}
                why (assoc :unreadable why))}))

(defn- tree-moved
  "What a judge's round saw move, when the tree read as it launched (`before`) is not the one read as
   it returned (`after`): both identities, and the paths whose content differs between them when
   both listings are still held (`settled/moved-paths`) — so a person editing the live worktree can
   be told apart from an agent the loop launched. Nil when nothing moved, or no identity was read at
   launch, which is `banking`'s unreadable case and not a move.

   Two returns are not moves either, and say so instead of `:code-identity-after`: none read, as
   `:identity-after-unreadable` with `after-why`; and one read the other way from `before`, from a
   stale copy's files or from jj's listing (`settled/read-from-disk?`), as
   `:identity-after-incomparable` — the copy went stale, or was healed, while the judge read, and
   the two identities hash one tree differently."
  ([before after] (tree-moved before after nil))
  ([before after after-why]
   (when (and before (not= before after))
     (cond
       (nil? after)
       {:code-identity-before before
        :identity-after-unreadable (or after-why "no reason was recorded")}

       (not= (settled/read-from-disk? before) (settled/read-from-disk? after))
       {:code-identity-before before :code-identity-after after
        :identity-after-incomparable
        (if (settled/read-from-disk? after)
          "the working copy went stale while the judge read it, so the tree was read from its files"
          "the stale working copy was updated while the judge read it, so the tree was read from jj")}

       :else
       (let [paths (settled/moved-paths before after)]
         (cond-> {:code-identity-before before :code-identity-after after}
           paths (assoc :moved-paths paths)))))))

(defn- grounds-held
  "Of `subject-identities`, read as a judge launched at `before`, those still read the same as it
   returned at `after` (`settled/held-identities`) — what a round whose tree moved can still bank a
   confirmation on. Nil when nothing moved, or the two identities cannot be compared."
  [project code-cwd listing subject-identities before after]
  (when (and before after (not= before after)
             (= (settled/read-from-disk? before) (settled/read-from-disk? after)))
    (settled/held-identities subject-identities listing code-cwd (settled/moved-paths before after)
                             (if project (design-check/spec-dirs project) ["canvas"]))))

(defn- after-why
  "Why `after`, the identity read as a judge returned in `code-cwd`, is none — or nil when one was
   read, or none was read at launch either. Read again, so a reason is recorded only when that read
   still finds none."
  [before after code-cwd]
  (when (and before (nil? after))
    (:unreadable (settled/tree-reading code-cwd))))

(def ^:private provenance
  "What a baseline carries about where it came from rather than what it says of the area: the
   reader's stamps, the record it corrects, and the goal it cites."
  [:seq :at :supersedes :intent])

(defn- provenance-free [record] (apply dissoc record provenance))

(defn- last-verified
  "The newest baseline on `ledger` (`settled/ledger`) that a review found to hold and nobody
   retracted, with the newest such review, as {:baseline :review} — or nil."
  [{:keys [reviews baselines retractions]}]
  (let [retracted (into #{} (map #(get-in % [:retracts :seq])) retractions)
        holding   (fn [b] (last (filter #(and (= (:seq b) (:baseline-seq %)) (report/review-holds? %))
                                        reviews)))]
    (some (fn [b] (when-let [r (and (not (retracted (:seq b))) (holding b))]
                    {:baseline b :review r}))
          (rseq (vec baselines)))))

(defn- moved-since
  "How `record` differs from `verified`, for a round whose every subject is settled — so no
   surviving subject moved, and what can have is what settlement cannot see: a subject dropped, or a
   field no id names (:area, :bounded-by, :drift, :unknowns…). As `moved-block` reads it."
  [record verified]
  (let [was       (settled/subjects verified)
        is        (settled/subjects record)
        subjected #{:modules :load-bearing :health :model :shape :composition}
        a         (provenance-free record)
        b         (provenance-free verified)]
    {:from    (:seq verified)
     :dropped (vec (for [[id content] (sort-by key was) :when (not (contains? is id))] [id content]))
     :fields  (vec (sort (for [k (distinct (concat (keys a) (keys b)))
                               :when (and (not (subjected k)) (not= (get a k) (get b k)))]
                           k)))}))

(defn- carried-review
  "A sufficient review of `baseline` appended with no judge, restating `verified`'s: every subject
   is settled at this tree and nothing else in the record moved, so a judge would be asked nothing.
   :carried-from names the review a judge actually reached, across any number of carries."
  [baseline {:keys [review] v :baseline}]
  (let [from (or (:carried-from review) (:seq review))]
    {:format       :baseline-review
     :verdict      :sufficient
     :baseline-seq (:seq baseline)
     :reason       (str "Every subject is settled at this tree, and the record reads as entry " (:seq v)
                        " in all but where it came from, so the review at entry " from
                        " that found it sufficient stands for it; no judge was launched.")
     :carried-from from}))

(defn- ledger-of
  "The `[project ws-id]` a record run reads and writes, or nil: `opts`' `:ledger`, resolved once
   when the run started, and resolved from `:cwd` only for a run started without one. A run's
   config and a round's opts both carry the two keys, and are both read through this.

   Once, because resolving a session from a directory can answer nil mid-run — the registry
   being rewritten, a session restarting — and a run resolving it again per round would end
   :no-workstream on a workstream it had been judging, or judge one it then could not write its
   decision to."
  [opts]
  (if (contains? opts :ledger)
    (:ledger opts)
    (stages/project+ws-from-cwd (:cwd opts))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  relation-moved-under-ask
  "When `final`'s decision asks a person something and the newest design on its ledger declares
   another :baseline :relation than the design that decision judged: `{:was :now :seq}`, each side
   the citation's :relation and :breaks, :seq the newest design's entry. nil otherwise, and when the
   ledger cannot be read.

   An amender's only valid repair for an id ruled `breaks` under :extends or :within is the move to
   :revisit, which changes the design's standing. The ask was posed before that move, about scope;
   a person answering it unaware that the record's standing changed under it grants something
   nobody showed them."
  [final]
  (let [record (:record final)]
    (when (and (= :design-decision (:format record)) (not (str/blank? (str (:asks record)))))
      (try
        (when-let [[project ws-id] (ledger-of (:config final))]
          (let [judged (ws/entry-at-seq project ws-id (:design-seq record))
                newest (newest-design project ws-id)
                cited  #(select-keys (:baseline %) [:relation :breaks])]
            (when (and judged newest
                       (not= (get-in judged [:baseline :relation]) (get-in newest [:baseline :relation])))
              {:was (cited judged) :now (cited newest) :seq (:seq newest)})))
        (catch Exception _ nil)))))

(declare quotes-overlap?)

(defn- interface-cited?
  "Whether `finding` quotes `interface`, an element's :interface text, or cites the field by its
   label (`interface: …`, as the judge is shown it)."
  [interface finding]
  (boolean (some (fn [c] (or (re-find #"(?i)^\s*:?interface\s*:" c)
                             (quotes? c interface)
                             (quotes-overlap? c interface)))
                 (:cites finding))))

(defn- interface-marked
  "`review`, a :baseline-review, with each finding that refutes an element of `baseline` by
   quoting its :interface (`interface-cited?`) marked :refutes-interface. An element is judged on
   its :interface and on its readings, and only a refutation of the first is the enumeration
   `interface-running` counts: a level reading refuted twice says nothing about which members
   the element publishes."
  [review baseline]
  (let [interfaces (into {} (keep (fn [{:keys [id interface]}]
                                    (when (and id (seq (str interface))) [id (str interface)])))
                         (concat (:modules baseline) (get-in baseline [:model :elements])))]
    (if (or (empty? interfaces) (empty? (:findings review)))
      review
      (update review :findings
              (partial mapv (fn [f]
                              (if (some #(some-> (interfaces %) (interface-cited? f)) (refuted-ids f))
                                (assoc f :refutes-interface true)
                                f)))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  baseline-review!
  "Verify a baseline against the code. Returns the ledger record, or
   {:outcome <kw> :detail <str>} saying why there is none — never a bare nil, so
   a caller can always tell a skipped round from a failed one.

   `:baseline` names WHICH record to verify, and a loop must supply it. The
   newest entry is only the right answer for a one-shot round on a workstream
   with one baseline. A workstream can hold baselines of DIFFERENT areas — a narrow
   follow-up written beside the broad one it came out of — and a loop that
   re-reads `latest` repairs whichever was appended last, which need not be the
   one anybody asked about. It then cannot converge by construction: the design
   citing the other baseline is never answered however long it runs.

   The review carries `:code-identity` only when the tree read as the judge
   launched is the tree read as it returned. The judge reads the live tree, so
   that equality is all that ties its confirmations to code; a round that saw
   the tree move records none, and settles nothing (see `nido.review.settled`).

   `:settled` and the `:code-identity` they were settled at come from the stage
   that chose them; a caller passing neither settles nothing and reads the
   identity itself. So do the `:listing` the stage read and the
   `:subject-identities` in it, recorded beside the tree's identity only when
   the tree did not move — they are what a model claim is settled on in a
   project that declares a design, and only those the baseline's subjects rest on. Settled subjects
   are shown and are not checks; the review's ruling is held to its checks by `rule`, so a check the
   judge left without one is named under :unruled. `:prior` is what earlier runs found against
   the subjects it checks (`prior-findings-block`), `:running` the refutation runs before it
   (`spent-needs-block`), and `:refuted-with` every counterexample they were refuted with
   (`judge-refutations-block`). A round whose tree moved is still appended,
   settled subjects or not: its findings and its rulings on its own checks are a judgment of
   code, and only banking them forward needs the one tree it lacks — which the missing
   `:code-identity` withholds, except for subjects whose own elements did not move, whose
   `:subject-identities` it keeps (`grounds-held`). Such a round's review carries `:tree-moved` (`tree-moved`),
   which is the report's and not the ledger's: the caller takes it off before appending.

   Its claims' subjects are resolved against the declared design at the tree the
   judge reads before a judge is launched, and before either identity is read —
   see `undeclared-subjects`.

   A round whose every subject is settled owes its judge no ruling, and asks one only when the record
   moved where settlement cannot see — a subject dropped, a field no id names — against the last
   verified record on this workstream's ledger: its judge is asked whether the derivations still
   hold (`moved-since`). A record reading as that one in all but its provenance launches no judge,
   and is answered by the verdict that one reached (`carried-review`)."
  [{:keys [cwd code-cwd run-id label disputes baseline settled excluded listing subject-identities
           reviewer prior stale running refuted-with executed budget] :as opts}]
  (if-let [[project ws-id] (ledger-of opts)]
    (if-let [baseline (or baseline (ws/latest-entry project ws-id :baseline))]
      (if (baseline-round-worth-running? baseline)
        (or (undeclared-subjects project (or code-cwd cwd) baseline listing)
            (let [code-cwd (or code-cwd cwd)
                  settled  (or settled {})
                  ;; What the judge is not asked to check: the settled subjects, and what a
                  ;; narrowed round excludes (`narrowed-to`) — only the first are settled.
                  outside  (outside-checks settled excluded)
                  asked    (owed-rulings baseline outside)
                  verified (when (and (seq settled) (empty? excluded) (empty? asked))
                             (some->> (settled/ledger project ws-id) last-verified))]
              (if (and verified (:seq baseline)
                       (= (provenance-free baseline) (provenance-free (:baseline verified))))
                (carried-review baseline verified)
                (let [before   (if (contains? opts :code-identity)
                                 (:code-identity opts)
                                 (settled/code-identity code-cwd))
                      ;; A derivation round's prompt lists no clause, so it owes none.
                      owed     (if (derivation-round? outside asked) {} (clauses-owed baseline asked))
                      checks   (set (keys (apply dissoc (settled/subjects baseline) (keys outside))))
                      round    {:cwd code-cwd :run-id run-id :kind :baseline-review
                                :label label :reviewer reviewer :budget budget
                                :schema (baseline-review-schema owed)}
                      prompt   (baseline-prompt {:baseline baseline
                                                 :disputes disputes
                                                 :settled outside
                                                 :prior prior
                                                 :stale stale
                                                 :running running
                                                 :refuted-with refuted-with
                                                 :executed executed
                                                 :moved (some->> (:baseline verified)
                                                                 (moved-since baseline))
                                                 :stance (stages/read-stance project)})
                      result   (judged (judge-round! (assoc round :prompt prompt))
                                       #(some-> (parse-baseline-review % (:seq baseline))
                                                (interface-marked baseline)))
                      result   (cond-> result (:format result) (rule checks asked))
                      after    (settled/code-identity code-cwd)
                      one-tree (when (= before after) before)
                      rests-on (settled/rested-on baseline baseline)]
              (if-not (:format result)
                result
                (let [kept  (select-keys (if one-tree
                                           subject-identities
                                           (grounds-held project code-cwd listing subject-identities
                                                         before after))
                                         rests-on)
                      moved (tree-moved before after (after-why before after code-cwd))]
                  (cond-> (held-to-answer result owed)
                    one-tree    (assoc :code-identity one-tree)
                    (seq kept)  (assoc :subject-identities kept)
                    moved       (assoc :tree-moved moved))))))))
        {:outcome :nothing-to-check
         :detail "the baseline records no load-bearing property and no health observation"})
      {:outcome :no-record :detail "this workstream has no :baseline entry"})
    {:outcome :no-workstream :detail (str "cwd resolves to no nido session: " cwd)}))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :map] [:maybe :map]]}
  unverified-premise
  "Why this design cannot be judged yet, or nil when nothing stops it.

   What stops it is standing's to say — a retracted design or survey, a goal superseded or
   retracted, a survey re-surveyed after the design — and nido reads it out of its own ledger
   before it spends a judge on it.

   A survey no baseline round has reviewed is NOT one of them. It used to be: the order was
   `verify the baseline, then decide against it`, and the baseline loop paid to verify every claim
   of a survey before any design could be judged over it — 381 runs, a median 23 minutes each,
   most of its findings narrowings of claims no design rested on. The survey's claims a design
   rests on (`model/premises`) are checked by the design round itself now, and the landing waits on
   premises those rounds confirmed. The name is kept for the element the declared design calls it
   by.

   A design citing NO baseline is not gated either: there is no premise to check, the prompt says
   exactly that, and the round is judged on the design's own merits."
  [project ws-id design]
  (when (get-in design [:baseline :seq])
    (let [st (standing/of-design project ws-id design)]
      (when-not (:decidable? st)
        {:outcome (or (:reason (:blocked st)) :undecidable)
         :detail  (:detail (:blocked st))}))))

(defn- effective-design
  "`design` with its model laid over the model of the baseline it cites — what a round resolves
   subjects and roles over. A design restates nothing it keeps, so a role it carries unchanged from
   its baseline is still one its claims bind, and a declaration playing that role otherwise has to
   stop the round as surely as one playing a restated role. The design as written when either
   record carries no model. `ledger` is the `[project ws-id]` the design is on.

   What it does not keep is what its `:baseline :breaks` names: a revisit says which of the
   baseline's claims cannot survive it, and a claim the design removes — about code the change may
   well delete — is no part of what holds once it lands, nor a subject the declaration still owes.
   The same `model/effective` a fork derives its child's baseline by and a merge combines."
  [ledger design]
  (let [baseline (stages/cited-baseline ledger design)]
    (if (and (:model design) (:model baseline))
      (assoc design :model (model/effective (:model baseline) (:model design)
                                            (report/broken-ids design)))
      design)))

(defn- stratum-row? [row] (= "stratum" (some-> (:sort row) name str/lower-case)))

(defn- level-of
  "One declared stratum as the listing describes it: its vocabulary, its modules, the strata it rests
   on and those resting on it. nil for an id the listing holds as no stratum."
  [listing id]
  (let [strata (filter stratum-row? (:elements listing))]
    (when-let [row (some #(when (= id (:id %)) %) strata)]
      {:id         id
       :vocabulary (:doc row)
       :modules    (vec (get-in row [:refs :provided-by]))
       :rests-on   (vec (get-in row [:refs :rests-on]))
       :resting    (into [] (comp (filter #(some #{id} (get-in % [:refs :rests-on]))) (map :id)) strata)})))

(defn- touching
  "The parts of `design` that touch `level`: its elements that are the stratum or one of its modules,
   and its claims about any of them."
  [design {:keys [id modules]}]
  (let [ids    (into #{id} modules)
        {:keys [elements claims]} (:model design)]
    {:elements (filterv #(ids (:id %)) elements)
     :claims   (filterv #(some ids (:about %)) claims)}))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  stratum-prompt
  "The prompt for one stratum's judge. It is shown that level and nothing wider — its declared
   vocabulary, its modules, the strata it rests on and those resting on it — with the design's summary
   and the parts of it that touch the level, and asked the three questions only that level can answer.
   Read-only, like every record judge: it reads code to answer, and writes nothing."
  [{:keys [level design]}]
  (let [{:keys [id vocabulary modules rests-on resting]} level
        {:keys [elements claims]} (touching design level)]
    (str
     "You are ONE LEVEL of a codebase, judging a proposed change from where you sit. You are not\n"
     "deciding whether it should be built — another judge does that, and will read what you say as\n"
     "evidence. You answer only what this level can.\n\n"
     "THE LEVEL: " id "\n"
     "What it provides, as declared: " (str/replace (str vocabulary) #"\s+" " ") "\n"
     "Its modules: " (if (seq modules) (str/join ", " modules) "none listed") "\n"
     "It rests on: " (if (seq rests-on) (str/join ", " rests-on) "nothing declared") "\n"
     "Resting on it: " (if (seq resting) (str/join ", " resting) "nothing declared") "\n\n"
     "THE CHANGE: " (:summary design) "\n"
     "Shape: " (:shape design) "\n\n"
     "WHAT IT ASKS OF THIS LEVEL:\n"
     (if (or (seq elements) (seq claims))
       (str (bullets (concat (map #(str "[" (:id %) "] " (name (:sort %))
                                        (when-let [i (:interface %)] (str " — provides: " i)))
                                  elements)
                             (map #(str "[" (:id %) "] " (:statement %)) claims)))
            "\n\n")
       "  nothing of this level is named in the design's model; read its shape for what touches it\n\n")
     "ANSWER FOUR QUESTIONS OF THIS LEVEL, AND ONLY THIS LEVEL, IN THIS ORDER:\n"
     "  0. Is this a level at all? Name what the strata resting on it are written in — which of\n"
     "     its operations they compose. If nothing rests on it, is it the one level the program\n"
     "     is written at, or a feature split off that level? A helper everything calls, an output\n"
     "     sink the program emits into, or a cut made only to satisfy a dependency law is no\n"
     "     level, however clean its edges.\n"
     "  1. Can what the change needs from this level be built from what it already provides —\n"
     "     by combining its primitives — or does it need something new?\n"
     "  2. If it needs something new, does the design say why combining what the level provides\n"
     "     could not do? A level's vocabulary grows only for a stated reason.\n"
     "  3. Does each part the design places in this level belong here — or is it written in the\n"
     "     vocabulary of a level above, or does it reach past the level below?\n\n"
     "Verdict — the FIRST that holds: not-a-level (question 0 fails), misplaced (a part placed\n"
     "here belongs in another level), widens (it asks the level for something outside its\n"
     "vocabulary, unargued), or fits (the need is built from what the level provides, or it\n"
     "grows with a stated reason). Say why in the level's own terms, and cite the design's ids and\n"
     "the code you read. How the change will be cut into layers is not yours to judge.")))

(defn ^{:malli/schema [:=> [:cat :string :string] [:maybe :map]]}
  parse-stratum-reading
  "A stratum judge's JSON as the reading a decision records, or nil when its verdict is outside the
   closed four or it gives no reason."
  [json-str stratum]
  (try
    (let [m (json/parse-string json-str true)
          v (keyword (str (:verdict m)))]
      (when (and (#{:fits :widens :misplaced :not-a-level} v) (not (str/blank? (str (:reason m)))))
        {:stratum stratum :verdict v :reason (str (:reason m))}))
    (catch Exception _ nil)))

(defn- read-levels!
  "Read each declared stratum `design` names through a judge of its own, concurrently, before the
   deciding judge runs. Returns one `{:stratum :vocabulary :reading}` per named stratum the listing
   declares, in the design's order; a judge that did not answer leaves its outcome as the reading, so
   the round decides without it and says so. Nothing here writes."
  [{:keys [code-cwd run-id label reviewer design listing budget]}]
  (let [levels (keep #(level-of listing %) (:strata design))]
    (->> levels
         (mapv (fn [{:keys [id] :as level}]
                 (future
                   (let [n      (last (str/split id #"/"))
                         result (judged (run-round! {:cwd code-cwd :run-id run-id :kind :stratum-reading
                                                     :label (str (or label "design-decision") "-stratum-" n)
                                                     :reviewer reviewer :budget budget
                                                     :prompt (stratum-prompt {:level level :design design})})
                                        #(parse-stratum-reading % id))]
                     {:stratum    id
                      :vocabulary (:vocabulary level)
                      :reading    (if (:verdict result)
                                    result
                                    (cond-> {:stratum id :outcome (:outcome result)}
                                      (:detail result) (assoc :detail (:detail result))))}))))
         (mapv deref))))

(defn- decision-asked
  "The ids of `design` a decision round owes a ruling on: its claims `settled` does not name. Only
   the claims, because the prompt asks the judge to confirm claims by id and shows the elements and
   fields as what they are about."
  [design settled]
  (let [subjects (settled/subjects design)]
    (into #{} (filter #(some :about (subjects %))) (keys (apply dissoc subjects (keys settled))))))

(defn- reasked
  "The entry `decision`, an :ask whose questions are held to `asked` (`questions-carried`), poses
   again, or nil: `asked`, `answered`'s standing ask, when they share a question's id. Words and
   the claims a question is filed under drift from reading to reading, and the id does not. The
   chain's first entry, so every round posing one question names one seq. A standing decision that
   was no :ask stopped nobody, so an :ask after it puts its question for the first time."
  [[project ws-id] decision asked]
  (when (and project asked (= :ask (:recommend decision))
             (some (into #{} (map :id) (:questions asked)) (map :id (:questions decision))))
    (let [earlier (ws/entry-at-seq project ws-id (:seq asked))]
      (when (= :ask (:recommend earlier))
        (chain-head earlier)))))

(defn- question-number
  [id]
  (or (some-> (re-matches #"q(\d+)" (str id)) second parse-long) 0))

(defn- numbered
  "`qs` with every id not in `kept` replaced by the next `q<n>` after `taken`, the ids in use."
  [qs kept taken]
  (first (reduce (fn [[acc n] q]
                   (if (kept (:id q))
                     [(conj acc q) n]
                     [(conj acc (assoc q :id (str "q" (inc n)))) (inc n)]))
                 [[] (transduce (map question-number) max 0 taken)]
                 qs)))

(declare carry-pending questions-held)

(defn- applied-in-of
  "`s`'s :applied-in where it names a design entry `answers` (`answered`) holds on the judged
   design's chain (:design-entries), else nil: a settlement naming any other entry as carrying its
   answer's change is read as naming none, so it stays in the chain until a reconciling read
   accounts for it (`unapplied-settlements`). With no `answers` to hold it to, as recorded."
  [answers s]
  (when-let [a (:applied-in s)]
    (if-let [ds (:design-entries answers)] (when (ds a) a) a)))

(defn- questions-carried
  "`decision` with its questions held to `asked`, the standing ask (`answered`'s :asked) — or
   untouched when neither poses a question. `answers` is what its judge was shown (`answered`).

   Every question an ask poses has an id, `q<n>`, kept along one chain of asks: the judge is shown
   the standing ask's open ones by id and answers, per id, kept (in :questions under it) or settled
   (in :settled-questions). A settlement stands only when it names a person's entry the judge was
   shown (:answer) — an entry the loop wrote, or none, settles nothing — and is recorded as
   {:id :source :judge :settled-by <that entry> :by <the judge's words> :applied-in?}, :applied-in
   the design entry carrying the change that applies it, where the judge named one. An open
   question neither kept nor settled stays in the chain: carried in the standing ask's words, its id
   under :carried-questions, and its text appended to :asks — whichever reader dropped it, and
   whatever the decision recommends. A question with no open id gets a fresh one, and on a decision
   that re-poses a standing ask with ids it is named in :widens. A question with no open id that
   the judge named as one already answered (`answered-questions`) is settled by the entry that
   answered it, with :source :judge, and not posed again.

   A standing ask with no :questions — appended before asks carried ids — has nothing to hold the
   decision to, and its questions are numbered from q1.

   A judge's settlement an earlier decision made naming no design entry that carries its answer's
   change (`answers`' :pending-settlements) is still the chain's until a reconciling read accounts
   for it, so the decision carries it on under :settled-questions as it was recorded, unless the
   decision poses or settles that id itself (`carry-pending`)."
  [decision asked answers]
  (carry-pending (questions-held decision asked answers) answers))

(defn- carry-pending
  "`decision` with `answers`' :pending-settlements (`answered`) it neither poses nor settles appended
   to its :settled-questions, each {:id :source :judge :settled-by :by?}."
  [decision answers]
  (let [mine    (into #{} (map :id) (concat (:questions decision) (:settled-questions decision)))
        pending (into [] (comp (remove (comp mine :id))
                               (map #(cond-> {:id (:id %) :source :judge :settled-by (:settled-by %)}
                                       (:by %) (assoc :by (:by %)))))
                      (:pending-settlements answers))]
    (cond-> decision
      (seq pending) (update :settled-questions (fnil into []) pending))))

(defn- question-of-findings
  "`decision` with each person-bound finding's question held as the id, :question, of the
   question in `questions` (what the decision holds open) that puts it to the person — the identity
   its weight is carried by (`carried-weights`). `ids` reads a finding's question as the judge
   named it: its words (:asked-as, the judge's question it numbered) under the words, or the id
   nido gave it before the decision's ids were numbered (:question) under `[:id <that id>]`. Where
   `questions` is one question, a person-bound finding that names none is that one's. A finding
   naming a question `questions` does not hold has none."
  [decision ids questions]
  (let [held (into #{} (map :id) questions)
        only (when (= 1 (count questions)) (:id (first questions)))]
    (cond-> decision
      (seq (:findings decision))
      (update :findings
              (partial mapv (fn [f]
                              (let [named? (or (:asked-as f) (:question f))
                                    id     (if named?
                                             (or (get ids (:asked-as f)) (get ids [:id (:question f)]))
                                             only)]
                                (cond-> (dissoc f :asked-as :question)
                                  (and (:for-person f) (held id)) (assoc :question id)))))))))

(defn- questions-held
  "`questions-carried` before the pending settlements are carried on."
  [decision asked answers]
  (let [open     (vec (:questions asked))
        blank?   (str/blank? (str (:asks decision)))]
    (if (and blank? (empty? open))
      (-> (dissoc decision :questions :settled-questions) (question-of-findings {} []))
      (let [open-ids (into #{} (map :id) open)
            theirs   (person-entries answers)
            repeats  (answered-questions answers)
            settles? #(theirs (:answer %))
            said     (cond (seq (:questions decision)) (:questions decision)
                           blank?                      []
                           :else                       [{:id "" :text (str/trim (:asks decision))}])
            said     (mapv #(if-let [r (repeats (:id %))] (assoc % :repeats r) %) said)
            said     (mapv (fn [q] (if-let [same (some #(when (= (:text %) (:text q)) %) open)]
                                     (assoc q :id (:id same))
                                     q))
                           said)
            ;; Which open question each of the judge's own words keeps, before one kept twice is
            ;; folded into one: a finding numbered to either is that question's.
            kept-as  (into {} (keep #(when (open-ids (:id %)) [(:text %) (:id %)])) said)
            ;; One entry per open id: a judge that keeps one question twice still keeps one.
            said     (reduce (fn [acc q]
                               (if (and (open-ids (:id q)) (some #(= (:id q) (:id %)) acc)) acc (conj acc q)))
                             [] said)
            kept     (into #{} (comp (map :id) (filter open-ids)) said)
            settled  (reduce (fn [acc s]
                               (if (and (settles? s) (open-ids (:id s)) (not (kept (:id s)))
                                        (not-any? #(= (:id s) (:id %)) acc))
                                 (conj acc (cond-> {:id (:id s) :source :judge :settled-by (:answer s)}
                                             (not (str/blank? (str (:by s)))) (assoc :by (str (:by s)))
                                             (applied-in-of answers s) (assoc :applied-in (applied-in-of answers s))))
                                 acc))
                             [] (:settled-questions decision))
            gone     (into kept (map :id) settled)
            carried  (filterv #(not (gone (:id %))) open)
            ;; A fresh id is past every pending settlement's too, so a new question never takes the
            ;; id of one the chain still holds (`carry-pending`).
            own      (numbered said open-ids (concat (map :id open) (map :id (:pending-settlements answers))))
            ;; Each id the decision gave a question before its ids were numbered, as numbered.
            renum    (into {} (keep (fn [[a b]] (when-not (str/blank? (:id a)) [[:id (:id a)] (:id b)])))
                           (map vector said own))
            ;; A repeat of an answered question is settled by the entry that answered it.
            repeated (filterv #(and (:repeats %) (not (open-ids (:id %)))) own)
            own      (filterv #(not (some #{%} repeated)) own)
            settled  (into settled (map (fn [{:keys [id repeats]}]
                                          {:id id :source :judge :settled-by (:settled-by repeats)
                                           :by (str "repeats entry " (:seq repeats) "'s " (:id repeats))}))
                           repeated)
            questions (into own carried)
            widens   (when (seq open) (filterv (complement open-ids) (map :id own)))]
        (cond-> (-> decision
                    (dissoc :settled-questions :questions)
                    (question-of-findings (merge renum kept-as (into {} (map (juxt :text :id)) own)
                                                 (into {} (map (fn [id] [[:id id] id])) open-ids))
                                          questions))
          (seq questions) (assoc :questions questions)
          (seq settled) (assoc :settled-questions settled)
          (seq carried) (assoc :carried-questions (mapv :id carried)
                               :asks (str (when-not blank? (str (str/trim (:asks decision)) "\n\n"))
                                          "Still open from entry " (:seq asked)
                                          " — this reading neither asked it again nor named what settled it:\n"
                                          (str/join "\n" (map #(str "- " (:text %)) carried))))
          (seq widens)  (assoc :widens widens))))))

(def ^:dynamic *reconcile-round*
  "What a reconciling read is launched with — {:cwd :run-id :reviewer :budget :label}, the run's
   own — bound by the run that stops (`reconciled-stop`). Unbound, no read is launched and every
   reconciliation is :unreconciled."
  nil)

(defn- person-words
  "The person's entries `answers` (`answered`) carries as :words, as [{:seq :kind :text}] by seq, each
   once: what a reconciling read sets the run's questions against (`person-entries` the same set)."
  [{:keys [words]}]
  (->> words
       (filter :seq)
       (reduce (fn [m e] (update m (:seq e) #(or % e))) (sorted-map))
       vals
       (mapv (fn [{:keys [seq kind why]}] {:seq seq :kind kind :text (str/trim (str why))}))))

(defn- reconcile-prompt
  "What a reconciling read is told: the run's open `questions`, and the person's words in `answers`."
  [questions answers design-seq]
  (str "A design review run is about to stop and put its open questions to a person. Before\n"
       "anything reaches them, set every question below against what the person has ALREADY\n"
       "said. You decide, for each question, exactly one of:\n"
       "  settled — an entry of theirs below already answers it, written before or after the\n"
       "            question was posed. Name that entry (settled_by) and their words (by).\n"
       "            Where the design now carries the change applying that answer, name the\n"
       "            design entry carrying it (applied_in); the design judged is entry "
       design-seq ".\n"
       "  ordered — an entry of theirs decides the question as a change the design does not\n"
       "            yet carry. The amender applies it; the person is not asked. Name the entry.\n"
       "  kept    — still theirs to decide. Questions about the SAME decision are one kept\n"
       "            entry listing every id it merges. Name under asked_as the one of its ids\n"
       "            whose question, context and options the person is asked it in — the one\n"
       "            that states the decision best. You write none of your own words, and join\n"
       "            none: the person reads that one id's words as shown below.\n"
       "Judge by substance, not wording: an answer settles a question it shares no words with.\n"
       "Only the person's entries below settle or order a question; a design the review loop\n"
       "wrote is not their word. A question whether the design or the goal gives way — the\n"
       "intent entry below is the goal — is never settled or ordered by a design entry, even\n"
       "one of theirs: that design is one side of the conflict, not an answer to it. Only an\n"
       "entry of theirs that is not a design, saying which gives way, settles or orders it;\n"
       "else keep it. Account for every id exactly once.\n\n"
       "THE QUESTIONS:\n"
       (str/join (for [{:keys [id claim text context options]} questions]
                   (str "  " id (when-not (str/blank? (str claim)) (str " [" claim "]")) ": " text "\n"
                        (when-not (str/blank? (str context)) (str "      context: " context "\n"))
                        (branch-lines options))))
       (when-let [orders (seq (:orders-standing answers))]
         (str "\nALREADY ORDERED BY AN EARLIER STOP — each a question a stop read the person's answer as\n"
              "deciding, which the amender then applies without asking them. A question above about the\n"
              "SAME decision is that order come back, however it is worded now: settle it by that\n"
              "answer, naming the design entry that applies it (applied_in) where one is named, and do\n"
              "not keep it. Keep it only where it asks something that answer does not decide.\n"
              (str/join (for [{:keys [id answer text decision applied-in]} orders]
                          (str "  " id " at entry " decision ", ordered by entry " answer
                               (if applied-in (str ", applied in design entry " applied-in) ", not yet applied")
                               (when-not (str/blank? (str text)) (str ": " text)) "\n")))))
       "\nTHE PERSON'S WORDS, by entry:\n"
       (let [words (person-words answers)]
         (if (seq words)
           (str/join (for [{n :seq :keys [kind text]} words]
                       (str "  entry " n " (" (name kind) "): " (str/replace (str text) #"\n" "\n    ") "\n")))
           "  (none)\n"))))

(defn- kept-entry
  "One kept entry of a reconciling read's answer `k`, asked in the words of the one of its ids the
   read names under asked_as — `words-of` that id's question, its parts (`question-words`) taken
   whole: {:questions [<id>…] :claim :text :context? :options? :posed?}. The read writes no words
   and joins none; a merged entry is asked as one id's question, never as several's. Nil where it
   names no id it merges — an entry of one id is asked as that one."
  [k words-of]
  (let [slug #(str/trim (str/replace (str %) #"^\[|\]$" ""))
        ids  (mapv slug (:questions k))
        as   (let [a (slug (:asked_as k))]
               (cond (some #{a} ids)    a
                     (= 1 (count ids)) (first ids)))]
    (when as
      (merge {:questions ids :claim (not-empty (str/trim (str (:claim k))))}
             (select-keys (words-of as) question-words)))))

(defn- parse-reconciled
  "The reconciling read's answer `json` held to `questions` and the person's entries `theirs`: the
   reconciled set, or {:outcome :unreconciled :why} when it does not account for every question
   exactly once, or settles or orders one by an entry that is not the person's. A settlement's
   :applied-in that names no design entry `answers` holds on the chain is dropped (`applied-in-of`).
   A kept entry is asked in the words of the one of its ids the read names (`kept-entry`): the
   read names ids, never words of its own. A kept entry naming no id it merges is no set."
  ([json questions theirs design-seq] (parse-reconciled json questions theirs design-seq nil))
  ([json questions theirs design-seq answers]
  (try
    (let [m       (json/parse-string json true)
          ids     (mapv :id questions)
          slug    #(str/trim (str/replace (str %) #"^\[|\]$" ""))
          settled (mapv (fn [s] (cond-> {:id (slug (:id s)) :settled-by (:settled_by s)}
                                  (and (int? (:applied_in s)) (pos? (:applied_in s))) (assoc :applied-in (:applied_in s))
                                  (not (str/blank? (str (:by s)))) (assoc :by (str/trim (str (:by s))))))
                        (:settled m))
          ordered (mapv (fn [o] {:id (slug (:id o)) :answer (:answer o)}) (:ordered m))
          words-of (into {} (map (juxt :id identity)) questions)
          kept    (mapv #(kept-entry % words-of) (:kept m))
          named   (concat (map :id settled) (map :id ordered) (mapcat :questions (remove nil? kept)))
          why     (cond
                    (not= (sort named) (sort ids))
                    (str "it did not account for every question exactly once: named " (pr-str (vec named))
                         " of " (pr-str ids))
                    (some #(not (theirs (:settled-by %))) settled)
                    (str "it settled a question by an entry that is not the person's: "
                         (pr-str (vec (remove (comp theirs :settled-by) settled))))
                    (some #(not (theirs (:answer %))) ordered)
                    (str "it ordered a question by an entry that is not the person's: "
                         (pr-str (vec (remove (comp theirs :answer) ordered))))
                    (some #(and (:applied-in %) (> (long (:applied-in %)) (long design-seq))) settled)
                    "it named as applying an answer a design entry after the design judged"
                    (some nil? kept)
                    "it kept an entry asked as no id it merges"
                    (some #(or (empty? (:questions %)) (str/blank? (:text %))) kept)
                    "it kept a question with no id or no words")]
      (if why
        {:outcome :unreconciled :why why}
        ;; An :applied-in naming no design entry of the chain is read as naming none (`applied-in-of`).
        {:outcome :reconciled :kept kept :ordered ordered
         :settled (mapv #(if (applied-in-of answers %) % (dissoc % :applied-in)) settled)}))
    (catch Exception e
      {:outcome :unreconciled :why (str "its answer could not be read: " (or (ex-message e) (class e)))}))))

(defn ^{:malli/schema [:=> [:cat [:vector [:map [:id :string] [:claim [:maybe :string]] [:text :string]]]
                            :map
                            :int]
                       [:or
                        [:map {:closed true}
                         [:outcome [:= :reconciled]]
                         [:kept [:vector [:map [:questions [:vector :string]] [:claim [:maybe :string]] [:text :string]
                                          [:context {:optional true} :string]
                                          [:options {:optional true}
                                           [:vector [:map [:label :string] [:summary :string]
                                                     [:recommended? {:optional true} :boolean]]]]]]]
                         [:settled [:vector [:map [:id :string] [:settled-by :int] [:applied-in {:optional true} :int]]]]
                         [:ordered [:vector [:map [:id :string] [:answer :int]]]]]
                        [:map {:closed true}
                         [:outcome [:= :unreconciled]]
                         [:why :string]]]]}
  reconcile-asks
  "The one set of questions a design run puts to the person when it stops for them: every question
   its chain still holds (`questions`, each {:id :claim :text}), read against what the person has
   said (`answers`, `answered`), each settled, ordered to the amender as applying a person's answer,
   or kept — kept questions about one decision merged, each asked as the question one of its ids'
   judge posed: :text the question, :context what answering it needs, :options its branches with
   the recommended one marked (`kept-entry`), the read naming whose words are asked and writing
   none of its own. Each question given carries those parts as posed (`question-words`).

     {:outcome :reconciled :kept [{:questions [<id>…] :claim :text :context? :options? :posed?}]
                          :settled [{:id :settled-by :applied-in? :by?}] :ordered [{:id :answer}]}

   A settlement names the person's entry that answers the question (:settled-by) and, where the
   design now carries the change applying it, the design entry carrying it (:applied-in, at most
   `design-seq`, and read as absent unless it is a design entry of the chain: `applied-in-of`); an order names the answer it applies. Only the person's entries
   (`person-entries`) settle or order one. A read that yields no such set — none launched, none
   answering, or an answer that does not account for each question once — is
   {:outcome :unreconciled :why}, never thrown, and carries no question: the stop decides what
   follows (`reconciled-stop`). No question, nothing to read: an empty reconciled set."
  [questions answers design-seq]
  (if (empty? questions)
    {:outcome :reconciled :kept [] :settled [] :ordered []}
    (let [theirs (person-entries answers)
          round  *reconcile-round*]
      (if-not round
        {:outcome :unreconciled :why "no reconciling read was launched"}
        (let [result (run-round! (assoc round :kind :reconcile-asks
                                        :prompt (reconcile-prompt questions answers design-seq)
                                        :schema (schemas :reconcile-asks)))]
          (if-let [json (:ok result)]
            (parse-reconciled json questions theirs design-seq answers)
            {:outcome :unreconciled
             :why     (str "the reading did not answer: " (name (or (:outcome result) :no-output))
                           (when (:detail result) (str " — " (:detail result))))}))))))

(defn- question-claim
  "The claim a question of `decision` is about, for the reconciling read: the one claim its
   :asks-about names, else the one claim its person-bound findings are filed under, else nil."
  [decision]
  (let [one #(when (= 1 (count %)) (first %))]
    (or (one (distinct (map (comp first clause-ref) (:asks-about decision))))
        (one (into [] (comp (filter :for-person) (keep (comp not-empty str :claim-id)) (distinct))
                   (:findings decision))))))

(defn- posed-questions
  "The questions `decision` holds open: its :questions, or — a decision whose judge posed its :asks
   whole, with no numbered question — that text as its one question, q1. None once its asks are
   settled."
  [decision]
  (cond
    (:asks-settled decision)                  []
    (seq (:questions decision))               (vec (:questions decision))
    (str/blank? (str (:asks decision)))       []
    :else                                     [{:id "q1" :text (str/trim (str (:asks decision)))}]))

(defn- unapplied-settlements
  "The settlements `decision`'s judge made (:source :judge) naming no design entry that carries the
   answer's change (:applied-in) — its own, and those it carries on from earlier decisions
   (`carry-pending`) — each as the question it took out of the chain, whole in the parts the standing
   ask in `answers` (`answered`) or the decision that posed it (:pending-settlements) posed it in
   (`question-words`), else as the person's words it cited.

   The judge is offered keep or settle, never order: an answer that decides a change the design
   does not yet carry it can only settle, and settled there it reaches neither the reconciling read
   nor the amender — the next run stops at entry over the one question left, and the change the
   answer ordered is never made. Such a settlement rests on a design change it names no entry for,
   so it does not stand on its own; the stop reconciles it with the rest of the chain."
  [decision answers]
  (let [posed (into {} (comp (filter #(not (str/blank? (str/trim (str (:text %))))))
                             (map (juxt :id #(select-keys % question-words))))
                    (concat (:pending-settlements answers) (get-in answers [:asked :questions])))]
    (into [] (keep (fn [{:keys [id source applied-in settled-by by]}]
                     (when (and (= :judge source) (not (applied-in-of answers {:applied-in applied-in}))
                                (not (str/blank? (str id))))
                       (merge {:id id}
                              (or (posed id)
                                  {:text (str "What the person said at entry " settled-by
                                              (when-not (str/blank? (str by)) (str ": " by)))})))))
          (:settled-questions decision))))

(defn- chain-questions
  "Every question `decision`'s chain still holds, as `reconcile-asks` takes them — with, given the
   run's `answers`, each judge's settlement that names no change carrying it (`unapplied-settlements`),
   which the reconciling read settles, orders to the amender or keeps."
  ([decision] (chain-questions decision nil))
  ([decision answers]
   (let [claim  (question-claim decision)
         posed  (posed-questions decision)
         posed? (into #{} (map :id) posed)]
     (mapv (fn [q] (merge {:id (:id q) :claim claim} (select-keys q question-words)))
           (into posed (remove (comp posed? :id)) (unapplied-settlements decision answers))))))

(defn- reconciled-record
  "`decision` as the stop's reconciled set `r` leaves it: :questions the kept ones, one per kept
   entry under its first id, :kept-claims the claims they are about (what `ledger-asked` still
   holds of it) and :question-claims each kept question's claim by its id, where the read named
   one, so a later settlement of that question releases its claim alone; :settled-questions with the read's settlements, :source :reconciled;
   :ordered-questions every question it ordered, kept on the decision until an appended amendment
   accounts for them (`ordered-owed`) — whether the stop goes back to amend or ends, since an
   amender that fails, is limited or changes nothing applies none. A set keeping nothing marks the
   decision :asks-settled, its :asks saying what became of them; one keeping any never is, whatever
   the decision said before. A judge's settlement of a question
   `chain` re-reads (`unapplied-settlements`) gives way to what the read made of it."
  [decision {:keys [kept settled ordered]} chain]
  (let [text-of (into {} (map (juxt :id :text)) chain)
        decision (let [ss (filterv #(not (and (= :judge (:source %)) (text-of (:id %))))
                                   (:settled-questions decision))]
                   (if (seq ss) (assoc decision :settled-questions ss) (dissoc decision :settled-questions)))
        kept-qs (mapv (fn [{:keys [questions] :as k}] (merge {:id (first questions)} (select-keys k question-words)))
                      kept)
        settled (mapv #(cond-> {:id (:id %) :source :reconciled :settled-by (:settled-by %)}
                         (:by %)         (assoc :by (:by %))
                         (:applied-in %) (assoc :applied-in (:applied-in %)))
                      settled)
        ordered (mapv #(cond-> {:id (:id %) :answer (:answer %)}
                         (text-of (:id %)) (assoc :text (text-of (:id %))))
                      ordered)]
    ;; Everything that says what the decision still asks is the set's to say, :asks-settled with
    ;; the rest: carried over from a decision an earlier stop settled, it would hide the questions
    ;; this set keeps from every reader of standing asks (`posed-questions`, `answered`).
    (cond-> (dissoc decision :questions :carried-questions :widens :kept-claims :question-claims
                    :asks-settled)
      (seq kept-qs) (assoc :questions kept-qs
                           :asks (str/join "\n\n" (map :text kept-qs)))
      (seq kept)    (assoc :kept-claims (into [] (comp (keep :claim) (remove str/blank?) (distinct)) kept))
      (some #(not (str/blank? (str (:claim %)))) kept)
      (assoc :question-claims (into (sorted-map)
                                    (keep (fn [{:keys [questions claim]}]
                                            (when-not (str/blank? (str claim)) [(first questions) (str claim)])))
                                    kept))
      (seq settled) (update :settled-questions (fnil into []) settled)
      (seq ordered) (assoc :ordered-questions ordered)
      (and (empty? kept-qs) (not (str/blank? (str (:asks decision)))))
      (assoc :asks-settled true
             :asks (str "Nothing is left to ask: "
                        (str/join ", " (remove nil? [(when (seq settled) (str (count settled) " question(s) settled by the person's answers"))
                                                     (when (seq ordered) (str (count ordered) " ordered to the amender as their answers say"))]))
                        ".")))))

(defn- asking-record
  "`rec` as recorded by a stop that puts questions to the person — `texts` theirs: a decision that
   would proceed (`report/proceeds?`) is recorded as the :ask it ends on, so appending it clears no
   design the run is still asking about (`one-reconciled-ask`). Any other decision as it is."
  [rec texts]
  (if (report/proceeds? rec)
    (assoc rec :recommend :ask
           :asks (if (str/blank? (str (:asks rec))) (str/join "\n\n" texts) (:asks rec)))
    rec))

(defn- all-kept
  "A reconciled set keeping every question of `chain` as it stands — what two reads yielding no set
   put to the person (`one-reconciled-ask`), each its own entry."
  [chain]
  {:kept    (mapv (fn [{:keys [id claim] :as q}] (merge {:questions [id] :claim claim} (select-keys q question-words)))
                  chain)
   :settled []
   :ordered []})

(defn- ordered-findings
  "The amender's findings for questions a stop ordered to it — `ordered`, each {:id :answer :text?} —
   each the change the person's answer at :answer orders, filed under `claim` where one is known."
  [ordered claim]
  (mapv (fn [{:keys [id answer text]}]
          (cond-> {:claim     (str "Apply the person's answer at entry " answer " to the question it settles"
                                   (when text (str ": " text))
                                   ". Declare each clause you change for it under the design's :held-changes as"
                                   " {:clause \"<claim>#<n>\" :as :applies-answer :answer " answer "}: a question"
                                   " still open over the claim holds back any change not declared under :held-changes, and a"
                                   " :keeps-meaning declaration counts only on a clause a grant holds")
                   :cites     [(str "entry " answer " — the person's answer, which orders this change (" id ")")]
                   :claim-ids (if claim [claim] [])
                   :disputed-n 0}
            claim (assoc :claim-id claim)))
        ordered))

(def ^:private unreconciled-note
  "What an unreconciled stop's :summary says of its questions: what the person should know before
   answering them, never why the run stopped or which run it was."
  (str "These questions were not checked against what you have already answered, so one may repeat"
       " a question you answered, or two may ask one decision."))

(defn- stop-blocker
  "The one blocker a design run `run-id` appends when it stops at `decision`, the entry `n`: one
   question per kept entry, each asked by its own one sentence (:text), its branches as :options
   (the recommended one marked) and its :context what the person reads under it — one question's
   beside :needs, top-level, where the gate offers them as picks; several questions' on each
   :questions entry. `summary`, the reviewed design's own :summary or its restatement
   (`pose-the-rest`), opens the :summary, the context the questions share; an `unreconciled?`
   stop's note that its questions were not checked against the person's earlier answers follows,
   and a one-question stop's context after it. Nothing shown names the run, its round, a ledger
   entry or a question id, or says why the run stopped: those stay on :design-ask, for tooling.
   `ordered` rides along there."
  [decision n run-id summary kept ordered unreconciled?]
  (let [qs  (mapv #(select-keys % [:questions :text :context :options]) kept)
        one (when (= 1 (count qs)) (first qs))]
    (cond-> {:format  :blocker
             :summary (str/join "\n\n" (remove str/blank?
                                               [(str/trim (str summary))
                                                (when unreconciled? unreconciled-note)
                                                (some-> (:context one) str/trim)]))
             :after   (str "Your answer is recorded on the ledger; the next design review run reads it"
                           " before it judges or amends again.")
             :design-ask (cond-> {:run-id (str run-id) :decision-seq n :questions (mapv :questions qs)}
                           (seq ordered) (assoc :ordered-questions (vec ordered)))}
      one                    (assoc :needs (str/trim (str (:text one))))
      (seq (:options one))   (assoc :options (vec (:options one)))
      (< 1 (count qs))       (assoc :questions (vec (map-indexed
                                                     (fn [i {:keys [text context options]}]
                                                       (cond-> {:id (str "q" (inc i)) :question (str/trim (str text))}
                                                         (not (str/blank? (str context))) (assoc :context (str/trim (str context)))
                                                         (seq options) (assoc :options (vec options))))
                                                     qs)))
      unreconciled?          (assoc :unreconciled true))))

(defn- append-stop-blocker!
  "Append `blocker` to `ledger`, returning its seq, or nil when it could not be written — the
   refusal said on stderr, since a stop whose blocker is not written has asked no one. Never throws."
  [[project ws-id] blocker]
  (when project
    (try (ws/append-entry! project ws-id {:kind :blocker} (pr-str blocker))
         (catch Exception e
           (binding [*out* *err*]
             (println (str "design-loop: the stop's blocker was not written to " ws-id " — " (ex-message e))))
           nil))))

(defn- reconcile-twice
  "`reconcile-asks` over `questions`, read once more when the first read yields no set: the first
   reconciled set, or the second read's :unreconciled carrying both reads' :why."
  [questions answers design-seq round]
  (let [read #(binding [*reconcile-round* (some-> round (update :label str "-" %))]
                (reconcile-asks questions answers design-seq))
        r1   (read 1)]
    (if (= :reconciled (:outcome r1))
      r1
      (let [r2 (read 2)]
        (if (= :reconciled (:outcome r2))
          r2
          {:outcome :unreconciled :why (str "first read: " (:why r1) "; second read: " (:why r2))})))))

(def ^:dynamic *pose-round*
  "What a stop's posing judge is launched with — {:cwd :run-id :reviewer :budget :label}, the run's
   own — bound by the run that stops, as `*reconcile-round*` is. Unbound, no posing judge is
   launched, and a stop holding words no judge posed asks no one (`pose-the-rest`)."
  nil)

(defn- unposed?
  "Whether `q`, a question a stop is about to ask, is in words no design judge posed under the
   decision parse's rule: not marked :posed (an amend stage's line, a held clause's question, a
   settlement's words, a question recorded before the rule), or breaking that rule now
   (`report/posed-question-problems`)."
  [q]
  (or (not (:posed q)) (boolean (seq (report/posed-question-problems q)))))

(defn- summary-unposed?
  "Whether a design's `summary` may not open what a stop shows: blank, or citing the ledger by
   coordinate (`report/shown-problems`)."
  [summary]
  (or (str/blank? (str summary)) (boolean (seq (report/shown-problems summary)))))

(defn- pose-prompt
  "What a stop's posing judge is told: the design reviewed, the questions `qs` to pose — each
   {:id :text :context? :options?} as they reached the stop — and, `restate?`, that the design's
   summary is to be restated. `turned-back`, the first attempt's failure, where this is the second."
  [design qs restate? turned-back]
  (str (when turned-back
         (str "YOUR LAST ANSWER WAS TURNED BACK: " turned-back "\n\n"))
       "A design review run is about to stop and ask a person to decide. The questions below\n"
       "reached the stop in words no design judge posed for a person — an amender's note, a\n"
       "held clause, a settlement, an older record. Pose each one for the person, keeping its\n"
       "decision, in its parts:\n"
       "  text    — the question itself: ONE sentence stating the decision in plain terms, at\n"
       "            most 240 characters, ending in '?'. Restate a long one; never defer it.\n"
       "  context — what answering it needs that the sentence does not say; empty if nothing.\n"
       "  options — its branches, the distinct answers the person picks between: two to "
       report/authoring-branch-cap ",\n"
       "            each a label stating the answer, a summary of what taking it means and its\n"
       "            consequence, recommended true on the one the words below support. Keep every\n"
       "            alternative and every cost the words below state. Empty only when the\n"
       "            answers are genuinely open.\n"
       "SHOWN WORDS — " report/shown-words-rule "\n"
       "Answer each question by its id, as shown.\n"
       (if restate?
         (str "\nThe design's summary below cites the ledger or is missing: restate it under\n"
              "summary as the context the questions share — what the design commits to\n"
              "(SHOWN WORDS).\n")
         "\nLeave summary as the empty string.\n")
       "\nTHE DESIGN:\n  summary: " (str/trim (str (:summary design))) "\n"
       (when-not (str/blank? (str (:shape design))) (str "  shape: " (str/trim (str (:shape design))) "\n"))
       "\nTHE QUESTIONS:\n"
       (str/join (for [{:keys [id text context options]} qs]
                   (str "  " id ": " text "\n"
                        (when-not (str/blank? (str context)) (str "      context: " context "\n"))
                        (branch-lines options))))))

(defn- parse-posed
  "The posing judge's answer `json` held to the ids it was asked to pose, `ids`, and, `restate?`,
   to restating the design's summary: {:questions {<id> <posed question>} :summary s?}, every
   question held to the decision parse's rule (`posed-question`, `report/posed-question-problems`),
   or {:why} naming what it broke."
  [json ids restate?]
  (try
    (let [m       (json/parse-string json true)
          posed   (into {} (keep (fn [q] (when-let [p (posed-question q)] [(:id p) p])))
                        (when (sequential? (:questions m)) (:questions m)))
          missing (remove posed ids)
          broken  (keep (fn [id] (when-let [ps (seq (some-> (posed id) report/posed-question-problems))]
                                   (str id ": " (str/join "; " ps))))
                        ids)
          summary (str/trim (str (:summary m)))]
      (cond
        (seq missing) {:why (str "it posed no question for " (str/join ", " missing))}
        (seq broken)  {:why (str/join " | " broken)}
        (and restate? (summary-unposed? summary))
        {:why (str "its summary is blank or cites the ledger — " (str/join ", " (report/shown-problems summary)))}
        :else         (cond-> {:questions (select-keys posed ids)}
                        restate? (assoc :summary summary))))
    (catch Exception e {:why (str "its answer could not be read: " (or (ex-message e) (class e)))})))

(defn- same-words?
  "Whether the kept entries `a` and `b` ask the same questions in the same words — whether a stop's
   posing left every question as it reached the stop, :posed aside."
  [a b]
  (= (map #(select-keys % [:questions :text :context :options]) a)
     (map #(select-keys % [:questions :text :context :options]) b)))

(defn- with-posed-words
  "`decision`, every question of which a stop asks as one entry of `kept`, with each question in the
   words the stop asks it (`pose-the-rest`), and nothing else changed — its :asks, the judge's own,
   included. A decision that posed its :asks whole holds it as its one question, q1."
  [decision kept]
  (let [words (into {} (map (juxt (comp first :questions) #(select-keys % question-words))) kept)
        qs    (or (not-empty (:questions decision)) (posed-questions decision))]
    (if (same-words? kept (mapv (fn [q] (merge {:questions [(:id q)]} (select-keys q question-words))) qs))
      decision
      (assoc decision :questions (mapv (fn [q] (merge (apply dissoc q question-words) (words (:id q) (select-keys q question-words))))
                                       qs)))))

(defn- pose-the-rest
  "What a design run's stop asks, every word of it posed by a design judge: `kept`, the entries the
   stop is about to ask ({:questions [<id>…] … question-words}), and the context they share, the
   reviewed `design`'s :summary. Each entry in words no judge posed under the decision parse's rule
   (`unposed?`), and a summary breaking it (`summary-unposed?`), is posed by a design judge
   (`*pose-round*`) under that same rule; one whose answer breaks it is asked once more.
   {:kept :summary} — the entries and the summary as the stop asks them — or {:unposed {:questions
   [<text>…] :summary? :why}} when two answers did not pose them, or no judge was launched: the stop
   writes no blocker, and the run ends failed, naming them."
  [design kept]
  (let [summary  (str/trim (str (:summary design)))
        restate? (summary-unposed? summary)
        key-of   (comp first :questions)
        need     (filterv unposed? kept)
        round    *pose-round*]
    (if (and (empty? need) (not restate?))
      {:kept kept :summary summary}
      (let [qs     (mapv #(assoc (select-keys % question-words) :id (key-of %)) need)
            ids    (mapv :id qs)
            ask    (fn [n turned-back]
                     (if-not round
                       {:why "no posing judge was launched"}
                       (let [res (run-round! (assoc round :kind :pose-questions
                                                    :label (str (:label round) "-" n)
                                                    :prompt (pose-prompt design qs restate? turned-back)
                                                    :schema (schemas :pose-questions)))]
                         (if-let [json (:ok res)]
                           (parse-posed json ids restate?)
                           {:why (str "the posing judge did not answer: " (name (or (:outcome res) :no-output))
                                      (when (:detail res) (str " — " (:detail res))))}))))
            r1     (ask 1 nil)
            r      (if (:why r1)
                     (let [r2 (ask 2 (:why r1))]
                       (if (:why r2) {:why (str "first: " (:why r1) "; second: " (:why r2))} r2))
                     r1)]
        (if (:why r)
          {:unposed (cond-> {:questions (mapv :text need) :why (:why r)}
                      restate? (assoc :summary summary))}
          {:kept    (mapv (fn [k] (if-let [p (get (:questions r) (key-of k))]
                                    (merge (apply dissoc k question-words) (dissoc p :id))
                                    k))
                          kept)
           :summary (if restate? (:summary r) summary)})))))

(defn- with-held-rulings
  "`decision` with the judge's rulings on `design`'s declared held changes (`held-change-decls`) made
   what they decide (`held-changes-declared-and-judged`): a declaration refuted is a finding for the
   amender to put the clause back as granted, never a question; one ruled to alter what the person
   granted is a finding for the person, weighed as ruled (invalidating where unweighed) and asked;
   one left without a ruling is :unruled, which stops a proceed. A ruling on no declaration is
   dropped, and a clause ruled twice keeps its first ruling — weighed the heavier of the two where
   both say it alters the grant. Untouched when `design` declares none."
  [decision design]
  (let [decls (held-change-decls design)]
    (if (or (empty? decls) (not (:format decision)))
      (cond-> decision (:format decision) (dissoc :held-change-rulings))
      (let [;; One ruling per clause, the first; two that both say it alters the grant weigh it
            ;; the heavier — an unweighed one read :invalidating.
            ruled    (vals (reduce (fn [m r]
                                     (let [had (m (:clause r))]
                                       (cond
                                         (not (decls (:clause r))) m
                                         (not had)                 (assoc m (:clause r) r)
                                         (= :alters-grant (:ruling had) (:ruling r))
                                         (let [ws [(:weight had) (:weight r)]]
                                           (if (or (every? some? ws) (some #{:invalidating} ws))
                                             (assoc-in m [(:clause r) :weight] (reduce heavier ws))
                                             (update m (:clause r) dissoc :weight)))
                                         :else m)))
                                   (sorted-map) (:held-change-rulings decision)))
            unruled  (remove (into #{} (map :clause) ruled) (sort (keys decls)))
            id-of    (comp first clause-ref :clause)
            refuted  (for [{:keys [clause why] :as r} ruled :when (= :refuted (:ruling r))]
                       {:claim-id (id-of r)
                        :claim (str "[" clause "] was changed declared "
                                    (name (:as (decls clause))) ", and the judge refuted it"
                                    (when-not (str/blank? why) (str ": " why))
                                    ". Put the clause back as the person granted it.")
                        :cites [(str "held_change_rulings " clause)]})
            text-of  #(let [{:keys [clause why]} %] (str "May [" clause "] change as the amendment has it? " why))
            altered  (for [{:keys [clause why weight] :as r} ruled :when (= :alters-grant (:ruling r))]
                       (cond-> {:claim-id (id-of r) :for-person true
                        :weight (or weight :invalidating)
                        :claim (str "[" clause "] changes what the person granted"
                                    (when-not (str/blank? why) (str ": " why)))
                        :cites [(str "held_change_rulings " clause)]}
                         (nil? weight) (assoc :weight-missing true)))]
        (cond-> (assoc decision :held-change-rulings (vec ruled))
          (seq unruled)
          (update :unruled #(vec (sort (into (set %) unruled))))

          (and (seq refuted) (= :proceed (:recommend decision)))
          (assoc :recommend :amend)

          (seq refuted)
          (update :findings (fnil into []) refuted)

          (seq altered)
          (as-> d (let [qs   (:questions d)
                        new  (mapv (fn [r] {:id "" :text (text-of r)})
                                   (filter #(= :alters-grant (:ruling %)) ruled))
                        asks (str/trim (str (:asks d)))
                        ;; Each altered clause is a question of its own, numbered past the judge's
                        ;; own — none when it asked nothing — so a stop can settle, order or keep
                        ;; each apart (`one-reconciled-ask`).
                        base (into (vec qs) (cond (seq qs)                []
                                                  (not (str/blank? asks)) [{:id "q1" :text asks}]
                                                  :else                   []))
                        own  (numbered new #{} (map :id base))]
                    (-> d
                        (assoc :recommend :ask)
                        ;; Each altered clause's finding is that clause's question's, by its id.
                        (update :findings (fnil into []) (map #(assoc %1 :question (:id %2)) altered own))
                        (assoc :asks (if (str/blank? asks) (str/join "\n\n" (map :text new)) asks))
                        (assoc :questions (into base own))))))))))

(defn- with-amend-questions
  "`answers` (`answered`) with `qs`, the lines the run's last amend stage could not repair
   (`amend-questions`), joined to the standing ask's open questions under fresh ids — so this
   round's judge keeps or settles each, and one it does neither is carried (`questions-carried`).
   With no standing ask they open one at `asked-at`, the decision the amend stage worked from."
  [answers qs asked-at]
  (if (empty? qs)
    answers
    (let [asked (or (:asked answers) (cond-> {:asks ""} asked-at (assoc :seq asked-at)))
          fresh (numbered (mapv (fn [t] {:id "" :text t}) qs) #{}
                          (concat (map :id (:questions asked)) (map :id (:pending-settlements answers))))]
      (assoc (or answers {}) :asked
             (-> asked
                 (update :questions (fnil into []) fresh)
                 (update :asks #(str/trim (str % "\n\n" (str/join "\n" (map :text fresh))))))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  design-decision!
  "Run the decision round over this workstream's latest design record. Returns
   the ledger record, or {:outcome <kw> :detail <str>} saying why there is none.

   Single-pass on purpose: it emits a decision, not findings to iterate on.

   One judge decides. Before it, each declared stratum the design names is read by a judge of its
   own (`read-levels!`), whose conclusion the deciding judge is shown and the decision records under
   :strata-read — evidence from each level, never a second decision.

   Two of the no-verdict outcomes are read out of the records before a judge is
   launched, and cost nothing: no design, and a design whose standing stops it
   being judged — a retracted survey or goal, a survey re-surveyed since (`unverified-premise`). A survey
   no baseline round reviewed is not one: its claims the design rests on (`model/premises`) are
   shown to this judge to check, ruled under :premise-rulings, and a refuted one makes the round a
   :resurvey. A design standing calls cleared — its clearance covering every premise — is never
   judged again (:already-cleared): a round over it could send back a design the arc is building
   on, and the ledger refuses the decision anyway. A design cleared or granted with a premise
   unconfirmed is judged, and its round confirms what is left. A third is read out of the
   declared design: a claim about something it does not declare — see
   `undeclared-subjects`.

   A design declaring it moves nothing structural is NOT one of them. The round
   is never skipped: what the declarations decide is whether a person's grant is
   additionally owed, and that is read after a proceeding decision, by the
   clearance `append!` writes. Skipping the round here would leave exactly the
   designs that owe nobody a grant with no decision to clear them on.

   Settlement works as it does for a baseline round. The `:design`, the `:settled`
   claims, the `:listing` and the identities they were settled at come from the
   stage that chose them. Settled claims are shown apart and are not checks; the
   decision's ruling is held to its checks by `rule`, and a claim it was handed and
   left without a ruling is named under :unruled. A baseline id relation-honest is ruled on per id,
   whose rulings the decision is then held to (`relation-held`), left without one is named under
   :relation-unruled. The judge is handed a schema admitting exactly those ids. Each ruling is shown
   the last decision's beside it and held to it where the record did not move (`held-to-prior`), and
   ids whose rulings contradict the judge's own held relation-honest are left unruled
   (`contradicted-relations-open`). It carries `:code-identity`, and
   the `:subject-identities` of what the design's subjects rest on beside it, only when the tree read
   as the judge launched is the tree read as it returned. A round whose tree moved keeps no
   `:code-identity`, and `:subject-identities` only of the elements that did not move
   (`grounds-held`), so what it confirmed banks only where its own grounds held. Its decision is
   appended unless what its settled claims rest on moved, or one of them rests on the whole tree:
   the judge took those as read, so its decision is answered
   {:outcome :code-moved :answer <the decision>} instead. Either way a round whose tree moved carries
   `:tree-moved` (`tree-moved`), for the report; the caller takes it off before appending."
  [{:keys [cwd code-cwd run-id label disputes design settled listing subject-identities
           reviewer prior stale executed budget amend-questions asked-at] :as opts}]
  (if-let [[project ws-id :as ledger] (ledger-of opts)]
    (if-let [design (or design (newest-design project ws-id))]
      (or (unverified-premise project ws-id design)
          (when-let [by (let [st (standing/of-design project ws-id design)]
                          (when (:cleared? st) (or (:cleared-by st) (:approved-by st))))]
            {:outcome :already-cleared
             :detail  (str "the design at entry " (:seq design) " was let be built at entry " by
                           " — its review is over; write a superseding design to have it decided again")})
          (undeclared-subjects project (or code-cwd cwd) (effective-design ledger design) listing)
          (let [code-cwd  (or code-cwd cwd)
                effective (effective-design ledger design)
                baseline  (stages/cited-baseline ledger design)
                settled  (or settled {})
                before   (if (contains? opts :code-identity)
                           (:code-identity opts)
                           (settled/code-identity code-cwd))
                ;; Each named stratum read by a judge of its own, before the deciding one, so what
                ;; each level concluded is in front of it. A design naming none reads none.
                levels   (when (seq (:strata design))
                           (read-levels! {:code-cwd code-cwd :run-id run-id :label label
                                          :reviewer reviewer :design design :budget budget
                                          :listing  (or listing (design-check/elements project code-cwd))}))
                relation (relation-yardstick design baseline)
                ;; What the design rests on of the survey it cites — the one reading of it, which
                ;; the judge checks and the clearance records.
                premises (model/premises baseline design)
                breaks   (get-in design [:baseline :breaks])
                prior-rs (when (seq relation) (relation-prior! project ws-id design baseline))
                asking   {:design   design
                          :baseline baseline
                          :stance   (stages/read-stance project)
                          :intent   (discover-intent ledger design)
                          :disputes disputes
                          :settled  settled
                          :prior    prior
                          :stale    stale
                          :executed executed
                          :levels   levels
                          :answers  (with-amend-questions (answered project ws-id design run-id)
                                                          amend-questions asked-at)
                          :relation-prior prior-rs
                          :hot      (hot-areas design (lineage-entries project ws-id design))
                          :fixed    (generation-fixed project ws-id design)
                          :premises premises}
                round    {:cwd code-cwd :run-id run-id :kind :design-decision
                          :label label :reviewer reviewer :budget budget
                          :schema (design-decision-schema design relation
                                                          (clauses-owed design (decision-asked design settled))
                                                          premises)}
                prompt   (design-prompt asking)
                parse    (fn [answer]
                           (let [d (parse-design-decision answer (:seq design) (set (report/design-checks design))
                                                          (health-ids design baseline) (:intent asking)
                                                          (into #{} (keep :id) (model/claims design))
                                                          premises)]
                             (cond-> (with-held-rulings d design)
                               (and (seq premises) (:format d) (:seq baseline))
                               (assoc :premise-baseline (:seq baseline)))))
                result   (-> (judged-again round prompt parse)
                             (held-to-prior prior-rs)
                             (contradicted-relations-open relation breaks))
                after    (settled/code-identity code-cwd)
                one-tree (when (= before after) before)
                subjects (settled/subjects design)
                checks   (set (keys (apply dissoc subjects (keys settled))))
                asked    (decision-asked design settled)
                rests-on (settled/rested-on design effective)
                held     (when-not one-tree
                           (grounds-held project code-cwd listing subject-identities before after))
                unheld   (when (and (seq settled) (nil? one-tree))
                           (let [on (settled/grounds design effective (vec (keys settled)))]
                             (or (nil? on) (not-every? #(contains? held %) on))))]
            (cond
              (not (:format result)) result

              unheld
              (cond-> {:outcome :code-moved
                       :detail  (str "the tree changed while the judge read it, under what "
                                     (count settled) " claim(s) outside its checks rest on, so its"
                                     " decision was not appended")
                       :answer  result}
                (tree-moved before after) (assoc :tree-moved (tree-moved before after
                                                                         (after-why before after code-cwd))))

              :else
              (let [kept     (select-keys (if one-tree subject-identities held) rests-on)
                    moved    (tree-moved before after (after-why before after code-cwd))
                    standing (get-in asking [:answers :asked])
                    ruled    (-> (rule result checks asked breaks)
                                 (held-to-answer (clauses-owed design asked))
                                 (relation-held relation breaks (get-in design [:baseline :relation]))
                                 (questions-carried standing (:answers asking)))
                    again    (reasked ledger ruled standing)]
                (cond-> ruled
                  (seq levels)              (assoc :strata-read (mapv :reading levels))
                  one-tree                  (assoc :code-identity one-tree)
                  (seq kept)                (assoc :subject-identities kept)
                  moved                     (assoc :tree-moved moved)
                  again                     (assoc :reasks again))))))
      {:outcome :no-record :detail "this workstream's current generation holds no :design entry — nothing to review"})
    {:outcome :no-workstream :detail (str "cwd resolves to no nido session: " cwd)}))

(defn- clearance-written?
  "Does a `:design-cleared` on this workstream name the design at `design-seq`?"
  [[project ws-id] design-seq]
  (boolean
   (when project
     (some #(= design-seq (get-in % [:design :seq]))
           (ws/entries-of project ws-id :design-cleared)))))

(defn- cleared?
  "Does a `:design-cleared` on this workstream name the design at `design-seq`, and does standing
   count it — every premise the design rests on confirmed?

   Asked AFTER the decision is appended, because that append is what may have
   written one: the difference between a round whose design may now be built and
   one whose clearance is still a write owed."
  [[project ws-id :as ledger] design-seq]
  (boolean
   (when (clearance-written? ledger design-seq)
     (when-let [design (ws/entry-at-seq project ws-id design-seq)]
       (:cleared? (standing/of-design project ws-id design))))))

(defn- ruled-premises
  "The premises of `design` (`model/premises`) the design rounds ruled on for good, in the survey's
   order: {:confirmed […] :out-of-reach […]}. Each is read off the decisions naming the design
   while reading the survey it cites. A premise confirmed counts, with no later decision refuting
   it; one ruled out of the code's reach (`premise-rulings`, :out-of-reach) counts as that until a
   decision confirms or refutes it. A premise ruled in an earlier round counts, so a round that
   rules the rest completes the set rather than starting it again."
  [project ws-id design]
  (let [bseq     (get-in design [:baseline :seq])
        premises (model/premises (when bseq (ws/entry-at-seq project ws-id bseq)) design)
        held     (reduce (fn [acc d]
                           (reduce (fn [acc {:keys [id ruling out-of-reach]}]
                                     (case ruling
                                       :confirmed (assoc acc id :confirmed)
                                       :refuted   (dissoc acc id)
                                       :unchecked (cond-> acc
                                                    (and out-of-reach (not (contains? acc id)))
                                                    (assoc id :out-of-reach))
                                       acc))
                                   acc (:premise-rulings d)))
                         {}
                         (filter #(and (= (:seq design) (:design-seq %))
                                       (= bseq (:premise-baseline %)))
                                 (ws/entries-of project ws-id :design-decision)))]
    {:confirmed    (filterv #(= :confirmed (held %)) premises)
     :out-of-reach (filterv #(= :out-of-reach (held %)) premises)}))

(defn- clear-proceeding!
  "Append a `:design-cleared` for the design a decision just recommended
   proceeding on.

   TAKES ITS SUBJECT, and keeps it across retries. Reading `latest-entry :design`
   instead would clear whatever is newest: if D2 is appended after D1's
   proceeding decision but before this reads, it would clear D2, which no round
   has judged. `standing`'s `:decidable?` does not
   ask whether a decision exists — that is the round's own answer — so nothing
   downstream would have caught it.

   READ AND WRITE AS ONE OPERATION, over the boundary the ledger already has for
   exactly this question. Appending the answer at the moment it is reached is not
   yet reporting a moment that happened: the standing reading and the write are
   two operations with a ledger between them, and a verdict landing in that gap
   would leave a clearance naming a design something has already reached. So the
   write goes through `append-entry-at!`, which compares the position INSIDE the
   append lock and refuses as :stale rather than writing. The position it
   compares is the ENTRY COUNT, which is not the last entry's `:seq` — the
   sequence is sparse by design, and passing the wrong one refuses every
   clearance for ever on any ledger that has a gap.

   A REFUSAL IS NOT A FAILURE, and re-asking is the whole of the answer to it.
   Only standing can have moved: the decision is already appended and no round
   re-runs. So the retry is the same operation repeated. Interference must not
   decide anything — a bounded budget that gave up would let five unrelated notes
   hold a design its round proceeded on — so the loop ends on an ANSWER: cleared, or
   standing come back unclean, and then no clearance is owed because a design
   that does not stand is not implementable on any reading. The cap is a
   runaway guard rather than a policy, and reaching it answers `:contended` —
   the question still open, never a person's — which the round reports as a
   status the clearance stage (`clear!`) takes up rather than one it parks for a
   person."
  [project ws-id design-seq]
  (loop [attempts 0]
    (let [w      (ws/read-ws project ws-id)
          design (ws/entry-at-seq project ws-id design-seq)
          at     (count (:entries w))]
      (cond
        (nil? design) nil
        (> attempts 100)
        (do (binding [*out* *err*]
              (println (str "clearance: gave up re-reading " ws-id " for the design at "
                            design-seq " after 100 interruptions — the clearance is to be"
                            " asked again")))
            :contended)
        :else
        (let [st (standing/of-design project ws-id design)]
          (when (:decidable? st)
            (let [bseq (get-in design [:baseline :seq])
                  res  (ws/append-entry-at!
                        project ws-id at {:kind :design-cleared}
                        (pr-str (cond-> {:format :design-cleared
                                         :design {:seq design-seq}}
                                  bseq (assoc :premises
                                              (let [{:keys [confirmed out-of-reach]}
                                                    (ruled-premises project ws-id design)]
                                                (cond-> {:baseline  {:seq bseq}
                                                         :confirmed confirmed}
                                                  (seq out-of-reach) (assoc :out-of-reach out-of-reach)))))))]
              (when (= :stale (:refused res))
                (recur (inc attempts))))))))))

(defn- plain
  "`x` with every value JSON and EDN both carry kept as it is and anything else as its string. A
   refusal's ex-data is the thrower's, and one holding a path or an object would stop the report
   that keeps it from being written at all."
  [x]
  (walk/postwalk #(if (or (nil? %) (string? %) (keyword? %) (symbol? %) (number? %) (boolean? %)
                          (coll? %))
                    %
                    (str %))
                 x))

(defn- refusal
  "What the ledger said when it threw `e` over an append: `{:message :data}`, plus `:reason
   :goal-superseded` when the record stands on a goal a later intent replaced
   (`ws/check-goal-is-live!`) — the one refusal no later round can write past, since every record
   it would write cites the same goal. A schema refusal's `:explain` and `:report` are left out:
   they are the whole schema and the record the round already keeps, and the report row is read
   for why."
  [e]
  (let [data (dissoc (ex-data e) :explain :report)]
    (cond-> {:message (or (ex-message e) (str (class e)))}
      (seq data)                          (assoc :data (plain data))
      (= :goal-superseded (:reason data)) (assoc :reason :goal-superseded))))

(defn- entry-as-read
  "`record` as a reader of the ledger gets it back once appended as `kind`: through the append's
   own payload and the read contract, so it compares equal to its entry file and to nothing else."
  [kind record]
  (report/parse-event kind (edn/read-string (second (report/entry-payload kind (pr-str record))))))

(defn- write-record!
  "Append `record` as an entry of its :format, answering the :seq it was given. When the append
   throws, the throw may have come after the core committed the entry — a reply lost on the way,
   which a read of the ledger then holds — so the :seq of an entry this append wrote, one numbered past what the ledger held when
   it began that is this record, answers instead, and only when there is none is what the ledger
   refused thrown."
  [project ws-id record]
  (let [kind   (:format record)
        before (ws/latest-seq project ws-id)]
    (try
      (if (= :design-decision kind)
        (ws/append-decision! project ws-id (pr-str record))
        (ws/append-entry! project ws-id {:kind kind} (pr-str record)))
      (catch Exception e
        (let [mine (entry-as-read kind record)]
          (or (some #(when (and (> (:seq %) before) (= mine (dissoc % :seq :at))) (:seq %))
                    (ws/entries-of project ws-id kind))
              (throw e)))))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:tuple :keyword :string]] :map] :any]}
  append!
  "Append a round's record to `ledger`, a `[project ws-id]`. Never throws: a round that produced
   an answer must not turn into a crash because the record could not be written. Whether an
   unwritten record is a failure is the caller's to say — a round that goes on writes again
   next round, and one that ends the run cannot (`run-design-judge-stage`'s `final!`).

   A decision that proceeds (`report/proceeds?`) also CLEARS the design, and that
   happens here rather than in either loop so that no round can append a decision
   and forget the clearance it implies.

   Returns `{:seq n}`, the :seq the ledger gave the record — the only answer to which entry this
   round wrote, since the newest entry once the lock is released may be another writer's — plus
   `:contended true` when a clearance was still owed and could not be written, or a clearance that
   threw. `{:refused (refusal)}` when the ledger refused the record (`write-record!`), which the
   round keeps (`with-appended`). nil when there was nothing to append: an outcome, or no ledger."
  [ledger record]
  (when (:format record)
    (when-let [[project ws-id] ledger]
      (let [written (try {:seq (write-record! project ws-id record)}
                         (catch Exception e {:refused (refusal e)}))]
        (if-let [n (:seq written)]
          (cond-> written
            (and (= :design-decision (:format record))
                 (report/proceeds? record)
                 (= :contended (try (clear-proceeding! project ws-id (:design-seq record))
                                    (catch Exception _ :contended))))
            (assoc :contended true))
          written)))))

(defn- operating-on
  "`ctx` carrying `n`, the decision entry its round operates on — the one it appended, or the one it
   took from the ledger, an earlier run's included — as `[:carry :decision-seq]`: the carry is all a
   round hands the next, and the run's end reads it (`run-decision`), so a run that never appends a
   decision of its own still names the one whose questions it holds. Untouched for nil."
  [ctx n]
  (cond-> ctx n (assoc-in [:carry :decision-seq] n)))

(defn- with-appended
  "`ctx` naming the entry `append!` answered it wrote, as `:appended-seq` — or, for a judgement the
   round took from the ledger (`reused-answer`), the entry it took, as `:reused-seq`; or what the
   ledger refused, as `:append-refused`. Either entry is the one the run now operates on
   (`operating-on`). A judgement refused because its goal was replaced while
   the round read it ends the run `:goal-superseded`, standing's word for a record whose goal moved,
   whatever the round would have ended or gone on as: every later round would write the same
   citation to the same refusal, and a status read as banked would be one the ledger does not
   hold. Untouched when nothing was appended.

   An entry the round appended holds the lines its run's last amend stage could not repair
   (`amend-questions`) — its judge read them, or its stop reconciled them — so the carry lets them go
   then, and only then: a round that appended nothing (an outcome, a refused append, a judgement
   taken from the ledger) leaves them in the chain for the next judge or the run's end
   (`end-of-run-ask!`)."
  [ctx answer]
  (cond
    (:reused answer)  (operating-on (assoc ctx :reused-seq (:seq answer)) (:seq answer))
    (:seq answer)     (operating-on (-> ctx
                                        (assoc :appended-seq (:seq answer))
                                        (update :carry dissoc :amend-questions))
                                    (:seq answer))
    (:refused answer) (cond-> (assoc ctx :append-refused (:refused answer))
                        (= :goal-superseded (get-in answer [:refused :reason]))
                        (assoc :status :goal-superseded))
    :else             ctx))

(defn- reused-answer
  "What a round answers in place of `append!` for `judgement`, a ledger entry it took as its own
   (`standing-judgement`): the entry, which it does not write a second time."
  [judgement]
  {:seq (:seq judgement) :reused true})

(defn- proceeding-status
  "The status a decision that `report/proceeds?` ends on, once the clearance it
   implies has been asked for; `answer` is shaped as `append!`'s, whose `:contended` says it was
   asked for and could not be written.

     :cleared              a clearance names the design and confirms its every premise
     :premise-unconfirmed  a clearance names it, short of a premise no round has confirmed or
                           ruled out of the code's reach
     :clearance-contended  the clearance is still unwritten
     standing's reason     the design no longer stands

   None parks for a person. A clearance still owed is a write, not an ask,
   whatever kept it from landing — contention, a write that threw inside
   `append!`, or a design the ledger cannot read back — and the clearance stage
   makes it. A design that no longer stands is owed nothing until what moved
   under it is repaired, so it goes where standing says."
  [[project ws-id :as ledger] record answer]
  (let [n               (:design-seq record)
        design          (when project (ws/entry-at-seq project ws-id n))]
    (cond
      (cleared? ledger n)                               :cleared
      (:contended answer)                               :clearance-contended
      (nil? design)                                     :clearance-contended
      :else (let [st (standing/of-design project ws-id design)]
              (cond
                (not (:decidable? st))           (:reason (:blocked st))
                ;; Written, and short of a premise: the next round checks what this one left.
                (clearance-written? ledger n)    :premise-unconfirmed
                :else                            :clearance-contended)))))

(defn ^{:malli/schema [:=> [:cat :Path] :keyword]}
  clear!
  "Write the clearance a proceeding decision already on the ledger implies, and
   nothing else — the stage a round that ended :clearance-contended hands on to.

   No round runs, no decision is appended and nothing becomes a grant: the
   decision is recorded and the declarations are frozen in the design, so the
   one thing left open is the write. Its subject is the design the latest
   proceeding decision names, and only while that is the newest design — a
   design appended since has had no round, and clearing it would clear work
   nobody judged. Anything else answers
   :nothing-to-clear: the ledger moved on after the stage was fired, and the next
   reading of it says where."
  [cwd]
  (if-let [[project ws-id :as ledger] (stages/project+ws-from-cwd cwd)]
    (let [design   (newest-design project ws-id)
          decision (some->> (ws/entries-of project ws-id :design-decision)
                            (filter #(= (:seq design) (:design-seq %)))
                            last)]
      (cond
        (or (nil? design)
            (not (report/proceeds? decision))) :nothing-to-clear
        (cleared? ledger (:seq design))     :cleared
        ;; Its clearance is written already, short of a premise: a second one would say the same.
        (clearance-written? ledger (:seq design)) :premise-unconfirmed
        :else (proceeding-status ledger decision
                                 {:contended (= :contended (clear-proceeding! project ws-id (:seq design)))})))
    :no-workstream))

;; ── The baseline round as a loop ────────────────────────────────────────────
;;
;; Two stages on the shared engine: JUDGE (codex, read-only, the same pass the
;; one-shot round ran) and AMEND (claude, correcting the baseline). The engine
;; drives them until the code stops refuting the record, or until something says
;; stop that a human has to hear about.
;;
;; What is deliberately absent is a warden. The diff loop needs one because a
;; finding has to be attributed to a layer before anyone may act on it; a
;; baseline has no layers, and the ruling a record loop would actually want — is
;; this finding true of the code — is one the diff warden could not make anyway,
;; holding no tools. Phase 2 gives that its own channel. Phase 1 has none, which
;; is why the prompt below tells an amender who thinks a finding is wrong to
;; sharpen the property's evidence rather than to argue: sharper evidence is a
;; repair the next round can read, and an argument in phase 1 has nowhere to go.

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  baseline-finding-base-key
  "What makes two baseline findings the same finding: the derivation a gap blocks, else the id of
   the claim a refutation names, else the code it cites, else the record text it quotes — first
   present wins, each tagged so no two kinds of key collide.

   The claim's id, because it is the only handle that survives the claim being amended. Measured
   before ids existed: over five rounds on one baseline, of six claims one kept its text and none
   kept an evidence reference — so a claim that was fixed and is STILL WRONG produced a key nothing
   had seen, and the stall detector could not fire on the one case it exists for. A different
   counterexample to an amended claim therefore keys the same as the first; what tells the two
   apart is `record-round-changed?`, not this.

   The code, for a finding that names no claim, because the amender does not move it: amending
   rewrites the property text `:cites` quotes, while `src/x.clj:41` still says what it said. The
   quoted text is the degenerate last resort — the schema requires evidence — and keyed on the
   unstable thing deliberately: a finding that cites no code is one the loop should stop on early."
  [f]
  (cond
    ;; A GAP is named by the derivation it blocks, which is one of four closed
    ;; values and the only handle on it that no amendment can move — the same
    ;; reason the design round keys on its check names. Two rounds both saying
    ;; `decomposable cannot be derived` are the same finding however differently
    ;; they word it or whatever they cite, and collapsing them is the point: a
    ;; key that never collides is a stall detector that never fires.
    (:blocks f)                            [:blocks (:blocks f)]
    ;; Not under the subject's id alone: a refutation of the same id is a different finding, and
    ;; one following this one is the amender's rewording being read — not this one repeating.
    (:unsettled f)                         [:unsettled (str (:claim-id f))]
    (not (str/blank? (str (:claim-id f)))) [:claim-id (str (:claim-id f))]
    (seq (:evidence f))                    [:evidence (vec (sort (:evidence f)))]
    :else                                  [:cites (vec (sort (:cites f)))]))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  dispute-aware
  "Fold how many times a finding has been disputed into its identity.

   Without this the appeal channel cannot complete a single round trip. A
   dispute changes no record, so the judge that answers it by RESTATING the
   finding produces a set identical to last round's — which `no-progress?`
   reads as a stalled loop and ends, before the judge has been disputed the
   second time that would escalate it.

   Restating a finding after a new objection is not the loop going nowhere. It
   is the judge answering, which is exactly what the channel asked it to do."
  [base-key]
  (fn [f] [(base-key f) (:disputed-n f 0)]))

(def baseline-finding-key (dispute-aware baseline-finding-base-key))

(defn- sites
  "The code a finding points at — its :evidence, else the record text its :cites quote — as a set.
   Empty when it points at neither, which is a finding nothing can tell apart from another."
  [f]
  (set (or (seq (:evidence f)) (:cites f))))

(defn- same-defect?
  "Whether two site sets (`sites`) can be one defect: they share a site, or either is empty and so
   cannot say. Overlap rather than equality, because a judge restating a defect re-reads the code
   and rarely cites the identical lines; one sharing none is a different counterexample."
  [a b]
  (or (empty? a) (empty? b) (boolean (some a b))))

(defn- subject-sites
  "The `sites` of the findings `base-key` files under `k`, one set per round of `rounds` (history
   entries, this round's last) that filed any, oldest first."
  [base-key k rounds]
  (keep (fn [r] (let [fs (filter #(= k (base-key %)) (:findings r))]
                  (when (seq fs) (into #{} (mapcat sites) fs))))
        rounds))

(defn- anchors
  "The sites every refutation of one subject this run has cited — `site-sets` from `subject-sites`
   — once there are three or more: what the subject is ABOUT, its own function or the chokepoint
   every counterexample to it passes through, which two different counterexamples cite as surely
   as one surviving its rewrite. Empty under three, where a site two rounds share is as likely
   the defect surviving as the subject's anchor and nothing tells the two apart."
  [site-sets]
  (if (>= (count site-sets) 3)
    (reduce (fn [a b] (into #{} (filter b) a)) site-sets)
    #{}))

(defn- defect-sites
  "`fs`'s sites with the subject's `anchors` taken out — what tells one counterexample to it from
   another."
  [fs anchor]
  (into #{} (comp (mapcat sites) (remove anchor)) fs))

(defn- quotes-overlap?
  "Whether two :cites quotes are one span of record text: either holds the other, case and
   whitespace aside. Containment rather than equality, because a judge re-quoting a clause rarely
   cuts it at the same words."
  [a b]
  (let [norm #(-> (str %) str/lower-case (str/replace #"\s+" " ") str/trim)
        a (norm a) b (norm b)]
    (and (seq a) (seq b) (or (str/includes? a b) (str/includes? b a)))))

(defn- fresh-cites?
  "Whether every quote in `now` is record text no quote in `was` held — the repeat is a reading of
   text the earlier finding did not hold against: text the amend between them wrote, or a clause
   that finding never pointed at. False when either quotes nothing, which says nothing."
  [was now]
  (boolean (and (seq was) (seq now)
                (not-any? (fn [q] (some #(quotes-overlap? q %) was)) now))))

(defn ^{:malli/schema [:=> [:cat :any :any :map] :int]}
  disputed-n
  "How many times this run has objected to `f` itself: disputes under its identity (`base-key`)
   whose disputed finding pointed at the same code (`same-defect?`).

   Not every objection under the identity. An identity is a claim or a check, and a claim can be
   wrong in several ways: an objection to the first counterexample does not answer the second, and
   counting it against one the amender accepted and repaired escalates a correct finding as twice
   disputed."
  [history base-key f]
  (let [k (base-key f) s (sites f)]
    (count (filter #(and (= k (:key %)) (same-defect? (set (:sites %)) s))
                   (mapcat :disputes history)))))

(def ^:private withdrawable-after
  "How many consecutive readings must refute a claim before its amender may remove it. Two, because
   the second refutation came after a rewording made for the first: rewording has been tried once,
   and was itself the next finding."
  2)

(defn ^{:malli/schema [:=> [:cat [:maybe [:map-of :string :int]] :any] [:map-of :string :int]]}
  spent
  "The subjects `refuted-running` counts at `withdrawable-after` or more that `offerable?` admits,
   as a sorted `{id n}`: each reworded at least once and refuted again, so a rewording at the same
   strength is no longer a repair. Named on the judgement (:spent), the run's figures and the
   analysis headline, because the count runs ACROSS runs and the amender's withdrawal offer reaches
   none of them when a capped run never reaches its amend stage and the record is amended by hand
   between runs.

   `offerable?` is the subjects an amender is offered a repair for once spent — a baseline's claims
   (`withdrawable`) and elements stating an :interface (`interface-spent`), a design's claims and
   elements (`design-spent`) — and nothing else is spent. A derivation check cannot be weakened or
   withdrawn, and a whole-record field (`shape`) or a module stating no :interface pools every
   refutation of every sentence in it: counted here, they end runs on, and tell a person to
   weaken, a subject no amender was ever offered that for."
  [running offerable?]
  (into (sorted-map) (filter #(and (offerable? (key %)) (>= (val %) withdrawable-after))) running))

(declare refuted-ids asked-ids check-statuses claim-finding? run-keys enumerated-ids)

(defn- judged-subjects
  "The ids `record`'s findings still hold open: each one counts against (`run-keys`), and each one
   a :for-person finding asks about. What a judgement is :spent over. `refuted-running` keeps a
   run going past a confirmation on a first reading, so a subject this judgement confirmed can
   still count `withdrawable-after` readings running — spent over that, the run would end
   :unfixable telling a person to weaken a claim that holds."
  [record]
  (let [statuses (check-statuses record)]
    (into #{} (mapcat #(concat (run-keys statuses %) (asked-ids %)))
          (:findings record))))

(defn- awaiting-person
  "The ids of `spent` that `findings` hold only as a person's question — asked about under a
   :for-person finding and refuted by none (`run-keys`) — and those `ledger-held`, the claims an
   :ask on the ledger still holds for a person (`ledger-asked`), as a guard's put-back asks one.
   Such a subject's count stopped when the question was asked and stands until someone answers
   it, so it says nothing about rewording."
  ([spent statuses findings] (awaiting-person spent statuses findings nil))
  ([spent statuses findings ledger-held]
   (let [asked   (into #{} (mapcat asked-ids) findings)
         refuted (into #{} (mapcat #(run-keys statuses %)) findings)
         held    (set ledger-held)]
     (filterv #(or (held %) (and (asked %) (not (refuted %)))) (keys spent)))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe [:vector :string]]]}
  awaiting-at-end
  "The :spent subjects a record run ends with awaiting a person: its last judgement's
   :spent-awaiting, and every claim its last amend stage held for one (:held-for-person), whose
   question the run stopped to ask. nil with none."
  [final]
  (let [held (into #{} (map :id) (:held-for-person final))]
    (not-empty (vec (distinct (concat (:spent-awaiting final)
                                      (filter held (keys (:spent final)))))))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe [:sequential :string]]]}
  spent-at-cap
  "A record run's `run-loop` :spent: the round's :spent subjects (`spent`, off the judge stage)
   when the round still owes an amendment, which a capped run ends :unfixable on instead of
   :max-iters — less those awaiting a person (`awaiting-person`), which no amendment is owed for.
   nil for a round that owes none."
  [ctx]
  (when (seq (:findings ctx))
    (seq (remove (set (:spent-awaiting ctx)) (keys (:spent ctx))))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  unspent-at-cap
  "A record run's `run-loop` :unspent: `ctx` with :findings narrowed to those the amender may still
   repair at the cap — every finding but one that counts only against `spent-at-cap` subjects
   (`run-keys`) — and the withheld ones as :spent-findings, which are the person's
   (`write-owed-amend-prompt!`). A finding against a spent subject and another is kept, since
   withholding it leaves the other unanswered. nil when nothing is spent."
  [ctx]
  (when-let [spent (some-> (spent-at-cap ctx) set)]
    (let [statuses (check-statuses (:record ctx))
          spent?   #(let [ks (run-keys statuses %)] (and (seq ks) (every? spent ks)))]
      (assoc ctx
             :findings (filterv (complement spent?) (:findings ctx))
             :spent-findings (filterv spent? (:findings ctx))))))

(defn- run-keys
  "What one finding of a judgement counts against in `refuted-running`. A finding under a check the
   judgement ruled broken (or underivable) counts against that check, keyed as the check keyword's
   string — `\":goal-served\"`, which no slug can be — and not against the claim id the judge
   anchored it to: one check broken over several scope questions is not one claim refuted that many
   times. Any other finding counts against the one claim it refutes (`refuted-ids`). A :for-person
   finding is a question for a person, not a falsification, and counts against nothing; neither
   does a finding naming several claims — a contradiction between them — which says one of them
   is wrong and not which, and its judge most often says to keep one."
  [statuses f]
  (cond
    (:for-person f)                  []
    (or (:blocks f) (:unsettled f))  []
    (claim-finding? statuses f)      (let [ids (refuted-ids f)] (if (next ids) [] ids))
    :else                            [(str (:check f))]))

(defn ^{:malli/schema [:function
                      [:=> [:cat [:maybe :map] [:sequential :map]] [:map-of :string :int]]
                      [:=> [:cat [:maybe :map] [:sequential :map] ifn?] [:map-of :string :int]]]}
  refuted-running
  "How many readings in a row have refuted each subject of `subject` — the record being judged —
   counting back from its newest: `{id n}` for every id `subject` carries (its claims, modules,
   observations and elements, and its derivation checks keyed as `run-keys` keys them) whose newest
   reading in `reviews`, oldest first, refuted it. nil `subject` restricts nothing.

   `reviews` must already be the subject's own lineage (`lineage-of`): an id is a slug, and the
   same slug in another record's history is another claim.

   A reading of a claim is a judgement that ruled on it: confirmed it, held it :owed, ruled it in a
   relation ruling, or filed a refutation under it. One that did none — the claim was settled, or
   left unruled — neither breaks nor extends a run; any of the others ends one, except that
   - a confirmation on a first reading (:first-reading, or :read-once on a record written before
     it) ends nothing until a second reading agrees, whatever the round's verdict, since a
     refutation of that second reading is the run going on;
   - an :owed ruling of an id `subject` lists under `:baseline :breaks` ends nothing, since what it
     held is the code the design says it stops being true (`rule`);
   - an element of `subject` stating an :interface (`enumerated-ids`) whose run a confirmation ended
     takes it up again where it stood when the next reading refutes it as a split of that
     confirmation (:splits, :contradicts-read-once): the confirmation was a sample that missed the
     member the next judge found, and an inventory refuted member by member would otherwise never
     count past one.
   A check's run is ended by the check ruled :held. A gap (:blocks), an :unsettled subject and a
   :for-person question refute nothing (`run-keys`).

   `texts`, when given, is what each review's judged record said of each subject — `(texts review)`
   is `{id content}` (`judged-texts`). A refutation of the very text the subject's last counted
   refutation read neither extends nor ends its run: a paired second reading of one entry, or a
   rewording the guard put back or the amender never made, is no rewording refuted again. A
   subject whose text either side cannot give counts as reworded."
  ([subject reviews] (refuted-running subject reviews (constantly nil)))
  ([subject reviews texts]
   (let [broken     (into #{} (map slug) (get-in subject [:baseline :breaks]))
         enumerated (if subject (enumerated-ids nil subject) #{})
         step       (fn [{:keys [runs held read]} {:keys [confirmed owed read-once first-reading findings relation-rulings] :as r}]
                      (let [statuses (check-statuses r)
                            text     (or (texts r) {})
                            refuted  (into #{} (mapcat #(run-keys statuses %)) findings)
                            ended    (remove refuted
                                             (concat (remove (into (set read-once) first-reading) confirmed)
                                                     (remove broken owed)
                                                     (map :id relation-rulings)
                                                     (keep (fn [[c s]] (when (= :held s) (str c))) statuses)))
                            split    (into #{} (map :id) (concat (:splits r) (:contradicts-read-once r)))
                            ;; What a confirmation ended, kept until the next reading says whether
                            ;; it held: a second confirmation drops it, a split restores it.
                            held     (reduce (fn [h id] (if-let [n (and (enumerated id) (get runs id))]
                                                          (assoc h id n)
                                                          (dissoc h id)))
                                             held ended)
                            runs     (apply dissoc runs ended)
                            ;; The same text its last counted refutation read: the run stands.
                            same?    (fn [id] (let [t (get text id)] (and (some? t) (= t (get read id)))))]
                        {:runs (reduce (fn [rs id]
                                         (let [n (or (get rs id) (when (split id) (get held id)))]
                                           (assoc rs id (if (and n (same? id)) n (inc (or n 0))))))
                                       runs refuted)
                         :held (apply dissoc held refuted)
                         :read (reduce #(assoc %1 %2 (get text %2)) read refuted)}))
         runs       (:runs (reduce step {:runs {} :held {} :read {}} reviews))]
     (if subject
       (select-keys runs (concat (keys (settled/subjects subject))
                                 (map str (report/derivations-of subject))))
       runs))))

(defn- judged-texts
  "What the record each judgement on `ws-id` judged said of each of its subjects, for
   `refuted-running`: `(fn [review] {id content})`, the entry named by the review's `seq-key`
   read through `settled/subjects`, nil where the ledger gives none."
  [project ws-id seq-key]
  (let [at (memoize (fn [n] (try (some-> (ws/entry-at-seq project ws-id n) settled/subjects)
                                 (catch Exception _ nil))))]
    (fn [r] (when (and project (int? (seq-key r))) (at (seq-key r))))))

(defn- interface-running
  "`refuted-running` of the :interface of each element of `subject` stating one: `{id n}`, counting
   only the findings marked :refutes-interface (`interface-marked`). A finding against the
   element's readings neither extends nor ends the run, so an element whose level reading is
   refuted between two refutations of its interface still reads as an enumeration refuted twice,
   and one refuted only on its readings reads as none."
  [subject reviews & [texts]]
  (select-keys (refuted-running subject (mapv #(update % :findings (partial filterv :refutes-interface))
                                              reviews)
                                (or texts (constantly nil)))
               (enumerated-ids nil subject)))

(defn- lineage-of
  "The judgements of `judged` — `:baseline-review`s or `:design-decision`s on `ws-id`, keyed back to
   what they judged by `seq-key` — whose judged record is `subject`'s own lineage: reachable from it
   through :supersedes, or citing the same :intent. Every other record on the workstream is another
   area or another goal, whatever ids it shares. Within the current generation: a judgement an
   earlier generation made of a design its re-cut replaced counts no reading of this one's."
  [project ws-id judged seq-key subject]
  (let [kind   (case judged :baseline-review :baseline :design-decision :design)
        intent (get-in subject [:intent :seq])
        chain  (loop [d subject, seen #{}]
                 (if (or (nil? d) (nil? (:seq d)) (seen (:seq d)))
                   seen
                   (recur (some->> (get-in d [:supersedes :seq]) (ws/entry-at-seq project ws-id))
                          (conj seen (:seq d)))))
        seqs   (into chain (when intent
                             (keep #(when (= intent (get-in % [:intent :seq])) (:seq %))
                                   (ws/entries-of project ws-id kind))))]
    (in-span project ws-id (filterv (comp seqs seq-key) (ws/entries-of project ws-id judged)))))

(defn- orders-standing
  "Every question an earlier stop over `design`'s lineage ordered to the amender: each its
   decision's :ordered-questions entry {:id :answer :text?} with the decision it was ordered at
   (:decision) and, once a design of the lineage was appended after that decision, the newest such
   (:applied-in) — `design` itself when it is that newest. [] when the ledger cannot be read.

   What a stop's reconciling read is shown beside the person's words (`reconcile-prompt`): an order
   reads the person's answer as deciding a question, and the amender applies it unasked, so a later
   question about the same decision — a judge raising it afresh, or ruling the applied change one
   the answer never ordered — is the ordered one come back, and is settled by that answer."
  [[project ws-id] design]
  (if-not (and project (:seq design))
    []
    (try
      (into [] (mapcat (fn [d]
                         (let [after (when (> (long (:seq design)) (long (:seq d))) (:seq design))]
                           (for [o (:ordered-questions d) :when (:answer o)]
                             (cond-> (assoc (select-keys o [:id :answer :text]) :decision (:seq d))
                               after (assoc :applied-in after))))))
            (sort-by :seq (lineage-of project ws-id :design-decision :design-seq design)))
      (catch Exception _ []))))

;; ---------------------------------------------------------------------------
;; Hot areas — where findings keep landing across a design's rounds and runs
;; ---------------------------------------------------------------------------

(def ^:private hot-after
  "How many refuting decisions make an area hot. Calibrated on the ledgers on 2026-10-22: an
   element refuted by three decisions drew a median of two more, and 37% of all element hits fell
   after the third; a claim at three drew a median of one, with 23% after."
  3)

(def ^:private container-sorts
  "Element sorts that are never an area: a module or a stratum is what every claim of a long run is
   about, so it would always be hot and say nothing."
  #{:module :stratum})

(defn- areas-of
  "`{subject-id #{area}}` for `design`: a claim's areas are the elements it is about that are neither
   a module nor a stratum, or the claim itself when it is about no such element. A finding keyed to
   an element rather than a claim lands on that element, unless it is a module or a stratum, which
   is never an area."
  [design]
  (let [sorts (into {} (map (juxt :id :sort)) (get-in design [:model :elements]))]
    (merge (into {} (for [[id s] sorts] [id (if (container-sorts s) #{} #{id})]))
           (into {}
                 (for [{:keys [id about]} (get-in design [:model :claims])
                       :let [els (remove (comp container-sorts sorts) about)]]
                   [id (if (seq els) (set els) #{id})])))))

(defn- refuted-areas
  "The areas decision `d` refutes, given `areas` (`areas-of` the design it judged): those of every
   claim one of its findings refutes, as `refuted-ids` reads the finding — each once."
  [d areas]
  (into #{} (comp (mapcat refuted-ids) (mapcat #(get areas % #{%}))) (:findings d)))

(defn- step-back-areas
  "The areas decision `d`'s :step-back names with step `step`."
  [d step]
  (into #{} (comp (filter #(= step (:step %))) (map :area)) (:step-back d)))

(defn- answer?
  "Whether ledger entry `e` is a person's answer: a grant, or a design or intent a person wrote
   superseding another (`loop-why-prefix` marks every :why the loop writes)."
  [e]
  (or (= :design-approved (:format e))
      (and (#{:design :intent} (:format e))
           (:supersedes e)
           (not (str/starts-with? (str (get-in e [:supersedes :why])) loop-why-prefix)))))

(defn- new-rejected-areas
  "The areas `design` adds a :rejected entry under that `before`, the design it follows, lacks."
  [design before]
  (let [had (into #{} (keep #(when (:area %) [(:area %) (:alternative %)])) (:rejected before))]
    (into #{} (keep #(when (and (:area %) (not (had [(:area %) (:alternative %)]))) (:area %)))
          (:rejected design))))

(defn- heat-walk
  "Walk a design lineage's ledger `entries` — its designs, decisions and a person's answers, oldest
   first — and say, per area: :heat, the refuting decisions since its last carried-out step-back;
   :total, every refuting decision with no reset; :reset-at, the :seq of that step-back; :history,
   the decisions that refuted it as {:seq :findings}; and :stepped, how many step-backs were carried
   out on it.

   A step-back carried out on an area is a decision recording :recut or :resurvey, which re-does the
   whole design and so counts for every area; a decision recommending :ask whose :step-back names
   the area, or a person's answer to that ask; or a design adding a :rejected entry under the area.
   A :step-back recorded on a decision that carries out none of these resets nothing. `design` maps
   the claims of decisions whose judged design is not among `entries`."
  [design entries]
  (let [designs (into {} (comp (filter #(= :design (:format %))) (map (juxt :seq identity))) entries)
        reset   (fn [st areas at]
                  (reduce (fn [st a] (-> st (update :heat dissoc a) (assoc-in [:reset-at a] at)
                                         (update-in [:stepped a] (fnil inc 0))))
                          st areas))]
    (reduce
     (fn [st e]
       (case (:format e)
         :design-decision
         (let [judged  (get designs (:design-seq e) design)
               areas   (areas-of judged)
               hit     (refuted-areas e areas)
               st      (reduce (fn [st a]
                                 (-> st (update-in [:heat a] (fnil inc 0)) (update-in [:total a] (fnil inc 0))
                                     (update-in [:history a] (fnil conj [])
                                                {:seq (:seq e)
                                                 :findings (filterv #(some (fn [id] (contains? (get areas id #{id}) a))
                                                                           (refuted-ids %))
                                                                    (:findings e))})))
                               st hit)
               asked   (when (= :ask (:recommend e)) (step-back-areas e :ask))]
           (cond-> st
             (#{:recut :resurvey} (:recommend e)) (reset (into (set (keys (:heat st))) hit) (:seq e))
             (seq asked)                          (-> (reset asked (:seq e)) (assoc :pending asked))))

         :design
         (let [st (cond-> st
                    (:last-design st) (reset (new-rejected-areas e (:last-design st)) (:seq e))
                    (and (answer? e) (seq (:pending st))) (-> (reset (:pending st) (:seq e)) (dissoc :pending)))]
           (assoc st :last-design e))

         (if (and (answer? e) (seq (:pending st)))
           (-> (reset st (:pending st) (:seq e)) (dissoc :pending))
           st)))
     {:heat {} :total {} :reset-at {} :history {} :stepped {}}
     (sort-by :seq entries))))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] [:map-of :string :int]]}
  heat
  "How many decisions of `design`'s lineage refuted each of its areas since a step-back on the area
   was last carried out, read off the lineage's ledger `entries` (`heat-walk`). An area is an element
   of the design that is neither a module nor a stratum, or a claim about no such element, alone. A
   confirmation ends no count."
  [design entries]
  (:heat (heat-walk design entries)))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] [:sequential :map]]}
  hot-areas
  "The areas of `design` whose `heat` over its lineage's `entries` has reached `hot-after`, hottest
   first, each as {:area :heat :claims :history :rejected :answers :stepped}: the claims of `design`
   about it, every decision that refuted it with its findings and whether it falls since the reset
   (:since-reset), the approaches `design`'s :rejected gave up under it, the asks about it with the
   answer a person wrote, and how many step-backs were carried out on it before. What a design
   round's judge and amender are shown; it decides nothing about when a round proceeds or stops."
  [design entries]
  (let [{:keys [heat reset-at history stepped]} (heat-walk design entries)
        areas   (areas-of design)
        claim-ids (into #{} (map :id) (get-in design [:model :claims]))
        sorted  (sort-by :seq entries)
        answers (fn [area claims]
                  (for [[d after] (map vector sorted (rest (iterate rest sorted)))
                        :when (and (= :design-decision (:format d)) (seq (str (:asks d)))
                                   (or ((step-back-areas d :ask) area)
                                       (some (comp claims str) (mapcat asked-ids (:findings d)))))
                        :let [a (first (filter answer? after))]]
                    (cond-> {:seq (:seq d) :asks (:asks d)}
                      a (assoc :answer {:seq (:seq a)
                                        :text (or (:note a) (get-in a [:supersedes :why]))}))))]
    (vec
     (for [[area n] (sort-by (comp - val) heat)
           :when (>= n hot-after)
           :let [claims (into (sorted-set) (keep (fn [[c as]] (when (and (claim-ids c) (as area)) c))) areas)
                 since  (get reset-at area 0)]]
       {:area     area
        :heat     n
        :claims   (vec claims)
        :history  (mapv #(assoc % :since-reset (> (:seq %) since)) (get history area))
        :rejected (filterv #(= area (:area %)) (:rejected design))
        :answers  (vec (answers area claims))
        :stepped  (get stepped area 0)}))))

(defn- lineage-root
  "The :seq at the root of design `d`'s :supersedes chain within `designs` ({seq design})."
  [designs d]
  (loop [d d seen #{}]
    (let [up (get designs (get-in d [:supersedes :seq]))]
      (if (and up (not (seen (:seq up)))) (recur up (conj seen (:seq d))) (:seq d)))))

(defn- in-window?
  "Whether entry `e`'s :at falls within `window` ({:from :to}, ISO dates, either open)."
  [{:keys [from to]} e]
  (let [day (subs (str (:at e) "          ") 0 10)]
    (and (or (nil? from) (>= (compare day from) 0))
         (or (nil? to) (<= (compare day to) 0)))))

(defn ^{:malli/schema [:=> [:cat [:sequential [:sequential :map]] [:? [:maybe :map]]] :map]}
  hot-figures
  "What hot areas did across `ledgers` — each one workstream's entries, oldest first, carrying :at —
   counting only decisions within `window` ({:from :to} ISO dates; nil reads all):

     :findings / :on-hot  claim findings (refuting, as `refuted-ids` reads them), and those landing on
                          an area that was already hot before the decision, counted with no reset — so
                          a step-back cannot lower it by resetting the count
     :ruling-on-hot / :stepped-back  decisions finding against an area hot under `heat`'s reset, and
                          those that carried out a step-back on one — a recorded :recut or :resurvey,
                          an :ask whose :step-back names it, or a :rejected entry under it in the design
                          that follows — read off the recorded :recommend
     :step-back-not-carried  decisions ruling on a hot area that recorded a :step-back and carried out
                          none
     :asks  decisions putting a question to a person, by what it is about: :area (a :step-back :ask),
            :claim (a :for-person finding under a claim), :grant (whether to approve a design that
            proceeded), :other

   Pure over the entries, so the window before a change is read by the same code as the one after."
  ([ledgers] (hot-figures ledgers nil))
  ([ledgers window]
   (reduce
    (fn [acc entries]
      (let [entries   (vec (sort-by :seq entries))
            designs   (into {} (comp (filter #(= :design (:format %))) (map (juxt :seq identity))) entries)
            lineage   #(lineage-root designs (get designs %))
            by-line   (group-by #(case (:format %)
                                   :design          (lineage-root designs %)
                                   :design-decision (lineage (:design-seq %))
                                   :all)
                                entries)
            answers   (filterv #(and (answer? %) (not= :design (:format %))) (get by-line :all))]
        (reduce
         (fn [acc [line es]]
           (if (= :all line)
             acc
             (let [es (vec (sort-by :seq (concat es answers)))]
               (:acc
                (reduce
                 (fn [{:keys [acc seen]} [i e]]
                   (let [seen' (conj seen e)]
                     (if-not (and (= :design-decision (:format e)) (in-window? window e))
                       {:acc acc :seen seen'}
                       (let [judged  (or (get designs (:design-seq e)) {})
                             before  (heat-walk judged seen)
                             areas   (areas-of judged)
                             hot     #(>= (get %1 %2 0) hot-after)
                             claimed (filterv (comp seq refuted-ids) (:findings e))
                             on-hot  (filterv #(some (fn [id] (some (partial hot (:total before)) (get areas id #{id})))
                                                     (refuted-ids %))
                                              claimed)
                             ruled   (into #{} (filter (partial hot (:heat before))) (refuted-areas e areas))
                             nxt     (first (filter #(= :design (:format %)) (subvec es (inc i))))
                             carried (or (#{:recut :resurvey} (:recommend e))
                                         (and (= :ask (:recommend e)) (some ruled (step-back-areas e :ask)))
                                         (and nxt (some ruled (new-rejected-areas nxt judged))))
                             recorded (some ruled (map :area (:step-back e)))
                             asks?    (seq (str/trim (str (:asks e))))
                             ask-kind (cond (seq (step-back-areas e :ask))      :area
                                            (some :for-person (:findings e))   :claim
                                            (= :proceed (:recommend e))        :grant
                                            :else                              :other)]
                         {:seen seen'
                          :acc  (cond-> (-> acc
                                            (update :findings + (count claimed))
                                            (update :on-hot + (count on-hot)))
                                  (seq ruled)                         (update :ruling-on-hot inc)
                                  (and (seq ruled) carried)           (update :stepped-back inc)
                                  (and (seq ruled) recorded (not carried)) (update :step-back-not-carried inc)
                                  asks?                               (update-in [:asks ask-kind] inc))}))))
                 {:acc acc :seen []}
                 (map-indexed vector es))))))
         acc
         by-line)))
    {:findings 0 :on-hot 0 :ruling-on-hot 0 :stepped-back 0 :step-back-not-carried 0
     :asks {:area 0 :claim 0 :grant 0 :other 0}}
    ledgers)))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :map] [:sequential :map]]}
  lineage-entries
  "The ledger entries `hot-areas` and `heat` read for `design` on `ws-id`: the designs of its
   lineage (`lineage-of`'s reach — its :supersedes chain, or the same :intent), the decisions that
   judged them, and every grant and person-written intent on the workstream, oldest first."
  [project ws-id design]
  (let [line    (into #{} (map :design-seq) (lineage-of project ws-id :design-decision :design-seq design))
        chain   (loop [d design seen #{}]
                  (if (or (nil? d) (nil? (:seq d)) (seen (:seq d)))
                    seen
                    (recur (some->> (get-in d [:supersedes :seq]) (ws/entry-at-seq project ws-id))
                           (conj seen (:seq d)))))
        seqs    (into line chain)]
    (vec (sort-by :seq
                  (concat (filter (comp seqs :seq) (ws/entries-of project ws-id :design))
                          (filter (comp seqs :design-seq) (ws/entries-of project ws-id :design-decision))
                          (ws/entries-of project ws-id :design-approved)
                          (filter :supersedes (ws/entries-of project ws-id :intent)))))))

(defn- withdrawable
  "The claims of `baseline` that `findings` refute and `refuted-running` counts at
   `withdrawable-after` or more, as a sorted `{claim-id n}` — the claims its amender may remove with
   a reason. A refuted module or health observation is never one: its removal is measured as what it
   is, and offering it would promise a withdrawal the report will not show."
  [baseline findings refuted-running]
  (let [claims (retreat/claim-ids baseline)]
    (into (sorted-map)
          (keep (fn [id] (let [n (get refuted-running id 0)]
                           (when (and (claims id) (>= n withdrawable-after)) [id n]))))
          (distinct (keep :claim-id (remove #(or (:blocks %) (:unsettled %) (:for-person %)) findings))))))

(defn- enumerated-ids
  "The ids of elements carrying an :interface, in `design`'s model or the `baseline` it cites — the
   design may restate an element by id alone and leave its interface where the baseline wrote it.
   nil `design` for a baseline's own."
  [design baseline]
  (into #{}
        (comp (filter #(seq (str (:interface %)))) (keep :id))
        (concat (get-in design [:model :elements])
                (get-in baseline [:model :elements])
                (:modules baseline))))

(defn- interface-spent
  "The elements of `baseline` whose :interface `findings` refute (:refutes-interface) and
   `interface-running` counts at `withdrawable-after` or more, as a sorted `{id n}` — inventories
   refuted member by member, which its amender is offered a restatement or a cut for
   (`interface-block`), never a removal: an element is no claim, and its removal is measured as
   what it is. A refutation of the element's readings is no evidence about its members, and spends
   nothing here."
  [baseline findings interface-running]
  (let [enumerated (enumerated-ids nil baseline)]
    (into (sorted-map)
          (keep (fn [id] (let [n (get interface-running id 0)]
                           (when (and (enumerated id) (>= n withdrawable-after)) [id n]))))
          (distinct (keep :claim-id (filter :refutes-interface
                                            (remove #(or (:blocks %) (:unsettled %) (:for-person %)) findings)))))))

(defn- interface-block
  "What an amender — of a baseline or a design — is told about the elements in `interfaces`, `{id
   n}`, each an :interface refuted `n` readings running, or nil when there are none. `by-hand` is
   `withdrawal-block`'s: the record under repair was a person's, and its enumeration their scoping.

   Both repairs are offered at the second refutation, and the widest kind is the restatement asked
   for: a kind of fn is refuted by the first member that is a map or a macro, and two judges
   sampling one list find different missing members, so an enumeration that has failed twice is
   not settled by a third.

   It names no cause for the run. A refutation of a restated :interface is as often a member it
   mis-stated as one it omitted, and an amender told `each time by a member it did not list` goes
   looking for the next member while the clause it wrote stays false."
  [interfaces by-hand]
  (when (seq interfaces)
    (str "\n\nAN INTERFACE NO ENUMERATION HAS SETTLED. "
         (str/join ", " (for [[id n] interfaces] (str "[" id "] has been refuted " n " readings running")))
         ".\nDo NOT add the member this round found: the next round finds the next one.\n"
         "Two repairs are left, and you choose between them:\n\n"
         "  - RESTATE it by the WIDEST kind its members share — `the public vars of ns X\n"
         "    that callers in scope use` — ruled as WHAT AN :interface STATES says. Name a\n"
         "    narrower kind (a kind of fn, of map, of handler) only where a claim of the\n"
         "    record rests on that narrower kind: every member outside it is the next\n"
         "    finding.\n"
         "  - CUT IT BACK: keep only what a search recorded in :read-at establishes, and\n"
         "    drop every member, caller and receive/return clause no reading has\n"
         "    confirmed. What the element keeps to itself belongs in what it hides, not\n"
         "    in a longer list of what it publishes.\n\n"
         "Hold a restatement to these:\n"
         "  - A category quantifies (`each`, `every`, `all`) only over members you\n"
         "    checked. One you did not check, leave out of the sentence.\n"
         "  - It says what members receive, return or are handed only when you read\n"
         "    every path that produces it — every call site, not the one the finding\n"
         "    cited. One path read is a fact about that path, stated of that path.\n"
         "  - Callers are named only from a search you ran and recorded in the element's\n"
         "    :read-at. With no such search, name none.\n"
         "  - A finding's :claim is a refutation, not wording to transcribe: it says what\n"
         "    was false at the sites it cites, and is true of nothing else until you\n"
         "    read the rest.\n"
         "Where neither repair holds, ask instead: dispute the numbered line, naming why."
         (when by-hand
           (str "\n\nThe last enumeration was not this loop's: entry " by-hand " was written by hand.\n"
                "Its members were a person's scoping, not an amender's guess. Where the finding\n"
                "is about what that scoping left out, a precise restatement of the members the\n"
                "person chose, with the scope said, has not been tried and is an honest repair.")))))

(defn- withdrawal-block
  "What an amender is told about the claims in `spent` (`withdrawable`) and the elements in
   `interfaces` (`interface-spent`), or nil when there are none. `by-hand` is the :seq of the record
   under repair when a person wrote it, superseding another, else nil: the last rewording the count
   charges to the claim was then theirs, and a precise restatement by an amender has not been tried
   — an amender told otherwise weakens a claim the code supports."
  [spent interfaces by-hand]
  (not-empty
   (str
    (when (seq spent)
     (str "\n\nA CLAIM NO REWORDING HAS SETTLED. "
          (str/join ", " (for [[id n] spent] (str "[" id "] has been refuted " n " readings running")))
          ",\neach time after a rewording of it. Restating it at the same strength is off the\n"
          "table: that has been tried, and it was the next finding — and so is adding a\n"
          "conditional for this round's counterexample, which leaves the next one standing.\n"
          "Three honest repairs are left, and you choose between them:\n\n"
          "  - WEAKEN it to what the cited code guarantees, including on its failure path —\n"
          "    what the code tries, not what it achieves when every call succeeds.\n"
          "  - SPLIT it. Keep under its id the core no reading has refuted — what every\n"
          "    refutation of it left standing — and either drop the remainder or state it\n"
          "    as a new claim, with a new id, listing the paths it covers, each one you\n"
          "    read. State both at the granularity the code supports: one claim per\n"
          "    mechanism the code has, never one universal over paths nobody listed.\n"
          "  - REMOVE it, when no other claim, element or derivation in the record rests on\n"
          "    it, and give the reason under :withdrawn. That removal is the repair, not a\n"
          "    retreat from one: it is reported to a human as a withdrawal carrying your\n"
          "    reason. A removal without a reason is reported as a claim dropped."
          (when by-hand
            (str "\n\nOne caveat. The last rewording was not this loop's: entry " by-hand " was written by\n"
                 "hand. If the finding is about what that edit introduced, a precise restatement\n"
                 "of what the code does has not been tried, and is a fourth honest repair."))))
    (interface-block interfaces by-hand))))

(defn- design-spent
  "The subjects a design round's `raised` lines refute that `refuted-running` counts at
   `withdrawable-after` or more, as a sorted `{id n}`. Claims and elements alike: a design states
   both, and an element refuted that many readings running is an :interface being extended one
   member at a time (`design-withdrawal-block`)."
  [raised refuted-running]
  (into (sorted-map)
        (keep (fn [id] (let [n (get refuted-running id 0)]
                         (when (>= n withdrawable-after) [id n]))))
        (distinct (mapcat refuted-ids (remove :for-person raised)))))

(defn- design-withdrawal-block
  "What a design amender is told about the subjects in `spent` (`design-spent`), or nil when there
   are none. `enumerated` (`enumerated-ids`) says which of them are an :interface rather than a claim,
   and `by-hand` is `interface-block`'s.

   Not the baseline's `withdrawal-block`: a design has no :withdrawn — dropping a claim from one is
   a retreat, measured as one — so what is left to offer is weakening, a residual stated as a class,
   or the person. Each repair names the CLASS of the cases, because a rewording that answers one
   counterexample is what produced the run."
  [spent enumerated by-hand]
  (let [interfaces (filter (comp enumerated key) spent)
        claims     (remove (comp enumerated key) spent)
        running    #(str/join ", " (for [[id n] %] (str "[" id "] has been refuted " n " readings running")))]
    (str
     (when (seq claims)
       (str "\n\nA CLAIM NO REWORDING HAS SETTLED. " (running claims)
            ",\neach time after a rewording of it. Restating it at the same strength is off the\n"
            "table: that has been tried, and it was the next finding — a rewording that answers\n"
            "this round's counterexample leaves the next one standing. Three honest repairs are\n"
            "left, and you choose between them:\n\n"
            "  - WEAKEN it to what the cited code guarantees, including on its failure path —\n"
            "    what the code tries, not what it achieves when every call succeeds. A claim\n"
            "    bundling several promises keeps those the code keeps, and gives up the rest.\n"
            "  - STATE THE RESIDUAL AS ONE CLASS. Keep what the code guarantees as the claim,\n"
            "    and name the cases it does not cover by what they share — one class, never\n"
            "    this round's counterexample — as an accepted limit of this design or of its\n"
            "    phase.\n"
            "  - ASK, when whether that class is acceptable is the intent's question and not\n"
            "    yours: dispute the numbered line as one only a person can answer, naming the\n"
            "    class. The judge is asked again with it, and may keep it for the person."))
     (interface-block interfaces by-hand))))

(defn- restated-area-block
  "What a design amender is told about `restated` — the hot areas the judge's :step-back restates
   (`restated-areas`) — or nil with none: each area as the judge was shown it, the approach to
   restate rather than the newest finding to repair, and what it gave up to go under :rejected with
   the area's id. `spent-in` is the spent subjects inside them (`design-spent`): the restatement is
   their repair, so they are named here and not offered `design-withdrawal-block`'s."
  [restated spent-in]
  (when (seq restated)
    (str "\n\nAN AREA THE JUDGE STEPPED BACK ON. Findings kept landing in it across rounds and\n"
         "runs, each repair followed by the next, and the judge reads that as the area's\n"
         "APPROACH being off. Do not repair its newest finding alone: restate how the\n"
         "area does what its claims promise, so that the findings below stop arising, and\n"
         "change its claims to say the restated approach. Add the approach you give up\n"
         "to :rejected, with :area set to the area's id and :why-not saying which of\n"
         "these findings it kept producing. The numbered lines on these claims are\n"
         "answered by the restatement; say so under each.\n"
         (when (seq spent-in)
           (str "Refuted readings running, and repaired by this restatement rather than\n"
                "weakened or given a residual: "
                (str/join " " (map #(str "[" % "]") (sort spent-in))) "\n"))
         "\n"
         (hot-area-lines restated))))

(defn- named-ids
  "The claims a record finding is keyed to: a design finding's :claim-ids, else its :claim-id."
  [f]
  (into [] (keep (comp not-empty str)) (or (seq (:claim-ids f)) [(:claim-id f)])))

(defn- finding-said
  "Finding `f` as a person reads it: what it found — its :claim, else the :note a derived check's
   finding carries it in — after the claims it is keyed to (`named-ids`), `[a, b] text`. Never the
   check's name, which says what was judged and not what was found. Nil when `f` states nothing and
   names no claim."
  [f]
  (let [ids  (named-ids f)
        text (some #(not-empty (str/trim (str %))) [(:claim f) (:note f)])]
    (when (or (seq ids) text)
      (str/trim (str (when (seq ids) (str "[" (str/join ", " ids) "] ")) text)))))

(defn- refuted-ids
  "The claims a record finding refutes (`named-ids`). A gap (:blocks) refutes nothing, neither does
   a subject no reading could rule on (:unsettled), and neither does a :for-person finding: the
   claim it names is the one its question is about (`asked-ids`). Every reading, split, overturn and
   refutation run is counted through here, so a question keyed to a claim — by the judge, or by an
   ask's `person-marked` — would otherwise read as that claim falsified."
  [f]
  (if (or (:blocks f) (:unsettled f) (:for-person f))
    []
    (named-ids f)))

(defn- asked-ids
  "The claims a :for-person finding's question is about (`named-ids`); none for any other finding."
  [f]
  (if (:for-person f) (named-ids f) []))

(def ^:private unsettled-after
  "How many readings since its last refutation may come back unchecked before a subject's amender is
   handed it. Two: one is a judge that could not reach the evidence this time; a second is a record
   asking for evidence no reading of the code has, which a third reading will not have either."
  2)

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:map-of :string :map]]}
  unchecked-running
  "How many readings have declared each subject unchecked since one last refuted it, with the reason
   each gave — `{id {:n n :reasons [reason ...]}}`, reasons oldest first, for every id whose newest
   reading in `judgements`, oldest first, declared it unchecked.

   Since the last refutation or :owed ruling, not in a row: a confirmation between two unchecked
   readings shows a judge can sometimes rule, not that the evidence is in the code, and a subject
   alternating confirmed and unchecked otherwise never reaches a pair or its amender. A refutation
   ends the count, because the amender then has the subject and what it writes is another claim. An
   :owed ruling ends it too: it rules the claim a sound commitment whose evidence the build or the
   landing produces, so that no reading finds that evidence in the code is what owed means, not a
   defect of the record. A judgement that both owes a subject and lists it unchecked has owed it. A
   reading unchecked because a tool failed (:tool-failure) is not counted — it says nothing about
   the claim, and no amender repairs a sandbox — though it still leaves the newest reading unchecked
   (`n` may be 0).

   A reading of a subject is a judgement that ruled on it: confirmed it, held it :owed, found against
   it, or declared it unchecked. One that did none — it was settled, or left unruled — is not one.
   The reasons are carried and never compared: no two judges word one reason alike, so a match on
   them would never fire, and whether they are one reason is for whoever is handed them to say."
  [judgements]
  (let [[counts newest]
        (reduce (fn [[counts newest] {:keys [confirmed owed findings unchecked]}]
                  (let [refuted   (mapcat refuted-ids findings)
                        unchecked (remove (comp (set owed) :id) unchecked)]
                    [(reduce (fn [cs {:keys [id reason]}]
                               (-> cs
                                   (update-in [id :n] (fnil inc 0))
                                   (update-in [id :reasons] (fnil conj []) reason)))
                             (apply dissoc counts (concat refuted owed))
                             (remove :tool-failure unchecked))
                     (merge newest
                            (zipmap (concat confirmed owed refuted) (repeat :ruled))
                            (zipmap (map :id unchecked) (repeat :unchecked)))]))
                [{} {}] judgements)]
    (into {} (keep (fn [[id ruling]]
                     (when (= :unchecked ruling) [id (get counts id {:n 0 :reasons []})])))
          newest)))

(defn ^{:malli/schema [:=> [:cat :map [:map-of :string :map]] [:vector :map]]}
  unsettled-findings
  "A finding for each subject a baseline `record` declared unchecked that `running`
   (`unchecked-running`, this judgement included) counts at `unsettled-after` or more — handed to
   the amender to rule on, because the judge cannot and would be asked again every round while the
   record is called sufficient over it.

   A baseline's only. A design claim no reading can settle is one whose evidence the build or the
   landing produces: owed, which its judge rules it, and nothing an amender could repair.

   :unsettled is the run's length and :reasons each reading's; :cites is empty, since what the
   finding points at is the subject's absence of evidence, which no site holds."
  [record running]
  (vec (for [{:keys [id]} (:unchecked record)
             :let [{:keys [n reasons]} (get running id)]
             :when (and n (>= n unsettled-after))]
         {:claim-id  id
          :claim     (str "[" id "] has come back unchecked " n " readings running")
          :unsettled n
          :reasons   (vec reasons)
          :cites     []})))

(defn- unsettled-claims
  "The claims of `baseline` among `findings` that no reading could rule on (`unsettled-findings`),
   as a sorted `{claim-id n}` — what its amender may also remove with a reason. A module or health
   observation is never one, for the reason `withdrawable` gives."
  [baseline findings]
  (let [claims (retreat/claim-ids baseline)]
    (into (sorted-map)
          (keep (fn [{:keys [claim-id unsettled]}]
                  (when (and unsettled (claims claim-id)) [claim-id unsettled])))
          findings)))

(defn- unsettled-block
  "What a baseline amender is told about the subjects among `findings` no reading could rule on, or
   nil when there are none."
  [findings]
  (when-let [ids (seq (distinct (mapcat #(when (:unsettled %) (or (seq (:claim-ids %)) [(:claim-id %)]))
                                        findings)))]
    (str "\n\nA SUBJECT NO READING CAN RULE ON. "
         (str/join ", " (map #(str "[" % "]") ids))
         " came back unchecked reading after\n"
         "reading: what it asserts is not in the code — production history, the contents of a\n"
         "database — so the judge cannot settle it, asks again every round, and the record is\n"
         "called sufficient over it unruled. A further reading will not have the evidence\n"
         "either. Rule on it here, one of three ways:\n\n"
         "  - REWORD it to what the code shows, so the next reading can confirm or refute it.\n"
         "  - MOVE what the code cannot show into :unknowns — declared, not determined —\n"
         "    keeping in the subject only what the code shows, or removing it if that is nothing.\n"
         "  - DROP it, when no other claim, element or derivation in the record rests on it.\n\n"
         "A claim removed either way is named under :withdrawn with why, and is reported to a\n"
         "human as a withdrawal carrying your reason. Removed without one, it is reported as a\n"
         "claim dropped.")))

(defn ^{:malli/schema [:=> [:cat :any :map :any] [:maybe :map]]}
  record-round-veto
  "Whether a record round that repeats the last round's findings, by `base-key`, is still moving,
   with what decided it — nil when no round came before this one. `:changed?` on it is the
   engine's `:changed?` (`record-round-changed?`), which vetoes `nido.review.loop/no-progress?`;
   the rest rides on the judge phase, so a run that stopped says which leg failed.

   A record finding is keyed on the claim it refutes, so a claim amended for one counterexample and
   refuted by another keys the same both times; without this, one repeat of a claim id ends the
   run, after one amendment. Changed when the round before this one amended the record and every
   repeated identity has `:moved?`, by either of two legs:
   - its sites, the subject's `anchors` taken out, are disjoint from last round's — a new
     counterexample, not the old one surviving its rewrite. Without the anchors a single line every
     counterexample to the subject passes through reads two different defects as one. An identity
     that either round points at nothing for, anchors aside, is no evidence of movement.
   - its :cites quote only record text last round's did not (`fresh-cites?`). Its sites overlap
     whenever the amend wrote a new clause about the code the last finding cited, which is the
     amend being read, not ignored. This leg also passes the old defect surviving a rewording, and
     does not try to tell the two apart: `unfixable` and the yield below are what bound that.

   Bounded twice. `unfixable` still gives up on a defect raised in four consecutive rounds, which
   this does not touch. And the veto YIELDS once a repeated subject is `:spent` past
   `withdrawable-after` readings running (off the round's ctx, the judge stage's `spent`): its
   amender has then reworded it twice and been refuted each time — after being offered its
   withdrawal on a baseline, its weakening on a design — and a claim no rewording settles wants a
   person or a drop, not a third rewording. Only a subject the amender was offered that for can
   yield it (`spent`); `:spent` on the answer is the subjects that did.

   `:repeats` has one row per repeated identity: `:key`, `:moved?`, and when present `:anchors`,
   `:overlap` (the shared sites, anchors out) and `:fresh-cites`."
  [base-key ctx prior]
  (when-let [prev (last (filter #(and (= (dec (:iter ctx)) (:iter %)) (not (:quiet %))) prior))]
    (let [was     (group-by base-key (:findings prev))
          now     (group-by base-key (:findings ctx))
          rounds  (conj (vec prior) {:findings (:findings ctx)})
          repeat  (fn [[k fs]]
                    (let [anchor (anchors (subject-sites base-key k rounds))
                          a      (defect-sites (get was k) anchor)
                          b      (defect-sites fs anchor)
                          shared (into (sorted-set) (filter a) b)
                          fresh? (fresh-cites? (mapcat :cites (get was k)) (mapcat :cites fs))]
                      (cond-> {:key k :moved? (or (and (seq a) (seq b) (empty? shared)) fresh?)}
                        (seq anchor) (assoc :anchors (vec (sort anchor)))
                        (seq shared) (assoc :overlap (vec shared))
                        fresh?       (assoc :fresh-cites true))))
          repeats (mapv repeat (filter (comp was key) now))
          ;; A design round's broken check is carried as the check itself, its :status on it.
          statuses (into {} (keep #(when (:status %) [(:check %) (:status %)])) (:findings ctx))
          yields  (into (sorted-map)
                        (keep (fn [id] (let [n (get (:spent ctx) id 0)]
                                         (when (> n withdrawable-after) [id n]))))
                        (into #{} (comp (filter (comp was base-key)) (mapcat #(run-keys statuses %)))
                              (:findings ctx)))]
      (cond-> {:changed? (boolean (and (:amended? prev) (every? :moved? repeats) (empty? yields)))
               :amended? (boolean (:amended? prev))
               :repeats  repeats}
        (seq yields) (assoc :spent yields)))))

(defn ^{:malli/schema [:=> [:cat :any :map :any] :boolean]}
  record-round-changed?
  "`record-round-veto`'s `:changed?`: false when no round came before this one."
  [base-key ctx prior]
  (boolean (:changed? (record-round-veto base-key ctx prior))))

(defn- raised-since
  "`findings` (this round's) each stamped `:raised-since`: the iter of the round its defect was first
   raised in. Inherited from a finding under the same identity (`base-key`) whose sites, the
   subject's `anchors` out, overlap this one's (`same-defect?`): in the newest of `prior`'s
   :findings, or in any of `prior`'s :asked — a person's question held aside while the amender ran
   stands unanswered across the rounds after it, however many filed it under nothing; this round's
   iter otherwise. What `unfixable` counts attempts on (`attempt-key`), since an identity is a
   claim and four repaired counterexamples to one claim are not one repair failing four times."
  [base-key iter prior findings]
  (let [prior  (remove :quiet prior)
        prev   (last prior)
        rounds (conj (vec prior) {:findings findings})
        held   (mapcat :asked (reverse prior))]
    (mapv (fn [f]
            (let [k      (base-key f)
                  anchor (anchors (subject-sites base-key k rounds))
                  mine   (defect-sites [f] anchor)
                  from   (some #(when (and (= k (base-key %))
                                           (same-defect? (defect-sites [%] anchor) mine))
                                  (:raised-since %))
                               (concat (:findings prev) held))]
              (assoc f :raised-since (or from iter))))
          findings)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  attempt-key
  "A record loop's `run-loop` :attempt-key over its `finding-key`: the identity and the round the
   defect was first raised in (`raised-since`), so `unfixable` counts the rounds one defect survived
   and a new counterexample to the same claim restarts the count."
  [finding-key]
  (fn [f] [(finding-key f) (:raised-since f)]))

(defn ^{:malli/schema [:=> [:cat :map :any] :boolean]}
  baseline-round-changed?
  "`record-round-changed?` for the baseline loop."
  [ctx prior]
  (record-round-changed? baseline-finding-base-key ctx prior))

;; ── The appeal channel ──────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any :any :any] :map]}
  parse-amend-answer
  "What an amender may hand back: an amended record, objections to what it was
   asked to amend for, or both — and, with the record, the reason for each claim it
   removed on purpose (:withdrawn). With either, :stale: the ids of subjects it puts in question
   for the next judge — made false by a finding it accepted or by its repair of one, whether it
   repaired them or not, or holding a clause it added and could not verify; :stale-because, `{id reason}` for those it gave a reason for — an entry may be a bare id,
   as every answer was before reasons were asked for; and :swept, what its sweep of each accepted
   finding reported, as `[{:finding n :amended :stale :unaffected}]` keyed by the finding's number.

   A bare record — no wrapper — is still accepted, because that is what the
   answer was before there was anything to say back, and a shape change is not a
   reason to stop reading records already written.

   Disputes are made BY NUMBER against the findings as they were listed. The
   amender never computes a key, and nothing has to match text back to text: a
   number is either in range or it is not. One out of range is never guessed at:
   it is named under :out-of-range, `[{:field :disputes|:out-of-reach :finding n}]`, for the
   round to hand the answer back over (`renumbered-answer!`). One that objects without saying
   why is dropped — an objection with no reason cannot be answered and is not an appeal.

   :out-of-reach is read the same way: a line whose repair, or what is left of it, lies in no record
   the amender may write. Each carries the line it names as :finding, since what it is handed to
   is a person rather than a judge holding the round's findings.

   :standing-ask is the amender saying the person's question still stands — `[{:id :because}]`, :id
   the asked claim its repair bears on, when it names one. Keyed to no line, because it is not an
   answer to one: a line it repaired stays answered."
  [raw findings base-key]
  (when (map? raw)
    (let [record   (if (:format raw) raw (:record raw))
          stale    (when-not (:format raw) (let [s (:stale raw)] (when (sequential? s) s)))
          in-range? (fn [n] (and (int? n) (<= 1 n (count findings))))
          entries  (fn [k] (when-not (:format raw) (let [es (get raw k)] (when (sequential? es) (filter map? es)))))
          numbered (fn [entries]
                     (vec (keep (fn [{:keys [finding because evidence]}]
                                  (let [f (when (in-range? finding) (nth findings (dec finding)))]
                                    (when (and f (not (str/blank? (str because))))
                                      [f {:key      (base-key f)
                                          ;; What `disputed-n` tells this defect from another under the key by.
                                          :sites    (vec (sort (sites f)))
                                          :claim    (or (finding-said f) (str "finding " finding))
                                          :because  (str because)
                                          :evidence (vec (map str evidence))}])))
                                entries)))]
      {:record   (when (map? record) record)
       :disputes (mapv second (numbered (entries :disputes)))
       :out-of-reach (mapv (fn [[f o]] (assoc (dissoc o :sites :evidence) :finding f))
                           (numbered (entries :out-of-reach)))
       :out-of-range (vec (for [k [:disputes :out-of-reach]
                                {:keys [finding]} (entries k)
                                :when (not (in-range? finding))]
                            {:field k :finding finding}))
       :standing-ask (vec (keep (fn [{:keys [id because]}]
                                  (when-not (str/blank? (str because))
                                    (cond-> {:because (str because)}
                                      (not (str/blank? (str id))) (assoc :id (slug id)))))
                                (when-not (:format raw)
                                  (let [w (:standing-ask raw)] (when (sequential? w) (filter map? w))))))
       ;; `{id reason}`. Which of these a round honours is its caller's to say; one without a
       ;; reason is not a withdrawal, only a claim dropped.
       :withdrawn (into {} (keep (fn [{:keys [id because]}]
                                   (when-not (or (str/blank? (str id)) (str/blank? (str because)))
                                     [(str id) (str because)])))
                        (when-not (:format raw)
                          (let [w (:withdrawn raw)] (when (sequential? w) (filter map? w)))))
       ;; Not checked against the record here: an id no subject carries unsettles nothing.
       :stale (into #{} (comp (map #(str/trim (str (if (map? %) (:id %) %)))) (remove str/blank?))
                    stale)
       :stale-because (into {} (keep (fn [e]
                                       (when (and (map? e) (not (str/blank? (str (:id e))))
                                                  (not (str/blank? (str (:because e)))))
                                         [(str/trim (str (:id e))) (str (:because e))])))
                            stale)
       :swept (vec (keep (fn [{:keys [finding] :as e}]
                           (when (and (int? finding) (<= 1 finding (count findings)))
                             (into {:finding finding}
                                   (for [k [:amended :stale :unaffected]
                                         :let [ids (get e k)]
                                         :when (sequential? ids)]
                                     [k (mapv str ids)]))))
                         (when-not (:format raw)
                           (let [w (:swept raw)] (when (sequential? w) (filter map? w))))))})))

(defn- raised-last-round
  "The disputes the amender of the round before `iter` raised: the newest non-quiet `history` entry
   at `(dec iter)`. Only those, because the judge that reads them is the one that ends each
   (`dispute-endings`); a dispute from any earlier round was already ended by the round after it."
  [history iter]
  (:disputes (last (filter #(and (= (dec iter) (:iter %)) (not (:quiet %))) history))))

(defn- disputed-claims
  "The claim ids a dispute's `:key` names — a baseline finding's `[:claim-id id]` or
   `[:unsettled id]`, a design finding's `:claims` — or nil for a key under no claim (a blocked
   derivation, a finding told apart only by the code it cites)."
  [k]
  (when (vector? k)
    (case (first k)
      (:claim-id :unsettled) [(second k)]
      :check                 (not-empty (get (apply hash-map (drop 2 k)) :claims))
      nil)))

(defn ^{:malli/schema [:=> [:cat :any :int [:maybe [:set :string]]] :any]}
  disputes-for-judge
  "The objections the judge of round `iter` has to answer: those the round before raised
   (`raised-last-round`), less any keyed on claims none of which the round asks a ruling on
   (`asked`) — settled, or no longer a subject — since a judge told to withdraw or re-report a
   finding about a claim it may not rule on can do neither. A dispute under no claim is always
   kept. nil `asked` restricts nothing."
  [history iter asked]
  (vec (remove (fn [{k :key}]
                 (when-let [ids (and asked (disputed-claims k))]
                   (not-any? asked ids)))
               (raised-last-round history iter))))

(defn- element-id-rule
  "The rule for an element's id given to every amender re-stating a record in the shared model. One
   text for both, because an id an amender invents is resolved by the next round against one
   listing whichever record it was invented on."
  [declared?]
  (if declared?
    (str "This project declares its design, so an element's id is its canvas identity,\n"
         "exactly as `clojure -M:fukan -m fukan.cli elements` lists it — never the id an\n"
         "older record gave it. The next round resolves every claim subject\n"
         "against that listing, and an id it does not hold stops the round.\n")
    (str "This project declares no design, so an element keeps the id the record already\n"
         "gave it, and an element new to the record takes an id of the record's own.\n")))

(defn- relation-shapes
  "The `:baseline` citation's variants as the write schema states them, one line each — read off
   `report/BaselineRelation` so the prompt and the ledger cannot disagree about a key."
  []
  (str/join
   "\n"
   (for [[relation _ variant] (m/children (m/schema report/BaselineRelation))]
     (str "    " relation " — "
          (str/join ", " (for [[k props s] (m/children variant)
                               :when (not= :relation k)]
                           (str k " " (pr-str (m/form s))
                                (when (:optional props) " (optional)"))))))))

(defn- coupled-edits
  "The write rules that tie one field of a `kind` record to another, for whoever amends it — nil
   for a baseline from before strata, which none of them bind. The ledger refuses a record that
   satisfies one side and not the other, and an amender changing one field has no reason to look
   at the second."
  [kind record]
  (case kind
    :baseline
    (when (strata-era? record)
      (str "EDITS THAT TRAVEL TOGETHER. A stratum whose :stratified/level reading is\n"
           "anything but :sound must be named, under :about, by a :health observation in\n"
           "the same record — and a health observation's :about names only strata the\n"
           "record lists. Demoting a reading and adding the observation that names it\n"
           "is ONE edit; the ledger refuses a record that makes only the first.\n"
           "Every stratum is listed twice, once by id under :strata and once as a\n"
           ":sort :stratum element of :model, and that element says what it provides\n"
           "(:interface) and carries a :stratified/level reading. A stratum you add\n"
           "needs all four; one short of any is refused.\n\n"))
    :design
    (str "EDITS THAT TRAVEL TOGETHER. :baseline names the relation, and each relation\n"
         "carries exactly these keys beside :relation, no others:\n"
         (relation-shapes) "\n"
         "A :revisit names under :breaks each line of the cited baseline it stops making\n"
         "true — a load-bearing property, or, for a moved module boundary, that module's\n"
         "interface or what it hides. A move that stops no baseline line being true is\n"
         "not a :revisit. Changing the relation means changing its keys with it: a\n"
         ":within keeps no :breaks, not even an empty one.\n"
         (when (contains? record :model)
           (str "A design takes an element or claim out of the\n"
                "model it is laid over under :model :removed {:elements [ids] :claims [ids]} —\n"
                "inside :model, never at the record's top level — and never also states an id\n"
                "it removes. An id the design simply leaves out is carried unchanged, not\n"
                "removed.\n"
                "An element the baseline does not already describe is described here: a\n"
                "module it adds says what it :hides and its :interface; a stratum it adds\n"
                "says what it provides (:interface) and carries a :stratified/level reading.\n"))
         "A :spin-out's :ref names a follow-up that already exists. You cannot file one\n"
         "from here, and a number you guess names someone else's: where a remainder has\n"
         "no ref yet, route it otherwise and say under :open that it needs filing.\n\n")))

(defn- strata-finding?
  "Whether finding `f` against `baseline` concerns its strata: a gap blocking the stratified
   derivation, or a finding about a stratum the baseline lists."
  [baseline f]
  (or (= :stratified (:blocks f))
      (contains? (set (:strata baseline)) (:claim-id f))))

(def ^:private strata-shape
  "Every field a stratum is written in, literally, for an amender answering a finding about strata.
   `coupled-edits` says which fields must agree; this says what they look like, which an amender
   adding the first stratum to a record has nowhere in the record to copy from — and went to read
   nido's schema to learn. It also says what a stratum does NOT carry, because the field it looked
   for was a membership list."
  (str "STRATA, AS THE LEDGER TAKES THEM. A finding below concerns strata, and this is\n"
       "every field a stratum is written in — there is no other:\n\n"
       "  :strata [\"<id>\" ...]   floor first; [] says none is declared, not an omission\n"
       "  under :model :elements, one for each of those ids:\n"
       "    {:id \"<id>\" :sort :stratum\n"
       "     :interface \"<the vocabulary this level provides to what is written in it>\"\n"
       "     :readings [{:lens :stratified/level :verdict :sound :because \"<why>\"}]}\n"
       "  and, for a verdict other than :sound, under :health:\n"
       "    {:id \"<slug>\" :observation \"...\" :axis :design :evidence [\"path:line\"]\n"
       "     :about [\"<the stratum's id>\"]}\n\n"
       "A stratum names no members, and nothing names what it rests on: which modules\n"
       "sit in a level is what its :interface and the claims :about it say. Its id\n"
       "follows the element id rule below.\n\n"))

(def ^:private amender-reading
  "How an amender reads, which the launch enforces (`stages/amender-tools`): told here, so its
   first shell read is not spent finding out."
  (str "Read code with the Read, Grep and Glob tools. Your shell runs read-only jj\n"
       "(jj file show, jj diff, jj log, jj show, jj st), the check command and plain\n"
       "reads; any command that writes is denied, and so is a write to any file but\n"
       "your answer. Run every jj command with --ignore-working-copy (`jj\n"
       "--ignore-working-copy log …`): without it jj tries to snapshot the working copy,\n"
       "and is refused.\n\n"))

(defn- check-block
  "How an author checks its answer file against the ledger before handing it over, or nil with no
   command to offer. The append still decides; this only lets the author find out first."
  [check-cmd]
  (when check-cmd
    (str "CHECK IT BEFORE YOU FINISH. Once the file is written, run\n\n  " check-cmd "\n\n"
         "It makes every check the append will make, with the citation the loop will set,\n"
         "and writes nothing. It prints what the ledger would refuse; repair what it names.\n\n")))

(defn- sound-rewrite-rules
  "What makes an amender's rewrite of a refuted claim true beyond the one counterexample it was
   handed. Every clause answers a way a rewrite has read as a repair and been the next round's
   finding: the cited site repaired while its siblings stayed false, an `only` exchanged for a new
   closed list false over code the amender had just read, a clause or promise no finding asked
   for, a universal lifted from the judge's own counterexample text, a :falsified-by the record
   itself satisfies, a summary restating a claim and so refuted beside it on the same
   counterexample — a subject `spent` never counts, so nothing but the cap bounded it — and, for
   a design, which `baseline?` says is shown one, a widened quantifier that crosses a property the
   baseline already holds of the code. `kind` names where a universal nobody checked may be parked
   instead of asserted: a baseline's :unknowns, a design's :open."
  [kind baseline?]
  (str "REPAIR THE CLASS, NOT THE INSTANCE. A counterexample is one member of the\n"
       "failure it exhibits. Name that class — not the launcher the judge cited but\n"
       "every process that can create the resource; not the writer it found but every\n"
       "writer of the table — find its other members, and restate the claim so it is\n"
       "true of all of them. A claim repaired at the cited site alone is refuted next\n"
       "round by the member beside it. A list or `every` claim is re-derived whole —\n"
       "every public fn and its outside callers, every clause of the statement — never\n"
       "patched by appending the member the judge named. A universal over what a\n"
       "component reads or calls has members in what it calls in turn: follow them, or\n"
       "bound the claim to the files you surveyed.\n\n"
       "A SUMMARY NAMES WHAT IT SUMMARISES; IT NEVER RESTATES IT. :shape and a\n"
       "composition say how the claims and elements fit together, and name each by its\n"
       "bracketed id — `[poller-owns-its-thread]` — rather than repeating the clause that\n"
       "claim states. A clause stated twice is refuted twice whenever it is false, and\n"
       "the summary, which is never offered withdrawal, carries every such refutation\n"
       "into the next run. So whenever you amend a claim or element the summary\n"
       "restates, replace the restatement with the id in this same amendment, whether\n"
       "or not the summary was refuted, and report the summary under :swept as amended\n"
       "— but only a clause that claim states: one it does not carry stays in the\n"
       "summary, or becomes a claim of its own.\n"
       "A summary refuted for disagreeing with a claim or element is repaired by putting\n"
       "that one's id where the paraphrase stood, never by rewording the paraphrase: the\n"
       "reworded clause is a fresh statement of the claim, and the next round refutes it\n"
       "on a case the claim already handles. Never copy a\n"
       "finding's detail into the summary: it belongs on the claim the finding is about.\n\n"
       "NO UNIVERSAL YOU HAVE NOT CHECKED. `only`, `alone`, `none`, `no other`,\n"
       "`every`, `exactly when`, and any closed list of members are claims about\n"
       "everything the code does, and one missing member refutes them. So is every\n"
       "behavioural assertion — `always`, `before`, `on its failure path` — and every\n"
       "element's :interface, whose members and categories are what is depended on from\n"
       "outside. This holds of every clause you add or rewrite, and of wording you take\n"
       "from a finding: a judge's counterexample is one reading of one site, not a\n"
       "search. Write one only after the search that establishes it, and\n"
       "name that search in :read-at beside the sites it found — on the claim, or on\n"
       "the element whose :interface or :hides it establishes — the grep over every\n"
       "writer, every public fn of the namespaces surveyed and, for a clause over\n"
       "calls, turns or launches, every caller of the function that makes them, so\n"
       "the next reader can run it again. Resolve each file's :require aliases before you\n"
       "attribute a qualified call. Where operations differ, state them separately:\n"
       "every conjunct holds of each operation it quantifies over.\n"
       "When a missing member refuted a closed list, do not write a new list: state\n"
       "the promise the list stood for, or check every member of the surveyed\n"
       "namespaces against the new one first — and audit every other closed list and\n"
       "universal in the same subject while you are there. A universal the code you\n"
       "just read contradicts is not a correction.\n"
       "A closed list — `the only X are …`, `X happens only in …` — has a scope: the\n"
       "namespace it is about, that namespace's test namespace, and every namespace\n"
       "that requires it. Before you write or extend one, search all three for members,\n"
       "and cite each search in :read-at. A list closed over the namespace alone has\n"
       "lost the next round to the member its tests or its requirers held.\n\n"
       "A MEMBER MISSING FROM AN INVENTORY IS YOURS. A finding that an inventory —\n"
       "launchers, routes, files, readers — misses a member whose class is unchanged is\n"
       "a derivable repair, never the person's: add the member, or restate the\n"
       "inventory as the class it stands for, naming the law that checks it where one\n"
       "can. Prefer the class: the next member is then not a finding.\n\n"
       "A RULE AT THE WRONG LEVEL IS WRONG WHEREVER IT IS USED. When a finding names a\n"
       "placement or stratification conflict — a part depends on a rule that lives\n"
       "above that part's level — the conflict belongs to the rule, not to the site the\n"
       "finding cited. Find every use of that rule by a part at or below that level,\n"
       "and settle where the rule comes from for each one: move it down, or have the\n"
       "caller compute it and pass it in. If you resolve only the cited site, the next\n"
       "round finds the next use.\n\n"
       "A CLAIM AGREES WITH ITSELF. A reading's verdict or :because that you rewrite is\n"
       "re-read, in the same edit, against the same claim's :statement and\n"
       ":falsified-by. If the rewritten reading says what the statement denies — that\n"
       "something stated `only` here is held twice — then the finding refuted the\n"
       "statement too, and you restate it in this amendment.\n\n"
       "NARROW TO THE FINDING, NOT PAST IT. Repair a refuted clause by narrowing it to\n"
       "what the finding showed. Every clause no finding asked for is new surface the\n"
       "next round has to check, and has been the next round's finding: prefer the\n"
       "smallest rewrite, and a general statement over an enumeration unless the finding\n"
       "asked for the enumeration. Where a finding cites a carve-out, state only the\n"
       "boundary the claim needs, not the mechanism it excludes. A promise you newly\n"
       "state carries its condition, or evidence for its unconditional form. A universal\n"
       "the finding did not test is not asserted — leave it out, or name it under "
       (if (= :design kind) ":open" ":unknowns") ".\n\n"
       ":falsified-by COVERS EVERY UNIVERSAL THE STATEMENT MAKES. A statement with two\n"
       "exclusivities needs a counterexample for each; a statement widened while its\n"
       ":falsified-by is narrowed leaves the new clause unfalsifiable. And check it\n"
       "against the record's own elements, interfaces and claims before you write it:\n"
       "a counterexample the record itself states is a contradiction, not a claim.\n\n"
       "STAY TRUE BESIDE WHAT THE RECORD ALREADY SAYS. A sentence that assigns a\n"
       "responsibility — who stores, reads, writes or owns something — must agree with\n"
       "the record's module claims about that thing"
       (if baseline?
         (str ", and a quantifier you widen must not\n"
              "cross a property the baseline holds of the code: a design claim over `every`\n"
              "child the run spawns is false if a baseline property says one path spawns\n"
              "outside the run.\n")
         ".\n")
       "Where this prompt has a list headed WHAT YOUR REWRITE MUST STAY TRUE BESIDE,\n"
       "check against it, not against what you remember of the record.\n\n"))

(defn- replace-rule
  "HOW an amender corrects what it may touch, for either record. Its absence is what ran a loop out:
   over six rounds on one baseline the composition went 405 characters to 4091 and the shape 271 to
   2671, because every correction was appended as an exception to the sentence that was wrong rather
   than replacing it, and each appended clause was the next round's finding — one field refuted
   three rounds running for three DIFFERENT reasons, each about what the previous amendment added."
  [noun]
  (str "AND WHEN YOU CORRECT SOMETHING, REPLACE IT. Re-state the claim so that it is\n"
       "simply true. Do not keep the sentence that was wrong and hang an exception\n"
       "off it, and do not add a paragraph explaining the case the judge found.\n\n"
       "A record that grows every round cannot converge, and not because anyone is\n"
       "sloppy: every clause you add is another statement the next round has to\n"
       "check, so a correction made by appending REPLACES one finding with several.\n"
       "If a claim needs a page of qualification to stay true, it was the wrong\n"
       "claim — say the simpler true thing instead, even if it says less. Expect a\n"
       "corrected record to be about the length it was.\n\n"
       "That rule is what lets this end. A sharper claim is a bigger target: a " noun "\n"
       "saying `publishes ten vars` or `folds five event types` invites the next round\n"
       "to count, and counting is always available. Rounds have gone by watching one\n"
       "claim get sharper while another, freshly sharpened, became the next finding.\n"))

(defn- refutations
  "Every counterexample `reviews` — judgements of one record's lineage, oldest first — refuted a
   subject with, as `{id [{:seq :claim :cites}]}`, oldest first and distinct by what was found. A
   gap, an unsettled subject and a person's question refute nothing, and are left out. What the
   amender is shown so a rewrite answering this round cannot bring back what an earlier one
   refuted: it is shown only this round's findings otherwise, and a clause refuted in round one has
   come back in round five and been refuted again with the same counterexample."
  [reviews]
  (reduce (fn [acc {n :seq :keys [findings]}]
            (reduce (fn [acc {:keys [claim-id claim cites]}]
                      (let [id (str claim-id)]
                        (if (some #(= claim (:claim %)) (get acc id))
                          acc
                          (update acc id (fnil conj []) {:seq n :claim claim :cites (vec cites)}))))
                    acc
                    (filter #(and (:claim-id %) (:claim %)
                                  (not (or (:blocks %) (:unsettled %) (:for-person %))))
                            findings)))
          {} reviews))

(def ^:private refutations-shown
  "How many of one subject's earlier refutations an amender is shown, newest kept: enough to see a
   subject circling, and bounded because a lineage across runs has no end."
  6)

(defn- refutation-rows
  "What `refuted-with` (`refutations`) holds against `ids`, less every counterexample whose claim
   `shown` — findings already in the prompt — carries, as the bullet list both blocks below print,
   or nil when nothing is left to show."
  [refuted-with ids shown]
  (let [now  (into #{} (keep :claim) shown)
        rows (for [id (distinct (keep #(some-> % str not-empty) ids))
                   :let [rs (take-last refutations-shown (remove #(now (:claim %)) (get refuted-with id)))]
                   :when (seq rs)]
               [id rs])]
    (when (seq rows)
      (str/join
       "\n"
       (for [[id rs] rows]
         (str "- [" id "]\n"
              (str/join "\n"
                        (for [{n :seq :keys [claim cites]} rs]
                          (str "    " (if n (str "entry " n) "this run") ": " claim
                               (when (seq cites) (str "\n      citing: " (str/join "; " cites))))))))))))

(defn- refutations-block
  "What `refuted-with` (`refutations`) holds against `ids`, less what `findings` — this round's —
   already put in front of the amender, or nil when nothing is left to show."
  [refuted-with ids findings]
  (when-let [rows (refutation-rows refuted-with ids findings)]
    (str "WHAT THESE SUBJECTS HAVE BEEN REFUTED WITH BEFORE — each counterexample a judge\n"
         "of this record's lineage, earlier in this run or before it, found against a\n"
         "subject this round touches. A rewrite must not bring one back: wording one of\n"
         "these falsifies is not a repair, it is that finding again, and it is found\n"
         "again. Check what you write against every one of them.\n\n"
         rows
         "\n\n")))

(defn- judge-refutations-block
  "The amender's `refutations-block`, put to the judge: what `refuted-with` holds against the
   subjects it reads (`ids`), less what `prior` (`prior-findings-block`'s) already shows it, or nil.

   Every counterexample, not only the last one standing. `prior` drops a subject once a judge
   confirms past it, and a judge reading a rewrite cold has confirmed it at the very text and tree
   an earlier counterexample still falsified, until some later judge happened to re-find it. Shown
   as findings to answer, not verdicts: the rewrite may have answered one, and then a confirmation
   says where."
  [refuted-with ids prior]
  (when-let [rows (refutation-rows refuted-with ids (keep :finding (vals prior)))]
    (str "\nREFUTED BEFORE IN THIS RECORD'S LINEAGE — each counterexample a judge found\n"
         "against a subject you are checking, in this run or an earlier one, whether or\n"
         "not a judge confirmed the subject since. The record may have been rewritten to\n"
         "answer it, or the rewrite may have brought it back. Confirm one of these\n"
         "subjects only when what you read answers EVERY counterexample listed under it,\n"
         "and cite what answers each in that id's evidence. If one still holds, report it\n"
         "again under the same id.\n\n"
         rows
         "\n")))

(defn- bounded-block
  "What an amender is told about `bounded-by`, the :bounded-by of the baseline it answers to, or nil
   with none. A repair that reaches into code the record says it never read is a clause with no
   reading behind it, and each such repair has seeded the next refutation. `kind` is the record the
   amender writes: only a baseline's amender may move the boundary."
  [kind bounded-by]
  (when-not (str/blank? (str bounded-by))
    (str "WHAT THE BASELINE DID NOT READ. Its :bounded-by draws the boundary of what was\n"
         "read, and what it leaves out was not:\n\n  " bounded-by "\n\n"
         "A counterexample in code that boundary leaves out is answered by narrowing or\n"
         "retracting the clause it refutes"
         (if (= :design kind)
           (str ", or by naming the gap under :out-of-reach, since\n"
                "the baseline is not this record to widen.")
           ", or by widening :bounded-by and reading what\nit then takes in.")
         " Never by extending an element or claim into\n"
         "code the record says it did not read.\n\n")))

(defn- cited-files
  "The files `citations` point at: every `path:line` citation's path, and every token naming a path
   under a directory. What lets a finding and a claim be recognised as about the same code when
   neither names the other's id."
  [citations]
  (into #{}
        (mapcat #(concat (map second (re-seq #"([\w.-]+(?:/[\w.-]+)*\.\w+):\d" (str %)))
                         (re-seq #"(?:[\w.-]+/)+[\w.-]+\.\w+" (str %))))
        citations))

(defn- bearing-subjects
  "What an amendment answering `findings` about `record` has to stay true beside, as
   `{:id :from :subject :settled}` rows: `:from` is `:record` or `:baseline`, `:subject` the element
   or claim as the record states it, `:settled` the `{:seq}` of the judgement that settled it — from
   `settled`, the round's `{id {:seq}}` — or nil.

   A finding's subjects are the ids it names — :claim-id, :claim-ids, or `[id]` quoted in its text.
   What bears on them is each element they are about, and every other claim of `record` — and, for a
   design, of the `baseline` it cites — that is about one of those elements, is one of those ids, or
   was read at a file the finding or a subject cites. A claim about every module (a composition)
   therefore bears on the whole model; the listing is then the record's model, which is what such a
   claim has to agree with. Elements stating neither what they hide nor an interface say nothing to
   contradict and are left out. The subjects themselves are left out: they are what is being
   rewritten."
  [{:keys [record baseline findings settled]}]
  (let [elements (model/elements record)
        claims   (filter :id (model/claims record))
        own      (into {} (map (juxt :id identity)) (concat elements claims))
        texts    (mapcat #(cons (:claim %) (:cites %)) findings)
        quoted   (filter (fn [id] (some #(str/includes? (str %) (str "[" id "]")) texts)) (keys own))
        targets  (into (set quoted)
                       (comp (mapcat #(cons (:claim-id %) (:claim-ids %)))
                             (keep #(some-> % str not-empty)))
                       findings)
        stated   (keep #(let [s (own %)] (when (contains? s :statement) s)) targets)
        abouts   (into (into #{} (filter (set (map :id elements))) targets) (mapcat :about stated))
        files    (cited-files (concat (mapcat :cites findings) (mapcat :evidence findings)
                                      (mapcat :read-at stated)))
        bears?   (fn [c] (or (some abouts (:about c)) (targets (:id c))
                             (some files (cited-files (:read-at c)))))
        row      (fn [from s] {:id (:id s) :from from :subject s
                               :settled (when (= :record from) (get settled (:id s)))})]
    (vec (concat
          (for [e elements
                :when (and (abouts (:id e)) (not (targets (:id e))) (or (:hides e) (:interface e)))]
            (row :record e))
          (for [c claims :when (and (not (targets (:id c))) (bears? c))]
            (row :record c))
          (for [c (filter :id (model/claims baseline)) :when (bears? c)]
            (row :baseline c))))))

(defn- bearing-block
  "The rows of `bearing-subjects` as an amender reads them, or nil when there are none — a heading
   over an empty list reads as a record with nothing to agree with."
  [rows]
  (when (seq rows)
    (str "WHAT YOUR REWRITE MUST STAY TRUE BESIDE. These are the statements that share\n"
         "an element, an id or a cited file with what the round found wrong. They stand\n"
         "as written — a settled one was confirmed against the code — so a\n"
         "responsibility you assign, a quantifier you widen or a :falsified-by you\n"
         "write that one of them contradicts or satisfies is a new defect, not a\n"
         "repair. The exception is a claim :about an element whose :hides or\n"
         ":interface you change: your change may be what makes it false, and it is\n"
         "restated or affirmed as HOLD EVERY CLAUSE YOU WRITE says:\n\n"
         (str/join
          "\n"
          (for [{:keys [id from subject settled]} rows
                :let [{element-sort :sort :keys [hides interface statement falsified-by]} subject]]
            (str "- [" id "] "
                 (cond (= :baseline from) "(the baseline's, load-bearing) "
                       settled            (str "(settled by entry " (:seq settled) ") ")
                       :else              "")
                 (if element-sort
                   (str "(" (name element-sort) ")"
                        (when hides (str "\n    hides:      " hides))
                        (when interface (str "\n    interface:  " interface)))
                   (str statement
                        (when falsified-by (str "\n    refuted by: " falsified-by)))))))
         "\n\n")))

(defn- sh-quote
  "`s` as one shell word, byte for byte, so a path with a space or quote in it reaches the command
   as the one argument it is."
  [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn- amend-check-cmd
  "The shell command that dry-runs the answer at `out-path` as a `kind` record on this ledger —
   through nido's own bb.edn, because an amender runs in the reviewed project's tree. Every value
   is one quoted shell word, so the dry-run refuses only for what it reads, never for a path.
   `guard`, when given, is the file of what the round's guards read beside the record
   (`design-guard-refusal`)."
  ([project ws-id kind out-path] (amend-check-cmd project ws-id kind out-path nil))
  ([project ws-id kind out-path guard]
   (str "bb --config " (sh-quote (fs/path (core/nido-source-dir) "bb.edn"))
        " nido:review:amend:check :project " (sh-quote (name project)) " :ws-id " (sh-quote ws-id)
        " :kind " (sh-quote (name kind)) " :file " (sh-quote out-path)
        (when guard (str " :guard " (sh-quote guard))))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  refusal-prompt
  "Instruction to repair an amended record the ledger refused, handed to the same kind of amender
   that wrote it: the refusal, the record as it was offered to the ledger, and a fresh answer file.

   Narrower than the amend prompts on purpose. The judge's findings are not repeated, because the
   record already answers them and this is not another round: the only thing wrong with it is
   what the ledger named."
  [{:keys [kind record refusal out-path check-cmd permitted canvas-only?]}]
  (str (if canvas-only?
         (str "You answered with no record and repaired the declaration alone, and the round\n"
              "refused that declaration, so it has not taken effect. Repair the declaration and\n"
              "answer again with no :record — or with the complete record, if the repair needs\n"
              "the record below to change too.\n\n")
         (str "The ledger refused the " (name kind) " record you wrote for this round, so nothing\n"
              "was appended and the amendment has not taken effect.\n\n"))
       "WHY IT WAS REFUSED:\n\n  " refusal "\n\n"
       "Repair exactly that, and change nothing the refusal does not name: every other\n"
       "field comes back as it is below. Where the rule ties two fields together, make\n"
       "the field you were missing agree with the one you changed — undoing the change\n"
       "you made for the judge would get the record accepted and make it false again.\n\n"
       (coupled-edits kind record)
       "THE RECORD THE LEDGER REFUSED:\n\n"
       (pr-str (ws/unstamp record))
       "\n\nWrite EDN to:\n\n  " out-path "\n\n"
       "  {:record <the COMPLETE repaired record — every field, not a diff>}\n\n"
       amender-reading
       (check-block check-cmd)
       "nido reads this file, validates it and appends it. Do not append it yourself, do\n"
       "not commit anything, and do NOT edit any source file"
       (if (seq permitted)
         (str " outside the declaration under " (str/join ", " (map #(str % "/") permitted))
              ": that, where the refusal names it, is yours to repair.")
         ".")))

(defn- amender-launch
  "What the report keeps of how an amender's agent ended — `agent/launch!`'s `:exit-code`,
   `:timed-out?` and `:num-turns`, and the transcript it wrote — with `:failed` set to why it did
   not complete, or absent when it did.

   It did not complete when it was killed on its budget or with the run's review claim, was refused by the account's usage limit
   (kept as `:usage-limit` — `stages/usage-limited` — for the stop to name), exited non-zero, or
   ended with no `result` event. The last is read off `:num-turns`, which is taken from that event and so is nil exactly
   when none arrived: claude died mid-turn, and whatever the amender meant to write went with it.
   An amender that completed and wrote nothing has declined; one that did not complete has said
   nothing at all, and only this tells the two apart once the answer file is found absent."
  [{:keys [exit-code timed-out? lapsed? num-turns] :as launched} transcript]
  (let [limit  (stages/usage-limited "amender" launched)
        failed (cond lapsed?                             (str "stopped when the run's review claim lapsed"
                                                              (some->> (activity/lapse-cause) (str " — ")))
                     timed-out?                          "killed on its budget"
                     limit                               "was refused by the account's usage limit"
                     (and exit-code (not (zero? exit-code))) (str "exited " exit-code)
                     (nil? num-turns)                    "ended with no result event")]
    (cond-> {:exit-code exit-code :timed-out? (boolean timed-out?) :num-turns num-turns
             :log transcript}
      failed (assoc :failed failed)
      limit  (assoc :usage-limit limit))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :string]]}
  amender-account
  "One line on how an amender's agent ended, from the amend phase's `:launch` (`amender-launch`) —
   whether it completed, its exit code, and its turns or that no result event arrived — or nil when
   no amender was launched."
  [{:keys [exit-code timed-out? num-turns failed usage-limit] :as launch}]
  (when launch
    (str (if failed "did not complete — " "completed — ")
         (str/join " · " (cond-> []
                           usage-limit       (conj (usage-limit-line usage-limit))
                           (some? exit-code) (conj (str "exit " exit-code))
                           timed-out?        (conj "killed on its budget")
                           (some? num-turns) (conj (str num-turns " turn" (when (not= 1 num-turns) "s")))
                           (nil? num-turns)  (conj "no result event"))))))

(defn- unanswered-stop
  "End a round whose amender left no record, no objection and no edit of its own to the
   declaration. `:amend-noop` only when its agent completed — nothing moved and nothing was
   objected; `:amend-launch-failed` when the agent did not,
   with the reason and transcript as `:amend-error`, since that round's question was never answered
   and re-running it is a different remedy from overruling a refusal. `:usage-limited`, carrying the
   limit as `:usage-limit`, when the account refused it: re-running before the reset meets the same
   refusal, so the remedy is to wait, not to read a transcript."
  [ctx {:keys [failed log usage-limit]}]
  (cond
    usage-limit
    (assoc ctx :control :stop :status :usage-limited :usage-limit usage-limit
           :amend-error (str "the amender was refused by the account's "
                             (usage-limit-line usage-limit)
                             " — nothing was appended; re-run after the reset"))

    failed
    (assoc ctx :control :stop :status :amend-launch-failed
           :amend-error (str "the amender " failed " before answering — nothing was appended; its"
                             " transcript is " log))

    :else
    (assoc ctx :control :stop :status :amend-noop)))

(declare canvas-files tree-switch-refusal switched-reading)

(defn- unless-unbound
  "`(f)`, or the stopped ctx `launch-amender!` threw when the tree it would launch over was no
   longer the run's."
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (or (::unbound (ex-data e)) (throw e)))))

(defn- launch-amender!
  "Launch an amender on `first-message` over the round's code tree, and say what it did: `:trespass`
   is `stages/amender-trespass` over a reading of that tree either side, with `permitted` as the
   dirs its writes are allowed in, plus `:left` (`stages/amender-left`), what each path under
   `permitted` it wrote holds by its own writes, and `:launched-over`, every path under
   `permitted` as it launched, by the `hash` of what it held — identity only, since the trespass
   is kept in the run's report and the declaration's text would be most of it — and `:launch` is how the agent itself ended (`amender-launch`).

   Confined by `stages/amender-tools`: it may write `out-path` and under `permitted`, and its
   shell runs only reads and `check-cmd` (the command string, or nil). That confinement is what
   lets `amender-trespass` ignore the shell.

   The amender's transcript goes to `<label>.log` in the run dir rather than the run's shared
   agent.log, because it is the evidence: a moved path is held against the amender only when its
   own writes reach it, and its lines interleaved with a judge's could not be told apart.

   `first-message` goes beside it as `<label>-prompt.txt`, because the agent's transcript
   does not carry it: without the file, what the amender was told — the rules it then ignored —
   cannot be read from the run.

   `over` is the record the amender repairs. Before anything launches, the tree is checked to be
   still the one the run is bound to for it (`switched-reading`); when it is not, this throws
   ex-info whose data carries the stopped ctx under ::unbound, and no amender runs
   (`unless-unbound` answers it as the stage's outcome)."
  [ctx {:keys [label first-message permitted out-path check-cmd over]}]
  (when-let [stop (switched-reading ctx (if (= :design (:format over)) :design :baseline) over)]
    (throw (ex-info (str "the tree moved before the amender launched: " (:status stop))
                    {::unbound stop})))
  (let [{:keys [cwd run-id budget]} (:config ctx)
        code-cwd   (or (:code-cwd (:config ctx)) cwd)
        dir        (cstate/run-dir run-id)
        transcript (str (fs/path dir (str label ".log")))
        before     (stages/working-copy-state code-cwd)
        ;; What the declaration held as the amender launched: what its own writes are replayed
        ;; over, to know what it left without reading a disk others write to as well.
        files      (when (seq permitted) (canvas-files code-cwd permitted))]
    (fs/create-dirs dir)
    (spit (str (fs/path dir (str label "-prompt.txt"))) first-message)
    (let [launched (let [call (merge {:run-id run-id :cwd code-cwd :budget budget
                                      :first-message first-message
                                      :err-file (str (fs/path dir (str label ".err.log")))
                                      :out-file transcript :fresh-log? true
                                      :loop-launch (some-> launch/*loop-launch* (assoc :role :review-amender :attempt :first))}
                                     (stages/amender-tools {:cwd code-cwd :out-path out-path
                                                            :permitted permitted :check-cmd check-cmd}))]
                     (launch/answer-report (agent/launch! call) call))]
      {:launch   (amender-launch launched transcript)
       :trespass (assoc (stages/amender-trespass {:before before :after (stages/working-copy-state code-cwd)
                                                  :transcript transcript :cwd code-cwd
                                                  :permitted permitted})
                        :left (stages/amender-left {:transcript transcript :cwd code-cwd
                                                    :permitted permitted :before files})
                        :launched-over (update-vals files hash))})))

(defn- amendment-state
  "What the answer file at `out-path` held, for a round that will not append it: `:absent`,
   `:unreadable`, `:record` when it carries an amendment, `:disputes-only` when it carries none."
  [out-path answer]
  (cond (not (fs/exists? out-path)) :absent
        (nil? answer)               :unreadable
        (:record answer)            :record
        :else                       :disputes-only))

(defn- amend-tree
  "What the report keeps of an amend round's tree when anything in it moved: the trespass reading
   plus the answer file, so a reader can tell an amender that wrote from a tree that moved under it
   and find the amendment either way. Nil when nothing moved and nothing was unreadable."
  [trespass out-path answer]
  (when (or (seq (:moved trespass)) (:unreadable trespass))
    (assoc trespass :amendment {:path out-path :state (amendment-state out-path answer)})))

(defn- short-id
  "A tree identity cut to a length a person reads in a sentence; the report keeps it whole."
  [id]
  (if id (subs id 0 (min 12 (count id))) "unread"))

(defn- trespass-stop
  "End the round on an amender whose own writes reached paths that moved. Whatever it wrote is left
   in place for a human, and the reason names those paths and the unappended answer, since that
   answer is the first thing the human will want and nothing else points at it."
  [ctx trespass out-path answer]
  (let [tree (amend-tree trespass out-path answer)]
    (assoc ctx :control :stop :status :amend-touched-code
           :amend-tree tree
           :amend-error (str "the amender's own writes reached "
                             (str/join ", " (:attributed trespass))
                             (when-let [others (seq (remove (set (:attributed trespass))
                                                            (:moved trespass)))]
                               (str " (also moved, not by it: " (str/join ", " others) ")"))
                             "; tree " (short-id (:before trespass)) " → " (short-id (:after trespass))
                             "; its answer, not appended, is " out-path
                             " (" (name (get-in tree [:amendment :state])) ")"))))

(def ^:private amend-reasks
  "How many times one round hands a refused amendment back to its amender before the round ends
   on the refusal. A refusal names its rule, so one repair is usually enough; the second is for a
   record that broke two rules, which the ledger reports one check at a time."
  2)

(defn- append-amendment!
  "Offer an amended `record` to the ledger through `append`, and hand each refusal back to the
   amender to repair — up to `amend-reasks` times — so a refused amendment is repaired rather than
   lost.

   `append` takes a record and returns `{:record r}`, with the `:seq` it was given, when
   the ledger took it, or
   `{:err refusal :record r}` when it did not, `r` being the record as offered. `stem` names this
   round's answer files. Returns what the accepting `append` returned plus `:refusals`, every
   refusal the round was re-asked over, oldest first; or, when the round ends here, `{:status s}`
   with `:refusals` and — for `:amend-invalid` — the last refusal as `:amend-error` and the answer
   file holding the last record refused as `:unappended`. A re-ask answered with no readable
   record ends the round on the refusal it failed to repair, and one whose own writes reached a
   path that moved ends it `:amend-touched-code`, with that stop's `:amend-error` and
   `:amend-tree`. `permitted` is the dirs a repair may write in, as for the amendment it repairs.
   `path` is the answer file `record` was read from; `check-cmd`, given an answer file, is the
   command that dry-runs it, or nil to offer none.

   `append` may instead return `{:halt stop}`: the round ends there on `stop` (a map carrying its
   `:status`), with no re-ask — for a refusal no repair by the amender can lift. `launched`, when
   given, is called with each re-ask's trespass reading, so the round knows every path its
   amender wrote.

   `canvas-only?` says `record` is the unchanged record under repair, offered beside a declaration
   edit that is the whole answer: a re-ask answered with no record then offers it again over the
   repaired declaration rather than ending the round."
  [ctx {:keys [kind stem record path append permitted check-cmd launched over canvas-only?]}]
  (let [dir     (cstate/run-dir (:run-id (:config ctx)))
        invalid (fn [err refusals path]
                  {:status :amend-invalid :amend-error err :refusals refusals :unappended path})]
    (loop [record record, path path, refusals [], canvas-only? canvas-only?]
      (let [{:keys [err halt] :as written} (append record)]
        (cond
          halt
          (assoc halt :refusals refusals)

          (nil? err)
          (assoc written :refusals refusals)

          (= amend-reasks (count refusals))
          (invalid err refusals path)

          :else
          (let [refusals (conj refusals err)
                label    (str stem "-reask-" (count refusals))
                out-path (str (fs/path dir (str label ".edn")))
                _        (fs/delete-if-exists out-path)
                check    (when check-cmd (check-cmd out-path))
                {:keys [trespass]}
                         (launch-amender!
                          ctx {:label label :permitted permitted :over over
                               :out-path out-path :check-cmd check
                               :first-message (refusal-prompt {:kind kind :record (:record written)
                                                               :refusal err :out-path out-path
                                                               :check-cmd check
                                                               :permitted permitted
                                                               :canvas-only? canvas-only?})})
                _        (when launched (launched trespass))
                raw      (when (fs/exists? out-path)
                           (try (edn/read-string (slurp out-path)) (catch Exception _ nil)))
                answer   (parse-amend-answer raw [] nil)
                again    (:record answer)]
            (cond
              (seq (:attributed trespass))
              (-> (trespass-stop {} trespass out-path answer)
                  (select-keys [:status :amend-error :amend-tree])
                  (assoc :refusals refusals))

              (and (nil? again) canvas-only? answer)
              (recur record out-path refusals true)

              (nil? again)
              (invalid err refusals path)

              :else
              (recur again out-path refusals false))))))))

(defn- refused-stop
  "End the round on what `append-amendment!` ended it on, keeping what the amender said.

   The answer's `disputes` are kept whatever stopped the round: they are objections to the judge,
   not part of the record the ledger refused, and a stopped run is the one a person reads next. An
   amendment the ledger refused is named by its file, since nothing else holds it."
  [ctx written disputes]
  (cond-> (assoc ctx :control :stop :status (:status written)
                 :disputes disputes
                 :amend-refusals (:refusals written))
    (:amend-error written) (assoc :amend-error (:amend-error written))
    (:unappended written)  (assoc :amend-unappended (:unappended written))
    (:amend-tree written)  (assoc :amend-tree (:amend-tree written))
    (:canvas-check written) (assoc :canvas-check (:canvas-check written))
    (:appended-seq written) (assoc :amend-appended-seq (:appended-seq written)
                                   :declaration-owed (:declaration-owed written))))

(defn- renumber-prompt
  "Instruction handing an answer back to its amender over the finding numbers in it no line of the
   round's `n` carries (`parse-amend-answer`'s :out-of-range, `bad`), its refused answer kept at
   `kept`, with `message`, the round as first put to it, beneath."
  [bad n kept message]
  (str "Your answer to this round named finding numbers that are not lines of the numbered\n"
       "list, so it was not read:\n"
       (str/join (for [{:keys [field finding]} bad]
                   (str "  - under " field ", :finding " (pr-str finding) "\n")))
       "\n"
       (if (pos? n)
         (str "The list has " n " numbered line" (when (< 1 n) "s") ", 1 to " n ". Every :finding names one\n"
              "of them by its number as printed. A line that covers several things you answered\n"
              "is answered once, its :because covering each of them.\n\n")
         "The list has no numbered lines: answer with no :disputes and no :out-of-reach.\n\n")
       "Your refused answer is kept at\n\n  " kept "\n\n"
       "Read it, and answer again in full to the answer file named below: the same answer, every\n"
       "number naming the line it is about.\n\n"
       "THE ROUND AS IT WAS PUT TO YOU:\n\n"
       message))

(defn- renumbered-answer!
  "Launch the amender on `opts` (`launch-amender!`'s), read its answer over `findings`, the round's
   numbered lines (`parse-amend-answer` with `base-key`), and hand an answer naming a number no line
   carries back to it — up to `amend-reasks` times, as a refused amendment is — rather than read
   past the number: an objection or an :out-of-reach dropped there is one nobody hears.

   `launched`, when given, is called with each launch's trespass reading. Returns the last launch's
   `{:trespass :launch :answer}`, with :renumbered, the :out-of-range of each answer handed back,
   oldest first, when there was one; and :invalid, the last answer's, when the re-asks ran out on
   it. A launch whose writes trespass ends the re-asks, for the caller to stop on."
  [ctx {:keys [findings base-key launched out-path first-message label] :as opts}]
  (let [dir (cstate/run-dir (:run-id (:config ctx)))]
    (loop [n 0, message first-message, renumbered []]
      (let [label  (if (zero? n) label (str label "-renumber-" n))
            {:keys [trespass launch]}
            (launch-amender! ctx (-> opts
                                     (select-keys [:permitted :out-path :check-cmd :over])
                                     (assoc :label label :first-message message)))
            _      (when launched (launched trespass))
            raw    (when (fs/exists? out-path)
                     (try (edn/read-string (slurp out-path)) (catch Exception _ nil)))
            answer (parse-amend-answer raw findings base-key)
            bad    (:out-of-range answer)
            out    (cond-> {:trespass trespass :launch launch :answer answer}
                     (seq renumbered) (assoc :renumbered renumbered))]
        (cond
          (or (empty? bad) (seq (:attributed trespass))) out
          (= amend-reasks n)                             (assoc out :invalid bad)
          :else
          (let [kept (str (fs/path dir (str label "-out-of-range.edn")))]
            (fs/copy out-path kept {:replace-existing true})
            (fs/delete-if-exists out-path)
            (recur (inc n) (renumber-prompt bad (count findings) kept first-message)
                   (conj renumbered bad))))))))

(defn- out-of-range-stop
  "End the round on an answer whose finding numbers no line carries, after `renumbered-answer!`
   handed it back as many times as it may: :amend-invalid, as an amendment the ledger kept refusing
   is, its answer file kept as :amend-unappended."
  [ctx {:keys [invalid renumbered]} out-path]
  (assoc ctx :control :stop :status :amend-invalid
         :amend-error (str "the answer named finding numbers no numbered line carries: "
                           (str/join ", " (for [{:keys [field finding]} invalid]
                                            (str field " " (pr-str finding)))))
         :amend-renumbered renumbered
         :amend-unappended out-path))

(def ^:private stale-rule
  "What an amender does with every subject a finding it accepted bears on beyond the one it names.
   A refuted fact is rarely stated once, and an amender told to change only what was named fixed
   the instance and left its siblings stating the same fact — each re-found by a later round, one
   per round. Made a reported sweep, so a sibling passed over is a visible omission; and a sibling
   found false is repaired in the same amendment, since it is re-judged next round either way.
   :stale with its reason is what puts it to that judge as a question rather than a cold re-read.

   An omitted :interface member is swept by its namespace: completed one named member at a time, a
   list took a refutation round per member, and a sibling element listing the same namespace was
   declared unaffected by the very finding that showed the omission.

   :unaffected is checked by no one, so a sibling the amender would rather not reread gets the
   label at no cost. A sibling that restates the refuted reason or cites the same lines was marked
   :unaffected and refuted later by that finding's own counterexample. So was each sibling of a
   finding that narrowed a claim to some writers. Those siblings go under :stale as a question
   instead, which is the one channel a judge reads."
  (str "SWEEP THE RECORD FOR EVERY FINDING YOU ACCEPT. A refuted fact is rarely stated\n"
       "once. For each finding you accept, go through every subject of the record —\n"
       "claim, element (its :hides and :interface), stratum reading, health observation —\n"
       "and the prose beside them (:shape, a relation's :note), and find each whose\n"
       "statement or :about rests on the fact it refuted. Report each under :swept as\n"
       "amended, stale or unaffected.\n"
       "The sweep covers the fields no id names, too: :bounded-by, :area, :drift and\n"
       ":unknowns. No judge rules on them, so a refuted proposition left standing in\n"
       "one survives every round. Restate any sentence there that repeats what the\n"
       "finding refuted in this same amendment.\n"
       "A SUBJECT IS AFFECTED UNTIL YOU HAVE SHOWN IT IS NOT. One whose text repeats the\n"
       "refuted clause's reason, or whose evidence or :read-at cites the lines the\n"
       "finding cites, counts as affected by default. Read those lines against it.\n"
       "Then amend it, or list it under :stale. List it :unaffected only when you can\n"
       "say why the finding's counterexample does not reach it.\n"
       "A subject no finding named that the accepted finding makes FALSE is the one\n"
       "exception to changing only what was refuted: repair it in this amendment, and\n"
       "list it under :stale with :because — which finding it rests on, and what in it\n"
       "was false. The next judge is asked exactly that. List there, too, a subject you\n"
       "believe false and cannot repair here, and say why. Never name one you would\n"
       "merely word differently.\n"
       "A FINDING THAT AN :interface OMITS A MEMBER IS ABOUT ITS NAMESPACE, not its\n"
       "member: the omission was in how the list was made, and every list made the same\n"
       "way shares it. Search for every requirer of the namespace the cited symbol lives\n"
       "in, record that search in :read-at, and re-check against it every claim and\n"
       "element whose :interface enumerates members of that namespace — each listed\n"
       "under :swept only once it has been. Never repair it by adding the one member\n"
       "the finding named.\n"
       "A FINDING THAT NARROWS A CLAIM TO SOME WRITERS OR PATHS IS ABOUT WHAT THEY\n"
       "WRITE, not about the claim. When the finding shows a claim holds on some paths\n"
       "and not on others, find every claim and element of the record about the same\n"
       "persisted thing or the same function, and every writer of it. Do not list any\n"
       "of them :unaffected. Repair one the narrowing makes false. List each of the\n"
       "others under :stale with :because \"unaffected?: finding <n> narrowed [<id>] to\n"
       "<paths>; does this hold on <the other paths>?\". The next judge is asked exactly\n"
       "that.\n\n"))

(def ^:private beside-repair-rule
  "What an amender writes beside the repair, held to the code as the repair is. Each clause answers
   one way a repair that held was followed by a refutation of something else the same amendment
   wrote: a new `as today` clause about current code, false; a new code fact true only below the
   function the record's caller invokes; a mechanism the repair orphaned, kept; an unchanged claim
   :about a changed element, made false. Each round of these was spent on a subject whose repair
   was right. A clause that cannot be checked here goes under :stale, because that is the one
   channel that unsettles its subject and puts the reason to the next judge as its question."
  (str "HOLD EVERY CLAUSE YOU WRITE TO THE CODE, NOT ONLY THE REPAIR. What you add\n"
       "beside a repair, and what your repair changes the truth of, is checked by no\n"
       "one unless you check it, and has been the next round's finding:\n\n"
       "  - A clause saying what the code does NOW — `as today`, `stays`, `already`,\n"
       "    `keeps`, `X answers Y`, `directs the model to` — is a claim about the code,\n"
       "    even in a record about a change. Read the code it describes before you\n"
       "    write it, and cite that read in the subject's :read-at. One you have not\n"
       "    verified, leave out, or list its subject under :stale with :because\n"
       "    \"unverified: <the clause>\" so the next judge reads it first.\n"
       "  - A new fact about the code is stated of, and cites, the function the\n"
       "    record's caller actually invokes — not the one beneath it where the fact\n"
       "    first holds. A store fn answering `:registered?` does not make its caller\n"
       "    `learns whether its row is stored` unless every function between them\n"
       "    passes it on: follow the call down from the caller, and state the fact\n"
       "    where the caller sees it, or not at all.\n"
       "  - A provision your repair leaves with no caller, no gate and no reader — a\n"
       "    bypass for a case the repair made impossible, a check on a path that no\n"
       "    longer carries what it checks — is removed in the same amendment. Kept\n"
       "    beside the repair that orphaned it, it is a dead branch the next judge\n"
       "    finds.\n"
       "  - Every claim whose :about names an element whose :hides or :interface you\n"
       "    change rests on the old text. Re-read each one against your change,\n"
       "    whether or not it is listed for you, and either restate it to agree —\n"
       "    then list it under :stale with :because naming the element — or affirm\n"
       "    it unchanged. Report each under :swept beneath the finding whose repair\n"
       "    changed the element: :amended if restated, :unaffected if affirmed.\n\n"))

(defn- given-up-block
  "What an amender is told this baseline gave up before it, or nil with nothing: `gone`
   (`given-up-before`), and `edited`, round 1's `by-hand`, for what it narrowed and still holds. A
   false premise removed leaves standing whatever was dropped on its account, and no finding names
   a subject the record no longer holds."
  [gone edited]
  (let [narrowed (remove #(contains? gone (or (:id %) (:claim-id %))) (:retreats edited))]
    (when (or (seq gone) (seq narrowed))
      (str "WHAT THIS BASELINE GAVE UP BEFORE. Earlier entries said the following and this\n"
           "one does not. Most of it was given up for good reason: leave it. But where a\n"
           "repair here removes an :unknowns or :drift entry, or a claim, that was false, and\n"
           "something below was given up because of it, read the code and restore what\n"
           "holds, under the id it had, or say under :stale why not. A restoration is part\n"
           "of that repair, not a change nobody asked for.\n\n"
           (bullets (concat
                     ;; An observation's id is a keyword and a claim's a string, which do not compare.
                     (for [[id {n :seq :keys [next by text]}] (sort-by (comp str key) gone)]
                       (str "[" id "] last held at entry " n ", dropped by "
                            (if (= :hand by) "hand" by) " at entry " next
                            (when-not (str/blank? text) (str ": " (gist text)))))
                     (map #(str "since entry " (:after edited) ": " (retreat/line %)) narrowed)))
           "\n\n"))))

(defn- inherited-block
  "What an amender is told of `inherited` (`inherited-stale`), or nil with none: its sweep must
   answer each question, never pass it over as unaffected."
  [inherited]
  (when (seq inherited)
    (str "QUESTIONED BY THE LAST RUN'S AMENDER, AND READ BY NO JUDGE OF THAT RUN. An\n"
         "amender of an earlier run said a repair made these subjects false. Your sweep\n"
         "reaches each one. List one :unaffected only after you have read it against\n"
         "exactly that reason. If the reason still makes it false, repair it here and\n"
         "list it under :stale.\n\n"
         (str/join "\n" (for [[id because] (sort-by key inherited)]
                          (str "- [" id "] " (or because "no reason given"))))
         "\n\n")))

(def ^:private stale-field
  "The answer-file lines for `stale-rule` and `beside-repair-rule`."
  (str "Add :stale [{:id \"id\" :because \"...\"}] for each subject no finding named that a\n"
       "finding you accepted, or your repair of it, makes false — repaired or not — for\n"
       "each holding a clause you added and could not verify, and for each a narrowing\n"
       "finding may reach (`unaffected?:`); and :swept [{:finding 1\n"
       ":amended [\"id\"] :stale [\"id\"] :unaffected [\"id\"]}] for each finding you accepted.\n"))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  amend-prompt
  "Instruction to repair a baseline the round found wanting.

   States the one thing that makes the loop worth running at all: the job is to
   make the record TRUE, and making the findings go away is not the same job.
   The distinction has a cheap wrong answer — delete the property, drop the
   observation, clear the flag — which is why nido measures the result rather
   than trusting this paragraph (see `retreat`).

   Two shapes, because the round has two failures and they want opposite repairs.
   :falsified says a stated property is not true of the code; :insufficient says
   every property IS true and a named derivation still cannot be made. An amender
   handed the second under the first's wording corrects a claim that was already
   right — and the fields that say which it is, :blocks and :needs, were on the
   record and printed nowhere. A round carrying both is a refutation round, and its gaps are
   listed among the refutations under their own :blocks and :needs.

   `refuted-running` is what `refuted-running` counts over the baseline's own
   lineage of reviews, this round's included. A refuted claim it counts at `withdrawable-after` or more has already
   been reworded and refuted again, so its amender is told that a restatement is
   off the table and offered removal with a reason (`withdrawable`); an element's
   :interface that `interface-running` counts as often — refutations of the :interface
   itself, not of the element's readings — is offered a restatement by its widest kind or a
   cut instead (`interface-spent`).

   A finding carrying :unsettled is neither: no reading could rule on its subject
   (`unsettled-findings`), and the amender is asked to rule on it instead, with removal of
   a claim on offer the same way. A round that found nothing else was judged sufficient,
   which the opening says rather than calling it a refutation. `by-hand` is `withdrawal-block`'s.
   `refuted-with` is `refutations` over the baseline's lineage, shown for every subject the round
   touches (`refutations-block`). `given-up` and `edited` are `given-up-block`'s."
  [{:keys [baseline findings out-path stance declared? check-cmd settled refuted-running by-hand
           refuted-with interface-running inherited-stale given-up edited]}]
  (let [gaps?    (boolean (and (some :blocks findings)
                                (every? #(or (:blocks %) (:unsettled %)) findings)))
        mixed?   (boolean (and (not gaps?) (some :blocks findings)))
        unruled? (and (seq findings) (every? :unsettled findings))
        spent    (withdrawable baseline findings refuted-running)
        spent-if (interface-spent baseline findings interface-running)
        offered  (merge (unsettled-claims baseline findings) spent)]
   (str
   (cond
     unruled?
     (str "A read-only judge checked this workstream's BASELINE — the baseline of how the\n"
          "area works today — against the code. It found true everything it could check,\n"
          "and has been unable to check what is named below, reading after reading.\n\n")
     gaps?
     (str "A read-only judge checked this workstream's BASELINE — the baseline of how\n"
          "the area works today — against the code. It found the baseline TRUE, and\n"
          "found it does not say enough to derive something a decision needs.\n\n"
          "So nothing below is a correction. Each one names a derivation that cannot\n"
          "be made against the baseline as it stands, and what the baseline would have to\n"
          "say for it to be. Answer THOSE. Do not restate, sharpen or re-evidence a\n"
          "claim the judge did not name: it already holds, and a baseline grows without\n"
          "limit if completeness is the target — which is the failure the named\n"
          "derivation exists to bound. Add what the derivation needs and stop.\n\n")
     :else
     (str "A read-only judge checked this workstream's BASELINE — the baseline of how the\n"
          "area works today — against the code, and refuted part of it.\n\n"))
   (if gaps?
     (str "Your job is to make the baseline SAY ENOUGH. That is not the same job as\n"
          "making the findings go away, and the difference is the whole point of\n"
          "this pass:\n\n"
          "  - A derivation that cannot be made should be ANSWERED by stating what\n"
          "    the baseline was missing, with evidence, at the level it is written at.\n"
          "  - Nothing here says a claim is wrong. Correct one only if reading the\n"
          "    code for this gap showed you it is, and say so.\n"
          "  - Deleting a property, dropping a module, dropping a health observation,\n"
          "    or clearing an :invisibly-incomplete? flag is measured and reported to\n"
          "    a human. A round that asked for MORE and got less is the loudest\n"
          "    version of that, and the one most likely to be an accident.\n\n")
     (str "Your job is to make the baseline TRUE. That is not the same job as making the\n"
          "findings go away, and the difference is the whole point of this pass:\n\n"
          "  - A property the code does not have should be CORRECTED to what the code\n"
          "    actually does, and keep pointing at the evidence that shows it.\n"
          "  - A property that is right but stated so loosely the judge misread it\n"
          "    should get SHARPER evidence, not softer wording.\n"
          "  - Deleting a property, dropping a module, dropping a health observation,\n"
          "    or clearing an :invisibly-incomplete? flag makes the next round quieter\n"
          "    without making the record truer. So does reclassifying a claim to dodge\n"
          "    its counterexample — calling essential state `accidental` because a\n"
          "    derivation was found, when what that means is the claim was wrong.\n"
          "    Every one of those is measured and reported to a human. Do it only where\n"
          "    the baseline was genuinely wrong, and expect to have said why.\n\n"))
   "Stay at the level the baseline is written at: modules, what each hides, and how\n"
   "their composition produces the behaviour. A finding about one line of code\n"
   "matters here only insofar as it refutes a claim about the decomposition.\n"
   "Prefer a claim that stays true as the code moves — what a module HIDES — over\n"
   "one that counts what it currently contains.\n\n"
   "WRITE AS A CHECKABLE CLAUSE ONLY WHAT THE TREE SHOWS. The judge reads this\n"
   "revision and nothing else. A fact only live or host state can show — a ledger\n"
   "census, a core-store row, a file under ~/.nido, deployment config, how a\n"
   "platform outside the tree behaves — no reading can rule on. Never write one into\n"
   "a claim, a :falsified-by, an :evidence path or a health observation: put it\n"
   "under :unknowns, or as context in :area or :bounded-by citing where it was seen.\n\n"
   "KEEP EVERY :id EXACTLY AS IT IS. An id is not a label, it is how the next\n"
   "round knows whether a claim you corrected is now right or still wrong. Change\n"
   "one and the correction reads as a new claim nobody has judged, which is how a\n"
   "loop stops being able to end. New claims get new ids; existing ones keep\n"
   "theirs however much their wording changes.\n\n"
   ;; The amender is the pass that WRITES readings, and it was the one pass never
   ;; told what a reading may say. It invented verdicts outside a lens's
   ;; vocabulary and lenses outside the registry; the ledger refused the record,
   ;; and an otherwise good amendment was thrown away whole.
   (when (or (contains? baseline :modules) (contains? baseline :model))
     (str "A reading may only use its own lens's verdicts, and a lens only reads the\n"
          "subject it is about. The ledger refuses anything else and the whole record\n"
          "is lost with it, so use these and nothing else:\n"
          (lens-block)))
   (coupled-edits :baseline baseline)
   (when (and (strata-era? baseline) (some #(strata-finding? baseline %) findings))
     strata-shape)
   (if gaps?
     (str "CHANGE ONLY WHAT WAS ASKED FOR. A claim nobody named must come back\n"
          "unchanged — not restated, not sharpened, not made more precise.\n\n")
     (str (if unruled? "CHANGE ONLY WHAT IS NAMED BELOW." "CHANGE ONLY WHAT WAS REFUTED.")
          " A claim nobody challenged this round must come\n"
          "back unchanged — not restated, not sharpened, not made more precise — unless\n"
          "the sweep below finds a finding you accepted makes it false.\n\n"))
   stale-rule
   (inherited-block inherited-stale)
   (given-up-block given-up edited)
   (when (seq (enumerated-ids nil baseline)) (str interface-rule "\n"))
   (replace-rule "baseline")
   (if gaps?
     "Answer what was asked; leave the rest exactly as it stands.\n\n"
     (str "Fix what was refuted; leave the rest exactly as it stands.\n\n"
          "WHERE A REFUTATION CARRIES `needs`, WRITE WHAT IT ASKS FOR AND NOTHING STRONGER\n"
          "on that subject. A clause beyond it — a further universal, an `only`, an `every`\n"
          "— is one no reading has checked: it is what the next reading refutes, and that\n"
          "refutation counts against a subject already refuted once.\n\n"))
   (sound-rewrite-rules :baseline false)
   beside-repair-rule
   (bounded-block :baseline (:bounded-by baseline))
   "Read the cited code before you change a word of the record.\n\n"
   amender-reading
   "Do NOT edit any source file. This pass writes one file and nothing else.\n\n"
   "THE CURRENT BASELINE:\n\n"
   (pr-str (ws/unstamp baseline))
   (cond
     gaps?    "\n\nWHAT THE JUDGE COULD NOT DERIVE — numbered, and you answer them by number:\n\n"
     unruled? "\n\nWHAT NO JUDGE COULD RULE ON — numbered, and you answer them by number:\n\n"
     mixed?   "\n\nWHAT THE JUDGE REFUTED, AND WHAT IT COULD NOT DERIVE — numbered, and you answer\nthem by number:\n\n"
     :else    "\n\nWHAT THE JUDGE REFUTED — numbered, and you answer them by number:\n\n")
   (str/join
    "\n\n"
    (map-indexed
     (fn [i f]
       (str (inc i) ". "
            ;; A gap and a refutation are different answers and want different
            ;; repairs, and the two fields that say which — :blocks and :needs —
            ;; were on the record and printed nowhere. An amender shown a gap
            ;; under the word "refutes" corrects a claim that was already true.
            (cond
              (:blocks f)
              (str "blocks:  " (name (:blocks f)) "\n"
                   "   needs:   " (:needs f) "\n"
                   "   about:   " (:claim f) "\n"
                   "   in:      " (str/join "; " (:cites f)))

              (:unsettled f)
              (str "unruled: [" (:claim-id f) "] — unchecked " (:unsettled f)
                   " readings running, because:\n"
                   (str/join "\n" (map #(str "     - " %) (:reasons f)))
                   "\n   see A SUBJECT NO READING CAN RULE ON")

              :else
              (str "refutes: " (str/join "; " (:cites f)) "\n"
                   "   claim:   " (:claim f)
                   (when-let [n (:needs f)] (str "\n   needs:   " n))))
            (when (seq (:evidence f))
              (str "\n   evidence: " (str/join ", " (:evidence f))))
            (when-not (or (:blocks f) (:unsettled f))
              (if-let [n (get spent (:claim-id f))]
                (str "\n   running: refuted " n " readings in a row — see A CLAIM NO REWORDING HAS SETTLED")
                (when-let [n (and (:refutes-interface f) (get spent-if (:claim-id f)))]
                  (str "\n   running: refuted " n " readings in a row — see AN INTERFACE NO ENUMERATION HAS SETTLED"))))))
     findings))
   (withdrawal-block spent spent-if by-hand)
   (unsettled-block findings)
   (let [bearing (bearing-subjects {:record baseline :findings findings :settled settled})]
     (str (some->> (bearing-block bearing) (str "\n\n") str/trimr)
          (some->> (refutations-block refuted-with
                                      (concat (mapcat #(cons (:claim-id %) (:claim-ids %)) findings)
                                              (map :id bearing))
                                      findings)
                   (str "\n\n") str/trimr)))
   (if gaps?
     "\n\nIF A DERIVATION CAN BE MADE ALREADY, SAY SO INSTEAD OF ADDING FOR IT.\n"
     "\n\nIF A FINDING IS WRONG ABOUT THE CODE, SAY SO INSTEAD OF AMENDING FOR IT.\n")
   "You do not settle it — the judge is asked again with your objection in front\n"
   "of it, and has to withdraw the finding or answer your evidence. An objection\n"
   "with no reason is dropped, because it cannot be answered. Amending a record\n"
   "you believe is already right, to quiet a finding you believe is wrong, is the\n"
   "worst available answer: it makes the record false AND ends the argument.\n\n"
   "Write EDN to:\n\n  " out-path "\n\n"
   "  {:record   <the COMPLETE corrected baseline — every field, not a diff>\n"
   (if (seq offered)
     (str "   :disputes [{:finding 2 :because \"...\" :evidence [\"src/x.clj:41\"]}]\n"
          "   :withdrawn [{:id \"" (key (first offered)) "\" :because \"...\"}]}\n\n")
     "   :disputes [{:finding 2 :because \"...\" :evidence [\"src/x.clj:41\"]}]}\n\n")
   "Omit :record entirely if every finding is disputed and the baseline needs no\n"
   "change. Omit :disputes if you accepted all of them.\n"
   stale-field
   (when (seq offered)
     (str "Omit :withdrawn unless you removed a claim named under "
          (str/join " or " (cond-> []
                             (seq spent)             (conj "A CLAIM NO REWORDING HAS SETTLED")
                             (some :unsettled findings) (conj "A SUBJECT NO READING CAN RULE ON")))
          ".\n"))
   "\n"
   "Write the record in the shared model — :model {:elements :claims} in place of\n"
   ":modules, :composition and :load-bearing — whatever shape the current one is in.\n"
   "Re-stating an older one changes nothing it says: each module becomes an element\n"
   "with :sort :module; each load-bearing property a claim keeping its id, :about\n"
   "the modules it concerns, with {:by :round} evidence and its evidence as\n"
   ":read-at; the composition a claim about the modules it composes.\n"
   (element-id-rule declared?)
   (some->> (check-block check-cmd) (str "\n"))
   "nido reads this file, validates it, and appends it as the superseding baseline.\n"
   "Do not append it yourself and do not commit anything.\n\n"
   ;; The design amender is handed its :seq with a note that an amender shown no
   ;; :seq is being asked to guess the one field the citation is checked against.
   ;; The baseline amender was told nothing at all, so it guessed — reliably the
   ;; entry it read the findings from, which is the review — and the loop's own
   ;; correct default only fires when the amender supplied nothing, deferring to
   ;; the guess. Say the field is not the amender's, and the loop now sets it.
   "OMIT :supersedes. The loop sets it to the record you were asked to repair,\n"
   "which is what you want in every ordinary round, and writes its :why from the\n"
   "findings you accepted. Your record is handed to you\n"
   "unstamped — :seq is the ledger's to give — so a number you write there is a\n"
   "guess, and it is checked: the usual guess is the entry the findings came\n"
   "from, which is the REVIEW, and a baseline may only supersede a baseline.\n"
   "Write one only to name a DIFFERENT baseline of this workstream deliberately,\n"
   "and only after reading the ledger to confirm the entry is one."
   (when stance
     (str "\n\nPROJECT STANCE — the yardstick this area was designed under, framing\n"
          "only. What the project holds essential versus accidental, and what a\n"
          "boundary is FOR. Correct the decomposition through it.\n\n" stance "\n"))
   (level-reminder))))

(def ^:private loop-why-prefix
  "How every :supersedes :why the loop writes begins — the mark `authored-why` reads it by."
  "corrected against the code after round ")

(def ^:private carried-re
  "A carried :why at the end of a loop-written one: the entry its author wrote it at, and its text
   in quotes. Quoted with its :seq because a reader otherwise takes it as describing the record that
   carries it, which an amendment may since have contradicted."
  #"(?s) — carried, as authored at entry (\d+): \"(.*)\"$")

(def ^:private legacy-carried-marker
  "How a carried :why was marked before it named the entry it was authored at. Still read, because
   records on the ledger carry it; its :seq is lost."
  " — carried from the record it corrects: ")

(defn- authored-why
  "The :supersedes :why of `prev` that a person or amender wrote, as {:seq :text}, or nil when the
   loop wrote all of it. :seq is the entry it was authored at — nil only for one carried under
   `legacy-carried-marker`.

   A loop-written :why carries the authored one quoted (`carried-re`), so the author's reason —
   often the only record of which base revision the chain was surveyed at — travels down every
   amendment instead of being replaced by the first."
  [prev]
  (when-let [why (get-in prev [:supersedes :why])]
    (if (str/starts-with? why loop-why-prefix)
      (if-let [[_ n text] (re-find carried-re why)]
        {:seq (parse-long n) :text text}
        (when-let [i (str/index-of why legacy-carried-marker)]
          {:seq nil :text (subs why (+ i (count legacy-carried-marker)))}))
      {:seq (:seq prev) :text why})))

(defn- carried
  "The tail of a loop-written :why that carries `authored`, an `authored-why`."
  [{at :seq text :text}]
  (if at
    (str " — carried, as authored at entry " at ": \"" text "\"")
    (str legacy-carried-marker text)))

(defn ^{:malli/schema [:=> [:cat :keyword [:maybe :map] :map :map] :map]}
  cite-corrected
  "`record`, a `kind` amendment of `prev`, citing under :supersedes the record it corrects.

   The loop sets the citation, not the author: an amender is handed `prev` unstamped, so a :seq it
   writes is a guess, and the guesses it makes are the entry it read its findings from and the
   citation it copied off `prev` — the one a real record of the right kind, which the ledger takes
   and which forks the lineage. So the citation becomes `prev` whenever the author wrote none,
   named an entry `resolve` finds is not a `kind` record, or named `prev`'s own predecessor. Any
   other citation is the author's and stands: it names a different record of this kind on
   purpose. One `resolve` cannot find stands too — an unreadable ledger is not evidence the author
   was wrong.

   Where the loop sets the citation it writes the :why too, whatever the author put there: one
   naming this round and what it answered — `answered`, a line per finding the amender accepted
   (`answered-line`) — carrying `prev`'s own authored :why, quoted with the entry it was authored
   at. What an amendment answered is the round's to say: an amender's :why has credited a person
   with a change a judge asked for, and the next judge reads it as provenance. `prev` with no :seq — a record from outside this ledger — leaves
   `record` as it is. The last argument names the round (`iter`, `run-id`, `answered`) and how to
   read the ledger (`resolve`, a :seq to its entry or nil)."
  [kind prev record {:keys [iter run-id resolve answered]}]
  (let [cited     (get-in record [:supersedes :seq])
        resolved  (when cited (resolve cited))
        stale?    (and cited (= cited (get-in prev [:supersedes :seq])))
        misnamed? (and resolved (not= kind (:format resolved)))]
    (if (and (:seq prev) (or (nil? cited) misnamed? stale?))
      (assoc record :supersedes
             {:seq (:seq prev)
              :why (str loop-why-prefix iter " of run " run-id
                        (when (seq answered) (str ", answering " (str/join "; " answered)))
                        (some-> (authored-why prev) carried))})
      record)))

(def ^:private answered-length
  "How much of one finding's text an `answered-line` keeps: a :why names what was answered, and the
   finding itself is on the ledger in full."
  140)

(defn- answered-line
  "Finding `f` as one clause of a loop-written :why: the subject or check it names, and what it found,
   cut to `answered-length`."
  [f]
  (let [id   (or (:claim-id f) (some-> (:check f) name) (some-> (:blocks f) name))
        text (str/replace (str (or (:claim f) (:note f) (:needs f) "")) #"\s+" " ")
        text (if (> (count text) answered-length) (str (subs text 0 answered-length) "…") text)]
    (str (when id (str "[" id "] ")) text)))

(defn- accepted
  "The `findings` an amender's `answer` did not object to — nor, for a design, say lay out of its
   reach: what its amendment answered."
  [findings answer base-key]
  (let [disputed (into #{} (map :key) (:disputes answer))
        away     (into #{} (map (comp base-key :finding)) (:out-of-reach answer))]
    (remove #(let [k (base-key %)] (or (disputed k) (away k))) findings)))

(defn- humanized-lines
  "The humanized explain `h`, one line per error, each prefixed by where in the record it is."
  [h path]
  (let [at (if (seq path) (pr-str path) "top level")]
    (cond
      (map? h)        (mapcat (fn [[k v]] (humanized-lines v (conj path k))) h)
      (sequential? h) (concat (keep #(when (string? %) (str at ": " %)) h)
                              (mapcat (fn [i v] (when (coll? v) (humanized-lines v (conj path i))))
                                      (range) h))
      (some? h)       [(str at ": " h)])))

(defn- ledger-refusal
  "Why the ledger refused a record, in a form somebody can act on.

   `ex-message` alone is \"Invalid event report\", which names no field and tells
   an amender nothing it could fix. The explain data is already on the exception;
   this is only a matter of reading it out — each error with its path, because a key
   legal one level down reads, unlocated, as a contradiction of the record the
   amender was shown.

   A core that did not answer refused nothing, and no repair of the record lifts it, so `e` is
   thrown again rather than read as a refusal: a loop's appends have already waited out a
   restart (`nido.review.loop/run-loop`), and a core gone past that ends the run as any other
   core read does."
  [e]
  (when (= :unreachable (:core (ex-data e))) (throw e))
  (let [explain (:explain (ex-data e))]
    (str (or (ex-message e) "the ledger refused it")
         (when explain
           (str " — " (str/join "; " (humanized-lines (me/humanize explain) [])))))))

(def ^:private search-entry
  "A :read-at entry naming a search someone ran, rather than a site they read: the invocation of a
   search tool."
  #"\b(?:rg|grep|ag|ack|find|clj-kondo)\b")

(defn- interface-refusal
  "Why an amended baseline `record` may not replace `prev`, or nil: an element whose id `refuted`
   holds has its :interface rewritten with no :read-at entry naming a search (`search-entry`) that
   `prev`'s did not already carry. The judge's counterexample is the members it reached, and a
   list repaired at them is refuted next round by the member beside them — so a rewrite stands on a
   search over the module's whole public surface, or is not taken. An :interface removed, or one
   whose element was not refuted, is not this refusal's to judge."
  [prev record refuted]
  (let [by-id  #(into {} (map (juxt :id identity)) (model/elements %))
        before (by-id prev)
        after  (by-id record)
        ids    (sort (for [id (set refuted)
                           :let [b (get before id) a (get after id)]
                           :when (and (not (str/blank? (str (:interface b))))
                                      (not (str/blank? (str (:interface a))))
                                      (not= (:interface b) (:interface a))
                                      (not-any? #(re-find search-entry (str %))
                                                (remove (set (:read-at b)) (:read-at a))))]
                       id))]
    (when (seq ids)
      (str "the :interface of " (str/join ", " (map #(str "[" % "]") ids))
           " was refuted and rewritten, but its :read-at names no new search over the module's"
           " public surface. Run the search that enumerates every public var of the namespace and"
           " every requirer of it across the tree, name it in the element's :read-at, and write the"
           " :interface from what it found — or restate it by category; never by appending the"
           " members the judge named."))))

(def ^:private over-calls
  "A clause quantifying over calls, turns or launches: `every turn`, `each call to`, `no other
   caller`, `only one launch`. Its members are the call sites of the function that makes them."
  #"(?i)\b(?:every|each|all|any|no|none of the|only)\s+(?:[\w!?*-]+\s+){0,3}?(?:calls?|callers?|turns?|launch(?:es)?|spawns?|invocations?)\b")

(defn- quantified-refusal
  "Why an amended baseline `record` may not replace `prev`, or nil: a claim whose id `refuted` holds
   is rewritten into a statement quantifying over calls, turns or launches (`over-calls`) with no
   :read-at entry naming a search (`search-entry`) that `prev`'s did not already carry. Each
   counterexample to such a universal has been a different call site of the same function, so a
   rewrite that read only the sites a judge named is refuted next round by the caller beside them."
  [prev record refuted]
  (let [by-id  #(into {} (map (juxt :id identity)) (filter :id (model/claims %)))
        before (by-id prev)
        after  (by-id record)
        ids    (sort (for [id (set refuted)
                           :let [b (get before id) a (get after id)]
                           :when (and b a
                                      (not= (:statement b) (:statement a))
                                      (re-find over-calls (str (:statement a)))
                                      (not-any? #(re-find search-entry (str %))
                                                (remove (set (:read-at b)) (:read-at a))))]
                       id))]
    (when (seq ids)
      (str "the claim " (str/join ", " (map #(str "[" % "]") ids))
           " was refuted and rewritten into a statement over calls, turns or launches, but its"
           " :read-at names no new search over their callers. Grep every caller of the function"
           " that makes them across the tree, name that search in the claim's :read-at, and state"
           " the claim of every caller it found — or bound it to the callers you read."))))

(defn- search-refusal
  "`interface-refusal`, else `quantified-refusal`: what a refuted baseline subject's rewrite has to
   stand on a search for."
  [prev record refuted]
  (or (interface-refusal prev record refuted)
      (quantified-refusal prev record refuted)))

(defn- refuted-by-review
  "The subjects the newest :baseline-review on `ws-id` refutes, when it judged `baseline` — the
   findings `baseline`'s amender is answering. Empty when the newest review judged another record."
  [project ws-id baseline]
  (let [review (ws/latest-entry project ws-id :baseline-review)]
    (if (and (:seq baseline) (= (:seq baseline) (:baseline-seq review)))
      (into #{} (mapcat refuted-ids) (:findings review))
      #{})))

(defn ^{:malli/schema [:=> [:cat :keyword :string :keyword :map] [:maybe :string]]}
  amendment-refusal
  "What the ledger would refuse of `record` appended now as a `kind` amendment, citing what the
   loop would have it cite — or nil when it would be taken. Writes nothing. For an amender to check
   its answer before handing it over; see `nido.coordinator.record.workstream/check-entry` for how
   far \"now\" holds. A baseline is also held to what the loop's append holds it to beyond the
   ledger (`search-refusal`), against the newest review's findings."
  [project ws-id kind record]
  (let [prev   (ws/latest-entry project ws-id kind)
        record (cite-corrected kind prev record
                               {:iter "n" :run-id "(dry run)"
                                :resolve #(ws/entry-at-seq project ws-id %)})]
    (or (when (= :baseline kind)
          (search-refusal prev record (refuted-by-review project ws-id prev)))
        (try (ws/check-entry project ws-id {:kind kind} (pr-str (ws/unstamp record)))
             nil
             (catch Exception e (ledger-refusal e))))))

(defn- appended
  "The record as a READER will find it: what was just written, stamped with the
   :seq the ledger gave it.

   An amender hands back a record with no :seq — it cannot know one, and the
   write schemas are closed so it must not invent one. But everything downstream
   of the append identifies the record BY that number: the review verdict is
   labelled `:baseline-seq`, a design cites its baseline as `:baseline {:seq n}`,
   and the precondition that a design's premise was verified is a join between
   the two. Carrying the unstamped record forward makes all three unanswerable
   about the record actually on disk.

   Degrades to the unstamped record rather than throwing. A stamp that could not
   be read back is a worse answer than no stamp, not a reason to lose a round
   whose work is already committed to the ledger."
  [project ws-id n record]
  (or (some->> n (ws/entry-at-seq project ws-id))
      record))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  append-stopped-answer!
  "Append the amendment a stopped run left unappended, as its amender wrote it: `answer` is the
   answer file's path, `prev` the `kind` record round `iter` of `run-id` was amending. It goes
   through the loop's own append — the citation `cite-corrected` sets, the ledger's checks — so
   a person who agrees with the answer has no reason to re-type it.

   Returns `{:record r :retreats [...]}`, `r` stamped as appended, or `{:err why}` with nothing
   written: the file holds no readable :record, or the ledger refused it. The retreats are
   measured without the round's findings, so a claim withdrawn on purpose or a citation re-pointed
   onto the judge's evidence reads as a weakening: louder than the loop, never quieter."
  [{:keys [project ws-id kind prev answer run-id iter]}]
  (let [raw    (when (fs/exists? answer)
                 (try (edn/read-string (slurp answer)) (catch Exception _ nil)))
        record (:record (parse-amend-answer raw [] nil))]
    (if-not record
      {:err (str answer " holds no readable {:record ...}")}
      (let [record (cite-corrected kind prev record
                                   {:iter iter :run-id run-id
                                    :resolve #(ws/entry-at-seq project ws-id %)})]
        ;; Only the append itself is a refusal: what follows it reads a record already written.
        (let [n (try (ws/append-entry! project ws-id {:kind kind :amended-by (str run-id)}
                                       ;; Derived from the record it supersedes, so it names that
                                       ;; record's survey through :supersedes, never a copy.
                                       (pr-str (dissoc (ws/unstamp record) :surveyed-at)))
                     (catch Exception e {::refused (ledger-refusal e)}))]
          (if (::refused n)
            {:err (::refused n)}
            {:record   (appended project ws-id n record)
             :retreats (if (= :design kind)
                         (retreat/design-retreats prev record)
                         (retreat/baseline-retreats prev record))}))))))

(defn- stamp-run
  "`record` naming the run that appended it, the revision its judge read (`:judged-tree`,
   `nido.review.tree/stamp`) when a judge read one, and — for a re-survey — the design run it is
   nested in. An outcome is not a record and is left alone."
  [record {:keys [run-id within-run judged-tree]}]
  (cond-> record
    (and (:format record) run-id)            (assoc :run-id (str run-id))
    (and (:format record) within-run)        (assoc :within-run (str within-run))
    (and (:format record) (seq judged-tree)
         (nil? (:carried-from record)))      (assoc :tree judged-tree)))

(defn- banking
  "What the report says about whether a round's confirmations can settle anything: how many subjects
   the judge owed a ruling on, and — when something it confirmed cannot settle — why not. `asked` is
   the set its prompt listed (`owed-rulings`, `decision-asked`), never every unsettled subject: the
   report reads `:claims` against what the judge ruled on, so counting a subject it was never asked
   about shows a gap no judge left — and :claims, not :checks, because a design decision's :checks
   are its derivations, a different count on the same phase. `reading` is the one taken as the
   judge launched, `record` what the round returned.

   :unbanked only over a round that confirmed something: one that confirmed nothing lost nothing,
   and saying it did sends a reader after a loss that never happened. When the tree had no
   identity, :identity-unreadable is why (`reading-for`), and :unbanked says it too — the generic
   sentence alone cannot tell a stale workspace, which a person can heal, from a repository nido
   cannot read. A round whose return had no identity, or one not comparable with its launch's
   (`moved`, its `tree-moved`), says that and not that the tree moved, which it may not have.
   One whose tree moved loses only what `grounds-of` — a confirmed id to the elements it rests on,
   nil for the whole tree (`settled/grounds`) — rests on something the record kept no
   `:subject-identities` for: the rest banks."
  [asked reading record moved grounds-of]
  (let [lost   (count (:confirmed record))
        kept   (set (keys (:subject-identities record)))
        unkept (count (remove #(let [on (grounds-of %)] (and (seq on) (every? kept on)))
                             (:confirmed record)))
        why    (or (:unreadable reading) "no reason was recorded")]
    (cond-> {:claims (count asked)}
      (and (pos? lost) (nil? (:code-identity reading)))
      (assoc :unbanked (str "no identity could be read for this tree (" why "), so the " lost
                            " subject(s) this round confirmed cannot settle")
             :identity-unreadable why)

      (and (pos? unkept) (:code-identity reading) (:format record) (nil? (:code-identity record))
           (nil? (:carried-from record)))
      (assoc :unbanked (str (cond
                              (:identity-after-unreadable moved)
                              (str "no identity could be read for this tree as the judge returned ("
                                   (:identity-after-unreadable moved) ")")

                              (:identity-after-incomparable moved)
                              (str (:identity-after-incomparable moved)
                                   ", and the two readings cannot be compared")

                              :else "the tree moved while the judge read it, under what they rest on")
                            ", so the " unkept " subject(s) this round confirmed cannot settle")))))

(defn- persons-word?
  "Whether `e`, a grant, an approval or a :blocker-answered, is a person's own word on the work:
   not nido's, not a record of an act of theirs, not one carried forward, and not a pick about a
   run (`run-gate-pick?`), which answers nothing about the design."
  [project ws-id e]
  (and (not= :nido (:by e)) (not (:act e)) (not (:carried e))
       (not (run-gate-pick? project ws-id e))))

(defn- person-answers
  "The :seq of every answer a person gave on `ws-id`: a blocker answered, or a design approved."
  [project ws-id]
  (into [] (comp (mapcat #(ws/entries-of project ws-id %))
                 (filter #(persons-word? project ws-id %))
                 (keep :seq))
        [:blocker-answered :design-approved]))

(defn- judge-inputs
  "What a judge stage reads off the ledgers for `subject`, a `kind` of record, at `reading`, before
   it launches a judge:
   :standing, every subject whose latest judgement at the key confirmed it; :single, the ids of it
   confirmed once only (`settled/single-readings`); :owed, every subject whose latest judgement
   there ruled it :owed (`settled/owed-readings`); :settled, the part of :standing the judge is not
   asked — those confirmed twice running, less the ids the last amender called `stale`;
   :knock-ons, the subjects asked again only because an amendment moved what sits around them
   (`settled/knock-ons`); and :prior, what earlier runs found against its subjects and nothing has
   answered since. `effective` as `settled/settled` takes it."
  [project ws-id kind subject reading effective run-id stale]
  (let [ls       (when (and project subject)
                   (settled/ledgers project ws-id subject))
        standing (if (and project subject) (settled/settled ls subject reading effective) {})
        single   (if (and project subject) (settled/single-readings ls subject reading effective) #{})]
    {:standing  standing
     :single    single
     :owed      (if (and project subject) (settled/owed-readings ls subject reading effective) {})
     :settled   (apply dissoc standing (concat single stale))
     :knock-ons (if (and project subject) (settled/knock-ons ls subject reading effective) {})
     :prior     (when subject (settled/prior-findings ls kind subject run-id
                                                        (into {} (map (juxt :ws-id #(person-answers project (:ws-id %)))) ls)))}))

(defn- knock-on-rows
  "`knock-ons` (`settled/knock-ons`) of the ids `asked`, as the judge phase carries them:
   `[{:id :seq :ws-id :moved}]`, sorted by id."
  [knock-ons asked]
  (vec (for [[id {:keys [ws-id moved] n :seq}] (sort-by key knock-ons)
             :when (contains? (set asked) id)]
         {:id id :seq n :ws-id ws-id :moved moved})))

(defn- newest-judgement
  "The newest `judged` entry on the ledger naming `subject` under `seq-key`, or nil. A design
   decision is read as a fresh one is parsed (`weighed`): a finding it routes to the person and left
   unweighed — one recorded before findings carried weights — is :invalidating and :weight-missing,
   so a judgement a round takes from the ledger stops the run as the same judgement freshly read
   would (`person-findings-weighed`)."
  [[project ws-id] judged seq-key subject]
  (when (and project (:seq subject))
    (let [j (last (filter #(= (:seq subject) (seq-key %)) (ws/entries-of project ws-id judged)))]
      (cond-> j
        (and (= :design-decision judged) (seq (:findings j))) (update :findings weighed)))))

(defn- why-judged-again
  "Why round 1 asks a judge about `subject` rather than taking `j`, the newest judgement of it on
   the ledger, as its own — nil when it takes it (`standing-judgement`). One keyword, the first that
   applies:

     :not-round-1   the run is past round 1, or repairing what it refuted
     :narrowed      the run is a re-survey narrowed to what a design round found wrong
                    (`narrowed-to`): `j` ruled on what it was handed, never on exactly those, so
                    its findings and verdict are not this run's to take
     :no-identity   the tree has no identity, so no reading of it can be matched
     :unidentified  `j` carries no identity — the tree moved while it was read, or could not be
                    read — so it banks nothing at any tree; not a base that moved since
     :tree-moved    `j` was read at another tree — unless it rested on a first reading and what
                    its subjects rest on did not move (`settled/same-subjects?`), which is
                    :read-once: its readings can still be paired. Never taken there, since its
                    checks read the whole tree
     :carried       `j` restated an earlier verdict with no judge launched
     :unruled       `j` left a check, or a baseline id, without a ruling
     :read-once     `j` rested on a first reading, which is owed a second
     :premises-unruled  `j` judged a design that rests on premises (`model/premises`) and ruled
                    none of them — a decision from before premises were ruled — so it says
                    nothing about which the round refuted, and nothing a re-survey could be
                    narrowed to or a clearance could record (`premise-rulings`)
     :superseded    a later record answers `subject`
     :retracted     `j`'s subject was retracted
     :answered      a person answered a blocker parked after `j` — the question a round stops on
                    reaches them as one — or wrote a note after it, which is their words like any
                    other reply (`answered`), or, over a design, wrote any entry `answered` reads as
                    theirs, so the judge reads that answer, never `j` again
     :passed        `j` would let the record through — a proceed, a review that holds — which is
                    never taken: what it may clear is a judge's to decide afresh

   :passed is the reason a design already proceeded on, at an unmoved tree, is judged again."
  [ctx [project ws-id] subject reading j stands?]
  (let [n (:seq subject)]
    (cond
      (or (not= 1 (:iter ctx)) (get-in ctx [:carry :under-repair])) :not-round-1
      (seq (get-in ctx [:config :only]))                             :narrowed
      (nil? (:code-identity reading))                                :no-identity
      (nil? (:code-identity j))                                      :unidentified
      (not= (:code-identity reading) (:code-identity j))
      (if (and (seq (:read-once j)) (settled/same-subjects? reading j)) :read-once :tree-moved)
      (:carried-from j)                                              :carried
      (or (seq (:unruled j)) (seq (:relation-unruled j)))            :unruled
      (or (seq (:read-once j)) (:amendment-read-once j))             :read-once
      (and (= :design (:format subject)) (not (contains? j :premise-rulings))
           (seq (model/premises (stages/cited-baseline [project ws-id] subject) subject)))
      :premises-unruled
      (some #(= n (get-in % [:supersedes :seq])) (ws/entries-of project ws-id (:format subject)))
      :superseded
      (some #(= n (get-in % [:retracts :seq])) (ws/entries-of project ws-id :retraction))
      :retracted
      (or (some #(and (> (long (or (:blocker-seq %) 0)) (long (:seq j))) (not= :nido (:by %)))
                (ws/entries-of project ws-id :blocker-answered))
          (some #(> (long (:seq %)) (long (:seq j))) (person-notes project ws-id))
          ;; Over a design, every entry of the person's `answered` reads — an approval, a filing,
          ;; an intent they rewrote included — is their word since.
          (and (= :design (:format subject))
               (some #(> (long (:seq %)) (long (:seq j)))
                     (:words (try (answered project ws-id subject) (catch Exception _ nil))))))
      :answered
      (not (stands? j))                                              :passed)))

(defn- rejudged
  "What a judge phase records of `j`, the judgement already on the ledger that round 1 asked a judge
   about again, and why (`why-judged-again`) — or nil when there was none, or it was taken, or the
   round is not round 1, where every run judges what it amended."
  [ctx ledger subject reading j stands?]
  (when j
    (when-let [why (why-judged-again ctx ledger subject reading j stands?)]
      (when (not= :not-round-1 why)
        (cond-> {:seq (:seq j) :because (name why)}
          (:recommend j) (assoc :was (name (:recommend j)))
          (:verdict j)   (assoc :was (name (:verdict j))))))))

(defn- standing-judgement
  "The judgement of `subject` already on the ledger that round 1 of a run takes as its own instead
   of launching a judge, or nil. `judged` is :baseline-review or :design-decision, `seq-key` the
   field naming the record it judged, `stands?` what else it must say to be taken.

   Only the newest judgement of `subject`, and only while it still stands where the judge would
   read: read at `reading`'s code-identity, nothing yet answers it — no record supersedes `subject`
   and nobody retracted it — and it is a complete ruling, nothing left :unruled or on a first
   reading. A judge launched there is asked what that one already answered: it can only restate it,
   a round spent, or contradict it at the same tree, and the run would keep the later word with
   nothing saying there were two. So the round hands that judgement on — to its amender when it
   found something — and the judge the run launches next is asked only what is still owed a
   reading, as after any amendment.

   Round 1 only: from then on the run judges what it amended, which no earlier run has read."
  [ctx ledger judged seq-key subject reading stands?]
  (let [j (newest-judgement ledger judged seq-key subject)]
    (when (and j (nil? (why-judged-again ctx ledger subject reading j stands?)))
      j)))

(defn- carried-readings
  "What an earlier quiet round of this run read of `subject`, the same record, since a quiet round
   is followed by no amendment: `{id {:ruling :holds|:owed :judged-by j}}`, the ruling it gave each
   id it confirmed or held :owed, and who gave it. What pairs a reading when the tree has no
   identity to pair it on the ledger."
  [ctx subject]
  (let [q (get-in ctx [:carry :quiet])]
    (when (= (:seq subject) (:seq q)) (:read q))))

(defn- executed-readings
  "What `executed-block` hands `reader`: the carried readings (`carried-readings`) whose judge could
   run commands and named where it read, with the transcript of the round that made them — nil
   when `reader` can run commands itself, since it can observe what the other observed."
  [ctx subject reader]
  (when-not (launch/executes? reader)
    (let [read (into {} (keep (fn [[id {:keys [ruling judged-by at]}]]
                                (when (and (:executes? judged-by) (seq at))
                                  [id {:ruling ruling :at at}])))
                     (carried-readings ctx subject))]
      (when (seq read)
        (cond-> {:read read}
          (get-in ctx [:carry :quiet :trace]) (assoc :trace (get-in ctx [:carry :quiet :trace])))))))

(defn- with-questions-of
  "`record` with the questions of `ask`, the reading before's (`carried-ask`), added to its own. Both
   readings were shown one standing ask and each carries every open id (`questions-carried`), so an
   id they share is one question — unless both numbered a question of their own to it, when the
   reading before's is renumbered. One worded alike by both is kept once. What either added to the
   standing ask stays in :widens. A standing question this reading settled (:settled-questions) is
   not posed again for the reading before having kept it."
  [record ask]
  (let [fresh   (set (:widens record))
        before  (set (:widens ask))
        settled (into #{} (map :id) (:settled-questions record))
        [qs ws] (reduce (fn [[acc ws] q]
                          (cond
                            (and (settled (:id q)) (not (before (:id q)))) [acc ws]
                            (some #(= (:text q) (:text %)) acc) [acc ws]
                            (some #(= (:id q) (:id %)) acc)
                            (if (fresh (:id q))
                              (let [id (str "q" (inc (transduce (map (comp question-number :id)) max 0 acc)))]
                                [(conj acc (assoc q :id id)) (conj ws id)])
                              [acc ws])
                            :else [(conj acc q) (cond-> ws (before (:id q)) (conj (:id q)))]))
                        [(vec (:questions record)) (vec (:widens record))]
                        (:questions ask))]
    (cond-> record
      (seq qs) (assoc :questions qs)
      (seq ws) (assoc :widens ws))))

(defn- asked-about
  "What a reading's question is about once it holds `ask`, the reading before's (`carried-ask`):
   `record`'s own :asks-about with the ask's, and the claims the ask filed :for-person — sorted,
   each once. A reading that departs from the ask, or asks too, carries it, and the amender it
   hands on to is held to these claims as to its own (`asked-scope`): an :amend over a standing
   :ask otherwise reaches an amender told the question and not what it is about, which settles it."
  [record ask]
  (vec (sort (distinct (concat (:asks-about record) (:asks-about ask) (:about ask))))))

(defn- person-checks
  "The checks `record`'s :for-person findings were filed under, sorted, each once."
  [record]
  (vec (sort (distinct (keep #(when (:for-person %) (:check %)) (:findings record))))))

(defn- asks-the-same?
  "Whether `record`, a reading that asks, asks what `ask`, the reading before's (`carried-ask`),
   asked: the same claims — its :asks-about with the ids its findings filed :for-person, against the
   ask's :asks-about and :about — under the same checks (`person-checks`). Two judges never word one
   question alike, so the claims and checks it is about are what say it is one question; a reading
   that names no claim says nothing either way, and is never the same."
  [record ask]
  (let [about (into #{} (concat (:asks-about record)
                                (keep #(when (:for-person %) (some-> (:claim-id %) str)) (:findings record))))]
    (boolean (and (seq about)
                  (= about (into #{} (concat (:asks-about ask) (:about ask))))
                  (= (person-checks record) (vec (:checks ask)))))))

(defn- heavier
  "The heavier of two weights: :invalidating over :detail over none."
  [a b]
  (if (some #{:invalidating} [a b]) :invalidating (or a b)))

(defn- carried-weights
  "The weight `record` gives each question it puts to the person, `{question-id weight}`: the
   heavier of its person-bound findings' weights that name the question (:question,
   `question-of-findings`). A finding naming no question weighs none of them."
  [record]
  (transduce (comp (filter #(and (:for-person %) (:weight %) (:question %)))
                   (map (juxt :question :weight)))
             (completing (fn [m [k w]] (update m k heavier w)))
             {} (:findings record)))

(defn- question-claims
  "The claims `record`'s person-bound findings are filed on, by the question each names
   (:question): `{question-id [claim-id]}`."
  [record]
  (reduce (fn [m {:keys [question claim-id]}]
            (cond-> m (and question (not (str/blank? (str claim-id))))
                    (update question (fnil (comp vec distinct conj) []) (str claim-id))))
          {} (filter :for-person (:findings record))))

(defn- ask-still-open
  "`ask`, the standing ask the reading before made (`carried-ask`), as `record`, the reading after
   it, leaves it open: the questions `record` settled by a person's entry (its :settled-questions)
   are not carried, and nil once it holds none. Its :weights are by question (`carried-weights`),
   so a question `record` settled weighs nothing after it, whatever claim it shares with one still
   open. The claims its person-bound findings were filed on (:about) are by question too
   (:about-by, `question-claims`): a claim is kept while a question still open is about it. A claim
   a finding naming no question filed, and what the judge said the ask is about (:asks-about, which
   it names for the whole ask and not by question), are kept only where `record` still holds them
   open — the claims it files for the person or asks about — and whole where it holds none open."
  [ask record]
  (let [gone (into #{} (map :id) (:settled-questions record))
        own  (set (:widens ask))
        qs   (vec (:questions ask))
        left (filterv #(or (own (:id %)) (not (gone (:id %)))) qs)
        cid  #(first (str/split (str %) #"#"))
        open (into #{} (map cid) (concat (:asks-about record)
                                         (keep #(when (:for-person %) (:claim-id %))
                                               (:findings record))))
        only (fn [a k] (if (contains? a k)
                         (assoc a k (if (map? (k a))
                                      (into {} (filter (comp open cid key)) (k a))
                                      (filterv (comp open cid) (k a))))
                         a))
        by     (:about-by ask)
        linked (into #{} (mapcat val) by)
        mine   (into #{} (mapcat #(get by (:id %))) left)
        about? #(or (mine %) (and (not (linked %)) (or (empty? open) (open (cid %)))))]
    (cond (or (empty? qs) (= left qs)) ask
          (seq left) (cond-> (-> (assoc ask :questions left :asks (str/join "\n\n" (map :text left)))
                                 (cond-> (contains? ask :weights) (update :weights select-keys (map :id left))
                                         (contains? ask :about-by) (update :about-by select-keys (map :id left))
                                         (contains? ask :about)    (update :about #(filterv about? %))))
                       (seq open) (only :asks-about))
          :else      nil)))

(defn- carried-ask
  "The :ask an earlier quiet round of this run made of `subject`, the same record, as
   `{:seq :asks :weights :about :about-by :asks-about :checks :questions :widens}` — the entry, its
   question, each question's weight (`carried-weights`), the ids it filed :for-person and those by
   question (`question-claims`), what it is about (`asked-about`), the checks those were filed under
   (`person-checks`) and its questions by id (`questions-carried`) — or nil. A
   second reading pairs per claim, so without this its recommendation replaces the ask's with
   nothing to show the person was owed a question."
  [ctx subject]
  (let [q (get-in ctx [:carry :quiet])]
    (when (= (:seq subject) (:seq q)) (:ask q))))

(defn- reading-judge
  "Who reads this round: `reviewer`, the run's own, on a run's first judgement, and after that the
   reviewer that did not answer the judgement before it (`launch/other-reviewer` of the carried
   :judged-by), every round. A reading pairs only with one by another judge
   (`settled/independent?`), so a confirmation of a subject an amendment left unchanged settles in
   the round after it only when that round is the other judge's. Reserved for a quiet round's second
   reading, the one reading that can settle anything would come last, where the cap stops the run
   before its amendment is read, and every same-judge confirmation before it would settle nothing.

   Keyed on who ANSWERED, not who was asked: when a stand-in answered for the run's reviewer, the
   reviewer asked next is the one it stood in for, which `independent?` pairs with it.

   Except while a subject's confirmation was refuted by the other judge (`refuted-by-carry`): its
   refuter reads every round until it stops finding against the subject. Alternation would hand
   each amendment of it to the judge that confirmed the refuted text, whose first reading of the
   new text a cap can then end the run on — its refuter never shown it. Refuters that disagree
   leave the rounds alternating, as either one taking them all would starve the other."
  [ctx reviewer]
  (let [refuters (into #{} (map :reviewer) (vals (get-in ctx [:carry :refuted-by])))]
    (cond
      (= 1 (count refuters))                       (first refuters)
      (get-in ctx [:carry :judged-by :reviewer])   (launch/other-reviewer
                                                    (get-in ctx [:carry :judged-by :reviewer]))
      :else                                        reviewer)))

(defn- round-judge
  "Who reads this round (`reading-judge`), where round 1 asks again over `j`, the newest judgement on
   the ledger, for the reason `again` (`rejudged`). Over a :read-once one it is the reviewer that
   did not answer `j`: a first reading is owed a second only by another judge (`independent?`), so
   `j`'s own judge would restate it and settle nothing."
  [ctx reviewer again j]
  (reading-judge (cond-> ctx
                   (and (= "read-once" (:because again)) (:judged-by j))
                   (assoc-in [:carry :judged-by] (:judged-by j)))
                 reviewer))

(defn- refuted-by-carry
  "`ctx` carrying, per subject whose read-once confirmation `record` denied
   (:contradicts-read-once), who denied it — for `reading-judge`, which sends the subject's next
   reading to that judge. A subject leaves it once a reading by its refuter finds nothing against
   it, which is also how one settled since, or amended away, leaves it."
  [ctx record]
  (if-let [j (:judged-by record)]
    (let [found (into #{} (mapcat refuted-ids) (:findings record))
          kept  (into {} (remove (fn [[id r]] (and (= (:reviewer r) (:reviewer j)) (not (found id)))))
                      (get-in ctx [:carry :refuted-by]))
          now   (into kept (map (fn [{:keys [id]}] [id j])) (:contradicts-read-once record))]
      (if (seq now)
        (assoc-in ctx [:carry :refuted-by] now)
        (update ctx :carry dissoc :refuted-by)))
    ctx))

(defn- judged-by-carry
  "`ctx` carrying who answered `record`, for the next round's `reading-judge` — unless no judge
   answered it (an :outcome in place of a judgement), when the judgement before still stands as
   the one the next round pairs with. A reused judgement counts as answered: it is the reading the
   round stands on."
  [ctx record]
  (if-let [j (:judged-by record)]
    (assoc-in ctx [:carry :judged-by] j)
    ctx))

(defn- rulings
  "`{id :holds|:owed|:unchecked}` for each id `record` read: confirmed with where it read it, held
   :owed, or — by a design decision — left unchecked as `settled/owed-unchecked` reads it."
  [record]
  (merge (when (= :design-decision (:format record))
           (zipmap (settled/owed-unchecked (:unchecked record)) (repeat :unchecked)))
         (zipmap (:owed record) (repeat :owed))
         (zipmap (settled/checked-confirmations record) (repeat :holds))))

(defn- pairs?
  "Whether a ruling `now` agrees with the reading `was` before it: holds and owed both say the claim
   is sound; owed and a design's unchecked both say only running the change can show it."
  [was now]
  (boolean (or (and (#{:holds :owed} was) (#{:holds :owed} now))
               (and (#{:owed :unchecked} was) (#{:owed :unchecked} now)))))

(defn- judge-name
  "Who answered a judgement, as the figures count it — the stand-in named with whom it stood in for.
   nil for a judgement appended before who answered was kept."
  [{:keys [reviewer instead-of]}]
  (when reviewer
    (str (name reviewer) (when instead-of (str " for " (name instead-of))))))

(defn- held-clauses
  "Per clause of `judgements` — one run's, oldest first — whose latest ruling in them was held, the
   entry that held it, whether its judge could run commands (`:executes?` of its :judged-by) and
   whether the holding cited what running one showed (:observed of its reading):
   `{[key text] {:seq n :executes? bool :observed? bool}}`. Keyed on the words as well as the key, because a key is
   a position and an amendment moves what sits there; a clause held, then ruled false, then held
   again is held by the last entry."
  [judgements]
  (reduce (fn [acc {n :seq :keys [clause-readings judged-by]}]
            (reduce-kv (fn [a k {:keys [ruling text observed]}]
                         (if (= :held ruling)
                           (assoc a [k text] {:seq n :executes? (true? (:executes? judged-by))
                                              :observed? (true? observed)})
                           (dissoc a [k text])))
                       acc clause-readings))
          {} judgements))

(defn- run-held-clauses
  "`held-clauses` of the `kind` judgements run `run-id` has appended to `project`/`ws-id` so far —
   from the ledger, since a quiet round's carry is the only reading a round hands the next, and a
   clause held three rounds back is denied as surely as one held in the last."
  [project ws-id kind run-id]
  (when (and project run-id)
    (held-clauses (sort-by :seq (filter #(= (str run-id) (:run-id %)) (ws/entries-of project ws-id kind))))))

(defn- with-readings
  "`record` — what the judge returned, before it is appended — carrying :overturns, each earlier
   run's finding (`prior`) against an id it read, with :restated? saying whether the record has been
   restated anywhere since, and :answered? where it was not but its intent was, or a
   person answered (`settled/prior-findings`) — a confirmation of the same words is the judges
   disagreeing, of new ones a repair confirmed, of answered ones neither; :overrides-settled, the confirmation that
   settled (`settled`) each id it was shown as outside its checks and refuted anyway; :splits and
   :unpaired, where it and the reading before it disagree; and, when `holds?` says it would end
   the run, :read-once, what of `asked` it read on a first reading, and :amendment-read-once when
   `unread-amendment?`. :first-reading is that first-reading set whatever `holds?` says: a round
   with findings elsewhere reads a reworded claim once as surely as a clean one, and
   `refuted-running` must not let that one reading end the claim's run.

   An id is read when it is confirmed (:holds) or held :owed. An owed ruling is a judge's word that
   the claim is sound, and a run resting on one such word is resting on a sample however the code
   stands: a design not yet built holds every claim owed, and would otherwise end on one reading.

   The reading before is the one this run carried from a quiet round of the same record
   (`carried`, `{id {:ruling :judged-by}}`), else a confirmation standing at the key it was read at
   (`standing`) or an :owed ruling there (`owed`, as `settled/owed-readings` gives it) — both taken
   at that key, so only when the record read one tree. A reading pairs with it
   only when another judge gave it (`settled/independent?` of `record`'s :judged-by): the same
   judge agreeing with itself has confirmed false claims at an unchanged tree four rounds running.
   Between independent judges holds and owed agree — both say the claim is sound, and for a claim
   about something not yet built they are one judgement read two ways — and a pair of them is what
   lets the run end. A confirmation a sibling's amendment knocked off standing (`knock-ons`, under
   the same one-tree guard as `standing`) is a reading before for this purpose too, unless an
   element entry the subject is about moved with it: the subject's words and what they describe are
   what that judge read, so another judge confirming them is the second reading, and without it a
   run on an untouched claim never ends while its neighbours are amended. It pairs and nothing
   more — a refutation of it is the knock-on, not a :split, and no :unpaired is drawn against it.
   Where the two disagree on holds and owed, whoever gave them, it is kept as
   :unpaired `[{:id :was :now}]`, since otherwise the run keeps the later ruling and nothing shows
   there were two. An id the reading before held or owed and this one refutes is a :split
   `[{:id :was :held-by}]` — unless it was settled, which :overrides-settled says. :held-by is the
   judge of the reading before (`judge-name`), absent where it was not kept: a split is two judges
   disagreeing, and which held and which refuted is what a reader weighs either by. An id the reading before
   read and this one declared unchecked stays :read-once: it was read once, and a run must not end
   on it. Of a design, an unchecked reading with a reason other than a tool failing is a ruling of
   its own (`rulings`): it pairs with an independent owed one or one like it (`pairs?`), and
   otherwise counts as unchecked does. A tool failing (:tool-failure) excuses it only where the reading before was already
   paired: a judge whose sandbox refused it has said nothing about the claim, and the other judge,
   who reads next, does not share its tools — so one standing on a single confirmation (`single`
   of `standing`, or an `owed` or carried reading marked :first-reading) is still owed its second.

   An id in `accepted` — a claim a person decided (`person-decided`): accepted as unchecked, its
   evidence owed to the build or the landing, or held by their grant — that this
   reading declared unchecked is not :read-once on that account: no further reading of the code can
   pair it, and no amendment may change it without them.

   `asked` is the ids the round owes a ruling on. :read-once holds no other, because the reading
   after it pairs them only by reading them again, and an id it was not asked about can go
   unread without being :unruled — so the second reading would clear it unread.

   Where the reading before is a confirmation the ledger holds on ONE reading (`single`, the ids
   of `standing` that `settled/single-readings` names), this reading is what pairs it or denies
   it, and the record says which. :paired-with `[{:id :seq :ws-id :run-id}]` names, per id this
   one confirmed by a judge independent of that one's, the single confirmation it completes — the run that confirmed it first may be
   another, dead run, and nothing else joins the two. It names an `owed` reading marked
   :first-reading the same way, per id this one confirmed or held :owed. :contradicts-read-once `[{:id :seq
   :ws-id}]` names, per id this one refuted, the single confirmation it denies: a :split whose
   earlier reading is on the ledger, said with the entry, because :overturns runs the other way
   only and a refutation of a read-once id is otherwise a bare finding. Both only while `record`
   read the tree the confirmation is keyed on.

   :contradicts-held-clause `[{:clause :seq}]` is the same denial a clause at a time: each clause
   this reading ruled false that the run last ruled held in the same words (`held`, `held-clauses`
   of the run's earlier judgements), naming the entry that held it. A subject is confirmed only
   when every clause held, so a held clause beside a false one confirms nothing by id, and without
   this its holding is overtaken in silence. :by-inference marks one this reading's judge, which
   cannot run commands, withdraws from a judge that could, where the holding is :observed — it
   cited what a command showed: an inference set against an observation, and a reader weighing the
   two has to know that. A holding that rests on files read is a reading the refuting judge could
   make as well, so withdrawing it is one reading against another, and is not marked. Nor is the
   refutation's own evidence a guide: a judge that cannot run commands cites files or the record,
   both of which it read.

   `ask` is the standing ask the reading before made of this record (`carried-ask`). A reading
   that recommends anything else is kept with :unpaired-recommend `{:was :ask :seq :asks}`, and
   carries the ask's question in its own :asks — the claims agreeing does not answer it, and a
   judge never shown the question cannot have. A reading that asks too is kept with :paired-ask
   `{:seq :asks}` — :agreed, its :asks its own, where it asks in the same words — so the weight
   the reading before gave the ask stands (`invalidating?`). In other words, its :asks is its own
   question followed by the ask's, said
   to be the reading before's: no two judges word one question alike, so wording cannot tell the
   same question from two — and one only the reading before raised, dropped, never reaches the
   person. What can is what each is about: where both ask about the same claims under the same
   checks (`asks-the-same?`) the :paired-ask is :agreed, and :asks keeps this reading's wording
   with a line saying the reading before asked it too — the person reads one question once, and the
   earlier wording stays in the :paired-ask. Either way the reading's :questions hold the ask's too
   (`with-questions-of`). And an id the ask filed
   :for-person is never :read-once: the person's answer settles it, and no further reading can
   change that the run stops for them. A question of the ask this reading settled by a person's
   entry (its :settled-questions) is not carried, nor the weight or claim it was about: the ask
   pairs over what it still holds (`ask-still-open`), and is none once it holds nothing."
  [record holds? {:keys [standing single owed settled knock-ons carried prior asked unread-amendment? held ask accepted]}]
  (if-not (:format record)
    record
    (let [ask       (ask-still-open ask record)
          read      (rulings record)
          shrugs    (into #{} (comp (filter (comp #{:unchecked} val)) (map key) (remove (set accepted))) read)
          ruled     (into {} (remove (comp #{:unchecked} val)) read)
          now       (fn [id] (or (ruled id) (when (shrugs id) :unchecked)))
          judge     (:judged-by record)
          found     (into #{} (mapcat refuted-ids) (:findings record))
          overrides (vec (for [[id {:keys [ws-id] n :seq}] (sort-by key settled)
                               :when (found id)]
                           {:id id :seq n :ws-id ws-id}))
          stood     (when (:code-identity record)
                      (into (into {} (map (fn [[id s]] [id {:ruling :holds :judged-by (:judged-by s)}]))
                                  standing)
                            (map (fn [[id o]] [id (assoc o :ruling (if (:unchecked o) :unchecked :owed))]))
                            owed))
          before    (into {} (keep (fn [[id r]] (when (#{:holds :owed} (:ruling r)) [id (:ruling r)])))
                          (merge {} stood carried))
          ;; What this reading pairs with: a reading before it by another judge, from either source,
          ;; so an id :paired-with names is never also read once.
          knocked   (when (:code-identity record)
                      (keep (fn [[id k]] (when-not (:elements-moved? k) [id k])) knock-ons))
          seconds   (into #{} (keep (fn [[id r]] (when (and (settled/independent? (:judged-by r) judge)
                                                            (pairs? (:ruling r :holds) (now id)))
                                                   id)))
                          (concat stood carried knocked))
          once-held (when (:code-identity record)
                      (into (sorted-map) (filter (comp (set single) key)) standing))
          once-owed (when (:code-identity record)
                      (filter (comp :first-reading val) owed))
          paired    (vec (for [[id {:keys [ws-id run-id judged-by] n :seq}] (into (sorted-map) (concat once-held once-owed))
                               :when (and (if (contains? once-held id)
                                            (= :holds (ruled id))
                                            (pairs? (if (:unchecked (get owed id)) :unchecked :owed) (now id)))
                                          (settled/independent? judged-by judge))]
                           (cond-> {:id id :seq n :ws-id ws-id} run-id (assoc :run-id run-id))))
          denied    (vec (for [[id {:keys [ws-id] n :seq}] once-held
                               :when (found id)]
                           {:id id :seq n :ws-id ws-id}))
          unpaired  (vec (for [[id now] (sort-by key ruled)
                               :let [was (before id)]
                               :when (and was (not= was now))]
                           {:id id :was was :now now}))
          held-by   (into {} (keep (fn [[id r]] (when-let [n (judge-name (:judged-by r))] [id n])))
                          (merge {} stood carried))
          splits    (vec (for [[id was] (sort-by key before)
                               :when (and (found id) (not (contains? settled id)))]
                           (cond-> {:id id :was was} (held-by id) (assoc :held-by (held-by id)))))
          unpaired? (into (set (keys once-held))
                          (keep (fn [[id r]] (when (:first-reading r) id)))
                          (concat stood carried))
          unchecked (into #{} (comp (remove #(and (:tool-failure %) (not (unpaired? (:id %)))))
                                    (map :id)
                                    (remove (set accepted))
                                    (remove shrugs))
                          (:unchecked record))
          holds     (holds? record)
          firsts    (vec (sort (filter (set asked)
                                       (concat (remove seconds (keys ruled))
                                               (filter #(or (unchecked %) (and (shrugs %) (not (seconds %))))
                                                       (keys before))))))
          once      (when holds (vec (remove (set (:about ask)) firsts)))
          overturns (vec (for [[id {:keys [ws-id restated? answered?] n :seq}] (sort-by key prior)
                               :when (ruled id)]
                           (cond-> {:id id :seq n :ws-id ws-id :restated? (boolean restated?)}
                             answered? (assoc :answered? true))))
          inferred? (false? (:executes? judge))
          withdrawn (vec (for [[k {:keys [ruling text]}] (sort-by key (:clause-readings record))
                               :let  [{n :seq :keys [executes? observed?]} (get held [k text])]
                               :when (and n (= :false ruling))]
                           (cond-> {:clause k :seq n}
                             (and inferred? executes? observed?)
                             (assoc :by-inference true))))
          heavy?    (some #{:invalidating} (vals (:weights ask)))
          was-ask   (when (and ask (not= :ask (:recommend record)))
                      (cond-> {:was :ask :asks (:asks ask)}
                        (:seq ask) (assoc :seq (:seq ask))
                        heavy?     (assoc :invalidating true)))
          own-asks  (str/trim (str (:asks record)))
          ;; Every reading that asks over a held ask pairs with it, in whatever words — the same
          ;; ones included — so the weight the readings before gave it stands on this one.
          same?     (and ask (= own-asks (str/trim (str (:asks ask)))))
          also-ask  (when (and ask (= :ask (:recommend record)) (not (str/blank? (:asks ask))))
                      (cond-> {:asks (:asks ask)}
                        (:seq ask)                    (assoc :seq (:seq ask))
                        (or same? (and (not (str/blank? own-asks)) (asks-the-same? record ask)))
                        (assoc :agreed true)
                        heavy? (assoc :invalidating true)))
          before-it (str "The reading before this one"
                         (when (:seq ask) (str " (entry " (:seq ask) ")")))]
      (cond-> record
        ;; One question both readings put to the person is weighed the heavier of the two.
        (and (= :ask (:recommend record)) (seq (:weights ask)))
        (update :findings (fn [fs] (mapv #(if-let [w (and (:for-person %) (get (:weights ask) (:question %)))]
                                            (update % :weight heavier w)
                                            %)
                                         fs)))
        (or was-ask also-ask)            (with-questions-of ask)
        (and (or was-ask also-ask) (seq (asked-about record ask)))
        (assoc :asks-about (asked-about record ask))
        was-ask                          (assoc :unpaired-recommend was-ask
                                                :asks (if (or (str/blank? own-asks) (= own-asks (:asks ask)))
                                                        (:asks ask)
                                                        (str own-asks "\n\n" (:asks ask))))
        also-ask                         (assoc :paired-ask also-ask
                                                :asks (cond
                                                        (str/blank? own-asks) (:asks ask)
                                                        same?                 own-asks
                                                        (:agreed also-ask)
                                                        (str own-asks "\n\n" before-it
                                                             " asked this too, about the same claims.")
                                                        :else
                                                        (str own-asks "\n\n" before-it
                                                             " asked as well, in its own words:\n\n"
                                                             (:asks ask))))
        (seq once)                       (assoc :read-once once)
        (seq firsts)                     (assoc :first-reading firsts)
        (and holds unread-amendment?)    (assoc :amendment-read-once true)
        (seq overturns)                  (assoc :overturns overturns)
        (seq overrides)                  (assoc :overrides-settled overrides)
        (seq splits)                     (assoc :splits splits)
        (seq unpaired)                   (assoc :unpaired unpaired)
        (seq paired)                     (assoc :paired-with paired)
        (seq denied)                     (assoc :contradicts-read-once denied)
        (seq withdrawn)                  (assoc :contradicts-held-clause withdrawn)))))

(defn- run-status
  "The status review run `ref` (`{:run-id :within-run}`) of `project` ended in, read off the core,
   or nil when the core holds no such run or cannot answer: the status its report folds to
   (`frontend/run-report`, what `runs:show` reads) — a run's own account of itself,
   `interrupted`, `max-iters`, `sufficient`. Its loop stream's status answers only while that
   report still says `running` or holds none: a run that died before its stream ended has a
   finished report on a stream still `running`, and one ended by `reconcile` as `abandoned` has a
   stream that says so over a report sealed `running`. A run nested in another has no stream of
   its own, so its report's status is the whole answer."
  [project {:keys [run-id within-run] :as ref}]
  (try (let [own (some-> (frontend/run-report project ref) :status name)]
         (if (or within-run (and own (not= "running" own)))
           own
           (or (some-> (records/loop-of (records/loop-key project (str run-id))) :status name) own)))
       (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat [:maybe [:tuple :keyword :string]] [:enum :baseline :design]
                            [:maybe :int]]
                       [:maybe :int]]}
  round-need-ms
  "What one round of a `kind` (:baseline | :design) run on `ledger` (`[project ws-id]`) needs, in
   milliseconds, before the run has finished one of its own: the shortest round the run it
   continues finished — the newest run whose judgement is on the ledger, read off its report in
   the core (`frontend/run-report`) — else `budget-ms`, what one judge launch is given. Also
   `budget-ms` when the core cannot answer: a guessed short need admits the run a doomed judge."
  [[project ws-id] kind budget-ms]
  (or (when (and project ws-id)
        (try (let [judged ({:baseline :baseline-review :design :design-decision} kind)
                   before (->> (ws/entries-of project ws-id judged) (filter :run-id) last)
                   rounds (some->> before (#(select-keys % [:run-id :within-run]))
                                   (frontend/run-report project) :rounds)]
               (some->> (seq (for [{:keys [started-at ended-at]} rounds
                                   :when (and started-at ended-at)]
                               (- (.toEpochMilli (java.time.Instant/parse (str ended-at)))
                                  (.toEpochMilli (java.time.Instant/parse (str started-at))))))
                        (apply min)))
             (catch Exception _ nil)))
      budget-ms))

(defn- unread-stale
  "The questions review run `ref` (`{:run-id :within-run}`) of `project`'s last amender put, as
   `{id reason}`, off the report it folds to in the core (`frontend/run-report`). These are read
   only when the run ended on that amendment, so no judge of the run read them after. Otherwise,
   or when the core holds no such run or cannot answer, `{}`. An amendment may be appended,
   refused or put back. In each case its :stale says a repair made a subject false, and a run
   that ends there leaves the statement where no judge reads it."
  [project ref]
  (let [id-of #(if (keyword? %) (name %) (str %))]
    (or (try (let [last-phase (->> (frontend/run-report project ref) :rounds (mapcat :phases) last)]
               (when (= "amend" (id-of (:phase last-phase)))
                 (let [why (into {} (for [[k v] (:stale-because last-phase)] [(id-of k) v]))]
                   (into {} (for [id (:stale last-phase)]
                              [(id-of id) (some-> (get why (id-of id)) str)])))))
             (catch Exception _ nil))
        {})))

(defn- inherited-stale
  "What a run's first round puts to its judge from the run before it: `unread-stale` of the newest
   other run whose `judged` judgement is on `ledger`, keyed on the ids `subject` still holds. `{}`
   past round 1, on a run repairing what it refuted, or when there is no such run. Without it, a
   subject one run's amender said was false read as settled to the next run. Its sweep then called
   it unaffected by the very repair the question was about."
  [ctx [project ws-id] judged subject]
  (or (when (and project subject (= 1 (:iter ctx)) (not (get-in ctx [:carry :under-repair])))
        (let [run-id (str (get-in ctx [:config :run-id]))
              before (->> (ws/entries-of project ws-id judged)
                          (filter :run-id) (remove #(= run-id (str (:run-id %)))) last)]
          (when before
            (not-empty (select-keys (unread-stale project (select-keys before [:run-id :within-run])) (keys (settled/subjects subject)))))))
      {}))

(defn- continues
  "The earlier runs whose judgements of this subject round 1 of run `run-id` read, as
   `[{:run-id :status}]` sorted by id: the run behind each confirmation or :owed ruling
   standing at the key (`standing`, `judge-inputs`' :standing and :owed together) and behind each refutation that `refuted-running`
   still counts (`running`, over `lineage`). A run that starts where another stopped owes a
   reader that join — its first round pairs, inherits and re-judges what those runs left, and
   the ledger's :run-id stamps are otherwise the only trace. :status is each run's own
   (`run-status`, a re-survey's off the run it is nested in), or \"unknown\" when the core
   holds no such run. Empty past round 1, where the run
   reads its own amendments, and for a run with no id."
  [project run-id iter standing running lineage]
  (when (and run-id (= 1 iter))
    (let [counted (set (keys running))
          refuters (for [j lineage
                         :when (some #(or (counted (some-> (:claim-id %) str))
                                          (counted (some-> (:check %) name)))
                                     (:findings j))]
                     j)]
      (->> (concat (vals standing) refuters)
           (filter :run-id)
           (map #(cond-> {:run-id (str (:run-id %))}
                   (:within-run %) (assoc :within-run (str (:within-run %)))))
           (remove #(= (str run-id) (:run-id %)))
           (group-by :run-id)
           (sort-by key)
           (mapv (fn [[id [ref]]] {:run-id id :status (or (run-status project ref) "unknown")}))))))

(defn- answered-ask-findings
  "The question decision `j` put to a person, as findings at the ids it was about, when a person
   answered it before the design at `n` — by writing that design themselves (`hand?`) or on the
   ledger — else nil. What carries out an answer was asked for as much as what repairs a finding.
   The question goes under :cites, which orders a retreat but never reads as a repair to be held to:
   a question offering `either …` states no repair."
  [project ws-id j n hand?]
  (when (and (seq (:asks-about j))
             (or hand? (some #(< (long (:seq j)) (long %) (long n)) (person-answers project ws-id))))
    (for [id (distinct (map (comp first clause-ref) (:asks-about j)))]
      {:claim-id id
       :claim    (str "the question at entry " (:seq j) ", which a person answered")
       :cites    [(str (:asks j))]})))

(defn- confirmed-at
  "The seqs of the judgements in `lineage` that confirmed subject `id` as `was` states it — none when
   any judgement of those words found against it, since what it gave up then answers a refutation."
  [project ws-id seq-key lineage was id]
  (let [words   (get (settled/subjects was) id)
        read-it (filter #(some-> (seq-key %) (->> (ws/entry-at-seq project ws-id))
                                 settled/subjects (get id) (= words))
                        lineage)]
    (when (and words (not-any? (fn [j] (some #(= id (some-> (:claim-id %) str)) (:findings j))) read-it))
      (not-empty (into [] (comp (filter #(some #{id} (map str (:confirmed %)))) (keep :seq)) read-it)))))

(defn- by-hand
  "What changed in `subject`, the record round 1 judges, against the entry it supersedes, when no run
   this one continued (`continued`, the `continues` rows) wrote it:
   `{:record-by :seq :after :run-id :retreats :widened}` — :record-by the run that amended it or
   :hand, :after the superseded entry, and :run-id the run whose judgement of that entry is the
   newest in `lineage` before `subject`, absent when none judged it. Nil when a continued run's
   amender wrote `subject`, whose amend phase measured it, or it supersedes nothing readable.

   Against that entry and no older one: the chain may pass through amendments of runs this one
   never read, and each is its own writer's. :retreats is what `subject` gave up, read as an amend
   phase reads it against that judgement's findings and the question of it a person answered
   (`answered-ask-findings`), each marked :by-hand, and an unasked one of a subject readings had
   confirmed with their seqs as :confirmed (`confirmed-at`). :widened is each claim it states more
   broadly. `kind` is :baseline or :design, `seq-key` how a judgement names its entry."
  [[project ws-id] kind seq-key subject continued lineage]
  (let [base (get-in subject [:supersedes :seq])]
    (when (and project ws-id base (:seq subject))
      (let [n     (:seq subject)
            row   (some #(when (= n (:seq %)) %) (:entries (ws/read-ws project ws-id)))
            by    (some-> (:amended-by row) str)
            was   (ws/entry-at-seq project ws-id base)
            j     (->> lineage
                       (filter #(and (= base (seq-key %)) (:seq %) (< (long (:seq %)) (long n))))
                       (sort-by :seq)
                       last)
            asked (into (vec (:findings j))
                        (when j (answered-ask-findings project ws-id j n (nil? by))))
            kept  (fn [r]
                    (let [id   (or (:id r) (:claim-id r))
                          seqs (when (and id (= :unasked (retreat/retreat-class r)))
                                 (confirmed-at project ws-id seq-key lineage was id))]
                      (cond-> (assoc r :by-hand true) seqs (assoc :confirmed seqs))))]
        (when (and was (not-any? #(= by (str (:run-id %))) continued))
          (cond-> {:record-by (or by :hand)
                   :seq       n
                   :after     base
                   :retreats  (mapv kept
                                    (case kind
                                      :baseline (retreat/baseline-retreats was subject nil asked)
                                      :design   (retreat/design-retreats was subject asked)))
                   :widened   (retreat/widened kind was subject (keys (settled/subjects was)))}
            (:run-id j) (assoc :run-id (str (:run-id j)))))))))

(defn- given-up-before
  "The subjects an entry on the :supersedes chain of `baseline` held and `baseline` does not, as
   `{id {:seq :next :by :text}}`: the newest entry holding it, the one that dropped it, the run that
   wrote that one or :hand, and what the subject said."
  [project ws-id baseline]
  (when (and project (:seq baseline))
    (let [rows (into {} (map (juxt :seq :amended-by)) (:entries (ws/read-ws project ws-id)))
          now  (settled/subjects baseline)]
      (loop [curr baseline, seen #{}, out {}]
        (let [prev (some->> (get-in curr [:supersedes :seq]) (ws/entry-at-seq project ws-id))]
          (if (or (nil? prev) (seen (:seq prev)))
            out
            (recur prev (conj seen (:seq prev))
                   (reduce (fn [m [id content]]
                             (if (or (contains? now id) (contains? m id))
                               m
                               (assoc m id {:seq (:seq prev) :next (:seq curr)
                                            :by (or (get rows (:seq curr)) :hand)
                                            :text (subject-text content)})))
                           out
                           ;; Prose fields, which an amender restating an older shape moves into claims.
                           (dissoc (settled/subjects prev) "shape" "composition")))))))))

(defn- unread-amendment?
  "Is the record this round reads one this run amended, with no quiet round of the run since the
   newest amendment? Settlement is per subject, so an amendment that rewrote only what no subject
   carries — the prose every check reads — leaves the record fully settled, and its one clean
   reading would end the run. Told by round and not by :seq, which a record the ledger never
   stamped does not carry. An amendment is made after its round's judgement, so a quiet round
   (`second-reading`) at a later :iter has read it."
  [ctx]
  (let [amended (keep #(when (:amended? %) (:iter %)) (:history ctx))
        read-at (get-in ctx [:carry :quiet :iter])]
    (boolean (and (seq amended) (or (nil? read-at) (<= read-at (apply max amended)))))))

(defn- read-once?
  "Would `record` have ended the run — held, proceeded, or stopped for a person — but on a first
   reading of a subject or of an amendment, so the run reads it again (`second-reading`)?"
  [record]
  (boolean (or (seq (:read-once record)) (:amendment-read-once record))))

(defn- round-label
  "What a record loop's judge round `iter` over a `kind` record names its artifacts:
   `baseline-review-round-3`, `design-decision-round-2`."
  [kind iter]
  (str (name kind) "-round-" iter))

(defn- round-log
  "Where the judge of `ctx`'s round over a `kind` record streamed, when the run has a dir."
  [ctx kind]
  (when-let [run-id (get-in ctx [:config :run-id])]
    (str (fs/path (cstate/run-dir run-id) (str (round-label kind (:iter ctx)) ".log")))))

(defn- second-reading
  "A round that would have ended the run clean on a first reading (`read-once?`). The run goes on to
   another judgement with nothing amended; the subjects it read once are not settled, so the
   next judge — the other reviewer, as every round's is (`reading-judge`) — is handed them again,
   cold — it is not told it is a second reading — and a subject it also rules sound is paired, one
   it leaves without a ruling is :unruled. What this round
   read is carried, with its ruling, for the pairing the ledger cannot give (`carried-readings`) —
   less what it declared unchecked, which a later reading has nothing to pair with — and the round
   it was read in, so an amendment is read a second time and not a third (`unread-amendment?`). Each
   carried ruling keeps whether it was a first reading — what a tool-failure unchecked after it may
   not clear (`with-readings`) — and the sites it was read at, which with the round's :trace are
   what a reader that cannot run commands is handed of it (`executed-block`).
   Bounded: each such round is the other judge's, and pairs what the one before called sound, so it
   recurs only for a subject the two keep ruling differently, and the engine's cap holds either way.

   The round goes into :history as `:quiet`, at its :iter: what the person reads of the run
   (`trajectory`) would otherwise skip it, and a proceed a second reading overturned would vanish
   from the account of how the decision was arrived at. Nothing that counts attempts or stalls
   reads a quiet entry (`raised-since`, `record-round-veto`, the engine's `unfixable`).

   Its entry keeps what the round recommended and, on an :ask, the question, so two readings that
   split — one asking, the next proceeding — read as a split there and not as two alike rounds.

   An :ask is carried too, with `at`, the entry it was appended as (`carried-ask`) — and kept
   through a later quiet round of the same record that did not ask, since nothing has answered it.
   A later one that asks carries its own, which holds the earlier's (`with-readings`), about the
   claims of both."
  [ctx subject record & [at]]
  (-> ctx
      (update :history (fnil conj [])
              (cond-> {:iter (:iter ctx) :findings [] :retreats [] :disputes [] :quiet true}
                (:recommend record)           (assoc :recommend (:recommend record))
                (and (= :ask (:recommend record)) (not (str/blank? (str (:asks record)))))
                (assoc :asks (:asks record))
                (seq (:read-once record))     (assoc :read-once (vec (:read-once record)))
                (:amendment-read-once record) (assoc :amendment-read-once true)))
      (assoc :control :next-round
             :owes-reading (cond-> {:seq (:seq subject)}
                             (seq (:read-once record))      (assoc :read-once (vec (:read-once record)))
                             (:amendment-read-once record)  (assoc :amendment true)))
      (assoc-in [:carry :quiet]
                (let [before (cond-> (carried-ask ctx subject)
                               (= :ask (:recommend record)) (ask-still-open record))
                      ask    (if (= :ask (:recommend record))
                               (cond-> {:asks  (:asks record)
                                        :weights (merge-with heavier (:weights before) (carried-weights record))
                                        :about (into [] (distinct)
                                                     (concat (into [] (comp (filter :for-person) (keep :claim-id)
                                                                            (map str))
                                                                   (:findings record))
                                                             (:about before)))}
                                 (seq (merge (:about-by before) (question-claims record)))
                                 (assoc :about-by (merge-with (comp vec distinct concat)
                                                              (:about-by before) (question-claims record)))
                                 at                        (assoc :seq at)
                                 (seq (person-checks record))
                                 (assoc :checks (vec (sort (distinct (concat (person-checks record)
                                                                             (:checks before))))))
                                 (seq (asked-about record before))
                                 (assoc :asks-about (asked-about record before))
                                 (seq (:questions record)) (assoc :questions (:questions record))
                                 (seq (:widens record))    (assoc :widens (:widens record)))
                               before)]
                  (cond-> {:seq       (:seq subject)
                           :iter      (:iter ctx)
                           :read      (merge (apply dissoc (carried-readings ctx subject)
                                                    (map :id (:unchecked record)))
                                             (let [firsts (set (:first-reading record))
                                                   at     (merge (:owed-at record) (:checked-at record))]
                                               (into {} (map (fn [[id r]]
                                                               [id (cond-> {:ruling r :judged-by (:judged-by record)}
                                                                     (firsts id)       (assoc :first-reading true)
                                                                     (seq (get at id)) (assoc :at (vec (get at id))))]))
                                                     (rulings record))))}
                    (and (:judged-by record) (round-log ctx (:format record)))
                    (assoc :trace (launch/log-of (round-log ctx (:format record)) (:judged-by record)))
                    ask (assoc :ask ask))))))

(defn- ledger-lost
  "The outcome a round answers in place of a judgement when its run's ledger resolved to nothing
   after an earlier round of the same run resolved it — `:ledger` in `:carry` — or nil. Its own
   status, because `:no-workstream` says there was never a ledger to write to, and this run had
   one: what is owed is a re-run once the session resolves again, not a workstream. A run pinned at
   start (`ledger-of`) cannot reach it."
  [ctx ledger]
  (when-let [[project ws-id] (when (nil? ledger) (get-in ctx [:carry :ledger]))]
    {:outcome :ledger-lost
     :detail  (str "this run's ledger " (name project) "/" ws-id
                   " stopped resolving from its cwd mid-run — re-run it once the session is back up")}))

(defn- stale-questions
  "The subjects the last amender named :stale, from `ctx`'s carry, as `stale-block` takes them."
  [ctx]
  (let [because (get-in ctx [:carry :stale-because])]
    (into {} (map (fn [id] [id (get because id)])) (get-in ctx [:carry :stale]))))

(defn- narrowed-to
  "`inputs` (`judge-inputs`) for a round put to its judge over `only` and nothing else: every
   other subject of `subject` not already settled named under :excluded, and every id of `only` a
   check whatever its confirmations said — taken off :settled. `inputs` unchanged when `only` is
   empty.

   The re-survey a design round starts (`resurvey-refutations`): it repairs what that round found
   wrong, and a judge handed the rest of the survey would re-verify claims no design rests on —
   the cost the design round's own premise check exists to bound.

   An exclusion is its OWN shape, never a settlement: nothing confirmed it, so no reader that
   counts settled subjects as confirmed — a confirmation overriding one (`with-readings`), a
   carried verdict, a clearance's premise record — may read it as one. It is held outside the
   judge's checks exactly where a settled subject is (`baseline-review!`'s `outside`), and
   nowhere else."
  [inputs only subject]
  (if (empty? only)
    inputs
    (let [only    (set only)
          settled (apply dissoc (or (:settled inputs) {}) only)]
      (assoc inputs
             :settled  settled
             :excluded (into (sorted-set)
                             (remove #(or (only %) (contains? settled %)))
                             (keys (settled/subjects subject)))))))

(defn- with-settled-skips
  "`record`, a round's :baseline-review or :design-decision, carrying :settled-skips — each subject
   the round withheld from its judge as settled, `{:id :settled-by}` naming the judgement that
   settled it and its :ws-id when that sits on another ledger than `ws-id` — when a judge ran in
   the round. Taken from `settled`, the same skip set the round's run report lists under :settled
   (`report/finish-phase`): [] when settlement ran and skipped nothing. `settled?` false — no ledger,
   or no subject, to settle against — and a record no judge reached this round (lost, reused from
   the ledger, or carried from an earlier review) are returned as they are."
  [record judged? settled? settled ws-id]
  (if (and judged? settled? (:format record) (not (:carried-from record)))
    (assoc record :settled-skips
           (into [] (keep (fn [[id {n :seq w :ws-id}]]
                            (when (int? n)
                              (cond-> {:id (str id) :settled-by n}
                                (and w (not= w ws-id)) (assoc :ws-id w)))))
                 (sort-by key settled)))
    record))

(defn- run-judge-stage
  [ctx subject]
  (let [{:keys [cwd code-cwd run-id reviewer]} (:config ctx)
        ;; The record this run is repairing: the one it was pointed at, then
        ;; each amendment it makes itself. Never re-read as "the latest",
        ;; which another session — or an earlier round of a different baseline —
        ;; can change underneath a run in flight. It rides in :carry because
        ;; that is the only part of the ctx that outlives a round.
        target (or (:under-repair (:carry ctx)) (:baseline (:config ctx)))
        ;; What the judge is not asked to check, read at the tree it is about to
        ;; read. From the ledger rather than this run's history, whose carry was
        ;; keyed on the id alone — and this run's own earlier reviews are on the
        ;; ledger too, at a tree that does not move within a run.
        [project ws-id :as ledger] (ledger-of (:config ctx))
        subject (or target subject)
        {:keys [listing reading]} (reading-for project (or code-cwd cwd) subject)
        ;; A re-survey's trigger (`resurvey-refutations`), while the record it refuted is the one
        ;; read: never settled, so no round can answer it without a judge, and shown that judge as
        ;; what a confirmation would overturn. Once amended, the record is not the one it refuted.
        refuted (when-not (get-in ctx [:carry :under-repair]) (:refuted (:config ctx)))
        ;; A narrowed round's alone: a question about a subject it holds outside its checks reaches
        ;; no judge of it, and its amender is not sent to repair that subject.
        only      (not-empty (set (:only (:config ctx))))
        inherited (cond-> (inherited-stale ctx ledger :baseline-review subject)
                    only (select-keys only))
        {:keys [standing single owed settled knock-ons prior excluded]}
        (-> (judge-inputs project ws-id :baseline subject reading subject run-id
                          (concat (get-in ctx [:carry :stale]) (keys refuted) (keys inherited)))
            (update :prior merge refuted)
            (narrowed-to only subject))
        stands? #(and (seq (:findings %)) (not (report/review-holds? %)))
        lost    (ledger-lost ctx ledger)
        reused  (standing-judgement ctx ledger :baseline-review :baseline-seq subject reading stands?)
        newest  (newest-judgement ledger :baseline-review :baseline-seq subject)
        again   (rejudged ctx ledger subject reading newest stands?)
        judge   (round-judge ctx reviewer again newest)
        asked   (cond reused #{} subject (owed-rulings subject (outside-checks settled excluded)))
        lineage (if (and project subject)
                  (lineage-of project ws-id :baseline-review :baseline-seq subject)
                  [])
        texts   (judged-texts project ws-id :baseline-seq)
        judged  (when-not (or lost reused)
                  (baseline-review!
                   {:cwd cwd :ledger ledger :code-cwd code-cwd :run-id run-id
                    :reviewer judge :budget (get-in ctx [:config :budget])
                    :executed (executed-readings ctx subject judge)
                    :baseline subject
                    :settled settled
                    :excluded excluded
                    :prior prior
                    :stale (merge inherited (stale-questions ctx))
                    :running (refuted-running subject lineage texts)
                    :refuted-with (refutations lineage)
                    :listing listing
                    :code-identity (:code-identity reading)
                    :subject-identities (:subject-identities reading)
                    :label (round-label :baseline-review (:iter ctx))
                    :disputes (disputes-for-judge (:history ctx) (:iter ctx) asked)}))
        record (or lost
                   reused
                   (-> (dissoc judged :tree-moved)
                       (stamp-run (:config ctx))
                       (with-readings report/review-holds?
                                      {:standing standing :single single :owed owed :settled settled :prior prior
                                       :knock-ons knock-ons
                                       :carried (carried-readings ctx subject)
                                       :held (run-held-clauses project ws-id :baseline-review run-id)
                                       :asked asked
                                       :unread-amendment? (unread-amendment? ctx)})
                       (with-settled-skips (some? judged) (boolean (and project subject)) settled ws-id)))
        ;; Read before this round's record is appended, and this round added by hand, so it is
        ;; counted exactly once whether or not the best-effort append lands. A reused review is on
        ;; the ledger already, and is not added twice.
        mine      (when-not reused [record])
        reviews   (when (:format record)
                    (into (if project (vec (ws/entries-of project ws-id :baseline-review)) []) mine))
        running   (when reviews (refuted-running subject (into lineage mine) texts))
        ifaces    (when reviews (interface-running subject (into lineage mine) texts))
        unsettled (if reviews (unsettled-findings record (unchecked-running reviews)) [])
        ;; An element is spent on its :interface's own run: its readings' refutations are no
        ;; enumeration an amender is offered a restatement for (`interface-spent`).
        enumerated (enumerated-ids nil subject)
        spent-now (spent (merge (apply dissoc running enumerated) ifaces)
                         (every-pred (into (retreat/claim-ids subject) enumerated)
                                     (judged-subjects record)))
        awaiting  (awaiting-person spent-now (check-statuses record) (:findings record))
        record    (cond-> record
                    (seq spent-now) (assoc :spent spent-now)
                    (seq awaiting)  (assoc :spent-awaiting awaiting))
        ;; An amender's :stale speaks for the one round after it.
        ctx    (merge (-> (assoc ctx :settled settled :refuted-running running
                                 :interface-running ifaces
                                 :refuted-with (refutations (into lineage mine))
                                 :spent spent-now :spent-awaiting awaiting
                                 :inherited-stale inherited)
                          (update :carry dissoc :stale :stale-because)
                          (judged-by-carry record)
                          (refuted-by-carry record)
                          (cond-> ledger (assoc-in [:carry :ledger] ledger)))
                      (when (:seq subject) {:judged-seq (:seq subject)})
                      (when-let [m (:tree-moved judged)] {:tree-moved m})
                      (when again {:rejudged again})
                      (when-let [c (seq (continues project run-id (:iter ctx) (merge owed standing) running lineage))]
                        {:continues (vec c)})
                      (when-let [h (when (and (= 1 (:iter ctx)) (not (get-in ctx [:carry :under-repair])))
                                     (by-hand ledger :baseline :baseline-seq subject
                                              (continues project run-id (:iter ctx) (merge owed standing) running lineage)
                                              lineage))]
                        {:by-hand h})
                      (when-let [k (seq (knock-on-rows knock-ons asked))] {:knock-ons (vec k)})
                      (when subject (banking asked reading record (:tree-moved judged)
                                            #(settled/grounds subject subject [%]))))
        ;; Round 1 alone measures it, and an amender of any round may undo what it was for.
        ctx    (cond-> ctx
                 (:by-hand ctx) (assoc-in [:carry :by-hand] (:by-hand ctx)))]
    (let [answer (if reused (reused-answer reused) (append! ledger record))]
      (with-appended
       (cond
        (:outcome record)
        (cond-> (assoc ctx :record record :status (:outcome record))
          (:usage-limit record) (assoc :usage-limit (:usage-limit record)))

        ;; Left open, not re-asked: the next round's judge is the other one (`stalled?` bounds it).
        (and (= :sufficient (:verdict record)) (seq (:unruled record)))
        (assoc ctx :record record :findings [] :control :next-round)

        ;; A sufficient verdict over a subject no reading can rule on is not one the run may end
        ;; on: it goes to the amender with the rest below, and is read again after.
        (and (= :sufficient (:verdict record)) (empty? unsettled) (read-once? record))
        (second-reading (assoc ctx :record record :findings []) subject record)

        (and (= :sufficient (:verdict record)) (empty? unsettled))
        (assoc ctx :record record :findings [] :control :stop :status :sufficient)

        :else
        (let [findings (->> (into (vec (:findings record)) unsettled)
                            (mapv #(assoc % :disputed-n
                                          (disputed-n (:history ctx) baseline-finding-base-key %)))
                            (raised-since baseline-finding-base-key (:iter ctx) (:history ctx)))]
          ;; Twice objected to and stated a third time. Neither side is giving
          ;; way and neither can settle it: the judge cannot be overruled by the
          ;; pass it is judging, and that pass may not amend a record it believes
          ;; is already true. That is a human's call, not another round's.
          (if (some #(>= (:disputed-n %) 2) findings)
            (assoc ctx :record record :findings findings
                   :control :escalate :status :disputed)
            (assoc ctx :record record :findings findings))))
       answer))))

(defn- dispute-endings
  "How this round ended each dispute the round before it raised, as `[{:claim :ended}]`, or nil
   when it raised none: \"re-reported\" when a finding this round handed on or asked about keys the
   same (`base-key`), \"unchecked\" when the judge declared the disputed claim unchecked, and
   \"withdrawn\" when it did neither — the judge read the objection and let the finding go. The
   last two look alike from the findings alone, which is all a report otherwise holds."
  [base-key ctx c]
  (when-let [ds (seq (raised-last-round (:history ctx) (:iter ctx)))]
    (let [now       (into #{} (map base-key) (concat (:findings c) (:asked-findings c)))
          unchecked (into #{} (keep (comp not-empty str :id)) (get-in c [:record :unchecked]))]
      (mapv (fn [{:keys [key claim]}]
              {:claim (str claim)
               :ended (cond (contains? now key) "re-reported"
                            (some #(str/includes? (pr-str key) (pr-str %)) unchecked) "unchecked"
                            :else "withdrawn")})
            ds))))

(defn- with-veto
  "`run` (a judge stage's :run), its ctx carrying `record-round-veto` over the findings it hands on
   — what the engine's :changed? reads off the same ctx and prior — as :veto, for the judge phase
   to report; and, as :disputes-ended, how the round ended each dispute the last raised
   (`dispute-endings`)."
  [base-key run]
  (fn [ctx]
    (let [c     (run ctx)
          ended (dispute-endings base-key ctx c)
          c     (cond-> c ended (assoc :disputes-ended ended))]
      (if-let [v (and (seq (:findings c)) (record-round-veto base-key c (:history ctx)))]
        (assoc c :veto v)
        c))))

(def judge-stage
  "The same read-only pass the one-shot round ran, with its verdict appended to
   the ledger exactly as before.

   Every non-verdict outcome is terminal and keeps its own name. That is the
   rule the one-shot round already held — a round that could not run must never
   read like a round that ran and found nothing — and a loop makes it matter
   more, not less: `:codex-failed` on round three of an otherwise converging run
   is not convergence.

   A sufficient verdict ends the run only over checks it ruled on. Nothing is re-asked
   within a round: what a round leaves :unruled goes to the next round's judge, and
   `stalled?` ends the run when rounds keep leaving the same things open. And only on a second reading: one
   confirming a subject no confirmation at its key preceded, or reading a record
   this run amended for the first time, is appended as :read-once or
   :amendment-read-once, holds nothing, and is judged again (`second-reading`).
   Nor over a subject it declared unchecked for the second reading running
   (`unsettled-findings`): that one is the amender's to rule on, whatever the verdict."
  {:name :judge
   :run
   (with-veto baseline-finding-base-key
     (fn [ctx]
       ;; Resolved once, so the record checked against the run's tree is the record judged.
       (let [subject (or (:under-repair (:carry ctx)) (:baseline (:config ctx))
                         (when-let [[project ws-id] (ledger-of (:config ctx))]
                           (ws/latest-entry project ws-id :baseline)))]
         (or (switched-reading ctx :baseline subject)
             (run-judge-stage ctx subject)))))})

(defn- under-repair
  "The baseline a round's amendment repairs: the one this run last amended, else the one it was
   pointed at, else the newest."
  [ctx]
  (or (:under-repair (:carry ctx))
      (:baseline (:config ctx))
      (when-let [[project ws-id] (ledger-of (:config ctx))]
        (ws/latest-entry project ws-id :baseline))))

(defn- judged-entry
  "The entry this round's judge read (`:judged-seq`), read whole, or nil when no judge named one.
   What an amend stage repairs: re-reading the newest instead would hand the amender a record
   appended while the judge ran, which may describe another tree than the one the run produced."
  [ctx]
  (when-let [n (:judged-seq ctx)]
    (when-let [[project ws-id] (ledger-of (:config ctx))]
      (ws/entry-at-seq project ws-id n))))

(defn- written-by-hand
  "The :seq of `prev`, a record on `ws-id` under repair, when a person wrote it superseding another —
   no amender's stamp on its index row (`ws/amended-seqs`) — else nil. A first record is nobody's
   rewording, so it is never counted as one."
  [project ws-id prev]
  (when (and project (:seq prev) (:supersedes prev)
             (not (contains? (ws/amended-seqs project ws-id) (:seq prev))))
    (:seq prev)))

(defn- baseline-amend-message
  "What the baseline amender is told for this round's findings against `prev`, answering into
   `out-path`."
  [ctx prev out-path]
  (let [{:keys [cwd code-cwd]} (:config ctx)
        [project ws-id] (ledger-of (:config ctx))
        check (when (and project ws-id) (amend-check-cmd project ws-id :baseline out-path))]
    (amend-prompt {:baseline  prev
                   :findings  (:findings ctx)
                   :out-path  out-path
                   :check-cmd check
                   :settled   (:settled ctx)
                   :refuted-running (:refuted-running ctx)
                   :interface-running (:interface-running ctx)
                   :refuted-with (:refuted-with ctx)
                   :inherited-stale (:inherited-stale ctx)
                   :by-hand   (written-by-hand project ws-id prev)
                   :given-up  (given-up-before project ws-id prev)
                   :edited    (get-in ctx [:carry :by-hand])
                   :stance    (stages/read-stance project)
                   :declared? (some? (design-check/design-of project (or code-cwd cwd)))})))

(defn- run-amend-stage
  [ctx]
  (let [{:keys [run-id dry-run?]} (:config ctx)]
    (if dry-run?
      (assoc ctx :control :stop :status :dry-run)
      ;; Every amender launch checks its tree is still the run's (`launch-amender!`).
      (unless-unbound
       (fn []
      (let [[project ws-id] (ledger-of (:config ctx))
            prev      (or (judged-entry ctx) (under-repair ctx))
            dir       (cstate/run-dir run-id)
            out-path  (str (fs/path dir (str "amend-round-" (:iter ctx) ".edn")))
            check-cmd (when (and project ws-id) #(amend-check-cmd project ws-id :baseline %))]
        (fs/create-dirs dir)
        ;; "The file is there" is the whole test for whether the amender
        ;; answered, so the round must start with it absent. A leftover from
        ;; an earlier run under this run-id would otherwise be read as this
        ;; round's answer and appended to the ledger as a superseding record.
        (fs/delete-if-exists out-path)
        (let [{:keys [trespass launch answer invalid renumbered] :as got}
                       ;; Read before the tree is judged, so an answer the round will not
                       ;; append is still described where the stop is.
                       (renumbered-answer!
                        ctx {:label (str "amend-round-" (:iter ctx))
                             :over prev
                             :out-path out-path
                             :check-cmd (when check-cmd (check-cmd out-path))
                             :first-message (baseline-amend-message ctx prev out-path)
                             :findings (:findings ctx)
                             :base-key baseline-finding-base-key})
              ctx      (cond-> (assoc (dissoc ctx :widened-spent)
                                :stale (vec (sort (:stale answer))) :amend-launch launch
                                :stale-because (:stale-because answer) :swept (:swept answer))
                         (amend-tree trespass out-path answer)
                         (assoc :amend-tree (amend-tree trespass out-path answer))
                         (seq (:stale answer))
                         (update :carry assoc :stale (:stale answer)
                                 :stale-because (:stale-because answer))
                         (seq renumbered)
                         (assoc :amend-renumbered renumbered))]
          (cond
            (seq (:attributed trespass))
            (trespass-stop ctx trespass out-path answer)

            (not (fs/exists? out-path))
            (unanswered-stop ctx launch)

            invalid
            (out-of-range-stop ctx got out-path)

            :else
            (let [{:keys [record disputes]} answer
                  entry  (fn [retreats amended?]
                           {:iter (:iter ctx)
                            :verdict (get-in ctx [:record :verdict])
                            ;; Whether this round repaired anything. Read after
                            ;; the run to tell an amender that stopped working
                            ;; from one that worked and was refuted anyway —
                            ;; and the terminal ctx cannot answer it, because a
                            ;; run that ends on a judgement never reaches an
                            ;; amend stage to set it.
                            :amended? (boolean amended?)
                            :findings (:findings ctx)
                            :retreats retreats
                            :disputes disputes})]
              (cond
                (nil? answer)
                (assoc ctx :control :stop :status :amend-unreadable)

                ;; Objections and no amendment is a COMPLETE answer, not an
                ;; empty one: the amender read the code and says the record is
                ;; already right. The ledger is untouched and the next round puts
                ;; the objection in front of the judge.
                (and (nil? record) (seq disputes))
                (assoc ctx :disputes disputes :retreats []
                       :history (conj (vec (:history ctx)) (entry [] false)))

                (nil? record)
                (unanswered-stop ctx launch)

                :else
                ;; The correction names what it corrects, and this round is the
                ;; only thing that knows the pair: `prev` is the record it was
                ;; asked to repair and `record` is the repair. Written rather than
                ;; derived, because taking the newest baseline instead is exactly
                ;; the recency the ledger's citations exist to refuse.
                (let [cite    #(cite-corrected :baseline prev %
                                               {:iter (:iter ctx) :run-id run-id
                                                :answered (map answered-line
                                                               (accepted (:findings ctx) answer
                                                                         baseline-finding-base-key))
                                                :resolve (fn [n] (ws/entry-at-seq project ws-id n))})
                      written (append-amendment!
                               ctx {:kind :baseline
                                    :over prev
                                    :stem (str "amend-round-" (:iter ctx))
                                    :record record
                                    :path out-path
                                    :check-cmd check-cmd
                                    :append (fn [record]
                                              (let [record (cite record)]
                                                (if-let [why (or (search-refusal
                                                                  prev record (mapcat refuted-ids (:findings ctx)))
                                                                 (tree-switch-refusal project ws-id :baseline prev record))]
                                                  {:record record :err why}
                                                  (try {:record record
                                                        :seq (ws/append-entry!
                                                               project ws-id {:kind :baseline :amended-by (str run-id)}
                                                               (pr-str (dissoc (ws/unstamp record) :surveyed-at)))}
                                                       (catch Exception e
                                                         {:record record :err (ledger-refusal e)})))))})
                      record  (:record written)]
                  (if (:status written)
                    (refused-stop ctx written disputes)
                    (let [;; Only the claims the prompt offered removal for: a reason
                          ;; given for any other drop does not make it a withdrawal.
                          offered  (merge (unsettled-claims prev (:findings ctx))
                                          (withdrawable prev (:findings ctx) (:refuted-running ctx)))
                          ;; A health observation's reason passes too: it withdraws no claim, and
                          ;; is what a dropped observation is reported with.
                          retreats (as-> (retreat/baseline-retreats
                                          prev record (select-keys (:withdrawn answer)
                                                                   (concat (keys offered) (keep :id (:health prev))))
                                          (:findings ctx)) rs
                                     (retreat/attributed rs (:findings ctx) (:swept answer) (:stale-because answer))
                                     (into rs (retreat/declared :baseline prev record (:stale-because answer) rs)))
                          ;; Stamped, not as the amender wrote it. The judge
                          ;; labels its verdict with the :seq of the record it
                          ;; read, and the design loop's re-survey hands this
                          ;; record on to be CITED by :seq — neither of which a
                          ;; record still in the shape it was written in can
                          ;; answer, since :seq is the ledger's to give.
                          stamped  (appended project ws-id (:seq written) record)
                          ctx' (assoc ctx
                                      :retreats retreats
                                      :widened-spent (retreat/widened
                                                      :baseline prev record
                                                      (keys (withdrawable prev (:findings ctx) (:refuted-running ctx))))
                                      :disputes disputes
                                      :amend-refusals (:refusals written)
                                      :amend-delta (subject-delta prev record)
                                      :unswept (unswept (subject-delta prev record) (:swept answer) (:stale answer))
                                      :growth (retreat/growth (or (get-in ctx [:carry :as-authored]) prev) record)
                                      :record-size (count (pr-str (ws/unstamp record)))
                                      ;; The entry the amendment became, which a design run's
                                      ;; re-survey reports among what its nested loop did.
                                      :history (conj (vec (:history ctx))
                                                     (assoc (entry retreats true) :appended-seq (:seq written))))]
                      ;; :as-authored is set once and never overwritten — it is
                      ;; the record the RUN started from, which is what growth
                      ;; is measured against. Set here rather than at run start
                      ;; because this is the first place that has it, and
                      ;; `prev` on the first round is exactly it.
                      (-> (assoc ctx' :amended? true)
                          (update :carry #(-> (or % {})
                                              (assoc :under-repair stamped :growth (:growth ctx'))
                                              (update :as-authored (fn [x] (or x prev)))))
                          (cond-> (not (baseline-round-worth-running? record))
                            (assoc :control :stop :status :retreated))))))))))))))))

(def amend-stage
  "Correct the baseline, then measure what the correction cost.

   Three things are checked after the amender exits, and they are three
   different failures:

     the pass wrote code, which no record loop may do — a path that moved while it
       ran and that its own writes reached (`stages/amender-trespass`). A path
       somebody else moved in a live worktree is reported, not held against it.
       Terminal, and loud: whatever it wrote is still there for a human, and the
       stop names it and the answer that was not appended.
     no usable record came back — the ledger untouched. An answer whose repair lies in
       canvas/ alone is no such case: its declaration edit is kept, under the gates an
       amendment's declaration meets, and the next round judges it beside the record
       as it stands. Otherwise terminal under one of three statuses
       (`unanswered-stop`): :amend-noop when the amender's agent completed with nothing
       moved and nothing objected, mirroring the diff loop's :fix-noop,
       :amend-launch-failed when it never completed, as the diff loop's
       :fix-launch-failed is, and :usage-limited when the account refused it.
     the record came back smaller — reported always, and terminal when it fell
       below the point its own round would still run. That last one is the whole
       reason this stage measures rather than trusts: a loop that converges by
       deleting what it was asked to defend would otherwise report success."
  {:name :amend
   :run
   run-amend-stage})

(def baseline-pipeline
  "judge -> amend. No warden, no fix: nothing here touches the working copy."
  [judge-stage amend-stage])

;; ── The design round as a loop ──────────────────────────────────────────────
;;
;; Same two stages and the same appeal channel, over a different record and with
;; one addition the baseline loop has no use for: this round can conclude that
;; the BASELINE is wrong rather than the design, and when it does the repair is a
;; different loop. So :resurvey descends into the baseline pipeline and comes
;; back, which is what makes the pair a state machine rather than two loops that
;; happen to share an engine.
;;
;; The terminal state is an escalation, not a convergence. That is not a
;; limitation — it is the round's whole purpose: everything derivable is derived
;; so that what reaches a human is only the judgement that cannot be.

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  broken-checks
  "The derivations that failed — the design round's findings, at the granularity
   the round can actually decide at.

   The prose findings say more, but they quote the record and so are rewritten
   by every amendment. The check vocabulary is four closed values that no
   amendment can move, which is what a stall detector and an appeal both need."
  [record]
  (vec (filter #(= :broken (:status %)) (:checks record))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  underivable-checks
  "The derivations the round could not make at all.

   Never findings, and the distinction is the reason :status has three values.
   A check with no yardstick — nido's own work has no stance document, so
   relation-honest has nothing to check against — is not a defect in the record,
   and an amender told to fix one would amend a true record until the complaint
   went away."
  [record]
  (vec (filter #(= :underivable (:status %)) (:checks record))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  design-finding-base-key
  "What tells one design finding from another across rounds: the check that broke, and the claim
   ids the round's findings name. Both are handles no amendment can move — a check is one of four
   closed values, a claim id is stable across amendments — so a check broken against one claim
   and then against another is two findings rather than a stalled loop, and the same claim found
   again under the same check is one.

   A finding that shows a check broken is carried under that check, which holds the claim ids of
   every finding naming it, as `:claim-ids` — never a claim another check was broken against, whose
   withdrawal would otherwise move this finding's identity and reset its disputes. Order and
   repetition among them mean nothing.

   A finding may break NONE of the four — a record that contradicts itself or a claim it rests on
   is a defect under no derivation — and such a finding is carried under no check, so the claim it
   is about is the whole of its identity. That is why nil is a legal check here rather than an
   accident: a record whose only defect is check-less would otherwise have no handle at all, and a
   finding with no handle cannot be disputed, counted as stalled, or given up on. A finding filed
   under a check the same decision ruled held broke none of the four either, and is carried the
   same way (`claim-finding?`).

   A finding naming NO claim — a goal the record does not serve is about a commitment it never
   made — is told apart by the code it cites, as `baseline-finding-base-key` falls back: its
   :evidence, else its :cites. On the check alone every such finding would share one handle:
   unrelated defects would pool their disputes and their give-up count, and two rounds whose only
   findings are different goal gaps would read as a stall.

   A claim whose canvas/ declaration states something else (`drifted-statements`) is marked apart
   from a refutation of it: it cites
   nothing and points at no site, so `record-round-veto` can never read it as moved, and under the
   claim's id alone it would repeat whatever refuted that claim last round and end the run on its
   first appearance, before the amender had the one round its repair takes."
  [c]
  (let [ids (vec (sort (distinct (:claim-ids c))))]
    (cond-> [:check (:check c) :claims ids]
      (:drift c) (conj :drift true)
      (and (empty? ids) (seq (:evidence c))) (conj :evidence (vec (sort (distinct (:evidence c)))))
      (and (empty? ids) (empty? (:evidence c)) (seq (:cites c))) (conj :cites (vec (sort (distinct (:cites c))))))))
(def design-finding-key (dispute-aware design-finding-base-key))

(defn ^{:malli/schema [:=> [:cat :map :any] :boolean]}
  design-round-changed?
  "`record-round-changed?` for the design loop."
  [ctx prior]
  (record-round-changed? design-finding-base-key ctx prior))

(defn- design-finding-label
  "What to call one of a round's findings in a line a person or an amender reads.

   The check it broke, when it broke one — four closed values, and the vocabulary the whole round
   is conducted in. A finding that broke none is named by the claim it is about, which is the only
   handle it has; one about no single claim has nothing left but the record itself."
  [{:keys [check claim-ids]}]
  (cond
    check           (name check)
    (seq claim-ids) (str/join ", " claim-ids)
    :else           "the record"))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  trajectory
  "The run, as the human reading the escalated decision needs it. Rounds that
   found nothing and gave up nothing are still listed: a round that passed
   quietly is evidence about the ones that did not. A `:quiet` round — one that
   would have ended the run on a first reading and read again instead — is
   listed as that, with what it recommended and what it asked: readings that
   split on whether to ask are what the person is weighing. Each is numbered by the run's round (:iter), so a decision's
   account and the report's rounds name the same round by the same number; a
   history entry from before entries carried one is numbered by position."
  [history]
  (vec (map-indexed
        (fn [i {:keys [iter findings asked retreats disputes amended? quiet recommend asks]}]
          (cond-> {:round (or iter (inc i))}
            quiet (assoc :quiet true)
            (and quiet recommend) (assoc :recommend (name recommend))
            (and quiet (not (str/blank? (str asks)))) (assoc :asks asks)
            (seq findings) (assoc :found (mapv design-finding-label findings))
            (seq asked) (assoc :asked (mapv design-finding-label asked))
            (some? amended?) (assoc :amended (boolean amended?))
            (seq retreats) (assoc :weakened (mapv retreat/line retreats))
            (seq disputes) (assoc :disputed (mapv :claim disputes))))
        history)))

(def ^:private judge-outcomes
  "The outcomes only a LAUNCHED judge yields: it exited non-zero, wrote no answer, crashed the
   round, answered unusably, answered over code that moved under it, or was killed on its budget
   or with the run's review claim. Every other outcome is a round stopped before a judge — no
   ledger, no record, nothing checkable, a subject or a
   declaration it could not resolve, a premise `standing` refused, or a judge its vendor would not
   run (`:reviewer-unavailable`), which read nothing and is a quota or a credential rather than
   loop behaviour.

   Listed this way round because the other list is the open one. Every new reason `standing` grows
   for refusing a premise is one more outcome reached without a judge, and a deny-list that did not
   name it counted the refused run as judged and spent an analysis session on it."
  #{"codex-failed" "no-output" "round-crashed" "unusable-answer" "code-moved" "timed-out"
    "claim-lapsed"})

(defn- judge-launched?
  "Whether a judge phase launched a judge: it reached a verdict no judge was carried from and took
   no earlier run's judgement as its own (:reused-seq), it carries no outcome — a design round's
   judgement is not folded as a verdict — or its outcome is one of `judge-outcomes`."
  [ph]
  (let [outcome (some-> (:outcome ph) name)]
    (boolean (and (nil? (:carried-from ph)) (nil? (:reused-seq ph))
                  (or (:verdict ph) (nil? outcome) (judge-outcomes outcome))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :int]}
  judges-launched
  "How many of a record run's rounds launched a judge, read off the run's report — see
   `judge-launched?`. Zero means the run judged nothing, whatever status it ended in."
  [report]
  (count (for [round (:rounds report)
               ph    (:phases round)
               :when (= "judge" (some-> (:phase ph) name))
               :when (judge-launched? ph)]
           ph)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :int]}
  rounds-judged
  "How many of a record run's rounds a judge it launched JUDGED: `judge-launched?`, and a verdict or a
   design recommendation was parsed from it. Never more than `judges-launched`; the difference is
   the judges that ran and left no judgement — a codex failure, an answer nothing could read."
  [report]
  (count (for [round (:rounds report)
               ph    (:phases round)
               :when (= "judge" (some-> (:phase ph) name))
               :when (judge-launched? ph)
               :when (or (:verdict ph) (:recommend ph))]
           ph)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :map]]}
  judgements-unappended
  "Each round of a record run's report whose judge JUDGED (`rounds-judged`) and whose judgement is on
   no ledger entry — neither :appended-seq nor :reused-seq — as `{:round n}`, with `:why`, the
   ledger's message, when the round kept its refusal (:append-refused). Read only of a run that had
   a ledger to write to: a dry run's or a ledgerless run's judgements are all unappended, and none
   was refused."
  [report]
  (vec (for [round (:rounds report)
             ph    (:phases round)
             :when (= "judge" (some-> (:phase ph) name))
             :when (judge-launched? ph)
             :when (or (:verdict ph) (:recommend ph))
             :when (not (or (:appended-seq ph) (:reused-seq ph)))]
         (cond-> {:round (:round round)}
           (get-in ph [:append-refused :message]) (assoc :why (get-in ph [:append-refused :message]))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :map]]}
  unreadable-rounds
  "Each round of a record run's report whose confirmations could not settle because its tree had no
   identity, as `{:round n :why <the judge phase's :identity-unreadable>}` — read off the report, so
   a finished run's headline says it as the run did. Empty for a run every round of which could
   bank, or whose unbankable rounds confirmed nothing."
  [report]
  (vec (for [round (:rounds report)
             ph    (:phases round)
             :when (= "judge" (some-> (:phase ph) name))
             :when (:identity-unreadable ph)]
         {:round (:round round) :why (:identity-unreadable ph)})))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :int]]}
  moved-rounds
  "Each round of a record run's report whose tree moved while its judge read it — both identities
   read, and different — by number, in order: the judge read a tree under construction. Empty for a
   run none of whose judges saw its tree move."
  [report]
  (vec (distinct (for [round (:rounds report)
                       ph    (:phases round)
                       :when (= "judge" (some-> (:phase ph) name))
                       :when (and (:code-identity-before ph) (:code-identity-after ph))]
                   (:round round)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :int]]}
  readable-from
  "The first round of a record run's report after its last `unreadable-rounds` round whose judge read
   a tree identity, or nil — when no round was unreadable, or none after it read one. An unreadable
   round's reason says no round can settle until the tree is read, which is false of the run once a
   later round has read it."
  [report]
  (when-let [last-bad (:round (peek (unreadable-rounds report)))]
    (first (for [round (:rounds report)
                 :when (> (long (or (:round round) 0)) (long last-bad))
                 ph    (:phases round)
                 :when (and (= "judge" (some-> (:phase ph) name)) (:code-identity ph))]
             (:round round)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :map]}
  continued
  "What a record run's report says it continued of earlier readings and runs, read off its judge
   phases so a finished run's headline says it as the run did:
   :paired, per entry whose single confirmations or :owed rulings this run's readings completed, `{seq [id ...]}`
   over every round; :contradicted, each read-once confirmation a round denied, `[{:id :seq}]`;
   :continues, round 1's `[{:run-id :status}]`; and :by-hand, what round 1's record changed against
   the one it supersedes when those runs did not write it (`by-hand`). Each absent when the run did none of it."
  [report]
  (let [judges (for [round (:rounds report)
                     ph    (:phases round)
                     :when (= "judge" (some-> (:phase ph) name))]
                 ph)
        paired (reduce (fn [m {:keys [id] n :seq}] (update m n (fnil conj []) id))
                       (sorted-map)
                       (mapcat :paired-with judges))
        denied (vec (for [{:keys [id] n :seq} (mapcat :contradicts-read-once judges)] {:id id :seq n}))
        runs   (vec (mapcat :continues judges))
        hand   (some :by-hand judges)]
    (cond-> {}
      (seq paired) (assoc :paired paired)
      (seq denied) (assoc :contradicted denied)
      (seq runs)   (assoc :continues runs)
      hand         (assoc :by-hand hand))))

(defn- supersedes-reaches?
  "Whether `entry`'s :supersedes chain on the ledger reaches the entry at `seq-n`. Every link
   names an older entry, so a link that does not — or names nothing readable — ends the walk
   at no rather than looping."
  [project ws-id entry seq-n]
  (loop [e entry]
    (let [n (get-in e [:supersedes :seq])]
      (cond
        (nil? n)                            false
        (= (long n) (long seq-n))           true
        (>= (long n) (long (or (:seq e) 0))) false
        :else                               (recur (ws/entry-at-seq project ws-id n))))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId [:maybe :map]] [:maybe :string]]}
  baseline-revision
  "The revision `baseline` describes: the :surveyed-at it carries or, carrying none, the one the
   baseline its :supersedes cites names, followed down the chain — a baseline derived from another
   (an amender's, a fork's) carries none of its own and names its source's. nil when nothing in the
   chain names one: a survey written before baselines were stamped."
  [project ws-id baseline]
  (loop [b baseline seen #{}]
    (when b
      (or (:surveyed-at b)
          (let [n (get-in b [:supersedes :seq])]
            (when (and n (not (seen n)))
              (let [e (ws/entry-at-seq project ws-id n)]
                (when (= :baseline (:format e))
                  (recur e (conj seen n))))))))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:tuple :keyword :string]] [:enum :baseline :design] [:maybe :map]]
                       [:maybe :string]]}
  surveyed-revision
  "The revision a `kind` round over `ledger` judges its record at (`nido.review.tree/reading`):
   for a baseline round the baseline's (`named`, else the newest), for a design round the
   baseline the newest design cites. nil when the ledger is unresolved, holds no such record, or
   the record names none (`baseline-revision`)."
  [[project ws-id] kind named]
  (when project
    (let [subject  (or named (if (= :design kind)
                               (newest-design project ws-id)
                               (ws/latest-entry project ws-id :baseline)))
          baseline (if (= :design kind) (stages/cited-baseline [project ws-id] subject) subject)]
      (baseline-revision project ws-id baseline))))

(defn- tree-switch-refusal
  "Why `record`, a `kind` amendment of `prev`, may not be appended mid-run: the revision it would
   be judged at (`baseline-revision` of the baseline it names, as appended without :surveyed-at, or
   for a design of the baseline it cites) is not the one `prev`'s is — the tree this run chose
   once, before its first round, and which every later judge and amender reads. nil when they
   agree."
  [project ws-id kind prev record]
  (when project
    (let [at     (fn [r] (baseline-revision project ws-id
                                            (if (= :design kind)
                                              (stages/cited-baseline [project ws-id] r)
                                              r)))
          before (at prev)
          after  (at (cond-> record (= :baseline kind) (dissoc :surveyed-at)))]
      (when (not= before after)
        (str "your amendment would be judged at " (or after "main's fork point (no surveyed revision)")
             " but this run reads " (or before "main's fork point (no surveyed revision)")
             (if (= :design kind)
               (str ": its :baseline cites " (pr-str (:baseline record))
                    " — cite the baseline the record you correct cites")
               (str ": its :supersedes cites " (pr-str (select-keys (:supersedes record) [:seq]))
                    " — cite entry " (:seq prev) ", the record you correct"))
             ", or start a new run over the other record")))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:tuple :keyword :string]] [:enum :baseline :design]
                            [:maybe :map]]
                       [:maybe :map]]}
  subject-at-start
  "What a `kind` record run is about to judge, relative to `ledger` as it starts — nil when the
   ledger is unresolved or holds no entry of that kind. `named` is the entry the caller pointed
   the run at, or nil for the newest.

   :seq is the subject; :named? whether the caller chose it; :newest-at-start the newest entry
   of that kind as the run began, which a named run may have been pointed past. When it was,
   :skipped names that entry and whether its :supersedes chain reaches the subject — judging the
   subject then forks the lineage, leaving the newer entry with no review naming it, which is
   the fact nothing in the run's rounds otherwise records. A newer entry of another area is a
   neighbour, not a skip, and the flag says which.

   For a baseline, :premise is the standing design's citation — the newest :design record and
   the baseline :seq it names — with :moved? when the subject is newer than what it cites: the
   design was decided on a reading this run is no longer judging, so its re-citation or
   re-survey is owed rather than implied. Absent when no design stands or it cites nothing.

   Read ONCE, before round 1. An unnamed run re-reads the newest entry each round; this says
   what it started on."
  [[project ws-id] kind named]
  (when project
    (let [newest  (if (= :design kind) (newest-design project ws-id) (ws/latest-entry project ws-id kind))
          subject (or named newest)]
      (when (:seq subject)
        (let [s      (long (:seq subject))
              n      (long (or (:seq newest) s))
              design (when (= :baseline kind) (newest-design project ws-id))
              cites  (get-in design [:baseline :seq])]
          (cond-> {:seq s :named? (some? named) :newest-at-start n}
            (> n s) (assoc :skipped {:seq n
                                     :supersedes-subject? (supersedes-reaches? project ws-id newest s)})
            cites   (assoc :premise (cond-> {:design-seq (:seq design) :cites (long cites)}
                                      (> s (long cites)) (assoc :moved? true)))))))))

(defn- tally
  "Per key, in how many of `rounds` it was broken, in how many it was the only thing broken, and
   whether it was broken in the last of them. `rounds` is each round's set of broken keys, in order.
   `asked`, when given, is each round's set of keys it asked a person about, which may also be broken
   in that round, and a key asked in any round also carries :asked, how many, and :asked-at-end,
   whether in the last: outstanding at the end, as a broken one is, but the person's to answer."
  ([rounds] (tally rounds nil))
  ([rounds asked]
   (let [ks (into (sorted-set) cat (concat rounds asked))
         end (or (last rounds) #{})
         asked-end (or (last asked) #{})]
     (into (sorted-map)
           (for [k ks
                 :let [n (count (filter #(contains? % k) asked))]]
             [k (cond-> {:broken (count (filter #(contains? % k) rounds))
                         :alone  (count (filter #(= #{k} %) rounds))
                         :at-end (contains? end k)}
                  (pos? n) (assoc :asked n :asked-at-end (contains? asked-end k)))])))))

(defn- check-statuses
  "Each check a design decision derived, by name, with its status in either era's shape — :status on
   a current one, :held? on one from before the third outcome existed."
  [decision]
  (into {} (map (fn [{:keys [check status held?]}]
                  [check (cond status        status
                               (false? held?) :broken
                               :else          :held)]))
        (:checks decision)))

(defn- claim-finding?
  "Whether one of a design decision's findings is carried under the claim it is about rather than
   under a check. `statuses` is the decision's `check-statuses`.

   True when the finding names no check, or names one the same decision ruled held: either way it
   broke none of the four, and the check it names — if any — is the judge filing a defect under a
   derivation it then passed. Read off the decision's own statuses and not off the name, because a
   finding dropped for naming a held check is still repaired by the amender, which is handed the
   judge's raw findings, and a repair nobody counted is invisible to the report, the figures and
   every stall and dispute identity. False under a broken check, which carries it, and under an
   underivable one, which has no yardstick for an amender to answer to."
  [statuses {:keys [check]}]
  (not (#{:broken :underivable} (get statuses check))))

(defn- for-person?
  "Whether `f`, a finding a design round hands on from `decision` — a broken check, or a finding
   carried under its claim (`claim-finding?`) — is a person's to answer rather than an amender's to
   repair. A broken check is the person's when at least one finding is filed under it and every one
   is. One with none filed is the amender's: its :note is the defect, and withheld from the amender
   it reaches neither the amender nor the asks."
  [decision f]
  (if (:status f)
    (let [filed (filter #(= (:check f) (:check %)) (:findings decision))]
      (boolean (and (seq filed) (every? :for-person filed))))
    (boolean (:for-person f))))

(defn- asks-only?
  "Whether `decision` stops for a person with nothing an amender could repair first: it recommends
   :ask and every broken check and claim finding is the person's (`for-person?`). Such a round ends
   the run as a proceed does, so it rests on two readings as a proceed does (`with-readings`)."
  [decision]
  (let [statuses (check-statuses decision)]
    (and (= :ask (:recommend decision))
         (every? #(for-person? decision %)
                 (concat (broken-checks decision)
                         (filter #(claim-finding? statuses %) (:findings decision)))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  outstanding
  "What one design decision leaves open, split by whose it is to close:
   `{:broken #{key} :asked #{key}}`, each key `[:check c]` or `[:claim id]`.

   :broken is the amender's: each broken check, and each claim found against under none of the four
   derivations (`claim-finding?`) by its id, or \"the record\" for one naming none. :asked is the
   person's, and only on an :ask — what the question is about, so not a defect that went unrepaired:
   a broken check or a claim finding that is theirs (`for-person?`), and every underivable check,
   which an :ask carries because nothing else can derive it. A claim-less finding for the person is
   in neither: it is the ask itself, which `:asks` says and a subject key cannot."
  [decision]
  (let [statuses (check-statuses decision)
        person?  (if (= :ask (:recommend decision)) #(for-person? decision %) (constantly false))
        claims   (filter #(claim-finding? statuses %) (:findings decision))
        claim-of (fn [f] [:claim (or (not-empty (str (:claim-id f))) "the record")])]
    {:broken (-> #{}
                 (into (comp (remove person?) (map (fn [c] [:check (:check c)]))) (broken-checks decision))
                 (into (comp (remove person?) (map claim-of)) claims))
     :asked  (-> #{}
                 (into (comp (filter person?) (map (fn [c] [:check (:check c)]))) (broken-checks decision))
                 (into (comp (filter person?) (filter (comp not-empty str :claim-id)) (map claim-of)) claims)
                 (into (when (= :ask (:recommend decision))
                         (map (fn [c] [:check (:check c)]) (underivable-checks decision)))))}))

(defn- relation-flips
  "Per baseline id, how often `decisions` — one run's, in ledger order — ruled it the other way from
   the decision before: `{id {:stands->breaks n :breaks->stands n}}`, ids never flipped absent. Read
   as the judge ruled, so a reversal the round did not take (:relation-reversals) still counts: it
   is the judge's variance being measured, not what :breaks was held to."
  [decisions]
  (let [said (fn [d] (merge (into {} (map (juxt :id :ruling)) (:relation-rulings d))
                            (into {} (map (juxt :id :ruling)) (:relation-reversals d))))]
    (->> (map said decisions)
         (partition 2 1)
         (mapcat (fn [[before after]]
                   (for [[id r] after
                         :let [b (get before id)]
                         :when (and b (not= b r))]
                     [id (keyword (str (name b) "->" (name r)))])))
         (reduce (fn [acc [id k]] (update-in acc [id k] (fnil inc 0))) (sorted-map)))))

(defn- ruled-otherwise
  "Per key, how often a judgement of `judgements` — one run's, in ledger order — ruled it otherwise
   than the judgement before it of the same record at the same tree: `{k {:was->now n}}`, keys never
   flipped absent. `ruled` is a judgement's `{k ruling}`. Two judgements are of one record at one
   tree when they share kind, judged seq and :code-identity; a judgement with no :code-identity read
   no one tree, and is compared with nothing."
  [ruled judgements]
  (->> (vals (group-by (juxt :format :baseline-seq :design-seq) judgements))
       (mapcat #(partition 2 1 %))
       (filter (fn [[a b]] (and (:code-identity a) (= (:code-identity a) (:code-identity b)))))
       (mapcat (fn [[a b]]
                 (let [was (ruled a)]
                   (for [[k now] (ruled b)
                         :let [w (get was k)]
                         :when (and w (not= w now))]
                     [k (keyword (str (name w) "->" (name now)))]))))
       (reduce (fn [acc [k f]] (update-in acc [k f] (fnil inc 0))) (sorted-map))))

(defn- reading-flips
  "Per subject, how often `judgements` — one run's, in ledger order — ruled it holds where the
   judgement before it of the same record at the same tree ruled it owed, or the reverse
   (`ruled-otherwise`):
   `{id {:holds->owed n :owed->holds n}}`. Read as the judge ruled, so a flip counts whether or not
   the round paired anything over it: it is the judge's variance on at_this_tree being measured,
   which :unpaired records only where a pairing was at stake."
  [judgements]
  (ruled-otherwise rulings judgements))

(defn- check-flips
  "Per derived check, how often a design decision of `decisions` ruled it otherwise than the
   decision before it of the same record at the same tree (`ruled-otherwise`):
   `{check {:held->broken n :broken->held n …}}`. A check held three times and broken on the fourth
   reading of one record at one tree is the judge's variance, which a bare :broken 1 cannot tell
   from a defect an amendment introduced.

   A check broken only to carry a person's question (`for-person?`) is no ruling here. The next
   round can file the same question under no check and derive the check held, and counting that
   as broken->held would make one question, asked twice, look like the judge changing its mind."
  [decisions]
  (ruled-otherwise (fn [d]
                     (into {} (remove (fn [[c s]] (and (= :broken s) (for-person? d {:status s :check c}))))
                           (check-statuses d)))
                   decisions))

(defn- readings-of
  "Each subject `judgement` ruled on, with how: `[[id ruling] ...]`, ruling :confirmed, :owed,
   :refuted or :unchecked. A subject it refuted and also ruled otherwise is refuted: the finding is
   the stronger word."
  [judgement]
  (let [refuted (set (mapcat refuted-ids (:findings judgement)))]
    (->> (concat (map vector (:confirmed judgement) (repeat :confirmed))
                 (map vector (:owed judgement) (repeat :owed))
                 (map (juxt :id (constantly :unchecked)) (:unchecked judgement)))
         (remove (comp refuted first))
         (concat (map vector refuted (repeat :refuted)))
         (into (sorted-map))
         seq)))

(def ^:private reading-letter {:confirmed "C" :owed "O" :refuted "F" :unchecked "U"})

(defn- reading-sequences
  "Per subject, every ruling `judgements` — one run's, oldest first — gave it, as letters joined by
   commas (`reading-letter`): `{id \"C,O,F,U\"}`. Per-subject totals cannot show a subject read six
   times running; this can."
  [judgements]
  (reduce (fn [acc j]
            (reduce (fn [a [id r]] (update a id #(str (when % (str % ",")) (reading-letter r))))
                    acc (readings-of j)))
          (sorted-map) judgements))

(defn- reading-variance
  "What `judgements` — one run's, oldest first — say about how far a confirmation can be trusted,
   comparing each reading of a subject with the earlier ones of the same text. `texts` gives the
   subjects of the record a judgement read (`settled/subjects`), or nil when it cannot be read back;
   a judgement it gives none for, or one that read no single tree, is compared with nothing.

     :refuted-after {id [n ...]}  per refutation preceded by sound readings (confirmed or owed) of
                                   the identical text at the same tree since the subject was last
                                   refuted, how many there were
     :overturned    {id n}        refutations of text an earlier judgement of the run confirmed, at
                                   any tree
     :text-splits   {id n}        readings that ruled sound where the last reading of the same text
                                   at the same tree refuted, or the reverse
     :flip-rate     {:flips n :pairs m}  of every reading with an earlier one of the same text at the
                                   same tree, both sound or refuted, how many disagreed with it
     :would-settle-refuted {id n}  refutations of text that two consecutive confirmations at the
                                   same tree, by independent judges and each saying where it read
                                   it, had already paired: what settling after two readings would
                                   have skipped, had nothing the subject sits beside moved
     :overturned-unchanged {id n}  of :overturned, those of the text the run first read the subject
                                   in: a confirmation of words no amendment touched, overturned

   Keyed on the subject's own text rather than on settlement's key, because what is measured is the
   judge reading words it read before: a split there is the judge disagreeing with itself, whatever
   a sibling's amendment did to settlement in between. That is also why :would-settle-refuted is
   the question settlement's rule has to answer — a key a sibling moved hid the pair from
   settlement, not from the judge. Unchecked readings rule on nothing, and are left out of every
   measure but the pairing, which an unchecked or owed reading ends as it ends settlement's."
  [judgements texts]
  (let [sound? #{:confirmed :owed}
        step (fn [acc j]
               (let [subjects (texts j)
                     tree     (:code-identity j)
                     judge    (:judged-by j)
                     banked   (settled/checked-confirmations j)]
                 (if-not subjects
                   acc
                   (reduce
                    (fn [{:keys [last-at since confirmed banked-by paired first-text] :as a} [id r]]
                      (let [text (get subjects id)
                            k    [id text tree]
                            prev (when tree (get last-at k))
                            flip (and prev (not= (sound? prev) (sound? r)))
                            a    (cond-> (update a :first-text #(if (contains? % id) % (assoc % id text)))
                                   (and tree (= :confirmed r) (banked id))
                                   (-> (assoc-in [:banked-by k] judge)
                                       (cond-> (and (contains? banked-by k)
                                                    (settled/independent? (get banked-by k) judge))
                                         (update :paired conj k)))
                                   (and tree (#{:owed :unchecked :refuted} r))
                                   (-> (update :banked-by dissoc k) (update :paired disj k)))]
                        (if (= :unchecked r)
                          a
                          (cond-> (assoc-in a [:last-at k] r)
                            (and (= :refuted r) (contains? paired k))
                            (update-in [:would-settle-refuted id] (fnil inc 0))
                            (and (= :refuted r) (contains? confirmed [id text])
                                 (= text (get first-text id text)))
                            (update-in [:overturned-unchanged id] (fnil inc 0))
                            (and tree prev)                  (update-in [:flip-rate :pairs] inc)
                            flip                             (update-in [:flip-rate :flips] inc)
                            flip                             (update-in [:text-splits id] (fnil inc 0))
                            (and (= :refuted r) (pos? (get since k 0)))
                            (update-in [:refuted-after id] (fnil conj []) (get since k))
                            (and (= :refuted r) (contains? confirmed [id text]))
                            (update-in [:overturned id] (fnil inc 0))
                            (= :refuted r)                   (update :since #(into {} (remove (fn [[[i]]] (= i id))) %))
                            (and tree (sound? r))            (update-in [:since k] (fnil inc 0))
                            (= :confirmed r)                 (update :confirmed conj [id text])))))
                    acc (readings-of j)))))
        out  (reduce step {:last-at {} :since {} :confirmed #{} :flip-rate {:flips 0 :pairs 0}
                           :banked-by {} :paired #{} :first-text {}}
                     judgements)]
    (cond-> {}
      (seq (:would-settle-refuted out))  (assoc :would-settle-refuted (into (sorted-map) (:would-settle-refuted out)))
      (seq (:overturned-unchanged out))  (assoc :overturned-unchanged (into (sorted-map) (:overturned-unchanged out)))
      (seq (:refuted-after out))         (assoc :refuted-after (into (sorted-map) (:refuted-after out)))
      (seq (:overturned out))            (assoc :overturned (into (sorted-map) (:overturned out)))
      (seq (:text-splits out))           (assoc :text-splits (into (sorted-map) (:text-splits out)))
      (pos? (get-in out [:flip-rate :pairs])) (assoc :flip-rate (:flip-rate out)))))

(defn- clause-flip-rate
  "Of every clause ruling in `judgements` — one run's, oldest first — with an earlier ruling of the
   same clause in the same words at the same tree (`:clause-readings`), how many disagreed with the
   last one: `{:flips n :pairs m}`, or nil when no clause was ruled twice. The claim series cannot
   see these: a subject with a false clause is refuted whichever clause it was, so a clause held
   and then ruled false beside another that went the other way reads as F,F."
  [judgements]
  (let [out (reduce (fn [acc {tree :code-identity :keys [clause-readings]}]
                      (if-not tree
                        acc
                        (reduce-kv (fn [a k {:keys [ruling text]}]
                                     (let [at   [k text tree]
                                           prev (get-in a [:last at])]
                                       (cond-> (assoc-in a [:last at] ruling)
                                         prev                   (update :pairs inc)
                                         (and prev (not= prev ruling)) (update :flips inc))))
                                   acc clause-readings)))
                    {:last {} :flips 0 :pairs 0}
                    judgements)]
    (when (pos? (:pairs out)) (select-keys out [:flips :pairs]))))

(defn- overturned-by
  "Which judge held what another then refuted, in `judgements` — one run's, oldest first — so a
   pairing in which one judge's sound readings are the other's refutations shows across runs, which
   the per-subject counts cannot say. `texts` is as `reading-variance` takes it, or nil.

     :overturned-by {{:held-by a :refuted-by b} {measure n}}
       :splits                  refutations of a subject the reading before of the same record at
                                the same tree held or owed (`:splits`)
       :text-splits             refutations of a subject's text the last reading of it at the same
                                tree ruled sound (`reading-variance`'s, held-then-refuted only)
       :clause-splits           clauses ruled false that the last ruling of the same words at the
                                same tree held (`clause-flip-rate`'s, held-then-refuted only)
       :contradicted-clauses    clauses ruled false that the run had held in the same words
                                (`:contradicts-held-clause`), the holder the entry it names
       :interface-clause-splits, :interface-contradicted   of the two clause counts, the clauses of
                                an :interface — where a judge can hold a list by finding each member
                                it names and never ask whether it is complete
     :flip-rate-by  {{:first a :then b} {:flips n :pairs m}}  :flip-rate per ordered pair of judges,
                                so a split count can be read against how often the pair met

   A judge is `judge-name` of its :judged-by, \"unrecorded\" where none was kept. A split recorded
   before it named its holder is given the run's last earlier judgement that ruled the subject
   sound, which is the reading before whenever that came from this run. Measures absent at zero."
  [judgements texts]
  (let [sound?  #{:confirmed :owed}
        who     #(or (judge-name (:judged-by %)) "unrecorded")
        bump    (fn [a held refuted measure]
                  (update-in a [:overturned-by {:held-by held :refuted-by refuted} measure] (fnil inc 0)))
        step
        (fn [acc j]
          (let [by       (who j)
                tree     (:code-identity j)
                subjects (when texts (texts j))
                readings (readings-of j)
                acc      (reduce (fn [a {:keys [id held-by]}]
                                   (bump a (or held-by (get-in a [:sound-by id]) "unrecorded") by :splits))
                                 acc (:splits j))
                acc      (reduce (fn [a {:keys [clause] n :seq}]
                                   (cond-> (bump a (get-in a [:by-seq n] "unrecorded") by :contradicted-clauses)
                                     (= :interface (get-in j [:clause-readings clause :field]))
                                     (bump (get-in a [:by-seq n] "unrecorded") by :interface-contradicted)))
                                 acc (:contradicts-held-clause j))
                acc      (if-not (and subjects tree)
                           acc
                           (reduce (fn [a [id r]]
                                     (let [k    [id (get subjects id) tree]
                                           prev (get-in a [:last-text k])]
                                       (if (= :unchecked r)
                                         a
                                         (cond-> (assoc-in a [:last-text k] {:r r :by by})
                                           prev (update-in [:flip-rate-by {:first (:by prev) :then by} :pairs] (fnil inc 0))
                                           (and prev (not= (sound? (:r prev)) (sound? r)))
                                           (update-in [:flip-rate-by {:first (:by prev) :then by} :flips] (fnil inc 0))
                                           (and prev (sound? (:r prev)) (= :refuted r))
                                           (bump (:by prev) by :text-splits)))))
                                   acc readings))
                acc      (if-not tree
                           acc
                           (reduce-kv (fn [a k {:keys [ruling text field]}]
                                        (let [at   [k text tree]
                                              prev (get-in a [:last-clause at])
                                              flip (and (= :held (:ruling prev)) (= :false ruling))]
                                          (cond-> (assoc-in a [:last-clause at] {:ruling ruling :by by})
                                            flip (bump (:by prev) by :clause-splits)
                                            (and flip (= :interface field))
                                            (bump (:by prev) by :interface-clause-splits))))
                                      acc (:clause-readings j)))]
            (cond-> (reduce (fn [a [id r]] (cond-> a (sound? r) (assoc-in [:sound-by id] by)))
                            acc readings)
              (:seq j) (assoc-in [:by-seq (:seq j)] by))))
        out (reduce step {} judgements)]
    (cond-> {}
      (seq (:overturned-by out)) (assoc :overturned-by (:overturned-by out))
      (seq (:flip-rate-by out))  (assoc :flip-rate-by (update-vals (:flip-rate-by out)
                                                                   #(merge {:flips 0 :pairs 0} %))))))

(defn- claims-named
  "Each claim `decision`'s findings name, whatever check carries them, as `[id check kind]`.
   `check` is the one the finding is filed under — broken, underivable, or held (:filed-under) — or
   nil; `kind` is :asked for a finding an :ask leaves to the person, else :broken. A finding filed
   under no check it broke and naming no claim is \"the record\", as in `outstanding` — unless it
   is the person's, when it is the ask itself. One under a broken check naming no claim is that
   check's defect, and names nothing here."
  [decision]
  (let [statuses (check-statuses decision)
        ask?     (= :ask (:recommend decision))]
    (keep (fn [f]
            (let [id   (not-empty (str (:claim-id f)))
                  kind (if (and ask? (:for-person f)) :asked :broken)]
              (cond
                id [id (or (:check f) (:filed-under f)) kind]
                (and (= :broken kind) (claim-finding? statuses f))
                ["the record" (or (:check f) (:filed-under f)) kind])))
          (:findings decision))))

(defn- key-findings
  "The findings of `decision` that its `outstanding` key `k` is read off: for a check, those filed
   under it that name a claim; for a claim, those naming it, or one naming it alone when none does.
   None for \"the record\", which has no id to read."
  [decision [kind v]]
  (cond
    (= "the record" v) ()
    (= :check kind)    (filter #(and (= v (or (:check %) (:filed-under %))) (seq (str (:claim-id %))))
                               (:findings decision))
    :else              (or (seq (filter #(= v (str (:claim-id %))) (:findings decision)))
                           [{:claim-id v}])))

(defn ^{:malli/schema [:=> [:cat :map [:set :any] [:maybe [:set :string]]] [:set :any]]}
  amended-keys
  "Of `ks`, `outstanding` keys of `decision`, those an amendment appended after it rewrote, given
   `changed`, the ids that amendment rewrote (`amendment-changed`): a claim or check one of whose
   findings is about an id it holds — the finding's own subject or one it cites, read as
   `settled/named-ids` reads them, so a cross-ruled `across-shape` is about `shape`. A finding
   that broke relation-honest is also about the design's :baseline citation, which `changed`
   holds as \"baseline\" (`subject-delta`) and no finding names: extending :breaks is how that
   check is repaired — unless another of the key's findings is left to the person, whose question
   no citation answers. A check whose findings name no claim, and \"the record\", have no id to
   read: theirs is whether the amendment rewrote any subject at all. The rest are still broken —
   the amendment left their words, and what their findings cite, as the judge read them."
  [decision ks changed]
  (let [changed  (set changed)
        citation (fn [f] (and (changed "baseline")
                              (= "relation-honest" (some-> (:check f) name))))]
    (into #{} (filter (fn [k]
                        (let [about (key-findings decision k)
                              held  (some :for-person about)]
                          (if (seq about)
                            (boolean (some #(or (and (not held) (citation %))
                                                (seq (settled/named-ids changed %)))
                                           about))
                            (boolean (seq changed))))))
          ks)))

(defn ^{:malli/schema [:=> [:cat :map [:set :any] [:maybe [:set :string]]] [:set :any]]}
  resurveyed-keys
  "Of `ks`, `outstanding` keys of `decision`, those a re-survey after it repaired, given
   `confirmed`, the ids a baseline review the run appended after `decision` confirmed: a claim
   whose own id it holds, and a check one of whose findings names such a claim. What a finding
   only cites is not what the review confirmed it about."
  [decision ks confirmed]
  (let [confirmed (set confirmed)]
    (into #{} (filter (fn [k]
                        (boolean (some #(seq (settled/named-ids confirmed (dissoc % :cites)))
                                       (key-findings decision k)))))
          ks)))

(defn- cleared-by
  "How check `c`, broken in some decision of `decisions` and outstanding in none at the end, came to
   be clear — read off the decision it was last broken in against the run's last. `open` is each
   decision's `outstanding`, `named` its `claims-named`, both in `decisions`' order. One of:

     :asked    the last decision is an :ask about what it broke on: a claim it broke on is the
               person's there, or the :asks names the check or one of those claims
     :moved    a claim it broke on is still broken at the end, filed elsewhere — the defect went on
               under another handle; `moved-to` says where, :claim for under no check
     :amended  the record the last decision judged is not the one it broke on
     :reread   the same record, ruled held — the judge's variance, not a repair

   in that order, since each later one is true of a check that also meets an earlier one. Only the
   last two say the check was repaired, and only :amended that an amendment can have done it."
  [c decisions open named]
  (let [i     (last (keep-indexed (fn [i o] (when (contains? (:broken o) [:check c]) i)) open))
        ids   (into #{} (comp (filter #(= c (:check %))) (keep (comp not-empty str :claim-id)))
                    (:findings (nth decisions i)))
        end   (peek decisions)
        still (filter (fn [[id under kind]] (and (ids id) (= :broken kind) (not= c under)))
                      (peek named))]
    (cond
      (and (= :ask (:recommend end))
           (or (some (fn [[id _ kind]] (and (ids id) (= :asked kind))) (peek named))
               (some #(re-find (id-pattern %) (str (:asks end))) (cons (name c) ids))))
      {:cleared :asked}

      (seq still)
      {:cleared :moved :moved-to (vec (sort (distinct (map #(or (second %) :claim) still))))}

      (not= (:design-seq (nth decisions i)) (:design-seq end)) {:cleared :amended}
      :else                                                    {:cleared :reread})))

(defn ^{:malli/schema [:=> [:cat [:vector :map] [:? [:maybe [:set :string]]] [:? :any] [:? :any]] :map]}
  run-figures
  "What one record run's rounds did, from the entries it appended, in the ledger's order: its design
   decisions give each derived check's figures and each claim a finding named, and its baseline
   reviews — a baseline run's own, or a design run's re-survey — give each derivation's gaps and the
   claims found false. `final`, when known, is the ids of the subjects of the record the run's last
   judgement read (`settled/subjects`).

     {:decisions n :checks      {check {:derived n :held n :broken n :underivable n
                                        :alone n :at-end bool
                                        :filed n :cleared kind :moved-to [check]}}
                   :claims      {claim-id {:broken n :alone n :at-end bool :under {check n}}}
                   :asks        {:carried n :recommended-ask n :at-end bool :proceeding n :backed n
                                 :question str}
                   :strata      {stratum {:read n :fits n :widens n :misplaced n :not-a-level n :failed n}}
      :reviews   n :derivations {derivation {:broken n :alone n :at-end bool}}
                   :falsified   {claim-id n}
      :confirmed {id n}
      :contradicted {id n}
      :owed      {id n}
      :judged-by {reviewer n}
      :unruled   {id n}
      :unchecked {id n}
      :still-unchecked [id]
      :relation-unruled {id n}
      :settled-then-found {id n}
      :relation-flips     {id {:stands->breaks n :breaks->stands n}}
      :relation-reversals {id n}
      :reading-flips      {id {:holds->owed n :owed->holds n}}
      :check-flips        {check {:held->broken n :broken->held n}}
      :splits             {id n}
      :spent              {id n}
      :readings           {id \"C,C,F\"}
      :refuted-after      {id [n]}
      :overturned         {id n}
      :overturned-unchanged {id n}
      :would-settle-refuted {id n}
      :text-splits        {id n}
      :flip-rate          {:flips n :pairs m}
      :reversals          {id n}
      :reversal-rounds    {id n}
      :answered           {id n}
      :repairs            {id n}
      :contradicted-clauses {key n}
      :clause-flip-rate   {:flips n :pairs m}
      :overturned-by      {{:held-by reviewer :refuted-by reviewer} {measure n}}
      :flip-rate-by       {{:first reviewer :then reviewer} {:flips n :pairs m}}}

   Every check a decision derived has a row, so a run whose checks all held says what it answered
   rather than printing an empty map. :alone and :at-end are over every defect a decision found — a
   broken check or a check-less refutation — so a check is never `alone` in a round that also
   refuted a claim. A check's :filed counts the decisions that ruled it held over a finding filed
   under it, which the decision carried under its claim instead. A check broken in some round and
   outstanding at none at the end carries :cleared (`cleared-by`): whether an :ask is about it, its
   claim went on broken under another check, an amendment intervened, or the same record was simply
   read again — a cleared check read alone says repaired in all four.

   A claim's row counts every decision with a finding naming it, under whatever check — a claim
   that carried a broken check all run is otherwise visible only as the check — with :under, per
   check, the decisions that filed it there; a check-less finding naming no claim counts against
   \"the record\" (`claims-named`). :at-end is whether the last decision still named it broken.
   :alone is the decisions in which it was the only defect, so a claim is never `alone` when it was
   filed under a check that broke with it.

   A gap is counted under the derivation it :blocks, whatever the review's verdict and whatever
   claim it cites; :falsified counts the findings of a falsified review that block none, by the claim
   each cites — and one that cites none under \"the record\", so the figures account for every
   finding a round made, as `claims-named` does for a design.

   What a decision asked a person about is not a defect (`outstanding`): a check or claim the
   question is about carries :asked n and :asked-at-end beside :broken, so a run that ended on a
   question does not read as one that ended unrepaired. A finding that is the person's is never
   counted broken, but a claim the same decision also refuted by another finding is: asked and
   broken are each counted. A decision carrying a question is about its findings' claims and the
   claims its :asks-about names, which is where a second reading keeps the first's ask.

   :asks is the one figure for a round that asked and filed nothing the question could be keyed on.
   A decision stops for a person on any recommendation that carries a question — an :ask, a proceed
   over a design that owes one a grant, an amend asking once repaired — so :carried counts every
   decision whose :asks is non-blank, and :at-end says whether the last decision carried one or
   recommended :ask. :recommended-ask counts the :ask recommendations alone, :proceeding the proceeds
   among the carrying, :backed those that broke a check beside the question, and :question is the
   last decision's own question when it proceeds carrying one.

   :confirmed counts, per subject, the judgements of either kind that confirmed it — and
   :contradicted, beside it, the read-once confirmations of it a later reading at the same tree
   denied (`:contradicts-read-once`), so the confirmations that stood are the difference — and :owed the
   decisions that held it sound but not yet met at the tree they read — so a claim read every round
   is not absent from the figures because the build had not reached it. :judged-by counts
   judgements per reviewer that answered, a stand-in as `claude for codex`, so a comparison across
   runs can hold the instrument fixed; a judgement from before that was kept counts in neither.
   :unruled counts, per subject, the judgements handed it as a check that left it without a ruling;
   :relation-unruled, per baseline id, the decisions that left it without a relation ruling.
   :unchecked counts, per subject, the judgements that declared it unchecked, and :still-unchecked
   names the subjects whose last reading in the run did (`unchecked-running`) and that are still
   subjects of `final` — what the run ended without anyone ruling on, which a sufficient status does
   not say. A subject an amendment dropped is no longer anyone's to rule on; without `final` it
   cannot be told from one that stayed.
   :settled-then-found counts, per subject, the judgements that found against it while it was
   settled (`:overrides-settled`) — beside :confirmed, the rate at which settlement shields a false
   confirmation. Each of these eight is present only when non-empty.

   :relation-flips counts, per baseline id, the decisions that ruled it the other way from the one
   before (`relation-flips`), and :relation-reversals those of the flips the round did not take, for
   a reversal on a record that had not moved. The first is the judge's variance on relation-honest,
   the second how much of it nido kept from becoming an amend round. Both present only when non-empty.

   :reading-flips counts, per subject, the judgements that ruled it holds where the one before of
   the same record at the same tree ruled it owed, or the reverse (`reading-flips`), and :splits
   the judgements that refuted it after such a reading held or owed it (`:splits`): the judge's
   variance on one record at one tree, which the run's last ruling hides. :check-flips is the same
   reading for derived checks (`check-flips`). All three present only when non-empty.

   :spent is the run's last judgement's :spent: each subject still refuted at the end, with how many
   readings running its lineage has refuted it — across runs, so a claim refuted for the eleventh
   time does not read as a new defect beside :claims. Present only when non-empty.

   :readings is each subject's ruling in every judgement that gave it one, in order
   (`reading-sequences`). :refuted-after, :overturned, :overturned-unchanged, :would-settle-refuted,
   :text-splits and :flip-rate measure how far a
   confirmation can be trusted, against the subject's own text (`reading-variance`) — so only given
   `texts`, a fn from a judgement to the subjects of the record it read: the judgements carry the
   seq of what they read, not its words. Each present only when non-empty.

   :reversals, :answered and :repairs split the run's `:overturns` — confirmations of an id an
   earlier run had found against — by the row's :restated? and :answered?: of the same words, the
   judges disagreeing, unless the intent was restated or a person answered since, which is
   :answered; of words restated since, a repair confirmed. Each counts, per id, the distinct earlier findings (by :seq)
   overturned, because every round re-reports an overturn that still stands; :reversal-rounds is
   the judgements that carried a reversal of the id. A repair is this run's only when one of its
   own amendments rewrote the id (`amended`), so a restatement an earlier run or a person made is
   in none. A row recorded before it carried :restated? is in none, and one recorded before it
   carried :answered? counts as a reversal.
   :contradicted-clauses counts, per clause key, the judgements that ruled false a clause the run
   had held in the same words (`:contradicts-held-clause`), and :clause-flip-rate is :flip-rate over
   clause rulings (`clause-flip-rate`) — beside the claim series, which a held clause turning false
   inside an already-refuted subject never moves. Each present only when non-empty.

   :overturned-by attributes those disagreements to the judges on each side — per pair, which held
   and which refuted, the splits, the text splits, the clause splits and the contradicted clauses,
   and of the clause ones those of an :interface — and :flip-rate-by is :flip-rate per ordered pair
   (`overturned-by`). The text measures only given `texts`. Each present only when non-empty.

   `amended`, when given, is `{seq changed-ids}`: each record the run appended, with the ids of the
   subjects it rewrote against the record it superseded (`amendment-changed`). One newer than its last
   decision is an amendment no judge read, and the figures say :amended-after with that seq. A check
   or claim that decision left broken and that amendment rewrote (`amended-keys`) is then
   :amended-unjudged rather than :at-end — never re-read, so not known broken; one it left in the
   words the judge read, put back or held for a person, is still :at-end. A claim that decision
   left broken and a baseline review the run appended after it confirmed (`resurveyed-keys`) is
   :resurveyed rather than :at-end — the run's re-survey repaired it and a judge read the repair.

   Read from the decisions rather than the run's report, because a decision holds every check's
   status and it outlives the run dir. Derived on every read; nothing stores it."
  ([entries] (run-figures entries nil nil nil))
  ([entries final] (run-figures entries final nil nil))
  ([entries final texts] (run-figures entries final texts nil))
  ([entries final texts amended]
  (let [decisions (filterv #(= :design-decision (:format %)) entries)
        reviews   (filterv #(= :baseline-review (:format %)) entries)
        judgements (concat decisions reviews)
        unruled   (frequencies (mapcat :unruled judgements))
        unchecked (frequencies (mapcat #(map :id (:unchecked %)) judgements))
        ;; By :seq across both kinds, because `entries` arrive kind by kind and a design run's
        ;; re-survey interleaves its reviews with the decisions. Stable, so entries with none keep
        ;; the order they came in.
        still     (cond->> (keys (unchecked-running (sort-by :seq judgements)))
                    final (filter final))
        spent-end (:spent (last (sort-by :seq judgements)))
        relation-unruled (frequencies (mapcat :relation-unruled decisions))
        confirmed (frequencies (mapcat :confirmed judgements))
        contradicted (frequencies (mapcat #(map :id (:contradicts-read-once %)) judgements))
        last-seq  (some->> decisions (keep :seq) seq (apply max))
        amended-after (when last-seq (some->> (keys amended) (filter #(> (long %) (long last-seq))) seq (apply max)))
        rewritten (into #{} (comp (filter (fn [[n _]] (> (long n) (long last-seq)))) (mapcat val))
                        (when last-seq amended))
        last-decision (last (sort-by :seq decisions))
        resurveyed (into #{} (comp (filter #(some-> (:seq %) (> (long last-seq)))) (mapcat :confirmed))
                         (when last-seq reviews))
        unjudged  (fn [k row] (cond
                                (not (:at-end row)) row
                                (and amended-after (seq (amended-keys last-decision #{k} rewritten)))
                                (assoc row :at-end false :amended-unjudged true)
                                (seq (resurveyed-keys last-decision #{k} resurveyed))
                                (assoc row :at-end false :resurveyed true)
                                :else row))
        owed      (frequencies (mapcat :owed decisions))
        overridden (frequencies (mapcat #(map :id (:overrides-settled %)) judgements))
        judges    (frequencies (keep (comp judge-name :judged-by) judgements))
        flips     (relation-flips decisions)
        reversals (frequencies (mapcat #(map :id (:relation-reversals %)) decisions))
        rflips    (reading-flips (sort-by :seq judgements))
        cflips    (check-flips (sort-by :seq decisions))
        splits    (frequencies (mapcat #(map :id (:splits %)) judgements))
        sequences (reading-sequences (sort-by :seq judgements))
        variance  (if texts (reading-variance (sort-by :seq judgements) texts) {})
        overturns (mapcat :overturns judgements)
        rewrote   (into #{} cat (vals amended))
        distinct-by-id (fn [rows] (update-vals (group-by :id (distinct (map #(select-keys % [:id :seq]) rows)))
                                               count))
        reversals-of (filter #(and (false? (:restated? %)) (not (:answered? %))) overturns)
        answered  (distinct-by-id (filter :answered? overturns))
        reversed  (distinct-by-id reversals-of)
        held      (frequencies (map :id reversals-of))
        repaired  (distinct-by-id (filter #(and (true? (:restated? %)) (rewrote (:id %))) overturns))
        withdrawn (frequencies (mapcat #(map :clause (:contradicts-held-clause %)) judgements))
        cflip-rate (clause-flip-rate (sort-by :seq judgements))
        by-judge  (overturned-by (sort-by :seq judgements) texts)
        statuses  (mapv check-statuses decisions)
        ;; One round's defects and what it asked about, each tagged by the tally it belongs to: a
        ;; check keyword and a claim id do not compare, and `alone` has to see both.
        open      (mapv outstanding decisions)
        defect-tally (tally (mapv :broken open) (mapv :asked open))
        named     (mapv (comp vec claims-named) decisions)
        ids-of    (fn [kind ns] (into #{} (keep (fn [[id _ k]] (when (= kind k) id))) ns))
        asks?     (fn [d] (or (= :ask (:recommend d)) (not (str/blank? (str (:asks d))))))
        ;; A second reading that files its question under no claim still holds the first's, whose
        ;; claims it keeps in :asks-about — by id or clause key, and beside element ids, so only the
        ;; ids a finding of the run named are read as claims.
        known     (into #{} (comp cat (map first) (remove #{"the record"})) named)
        about     (fn [d] (when (asks? d)
                            (into #{} (comp (map (comp first clause-ref)) (filter known)) (:asks-about d))))
        claim-tally (tally (mapv #(ids-of :broken %) named)
                           (mapv #(into (ids-of :asked %2) (about %1)) decisions named))
        under     (reduce (fn [acc ns]
                            (reduce (fn [a [id c]] (update-in a [id c] (fnil inc 0)))
                                    acc (distinct (keep (fn [[id c]] (when c [id c])) ns))))
                          {} named)
        filed     (fn [c] (count (filter (fn [d] (some #(= c (:filed-under %)) (:findings d))) decisions)))
        asking    (mapv #(= :ask (:recommend %)) decisions)
        carrying  (filterv #(not (str/blank? (str (:asks %)))) decisions)
        end-q     (let [d (peek decisions)]
                    (when (and d (= :proceed (:recommend d)) (not (str/blank? (str (:asks d)))))
                      (:asks d)))
        of-kind   (fn [kind] (into (sorted-map)
                                   (keep (fn [[[k v] figures]] (when (= kind k) [v figures])))
                                   defect-tally))
        derived   (fn [c status] (count (filter #(= status (get % c)) statuses)))]
    (cond-> {}
      (seq unruled)   (assoc :unruled (into (sorted-map) unruled))
      (seq unchecked) (assoc :unchecked (into (sorted-map) unchecked))
      (seq still)     (assoc :still-unchecked (vec (sort still)))
      (seq relation-unruled) (assoc :relation-unruled (into (sorted-map) relation-unruled))
      (seq confirmed) (assoc :confirmed (into (sorted-map) confirmed))
      (seq contradicted) (assoc :contradicted (into (sorted-map) contradicted))
      amended-after   (assoc :amended-after amended-after)
      (seq owed)      (assoc :owed (into (sorted-map) owed))
      (seq overridden) (assoc :settled-then-found (into (sorted-map) overridden))
      (seq judges)    (assoc :judged-by (into (sorted-map) judges))
      (seq flips)     (assoc :relation-flips flips)
      (seq reversals) (assoc :relation-reversals (into (sorted-map) reversals))
      (seq rflips)    (assoc :reading-flips rflips)
      (seq cflips)    (assoc :check-flips cflips)
      (seq splits)    (assoc :splits (into (sorted-map) splits))
      (seq spent-end) (assoc :spent (into (sorted-map) spent-end))
      (seq sequences) (assoc :readings sequences)
      (seq variance)  (merge variance)
      (seq reversed)  (assoc :reversals (into (sorted-map) reversed)
                             :reversal-rounds (into (sorted-map) held))
      (seq answered)  (assoc :answered (into (sorted-map) answered))
      (seq repaired)  (assoc :repairs (into (sorted-map) repaired))
      (seq withdrawn) (assoc :contradicted-clauses (into (sorted-map) withdrawn))
      cflip-rate      (assoc :clause-flip-rate cflip-rate)
      (seq by-judge)  (merge by-judge)

      (seq decisions)
      (assoc :decisions (count decisions)
             :checks    (let [broken (of-kind :check)]
                          (into (sorted-map)
                                (for [c (into (sorted-set) (mapcat keys) statuses)]
                                  (let [row (merge {:derived     (count (filter #(contains? % c) statuses))
                                                    :held        (derived c :held)
                                                    :underivable (derived c :underivable)}
                                                   (get broken c {:broken 0 :alone 0 :at-end false}))
                                        n   (filed c)]
                                    [c (cond-> (unjudged [:check c] row)
                                         (pos? n) (assoc :filed n)
                                         (and (some #(contains? (:broken %) [:check c]) open)
                                              (not (:at-end row)) (not (:asked-at-end row)))
                                         (merge (cleared-by c decisions open named)))])))))

      (seq claim-tally)
      (assoc :claims (let [alone (of-kind :claim)]
                       (into (sorted-map)
                             (for [[id t] claim-tally]
                               [id (cond-> (unjudged [:claim id] (assoc t :alone (get-in alone [id :alone] 0)))
                                     (get under id) (assoc :under (into (sorted-map) (get under id))))]))))

      (or (some true? asking) (seq carrying))
      (assoc :asks (cond-> {:carried    (count carrying)
                            :recommended-ask (count (filter true? asking))
                            :at-end     (boolean (some-> (peek decisions) asks?))
                            :proceeding (count (filter #(= :proceed (:recommend %)) carrying))
                            :backed     (count (filter #(some #{:broken} (vals (check-statuses %)))
                                                       carrying))}
                     end-q (assoc :question end-q)))

      (some :strata-read decisions)
      (assoc :strata (reduce (fn [acc {:keys [stratum verdict]}]
                               (update acc stratum
                                       #(-> (or % {:read 0 :fits 0 :widens 0 :misplaced 0 :not-a-level 0 :failed 0})
                                            (update :read inc)
                                            (update (or verdict :failed) inc))))
                             (sorted-map)
                             (mapcat :strata-read decisions)))
      (seq reviews)
      (assoc :reviews     (count reviews)
             :derivations (tally (mapv #(into #{} (keep :blocks) (:findings %)) reviews))
             :falsified   (into (sorted-map)
                                (frequencies
                                 (for [r reviews :when (= :falsified (:verdict r))
                                       f (:findings r) :when (nil? (:blocks f))]
                                   (or (not-empty (str (:claim-id f))) "the record")))))))))

(defn- numbered-line
  "One of `raised` as the amender's numbered line, over `findings`, the judge's findings it was
   handed. A broken check with findings filed under it is named by their claim ids and reads as
   their claims: those are the case the amender answers, and the check's :note may be about a claim
   that went to the person — an amender shown it is handed the person's question as a repair. A
   check line with no claim id reads as the filings of that check that name no claim, those its
   :evidence is drawn from; a check with none filed reads as its note; any other line as its claim.
   A line holds only filings on its own side of the person's question (:for-person), as the round
   split them (`raised-lines`)."
  [{:keys [check claim-ids note claim status evidence for-person] :as f} findings]
  (let [ids   (set (map str claim-ids))
        mine? (fn [g]
                (if (seq ids)
                  (contains? ids (str (:claim-id g)))
                  (and (str/blank? (str (:claim-id g)))
                       (or (empty? evidence) (= (vec (distinct (:evidence g))) (vec evidence))))))
        filed (when status
                (filter #(and (= check (:check %))
                              (= (boolean for-person) (boolean (:for-person %)))
                              (mine? %))
                        findings))]
    (str (design-finding-label f)
         (when (and check (seq claim-ids)) (str " [" (str/join ", " claim-ids) "]"))
         " — "
         (if (seq filed) (str/join "; " (map :claim filed)) (or note claim)))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  design-amend-prompt
  "Instruction to repair a design record the derivation found wanting.

   :recut and :amend are given different jobs, because saying the wrong one is
   worse than saying nothing: a decomposition that does not hold is not fixed by
   restating claims, and a claim that is wrong is not fixed by re-cutting layers.

   `:raised` is what the round hands over, numbered — a broken derivation, or a
   finding that broke none of the four and is about a claim instead. Both are
   answerable and both are disputable, and the number is how: the amender
   objects by ordinal and never by matching text. `:findings` is the judge's own
   prose beneath them, which says more and is keyed to nothing. `:rulings` is the judge's per-id
   relation-honest ruling, printed beside each baseline id the amender has to hold :breaks to.
   `:refuted-running` is `refuted-running` over the design's lineage, this round included: a subject
   a line refutes that it counts at `withdrawable-after` or more is handed over as spent, and may not
   be reworded at the same strength again. `:resurvey-outcome` (`resurvey-outcome`) is what a
   :resurvey's nested loop did to the premise: only a :corrected one may be called corrected, and
   only it moves the citation. `:resurvey-remainder` is the clauses a re-survey that gave up after
   correcting the premise left open (`resurvey-remainder`). `:intent` is `discover-intent`'s, the goal the judge derived
   goal-served against: an amender not shown it narrowed a claim to an `accepted limit` a done-when
   rules out, and rounds went on re-deriving the ask. `:refuted-with` is `refutations` over the
   design's lineage (`refutations-block`). `:asks-about` is the claims the person's question is
   about that no numbered line asks to have repaired (`asked-scope` :held), each by id, or by the
   clause keys the question named it by, rendered with their text: the amender is told to
   leave them as they stand, since a sweep that restates one answers the question, and to say under
   :standing-ask how a repair bears on one. `:asks-repaired` is the asked claims a numbered line
   does hand it, `[{:id :clauses}]`, :clauses the text of each clause the question named when it
   named clauses: it repairs one without changing those, or — named whole — only beside a
   :standing-ask on it (`asked-moves`). Both are `amend-holds`' scope, a question an earlier round
   asked that the ledger still holds included, so either shows the question's block whatever this
   round's :asks says. `:by-hand` is the :seq of the design under repair when a
   person wrote it, superseding another (`interface-block`). `:secrets-moved` is the decision's: on a
   :recut naming a fixed element's moved secret the amender is told no amendment may move it, not
   that the decomposition is wrong. `:held` is what the amend guard holds of the design, by id:
   :granted a grant holds at their text (`grant-held`), :authored a person wrote (`answered`)."
  [{:keys [design baseline recommend reason asks asks-about asks-repaired raised findings rulings out-path declared?
           check-cmd settled refuted-running resurvey-outcome resurvey-remainder intent refuted-with by-hand restated secrets-moved
           inherited-stale held]}]
  (let [in-area (into #{} (mapcat #(cons (:area %) (:claims %))) restated)
        spent   (design-spent raised refuted-running)
        ;; A question posed on an earlier round or run holds claims the round's own decision
        ;; does not ask about (`ledger-asked`), so what is held, not :asks, says one stands.
        asked?  (or (not (str/blank? (str asks))) (seq asks-about) (seq asks-repaired))]
  (str
   "A read-only judge derived what could be derived about this DESIGN record,\n"
   "before any code is written, and it did not come out clean.\n\n"
   (case recommend
     :recut (cond
              (seq secrets-moved)
              (str "It says this design moves what an element FIXED IN THIS GENERATION hides:\n"
                   (str/join (for [{:keys [id because]} secrets-moved] (str "- [" id "] " because "\n")))
                   "Within a generation no amendment may move that. Where the change can be made\n"
                   "with each keeping what it hid, repair the design so it does. Where it cannot,\n"
                   "the generation has to be re-cut — a person opens one from a :recut proposal —\n"
                   "and restating the design here will not get it past the round.\n\n")
              (strata-era? design)
              (str "It says the DECOMPOSITION does not hold. Re-place it. The claims may be\n"
                   "right; which strata the change sits in, or what it adds to them, is what\n"
                   "is wrong, and restating the claims will not fix it.\n\n")
              :else
              (str "It says the DECOMPOSITION does not hold. Re-cut it. The claims may be\n"
                   "right; how the change is split into layers or phases is what is wrong,\n"
                   "and restating the claims will not fix it.\n\n"))
     :resurvey (case resurvey-outcome
                 :held
                 (str "It said the PREMISE was wrong. The baseline was re-surveyed: a judge read it\n"
                      "against the code — every baseline claim a finding below names among what it\n"
                      "was asked — and it held as written. Nothing was corrected; the baseline below\n"
                      "is the one the design already cites, so keep :baseline :seq where it is.\n\n"
                      "The findings below still stand against this design. Where one is right about\n"
                      "the design, repair the design. Where one says a baseline claim is false, the\n"
                      "re-survey's judge read that claim and upheld it: dispute the numbered line,\n"
                      "citing the re-survey's review.\n\n")
                 (str "It said the PREMISE was wrong — and the baseline has since been\n"
                      "re-surveyed and corrected. The corrected baseline is below.\n\n"
                      "Re-state this design against it. That is not a re-citation: the\n"
                      "design's claims were made about a reading of the area that has\n"
                      "changed, so each one has to be checked against the new baseline and\n"
                      "may not survive it. "
                      ;; The number, not "the corrected baseline". The record below
                      ;; is printed unstamped — :seq is the ledger's and a record
                      ;; carrying one is refused on write — so an amender told to
                      ;; cite it by :seq and shown no :seq anywhere is being asked
                      ;; to guess the one field the citation is checked against.
                      (if-let [n (:seq baseline)]
                        (str "Set :baseline :seq to " n " — that is the entry the\n"
                             "corrected baseline was appended as.\n\n")
                        "Point :baseline :seq at the corrected baseline.\n\n")
                      "If a claim no longer holds under the corrected baseline, change it.\n"
                      "Re-pointing the citation while leaving the claims untouched asserts\n"
                      "the design still stands on a premise nobody has re-checked it\n"
                      "against, which is the failure this whole round exists to catch.\n\n"
                      (when (seq resurvey-remainder)
                        (str "The re-survey did not settle all of it. Its judge still rules these\n"
                             "clauses of the corrected baseline false — clauses this round did not\n"
                             "cite. Rest no claim of the design on them:\n"
                             (str/join (for [{:keys [key text]} resurvey-remainder]
                                         (str "  " key ": " text "\n")))
                             "\n"))))
     (str "It says the RECORD has a derivable defect. Repair the record — the\n"
          "commitment may well be sound, and its decomposition with it.\n\n"))
   "Your job is to make the record TRUE and coherent. It is NOT to make the\n"
   "checks pass. Lowering the effort, softening :revisit to :within, dropping\n"
   "invariants or routing work away from :fix-here all quiet a check without\n"
   "making anything truer; every one of those is measured and reported to the\n"
   "human this decision escalates to.\n\n"
   "WHY: " reason "\n\n"
   (when intent
     (str "WHAT THE TASK IS FOR — the intent this design cites, which no amendment of it\n"
          "may edit:\n" (:goal intent) "\n"
          (when-let [d (seq (:done-when intent))]
            (str "Done when:\n" (bullets d) "\n"))
          "A repair that leaves something a done-when names unserved — an `accepted limit`,\n"
          "a narrowed scope — is a scope decision, not a repair: it goes under :out-of-reach.\n\n"))
   "WHAT A PERSON GRANTED OR WROTE IS THEIRS. A repair that widens what the change\n"
   "touches beyond what its line names — a place written, a route, a population the\n"
   "claim did not cover — or reaches past what the intent lists by name, is a\n"
   "decision for them, whoever ordered it: leave the claim as it stands and put the\n"
   "line under :out-of-reach. So is one that changes "
   (if-let [g (seq (:granted held))] (str/join ", " (map #(str "[" % "]") g)) "no claim")
   ", which a grant\nholds at its text, or narrows or drops "
   (if-let [a (seq (:authored held))] (str/join ", " (map #(str "[" % "]") a)) "no claim")
   ", which a person wrote, without declaring it.\nAn amendment seen making one is refused.\n"
   (if (seq (:authored held))
     (str "Only narrowing or dropping a claim a person wrote is theirs: one a line asks you to\n"
          "reword, or to state more strongly, is yours to repair like any other claim.\n\n")
     "\n")
   ;; The guard lets a declared :applies-answer change through on a claim a person wrote as on
   ;; one a grant holds (`answer-applied`), so the amender is told of it for either.
   (when (or (seq (:granted held)) (seq (:authored held)))
     (str (cond
            (empty? (:authored held)) "A CLAUSE A GRANT HOLDS MAY CHANGE ONLY DECLARED. Changing such a\n"
            (empty? (:granted held))  "A CLAUSE A PERSON WROTE MAY NARROW ONLY DECLARED. Narrowing such a\n"
            :else (str "A CLAUSE A GRANT HOLDS MAY CHANGE, AND ONE A PERSON WROTE NARROW, ONLY\n"
                       "DECLARED. Changing or narrowing such a\n"))
          "clause — clause <n> of a claim, from 1, cut at each sentence or semicolon — is\n"
          "allowed where you declare it, one entry per changed clause, under the design's\n"
          ":held-changes:\n"
          (when (seq (:granted held))
            (str "  {:clause \"<claim>#<n>\" :as :keeps-meaning}   the meaning the person granted\n"
                 "                                               is unchanged — a rewording of a\n"
                 "                                               clause a grant holds\n"))
          "  {:clause \"<claim>#<n>\" :as :applies-answer :answer <entry>}\n"
          "                                               a person's answer at that entry\n"
          "                                               orders this change — a narrowing\n"
          "                                               of a claim they wrote included\n"
          "This holds of a clause a question stands over too: declared, its change goes to\n"
          "the next judge, not back.\n"
          "The next judge rules each declaration; one it refutes goes back as it stood. An\n"
          "undeclared change to a held clause is refused back to you once, naming the\n"
          "clause; still undeclared, nido puts it back and the finding stays yours.\n\n"))
   "THE CURRENT DESIGN:\n\n" (pr-str (ws/unstamp design))
   (when baseline
     (str "\n\nTHE BASELINE IT CITES:\n\n" (pr-str (ws/unstamp baseline))))
   "\n\nWHAT THE ROUND FOUND WANTING — numbered, and you answer them by number.\n"
   "A line naming one of the four derivations is that derivation failing; any\n"
   "other line is a defect in the record that breaks none of them:\n\n"
   (str/join
    "\n"
    (map-indexed (fn [i f]
                   (str (inc i) ". " (numbered-line f findings)
                        (when-let [ns (seq (keep #(some->> (get spent %) (vector %)) (refuted-ids f)))]
                          (str "\n   running: "
                               (str/join ", " (for [[id n] ns] (str "[" id "] refuted " n " readings in a row")))
                               " — see what follows the numbered lines"))))
                 raised))
   (design-withdrawal-block (apply dissoc spent in-area) (enumerated-ids design baseline) by-hand)
   (restated-area-block restated (filterv in-area (keys spent)))
   (when (seq findings)
     (str "\n\nWHAT THE DERIVATION FOUND:\n\n"
          (str/join
           "\n\n"
           (map (fn [f]
                  (str "- refutes: " (str/join "; " (:cites f)) "\n"
                       "  claim:   " (:claim f)
                       (when (seq (:evidence f))
                         (str "\n  evidence: " (str/join ", " (:evidence f))))))
                findings))))
   (let [bearing (bearing-subjects {:record design :baseline baseline :settled settled
                                    :findings (concat raised findings)})]
     (str (some->> (bearing-block bearing) str/trimr (str "\n\n"))
          (some->> (refutations-block refuted-with
                                      (concat (mapcat #(cons (:claim-id %) (:claim-ids %))
                                                      (concat raised findings))
                                              (map :id bearing))
                                      findings)
                   str/trimr (str "\n\n"))))
   (when-let [ids (seq (relation-yardstick design baseline))]
     (str "\n\nTHE BASELINE'S IDS, which relation-honest is ruled on one by one"
          (if (seq rulings) ", as the judge ruled them" " — the judge ruled on none")
          ".\n"
          "Whatever else you change, :baseline :breaks names exactly the ids this record stops\n"
          "being true of — each one ruled breaks, none ruled stands — and the next judge rules on\n"
          "every id again and holds :breaks to it. Go through the whole list, not only the ids a\n"
          "line above names: a :breaks repaired one omission at a time takes a round per omission.\n"
          "Where a ruling is wrong about the code, dispute the relation-honest line instead.\n"
          (relation-ids-lines ids "  " (into {} (map (juxt :id identity)) rulings))))
   ;; A design in the shared model states elements of its own, and they and its claims carry
   ;; readings — which the ledger refuses outside the registry whichever record they are on.
   (when (contains? design :model)
     (str "\n\nA reading may only use its own lens's verdicts, and a lens only reads the\n"
          "subject it is about. The ledger refuses anything else and the whole record\n"
          "is lost with it, so use these and nothing else:\n"
          (lens-block)))
   (some->> (coupled-edits :design design) str/trimr (str "\n\n"))
   "\n\nCHANGE ONLY WHAT WAS REFUTED. Every check is re-derived over the WHOLE\n"
   "record each round, so a part nobody challenged that you restate anyway is a\n"
   "fresh chance for a check that held to stop holding. Rounds have gone by\n"
   "watching one derivation get answered while a rewritten neighbour became the\n"
   "next one to fail. Fix what failed; leave the rest exactly as it stands — but\n"
   "for what the sweep below finds a finding you accepted makes false.\n\n"
   (str/trimr
    (str stale-rule
         (inherited-block inherited-stale)
         (when (seq (enumerated-ids design baseline)) (str interface-rule "\n"))
         (replace-rule "design")
         "\n"
         (sound-rewrite-rules :design (some? baseline))
         beside-repair-rule
         (str "AN :open NOTE YOU ADD OR REWRITE IS HELD THE SAME. A note stating what the\n"
              "code does is read before you write it; one you have not verified goes under\n"
              ":stale as its id, open-<n> by its place in :open, with :because\n"
              "\"unverified: <the clause>\". Name each note you change under :swept too.\n\n")
         (when (seq (:strata design))
           (str "STRATA ARE LISTED FLOOR FIRST. :strata names the lowest level first — the one\n"
                "every other is written in — and each after it is written in those before it.\n"
                "A stratum you add goes in its place in that order, never at the end because it\n"
                "is new.\n\n"))
         (bounded-block :design (:bounded-by baseline))))
   "\n"
   (when asked?
     (str "\n\nWHAT THE JUDGE LEFT FOR A PERSON — not yours to answer:\n  "
          (if (str/blank? (str asks)) "a question an earlier round asked, still open on the ledger" asks) "\n"
          (when (seq asks-about)
            (let [keyed (keep (fn [k] (let [[id n] (clause-ref k)]
                                        (when-let [t (and n (first (named-clauses design id [n])))]
                                          (str "  [" k "] " t "\n"))))
                              asks-about)]
              (str "\nIt is about " (str/join ", " (map #(str "[" % "]") asks-about)) ". Leave each of them\n"
                   "exactly as it stands — not restated, narrowed or dropped, and not repaired by the\n"
                   "sweep either, even where a repair you make leaves one stale or false: rewording\n"
                   "what a question is about is answering the question. Name it under\n"
                   ":standing-ask instead, saying how your repair bears on it. nido refuses an\n"
                   "amendment that changes one.\n"
                   (when (seq keyed)
                     (str "A key names one clause of its claim, word for word; the claim's other clauses\n"
                          "are yours:\n" (str/join keyed))))))
          (when (seq asks-repaired)
            (str "\nA numbered line hands you "
                 (str/join ", " (map #(str "[" (:id %) "]") asks-repaired))
                 " as well, which the question is also\n"
                 "about. Repair the defect the line names and nothing the question decides:\n"
                 (str/join
                  (for [{:keys [id clauses]} asks-repaired]
                    (if (seq clauses)
                      (str "  [" id "] — keep these clauses word for word; every other clause is yours:\n"
                           (str/join (map #(str "      " % "\n") clauses)))
                      (str "  [" id "] — the question is about all of it. Change it only with a\n"
                           "      :standing-ask on it saying how the change bears on the question. If\n"
                           "      the line can only be repaired by answering the question, leave the\n"
                           "      claim as it stands and put the line under :out-of-reach.\n"))))
                 "nido refuses an amendment that does otherwise.\n"))
          "\nTHE QUESTION STILL STANDING IS NOT A LINE OUT OF YOUR REACH. Say so under\n"
          ":standing-ask, which stops nothing and leaves every line you repaired answered;\n"
          "filed under :out-of-reach against a line it reads as that line left unrepaired.\n"))
   "\n\nNothing you write credits a person with a decision — \"as the person directed\",\n"
   "\"the user asked for\" — unless it cites the entry a person wrote that says so.\n"
   "\n\nIF A NUMBERED LINE IS WRONG ABOUT THE CODE, SAY SO INSTEAD OF AMENDING FOR IT,\n"
   "under :disputes. The judge is asked again with your objection in front of it.\n\n"
   "IF A NUMBERED LINE'S REPAIR — or what is left of it once you have repaired what\n"
   "this record can — LIES OUTSIDE THIS RECORD, put it under :out-of-reach: an edit\n"
   "of the intent, a follow-up ref someone has to file, a scope decision. Narrowing\n"
   "the scope, dropping what the intent asks\n"
   "for, or reversing a decision the record's :open states is answering it, and you\n"
   "do not settle it. The line joins the run's open questions as you wrote it, and the\n"
   "run goes on: the next judge keeps it for the person or settles it by an entry of\n"
   "theirs. Naming a line out of reach stops nothing, and leaving it out keeps nothing going.\n"
   "An objection with no reason is dropped, under either key.\n\n"
   "Write EDN to:\n\n  " out-path "\n\n"
   "  {:record       <the COMPLETE superseding design — every field, not a diff>\n"
   "   :disputes     [{:finding 1 :because \"...\" :evidence [\"src/x.clj:41\"]}]\n"
   "   :out-of-reach [{:finding 2 :because \"...\"}]"
   (if-not asked?
     "}\n\n"
     "\n   :standing-ask [{:id \"<a claim the question is about, if one>\" :because \"...\"}]}\n\n")
   "Omit :record if the design needs no change.\n"
   (when declared?
     (str "A repair that lies in canvas/ alone is an answer too: omit :record, and the\n"
          "round keeps your canvas edit beside the record as it stands, for the next\n"
          "round to judge the two together.\n"))
   stale-field "\n"
   "Write it in the shared model — :model {:elements :claims} in place of\n"
   ":invariants, with :holds keyed by claim id when the design is phased — whatever\n"
   "shape the current one is in. An invariant becomes a claim with an id, the\n"
   "elements it is about, what would falsify it and {:by :round} evidence.\n"
   (element-id-rule declared?)
   (when declared?
     (str "So where the corrected design moves or adds an element, change its declaration\n"
          "under canvas/ to match: that edit is part of this amendment, and the next round\n"
          "judges it with the record. Where it changes a claim's statement, change that\n"
          "Claim's docstring under canvas/ to the same words: the two are compared, and an\n"
          "amendment whose claim and declaration disagree is handed back. Any other file in\n"
          "the tree you only read — a write there is denied.\n"))
   "\n" amender-reading
   (check-block check-cmd)
   "nido reads this file, validates it, and appends it as the superseding design.\n"
   "Do not append it yourself and do not commit anything.\n\n"
   ;; The record above is printed unstamped, so an amender asked for this field
   ;; guesses — the entry it read the findings from, or the citation already on
   ;; the record — and either guess loses the amendment or forks the lineage.
   "OMIT :supersedes. The loop sets it to "
   (if-let [n (:seq design)] (str "entry " n ", ") "")
   "the design shown above,\n"
   "which is what you are replacing, and writes its :why from the numbered lines you\n"
   "answered: what this amendment answers is the round's to say, and a :why the\n"
   "next judge reads as provenance must not credit a person with what a judge asked.\n"
   (level-reminder :commitment))))

(defn- person-decided
  "The claim ids of `design` a person decided, as {:granted :decided}: :granted those a grant holds
   at their text (`grant-held`), and :decided those together with the ones a design written before
   the build's evidence was ruled owed lists as accepted unchecked (:accepted-unchecked) — none of
   them a claim a further reading of the code can pair.

   `answered`'s :authored is not among them: it counts a session's records as a person's."
  [project ws-id design]
  (let [granted (if (and project design)
                  (try (grant-held (:grant-holds (answered project ws-id design)) design)
                       (catch Exception _ #{}))
                  #{})]
    {:granted granted
     :decided (into (report/accepted-unchecked-ids design) granted)}))

(defn- person-entry-since?
  "Whether anything a person writes is on the ledger after entry `n`: any of the person's entries
   `answers` (`answered`) carries as :words — a design they wrote, an approval, a note, an answer to
   a blocker that is their own word, an intent they rewrote, a filing — or what is theirs and no
   reply to a design: a baseline or retraction no run appended, or a grant that is their own word
   (`persons-word?`; `ws/unspent-grants` reads a person's grant the same way)."
  [project ws-id answers n]
  (let [after? #(> (long (or (:seq %) 0)) (long n))
        of     #(filter after? (ws/entries-of project ws-id %))]
    (boolean
     (or (some after? (:words answers))
         (some #(nil? (:run-id %)) (mapcat of [:baseline :retraction]))
         (some #(persons-word? project ws-id %) (of :grant))))))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  unanswered-ask
  "The question a run left for a person over the newest design of `ledger`, which nobody has
   answered: `{:seq :of :run-id :design-seq :asks :code-identity}`, the :ask decision at :seq about
   the design at :of, written by run :run-id at the tree :code-identity names, over the newest
   design at :design-seq — or nil. Only while it is the newest decision, it asks about that design
   or the design is the asking run's own amendment, appended before it asked, and no person has
   written to the ledger since (`answered`'s :asked, `person-entry-since?`). A first reading's ask
   is no question put to anyone. Nil when the ledger cannot be read."
  [[project ws-id]]
  (when (and project ws-id)
    (try
      (when-let [design (newest-design project ws-id)]
        (when-let [answers (let [a (answered project ws-id design)] (when (:asked a) a))]
          (let [n (get-in answers [:asked :seq])
                a (ws/entry-at-seq project ws-id n)]
            (when (and (= :ask (:recommend a))
                       (:run-id a)
                       (empty? (:read-once a))
                       (not (:amendment-read-once a))
                       (or (= (:design-seq a) (:seq design))
                           (and (= (:run-id a) (:run-id design)) (< (long (:seq design)) (long n))))
                       (not (person-entry-since? project ws-id answers n)))
              (cond-> {:seq n :of (:design-seq a) :run-id (:run-id a) :design-seq (:seq design)
                       :asks (:asks a)}
                (:code-identity a) (assoc :code-identity (:code-identity a)))))))
      (catch Exception _ nil))))

;; ── A judge's ask that stands while its run goes on ─────────────────────────
;;
;; An :ask whose round also found a derivable defect goes to the amender, and the run can amend for
;; many more rounds before it ends :asked. The question is the person's from the round it stands, so
;; it is parked as a blocker then, offering to stop the run; the run reads the answer at its next
;; round. One such blocker is open per run at a time.

(def ^:private stop-label "Stop the run")

(def ^:private go-on-label "Let it run")

(def ^:private run-asked-options
  [{:label       stop-label
    :summary     "No more amendment until you have answered: the run ends at its next round."
    :consequence (str "No judge or amender is launched for it. The design stays unapproved, the question"
                      " stays open, and answering it in words is what the next run's judge reads.")}
   {:label       go-on-label
    :summary     "The run goes on amending what it can repair without you."
    :consequence (str "This question is closed here; if the run ends still asking, it asks you again"
                      " then.")}])

(defn- run-asked-blockers
  "This ledger's blockers parked over run `run-id`'s asks, oldest first."
  [project ws-id run-id]
  (filterv #(= (str run-id) (get-in % [:standing-ask :run-id])) (ws/entries-of project ws-id :blocker)))

(defn- answer-to
  "The :blocker-answered naming `blocker`, or nil."
  [project ws-id blocker]
  (some #(when (= (:seq blocker) (:blocker-seq %)) %) (ws/entries-of project ws-id :blocker-answered)))

(defn- picked
  "The label of the branch `answer`, a :blocker-answered, picked among `run-asked-options`, or nil
   for an answer in words. The gate records a pick as its label, in :label or as the :summary."
  [answer]
  (some (into #{} (map :label) run-asked-options) [(:label answer) (str/trim (str (:summary answer)))]))

(defn- run-gate-pick?
  "Whether `answer`, a :blocker-answered, is a branch picked on a blocker parked over a run's ask:
   a choice about that run, which answers nothing the design was asked."
  [project ws-id answer]
  (boolean (and (picked answer)
                (:standing-ask (ws/entry-at-seq project ws-id (:blocker-seq answer))))))

(defn- run-decision
  "The :design-decision run `run-id` operates on at its end `final`: the newer of the newest one it
   appended (stamped with its id, or nested in it as :within-run) and the one its rounds last used
   (`operating-on` — appended, reused as a standing judgement, or an earlier run's that
   `ordered-first` handed its amender). A run whose rounds only reused an earlier run's decision
   appended none of its own, and its questions are that decision's. Nil when it used none."
  [[project ws-id] run-id final]
  (let [decisions (ws/entries-of project ws-id :design-decision)
        mine?     #(= (str run-id) (str (or (:within-run %) (:run-id %))))
        used      (get-in final [:carry :decision-seq])]
    (->> [(last (filter mine? decisions))
          (when used (some #(when (= used (:seq %)) %) decisions))]
         (remove nil?)
         (sort-by :seq)
         last)))

(defn- held-questions
  "Every question design run `run-id` still holds over `decision`, the decision it operates on, read
   against `design`: the decision's chain (`chain-questions`, with the person's answers to the run —
   `answered`, and the orders standing over the design) and `lines`, what its last amend stage could
   not repair and no judge has read, numbered after them. `{:answers :chain}`.

   The one derivation of what a run holds open, read by both exits its questions can leave by — a
   round's stop and the run's end — so neither sees fewer questions than the run holds."
  [[project ws-id :as ledger] run-id design decision lines]
  (let [answers (some-> (try (answered project ws-id design run-id) (catch Exception _ nil))
                        (assoc :orders-standing (orders-standing ledger design)))
        posed   (chain-questions decision answers)]
    {:answers answers
     :chain   (into posed
                    (map (fn [q] (assoc q :claim nil)))
                    (numbered (mapv (fn [t] {:id "" :text t}) lines) #{} (map :id posed)))}))

(defn- already-asked?
  "Whether the questions of `decision` already stand before the person: run `run-id` appended its
   stop blocker, or a blocker over `decision` is still unanswered — a standing ask a run ends on
   without judging (`asked-standing`) is that earlier run's, and asking it again would put one
   question twice. A blocker a person has written after (`answers`' :words — a note, an approval,
   a design they wrote) is answered in their words, though nobody answered the blocker itself."
  [project ws-id run-id decision answers]
  (boolean
   (some #(or (= (str run-id) (get-in % [:design-ask :run-id]))
              (and (= (:seq decision) (get-in % [:design-ask :decision-seq]))
                   (nil? (answer-to project ws-id %))
                   (not (person-entry-since? project ws-id answers (:seq %)))))
         (ws/entries-of project ws-id :blocker))))

(defn- record-asked!
  "Record what a run's end leaves the person: `rec`, the decision as its reconciled set leaves it —
   unless `holds?`, when `decision`, already on the ledger, holds all of it — and, given `blocker-of`
   (the decision's seq to the blocker), the one blocker over the decision that holds what it asks.
   `{:seq n :blocker b}`. Where `rec` could not be written nothing is parked — a blocker over a
   decision that does not hold its questions asks what no later run reads back — and the answer is
   `{:unrecorded {:refused r :questions [text …]}}`, for the run to end on (`settle-run-asks!`)."
  [ledger decision rec holds? blocker-of]
  (let [written (when-not holds? (append! ledger rec))
        n       (if holds? (:seq decision) (:seq written))]
    (if n
      (cond-> {:seq n}
        blocker-of (assoc :blocker (append-stop-blocker! ledger (blocker-of n))))
      {:unrecorded (cond-> {:questions (mapv :text (:questions rec))}
                     (:refused written) (assoc :refused (:refused written)))})))

(defn- still-asked
  "The questions of `chain` that `decision`, the judgement a run ends on, still asks: each one it
   poses (`posed-questions`) about a claim one of its findings asks the person about (`asked-ids`)
   or refutes (`refuted-ids`), as the kept entries of a reconciled set. A question is about the
   claim `decision` maps it to (:question-claims), else every claim its :asks-about names, else
   the claim `chain` carries for it.

   No judge reads what a run's end reconciles, so a settlement there — or an :applied-in naming a
   design this judgement still finds the contradiction in — stands unchecked until a later run
   derives the question again. These reach the person as the judge asked them."
  [decision chain]
  (let [live     (into #{} (mapcat #(concat (asked-ids %) (refuted-ids %))) (:findings decision))
        posed?   (into #{} (map :id) (posed-questions decision))
        about    (into #{} (map (comp first clause-ref)) (:asks-about decision))
        claim-of #(get (:question-claims decision) %)
        ids-of   (fn [{:keys [id claim]}]
                   (cond (claim-of id)  #{(claim-of id)}
                         (seq about)    about
                         :else          (into #{} (remove str/blank?) [claim])))]
    (into [] (keep (fn [{:keys [id] :as q}]
                     (when (and (posed? id) (some live (ids-of q)))
                       (merge {:questions [id] :claim (or (claim-of id) (question-claim decision))}
                              (select-keys q question-words)))))
          chain)))

(defn- end-of-run-ask!
  "The stop of design run `run-id` at its end `final`, whatever ended it but convergence — a run
   converges holding nothing, and a round whose chain holds a question stops for it
   (`detail-never-interrupts`) rather than converge. Every other end — the engine's (its wall clock,
   a judge's budget, the cap, a stall, no progress), the record pipeline's own (an amender that
   failed to launch, was limited, declined or had nothing to do, a tree that moved, an append the
   ledger refused) and any added later — leaves no next judge to read what the chain holds, so no
   list of them is kept for one to fall out of. A dry run reads nothing, so it reconciles nothing,
   and a run whose stop already failed to pose what it asks (`pose-the-rest`) ended :unposed
   asking no one: posing it again here would park a blocker under that end.

   The run's questions are `held-questions` over the decision it operates on (`run-decision`) and
   the lines its last amend stage could not repair (`amend-questions`): those the decision still
   asks kept as it asks them (`still-asked`), the rest reconciled, and the blocker
   appended — every question marked :unreconciled when two reads yield no set, or the kept ones,
   carrying the ordered ones — unless they already stand before the person (`already-asked?`) or
   the set keeps none. A reconciled set is recorded whether or not a blocker follows: the decision
   as the set leaves it (`reconciled-record` — its :settled-questions and :ordered-questions, which
   `ordered-owed` hands the next run's amender) is appended again when the set changed what it
   holds, and the blocker is parked over that entry. The blocker's seq.

   Where the decision's questions already stand before the person on another run's blocker, the
   lines this run's amend stage raised are still this run's to ask: they alone are reconciled and
   put to the person, the decision's own questions carried on its record as they stand."
  [[project ws-id :as ledger] run-id final]
  (when-not (or (#{:converged :unposed} (:status final)) (get-in final [:config :dry-run?]))
    (let [decision (run-decision ledger run-id final)
          design   (when decision (ws/entry-at-seq project ws-id (:design-seq decision)))
          lines    (get-in final [:carry :amend-questions])
          {:keys [answers chain]}
          (when decision
            (held-questions ledger run-id design decision lines))
          asked?   (when decision (already-asked? project ws-id run-id decision answers))
          ;; This run's own blocker asked everything it held; another run's asked only the
          ;; decision's questions, and the lines `held-questions` numbers last are not among them.
          own?     (and asked? (some #(= (str run-id) (str (get-in % [:design-ask :run-id])))
                                     (ws/entries-of project ws-id :blocker)))
          standing (when (and asked? (not own?)) (posed-questions decision))
          chain    (cond (not asked?) chain
                         own?         []
                         :else        (vec (take-last (count lines) chain)))]
      (when (and decision (seq chain))
        (let [config  (:config final)
              held    (still-asked decision chain)
              held?   (into #{} (mapcat :questions) held)
              ;; The reading judges only what the judgement no longer asks (`still-asked`).
              r       (let [r (reconcile-twice (into [] (remove (comp held? :id)) chain) answers
                                               (:design-seq decision)
                                               {:cwd (or (:code-cwd config) (:cwd config)) :run-id run-id
                                                :reviewer (:reviewer config) :budget (:budget config)
                                                :label "reconcile-at-end"})]
                        (cond-> r (= :reconciled (:outcome r)) (update :kept #(into held %))))
              text-of (into {} (map (juxt :id :text)) chain)]
          (binding [*pose-round* {:cwd (or (:code-cwd config) (:cwd config)) :run-id run-id
                                  :reviewer (:reviewer config) :budget (:budget config)
                                  :label "pose-at-end"}]
            (cond
              ;; Every question the chain holds is put to the person — and recorded first, as the
              ;; decision the blocker is over, so the next run reads them as asked (`answered`,
              ;; `unanswered-ask`) and not only off a blocker no run reads back into its chain.
              ;; Each in words a design judge posed (`pose-the-rest`), or no one is asked.
              (= :unreconciled (:outcome r))
              (let [standing (when (seq standing)
                               (mapv (fn [{:keys [id] :as q}]
                                       (merge {:id id :claim (or (get (:question-claims decision) id) (question-claim decision))}
                                              (select-keys q question-words)))
                                     standing))
                    all      (:kept (all-kept (into (vec standing) chain)))
                    p        (pose-the-rest design all)]
                (if (:unposed p)
                  (select-keys p [:unposed])
                  (let [kept   (:kept p)
                        ids    (into #{} (map :id) chain)
                        posed  (into #{} (map :id) (posed-questions decision))
                        rec    (asking-record (if (every? posed (map :id chain))
                                                (with-posed-words (dissoc decision :seq :at) kept)
                                                (reconciled-record (dissoc decision :seq :at)
                                                                   {:kept kept :settled [] :ordered []} chain))
                                              (map :text kept))]
                    ;; A decision already posing every question of the chain, in the words the
                    ;; stop asks, holds them as asked.
                    (record-asked! ledger decision rec (and (every? posed (map :id chain)) (= decision (with-posed-words decision kept)))
                                   #(stop-blocker rec % run-id (:summary p)
                                                  (filterv (comp ids first :questions) kept) nil true)))))
              :else
              (let [p (when (seq (:kept r)) (pose-the-rest design (:kept r)))]
                (if (:unposed p)
                  (select-keys p [:unposed])
                  (let [r     (cond-> r p (assoc :kept (:kept p)))
                        qc    (fn [id] (or (get (:question-claims decision) id) (question-claim decision)))
                        ;; The decision's questions another run's blocker stands over stay on its record.
                        r'    (cond-> r
                                (seq standing)
                                (update :kept #(into (mapv (fn [{:keys [id] :as q}]
                                                             (merge {:questions [id] :claim (qc id)}
                                                                    (select-keys q question-words)))
                                                           standing)
                                                     %)))
                        rec   (cond-> (reconciled-record (dissoc decision :seq :at) r' chain)
                                (seq (:kept r')) (asking-record (map :text (:kept r'))))
                        held  [:questions :asks :asks-settled :settled-questions :ordered-questions :kept-claims
                               :question-claims]]
                    (record-asked! ledger decision rec (= (select-keys rec held) (select-keys decision held))
                                   (when (seq (:kept r))
                                     #(stop-blocker rec % run-id (:summary p) (:kept r)
                                                    (mapv (fn [o] (cond-> o (text-of (:id o)) (assoc :text (text-of (:id o)))))
                                                          (:ordered r))
                                                    false)))))))))))))

(defn ^{:malli/schema [:=> [:cat :any :any :map] :any]}
  settle-run-asks!
  "Settle what run `run-id` leaves asked when it ends, `final` its terminal ctx. A run that ended
   on anything but convergence with questions its chain still holds stops for the person there
   (`end-of-run-ask!`): the questions of the decision it operates on are reconciled (`reconcile-twice`) and what
   the set keeps is put to the person as the run's one blocker (`stop-blocker`), its ordered
   questions carried on it for the next run — unless the run already appended its blocker. What the
   set settled and ordered is recorded on the ledger whether or not anything is kept. And a
   blocker a run of the earlier gate left open over one of its asks is withdrawn, unless the run
   ended :asked on that same question. Never throws.

   `{:unrecorded {:refused :questions}}` when the decision recording what the run's end asks could
   not be written (`record-asked!`): nothing was parked, and the run is to end saying so, naming the
   questions, as a stop whose decision the ledger refused ends `:unrecorded`. `{:unposed {:questions
   :summary? :why}}` when what it would ask could not be posed in two answers (`pose-the-rest`):
   nothing was recorded or parked, and the run is to end `:unposed`, naming them. Else `{}`."
  [[project ws-id :as ledger] run-id final]
  (when (and project run-id)
    (let [asked (try (end-of-run-ask! ledger run-id final) (catch Exception _ nil))]
      (try
        (doseq [b (run-asked-blockers project ws-id run-id)
                :when (nil? (answer-to project ws-id b))
                :let [asked (ws/entry-at-seq project ws-id (get-in b [:standing-ask :decision-seq]))]
                :when (not (and (= :asked (:status final))
                                (= (str/trim (str (:asks asked)))
                                   (str/trim (str (get-in final [:record :asks]))))))]
          (ws/append-entry! project ws-id {:kind :blocker-answered}
                            (pr-str {:format :blocker-answered :blocker-seq (:seq b) :by :nido
                                     :summary (str "The run that asked it ended " (name (:status final))
                                                   " no longer asking it.")})))
        (catch Exception _ nil))
      (select-keys asked [:unrecorded :unposed]))))

(defn- asked-standing
  "`ctx` ended :asked on the question a run left on `ledger` (`unanswered-ask`), launching no judge
   or amender: the round would judge the record that run left, at the tree it judged, with nothing
   a person wrote since, so it could only derive again the question already waiting for them. The
   ask is the round's :record and :reused-seq, as a standing judgement is. Nil when the
   round must judge: past round 1, under repair, or `worktree` is not the tree the ask was read at."
  [ctx ledger worktree]
  (when (and (= 1 (:iter ctx)) (not (get-in ctx [:carry :under-repair])))
    (when-let [ask (unanswered-ask ledger)]
      (when (and (:code-identity ask) (= (settled/code-identity worktree) (:code-identity ask)))
        (let [[project ws-id] ledger
              record (ws/entry-at-seq project ws-id (:seq ask))]
          (-> (assoc ctx :record record :findings [] :status :asked :control :escalate
                     :asked-by :standing :asked-seq (:seq ask) :standing-ask ask
                     :judged-seq (:design-seq ask) :reused-seq (:seq ask))
              (operating-on (:seq ask))))))))

(defn- outgrown-reading
  "`ctx` ended :worktree-outgrew when the run reads its worktree in place (`:in-place-design` —
   `nido.review.tree/reading`'s `{:dir …}`, chosen when the worktree differed from its fork point
   only in what it declares) and the worktree now differs from that fork point outside its spec
   dirs: code has appeared beside the declaration, and a judge reading the worktree would judge the
   design against a draft of its own build. `:outgrew` is the reading a run started now would
   take. Nil while the worktree still declares and nothing more, or when jj will not say which
   paths differ — not knowing is no evidence the tree moved."
  [ctx ledger rev]
  (let [{:keys [cwd in-place-design]} (:config ctx)]
    (when in-place-design
      (let [now (tree/reading :design (first ledger) cwd rev)]
        (when (number? (:ahead now))
          (assoc ctx :status :worktree-outgrew :control :stop
                 :outgrew (select-keys now [:rev :overlay :ahead])))))))

(defn- independent-of-ask
  "The findings of `derivable` an amender may repair while the question `asked` puts to the person
   waits: each filed under claims of which none is one the ask is about — its :asks-about, by claim
   or clause, and the claims of every finding of `findings` it puts to the person — and none
   `disputed?`. A finding filed under no claim is never shown independent of the question."
  [asked findings derivable disputed?]
  (let [about (into #{} (map (comp first clause-ref))
                    (concat (ask-ids asked) (mapcat named-ids (filter :for-person findings))))]
    (filterv #(let [ids (named-ids %)]
                (and (seq ids) (not-any? about ids) (not (disputed? %))))
             derivable)))

(defn- amend-before-ask
  "`asked`, a design round ended :asked over `prev`, after `amend!` has run over it holding only
   `fs` (`independent-of-ask`) — the amender shown the record's derivable filings under their claims
   alone. The run still ends :asked on the record and findings it asked over; the amendment rides as
   :amended-before-ask — the claims it was handed, the entry it appended, or the status it ended on."
  [asked fs prev amend!]
  (let [ids (into #{} (mapcat named-ids) fs)
        rec (:record asked)
        out (amend! (-> (dissoc asked :status :error)
                        (assoc :findings fs :judged-seq (:seq prev))
                        (assoc-in [:record :findings]
                                  (filterv #(or (:for-person %) (contains? ids (some-> (:claim-id %) str)))
                                           (:findings rec)))))]
    (-> (dissoc out :error)
        (merge (select-keys asked [:status :control :record :findings :error]))
        (assoc :amended-before-ask
               (cond-> {:claims (vec (sort ids))}
                 (:amended? out) (assoc :seq (:appended-seq (peek (:history out))))
                 (:status out)   (assoc :status (:status out))
                 (:error out)    (assoc :error (:error out)))))))

(declare judge-design ledger-asked amend-design!)

(defn- switched-reading
  "`ctx` ended :tree-switched when the run chose its tree once for a revision (`:read-at`, absent
   when it was handed a tree) and the `kind` record its judge would read now — `named`, else the
   newest — names another (`surveyed-revision`): a record appended mid-run, by someone other than
   this run's amender, whose survey is of another tree. `:switched` says both. Else, for a run
   reading its worktree in place, :worktree-outgrew when code has appeared there beside the
   declaration (`outgrown-reading`). Nil otherwise: the one check that the tree a judge or amender
   is about to read is still the tree the run is bound to."
  [ctx kind named]
  (let [read-at (:read-at (:config ctx))
        ledger  (ledger-of (:config ctx))
        now     (when (or read-at (:in-place-design (:config ctx)))
                  (surveyed-revision ledger kind named))]
    (or (when (and read-at ledger (not= (:rev read-at) now))
          (assoc ctx :status :tree-switched :control :stop
                 :switched {:read (:rev read-at) :names now}))
        (outgrown-reading ctx ledger (if read-at (:rev read-at) now)))))

(defn- ordered-owed
  "What earlier runs over `design`'s lineage ordered an amender and no amendment has accounted for:
   the :ordered-questions of every decision on that lineage (`lineage-of` — a run's own amendments
   extend it, so an order recorded on the design a run judged reaches the design it ended on)
   appended after `design`, and those a design run's stop blocker carried over such a decision —
   one per question and answer, with the newest decision carrying any, or nil. A design appended
   after an order is the amendment that applied it, or a person's rewrite: nothing before it is
   owed. An order whose amender failed, was limited or changed nothing stays owed."
  [[project ws-id] design]
  (when (and project (:seq design))
    (try
      (let [after  (filterv #(> (long (:seq %)) (long (:seq design)))
                            (sort-by :seq (lineage-of project ws-id :design-decision :design-seq design)))
            seqs   (into #{} (map :seq) after)
            from-b (into [] (comp (map :design-ask)
                                  (filter #(seqs (:decision-seq %)))
                                  (mapcat :ordered-questions))
                         (ws/entries-of project ws-id :blocker))
            owed   (->> (concat (mapcat :ordered-questions after) from-b)
                        (reduce (fn [m o] (cond-> m (not (m [(:id o) (:answer o)])) (assoc [(:id o) (:answer o)] o)))
                                (array-map))
                        vals vec)
            newest (or (last (filter #(seq (:ordered-questions %)) after))
                       (some #(when (some (fn [b] (and (= (:seq %) (get-in b [:design-ask :decision-seq]))
                                                       (seq (get-in b [:design-ask :ordered-questions]))))
                                          (ws/entries-of project ws-id :blocker))
                                %)
                             (rseq after)))]
        (when (seq owed) {:decision newest :ordered owed}))
      (catch Exception _ nil))))

(defn- ordered-first
  "`ctx` handing an earlier run's ordered questions over `design` (`ordered-owed`) to this run's
   amender as its first step — before any standing-ask stop and before a judge — or nil: past round
   1, under repair, or nothing ordered is owed. Each question is the change its person's answer
   orders (`ordered-findings`); the decision they were ordered at is the round's record, without its
   :asks-about: what it asked is answered — the orders apply those answers — or stands on its stop's
   blocker, so the judge's scope over the questions it ordered does not hold the amender back from
   applying them (`asked-scope`)."
  [ctx ledger design]
  (when (and (= 1 (:iter ctx)) (not (get-in ctx [:carry :under-repair])))
    (when-let [{:keys [decision ordered]} (ordered-owed ledger design)]
      (-> (assoc ctx :record (-> decision (assoc :recommend :amend) (dissoc :asks-about))
                 :findings (ordered-findings ordered (question-claim decision))
                 :judged-seq (:seq design) :reused-seq (:seq decision)
                 :ordered-first (mapv :id ordered))
          (operating-on (:seq decision))))))

(defn- run-design-judge-stage
  [ctx]
  (let [{:keys [cwd code-cwd run-id]} (:config ctx)
        ledger (ledger-of (:config ctx))
        ;; Resolved once, so the design checked against the run's tree is the design judged.
        design (when-let [[project ws-id] ledger] (newest-design project ws-id))]
    (or (when-not (ledger-lost ctx ledger)
          (or (switched-reading ctx :design design)
              (ordered-first ctx ledger design)
              (asked-standing ctx ledger (or code-cwd cwd))))
        (judge-design ctx design))))

(defn- judge-design
  [ctx design]
  (let [{:keys [cwd code-cwd run-id reviewer]} (:config ctx)
        ;; What the judge is not asked to check, read at the tree it is about to read, from
        ;; every ledger the design's unit reaches — never this run's history. A role's players
        ;; are the effective model's, as the round resolves them: a role kept from the baseline
        ;; is not restated, and its players are still what a claim about it rests on.
        [project ws-id :as ledger] (ledger-of (:config ctx))
        {:keys [listing reading]} (reading-for project (or code-cwd cwd) design)
        inherited (inherited-stale ctx ledger :design-decision design)
        {:keys [standing single owed settled knock-ons prior]}
        (judge-inputs project ws-id :design design reading (when design (effective-design ledger design)) run-id
                      (concat (get-in ctx [:carry :stale]) (keys inherited)))
        ;; A decision that would not proceed, standing at this tree: the round points at it rather
        ;; than asking a judge again, and goes on as that decision sends it — to the amender, or to
        ;; the person it asks.
        stands? (complement report/proceeds?)
        lost    (ledger-lost ctx ledger)
        decided (person-decided project ws-id design)
        reused  (standing-judgement ctx ledger :design-decision :design-seq design reading stands?)
        newest  (newest-judgement ledger :design-decision :design-seq design)
        again   (rejudged ctx ledger design reading newest stands?)
        judge   (round-judge ctx reviewer again newest)
        asked   (cond reused #{} design (decision-asked design settled))
        judged  (when-not (or lost reused)
                  (design-decision!
                   {:cwd cwd :ledger ledger :code-cwd code-cwd :run-id run-id
                    :reviewer judge :budget (get-in ctx [:config :budget])
                    :executed (executed-readings ctx design judge)
                    :design design :settled settled :prior prior :listing listing
                    :stale (merge inherited (stale-questions ctx))
                    :code-identity (:code-identity reading)
                    :subject-identities (:subject-identities reading)
                    :label (round-label :design-decision (:iter ctx))
                    :amend-questions (get-in ctx [:carry :amend-questions])
                    :asked-at (:seq (:record ctx))
                    :disputes (disputes-for-judge (:history ctx) (:iter ctx) asked)}))
        record (or lost
                   reused
                   (-> (dissoc judged :tree-moved)
                       (stamp-run (:config ctx))
                       (with-readings #(or (report/proceeds? %) (asks-only? %))
                                      {:standing standing :single single :owed owed :settled settled :prior prior
                                       :knock-ons knock-ons
                                       :carried (carried-readings ctx design)
                                       :ask (carried-ask ctx design)
                                       :held (run-held-clauses project ws-id :design-decision run-id)
                                       :accepted (:decided decided)
                                       :asked asked
                                       :unread-amendment? (unread-amendment? ctx)})
                       (with-settled-skips (some? judged) (boolean (and project design)) settled ws-id)))
        ;; As the baseline round counts it, over the design's own lineage and this decision — which,
        ;; reused, the lineage already holds.
        lineage (if (and project design)
                  (lineage-of project ws-id :design-decision :design-seq design)
                  [])
        running (when-not (:outcome record)
                  (refuted-running design (into lineage (when-not reused [record]))
                                   (judged-texts project ws-id :design-seq)))
        ;; A claim whose declaration states something else is the amender's, before a proceed or
        ;; a second reading can end the run over it — found here rather than by whichever reading
        ;; opens canvas/, read off the listing the judge was handed, so it costs nothing a round
        ;; was not already paying for.
        drifted (if (and project design listing (:format record) (not reused))
                  (mapv #(assoc % :claim-ids [(:claim-id %)])
                        (drifted-statements design listing (:granted decided)))
                  [])
        ;; Every append below writes `record`; a reused one is on the ledger already — unless the
        ;; round's stop changed it (`reconciled-record`), which is then written as the round's own,
        ;; so what a stop settled, ordered or kept is recorded however the judgement was had.
        put!    (fn [ledger record]
                  (let [bare #(dissoc % :seq :at :trajectory)]
                    (cond (not reused)                      (append! ledger record)
                          (= (bare record) (bare reused))   (reused-answer reused)
                          :else                             (append! ledger (dissoc record :seq :at)))))
        ;; A derivation check is never spent: no amender can weaken one (`spent`).
        spent-now (spent running (every-pred (complement (into #{} (map str) (report/design-checks design)))
                                             (judged-subjects record)))
        awaiting  (awaiting-person spent-now (check-statuses record) (:findings record)
                                   (ledger-asked project ws-id design))
        record (cond-> record
                 (seq spent-now) (assoc :spent spent-now)
                 (seq awaiting)  (assoc :spent-awaiting awaiting))
        ctx    (merge (-> (assoc ctx :settled settled :refuted-running running
                                 :refuted-with (refutations (into lineage (when-not reused [record])))
                                 :spent spent-now :spent-awaiting awaiting
                                 :inherited-stale inherited)
                          (update :carry dissoc :stale :stale-because)
                          (judged-by-carry record)
                          (refuted-by-carry record)
                          (cond-> ledger (assoc-in [:carry :ledger] ledger)))
                      (when (:seq design) {:judged-seq (:seq design)})
                      (when-let [m (:tree-moved judged)] {:tree-moved m})
                      (when again {:rejudged again})
                      (when-let [c (seq (continues project run-id (:iter ctx) (merge owed standing) running lineage))]
                        {:continues (vec c)})
                      (when-let [h (when (and (= 1 (:iter ctx)) (not (get-in ctx [:carry :under-repair])))
                                     (by-hand ledger :design :design-seq design
                                              (continues project run-id (:iter ctx) (merge owed standing) running lineage)
                                              lineage))]
                        {:by-hand h})
                      (when-let [k (seq (knock-on-rows knock-ons asked))] {:knock-ons (vec k)})
                      (when design (let [effective (effective-design ledger design)]
                                     (banking asked reading record (:tree-moved judged)
                                              #(settled/grounds design effective [%])))))
        traj   (trajectory (:history ctx))
        ;; The status a run ends on is a claim that the ledger holds this decision: an :asked
        ;; whose question was never written is a question no grant can answer and no later round
        ;; reads. So an append that wrote nothing ends the run :unrecorded, saying what it would
        ;; have ended as, rather than as the status the ledger cannot back — unless the ledger
        ;; refused it because its goal moved, which says why and where to go (`with-appended`).
        ;; `rec`, where given, is the record the stop left (`reconciled-record`) in place of the round's.
        final! (fn final!
                 ([c] (final! c record))
                 ([c rec]
                 (let [answer (put! ledger (cond-> rec (seq traj) (assoc :trajectory traj)))
                       c      (with-appended c answer)]
                   (if (or (:seq answer) (= :goal-superseded (:status c)))
                     c
                     (assoc c :status :unrecorded :control :escalate
                            :unrecorded {:would-have-ended (:status c)
                                         :ledger (when project (str (name project) "/" ws-id))})))))
        ;; What the round hands on: to its amender on the last branch below, and with a refuted
        ;; premise to the re-survey and the amendment after it.
        filed     (fn [{c :check}] (filter #(= c (:check %)) (:findings record)))
        ;; A broken check's filings by whose they are, each half its own handle: [person? filings].
        ;; Handed whole, a check mixing the two names the person's claims to the amender, which
        ;; then disputes a line it half repaired, and the dispute is keyed on the claim it
        ;; conceded. Only an :ask marks a finding the person's, so on any other recommendation
        ;; this is the whole check, as one. A check with nothing filed is the amender's
        ;; (`for-person?`).
        halves    (fn [c]
                    (let [all (filed c)
                          person (filterv :for-person all)
                          derivable (filterv (complement :for-person) all)]
                      (cond-> []
                        (or (seq derivable) (empty? all)) (conj [false derivable])
                        (seq person)                      (conj [true person]))))
        claims-of #(into [] (comp (keep (fn [f] (not-empty (str (:claim-id f))))) (distinct)) %)
        ;; What a broken check with no claim to name is told apart by, and what tells one
        ;; counterexample to it from the next: the code its findings cite.
        evidence-of #(into [] (comp (mapcat :evidence) (distinct)) %)
        ;; The amender's lines for one half: one per claim its filings name, and one per filing
        ;; that names none. One line per check let an amender answering per claim number a line
        ;; past the list, and left a claimless filing beside a claim-bound one out of every line.
        ;; The person's half is their question, handed to no amender, and stays one.
        split     (fn [person? fs]
                    (if (or person? (empty? fs))
                      [fs]
                      (let [id #(not-empty (str (:claim-id %)))]
                        (into (mapv (fn [c] (filterv #(= c (id %)) fs)) (claims-of fs))
                              (comp (remove id) (map vector))
                              fs))))
        handle    (fn [f] (assoc f :disputed-n (disputed-n (:history ctx) design-finding-base-key f)))
        ;; A finding that broke none of the four, carried under the claim it is about.
        ;; `amend` is `a derivable defect in the record itself` and `resurvey` is `the
        ;; PREMISE is wrong`, and neither has a check a finding could name, so every
        ;; finding motivating one names none BY CONSTRUCTION — which is also the shape
        ;; `settled-block` asks the judge for when a settled claim turns out false. A
        ;; round that carried only its broken checks would hand an amender nothing on
        ;; exactly the two recommendations that mean repair the record. One filed under a
        ;; check this decision ruled held is carried the same way, the check it named kept
        ;; as :filed-under: the amender is handed it regardless, so leaving it out here
        ;; only hides the repair from the report and from every identity read off these.
        statuses       (check-statuses record)
        claim-findings (into [] (comp (filter #(claim-finding? statuses %))
                                      (map #(handle (cond-> (-> %
                                                                (dissoc :check)
                                                                (assoc :claim-ids
                                                                       (into [] (keep (comp not-empty str))
                                                                             [(:claim-id %)])))
                                                      (:check %) (assoc :filed-under (:check %))))))
                             (:findings record))
        findings  (raised-since
                   design-finding-base-key (:iter ctx) (:history ctx)
                   (-> (vec (for [c (broken-checks record)
                                  [person? half] (halves c)
                                  fs (split person? half)]
                              (handle (cond-> (assoc c :claim-ids (claims-of fs))
                                        (seq (evidence-of fs)) (assoc :evidence (evidence-of fs))
                                        person?                (assoc :for-person true)))))
                       (into claim-findings)
                       (into (map handle) drifted)))
        disputed?   #(>= (:disputed-n %) 2)
        ;; Every question the chain holds: the posed ones, and each settlement of the judge's that
        ;; names no change carrying it (`unapplied-settlements`) — an answer that may still order an
        ;; amendment, which only the stop's reconciling read can tell (`one-reconciled-ask`).
        questions   (chain-questions record)
        derivable   (filterv (complement :for-person) findings)
        ;; The iteration cap reached at this round: a stop here cannot go back to amend.
        cap?        (let [cap (get-in ctx [:config :max-iters])]
                      (boolean (and cap (>= (long (or (:iter ctx) 1)) (long cap)))))
        ;; The one place a run stops for the person (`detail-never-interrupts`): every question its
        ;; chain holds is reconciled as one set (`reconcile-twice`), and the stop's `kind` —
        ;; :invalidating, :questions, :open-questions or :cap — the read's result and whether the
        ;; run may go on decide what follows, in that order (`one-reconciled-ask`).
        stop        (fn [kind]
                      (let [;; What the run holds open, derived as its end derives it: the
                            ;; amend stage's lines were the judge's to read this round.
                            ;; A judgement taken from the ledger read none of them, so they are
                            ;; the carry's still.
                            {:keys [answers chain]} (held-questions ledger run-id design record
                                                                    (when-not judged
                                                                      (get-in ctx [:carry :amend-questions])))
                            r       (reconcile-twice chain answers (:seq design)
                                                     {:cwd (or code-cwd cwd) :run-id run-id :reviewer judge
                                                      :budget (get-in ctx [:config :budget])
                                                      :label (str "reconcile-round-" (:iter ctx))})
                            text-of (into {} (map (juxt :id :text)) chain)
                            base    (assoc ctx :underivable (underivable-checks record) :stop-kind kind
                                           :reconciled (select-keys r [:outcome :why]))
                            ;; `rec-of` is the decision the stop records, from the kept entries as
                            ;; it asks them: posed first, every word a design judge's
                            ;; (`pose-the-rest`), or the run asks no one and ends :unposed, naming
                            ;; them, with nothing recorded or parked.
                            ask!    (fn [rec-of kept ordered unreconciled?]
                                      (let [p   (binding [*pose-round* {:cwd (or code-cwd cwd) :run-id run-id :reviewer judge
                                                                        :budget (get-in ctx [:config :budget])
                                                                        :label (str "pose-round-" (:iter ctx))}]
                                                  (pose-the-rest design kept))]
                                        (if (:unposed p)
                                          (assoc base :record record :findings findings :control :escalate
                                                 :status :unposed :unposed (:unposed p))
                                      (let [kept (:kept p)
                                            rec (asking-record (rec-of kept) (map :text kept))
                                            c (final! (assoc base :record rec :findings findings
                                                             :control :escalate :status :asked)
                                                      rec)
                                            ;; A reused judgement the stop left as it stood is the
                                            ;; entry asked over, unless this run's stop already
                                            ;; asked over it: a blocker another run left there is
                                            ;; that run's ask, not this stop's.
                                            ;; Only an entry this stop wrote or took holds what it
                                            ;; asks: one the ledger refused parks nothing, and the
                                            ;; run ends :unrecorded, or :goal-superseded (`final!`).
                                            n (when-not (#{:unrecorded :goal-superseded} (:status c))
                                                (or (:appended-seq c)
                                                  (when-let [r (:reused-seq c)]
                                                    (when-not (some #(and (= r (get-in % [:design-ask :decision-seq]))
                                                                          (= (str run-id) (str (get-in % [:design-ask :run-id]))))
                                                                    (when project (ws/entries-of project ws-id :blocker)))
                                                      r))))]
                                        (if n
                                          (let [b (append-stop-blocker!
                                                   ledger (stop-blocker rec n run-id (:summary p) kept ordered unreconciled?))]
                                            (cond-> c b (assoc :stop-blocker b)))
                                          c)))))
                            ;; An invalidating question stops the run, but not the repairs it cannot
                            ;; change: once it is asked, the derivable findings filed only under claims
                            ;; outside what it is about (`independent-of-ask`) go to one amender, and the
                            ;; run ends :asked over the amendment — judged by the run that reads the
                            ;; answer. The amend guard holds every claim the ask is about.
                            ask!    (if (and (= :invalidating kind)
                                         (not (get-in ctx [:config :dry-run?]))
                                         (not= :resurvey (:recommend record))
                                         (empty? (refuted-premise-ids record)))
                                      (fn [rec-of kept ordered unreconciled?]
                                        (let [c  (ask! rec-of kept ordered unreconciled?)
                                              fs (independent-of-ask (:record c) findings derivable disputed?)]
                                          (if (and (= :asked (:status c)) (seq fs) design)
                                            (amend-before-ask c fs design
                                                              #(amend-design! % (:recommend (:record c))
                                                                              (stages/cited-baseline ledger design)))
                                            c)))
                                      ask!)]
                        (cond
                          ;; Every question the chain holds is asked, and recorded on the decision
                          ;; the blocker is over — an amend stage's line and a judge's settlement
                          ;; naming no change included, which the judge's :questions do not hold.
                          (= :unreconciled (:outcome r))
                          (let [all (:kept (all-kept chain))]
                            (ask! (fn [kept]
                                    (if (every? (into #{} (map :id) (posed-questions record)) (map :id chain))
                                      (with-posed-words record kept)
                                      (reconciled-record record {:kept kept :settled [] :ordered []} chain)))
                                  all nil true))

                          ;; Not an invalidating stop, a question ordered to the amender, and the run
                          ;; may go on: back to amend, no blocker, the kept questions still in the chain.
                          (and (not= :invalidating kind) (seq (:ordered r)) (not cap?))
                          ;; The decision is recorded as what the run does next — an :amend — never
                          ;; as the :proceed or :ask it was judged: on the ledger it would read as
                          ;; proceeding (or asking) before the ordered amendment ran. An :amend
                          ;; carries what it amends; one judged with no finding carries the orders,
                          ;; under no claim, so they count as no refutation of one.
                          (let [ordered (mapv #(assoc % :text (text-of (:id %))) (:ordered r))
                                rec     (let [rec (reconciled-record record r chain)]
                                          (cond-> rec
                                            (#{:proceed :ask} (:recommend rec))
                                            (assoc :recommend :amend)
                                            (and (#{:proceed :ask} (:recommend rec)) (empty? (:findings rec)))
                                            (assoc :findings (mapv #(select-keys % [:claim :cites])
                                                                   (ordered-findings ordered nil)))))
                                amend   (into derivable (ordered-findings ordered (question-claim record)))]
                            (with-appended (assoc base :record rec :findings amend)
                                           (put! ledger rec)))

                          :else
                          (let [rec     (reconciled-record record r chain)
                                ordered (:ordered-questions rec)]
                            (cond
                              (seq (:kept r))
                              (ask! #(reconciled-record record (assoc r :kept %) chain) (:kept r) ordered false)

                              ;; Nothing left to ask, and an invalidating stop launches no amender:
                              ;; the run ends here, its ordered questions the next run's first step.
                              (= :invalidating kind)
                              (final! (assoc base :record rec :findings [] :control :stop :status :asks-settled) rec)

                              ;; Any other stop goes on, or ends, as its round would with no
                              ;; question open.
                              ;; Questions ordered and deferred to the next run at the cap: the
                              ;; decision owes their amendment, so it proceeds on nothing and the run
                              ;; ends, clearing nothing (`report/proceeds?`).
                              (and (= :open-questions kind) (seq ordered))
                              (final! (assoc base :record (dissoc rec :unpaired-recommend) :findings []
                                             :control :stop :status :asks-settled)
                                      (dissoc rec :unpaired-recommend))

                              (= :open-questions kind)
                              (let [rec    (dissoc rec :unpaired-recommend)
                                    answer (put! ledger (cond-> rec (seq traj) (assoc :trajectory traj)))
                                    status (proceeding-status ledger rec answer)]
                                (with-appended (assoc base :record rec :findings []
                                                      :status status
                                                      :control (case status :cleared :advance :stop))
                                               answer))

                              (some disputed? derivable)
                              (final! (assoc base :record rec :findings findings
                                             :control :escalate :status :disputed)
                                      rec)

                              (seq derivable)
                              (with-appended (assoc base :record rec :findings derivable) (put! ledger rec))

                              :else
                              (with-appended (assoc base :record rec :findings [] :control :next-round)
                                             (put! ledger rec)))))))]
    (cond
      (:outcome record)
      (with-appended (cond-> (assoc ctx :record record :status (:outcome record))
                       (:usage-limit record) (assoc :usage-limit (:usage-limit record)))
                     (put! ledger record))

      ;; An invalidating finding ends the run at this round, before any branch below that can
      ;; reach an amender — a refuted premise's included (`invalidating-stops-the-run`). Only a
      ;; first reading with no premise refuted goes on, to the other judge and no amender: its
      ;; weight is carried to that reading's decision (`with-readings`), which stops here.
      (and (invalidating? record)
           (or (seq (refuted-premise-ids record)) (seq drifted) (not (read-once? record))))
      (stop :invalidating)

      ;; A refuted premise outranks every other end the round could reach — a second reading, an
      ;; ask, a proceed, a dispute, an underivable check: the survey the design was judged over is
      ;; wrong there, so the round's next step is its re-survey (`refuted-premise-ids`), and what
      ;; else the round said is judged again over the corrected survey. ONE precedence decision,
      ;; taken here before any of them, so no branch below can be reached over a refuted premise.
      (seq (refuted-premise-ids record))
      (with-appended (assoc ctx :record record :findings findings
                            :underivable (underivable-checks record))
                     (put! ledger record))

      ;; Would proceed, or stop for a person over nothing derivable (`asks-only?`), on claims it read
      ;; once or on an amendment's first reading: appended as the reading it is — it does not
      ;; proceed, so it clears nothing — and read again before a person is asked, so a person is not
      ;; asked over a derivable defect one judge missed. An :ask's findings for the person are
      ;; still what it asked over, as :asked-findings, though it hands nothing on.
      (and (empty? drifted) (read-once? record))
      (let [answer (put! ledger record)
            person (when (= :ask (:recommend record)) (filterv :for-person (:findings record)))]
        (with-appended (second-reading (cond-> (assoc ctx :record record :findings []
                                                      :underivable (underivable-checks record))
                                         (seq person) (assoc :asked-findings person))
                                       design record (:seq answer))
                       answer))

      ;; A proceed over a question the reading before it in this run put to a person
      ;; (:unpaired-recommend): the question is still theirs, so the round stops for it as
      ;; an :ask does, and does not proceed (`report/proceeds?`). The decision is appended,
      ;; and the next round reads the person's answer.
      (and (empty? drifted) (:unpaired-recommend record)
           (report/proceeds? (dissoc record :unpaired-recommend)))
      (stop (if (invalidating? record) :invalidating :open-questions))

      ;; The judge's own recommendation, or — whatever it recommended — a round
      ;; whose only broken check is the advisory one: `report/proceeds?`, the
      ;; same answer the clearance and the position read. The second
      ;; is a guard and not a courtesy: the routing lives in the prompt, so
      ;; without it the rule is a third soft bar beside the two that have already
      ;; failed here. The broken check stays on the record, so the human still
      ;; reads the complaint; what it stops doing is spending a round on an
      ;; amender.
      ;; Would proceed but for open questions: a stop.
      (and (empty? drifted) (report/proceeds? record) (seq questions))
      (stop :open-questions)

      (and (empty? drifted) (report/proceeds? record))
      ;; Appending a proceeding decision is what clears the design, so the
      ;; status is decided AFTER the append. A clearance still owed and never
      ;; written is a write, not an ask — see `proceeding-status`.
      (let [answer (put! ledger (cond-> record (seq traj) (assoc :trajectory traj)))
            status (proceeding-status ledger record answer)]
        (with-appended (assoc ctx :record record :findings []
                              :underivable (underivable-checks record)
                              :status status
                              :control (case status
                                         :cleared :advance
                                         :stop))
                       answer))

      :else
      (cond
        ;; The judge's own ask. What reaches the amender is only what the questions do not cover;
        ;; going on to it, the round keeps the person's as :asked-findings — out of :findings,
        ;; which is what the amender answers and what the loop counts attempts and stalls on, but
        ;; in the round's history (`trajectory`). Whether the run stops is the finding's weight
        ;; and the stop rule's (`stop`), never whether derivable work remains.
        (= :ask (:recommend record))
        (cond
          ;; An invalidating finding stops the run at this round: no amender after it.
          (invalidating? record)
          (stop :invalidating)

          ;; Detail questions never interrupt: the derivable findings go to the amender, and the
          ;; questions ride the run's chain. Nothing is put to the person while the run runs.
          (and (seq derivable) (not-any? disputed? derivable))
          (if (and cap? (seq questions))
            (stop :cap)
            (with-appended (cond-> (assoc ctx :record record :findings derivable
                                          :underivable (underivable-checks record))
                             (some :for-person findings)
                             (assoc :asked-findings (filterv :for-person findings)))
                           (put! ledger record)))

          ;; Questions and nothing derivable, or a derivable finding that is disputed.
          (seq questions)
          (stop :questions)

          ;; Every question settled as the judge read it, and nothing derivable undisputed: a
          ;; disputed one ends the run as a dispute does; else another judge reads the round.
          (some disputed? derivable)
          (final! (assoc ctx :record record :findings findings
                         :underivable (underivable-checks record)
                         :control :escalate :status :disputed))

          :else
          (with-appended (assoc ctx :record record :findings [] :control :next-round
                                :underivable (underivable-checks record))
                         (put! ledger record)))

        ;; Questions the chain still holds, and a derivable finding that is disputed: a stop.
        (and (seq questions) (some disputed? findings))
        (stop :questions)

        (some disputed? findings)
        (final! (assoc ctx :record record :findings findings
                       :underivable (underivable-checks record)
                       :control :escalate :status :disputed))

        (and (seq findings) cap? (seq questions))
        (stop :cap)

        ;; Going on to the amender with questions in the chain: a decision that would proceed on
        ;; them anyway (a drifted statement, an advisory-only complaint) is recorded as the :ask it
        ;; holds, so the design is not cleared while the run still holds what it asks.
        (seq findings)
        (with-appended (assoc ctx :record record :findings findings
                              :underivable (underivable-checks record))
                       (put! ledger (cond-> record
                                      (seq questions) (asking-record (map :text questions)))))

        ;; Nothing to repair, and claims or relation ids it was handed that it neither confirmed
        ;; nor refuted: a proceed over them does not proceed (`report/proceeds?`). Left open for the
        ;; next round's judge, which is the other one; `stalled?` ends a run they never close.
        (or (seq (:unruled record)) (seq (:relation-unruled record)))
        (with-appended (assoc ctx :record record :findings [] :control :next-round
                              :underivable (underivable-checks record))
                       (put! ledger record))

        ;; Nothing an amender could repair, and a check the round could not derive at
        ;; all: what is left is the missing yardstick. An amender told to fix one would
        ;; amend a true record until the complaint stopped. Read off the CHECKS and
        ;; never off the absence of findings — a round can find nothing for reasons
        ;; that have nothing to do with a yardstick, and this status is a claim about
        ;; the yardstick.
        (seq (underivable-checks record))
        (final! (assoc ctx :record record :findings []
                       :underivable (underivable-checks record)
                       :control :escalate :status :underivable))

        ;; The round will not proceed, derived every check, broke none, and made no
        ;; finding. It has contradicted itself, so there is nothing to hand an amender and
        ;; no yardstick to blame. The decision is appended and its reason is what the
        ;; person reads.
        :else
        (final! (assoc ctx :record record :findings []
                       :underivable []
                       :control :escalate :status :nothing-to-amend))))))

(def design-judge-stage
  "Derive everything derivable, and stop the moment nothing is left.

   A round that refuted a premise (`refuted-premise-ids`) ends none of the ways below, whatever else
   it found or asked: its next step is the re-survey, and the design is judged again after it.

   Six ways to end here and only one of them is convergence-shaped. :asked
   escalates whoever the design owes: the judge said the repair is a person's
   decision, and an amender would make it for them. An ask that also found a
   derivable defect — a finding not marked :for-person — is a round first: that
   defect is the amender's, so the person is asked over a record already repaired
   of everything they were not needed for, and its question is parked as a blocker that
   round, so the person has it while the run amends; picking Stop there ends the run :asked
   at its next round. :proceed
   escalates because the ask is the point — unless nobody is owed one: a design
   the round cleared advances, and one whose clearance is still unwritten ends
   :clearance-contended, which the clearance stage finishes without re-running
   this round. A round holding nothing to repair and a check it could not derive
   ends :underivable, because there is nothing an amender could do about a
   missing yardstick. One holding nothing to repair and no such check ends
   :nothing-to-amend: it would not proceed and named nothing, which is the judge
   contradicting itself. A finding stated a third time after two objections
   escalates. A round that would proceed but left claims it was handed :unruled,
   or baseline ids :relation-unruled, does not proceed: the next round's judge rules them, and
   `stalled?` ends a run whose rounds keep leaving the same ones open. Nor does one that would proceed on a claim it confirmed on a first
   reading: it is appended :read-once and judged again (`second-reading`), so a
   proceed rests on two consecutive clean readings — and so does an :ask with
   nothing derivable, the other round that ends the run. Everything else is another
   round.

   What reaches the amender is every finding the round made, whether it broke one
   of the four derivations or none — one filed under a check the round ruled held
   broke none. `Nothing broke` is not `nothing to repair`:
   an amend or a resurvey has no check its findings could name, so on exactly the
   recommendations that mean repair the record, the checks say nothing."
  {:name :judge
   :run
   (with-veto design-finding-base-key run-design-judge-stage)})

(defn- resurvey-refutations
  "What the re-survey the design round in `ctx` calls for must put to its judge, each id with the
   finding naming it, as `settled/prior-findings` shapes it — `{id {:ws-id :seq :finding
   :restated? false}}` — for the nested baseline loop's `:refuted` and `:only`.

   With a premise refuted (`refuted-premise-ids`): the refuted ones `design` rests on
   (`model/premises`), and nothing else — a survey claim it does not rest on is no premise this
   round refuted. With none: every subject of `cited` a finding names that a judge can rule on
   (`settled/nothing-to-check?`), an element as much as a claim, because the round called the
   survey wrong over what those findings name. Empty when they name none.

   A finding names a subject by its :claim-ids or :claim-id, or by quoting it `[id]` in :cites
   (`settled/names?`) — one is often filed under the design's claim it undermines, and what it says
   is false in the survey is then only in what it cites. `:seq` is the decision that found it, nil
   when none was appended."
  [ctx ws-id cited design]
  (let [decision (:record ctx)
        n        (or (:appended-seq ctx) (:reused-seq ctx))
        refuted  (refuted-premise-ids decision)
        naming   (fn [id] (or (first (filter #(some #{id} (named-ids %)) (:findings decision)))
                              (first (filter #(settled/names? % id) (:findings decision)))))
        ids      (if (seq refuted)
                   (filter (set (model/premises cited design)) refuted)
                   (for [[id content] (sort-by key (settled/subjects cited))
                         :when (and (not (settled/nothing-to-check? content)) (naming id))]
                     id))]
    (into {} (for [id ids
                   :let [f (naming id)
                         r (some #(when (= id (:id %)) (:reason %)) (:premise-rulings decision))]]
               [id {:ws-id ws-id :seq n :restated? false
                    :finding {:claim-id id
                              :claim    (or (:claim f) (:note f) r)
                              :cites    (vec (:cites f))
                              :evidence (vec (:evidence f))}}]))))

(defn- resurvey-outcome
  "What a :sufficient nested baseline loop `out` did to the premise: :corrected when it appended a
   baseline, :held when a judge read the cited one and it stood, :carried when the run ended on a
   review no judge reached (`carried-review`) — the premise was not re-checked at all."
  [out]
  (cond
    (get-in out [:carry :under-repair])  :corrected
    (get-in out [:record :carried-from]) :carried
    :else                                :held))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  round-open
  "A record run's `run-loop` :open: what a round left open — the entry it judged, the subjects it
   confirmed on a first reading only, and what it left unruled — or nil before any judgement.

   Equal across two rounds exactly when neither settled, refuted or amended anything: settling a
   subject takes it off :read-once, an amendment moves :seq. design-loop-7d596499 read the same
   entry 25 rounds running, one judge confirming every subject once and the other leaving the same
   two :unruled, and each judge's round looked exactly like the last one that judge ran."
  [ctx]
  (when-let [n (:judged-seq ctx)]
    {:seq              n
     :read-once        (set (get-in ctx [:record :read-once]))
     :unruled          (set (get-in ctx [:record :unruled]))
     :relation-unruled (set (get-in ctx [:record :relation-unruled]))}))

(defn- nested-reviews
  "The baseline reviews the re-survey `nested-id` appended to `ws-id`'s ledger, oldest first; nil
   without a ledger or when it cannot be read."
  [nested-id [project ws-id]]
  (when (and project ws-id)
    (try (vec (sort-by :seq (filter #(= (str nested-id) (some-> (:run-id %) str))
                                    (ws/entries-of project ws-id :baseline-review))))
         (catch Exception _ nil))))

(defn- nested-amended
  "The :seq of every baseline the nested loop `out` appended, in order."
  [out]
  (vec (distinct (concat (keep :appended-seq (:history out))
                         (some-> (:amend-appended-seq out) vector)))))

(defn- resurvey-summary
  "What the re-survey `nested-id` did, ending on `out`, as the design round's amend phase reports
   it: `{:run-id :status :rounds}`, and when present `:amended-seqs` (the baselines its amendments
   appended), `:readings` and `:spent` of the subjects in `only` (`run-figures` over `reviews`, its
   `nested-reviews`), `:unfixable` and its last round's `:veto` (`record-round-veto`).

   The nested loop opens no stream of its own and its events are not folded into this run's
   report, so without this its rounds and amendments are read back only from the ledger or its
   run directory."
  [nested-id out only reviews]
  (let [ids     (into #{} (map str) only)
        figures (when (seq reviews) (try (run-figures reviews) (catch Exception _ nil)))
        of-only (fn [m] (not-empty (into (sorted-map) (filter (comp ids str key)) m)))
        amended (nested-amended out)
        readings (of-only (:readings figures))
        spent    (of-only (:spent figures))]
    (cond-> {:run-id (str nested-id) :status (some-> (:status out) name) :rounds (:iter out)}
      (seq amended)          (assoc :amended-seqs amended)
      readings               (assoc :readings readings)
      spent                  (assoc :spent spent)
      (seq (:unfixable out)) (assoc :unfixable (vec (:unfixable out)))
      (:veto out)            (assoc :veto (:veto out)))))

(def ^:private gave-up
  "The nested loop's endings that say only that it stopped getting anywhere — the engine's own
   stops. Every other ending carries something a reader must act on (a question, a refused or
   failed amendment, a retreat), and stays terminal whatever the premise came to."
  #{:no-progress :stalled :unfixable :max-iters})

(defn- quoted?
  "Whether `finding` names clause `key` or quotes its `text` (`quotes?`) in its claim, cites or
   evidence."
  [finding key text]
  (let [said (concat [(:claim finding)] (:cites finding) (:evidence finding))
        k    (re-pattern (str "(?<![\\w-])" (java.util.regex.Pattern/quote key) "(?!\\d)"))]
    (boolean (some #(or (re-find k (str %)) (quotes? % text)) said))))

(defn- resurvey-remainder
  "What a re-survey that gave up (`gave-up`) still repaired: the clauses it leaves open, each
   `{:key :text}`, when the premise the design round refuted came out corrected — nil otherwise.

   Corrected means every id of `refuted` (the nested loop's :only) was confirmed by a review of a
   baseline the nested loop itself appended (`out`'s amendments, `reviews` its `nested-reviews`).
   What stays open is the clauses of those ids the last review ruled false, and each must be one
   the design round did not cite: neither quoted nor named by the finding `refuted` carries for
   its id (`quoted?`), nor worded as a clause of `cited` — the baseline the design was judged
   against — that the finding quotes. A finding whose quotation matches no clause of `cited`
   says nothing of which clause it cited, and leaves the ending terminal; so does an id the last
   review refuted without ruling a clause false."
  [out refuted cited reviews]
  (let [amended (set (nested-amended out))
        last-r  (peek reviews)
        ids     (keys refuted)
        subjects (settled/subjects cited)]
    (when (and (gave-up (:status out)) last-r (seq ids))
      (let [per-id
            (for [id ids
                  :let [finding (get-in refuted [id :finding])
                        original (keyed id (subject-clauses (get subjects id)))
                        cited-cs (filter #(quoted? finding (:key %) (:text %)) original)
                        cited-ts (into #{} (map (comp words :text)) cited-cs)
                        open     (for [[k r] (sort-by key (:clause-readings last-r))
                                       :when (and (= :false (:ruling r)) (= id (first (clause-ref k))))]
                                   {:key k :text (:text r)})
                        corrected? (some #(and (amended (:baseline-seq %)) (some #{id} (:confirmed %)))
                                         reviews)
                        confirmed-now? (some #{id} (:confirmed last-r))]]
              (when (and corrected? (seq cited-cs)
                         (or confirmed-now? (seq open))
                         (not-any? #(or (quoted? finding (:key %) (:text %))
                                        (cited-ts (words (:text %))))
                                   open))
                (vec open)))]
        (when (every? some? per-id)
          (not-empty (vec (apply concat per-id))))))))

(defn- resurvey!
  "Repair the premise by running the baseline loop, then come back.

   The nested loop is handed what this round found wrong with the survey: the premises it refuted,
   else the survey subjects its findings name (`resurvey-refutations`). It may leave none of them
   settled: a re-survey ordered over a subject must put it to a judge, whatever its confirmations
   said before. It is narrowed to them by `:only` — every other subject is held outside its
   checks — because re-verifying the rest of the survey is the cost checking premises bounds. A
   round that named nothing a judge can rule on narrows nothing. What came of it travels as `:resurvey-outcome`, because the amender is told different things for a
   corrected premise and one a judge upheld.

   One nobody read ends the run :resurvey-carried. A nested loop handed no refutation, over a
   baseline whose subjects are all settled, carries an earlier review forward with no judge, and
   the premise the round called wrong was never re-checked: no amendment of the design can make
   it true, and the next round would read the same design against the same baseline.

   The nested loop is part of this run, under its claim: it opens no stream of its own, and every
   event it emits is kept on this run's stream as a `:within-run` record naming it
   (`:emit-within`, `frontend/within-emit-fn`), which this run's report does not fold — its rounds
   are not this run's rounds, and folding them in would renumber both. What it did reaches this
   run's report as `:resurvey-run` on the amend phase (`resurvey-summary`), whatever it ended on,
   and `bb nido:runs:show` reads its events by its id. It also writes the ledger —
   every baseline review and every superseding baseline — so the trajectory survives where a
   reader looks for it.

   A non-:sufficient outcome is terminal HERE, but for one: a nested loop that gave up after
   correcting the premise (`resurvey-remainder`). A design round cannot proceed on a baseline the
   baseline loop could not make true, and re-judging the design against it would produce a
   decision built on the premise that just failed. One whose every refuted premise a judge
   confirmed as amended, and whose open clauses are ones the design round never cited, made true
   what the round found false; it goes on to the design amend as :corrected, its open clauses as
   :resurvey-remainder, which the amender is told and the amend phase reports. Ending it there
   would leave the design findings the round also made unamended.

   Uncapped. A re-survey is only half a repair — the design is re-stated against
   the corrected baseline afterwards — so every cycle changes the record the next
   round judges, and the engine's own stall detector is what ends a run that has
   stopped getting anywhere. A count would stop it while it was still making
   progress, which is the one thing a convergence loop must not do."
  [ctx]
  (let [{:keys [cwd survey-cwd run-id budget reviewer]} (:config ctx)
        [project ws-id] (ledger-of (:config ctx))
        n   (count (filter :resurveyed (:history ctx)))
        nested-id (str run-id "-resurvey-" (inc n))
        ;; The baseline the design was JUDGED against, which is the only one whose
        ;; repair can change the verdict. A workstream may hold several — a
        ;; narrow follow-up written beside the broad baseline it came out of — and
        ;; repairing the newest instead would leave the cited one untouched
        ;; however many rounds it ran.
        design (or (judged-entry ctx) (newest-design project ws-id))
        cited (stages/cited-baseline [project ws-id] design)
        refuted (not-empty (resurvey-refutations ctx ws-id cited design))
        ;; Not the design round's tree: that one carries the design's declaration,
        ;; which a baseline describing the area before the change must not be
        ;; judged against. A tree the caller named is read as given.
        reading (if survey-cwd
                  {:dir survey-cwd}
                  (tree/reading :baseline project cwd (baseline-revision project ws-id cited)))
        survey (fn [dir]
                 (rloop/run-loop {:cwd cwd
                                  :ledger (when project [project ws-id])
                                  :code-cwd dir
                                  :judged-tree (tree/stamp reading dir)
                                  :run-id nested-id
                                  ;; Named, not left in the id's suffix: its reviews are read as this
                                  ;; run's by this field, never by parsing the id they were given.
                                  :within-run run-id
                                  :budget budget
                                  :reviewer reviewer
                                  :emit (if-let [within (get-in ctx [:config :emit-within])]
                                          (partial within nested-id)
                                          (fn [_]))
                                  :baseline    cited
                                  :refuted     refuted
                                  ;; Exactly what this round found wrong, settled or not, and no
                                  ;; other subject of the survey (`narrowed-to`).
                                  :only        (set (keys refuted))
                                  :pipeline    baseline-pipeline
                                  :judged-after :judge
                                  :finding-key baseline-finding-key
                                  :attempt-key (attempt-key baseline-finding-key)
                                  :changed?    baseline-round-changed?
                                  :open        round-open}))
        out (if survey-cwd
              (survey survey-cwd)
              (tree/with-reading! cwd reading nested-id
                                  (str (tree/resurvey-tree (cstate/run-trees-dir run-id) nested-id)) survey))
        reviews (nested-reviews nested-id [project ws-id])
        remainder (when-not (= :sufficient (:status out))
                    (resurvey-remainder out refuted cited reviews))
        ctx (assoc ctx :resurvey-run
                   (cond-> (resurvey-summary nested-id out (keys refuted) reviews)
                     remainder (assoc :remainder (mapv :key remainder))))]
        (cond
          (and (= :sufficient (:status out)) (= :carried (resurvey-outcome out)))
          (assoc ctx :resurveyed :carried
                 :history (conj (vec (:history ctx))
                                {:iter (:iter ctx) :findings (:findings ctx)
                                 :retreats [] :disputes [] :resurveyed :carried})
                 :control :stop
                 :status :resurvey-carried)

          (= :sufficient (:status out))
          ;; No history entry here. The re-survey is only HALF the repair — the
          ;; design still cites the baseline that was wrong — so the round is not
          ;; over, and the amendment that finishes it records them together.
          ;;
          ;; The corrected baseline travels as a VALUE. Reading it back as "the
          ;; latest baseline" would hand the design amender whatever was
          ;; appended last, which is how the citation came to point at a baseline
          ;; of a different area in the first place.
          (assoc ctx :resurveyed (:status out)
                 :resurvey-outcome (resurvey-outcome out)
                 :resurveyed-baseline (or (:under-repair (:carry out)) cited))

          remainder
          (assoc ctx :resurveyed (:status out)
                 :resurvey-outcome :corrected
                 :resurvey-remainder remainder
                 :resurveyed-baseline (or (:under-repair (:carry out)) cited))

          :else
          ;; The nested failure's DETAIL travels with its status. Without it the
          ;; terminal says :resurvey-amend-invalid and stops — the one shape a
          ;; judgment surface must not take, since a reader cannot act on a
          ;; refusal whose reason stayed inside a loop they never saw.
          (cond-> (assoc ctx :resurveyed (:status out)
                         :amend-error (:amend-error out)
                         :history (conj (vec (:history ctx))
                                        {:iter (:iter ctx) :findings (:findings ctx)
                                         :retreats [] :disputes [] :resurveyed (:status out)})
                         :control :stop
                         :status (keyword (str "resurvey-" (name (:status out)))))
            (:amend-tree out)   (assoc :amend-tree (:amend-tree out))
            (:amend-launch out) (assoc :amend-launch (:amend-launch out))))))

(defn- asked-scope
  "What the round's question is about, as the amender is held to it: the judge's asks_about (on an
   :ask, or carried from the reading before, `asked-about`) and every claim a finding left for the
   person names. `{:held [id] :repaired [id] :clauses {id #{n}}}`, ids sorted:

     :held      asked claims no numbered line hands the amender — left exactly as they stand
     :repaired  asked claims a numbered line also hands it, for a derivable defect — keyed to it,
                routed through it (:routed-claim, `routing-attributed`), or citing one of its clause
                keys: repaired, but never by answering the question (`asked-moves`)
     :clauses   for an asked claim the ask named only by clause key (`clause-ref`), the clauses it
                named: what the question freezes of it. One named whole, or by id beside a key,
                has no entry.

   Empty on a decision that carries no question."
  [ctx]
  (let [ids      #(cons (:claim-id %) (:claim-ids %))
        keyed    #(map second (re-seq #"(?<![\w-])([\w-]+)#\d+" (str/join "\n" (cons (:claim %) (:cites %)))))
        repaired (into #{} (comp (remove :for-person)
                                 (mapcat #(concat (cons (:routed-claim %) (ids %)) (keyed %)))
                                 (map slug))
                       (:findings ctx))
        refs     (into [] (comp (map slug) (remove str/blank?) (map clause-ref))
                       (concat (get-in ctx [:record :asks-about])
                               (map str (mapcat ids (:asked-findings ctx)))
                               (:ledger-asked ctx)))
        asked    (into (sorted-set) (map first) refs)
        whole    (into #{} (keep (fn [[id n]] (when-not n id))) refs)]
    {:held     (vec (remove repaired asked))
     :repaired (vec (filter repaired asked))
     :clauses  (reduce (fn [m [id n]]
                         (cond-> m (and n (not (whole id))) (update id (fnil conj (sorted-set)) n)))
                       {} refs)}))

(defn- named-clauses
  "The text of each clause of claim `id` in `design` that `ns` (clause numbers) names, as the judge
   was shown them (`subject-clauses`); a number past the claim's last clause names nothing."
  [design id ns]
  (let [cs (subject-clauses (get (settled/subjects design) id))]
    (into [] (keep #(:text (get cs (dec %)))) ns)))

(declare held-change-decls held-clause-changes every-clause)

(defn- answer-applied
  "The ids of the claims of `prev` whose every clause `record` changes or drops it declares under
   :held-changes as a declaration the appended record keeps (`declared-held-changes`): as applying
   a person's answer (:applies-answer), or, for a clause a grant holds (`holds`, `answered`'s
   :grant-holds), as keeping its meaning (:keeps-meaning). No guard holds such a change back — the
   next round's judge rules the declaration (`held-changes-block`). A :keeps-meaning declaration
   of a clause no grant holds is dropped before the append, so it declares nothing here. A claim
   it changes only by adding clauses declares nothing, and is not among them."
  [holds prev record]
  (let [decls (held-change-decls record)
        held  (into #{} (comp (mapcat val) (map :clause)) (held-clause-changes holds prev record))
        kept? #(case (:as (decls %)) :applies-answer true :keeps-meaning (contains? held %) false)]
    (into #{} (keep (fn [[id cs]] (when (every? (comp kept? :clause) cs) id)))
          (held-clause-changes (every-clause prev) prev record))))

(defn- asked-moves
  "What the amendment `record` changes against `prev` that the person's question is about, given
   `scope` (`asked-scope`) and `standing`, the ids the amender named under :standing-ask: one
   `{:id :clause?}` per claim, nil when it moves none.

   A :held claim changed or dropped is one, and an asked claim that lost a clause the question named,
   word for word — when the question named clauses, the rest of the claim is the repair's and the
   sweep's. And a :repaired claim the question names whole, changed without the amender saying under :standing-ask how the change bears on the
   question: nido cannot tell the repair's clause from the question's, and one whose repair can
   only answer the question is left as it stands, its line under :out-of-reach.

   A claim moves by its `commitment`: a corrected :read-at is the judge's to re-read, not an
   answer to the question. Nor does one whose every changed or dropped clause the amendment declares
   under :held-changes (`answer-applied` over `holds`) — as applying a person's answer, which the
   person has given, or as keeping the meaning a grant holds, which answers nothing — since the
   next judge rules the declaration (`held-changes-block`)."
  [holds prev record {:keys [held repaired clauses]} standing]
  (let [committed #(cond-> % (:model %) (update-in [:model :claims] (partial mapv (fn [c] (assoc (commitment c) :id (:id c))))))
        {:keys [changed dropped]} (subject-delta (committed prev) (committed record))
        applied (into #{} (map slug) (answer-applied holds prev record))
        moved (into #{} (comp (map slug) (remove applied)) (concat changed dropped))
        now   #(into #{} (map :text) (subject-clauses (get (settled/subjects record) %)))]
    (not-empty
     (into []
           (keep (fn [id]
                   (when (moved id)
                     (if-let [ns (get clauses id)]
                       (when (not-every? (now id) (named-clauses prev id ns))
                         {:id id :clause? true})
                       (when (or (some #{id} held) (not (contains? standing id)))
                         {:id id})))))
           (concat held repaired)))))

(defn- asked-refusal
  "What the ledger-style refusal of an amendment that `asked-moves` found moving `moves` says."
  [moves {:keys [repaired]}]
  (let [[clause whole] ((juxt filter remove) :clause? moves)
        [mine theirs] ((juxt filter remove) #(some #{(:id %)} repaired) whole)
        ids #(str/join ", " (map (fn [m] (str "[" (:id m) "]")) %))]
    (str "it changes "
         (str/join "; and "
                   (cond-> []
                     (seq theirs)
                     (conj (str (ids theirs) " — what the person's question is about, which is theirs to"
                                " answer. Put each back exactly as it stands in the design you were given"))
                     (seq clause)
                     (conj (str "a clause the person's question names in " (ids clause)
                                ". Put each named clause back word for word; the rest of the claim is"
                                " yours to repair"))
                     (seq mine)
                     (conj (str (ids mine) ", which a numbered line hands you and the"
                                " person's question is about whole. Keep each change only with a"
                                " :standing-ask on the claim saying how it bears on the question;"
                                " a line that can only be repaired by answering the question, put"
                                " back exactly as it stands, and its line goes to the person with"
                                " their question"))))
         ", and keep the rest of your repair")))

(def ^:private name-re
  "What a record names a member of a scope by: a route (`/analytics`), a backticked name, or a file
   by its extension. A scope listed in words (`the triage and intake agents`) is not read, and a
   widening that adds a name of none of these shapes is missed."
  #"`[^`\s][^`]*`|(?<![\w/.])/[A-Za-z0-9][\w/{}:.-]*|\b[\w.-]+\.(?:clj|cljs|cljc|edn|json|md|ts|tsx|js|py|sh|toml|ya?ml)\b")

(defn- names-in
  [s]
  (into #{} (map #(str/replace % #"[.:]+$" "")) (re-seq name-re (str s))))

(defn- names-id?
  "Whether `text` names `id` as a whole word — a hyphen continues an id, so `a-b` is not `a`."
  [text id]
  (boolean (re-find (re-pattern (str "(?<![\\w-])" (java.util.regex.Pattern/quote (str id)) "(?![\\w-])"))
                    (str text))))

(defn- grant-held
  "The claim ids of `record` a grant holds at their text: each `holds` (`answered`'s :grant-holds)
   names that `record` still states at least one held clause of. A held clause changed since is no
   longer held, but the claim's other held clauses are, each on its own (`held-clause-changes`)."
  [holds record]
  (into #{} (keep (fn [{:keys [id statement]}]
                    (when (and (contains? holds id) (some (set (clauses statement)) (get holds id))) id)))
        (model/claims record)))

(def ^:private held-change-kinds #{:keeps-meaning :applies-answer})

(defn- held-change-decls
  "`record`'s :held-changes as declarations by clause key `<claim>#<n>` — each
   {:clause :as :keeps-meaning} or {:clause :as :applies-answer :answer <seq>}; a malformed entry
   declares nothing."
  [record]
  (into {} (keep (fn [{:keys [clause as answer] :as d}]
                   (let [[id n] (clause-ref clause)
                         as     (some-> as name keyword)]
                     (when (and (map? d) n (not (str/blank? id)) (held-change-kinds as)
                                (or (= :keeps-meaning as) (and (int? answer) (pos? answer))))
                       [(str id "#" n) (cond-> {:clause (str id "#" n) :as as}
                                         (= :applies-answer as) (assoc :answer answer))]))))
        (when (sequential? (:held-changes record)) (:held-changes record))))

(defn- held-clause-changes
  "Every clause `prev` states as a grant holds it (`grant-held` over `holds`) that `record` changes
   or drops: `{id [{:clause \"<id>#<n>\" :was <text>}]}`, n its place among `prev`'s clauses of the
   claim, from 1."
  [holds prev record]
  (let [r    (into {} (map (juxt :id #(set (clauses (:statement %))))) (model/claims record))
        was  (into {} (map (juxt :id #(clauses (:statement %)))) (model/claims prev))]
    (into (sorted-map)
          (keep (fn [id]
                  (let [held (set (get holds id))
                        gone (into [] (keep-indexed (fn [i c] (when (and (held c) (not (contains? (get r id #{}) c)))
                                                                {:clause (str id "#" (inc i)) :was c})))
                                   (get was id))]
                    (when (seq gone) [id gone]))))
          (sort (grant-held holds prev)))))

(defn- grant-covered
  "The claims `prev` states as a grant holds them (`grant-held` over `holds`) whose held clauses
   `record` changes or drops without declaring it (`held-change-decls`), each a move naming those
   clauses as :clauses. A change declared under `record`'s :held-changes is no move here: the next
   round's judge rules the declaration (`with-held-rulings`)."
  [holds prev record]
  (let [r     (into {} (map (juxt :id :statement)) (model/claims record))
        decls (held-change-decls record)]
    (for [[id changed] (held-clause-changes holds prev record)
          :let [undeclared (into [] (comp (map :clause) (remove decls)) changed)]
          :when (seq undeclared)]
      {:id id :held :granted :clauses undeclared
       :why (if (get r id) "a claim the grant covers, changed where its note does not order it"
                "a claim the grant covers, dropped where its note does not order it")})))

(defn- every-clause
  "{claim id → all its clauses} of `design`: every clause held, for `held-clause-changes` to name
   each clause an amendment changes or drops."
  [design]
  (into {} (map (juxt :id #(clauses (:statement %)))) (model/claims design)))

(defn- declared-held-changes
  "`record` with its :held-changes cut to the declarations of a held clause it changes against
   `prev`, and of any clause it changes as applying a person's answer (:applies-answer) — which a
   question still standing over the claim does not hold back (`asked-moves`). A declaration of
   `prev`'s that `decision`, the round's decision over `prev`, did not rule is carried as `prev`
   made it, whatever `record` touches, until a judge rules it (`held-changes-declared-and-judged`);
   with no decision over `prev`, none of `prev`'s is ruled. Any other declaration carried over
   from an earlier amendment, or naming a clause it left alone, declares nothing and is dropped —
   and none at all when none is left."
  ([holds prev record] (declared-held-changes holds prev record nil))
  ([holds prev record decision]
   (let [changed (into #{} (comp (mapcat val) (map :clause)) (held-clause-changes holds prev record))
         any     (into #{} (comp (mapcat val) (map :clause)) (held-clause-changes (every-clause prev) prev record))
         ruled   (if (and decision (= (:design-seq decision) (:seq prev)))
                   (into #{} (map :clause) (:held-change-rulings decision))
                   #{})
         pending (into {} (remove (comp ruled key)) (held-change-decls prev))
         own     (filterv #(or (changed (:clause %)) (and (= :applies-answer (:as %)) (any (:clause %))))
                          (vals (held-change-decls record)))
         decls   (vec (vals (into (sorted-map) (merge pending (into {} (map (juxt :clause identity)) own)))))]
     (if (seq decls) (assoc record :held-changes decls) (dissoc record :held-changes)))))

(defn- granted-refusal
  "What the guard tells the amender of `moves`, granted claims whose held clauses it changed with no
   declaration: declare each or undo it."
  [moves]
  (str "it changes what a person granted without declaring it: "
       (str/join "; " (map (fn [{:keys [id clauses]}] (str "[" id "] clause" (when (next clauses) "s") " "
                                                           (str/join ", " clauses)))
                           moves))
       ". For each clause, either declare the change under the design's :held-changes —"
       " {:clause \"<claim>#<n>\" :as :keeps-meaning} where the meaning the person granted is"
       " unchanged, or {:clause \"<claim>#<n>\" :as :applies-answer :answer <entry>} where a"
       " person's answer at that entry orders it — or put the clause back word for word. A clause"
       " still undeclared is put back by nido, and the finding stays yours"))

(defn- restoring-rejected
  "The claim ids `findings` order brought back to `prev`'s own :rejected: each a finding not for the
   person is keyed to, whose text quotes one of those alternatives. The judge's prompt orders a
   design contradicting its own rejection amended back as derivable, and the person decided it
   when they rejected it."
  [prev findings]
  (let [norm #(str/lower-case (str/replace (str/trim (str %)) #"\s+" " "))
        alts (into [] (comp (map (comp norm :alternative)) (remove str/blank?)) (:rejected prev))
        text #(norm (str/join " " (concat (:cites %) [(:claim %)] (:evidence %))))]
    (into #{} (comp (remove :for-person)
                    (filter (fn [f] (let [t (text f)] (some #(str/includes? t %) alts))))
                    (mapcat #(cons (:claim-id %) (:claim-ids %)))
                    (keep (comp not-empty str)))
          (when (seq alts) findings))))

(defn- person-narrowed
  "The claims of `prev` a person wrote (`authored`, ids) that `record` drops or makes claim less of
   (`retreat/design-retreats`'s :narrowed on a statement or :falsified-by, other than one still
   stated in what the record parks or newly cites), each a move. Whoever ordered it — a judge's
   repair included — narrowing what a person wrote is their scope; a narrowing `findings` ordered
   back to the record's own :rejected (`restoring-rejected`) is the decision they already made.

   Only claims: the record's :shape prose and its :baseline :relation are outside it. A softened
   relation is a retreat `retreat/design-retreats` reports, and relation-honest judges it."
  [authored findings prev record]
  (let [ids     #(into #{} (keep :id) (model/claims %))
        mine    (set authored)
        gone    (sort (filter mine (remove (ids record) (ids prev))))
        decided (restoring-rejected prev findings)]
    (concat
     (for [id gone] {:id id :held :authored :why "a claim of a record a person wrote, dropped"})
     (for [{:keys [id field signals relocated]} (retreat/design-retreats prev record)
           :when (and id (#{:statement :falsified-by} field) (not relocated)
                      (mine id) (not (decided id)))]
       {:id id :held :authored
        :why (str "a claim of a record a person wrote, narrowed ("
                  (str/join ", " (map name signals)) ")")}))))

(defn- enumerated-widened
  "The claims `record` widens past what `intent` names: a claim of `prev` naming a member the
   intent names (`name-re`) that now names a member the intent, and `prev`'s text of it, do not.
   Each a move; none when the intent names nothing, since then it lists no scope by name to widen.

   Only a member gained counts. A carve-out, a 'whether or not' or a narrowed condition reads as
   stated more broadly to `retreat/widened`, yet reaches no member the intent's list leaves out."
  [intent prev record]
  (let [named (names-in (pr-str intent))
        stmt  (fn [d] (into {} (map (juxt :id :statement)) (model/claims d)))
        [p r] [(stmt prev) (stmt record)]]
    (when (seq named)
      (for [[id before] (sort-by key p)
            :let [after (get r id)
                  scoped (seq (filter named (names-in before)))
                  added  (sort (remove (into named (names-in before)) (names-in after)))]
            :when (and after scoped (seq added))]
        {:id id :held :enumerated
         :why (str "a scope the intent lists by name (" (str/join ", " (sort scoped)) "), widened"
                   " to " (str/join ", " added))}))))

(defn- person-moves
  "What the amendment `record` changes against `prev` that is a person's to decide, not a repair:
   one `{:id :held :why}` per claim, the first reason for each, nil when it moves none. `answers`
   is `answered` of `prev`; `intent` is the goal `prev` cites; `findings` the round's, which can order a person's claim back to their own rejection.

     :granted     a claim a grant holds at its text, changed (`grant-covered`)
     :authored    a claim of `prev` a person wrote (`answered`'s :authored), narrowed or dropped
                  (`person-narrowed`)
     :enumerated  a claim widened past the members the intent names (`enumerated-widened`)

   A claim whose every changed clause carries a declaration the appended record keeps
   (`answer-applied`) — applying a person's answer, or keeping the meaning a grant holds — is none
   of these: the next round's judge rules the declaration, and only its ruling makes it a question.

   Read off the text, as `retreat` reads it: a move worded so that none of these sees it is missed,
   and the judge's prompt is what asks for it then. Held whoever ordered it, a judge's repair
   included, because which judge drew the round decided whether that repair was filed the person's."
  [answers intent prev record findings]
  (let [applied (answer-applied (:grant-holds answers) prev record)
        ;; A declared change the append keeps is no move of what they wrote or the intent named,
        ;; as it is none of what they granted: the next judge rules the declaration.
        moves (concat (grant-covered (:grant-holds answers) prev record)
                      (remove (comp applied :id)
                              (concat (when (seq (:authored answers)) (person-narrowed (:authored answers) findings prev record))
                                      (enumerated-widened intent prev record))))]
    (not-empty (vec (vals (reduce (fn [m mv] (cond-> m (not (m (:id mv))) (assoc (:id mv) mv)))
                                  (sorted-map) moves))))))

(defn- person-refusal
  "What the ledger-style refusal of an amendment `person-moves` found moving `moves` says."
  [moves]
  (str "it changes what a person granted or wrote, which no repair decides for them: "
       (str/join "; " (map (fn [{:keys [id why]}] (str "[" id "] — " why)) moves))
       ". Put each back exactly as it stands in the design you were given, with every edit your"
       " :swept attributes to the finding that moved it and its Claim's declaration under canvas/ —"
       " nido puts back all of these itself before it appends — and name the line that asked for"
       " it under :out-of-reach, saying what the person must decide"))

;; ── What a guard holds, and how the round puts it back ─────────────────────
;;
;; A guard below holds a move for the person (or keeps a claim the person's question is about).
;; The unit of a hold is the finding whose repair made the move: put back the held claim and
;; keep the rest of that repair, and the appended record states both sides — the claim as the
;; person had it and the shape, elements and routes rewritten for the repair that was refused.
;; So the round puts back the whole footprint itself, record and declaration, rather than asking
;; the amender to.

(defn- guard-moves
  "What the append-time guards hold of amendment `record` against `prev`, as
   `{:asked :person}` — `asked-moves` and `person-moves` — only the non-empty keys. `guard` carries what they read beside the two records: `:scope`
   (`asked-scope`), `:standing` (the ids the amender named under :standing-ask), `:answers`
   (`answered` of `prev`), `:intent` and the round's `:findings`."
  [prev record {:keys [scope standing answers intent findings]}]
  (into {} (filter (comp seq val))
        {:asked    (asked-moves (:grant-holds answers) prev record scope standing)
         :person   (person-moves answers intent prev record findings)}))

(defn- guard-refusal
  "What the guards' refusal of `moves` (`guard-moves`) says, the first guard's that holds any — or
   nil when none does. A granted claim changed undeclared is refused as `granted-refusal`: it is
   the amender's to declare or undo, never the person's."
  [{:keys [asked person]} scope]
  (let [granted (filter #(= :granted (:held %)) person)
        other   (remove #(= :granted (:held %)) person)]
    (or (some-> asked (asked-refusal scope))
        (some-> (not-empty other) person-refusal)
        (some-> (not-empty granted) granted-refusal))))

(defn- held-footprint
  "Everything a hold on the claims `ids` puts back of an amendment, read off the amender's
   `swept` (`[{:finding n :amended [id] :stale [id]}]`) and `stale-because` (`{id reason}`):

     :ids       the held ids, every id the sweep reports amended or stale for a finding whose sweep
                names a held id, and every stale id whose reason names one
     :findings  those findings' numbers
     :whole?    true when every finding the sweep reports amending anything is one of them, so
                the amendment is wholly their repair and none of it stands

   A sweep naming no held id ties nothing to them, and the hold is the held ids alone."
  [ids swept stale-because]
  (let [ids   (into #{} (map slug) ids)
        named (fn [e] (some ids (map slug (concat (:amended e) (:stale e)))))
        held  (filter named swept)]
    {:ids      (-> ids
                   (into (comp (mapcat #(concat (:amended %) (:stale %))) (map slug)) held)
                   (into (keep (fn [[id why]] (when (some #(names-id? why %) ids) (slug id))))
                         stale-because))
     :findings (vec (sort (distinct (map :finding held))))
     :whole?   (boolean (and (seq held) (every? named (filter (comp seq :amended) swept))))}))

(defn- refused-move
  "`move` (`person-moves`, of `prev` against the refused amendment `record`) with what the person is
   shown of it: the claim's statement either side (:was, :now — nil when dropped) and the finding
   that asked for the move, as :found (`finding-said`). That finding is the first `findings` line
   (numbered from 1) whose sweep in `swept` names the claim (`held-footprint`), else the first keyed
   to it; none when no line is."
  [move prev record findings swept stale-because]
  (let [id     (:id move)
        stmt   (fn [d] (some #(when (= id (:id %)) (design-check/claim-text (:statement %))) (model/claims d)))
        swept  (keep #(when (<= 1 % (count findings)) (nth findings (dec %)))
                     (:findings (held-footprint [id] swept stale-because)))
        f      (or (first swept) (first (filter #(some #{id} (map slug (named-ids %))) findings)))]
    (cond-> (assoc move :was (stmt prev) :now (stmt record))
      f (assoc :found (finding-said f)))))

(defn- held-line
  "The :out-of-reach line asking the person about `move`, a claim a guard held and the round put
   back (`refused-move`): the claim as they had it, what the judge found, and what the repair made
   of the claim. `own`, an :out-of-reach line of the amender's naming
   the claim, says what the person must decide in its words and stands for that sentence.
   `canvas`, the declaration's text where canvas/ already stated the claim otherwise, and `stated`,
   the record's, ask which of the two stands."
  [{:keys [id held was now found]} own canvas stated]
  (let [whose (case held :granted "your grant holds" :authored "you wrote" "the intent scopes")
        asked (when found (str "the judge found: " found ". "))
        made  (if now
                (str "That repair changes a claim " whose ", from \"" was "\" to \"" now "\"")
                (str "That repair drops a claim " whose))]
    (cond-> {:claim     (or was (str "[" id "]"))
             :claim-ids [id]
             :because   (cond
                          canvas
                          (str "canvas/ says \"" canvas "\"; the "
                               (when (= :granted held) "granted ")
                               "record says \"" stated "\" — which stands? " asked made
                               "; refused and put back with every edit made for it,"
                               " and a landing refuses the record and canvas/ disagreeing until you decide")

                          own
                          (:because own)

                          :else
                          (str asked made "; it was put back — may it change so, or to what?"))}
      (:finding own) (assoc :finding (:finding own)))))

(defn- entry-key
  "The id a record's list entry carries — a subject's :id, a route's :health-id, a rejected
   alternative's :area — or nil for one that carries none, such as a seam."
  [e]
  (when (map? e) (some #(some-> (get e %) str) [:id :health-id :area])))

(defn- put-back-entries
  "`now`, a list of a record, with each entry `ids` names as `was` holds it: replaced in place,
   dropped when `was` lacks it, and appended when `now` dropped it. Entries naming no id stay."
  [ids was now]
  (let [by-id   (into {} (keep #(when-let [k (entry-key %)] [k %])) was)
        kept    (into [] (keep #(let [k (entry-key %)] (if (and k (ids k)) (get by-id k) %))) now)
        present (into #{} (keep entry-key) kept)]
    (into kept (filter #(let [k (entry-key %)] (and k (ids k) (not (present k))))) was)))

(defn- put-back-fields
  "`m` with every list of id-carrying entries, and every map keyed by id, put back for `ids` as
   `p` holds them."
  [ids p m]
  (let [listy? #(and (sequential? %) (some entry-key %))
        keyed? #(and (map? %) (seq %) (every? string? (keys %)))]
    (reduce (fn [m k]
              (let [a (get p k) b (get m k)]
                (cond
                  (or (listy? a) (listy? b))
                  (let [r (put-back-entries ids a b)] (if (and (empty? r) (nil? b)) m (assoc m k r)))

                  (or (keyed? a) (keyed? b))
                  (assoc m k (reduce (fn [x id] (if (contains? a id) (assoc x id (get a id)) (dissoc x id)))
                                     (or b {}) (filter ids (concat (keys a) (keys b)))))

                  :else m)))
            m (distinct (concat (keys p) (keys m))))))

(defn- put-back-subjects
  "`record` with every subject and entry `ids` names put back as `prev` states it — claims and
   elements, every other list whose entries carry an id (`entry-key`), and :shape, :composition
   and the :baseline citation, which an id names by their field name."
  [prev record ids]
  (let [ids (set ids)
        r   (cond-> (put-back-fields ids prev record)
              (or (map? (:model record)) (map? (:model prev)))
              (assoc :model (put-back-fields ids (:model prev) (:model record))))]
    (reduce (fn [r f]
              (if (ids (name f))
                (if (contains? prev f) (assoc r f (get prev f)) (dissoc r f))
                r))
            r [:shape :composition :baseline])))

;; ── A claim's declaration, as text ──────────────────────────────────────────
;;
;; A held claim's declaration is put back by its form, read off the file's text: the declaration
;; is the design's other half and must say what the record does, while every other declaration
;; the amender's writes changed in the same file is the repair that stands. A Claim is read only
;; as `(Claim <id> "<docstring>" …)`, the shape canvas.vocab.claim declares; one declared in any
;; other shape is not put back, and an element's declaration is never put back — a listing
;; compares only a claim's statement with the record.

(defn- form-end
  "The index just past the form that opens at `start` of `text`, or nil when it does not close."
  [^String text start]
  (let [n (count text)]
    (loop [i start depth 0 in-str? false]
      (when (< i n)
        (let [c (.charAt text i)]
          (cond
            in-str?             (case c \\ (recur (+ i 2) depth true) \" (recur (inc i) depth false) (recur (inc i) depth true))
            (= c \")            (recur (inc i) depth true)
            (= c \;)            (recur (or (some-> (str/index-of text "\n" i) inc) n) depth false)
            (= c \\)            (recur (+ i 2) depth false)
            (#{\( \[ \{} c)     (recur (inc i) (inc depth) false)
            (#{\) \] \}} c)     (if (= 1 depth) (inc i) (recur (inc i) (dec depth) false))
            :else               (recur (inc i) depth false)))))))

(defn- claim-form
  "Where `text` declares the Claim `id`, as `[start end]`, or nil."
  [text id]
  (let [m (re-matcher (re-pattern (str "\\(Claim\\s+" (java.util.regex.Pattern/quote (str id)) "(?=[\\s\"])"))
                      (str text))]
    (when (.find m)
      (when-let [e (form-end text (.start m))] [(.start m) e]))))

(defn- put-back-claim-forms
  "`now`, a declaration file's text, with the Claim form of each of `ids` as `before` held it:
   replaced where both declare it, removed where only `now` does, appended where only `before`
   does."
  [before now ids]
  (reduce (fn [now id]
            (let [[bs be] (when before (claim-form before id))
                  [ns ne] (claim-form now id)]
              (cond
                (and bs ns) (str (subs now 0 ns) (subs before bs be) (subs now ne))
                ns          (str (str/trimr (subs now 0 ns)) (subs now ne))
                bs          (str (str/trimr now) "\n\n" (subs before bs be) "\n")
                :else       now)))
          now (sort ids)))

(defn- declared-statements
  "Each Claim `files` (path → text) declare, by id, as its docstring's `design-check/claim-text` —
   read off the text, as `claim-form` reads a declaration, without a listing."
  [files]
  (into {}
        (for [[_ text] files
              :when (string? text)
              [_ id doc] (re-seq #"\(Claim\s+([^\s\"()\[\]{}]+)\s+(\"(?:[^\"\\]|\\.)*\")" text)]
          [id (design-check/claim-text (try (edn/read-string doc) (catch Exception _ doc)))])))

(defn- touched-claims
  "The claim ids whose declared statement (`declared-statements`) differs between `before` and
   `now`, each path → text."
  [before now]
  (let [[b n] (map declared-statements [before now])]
    (into #{} (filter #(not= (get b %) (get n %))) (into (set (keys b)) (keys n)))))

(defn ^{:malli/schema [:=> [:cat :map :map :DeclaredElements [:set :string] [:set :string]] [:maybe :string]]}
  drift-refusal
  "Why amendment `record` cannot be appended beside the declaration `listing` reads — a claim it
   changes against `prev`, or one `touched` names as declared anew, stated otherwise under canvas/
   than here (`drifted-statements`) — or nil when none is. `held` is the claims a grant holds at
   their text (`grant-held`). Drift on a claim neither side touched is not the amendment's: the
   round's next listing files it."
  [prev record listing touched held]
  (let [was (into {} (map (juxt :id :statement)) (model/claims prev))
        ids (into #{} (comp (filter #(or (contains? touched (:id %)) (not= (get was (:id %)) (:statement %))))
                            (map :id))
                  (model/claims record))
        drift (filterv #(ids (:claim-id %)) (drifted-statements record listing held))]
    (when (seq drift)
      (str "a claim here and its Claim under canvas/ disagree, which a landing refuses: "
           (str/join " " (map :claim drift))
           " A claim statement you change is mirrored word for word in its Claim's docstring, and"
           " a docstring you change states the record's claim"))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :map :map] [:maybe :string]]}
  design-guard-refusal
  "What the round's append-time guards (`guard-moves`) would hold of the design amendment
   `record`, read against the newest design and its grant, as the refusal the amender is told —
   or nil when they hold nothing. `guard` is what the round wrote beside the amender's dry-run:
   `{:scope :findings}`; `standing` the ids the answer names under :standing-ask. For an amender
   to learn before it answers what the round would put back."
  [project ws-id record {:keys [scope findings standing]}]
  (let [prev    (newest-design project ws-id)
        answers (try (answered project ws-id prev) (catch Exception _ nil))]
    (when prev
      (guard-refusal (guard-moves prev record {:scope scope :standing (set standing) :answers answers
                                               :findings findings
                                               :intent (discover-intent [project ws-id] prev)})
                     scope))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId [:maybe :map]
                             [:map-of :string :string] [:map-of :string :string]]
                        [:maybe :string]]}
  design-drift-refusal
  "`drift-refusal` of the design amendment `record` against the newest design, with
   `declared-before`, each Claim's statement as the amender launched over it
   (`declared-statements`), and `now` that of the working copy. For the amender's dry-run, which
   asks fukan nothing: the Claims are read off the canvas text as `now` holds them, so a
   declaration that would not load or list is the round's canvas gate to refuse. A nil `record`
   is a canvas-only amendment: the newest design unchanged."
  [project ws-id record declared-before now]
  (let [prev    (newest-design project ws-id)
        answers (try (answered project ws-id prev) (catch Exception _ nil))
        touched (into #{} (filter #(not= (get declared-before %) (get now %)))
                      (into (set (keys declared-before)) (keys now)))
        listing {:status   :listed
                 :elements (mapv (fn [[id statement]]
                                   {:id id :name id :sort :Claim :declaration id :doc statement})
                                 now)}]
    (when prev
      (drift-refusal prev (or record prev) listing touched (grant-held (:grant-holds answers) prev)))))

(defn ^{:malli/schema [:=> [:cat :string [:vector :string]] [:map-of :string :string]]}
  declared-claim-statements
  "`declared-statements` of every file under `dirs` of `cwd`."
  [cwd dirs]
  (declared-statements (canvas-files cwd dirs)))

(defn- restated-areas
  "The hot areas of `prev` (`hot-areas` over its lineage) that `decision`'s :step-back restates, as
   the judge was shown them — or nil when it restates none."
  [project ws-id prev decision]
  (when-let [areas (not-empty (step-back-areas decision :restate))]
    (not-empty (filterv (comp areas :area) (hot-areas prev (lineage-entries project ws-id prev))))))

(defn- amend-holds
  "What the design amend guard holds of `prev` this round, as one value: `{:scope :answers}`,
   :scope `asked-scope` with every claim an :ask on the ledger still holds (`ledger-asked`) among
   the asked, :answers `answered` of `prev` (nil when the ledger cannot be read). The amender's
   prompt is rendered from it, and its :scope is what the guard file hands the dry-run and what the
   append holds the amendment to, so the amender is shown every claim it is held to."
  [ctx prev]
  (let [[project ws-id] (ledger-of (:config ctx))
        held (ledger-asked project ws-id prev)]
    {:scope   (asked-scope (cond-> ctx (seq held) (assoc :ledger-asked held)))
     :answers (when (and project ws-id) (try (answered project ws-id prev) (catch Exception _ nil)))}))

(defn- design-amend-message
  "What the design amender is told to repair `prev` for this round's `recommend`, shown `baseline`
   beside it and answering into `out-path`, offered `check` as its dry-run — by default the one
   that reads no guard file. `holds` is `amend-holds` of `prev`, everything it is told is held."
  [ctx holds prev recommend baseline out-path declared? & [check]]
  (let [[project ws-id :as ledger] (ledger-of (:config ctx))
        {{:keys [held repaired clauses]} :scope answers :answers} holds]
    (design-amend-prompt
     {:design prev
      :baseline baseline
      :recommend recommend
      :reason (get-in ctx [:record :reason])
      :asks (get-in ctx [:record :asks])
      :asks-about (into [] (mapcat (fn [id] (if-let [ns (get clauses id)] (map #(str id "#" %) ns) [id])))
                        held)
      :asks-repaired (mapv (fn [id] (cond-> {:id id}
                                      (get clauses id) (assoc :clauses (named-clauses prev id (get clauses id)))))
                           repaired)
      :raised (:findings ctx)
      ;; An ask's findings for the person are its question's,
      ;; and the prompt tells the amender that is not its to answer. So are the
      ;; prose findings behind a line withheld at the cap (`unspent-at-cap`).
      :findings (let [spent (when (seq (:spent-findings ctx)) (set (spent-at-cap ctx)))
                      withheld? #(let [ids (refuted-ids %)] (and spent (seq ids) (every? spent ids)))]
                  (vec (remove #(or (:for-person %) (withheld? %)) (get-in ctx [:record :findings]))))
      :held {:granted (sort (grant-held (:grant-holds answers) prev))
             :authored (seq (:authored answers))}
      :rulings (get-in ctx [:record :relation-rulings])
      :secrets-moved (get-in ctx [:record :secrets-moved])
      :out-path out-path
      :check-cmd (or check (when (and project ws-id) (amend-check-cmd project ws-id :design out-path)))
      :settled (:settled ctx)
      :refuted-running (:refuted-running ctx)
      :refuted-with (:refuted-with ctx)
      :inherited-stale (:inherited-stale ctx)
      :intent (discover-intent ledger prev)
      :resurvey-outcome (:resurvey-outcome ctx)
      :resurvey-remainder (:resurvey-remainder ctx)
      :by-hand (written-by-hand project ws-id prev)
      :restated (when (and project ws-id) (restated-areas project ws-id prev (:record ctx)))
      :declared? declared?})))

;; ── The declaration an amendment carries ────────────────────────────────────
;;
;; A design amender in a modelled project may write the declaration under its spec-dirs, and that
;; edit is half of its answer. The round keeps it only beside the amendment it belongs to, and only
;; when the declaration still lists with it: a canvas that does not load stops every later round
;; before its judge, and nothing but an amender is let write it before the design clears.

(defn- canvas-files
  "What every file under `dirs` (relative to `cwd`) holds, by path relative to `cwd` — the
   declaration as one value a later reading compares against and puts back from."
  [cwd dirs]
  (into {}
        (for [d dirs
              :let [root (fs/path cwd d)]
              :when (fs/directory? root)
              f (fs/glob root "**")
              :when (fs/regular-file? f)]
          [(str (fs/relativize cwd f)) (slurp (str f))])))

(defn ^{:malli/schema [:=> [:cat :string [:vector :string]] [:map-of :string :int]]}
  canvas-digest
  "Every file under `dirs` of `cwd`, by path, as a hash of what it holds: what tells an amender's
   dry-run whether the declaration moved since the round wrote it, without carrying its text."
  [cwd dirs]
  (update-vals (canvas-files cwd dirs) hash))

(defn ^{:malli/schema [:=> [:cat :Path :Path [:sequential :string]] :map]}
  declaration-home
  "Where a design run reading a produced tree `dir` carries back the declaration its kept
   amendments edit: the session `worktree`, with `:laid` — what each path under `dirs` held as the
   run laid the worktree's declaration over `dir`, and from then on as the run last wrote it
   there. A path the worktree no longer holds as `:laid` says was changed by someone else."
  [worktree dir dirs]
  {:worktree (str worktree) :dirs (vec dirs) :laid (atom (canvas-files dir dirs))})

(defn- holds
  "What `path` (relative to `cwd`) holds now, or nil when it is absent."
  [cwd path]
  (let [f (fs/path cwd path)] (when (fs/regular-file? f) (slurp (str f)))))

(defn- spec-path?
  [dirs path]
  (some #(or (= path %) (str/starts-with? path (str % "/"))) dirs))

(defn- moved-declaration
  "The paths of `left` (the amender's writes) the declaration `home` no longer holds as the run
   laid it over or last wrote it, sorted — or nil when every one still holds that."
  [{:keys [worktree laid]} left]
  (not-empty (vec (sort (filter #(not= (get @laid %) (holds worktree %)) (keys left))))))

(defn- declaration-moved-stop
  "The round's end when carrying the amendment back would overwrite `paths` someone else changed
   in the worktree: nothing appended, and the amender's writes put back in the run's tree."
  [worktree paths]
  {:status       :declaration-moved
   :amend-error  (str "the worktree's declaration changed since this run laid it over its tree ("
                      (str/join ", " paths) " in " worktree ") — the amendment was not appended and"
                      " its canvas edit was put back, so nobody's edit is overwritten")})

(defn- carry-declaration!
  "Write every path of `left` as `code-cwd` holds it into `home`'s worktree — deleting one
   `code-cwd` no longer holds — and record it as the run's last write there. A path the worktree no
   longer holds as the run laid it over or last wrote it, read just before it would be written, is
   someone else's edit made since the guard before the append: it is left as it stands, and once
   every other path is written this throws naming those it left, so the round stops owing them."
  [{:keys [worktree laid]} code-cwd left]
  (let [moved (vec (for [path (sort (keys left))
                         :let [now (holds code-cwd path) f (fs/path worktree path)]
                         :when (if (not= (get @laid path) (holds worktree path))
                                 true
                                 (do (if (some? now)
                                       (do (fs/create-dirs (fs/parent f)) (spit (str f) now))
                                       (fs/delete-if-exists f))
                                     (swap! laid #(if (some? now) (assoc % path now) (dissoc % path)))
                                     false))]
                     path))]
    (when (seq moved)
      (throw (ex-info (str "the worktree's declaration changed since the run laid it over ("
                           (str/join ", " moved) "), so it was not overwritten")
                      {:moved moved})))))

(def ^:private canvas-unverified-causes
  "The listing failures that say nothing about the canvas: the reading did not finish, or finished
   without answering. Never kept."
  #{:timeout :unanswered})

(defn ^{:malli/schema [:=> [:cat :keyword :string [:maybe [:vector :string]]] :DeclaredElements]}
  canvas-reading
  "The declaration at `worktree` as the next round's pre-judge listing will read it — design-check's
   element listing, with `changed` (canvas paths relative to `worktree`) the files whose load is
   traced first when one does not load. A reading that gave no answer is taken again once, the
   second answer the reading, `:retried?` set. A reading that timed out is the reading, never
   asked again: a timed-out listing is never kept, so no later answer may stand in for it."
  [project worktree changed]
  (let [r (design-check/elements project worktree changed)]
    (if (= :unanswered (:cause r))
      (assoc (design-check/elements project worktree changed) :retried? true)
      r)))

(defn ^{:malli/schema [:=> [:cat :DeclaredElements] [:maybe :string]]}
  canvas-refusal
  "Why the declaration a `canvas-reading` read cannot stand beside an amendment, said to the
   amender who wrote it — or nil when it lists. The text the round re-asks with."
  [{:keys [status cause error limit-ms retried?]}]
  (case status
    :listed nil
    :unmodelled
    (str "your edit left no declaration under the design's spec-dirs: every .clj file there is"
         " gone, so the canvas the design stands on no longer exists. Put the declaration back,"
         " changed only where the amendment moves or adds an element")
    (case cause
      :load-failure
      (str "the declaration under canvas/ no longer loads with your edit, so no later round could"
           " read it: " error ". Repair the canvas so that it loads — change only what broke it —"
           " and answer the record again")
      :timeout
      (str "the declaration's element listing did not finish within "
           (if limit-ms (str (quot limit-ms 1000) "s") "its limit")
           " over your edit, so whether the canvas loads is unknown")
      (str "the declaration's element listing gave no answer over your edit"
           (when retried? ", twice") ": " error))))

(defn- canvas-unverified-stop
  "The round's end on a post-amend listing that did not answer: nothing appended and no re-ask,
   since no repair by the amender makes fukan finish — the reading itself is what failed. `kept`
   is where the run dir holds the amender's canvas as it left it, the case to list again against
   fukan."
  [reading kept]
  {:status       :canvas-unverified
   :canvas-check (cond-> (select-keys reading [:status :cause :error :limit-ms :retried?])
                   kept (assoc :kept kept))
   :amend-error  (str (canvas-refusal reading)
                      " — the edit is not verified, so it was put back and nothing was appended"
                      (when kept (str "; the canvas as the amender left it is kept at " kept)))})

(defn- keep-canvas!
  "Copy `files` (path → what it held) under `dir`, by path, and answer `dir` — or nil when there is
   nothing to keep."
  [dir files]
  (when (seq files)
    (doseq [[path content] files
            :let [f (fs/path dir path)]]
      (fs/create-dirs (fs/parent f))
      (if (some? content) (spit (str f) content) (spit (str f ".absent") "")))
    (str dir)))

(defn- amender-canvas
  "What the run dir keeps of the amender's canvas: every path in `left` whose content its own
   writes are known to have made, whether or not it is the amender's to put back — a path someone
   changed is left alone in the worktree, and what the amender wrote there is still the case to
   list again. `left` is path → {:content :mine?}: what the amender's own writes made the path
   (::stages/unknown only when they cannot be replayed), and whether nobody else wrote it this
   round. The one source both the copy and every report of where it is derive from; which paths
   are put back is `put-back-canvas!`'s, from the same record.

   A known limit: a path whose content the amender's writes cannot be replayed into, such as an
   Edit whose old text does not match or a notebook edit with no later full Write, is not in the
   copy. The run dir then holds only part of the amender's canvas. This was accepted as the
   limit of reading what the amender left from its own writes."
  [left]
  (into {} (keep (fn [[path {:keys [content]}]]
                   (when-not (= ::stages/unknown content) [path content])))
        left))

(defn- put-back-canvas!
  "Put back every declaration path the amender wrote this round to what it held before the amender
   launched (`before`, from `canvas-files`), and keep what it left under the run dir. A path in
   `left` (see `amender-canvas`) is put back only when it is `:mine?` and still holds the
   `:content` the amender left; any other was changed by someone else, and is left alone. What is
   kept is `amender-canvas`, put back or not. Answers what the report keeps of it, or nil when the
   amender wrote nothing there."
  [cwd before left kept-dir]
  (when (seq left)
    (let [{mine true theirs false} (group-by (fn [[path {:keys [content mine?]}]]
                                               (and mine? (= content (holds cwd path))))
                                             left)
          kept (keep-canvas! kept-dir (amender-canvas left))
          ;; Read again just before each write: a path changed since the partition is someone's.
          {put true moved false}
          (group-by (fn [[path {:keys [content]}]]
                      (let [f (fs/path cwd path) was (get before path)]
                        (if (= content (holds cwd path))
                          (do (if (some? was)
                                (do (fs/create-dirs (fs/parent f)) (spit (str f) was))
                                (fs/delete-if-exists f))
                              true)
                          false)))
                    mine)
          theirs (concat theirs moved)]
      (cond-> {:put-back (vec (sort (map first put)))}
        kept         (assoc :kept kept)
        (seq theirs) (assoc :changed-since (vec (sort (map first theirs))))))))

(defn- declaration-uncarried-stop
  "The round's end when carrying a committed amendment's declaration back to `home`'s worktree
   threw: the amendment stands at `appended-seq` — nil for one that kept the declaration alone over
   the unchanged record — and every path of `left` the worktree does not
   yet hold as `code-cwd` does is named and kept under `kept-dir`, so the produced tree's removal
   does not take the only copy with it. A path `code-cwd` cannot be read at is owed all the same,
   and named as not kept: what it should hold is lost with the produced tree. Never throws."
  [{:keys [worktree]} code-cwd left kept-dir appended-seq e]
  (let [read  #(try (holds %1 %2) (catch Exception _ ::unreadable))
        owed  (into (sorted-map)
                    (keep (fn [path]
                            (let [now (read code-cwd path)]
                              (when (or (= ::unreadable now) (not= now (read worktree path)))
                                [path now]))))
                    (keys left))
        lost  (vec (keep (fn [[path now]] (when (= ::unreadable now) path)) owed))
        kept  (try (keep-canvas! kept-dir (into {} (remove (comp #{::unreadable} val)) owed))
                   (catch Exception _ nil))
        unkept (if kept lost (vec (keys owed)))]
    {:status            :declaration-uncarried
     :appended-seq      appended-seq
     :declaration-owed  (vec (keys owed))
     :amend-error       (str (if appended-seq
                               (str "the amendment was appended (entry " appended-seq ")")
                               "the canvas-only amendment was kept")
                             " but carrying its declaration back to " worktree " failed: " (ex-message e)
                             (when (seq owed)
                               (str " — " (str/join ", " (keys owed)) " still owed there"
                                    (when kept (str "; kept at " kept))
                                    (when (seq unkept)
                                      (str "; " (str/join ", " unkept) " could not be kept")))))}))

;; ── What an amend stage asks, on the ledger ─────────────────────────────────
;;
;; A stop for a person is a claim that the ledger holds the question, as the judge stage's
;; `final!` holds it: the decision the round judged recommended :amend, and a question that lives
;; only in the run's report is one the gate never shows, no grant can be read as answering and the
;; next run derives again.

(defn- reconciled?
  "Whether `decision` carries a stop's reconciled set (`reconciled-record`): what it still asks is
   only what that set kept."
  [decision]
  (boolean (or (:asks-settled decision) (contains? decision :kept-claims) (seq (:ordered-questions decision))
               (some #(= :reconciled (:source %)) (:settled-questions decision)))))

(defn- ledger-asked
  "The claims of `design` an :ask on its ledger still holds for a person: each one an :ask in its
   lineage filed a :for-person finding under, with no approval or person's reply written since
   (`answered`'s :asked-of). An amender is held to them as to the round's own question
   (`asked-scope`), whichever round or run posed it. Empty when the ledger cannot be read.

   A question settled by a person's entry, or ordered to the amender, is answered, whichever run or
   round recorded it: an ask's question ids are kept along its chain of asks (`questions-carried`),
   so a later decision on the lineage settles or orders them by the same id. So an ask carrying a
   stop's reconciled set (`reconciled?`), or followed on its lineage by a decision that does, holds
   only the claims of the questions the newest such set kept that no later decision settled by a
   person's entry or ordered — each question's own claim where the set named it (:question-claims),
   else :kept-claims; every claim it filed for the person when the set kept one about no single
   claim; and an ask whose every question a
   later decision settled by a person's entry (`person-entries`) or ordered holds nothing."
  [project ws-id design]
  (if-not (and project ws-id design)
    []
    (try
      (let [answers    (answered project ws-id design)
            theirs     (person-entries answers)
            decisions  (sort-by :seq (lineage-of project ws-id :design-decision :design-seq design))
            later      #(filter (fn [d] (> (long (:seq d)) (long %))) decisions)
            ;; The reconciled decision that speaks for ask `n`: itself, or the newest after it.
            speaks-for (memoize
                        (fn [n]
                          (let [d (ws/entry-at-seq project ws-id n)]
                            (or (last (filter reconciled? (later n)))
                                (when (reconciled? d) d)))))
            ;; The question ids of ask `n` later decisions settled by a person's entry, or ordered.
            answered-ids (fn [n]
                           (into #{} (mapcat (fn [d]
                                               (concat (keep #(when (theirs (:settled-by %)) (:id %)) (:settled-questions d))
                                                       (map :id (:ordered-questions d)))))
                                 (later n)))
            person-ids (memoize (fn [n]
                                  (let [d      (ws/entry-at-seq project ws-id n)
                                        filed  (into #{} (comp (filter :for-person) (keep #(some-> (:claim-id %) str)))
                                                     (:findings d))
                                        qs     (map :id (posed-questions d))]
                                    (if-let [r (speaks-for n)]
                                      (let [kept (map :id (:questions r))
                                            ;; What the set kept that no later decision settled or
                                            ;; ordered: each question is released on its own.
                                            open (remove (answered-ids (:seq r)) kept)
                                            qc   (:question-claims r)]
                                        (cond (and (seq kept) (empty? open)) #{}
                                              (and (seq qc) (every? qc open)) (set (map qc open))
                                              (seq (:kept-claims r)) (set (:kept-claims r))
                                              (seq kept)             filed
                                              :else                  #{}))
                                      (if (and (seq qs) (every? (answered-ids n) qs)) #{} filed)))))]
        (vec (sort (for [[id asks] (:asked-of answers)
                         :when (some #(and (not (:granted %)) (not (:answered %)) ((person-ids (:seq %)) id))
                                     asks)]
                     id))))
      (catch Exception _ []))))

(defn- line-ids
  "The claim ids an :out-of-reach `line` is about: its own :claim-ids (a held claim's), else the
   ids of the finding the amender named it against."
  [{:keys [claim-ids finding]}]
  (vec (distinct (remove str/blank? (map str (concat claim-ids (when finding (cons (:claim-id finding) (:claim-ids finding)))))))))

(defn- amend-questions
  "`ctx` with `lines` — out-of-reach lines, {:claim :because …} — joined to the run's chain as
   questions for its next judge (`with-amend-questions`), who keeps or settles each."
  [ctx lines]
  (update-in ctx [:carry :amend-questions] (fnil into [])
             (keep (fn [{:keys [claim because]}]
                     (let [t (str/trim (str/join " — " (remove str/blank? [(str claim) (str because)])))]
                       (when-not (str/blank? t) t))))
             lines))

(defn- amend-design!
  "Launch the amender against the design record and take in what it hands back.

   `baseline` is what the amender is shown alongside the design: the CITED one
   for an ordinary amendment, and the corrected one when this is finishing a
   re-survey. That difference is the whole of the re-survey repair — the
   amendment is what moves the citation."
  [ctx recommend baseline]
  (let [{:keys [cwd run-id]} (:config ctx)
        code-cwd (or (:code-cwd (:config ctx)) cwd)
        ;; Set only when the run reads a produced tree: where its kept declaration is carried back.
        home     (:declaration-home (:config ctx))
        [project ws-id] (ledger-of (:config ctx))
        prev     (or (judged-entry ctx) (newest-design project ws-id))
        holds    (amend-holds ctx prev)
        dir      (cstate/run-dir run-id)
        out-path (str (fs/path dir (str "design-amend-round-" (:iter ctx) ".edn")))
        declared (design-check/design-of project code-cwd)
        ;; The declaration is the design's other half: an element the amendment
        ;; moves or adds has an id only once the canvas lists it, so the edit the
        ;; element-id rule requires is part of the answer, and the next round
        ;; judges it with the rest.
        permitted (:spec-dirs declared)
        stem      (str "design-amend-round-" (:iter ctx))
        ;; What the dry-run reads beside the answer to hold it to the round's own guards: the
        ;; question's scope and the round's findings, and each Claim's statement as the amender
        ;; launched over it, which its edits are told from.
        guard-path (str (fs/path dir (str stem "-guard.edn")))
        check-cmd (when (and project ws-id) #(amend-check-cmd project ws-id :design % guard-path))
        ;; The declaration as it stood before the amender, and whether it listed then: the first
        ;; is what an edit the round does not keep is put back to, the second whether a canvas
        ;; that no longer loads is the amender's doing.
        canvas-before  (when declared (canvas-files code-cwd permitted))
        listed-before? (when declared (= :listed (:status (design-check/elements project code-cwd))))
        ;; Every declaration path the amender wrote, as its own writes left it (never as the disk
        ;; reads after it exits, which may hold a person's edit), and every one the tree readings
        ;; saw move. A path that held something else as a launch began than the round left it at —
        ;; `canvas-before`, or the amender's own earlier writes — was written by someone between,
        ;; and putting it back would undo them: it is never `:mine?` again, though what the
        ;; amender's writes made it stays known, for the run dir to keep.
        left      (atom {})
        moved     (atom #{})
        ;; Set once the round keeps the amender's declaration: beside an appended amendment, or as
        ;; the whole of an answer that left the record as it stands.
        kept?     (atom false)
        kept-dir  (str (fs/path dir (str stem "-canvas")))
        launched  (fn [trespass]
                    (swap! moved into (:permitted trespass))
                    (swap! left
                           (fn [l]
                             (reduce (fn [l p]
                                       (let [prior    (get l p)
                                             expected (if prior (:content prior) (get canvas-before p))]
                                         (assoc l p {:content (get (:left trespass) p)
                                                     :mine?   (and (:mine? prior true)
                                                                   (= (some-> expected hash) (get (:launched-over trespass) p)))})))
                                     l (:wrote trespass)))))
        ;; Whether the declaration the amender's writes leave stands beside the amendment: nil when
        ;; nothing under it moved, {:listing reading} when it lists, {:err refusal} for the amender
        ;; to repair, or {:halt stop} when no repair of its can lift what stopped it.
        canvas-gate (fn []
                      (when declared
                        (let [now     (canvas-files code-cwd permitted)
                              changed (vec (sort (into @moved
                                                       (filter #(not= (get canvas-before %) (get now %)))
                                                       (into (set (keys canvas-before)) (keys now)))))]
                          (when (seq changed)
                            (let [reading (canvas-reading project code-cwd
                                                          (filterv #(spec-path? permitted %) changed))]
                              (cond
                                (= :listed (:status reading)) {:listing reading}
                                (canvas-unverified-causes (:cause reading))
                                {:halt (canvas-unverified-stop reading (when (seq (amender-canvas @left)) kept-dir))}
                                listed-before? {:err (canvas-refusal reading)}
                                :else nil))))))
        ;; Whether the amender's own writes left any declaration path other than it launched over.
        canvas-moved? (fn [] (some (fn [[path {:keys [content]}]] (not= content (get canvas-before path)))
                                   @left))
        settle    (fn [out]
                    (if @kept?
                      out
                      (if-let [pb (put-back-canvas! code-cwd canvas-before @left kept-dir)]
                        (assoc out :canvas-put-back pb)
                        out)))
        ;; Set once the round has an outcome to settle, so a throw before it — a launch, a
        ;; listing, an append — still puts back what the round did not keep, and a throw from the
        ;; put-back itself is not met by a second one.
        settling? (atom false)]
    (fs/create-dirs dir)
    (fs/delete-if-exists out-path)
    (spit guard-path (pr-str (cond-> {:scope (:scope holds) :findings (vec (:findings ctx))
                                      :declared-before (declared-statements canvas-before)}
                               declared (assoc :canvas-before (canvas-digest code-cwd (vec permitted))))))
    (try
    (let [{:keys [trespass launch answer invalid renumbered] :as got}
                   (renumbered-answer!
                    ctx {:label stem
                         :over prev
                         :permitted permitted
                         :out-path out-path
                         :check-cmd (when check-cmd (check-cmd out-path))
                         :first-message (design-amend-message ctx holds prev recommend baseline out-path
                                                              (some? declared)
                                                              (when check-cmd (check-cmd out-path)))
                         :findings (:findings ctx)
                         :base-key design-finding-base-key
                         :launched launched})
          ctx      (cond-> (assoc (dissoc ctx :widened-spent)
                                :stale (vec (sort (:stale answer))) :amend-launch launch
                                :stale-because (:stale-because answer) :swept (:swept answer)
                                :standing-ask (:standing-ask answer))
                     (amend-tree trespass out-path answer)
                     (assoc :amend-tree (amend-tree trespass out-path answer))
                     (seq (:stale answer))
                     (update :carry assoc :stale (:stale answer)
                             :stale-because (:stale-because answer))
                     (seq renumbered)
                     (assoc :amend-renumbered renumbered))]
      (settle
       (let [out
       (cond
        (seq (:attributed trespass))
        (trespass-stop ctx trespass out-path answer)

        (not (fs/exists? out-path))
        (unanswered-stop ctx launch)

        invalid
        (out-of-range-stop ctx got out-path)

        :else
        (let [{:keys [record disputes out-of-reach]} answer
              scope  (:scope holds)
              standing (into #{} (keep :id) (:standing-ask answer))
              answers (when (and project ws-id) (try (answered project ws-id prev) (catch Exception _ nil)))
              intent  (discover-intent [project ws-id] prev)
              ;; Every move a refusal held this round, by id: each is a decision the person was not
              ;; asked for, asked now or once the next judge files against its claim again.
              held    (atom (sorted-map))
              hold!   (fn [moves] (swap! held into (map (juxt :id identity)) moves) moves)
              ;; The granted claims this round refused back to the amender undeclared, by id.
              granted-refused (atom #{})
              guard   {:scope scope :standing standing :answers answers
                       :intent intent :findings (:findings ctx)}
              grant-ids (grant-held (:grant-holds answers) prev)
              ;; What the round put back itself, for the report: `held-footprint` plus the
              ;; declaration paths whose held Claim forms it restored.
              put-back (atom nil)
              ;; `record` with the footprint of the claims `ids` put back as `prev` states it, and
              ;; each held claim's Claim form in a declaration path the amender wrote put back as
              ;; it stood before the amender launched. A path someone else wrote since is left.
              put-back! (fn [record ids]
                          (let [fp     (held-footprint ids (:swept answer) (:stale-because answer))
                                claims (into #{} (map :id) (concat (model/claims prev) (model/claims record)))
                                ids    (:ids fp)
                                r      (if (:whole? fp) prev (put-back-subjects prev record ids))
                                paths  (when (and declared (not (:whole? fp)))
                                         (vec (for [[path {:keys [content mine?]}] (sort-by key @left)
                                                    :when (and mine? (string? content) (= content (holds code-cwd path)))
                                                    :let [now (put-back-claim-forms (get canvas-before path) content
                                                                                    (filter claims ids))]
                                                    :when (not= now content)]
                                                (do (spit (str (fs/path code-cwd path)) now)
                                                    (swap! left assoc-in [path :content] now)
                                                    path))))]
                            (swap! put-back (fn [pb] (-> (merge-with (comp vec distinct concat) pb
                                                                     (select-keys fp [:findings]))
                                                         (update :ids #(vec (sort (into (set %) (:ids fp)))))
                                                         (cond-> (:whole? fp) (assoc :whole? true)
                                                                 (seq paths) (update :canvas #(vec (distinct (concat % paths))))))))
                            r))
              entry  (fn [retreats amended?]
                       (cond-> {:iter (:iter ctx) :findings (:findings ctx)
                                :retreats retreats :disputes disputes :amended? amended?}
                         (seq (:asked-findings ctx)) (assoc :asked (:asked-findings ctx))
                         (:resurveyed ctx) (assoc :resurveyed (:resurveyed ctx))))
              out    (cond
                (nil? answer)
                (assoc ctx :control :stop :status :amend-unreadable)

                (and (nil? record) (or (seq disputes) (seq out-of-reach)))
                (assoc ctx :disputes disputes :retreats []
                       :history (conj (vec (:history ctx)) (entry [] false)))

                (and (nil? record) (not (canvas-moved?)))
                (unanswered-stop ctx launch)

                :else
                (let [;; No record beside a declaration the amender moved: the canvas edit is the
                      ;; whole answer, offered as an amendment over `prev` unchanged. It meets every
                      ;; gate an amendment's declaration meets and is never appended.
                      canvas-only? (nil? record)
                      record  (or record prev)
                      unchanged? #(= (ws/unstamp %) (ws/unstamp prev))
                      ;; What the record appended answered: not a finding whose claim the round
                      ;; put back or held for the person, in the words the judge refuted.
                      cite    (fn [record]
                                (let [back  (into (set (:ids @put-back)) (keys @held))
                                      moved (let [d (subject-delta prev record)]
                                              (into #{} cat [(:changed d) (:added d) (:dropped d)]))
                                      kept? #(let [ids (named-ids %)]
                                               (and (seq ids) (every? (fn [id] (and (back id) (not (moved id)))) ids)))]
                                  (cite-corrected :design prev record
                                                  {:iter (:iter ctx) :run-id run-id
                                                   :answered (map answered-line
                                                                  (remove kept? (accepted (:findings ctx) answer
                                                                                          design-finding-base-key)))
                                                   :resolve (fn [n] (ws/entry-at-seq project ws-id n))})))
                      written (append-amendment!
                               ctx {:kind :design
                                    :over prev
                                    :stem (str "design-amend-round-" (:iter ctx))
                                    :permitted permitted
                                    :record record
                                    :path out-path
                                    :check-cmd check-cmd
                                    :launched launched
                                    :canvas-only? canvas-only?
                                    ;; Refused like a ledger refusal, so the amender is asked to
                                    ;; put the asked claims back rather than the run stopping.
                                    ;; A move a guard holds is put back by the round itself, with
                                    ;; its finding's whole footprint (`put-back!`), and only a clause
                                    ;; the question names inside a claim the amender may repair goes
                                    ;; back to it. A person-move is held for the person, and an
                                    ;; asked claim's question already stands.
                                    :append (fn [record]
                                              (let [record  (declared-held-changes (:grant-holds answers) prev record (:record ctx))
                                                    moves   (guard-moves prev record guard)
                                                    granted (filter #(= :granted (:held %)) (:person moves))
                                                    ;; A held clause changed undeclared goes back to the
                                                    ;; amender once, to declare or undo; still
                                                    ;; undeclared, the round puts it back and the finding
                                                    ;; stays the amender's — it is never the person's.
                                                    fresh   (remove (comp @granted-refused :id) granted)]
                                              (if (seq fresh)
                                                (do (swap! granted-refused into (map :id) fresh)
                                                    {:record record :err (granted-refusal fresh)})
                                              (let [mine   (concat (remove :clause? (:asked moves))
                                                                   (:person moves))
                                                    _      (hold! (map #(refused-move % prev record (:findings ctx) (:swept answer)
                                                                                     (:stale-because answer))
                                                                   (remove #(= :granted (:held %)) (:person moves))))
                                                    record (if (seq mine) (put-back! record (map :id mine)) record)
                                                    moves  (if (seq mine) (guard-moves prev record guard) moves)
                                                    gate   (delay (canvas-gate))
                                                    drift  (delay
                                                            (when declared
                                                              (let [now (canvas-files code-cwd permitted)
                                                                    touched (touched-claims canvas-before now)
                                                                    was (into {} (map (juxt :id :statement)) (model/claims prev))]
                                                                (when (or (seq touched)
                                                                          (some #(not= (get was (:id %)) (:statement %))
                                                                                (model/claims record)))
                                                                  (let [listing (or (:listing @gate)
                                                                                    (canvas-reading project code-cwd nil))]
                                                                    (when (= :listed (:status listing))
                                                                      (drift-refusal prev record listing touched grant-ids)))))))]
                                                (cond
                                                  (guard-refusal moves scope)
                                                  {:record record :err (guard-refusal moves scope)}

                                                  (and (or @put-back (seq @granted-refused)) (nil? (subject-delta prev record)))
                                                  {:record record :unchanged? true}

                                                  (or (:err @gate) (:halt @gate))
                                                  (assoc (dissoc @gate :listing) :record record)

                                                  @drift
                                                  {:record record :err @drift}

                                                  (tree-switch-refusal project ws-id :design prev record)
                                                  {:record record :err (tree-switch-refusal project ws-id :design prev record)}

                                                  ;; A produced tree's declaration lives on only in
                                                  ;; the worktree it is carried back to, and never over
                                                  ;; an edit made there since the run laid it over.
                                                  (and home (moved-declaration home @left))
                                                  {:halt (declaration-moved-stop (:worktree home)
                                                                                 (moved-declaration home @left))}

                                                  (and canvas-only? (unchanged? record))
                                                  (do (reset! kept? true)
                                                      (try (when home (carry-declaration! home code-cwd @left))
                                                           {:record record :canvas-only? true}
                                                           (catch Exception e
                                                             {:halt (declaration-uncarried-stop
                                                                     home code-cwd @left kept-dir nil e)})))

                                                  :else
                                                  (let [record (cite record)
                                                        n      (try (ws/append-entry! project ws-id {:kind :design :amended-by (str run-id)}
                                                                                      (pr-str (ws/unstamp record)))
                                                                    (catch Exception e {::refused (ledger-refusal e)}))]
                                                    (if (::refused n)
                                                      {:record record :err (::refused n)}
                                                      ;; Committed from here: a carry-back that throws
                                                      ;; is no refusal to re-ask over — the amendment
                                                      ;; stands, and the round stops naming the paths
                                                      ;; it still owes the worktree.
                                                      (do (reset! kept? true)
                                                          (try (when home (carry-declaration! home code-cwd @left))
                                                               {:record record :seq n}
                                                               (catch Exception e
                                                                 {:halt (declaration-uncarried-stop
                                                                         home code-cwd @left kept-dir n e)}))))))))))})
                      record  (:record written)]
                  (cond
                    (:status written)
                    (refused-stop ctx written disputes)

                    ;; Nothing of the amendment outlived the put-back: no record to append, and
                    ;; what was held is asked below as though the amender had put it back itself.
                    (:unchanged? written)
                    (assoc ctx :disputes disputes :retreats [] :amend-refusals (:refusals written)
                           :history (conj (vec (:history ctx)) (entry [] false)))

                    :else
                    (let [retreats (as-> (retreat/design-retreats prev record (:findings ctx)) rs
                                     (retreat/attributed rs (:findings ctx) (:swept answer) (:stale-because answer))
                                     (into rs (retreat/declared :design prev record (:stale-because answer) rs)))
                          growth   (retreat/growth (or (get-in ctx [:carry :as-authored]) prev) record)]
                      ;; :as-authored is the design the run's first amendment read, set once:
                      ;; what growth is measured against, as on the baseline loop. :growth rides
                      ;; :carry as well, for the terminal report of a run that ends on a judgement.
                      (-> (assoc ctx
                                 :amended? true
                                 :retreats retreats
                                 :widened-spent (retreat/widened
                                                 :design prev record
                                                 (keys (design-spent (:findings ctx) (:refuted-running ctx))))
                                 :disputes disputes
                                 :amend-refusals (:refusals written)
                                 :amend-delta (subject-delta prev record)
                                 :unswept (unswept (subject-delta prev record) (:swept answer) (:stale answer))
                                 :growth growth
                                 :record-size (count (pr-str (ws/unstamp record)))
                                 ;; :appended-seq is the entry the amendment became: the newest
                                 ;; design, and the one an :asked stop leaves no judge has read.
                                 :history (conj (vec (:history ctx))
                                                (cond-> (entry retreats true)
                                                  (:seq written) (assoc :appended-seq (:seq written)))))
                          (update :carry #(-> (or % {})
                                              (assoc :growth growth)
                                              (update :as-authored (fn [x] (or x prev))))))))))
              out-of-reach (vec out-of-reach)
              declared     (declared-statements canvas-before)
              stated       (into {} (map (juxt :id #(design-check/claim-text (:statement %))))
                                 (model/claims prev))
              ;; A held claim canvas/ already stated otherwise before the amender ran is a
              ;; disagreement no repair closes — the grant holds the record, the declaration says
              ;; what the person is asked — so the declaration's text goes beside the question as
              ;; the answer it proposes.
              disagrees    (fn [id] (let [canvas (get declared id)]
                                      (when (and canvas (stated id) (not= canvas (stated id))) canvas)))
              moved        (let [d (:amend-delta out)] (into #{} cat [(:changed d) (:added d) (:dropped d)]))
              ;; Every move an earlier round of this run held and put back while a round remained to
              ;; judge it, its question already in the run's chain: only a granted hold is kept
              ;; here, and a granted claim is never asked (below).
              restored     (get-in ctx [:carry :held-restored])
              refiled      (select-keys restored (remove moved (mapcat named-ids (:findings ctx))))
              ;; A granted claim is never asked here: its change is declared, or put back and the
              ;; amender's (`held-changes-declared-and-judged`).
              asking       (into {} (remove (comp #{:granted} :held val)) (merge refiled @held))
              ;; Every held move is back as the record had it, the rest of the amendment stands
              ;; appended, and a round remains to judge it: the question goes to that judge in the
              ;; run's chain like any other held move's, and only a granted hold is remembered here
              ;; (`held-changes-declared-and-judged` — it stays the amender's, asked of no one).
              ;; An amender's own line naming a held claim is folded into the claim's, so the person
              ;; is asked about it once, in the amender's words (`held-line`).
              own          (fn [id] (first (filter #(some #{id} (line-ids %)) out-of-reach)))
              folded       (into #{} (keep (comp own key)) asking)
              held-lines   (vec (for [[id move] asking]
                                  (held-line move (own id) (disagrees id) (stated id))))
              unfolded     (vec (remove folded out-of-reach))
              deferred?    (and (seq @held) (empty? refiled) (not (:status out)) (empty? out-of-reach)
                                (:amended? out)
                                (not-any? moved (keys @held))
                                (not-any? disagrees (keys @held))
                                (let [cap (get-in ctx [:config :max-iters])] (or (nil? cap) (< (:iter ctx) cap))))]
          (cond-> out
            ;; A line the amender says only a record it may not write repairs is the person's — but
            ;; the amend stage stops the run for nobody: the line joins the run's chain as a
            ;; question (`amend-questions`), and the next round's judge keeps or settles it — or,
            ;; where the round stopped the run on a refusal, the run's end reconciles it
            ;; (`end-of-run-ask!`).
            (seq unfolded)
            (-> (assoc :out-of-reach unfolded)
                (amend-questions unfolded))

            (seq asking)
            (assoc :held-for-person (vec (vals asking)))

            @put-back
            (assoc :held-put-back @put-back)

            deferred?
            (update :carry update :held-restored merge (apply dissoc @held (keys asking)))

            ;; A held move is a question for the person whether the amender named its line or not,
            ;; and whether or not a round remains to judge the amendment that put it back: a
            ;; proceed on that amendment would leave unasked the question the repair raised. It
            ;; joins the run's chain beside the amender's own lines (`detail-never-interrupts`),
            ;; so the next judge keeps or settles it and a stop or the run's end reconciles it —
            ;; the end of a run a refusal stopped included.
            (seq held-lines)
            (-> (update :out-of-reach (fnil into []) held-lines)
                (amend-questions held-lines)))))]
         (reset! settling? true)
         out)))
      (catch Throwable t
        (if-let [stop (and (not @settling?) (::unbound (ex-data t)))]
          ;; An amender refused its launch: the round ends on that, with what it put back.
          (do (reset! settling? true) (settle stop))
          (do (when-not @settling? (settle nil))
              (throw t)))))))

(defn- resurvey-left-no-round
  "Why the amender is not launched after round `ctx`'s re-survey, or nil when it may be: the
   re-survey ran rounds of its own on the run's clock, and what it left is less than the round
   need the loop holds every round to (`:shortest-round-ms`). The amendment it would write is one
   no round of this run could judge, and one cut short records nothing."
  [ctx]
  (let [left (some-> launch/*deadline-ms* (- (System/currentTimeMillis)))
        need (:shortest-round-ms ctx)]
    (when (and left need (< left need))
      (str "the re-survey left " (max 0 left) "ms of the run's wall clock"
           (when (= :turn-deadline launch/*deadline-source*) " (cut to its core turn's deadline)")
           ", less than the " need "ms a round needs, so the design amender did not start"))))

(defn- run-design-amend-stage
  [ctx]
  (let [{:keys [dry-run?]} (:config ctx)
        recommend (get-in ctx [:record :recommend])
        [project ws-id :as ledger] (ledger-of (:config ctx))]
    (cond
      dry-run?
      (assoc ctx :control :stop :status :dry-run)

      (= :resurvey recommend)
      (let [ctx' (resurvey! ctx)]
        (if-let [why (when-not (:status ctx') (resurvey-left-no-round ctx'))]
          (assoc ctx' :control :stop :status :timed-out :error why)
          (if (:status ctx')
            ctx'
            (amend-design! ctx' :resurvey (:resurveyed-baseline ctx')))))

      :else
      ;; A finding filed under a claim a grant holds is the amender's like any other: what the
      ;; grant holds is the claim's text, and a repair that must change it is a `grant-covered`
      ;; move the append guard puts back and asks the person about. Which claim a finding is
      ;; filed under does not say whether its repair touches that text.
      (let [prev (or (judged-entry ctx) (newest-design project ws-id))]
        (amend-design! ctx recommend (stages/cited-baseline ledger prev))))))

(def design-amend-stage
  "Repair whatever the recommendation named — the record, the cut, or the
   premise.

   The premise takes two steps, and skipping the second is how the loop fails to
   converge. A re-survey repairs the BASELINE, but the design still cites the
   baseline that was wrong, and `cited-baseline` resolves the citation rather
   than the newest entry — deliberately, so a later baseline cannot silently change
   what an already-judged design was judged against. So a re-survey alone changes
   nothing the next round can see: it would judge the same design against the
   same stale baseline, reach the same verdict, and re-survey again until the
   cap. The design is re-stated against the corrected baseline here, and only that
   finishes the repair."
  {:name :amend
   :run
   run-design-amend-stage})

(def design-pipeline
  "judge -> amend, where amend may be a whole baseline loop."
  [design-judge-stage design-amend-stage])

;; ── What a capped record run owes ───────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  owed-reading
  "A record run's `run-loop` :owes-reading: what a round sent on to its second reading
   (`second-reading`) read once — `{:seq the record, :read-once ids, :amendment true}`, the last
   when it was the first reading of an amendment this run made — or nil for any other round."
  [ctx]
  (when (= :next-round (:control ctx))
    (:owes-reading ctx)))

(defn- one-reading
  "`record` held on a first reading only, as the words every surface uses for it: 'sufficient on
   one reading — second reading owed', naming what is owed (`owed`, as `owed-reading`)."
  [record {n :seq :keys [read-once amendment]}]
  (str (when n (str "entry " n " is "))
       (if (= :design-decision (:format record)) "proceeding" "sufficient")
       " on one reading — second reading owed"
       (cond (seq read-once) (str " of " (str/join ", " read-once))
             amendment       " of the amendment this run made")))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  owed-split-ask
  "The :ask by which one reading refuted, as a person's question, a claim the run's terminal ctx
   `final` ended :owed-second-reading still owing — `carried-ask`'s `{:seq :asks :about}`, :about cut
   to the owed ids — or nil. The other reading confirmed it, so the two split over a decision only
   a person can make: another reading answers neither, and the second reading's own :asks, which
   pairs per claim, does not carry this one's question."
  [final]
  (let [owed (set (get-in final [:owed-reading :read-once]))
        q    (get-in final [:carry :quiet])
        hit  (filterv owed (get-in q [:ask :about]))]
    (when (and (= :owed-second-reading (:status final))
               (= (:seq q) (get-in final [:owed-reading :seq]))
               (seq hit)
               (not (str/blank? (str (get-in q [:ask :asks])))))
      (assoc (:ask q) :about hit))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  cap-account
  "What the cap ended a record run between, read off its terminal ctx `final`, or nil when the cap
   did not end it. The terminal line and the analysis headline both print this, so a run that ended
   holding no findings never reads as one that left findings open, and a second reading that
   overturned a sufficient verdict is not reported as an ordinary cap. Findings are counted one
   per refutation (`nido.review.report/per-refutation`), as the report lists them, and an
   amendment no judge has read names the claims it answers."
  [final]
  (let [{:keys [status iter findings amended? owed-reading amend-prompt]} final
        rows        (rreport/per-refutation findings (get-in final [:record :findings]))
        n           (count rows)
        claims      (into [] (comp (mapcat :claim-ids) (distinct)) rows)
        quiet       (get-in final [:carry :quiet :iter])
        overturned? (and (pos? n) quiet (= quiet (dec iter)))
        counted     (str n " finding" (when (not= 1 n) "s"))]
    (case status
      :owed-second-reading
      (str "the cap fell between a reading and its second: " (one-reading (:record final) owed-reading)
           " — it does not stand until a reading agrees; "
           (if-let [{n :seq :keys [about]} (owed-split-ask final)]
             (str "a reading" (when n (str " (entry " n ")")) " refuted " (str/join ", " about)
                  " as a question for a person, so the split is a person's decision — a re-run"
                  " reads it again and settles nothing")
             "re-run with no amendment between"))

      :max-iters
      (str "the cap you passed was reached — this is not convergence"
           (when overturned?
             (str "; round " iter " was the second reading of round " quiet
                  "'s sufficient verdict and overturned it, " counted " open"))
           (cond
             amended?
             (str "; round " iter "'s amendment"
                  (when-let [s (get-in final [:carry :under-repair :seq])] (str " (entry " s ")"))
                  " answers " (if overturned? "them" (str "the " counted " below"))
                  (when (seq claims) (str " (on " (str/join ", " claims) ")"))
                  " and has not been read — re-run to judge it")
             (pos? n)
             (str ", and the " counted " below " (if (= 1 n) "was" "were")
                  " still open with no amendment"
                  (when amend-prompt (str " — the amend prompt is " amend-prompt)))))

      nil)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  write-owed-amend-prompt!
  "The prompt the last round's amender would have been given, written to the run dir as
   `amend-prompt-round-<n>.md` when the run ended at its cap holding findings that round never
   amended — the cap fell on a `spent` subject and ended :unfixable, at the judgement or after
   amending the rest (`unspent-at-cap`), whose withheld :spent-findings are then the prompt's — and
   its path; nil when the run owes no amendment. A person who corrects the record by hand then works
   under the rules the amender would have, the withdrawal offer above all, rather than rewording it
   once more. A design round that recommended a re-survey has no prompt: its repair is a loop."
  [final]
  (let [{:keys [status findings amended? record iter]} final
        run-id   (get-in final [:config :run-id])
        design?  (= :design-decision (:format record))
        owed     (if amended? (:spent-findings final) findings)
        owed?    (and run-id (seq owed)
                      (or (and (= :max-iters status) (not amended?))
                          (and (= :unfixable status) (spent-at-cap final)))
                      (not (and design? (= :resurvey (:recommend record)))))
        final    (-> final (assoc :findings owed) (dissoc :spent-findings))]
    (when owed?
      (let [dir      (cstate/run-dir run-id)
            out-path (str (fs/path dir (str (when design? "design-") "amend-round-" iter ".edn")))
            path     (str (fs/path dir (str "amend-prompt-round-" iter ".md")))
            cwd      (get-in final [:config :cwd])
            message  (if design?
                       (let [[project ws-id :as ledger] (ledger-of (:config final))
                             prev (or (judged-entry final) (newest-design project ws-id))]
                         (design-amend-message
                          final (amend-holds final prev) prev (:recommend record)
                          (stages/cited-baseline ledger prev)
                          out-path
                          (some? (design-check/design-of project (or (get-in final [:config :code-cwd]) cwd)))))
                       (baseline-amend-message final (or (judged-entry final) (under-repair final)) out-path))]
        (fs/create-dirs dir)
        (spit path message)
        path))))
