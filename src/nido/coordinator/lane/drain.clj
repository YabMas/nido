(ns nido.coordinator.lane.drain
  "A drain's life: who may ask for each of its appends, how a slice starts and what its session is
   told, what the coordinator is told when it starts, when it is woken, and how a slice lands.

   WHO ASKS IS CHECKED HERE; WHAT THE ASK CITES IS CHECKED IN record-drain. The coordinator's levers
   — plan, withdraw, clear, return, dispose, answer a misfit, propose a recipe — are refused from any
   session but the drain's conductor (:not-the-coordinator). A misfit is refused from any session
   but one of a slice of that drain (:not-a-slice). The person's acts — start a drain, approve or
   reject a recipe, land a slice, close the drain — are refused from the coordinator's and every slice's
   turns by the commit gate, which reads their tasks as a person's; this namespace does not try to
   tell a person from a turn on its own.

   ONE COORDINATOR. The drain workstream's conductor — a core turn on the drain with no unit — is
   its coordinator; a slice is a unit of its own workstream, and its turns' ends reach its drain's
   coordinator through the core.

   THE CORE IS REACHED THROUGH `core`, a map the work plane supplies, since this lane may not reach
   the work plane that calls it: {:state (fn [project ws-id]) the core's state of a workstream or
   nil, :notice! (fn [project ws-id key text]) a notice to its conductor whose id is `key`,
   :note-claim! (fn [project ws-id note]) how the drain's waiting claim was found to stand on main,
   :open-slice! (fn [project slice-id unit brief]) the slice's unit opened with `brief` as its first
   turn, :grant! (fn [project slice-id by key]) the :merge grant given on the slice by `by` (\"person\"
   or \"nido\"), :spend! (fn [project slice-id key & [by]]) the slice's held :merge grant spent, only
   while `by` gave it where one is named — each
   keyed by `key` when one is given, so the same request asked again is answered with what the core
   recorded under it, and each answering the core's outcome — and :close! (fn [project ws-id & [outcome]])
   the workstream closed in the core, as `outcome` where one is named, keyed so a retry closes it
   once}.

   WAKES. The coordinator is given a turn on its drain's charter while no recipe is approved or
   proposed, and on each census, landing, failed landing, misfit a slice records, and slice handed
   back — reviewed, or returned and at rest again: a notice to the drain's conductor whose
   id is the event's key, so each is posted once — a notice is nido's, never the person's chat. It
   carries the event; the coordinator brief is read when the turn starts. A wake owes no decision.
   While one has not been heard — not posted, or still in the conductor's inbox — no slice of the
   drain starts: the coordinator plans from what it has seen, and a start must not race what it has
   not.

   RETIRING. Closing a drain closes its workstream in the core, so its conductor runs no more; a
   drain whose ledger is closed while the core still holds it open is closed there by the next wakes
   pass.

   LANDING. A slice lands by a merge grant on its workstream — the person's, or nido's on an
   autonomous drain: sibling slices land side by side, and none while a slice it rests on has not
   landed.

   THE MODE. A drain is supervised until the person grants it autonomy under its current recipe
   version (`set-mode!`); approving a newer version lapses it (record-drain's `autonomy`).
   Supervised, landing a slice and closing the drain are the person's. Autonomous, `advance!` — run
   by the intake host's drain pass after `wakes!`, never by a turn — grants the landing of each
   cleared slice the land checks admit, renews such a slice's failed landing up to
   record-drain's cap, and closes the drain once its exit holds.

   THE GRADUATION (D9). The drain's claim stays wanted after it exits; where a generic of a canvas
   drain's claim is computed — a rule answers each instance, not a judge — its exit owes a
   canvas-only commit on main, naming the drain, that replaces the generic with a law. The person's
   close takes it as :graduated, the coordinator records it (`graduate!`), and every close is
   refused until one does; the coordinator is woken to plan it as the drain's last slice. A design
   nido holds carries no rules, so its guard stays judged and its drains owe none."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.walk :as walk]
   [edamame.core :as e]
   [nido.coordinator.lane.establish :as establish-lane]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.establish :as establish]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.coordinator.source.drain :as source-drain]
   [nido.design.check :as design]
   [nido.platform.jj :as jj]
   [nido.platform.launch :as launch]
   [nido.platform.project :as project]
   [nido.platform.shared-tmp :as shared-tmp]
   [nido.session.lifecycle :as lifecycle]))

(defn- refuse! [message reason data]
  (throw (ex-info message (assoc data :reason reason :refused :drain-lane))))

;; ── the project's repository ────────────────────────────────────────────────

(defn- project-dir [project]
  (get-in (project/list-projects) [(name project) :directory]))

(defn- jj-repo?
  "Whether `dir` is a jj repository or any workspace of one (`jj/repo?`)."
  [dir]
  (jj/repo? dir))

(defn- sh
  "Run `argv` in `dir`, answering {:exit :out :err}; never throws on a non-zero exit. Under a
   mutation's deadline: a slice's base is snapshotted and merged through here, not only read."
  [dir argv]
  (launch/sh! {:dir (str dir) :timeout-ms 600000} argv))

(defn- commit-held?
  "Whether the project's repository holds commit `id` — an id or a prefix of one, not a ref name."
  [project id]
  (let [dir (project-dir project)
        r   (sh dir (if (jj-repo? dir)
                      ["jj" "--ignore-working-copy" "log" "--no-graph" "-r" (str id) "-T" "commit_id"]
                      ["git" "rev-parse" "--verify" "--quiet" (str id "^{commit}")]))]
    (and (zero? (:exit r))
         (str/starts-with? (str/trim (:out r)) (str/lower-case (str id))))))

;; ── who is asking ───────────────────────────────────────────────────────────



(defn- turn-ws
  "`ws/turn-ws` with its project as a string, as this lane compares it."
  []
  (some-> (ws/turn-ws) (update 0 name)))

(defn- turn-unit
  "The unit the core turn this process runs in works for, or nil for a conductor turn and outside
   every turn. The core names it in NIDO_CORE_UNIT."
  []
  (System/getenv "NIDO_CORE_UNIT"))

(defn- coordinating?
  "Whether the process runs in drain `drain-id`'s conductor turn — its coordinator: a core turn on
   the drain with no unit."
  [project drain-id]
  (and (= [(name project) drain-id] (turn-ws)) (nil? (turn-unit))))

(defn- slice-calling
  "The slice workstream of drain `drain-id` whose core turn the process runs in, or nil."
  [project drain-id]
  (let [[p ws-id] (turn-ws)
        w (when (= p (name project)) (some->> ws-id (ws/read-ws project)))]
    (when (and w (drain/slice? w) (= drain-id (drain/drain-of w)))
      ws-id)))

(defn- must-coordinate! [project drain-id]
  (when-not (coordinating? project drain-id)
    (refuse! (str "Only " drain-id "'s coordinator — its conductor turn — pulls this lever")
             :not-the-coordinator {:ws-id drain-id})))

;; ── briefs ──────────────────────────────────────────────────────────────────

(defn- bullet-list [xs] (str/join "\n" (map #(str "- " %) xs)))

(defn- recipe-text
  "A recipe body as a brief gives it: its steps, ready gates and standing orders, verbatim."
  [{:keys [steps ready-gates standing-orders]}]
  (str "Steps:\n" (bullet-list steps) "\n\n"
       "Ready gates — every one passes before you hand back ready:\n" (bullet-list ready-gates) "\n\n"
       "Standing orders:\n" (if (seq standing-orders) (bullet-list standing-orders) "- none")))

(defn- moved-destination
  "Where an instance moved off a batch went, as the slice brief names it beside the instance:
   `dest` is its newest destination as `drain/moved-to` reads it — a plan ({:plan n}), :closing or
   :out — and nil names nothing."
  [dest]
  (cond
    (map? dest)        (str " (to plan " (:plan dest) ")")
    (= :closing dest)  " (to the closing batch)"
    (= :out dest)      " (out of every batch)"
    :else              ""))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  slice-brief!
  "Slice `slice-id`'s brief, composed from its drain's current recipe — steps, ready gates and
   standing orders verbatim — and the batch it holds (`drain/batch-held`): exactly its instances,
   each with its generic's statement and its element, and those moved off it named as not the
   slice's, each with its newest destination as `drain/moved-to` reads it. With none moved off the
   brief names no destination. The slice is moved to that recipe
   first (`drain/rebase-slice!`, a :slice-rebased when it ran an older version), and the brief is
   composed from the version the move answers: every brief a slice session is given — at its
   start, a reseat, a recovery or an instruction — is of the version its ledger records. A
   graduation plan's slice (D9) is briefed, beside the same batch and recipe, with the computed
   generics whose graduation claims its batch holds — read off the batch, so the brief never asks
   for work the batch does not assign — replaced with laws in one canvas-only commit naming the
   drain."
  [project slice-id]
  (let [v    (drain/rebase-slice! project slice-id)
        sw   (ws/read-ws project slice-id)
        d    (drain/drain-of sw)
        dw   (ws/read-ws project d)
        plan (first (filter #(= (:plan (drain/slice-birth sw)) (:seq %)) (drain/plans dw)))
        held (drain/batch-held dw plan)
        off  (remove (set held) (:instances plan))
        gens (:generics (drain/newest-census dw))
        held-text (when (seq held)
                    (str (bullet-list (for [i held
                                            :let [[g e] (str/split i #"@" 2)]]
                                        (str i (when e (str " — element " e)) (when-let [doc (get gens g)] (str ": " doc)))))
                         "\n"))
        off-text  (when (seq off)
                    (let [to (drain/moved-to dw)]
                      (str "- moved off this batch by the drain's coordinator: "
                           (str/join ", " (map #(str % (moved-destination (to %))) off))
                           " — not yours\n")))
        recipe (recipe-text (:recipe (ws/entry-at-seq project d v)))]
    (if (:graduation plan)
      (str "You are slice " slice-id " of drain " d ", under its recipe version " v ": its GRADUATION (D9). "
           "Every instance of the drain's claim holds on main. These generics of it are computed — a rule "
           "answers each instance, not a judge — and the drain's exit owes their graduation to laws:\n"
           ;; the generics of the graduation claims its batch holds — never what the drain owes
           ;; now, which a later census or a move may have changed — so brief and batch agree
           (bullet-list (for [c held
                              :let [g (str/replace c #"-graduated$" "")]]
                          (str g (when-let [doc (get gens g)] (str ": " doc)))))
           "\n\nReplace each with a law stating the same over the same role, so a regression refuses a "
           "landing instead of reading due: remove its Generic form, write a (law \"…\" …) whose text is "
           "the generic's statement, word for word, and beside it a (Claim <generic>-graduated \"…\" …) "
           "in the generic's namespace whose statement says that this law enforces, of every element in "
           "the generic's role, what the generic's instances did — quoting the generic's statement. That "
           "claim is your batch: your review judges whether the law really does. The commit is refused as "
           "the graduation without the law and the claim. Land it as ONE commit that changes only the canvas and whose "
           "message names " d ": the drain's coordinator records it as the graduation, and the drain "
           "closes on it. Write no code and no other design. Landing is never yours to start: it is "
           "granted on this slice — by the person, or by nido on an autonomous drain — and then your "
           "conductor directs it.\n\n"
           "Your batch (plan " (:seq plan) " on the drain) holds "
           (if held-text (str "these claims:\n" held-text) "no claim.\n")
           off-text
           "\nThe drain's recipe, verbatim:\n" recipe)
    (str "You are slice " slice-id " of drain " d ", under its recipe version " v ". "
         "The drain's claim is established; your job is to make each instance of your batch hold, "
         "following its recipe — no more — and to write no design of your own. Your review holds "
         "you to exactly these instances.\n\n"
         "Your batch (plan " (:seq plan) " on the drain) — each instance is its generic's claim of "
         "one element, `<generic>@<element>`:\n"
         (or held-text "\n") off-text
         (when (seq (:rests-on plan))
           (str "- rests on plans " (str/join ", " (:rests-on plan)) " (" (name (:start plan)) ")\n"))
         (when (:note plan) (str "- note: " (:note plan) "\n"))
         "\n" recipe "\n\n"
         "When an instance does not fit the recipe, record it — `nido drain:misfit :instance \"…\" :note \"…\"` "
         "from this session — and end your turn: the drain's coordinator answers it. When every ready "
         "gate passes, end your turn saying the slice is ready. Landing is never yours to start: it is "
         "granted on this slice — by the person, or by nido on an autonomous drain — and then your "
         "conductor directs it."))))

(defn- slice-line
  "How the brief says where a slice stands: its position, and — once its review passed and what it
   rests on has landed — what still holds its landing (`pipeline/slice-held`)."
  [project w {:keys [ws-id plan]}]
  (let [at   (try (:at (pipeline/of project ws-id)) (catch Throwable _ :unplaceable))
        held (try (pipeline/slice-held project ws-id) (catch Throwable _ nil))]
    (str ws-id " (plan " plan ") — " (name (or at :unplaceable))
         (when (= :unsettled (:reason held)) (str ", held: " (:message held)))
         (when (source-drain/landed? project ws-id) ", landed")
         (when-let [r (last (drain/standing-returns w ws-id))]
           (str ", returned by you at #" (:seq r) ": " (:note r))))))

(def ^:private position-text
  "How the brief says where a slice taking one of the drain's slots stands on the slice recipe
   (record-drain's `slice-position`) — whose move it waits on. A cleared or landing slice takes one
   only once its landing failed."
  {:slice-landing     "its landing is under way"
   :slice-autonomous  "cleared, its landing failed, nido's to land again"
   :slice-cleared     "cleared, its landing failed, waiting on the person to land it"
   :slice-reviewed    "reviewed, waiting on you to clear it"
   :slice-implemented "implemented, in review"
   :implementing      "building"
   :slice-started     "started"})

(defn- hold-text
  "What the brief says holds an open plan from starting now — source-drain's `plan-holds` reading
   of it, `h` — naming, for the cap, each slice filling it and where it stands."
  [project h]
  (case (:hold h)
    nil          "nothing holds it: nido starts it next"
    :refused     "held: its start was refused — replace or withdraw it"
    :unstartable (str "held: the drain can start no slice — " (:reason h))
    :rests       (str "held: rests on plans " (str/join ", " (:plans h)) ", not yet standing as its start asks")
    :cap         (str "held: the drain's cap of " (:cap h) " is full — "
                      (str/join "; " (for [s (:slices h)
                                           :let [sw (ws/read-ws project s)]]
                                       (str s " " (or (some-> sw (->> (drain/slice-position project)) position-text)
                                                      "unplaceable")))))))

(defn- mode-text
  "What the coordinator brief says of drain mode `m` (record-drain's `autonomy`): who lands a
   slice and closes the drain, and — in either mode — that a recipe is the person's to approve or
   reject and that an escalation reaches them."
  [{:keys [mode version claim lapsed-from]}]
  (str "Mode: "
       (if (= :autonomous mode)
         (str "autonomous on its claim (#" claim "), running recipe version " version
              " — a recipe change the person signs off keeps it so. A slice you clear that passes its checks "
              "is landed by nido — never ask the person to land it — and the drain closes itself "
              "once its exit holds and the graduation of any computed generic is recorded. The exit holds "
              "when its newest census under the current recipe reads zero and names no instance UNBOUND; "
              "the graduation is no part of the exit but what else the close waits for. A slice "
              "whose landing nido requested three times without it landing is the person's to land.")
         (str "supervised" (when lapsed-from (str " — its autonomy on claim #" lapsed-from
                                                  " lapsed when the drain's claim changed"))
              ". Landing a slice and closing the drain are the person's: when one is due, ask the person"
              " — a drain owing a graduation closes on it, recorded or given as :graduated <commit>."))
       " Approving or rejecting a recipe is always the person's, and what you escalate reaches the person."))

(def ^:private lever-verb
  "How the brief prints a lever: the `nido` command of the release the clutch runs, since the
   coordinator's turn runs in the core's workstream directory, which holds no bb.edn of its own,
   and a nido checkout elsewhere may be stale (`nido.core.domain/nido-cli`)."
  "nido")

(defn- claim-text
  "What the brief says of the drain's claim — the claim comes first (D6): approved, waiting on the
   person, or owed, with what owing it asks of the coordinator — and, on a canvas drain whose claim
   has a computed generic, the graduation its exit owes (D9) or the commit that made it."
  [w]
  (let [a (drain/claim-approval w)
        p (drain/pending-claim w)]
    (str (cond
           a    (str "approved (#" (:seq a) ", " (if (:held a) "folded into the held design" (str "landed as " (:commit a))) ")")
           p    "none approved yet"
           :else (str "owed — before any recipe, envision what the drain establishes in its Design stage (/design): "
                      "a :design entry whose :establishes names the holders and whose design states the generic "
                      "the drain makes hold of every player"))
         (when p (str "; #" (:seq p) " waits on the person's approval as design. Ask them, one option reading exactly "
                      "`Approve claim #" (:seq p) "`; once they choose it, run `" lever-verb " drain:claim :project "
                      (name (:project w)) " :drain " (:id w) " :design "
                      (:seq p) "`, with `:commit <sha>` where the project declares its design in a canvas — the "
                      "canvas-only commit naming this drain that landed the claim on main. No other answer approves it"))
         (when-let [owed (seq (drain/graduation-owed w))]
           (str "\nGraduation owed at exit (D9): " (str/join ", " owed) " — computed, so each becomes a law "
                "by a canvas-only commit on main naming the drain, which you plan as the drain's last "
                "slice and record once it lands; the drain does not close until it is"))
         (when-let [g (drain/graduation w)]
           (str "\nGraduated to laws in " (:commit g) ": " (str/join ", " (:generics g)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  coordinator-brief
  "Drain `drain-id`'s coordinator brief, composed from the drain's records — its charter, its
   recipe and pending proposals, its census series, its plans — each open one beside what holds it
   from starting now, source-drain's `plan-holds` under the polling source's cap, the cap naming
   each slice filling it and where that slice stands — its slices and their positions, its
   misfits and residue (due instances neither a started batch nor an open plan holds), and its
   open escalations as record-drain reads them — and, through
   lane-establish's `conclusion-text`, the conclusion of the Establish workstream the charter names
   as having established its pattern, where one did; and the levers it pulls, each printed as the
   `nido` command of the release the clutch runs (`lever-verb`), so it runs from the core's
   workstream directory. The drain's conductor turn is told it when it starts (`nido:drain:brief`), beside the core's own
   rules on asking the person, so it says only what the drain is and which levers it pulls: never
   which tools the turn may act through, nor how an ask is made."
  [project drain-id]
  (let [w   (ws/read-ws project drain-id)
        ch  (drain/charter w)
        cs  (drain/censuses w)
        bl  (drain/open-escalations w)
        ;; each open plan's hold under the cap of the source that polls the drain
        holds   (source-drain/plan-holds project w nil)
        planned (into #{} (mapcat #(drain/batch-held w %)) (drain/open-plans w))]
    (str "You coordinate drain " drain-id " of " (name project) ". You occupy no seat and write no code. "
         "You plan the roll-out slice by slice as the census moves, never once up front; you answer "
         "each slice's turn end with exactly one decision — instructing the slice, by returning it with "
         "what it still owes, or asking the person; you clear ready slices with the residue they leave; you answer misfits. "
         "A wake (the charter while no recipe is approved or proposed, a new census, a landing, a failed "
         "landing) owes no decision.\n\n"
         "Charter: established by " (pr-str (:established-by ch)) "; exit criterion: " (:exit ch) "\n"
         (when-let [t (some->> (get-in ch [:established-by :ws-id]) (establish-lane/conclusion-text project))]
           (str t "\n"))
         "Claim: " (claim-text w) "\n"
         "Recipe: " (if-let [v (drain/version w)]
                      (str "version " v "\n" (recipe-text (:recipe (drain/recipe w)))
                           (when-let [c (get-in (drain/recipe w) [:recipe :counter :command])]
                             (str "\nCounter (no longer read — the census is the drain's reading): " c)))
                      (if (drain/claim-approval w)
                        "none approved yet — propose one, as the method for the approved claim"
                        "none approved yet — none can be proposed before the claim is approved")) "\n"
         "Pending proposals: " (or (seq (map :seq (drain/pending-proposals w))) "none") "\n"
         (when-let [rs (seq (filter #(= :rejected (:standing %)) (drain/proposals w)))]
           (str "Rejected proposals: " (str/join "; " (map #(str "#" (:seq %) " — " (:rejection %)) rs)) "\n"))
         "Census (oldest first): " (if (seq cs)
                                     (str/join ", " (map #(str "#" (:seq %) " v" (:recipe %) " → " (:remaining %)) cs))
                                     "none yet") "\n"
         (when-let [c (drain/newest-census w)]
           (str "Due on main (newest census, #" (:seq c) "): "
                (if (seq (:due c)) (str/join ", " (:due c)) "none") "\n"
                (when (seq (:exempt c))
                  (str "Exempt: " (str/join "; " (map #(str (:instance %) " — " (:why %)) (:exempt c))) "\n"))
                (when (seq (:unbound c))
                  (str "Unbound — left the role while holding, so the drain cannot exit: "
                       (str/join ", " (:unbound c))
                       ". Restate the role so a fix keeps its player, or dispute the instance.\n"))
                (when (seq (:absent c))
                  (str "Absent — held until their element left the code, deleted or renamed, so they hold"
                       " nothing up: " (str/join ", " (:absent c))
                       ". A renamed one is an instance under its new name, due until judged.\n"))))
         "Plans:\n" (if-let [ps (seq (drain/plans w))]
                      (bullet-list (map #(str "#" (:seq %) " " (name (:state %))
                                              ;; a plan nothing can start is named, never listed whole
                                              (when-not (#{:replaced :withdrawn} (:state %))
                                                (str " " (pr-str (drain/batch-held w %))
                                                     (when (seq (:rests-on %)) (str " rests on " (:rests-on %)))))
                                              (when (contains? holds (:seq %))
                                                (str " — " (hold-text project (holds (:seq %))))))
                                        ps))
                      "- none") "\n"
         "Slices:\n" (if-let [ss (seq (drain/slices w))] (bullet-list (map #(slice-line project w %) ss)) "- none") "\n"
         "Open misfits:\n" (if-let [ms (seq (drain/open-misfits w))]
                             (bullet-list (map #(str "#" (:seq %) " " (:slice %) " at " (or (:instance %) (:site %)) ": " (:note %)) ms))
                             "- none") "\n"
         "Residue — due instances no started batch nor open plan holds:\n"
         (if-let [rs (seq (remove planned (drain/unbatched project w)))]
           (let [to (drain/moved-to w)]
             (bullet-list (map #(str % (when-let [t (to %)] (str " (moved " (if (map? t) (str "to plan " (:plan t)) (name t)) ")"))) rs)))
           "- none") "\n"
         "Open escalations: " (if (seq bl) (str/join "; " (map report/blocker-question-text bl)) "none") "\n\n"
         "Your levers, each run as printed:\n"
         "- " lever-verb " drain:propose :reason \"…\" :recipe '{:steps […] :ready-gates […] :standing-orders […]}'\n"
         "- " lever-verb " drain:plan :instances '[…]' :rests-on '[<plan seq> …]' :start on-top|after-landing :census <seq> [:replaces <seq>] [:note \"…\"]"
         " — or :graduation true and no :instances for the graduation a drain owing one plans last\n"
         "- " lever-verb " drain:withdraw :plan <seq> :why \"…\"\n"
         "- " lever-verb " drain:clear :slice <ws-id>\n"
         "- " lever-verb " drain:return :slice <ws-id> :note \"…\""
         " (sends the slice's conductor your words on what it still owes, and withdraws a clearance you gave it; it grants nothing, and is refused while the slice's landing is under way)\n"
         "- " lever-verb " drain:move :instance \"…\" [:from <plan seq>] :to '{:plan <seq>}'|:closing|:out\n"
         "- " lever-verb " drain:graduate :commit <sha> (once the canvas-only commit naming the drain that replaces each computed generic with a law has landed on main)\n"
         "- " lever-verb " drain:answer :misfit <seq> :answer '{:as :moved :move <seq>}' "
         "(or {:as :design-change :design <seq>}, {:as :disputed :rebuttal \"…\"}, {:as :escalated :asks \"<one question, ending in ?>\"}, which asks the person that question about the misfit)\n"
         (mode-text (drain/autonomy w)) "\n\n"
         "This brief was read from the drain's records when your turn started.")))

;; ── the coordinator's levers ────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  propose!
  "The coordinator proposing a recipe, or a change to it. Answers the proposal's seq."
  [project drain-id proposal]
  (must-coordinate! project drain-id)
  (drain/propose-recipe! project drain-id proposal))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  plan!
  "The coordinator planning a slice. Answers the plan's seq."
  [project drain-id plan]
  (must-coordinate! project drain-id)
  (drain/plan-slice! project drain-id plan))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  withdraw!
  "The coordinator withdrawing an open plan."
  [project drain-id plan-seq why]
  (must-coordinate! project drain-id)
  (drain/withdraw-plan! project drain-id plan-seq why))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :workstream/id] :any]}
  clear!
  "The coordinator clearing a slice for landing."
  [project drain-id slice-id]
  (must-coordinate! project drain-id)
  (drain/clear-slice! project drain-id slice-id))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :workstream/id :any] :any]}
  return!
  "The coordinator returning a slice to its own conductor with `note`, what it still owes
   (`drain/return-slice!`). The next wakes pass posts the note to the slice's conductor, which
   starts its next turn whether or not a session of it runs. Answers the :slice-returned seq."
  [project drain-id slice-id note]
  (must-coordinate! project drain-id)
  (drain/return-slice! project drain-id slice-id note))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :any]}
  move!
  "The coordinator moving an instance between batches (`drain/move-instance!`)."
  [project drain-id move]
  (must-coordinate! project drain-id)
  (drain/move-instance! project drain-id move))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  answer-misfit!
  "The coordinator answering an open misfit."
  [project drain-id misfit-seq answer]
  (must-coordinate! project drain-id)
  (drain/answer-misfit! project drain-id misfit-seq answer))

;; ── a slice's misfit ────────────────────────────────────────────────────────

(defn ^{:malli/schema [:function [:=> [:cat :project/id :any] :any] [:=> [:cat :project/id :workstream/id :any] :any]]}
  misfit!
  "A slice's session recording an instance of its batch its recipe does not establish, on its
   drain. Refused from any session but one of a slice of the drain it names — or, given none, of the
   drain its session's slice belongs to. Answers {:drain :misfit}."
  ([project {:keys [instance note]}] (misfit! project nil {:instance instance :note note}))
  ([project drain-id {:keys [instance note]}]
   (let [[p ws-id] (turn-ws)
         own   (when (= p (name project)) (some->> ws-id (ws/read-ws project) drain/drain-of))
         d     (or drain-id own)
         slice (when d (slice-calling project d))]
     (when-not slice
       (refuse! "A misfit is recorded from a turn of a slice of the drain" :not-a-slice {:drain d}))
     {:drain d :misfit (drain/record-misfit! project d {:slice slice :instance instance :note note})})))

;; ── the core's view of a drain ──────────────────────────────────────────────

(defn- has-coordinator?
  "Whether the core holds drain `drain-id` open, so a conductor turn of it can hear a wake."
  [core project drain-id]
  (let [st ((:state core) project drain-id)] (boolean (and st (not (:closed? st))))))

(defn- retire!
  "Close drain `drain-id`'s workstream in the core, through `core`'s keyed close — as `outcome`,
   where one is named — unless the core holds it closed already. Refused (:core-refused) when the
   core does not admit it."
  [core project drain-id & [outcome]]
  (when (has-coordinator? core project drain-id)
    (let [r (if outcome ((:close! core) project drain-id outcome) ((:close! core) project drain-id))]
      (when-not (contains? r :events)
        (when-not (= :workstream-closed (get-in r [:refused :reason]))
          (refuse! (str "The core did not close " drain-id ": " (pr-str (or (:refused r) (:error r))))
                   :core-refused {:ws-id drain-id})))
      r)))

(defn- given-up-in-core?
  "Whether the core holds drain `drain-id` closed by anything but its close on its observed exit,
   which alone closes it there as :done (`close-as!`): a Drop, whatever its ledger says yet."
  [core project drain-id]
  (let [st ((:state core) project drain-id)]
    (boolean (and (:closed? st) (not= :done (:closed-as st))))))

;; ── the person's acts ───────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :project/id :any] :any]}
  start-drain!
  "The person starting a drain from a pattern established elsewhere: refused when the workstream
   (:no-such-workstream) or commit (:no-such-commit) the charter names as having established it is
   not one the project holds, and when a workstream it names is not an Establish workstream whose
   concluded outcome record-establish reads as established (:not-established). Answers its ws-id."
  [project {:keys [established-by] :as charter}]
  (let [{:keys [ws-id commit]} established-by
        w (when ws-id (ws/read-ws project ws-id))]
    (when (and ws-id (nil? w))
      (refuse! (str (name project) " holds no workstream " ws-id) :no-such-workstream {:ws-id ws-id}))
    (when (and w (not= :established (get-in (establish/conclusion w) [:proposal :outcome])))
      (refuse! (str ws-id " did not conclude its pattern established — a drain starts from an "
                    "Establish workstream that did, or from a landed commit")
               :not-established {:ws-id ws-id}))
    (when (and commit (not (commit-held? project commit)))
      (refuse! (str (name project) " holds no commit " commit) :no-such-commit {:commit commit})))
  (drain/start-drain! project charter))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  approve!
  "The person approving a recipe proposal. Answers the new version."
  [project drain-id proposal-seq]
  (drain/approve-recipe! project drain-id proposal-seq))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  reject!
  "The person rejecting recipe proposal `proposal-seq` with their reason. The drain's coordinator
   is woken with the proposal and the reason by the next wakes pass (`wake-events`), once. Answers
   the :recipe-rejected seq."
  [project drain-id proposal-seq reason]
  (when (str/blank? (str reason))
    (refuse! "A rejection gives its reason" :no-reason {:ws-id drain-id}))
  (drain/reject-proposal! project drain-id proposal-seq (str/trim (str reason))))

;; ── the drain's claim ───────────────────────────────────────────────────────

(defn- spec-dirs
  "The directories the project declares its design in — its registry entry's `:design
   :spec-dirs`, `canvas` by convention."
  [project]
  (or (seq (get-in (project/list-projects) [(name project) :design :spec-dirs])) ["canvas"]))

(defn- canvas-project?
  "Whether the project declares its design in a canvas of its own: some spec dir exists in its
   checkout. A project without one has its design held by nido."
  [project]
  (let [dir (project-dir project)]
    (boolean (and dir (some #(fs/directory? (fs/path dir %)) (spec-dirs project))))))

(defn ^{:malli/schema [:=> [:cat [:sequential :string] [:sequential :string] :string :string] [:maybe :string]]}
  canvas-landing-problem
  "Why the commit whose changed `paths` and `message` are given is not the canvas-only landing of
   drain `drain-id`'s claim, or nil when it is: it changes something, only under `spec-dirs`, and
   its message names the drain — so the drain's record can cite it, and a reader of main can find
   the drain from it."
  [paths spec-dirs message drain-id]
  (let [under? (fn [p] (some #(or (= p %) (str/starts-with? p (str % "/"))) spec-dirs))
        beyond (remove under? paths)]
    (cond
      (empty? paths)                       "it changes nothing"
      (seq beyond)                         (str "it changes more than the canvas: " (str/join ", " (take 5 beyond)))
      (not (str/includes? message drain-id)) (str "its message does not name the drain " drain-id))))

(defn- commit-facts
  "`{:on-main? :paths :message}` of commit `id` in the project's repository. Refused (:unread) when
   its paths or its message could not be read, which is not a commit that changes or says nothing."
  [project id]
  (let [dir  (project-dir project)
        jj?  (jj-repo? dir)
        run  #(let [r (sh dir %)] (when (zero? (:exit r)) (:out r)))
        read #(or (run %) (refuse! (str "Commit " id " could not be read") :unread {:commit id}))]
    (if jj?
      {:on-main? (not (str/blank? (run ["jj" "--ignore-working-copy" "log" "--no-graph" "-r"
                                        (str id " & ::main@origin") "-T" "commit_id"])))
       :paths    (vec (remove str/blank? (str/split-lines (read ["jj" "--ignore-working-copy" "diff" "-r" (str id) "--name-only"]))))
       :message  (read ["jj" "--ignore-working-copy" "log" "--no-graph" "-r" (str id) "-T" "description"])}
      {:on-main? (some? (run ["git" "merge-base" "--is-ancestor" (str id) "origin/main"]))
       :paths    (vec (remove str/blank? (str/split-lines (read ["git" "diff-tree" "--no-commit-id" "--name-only" "-r" (str id)]))))
       :message  (read ["git" "log" "-1" "--format=%B" (str id)])})))

(defn- canvas-landing!
  "Refuse `commit` unless it is a canvas-only landing of drain `drain-id` on main, the way the
   claim's landing is checked: held by the project (:no-such-commit), on main (:not-landed), and
   changing only the spec dirs with a message naming the drain (`canvas-landing-problem`; refused
   as `reason`). `what` names what it lands, for the refusal."
  [project drain-id commit what reason]
  (when-not (commit-held? project commit)
    (refuse! (str (name project) " holds no commit " commit) :no-such-commit {:commit commit}))
  (let [{:keys [on-main? paths message]} (commit-facts project commit)]
    (when-not on-main?
      (refuse! (str "Commit " commit " is not on main yet: " what " is taken once it has landed")
               :not-landed {:commit commit}))
    (when-let [why (canvas-landing-problem paths (spec-dirs project) message drain-id)]
      (refuse! (str "Commit " commit " is not " what ": " why) reason {:commit commit}))))

(defn- materialize-canvas!
  "A fresh directory holding the project's spec dirs as they stood at `rev`, beside a link to
   everything else the project's checkout holds, so fukan runs there as it does in the checkout —
   `jj/materialize-tree!` in a jj repository, which records nothing a person is editing there, a
   detached git worktree at `rev` otherwise.
   Answers `{:dir :done!}`, `done!` removing it; nil when the revision names nothing."
  [project rev]
  (let [repo (project-dir project)]
    (if (jj-repo? repo)
      (when-let [d (jj/materialize-tree! repo rev (spec-dirs project))]
        {:dir d :done! #(fs/delete-tree d)})
      (let [d (shared-tmp/create-dir! "nido-graduation-")
            _ (fs/delete-tree d)
            r (sh repo ["git" "worktree" "add" "--detach" d (str rev)])]
        (when (zero? (:exit r))
          {:dir d :done! #(sh repo ["git" "worktree" "remove" "--force" d])})))))

(defn- canvas-forms
  "The top-level forms canvas source `text` holds. Read as forms, since fukan is not asked here.
   Throws when the text does not read."
  [text]
  (e/parse-string-all text {:all true :read-cond :allow :features #{:clj} :auto-resolve name
                            :readers (constantly identity)}))

(defn- generics-in
  "The Generics the canvas source whose top-level forms are `tops` writes, at any depth, as {[owner name] statement}: `owner` the id of
   the element that holds it — the :owner it states, or the element whose form it is written in — and
   `statement` its form without its name, each symbol of either as its full id through the file's
   requires, so neither where it is written nor by what alias changes it."
  [tops]
  (let [element? #(and (seq? %) (symbol? (first %)) (re-find #"^[A-Z]" (name (first %))) (symbol? (second %)))
        ns-form  (first (filter #(and (seq? %) (= 'ns (first %))) tops))
        libs     (for [clause ns-form :when (and (seq? clause) (= :require (first clause)))
                       [lib & {:as opts}] (filter vector? (rest clause))]
                   [(str lib) opts])
        aliases  (into {} (for [[lib opts] libs, a (keep #(get opts %) [:as :as-alias])] [(str a) lib]))
        full     (merge (into {} (for [[lib {:keys [refer]}] libs :when (sequential? refer), n refer] [n (symbol lib (name n))]))
                        (into {} (for [x (filter element? (tree-seq coll? seq tops))]
                                   [(second x) (symbol (str (second ns-form)) (name (second x)))])))
        id       (fn [x] (if-let [q (namespace x)] (symbol (get aliases q q) (name x)) (get full x x)))
        within   (fn within [form holder]
                   (when (coll? form)
                     (let [inner (mapcat #(within % (if (element? form) (str (id (second form))) holder)) form)]
                       (if (and (element? form) (= "Generic" (name (first form))))
                         (let [stated (some #(when (map? %) (:owner %)) form)]
                           (cons [[(if (symbol? stated) (str (id stated)) holder) (name (second form))]
                                  (walk/postwalk #(if (symbol? %) (id %) %) (cons (first form) (nnext form)))]
                                 inner))
                         inner))))]
    (into {} (within tops nil))))

(defn- canvas-generics
  "The Generics the project's whole canvas writes at `rev` (`generics-in`), or nil when a file of it
   holds text that is no Clojure, as it will at every reading. Throws when the revision or a file of
   it could not be fetched, or its forms could not be made out: neither says what it writes."
  [project rev]
  (let [{:keys [dir done!]} (or (materialize-canvas! project rev)
                                (refuse! (str "The canvas at " rev " could not be read") :unread {:commit rev}))]
    (try
      (let [texts (vec (for [spec (spec-dirs project), path (sort (fs/glob (fs/path dir spec) "**.clj"))]
                         (slurp (str path))))]
        (when-let [files (try (mapv canvas-forms texts) (catch Exception _ nil))]
          (into {} (map generics-in) files)))
      (finally (done!)))))

(def ClaimLanding
  "Where a drain's waiting claim stands for approving: `:held`, stated in the design nido holds;
   `:landed`, by the one commit on main that can have landed it; `:several`, more than one can;
   `:missing`, none can, or the design nido holds is given no generic by it; `:unread`, main could
   not be read. :generics are the claim in its own words, known only of a claim held or landed;
   :commits what main holds of it; :why what kept main from being read."
  [:map
   [:standing [:enum :held :landed :several :missing :unread]]
   [:why {:optional true} :string]
   [:commits {:optional true} [:vector :string]]
   [:generics {:optional true} [:vector [:map [:says :string] [:held-by :string]]]]])

(defn- generics-stated
  "The Generics held by one of the elements `holders` names by id that commit `id` writes or changes,
   each `{:says :held-by}`, its statement and its holder's own name: one its canvas holds, whole, and
   its parent's does not, or states otherwise. Stating one is what lands a drain's claim, as against
   any other canvas change naming the drain — another element's Generic, or one that is only moved.
   Empty when it states none; a canvas that is no Clojure, before or after, states nothing. Throws
   when either could not be fetched."
  [project id holders]
  (let [held   (fn [rev] (some->> (canvas-generics project rev) (filter (fn [[[owner]]] (holders owner))) (into {})))
        after  (held id)
        before (when (seq after) (held (if (jj-repo? (project-dir project)) (str "latest(" id "-)") (str id "^"))))]
    (vec (when before
           (for [[[owner _ :as k] statement] (sort-by key after)
                 :when (not= statement (get before k))]
             {:says    (str (first (filter string? statement)))
              :held-by (last (str/split owner #"/"))})))))

(defn- claim-landings
  "The commits on main that can have landed the claim drain `drain-id` holds at :design seq `design`,
   newest first, each `{:commit :generics}` with the generics it states — or {:unread why} when main, or any
   commit on it that may be one, could not be read: canvas-only, naming the drain
   (`canvas-landing-problem`), writing or changing a generic held by an element that :design establishes (`generics-stated`), committed no earlier than
   it was written, and cited by no approval or graduation of the drain already."
  [project drain-id design]
  (let [dir   (project-dir project)
        w     (assoc (ws/read-ws project drain-id) :project project)
        d     (ws/entry-at-seq project drain-id design)
        holds (into #{} (map str) (keys (:establishes d)))
        since (some-> (:at d) str java.time.Instant/parse .getEpochSecond)
        cited (keep :commit (mapcat #(ws/entries-of project drain-id %) [:claim-approved :graduated]))]
    (try
      (let [r (when since
                (sh dir (if (jj-repo? dir)
                          ["jj" "--ignore-working-copy" "log" "--no-graph"
                           "-r" (str "::main@origin & description(substring:" (pr-str (:id w)) ")")
                           "-T" "commit_id ++ \" \" ++ committer.timestamp().format(\"%s\") ++ \"\\n\""]
                          ["git" "log" "--fixed-strings" (str "--grep=" (:id w)) "--format=%H %ct" "origin/main"])))]
        (if-not (and r (zero? (:exit r)))
          {:unread (if r (str "its history: " (or (not-empty (str/trim (str (:err r)))) (str "exit " (:exit r)))) "the claim says no time it was written at")}
          (vec (for [l     (str/split-lines (:out r))
                     :let  [[id at] (str/split (str/trim l) #" ")
                            at      (some-> at parse-long)]
                     :when (and at (<= since at) (not-any? #(str/starts-with? id (str %)) cited))
                     :let  [{:keys [paths message]} (commit-facts project id)
                            stated (when (nil? (canvas-landing-problem paths (spec-dirs project) message drain-id))
                                     (generics-stated project id holds))]
                     :when (seq stated)]
                 {:commit id :generics stated}))))
      (catch Exception e {:unread (or (ex-message e) (str (class e)))}))))

(defn- main-commit
  "The commit the project's main sits on at origin, as its checkout knows it, or nil unread."
  [project]
  (let [dir (project-dir project)
        r   (sh dir (if (jj-repo? dir)
                      ["jj" "--ignore-working-copy" "log" "--no-graph" "-r" "main@origin" "-T" "commit_id"]
                      ["git" "rev-parse" "--verify" "--quiet" "origin/main"]))]
    (when (zero? (:exit r)) (not-empty (str/trim (:out r))))))

(defn- find-landing
  "Where the claim drain `drain-id` holds at :design seq `design` stands now (`ClaimLanding`): the one
   reading a surface shows Approve by (`claim-landing`) and `approve-claim!` takes it by."
  [project drain-id design]
  (if (canvas-project? project)
    (let [found (claim-landings project drain-id design)]
      (cond (map? found)   {:standing :unread :why (:unread found)}
            (empty? found) {:standing :missing}
            (next found)   {:standing :several :commits (mapv :commit found)}
            :else          {:standing :landed :commits [(:commit (first found))] :generics (:generics (first found))}))
    (let [stated (drain/stated-generics (ws/entry-at-seq project drain-id design))]
      (if (seq stated)
        {:standing :held :generics (vec (for [[_ g] stated] {:says (str (:doc g)) :held-by (str (:owner g))}))}
        {:standing :missing}))))

(defonce ^:private !landings
  ;; [project drain design-seq spec-dirs] → {:main commit :landing find-landing's answer}: what main
  ;; held of a waiting claim at the newest main it was looked for on. Main's history and a :design
  ;; entry never change, so the answer stands until main moves; one that could not be read is not kept.
  (atom {}))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :int] :ClaimLanding]}
  claim-landing
  "Whether the claim drain `drain-id` holds at :design seq `design`, waiting on the person, can be
   approved as things stand, and in what words it is stated (`find-landing`): approvable, naming no
   commit, exactly while it stands :held or :landed. A canvas project's is looked for once per main."
  [project drain-id design]
  (if-not (canvas-project? project)
    (find-landing project drain-id design)
    (let [k    [(name project) drain-id design (vec (spec-dirs project))]
          main (main-commit project)
          kept (get @!landings k)]
      (cond
        (nil? main)            {:standing :unread :why "the project's checkout names no main of origin"}
        (= main (:main kept)) (:landing kept)
        :else (let [l (find-landing project drain-id design)]
                (when-not (= :unread (:standing l)) (swap! !landings assoc k {:main main :landing l}))
                l)))))

;; ── what main holds of a waiting claim, noted ────────────────────────────────

(def ^:private fetch-ms
  "The longest a fetch made to look for a claim may take."
  60000)

(defn- main-holds?
  "Whether the project's main, as its checkout knows it, holds `commit`."
  [project commit]
  (let [dir (project-dir project)
        r   (sh dir (if (jj-repo? dir)
                      ["jj" "--ignore-working-copy" "log" "--no-graph" "-r" (str "present(" commit ") & ::main@origin") "-T" "commit_id"]
                      ["git" "merge-base" "--is-ancestor" commit "origin/main"]))]
    (and (zero? (:exit r)) (or (not (jj-repo? dir)) (not (str/blank? (:out r)))))))

(defn- fetch-failure
  "Fetch origin in the project's checkout, touching nothing being edited there: nil, or why it failed."
  [project]
  (let [dir (project-dir project)
        r   (if (jj-repo? dir)
              (jj/fetch-origin! dir {:ignore-working-copy? true :timeout-ms fetch-ms})
              (launch/sh! {:dir (str dir) :timeout-ms fetch-ms} ["git" "fetch" "origin"]))]
    (when-not (zero? (:exit r))
      (str "origin could not be fetched: " (or (not-empty (str/trim (str (:err r)))) (str "exit " (:exit r)))))))

(defn- found-on-main
  "How the claim drain `drain-id` holds at :design seq `design` stands, as the core keeps it: what
   `find-landing` answers, with the :main it was read at in a canvas project, or :unread with :why.
   `tip` is the commit origin's main was last seen at, nil while unknown: it is fetched where the
   checkout's main does not hold it, and where that fails the claim is unread at it, never answered
   from the main before it."
  [project drain-id design tip]
  (try
    (if-not (canvas-project? project)
      (find-landing project drain-id design)
      (let [failed (when (and tip (not (main-holds? project tip))) (fetch-failure project))
            main   (when-not failed (main-commit project))]
        (cond
          failed      {:standing :unread :main tip :why failed}
          (nil? main) {:standing :unread :main tip :why "the project's checkout names no main of origin"}
          :else       (let [l (find-landing project drain-id design)]
                        (cond-> (assoc l :main main)
                          (= :unread (:standing l)) (update :why #(str "main, or a commit on it that may be the claim's, could not be read: " %)))))))
    (catch Exception e {:standing :unread :main tip :why (or (ex-message e) (str (class e)))})))

(def ^:private first-wait-ms "How long after a claim could not be read it is looked for again, at first." 60000)
(def ^:private longest-wait-ms "The longest such wait, which each failure doubles up to." (* 30 60000))

(defonce ^:private !looked
  ;; {project {[drain design-seq] {:tip :wait :retry-at}}}: the main each waiting claim was last looked
  ;; for on by this process, and while it could not be read when it is looked for again. Empty as a
  ;; process starts, so each is looked for once more then.
  (atom {}))

(defn ^{:malli/schema [:=> [:cat :project/id :map [:maybe :string] :int] :any]}
  look-for-claims!
  "Look on main for the claim each open drain of `project` waits with, and note in the core how each
   stands (`core`'s :note-claim!): one not looked for yet, one origin's main moved past since — `tip`
   the commit it was last seen at, nil while unknown — and one that could not be read, after a wait
   that doubles. Any other is left alone. A look the core did not take, and a drain that cannot be
   read, is tried again by the next pass; no drain stops another's look."
  [project core tip now-ms]
  (let [p       (name project)
        waiting (vec (for [id (source-drain/open-drains project)
                           :let [design (try (:seq (drain/pending-claim (assoc (ws/read-ws project id) :project project)))
                                             (catch Exception _ nil))]
                           :when design]
                       [id design]))]
    (swap! !looked update p select-keys waiting)
    (doseq [[id design :as k] waiting
            :let [{:keys [wait retry-at] :as was} (get-in @!looked [p k])]
            :when (or (nil? was) (not= tip (:tip was)) (and retry-at (<= retry-at now-ms)))]
      (try
        (let [{:keys [standing] :as found} (found-on-main project id design tip)
              wait (if (and wait (= tip (:tip was))) (min longest-wait-ms (* 2 wait)) first-wait-ms)]
          ((:note-claim! core) project id (assoc found :design design :looked-at now-ms))
          (swap! !looked assoc-in [p k]
                 (cond-> {:tip tip} (= :unread standing) (assoc :wait wait :retry-at (+ now-ms wait)))))
        (catch Exception e
          (binding [*out* *err*]
            (println (str "drain " p "/" id ": what main holds of its claim was not noted — " (ex-message e)))))))))

;; ── the graduation's commit ─────────────────────────────────────────────────

(defn- canvas-elements
  "The elements the project's canvas declares at `rev`, as fukan's element reading lists them —
   the reading design:check loads — `{id {:sort :doc}}`; or `{:unread why}` when fukan did not
   answer or the revision could not be read. Read, never parsed: whatever form declares an element
   at load, it is one, and whatever does not, is not."
  [project rev]
  (let [{:keys [dir done! unread]} (try (materialize-canvas! project rev)
                                        (catch Exception e {:unread (ex-message e)}))]
    (if-not dir
      {:unread (str "the revision " rev " could not be read" (when unread (str ": " unread)))}
      (try
        (let [r (design/elements (name project) dir)]
          (case (:status r)
            :listed     (into {} (map (juxt (comp str :id) #(select-keys % [:sort :doc]))) (:elements r))
            :unmodelled {}
            {:unread (str "fukan did not list its elements: " (or (:error r) (name (or (:cause r) :unanswered))))}))
        (finally (done!))))))

(defn- statement
  "A generic's statement as a graduation claim is compared with it: whitespace collapsed, no
   closing period."
  [s]
  (str/replace (str/trim (str/replace (str s) #"\s+" " ")) #"\.$" ""))

(defn- sort-of? [sort row] (= sort (name (or (:sort row) ""))))
(defn- generic? [row] (sort-of? "Generic" row))

(defn- ungraduated
  "Why the commit whose canvas declares the elements `after`, its parent's declaring `before` (each
   `canvas-elements`), does not graduate each of the generics `owed`, or nil when it does: the
   parent declares the generic, the commit declares it no more, and the commit declares the
   generic's graduation claim (record-drain's `graduation-claim`), whose statement quotes the
   generic's statement as the parent declares it. Only what the element reading decides is checked;
   that a law states the generic and enforces what it did is the graduation claim's to say, judged
   by the graduation slice's review."
  [before after owed]
  (if-let [why (or (:unread before) (:unread after))]
    why
    (some (fn [g]
            (let [was   (get before g)
                  c     (drain/graduation-claim g)
                  claim (get after c)]
              (cond
                (not (generic? was))      (str "its parent declares no generic " g " to replace")
                (generic? (get after g))  (str "it still declares the computed generic " g)
                (not (sort-of? "Claim" claim))
                (str "it declares no claim " c ", that a law enforces what the generic's instances did")
                (not (str/includes? (statement (:doc claim)) (statement (:doc was))))
                (str "its claim " c " does not quote the generic's statement: \"" (statement (:doc was)) "\""))))
          (sort owed))))

(defn- graduation-landing!
  "Refuse `commit` unless it graduates drain `drain-id`: the canvas-only landing on main the claim's
   own commit is checked as (`canvas-landing!`), whose canvas, read by fukan at it and at its parent
   (`canvas-elements`), graduates each computed generic the drain's exit owes a graduation for
   (`ungraduated`) — :not-a-graduation otherwise. Answers the generics it checked, sorted, which is
   all the record may take it to graduate: the ledger may move between this reading and the
   record's."
  [project drain-id commit]
  (let [what "the graduation of the drain's computed generics"
        owed (drain/graduation-owed (ws/read-ws project drain-id))]
    (canvas-landing! project drain-id commit what :not-a-graduation)
    (when (seq owed)
      (let [jj?    (jj-repo? (project-dir project))
            before (canvas-elements project (str commit (if jj? "-" "^")))
            after  (canvas-elements project (str commit))]
        (when-let [why (ungraduated before after owed)]
          (refuse! (str "Commit " commit " is not " what ": " why) :not-a-graduation {:commit commit}))))
    (vec (sort owed))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :any]}
  approve-claim!
  "The person approving the drain's CLAIM — the generic(s) the :design entry at `:design` states —
   as design, before any recipe (D6, D8). A project whose design nido holds folds the entry's delta
   into the held design now. A canvas project's claim has landed on main as its own canvas-only
   commit naming the drain, given as `:commit`, which is checked: on main, changing only the spec
   dirs, its message naming the drain. With none given, as the dashboard's button gives none, the
   claim is taken exactly where `find-landing` finds it stated once — in the held design, or by one
   commit on main — and refused, saying why, wherever it does not. Answers the :claim-approved seq."
  [project drain-id {:keys [design commit]}]
  (let [canvas? (canvas-project? project)
        {:keys [standing commits why]} (when-not commit (find-landing project drain-id design))
        commit  (or commit (when (= :landed standing) (first commits)))
        by-hand (str (name project) " declares its design in a canvas: the claim lands as its own canvas-only commit naming "
                     drain-id ", which the approval names as :commit — ")]
    (cond
      (and commit (not canvas?))
      (refuse! (str (name project) " has no canvas: its claim is folded into the design nido holds, with no commit")
               :commit-without-canvas {:ws-id drain-id})

      commit
      (do (canvas-landing! project drain-id commit "the drain's claim landing" :not-a-claim-landing)
          (drain/approve-claim! project drain-id {:design design :commit (str commit)}))

      (= :held standing)
      (drain/approve-claim! project drain-id {:design design :held true})

      (not canvas?)
      (refuse! (str "Design " design " states no generic: there is no claim to establish") :no-generic {:ws-id drain-id :design design})

      :else
      (refuse! (str by-hand
                    (case standing
                      :unread  (str "and main could not be read to find it (" why "): try again")
                      :several (str "and main holds several since the claim was written: "
                                    (str/join ", " (map #(subs % 0 12) commits)))
                      (str "and main holds none since the claim was written that writes or changes "
                           "the claim itself, the Generic its holder owns")))
               :no-commit {:ws-id drain-id}))))

(declare close-as! core-open?)

(defn ^{:malli/schema [:function
                       [:=> [:cat :map :project/id :workstream/id] :any]
                       [:=> [:cat :map :project/id :workstream/id [:maybe :map]] :any]]}
  close!
  "The person closing the drain — or nido's advance! closing an autonomous one (`close-as!` :nido,
   which record-drain refuses on a supervised drain): refused (:closed) on a drain closed already, and
   (:unsettled) on one with a question unanswered or findings open (`pipeline/close-held`); then the exit observed
   — the newest census reads zero and every residue item is covered by a landed slice, or it is
   refused; an exit observed by an earlier close that went no further is taken as it stands only
   while it cites the newest census and the exit still holds, and is observed again otherwise — then
   the drain's workstream closed in the core through `core`'s keyed close, so its conductor runs no
   more, and only then the drain closed done on its ledger, the one close record-workstream takes as
   a drain's :done. A close the core refuses is refused (:core-refused) before the ledger is closed,
   and so is one of a drain the core holds closed as given up (:closed), whose drop the next wakes
   pass records.

   THE GRADUATION (D9). A canvas drain whose claim has a computed generic owes, at its exit, a
   canvas-only commit on main naming the drain that replaces each such generic with a law
   (record-drain's `graduation-owed`). The person's close takes it as `{:graduated <commit>}`,
   checked as the claim's landing is, and to replace each one owed (`graduation-landing!`,
   :not-a-graduation); the coordinator
   records it otherwise (`graduate!`). Until one or the other, the exit is refused
   (:graduation-owed) — nido's close included, which the coordinator is woken to plan the
   graduation for as the drain's last slice. The :exit-observed and the :closed name the commit. A
   drain whose design nido holds, and a canvas drain with no computed generic, owe none and take
   none. Answers the :exit-observed seq."
  ([core project drain-id] (close! core project drain-id nil))
  ([core project drain-id {:keys [graduated]}]
   (close-as! core project drain-id :person graduated)))

(defn- close-as!
  "`close!`, the :exit-observed and the close naming `by` — :person or :nido — as who closed it,
   and the graduation commit `graduated` the person gave, if any."
  [core project drain-id by & [graduated]]
  (let [w (ws/read-ws project drain-id)]
     (when (some-> w ws/closure)
       (refuse! (str drain-id " is closed already") :closed {:ws-id drain-id}))
     ;; One the core closed already is finished: only its ledger is still to say so.
     (when-let [{:keys [reason message]} (when (core-open? core project drain-id)
                                           (pipeline/close-held project drain-id))]
       (refuse! message reason {:ws-id drain-id}))
     ;; An exit an earlier close observed and went no further with stands only while it still
     ;; holds as observed: it cites the newest census, the exit holds now, and — for nido — the
     ;; drain is still autonomous. Otherwise it is observed again, which refuses what no longer holds.
     (let [;; what the graduation commit was checked to replace: all the record may take it to
           checked (when graduated (graduation-landing! project drain-id graduated))
           o (drain/exit-observed w)
           n (if (and o (= (:census o) (:seq (last (drain/censuses w))))
                      (drain/exit-holds? w)
                      (or (= :person by) (= :autonomous (:mode (drain/autonomy w)))))
               (:seq o)
               (try (drain/observe-exit! project drain-id by graduated checked)
                    (catch clojure.lang.ExceptionInfo e
                      ;; record-drain's refusals carry their reason in the data; surface the one
                      ;; a caller acts on as the lane's
                      (if (= :graduation-owed (:reason (ex-data e)))
                        (refuse! (ex-message e) :graduation-owed (select-keys (ex-data e) [:ws-id :generics]))
                        (throw e)))))
           g (:graduated (ws/entry-at-seq project drain-id n))]
       (retire! core project drain-id :done)
       ;; Read after the close, so a drop that reached the core first is never recorded as done.
       (when (given-up-in-core? core project drain-id)
         (refuse! (str drain-id " was given up: the core closed it, not its exit") :closed {:ws-id drain-id}))
       (ws/append-entry! project drain-id {:kind :closed}
                         (pr-str {:format :closed :outcome :done :by by
                                  :note (str "the drain's exit was observed at entry " n
                                             (when g (str "; its computed generics graduated to laws in " g)))}))
       n)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :string] :any]}
  graduate!
  "The coordinator recording drain `drain-id`'s graduation (D9): `commit`, once it has landed, is
   the canvas-only commit on main naming the drain that replaced each computed generic its exit owes
   a graduation for with a law — checked as the person's is (`graduation-landing!`,
   :not-a-graduation). record-drain refuses a drain that owes none. Answers the :graduated seq."
  [project drain-id commit]
  (must-coordinate! project drain-id)
  (let [checked (graduation-landing! project drain-id commit)]
    (drain/record-graduation! project drain-id (str commit) checked)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword] :any]}
  set-mode!
  "The person setting drain `drain-id`'s mode — `:autonomous`, an :autonomy-granted citing its
   current recipe version, or `:supervised`, an :autonomy-revoked — as record-drain refuses them;
   any other mode is refused (:no-such-mode). A person's act: the commit gate refuses its task from
   every turn. Answers the entry's seq."
  [project drain-id mode]
  (case mode
    :autonomous (drain/grant-autonomy! project drain-id)
    :supervised (drain/revoke-autonomy! project drain-id)
    (refuse! (str "A drain's mode is autonomous or supervised, not " (pr-str mode))
             :no-such-mode {:ws-id drain-id})))

;; ── wakes ───────────────────────────────────────────────────────────────────

(defn- failed-landings
  "Each unit turn of each of drain `w`'s slices that the core marks as having ended under the
   slice's :merge grant — a failed landing — as {:slice :turn :status}."
  [core project w]
  (for [{:keys [ws-id]} (drain/slices w)
        :let [st ((:state core) project ws-id)]
        t (sort-by :id (vals (:jobs st)))
        :when (:ended-under-merge? t)]
    {:slice ws-id :turn (:id t) :status (:status t)}))

(defn- removed-before-its-add?
  "Whether ejection `r` ({:seq :at}, a row of the core's :landing-refusals) of slice `ws-id` failed no
   landing: when it was recorded, the ledger already held GitHub's later add of the same PR to the
   merge queue, so the PR was in the queue and its landing stood. Read off the ledger as it was at
   the ejection, so an add recorded after it, which answers a real failure, changes nothing."
  [project ws-id {n :seq at :at}]
  (when at
    (let [steps (ws/entries-of project ws-id :landing)
          pr    (:pr (first (filter #(= n (:seq %)) steps)))]
      (boolean (some #(and (= :queued (:step %)) (= pr (:pr %)) (< (:seq %) n)
                           (pos? (compare (:event-at %) at)))
                     steps)))))

(defn- refused-landing-steps
  "Each :landing step of each of drain `w`'s slices that the core holds as refused or ejected under
   the slice's :merge grant — the other half of a failed landing — as {:slice :seq :step}, once per
   step whichever of the slice's units carries it. An ejection the core keeps though it failed
   nothing (`removed-before-its-add?`) is none."
  [core project w]
  (for [{:keys [ws-id]} (drain/slices w)
        :let [st ((:state core) project ws-id)]
        {:keys [seq step] :as r} (->> (vals (:units st)) (mapcat :landing-refusals)
                                      (sort-by :seq) (partition-by :seq) (map first))
        :when (not (and (= :ejected step) (removed-before-its-add? project ws-id r)))]
    {:slice ws-id :seq seq :step step}))

(defn- return-key
  "The key the return at drain entry `n` is posted to its slice's conductor under."
  [n]
  (str "slice:returned:" n))

(defn- readable
  "What `f` answers, or nil when it throws: what could not be read of `what` is said, and whatever the
   pass does besides goes on, since one workstream with a record nobody can read must not stop the rest."
  [what f]
  (try (f)
       (catch Exception e
         (binding [*out* *err*]
           (println (str "nido drain: " what " could not be read — " (ex-message e))))
         nil)))

(defn- closed-anew
  "What the key of a wake for slice `sw`'s landing or close adds where it was reopened before it: the
   seq of the newest :reopened older than its newest :merged or :closed, so each is told of once. A
   landing records its :merged before its :closed, and the reopening is the one before both, so a pass
   between the two and one after them post the same key. nil where none was reopened before it."
  [sw]
  (let [newest (fn [kinds before] (last (sort (keep #(when (and (kinds (:kind %)) (< (:seq %) before)) (:seq %))
                                                    (:entries sw)))))]
    (some->> (newest #{:merged :closed} Long/MAX_VALUE)
             (newest #{:reopened})
             (str ":"))))

(declare posted unheard)

(defn- heard-of?
  "Whether the coordinator whose state is `st` knows of slice `sw`'s newest landing or close by a wake
   named `k`, as releases before `closed-anew` named each of them: it heard that wake, and a turn of it
   began after the landing or close was recorded, whose brief says where the slice stands."
  [st k sw]
  (let [at (some->> (:entries sw) (filter #(#{:merged :closed} (:kind %))) last :at str java.time.Instant/parse .toEpochMilli)]
    (and at ((posted st) k) (not ((unheard st) k))
         (some #(and (nil? (:unit %)) (nil? (:owner %)) (> (get-in % [:machine :opened-at] 0) at)) (vals (:jobs st))))))

(defn- close-key
  "The key of the wake named `k` for slice `sw`'s newest landing or close, told to the coordinator with
   state `st`."
  [st k sw]
  (if (heard-of? st k sw) k (str k (closed-anew sw))))

(defn- idle?
  "Whether core state `st` of a slice has nothing running, unheard or asked: every job ended, its
   conductor's inbox empty and no ask of it open."
  [st]
  (and (every? #(contains? #{:completed :failed :cancelled} (:status %)) (vals (:jobs st)))
       (empty? (:inbox st))
       (not-any? #(= :open (:status %)) (vals (:operator-asks st)))))

(defn- core-rebase?
  "Whether job `t` is the core's own rebase of a unit, which its JobType says, and no work of it."
  [t]
  (= :core-rebase (get-in t [:spec :job-type])))

(defn- handed-back
  "Each of drain `w`'s slices waiting on nothing but its coordinator's clearance, as {:slice :review
   :jobs}: its review passed and no clearance given (`drain/slice-position`), every job the core
   holds for it ended, nothing in its conductor's inbox and no ask of it open. `:review` is the seq
   of its newest review and `:jobs` how many jobs its units have had, the core's own rebases left out:
   a slice cleared to go on working hands back anew when that work ends, and none does because main moved. One the coordinator returned hands back anew
   whatever its conductor made of the return, `:returned` naming the newest one — not before that
   return was posted to it, nor while a landing of it is under way, but whether or not its newest
   review passed, which `:reviewed?` says."
  [core project w]
  (for [{:keys [ws-id]} (drain/slices w)
        :let [sw   (ws/read-ws project ws-id)
              st   ((:state core) project ws-id)
              jobs (vals (:jobs st))
              own  (filter #(and (:unit %) (not (core-rebase? %))) jobs)
              back (:seq (last (drain/standing-returns w ws-id)))
              at   (when sw (drain/slice-position project sw))]
        :when (and sw (or (nil? back) (contains? (:notices st) (return-key back)))
                   (nil? (ws/closure sw)) (not (source-drain/landed? project ws-id))
                   (or back (seq own))
                   (idle? st)
                   (if back (not= :slice-landing at) (= :slice-reviewed at)))]
    {:slice ws-id :jobs (count own) :returned back :reviewed? (= :slice-reviewed at)
     :review (:seq (last (filter #(= :review (:kind %)) (:entries sw))))}))

(defn- wake-events
  "The events drain `w` wakes its coordinator for, each {:key :text} keyed by its event: its charter
   while it has no recipe version and no pending proposal, every rejected proposal with the
   person's reason, every census reading, each slice whose last phase landed, each open misfit, each slice handed
   back (`handed-back`), an exit that holds while it owes a
   graduation (D9) — keyed by the generics owed — or while findings are open on it,
   and each failed slice landing, a turn or a refused or ejected :landing step — every one, never a newest per kind, so one appended before the
   last pass is woken too; the keys post each once. Grouped by kind, not ordered by when each
   happened."
  [core project w]
  (concat
   (when-let [ch (and (nil? (drain/version w)) (empty? (drain/pending-proposals w)) (drain/charter w))]
     [{:key (str "wake:charter:" (:seq ch))
       :text (str "Drain " (:id w) " is chartered (entry " (:seq ch) ") and no recipe is approved or proposed: "
                  "propose one.")}])
   (for [p (drain/proposals w) :when (= :rejected (:standing p))]
     {:key (str "wake:rejected:" (:seq p))
      :text (str "The person rejected recipe proposal #" (:seq p) ": " (:rejection p)
                 ". Propose again, or carry on under the current recipe.")})
   (for [c (drain/censuses w)]
     {:key (str "wake:census:" (:seq c))
      :text (str "Census #" (:seq c) " under recipe version " (:recipe c) ": " (:remaining c) " remaining.")})
   (for [{:keys [ws-id]} (drain/slices w) :when (source-drain/landed? project ws-id)]
     ;; A slice that landed in phases is told of once its last has: its key names that phase, so one
     ;; told of an earlier phase's landing is told again.
     ;; Likewise one that landed again after a findings round reopened it.
     {:key  (let [sw (ws/read-ws project ws-id)]
              (close-key ((:state core) project (:id w)) (str "wake:landed:" ws-id (some->> sw ws/phase-opened-at (str ":"))) sw))
      :text (str "Slice " ws-id " landed.")})
   (for [{:keys [ws-id]} (drain/slices w)
         :let [sw (ws/read-ws project ws-id)]
         ;; One closed between phases goes on: nothing it holds is due again.
         :when (and sw (ws/closure sw) (not (ws/between-phases? sw))
                    (not (source-drain/landed? project ws-id)))]
     ;; One reopened since an earlier close is told of again when it closes again: the key of a later
     ;; close names that reopening.
     {:key (close-key ((:state core) project (:id w)) (str "wake:dropped:" ws-id) sw)
      :text (str "Slice " ws-id " was closed without landing: the instances it held are due again. "
                 "Plan them again.")})
   (for [{:keys [slice instance] n :seq} (drain/open-misfits w)]
     {:key (str "wake:misfit:" n)
      :text (str "Slice " slice " recorded misfit " n " (" instance "). Answer it: the slice waits on it.")})
   (for [{:keys [slice review jobs returned reviewed?]} (handed-back core project w)]
     ;; "work-": a key posted while the core's rebases were counted too must never pass for one of these,
     ;; or the slice's next hand-back would be taken as heard.
     {:key (str "wake:handed-back:" slice ":" review ":work-" jobs (when returned (str ":returned-" returned)))
      :text (if reviewed?
              (str "Slice " slice "'s review passed and nothing of it is running: read its hand-back, and "
                   "clear it, or return it saying what it still owes.")
              (str "Nothing of slice " slice " is running since you returned it (entry " returned "), and no "
                   "passed review of it stands: read its hand-back, and return it saying what it still owes."))})
   (for [{:keys [slice turn status]} (failed-landings core project w)]
     {:key (str "wake:landing-failed:" slice ":" turn)
      :text (str "Slice " slice "'s landing failed: its turn " turn " ended " (name status)
                 " while its landing was granted.")})
   ;; The exit holds but owes a graduation (D9): every close — nido's too — is refused until it is
   ;; given, so the coordinator is woken, once per set of generics owed, to plan it as the last slice.
   (when-let [owed (and (drain/exit-holds? w) (seq (drain/graduation-owed w)))]
     [{:key  (str "wake:graduation-owed:" (str/join "," owed))
       :text (str "Drain " (:id w) "'s exit holds, but it owes a graduation: " (str/join ", " owed)
                  " " (if (next owed) "are" "is") " computed, so each becomes a law (D9). Its close is refused until a "
                  "canvas-only commit on main, naming " (:id w) ", replaces " (if (next owed) "each" "it")
                  " with a law of the same statement. Plan that as the drain's last slice — nido drain:plan :graduation true, naming no "
                  "instance — and, once it has landed, record it with nido drain:graduate :commit <sha>.")}])
   ;; Findings filed on a drain whose exit holds keep it from closing, whoever closes it.
   (when-let [n (and (drain/exit-holds? w)
                     (readable (:id w) #(= :findings-open (:at (pipeline/of project (:id w)))))
                     (:seq (last (filter #(= :findings (:kind %)) (:entries w)))))]
     [{:key  (str "wake:findings:" n)
       :text (str (:message (pipeline/close-held project (:id w))) " (entry " n "). Plan the work each asks for, or ask the "
                  "person where it should not be done: leaving one undone is theirs to say. Once the work of one is "
                  "landed, or they said so, record it as a :findings-resolved naming the round, the item ids and that "
                  "commit or answer ({:format :findings-resolved :round N :items [..] :by \"..\"}), with "
                  "nido workstream:entry:add :project " (name project) " :ws-id " (:id w)
                  " :kind :findings-resolved :file <edn>.")}])
   (for [{:keys [slice seq step]} (refused-landing-steps core project w)]
     {:key (str "wake:landing-refused:" slice ":" seq)
      :text (str "Slice " slice "'s landing failed: its :landing step (entry " seq ") was "
                 (if (= :ejected step) "ejected from the merge queue" "refused")
                 " while its landing was granted.")})))

(defn- slice-events
  "The events on drain `w`'s ledger that slice `s` (`{:ws-id :plan :seq}`) is woken for, each
   {:key :text}: every move that took an instance off its batch or put one on it since it started —
   one from before is in its brief — and every answer to a misfit it recorded. Both are written on
   the drain, by another workstream's conductor, so nothing on the slice's own ledger says them."
  [w {:keys [ws-id plan seq]}]
  (concat
   (for [{:keys [instance from to] n :seq} (drain/moves w)
         :let [on? (= {:plan plan} to)]
         :when (and (> n seq) (or on? (= plan from)))]
     {:key  (str "slice:moved:" n)
      :text (str "The drain's coordinator moved " instance (if on? " onto" " off") " your batch (drain "
                 (:id w) ", entry " n
                 (when-not on? (str ", to " (if (map? to) (str "plan " (:plan to)) (name to)))) "). "
                 (if on?
                   "It is your slice's to establish now, and its review holds it to it."
                   "It is not your slice's any more: its review no longer holds it to it.")
                 " Go on with what waited on this.")})
   (for [{:keys [slice instance answer] n :seq} (drain/misfits w)
         :when (and answer (= ws-id slice))]
     {:key  (str "slice:misfit-answered:" n)
      :text (str "The drain's coordinator answered your misfit " n " (" instance ") on drain " (:id w)
                 ": " (name (:as answer)) "."
                 (when (= :escalated (:as answer))
                   " The person is asked; go on with whatever of your batch does not wait on their answer."))})))

(defn- held-events
  "What the conductor of slice `ws-id` is woken with while something on it holds its landing
   (`pipeline/slice-held`) that is not the person's to answer, and nothing of it is running to settle
   that — its review of its batch only where its drain cleared it or its landing is granted, since
   before that the review is the next step of work already directed: at most one, keyed by where the slice is placed and its newest review, so
   it is told once of each thing it comes to wait on. What to do about it is the core's brief to say."
  [core project {:keys [ws-id]}]
  (let [st ((:state core) project ws-id)]
    (when (idle? st)
      (let [placed                   (pipeline/of project ws-id)
            {:keys [reason message]} (pipeline/slice-held project ws-id)
            ;; its review holds it: none passed yet, or one it was built on since, or that owes something
            review?                  (or (= :not-ready reason)
                                         (and (= :unsettled reason) (#{:slice-implemented :review-owed} (:at placed))))]
        (when (and (if review?
                     (or (contains? (:grants st) :merge)
                         (#{:slice-cleared :slice-autonomous :slice-landing}
                          (drain/slice-position project (ws/read-ws project ws-id))))
                     (= :unsettled reason))
                   (not= :person (pipeline/owed-by placed)))
          [{:key  (str "slice:held:" (name (:at placed)) ":"
                       (:seq (last (filter #(= :review (:kind %)) (:entries (ws/read-ws project ws-id))))))
            :text (str message ". Nothing of it is running to settle that: direct what is said to be owed under "
                       "Recipe below. A landing granted already still stands, and goes on once this has settled.")}])))))

(defn- return-text
  "What a slice's conductor is told of return `n` of drain `drain-id`: the coordinator's `note`, said to
   be its word and no grant, and to wait for a landing granted since it was posted. `terms` is
   `return-terms`' answer: under :persons-grant it says that grant still stands, else that landing is
   still to be granted."
  [drain-id n note terms]
  (str "The drain's coordinator returned this slice to you (drain " drain-id ", entry " n
       "). What it says the slice still owes:\n\n" note "\n\n"
       "This is the coordinator's word, never the person's, and it grants nothing. Any clearance it "
       "gave before is withdrawn. "
       (if (= :persons-grant terms)
         (str "The person's landing grant on this slice, whose landing failed, still stands: the "
              "coordinator's return doesn't take it back. ")
         (str "Landing is still granted on this slice only by the person, or by nido on an autonomous "
              "drain once the coordinator clears it. "))
       "Direct what it asks for; the coordinator reads the slice again when nothing of it is running. "
       "But a landing granted on this slice since goes first: while one is under way, start none of "
       "this work and change nothing the landing carries, and take it up only if that landing fails."))

(defn- return-events
  "The coordinator's returns of slice `ws-id` of drain `w` that still stand, each {:key :seq :note}."
  [w {:keys [ws-id]}]
  (for [{:keys [note] n :seq} (drain/standing-returns w ws-id)]
    {:key (return-key n) :seq n :note note}))

(defn- return-terms
  "On what terms the conductor of slice `slice-id` may be posted the return at `n` of drain
   `w` now, or nil while it may not: not while the slice may not be returned
   (`drain/unreturnable`) — a landing granted since the return is under way — nor, under a :merge
   grant whose landing failed, while a turn of the slice runs. Such a grant of nido's was given on
   the clearance the return withdrew, so it is spent, and the return is posted under :no-grant once
   the core holds it no more — the spend names nido as its giver, so a grant the person gave since
   this read it stays theirs. One the person gave, or whose giver the core does not name, is never
   a return's to spend: it is left standing, :persons-grant."
  [core project w slice-id n]
  (let [g #(drain/landing-grants project w slice-id)
        {:keys [granted? grant-by turn-running? occurrence]} (g)]
    (cond
      (drain/unreturnable project w slice-id) nil
      (not granted?)                          :no-grant
      turn-running?                           nil
      (not= "nido" grant-by)                  :persons-grant
      :else
      (do ((:spend! core) project slice-id
                          (str "drain-return/" (name project) "/" (:id w) "/" n "/" occurrence "/spend")
                          "nido")
          (when-not (:granted? (g)) :no-grant)))))

(defn- posted
  "The event keys drain state `st` holds as posted: every notice id, and every chat message id — a
   wake posted as chat before notices existed is posted already."
  [st]
  (into (set (:notices st)) (map :id) (:chat st)))

(defn- unheard
  "The event keys drain state `st` holds in its conductor's inbox, not yet heard: a notice's id, or a
   chat message's from before notices existed."
  [st]
  (set (keep #(case (:kind %) :notice (:notice %) :chat (:message %) nil) (vals (:inbox st)))))

(defn- wake!
  "Post wake `e` to the conductor of `drain-id` — a drain, or a slice of one — as a notice whose id
   is its event's key."
  [core project drain-id {:keys [key text]}]
  ((:notice! core) project drain-id key text))

(defn- post-return!
  "Post return `e` (`return-events`) of drain `drain-id` to the conductor of slice `slice-id`, or
   answer nil, posting and spending nothing, when the return no longer stands or may not be heard
   yet (`return-terms`). Decided and posted under the drain's append lock, so no clearance that
   withdraws the return falls between the two."
  [core project drain-id slice-id {n :seq :keys [note] :as e}]
  (ws/holding-ledger
   project drain-id
   (fn [w]
     (when (some #(= n (:seq %)) (drain/standing-returns w slice-id))
       (when-let [terms (return-terms core project w slice-id n)]
         (wake! core project slice-id (assoc e :text (return-text drain-id n note terms))))))))

(defn- drains
  "Every one of `project`'s drains, open or closed."
  [project]
  (into [] (filter drain/drain?) (ws/project-records project)))

(defn- core-open?
  "Whether the core holds workstream `ws-id` open."
  [core project ws-id]
  (not (:closed? ((:state core) project ws-id))))

(defn- withdraw-landings!
  "Spend each :merge grant nido gave a slice of drain `w`, given up, that has not landed: the grant
   was the drain's to give, and an open slice's conductor lands it for as long as it is held. One
   the person gave stays, one given since this read the grant included: the spend names nido as its
   giver, and the core refuses it for any other's. What a landing already handed to GitHub does is GitHub's. Keyed by the giving,
   so asked again it is spent once. Throws when the core did not take one, the others spent."
  [core project w]
  (let [failed (doall
                (for [{:keys [ws-id]} (drain/slices w)
                      :let  [g (drain/landing-grants project w ws-id)]
                      :when (and (:granted? g) (= "nido" (:grant-by g))
                                 (not (source-drain/landed? project ws-id))
                                 (not (ws/shut? project ws-id)))
                      :let  [why (try ((:spend! core) project ws-id
                                       (str "drain-given-up/" (name project) "/" (:id w) "/" ws-id "/" (:occurrence g))
                                       "nido")
                                      nil
                                      (catch Exception e (str ws-id ": " (ex-message e))))]
                      :when why]
                  why))]
    (when (seq failed)
      (throw (ex-info (str "landing grants not withdrawn — " (str/join "; " failed)) {:ws-id (:id w)})))))

(defn- closed-in-core-only
  "The workstreams of open drain `w` the core holds closed while their ledger does not — closed by a
   Done or a Drop, which close in the core alone: the drain itself, else each such slice. A drain's
   passes read closures from the ledger (a slice in flight, a plan's rests, whether nido still acts
   on the drain), so until it is written there a slice may take one of the drain's slots, and an autonomous
   drain given up keeps having its slices landed. Not one whose own close is still to reach its
   ledger: a slice the core closed as a landing's, or a drain the core closed as :done, on its
   observed exit (`close-as!`, which finishes it when asked again). An exit observed is not that
   close: the core may have refused it, and the drain been dropped since."
  [core project w]
  (let [closed (fn [ws-id] (let [st ((:state core) project ws-id)] (when (:closed? st) st)))]
    (cond
      (not (closed (:id w)))
      (for [{:keys [ws-id]} (drain/slices w)
            :let [sw (ws/read-ws project ws-id)
                  st (when (and sw (nil? (ws/closure sw))) (closed ws-id))]
            :when (and st (not (#{:done :between-phases} (:closed-as st))))]
        ws-id)
      (given-up-in-core? core project (:id w)) [(:id w)])))

(defn ^{:malli/schema [:=> [:cat :project/id :map] :any]}
  wakes!
  "Post to each open drain's coordinator the wake for each event it has not been woken for, keyed by
   the event, so each is posted once; close in the core each drain whose ledger is closed while
   the core still holds it open; and, first, close in its ledger, as dropped, each open drain and
   each slice of one that the core alone holds closed (`closed-in-core-only`), so a slice's
   coordinator is woken for it, and nido's acts on a drain given up stop, on the same pass — the
   grants nido gave to land its slices withdrawn before that (`withdraw-landings!`), so a pass cut
   off between the two is made again. Post too, to the conductor of each slice neither landed nor
   closed, each event of its drain it is woken for (`slice-events`), once by the same means, and
   each standing return of it (`return-events`) once it may hear it (`post-return!`); and to that of
   each open slice, one reopened after it landed and one whose drain has closed included, what holds
   its landing while nothing of it runs (`held-events`), once too. Answers what
   each close and post answered."
  [project core]
  (let [ds (drains project)]
    (vec
     (concat
      ;; One given up on its ledger already, by a Dismiss: what nido granted it is withdrawn too.
      (doall
       (for [w ds
             :when (#{:dropped :dismissed} (:outcome (ws/closure w)))]
         (try (withdraw-landings! core project w)
              (catch Exception e
                (binding [*out* *err*]
                  (println (str "nido drain: " (:id w) " was given up — " (ex-message e))))))))
      (doall
       (for [w ds
             :when (nil? (ws/closure w))
             id (closed-in-core-only core project w)]
         (try (when (= id (:id w)) (withdraw-landings! core project w))
              (ws/close! project id :dropped nil :nido)
              (catch Exception e
                (binding [*out* *err*]
                  (println (str "nido drain: recording " id "'s close failed — " (ex-message e))))
                nil))))
      (for [w ds
            :when (and (nil? (ws/closure w)) (has-coordinator? core project (:id w)))
            :let [done (posted ((:state core) project (:id w)))]
            e (wake-events core project w)
            :when (not (done (:key e)))]
        (wake! core project (:id w) e))
      ;; a slice's own conductor: what its drain's coordinator decided about its batch, while the drain
      ;; is open, and what holds its landing whether or not it is — a slice may be reopened after its
      ;; drain closed.
      (for [w ds
            :let [open? (and (nil? (ws/closure w)) (core-open? core project (:id w)))]
            {:keys [ws-id] :as s} (drain/slices w)
            :let [sw (ws/read-ws project ws-id)]
            :when (and (nil? (some-> sw ws/closure)) (has-coordinator? core project ws-id))
            :let [landed? (source-drain/landed? project ws-id)]
            ;; One reopened after it landed stands landed still, but has a landing ahead of it again.
            :when (or (not landed?) (ws/reopened? sw))
            :let [es (concat (when (and open? (not landed?)) (concat (slice-events w s) (return-events w s)))
                             (readable ws-id #(held-events core project s)))]
            :let [done (posted ((:state core) project ws-id))]
            e es
            :when (not (done (:key e)))
            :let [r (if (:seq e)
                      (post-return! core project (:id w) ws-id e)
                      (wake! core project ws-id e))]
            :when r]
        r)
      (for [w ds
            :when (and (ws/closure w) (has-coordinator? core project (:id w)))]
        (try (retire! core project (:id w))
             (catch clojure.lang.ExceptionInfo e
               (binding [*out* *err*]
                 (println (str "nido drain: closing " (:id w) " in the core failed — " (ex-message e))))
               nil)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :any]}
  wake-pending?
  "Whether drain `drain-id`'s coordinator has not yet heard one of its wakes — its charter, a census
   reading, a landing, a failed landing, a misfit or a slice handed back: a wake not posted, or posted and still in its conductor's
   inbox. Every event is checked, not the last of `wake-events`, whose order is by kind and not by
   when each happened. While one is pending, no slice of the drain starts."
  [project drain-id core]
  (let [evs (wake-events core project (ws/read-ws project drain-id))
        st  ((:state core) project drain-id)
        p   (posted st)
        u   (unheard st)]
    (boolean (some #(or (not (p (:key %))) (u (:key %))) evs))))

;; ── starting a slice ────────────────────────────────────────────────────────

(defn- slice-session
  "The name of slice `slice-id`'s session — its unit's — or nil before the core holds a unit for it."
  [project slice-id]
  (some :name (ws/sessions project slice-id)))

(defn- working-session
  "The name of the session slice `slice-id`'s unlanded work is in: its open unit's, else that of a
   unit that has not merged; nil while it has neither. A slice in a later phase holds the merged unit
   of each earlier one, whose work is on main."
  [project slice-id]
  (let [merged (into #{} (comp (filter :merged?) (map :id)) (ws/units project slice-id))
        ss     (remove (comp merged :unit) (ws/sessions project slice-id))]
    (:name (or (first (filter :open? ss)) (first ss)))))

(defn- rested-on-sessions
  "For an :on-top plan of drain `dw`, the session of each slice it rests on that has not landed —
   the work a slice started from the plan starts on top of (`working-session`). Refused (:rests-unseated) when one has
   no session to start on. Nil for an :after-landing plan: what it rests on is on main."
  [project dw plan]
  (when (= :on-top (:start plan))
    (let [by-seq (into {} (map (juxt :seq identity)) (drain/plans dw))]
      (vec (for [r (:rests-on plan)
                 :let [slice (:slice (by-seq r))]
                 :when (not (source-drain/landed? project slice))]
             (or (working-session project slice)
                 (refuse! (str "Plan " (:seq plan) " rests on " slice ", which has no session to start on")
                          :rests-unseated {:ws-id slice})))))))

(defn- in-repo!
  "Run `argv` in the project's repository — or in `dir`, a rested-on session's worktree — refusing
   (:base-failed) on a failure, as a start on the work of `bases` for `who`. Every command a
   slice's base is derived from runs through this, so none of their failures is read past."
  [project who bases argv & [dir]]
  (let [r (sh (or dir (project-dir project)) argv)]
    (when-not (zero? (:exit r))
      (refuse! (str "Could not start " who " on " (str/join ", " bases) ": " (str/trim (str (:err r) (:out r))))
               :base-failed {:bases bases}))
    r))

(defn- signs-commits?
  "Whether git signs the commits made in the project's repository (commit.gpgSign, which nido's
   runtime sets on every git call): what `git commit` reads for itself and `git commit-tree` never
   does. A setting that cannot be read refuses the start (:base-failed), as `in-repo!` does."
  [project who bases]
  (= "true" (str/trim (:out (in-repo! project who bases
                                      ["git" "config" "--type=bool" "--default" "false" "--get" "commit.gpgSign"])))))

(defn- rested-base
  "The revision a slice resting :on-top of the sessions in `bases` starts from: the one's work, or a
   merge of several's. In a jj project that work is each base's working copy, snapshotted first; in
   a git project it is each base's branch — its committed work, since a git worktree's uncommitted
   edits are no revision, and so a start is refused (:base-uncommitted) while any base's worktree
   holds uncommitted edits, rather than starting without them; nothing is recorded, so the next
   poll's fire tries again. A git merge is signed where the repository's commits are
   (`signs-commits?`). Refused (:base-failed) when the work cannot be read, merged or signed — a git
   merge that conflicts among them."
  [project who bases]
  (let [what (str who " rests on " (str/join ", " bases))
        run  #(in-repo! project who bases %)]
    (if (jj-repo? (project-dir project))
      (let [jj  #(run (into ["jj" "--ignore-working-copy"] %))
            rev #(str/trim (:out (jj ["log" "--no-graph" "-r" % "-T" "commit_id"])))]
        (doseq [b bases]
          ;; The snapshot the lookup below reads: refused on a failure, never read past to the
          ;; working copy last recorded.
          (in-repo! project who bases ["jj" "status"] (:wt-path (lifecycle/session-coords b {:project (name project)}))))
        (if (= 1 (count bases))
          (rev (str (first bases) "@"))
          (rev (or (second (re-find #"Created new commit (\S+)"
                                    (:err (jj (into ["new" "--no-edit" "-m" what] (map #(str % "@") bases))))))
                   (refuse! (str "Could not read the merge of " (str/join ", " bases)) :base-failed {:bases bases})))))
      (let [git  #(run (into ["git"] %))
            head #(str/trim (:out (git ["rev-parse" "--verify" (str "refs/heads/" %)])))]
        (doseq [b bases
                :let [wt (:wt-path (lifecycle/session-coords b {:project (name project)}))]
                :when (not (str/blank? (:out (in-repo! project who bases ["git" "status" "--porcelain"] wt))))]
          (refuse! (str who " waits for " b " to commit its work: a git slice starts on committed work only")
                   :base-uncommitted {:bases bases :uncommitted b}))
        (let [sign (delay (when (signs-commits? project who bases) ["-S"]))]
          (reduce (fn [acc b]
                    (let [other (head b)
                          tree  (first (str/split-lines (:out (git ["merge-tree" "--write-tree" acc other]))))]
                      (str/trim (:out (git (concat ["commit-tree"] @sign [tree "-p" acc "-p" other "-m" what]))))))
                  (head (first bases))
                  (rest bases)))))))

(defn- place-branch!
  "Put the branch session `session-name` starts from — its jj bookmark or git branch — on revision
   `rev`, unless it is placed already, as a restart of a failed occupy finds it."
  [project session-name rev]
  (let [dir (project-dir project)]
    (if (jj-repo? dir)
      (when (str/blank? (:out (in-repo! project session-name [rev] ["jj" "--ignore-working-copy" "bookmark" "list" session-name "-T" "name"])))
        (in-repo! project session-name [rev] ["jj" "--ignore-working-copy" "bookmark" "create" session-name "-r" rev]))
      (when-not (zero? (:exit (sh dir ["git" "rev-parse" "--verify" "--quiet" (str "refs/heads/" session-name)])))
        (in-repo! project session-name [rev] ["git" "branch" session-name rev])))))

(defn- slice-session-name
  "The slice's unit, and so the session the core provisions for it: `<ws>--slice-g<generation>`."
  [sw]
  (str (:id sw) "--slice-g" (generation/current (:entries sw))))

(defn- open-slice!
  "Open slice `slice-id`'s unit in the core, briefed from its drain's recipe, on revision `base`
   when the slice's start already read the work it rests on (nil: read it here, when the slice rests
   :on-top of slices not yet landed). The unit declares no cap: source-drain alone counts a drain's
   slots, before a slice starts, so one started is never kept waiting for a slot. Answers
   {:session}."
  [core project slice-id base]
  (let [sw   (ws/read-ws project slice-id)
        dw   (ws/read-ws project (drain/drain-of sw))
        plan (first (filter #(= (:plan (drain/slice-birth sw)) (:seq %)) (drain/plans dw)))
        unit (slice-session-name sw)]
    (when-let [rev (or base
                       (let [bases (rested-on-sessions project dw plan)]
                         (when (seq bases) (rested-base project slice-id bases))))]
      (place-branch! project unit rev))
    ((:open-slice! core) project slice-id unit (slice-brief! project slice-id))
    {:session unit}))

(defn- start-slice!
  "Start a slice from drain `drain-id`'s plan `plan-seq`: refused first, naming which, when the
   drain is closed, by the core or on its ledger (:drain-closed) — a slice the plan made whose unit
   never opened is closed as dropped with it, since nothing will open it; then when it holds no recipe or no census under it (:not-startable); then while the coordinator
   has not heard its newest wake (:wake-pending), when a slice an open plan rests on no longer stands
   as its :start asks (:rests-unmet), when an :on-top plan rests on an unlanded slice with no
   session (:rests-unseated) or its work cannot be read or merged (:base-failed), and as
   record-drain refuses a start (no recipe, no census under it, the plan not open) — then the slice
   workstream is made and its unit opened, briefed from the recipe. Every refusal of the plan comes
   before the slice is made; a unit that fails to open after it is refused :seat-failed. A plan
   that already started its slice — a start cut off or refused :seat-failed after the slice was
   made, dispatched again while the drain is open — opens that slice's unit, keyed by the slice,
   rather than another slice. Answers {:slice :session}."
  [core project drain-id plan-seq]
  ;; The core closes a drain before its ledger says so, and a fire may have been waiting since before.
  (let [dw (ws/read-ws project drain-id)]
    (when (or (ws/closure dw) (not (core-open? core project drain-id)))
      ;; A slice an earlier try made without opening its unit would, were the drain reopened, hold
      ;; its cap and its batch with nobody working it. Closed before the refusal retires the fire.
      (doseq [{:keys [ws-id plan]} (drain/slices dw)
              :when (and (= plan-seq plan)
                         (nil? (slice-session project ws-id))
                         (not (ws/shut? project ws-id)))]
        (ws/close! project ws-id :dropped nil :nido)
        (when (core-open? core project ws-id) ((:close! core) project ws-id :dropped)))
      (refuse! (str "No slice starts: " drain-id " is closed") :drain-closed {:ws-id drain-id :plan plan-seq})))
  ;; A drain that cannot start any slice says what it is missing before anything else is asked of
  ;; it [no-slice-without-recipe-and-census].
  (let [dw (ws/read-ws project drain-id)]
    (when-let [why (cond (nil? (drain/version dw))       "the drain has no recipe"
                         (nil? (drain/newest-census dw)) "the drain has no census under its current recipe")]
      ;; A new recipe has no census until one is read under it: an open plan's start waits for that.
      (refuse! (str "No slice starts: " why) :not-startable
               {:ws-id drain-id :plan plan-seq
                :owed? (boolean (and (nil? (ws/closure dw))
                                     (some #(= plan-seq (:seq %)) (drain/open-plans dw))))})))
  (when (wake-pending? project drain-id core)
    (refuse! (str drain-id "'s coordinator has not yet heard its newest wake") :wake-pending {:ws-id drain-id}))
  ;; Read before the slice is made, so a plan that cannot be started on what it rests on is
  ;; refused while it is still open — for the coordinator to withdraw or replace.
  (let [dw    (ws/read-ws project drain-id)
        ;; A withdrawn or replaced plan starts nothing whatever it rests on: record-drain says so.
        plan  (first (filter #(and (= plan-seq (:seq %)) (#{:open :started} (:state %))) (drain/plans dw)))
        ;; The source asked this before it fired, and a fire may wait: a slice given up on or
        ;; reopened since no longer stands as the plan asks. A slice an earlier try made is past
        ;; this, and is opened: refused, it would hold its slot with nobody working it.
        _     (when-let [unmet (and (= :open (:state plan))
                                    (seq (source-drain/unmet-rests project dw plan)))]
                (refuse! (str "Plan " plan-seq " rests on plans " (str/join ", " unmet)
                              ", which no longer stand as its start asks")
                         :rests-unmet {:ws-id drain-id :plan plan-seq :plans (vec unmet)}))
        bases (rested-on-sessions project dw plan)
        base  (when (seq bases) (rested-base project (str "plan " plan-seq) bases))
        slice (or (some #(when (= plan-seq (:plan %)) (:ws-id %)) (drain/slices dw))
                  (drain/start-slice! project drain-id plan-seq :nido))]
    {:slice slice
     :session (:session (try (open-slice! core project slice base)
                             (catch Exception e
                               (refuse! (str "Started " slice " from plan " plan-seq ", but its unit failed to open: "
                                             (ex-message e))
                                        :seat-failed {:ws-id slice}))))}))

(defn- definitive?
  "Whether refusal `e` of a fire is its answer — the drain's own records refusing the start (the
   plan not open), the drain closed, or the plan's rested-on work that cannot be merged
   (:base-failed, recorded refused below) — rather than something that may yet clear, which leaves
   the fire owed. An open plan's start refused for want of a recipe or a census (:owed?) is no
   answer: a source fires a start once, so one retired while a new recipe waits for its census
   would never start its plan, nor any plan after it."
  [e]
  (let [d (ex-data e)]
    (and (not (:owed? d))
         (or (= :drain (:refused d)) (#{:not-startable :drain-closed :base-failed} (:reason d))))))

(defn ^{:malli/schema [:=> [:cat :map :any] :any]}
  handle-fire!
  "Carry out one fire source-drain emitted: start the slice it names, or wake the coordinator with
   the census failure it reports, or with the instances its census newly reads unbound. Only an answer returns (`definitive?`): a start the drain's own
   records refuse — the plan no longer open, say — is logged, not thrown. Every other failure — the
   coordinator's wake still pending, a rested-on slice no longer standing as the plan asks, a base
   uncommitted, a rested-on slice unseated, the slice's unit not opened, a write the core refused or gave no answer to — is logged and thrown, so the
   envelope is not retired and is dispatched again on a later pass. One refused because its
   plan's rested-on work cannot be merged is recorded refused (:start-refused), which source-drain
   then fires no more, and wakes the coordinator, once per plan, to withdraw or replace it; a
   recording the drain's records do not refuse, or a wake, that fails is thrown, so the fire is
   dispatched again."
  [core {:keys [kind drain plan cause detail] :as fire}]
  (let [project (keyword (:project fire))]
    (try
      (case kind
        "start-slice"   (start-slice! core project drain plan)
        "instances-unbound" (when (has-coordinator? core project drain)
                              (wake! core project drain
                                     {:key  (str "wake:" (:id fire))
                                      :text (str "The census reads " (str/join ", " (:instances fire))
                                                 " UNBOUND: each left the claim's role while it held, so the role's"
                                                 " description lost a player because it was fixed. The drain cannot"
                                                 " exit while one is: restate the role so a fixed player stays in it,"
                                                 " or dispute the instance.")}))
        "census-failed" (when (has-coordinator? core project drain)
                         (wake! core project drain
                                {:key (str "wake:" (:id fire))
                                 :text (str "The census could not be read (" (name cause) "): " detail
                                            ". The census is the drain's reading on main: repair what keeps it from"
                                            " reading — the claim's design, say — or escalate.")})))
      (catch clojure.lang.ExceptionInfo e
        (binding [*out* *err*]
          (println (str "nido drain: " kind " on " drain " refused — " (ex-message e))))
        ;; Owed again unless it is an answer: the drain's own records refusing the start, or the
        ;; plan's rested-on work refused for good. Anything else — a wake pending, a write the
        ;; core gave no answer to, a core away — may yet clear.
        (when-not (definitive? e) (throw e))
        ;; A plan whose rested-on work cannot be merged is recorded refused, so source-drain fires
        ;; it no more, and the coordinator is told once, keyed by the fire, to replace or withdraw it.
        (when (= :base-failed (:reason (ex-data e)))
          (try (drain/refuse-start! project drain plan :base-failed (ex-message e))
               ;; The drain's records refusing it (the plan no longer cited) is their answer;
               ;; anything else failing to record it is owed again.
               (catch clojure.lang.ExceptionInfo r
                 (when-not (= :drain (:refused (ex-data r))) (throw r))
                 (binding [*out* *err*]
                   (println (str "nido drain: recording plan " plan "'s refused start failed — " (ex-message r)))))))
        (when (and (= :base-failed (:reason (ex-data e))) (has-coordinator? core project drain))
          (wake! core project drain
                 {:key (str "wake:" (:id fire))
                  :text (str "Plan " plan " cannot be started on the work it rests on: " (ex-message e)
                             ". Withdraw or replace it.")}))
        nil))))

;; ── landing ─────────────────────────────────────────────────────────────────

(defn- admitted? [o] (contains? o :events))

(defn- request-landing!
  "One landing request of slice `slice-id`, by `by`, keyed by `key` (nil: unkeyed, as the person's
   Land is): the held :merge grant spent first when its landing failed (`g`, record-drain's
   `landing-grants`), then the grant given. Asked again under the same key, each command is answered
   with what the core recorded under it, so a request is made once whatever reaches it twice.
   Answers the give's outcome."
  [core project slice-id by key g]
  (when (and (:granted? g) (:failed? g))
    ((:spend! core) project slice-id (some-> key (str "/spend"))))
  ((:grant! core) project slice-id by (some-> key (str "/give"))))

(defn ^{:malli/schema [:=> [:cat :map :project/id :workstream/id] :map]}
  land!
  "The person asking for slice `slice-id` to land: refused while a slice it rests on has not landed
   (:rests-unlanded), or until its newest review under the recipe version it runs under passed — the
   recipe's ready gates judged (:not-ready), or while anything else on it has not settled
   (:unsettled), all read by `pipeline/slice-held`. A slice whose
   :merge grant the core already holds is refused as a landing under way (:landing-under-way) unless
   its landing failed since the grant was given, when the grant is spent and given again by the
   person. Then the landing is granted on the slice in the core, whose conductor lands it in the
   slice's own session, beside its siblings; a grant the core refuses is refused (:core-refused),
   never answered as granted. A slice the coordinator has not cleared is landed as the person's
   override. Answers {:slice :override? :granted}."
  [core project slice-id]
  (let [sw  (ws/read-ws project slice-id)
        dw  (ws/read-ws project (drain/drain-of sw))
        why (pipeline/slice-held project slice-id)
        g   (drain/landing-grants project dw slice-id)]
    ;; A person's override waives the coordinator's clearance and nothing else.
    (when why (refuse! (:message why) (:reason why) {:ws-id slice-id}))
    (when (:under-way? g)
      (refuse! (str slice-id "'s landing is under way already") :landing-under-way {:ws-id slice-id}))
    (let [o (request-landing! core project slice-id "person" nil g)]
      (when-not (admitted? o)
        (refuse! (str "The core did not grant " slice-id "'s landing: " (pr-str (or (:refused o) (:error o))))
                 :core-refused {:ws-id slice-id}))
      {:slice     slice-id
       :override? (not (drain/cleared? dw slice-id))
       :granted   :granted})))

;; ── nido's acts on an autonomous drain ──────────────────────────────────────

(defn- request-key
  "The key nido's landing request at :landing-granted `n` on drain `drain-id` is asked under."
  [project drain-id n]
  (str "drain-landing/" (name project) "/" drain-id "/" n))

(defn- grantable
  "The slices of drain `w` nido may act on the landing of: cleared, admitted by `pipeline/slice-held`,
   neither landed nor closed, by the core or on its ledger — whether it may still request one is
   `landing-grants`' count's."
  [core project w]
  (for [{:keys [ws-id]} (drain/slices w)
        :let [sw (ws/read-ws project ws-id)]
        :when (and sw (drain/cleared? w ws-id)
                   (not (source-drain/landed? project ws-id))
                   (nil? (ws/closure sw))
                   (core-open? core project ws-id)
                   (readable ws-id #(nil? (pipeline/slice-held project ws-id))))]
    ws-id))

(defn- while-cleared
  "Answer `f`, or nil when slice `slice-id` does not stand cleared — read, and `f` run, under drain
   `drain-id`'s append lock, so no return of the slice falls between nido reading its clearance and
   granting its landing on it. `f` appends nothing to the drain."
  [project drain-id slice-id f]
  (ws/holding-ledger project drain-id #(when (drain/cleared? % slice-id) (f))))

(defn- advance-slice!
  "nido's acts on slice `slice-id` of autonomous drain `drain-id`: its newest landing request
   completed under its keys — a renewal whose failed grant the core still holds spends it first
   (once no turn of the slice runs; until then nothing is asked), then the give asked again,
   answered by what the core recorded or made now when it recorded none —
   then, with fewer than the cap requested, a new request when the slice holds no grant, or when
   its held grant's landing failed and no turn of it runs. Each grant is given only while the slice
   stands cleared (`while-cleared`). Answers what each request answered."
  [core project drain-id slice-id]
  (let [g      #(drain/landing-grants project (ws/read-ws project drain-id) slice-id)
        g0     (g)
        r      (last (:requests g0))
        ;; A renewal cut off before its spend: the grant it renews is still the one held.
        spend? (and r (:renews r) (:granted? g0) (= (:renews r) (:occurrence g0)))
        ;; A request whose give the core answered is done, granted or refused; one whose renewal's
        ;; spend went through but not its give gives it now. A pending spend waits for the slice's
        ;; turns, as the renewal itself did, and the give waits for the spend.
        replay (when (and r (not (and spend? (:turn-running? g0))))
                 (let [k (request-key project drain-id (:seq r))]
                   (while-cleared project drain-id slice-id
                     (fn []
                       (when spend?
                         ((:spend! core) project slice-id (str k "/spend")))
                       ((:grant! core) project slice-id "nido" (str k "/give"))))))
        g1     (if r (g) g0)
        owed?  (and (< (count (:requests g1)) drain/landing-request-cap)
                    (or (not (:granted? g1))
                        (and (:failed? g1) (not (:turn-running? g1)))))]
    (cond-> []
      replay (conj {:slice slice-id :replayed replay})
      owed?  (conj (let [n (drain/grant-landing! project drain-id
                                                 (cond-> {:slice slice-id}
                                                   (:granted? g1) (assoc :renews (:occurrence g1))))]
                     {:slice slice-id :request n
                      :granted (while-cleared project drain-id slice-id
                                 #(request-landing! core project slice-id "nido"
                                                    (request-key project drain-id n) g1))})))))

(defn ^{:malli/schema [:=> [:cat :project/id :map] :any]}
  advance!
  "nido's acts on each of `project`'s autonomous drains open in the core and on its ledger, through `core`: complete the newest
   landing request of each cleared slice `pipeline/slice-held` admits, neither landed nor closed, by
   making its keyed core writes again under the same keys, then grant the landing of each such
   slice that holds no grant, and renew the failed landing of such a slice — whether nido or the
   person gave its grant — once no turn of the slice runs, neither path past record-drain's cap per
   slice; and close the drain (`close!`'s close, by :nido) once its exit holds, no question
   or findings stand open on it, and it owes no graduation (D9) the coordinator has not recorded. Nothing on a supervised
   drain, and no grant given before it turned supervised is withdrawn. A refusal or failure on one slice or
   drain is logged and leaves the rest to act on; the next pass asks again. Answers what each grant
   and close answered."
  [project core]
  (let [;; Any exception, not a refusal's alone: a record nobody can read may throw anything, and must
        ;; not stop the drains and slices after it.
        logged (fn [what f]
                 (try (f)
                      (catch Exception e
                        (binding [*out* *err*]
                          (println (str "nido drain: " what (if (instance? clojure.lang.ExceptionInfo e) " refused — " " failed — ")
                                        (or (ex-message e) (class e)))))
                        [])))]
    (vec
     (for [w (drains project)
           :let  [open? (core-open? core project (:id w))]
           ;; One the core holds closed is done with, whether or not a pass has written that on its
           ;; ledger — save that a close on its observed exit, cut off between the two, is finished.
           :when (and (nil? (ws/closure w)) (= :autonomous (:mode (drain/autonomy w)))
                      (or open? (not (given-up-in-core? core project (:id w)))))
           r (concat
              (mapcat (fn [s] (logged (str "advancing " s " of " (:id w))
                                      #(advance-slice! core project (:id w) s)))
                      (when open? (grantable core project w)))
              (logged (str "closing " (:id w))
                      #(let [w' (ws/read-ws project (:id w))]
                         ;; A drain owing a graduation is not tried: its close would be refused
                         ;; (:graduation-owed) on every pass, and the coordinator is woken for it.
                         (when (and (nil? (ws/closure w')) (= :autonomous (:mode (drain/autonomy w'))) (drain/exit-holds? w')
                                    (empty? (drain/graduation-owed w'))
                                    ;; nor one with a question unanswered or findings open, told already
                                    (or (not (core-open? core project (:id w)))
                                        (nil? (pipeline/close-held project (:id w)))))
                           [{:closed (:id w) :exit (close-as! core project (:id w) :nido)}]))))]
       r))))
