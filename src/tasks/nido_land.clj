;; src/tasks/nido_land.clj
(ns tasks.nido-land
  "The landing gate: refuse a branch whose design does not stand right now.

   Takes the pre-push position beside `bb nido:test`, and for the same reason —
   this repo has no CI and no merge queue, so what runs before the fast-forward
   is the only gate there is. The test suite asks whether the code works. This
   asks whether anyone still believes the premise it was written against.

   It refuses by exit code, not by a paragraph in a recipe. A rule that lives
   only in prose is followed by whoever read the prose."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.set :as set]
   [clojure.string :as str]
   [nido.coordinator.view.landings :as landings]
   [nido.core.landing :as landing]
   [nido.core.policy :as policy]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.standing :as standing]
   [nido.design.check :as design]
   [nido.design.footprint :as footprint]
   [tasks.nido-container :as nido-container]
   [tasks.nido-design :as nido-design]
   [tasks.nido-envision :as nido-envision]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as cws]
   [nido.platform.admission :as admission]
   [nido.platform.clutch :as clutch]
   [nido.platform.enclosure.container :as container]
   [nido.boot.jobs :as jobs]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.project :as project]
   [nido.platform.runtime :as runtime]
   [nido.platform.shared-tmp :as shared-tmp]
   [nido.platform.test-slot :as test-slot]
   [nido.review.envision :as envision]
   [nido.review.implementation :as impl]
   [nido.review.launch :as review-launch]
   [nido.review.own-state :as own-state]
   [nido.coordinator.record.fabric :as rf]
   [nido.review.cwd :as rcwd]
   [nido.session.change :as change]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.task-args :as task-args]
   [nido.core.client :as client]
   [nido.core.release :as release]
   [nido.platform.jj :as jj]
   [nido.platform.launch :as launch]
   [nido.platform.vcs-guard :as vcs-guard]
   [nido.coordinator.work :as work]))

(defn- way-out
  "What to DO about a refusal, as commands rather than advice.

   Every refusal here stops an agent mid-landing, and an agent told only that it
   is blocked will either guess or stop. Each reason has one route back and it
   is short; spelling it at the point of refusal is the difference between a
   gate that teaches the workflow and one that merely enforces it."
  [{:keys [reason seq replaced-by ids merged]}]
  (case reason
    :premise-unconfirmed
    (str "  The design rests on survey claims no design round has confirmed against\n"
         "  the code" (when (not-empty ids) (str ": " (str/join ", " (map #(str "[" % "]") ids)))) ".\n"
         "  Landing waits on premises the design rounds confirmed — a grant, or a\n"
         "  clearance written before premises were checked, does not stand in for it.\n"
         "  1. bb nido:review:design — its round checks each premise against the code\n"
         "     and records the confirmed ones on the clearance. A premise it refutes\n"
         "     re-surveys just that claim; run it until the design is cleared.")

    :premise-retracted
    (str "  The baseline is not merely stale, somebody found it FALSE — read entry "
         seq "\n  for the counterexample before you touch anything.\n"
         "  1. baseline the area again and append a new :baseline (/design §4)\n"
         (when replaced-by
           (str "     (entry " replaced-by " corrects it — start from there)\n"))
         "  2. supersede the design so it cites the corrected baseline\n"
         "  3. bb nido:review:design — until it proceeds, which clears it; its round\n"
         "     checks the survey's claims the design rests on")

    :design-invalidated
    (str "  The review round read the code against this design and found the\n"
         "  DESIGN wrong, not its execution — entry " seq " says which invariants\n"
         "  it broke and what it needs. The work goes back to the design:\n"
         "  1. write a superseding :design that answers the verdict — raise a\n"
         "     blocker instead when only a person can say which way it goes\n"
         "  2. bb nido:review:design — until it proceeds, which clears it")

    :premise-superseded
    (str "  The baseline this design cites was re-surveyed AFTER the design was\n"
         "  written, so the design stands on a reading nobody holds any more.\n"
         "  Nobody said it was false — this is not a retraction — the ground\n"
         "  simply moved under it.\n"
         "  1. supersede the design so it cites the re-survey:\n"
         "     a new :design entry with :baseline {:seq "
         (or replaced-by "<the new one>") " …}\n"
         "     and :supersedes {:seq <this design> :why \"…\"}\n"
         "  2. bb nido:review:design — until it proceeds, which clears it")

    :premise-goal-superseded
    (str "  The baseline this design stands on (entry " seq ") was scoped for a\n"
         "  goal that has since been replaced — entry " replaced-by " is the live one.\n"
         "  The survey is owed again before the design is:\n"
         "  1. baseline the area again under the live goal: a new :baseline with\n"
         "     :intent {:seq " replaced-by "} and :supersedes {:seq " seq " :why \"…\"}\n"
         "  2. supersede the design so it cites both, then bb nido:review:design,\n"
         "     until it proceeds")

    :goal-superseded
    (str "  The design serves the goal at entry " seq ", replaced at entry "
         replaced-by " —\n  it serves a goal nobody holds.\n"
         "  1. if the baseline under it was scoped for the same goal, baseline the\n"
         "     area again first — citing :intent {:seq " replaced-by "} and\n"
         "     superseding it\n"
         "  2. supersede the design so it cites :intent {:seq " replaced-by "}\n"
         "  3. bb nido:review:design — until it proceeds, which clears it")

    :premise-predates-merge
    (str "  The baseline this design stands on (entry " seq ") surveys the area as it\n"
         "  was before this workstream's own change merged (entry " merged "), so the\n"
         "  design describes code the merge has since changed.\n"
         "  1. survey the area again from the session worktree: a new :baseline that\n"
         "     supersedes nothing — restating entry " seq " carries its stale reading\n"
         "  2. supersede the design so it cites it, then bb nido:review:design,\n"
         "     until it proceeds")

    :goal-retracted
    (str "  The goal this work serves was found untrue — read entry " seq " for\n"
         "  why before you touch anything, then restate it.\n"
         "  1. append an :intent with :supersedes naming the retracted one\n"
         "  2. baseline the area again under it, citing the new intent\n"
         "  3. supersede the design so it cites both, then bb nido:review:design\n"
         "     until it proceeds")

    :design-retracted
    (str "  Somebody found this design untrue — read entry " seq " first.\n"
         "  Write a superseding :design and run bb nido:review:design until it\n"
         "  proceeds. Do not amend the retracted one:\n"
         "  it stays in the ledger.")

    :no-premise
    (str "  This design cites no baseline — it predates the baseline event.\n"
         "  1. baseline the area and append a :baseline (/design §4)\n"
         "  2. supersede the design so it cites it, then bb nido:review:design\n"
         "     until it proceeds")

    :not-cleared
    (str "  The design stands and nothing has cleared it. Run bb nido:review:design:\n"
         "  a round that proceeds clears it. A round that stops for a person parks a\n"
         "  blocker; answer it, and run the round again.")

    :unreadable-ledger
    (str "  An entry this depends on will not parse, so standing cannot be\n"
         "  derived — and it fails closed rather than waving the branch through.\n"
         "  Find the unreadable entry with bb nido:workstream:show and supersede or\n"
         "  retract it; a ledger nobody can read is not a ledger anybody may land on.")

    (str "  No route recorded for " reason " — say so rather than working around it.")))

(defn- owner-unread
  "Why the workstream that owns `cwd`, just read as none, cannot be taken for none; nil when the core
   answers that none does."
  [cwd]
  (try
    (when (rcwd/owner cwd) "it did not answer a moment ago")
    (catch Throwable e (or (ex-message e) (str (class e))))))

(defn- owner-of
  "The workstream that owns `cwd`, as [project ws-id], or nil when the core answers that none does.
   Throws, marked for `asked`, when it could not be read: an owner nobody could name is not none."
  [cwd]
  (or (rcwd/project+ws-from-cwd cwd)
      (when-let [why (owner-unread cwd)]
        (throw (ex-info (str "whose worktree " cwd " is could not be read: " why) {:core :unreachable})))))

(defn- asked
  "What `question` answers of `files` and `cwd` — its exit code — or {:unasked why} when the core
   could not be asked something it reads."
  [question files cwd]
  (try
    (question files cwd)
    (catch clojure.lang.ExceptionInfo e
      (if (= :unreachable (:core (ex-data e))) {:unasked (ex-message e)} (throw e)))))

(defn- unasked-refusal
  "Refuse a check whose questions answered `answers` when one went unasked, saying so once; its exit
   code, 0 when none did."
  [answers]
  (if-let [why (some :unasked (filter map? answers))]
    (do (println (str "land:check REFUSED · the core could not be asked — " why))
        (println "\nHow to clear it:")
        (println (str "  Nobody could tell what this change is held to, which is not the same as nothing\n"
                      "  holding it. Run this again once the core answers; bb nido:core:status says\n"
                      "  whether it does."))
        1)
    0))

(def ^:private ^:dynamic *found*
  "While a check is read for its typed report (`check-report`), an atom of what it found beside its
   exit code: :unjudged, :refuted and :owed, each the claim ids, and :untold, what kept a question
   from being asked at all. Nil otherwise."
  nil)

(defn- found!
  "Add `m` ({kind [id …]}) to what the check being read found."
  [m]
  (when *found* (swap! *found* #(merge-with into % (update-vals m vec)))))

(defn- landing-design
  "The design a landing of `ws-id` is held to: its governing design, or nil when a person
   deactivated nido's recipe on it — the recipe wrote that design, and stopping the recipe is the
   person's word that its records no longer decide what lands."
  [project ws-id]
  (when-not (some-> (cws/read-ws project ws-id) standing/deactivated?)
    (standing/governing-design project ws-id)))

(defn- out-of-reach-note
  "What a landing of `design` carries that no design round could check: the premises `ids` its
   rounds ruled out of the code's reach. Named at the landing, the one place a person reads before
   the design's work reaches main, because nothing else will ever ask them."
  [design ids]
  (str "  " (count ids) " premise(s) of the survey at entry " (get-in design [:baseline :seq])
       " are out of the code's reach, so no round confirmed them — the lander vouches for: "
       (str/join ", " (map #(str "[" % "]") ids))
       "\n  — each design decision's :premise-rulings says why."))

(defn- uncleared-refusal
  "Why `design`, whose standing `st` is not cleared, may not land: what blocks it, else the premises
   no design round has confirmed — named, for a design that stands and is buildable — else that its
   round has not cleared it. The one reading land:check and land:record both refuse on."
  [design st]
  (or (:blocked st)
      (when (and (:buildable? st) (seq (get-in st [:premises :unconfirmed])))
        (let [ids (get-in st [:premises :unconfirmed])]
          {:reason :premise-unconfirmed :seq (:seq design) :ids ids
           :detail (str "the design at entry " (:seq design) " rests on "
                        (count ids) " survey claim(s) of entry "
                        (get-in design [:baseline :seq])
                        " no design round has confirmed: " (str/join ", " ids))}))
      {:reason :not-cleared :seq (:seq design)}))

(defn- standing-check
  "Refuse unless this session's design DECISION stands: not retracted, cleared by
   its round with every premise it rests on confirmed by the design rounds, and the
   exact baseline it cites still live. `:cleared?`, and not `:buildable?` or
   `:decided?`: a person's grant lets a design be built, and does not confirm what
   it rests on. An unconfirmed premise is refused by name, with bb nido:review:design
   as the way out. Whether a baseline round ever reviewed the survey is not asked.

   A PLAIN workstream with NO design passes. Most do not have one — scratch
   workstreams, pickups mid-flight — and a gate that demanded a design of every
   branch would stop the work that has not reached one yet, which is not what
   this is for. An ACTIVATED one with none is refused: it runs nido's recipe, so
   it owes a design, and landing it would skip that silently. The stage it owes
   is asked of `pipeline/of` rather than guessed, as review's refusal does."
  [_files cwd]
  (if-let [[project ws-id] (owner-of cwd)]
    (if-let [design (landing-design project ws-id)]
      (let [st (standing/of-design project ws-id design)]
        (if (:cleared? st)
          (do (println (str "land:check ok · design at entry " (:seq design)
                            " stands, "
                            (if-let [c (:cleared-by st)]
                              (str "cleared at entry " c)
                              (str "approved at entry " (:approved-by st)))
                            (let [n (count (get-in st [:premises :confirmed]))
                                  m (count (get-in st [:premises :out-of-reach]))]
                              (cond
                                (pos? n) (str ", " n " premise(s) confirmed")
                                (zero? m) ", resting on no survey claim"
                                :else    ""))))
              (when-let [ids (not-empty (get-in st [:premises :out-of-reach]))]
                (println (out-of-reach-note design ids)))
              0)
          (let [b (uncleared-refusal design st)]
            (println (str "land:check REFUSED · " (name (:reason b))))
            (when-let [d (:detail b)] (println (str "  " d)))
            (println "\nHow to clear it:")
            (println (way-out b))
            1)))
      (let [w (cws/read-ws project ws-id)]
        (cond
          (some-> w standing/deactivated?)
          (do (println "land:check ok · nido's recipe is deactivated here — no design gates the landing")
              0)

          (some-> w standing/activated?)
          (let [due (:stage (:next (pipeline/of project ws-id)))]
            (println "land:check REFUSED · no-design")
            (println "  nido's recipe runs on this workstream, and it holds no design record.")
            (println "\nHow to clear it:")
            (println (str "  This workstream is owed " (if due (name due) "a design")
                          " — write what it owes (the /design skill), let"))
            (println "  bb nido:review:design clear the design, then land. If the recipe should not")
            (println "  govern this work, a person takes it off with bb nido:deactivate.")
            1)

          :else
          (do (println "land:check ok · this workstream's design record holds nothing to stand on")
              0))))
    (do (println (str "land:check ok · " cwd " is no nido session — nothing to stand on"))
        0)))

(defn- coords
  "[project tree] for a check reading its files from `files` on behalf of `cwd`: the project is
   `cwd`'s, and the tree is `files` — which is `cwd` itself unless a landing runs the check over
   the tree it is about to push, a workspace no session or project directory owns."
  [files cwd]
  (when-let [[project worktree] (nido-design/coords cwd)]
    [project (if (= files cwd) worktree files)]))

(defn- unplaced
  "Refuse a tree checked for `cwd` when `cwd` is in no project's checkout and in no session
   (`coords` nil): `unasked`, what a check could not ask of it, is unknown, and unknown is never a
   pass. Answers the exit code. A typed report is told it was never asked (:untold), so a landing
   reads it as a question not answered, never as one that refused the change."
  [cwd unasked]
  (found! {:untold [unasked]})
  (println (str "land:check REFUSED · " cwd " belongs to no project nido holds, so " unasked))
  (println "\nHow to clear it:")
  (println (str "  Run it from the project's checkout or one of its session worktrees — or register the\n"
                "  project: bb nido:project:add <name> <directory>. Which projects nido holds is its\n"
                "  clutch's to say: " (core/nido-root) " is the home asked here (NIDO_HOME names another)."))
  1)

(defn- structure-check
  "Refuse unless the CODE still obeys the design the project declared.

   A different question from the one above, and the reason both are here. Standing
   asks whether anyone still believes the premise this branch was written against.

   Both say DESIGN now, and they are still two subjects: the workstream's design
   RECORD, which a human granted, and the project's declared design, which fukan
   checks. This used to say `structure` for the second so the two lines could not
   be confused — a fudge that cost the seam a second vocabulary, since every other
   reading calls the model a design. Naming the record as a record dissolves it,
   and one sentence now serves every reading that has to say a project declares
   none.
   This asks whether the branch left the codebase in the shape the project says it
   has — a `canvas/` model, checked by fukan against the extracted call graph.

   A branch can pass one and fail the other in either direction, so neither
   substitutes for the other, and neither belongs in a recipe: a rule that lives
   only in prose is followed by whoever read the prose."
  [files cwd]
  (if-let [[project worktree] (coords files cwd)]
    (let [result (design/check project worktree)]
      (case (:status result)
        :unmodelled  (do (println (str "land:check ok · " (design/unmodelled-line project)))
                         0)
        :satisfied   (do (println (str "land:check ok · the code obeys " project "'s declared design"))
                         0)
        :violated    (let [{:keys [body] n :count} (design/refusal result)]
                       (println (str "land:check REFUSED · " n " violation"
                                     (when (not= 1 n) "s")
                                     " of " project "'s declared design\n"))
                       (println body)
                       (println "\nHow to clear it:")
                       (println (str "  Landing is where that gets decided rather than inherited.\n"
                                     "  Re-run with bb nido:design:check."))
                       1)
        :undecidable (do (println (str "land:check REFUSED · the design check did not complete: "
                                       (:error result)))
                         (println "\nHow to clear it:")
                         (println (str "  This is not a clean bill of health, it is nobody being able\n"
                                       "  to tell. Fix the checker — bb nido:design:check reproduces\n"
                                       "  it — rather than landing on an answer that was never given."))
                         2)))
    (unplaced cwd "whether its code obeys a declared design cannot be told")))

(defn- settled-check
  "Refuse a workstream on which something has not settled (`pipeline/landing-held`) before the push: a
   question or findings raised since its Land was pressed, QA owed or failed, or — for a drain's slice — a
   slice it rests on that has not landed. A change of no workstream, or of one nido's recipe does not
   run on, owes none of it and passes."
  [_files cwd]
  (let [[project ws-id] (owner-of cwd)
        why   (some->> ws-id (pipeline/landing-held project))
        slice? (when why (some-> (cws/read-ws project ws-id) drain/slice?))]
    (if why
      (do (println (str "land:check REFUSED · " (name (:reason why))))
          (println (str "  " (:message why)))
          (println "\nHow to clear it:")
          (if slice?
            (println (str "  A slice lands from its own session by `bb nido:drain:land :slice " ws-id "`,\n"
                          "  once every slice it rests on has landed, its newest review passed, and nothing\n"
                          "  else on it is left to settle: its QA, its findings, a question on it."))
            (println (str "  Settle that, then land again: a Land already pressed still stands.\n"
                          "  `bb nido:owed` in its worktree says what is owed now.")))
          1)
      0)))

(defn- resolve-rev
  "The commit id `rev` names in `cwd` right now, or nil when it names nothing or jj cannot be asked."
  [cwd rev]
  (try
    (let [{:keys [exit out]} (jj/jj! cwd "log" "-r" rev "-T" "commit_id" "--no-graph")]
      (when (zero? (long exit)) (not-empty (str/trim (or out "")))))
    (catch Throwable _ nil)))

(defn- unreadable-fabric
  [error]
  (println (str "land:check REFUSED · the fabric could not be read on this tree: " error))
  (println "\nHow to clear it:")
  (println (str "  Nobody could tell whether what this change put at stake holds, which is not the\n"
                "  same as it holding. bb nido:review:loop reads the same fabric, and says why."))
  2)

(def ^:private ^:dynamic *elsewhere*
  "Where a check collects what each reading of the fabric it makes says of objections to come
   (`note-elsewhere!`): an atom of a vector, or nil when nobody asked."
  nil)

(defn- elsewhere
  "The claims and arguments of the fabric `reading` that nothing in `ids` rests on: no finding
   against one, and no judgement that one fails, can turn what this reading says of `ids`. A claim rests on the
   arguments for it, on those for an obligation it lays (`link⊗claim`), on what the reading says it
   waits for and on the generic it is an instance of; an argument rests on its premises. Followed
   to the end, whether or not an argument holds now. A generic is no node, so it is never among
   these, and neither is a node of any other kind, such as an obligation."
  [reading ids]
  (let [rows  (:nodes reading)
        by-id (group-by :node rows)
        justs (filter #(= :justification (:kind %)) rows)
        for-  (merge-with into
                          (group-by #(str (:target %)) justs)
                          (group-by #(last (str/split (str (:target %)) #"⊗"))
                                    (filter #(str/includes? (str (:target %)) "⊗") justs)))
        under (fn [id]
                (concat (map :node (for- id))
                        (mapcat (fn [r] (concat (:premises r)
                                                (keep identity [(:instance-of r)])
                                                (mapcat #(concat (:premises %) (:justifications %)
                                                                 (keep identity [(:justification %)]))
                                                        (:why r))))
                                (by-id id))))]
    (loop [todo (vec ids) rests (set ids)]
      (if-let [id (peek todo)]
        (let [more (remove rests (distinct (under id)))]
          (recur (into (pop todo) more) (into rests more)))
        (into #{} (comp (filter #(#{:claim :justification} (:kind %))) (map :node) (remove rests)) rows)))))

(defn- named-in
  "Every id the fabric `reading` names: its nodes, what they argue for, rest on and instantiate, and
   its generics, which are no nodes of it and may have no instance to name them."
  [reading]
  (into (into #{} (keep #(if (map? %) (:generic %) %)) (:generics reading))
        (comp (mapcat (fn [r] (concat [(:node r) (:target r) (:instance-of r)] (:premises r)
                                      (mapcat #(concat (:premises %) (:justifications %) [(:justification %)])
                                              (:why r)))))
              (keep identity))
        (:nodes reading)))

(defn- note-elsewhere!
  "Keep, for whoever asked (`*elsewhere*`), what `reading` holds that none of `ids` rests on
   (`elsewhere`) and every id it names. `base` is the reading of main the change was compared with,
   whose ids are named too: a claim the change renamed goes by its old id there. `recorded` is the
   ids of the verdicts this check's own judge gave."
  ([reading ids] (note-elsewhere! reading ids nil))
  ([reading ids base] (note-elsewhere! reading ids base nil))
  ([reading ids base recorded]
   (when *elsewhere*
     (swap! *elsewhere* conj {:elsewhere (elsewhere reading ids)
                              :recorded  (set recorded)
                              :named     (into (set ids) (concat (named-in reading) (named-in base)))
                              :main?     (boolean (seq (:nodes base)))}))))

(defn- left-by
  "What a passed check leaves of the `noted` readings (`note-elsewhere!`): `:elsewhere`, what every
   one holds and nothing checked rests on, `:known`, every id any of them names — nil when none
   of them read main, since an id main alone names would then pass for one nobody has — and
   `:recorded`, the ids of the verdicts the check's own judge gave."
  [noted]
  {:elsewhere (if (seq noted) (apply set/intersection (map :elsewhere noted)) #{})
   :known     (when (some :main? noted) (into #{} (mapcat :named) noted))
   :recorded  (into #{} (mapcat :recorded) noted)})

(defn- excused?
  "Whether an objection to `about` can turn no check that left `left` (`left-by`) into a refusal:
   nothing it checked rests on it, or it is a claim or argument by its id (`<namespace>/<name>`) that
   neither the landing's tree nor main names, so another branch alone declares it."
  [{:keys [elsewhere known]} about]
  (boolean (or (contains? elsewhere about)
               (and known
                    (re-matches #"[^/⊗\s]+/[^/⊗\s]+" (str about))
                    (not (contains? known about))))))

(defn- as-live
  "`reading` with the nodes `ids` live, and no reason left against them."
  [reading ids]
  (update reading :nodes (partial mapv #(if (contains? (set ids) (:node %)) (-> % (assoc :status :live) (dissoc :why)) %))))

(defn- as-accepted
  "`reading` as it would read were the assumptions `ids` accepted: live, those acceptance makes live as
   they stand, and with them every due claim an argument then met makes live (`own-state/own-state`:
   `:acceptance-lifts`, `:argument-lifts`). An argument is met when it holds and its every premise is
   live. Followed until nothing more is met, since an argument can rest on a claim another meets."
  [reading ids]
  (let [args    (group-by :target (filter #(and (= :justification (:kind %)) (= :holds (:status %))) (:nodes reading)))
        lifted  (fn [by] (into #{} (comp (filter #(= :claim (:kind %))) (filter #(by (own-state/own-state %))) (map :node))
                               (:nodes reading)))
        argued  (lifted :argument-lifts)]
    (loop [reading (as-live reading (filter (lifted :acceptance-lifts) ids))]
      (let [live (into #{} (comp (filter #(= :live (:status %))) (map :node)) (:nodes reading))
            met  (filter (fn [id] (and (not (live id)) (some #(every? live (:premises %)) (args id)))) argued)]
        (if (seq met) (recur (as-live reading met)) reading)))))

(defn- envisioned-reading
  "What the fabric, read on the tree being landed, says of the workstream's envisioned design:
   `{:reading :intent :routed :owed :acceptance?}`, or `{:error}`, `:acceptance?` that the design
   would clear were the assumptions it awaits the person on (`:awaited`) accepted. The clearance was read on the tree the design
   converged on; code moved since can leave a claim it judged unjudged at what it reads now, and
   this is where that is seen — the same reading the stage made, in either home."
  [project ws-id worktree design]
  (let [intent  (some->> (get-in design [:intent :seq]) (cws/entry-at-seq project ws-id))
        reading (envision/read! project ws-id worktree intent design)]
    (if (not= :read (:status reading))
      {:error (:error reading)}
      (let [r (envision/route reading ws-id intent design)]
        {:reading reading :intent intent :routed r
         :acceptance? (boolean (and (seq (:awaited r))
                                    (:cleared? (envision/route (as-accepted reading (:awaited r)) ws-id intent design))))
         :owed    (concat (:judge-truth r) (:judge-form r) (:judge-just r) (map :id (:designer r)))}))))

(defn- clears-but-for?
  "Whether the envisioned design would clear were the findings that alone hold back the claims `held`
   dismissed: `envision/route` over its reading with those claims live. Routed whole, so whatever
   else refuses the clearance — a refuted assumption, an obligation held back by anything but
   `held` — still does, though `:owed` names neither. A claim this reading holds back for more
   than a finding is left as it reads."
  [{:keys [reading intent error]} ws-id design held]
  (let [alone?  #(and (contains? (set held) (:node %)) (own-state/finding-alone? %))]
    (and (not error)
         (:cleared? (envision/route (as-live reading (map :node (filter alone? (:nodes reading)))) ws-id intent design)))))

(defn- envisioned-verdict
  "Refuse unless the envisioned design still clears (`envisioned-reading`): nothing routed to the
   judge or to the workstream's agent, every part's obligation live, and no assumption it rests on
   refuted. A part argued only through an assumption the person has not accepted refuses too: each
   such assumption is named with what it says, and where nothing else is owed, how it is accepted is
   the way out."
  [design {:keys [error reading routed owed acceptance?]}]
  (if error
    (unreadable-fabric error)
    (do (note-elsewhere! reading (concat (:serving routed) (keys (:obligations routed)) owed
                                         (:person routed) (:waiting routed)))
        (if (:cleared? routed)
          (do (println (str "land:check ok · the fabric still clears the design at entry " (:seq design)
                            " on this tree"))
              0)
          (do (found! {:unjudged (concat (:judge-truth routed) (:judge-form routed) (:judge-just routed))
                       :owed     (concat (map :id (:designer routed)) (:awaited routed))})
              (let [awaited (:awaited routed)
                    said    (into {} (keep (fn [{:keys [node doc]}] (when-not (str/blank? doc) [node (str/trim doc)])))
                                  (:nodes reading))
                    name!   #(doseq [id awaited] (println (str "  " id (some->> (said id) (str "  — ")))))
                    accept  "bb nido:design:accept :claim <claim id>"]
                (if acceptance?
                  (do (println (str "land:check REFUSED · the design at entry " (:seq design) " rests on "
                                    (if (next awaited) "assumptions" "an assumption")
                                    " the person has not accepted"))
                      (name!)
                      (println "\nHow to clear it:")
                      (println (str "  Nothing checks an assumption, so only the person can accept it. Put it to them.\n"
                                    "  If they accept: " accept ", then land again.\n"
                                    "  If they reject it: change the design so it no longer rests on it, and run\n"
                                    "  bb nido:review:design.")))
                  (do (println (str "land:check REFUSED · the design at entry " (:seq design)
                                    " no longer clears on this tree"))
                      (doseq [id owed] (println (str "  " id)))
                      (when (seq awaited)
                        (println (str "and by the person — accept (" accept ") or reject each assumption:"))
                        (name!))
                      (println "\nHow to clear it:")
                      (println (str "  The code moved what a judgement read, or the design moved under it.\n"
                                    "  Run bb nido:review:design — it asks again only what moved — and land\n"
                                    "  once it clears.")))))
              1)))))

(defn- law-notes
  "Print, as notes, the fabric laws the change breaks that main did not (`envision/laws-of-change`'s
   `:own`): a reading, never a refusal — no check's exit code moves on it."
  [laws]
  (doseq [{:keys [structure law offenders]} (:own laws)]
    (println (str "land:check note · this change breaks a fabric law main does not: " (if (keyword? structure) (subs (str structure) 1) (str structure)) " — " law
                  " (" (count offenders) " offending"
                  (when (seq offenders)
                    (str ": " (str/join ", " (map #(str/join " ⊗ " %) (take 3 offenders)))
                         (when (< 3 (count offenders)) ", …")))
                  ")"))))

(defn- implementation-reading
  "What the fabric, read on the tree being landed, says of what the change put at stake in the
   design, routed as the implementation review routes it (`impl/read-change!`, `impl/route`):
   `{:base :tip :agenda :laws :routed :owed :unseen :unread? :recorded}`, or `{:error}`.

   A claim failing at the change's base already (`impl/base-verdicts!`) is main's and is not owed.
   What the base's ledgers do not answer is asked of a judge only when `asked` names it: `asked` is
   the claims a judge was just asked again about, and `ctx` the judge's (`judge-ctx`). Every other
   verdict is read off the ledgers. `:unseen` says why no review stands for the change
   (`impl/outcome-of`), nil when one does, and `:unread?` that jj could not tell."
  [project ws-id worktree design ctx asked]
  (let [chg     (impl/change worktree)
        outcome (impl/outcome-of project worktree chg)
        ;; the claims the review's lens found broken are at stake as the change's own agenda is
        raised  (vec (:raised outcome))
        {:keys [base tip agenda change error laws]} (impl/read-change! {:project project :ws-id ws-id :raised raised
                                                                   :worktree worktree :design design :change chg})]
    (if error
      {:error error}
      (let [failing (mapv :id (:fixer (impl/route tip agenda {:raised raised})))
            at-base (fn [ids judge]
                      (impl/base-verdicts! (merge ctx {:project project :ws-id ws-id :worktree worktree :design design
                                                       :change change :redefined (:redefined agenda) :moved (:moved agenda)})
                                           ids judge))
            bv      (at-base failing nil)
            open    (filterv (set asked) (:unknown bv))
            bv2     (when (seq open) (at-base open (:judge ctx)))
            r       (impl/route tip agenda {:raised raised :pre (concat (keys (:pre bv)) (keys (:pre bv2)))})]
        {:base base :tip tip :agenda agenda :laws laws :routed r :recorded (:recorded bv2)
         :unread? (some? (:unanswered outcome))
         :owed   (concat (:judge r) (:judge-just r) (map :id (:fixer r)) (map :id (:agent r)) (:person r))
         :unseen (or (impl/unsearched outcome)
                     (when (seq (:gaps outcome))
                       (str "its review found claims the design is missing: "
                            (str/join "; " (map :statement (:gaps outcome))))))}))))

(defn- awaiting-verdict
  "The claims `routed` hands the agent as :waiting that wait on nothing but a verdict nobody has
   given: every reason each is due is its own want of one — an open finding against a guarantee, which
   the judge rules on, included — an argument routed to the judge, or a premise that is live, is
   routed to the judge, or itself waits so. Nothing refuses the change over them; one that waits on anything
   else — a failing premise, an assumption nobody accepted, an element not built — is not among them.

   Every reason fukan gives is read here: :no-valid-evidence, :rebutted, :argument-not-met and
   :premise-not-met as above; :failed, :broken, :compound, :unanswered (a computed claim no rule
   answers) and :unaccepted each want something changed or accepted, and so does any reason fukan
   gives that is not one of these."
  [tip routed]
  (let [rows   (into {} (comp (filter #(= :claim (:kind %))) (map (juxt :node identity))) (:nodes tip))
        judge? (set (:judge routed))
        just?  (set (:judge-just routed))
        waits? (fn waits? [seen id]
                 (let [{:keys [status why instance-of realized] :as row} (rows id)
                       own? (contains? (own-state/own-state row) :awaits-verdict)]
                   (or (= :live status)
                       (contains? judge? id)
                       (and (= :due status) (seq why) (not (contains? seen id))
                            (not (and instance-of (false? realized)))
                            (some (comp #{:premise-not-met :argument-not-met} :because) why)
                            (every? (fn [{:keys [because premises justifications]}]
                                      (case because
                                        (:no-valid-evidence :rebutted) own?
                                        :argument-not-met (and (seq justifications) (every? just? justifications))
                                        :premise-not-met  (and (seq premises)
                                                               (every? #(waits? (conj seen id) %) premises))
                                        false))
                                    why)))))]
    (into #{} (comp (filter #(= :waiting (:why %))) (map :id) (filter #(waits? #{} %))) (:agent routed))))

(defn- rebutted-assumptions
  "The assumptions `routed` hands the person that hold the change: those a finding stands against.
   One merely not accepted yet holds nothing (`impl/route`)."
  [tip routed]
  (let [rebutted (into #{} (comp (filter #(some (comp #{:rebutted} :because) (:why %))) (map :node)) (:nodes tip))]
    (filter rebutted (:person routed))))

(defn- implementation-verdict
  "Refuse unless what the change put at stake in the design is clear on the tree being landed, and a
   review saw the change as it is (`implementation-reading`):

   - every claim it moved, and every claim the review's lens found it broke, is live there — judged at the digests it reads now, with no finding open
     against it — or failed at the change's base already: what main already got wrong is not this
     change's to fix and does not hold it;
   - nothing is owed for it — no public function it added that the design does not account for;
   - the review that stands for the change (main may have moved under it since, the change may not
     have) ran its lens and left no claim the design is missing.

   `asked` is the claims a judge was asked again about before this reading, and its answer is
   `:recorded`, the ids of what it recorded, and `:unanswered`, the claims it gave no verdict on:
   each of those refuses, even one another review has cleared since. Where all that is missing is
   whether a review saw the change, which jj could not tell (`:unread?`), nothing refuses the change
   and the answer is 2, a question not answered. What the typed report calls :owed is what refuses
   the change: not an assumption merely unaccepted, nor a claim that only waits on one of the
   :unjudged (`awaiting-verdict`). A fabric law the change breaks that main did not is printed as a note
   (`law-notes`), never a refusal."
  [{:keys [error base tip agenda laws routed owed unseen unread?] :as reading} asked {:keys [recorded unanswered]}]
  (if error
    (unreadable-fabric error)
    (do (law-notes laws)
        (note-elsewhere! tip (concat (:at-stake routed) (:arguments agenda) owed) base
                         (concat recorded (:recorded reading)))
        (cond
          (and (:clear? routed) (nil? unseen) (empty? unanswered))
          (do (println (str "land:check ok · the fabric holds every claim this change put at stake ("
                            (count (:at-stake routed)) " — " (count (:pre-existing routed)) " failing on main already)"
                            " on this tree"))
              0)

          (and (:clear? routed) unread? (empty? unanswered))
          (do (println (str "land:check UNANSWERED · " unseen))
              (println "\nNothing was found against the change. Run it again once jj answers.")
              2)

          :else
          (do (found! {:unjudged (distinct (concat (:judge routed) (:judge-just routed)
                                                   (remove (set owed) unanswered)))
                       :refuted  (map :id (:fixer routed))
                       :owed     (concat (remove (awaiting-verdict tip routed) (map :id (:agent routed)))
                                         (rebutted-assumptions tip routed)
                                         (when (and unseen (not unread?)) ["review"]))})
              (println (str "land:check REFUSED · what this change put at stake is not clear on this tree"
                            (when unseen (str " — " unseen))))
              (doseq [id (distinct (concat owed unanswered))]
                (println (str "  " id (when (contains? (set asked) id)
                                        (if (contains? (set (map :id (:fixer routed))) id)
                                          " — the judge, asked again of this tree, found it failing"
                                          " — the judge, asked again of this tree, did not settle it")))))
              (println "\nHow to clear it:")
              (println (str "  A claim the change moved is unjudged at what it reads now, broken by the\n"
                            "  change, or owed to the design. Run bb nido:review:loop — it judges what moved,\n"
                            "  repairs what the change broke and names what the design still owes — and land\n"
                            "  once it is clear."))
              (when (seq (:judge-just routed))
                (println (str "  An argument at stake is unjudged at what it reads now ("
                              (str/join ", " (:judge-just routed)) "): the claim it argues for waits on\n"
                              "  the judge's verdict, not on an acceptance — bb nido:review:loop judges it.")))
              1)))))

(def ^:private ask-wall-clock-ms
  "How long a landing check waits for all it asks of a judge, at its own tree and at main's: one
   judge's own budget (30m). No landing holds the merge lane or the test slot meanwhile: the gate
   reads the check with `:ask false`."
  (* 30 60 1000))

(defn- judged-by
  "The agent `project`'s judges run as: its configured :reviewer, else the default."
  [project]
  (review-launch/reviewer-for nil (:reviewer (some-> project name project/get-project))))

(defn- judge-ctx
  "What the landing check's judge runs with: the review judge itself, as the project's reviewer, its
   verdicts written to a file of the project's fabric ledger that is this check's own."
  [project ws-id worktree]
  (let [token (subs (str (random-uuid)) 0 8)
        run   (str "land-check-" (System/currentTimeMillis) "-" token)]
    {:project project :ws-id ws-id :worktree worktree :run run :token token :judge envision/judge!
     :dir      (str (fs/path (rf/project-fabric-dir project) "review" run))
     :reviewer (judged-by project)}))

(defn- ask-again!
  "Ask the judge again of the claims `ids`, which a finding alone holds back, at the tip's `reading`;
   what it answered (`impl/judge-again!`). A judge that could not be asked says why and answered
   none of them, so the check refuses."
  [ctx reading ids]
  (println (str "land:check · " (count ids) " claim(s) at stake passed on this tree and only a finding"
                " stands against each — asking the judge again:"))
  (doseq [id ids] (println (str "  " id)))
  (flush)
  (try (impl/judge-again! ctx reading ids)
       (catch Exception e
         (println (str "land:check · the judge could not be asked: " (ex-message e)))
         {:recorded [] :unanswered (vec ids)})))

(defn ^{:malli/schema [:=> [:cat :string :string [:? :boolean]] :int]}
  claims-check
  "Refuse unless the fabric, read on the tree being landed, is clear for this change: the claims
   it put at stake are live (`implementation-verdict`), and — when its workstream's design was
   envisioned on the fabric — that design still clears (`envisioned-verdict`). What a review judged
   is read back from the fabric's ledgers, traced at what it read.

   A finding names a claim and no code, so one another branch's review made stands against the claim
   on every tree. Where that alone holds the change back (`impl/held-by-findings`) — nothing else
   these readings say, and, by `may-ask?`, no other check — the judge is asked again of exactly
   those claims on this tree, then, for what fails here, on main's, and both are read again. What it
   leaves open refuses.

   A tree whose project cannot be told is refused: nothing says whether a review saw it."
  ([files cwd] (claims-check files cwd true))
  ([files cwd may-ask?]
   (if-let [[project worktree] (coords files cwd)]
     (let [worktree  (str worktree)
           [p ws-id] (owner-of cwd)
           ;; `coords` names the project as the registry spells it, a string; the session's
           ;; workstream names it as a keyword
           ws-id     (when (and p (= (name p) (name project))) ws-id)
           design    (when ws-id (landing-design project ws-id))
           envision  #(when (:envisioned design) (envisioned-reading project ws-id worktree design))
           change    (implementation-reading project ws-id worktree design nil nil)
           stage     (envision)
           held      (when-not (or (:error change) (:unseen change))
                       (impl/held-by-findings (:tip change) (:routed change)))
           ask?      (and may-ask? (seq held)
                          (or (nil? stage) (clears-but-for? stage ws-id design held)))
           verdicts  (fn [change stage asked answer]
                       (let [codes [(implementation-verdict change asked answer)
                                    (if stage (envisioned-verdict design stage) 0)]]
                         ;; a refusal outranks a question nobody could answer
                         (if (some #{1} codes) 1 (apply max codes))))]
       (if-not ask?
         (verdicts change stage nil nil)
         (binding [review-launch/*deadline-ms* (+ (System/currentTimeMillis) ask-wall-clock-ms)]
           (let [ctx    (judge-ctx project ws-id worktree)
                 answer (ask-again! ctx (:tip change) held)]
             (verdicts (implementation-reading project ws-id worktree design ctx held) (envision) held answer)))))
     (unplaced cwd "whether a review saw this change, or what it put at stake is clear, cannot be told"))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  check
  "The landing gate: every question, and a refusal from any is a refusal.

   Every check runs even when an earlier one refuses. An agent that has to
   discover its blockers one push at a time will make one trip per blocker.
   Only what a check would ask of a judge is left unasked then (`claims-check`), as it is with
   `:ask false`, which is how the gate reads it: inside the merge lane no judge is waited for, and
   a claim a finding alone holds back is reported unjudged, for the preparation to ask about.

   A question the core did not answer — whose worktree this is among them — refuses too: nothing it
   would have held the change to was read.

   The files checked are `:cwd`'s; the workstream they are held to is `:ws-cwd`'s, which is
   `:cwd` unless a landing names the worktree it lands for while checking the tree it pushes.

   `:report <file>` also writes what each question answered there as data — {:checks [{:check
   :code :unjudged :refuted :owed}] :words <what was printed>}, and once every question passed
   :left, which objections to come cannot turn it into a refusal (`left-by`, read by `excused?`) —
   none when it read no fabric — which is what a landing reads: never the words. It holds each
   question's answer before the next is asked, so a check that dies part-way leaves what it found."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        given (or (some-> (:cwd opts) str) (System/getProperty "user.dir"))
        files (or (lifecycle/worktree-from-cwd given) given)
        ws    (if-let [w (some-> (:ws-cwd opts) str)] (or (lifecycle/worktree-from-cwd w) w) files)
        ask?  (not= "false" (str (:ask opts)))
        others {:standing standing-check :structure structure-check :settled settled-check}]
    (if-let [file (some-> (:report opts) str)]
      (let [read-one (fn [[k f]]
                       (binding [*found* (atom {})]
                         (let [answer (volatile! nil)
                               out    (with-out-str (vreset! answer (asked f files ws)))
                               why    (:unasked @answer)]
                           (print out) (flush)
                           ;; one the core did not answer, or that could not be asked of this
                           ;; tree, reads as every question nobody could answer does: 2, never the
                           ;; 1 that refuses the change itself
                           (cond-> (assoc (dissoc @*found* :untold) :check k :out out
                                          :code (if (or why (:untold @*found*)) 2 @answer))
                             why (assoc :unasked why :out (str out "the core could not be asked — " why "\n"))))))
            noted    (atom [])
            ;; written whole or not at all, so a process ended here leaves the answers before it
            keep!    (fn [rs more]
                       (io/write-edn! file (merge {:checks (mapv #(dissoc % :out :unasked) rs)
                                                  :words  (str/trim (str/join "\n" (map :out (filter #(pos? (:code %)) rs))))}
                                                 more))
                       rs)
            ask      (fn [rs question] (keep! (conj rs (read-one question)) nil))
            rs       (binding [*elsewhere* noted]
                       (let [rs (reduce ask [] others)]
                         ;; last, since it may ask a judge, which is worth nothing where another check refuses
                         (ask rs [:claims #(claims-check %1 %2 (and ask? (every? (comp zero? :code) rs)))])))
            code     (apply max (unasked-refusal rs) (map :code rs))]
        (when (zero? code) (keep! rs {:left (left-by @noted)}))
        code)
      (let [answers (mapv #(asked % files ws) (vals others))
            answers (conj answers (asked #(claims-check %1 %2 (and ask? (every? #{0} answers))) files ws))]
        (apply max (unasked-refusal answers) (filter int? answers))))))

(defn- landing-env
  "The landing mark this process inherited (NIDO_LANDING_JOB), or nil."
  []
  (System/getenv "NIDO_LANDING_JOB"))

(def ^:private pre-runtime-landing-refusal
  (str "land:check REFUSED · a nido that predates its runtime is landing this tree — the host's `nido` "
       "wrapper runs ~/Code/nido's bb nido:land, which after its push rebases ~/Code/nido onto this main "
       "and upgrades the host's services from it, and the cutover's sitting leaves every host checkout of "
       "nido where it is until the retire"))

(defn ^{:malli/schema [:=> [:cat [:map-of :keyword :any]] [:maybe :string]]}
  pre-runtime-landing
  "Why this check, run with options `opts`, must refuse before it reads anything: outside nido's
   runtime, inside a landing (NIDO_LANDING_JOB, which every landing's processes inherit, or a
   `:report` to write, which only a landing or its queue's preparation asks for) that did not mark
   the check as its own (`:runtime-landing`, which this tree's landing passes) — the landing of a nido that predates its runtime, whose step after the push rebases ~/Code/nido onto
   the runtime's main and restarts the host's services from it. nil otherwise."
  [opts]
  (when (and (not (container/runtime?))
             (or (some? (landing-env)) (some? (:report opts)))
             (not= "true" (str (:runtime-landing opts))))
    pre-runtime-landing-refusal))

(defn- report-pre-runtime!
  "Write refusal `why` to the report `opts` asks for, where it asks for one, as a question nobody
   could answer (2): a queue of main's from before the runtime then reads it as an attempt cut off,
   tried again and after five the person's to answer, in these words — never as work the change's
   own agent owes."
  [opts why]
  (when-let [file (some-> (:report opts) str)]
    (io/write-edn! file {:checks [{:check :runtime :code 2}] :words why})))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  cmd
  "bb entry point: exits non-zero on a refusal, so a recipe that runs it before
   the push stops there without anyone having to read the output. A core restarting under it is
   waited out: another landing's upgrade is no refusal of this one. Outside nido's runtime its
   fukan readings run as Jobs under the harness's Enclosure driver (`jobs/harness-outside-runtime!`),
   and a landing of a nido that predates its runtime is refused before anything is read
   (`pre-runtime-landing`): its push would be followed by a rebase of ~/Code/nido."
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (when-let [why (pre-runtime-landing opts)]
      (report-pre-runtime! opts why)
      (println why)
      (println (str "\nHow to clear it:\n  land this tree with `bb nido:land` in its worktree (this tree's "
                    "own verb, which leaves ~/Code/nido and the host's services as they are), never "
                    "`nido land`"))
      (System/exit 1)))
  (jobs/harness-outside-runtime!)
  (let [code (records/awaiting-core-restart #(apply check args))]
    (when-not (zero? code) (System/exit code))))

(defn- origin-slug
  "owner/repo of the origin remote, or nil when origin is not a GitHub remote."
  [cwd]
  (let [{:keys [exit out]} (jj/jj! cwd "git" "remote" "list")]
    (when (zero? exit)
      (some->> (str/split-lines (or out ""))
               (some #(when (str/starts-with? % "origin ") (second (str/split % #"\s+"))))
               (re-find #"github\.com[:/]([^/]+/[^/]+?)(?:\.git)?$")
               second))))

(defn- unrecorded
  "Print why a landing was not recorded, with its way out, and return the exit code."
  [why way-out]
  (println (str "land:record REFUSED · " why))
  (println "\nHow to clear it:")
  (println (str "  " way-out))
  1)

(defn- incomplete
  "Print what a landing recorded in part still misses, with the run that completes it, and return the
   exit code."
  [why way-out]
  (println (str "land:record INCOMPLETE · " why))
  (println "\nHow to complete it:")
  (println (str "  " way-out))
  1)

(defn- design-read
  "The design a landing of `ws-id` is held to and its standing, as {:design :standing}; {:unread why}
   when they could not be read, the core being out of reach."
  [project ws-id]
  (try
    (let [design (landing-design project ws-id)]
      {:design design :standing (when design (standing/of-design project ws-id design))})
    (catch Exception e {:unread (or (ex-message e) (str (class e)))})))

(defn- record-merge-in-core!
  "Tell the core the landing at `tip` merged `ws-id`'s open units, and close it there as `outcome`; keyed by the
   commit, so a re-run is answered rather than repeated. Whether the core closed it; that it did not,
   or could not be told, is said and not thrown."
  [project ws-id tip outcome]
  (try
    (or (boolean (work/core-merged! project ws-id tip outcome))
        (do (println "land:record · the core did not close the workstream") false))
    (catch Exception e
      (println (str "land:record · the core was not told of the merge (" (ex-message e) ")"))
      false)))

(defn- recorded-dir [] (fs/path (core/nido-root) "landings" "recorded"))

(defn- marks-of
  "Every mark kept of a landing on workstream `ws-id`, or on any when it is nil, as `append-merged!`
   wrote it. One that does not read is left out."
  [ws-id]
  (when (fs/exists? (recorded-dir))
    (for [f (fs/list-dir (recorded-dir))
          :when (or (nil? ws-id) (str/starts-with? (fs/file-name f) (str ws-id "__")))
          :let [m (try (edn/read-string (slurp (str f))) (catch Exception _ nil))]
          :when (map? m)]
      m)))

(defn- by-name
  "The command that completes, by name, the recording of the landing at `commit` on `ws-id`."
  [project ws-id commit]
  (str "bb nido:land:record :project " (name project) " :ws " ws-id " :commit " commit))

(defn- append-merged!
  "Attempt to append `landing`, a :merged, to `ws-id`'s ledger: once per commit, however often its
   landing is recorded. The attempt is marked on disk before it is made, so a later run — a queued
   landing whose close failed is recorded again — never tries a failed append a second time.
   The mark keeps what a run naming the landing completes it from (`record-named`): the landing
   itself, the worktree `cwd` it was recorded from, the newest entry the ledger `w` held, `close`,
   the close the landing is due, and whether that is the core's to write, the landing being `queued?`.
   Answers {:appended seq}, {:existing seq-or-true} when the ledger holds it, or nil, with why
   printed. Never throws."
  [project {ws-id :id :as w} {:keys [commit] :as landing} cwd close queued?]
  (try
    (let [mark (fs/path (recorded-dir) (str ws-id "__" commit))
          same? #(= commit (:commit %))]
      (if (fs/exists? mark)
        (if (some same? (cws/every-entry-of project ws-id :merged))
          {:existing true}
          (println (str "land:record · the :merged was tried once and is not on the ledger; it is not tried again"
                        " by itself · " (by-name project ws-id commit))))
        (do (fs/create-dirs (fs/parent mark))
            (io/write-edn! (str mark) {:project (name project) :ws-id ws-id :landing landing :cwd (str cwd)
                                       :after (or (:seq (peek (vec (:entries w)))) 0)
                                       :close close :queued? (boolean queued?)})
            (cws/append-entry-once! project ws-id {:kind :merged} (pr-str landing) same?))))
    (catch Exception e
      (println (str "land:record · the :merged could not be appended (" (ex-message e) "); closing anyway"))
      (println (str "  to append it once the cause is repaired: " (by-name project ws-id commit))))))

(def ^:private cores-own-kinds
  "The entries the core writes of a unit's landing and rebase, which no work follows from."
  #{:landing :rebased :rebase-failed})

(defn- own-close?
  "Whether `closed`, a :closed entry as read, is the close `close` a landing was due: its outcome and
   design, and nobody named as having settled it, which a landing's close never does. One that does
   not read is not."
  [{:keys [outcome design]} closed]
  (and (some? closed) (nil? (:by closed)) (= [outcome design] [(:outcome closed) (:design closed)])))

(defn- late-standing
  "Where the ledger `w` stands to the landing `mark` keeps, `held` being the seq its :merged is at, or
   nil, and `closes` the ledger's :closed entries as read. {:stands :closed?}: `closed?` is whether
   the workstream was closed since the landing, for it or for any other reason; `stands` is
     :complete  the ledger holds the :merged, and a close since the landing or none is this run's to
                ask for, the landing being a queued one's;
     :writable  something is missing, and nothing followed the landing but its own :merged, the
                core's records and, last, its own close (`own-close?`);
     :past      something is missing and more than that followed, so no run may write it."
  [w {:keys [after close queued?]} held closes]
  (let [tail           (filter #(and (> (:seq %) after) (not= held (:seq %))) (:entries w))
        own            (into #{} (comp (filter #(own-close? close %)) (map :seq)) closes)
        [before since] (split-with (comp not own :seq) tail)
        closed?        (boolean (some (comp #{:closed} :kind) tail))]
    {:closed? closed?
     :stands  (cond
                (and held (or closed? queued?))                  :complete
                (and (every? (comp cores-own-kinds :kind) before)
                     (nil? (next since)))                        :writable
                :else                                            :past)}))

(defn- complete-landing!
  "Complete on `ws-id` the recording of the landing `mark` keeps, and answer the exit code: append its
   :merged exactly as kept, unless the ledger holds one for its commit, and write the close that was
   due where the workstream was not closed since. Where it stands is read under the append lock both
   are made under, the core told of the merge within it, so nothing comes between: a :merged is
   appended late only while nothing follows the landing's own close, since readers take the work a
   :merged stands after for the work it landed.
   The append is best-effort, as the first run's is: one that fails does not keep the close from
   being written. The close is written only once the core took the merge, so that a later run still
   finds it owed and tells the core again.
   Zero is answered when the ledger then holds both, a queued landing's close being the queue's to
   write. Otherwise the run says INCOMPLETE where it holds one of them and REFUSED where it holds
   neither, with the run that writes the rest, or that no run can write it any more. A workstream
   that work left open past its close is left open, and the verb that closes it is named."
  [project ws-id {{:keys [commit] :as landing} :landing :keys [close queued?] :as mark}]
  (let [{:keys [stands held merged? closed? wrote? failed unclosed]}
        (cws/appending! project ws-id
                        (fn [{:keys [w append!]}]
                          (let [held     (some #(when (= commit (:commit %)) (:seq %)) (cws/entries-of project ws-id :merged))
                                {:keys [stands closed?]} (late-standing w mark held (cws/entries-of project ws-id :closed))
                                write!   (fn [entry content]
                                           (try (append! entry (pr-str content))
                                                nil
                                                (catch Exception e (or (ex-message e) (str (class e))))))
                                may?     (= :writable stands)
                                failed   (when (and may? (nil? held)) (write! {:kind :merged} landing))
                                due?     (and may? (not closed?) (not queued?))
                                unclosed (when due?
                                           (if (record-merge-in-core! project ws-id commit (:outcome close))
                                             (some->> (write! {:kind :closed} (assoc close :format :closed))
                                                      (str "the close could not be appended: "))
                                             "the core did not take the merge, so the close is not written"))
                                wrote?   (and due? (nil? unclosed))]
                            {:stands stands :held held :failed failed :unclosed unclosed :wrote? wrote?
                             :merged? (boolean (or held (and may? (nil? failed))))
                             :closed? (or closed? wrote?)})))
        short   (subs commit 0 (min 12 (count commit)))
        said    (str "the landing of " short " is " (if held "already on" "recorded on") " the ledger of " ws-id)
        queues? (and queued? (not closed?))
        missed  (if (or merged? closed?) incomplete unrecorded)]
    (cond
      (and merged? (or closed? queued?))
      (do (println (str "land:record ok · " said
                        (cond
                          wrote?  (str ", and it is closed " (name (:outcome close)))
                          queues? "; it stays open, its close being the landing queue's"
                          :else   ", and the workstream was closed since")))
          0)

      (= :writable stands)
      (missed (str (if failed
                     (str "the :merged of the landing of " short " could not be appended to the ledger of " ws-id
                          " (" failed ")")
                     said)
                   (cond
                     unclosed (str "; " unclosed " and the workstream stays open")
                     queues?  "; the workstream stays open, its close being the landing queue's"
                     :else    "; the workstream is closed all the same"))
              (str "repair what it names, then run this again: " (by-name project ws-id commit)))

      :else
      (missed (if merged?
                (str said ", but " ws-id " was never closed since and has moved on, so no run can write its close any"
                     " more; the workstream stays open")
                (str ws-id " has moved on since the landing of " short ", so no run can write its :merged any more: it"
                     " would read as landing what followed too"
                     (cond closed? "" queues? "" :else "; nor can one write its close, and the workstream stays open")))
              (if (or closed? queued?)
                (str "nothing is left to run: the change is on main, the ledger stays without this landing's :merged,"
                     " and the workstream is left as it stands.")
                (str "once the work since is finished too, close it: bb nido:workstream:close :project "
                     (name project) " :ws-id " ws-id " :outcome done"))))))

(defn- record-named
  "Complete the recording of the landing of `commit` on `project`'s workstream `ws-id`, whether that is
   open or closed and whether or not the worktree it landed from still exists; its exit code. Main is
   asked in the project's registered checkout, and what is written is what the landing kept when it was
   recorded (`append-merged!`), never worked out again: with nothing kept, or a ledger that moved on,
   it refuses."
  [project ws-id commit]
  (let [dir     (some-> (get (config/read-projects) project) :directory str)
        fetched (when dir (jj/fetch-origin! dir))
        landed  (when (and dir (zero? (:exit fetched))) (resolve-rev dir (str "(" commit ") & ::main@origin")))
        stays   " Nothing was appended or closed."
        ran     (str "then run this again: " (by-name project ws-id commit))]
    (cond
      (nil? dir)
      (unrecorded (str "the projects registry names no checkout for " project ", so main could not be asked." stays)
                  "name a registered project — bb nido:clutch:list names the clutches that hold one")

      (not (zero? (:exit fetched)))
      (unrecorded (str "origin could not be fetched, so whether main holds " commit " is unknown: "
                       (str/trim (str (or (:err fetched) (:out fetched)))) "." stays)
                  (str "check the origin remote and the network, " ran))

      (nil? landed)
      (unrecorded (str "origin's main does not hold " commit "." stays)
                  "name the commit main took; `jj log -r ::main@origin` lists them")

      :else
      (try
        (if-not (cws/read-ws (keyword project) ws-id)
          (unrecorded (str project " has no workstream " ws-id "." stays) "name the workstream the landing was made for")
          (if-let [mark (some #(when (= landed (get-in % [:landing :commit])) %) (marks-of ws-id))]
            (complete-landing! (keyword project) ws-id mark)
            (unrecorded (str "nido kept no landing of " (subs landed 0 (min 12 (count landed))) " for " ws-id
                             ", so what its :merged would say is not known." stays)
                        "if the workstream is still open, run bb nido:land:record in the worktree that landed it")))
        (catch Exception e
          (unrecorded (str "the recording did not complete: " (or (ex-message e) (str (class e)))
                           ". What it had not said it wrote is still undone.")
                      (str "repair what it names, " ran)))))))

(defn- stood-in
  "The open workstream a recording at `cwd` is for: {:ws [project ws-id]}, :ws nil where there is none,
   or {:unread why} where that could not be read. By hand it is the one whose worktree `cwd` is, whatever
   turn the process runs in; a queued landing's is the one its Job runs for."
  [cwd queued?]
  (if queued?
    (if-let [w (rcwd/project+ws-from-cwd cwd)] {:ws w} {:unread (owner-unread cwd)})
    (try {:ws (rcwd/session-ws cwd)}
         (catch Throwable e {:unread (or (ex-message e) (str (class e)))}))))

(defn- in-no-open-workstream
  "Refuse to record a landing at `cwd`, the worktree of no open workstream, naming the landings nido
   kept from there; the exit code."
  [cwd]
  (unrecorded (str cwd " is in no open workstream's worktree, so there is none to record a landing on;"
                   " nothing was appended or closed")
              (let [kept (sort-by (comp - :after) (filter #(= (str cwd) (:cwd %)) (marks-of nil)))]
                (str "run it from the worktree of the open workstream whose work landed, or name the landing:\n  "
                     (if (seq kept)
                       (str/join "\n  " (map #(by-name (:project %) (:ws-id %) (get-in % [:landing :commit])) kept))
                       "bb nido:land:record :project <project> :ws <workstream> :commit <commit on main>")))))

(defn- record-at
  "Record the landing of `commit`, else the tip of the worktree `cwd`, as `record` says; its exit
   code. The landing goes by the full id of the commit main holds, however `commit` abbreviates it.
   `end!` (fn [design phase-outcome]) stands in for telling the core its open units merged and
   closing the workstream, for a landing of one unit alone, and answers whether it closed it. Called
   after the one best-effort attempt to append the :merged: a failed append is said, never retried,
   and the close goes on over it."
  [cwd commit end!]
  (let [{[project ws-id] :ws unowned :unread} (stood-in cwd (some? end!))]
    (if-not ws-id
      (if unowned
        (unrecorded (str "the workstream that owns " cwd " could not be read: " unowned)
                    "bring the core back — bb nido:core:status says whether it serves — then run this again")
        (in-no-open-workstream cwd))
      (let [fetched (jj/fetch-origin! cwd)
            ;; The worktree's own tip: the nearest change at or below @ that carries content, since
            ;; a push leaves an empty working copy on top of what it pushed.
            tip    (or commit
                       (change/one-commit cwd (change/tip-of "@")))
            landed (when tip (resolve-rev cwd (str tip " & ::main@origin")))
            {design :design st :standing unread :unread} (design-read project ws-id)]
        (cond
          ;; A stale main@origin would read as a tip nobody pushed, and send the way out to a push
          ;; that already happened.
          (not (zero? (:exit fetched)))
          (unrecorded (str "origin could not be fetched, so whether main holds the tip is unknown: "
                           (str/trim (str (or (:err fetched) (:out fetched)))))
                      "check the origin remote and the network, then run this again")

          (nil? tip)
          (unrecorded "the worktree's tip could not be read" "check `jj log` in the worktree, then run this again")

          (nil? landed)
          (unrecorded (str "origin's main does not hold the worktree's tip " (subs tip 0 (min 12 (count tip))))
                      "push it — jj git push -b main — then run this again")

          unread
          (unrecorded (str "the workstream's design could not be read: " unread)
                      "bring the core back — bb nido:core:status says whether it serves — then run this again")

          (and design (not (:cleared? st)))
          (let [b (uncleared-refusal design st)]
            (if (= :premise-unconfirmed (:reason b))
              (do (println (str "land:record REFUSED · premise-unconfirmed — " (:detail b)))
                  (println "\nHow to clear it:")
                  (println (way-out b))
                  1)
              (unrecorded (str "the workstream's newest design at entry " (:seq design) " does not stand")
                          "bb nido:land:check says why; repair that, then run this again")))

          :else
          (let [title  (str/trim (or (:out (jj/jj! cwd "log" "-r" landed "--no-graph" "-T" "description.first_line()")) ""))
                slug   (origin-slug cwd)
                landing {:format :merged
                         :commit landed
                         :url    (if slug (str "https://github.com/" slug "/commit/" landed) landed)
                         :title  title}]
            (try
              (let [w (cws/read-ws project ws-id)]
                (cond
                  ;; closed since it was read as open
                  (and (cws/closure w) (not end!)) (in-no-open-workstream cwd)

                  (cws/closure w)
                  (do (println (str "land:record ok · " ws-id " was already closed; a landing is recorded"
                                    " only before its close, so nothing was written"))
                      0)

                  :else
                  (let [outcome (phase/landing-outcome design (:entries w))
                        ;; A project whose design nido holds takes the landed design's delta into it,
                        ;; for the next change to find (`nido.coordinator.record.fabric`). Before the
                        ;; append, so a fold that fails leaves nothing between it and the close.
                        _ (when-let [delta (when (and (:envisioned design)
                                                      (= :facts (envision/home project (str cwd))))
                                             (not-empty (envision/design-delta project ws-id design)))]
                            (rf/fold-design! project delta)
                            (println (str "land:record · the design nido holds for " project
                                          " now carries this landing's")))
                        close  (cond-> {:outcome outcome}
                                 (= :between-phases outcome) (assoc :design {:seq (:seq design)}))
                        result (append-merged! project w
                                               (cond-> landing design (assoc :design {:seq (:seq design)}))
                                               cwd close (some? end!))]
                    ;; By hand the core hears the merge first: the :between-phases close is what lets
                    ;; the next phase open a unit, and the core must not take that one for this
                    ;; landing's. A queued landing's `end!` tells it both at once (`end-queued!`).
                    (let [closed? (if end!
                                    (end! design outcome)
                                    (do (record-merge-in-core! project ws-id landed outcome)
                                        (cws/close! project ws-id outcome (get-in close [:design :seq]))
                                        true))]
                      (println (str "land:record ok · " ws-id
                                    (if closed? (str " is closed " (name outcome)) " stays open, another unit being open on it")
                                    ", and its landing at "
                                  (subs landed 0 (min 12 (count landed))) " is "
                                  (cond (:appended result) "recorded"
                                        (:existing result) "already on the ledger"
                                        :else              "not recorded"))))
                    0)))
              (catch Exception e
                (unrecorded (str "a write failed: " (ex-message e))
                            (str "repair what it names, then run this again — a re-run completes what this one left undone"
                                 (when (some #(= landed (get-in % [:landing :commit])) (marks-of ws-id))
                                   (str ".\n  From anywhere, the worktree gone or not: " (by-name project ws-id landed)))))))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :int]}
  record
  "Record the landing of `:commit`, else the worktree's tip, once origin's main holds it: append
   a :merged naming that commit and the design that stands, then close the workstream. Returns an exit
   code. `land` names the commit its gate pushed, which is a copy of the worktree's revision rather
   than the revision itself.

   Given `:project`, `:ws` and `:commit` together it completes that landing's recording by name, from
   anywhere and on a workstream already closed (`record-named`). Without them it records on the open
   workstream whose worktree it stands in, and is refused in any other.

   The landing recipe's step after `jj git push -b main`. It records nothing it cannot see landed —
   a tip origin's main does not hold, or a newest design that does not stand — and a re-run
   closes what an earlier run left open: a closed workstream is not closed again, and the append is
   attempted once per commit (`append-merged!`), so one landing is on the ledger at most once
   however often this runs.

   A workstream with no design is recorded, and its :merged cites none — `land:check` lets that
   branch land, so refusing to record it would strand a landing already on main.

   The :merged is appended BEFORE the close and only then: best-effort, so a failed append leaves
   no record and the close still happens, and a re-run that finds the workstream already closed
   writes nothing and is refused. The close is the landing's record for a phase gate, and appending first is
   what keeps a landing's :merged ahead of the gate that opens the next phase."
  [& args]
  ;; an all-digit id, or one like 1e11…, reads as a number and would name another commit
  (let [[_ opts] (task-args/split-args args #{:commit :project :ws})
        given    (str (or (:cwd opts) (System/getProperty "user.dir")))
        {:keys [project ws commit]} (update-vals (select-keys opts [:project :ws :commit]) str)]
    (cond
      (not (or project ws)) (record-at (or (lifecycle/worktree-from-cwd given) given) commit nil)
      (some str/blank? [project ws commit])
      (unrecorded "a landing is named by its project, its workstream and its commit together; nothing was appended or closed"
                  "bb nido:land:record :project <project> :ws <workstream> :commit <commit on main>")
      :else (record-named (str/replace project #"^:" "") ws commit))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  record-cmd
  "bb entry point: exits non-zero when the landing is not recorded. The push stands either way, so the
   recipe goes on to the services, as `land` does, and this step is run again once its cause is repaired."
  [& args]
  (let [code (apply record args)]
    (when-not (zero? code) (System/exit code))))

(defn- short-id [rev] (subs rev 0 (min 12 (count rev))))

(defn- step [& parts] (println (apply str "land · " parts)) (flush))

(defn- jj-out
  "The trimmed output of a jj command in `dir`, or nil when it exits non-zero."
  [dir & args]
  (let [{:keys [exit out]} (apply jj/jj! dir args)]
    (when (zero? exit) (str/trim (str out)))))

(defn- lines [s] (vec (remove str/blank? (str/split-lines (or s "")))))

(defn- conflicted-paths
  "The paths conflicted in any commit of `revset`, and the conflicted commits jj could not list the
   paths of; or nil when none is conflicted. Throws when jj cannot say whether one is: a question nobody
   answered is neither a conflict nor the lack of one."
  [dir revset]
  (let [out (jj-out dir "log" "--no-graph" "-r" (str "(" revset ") & conflicts()")
                   "-T" "commit_id ++ \"\\n\"")]
    (when (nil? out) (throw (ex-info "jj could not read whether the change is conflicted" {})))
    ;; every conflicted commit's: a layer above may conflict in paths the one below does not
    (when-let [cs (seq (lines out))]
      (let [found  (mapv (fn [c] [c (lines (jj-out dir "resolve" "--list" "-r" c))]) cs)
            unread (for [[c paths] found :when (empty? paths)] (subs c 0 (min 12 (count c))))]
        (str/join "\n" (concat (distinct (mapcat second found))
                               (when (seq unread)
                                 [(str "jj could not list the paths conflicted in " (str/join ", " unread))])))))))

(def ^:private ^:dynamic *hold-env*
  "The test slot's hold-env for the hold the landing runs under (`holding-slot`), handed to its
   inner bb nido:test so that run starts under the landing's hold rather than waiting behind it."
  {})

;; ── one attempt's timings and outcome ────────────────────────────────────────

(def ^:private ^:dynamic *ms*
  "While an attempt runs, an atom of how long each part of it took ({part ms}). Nil otherwise."
  nil)

(defn- timed
  "`f`'s answer, its wall clock added under `part` of the attempt's :ms."
  [part f]
  (let [t0 (System/nanoTime)]
    (try (f)
         (finally (when *ms* (swap! *ms* update part (fnil + 0) (quot (- (System/nanoTime) t0) 1000000)))))))

(defn- needs-work
  "A :needs-work outcome by `cause`, in `words`, or the cause's own name where they say nothing."
  [cause & words]
  (let [said (str/trim (apply str words))]
    {:outcome :needs-work :cause cause :words (if (str/blank? said) (name cause) said)}))
(defn- interrupted [cause & words] {:outcome :interrupted :cause cause :words (str/trim (apply str words))})

(defn- attempt
  "Call `f` as one attempt whose whole wall clock is `part` of its :ms, on top of the timings
   `before`; its answer carrying :ms. Whatever `f` throws is an attempt nothing was learnt from."
  [part before f]
  (binding [*ms* (atom (or before {}))]
    (let [r (try (timed part f)
                 (catch Throwable e
                   (interrupted (if (= :unreachable (:core (ex-data e))) :core-unreachable :unreadable)
                                "the landing failed: " (or (ex-message e) (str e)))))]
      (assoc r :ms @*ms*))))

;; ── the Jobs an attempt opens ────────────────────────────────────────────────

(defn- run-job!
  "Run `argv` in `dir` with `env` added as a Job of JobType `type` — opened through the job-client
   under the calling Job, else its clutch's operator — its output echoed as it runs: {:exit}, or
   {:timed-out? true} / {:why words} when its Job did not run to an exit."
  [type dir env argv]
  (let [r ((jobs/command-runner type) (vec argv) {:dir (str dir) :env env :echo? true
                                                  :timeout-ms (* 2 60 60 1000)})]
    (when-let [e (not-empty (:err r))] (binding [*out* *err*] (print e) (flush)))
    (cond (and (:exit r) (neg? (long (:exit r)))) {:why (or (not-empty (str (:err r))) "it did not run to an exit")}
          (:exit r)      {:exit (:exit r)}
          (:timed-out r) {:timed-out? true}
          :else          {:why (:message r)})))

(defn- reporting
  "Call `f` with the path of a file a child may write its report to; `f`'s answer with :report, the
   data read from it, or none when nothing readable was written."
  [f]
  (let [dir  (shared-tmp/create-dir! "nido-land-report-") ; read here, written in the child's container
        file (str (fs/path dir "report.edn"))]
    (try (let [r (f file)
               d (try (when (fs/exists? file) (edn/read-string (slurp file))) (catch Exception _ nil))]
           (cond-> r d (assoc :report d)))
         ;; a directory left behind never costs the answer
         (finally (try (fs/delete-tree dir) (catch Exception _ nil))))))

(defn- run-tests
  "bb nido:test in `dir`, as a :test-suite Job, over `selection` — :all, :skip-fukan for all but the
   tests that start a real fukan, a vector of test namespaces, or {:tests [symbol …]} for those
   alone — acting for this process's clutch (`dir`
   need not lie under its home, so its cwd names none), under the landing's hold of the
   test slot: `run-job!`'s answer with the run's own :report."
  [dir selection]
  (reporting
   (fn [file]
     (run-job! :test-suite dir (merge (clutch/child-env) *hold-env*)
               (cond-> ["bb" "nido:test" ":report" file]
                 (= :skip-fukan selection) (into [":suite" ":own" ":skip-fukan" "true"])
                 (vector? selection) (into [":namespaces" (pr-str selection)])
                 (map? selection)    (into [":tests" (pr-str (:tests selection))]))))))

(defn- run-check
  "bb nido:land:check over `dir`'s files, held to `ws-cwd`'s workstream: `run-job!`'s answer with
   what each question answered as :report. It runs the code `dir` holds, as `run-tests` does, and
   acts for this process's clutch. Unless `ask?`, it asks no judge anything. :runtime-landing marks
   it as this landing's own: a landing of a nido that predates its runtime checks a tree the same
   way, and is refused there (`pre-runtime-landing`)."
  [dir ws-cwd ask?]
  (reporting
   (fn [file]
     (run-job! :fukan-check dir (clutch/child-env)
               (cond-> ["bb" "nido:land:check" ":cwd" (str dir) ":ws-cwd" (str ws-cwd) ":report" file
                        ":runtime-landing" "true"]
                 (not ask?) (into [":ask" "false"]))))))

;; ── reading what a child answered ────────────────────────────────────────────

(defn- left-in
  "What a passed check's `report` says it left (`left-by`), or nil when it says nothing that can be
   read — so every objection then has the check run again."
  [report]
  (let [{:keys [elsewhere known recorded] :as left} (when (map? (:left report)) (:left report))]
    (when (and (set? elsewhere) (every? #(or (nil? %) (set? %)) [known recorded])) left)))

(defn- check-answer
  "What a run of the landing check (`run-check`) says of the copy: {:clear true}, with :left what its
   report says no objection to come can turn (`left-in`); {:unjudged true
   :words} when all that keeps it is claims nobody has judged on this tree; a :needs-work outcome
   when a question refused it, even where the run then timed out or its exit went unobserved; or an
   :interrupted one when none did and one could not be answered.
   With :unjudged? whenever it found such claims, whatever else keeps the copy, :cut-off? when
   the run timed out or its exit went unobserved, and :refusal, the report's words, whenever a
   question of it refused, claims nobody has judged included, however the run then ended."
  [{:keys [exit timed-out? why report]}]
  (let [{:keys [checks words]} report
        objecting? #(or (seq (:refuted %)) (seq (:owed %)))
        ;; a question that could not be answered exits 2; what it did find still stands
        refused?   #(or (= 1 (:code %)) (objecting? %))
        unjudged?  #(and (seq (:unjudged %)) (not (objecting? %)))
        refused    (filter refused? checks)
        solid      (remove unjudged? refused)
        unanswered (remove #(or (= 0 (:code %)) (refused? %)) checks)]
    (cond-> (cond
              ;; a refusal the report already holds stands, however the run then ended
              (seq solid)      (needs-work (if (every? #(and (seq (:refuted %)) (empty? (:owed %))) solid)
                                             :claim-refuted :check-refused)
                                           words)
              timed-out?       (interrupted :timed-out "the landing check ran out of its budget")
              (or (nil? exit) (empty? checks))
              (interrupted :unreadable "the landing check gave no answer" (when why (str ": " why)))
              (seq unanswered) (interrupted :unreadable words)
              (seq refused)    {:unjudged true :words words}
              ;; its report holds the questions it got to, and none after
              (not (zero? exit)) (interrupted :unreadable "the landing check ended before every question was answered")
              :else            (cond-> {:clear true} (left-in report) (assoc :left (left-in report))))
      (some (comp seq :unjudged) checks) (assoc :unjudged? true)
      (seq refused)                      (assoc :refusal (str words))
      (or timed-out? (nil? exit))        (assoc :cut-off? true))))

(defn- as-outcome
  "A check's `answer` as the outcome it ends the attempt with, short of what only its reader needs."
  [answer]
  (dissoc answer :review :left :unjudged? :cut-off? :refusal))

(defn- test-name
  "The symbol that names one failing test of a report to a rerun — the whole namespace where the
   run never said which test."
  [{:keys [ns test]}]
  (if test (symbol (str ns) (str test)) (symbol (str ns))))

(defn- tests-answer
  "What a test run (`run-tests`) says: {:passed true}; how it ends the attempt where it gave no
   report to read (:interrupted); else what its report found, each part present only where found —
   :failing [{:ns :test}], the tests it named failing; :red, the :needs-work :tests-red of a child
   that ran to a non-zero exit naming no test (or of a run that failed with no child doing so);
   :unfinished, the :interrupted of children that did not run to an exit, or of the whole run where
   it timed out or did not exit. What a run cut off had already reported failing is kept, so those
   tests are run again like any others."
  [{:keys [exit timed-out? why report]}]
  (let [{:keys [children failing]} report
        unfinished? #(or (nil? (:exit %)) (neg? (long (:exit %))))
        unfinished  (filter unfinished? children)
        unnamed     (filter #(and (:unnamed-failure %) (not (unfinished? %))) children)
        cut-off     (cond timed-out?  (interrupted :timed-out "the test run ran out of its budget")
                          (nil? exit) (interrupted :died "the test run did not finish" (when why (str ": " why))))
        red         (fn [cs] (needs-work :tests-red "the test run failed without naming a test: "
                                         (str/join ", " (map :child cs))))]
    (cond
      cut-off
      (cond-> {:unfinished cut-off}
        (seq failing) (assoc :failing (vec failing))
        (seq unnamed) (assoc :red (red unnamed)))
      (zero? (long exit)) {:passed true}
      (empty? children)   (interrupted :unreadable "the test run ended with exit " exit
                                       " and no report of what it ran")
      :else
      (cond-> {}
        (seq failing)    (assoc :failing (vec failing))
        (seq unnamed)    (assoc :red (red unnamed))
        (seq unfinished) (assoc :unfinished (interrupted :died "the test run did not finish: "
                                                         (str/join ", " (map :child unfinished))
                                                         " ended without an answer"))
        (and (empty? failing) (empty? unnamed) (empty? unfinished))
        (assoc :red (red (filter #(not= 0 (:exit %)) children)))))))

(defn- named-list [failing] (str/join ", " (map (comp str test-name) failing)))

(defn- tests-pass
  "Run `selection` on the copy at `dir` and, when it names failing tests, exactly those once more:
   {:flaky [{:ns :test}]}, what passed only the second time, or how it ends the attempt. Reads what
   to rerun off the failed run's own report, so it serves any selection. A refusal found by either
   run ends the attempt :needs-work whatever else went unanswered, a rerun that threw included; a child that did not finish,
   with nothing refused, ends it :interrupted."
  [dir selection]
  (let [first-run (timed :suite #(tests-answer (run-tests dir selection)))]
    (cond
      (:passed first-run) {:flaky []}
      (:failing first-run)
      (let [failing (:failing first-run)
            names   (vec (distinct (map test-name failing)))
            _       (step "running the " (count names) " failed test(s) once more: " (named-list failing))
            again   (try (timed :rerun #(tests-answer (run-tests dir {:tests names})))
                         ;; what the first run found red stands, however the rerun went
                         (catch Throwable e (if (:red first-run) {} (throw e))))]
        (cond
          (:failing again)       (needs-work :tests-red "failed twice on this tree: " (named-list (:failing again)))
          (:red first-run)       (:red first-run)
          (:red again)           (:red again)
          (:unfinished first-run) (:unfinished first-run)
          (:unfinished again)    (:unfinished again)
          (:passed again)        {:flaky (mapv (fn [{:keys [ns test]}] {:ns (str ns) :test (str (or test "(whole namespace)"))})
                                               (distinct failing))}
          :else                  again))
      :else (or (:red first-run) (:unfinished first-run) first-run))))

;; ── the copy a landing is judged on ──────────────────────────────────────────

(defn- summary-paths
  "The paths one `jj diff --summary` line names: both sides of a rename or a copy."
  [line]
  (let [path (str/trim (subs line (min 2 (count line))))
        tidy #(-> % (str/replace #"/{2,}" "/") (str/replace #"^/" ""))]
    (if-let [[_ pre from to post] (re-matches #"(.*)\{(.*) => (.*)\}(.*)" path)]
      [(tidy (str pre from post)) (tidy (str pre to post))]
      [path])))

(defn- arc-paths
  "Every path the arc origin's main..`tip` changes, read in `dir` — a rename's source as well as
   its target — or nil when jj cannot say."
  [dir tip]
  (some->> (jj-out dir "diff" "--summary" "--from" "main@origin" "--to" tip)
           lines (mapcat summary-paths) distinct vec))

(def ^:private fukan-paths
  "What the tests that start a real fukan exercise: the review verbs, the design checks they read
   fukan through, the fabric ledger, what starts the fukan and hands it its files as a Job of its own,
   those tests themselves, and the files that name the
   dependencies. A change to anything else lands without them, and the nightly suite runs them."
  #"^(src/nido/(review|design)/|src/nido/coordinator/(record/(fabric|standing)|reading/|agent\.clj$)|src/nido/platform/(enclosure|launch|shared_tmp)(/|\.clj$)|test/nido/review/|canvas/vocab/|(deps|bb)\.edn$)")

(defn- needs-fukan?
  "Whether an arc changing `paths` is tested with a real fukan: it changes one of `fukan-paths`, or
   its paths could not be listed (nil)."
  [paths]
  (or (nil? paths) (boolean (some #(re-find fukan-paths %) paths))))

(defn- classify
  "The footprint of the arc at `tip` in `dir` (`footprint/footprint`), with whether it touches what
   the tests that start a real fukan exercise (:fukan?, `needs-fukan?`); not Surface-only when its
   paths cannot be listed."
  [dir tip]
  (let [paths (arc-paths dir tip)]
    (assoc (if paths
             (footprint/footprint (str dir) paths)
             {:surface-only? false :why "jj could not list the paths the arc changes"})
           :fukan? (needs-fukan? paths))))

(defn- landing-workspace!
  "A jj workspace of `cwd`'s repository at origin's main, in a directory of its own: {:name :dir},
   or nil when jj would not make one."
  [cwd]
  (let [dir  (str (fs/path (shared-tmp/create-dir! "nido-land-") "tree"))
        name (str "nido-land-" (subs (str (random-uuid)) 0 8))
        {:keys [exit]} (jj/jj! cwd "workspace" "add" "--name" name "-r" "main@origin" dir)]
    (when (zero? exit) {:name name :dir dir})))

(defn- forget-workspace!
  "Forget the landing's workspace — jj drops its empty working-copy commit — and delete its
   directory. Best-effort: a landing's outcome is already decided when this runs."
  [cwd {:keys [name dir]}]
  (try (jj/jj! cwd "workspace" "forget" name) (catch Throwable _ nil))
  (try (fs/delete-tree (fs/parent dir)) (catch Throwable _ nil)))

(defn- duplicate!
  "Copy the arc `onto`..`rev` onto the commit `onto`, running jj in `dir`; the change ids of the
   copies — none when `onto` already holds `rev`, so the arc is empty — or nil when jj refused or
   the copies it names are not one for each commit of the arc. `onto` is a commit, never the
   main@origin bookmark, so the copies rest on the main the caller names even when another landing
   moves the bookmark meanwhile."
  [dir onto rev]
  (let [arc (some-> (jj-out dir "log" "--no-graph" "-r" (str onto ".." rev) "-T" "change_id ++ \"\\n\"")
                    lines count)
        {:keys [exit out err]} (if (= 0 arc)
                                 {:exit 0 :out "" :err ""}
                                 (when arc (jj/jj! dir "duplicate" (str onto ".." rev) "-d" onto)))
        copies (when (= 0 exit)
                 (vec (keep #(second (re-find #"^Duplicated \S+ as (\S+) " %))
                            (str/split-lines (str out "\n" err)))))]
    (when (and copies (= arc (count copies))) copies)))

(defn- rejoin!
  "Rebase `cwd`'s arc onto origin's main, dropping each commit main's content empties. Returns the
   paths left conflicted in any commit it rewrote, one standing above the working copy or on a
   commit of the arc included, or that they could not be read; what kept the rebase from running; or nil."
  [cwd]
  (let [;; by change, before it: a commit that stood on one the rebase drops stands on main after it
        moved (jj-out cwd "log" "--no-graph" "-r" "roots(main@origin..@)::" "-T" "change_id ++ \"\\n\"")
        _     (when (nil? moved) (throw (ex-info "jj could not read what stands on the worktree's change" {})))
        {:keys [exit err]} (jj/jj! cwd "rebase" "-b" "@" "-d" "main@origin" "--skip-emptied")]
    (if (zero? exit)
      (try (conflicted-paths cwd (str/join " | " (cons "main@origin..@" (map #(str "change_id(" % ")") (lines moved)))))
           (catch clojure.lang.ExceptionInfo e (str "it was rebased, and whether that left conflicts is not known: " (ex-message e))))
      (str "jj refused the rebase, so the worktree is where it was: " (str/trim (str err))))))

(defn- rejoin-worktree!
  "Bring `cwd` onto the landed main, saying so when it is left conflicted or could not be brought
   there. Never throws: main holds what it holds. Run again over a worktree already there, it moves
   nothing."
  [cwd]
  (step "bringing the worktree onto origin's main")
  (try
    (when-let [paths (rejoin! cwd)]
      (println (str "land · the worktree is not cleanly on main: " paths)))
    (catch Throwable e (println (str "land · the worktree was not brought onto main: " (ex-message e))))))

(defn- unsignable
  "In nido's runtime, how an attempt ends while the clutch's signer signs nothing, in the words of its
   signing program (`nido-sign --check`), or nil where it signs; nil on a host, where the person's own configuration
   says how a commit is signed."
  []
  (when (vcs-guard/active?)
    (let [r (launch/call! [vcs-guard/sign-program "--check"] {:timeout-ms 30000})]
      (when-not (= 0 (:exit r))
        (interrupted :unreadable "nothing can be signed, and nothing lands unsigned: "
                     (or (not-empty (str/trim (str (:out r)))) (:message r) (str/trim (str (:err r)))))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe [:vector :string]]]}
  unsigned-of
  "The commits among `text` — one line each, `<commit> <the status jj gives its signature, or none>
   <title>` — whose signature is not good, as `<commit> \"<title>\" (<status>)`; nil where `text` is.
   Pure."
  [text]
  (when text
    (vec (for [l (lines text)
               :let [[_ id status title] (re-matches #"(\S+) (\S+) ?(.*)" (str/trim l))]
               :when (not= "good" status)]
           (str id " " (pr-str (str title)) " (" (if (= "none" status) "unsigned" (str "signature " status)) ")")))))

(defn- unsigned-in
  "The commits of `revset` in `dir` that carry no good signature (`unsigned-of`); nil where jj could
   not say."
  [dir revset]
  (unsigned-of (jj-out dir "log" "--no-graph" "-r" revset "-T"
                       (str "commit_id.short() ++ \" \" ++ if(signature, signature.status(), \"none\")"
                            " ++ \" \" ++ description.first_line() ++ \"\\n\""))))

(defn- sign-refusal
  "In nido's runtime, sign every copy of `revset` in `dir` that carries no good signature — one of
   another author's among them — and answer why the arc may not be pushed where one still carries none,
   as how the attempt ends; nil where all do, and on a host."
  [dir revset]
  (when (vcs-guard/active?)
    (when-let [bad (let [u (unsigned-in dir revset)] (when-not (= [] u) (or u [])))]
      (let [{:keys [exit err]} (when (seq bad) (jj/jj! dir "sign" "-r" revset))
            left (unsigned-in dir revset)]
        (when-not (= [] left)
          (interrupted :unreadable
                       (if left
                         (str "unsigned, and nothing unsigned is pushed: " (str/join "; " left)
                              (when-not (= 0 exit) (str " — " (str/trim (str err)))))
                         "jj could not say whether the change's commits are signed, and nothing unsigned is pushed")
                       " — check the clutch's signer (" vcs-guard/sign-program " --check)"))))))

(defn- settle-copies
  "The copies `copies` as one tree in `dir` to check, test and push: {:tip <commit>}, with each copy
   main's content empties dropped and each signed (`sign-refusal`), or how that ends the attempt.
   Leaves them for its caller to abandon."
  [dir copies]
  (let [;; present(): a copy abandoned as empty no longer resolves.
        set*      (str/join "|" (map #(str "present(" % ")") copies))
        copy-ids  (fn [revset] (some-> (jj-out dir "log" "--no-graph" "-r" revset "-T" "change_id ++ \"\\n\"") lines))
        kept      (copy-ids (str "(" set* ") ~ empty()"))
        ;; A merge copy with nothing beyond its parents' merge is empty by construction, not
        ;; emptied by main: it stays, or its parents would be left as two heads.
        emptied   (copy-ids (str "(" set* ") & (" change/hollow ")"))
        ;; Over every copy: a merge whose parents conflict is empty and still carries the conflict.
        conflicts (when (seq kept) (conflicted-paths dir set*))
        unreadable (interrupted :unreadable "jj could not read the copies of the change")]
    (cond
      (or (nil? kept) (nil? emptied)) unreadable
      (empty? kept) (needs-work :nothing-to-land "origin's main already holds everything the change makes, so there is nothing to land")
      conflicts     (needs-work :conflict "the change conflicts with origin's main: " conflicts)
      (and (seq emptied) (not (zero? (:exit (jj/jj! dir "abandon" (str/join "|" emptied)))))) unreadable
      :else
      ;; signed before the tip is read: signing rewrites the copies
      (let [unsigned (sign-refusal dir set*)
            tips (copy-ids (str "heads(" set* ")"))
            tip  (change/one-commit dir (str "heads(" set* ")"))
            l    (when (and tip (zero? (:exit (jj/jj! dir "new" tip))))
                   (jj-out dir "log" "--no-graph" "-r" "@-" "-T" "commit_id"))]
        (cond
          unsigned unsigned
          (and (seq tips) (not= 1 (count tips)))
          (needs-work :gate-failed "the change has " (count tips) " heads, not one, so it cannot land as one")
          (or (nil? l) (not= l tip))
          (interrupted :unreadable "the landing's tree could not be built from the copies")
          :else {:tip l})))))

(defn- on-a-copy
  "Copy the arc at `target` onto origin's main in a jj workspace of its own and answer `f`'s answer
   ({:dir :tip :onto}), or how the copying ends the attempt. The workspace is forgotten, and the
   copies abandoned unless `f` landed them."
  [cwd target f]
  (if-let [ws (timed :copy #(landing-workspace! cwd))]
    (try
      (step "copying " (short-id target) " onto origin's main")
      (let [dir    (:dir ws)
            onto   (resolve-rev dir "main@origin")
            copies (when onto (timed :copy #(duplicate! dir onto target)))]
        (cond
          (nil? copies)
          (interrupted :unreadable "the change could not be copied onto origin's main")
          (empty? copies)
          (needs-work :nothing-to-land "origin's main already holds the change, so there is nothing to land")
          :else
          (let [kept? (volatile! false)]
            (try
              (let [{:keys [tip] :as settled} (timed :copy #(settle-copies dir copies))
                    r (if tip (f {:dir dir :tip tip :onto onto}) settled)]
                (vreset! kept? (= :landed (:outcome r)))
                r)
              (finally
                (when-not @kept?
                  (jj/jj! dir "abandon" (str/join "|" (map #(str "present(" % ")") copies)))))))))
      (finally (forget-workspace! cwd ws)))
    (interrupted :unreadable "a workspace for the landing could not be made")))

;; ── what may have changed since the check was read ───────────────────────────

(defn- ledger-check
  "The part of the landing check its workstream's ledger alone answers — whether the design stands
   and nothing on it is left unsettled — read in this process for `cwd`'s workstream: nil, or how it ends the
   attempt."
  [cwd]
  (let [ws   (or (lifecycle/worktree-from-cwd cwd) cwd)
        code (volatile! 0)
        out  (with-out-str (vreset! code (max (standing-check ws ws) (settled-check ws ws))))]
    (case (int @code)
      0 nil
      1 (needs-work :check-refused out)
      (interrupted :unreadable out))))

(defn- objections
  "The fabric `records` that object to a claim — a finding against it, or a judgement that it does
   not hold — as {record id → what it is about}. A judgement that a finding does not hold dismisses
   it: it can clear a claim and never stand against one, so it is none of these."
  [records]
  (let [finding? (into #{} (comp (filter :aim) (map :id)) records)]
    (into {} (comp (remove #(or (= :holds (:verdict %)) (finding? (:subject %))))
                   (map (juxt :id #(or (:aim %) (:subject %)))))
          records)))

(defn- review-seen
  "What reviews have said by now that could turn the landing check of the tree at `dir`, landed for
   `cwd`, into a refusal: the newest `:outcome` of a review of its change, printed, which a review
   writes as it ends, and the `:objections` in the project's fabric ledger and the workstream's,
   which it writes as it goes. It is kept as EDN between a landing's two steps. What cannot be read
   is a value equal to no other, so whoever compares two of them (`spoken-since?`) checks again."
  [dir cwd]
  (try
    (let [ws (or (lifecycle/worktree-from-cwd cwd) cwd)]
      (if-let [[project worktree] (coords dir ws)]
        (let [[p ws-id] (owner-of ws)]
          {:outcome    (pr-str (impl/outcome-of project (str worktree) (impl/change (str worktree))))
           :objections (objections (concat (rf/read-project-records project)
                                           (when ws-id (rf/read-records p ws-id))))})
        "no-fabric"))
    (catch Exception _ (str (random-uuid)))))

(defn- spoken-since?
  "Whether reviews have said anything between the readings `before` and `now` (`review-seen`) that
   could turn a check passed at `before` into a refusal: a review of the change ended, a reading
   could not be made, or a new objection — unless what that check `left` excuses it (`excused?`),
   or its own judge made it, which it had read when it passed."
  [before now left]
  (cond
    (= before now)                                           false
    (not (and (map? before) (map? now)))                     true
    (not= (dissoc before :objections) (dissoc now :objections)) true
    :else (boolean (some (fn [[id about]] (and (not (contains? (:objections before) id))
                                               (not (contains? (:recorded left) id))
                                               (not (excused? left about))))
                         (:objections now)))))

(defn- read-check
  "The landing check read over the copy `{:dir :tip}`: `check-answer`'s answer, with :review, what
   reviews had said when it started. `ask?` lets the check ask a judge again about claims a finding
   alone holds back: a preparation's does, and the gate's, inside the merge lane, never."
  [cwd {:keys [dir tip]} part ask?]
  (let [;; read before the check runs, so what a review says while it does is newer
        review (review-seen dir cwd)]
    (step "running bb nido:land:check at " (short-id tip))
    (assoc (timed part #(check-answer (run-check dir cwd ask?))) :review review)))

(defn- rejudge-copy!
  "Have the claims main's move left unjudged on the copy at `dir` judged once (`impl/rejudge!`), as
   the project's reviewer."
  [dir cwd]
  (let [ws              (or (lifecycle/worktree-from-cwd cwd) cwd)
        [p ws-id]       (rcwd/project+ws-from-cwd ws)
        [project]       (coords dir ws)
        project         (or project p)]
    (impl/rejudge! {:project project :ws-id ws-id :worktree (str dir)
                    :design (when ws-id (landing-design p ws-id))
                    :reviewer (judged-by project)
                    :dir (str (fs/path (core/nido-root) "landings" "judged" (str (random-uuid))))
                    :budget "30m"})))

(defn- another-clutch
  "nil when this process acts for the mothership or the legacy home, else why nido does not land
   from here."
  []
  (let [[tag c] (clutch/current)]
    (case tag
      :legacy  (when (container/runtime?)
                 (str "this clutch's home " c " is registered in no clutches.edn of nido's runtime, so it is not the mothership"))
      :refused (:why c)

      (when-not (:mothership? c)
        (str "nido lands only from the mothership, and this is clutch " (:name c))))))

(defn- not-the-mothership
  "nil when this process acts for the mothership or the legacy home, else the outcome of a landing
   tried from here."
  []
  (when-let [why (another-clutch)]
    (needs-work :gate-failed why " — land from a session of the mothership's nido project")))

(defn- fetch!
  "nil once origin is fetched, else how that ends the attempt."
  [cwd]
  (step "fetching origin")
  (let [{:keys [exit err]} (timed :fetch #(jj/fetch-origin! cwd))]
    (when-not (zero? exit)
      (interrupted :unreadable "origin could not be fetched: " (str/trim (str err))))))

(defn- on-main?
  "Whether origin's main, as last fetched, holds `commit`. Throws when jj cannot say."
  [cwd commit]
  (let [{:keys [exit out err]} (jj/jj! cwd "log" "-r" (str "present(" commit ") & ::main@origin")
                                       "-T" "commit_id" "--no-graph")]
    ;; a question jj could not answer is no "no": a landed push would be made again
    (when-not (zero? (long exit)) (throw (ex-info (str "jj could not say what main holds: " err) {})))
    (not (str/blank? out))))

(defn- names-no-one-commit?
  "Whether jj answers that `rev` names no commit, or several. False when jj could not answer."
  [cwd rev]
  (let [{:keys [exit out err]} (jj/jj! cwd "log" "--no-graph" "-r" rev "-T" "commit_id ++ \"\\n\"")]
    (if (zero? (long exit))
      (not= 1 (count (lines out)))
      (str/includes? (str err) "doesn't exist"))))

(defn- aside
  "Call `f` while the allocation this process runs in stands aside (`admission/stand-aside`): what a
   preparation does is wait for the Jobs it opens, and several run beside a landing, so none may keep
   room another's Job needs."
  [f]
  (admission/stand-aside (fn [_] (f))))

(defn ^{:malli/schema [:=> [:cat :string [:? :string]] :map]}
  prepare!
  "Make a change ready to land, outside the merge lane: the arc up to `rev`, else up to the
   worktree's tip read once, copied onto a freshly fetched main in a jj workspace of its own and
   checked there (`bb nido:land:check`), the check asking its judge again about claims a finding
   alone holds back. Claims main's move left unjudged are judged once
   (`impl/rejudge!`), whatever else the check found, and the check read again; with none unjudged
   no agent is started here. A refusal the first check reported ends the attempt :needs-work however the
   judging and the second check go. Answers
   {:ready true :onto <main> :tip <the arc's tip> :review :left :ms}, plus :named? when `rev` named it, or
   the LandingOutcome that ended it. It takes no test slot, stands aside at the machine's gate while
   its Jobs run (`aside`), pushes nothing and leaves every commit where it was."
  ([cwd] (prepare! cwd nil))
  ([cwd rev]
   (attempt
    :prepare nil
    (fn []
     (aside
      (fn []
        (or
         (not-the-mothership)
         (unsignable)
         ;; The target is read before anything is waited for, so nothing written after reaches the arc.
         (let [target (change/one-commit cwd (or rev (change/tip-of "@")))
               about  (delay (jj-out cwd "log" "-r" target "--no-graph" "-T" "description"))]
           (or
            (fetch! cwd)
            (cond
              (nil? target)
              (cond
                (nil? rev)                     (interrupted :unreadable "the worktree's tip could not be read")
                (names-no-one-commit? cwd rev) (needs-work :gate-failed "the revision to land names no one commit: " rev)
                :else                          (interrupted :unreadable "jj could not read the revision to land: " rev))

              (on-main? cwd target)
              (needs-work :nothing-to-land "origin's main already holds the change, so there is nothing to land")

              (nil? @about)
              (interrupted :unreadable "jj could not read the change's description")

              (str/blank? @about)
              (needs-work :gate-failed "the change has no description, so it would land unnamed: "
                          "jj describe -r <change> -m '<what it does>'")

              :else
              (on-a-copy
               cwd target
               (fn [{:keys [dir onto] :as copy}]
                 (let [ready  (fn [{:keys [review left]}]
                                (cond-> {:ready true :onto onto :tip target :review review}
                                  left (assoc :left left)
                                  rev  (assoc :named? true)))
                       answer (read-check cwd copy :checks true)]
                   (cond
                     (:clear answer)           (ready answer)
                     (not (:unjudged? answer)) (as-outcome answer)

                     ;; Refused already: the judging only spares the next attempt the wait, and
                     ;; nothing that becomes of it takes the refusal back.
                     (= :needs-work (:outcome answer))
                     (let [_     (step "having the claims this main left unjudged judged once")
                           again (try (timed :judging #(rejudge-copy! dir cwd))
                                      (read-check cwd copy :checks true)
                                      (catch Throwable e
                                        (step "the claims left unjudged could not be judged: " (or (ex-message e) (str e)))
                                        nil))]
                       (as-outcome (if (= :needs-work (:outcome again)) again answer)))

                     :else
                     (let [_      (step "having the claims this main left unjudged judged once")
                           judged (timed :judging #(rejudge-copy! dir cwd))
                           again  (read-check cwd copy :checks true)]
                       (cond
                         (:clear again)          (ready again)
                         ;; a claim the judge refuted that holds the change is this answer's; one it
                         ;; leaves out fails on main already, and refuses nothing
                         (not (:unjudged again)) (as-outcome again)
                         (not (:ran? judged))    (interrupted :unreadable "the judge could not be asked: "
                                                              (or (:error judged) (:words again)))
                         (seq (:unanswered judged))
                         (interrupted :unreadable "the judge gave no verdict on "
                                      (str/join ", " (:unanswered judged)) "\n" (:words again))
                         ;; a verdict given here can bring out a claim due behind it, which no judge
                         ;; was asked about yet: the next attempt asks, and nothing refused the change
                         :else                   (interrupted :unreadable "the judge answered all it was asked, and claims"
                                                              " are unjudged still\n" (:words again))))))))))))))))))

(defn- holding-slot
  "Call `f` holding the machine's test slot for a landing from `cwd`, saying `land · queued for the
   test slot …`, and behind whom, while it waits, with the hold handed to the landing's inner test
   run (`*hold-env*`). While it waits its allocation stands aside
   (`admission/stand-aside`), so the holder's suite never waits for room this landing keeps. The slot
   is released when `f` returns or throws.

   The hold is always this process's own. Started under another process's hold (`bb nido:test --
   bb nido:land`), a landing cannot vouch for the slot: that hold may end before the push is
   answered, or cover a second landing beside this one. Waiting for a hold of its own would be
   waiting for the process that waits for it. So `f` is not called and the attempt ends here."
  [cwd f]
  (admission/stand-aside
   (fn [resume!]
     (let [asked (System/nanoTime)]
       (test-slot/with-slot
         {:workstream (not-empty (System/getenv "NIDO_CORE_WS")) :worktree (str cwd) :command "bb nido:land"}
         {:may-run? launch/may-run?
          :on-wait (fn [{:keys [ahead place waited-ms]}]
                     (step "queued for the test slot"
                           (when ahead
                             (str " behind " (:command ahead) " in " (:worktree ahead)
                                  (when-let [w (:workstream ahead)] (str " (" w ")"))
                                  " since " (java.time.Instant/ofEpochMilli (:since ahead))))
                           " · place " place " · waited " (quot waited-ms 1000) "s"))}
         (fn [hold]
           ;; never told by the hold's pid: two containers' processes can carry the same one
           (if-not (test-slot/own? hold)
             (interrupted :not-started "this landing was started under another run's hold of the test slot ("
                          (:command hold) " in " (:worktree hold) ", pid " (:pid hold)
                          "), and a landing lands only under a hold of its own: start it outside that run")
             (do
               (resume!)
               (when *ms* (swap! *ms* assoc :slot (quot (- (System/nanoTime) asked) 1000000)))
               (step "holding the test slot")
               (binding [*hold-env* (test-slot/hold-env hold)]
                 (f))))))))))

(defn- point-main!
  "Point the local main bookmark at `commit` in `dir`, ready to be pushed: {:was} the commit it
   pointed at before, nil where it named none, or how its refusal ends the attempt."
  [dir commit]
  (let [was (jj-out dir "--ignore-working-copy" "log" "-r" "main" "--no-graph" "-T" "commit_id")
        {:keys [exit err]} (jj/jj! dir "--ignore-working-copy" "bookmark" "set" "main" "-r" commit "--allow-backwards")]
    (if (zero? (long exit))
      {:was (not-empty was)}
      (interrupted :unreadable "main could not be pointed at " (short-id commit) ": " err))))

(defn- unpoint-main!
  "Put the local main bookmark in `dir` back where `point-main!` found it (`was`): a push the core
   did not admit leaves no main that origin was never sent."
  [dir was]
  (try (if was
         (jj/jj! dir "--ignore-working-copy" "bookmark" "set" "main" "-r" was "--allow-backwards")
         (jj/jj! dir "--ignore-working-copy" "bookmark" "set" "main" "-r" "main@origin" "--allow-backwards"))
       (catch Throwable _ nil)))

(defn- send-push!
  "Send the push of the local main bookmark from `dir` to origin, and nothing else: what
   `lifecycle/classify-push` makes of the answer."
  [dir]
  (lifecycle/classify-push (jj/jj! dir "--ignore-working-copy" "git" "push" "-b" "main")))

(defn- push!
  "Push main, already pointed at the admitted `commit` (`point-main!`), from `dir`: {:landed? true},
   or how the refusal ends the attempt, `unpushed!` told when origin's main is seen not to hold it."
  [cwd dir commit unpushed!]
  (let [{:keys [outcome detail]} (send-push! dir)]
    (if (#{:advanced :already-there} outcome)
      {:landed? true}
      (let [unseen (fetch! cwd)]
        (cond
          ;; nobody knows: the push stays unanswered, and the next attempt reads main for it
          unseen                 unseen
          (on-main? cwd commit)  {:landed? true}
          :else (do (unpushed! commit)
                    (interrupted :unreadable "origin did not take the push (" (name outcome) ")"
                                 (when detail (str ": " detail)))))))))

(defn- admit-by-hand!
  "Have the core admit the push of `commit` by a landing a person started from `cwd`, on its
   workstream's stream or, for a worktree no workstream owns, its clutch's operator's: nil, or how
   the answer ends the attempt. The admission keeps what the push lands with (`kept`, what :keep!
   was told), so main can be read for it when nobody says how it ended (`settle-hand-pushes!`)."
  [k commit {:keys [flaky surface-only?]}]
  (let [a (client/command! k (str "landing/by-hand/" commit)
                           {:command :admit-push :commit commit :by-hand? true
                            :flaky (vec flaky) :dashboard-only? (boolean surface-only?)})]
    (cond (client/unavailable? a) (interrupted :core-unreachable "the core did not answer, so nothing was pushed")
          (or (:refused a) (:error a)) (interrupted :cancelled "the core did not admit the push: "
                                                    (pr-str (or (:refused a) (:error a)))))))

(defn- tell-unpushed-by-hand!
  "Tell stream `k` that origin's main does not hold `commit`, a landing by hand's admitted push. Not
   taken, the push stays unanswered and main is read for it again."
  [k commit]
  (client/command! k (str "landing/by-hand/" commit "/unpushed")
                   {:command :record-push-refused :commit commit :by-hand? true}))

(defn- tell-hand-landed!
  "Tell stream `k` that main took the hand-started landing `outcome`, once however often and by
   whoever it is sent; the core's answer. One it refused before is sent again as new."
  [k outcome during dashboard-only?]
  (let [id    (str "landing/by-hand/" (:commit outcome) "/ended")
        send! #(client/command! k % {:command :record-hand-landing :outcome outcome :during during
                                     :dashboard-only? (boolean dashboard-only?)})
        a     (send! id)]
    (if (:refused a) (send! (str id "/" (random-uuid))) a)))

(defn- stream-of
  "The core stream a landing from `cwd` is recorded on: its workstream's, else the operator's."
  [cwd]
  (let [[p ws-id] (rcwd/project+ws-from-cwd cwd)]
    (if ws-id (client/ws-key p ws-id) (client/operator-key))))

(def ^:private max-rechecks
  "How many times one gate reads the check again because reviews spoke meanwhile, before it gives
   the attempt up as unanswered."
  5)

(defn- land-copy!
  "The gate inside the slot, over one copy of the change: checked again where main moved, tested,
   its ledger asked again, its push admitted and made. A LandingOutcome or {:prepare-again words}."
  [cwd {:keys [onto review left keep! admit! unpushed!]} {:keys [dir tip] :as copy}]
  (let [moved?  (not= onto (:onto copy))
        checked (when moved? (read-check cwd copy :checks false))
        {:keys [review left]} (if moved? checked {:review review :left left})
        not-clear (fn [{:keys [words refusal] :as answer}]
                    ;; on a moved main a refusal the check reported sends the change back, however
                    ;; that check then ended and claims nobody judged included: preparing it asks
                    ;; the question again, outside the lane, where a refusal it finds again ends
                    ;; the attempt :needs-work. A check that reported none gave no answer, which
                    ;; is an interruption wherever main stands. Where main stands still, claims
                    ;; nobody judged — a finding made since the preparation holds them back — are a
                    ;; preparation's to ask about too, the only half that asks a judge
                    (cond (and moved? refusal) {:prepare-again refusal}
                          (:unjudged answer)   {:prepare-again words}
                          :else                (as-outcome answer)))]
    (if (and moved? (not (:clear checked)))
      (not-clear checked)
      (let [fp        (classify dir tip)
            selection (footprint/landing-tests fp)
            _         (if (keyword? selection)
                        (step "the arc is not Surface-only (" (:why fp) ") · running bb nido:test at " (short-id tip)
                              (when (= :skip-fukan selection)
                                ", less the tests that start a real fukan, which the nightly suite runs"))
                        (step "the arc is Surface-only · running the " (count selection)
                              " test namespaces that reach Surface at " (short-id tip)))
            {:keys [flaky] :as tested} (tests-pass dir selection)]
        (if-not flaky
          tested
          (timed
           :after-suite
           (fn []
             ;; The check is as old as the wait for the slot and the suite. What the ledger says now
             ;; is asked again, at little cost; the whole check only when a review has ended on this
             ;; change since, or objected to anything the check may rest on.
             ;; Asked until nothing new was said since the check last read, a last time right before
             ;; the admission: what is said while a check runs is newer than that check. Every round
             ;; but the one that keeps the push (`kept?`, once) reads the check again, so
             ;; `max-rechecks` bounds them all.
             (loop [review review left left rechecks 0 kept? false]
               (or
                (ledger-check cwd)
                (cond
                  (spoken-since? review (review-seen dir cwd) left)
                  (if (= max-rechecks rechecks)
                    (interrupted :unreadable "what reviews say of this change kept changing, or could not be read, "
                                 "through " max-rechecks " readings of the check")
                    (let [again (read-check cwd copy :recheck false)]
                      (if (:clear again)
                        (recur (:review again) (:left again) (inc rechecks) kept?)
                        (not-clear again))))

                  ;; Kept before the admission, so a push cut off leaves what to look for on main
                  ;; and what it landed with.
                  (not kept?)
                  (do (keep! {:pushing tip :flaky flaky :surface-only? (boolean (:surface-only? fp))})
                      (recur review left rechecks true))

                  ;; Main is pointed at the commit before the admission, and put back where the
                  ;; core does not admit it: the push begins with its admission, nothing between.
                  ;; No review is read once main is pointed: a change's base is read off local main,
                  ;; so with main on its tip the change reads as empty and its review as another's.
                  :else
                  (let [pointed (point-main! dir tip)]
                    (if (:outcome pointed)
                      pointed
                      (or (when-let [stop (try (admit! tip)
                                               (catch Throwable e (unpoint-main! dir (:was pointed)) (throw e)))]
                            (unpoint-main! dir (:was pointed))
                            stop)
                          (let [pushed (push! cwd dir tip unpushed!)]
                            (if (:landed? pushed)
                              (do (println (str "land pushed · " tip)) (flush)
                                  ^{:footprint fp} {:outcome :landed :commit tip :flaky flaky})
                              pushed)))))))))))))))

(defn- cut-off-push
  "What main says of `pushing`, the commit an earlier attempt's unanswered push named, read with
   origin fetched: the :landed outcome, naming as flaky what that attempt kept (`flaky`) and
   carrying as its :footprint whether that arc was Surface-only (`surface-only?`), when main holds it; how the fetch ends the attempt when it fails; else nil, `unpushed!` told."
  [cwd {:keys [pushing flaky surface-only? unpushed!]}]
  (or (fetch! cwd)
      (if (on-main? cwd pushing)
        (do (step "main already holds " (short-id pushing) ", pushed by an attempt that was cut off")
            (println (str "land pushed · " pushing)) (flush)
            ^{:footprint {:surface-only? (boolean surface-only?)}}
            {:outcome :landed :commit pushing :flaky (vec flaky)})
        (do (unpushed! pushing) nil))))

(defn ^{:malli/schema [:=> [:cat :string :map] [:or :LandingOutcome [:map [:prepare-again :string]]]]}
  gate!
  "Land a change prepare! made ready, inside the merge lane: a LandingOutcome, or {:prepare-again
   words} when main moved and the check no longer clears on it, or when a finding made since the
   preparation leaves claims unjudged. `prepared` is prepare!'s answer —
   its :onto and :tip at least; without its :review the check is read again before the push — plus:
     :admit!     (fn [commit]) having the core admit a push: nil, or the outcome that stops it;
                 a landing a person started has its own by default, and outside nido's runtime
                 none: a core there is one of a home not yet cut over, which would take its services
                 onto a main that runs in the runtime alone
     :keep!      (fn [{:pushing :flaky :surface-only?}]) told, before the admission is asked for, the
                 commit to be pushed, the tests that passed only when rerun and whether the arc is
                 Surface-only
     :unpushed!  (fn [commit]) told that origin's main does not hold an admitted commit
     :pushing    the commit an earlier attempt's unanswered push named, :flaky and :surface-only?
                 what it kept beside it

   An unanswered push is read off main first: where main holds it, the change landed and nothing is
   pushed. Otherwise, holding the machine's test slot itself until origin has answered (started under
   another process's hold, it ends :interrupted, having fetched and pushed nothing): fetch, copy the arc
   onto main again, read the check again only where main moved since the preparation, run the tests
   `footprint/landing-tests` answers and the ones that failed once more, ask the ledger again — and
   the check, when a review has said since what could turn it (`spoken-since?`) — have the push
   admitted, and push. It starts no agent.

   A landed outcome carries its footprint as :footprint metadata. Only then, and only when no
   revision was named, the worktree is rebased onto the new main. Every other answer leaves every
   commit where it was. Whatever is thrown inside it is :interrupted."
  [cwd {:keys [tip pushing named? ms] :as prepared}]
  (let [kept     (atom nil)
        told?    (container/runtime?)
        prepared (-> (merge {:admit!    (if told? #(admit-by-hand! (stream-of cwd) % @kept) (constantly nil))
                             :keep!     (constantly nil)
                             :unpushed! (if told? #(tell-unpushed-by-hand! (stream-of cwd) %) (constantly nil))}
                            prepared)
                     (update :keep! (fn [keep!] (fn [m] (reset! kept m) (keep! m)))))
        answer   (attempt
                  :lane ms
                  (fn []
                    (or (not-the-mothership)
                        (when pushing (cut-off-push cwd prepared))
                        (unsignable)
                        (holding-slot cwd
                                      (fn []
                                        (or (fetch! cwd)
                                            (on-a-copy cwd tip #(land-copy! cwd prepared %))))))))]
    (when (and (= :landed (:outcome answer)) (not named?))
      (rejoin-worktree! cwd))
    answer))

(defn- outside-runtime-skip
  "Outside nido's runtime, the step after a push skipped, saying so: no clutch runs there to be
   upgraded, and the host's own services (a home not yet cut over) keep the release they run until
   the person moves them — so nothing is asked of any core, and no lock of the host's home taken.
   nil in the runtime."
  []
  (when-not (container/runtime?)
    {:skipped (str "this landing ran outside nido's runtime, where no clutch runs, so nothing was upgraded; "
                   "~/Code/nido and the host's services were left as they are")
     :way-out (str "do not rebase ~/Code/nido or run core:upgrade on the host: the cutover's sitting has "
                   "begun, and the host's services keep their release until its retire "
                   "(docs/reference/cutover.md, The sitting)")}))

(defn- mothership-checkout
  "The checkout the mothership's projects registry names as the nido project's :directory — the one
   main is read in for a push nobody answered for — or nil when it names none."
  []
  (some-> (get (config/read-projects) "nido") :directory str))

(def ^:private upgrade-by-hand
  "nido core:upgrade from the cli (`nido core:upgrade` on the host)")

(defn- not-upgradable
  "nil when a landing may be put onto the services from here, else why not as {:skipped :way-out}:
   no clutch runs here (`outside-runtime-skip`), or this process acts for another clutch, whose
   services a landing never touches."
  []
  (or (outside-runtime-skip)
      (when-let [why (another-clutch)]
        {:skipped (str why ", so nothing was upgraded")
         :way-out "nido core:upgrade in this clutch puts its own services onto a new release"})))

(defn- lock-refusal
  "`r`, what a step run under the clutch's upgrade lock answered — or, when the lock refused it
   because another process holds it or it could not be taken, the step's failure: it asked for
   nothing, which says nothing of the landing, and says why, another holder (:another?) by name."
  [r]
  (if-let [why (when (map? r) (:refused r))]
    (cond-> {:held?   true
             :failed  (str why ", so nothing was asked of the core")
             :way-out (str (if (:held-by r) "once it has finished: " "once it can be: ") upgrade-by-hand)}
      (:held-by r) (assoc :another? true))
    r))

(defn- upgrade-file [id ext] (str (fs/path (:core (release/paths)) "upgrades" (str id "." ext))))

(defn- through-core!
  "Ask the core to put the clutch onto commit `landed` — the one move of a release any container of
   the clutch may ask for, which only the mothership grants (`nido.platform.runtime/start-landing!`;
   a clutch that follows release tags refuses it): with :prepare?, to make what it goes onto and
   nothing else — the release image of a clean export of that commit, fetched from the URL its image
   carries into the origin store on the control volume, never a checkout, and the data its readings go
   on from; with :surface-only?, to move the dashboard alone onto it; else to put the whole clutch —
   core, intake, dashboard and cli; never the gates — onto the image made so. Follows what it says,
   printing it, until it is done. {:prepared landed :onto :image :release :groups :stood?},
   {:dashboard-moved landed}, {:upgraded landed}, {:already landed} where it runs already,
   {:failed why :way-out}, with :unprepared? where nothing made for it stands, with :wider? where the
   dashboard alone may not be moved onto it, with :no-room? where the machine had no room to build it, with
   :held? where nothing was tried, or what was tried was cut off before its verdict and
   before its own limit (`runtime/upgrade-limit-ms`, `runtime/make-limit-ms`), so nothing is known of how it goes, and with :another? too where it was not because another upgrade
   of the clutch runs."
  [landed {:keys [surface-only? prepare?]}]
  (let [r (client/runtime! :land-upgrade (cond-> {:commit landed :surface-only? (true? surface-only?)} prepare? (assoc :prepare? true)))
        [limit wait] (if prepare? [runtime/make-limit-ms runtime/make-wait-ms] [runtime/upgrade-limit-ms runtime/upgrade-wait-ms])]
    (cond
      (:already r) {:already (:already r)}
      (not (:started r))
      ;; nothing was tried: another upgrade runs, or the core did not answer — so it stays owed
      (cond-> {:held?   true
               :another? (boolean (:running r))
               :failed  (str (if (:silent r) "whether the landing is being put in is not known: " "the core did not start putting the landing in: ")
                             (or (:refused r) (:error r) (get-in r [:unavailable :message]) (pr-str r)))
               :way-out upgrade-by-hand}
        (:unprepared? r) (assoc :unprepared? true))
      :else
      (let [id (:id r) log (upgrade-file id "log") ex (upgrade-file id "exit") res (upgrade-file id "edn")
            started (System/currentTimeMillis)
            end (+ started wait)]
        (loop [printed 0]
          (let [text (if (fs/exists? log) (slurp log) "")]
            (when (> (count text) printed) (print (subs text printed)) (flush))
            (cond
              (fs/exists? ex)
              (do (spit (upgrade-file id "seen") "")
                  (let [v (try (edn/read-string (slurp res)) (catch Exception _ nil))]
                    (cond
                      (or (:dashboard-moved v) (:upgraded v) (:prepared v) (:already v)) v
                      :else (cond-> {:failed  (or (:failed v) (str "the upgrade " id " ended without saying what became of it; read " log))
                                     ;; no verdict: it was cut off, so nothing says the landing is at fault —
                                     ;; but for one that ran to its limit, which would again
                                     :held?   (if v (boolean (:held? v))
                                                  (or (boolean prepare?) (< (- (System/currentTimeMillis) started) limit)))
                                     :way-out "nido core:status from the cli says what serves; fix the cause, then nido core:upgrade there"}
                              (:unprepared? v) (assoc :unprepared? true)
                              (:no-room? v) (assoc :no-room? true)
                              (:wider? v) (assoc :wider? true)))))
              (and prepare? (nido-container/making-lost? id started))
              {:failed "its maker ended without a word" :held? true :way-out upgrade-by-hand}
              (> (System/currentTimeMillis) end)
              (cond-> {:failed (str "no verdict within " (quot wait 60000) " minutes; read " log)
                       :way-out "nido core:status from the cli"}
                prepare? (assoc :held? true))
              :else (do (Thread/sleep 500) (recur (count text))))))))))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  restart-daemon!
  "Put the mothership's core, intake host, dashboard and cli — never the gates — on the code that
   landed at `landed`, by asking its core (`through-core!`): the core's upgrader puts the clutch onto the
   release image that commit was built into when what its readings go on from was made
   (`prepare-owed!`), and replaces the others once the new core serves and says it goes on from that. It
   makes nothing of it itself: where that stands no longer, or was made for another commit than they go
   onto now, nothing is moved and the upgrade stays owed (:stays-owed?), until it was made again. Where
   they run a release that holds `landed` already, nothing is moved. No other
   clutch is touched: one that follows release tags takes the landing only once `bb nido:release`
   cuts a tag that holds it, at its own `nido core:upgrade`. Returns {:upgraded <commit>}, {:already <commit>},
   {:skipped <why>} or {:failed <why>}, each with the way out when there is one. A main that does not
   hold the landing upgrades nothing. A turn the core runs survives the upgrade.

   It holds the clutch's upgrade lock while it asks; while another process holds it — a person's
   update, a hand-run upgrade — it asks nothing and says which process holds it."
  [landed]
  (or (not-upgradable)
      (let [ps (release/paths)
            r  (lock-refusal (release/with-upgrade-lock ps #(through-core! landed {})))]
        (if-not (:unprepared? r)
          r
          ;; one that stands is of another commit than they go onto now, or its image is gone
          (do (when (release/readings-prepared? ps landed) (release/readings-prepared! ps nil))
              {:stays-owed? true
               :failed  "the board's data for it does not stand, so nothing was moved"
               :way-out "the core has it made, and then upgrades"})))))

(defn- move-dashboard!
  "The step after a pushed Surface-only landing: ask the core (`through-core!`) to move the
   mothership's dashboard alone onto a release built from a clean export of `landed`, keeping it only
   once it serves and otherwise putting back the one it ran; the core, intake and the cli keep running
   on their release. Where that release differs from the running core's outside the dashboard, the
   upgrader refuses the move and names the difference, whatever the landing's paths said (:wider?). Where the
   dashboard runs a release that holds `landed` already, nothing is moved. Holds the clutch's upgrade
   lock while it asks, as `restart-daemon!` does. {:dashboard-moved <commit>}, {:already <commit>},
   {:skipped :way-out} or {:failed :way-out}, with :wider? where the tree is why."
  [landed]
  (or (not-upgradable)
      (lock-refusal (release/with-upgrade-lock (release/paths) #(through-core! landed {:surface-only? true})))))

(defn- report-restart!
  "Print the one `land · ` line about what an owed upgrade did and return the exit code it adds:
   only a failure is one. The landings it stood for stand either way."
  [{:keys [dashboard-moved upgraded already skipped failed way-out]}]
  (cond
    already         (do (println (str "land · the services already run " (short-id already) " or newer · nothing was moved")) 0)
    dashboard-moved (do (println (str "land · dashboard moved onto " (short-id dashboard-moved) " · core not upgraded")) 0)
    upgraded        (do (println (str "land · core upgraded onto " (short-id upgraded))) 0)
    skipped         (do (println (str "land · core not upgraded · " skipped "\n  " way-out)) 0)
    :else           (do (println (str "land · core not upgraded · FAILED · " failed "\n  " way-out)) 1)))

;; ── a landing a person starts ────────────────────────────────────────────────

(defn- in-landing-job?
  "Whether this process is the :landing Job a landing opened (`gate-as-job!` marks the Job's process
   with NIDO_LANDING_JOB). Every process the landing starts inherits the mark — its test suite
   included — so a test of `land` must not read it from its environment."
  []
  (some? (System/getenv "NIDO_LANDING_JOB")))

(defn- gate-here!
  "The :landing Job's own side: run the gate over the prepared change `file` holds and keep what it
   answered there, with the commit it is to push and its flaky tests from before the push is
   admitted, so a Job that dies under its push leaves what to look for on main."
  [cwd file]
  (let [prepared (edn/read-string (slurp file))
        say!     (fn [m] (spit file (pr-str (merge prepared m))))
        r        (gate! cwd (assoc prepared :keep! say!))]
    (say! {:answer r :dashboard-only? (boolean (:surface-only? (:footprint (meta r))))})
    0))

(defn- copy-code!
  "A copy, in a directory of its own, of the nido tree this process loaded its code from: its
   directory. A landing a person starts takes it before anything else, its review included, since
   the worktree it was started in may be edited from then on. Its test/ comes with it: outside
   nido's runtime the gate's Job loads the harness's Enclosure driver from there
   (`jobs/harness-outside-runtime!`)."
  []
  (let [from (core/loaded-root)
        dir  (str (shared-tmp/create-dir! "nido-land-code-"))]
    (doseq [part ["bb.edn" "deps.edn" "src" "resources" "libraries" "test"]
            :let [src (fs/path from part)]
            :when (fs/exists? src)]
      (if (fs/directory? src)
        (fs/copy-tree src (fs/path dir part))
        (fs/copy src (fs/path dir part))))
    dir))

(def ^:private ^:dynamic *code*
  "The directory of the code copy (`copy-code!`) the landing under way runs its gate from."
  nil)

(def ^:private ^:dynamic *tip*
  "The commit a landing naming no revision lands: its worktree's tip, read as it started."
  nil)

(defn- with-code-copy
  "Call `f` with `*code*` a copy of the code this landing started with: the one already taken, else
   one taken now and deleted when `f` ends."
  [f]
  (if *code*
    (f)
    (let [code (copy-code!)]
      (try (binding [*code* code] (f))
           (finally (fs/delete-tree code))))))

(defn- gate-as-job!
  "Run the gate over `prepared` as a :landing Job, which waits for the merge lane among every other
   landing, over the code the landing started with (`*code*`): {:answer :dashboard-only?}. A Job that ended saying nothing is an interrupted attempt,
   unless origin's main holds the commit it was admitted to push: then it landed, and the worktree
   of a landing that named no revision is brought onto main here, as the gate would have."
  [cwd prepared]
  (let [dir  (shared-tmp/create-dir! "nido-land-gate-")
        file (str (fs/path dir "prepared.edn"))
        cfg  (if *code* (str (fs/path *code* "bb.edn")) (System/getProperty "babashka.config"))]
    (try
      (spit file (pr-str prepared))
      (let [r    ((jobs/command-runner :landing)
                  (-> ["bb"] (into (when cfg ["--config" cfg])) (into ["nido:land" ":cwd" cwd ":gate" file]))
                  {:dir cwd :env {"NIDO_LANDING_JOB" "1"} :echo? true
                   :timeout-ms (policy/of [:landing :budget-ms])})
            _    (when-let [e (not-empty (:err r))] (binding [*out* *err*] (print e) (flush)))
            said (try (edn/read-string (slurp file)) (catch Exception _ nil))]
        (cond
          (:answer said) (select-keys said [:answer :dashboard-only?])
          (and (:pushing said) (nil? (fetch! cwd)) (on-main? cwd (:pushing said)))
          (do (println (str "land pushed · " (:pushing said))) (flush)
              (when-not (:named? prepared) (rejoin-worktree! cwd))
              {:answer          {:outcome :landed :commit (:pushing said) :flaky (vec (:flaky said))
                                 :ms (or (:ms prepared) {})}
               :dashboard-only? (boolean (:surface-only? said))})
          :else
          {:answer (assoc (cond (:timed-out r) (interrupted :timed-out "the landing ran out of its budget")
                                (:exit r)      (interrupted :died "the landing ended without saying how")
                                :else          (interrupted :not-started (or (:message r) "its Job did not run")))
                          :ms (or (:ms prepared) {}))}))
      (finally (fs/delete-tree dir)))))

(defn- keep-hand-landing!
  "Keep how a landing a person started ended on its stream, and leave its upgrade owed when main took
   it. Said, not thrown, when the core does not take it: main holds what it holds, and the core
   still holds the push it admitted as unanswered, so it has main read for it and keeps the landing
   then (`settle-hand-pushes!`)."
  [cwd during outcome dashboard-only?]
  (let [k       (stream-of cwd)
        landed? (= :landed (:outcome outcome))
        a       (if landed?
                  (tell-hand-landed! k outcome during dashboard-only?)
                  (client/command! k (str "landing/by-hand/" (random-uuid) "/ended")
                                   {:command :record-hand-landing :outcome outcome :during during
                                    :dashboard-only? false}))]
    (when (or (client/unavailable? a) (:refused a) (:error a))
      (println (str "land · the core did not keep how this ended: "
                    (pr-str (or (:refused a) (:error a) :unavailable))
                    (when landed? " · it reads main for this push and keeps the landing then"))))))

(def ^:private by-hand-tries
  "How often a landing a person started prepares its change, for a main or reviews that keep moving."
  3)

(defn- prepare-and-gate!
  "A landing a person starts, up to how it ended: [during answer dashboard-only?]. Both halves run
   the code the landing started with (`with-code-copy`), and every preparation is of one revision:
   `rev`, else the tip read as the landing started (`*tip*`), else the one the first preparation read."
  [cwd rev]
  (with-code-copy
   (fn []
     (loop [left by-hand-tries, target (or rev *tip*)]
       (let [p (if target (prepare! cwd target) (prepare! cwd))
             ;; the tip it read itself is nobody's named revision
             p (cond-> p (nil? rev) (dissoc :named?))]
         (if-not (:ready p)
           [:prepare p false]
           (let [{:keys [answer dashboard-only?]} (gate-as-job! cwd p)]
             (cond
               (nil? (:prepare-again answer)) [:land answer dashboard-only?]
               (> left 1) (do (step "the check no longer clears on what was prepared · preparing again")
                              (recur (dec left) (:tip p)))
               :else [:land (assoc (interrupted :unreadable "main, or what reviews say of the change, kept moving under the landing: "
                                                (:prepare-again answer))
                                   :ms (or (:ms answer) {})) false]))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :int]}
  land
  "bb nido:land — land a revision on nido's main: `:rev` when given, else the worktree's tip read
   once, as the landing started. Prepare it (`prepare!`), then run the gate (`gate!`) in a :landing Job, so it waits for the
   merge lane with every landing the queue starts; prepare it again when main moved and the check no
   longer clears. Says how it ended, keeps that on the worktree's workstream — its clutch's operator
   when no workstream owns it — and records what main took (`record`). The services' upgrade is left
   owed: the core starts it. Outside nido's runtime neither is asked of any core (`outside-runtime-skip`). Returns an exit code, non-zero, naming why, whenever nothing was pushed
   or a pushed landing could not be recorded."
  [& args]
  ;; :rev verbatim: EDN reads a hex commit id such as 59e79580 as a number (Infinity)
  (let [[_ opts] (task-args/split-args args #{:rev :gate :cwd})
        given (or (some-> (:cwd opts) str) (System/getProperty "user.dir"))
        cwd   (or (lifecycle/worktree-from-cwd given) given)
        rev   (some-> (:rev opts) str)]
    (if-let [file (some-> (:gate opts) str)]
      (if (in-landing-job?)
        (gate-here! cwd file)
        (do (println "land REFUSED · :gate is the landing Job's own; run bb nido:land") 1))
      (let [[during answer dashboard-only?] (prepare-and-gate! cwd rev)]
        (when (container/runtime?) (keep-hand-landing! cwd during answer dashboard-only?))
        (if (not= :landed (:outcome answer))
          (do (println (str "land " (if (= :needs-work (:outcome answer)) "REFUSED" "INTERRUPTED") " · "
                            (name (:cause answer)) " · " (:words answer)))
              1)
          (let [landed (:commit answer)]
            (when (seq (:flaky answer))
              (println (str "land · passed only when run again: " (named-list (:flaky answer)))))
            (if-let [r (outside-runtime-skip)]
              (report-restart! r)
              (println "land · the services' upgrade onto it is owed; the core starts it"))
            ;; an owner that could not be read is `record`'s to refuse, not a worktree none owns
            (if (and (nil? (second (rcwd/project+ws-from-cwd cwd))) (nil? (owner-unread cwd)))
              (do (println (str "land ok · " (short-id landed) " is on origin's main · no workstream owns "
                                cwd ", so no landing is recorded"))
                  0)
              (let [code (record ":cwd" cwd ":commit" landed)]
                (when (zero? code) (println (str "land ok · " (short-id landed) " is on origin's main")))
                code))))))))

(defn- unreviewed
  "Why the landing of the worktree at `cwd`, whose tip was `tip` as it started, may not go on: its
   change has no review of it as it is and the one run for it did not end clear
   (`nido-envision/review-first!`), or the worktree's tip moved meanwhile — the review's own repairs,
   or an edit. A landing lands the revision it started with, so what was added since is for a
   landing started after it."
  [cwd tip]
  (or (nido-envision/review-first! cwd)
      (let [now (change/one-commit cwd (change/tip-of "@"))]
        (cond
          (or (nil? tip) (nil? now))
          {:refused "the worktree's tip could not be read"
           :way-out (str "make `jj log` work in " cwd ", then land again")}
          (not= tip now)
          {:refused (str "the change moved while it was reviewed, from " (short-id tip) " to " (short-id now)
                         ": the review repaired it, or it was edited")
           :way-out "look at what was added, then run bb nido:land again: it lands the change as it is then"}))))

(defn- landing-code
  "The exit code of landing `args`. In the landing's own Job, for a landing naming a `:rev`, which the
   worktree need not hold, and in a clutch that lands nothing, it is the landing's own (`land`): the
   gate refuses those itself — one naming a `:rev` over a copy of its code taken first, since the
   worktree may be edited from its first line on. Any other is reviewed first, its code and its
   revision fixed before the review runs, and refused before anything is prepared or any Job opens
   where `unreviewed` says why."
  [args]
  (let [[_ opts] (task-args/split-args args #{:rev :gate :cwd})]
    (cond
      (or (in-landing-job?) (not-the-mothership)) (apply land args)
      (:rev opts)                                 (with-code-copy #(apply land args))
      :else
      (with-code-copy
       (fn []
         (let [given (or (:cwd opts) (System/getProperty "user.dir"))
               cwd   (or (lifecycle/worktree-from-cwd given) given)
               tip   (change/one-commit cwd (change/tip-of "@"))]
           (if-let [{:keys [refused way-out]} (unreviewed cwd tip)]
             (do (println (str "land REFUSED · " refused))
                 (println (str "\nHow to clear it:\n  " way-out))
                 1)
             (binding [*tip* tip] (apply land args)))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  land-cmd
  "bb entry point for `land`: the worktree's change is reviewed as it is first (`unreviewed`), before
   it is prepared or takes a place in the merge lane; then the revision it started with lands,
   waiting out a core restart an upgrade makes under it. Outside nido's runtime its Jobs — the
   landing's own, its check's readings, its suite — run under the harness's Enclosure driver, as
   `bb nido:test`'s do (`jobs/harness-outside-runtime!`), and no core is told of the push
   (`outside-runtime-skip`): how nido lands from a host checkout."
  [& args]
  (jobs/harness-outside-runtime!)
  (let [code (records/awaiting-core-restart #(landing-code args))]
    (when-not (zero? code) (System/exit code))))

;; ── a landing the queue starts ───────────────────────────────────────────────

(defn- prepared-file
  "Where a queued change's preparation is kept between its two Jobs: what prepare! answered, which
   the core keeps only the main and the tip of."
  [ws-id unit]
  (fs/path (core/nido-root) "landings" "prepared" (str ws-id "__" unit ".edn")))

(defn- keep-prepared! [ws-id unit prepared]
  (let [f (prepared-file ws-id unit)]
    (fs/create-dirs (fs/parent f))
    (spit (str f) (pr-str prepared))))

(defn- pushed-file
  "Where what a queued change's attempt was about to push is kept: apart from its preparation, which
   the next attempt writes again."
  [ws-id unit]
  (fs/path (core/nido-root) "landings" "prepared" (str ws-id "__" unit ".pushed.edn")))

(defn- keep-pushed! [ws-id unit pushed]
  (let [f (pushed-file ws-id unit)]
    (fs/create-dirs (fs/parent f))
    (spit (str f) (pr-str pushed))))

(defn- pushed-of
  "The unanswered push of queued change `q`, when one is, as `cut-off-push` reads it: {:pushing
   :flaky :surface-only?}, :flaky and :surface-only? what was kept beside that very commit."
  [ws-id {:keys [unit pushing]}]
  (when pushing
    (let [f     (pushed-file ws-id unit)
          kept  (try (when (fs/exists? f) (edn/read-string (slurp (str f)))) (catch Exception _ nil))
          same? (= pushing (:pushing kept))]
      {:pushing       pushing
       :flaky         (if same? (vec (:flaky kept)) [])
       :surface-only? (boolean (and same? (:surface-only? kept)))})))

(defn- prepared-of
  "The preparation queued change `q` is landed on: what was kept of it, when it is the one the core
   recorded; else the core's word alone, which has the check read again before the push."
  [ws-id q]
  (let [f    (prepared-file ws-id (:unit q))
        kept (try (when (fs/exists? f) (edn/read-string (slurp (str f)))) (catch Exception _ nil))
        told (select-keys q [:onto :tip])]
    (merge (if (= told (select-keys kept [:onto :tip])) kept told) (pushed-of ws-id q))))

(defn- tip-file
  "Where the tip a queued change's landing read is kept from the moment it is read: the core learns
   it only once a preparation succeeds."
  [ws-id unit]
  (fs/path (core/nido-root) "landings" "prepared" (str ws-id "__" unit ".tip.edn")))

(defn- asked-about
  "How many times the person was asked about unit `unit`'s landing being interrupted too often, in
   the workstream's core state `st`."
  [st unit]
  (count (filter #(and (= :landing-interrupted (:kind %)) (= unit (:concerns %)))
                 (vals (:operator-asks st)))))

(defn- kept-tip
  "The tip an earlier attempt of queued change `q`'s landing read and was interrupted before it
   could tell the core, or nil. `asked` is `asked-about` its unit now. It is this landing's when it
   was kept at the place `q` holds, by a Job among the interruptions since the landing started:
   those `q` counts, and the full count behind each question asked since, as the person's word to
   try again counts from zero but begins no new landing. The change needing work ended the landing
   its tip was fixed for, so no interruption before its unit's newest refusal is looked at."
  [{:keys [project ws-id asked]} {:keys [unit place] n :interrupted}]
  (let [f    (tip-file ws-id unit)
        kept (when (fs/exists? f) (edn/read-string (slurp (str f))))
        since (+ (or n 0) (* (policy/of [:landing :max-interruptions])
                             (max 0 (- (or asked 0) (:asked kept 0)))))]
    (when (and (:job kept) (= place (:place kept)) (pos? since)
               (->> (cws/entries-of project ws-id :landing)
                    (filter #(= unit (:unit %)))
                    reverse
                    (take-while #(not= :refused (:step %)))
                    (filter #(and (:job %) (= :interrupted (:step %))))
                    (take since)
                    (some #(= (:job kept) (:job %)))))
      (:tip kept))))

(defn- forget-stopped-tip!
  "Drop the tip kept for queued change `q` where its landing was stopped for somebody since: that
   ended the landing the tip was fixed for, as a refusal does, but the ledger keeps no refusal of it.
   Told by the words the core stops a landing with (`nido.core.domain/hear-later`), which stand
   until the first attempt after it."
  [{:keys [ws-id unit]} {:keys [words]}]
  (when (str/starts-with? (str words) "The landing stopped: ")
    (fs/delete-if-exists (tip-file ws-id unit))))

(defn- landing-tip!
  "The revision queued change `q`'s landing lands, fixed when it starts: the one the core or an
   interrupted attempt of it holds, else the worktree's tip, read once and kept. Nil when that
   could not be read."
  [{:keys [cwd ws-id unit job asked] :as at} q]
  (or (:tip q)
      (kept-tip at q)
      (when-let [tip (change/one-commit cwd (change/tip-of "@"))]
        (let [f (tip-file ws-id unit)]
          (fs/create-dirs (fs/parent f))
          (spit (str f) (pr-str {:job job :tip tip :place (:place q) :asked (or asked 0)})))
        tip)))

(defn- tell-core!
  "Submit `command` about `job`'s change on stream `k`, once however often it is sent; its answer,
   said when the core did not take it."
  [k job what command]
  (let [a (client/command! k (str "landing/" job "/" what) (assoc command :job job))]
    (when (or (client/unavailable? a) (:refused a) (:error a))
      (println (str "land · the core did not take " what ": "
                    (pr-str (or (:refused a) (:error a) :unavailable)))))
    a))

(defn- end-queued!
  "Submit how queued change `unit`'s attempt ended. That main took a change is told first, so the
   upgrade onto it is owed whatever becomes of its records. Then it is recorded — its
   :merged entry, attempted once and best-effort, then the core's word that the unit merged, with
   the close its work record is due: the core writes that in the same commit, and only when no other
   unit is open on the workstream. Where the core's units could not be read, or the ledger would
   not take that close, the core is told the attempt was interrupted, its push still unanswered: the next one reads off main that the change
   landed and records it then, so no change leaves the queue as landed with its work record left open."
  [{:keys [cwd k project ws-id unit job]} {:keys [outcome commit] :as answer}]
  (let [dashboard-only? (boolean (:surface-only? (:footprint (meta answer))))
        told (volatile! nil)
        tell (fn [answer & [close]]
               (or @told
                   (vreset! told (tell-core! k job "ended" (cond-> {:command :end-landing :unit unit :outcome answer
                                                                    :dashboard-only? dashboard-only?}
                                                             close (assoc :close close))))))]
    (if (not= :landed outcome)
      (tell answer)
      (let [t0       (System/nanoTime)
            _        (tell-core! k job "push-taken" {:command :record-push-taken :unit unit :commit commit
                                                     :dashboard-only? dashboard-only?})
            recorded (fn [] (assoc-in answer [:ms :record] (quot (- (System/nanoTime) t0) 1000000)))
            code     (record-at cwd commit
                                (fn [design phase-outcome]
                                  (let [close (cond-> {:outcome phase-outcome}
                                                (= :between-phases phase-outcome) (assoc :design {:seq (:seq design)}))
                                        units (vals (:units (client/value! (client/state k) :state)))]
                                    ;; the ledger's own checks of a close, which the core does not make;
                                    ;; whether one is written is the core's to decide, at its commit
                                    (when-not (some #(and (= :open (:status %)) (not= unit (:id %))) units)
                                      (cws/check-entry project ws-id {:kind :closed} (pr-str (assoc close :format :closed))))
                                    (let [{:keys [events] :as a} (tell (recorded) close)]
                                      (when-not events
                                        (throw (ex-info "the core did not take the landing's end" {:answer a})))
                                      (boolean (some #(= :workstream-closed (:event %)) events))))))]
        (tell (if (zero? code)
                (recorded)
                (assoc (interrupted :unreadable "origin's main holds " (short-id commit)
                                    ", but the landing could not be recorded; it is recorded on the next attempt")
                       :ms (:ms (recorded)))))))))

(defn- reviewed-first
  "See to it that a review has searched the change queued change `q` is about to have read off its
   worktree (`nido-envision/review-first!`), as every landing does before it starts: {:ms}, or how
   what is missing ends the attempt — :needs-work where the review found what keeps the change from
   landing, :interrupted where it found nothing out. Asked only while the landing has no revision
   fixed: the review's fixer may add to the change, and a revision once fixed is the one that lands,
   whose missing review the check refuses. A clutch that lands nothing reviews nothing."
  [{:keys [cwd] :as at} q]
  (when-not (or (:tip q) (kept-tip at q) (not-the-mothership))
    (attempt :prepare nil
             #(if-let [{:keys [refused way-out unanswered?]} (timed :review (fn [] (aside (fn [] (nido-envision/review-first! cwd)))))]
                (if unanswered?
                  (interrupted :unreadable refused " — " way-out)
                  (needs-work :check-refused refused " — " way-out))
                {}))))

(defn- take-step!
  "Take step `which` of queued change `unit`, `st` being its workstream's core state. Where an earlier
   attempt's push was never answered, either step reads main for it before anything else: a
   preparation would otherwise find a change main took to be nothing to land."
  [{:keys [cwd k ws-id unit job] :as at} which st]
  (let [q         (:queued-landing st)
        at        (assoc at :asked (asked-about st unit))
        unpushed! (fn [commit]
                    (tell-core! k job (str "unpushed/" commit)
                                {:command :record-push-refused :unit unit :commit commit}))]
    (when (= :prepare which) (forget-stopped-tip! at q))
    (case which
      :prepare
      (let [cut (when (:pushing q)
                  (attempt :prepare nil
                           #(or (not-the-mothership)
                                (cut-off-push cwd (assoc (pushed-of ws-id q) :unpushed! unpushed!)))))
            ;; before the tip is read: the review's fixer may add to it
            rev (when-not (:outcome cut) (reviewed-first at q))
            ;; a change sent back or interrupted prepares the revision it first read, never a newer
            ;; tip; the tip it read itself is nobody's named revision
            tip (when-not (or (:outcome cut) (:outcome rev))
                  (attempt :prepare nil
                           #(if-let [t (landing-tip! at q)]
                              {:tip t}
                              (interrupted :unreadable "the worktree's tip could not be read"))))
            p   (cond (:outcome cut) cut
                      (:outcome rev) rev
                      (:outcome tip) tip
                      :else          (-> (prepare! cwd (:tip tip))
                                         (dissoc :named?)
                                         (update :ms #(merge-with + % (:ms rev)))))]
        ;; the attempt that pushed was cut off before it could bring the worktree onto main, as
        ;; `gate!` does for a landing nobody named a revision for
        (when (= :landed (:outcome cut)) (rejoin-worktree! cwd))
        (if (:ready p)
          (do (keep-prepared! ws-id unit p)
              (tell-core! k job "prepared" {:command :record-landing-prepared :unit unit :onto (:onto p) :tip (:tip p)}))
          (end-queued! at p)))

      :land
      (let [r (gate! cwd (assoc (prepared-of ws-id q)
                                :keep!     #(keep-pushed! ws-id unit %)
                                :admit!    (fn [commit]
                                             (let [a (client/command! k (str "landing/" job "/push/" commit)
                                                                      {:command :admit-push :unit unit :job job :commit commit})]
                                               (cond (client/unavailable? a)
                                                     (interrupted :core-unreachable "the core did not answer, so nothing was pushed")
                                                     (or (:refused a) (:error a))
                                                     (interrupted :cancelled "the core did not admit the push: "
                                                                  (pr-str (or (:refused a) (:error a)))))))
                                :unpushed! unpushed!))]
        (if-let [words (:prepare-again r)]
          (tell-core! k job "prepare-again" {:command :prepare-landing-again :unit unit :words words :ms (:ms r)})
          (end-queued! at r))))))

(defn- run-step!
  "One step of queued change `unit`, as the Job the core opened for it. The core's state is read
   first, and a step that could not read it ends interrupted with nothing else done: only that state
   says which revision this landing fixed and which push of it nobody answered for, and without it a
   newer tip of the worktree would be taken for the landing's own."
  [{:keys [k] :as at} which]
  (let [read (attempt which nil
                      #(let [r (client/state k)]
                         (if-let [st (client/value! r :state)]
                           {:state st}
                           (interrupted :unreadable "the core's state of the change could not be read: " (pr-str r)))))]
    (if (:outcome read)
      (end-queued! at read)
      (take-step! at which (:state read)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  step-cmd
  "bb entry point of a landing step the queue starts (`nido.core.buffer/landings`): `:step prepare`
   or `:step land` for the change of `:unit` of `:project`'s workstream `:ws-id`, run in its session
   as the Job the core opened, and how it ended submitted to the core — which alone decides what
   follows. Waits out a core restart. Exits zero once the core was told."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:ws-id :unit :project})
        given    (System/getProperty "user.dir")
        job      (System/getenv "NIDO_CORE_JOB")
        {:keys [project ws-id unit]} (update-vals (select-keys opts [:project :ws-id :unit]) str)
        which    (keyword (str/replace (str (:step opts)) #"^:" ""))]
    (if-not (and job project ws-id unit (#{:prepare :land} which))
      (do (println "land:step REFUSED · it is run by the landing queue, as the Job the core opened for the step")
          (System/exit 2))
      (records/awaiting-core-restart
       #(run-step! {:cwd (or (lifecycle/worktree-from-cwd given) given) :k (client/ws-key project ws-id)
                    :project project :ws-id ws-id :unit unit :job job}
                   which)))))

;; ── the upgrade the landings owe ─────────────────────────────────────────────

(defn- owing-streams
  "{stream state} of every stream the core holds: what the core reads an upgrade due over, so what is
   paid is what was due."
  []
  (client/value! (client/states "") :states))

(defn- settle-hand-pushes!
  "Read main, origin fetched, for every push a landing by hand had admitted that nobody has answered
   for, and tell its stream what main says: that it landed, with what its admission kept of it, so
   it joins the upgrade owed, or that main does not hold it. Run holding the merge lane, where no
   such push can still be on its way. What could not be read or told stays unanswered and is tried
   again. Returns an exit code."
  []
  (let [pushes (for [[k st] (owing-streams), [commit m] (:hand-pushes st)] [k commit m])
        dir    (mothership-checkout)]
    (cond
      (empty? pushes) 0
      (or (another-clutch) (nil? dir))
      (do (step "main was not read for a push by hand nobody answered for: "
                (or (another-clutch) "the registry names no checkout for the nido project")) 1)
      :else
      (if-let [unseen (fetch! dir)]
        (do (step (:words unseen)) 1)
        (reduce
         max 0
         (for [[k commit {:keys [flaky dashboard-only?]}] pushes]
           (let [a (try (if (on-main? dir commit)
                          (do (step "main holds " (short-id commit) ", a landing by hand nobody recorded")
                              (tell-hand-landed! k {:outcome :landed :commit commit :flaky (vec flaky) :ms {}}
                                                 :land dashboard-only?))
                          (tell-unpushed-by-hand! k commit))
                        (catch Exception e {:error (ex-message e)}))]
             (if (or (client/unavailable? a) (:refused a) (:error a))
               (do (step "the push of " (short-id commit) " stays unanswered: "
                         (pr-str (or (:refused a) (:error a) :unavailable))) 1)
               0))))))))

(defn- not-paid
  "What the streams of an upgrade `owed` are told of a try of it that paid nothing, `r`: that another
   upgrade ran, or that the machine had no room for it, which is no try; that nothing was tried or it was cut off, one more in a row; else that
   it failed — each with why."
  [owed {:keys [failed skipped held? another? no-room?]}]
  (let [no-try? (or another? no-room?)]
    (cond-> {:paid? false :words (or failed skipped)}
      no-try?                   (assoc :behind? true)
      (and held? (not no-try?)) (assoc :tries (inc (:tries owed 0))))))

(defn- tell-upgrade!
  "Tell every stream of `states` with a landing an upgrade onto `commit` stands for how it went:
   `told`, {:paid? true}, {:wider? true}, or what `not-paid` says of it. Whether each took it."
  [states commit told]
  (let [paying (landing/stands-for states commit)]
    (reduce
     (fn [took? [k commits]]
      (let [a (client/command! k (str "landing-upgrade/" (random-uuid))
                               (assoc told :command :answer-upgrade :commits commits))]
        (if (or (client/unavailable? a) (:refused a) (:error a))
          (do (println (str "land · the core did not take how the upgrade went on " k ": "
                            (pr-str (or (:refused a) (:error a) :unavailable))))
              false)
          took?)))
     true
     (for [[k st] states
           :let [commits (filterv paying (map :commit (:unpaid-landings st)))]
           :when (seq commits)]
       [k commits]))))

(defn- say-pays!
  "Name the landings of `states` the upgrade `owed` stands for: what a kept output is read by for one
   landing (`nido.coordinator.control.release/landing-upgrade`)."
  [states {:keys [commit dashboard-only]}]
  (step "pays " (when dashboard-only "the dashboard alone · ")
        (str/join " " (filter (landing/stands-for states commit)
                              (distinct (map :commit (mapcat :unpaid-landings (vals states))))))))

(defn- pay-owed!
  "Put the services onto what the landings owe, read now that this Job holds the merge lane, up to the
   newest whose release has what it goes on from, and tell the streams of the landings it stands for
   whether they were paid; one the services run already is. Where it was not tried, or was cut off — the
   core did not answer, an earlier one was put back first — each is told that and
   why, as one more try of the upgrade owed: it stays owed and is tried again after a growing wait,
   until the core has counted as many as it allows. Another upgrade under way is no such try: each is
   told only that, and the core looks again once it has ended. A dashboard alone that may not be moved
   onto it, for what the tree holds elsewhere, fails nothing: the core is told to put the whole clutch onto it
   instead, whose data it has made first. Nothing is told where what it goes on from
   was deleted meanwhile: the core has it made again. Where none has it, the landings owed are named and
   nothing is moved: it is made outside the lane first. Returns an
   exit code: 0 when the upgrade it was run for paid, or none was owed; `release/stays-owed-exit` for
   either of the last two, which the core counts as no try. A landing newer than that one
   stays owed all the same, until the data of its own release is made."
  []
  (let [states (owing-streams)
        owed   (landing/upgrade-ready states #(release/readings-prepared? (release/paths) %))
        failed (last (sort-by #(:place % 0) (filter :failed? (mapcat :unpaid-landings (vals states)))))]
    (cond
      owed
      (let [{:keys [commit dashboard-only]} owed
            _ (say-pays! states owed)
            _ (step "putting " (if dashboard-only "the dashboard alone" "the services") " onto " (short-id commit))
            r (if dashboard-only (move-dashboard! commit) (restart-daemon! commit))
            paid? (boolean (or (:upgraded r) (:dashboard-moved r) (:already r)))]
        (cond
          (:stays-owed? r) (do (report-restart! r) release/stays-owed-exit)
          (:wider? r)      (do (step "the dashboard was not moved alone: " (:failed r))
                               (if (tell-upgrade! states commit {:wider? true})
                                 (do (step "all of the clutch goes onto " (short-id commit)
                                           " instead, once the board's data for it is made")
                                     release/stays-owed-exit)
                                 1))
          :else (do (tell-upgrade! states commit (if paid? {:paid? true} (not-paid owed r)))
                    (report-restart! r))))

      (landing/upgrade-owed states)
      (do (say-pays! states (landing/upgrade-owed states))
          (step "the board's data of no landing owed is ready · nothing was moved · the core has it made, and then upgrades")
          release/stays-owed-exit)

      failed
      (do (step "the upgrade onto " (short-id (:commit failed)) " failed, and is tried again only with a newer landing\n  "
                upgrade-by-hand) 1)

      :else
      (do (step "no upgrade is owed") 0))))

(defn- prepare-owed!
  "Have what the readings of the release an upgrade owed would start go on from made, of the commit it
   goes onto, while the core and the landings go on, and say that it stands: the core is asked
   (`through-core!`), whose maker builds that release and makes it in a container of its image. One made twice for a commit and deleted each time before its upgrade began is not made again:
   the upgrade failed, as where the release is at fault that it could not be made. Where the making
   itself was not tried or was cut off — it did not start, was killed or ran past its time — that is one more
   try of the upgrade owed, in words that name the making, made again after a growing wait until the
   core has counted as many as it allows. While it stands, asking again fails nothing.
   Where there is nothing to upgrade it stands too, so the upgrade is not held back. Where the services hold the
   landing already it stands as well, and `pay-owed!` finds
   that out for itself under the upgrade lock and answers the landings as paid. Returns an exit code."
  []
  (let [states (owing-streams)
        {:keys [commit dashboard-only] :as owed} (landing/upgrade-owed states)
        ps     (release/paths)]
    (cond
      (or (nil? commit) dashboard-only) (do (step "no upgrade is owed that needs its data made first") 0)
      (not-upgradable) (do (release/readings-prepared! ps commit) 0)
      :else
      (let [r (if (or (< (release/readings-made ps commit) 2) (release/readings-prepared? ps commit))
                (through-core! commit {:prepare? true})
                {:failed "it was made twice, and deleted each time before the upgrade began"})]
        (cond
          (:already r)
          (do (release/readings-prepared! ps commit)
              (step "the services already run " (short-id commit) " or newer · no data is made for it") 0)

          (:prepared r)
          (do (release/readings-prepared! (assoc ps :readings (:groups r) :onto (:onto r) :image (:image r)
                                                 :release (:release r) :stood? (:stood? r))
                                          commit)
              (step "the board's data for " (short-id commit) " is ready") 0)

          :else
          (let [why (str "the board's data could not be prepared: "
                         (str/replace-first (str (:failed r)) "the board's data could not be prepared: " ""))]
            (tell-upgrade! states commit (not-paid owed (assoc r :failed why)))
            (say-pays! states owed)
            (step "core not upgraded · " why) 1))))))

(defn- upgrade-here!
  "The Job's own side of the upgrade verb for `run`: :prepare makes what the upgrade owed goes on from.
   Otherwise settle the pushes by hand nobody answered for and, unless that is all (:settle), pay what
   is owed. Returns the exit code of what the run is for: a push an upgrade could
   not settle stays unanswered, and says nothing of the upgrade."
  [run]
  (if (= :prepare run)
    (prepare-owed!)
    (let [settled (settle-hand-pushes!)]
      (if (= :settle run) settled (pay-owed!)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  upgrade-cmd
  "bb entry point of the upgrade the landings owe: as a :core-upgrade Job, which waits for the merge
   lane among the landings and so runs beside none, read what is owed, put the services onto it — all
   three (`restart-daemon!`), or the dashboard alone (`move-dashboard!`) — and tell the core how it
   went. First it reads main for the pushes of landings by hand nobody answered for
   (`settle-hand-pushes!`), and with `:settle true` does that alone, as a :landing-settle Job, which
   waits for the same lane: whether an upgrade is then due is the core's to say. With `:prepare true`
   it makes what the owed upgrade's release goes on from and nothing else (`prepare-owed!`), as a
   :readings-prepare Job, which takes no lane. Exits non-zero when what it was run for failed."
  [& args]
  (let [opts (second (task-args/split-args args #{:settle :prepare}))
        run  (cond (= "true" (str (:settle opts))) :settle (= "true" (str (:prepare opts))) :prepare :else :upgrade)
        code (records/awaiting-core-restart
              (fn []
                (if (some? (System/getenv "NIDO_UPGRADE_JOB"))
                  ;; it only follows a container that waits for memory of its own: what this Job was
                  ;; admitted for stands aside, so it never keeps that room from what it waits for
                  (aside #(upgrade-here! run))
                  (let [cfg (System/getProperty "babashka.config")
                        r   ((jobs/command-runner ({:settle :landing-settle :prepare :readings-prepare} run :core-upgrade))
                             (-> ["bb"] (into (when cfg ["--config" cfg])) (conj "nido:land:upgrade")
                                 (into (case run :settle [":settle" "true"] :prepare [":prepare" "true"] nil)))
                             {:dir (System/getProperty "user.dir") :env {"NIDO_UPGRADE_JOB" "1"} :echo? true
                              ;; the making takes its memory in a container of its own: this only follows it
                              :memory (when (= :prepare run) (* 1024 1024 1024))
                              ;; what it follows, and a little before the container this runs in is ended
                              :timeout-ms (- (runtime/landing-run-ms run) 120000)})]
                    (when-let [e (not-empty (:err r))] (binding [*out* *err*] (print e) (flush)))
                    (or (:exit r) (do (println (str "land · the upgrade did not run: "
                                                    (or (:message r) "it ran out of its budget")))
                                      1))))))]
    (when-not (zero? code) (System/exit code))))

(defn- figures-text
  "`now`, a window's landing figures, as lines beside the baseline's, `was`."
  [now was]
  (let [side  (fn [f] (str (or (f now) "–") "\t(before the queue: " (or (f was) "–") ")"))
        pair  (fn [m] (when m (str (:median m) " / " (:p90 m))))
        rows  (fn [k] (distinct (concat (keys (k was)) (keys (k now)))))]
    (str/join "\n"
              (concat ["attempts"]
                      (for [r (rows :attempts)] (str "  " (name r) "\t" (side #(get-in % [:attempts r]))))
                      ["merge-lane minutes"]
                      (for [r (rows :lane-minutes)] (str "  " (name r) "\t" (side #(get-in % [:lane-minutes r]))))
                      [(str "share of lane minutes that landed nothing\t" (side :lane-lost))
                       (str "share of the window the lane was held\t" (side :lane-share))
                       "a pushed landing, minutes: median / p90"]
                      (for [r (rows :pushed)] (str "  " (name r) "\t" (side #(pair (get-in % [:pushed r])))))
                      [(str "landed on a test's rerun\t" (side :flaky))]
                      (when (seq (:causes now))
                        (cons "why attempts did not land"
                              (for [[c n] (sort-by (comp - val) (:causes now))] (str "  " (name c) "\t" n))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  figures-cmd
  "bb entry point printing how a project's landings went (`nido.coordinator.view.landings/figures`)
   over the last `:days` (7), beside the figures from before the queue."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        now      (System/currentTimeMillis)
        from     (- now (long (* (parse-double (str (or (:days opts) 7))) 24 60 60 1000)))]
    (println (figures-text (landings/figures (str (or (:project opts) "nido")) from now) (landings/baseline)))))
