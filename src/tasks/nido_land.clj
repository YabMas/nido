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
   [babashka.http-client :as http]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.standing :as standing]
   [nido.design.check :as design]
   [nido.design.footprint :as footprint]
   [tasks.nido-design :as nido-design]
   [nido.coordinator.record.workstream :as cws]
   [nido.coordinator.daemon.supervisor :as sup]
   [nido.platform.clutch :as clutch]
   [nido.boot.jobs :as jobs]
   [nido.platform.config :as config]
   [nido.platform.launch :as launch]
   [nido.platform.core :as core]
   [nido.platform.test-slot :as test-slot]
   [nido.review.envision :as envision]
   [nido.review.layers :as layers]
   [nido.coordinator.record.fabric :as rf]
   [nido.review.stages :as stages]
   [nido.session.change :as change]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.task-args :as task-args]
   [nido.core.release :as release]
   [nido.platform.jj :as jj]
   [nido.platform.process :as proc]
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
  (if-let [[project ws-id] (stages/project+ws-from-cwd cwd)]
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
    0))

(defn- slice-check
  "Refuse a drain's slice that may not land yet — a slice it rests on has not landed, or its newest
   review under its recipe version did not pass (`cws/slice-unlandable`) — before the push, where
   `nido:land:record`'s append would refuse it only once main held it. Any other workstream passes."
  [_files cwd]
  (let [[project ws-id] (stages/project+ws-from-cwd cwd)
        why (some->> ws-id (cws/read-ws project) (cws/slice-unlandable project))]
    (if why
      (do (println (str "land:check REFUSED · " (name (:reason why))))
          (println (str "  " (:message why)))
          (println "\nHow to clear it:")
          (println (str "  A slice lands from its own session by `bb nido:drain:land :slice " ws-id "`,\n"
                        "  once every slice it rests on has landed and its newest review passed."))
          1)
      0)))

(defn- judged-claims
  "The claims `design` states, in the shape `design/declared-claims` reads them. Empty for a design
   from before the shared model, which states none."
  [design]
  (into {}
        (map (fn [{:keys [id statement about]}]
               [id {:statement (design/claim-text statement) :about (set about)}]))
        (get-in design [:model :claims])))

(defn- held-to
  "`design` as the landing holds it to the declaration. A merged design writes out its whole
   combination, claims it only carries from a baseline included, so it keeps only the claims its
   parent's design — the one it supersedes — and its child's design state, each read the same way.
   Any other design is held to every claim it states.

   Throws when a design it cites cannot be read: holding a merged design to fewer claims than its
   designs state would let a claim nobody declared land."
  [project ws-id design]
  (if-let [{child-ws :ws-id {n :seq} :design} (:merges design)]
    (let [read   (fn [ledger seq-n what]
                   (or (cws/entry-at-seq project ledger seq-n)
                       (throw (ex-info (str "the " what " at entry " seq-n " on " ledger " could not be read")
                                       {:ws-id ledger :seq seq-n}))))
          stated (fn [ledger d] (get-in (held-to project ledger d) [:model :claims]))
          ids    (into #{} (map :id)
                       (concat (stated ws-id (read ws-id (get-in design [:supersedes :seq])
                                                   "design this merged design supersedes"))
                               (stated child-ws (read child-ws n "child design it merges"))))]
      (update-in design [:model :claims] #(filterv (comp ids :id) %)))
    design))

(def ^:private base-revision
  "Where the branch left main: the newest commit both `@` and `main` hold. Main's tip would read a
   claim main reworded after the branch forked as one this branch changed, refusing every branch
   that is not rebased; on a branch rebased onto main the two are the same commit."
  "fork_point(main | @)")

(defn- base-listing
  "The declared elements as they stood where the branch left main, or why they could not be read.

   Only the declaration is the fork point's. The source root it is listed against is the
   worktree's, linked in with the rest of what fukan runs from, and nothing here reads what an
   element pairs with."
  [project worktree]
  (if-let [{:keys [spec-dirs]} (design/design-of project worktree)]
    (if-let [dir (jj/materialize-spec-dirs! worktree base-revision spec-dirs)]
      (try
        (design/elements project dir)
        (finally (fs/delete-tree dir)))
      {:status :undecidable
       :error "no revision where this branch left main could be read for the declared claims"})
    {:status :unmodelled}))

(defn- claim-differences
  "Every way the claims this branch declares and the claims its design states disagree, one line
   each, or empty.

   A claim this branch declares is one new or changed since it left `main`. One carried unchanged
   from an earlier landing is another design's and says nothing about this one — but a claim this design
   states is held to the declaration wherever it came from."
  [judged declared base]
  (let [ours (into {} (remove (fn [[id c]] (= c (get base id)))) declared)]
    (vec
     (concat
      (for [[id _] (sort-by key ours) :when (not (contains? judged id))]
        (str id " — declared on this branch, and no design round judged it"))
      (for [[id j] (sort-by key judged)
            :let [d (get declared id)]
            :when (not= d j)]
        (cond
          (nil? d)
          (str id " — the design states it, and the declaration does not")

          (not= (:statement d) (:statement j))
          (str id " — declared with a statement the design does not make")

          :else
          (str id " — declared about " (str/join ", " (sort (:about d)))
               "; the design's is about " (str/join ", " (sort (:about j))))))))))

(defn- unreadable-claims
  [error]
  (println (str "land:check REFUSED · the declared claims could not be read: " error))
  (println "\nHow to clear it:")
  (println (str "  Nobody could tell whether this branch declares its design's claims, which is\n"
                "  not the same as it doing so. bb nido:design:check reproduces a declaration\n"
                "  fukan cannot read."))
  2)

(defn- envisioned-check
  "Refuse unless the fabric, read on the tree being landed, still clears the workstream's
   envisioned design: nothing routed to the judge or to the workstream's agent, every part's
   obligation live, and no assumption it rests on refuted. The clearance was read on the tree the
   design converged on; code moved since can leave a claim it judged unjudged at what it reads now,
   and this is where that is seen — the same reading the stage made, in either home."
  [project ws-id worktree design]
  (let [intent  (some->> (get-in design [:intent :seq]) (cws/entry-at-seq project ws-id))
        reading (envision/read! project ws-id worktree intent design)]
    (if (not= :read (:status reading))
      (unreadable-claims (:error reading))
      (let [r    (envision/route reading ws-id intent design)
            owed (concat (:judge-truth r) (:judge-form r) (:judge-just r) (map :id (:designer r)))]
        (if (:cleared? r)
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
              1))))))

(defn ^{:malli/schema [:=> [:cat :string] :int]}
  claims-check
  "Refuse unless the claims this branch declares are the claims its design states — by id,
   statement and subjects.

   A third question beside the other two. Standing asks whether the design record still holds and
   structure whether the code obeys the declaration; neither asks whether the declaration carries
   what a round judged. A claim declared and never judged is a design nobody decided, and one judged
   and never declared is a design that did not land — both pass the other checks untouched. A merged
   design is asked only for the claims its parent's and child's designs state (`held-to`).

   The base listing is read only when the branch declares a claim, since only then can one be new."
  [files cwd]
  (if-let [[project worktree] (coords files cwd)]
    (let [[p ws-id] (stages/project+ws-from-cwd cwd)
          design    (when ws-id (landing-design p ws-id))]
     (if (:envisioned design)
      (envisioned-check p ws-id (str worktree) design)
     (let [held      (try {:design (when design (held-to p ws-id design))}
                         (catch clojure.lang.ExceptionInfo e {:error (ex-message e)}))
          judged    (judged-claims (:design held))
          head   (design/elements project worktree)]
      (if-let [error (:error held)]
        (unreadable-claims error)
       (case (:status head)
        :undecidable
        (unreadable-claims (:error head))

        ;; not an empty declaration: a project with no canvas keeps its claims in its records
        ;; alone, and holding them to a declaration it never had would refuse its every landing
        :unmodelled
        (do (println (str "land:check ok · " (design/unmodelled-line project)
                          " — its claims live in its design records alone"))
            0)

        (let [declared (design/declared-claims head)]
          (cond
            (and ws-id (some-> (cws/read-ws p ws-id) standing/deactivated?))
            (do (println "land:check ok · nido's recipe is deactivated here — no design holds its claims") 0)

            (and (empty? declared) (empty? judged))
            (do (println "land:check ok · no claim is declared or judged here") 0)

            :else
            (let [base (if (seq declared) (base-listing project worktree) {:status :unmodelled})]
              (if (= :undecidable (:status base))
                (unreadable-claims (:error base))
                (let [diffs (claim-differences judged declared (design/declared-claims base))]
                  (if (empty? diffs)
                    (do (println (str "land:check ok · the declaration carries the "
                                      (count judged) " claim" (when (not= 1 (count judged)) "s")
                                      " the design states, and no claim it never judged"))
                        0)
                    (do (println (str "land:check REFUSED · the declared claims are not the design's"
                                      (when-let [s (:seq design)] (str " at entry " s))))
                        (doseq [d diffs] (println (str "  " d)))
                        (println "\nHow to clear it:")
                        (println (str "  A claim lives on in canvas/ as a Claim whose name is its id, whose\n"
                                      "  docstring is its statement and whose :reads names its subjects. Declare\n"
                                      "  what the design states — or, if the declaration is right, supersede the\n"
                                      "  design so it states that, and have it decided again."))
                        1))))))))))))
    0))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  check
  "The landing gate: every question, and a refusal from any is a refusal.

   Every check runs even when an earlier one refuses. An agent that has to
   discover its blockers one push at a time will make one trip per blocker.

   The files checked are `:cwd`'s; the workstream they are held to is `:ws-cwd`'s, which is
   `:cwd` unless a landing names the worktree it lands for while checking the tree it pushes."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        given (or (some-> (:cwd opts) str) (System/getProperty "user.dir"))
        files (or (lifecycle/worktree-from-cwd given) given)
        ws    (if-let [w (some-> (:ws-cwd opts) str)] (or (lifecycle/worktree-from-cwd w) w) files)]
    (apply max (mapv #(% files ws) [standing-check structure-check claims-check slice-check]))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  cmd
  "bb entry point: exits non-zero on a refusal, so a recipe that runs it before
   the push stops there without anyone having to read the output."
  [& args]
  (let [code (apply check args)]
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

(defn- record-merge-in-core!
  "Tell the core the landing at `tip` merged `ws-id`'s open units, and close it there; keyed by the
   commit, so a re-run is answered rather than repeated. Said and not thrown when the core is not
   running: the work records above are written either way."
  [project ws-id tip]
  (try
    (when-not (work/core-merged! project ws-id tip)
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
  (let [[_ opts] (task-args/split-args args)
        given    (or (:cwd opts) (System/getProperty "user.dir"))
        cwd      (or (lifecycle/worktree-from-cwd given) given)
        [project ws-id] (stages/project+ws-from-cwd cwd)]
    (if-not ws-id
      (unrecorded (str cwd " belongs to no nido session, so there is no workstream to record a landing on")
                  "run it from the worktree of the session whose work landed")
      (let [fetched (jj/fetch-origin! cwd)
            ;; The worktree's own tip: the nearest change at or below @ that carries content, since
            ;; a push leaves an empty working copy on top of what it pushed.
            tip    (or (some-> (:commit opts) str)
                       (change/one-commit cwd (change/tip-of "@")))
            landed (when tip (layers/resolve-rev cwd (str tip " & ::main@origin")))
            design (landing-design project ws-id)
            st     (when design (standing/of-design project ws-id design))]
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
                    (record-merge-in-core! project ws-id tip)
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
  "bb entry point: exits non-zero when the landing is not recorded, so the recipe's step stops there."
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
  "bb nido:test in `dir`, as a :test-suite Job — narrowed to the test namespaces `tests` when
   given, the whole suite otherwise — acting for this process's clutch (`dir` lies outside its
   home, so it would resolve none from its cwd), under the landing's hold of the test slot; its
   exit code."
  [dir tests]
  (run-job! :test-suite dir (merge (clutch/child-env) *hold-env*)
            (cond-> ["bb" "nido:test"] tests (into [":namespaces" (pr-str (vec tests))]))))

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

(defn- classify
  "The footprint of the arc at `tip` in `dir` (`footprint/footprint`); not Surface-only when its
   paths cannot be listed."
  [dir tip]
  (if-let [paths (arc-paths dir tip)]
    (footprint/footprint (str dir) paths)
    {:surface-only? false :why "jj could not list the paths the arc changes"}))

(defn- run-check
  "bb nido:land:check as a process in `dir`, over `dir`'s files, held to `ws-cwd`'s workstream; its
   exit code. It acts for this process's clutch, as `run-tests` does."
  [dir ws-cwd]
  (run-job! :fukan-check dir (clutch/child-env) ["bb" "nido:land:check" ":cwd" (str dir) ":ws-cwd" ws-cwd]))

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

(defn- land-copies!
  "Test, check and push the copies `copies` of a landing's arc from workspace `ws`, abandoning them
   on any refusal. {:landed <commit>} or {:refused :way-out}."
  [cwd {:keys [dir]} copies]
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
          (let [fp (classify dir l)]
            (if (:surface-only? fp)
              (step "the arc is Surface-only · running the " (count (:tests fp))
                    " test namespaces that reach Surface at " (short-id l))
              (step "the arc is not Surface-only (" (:why fp) ") · running bb nido:test at " (short-id l)))
            (cond
              (not (zero? (run-tests dir (when (:surface-only? fp) (:tests fp)))))
              (refuse {:refused "bb nido:test is red at the tip" :way-out "fix what it reports; a red landing is a red main for everyone"})

              (do (step "running bb nido:land:check") (not (zero? (run-check dir cwd))))
              (refuse {:refused "bb nido:land:check refused the tip" :way-out "clear what it names above, then run it again"})

              :else
              (let [_ (step "pushing main to " (short-id l))
                    {:keys [outcome detail]} (lifecycle/advance-remote! dir "main" l)]
                (if (#{:advanced :already-there} outcome)
                  (do (println (str "land pushed · " l)) (flush)
                      {:landed l :footprint fp})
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
   workspace of the landing's own, drop each copy main's content empties, run bb nido:test and
   bb nido:land:check as processes in that workspace, push main to the copy of the tip, print
   `land pushed · <commit>`, and forget the workspace. Returns {:landed <commit id> :footprint <its
   classification>} or {:refused <why> :way-out <what to do>}, printing a `land · ` line as each
   step starts.

   The classification is made once, here, over the copy of the tip: the arc's paths against
   origin's main, read against the declared bands (`footprint/footprint`). A Surface-only arc runs
   only the test namespaces that reach Surface; every other runs the whole suite. It is carried
   on the result, for what follows the push.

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
   Then, before it fetches, it takes the machine's test slot (`holding-slot`), waiting its turn
   behind any suite or landing that holds it, and holds it until origin has answered its push or it
   refuses; its inner bb nido:test runs under that hold. No other landing on the machine pushes
   main between this one's fetch and its push. What the caller does after — recording the landing,
   putting the services onto it — runs with the slot released."
  ([cwd] (or (not-the-mothership) (gate-held cwd nil)))
  ([cwd rev] (or (not-the-mothership) (gate-held cwd rev))))

(defn- gate-held
  [cwd rev]
  ;; The target is read before the first `land ·` line — a wait for the slot prints one — so
  ;; nothing written after it reaches the arc.
  (let [target (change/one-commit cwd (or rev (change/tip-of "@")))]
    (holding-slot cwd #(gate* cwd rev target))))

(defn- gate*
  [cwd rev target]
   (let [named?  (some? rev)
         _       (step "fetching origin")
         fetched (jj/fetch-origin! cwd)]
     (cond
       (not (zero? (:exit fetched)))
       {:refused (str "origin could not be fetched: " (:err fetched)) :way-out "check the network, then run it again"}

       (nil? target)
       {:refused (str "the revision to land could not be read" (when named? (str ": " rev)))
        :way-out "check `jj log` in the worktree"}

       (layers/resolve-rev cwd (str target " & ::main@origin"))
       {:refused "origin's main already holds the worktree's tip — there is nothing to land"
        :way-out "make the change first"}

       (str/blank? (jj-out cwd "log" "-r" target "--no-graph" "-T" "description"))
       {:refused "the change has no description, so it would land unnamed"
        :way-out "describe it — jj describe -r <change> -m '<what it does>' — then run it again"}

       :else
       (if-let [ws (landing-workspace! cwd)]
         (try
           (step "copying " (short-id target) " onto origin's main")
           (let [copies (duplicate! (:dir ws) target)
                 result (if (seq copies)
                          (land-copies! cwd ws copies)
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
   {:skipped :way-out}: the registry names no checkout, or the core is not installed under a
   supervisor."
  [checkout]
  (cond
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
   serves. No other clutch's unit is touched: each takes a new release only when its own
   nido:core:upgrade is run. Returns {:upgraded <commit>}, {:skipped <why>} or {:failed <why>},
   each with the way out when there is one.

   A rebase that fails, conflicts or leaves the checkout without the landing is undone (or said not
   to be) and upgrades nothing — a release copied from a conflicted tree carries conflict markers. A turn the core
   runs survives the upgrade: the new release takes it back at start.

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

(defn- dashboard-reload-url
  "The dashboard's reload route, on the loopback port this clutch's dashboard serves: its band's
   first, or 8800 in the legacy home. Only the mothership lands, so it is the mothership's."
  []
  (let [[tag c] (clutch/current)]
    (str "http://127.0.0.1:" (if (= :clutch tag) (first (:band c)) 8800) "/_reload")))

(defn- ask-reload!
  "Ask the running dashboard to reload `seeds`: read its pid, then ask it by name.
   {:confirmed [ns …]} only when it answers that every one reloaded; otherwise {:unconfirmed <why>}
   with the :pid it read, when it read one — whatever went wrong, it is the one outcome."
  [seeds]
  (let [pid (try (let [r (http/get (dashboard-reload-url) {:timeout 5000 :throw false})]
                   (when (= 200 (:status r)) (:pid (edn/read-string (:body r)))))
                 (catch Exception _ nil))]
    (if-not (integer? pid)
      {:unconfirmed "the dashboard did not answer with its pid, so no reload was asked"}
      (let [r (try (http/post (dashboard-reload-url)
                              {:headers {"x-nido-reload" "1" "content-type" "application/edn"}
                               :body (pr-str {:namespaces (vec seeds)})
                               :timeout 120000 :throw false})
                   (catch Exception e {:error (or (ex-message e) (str (class e)))}))
            v (try (edn/read-string (str (:body r))) (catch Exception _ nil))]
        (cond
          (and (= 200 (:status r)) (map? v) (vector? (:reloaded v))
               (not (contains? v :failed)) (not (contains? v :refused)))
          {:confirmed (:reloaded v)}

          (:error r) {:unconfirmed (str "the reload request did not complete: " (:error r)) :pid pid}
          (and (map? v) (contains? v :refused))
          {:unconfirmed (str "the dashboard refused the reload"
                             (when-let [n (:refused v)] (str " at " n)) ": " (:why v)) :pid pid}
          (and (map? v) (contains? v :failed))
          {:unconfirmed (str "reloading " (:failed v) " failed: " (:why v)) :pid pid}
          :else {:unconfirmed (str "the dashboard answered " (:status r) ", not a reload") :pid pid})))))

(defn- end-process!
  "End process `pid` and return once it has exited: SIGTERM, then SIGKILL, sent again until it is
   gone."
  [pid]
  (proc/stop-process! pid)
  (loop [n 0]
    (when (proc/process-alive? pid)
      (when (and (pos? n) (zero? (mod n 50)))
        (launch/sh! {:timeout-ms 30000 :out :inherit :err :inherit} "kill" "-9" (str pid)))
      (Thread/sleep 100)
      (recur (inc n)))))

(defn- reload-in-place!
  "The step after a pushed Surface-only landing: rebase the checkout the services load onto
   origin's main, as `restart-daemon!` does, and ask the running dashboard to reload `seeds` there.
   {:reloaded [ns …]} when it confirms — no process restarted, no core upgrade. Any other outcome
   ends the dashboard process it asked and waits for it to exit, then runs `restart-daemon!`, whose
   result it returns with :unconfirmed <why> and :ended <pid>."
  [landed seeds]
  (let [checkout (mothership-checkout)]
    (or (not-upgradable checkout)
        (lock-refusal
         (release/with-upgrade-lock
          (release/paths)
          #(or (rebase-checkout! checkout landed)
              (if (empty? seeds)
                {:reloaded []}
                (let [{:keys [confirmed unconfirmed pid]} (ask-reload! seeds)]
                  (if confirmed
                    {:reloaded confirmed}
                    (do (when pid (end-process! pid))
                        (assoc (restart-daemon! landed) :unconfirmed unconfirmed :ended pid)))))))))))

(defn- after-push!
  "What follows a push, by the footprint the gate carried: the in-place reload for a Surface-only
   arc, the core upgrade for every other."
  [landed {:keys [surface-only? seeds]}]
  (if surface-only?
    (reload-in-place! landed seeds)
    (restart-daemon! landed)))

(defn- report-restart!
  "Print the landing's one `land · ` line about what followed the push and return the exit code it
   adds: only a failure is one. The landing itself stands either way."
  [{:keys [reloaded upgraded skipped failed way-out unconfirmed ended]}]
  (let [prefix (when unconfirmed
                 (str "dashboard reload not confirmed · " unconfirmed
                      (when ended (str " · ended dashboard pid " ended)) " · "))]
    (cond
      reloaded (do (println (str "land · dashboard reloaded in place"
                                 (if (seq reloaded)
                                   (str " (" (count reloaded) " namespaces: " (str/join ", " reloaded) ")")
                                   " (nothing to reload)")
                                 " · core not upgraded"))
                   0)
      upgraded (do (println (str "land · " prefix "core upgraded onto " (short-id upgraded))) 0)
      skipped  (do (println (str "land · " prefix "core not upgraded · " skipped "\n  " way-out)) 0)
      :else    (do (println (str "land · " prefix "core not upgraded · FAILED · " failed "\n  " way-out)) 1))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :int]}
  land
  "bb nido:land — land a revision on nido's main through the gate (`gate!`): `:rev` when given,
   else the worktree's tip read once. Record the commit the gate landed on the worktree's
   workstream (`record`), then put the services on it by what the gate classified: a Surface-only
   arc is reloaded in place in the running dashboard, and every other — or a reload the dashboard
   does not confirm, once the dashboard it asked has exited — upgrades the core
   (`restart-daemon!`). No option skips that step: a landing nido's services are not put onto
   changes nothing they do. A worktree no workstream owns lands unrecorded, and says so. Returns
   an exit code: non-zero, naming the way out, whenever nothing was pushed, a pushed landing could
   not be recorded, or the upgrade was refused. The step follows any push, recorded or not."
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

      (nil? (second (stages/project+ws-from-cwd cwd)))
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

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  land-cmd
  "bb entry point for `land`: run as the :landing Job it is (`as-landing-job`)."
  [& args]
  (let [code (or (as-landing-job args) (apply land args))]
    (when-not (zero? code) (System/exit code))))
