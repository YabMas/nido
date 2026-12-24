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
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.standing :as standing]
   [nido.design.check :as design]
   [nido.design.footprint :as footprint]
   [tasks.nido-design :as nido-design]
   [tasks.nido-envision :as nido-envision]
   [nido.coordinator.record.workstream :as cws]
   [nido.coordinator.daemon.supervisor :as sup]
   [nido.platform.clutch :as clutch]
   [nido.boot.jobs :as jobs]
   [nido.platform.config :as config]
   [nido.platform.launch :as launch]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.platform.test-slot :as test-slot]
   [nido.review.envision :as envision]
   [nido.review.implementation :as impl]
   [nido.review.launch :as review-launch]
   [nido.coordinator.record.fabric :as rf]
   [nido.review.cwd :as rcwd]
   [nido.session.change :as change]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.task-args :as task-args]
   [nido.core.release :as release]
   [nido.platform.jj :as jj]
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
   pass. Answers the exit code."
  [cwd unasked]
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

(defn- slice-check
  "Refuse a drain's slice that may not land yet — a slice it rests on has not landed, or its newest
   review under its recipe version did not pass (`cws/slice-unlandable`) — before the push, where
   `nido:land:record`'s append would refuse it only once main held it. Any other workstream passes."
  [_files cwd]
  (let [[project ws-id] (owner-of cwd)
        why (some->> ws-id (cws/read-ws project) (cws/slice-unlandable project))]
    (if why
      (do (println (str "land:check REFUSED · " (name (:reason why))))
          (println (str "  " (:message why)))
          (println "\nHow to clear it:")
          (println (str "  A slice lands from its own session by `bb nido:drain:land :slice " ws-id "`,\n"
                        "  once every slice it rests on has landed and its newest review passed."))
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

(defn- envisioned-reading
  "What the fabric, read on the tree being landed, says of the workstream's envisioned design:
   `{:reading :intent :routed :owed}`, or `{:error}`. The clearance was read on the tree the design
   converged on; code moved since can leave a claim it judged unjudged at what it reads now, and
   this is where that is seen — the same reading the stage made, in either home."
  [project ws-id worktree design]
  (let [intent  (some->> (get-in design [:intent :seq]) (cws/entry-at-seq project ws-id))
        reading (envision/read! project ws-id worktree intent design)]
    (if (not= :read (:status reading))
      {:error (:error reading)}
      (let [r (envision/route reading ws-id intent design)]
        {:reading reading :intent intent :routed r
         :owed    (concat (:judge-truth r) (:judge-form r) (:judge-just r) (map :id (:designer r)))}))))

(defn- clears-but-for?
  "Whether the envisioned design would clear were the findings that alone hold back the claims `held`
   dismissed: `envision/route` over its reading with those claims live. Routed whole, so whatever
   else refuses the clearance — a refuted assumption, an obligation held back by anything but
   `held` — still does, though `:owed` names neither. A claim this reading holds back for more
   than a finding is left as it reads."
  [{:keys [reading intent error]} ws-id design held]
  (let [alone?  #(and (contains? (set held) (:node %)) (not (:unruled %))
                      (= #{:rebutted} (set (map :because (:why %)))))
        as-live #(if (alone? %) (-> % (assoc :status :live) (dissoc :why)) %)]
    (and (not error)
         (:cleared? (envision/route (update reading :nodes (partial mapv as-live)) ws-id intent design)))))

(defn- envisioned-verdict
  "Refuse unless the envisioned design still clears (`envisioned-reading`): nothing routed to the
   judge or to the workstream's agent, every part's obligation live, and no assumption it rests on
   refuted."
  [design {:keys [error reading routed owed]}]
  (if error
    (unreadable-fabric error)
    (do (note-elsewhere! reading (concat (:serving routed) (keys (:obligations routed)) owed
                                         (:person routed) (:waiting routed)))
        (if (:cleared? routed)
          (do (println (str "land:check ok · the fabric still clears the design at entry " (:seq design)
                            " on this tree"))
              0)
          (do (println (str "land:check REFUSED · the design at entry " (:seq design)
                            " no longer clears on this tree"))
              (doseq [id owed] (println (str "  " id)))
              (println "\nHow to clear it:")
              (println (str "  The code moved what a judgement read, or the design moved under it.\n"
                            "  Run bb nido:review:design — it asks again only what moved — and land\n"
                            "  once it clears."))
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
   `{:base :tip :agenda :laws :routed :owed :unseen :recorded}`, or `{:error}`.

   A claim failing at the change's base already (`impl/base-verdicts!`) is main's and is not owed.
   What the base's ledgers do not answer is asked of a judge only when `asked` names it: `asked` is
   the claims a judge was just asked again about, and `ctx` the judge's (`judge-ctx`). Every other
   verdict is read off the ledgers. `:unseen` says why no review stands for the change
   (`impl/outcome-of`), nil when one does."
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
         :owed   (concat (:judge r) (:judge-just r) (map :id (:fixer r)) (map :id (:agent r)) (:person r))
         :unseen (or (impl/unsearched outcome)
                     (when (seq (:gaps outcome))
                       (str "its review found claims the design is missing: "
                            (str/join "; " (map :statement (:gaps outcome))))))}))))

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
   each of those refuses, even one another review has cleared since. A fabric law the change breaks that main did not is printed as a note
   (`law-notes`), never a refusal."
  [{:keys [error base tip agenda laws routed owed unseen] :as reading} asked {:keys [recorded unanswered]}]
  (if error
    (unreadable-fabric error)
    (do (law-notes laws)
        (note-elsewhere! tip (concat (:at-stake routed) (:arguments agenda) owed) base
                         (concat recorded (:recorded reading)))
        (if (and (:clear? routed) (nil? unseen) (empty? unanswered))
          (do (println (str "land:check ok · the fabric holds every claim this change put at stake ("
                            (count (:at-stake routed)) " — " (count (:pre-existing routed)) " failing on main already)"
                            " on this tree"))
              0)
          (do (println (str "land:check REFUSED · what this change put at stake is not clear on this tree"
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
   judge's own budget (30m), since a landing may hold the test slot meanwhile."
  (* 30 60 1000))

(defn- judge-ctx
  "What the landing check's judge runs with: the review judge itself, as the project's reviewer, its
   verdicts written to a file of the project's fabric ledger that is this check's own."
  [project ws-id worktree]
  (let [token (subs (str (random-uuid)) 0 8)
        run   (str "land-check-" (System/currentTimeMillis) "-" token)]
    {:project project :ws-id ws-id :worktree worktree :run run :token token :judge envision/judge!
     :dir      (str (fs/path (rf/project-fabric-dir project) "review" run))
     :reviewer (review-launch/reviewer-for nil (:reviewer (project/get-project (name project))))}))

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
                       (max (implementation-verdict change asked answer)
                            (if stage (envisioned-verdict design stage) 0)))]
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
   Only what a check would ask of a judge is left unasked then (`claims-check`).

   A question the core did not answer — whose worktree this is among them — refuses too: nothing it
   would have held the change to was read.

   The files checked are `:cwd`'s; the workstream they are held to is `:ws-cwd`'s, which is
   `:cwd` unless a landing names the worktree it lands for while checking the tree it pushes.

   Given `:elsewhere <file>`, a check that passes writes there, as EDN, which objections to come
   cannot turn it into a refusal (`left-by`, read by `excused?`) — none when it read no fabric."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        given (or (some-> (:cwd opts) str) (System/getProperty "user.dir"))
        files (or (lifecycle/worktree-from-cwd given) given)
        ws    (if-let [w (some-> (:ws-cwd opts) str)] (or (lifecycle/worktree-from-cwd w) w) files)]
    (binding [*elsewhere* (atom [])]
      (let [answers (mapv #(asked % files ws) [standing-check structure-check slice-check])
            ;; last, since it may ask a judge, which is worth nothing where another check refuses
            answers (conj answers (asked #(claims-check %1 %2 (every? #{0} answers)) files ws))
            code    (apply max (unasked-refusal answers) (filter int? answers))]
        (when-let [f (and (zero? code) (some-> (:elsewhere opts) str not-empty))]
          (spit f (pr-str (left-by @*elsewhere*))))
        code))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  cmd
  "bb entry point: exits non-zero on a refusal, so a recipe that runs it before
   the push stops there without anyone having to read the output. A core restarting under it is
   waited out: another landing's upgrade is no refusal of this one."
  [& args]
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
   commit, so a re-run is answered rather than repeated. Said and not thrown when the core is not
   running: the work records above are written either way."
  [project ws-id tip outcome]
  (try
    (when-not (work/core-merged! project ws-id tip outcome)
      (println "land:record · the core did not close the workstream"))
    (catch Exception e
      (println (str "land:record · the core was not told of the merge (" (ex-message e) ")")))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :int]}
  record
  "Record the landing of `:commit`, else the worktree's tip, once origin's main holds it: close the
   workstream, then append a :merged naming that commit and the design that stands. Returns an exit
   code. `land` names the commit its gate pushed, which is a copy of the worktree's revision rather
   than the revision itself.

   The landing recipe's step after `jj git push -b main`. It records nothing it cannot see landed —
   a tip origin's main does not hold, or a newest design that does not stand — and a re-run
   completes what an earlier run left undone: a closed workstream is not closed again, and the
   append goes through `append-entry-once!` keyed on the commit, so one landing is on the ledger
   once however often this runs.

   A workstream with no design is recorded, and its :merged cites none — `land:check` lets that
   branch land, so refusing to record it would strand a landing already on main.

   The :merged is appended BEFORE the close and only then: best-effort, so a failed append leaves
   no record and the close still happens, and a re-run that finds the workstream already closed
   writes nothing. The close is the landing's record for a phase gate, and appending first is
   what keeps a landing's :merged ahead of the gate that opens the next phase."
  [& args]
  ;; an all-digit id, or one like 1e11…, reads as a number and would name another commit
  (let [[_ opts] (task-args/split-args args #{:commit})
        given    (or (:cwd opts) (System/getProperty "user.dir"))
        cwd      (or (lifecycle/worktree-from-cwd given) given)
        [project ws-id] (rcwd/project+ws-from-cwd cwd)]
    (if-not ws-id
      (if-let [why (owner-unread cwd)]
        (unrecorded (str "the workstream that owns " cwd " could not be read: " why)
                    "bring the core back — bb nido:core:status says whether it serves — then run this again")
        (unrecorded (str cwd " belongs to no nido session, so there is no workstream to record a landing on")
                    "run it from the worktree of the session whose work landed"))
      (let [fetched (jj/fetch-origin! cwd)
            ;; The worktree's own tip: the nearest change at or below @ that carries content, since
            ;; a push leaves an empty working copy on top of what it pushed.
            tip    (or (:commit opts)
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
          (let [title  (str/trim (or (:out (jj/jj! cwd "log" "-r" tip "--no-graph" "-T" "description.first_line()")) ""))
                slug   (origin-slug cwd)
                landing {:format :merged
                         :commit tip
                         :url    (if slug (str "https://github.com/" slug "/commit/" tip) tip)
                         :title  title}]
            (try
              (let [w (cws/read-ws project ws-id)]
                (if (cws/closure w)
                  (do (println (str "land:record ok · " ws-id " was already closed; a landing is recorded"
                                    " only before its close, so nothing was written"))
                      0)
                  (let [result  (try (cws/append-entry-once! project ws-id {:kind :merged}
                                                             (pr-str (cond-> landing design (assoc :design {:seq (:seq design)})))
                                                             #(= tip (:commit %)))
                                     (catch Exception e
                                       (println (str "land:record · the :merged could not be appended ("
                                                     (ex-message e) "); closing anyway"))
                                       nil))
                        outcome (phase/landing-outcome design (:entries (cws/read-ws project ws-id)))]
                    ;; The core hears the merge first: the :between-phases close is what lets the
                    ;; next phase open a unit, and the core must not take that one for this landing's.
                    ;; A project whose design nido holds takes the landed design's delta into it,
                    ;; for the next change to find (`nido.coordinator.record.fabric`).
                    (when-let [delta (when (and (:envisioned design)
                                                (= :facts (envision/home project (str cwd))))
                                       (not-empty (envision/design-delta project ws-id design)))]
                      (rf/fold-design! project delta)
                      (println (str "land:record · the design nido holds for " project
                                    " now carries this landing's")))
                    (record-merge-in-core! project ws-id tip outcome)
                    (cws/close! project ws-id outcome (when (= :between-phases outcome) (:seq design)))
                    (println (str "land:record ok · " ws-id " is closed "
                                  (name outcome) ", and its landing at "
                                  (subs tip 0 (min 12 (count tip))) " is "
                                  (cond (:appended result) "recorded"
                                        (:existing result) "already on the ledger"
                                        :else              "not recorded")))
                    0)))
              (catch Exception e
                (unrecorded (str "a write failed: " (ex-message e))
                            "repair what it names, then run this again — a re-run completes what this one left undone")))))))))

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
  "The paths conflicted in any commit of `revset`, or nil when none is — never nil when jj cannot
   say."
  [dir revset]
  (let [out (jj-out dir "log" "--no-graph" "-r" (str "(" revset ") & conflicts()")
                   "-T" "change_id.short() ++ \"\\n\"")]
    (if (nil? out)
      "the arc, whose conflicts jj could not read"
      (when-let [c (first (lines out))]
        (or (not-empty (jj-out dir "resolve" "--list" "-r" c)) "the arc")))))

(def ^:private ^:dynamic *hold-env*
  "The test slot's hold-env for the hold the landing runs under (`holding-slot`), handed to its
   inner bb nido:test so that run starts under the landing's hold rather than waiting behind it."
  {})

(defn- run-job!
  "Run `argv` in `dir` with `env` added as a Job of JobType `type` — opened through the job-client
   under the calling Job, else its clutch's operator — its output echoed as it runs; its exit code,
   -1, saying why, when its Job did not run to an exit."
  [type dir env argv]
  (let [r ((jobs/command-runner type) (vec argv) {:dir (str dir) :env env :echo? true
                                                  :timeout-ms (* 2 60 60 1000)})]
    (when-let [e (not-empty (:err r))] (binding [*out* *err*] (print e) (flush)))
    (cond (:exit r)        (:exit r)
          (:timed-out r)   (do (println (str (first argv) " ran out of its budget")) -1)
          :else            (do (println (:message r)) -1))))

(defn- run-tests
  "bb nido:test in `dir`, as a :test-suite Job — narrowed to the test namespaces `tests` when they
   are named, less those that start a real fukan when it is :skip-fukan, the whole suite when nil — acting for this process's clutch (`dir` lies outside its
   home, so it would resolve none from its cwd), under the landing's hold of the test slot; its
   exit code."
  [dir tests]
  (run-job! :test-suite dir (merge (clutch/child-env) *hold-env*)
            (into ["bb" "nido:test"]
                  (cond (= :skip-fukan tests) [":suite" ":own" ":skip-fukan" "true"]
                        tests                 [":namespaces" (pr-str (vec tests))]))))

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
   fukan through, the fabric ledger, those tests themselves, and the files that name the
   dependencies. A change to anything else lands without them, and the nightly suite runs them."
  #"^(src/nido/(review|design)/|src/nido/coordinator/(record/(fabric|standing)|reading/)|test/nido/review/|canvas/vocab/|(deps|bb)\.edn$)")

(defn- needs-fukan?
  "Whether the arc at `tip` in `dir` is tested with a real fukan: it changes one of `fukan-paths`,
   or its paths cannot be listed."
  [dir tip]
  (let [paths (arc-paths dir tip)]
    (or (nil? paths) (boolean (some #(re-find fukan-paths %) paths)))))

(defn- classify
  "The footprint of the arc at `tip` in `dir` (`footprint/footprint`); not Surface-only when its
   paths cannot be listed."
  [dir tip]
  (if-let [paths (arc-paths dir tip)]
    (footprint/footprint (str dir) paths)
    {:surface-only? false :why "jj could not list the paths the arc changes"}))

(defn- elsewhere-file
  "Where the check of a landing's tree at `dir` leaves what `excused?` reads: beside the tree,
   never in it, so it is no part of what is pushed."
  [dir]
  (str dir ".elsewhere.edn"))

(defn- run-check
  "bb nido:land:check as a process in `dir`, over `dir`'s files, held to `ws-cwd`'s workstream; its
   exit code. It acts for this process's clutch, as `run-tests` does, and leaves which objections
   to come cannot turn it in `elsewhere-file`."
  [dir ws-cwd]
  (run-job! :fukan-check dir (clutch/child-env) ["bb" "nido:land:check" ":cwd" (str dir) ":ws-cwd" ws-cwd
                                                 ":elsewhere" (elsewhere-file dir)]))

(defn- take-elsewhere!
  "What the check of the tree at `dir` left in `elsewhere-file` (`left-by`), which is removed: nil
   when it left nothing that can be read — so every objection then has the check run again."
  [dir]
  (let [f (elsewhere-file dir)]
    (try (let [{:keys [elsewhere known recorded] :as left} (edn/read-string (slurp f))]
           (when (and (set? elsewhere) (every? #(or (nil? %) (set? %)) [known recorded])) left))
         (catch Exception _ nil)
         (finally (fs/delete-if-exists f)))))

(defn- landing-workspace!
  "A jj workspace of `cwd`'s repository at origin's main, in a directory of its own: {:name :dir},
   or nil when jj would not make one."
  [cwd]
  (let [dir  (str (fs/path (fs/create-temp-dir {:prefix "nido-land-"}) "tree"))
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
  "Copy the arc origin's main..`rev` onto origin's main, running jj in `dir`; the change ids of the
   copies, or nil when jj refused or the copies it names are not one for each commit of the arc."
  [dir rev]
  (let [arc (some-> (jj-out dir "log" "--no-graph" "-r" (str "main@origin.." rev) "-T" "change_id ++ \"\\n\"")
                    lines count)
        {:keys [exit out err]} (when arc (jj/jj! dir "duplicate" (str "main@origin.." rev) "-d" "main@origin"))
        copies (when (= 0 exit)
                 (vec (keep #(second (re-find #"^Duplicated \S+ as (\S+) " %))
                            (str/split-lines (str out "\n" err)))))]
    (when (and copies (= arc (count copies))) copies)))

(defn- rejoin!
  "Rebase `cwd`'s arc onto origin's main, dropping each commit main's content empties. Returns the
   paths left conflicted, what kept the rebase from running, or nil."
  [cwd]
  (let [{:keys [exit err]} (jj/jj! cwd "rebase" "-b" "@" "-d" "main@origin" "--skip-emptied")]
    (if (zero? exit)
      (conflicted-paths cwd "main@origin..@")
      (str "jj refused the rebase, so the worktree is where it was: " (str/trim (str err))))))

(defn- ledger-check
  "The part of the landing check its workstream's ledger alone answers — whether the design stands
   and a slice may land — read in this process for `cwd`'s workstream: 0, or a refusal's code."
  [cwd]
  (let [ws (or (lifecycle/worktree-from-cwd cwd) cwd)]
    (max (standing-check ws ws) (slice-check ws ws))))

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
   `cwd`, into a refusal: the newest `:outcome` of a review of its change, which a review writes as
   it ends, and the `:objections` in the project's fabric ledger and the workstream's, which it
   writes as it goes. What cannot be read is a value equal to no other, so whoever compares two of
   them (`spoken-since?`) checks again."
  [dir cwd]
  (try
    (let [ws (or (lifecycle/worktree-from-cwd cwd) cwd)]
      (when-let [[project worktree] (coords dir ws)]
        (let [[p ws-id] (owner-of ws)]
          {:outcome    (impl/outcome-of project (str worktree) (impl/change (str worktree)))
           :objections (objections (concat (rf/read-project-records project)
                                           (when ws-id (rf/read-records p ws-id))))})))
    (catch Exception _ (Object.))))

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

(defn- land-copies!
  "Check, test and push the copies `copies` of a landing's arc from workspace `ws`, abandoning them
   on any refusal. `onto` is the commit of origin's main they were copied onto. The check runs
   before the suite, and not at all when it passed these copies' tree already: `checked` is what an
   earlier pass of this landing was checked on, the main it was copied `:onto`, what reviews had
   said then, `:review` (`review-seen`), and what it left, `:elsewhere` (`take-elsewhere!`). An
   outcome, or an objection it does not excuse (`excused?`), recorded since has the check run again
   before the push. `check-only?` stops once the check has passed, testing and pushing nothing.
   {:landed <commit>}, {:checked {:onto :review :elsewhere}} or {:refused :way-out}."
  [cwd {:keys [dir]} copies onto {:keys [check-only? checked]}]
  (let [;; present(): a copy the gate abandoned as empty no longer resolves, and a refusal after
        ;; that abandons what is left.
        set*      (str/join "|" (map #(str "present(" % ")") copies))
        copy-ids  (fn [revset] (some-> (jj-out dir "log" "--no-graph" "-r" revset "-T" "change_id ++ \"\\n\"") lines))
        kept      (copy-ids (str "(" set* ") ~ empty()"))
        ;; A merge copy with nothing beyond its parents' merge is empty by construction, not
        ;; emptied by main: it stays, or its parents would be left as two heads.
        emptied   (copy-ids (str "(" set* ") & (" change/hollow ")"))
        abandon!  (fn [] (jj/jj! dir "abandon" set*))
        refuse    (fn [r] (abandon!) r)
        ;; Over every copy: a merge whose parents conflict is empty and still carries the conflict.
        conflicts (when (seq kept) (conflicted-paths dir set*))
        unreadable {:refused "jj could not read the copies of the change"
                    :way-out "check `jj log` in the worktree, then run it again"}]
    (cond
      (or (nil? kept) (nil? emptied))
      (refuse unreadable)

      (empty? kept)
      (refuse {:refused "origin's main already holds everything the revision changes — there is nothing to land"
               :way-out "make the change first"})

      conflicts
      (refuse {:refused (str "the change conflicts with origin's main: " conflicts)
               :way-out "jj rebase -b @ -d main@origin in the worktree, resolve the conflicts, then run it again"})

      (and (seq emptied) (not (zero? (:exit (jj/jj! dir "abandon" (str/join "|" emptied))))))
      (refuse unreadable)

      :else
      (let [tips    (copy-ids (str "heads(" set* ")"))
            tip     (change/one-commit dir (str "heads(" set* ")"))
            l       (when (and tip (zero? (:exit (jj/jj! dir "new" tip))))
                      (jj-out dir "log" "--no-graph" "-r" "@-" "-T" "commit_id"))]
        (if (or (nil? l) (not= l tip))
          (refuse {:refused (str "the landing's tree could not be built from the copies"
                                 (when (not= 1 (count tips)) (str ": they have " (count tips) " heads, not one")))
                   :way-out "check `jj log` in the worktree, then run it again"})
          (let [fp         (delay (classify dir l))
                run-suite! (fn []
                             (let [full? (needs-fukan? dir l)]
                               (if (:surface-only? @fp)
                                 (step "the arc is Surface-only · running the " (count (:tests @fp))
                                       " test namespaces that reach Surface at " (short-id l))
                                 (step "the arc is not Surface-only (" (:why @fp) ") · running bb nido:test at " (short-id l)
                                       (when-not full? ", less the tests that start a real fukan, which the nightly suite runs")))
                               (run-tests dir (cond (:surface-only? @fp) (:tests @fp)
                                                    (not full?)          :skip-fukan))))
                apart      (atom (:elsewhere checked))
                check!     (fn []
                             (step "running bb nido:land:check at " (short-id l))
                             (let [code (run-check dir cwd)]
                               (reset! apart (take-elsewhere! dir))
                               (zero? code)))
                checked?   (= onto (:onto checked))
                ;; read before the check runs, so what a review says while it does is newer
                review     (if checked? (:review checked) (review-seen dir cwd))
                check-refused {:refused "bb nido:land:check refused the tip" :way-out "clear what it names above, then run it again"}]
            (cond
              (not (or checked? (check!)))
              (refuse check-refused)

              check-only?
              (do (abandon!) {:checked {:onto onto :review review :elsewhere @apart}})

              (not (zero? (run-suite!)))
              (refuse {:refused "bb nido:test is red at the tip" :way-out "fix what it reports; a red landing is a red main for everyone"})

              ;; The check is as old as the wait for the slot and the suite. What the ledger says
              ;; now is asked again, at little cost; the whole check only when a review has ended on
              ;; this change since, or objected to anything the check may rest on.
              (not (zero? (ledger-check cwd)))
              (refuse check-refused)

              (not (or (not (spoken-since? review (review-seen dir cwd) @apart)) (check!)))
              (refuse check-refused)

              :else
              (let [_ (step "pushing main to " (short-id l))
                    {:keys [outcome detail]} (lifecycle/advance-remote! dir "main" l)]
                (if (#{:advanced :already-there} outcome)
                  (do (println (str "land pushed · " l)) (flush)
                      {:landed l :footprint @fp})
                  (refuse {:refused (str "origin did not take the push (" (name outcome) ")" (when detail (str ": " detail)))
                           :way-out "main probably moved: run it again, which lands onto the new main"}))))))))))

(declare gate* gate-held)

(defn- not-the-mothership
  "nil when this process acts for the mothership or the legacy home, else the refusal gate! and
   discharge answer."
  []
  (let [[tag c] (clutch/current)]
    (case tag
      :legacy  nil
      :refused {:refused (:why c)
                :way-out "land from a session of the mothership's nido project"}
      (when-not (:mothership? c)
        {:refused (str "nido lands only from the mothership, and this is clutch " (:name c))
         :way-out "land from a session of the mothership's nido project"}))))

(defn- holding-slot
  "Call `f` holding the machine's test slot for a landing from `cwd`, saying `land · queued for the
   test slot …`, and behind whom, while it waits, with the hold handed to the landing's inner test
   run (`*hold-env*`). The slot is released when `f` returns or throws."
  [cwd f]
  (test-slot/with-slot
    {:workstream (not-empty (System/getenv "NIDO_CORE_WS")) :worktree (str cwd) :command "bb nido:land"}
    {:on-wait (fn [{:keys [ahead place waited-ms]}]
                (step "queued for the test slot"
                      (when ahead
                        (str " behind " (:command ahead) " in " (:worktree ahead)
                             (when-let [w (:workstream ahead)] (str " (" w ")"))
                             " since " (java.time.Instant/ofEpochMilli (:since ahead))))
                      " · place " place " · waited " (quot waited-ms 1000) "s"))}
    (fn [hold]
      (step "holding the test slot")
      (binding [*hold-env* (test-slot/hold-env hold)]
        (f)))))

(defn ^{:malli/schema [:=> [:cat :string [:? :string]] :map]}
  gate!
  "Land one revision on origin's main, or refuse: `rev` when the caller names it, else the
   worktree's tip, read once. Fetch, copy the arc origin's main..rev onto origin's main in a jj
   workspace of the landing's own, drop each copy main's content empties, run bb nido:land:check and
   then bb nido:test as processes in that workspace, push main to the copy of the tip, print
   `land pushed · <commit>`, and forget the workspace. Returns {:landed <commit id> :footprint <its
   classification>} or {:refused <why> :way-out <what to do>}, printing a `land · ` line as each
   step starts.

   The classification is made once, here, over the copy of the tip: the arc's paths against
   origin's main, read against the declared bands (`footprint/footprint`). A Surface-only arc runs
   only the test namespaces that reach Surface; every other runs the whole suite, less the tests
   that start a real fukan when it changes nothing they exercise (`needs-fukan?`). It is carried on
   the result, for what follows the push.

   Refuses before pushing on anything it cannot show: nothing unlanded, a tip with no description,
   a copy that conflicts with main, copies jj cannot read or build into one tip, a red test run, a
   refused check, or a push origin rejects. A refusal abandons the copies; the revision and every
   commit a workspace stands on are left as they were, so an edit made in the worktree while this
   runs is never tested and never pushed.

   Only a landing whose caller named no revision moves the worktree afterwards: once origin's main
   holds the landing it rebases the worktree's arc onto it, dropping what main's content empties,
   so a later landing from it does not carry this one again. It records nothing: what a landing is
   recorded on is the caller's.

   Before anything else it refuses unless the clutch it runs for is the mothership — or the legacy
   home on a machine not yet adopted — which alone holds the nido project and lands nido's main.
   Then it goes over the arc twice. First without the machine's test slot: it copies the arc, runs
   bb nido:land:check and abandons the copies, so a landing the check refuses neither waits for the
   slot nor runs a suite. Then it takes the slot (`holding-slot`), waiting its turn behind any suite
   or landing that holds it, and holds it until origin has answered its push or it refuses: it
   fetches and copies again, checks again only when main moved since or, before its push, when a
   review has said something new, and runs bb nido:test under that hold. No other landing
   on the machine pushes main between that fetch and its push. What the caller does after —
   recording the landing, putting the services onto it — runs with the slot released."
  ([cwd] (or (not-the-mothership) (gate-held cwd nil)))
  ([cwd rev] (or (not-the-mothership) (gate-held cwd rev))))

(defn- gate-held
  [cwd rev]
  ;; The target is read before the first `land ·` line — a wait for the slot prints one — so
  ;; nothing written after it reaches the arc.
  (let [target (change/one-commit cwd (or rev (change/tip-of "@")))
        {:keys [checked] :as early} (gate* cwd rev target {:check-only? true})]
    (if checked
      (holding-slot cwd #(gate* cwd rev target {:checked checked}))
      early)))

(defn- gate*
  "One pass of the gate over `target`, from its fetch on, as `opts` narrows it (`land-copies!`)."
  [cwd rev target opts]
   (let [named?  (some? rev)
         _       (step "fetching origin")
         fetched (jj/fetch-origin! cwd)]
     (cond
       (not (zero? (:exit fetched)))
       {:refused (str "origin could not be fetched: " (:err fetched)) :way-out "check the network, then run it again"}

       (nil? target)
       {:refused (str "the revision to land could not be read" (when named? (str ": " rev)))
        :way-out "check `jj log` in the worktree"}

       (resolve-rev cwd (str target " & ::main@origin"))
       {:refused "origin's main already holds the worktree's tip — there is nothing to land"
        :way-out "make the change first"}

       (str/blank? (jj-out cwd "log" "-r" target "--no-graph" "-T" "description"))
       {:refused "the change has no description, so it would land unnamed"
        :way-out "describe it — jj describe -r <change> -m '<what it does>' — then run it again"}

       :else
       (if-let [ws (landing-workspace! cwd)]
         (try
           (step "copying " (short-id target) " onto origin's main")
           (let [onto   (resolve-rev (:dir ws) "main@origin")
                 copies (when onto (duplicate! (:dir ws) target))
                 result (if (seq copies)
                          (land-copies! cwd ws copies onto opts)
                          {:refused "the change could not be copied onto origin's main"
                           :way-out "check `jj log` in the worktree, then run it again"})]
             (if (and (:landed result) (not named?))
               (do (step "bringing the worktree onto origin's main")
                   (if-let [paths (rejoin! cwd)]
                     (do (println (str "land · the worktree is not cleanly on main: " paths))
                         (assoc result :conflicted paths))
                     result))
               result))
           (finally (forget-workspace! cwd ws)))
         {:refused "a workspace for the landing could not be made"
          :way-out "check `jj workspace list` in the worktree, then run it again"}))))

(defn- mothership-checkout
  "The checkout the mothership's projects registry names as the nido project's :directory — the one
   its core's releases are installed from — or nil when it names none."
  []
  (some-> (get (config/read-projects) "nido") :directory str))

(def ^:private restart-by-hand
  "jj rebase -b @ -d main@origin in the nido project's checkout, then bb nido:core:upgrade there")

(defn- rebase-checkout!
  "Rebase `checkout` onto origin's main through `jj/rebase-onto-main!`: nil once it holds `landed`
   cleanly, else {:failed :way-out} with the rebase undone, or its why saying it was NOT undone,
   so nothing is upgraded."
  [checkout landed]
  (when-let [why (:failed (jj/rebase-onto-main! checkout landed))]
    {:failed  (str why ", so nothing is upgraded")
     :way-out (str "resolve it by hand: " restart-by-hand)}))

(defn- not-upgradable
  "nil when the mothership's core can be put onto a landing from `checkout`, else why not as
   {:skipped :way-out}: this process acts for another clutch, whose services a landing never
   touches, the registry names no checkout, or the core is not installed under a supervisor."
  [checkout]
  (cond
    (not-the-mothership)
    {:skipped (str (:refused (not-the-mothership)) ", so nothing was upgraded")
     :way-out "bb nido:core:upgrade in this clutch puts its own services onto a new release"}

    (nil? checkout)
    {:skipped "the mothership's registry names no checkout for the nido project, so nothing was upgraded"
     :way-out "bb nido:project:add nido <checkout> in the mothership"}

    (not (:installed? (sup/with-service :core sup/status)))
    {:skipped "the mothership's core is not installed under a supervisor, so nothing was upgraded"
     :way-out (str "bb nido:core:install in " checkout)}))

(defn- lock-refusal
  "`r`, what a step run under the clutch's upgrade lock answered — or, when the lock refused it
   because another process holds it, the step's failure: it rebased and upgraded nothing, and says
   which process holds the lock."
  [r]
  (if (and (map? r) (contains? r :held-by) (:refused r))
    {:failed  (str (:refused r) ", so the checkout was not rebased and nothing was upgraded")
     :way-out (str "once it has finished: " restart-by-hand)}
    r))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  restart-daemon!
  "Put the mothership's core, intake host and dashboard on the code that landed at `landed`: rebase
   the checkout the mothership's projects registry names as the nido project's :directory onto
   origin's main, then upgrade the mothership's core from it (`nido:core:upgrade`, run as a child
   whose NIDO_HOME is the mothership's home), which restarts the other two once the new release
   serves. The upgrade points the dashboard's own release link at the new release with current,
   so it also brings back onto one release a dashboard an earlier Surface-only landing moved alone
   (`move-dashboard!`). No other clutch's unit is touched: each takes a new release only when its
   own nido:core:upgrade is run. Returns {:upgraded <commit>}, {:skipped <why>} or {:failed <why>},
   each with the way out when there is one.

   A rebase that fails, conflicts or leaves the checkout without the landing is undone (or said not
   to be) and upgrades nothing — a release copied from a conflicted tree carries conflict markers. The restart ends every turn the
   core runs: the new release records each one's outcome at start.

   It holds the clutch's upgrade lock from before the rebase through the upgrade, which runs under
   the hold handed down to it; while another process holds the lock — a person's update, a
   hand-run upgrade — it rebases and upgrades nothing and says which process holds it."
  [landed]
  (let [checkout (mothership-checkout)]
    (or (not-upgradable checkout)
        (lock-refusal
         (release/with-upgrade-lock
          (release/paths)
          #(or (rebase-checkout! checkout landed)
              (let [{:keys [exit out err]} (launch/sh! {:dir checkout :env (clutch/child-env)
                                                        :timeout-ms (* 30 60 1000)}
                                                       "bb" "--config" (str checkout "/bb.edn") "nido:core:upgrade")]
          (if (zero? exit)
            {:upgraded landed}
            {:failed (str "the core upgrade refused: " (str/trim (str out err)))
             :way-out "the previous release still serves; fix the cause, then bb nido:core:upgrade in the checkout"}))))))))

(defn- move-dashboard!
  "The step after a pushed Surface-only landing: rebase the checkout the mothership's projects
   registry names as the nido project's :directory onto origin's main, as `restart-daemon!` does,
   then move the mothership's dashboard alone onto the landed tree from it (`nido:core:upgrade
   :only dashboard`, run as a child whose NIDO_HOME is the mothership's home): it installs the
   checkout as a new release, points the dashboard's own link at it and restarts the dashboard
   alone, keeping it there only once it serves and otherwise putting it back on the release it
   ran. The core and the intake host keep running on core/current, which is left as it was.
   Returns {:dashboard-moved <commit>}, {:skipped <why>} or {:failed <why>}, each with the way out
   when there is one. Holds the clutch's upgrade lock from before the rebase through the move, as
   `restart-daemon!` does."
  [landed]
  (let [checkout (mothership-checkout)]
    (or (not-upgradable checkout)
        (lock-refusal
         (release/with-upgrade-lock
          (release/paths)
          #(or (rebase-checkout! checkout landed)
               (let [{:keys [exit out err]} (launch/sh! {:dir checkout :env (clutch/child-env)
                                                         :timeout-ms (* 30 60 1000)}
                                                        "bb" "--config" (str checkout "/bb.edn")
                                                        "nido:core:upgrade" ":only" "dashboard")]
                 (if (zero? exit)
                   {:dashboard-moved landed}
                   {:failed  (str "the dashboard was not moved: " (str/trim (str out err)))
                    :way-out (str "the core still serves; fix the cause, then bb nido:core:upgrade :only dashboard in "
                                  checkout)}))))))))

(defn- after-push!
  "What follows a push, by the footprint the gate carried: the dashboard's move onto a release of
   its own for a Surface-only arc (`move-dashboard!`), the core upgrade for every other
   (`restart-daemon!`)."
  [landed {:keys [surface-only?]}]
  (if surface-only?
    (move-dashboard! landed)
    (restart-daemon! landed)))

(defn- report-restart!
  "Print the landing's one `land · ` line about what followed the push and return the exit code it
   adds: only a failure is one. The landing itself stands either way."
  [{:keys [dashboard-moved upgraded skipped failed way-out]}]
  (cond
    dashboard-moved (do (println (str "land · dashboard moved onto " (short-id dashboard-moved) " · core not upgraded")) 0)
    upgraded        (do (println (str "land · core upgraded onto " (short-id upgraded))) 0)
    skipped         (do (println (str "land · core not upgraded · " skipped "\n  " way-out)) 0)
    :else           (do (println (str "land · core not upgraded · FAILED · " failed "\n  " way-out)) 1)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :int]}
  land
  "bb nido:land — land a revision on nido's main through the gate (`gate!`): `:rev` when given,
   else the worktree's tip read once. Record the commit the gate landed on the worktree's
   workstream (`record`), then put the services on it by what the gate classified: a Surface-only
   arc moves the dashboard alone onto a release of its own (`move-dashboard!`), the core and the
   intake host left running on theirs, and every other upgrades the core, which puts all three on
   one release (`restart-daemon!`). No option skips that step: a landing nido's services are not put onto
   changes nothing they do. A worktree no workstream owns lands unrecorded, and says so. Returns
   an exit code: non-zero, naming the way out, whenever nothing was pushed, a pushed landing could
   not be recorded, or the upgrade or the dashboard's move was refused. The step follows any push, recorded or not."
  [& args]
  ;; :rev verbatim: EDN reads a hex commit id such as 59e79580 as a number (Infinity)
  (let [[_ opts] (task-args/split-args args #{:rev})
        given (or (some-> (:cwd opts) str) (System/getProperty "user.dir"))
        cwd   (or (lifecycle/worktree-from-cwd given) given)
        {:keys [landed refused way-out footprint]} (if-let [r (some-> (:rev opts) str)] (gate! cwd r) (gate! cwd))
        restart (fn [code]
                  ;; Even when the record failed: main holds the landing, so the services are put onto it too.
                  (max code (report-restart! (lock-refusal (release/with-upgrade-lock
                                                            (release/paths) #(after-push! landed footprint))))))]
    (cond
      refused
      (do (println (str "land REFUSED · " refused))
          (println (str "\nHow to clear it:\n  " way-out))
          1)

      ;; an owner that could not be read is `record`'s to refuse, not a worktree none owns
      (and (nil? (second (rcwd/project+ws-from-cwd cwd))) (nil? (owner-unread cwd)))
      (do (println (str "land ok · " (short-id landed) " is on origin's main · no workstream owns "
                        cwd ", so no landing is recorded"))
          (restart 0))

      :else
      (let [code (record ":cwd" cwd ":commit" landed)]
        (when (zero? code) (println (str "land ok · " (short-id landed) " is on origin's main")))
        (restart code)))))

(defn- in-landing-job?
  "Whether this process is already the :landing Job a landing opened (`as-landing-job` marks the
   Job's process with NIDO_LANDING_JOB). Every process the landing starts inherits the mark — its
   test suite included — so a test of `land-cmd` must not read it from its environment."
  []
  (some? (System/getenv "NIDO_LANDING_JOB")))

(defn- as-landing-job
  "This landing, `args`, run as the :landing Job it is when this process runs as none: bb nido:land
   again, under this process's bb config and in its directory, as a Job opened through the
   job-client under its clutch's operator, its output echoed as it runs [jobs-by-type] — so every
   Job the landing opens (its test suite, its check) is opened under it. Its exit code, -1 saying
   why when its Job did not run to an exit; nil when this process is that Job's already."
  [args]
  (when-not (in-landing-job?)
    (let [cfg (System/getProperty "babashka.config")
          r   ((jobs/command-runner :landing)
               (-> ["bb"] (into (when cfg ["--config" cfg])) (conj "nido:land") (into (map str) args))
               {:dir (System/getProperty "user.dir") :env {"NIDO_LANDING_JOB" "1"} :echo? true
                :timeout-ms (* 6 60 60 1000)})]
      (when-let [e (not-empty (:err r))] (binding [*out* *err*] (print e) (flush)))
      (cond (:exit r)      (:exit r)
            (:timed-out r) (do (println "land ran out of its budget") -1)
            :else          (do (println (:message r)) -1)))))

(defn- unreviewed
  "Why this landing, `args`, may not start: its worktree's change has no review of it as it is, and
   the one run for it did not end clear (`nido-envision/review-first!`). nil in the landing's own
   Job, for a landing naming a `:rev`, which the worktree need not hold, and in a clutch that lands
   nothing — the gate refuses those itself."
  [args]
  (let [[_ opts] (task-args/split-args args)]
    (when-not (or (in-landing-job?) (:rev opts) (not-the-mothership))
      (nido-envision/review-first! (or (some-> (:cwd opts) str) (System/getProperty "user.dir"))))))

(defn- landing-code
  "The exit code of landing `args`: refused before any Job opens where `unreviewed` says why, else the
   landing's own, run as its Job."
  [args]
  (if-let [{:keys [refused way-out]} (unreviewed args)]
    (do (println (str "land REFUSED · " refused))
        (println (str "\nHow to clear it:\n  " way-out))
        1)
    (or (as-landing-job args) (apply land args))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  land-cmd
  "bb entry point for `land`: the worktree's change is reviewed as it is first (`unreviewed`), before
   the landing takes a place in the merge lane; then it runs as the :landing Job it is
   (`as-landing-job`), waiting out a core restart another landing's upgrade makes under it."
  [& args]
  (let [code (records/awaiting-core-restart #(landing-code args))]
    (when-not (zero? code) (System/exit code))))
