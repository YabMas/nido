;; src/nido/review/verdict.clj
(ns nido.review.verdict
  "The design verdict: one pass after the review rounds terminate, asking whether
   the findings were the ironing-out of implementation details of a sound design,
   or evidence the design itself is wrong.

   Distinct from the in-loop warden in two ways. The warden decides whether to spend
   another fix round and is report-only (`:tools \"\"`), so it cannot read code —
   it reasons purely from what the record says. This pass is asked whether the
   design survived contact with the code, which cannot be answered without looking
   at it, so it runs with tools."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [nido.coordinator.agent :as agent]
   [nido.review.launch :as launch]
   [nido.coordinator.report :as report]
   [nido.coordinator.report.model :as claim-model]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.review.stages :as stages]))

(def ^:private fenced-json-re #"(?s)```json\s*(\{.*?\})\s*```")

(def ^:private verdicts #{:sound :strained :invalidated :standing-challenged})

(defn- bullets [xs] (str/join "\n" (map #(str "- " %) xs)))

(defn- baseline-section
  "The second yardstick. `baseline` is the :baseline record the design cited (nil
   for a pre-baseline design); `relation` is what the design declared about it.

   Two different checks live here, and the prompt keeps them apart. Whether the
   change RESPECTED its declared relation is a claim about the change: it said
   :within, so every load-bearing property should still stand. Whether the
   baseline was ACCURATE is a claim about the premise, and a design can be sound
   while resting on a baseline that was wrong — a different failure with a different
   remedy, which is why it gets its own classification rather than being rounded
   to the design being wrong."
  [baseline relation]
  (when baseline
    (str "\nWHAT THE AREA ALREADY WAS — the baseline this change was judged\n"
         "against, baselined BEFORE the design was written. These are properties\n"
         "the code relied on beforehand, with where they were read:\n"
         (str/join "\n"
                   (if (contains? baseline :model)
                     (map #(str "- [" (:id %) "] " (:statement %)
                                (when (seq (:read-at %))
                                  (str " [" (str/join ", " (:read-at %)) "]")))
                          (claim-model/claims baseline))
                     (map #(str "- " (:property %)
                                " [" (str/join ", " (:evidence %)) "]")
                          (:load-bearing baseline))))
         "\n\n"
         "The change declared itself " (str/upper-case (name (:relation relation)))
         " this design"
         (case (:relation relation)
           :within  ", meaning it needs NONE of those properties to change.\n"
           :extends ", meaning it adds without contradicting any of them.\n"
           :revisit (str ", and named these as the ones it has to break:\n"
                         (bullets (:breaks relation)) "\n"))
         "\n"
         "So there are two things to check that the invariants alone cannot tell\n"
         "you:\n"
         "1. Did it honour that declaration? A load-bearing property broken\n"
         "   WITHOUT being named in the declaration is the design failing to be\n"
         "   what it said it was — "
         (if (contains? baseline :model)
           "answer it broken in claims"
           "report it in load_bearing_broken")
         ". A property\n"
         "   the change named and broke on purpose is NOT a finding.\n"
         "2. Was the baseline right? If a finding shows a stated property is\n"
         "   simply not true of the code, the design may be sound and the BASELINE\n"
         "   wrong. Classify that finding as \"baseline\" — it means re-survey,\n"
         "   not redesign, and the two must not be confused.\n"
         (if (contains? baseline :model)
           (str "Answer each of these properties by its id in claims, as you answer the\n"
                "design's invariants — except one the change named as one it breaks.\n")
           (str "Populate load_bearing_held with the properties this round confirmed\n"
                "still stand, for the same reason the invariants held are named.\n")))))

(defn- phase-section
  "What a phase plan changes about the question being asked, or nil when the
   design lands in one go.

   Without this the verdict pass judges the middle of a migration against the end
   of it. A phased design's intermediate states are correct BY DESIGN — during an
   expand/migrate/contract, \"there is exactly one writer\" is deliberately untrue
   for the whole middle phase — so an :on-completion invariant that does not hold
   yet is the plan working, not the design failing. On the LAST phase the same
   invariant is simply owed, and excusing it there would let the plan end with
   the design never having held.

   `progress` is `record.phase/progress` over the workstream's ledger, and says
   which of the two this is. nil when the ledger could not be read, and then the
   pass is told so rather than invited to guess: an :on-completion invariant is
   reported on only when the code shows the last phase has landed."
  [phases progress]
  (when (seq phases)
    (str "\nTHIS DESIGN LANDS IN " (count phases) " PHASES, not one. Each phase is a\n"
         "separate deploy that the system has to be able to live in:\n"
         (str/join "\n"
                   (map-indexed
                    (fn [i {:keys [claim habitable exit]}]
                      (str (inc i) ". " claim
                           "\n   while live: " habitable
                           "\n   moves on when: " (:criterion exit)))
                    phases))
         "\n\n"
         (cond
           (nil? progress)
           (str "Which phase is current could not be read. An invariant marked \"holds on\n"
                "completion\" is NOT expected to hold before the last phase lands — report\n"
                "it only if the code shows the final phase has landed and it still does not\n"
                "hold.\n")

           (:next progress)
           (str "THIS CHANGE IS PHASE " (:current progress) " OF " (:of progress)
                " — not the last. An invariant marked\n"
                "\"holds on completion\" is NOT expected to hold yet. Finding that one does\n"
                "not hold is the plan working as written — do not report it as broken.\n")

           :else
           (str "THIS CHANGE IS PHASE " (:current progress) " OF " (:of progress)
                " — the LAST. Every invariant is owed\n"
                "now: judge one marked \"holds on completion\" as required, exactly as you\n"
                "judge the others.\n"))
         "Invariants marked \"holds always\" are the ones that must be true at\n"
         "EVERY phase boundary, including this one; judge those normally.\n")))

(defn- advice-items
  "`v`'s advice to a person as items, each stamped with the verdict entry it was
   first given in: its `:advice`, or for a verdict recorded before advice was
   itemised its whole `:needs` as one item. An item with no `:since-seq` was
   given in `v` itself, the entry a carried verdict was carried from."
  [v]
  (let [here (or (:carried-from v) (:seq v))]
    (into []
          (map (fn [item] (cond-> item (and here (nil? (:since-seq item))) (assoc :since-seq here))))
          (or (:advice v)
              (when-not (str/blank? (str (:needs v))) [{:text (str/trim (str (:needs v)))}])))))

(defn- advice-line
  "An advice item as a person reads it: its age from the entry it was first given in."
  [{:keys [text since-seq]}]
  (str (when since-seq (str "(owed since entry " since-seq ") ")) text))

(defn- advice-list
  "`items` numbered, for a judge to keep by index in `advice_kept`."
  [items]
  (str/join "\n" (map-indexed (fn [i item] (str i ": " (advice-line item))) items)))

(defn- prior-verdict-section
  "The standing answer — what this pass last concluded about this same design
   record — and what a fresh pass owes it.

   Every input this judgment rests on moves slowly or not at all: the design
   record, the baseline it cites, the project stance. Only the run's findings
   are new. Without the standing answer a branch reviewed six times produces six
   independent opinions rather than one held position: each rewrites the
   outstanding question in fresh prose, so a reader of the ledger sees six
   decisions where there is one, and two of them can contradict each other about
   whether an invariant is broken with neither knowing the other exists.

   Offered as a default to confirm or overturn, never as a ruling to defer to —
   the same footing `prompts/answered-block` puts an earlier round's closes on.
   The design's own :rejected list does this for alternatives somebody else
   proposed; nothing did it for a decision this pass raised itself.

   It is named by ledger entry and run, never by round alone: its :round numbers
   another run's rounds, and a judge shown only that cited `round 6` in an entry
   headed `after round 3`. `moved` is `moved-since` — nil when the tree that
   verdict read is not known. A judge told the verdict stands `unless this round
   moved it` answered `nothing moved` over three layers edited between runs,
   because between runs is not this round. `parks` is what keeps the prior's
   unmet invariants unmet — see `still-unmet`."
  [prior moved parks]
  (when prior
    (str "\nWHAT YOU CONCLUDED LAST TIME, about this same design record — ledger\n"
         "entry " (or (:carried-from prior) (:seq prior))
         (when-let [r (:run-id prior)] (str ", reached by run " r))
         ", after its round " (:round prior) " — verdict " (name (:verdict prior)) ":\n"
         (:reason prior) "\n"
         (when-let [b (seq (:invariants-broken prior))]
           (str "It named these invariants contradicted:\n"
                (bullets (map #(str (:invariant %) " — by " (:finding %)) b)) "\n"))
         (when-let [b (seq (:invariants-unmet prior))]
           (str "It named these invariants UNMET — the design holds them, the code fell\n"
                "short:\n"
                (bullets (map #(str (:invariant %) " — by " (:finding %)) b)) "\n"))
         (when-let [b (seq (:load-bearing-broken prior))]
           (str "And these load-bearing properties broken without being declared:\n"
                (bullets (map #(str (:invariant %) " — by " (:finding %)) b)) "\n"))
         (when-let [u (seq (:unraised prior))]
           (str "It found these defects in the code that no round raised:\n"
                (bullets (map #(str (:where %) " — " (:what %)) u)) "\n"))
         (when-let [items (seq (advice-items prior))]
           (str "And it advised a person:\n" (advice-list items) "\n"))
         "Round numbers in it are that run's. Cite it by its entry, never as `round N`.\n"
         (cond
           (seq (:labels moved))
           (str "\nSINCE THAT VERDICT THESE LAYERS CHANGED: " (str/join ", " (:labels moved)) ".\n"
                "It did not read them as they are now, so read them before you answer\n"
                "that nothing moved. Re-check each piece of its advice against them, and\n"
                "drop any that names a fixer or a repair of that earlier run — this run's\n"
                "fixers are the ones in the round history above.\n")

           (pos? (or (:gone moved) 0))
           (str "\nSince that verdict " (:gone moved) " patch(es) it read have left the\n"
                "stack. Read what the stack holds now before you answer that nothing moved.\n")

           moved
           "\nThe tree is the one that verdict read: no layer has changed since.\n")
         (when (and (seq (:invariants-unmet prior)) (seq parks))
           (str "\nThese parks are still open:\n"
                (bullets (map #(str (:id %) " " (:title %)) parks)) "\n"
                "So every invariant it named unmet STAYS unmet unless you name what\n"
                "changed in the code: put it in unmet_lifted with that change. Listed\n"
                "as held without one, it is recorded unmet all the same.\n"))
         "\n"
         "That verdict STANDS unless something moved it, and your job is to say\n"
         "which:\n"
         "- Nothing moved: reach the same verdict and say so in a line. Keep each\n"
         "  piece of its advice by index in `advice_kept` — it is addressed to a\n"
         "  person who may not have acted on it yet, and it is carried in its own\n"
         "  words with its age, so do NOT copy or restate it in `needs`.\n"
         "  And do NOT answer `unchanged` — copy every defect above that is still\n"
         "  in the code into `unraised` as it stands. A pointer to an earlier\n"
         "  verdict is lost the moment the earlier verdict stops being shown.\n"
         "- Something moved: name WHAT — a layer that changed, a finding that\n"
         "  contradicts it, an invariant this round confirmed, a boundary since\n"
         "  repaired — and reach the verdict that follows from it. Keep in\n"
         "  `advice_kept` the advice that still stands; leave out what it answered.\n"
         "Overturning it is allowed. Re-deriving it from scratch is not.\n")))

(defn- amended-section
  "What a verdict against the record this one superseded left for later, put to
   the judge to carry or let go — `amended` is `stages/across-amendment`: its
   `:unraised` rows and its advice, see `advice-items`. Its verdict is not offered, since it judged
   another record; these are, because the judge is the one reader that writes
   `unraised` and `needs`, and what it is never shown is lost after the first run
   on the new record — one question about the phase boundary was answered from
   scratch three times, in three wordings, across two amendments."
  [{rows :unraised :as amended}]
  (let [items (when amended (advice-items amended))]
    (when (or (seq rows) (seq items))
      (str "\nBEFORE THE DESIGN RECORD WAS LAST AMENDED, the verdict against the record\n"
           "it replaced left these. That verdict judged another record, so do not weigh\n"
           "its conclusion.\n"
           (when (seq rows)
             (str "It found these defects in the code that no round raised, and the\n"
                  "amendment does not name them:\n"
                  (bullets (map #(str (:where %) " — " (:what %)) rows)) "\n"
                  "Read each defect where it stands now, and copy every one still in the\n"
                  "code into `unraised` under the bar below.\n"))
           (when (seq items)
             (str "It advised a person:\n" (advice-list items) "\n"
                  "Re-check each piece against what the amendment changed. Keep what still\n"
                  "stands by index in `advice_kept`; leave out what the amendment answered.\n"))))))

(defn- out-of-scope-section
  "What each layer's brief declared out of scope — `toc`, `stages/build-toc`'s
   table — or nil when no layer declared anything.

   Every reviewer is told an Out of scope is a prohibition, so what one names is
   a thing no round could raise. A judge not shown them read a gap a brief had
   deferred on purpose as the reviewers being blind to it, and said so in its
   reason."
  [toc]
  (when-let [rows (seq (filter #(not (str/blank? (str (:out-of-scope %)))) toc))]
    (str "\nWHAT EACH LAYER DECLARED OUT OF SCOPE — every reviewer was told this is a\n"
         "prohibition, so no round could raise what it names:\n"
         (bullets (map #(str (or (:label %) "the branch") ": " (:out-of-scope %)) rows)) "\n"
         "A gap one of these names was DEFERRED by its brief, not missed by a reviewer:\n"
         "say which in your reason. Where it defers an invariant marked \"holds always\",\n"
         "the brief contradicts the design — say so in needs.\n")))

(defn- set-aside-section
  "What reviewers of this run saw and judged below the bar for a finding —
   `rows`, the carry's `:set-aside` — numbered, or nil when there is none. Each
   is a reading somebody already paid for: a judge not shown one re-derived a
   record/code mismatch a round-1 reviewer had named and set aside, at the cost
   of a whole pass.

   Ruled one by one, by index, in `set_aside_ruled`. Asked only to confirm or
   dismiss them, a judge recorded no dismissal anywhere — the next run raised the
   same observation as a fresh finding — or let an earlier verdict's advice on a
   neighbouring subject stand in for the ruling."
  [rows]
  (when (seq rows)
    (str "\nSEEN AND SET ASIDE BY A REVIEWER OF THIS RUN — below the bar for a finding:\n"
         (->> rows
              (map-indexed (fn [i {:keys [layer round observation why]}]
                             (str i ": " (or layer "the branch") (when round (str ", round " round)) ": "
                                  observation
                                  (when-not (str/blank? (str why)) (str " — set aside: " why)))))
              (str/join "\n"))
         "\nRule EACH in set_aside_ruled, by its index, against the code as it is now —\n"
         "a fresh reading, even where an earlier verdict's advice covers the same\n"
         "subject. Confirmed: it is also a row in `unraised` (a defect) or in `needs`\n"
         "(the record and the code disagree). Dismissed: the evidence says why it is\n"
         "not one. These are not findings: never name one in findings_classified.\n")))

(defn- standing-section
  "The terminal warden's standing items — `report/stopped-on`'s `:standing` —
   numbered, so the judge can answer one by its index, or nil when there are
   none.

   A standing item names something no finding covers, so the verdict pass is
   the only reader after the loop that can check one against the code. Answered
   in prose, it stayed open everywhere a person reads: the payload published the
   warden's question beside a verdict that had already run the tests it asked
   for. By index, never by rewording, because the fold that retires an answered
   item matches it exactly."
  [standing]
  (when (seq standing)
    (str "\nSTANDING — what the last warden knew was open and handed to nobody:\n"
         (->> standing
              (map-indexed (fn [i item] (str i ": " item)))
              (str/join "\n"))
         "\nWhere the code settles one, put it in standing_answered with its\n"
         "index and the answer. Leave out any you could not settle — those stay\n"
         "open.\n")))

(defn- standing-text
  "A standing item as a person reads it: the warden's `:what` when the item is
   the map `report/stopped-on` builds, the item itself when it is a sentence."
  [item]
  (str (if (map? item) (:what item) item)))

(defn ^{:malli/schema [:=> [:cat :any :any] :boolean]}
  answers-standing?
  "Whether a verdict's `standing-answered` answers `item`, one of a run's
   standing items. By value — the item recorded on the answer under `:standing`.
   The `:item` text is compared as well, against the item printed whole, for a
   verdict recorded before answers carried the item: such a verdict is still
   carried forward, and its `:item` holds exactly that printed form."
  [answered item]
  (boolean (some #(or (and (contains? % :standing) (= item (:standing %)))
                      (= (str item) (:item %)))
                 answered)))

(def ^:private inherited-questions
  "Why nothing in the loop could answer an inherited row, by its `:question`.
   Each is a row this pass is the only reader of, so the judge is told it is
   being asked rather than shown context."
  {:unplaced "no layer of this stack holds its file, so no reviewer was shown it"
   :unruled  "no warden ever ruled on it — the run that left it never reached one"})

(defn- inherited-section
  "What the last run left owed that this one never answered — `inherited`, each
   row by id — or nil when there is none.

   Answered by id and with evidence, because the answer is folded back onto the
   row: `settled` marks it `:answered`, so the status, the `:review` entry and
   the gate stop counting it. An answer in prose can be joined to no row, and
   a run whose rounds were all quiet would publish `unresolved` over rows its
   own verdict had found repaired.

   A row tagged with a `:question` is one only this pass can answer — see
   `inherited-questions`."
  [inherited]
  (when (seq inherited)
    (str "\nLeft owed by the LAST run of this workstream and answered by nobody in\n"
         "this one. They are still open on the branch, whatever the rounds above say:\n"
         (->> inherited
              (map (fn [{:keys [id title where disposition question]}]
                     (str "- " id " " title (when where (str " (" where ")"))
                          (when disposition (str " — ruled " (name disposition)))
                          (when-let [q (inherited-questions question)]
                            (str "\n  QUESTION FOR YOU: " q)))))
              (str/join "\n"))
         "\nWhere the code settles one — the defect is gone, or never was — put it\n"
         "in inherited_answered by its id, with the file:line that shows it. One\n"
         "you leave out stays owed, and the run ends unresolved over it.\n")))

(defn- repaired-unread-section
  "The run's own open rows beside a repair no round read after it — a
   `repaired-unread` — or nil when there is none. Answered as an inherited row
   is, by id with evidence, so `settled` can take each one it answers off what
   the run owes."
  [rows]
  (when (seq rows)
    (str "\nOPEN BESIDE A REPAIR NO ROUND RE-READ — a fixer landed an edit for each\n"
         "of these, and either said part of it is still owed or no reviewer read\n"
         "the code after it:\n"
         (->> rows
              (map (fn [{:keys [handle id title where]}]
                     (str "- " (or handle id) " " title (when where (str " (" where ")")))))
              (str/join "\n"))
         "\nWhere the code shows one repaired, put it in inherited_answered by its\n"
         "id, with the file:line that shows it. One you leave out stays open.\n")))

(defn- closed-section
  "The findings whose last ruling was a warden's close — `closed`, as
   `closed-across-run` reads them — or nil when there is none.

   The warden cannot read code, so it closes on what the record says; this pass
   reads the code. Where the two disagree the close was counted settled and the
   verdict's objection reached a person only as advice, three rounds running on
   one run. Named by handle so `contested_closes` reopens exactly that finding."
  [closed]
  (when (seq closed)
    (str "\nCLOSED BY THE WARDEN — it ruled these settled without reading the code:\n"
         (->> closed
              (map (fn [{:keys [handle id title authority because]}]
                     (str "- " (or handle id) " " title
                          (when authority (str " — closed as " (name authority)))
                          (when-not (str/blank? (str because)) (str ": " because)))))
              (str/join "\n"))
         "\nWhere the code or the design shows a close was wrong, put it in\n"
         "contested_closes by its handle with the reason. It reopens as a question\n"
         "for a person; do not contest a close you merely would have worded\n"
         "differently.\n")))

(defn- not-landed
  "The rows of a `stages/fix-outcomes` whose fixer got nothing into the code.
   The landed rest reach this pass inside the round history, accounts and all."
  [fix-outcomes]
  (remove #(= :landed (:outcome %)) fix-outcomes))

(defn- not-landed-section
  "What the loop's fixers were handed and did not get into the code — a
   `not-landed` — or nil when there is none.

   The judge reads the code, so a finding whose repair was written and put back
   is, to it, a finding nobody repaired: it finds the defect in the tree and
   prescribes the fix. One judge did exactly that on a `fix-rolled-back` run, in
   nearly the words of the account the refused fixer had written. A refused
   row's commit is the one thing it needs and the reviewers could not use — it
   has tools, and `jj show` on the commit is the edit.

   Accounts are rendered whole, as the landed ones are in the round history:
   cutting these would make the repairs this reader cannot see the ones it reads
   least of. A fixer's refusal is ARGUED, never declined: this reader holds the
   warden's `declined` rulings too, and `prompts/fixer-declines-block` says
   what one word for both costs."
  [rows]
  (when (seq rows)
    (str "\nNOT IN THE CODE — what the loop's fixers were handed and did not land.\n"
         "A finding still true in the tree you read may be one of these.\n"
         "- REFUSED: the repair was written, rebasing the layers above it onto\n"
         "  the edit conflicted, and it was put back. `jj show <commit>` is the\n"
         "  edit. Where one is what the branch needs, say \"recover the repair at\n"
         "  <commit>\" in `needs` rather than describing how to build it again.\n"
         "- ARGUED: a fixer read the findings and argued for changing nothing.\n"
         "  The argument is evidence to weigh, not a ruling.\n"
         "- LEFT OPEN: a fixer landed an edit and said these are NOT repaired by\n"
         "  it — a remedy it narrowed, a residual it could not finish, or a\n"
         "  dispute. Its words per finding are below.\n"
         "- NEVER STARTED: no fixer read the findings at all. They are untried,\n"
         "  not resisted — their coming back is no pressure on the design.\n\n"
         (->> rows
              (map (fn [{:keys [outcome layer round commit conflicted exit-code
                                findings account]}]
                     (str "- " (or layer "the branch") ", round " round ", "
                          (case outcome
                            :refused   (str "REFUSED"
                                            (when commit (str " — commit " commit))
                                            (when (seq conflicted)
                                              (str ", conflicted "
                                                   (str/join ", " conflicted))))
                            :declined  (if commit
                                         (str "LEFT OPEN beside the edit it landed at " commit)
                                         "ARGUED — no edit was written")
                            :unstarted (str "NEVER STARTED"
                                            (when (some? exit-code)
                                              (str " (exit " exit-code ")"))
                                            " — no fixer read these")
                            (name outcome))
                          "\n"
                          (->> findings
                               (map (fn [{:keys [id title answer evidence]}]
                                      (str "    · " id (when title (str " " title))
                                           (when answer
                                             (str " — " (str/upper-case (name answer)) ": " evidence))
                                           "\n")))
                               (apply str))
                          (when-not (str/blank? (str account))
                            (str (cond
                                   (not= :declined outcome) "  the fixer said of the edit that was put back: "
                                   commit "  the fixer's account of the edit it landed: "
                                   :else  "  the fixer's argument for changing nothing: ")
                                 account "\n")))))
              (apply str)))))

(defn- unverified-section
  "The landed repairs whose fixer says it ran nothing to check them — its
   VERIFIED line, `stages/fixer-verified` — or nil when every landed repair was
   checked. A repair nobody ran reads in the round history exactly like a
   REPL-checked one, and this judge was left to find the difference in the
   fixer's prose, or to restate it in `needs` when it happened to read it."
  [fix-outcomes]
  (when-let [rows (seq (filter #(and (= :landed (:outcome %))
                                     (some? (:verified %))
                                     (not (:ran? (:verified %))))
                               fix-outcomes))]
    (str "\nLANDED AND UNVERIFIED — the fixer ran nothing that checks these repairs.\n"
         "Weigh them as untested; a verification they owe is `needs`, not a\n"
         "broken invariant:\n"
         (->> rows
              (map (fn [{:keys [layer round commit findings verified]}]
                     (str "- " (or layer "the branch") ", round " round
                          (when commit (str ", landed " commit))
                          ": " (str/join ", " (map :id (remove :answer findings)))
                          " — " (if (str/blank? (str (:what verified)))
                                  "it wrote no VERIFIED line"
                                  (:what verified))
                          "\n")))
              (apply str)))))

(defn- opening
  "The sentence the judge starts from: how the loop ended, and whether what it
   wanted repaired is in the code it is about to read.

   The status is named, not glossed. Its glosses are
   `tasks.nido-review/diff-remedies`, addressed to an operator and out of this
   band's reach, and a second copy here would drift from them. Whether the
   repairs are in is read off the fix record rather than off the status,
   because it is a fact about the record: a run can stop on a status that says
   nothing about repairs while an earlier round's refusal or decline still
   stands."
  [status not-landed]
  (str "You are judging whether a DESIGN survived a code review, not whether the code\n"
       "is correct. The review loop has finished"
       (when status (str ", on `" (name status) "`"))
       ".\n"
       (if (seq not-landed)
         (str "What its fixers landed is in the code. Not everything they were handed\n"
              "is — see NOT IN THE CODE below.\n\n")
         "What its fixers landed is in the code.\n\n")))

(defn- drift-section
  "What the judge is told when the run ended because the working copy moved under it: the files
   on disk are not the tree the reviewers read, so reading them judges code nobody reviewed — a
   judge left to find this out for itself reported the stale copy and judged a third tree. Empty
   when nothing moved."
  [{:keys [reviewed-at now stale?] :as drift}]
  (if-not drift
    ""
    (str "THE WORKING COPY MOVED UNDER THIS RUN, which is why it ended.\n"
         (if reviewed-at
           (str "The reviewers read the tree at " reviewed-at ". Judge THAT tree: read files\n"
                "with `jj file show -r " reviewed-at " <path>`, not off the disk.\n")
           (str "No revision was pinned for what the reviewers read; say in your reason which\n"
                "tree you judged.\n"))
         (cond
           stale? (str "jj refuses this copy as stale: the files on disk are neither that tree\n"
                       "nor the rewritten one, so do not read them as either.\n")
           now    (str "The working copy is now at " now ", which no reviewer read.\n"))
         "\n")))

(defn- repl-clause
  "Where the judge may run unit tests: the session's nREPL by its port; with none, the shell
   command `{:none why :tests cmd}` names; or — `{:none why}`, or nil when no answer was resolved —
   nowhere. Named rather than left to the judge, which otherwise looks for a REPL itself, finds
   none in a jj worktree or one serving another checkout, and hands every test-settled invariant
   to a person, each restating why."
  [repl]
  (cond
    (:port repl)
    (let [port (:port repl)]
      (str "  and the unit tests this session's nREPL can load: port " port ", through\n"
           "  `clj-nrepl-eval -p " port " '<form>'`. Load what this branch changed, from\n"
           "  this worktree, before you run its tests.\n"))

    (:tests repl)
    (str "  and the unit tests, from the shell in this worktree: `" (:tests repl) "`.\n"
         "  No REPL serves it (" (:none repl) "), and another checkout's\n"
         "  does not hold this tree, so never use one.\n")

    :else
    (str "  — but no unit test: no REPL serves this worktree ("
         (or (:none repl) "none was resolved for this run") ").\n"
         "  Do not look for one, nor use another checkout's. That is one fact about\n"
         "  the run, already recorded on it: an invariant only a test settles is\n"
         "  unverified, naming that test and nothing more.\n")))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  build-prompt
  "The verdict prompt. `design` is the workstream's :design record, `baseline` the
   :baseline record it cited (nil when it predates them), `findings` the findings
   still open at the end, `history` the per-round digest, `prior` the last
   verdict against this same design record in the current phase (nil when there
   is none), `status`
   the run's terminal status, and `fix-outcomes` the run's
   `stages/fix-outcomes`. `progress` is where the workstream stands in the
   design's phase plan (`record.phase/progress`), nil when unphased or unread.
   `inherited` is what the last run left owed that this one never answered —
   `stages/unanswered-inherited` — which no round's findings mention, so a judge
   shown only those says `nothing is open` beside an entry that lists them.
   `standing` is the terminal warden's standing list, see `standing-section`,
   and `closed` the findings the run's last word on was a warden's close, see
   `closed-section`. Each inherited row may carry `:question`, see
   `inherited-section`. `repaired-unread` is the run's own rows beside a repair
   no round re-read, see `repaired-unread-section`. `moved` and `parks` say
   what has happened to `prior` since it was reached; see `prior-verdict-section`. `amended` is the rows a
   verdict against a superseded record left that the amendment does not name,
   see `amended-section`. `drift` is the run's `:drift` when it ended on the working copy moving,
   see `drift-section`. `toc` is the stack's table of contents, see
   `out-of-scope-section`, `set-aside` what reviewers set aside, see
   `set-aside-section`, and `repl` the run's `stages/session-repl`, see `repl-clause`. An
   envisioned design's claims are what `report.model/claims` reads of it: what it rests on, with
   what each says where `stages/discover-design-record` resolved it."
  [{:keys [design baseline stance findings inherited repaired-unread closed history rounds prior status
           fix-outcomes progress standing moved parks amended drift toc set-aside repl]}]
  (str
   (opening status (not-landed fix-outcomes))
   "Read the code where you need to — you have tools, and the question cannot be\n"
   "answered from the diff summary alone.\n\n"
   (drift-section drift)
   "THE DESIGN THIS CHANGE COMMITTED TO:\n"
   (if (:envisioned design)
     (str "Summary: " (:summary design) "\n")
     (str "Shape: " (:shape design) "\n"))
   ;; A design in the shared model names its claims, and the judge answers each by its id in
   ;; claims; an envisioned one names the claims it rests on, which the project's design states;
   ;; the shape before both lists bare clauses.
   (cond
     (:envisioned design)
     (str "Claims the design rests on — answer each by its id in claims:\n"
          (bullets (map (fn [{:keys [id statement about]}]
                          (str "[" id "] " statement
                               (when (seq about) (str " (owner: " (first about) ")"))
                               " [holds " (name (get (:holds design) id :always)) "]"))
                        (claim-model/claims design))))

     (contains? design :model)
     (str "Claims — answer each by its id in claims:\n"
          (bullets (map (fn [{:keys [id statement]}]
                          (str "[" id "] " statement
                               " [holds " (name (get (:holds design) id :always)) "]"))
                        (claim-model/claims design))))

     :else
     (str "Invariants:\n"
          (bullets (map (fn [i]
                          (let [{t :invariant h :holds} (report/invariant i)]
                            (str t " [holds " (name h) "]")))
                        (:invariants design)))))
   "\n"
   (phase-section (:phases design) progress)
   (when-let [r (seq (:rejected design))]
     (str "Already rejected (a finding re-proposing one of these is ANSWERED,\n"
          "not evidence against the design — unless the reason no longer holds):\n"
          (bullets (map #(str (:alternative %) " — because " (:why-not %)) r)) "\n"))
   (when-let [a (seq (:assumes design))]
     (str "What this change ASSUMED about the area's current design. If a finding\n"
          "shows an assumption was false, the design may have been sound and the\n"
          "premise wrong — say so, it is a different failure:\n"
          (bullets (map :about a)) "\n"))
   (baseline-section baseline (:baseline design))
   "\n"
   (when stance
     (str "PROJECT STANCE — framing only, never cite it against a specific\n"
          "finding:\n" stance "\n\n"))
   (out-of-scope-section toc)
   "Rounds run: " rounds "\n"
   "Round history (findings + what was fixed):\n" (pr-str history) "\n"
   (not-landed-section (not-landed fix-outcomes))
   (unverified-section fix-outcomes)
   "\n"
   "Findings still open at the end. Each carries the reach the reviewer assigned:\n"
   "local (a defect inside the current design), structural (about where a\n"
   "boundary sits — the reviewer saw shape without intent), or unclear. The\n"
   "structural ones are what you are really here to adjudicate: the reviewer\n"
   "could not see the design, and you can.\n"
   (if (seq findings)
     (->> findings
          (map-indexed (fn [i f] (str i ": [P" (:priority f) "/"
                                      (name (or (:reach f) :unclear)) "] "
                                      ;; What NOT IN THE CODE names a finding by,
                                      ;; and a launch that never started names
                                      ;; its findings by nothing else.
                                      (when-let [h (or (:handle f) (:id f))] (str h " "))
                                      (:title f) " — " (:body f))))
          (str/join "\n"))
     "(none)")
   "\n"
   (inherited-section inherited)
   (repaired-unread-section repaired-unread)
   (closed-section closed)
   (set-aside-section set-aside)
   (standing-section standing)
   ;; Last, so the judge reads this round's evidence before it is reminded what
   ;; it already decided — the standing answer is what the new evidence is
   ;; weighed against, not the frame it is read through.
   (prior-verdict-section prior moved parks)
   (amended-section amended)
   "\n"
   "Return EXACTLY one fenced ```json block, nothing after it:\n"
   "{\"verdict\": \"sound|strained|invalidated|standing_challenged\",\n"
   " \"reason\": \"...\",\n"
   (when (or (claim-model/by-id? design) (contains? baseline :model))
     " \"claims\": [{\"id\": \"...\", \"status\": \"held|broken|unverified\", \"because\": \"...\"}],\n")
   (when-not (claim-model/by-id? design)
     (str " \"invariants_held\": [\"...\"],\n"
          " \"invariants_unverified\": [{\"invariant\": \"...\", \"missing\": \"...\"}],\n"
          " \"invariants_broken\": [{\"invariant\": \"...\", \"finding\": \"...\"}],\n"))
   (when (and baseline (not (contains? baseline :model)))
     (str " \"load_bearing_held\": [\"...\"],\n"
          " \"load_bearing_broken\": [{\"invariant\": \"...\", \"finding\": \"...\"}],\n"))
   " \"findings_classified\": [{\"finding\": \"...\", \"as\": \"implementation|design|stance|baseline\"}],\n"
   " \"unraised\": [{\"where\": \"file:line\", \"what\": \"...\", \"finding\": null}],\n"
   " \"standing_answered\": [{\"index\": 0, \"answer\": \"...\"}],\n"
   " \"inherited_answered\": [{\"id\": \"...\", \"evidence\": \"file:line — ...\"}],\n"
   " \"contested_closes\": [{\"id\": \"...\", \"reason\": \"...\"}],\n"
   " \"set_aside_ruled\": [{\"index\": 0, \"ruling\": \"confirmed|dismissed\", \"evidence\": \"file:line — ...\"}],\n"
   " \"unmet_lifted\": [{\"invariant\": \"...\", \"changed\": \"file:line — ...\"}],\n"
   " \"pressure\": \"...\",\n"
   " \"needs\": \"...\",\n"
   " \"advice_kept\": [0]}\n\n"
   (when (or (claim-model/by-id? design) (contains? baseline :model))
     (str "- claims: one row per bracketed id listed above, by that id. broken\n"
          "  needs because to name the finding or the code that breaks it;\n"
          "  unverified needs because to name what is missing, as below.\n"))
   "- findings_classified: name each finding by the handle shown before its\n"
   "  title, then say what it is. Only findings: a set-aside is ruled in\n"
   "  set_aside_ruled.\n"
   "- unraised: every DEFECT you found in the code that no round raised,\n"
   "  one row each, located at a file and line — whatever the verdict. It is\n"
   "  the only way such a defect reaches the next run's reviewers, and they\n"
   "  flag only what meaningfully impacts correctness, performance, security\n"
   "  or maintainability and is provably a problem, so hold a row to that bar:\n"
   "  one they would never raise comes back to you unraised, run after run.\n"
   "  A stale docstring or comment, a test name, a label, naming or style is\n"
   "  NOT a defect here: it is tidying, a chore for a person, and goes in\n"
   "  needs. So does a defect in a file this change does not touch. A row\n"
   "  about a finding the rounds did raise names its handle in `finding`;\n"
   "  it is already counted, so prefer leaving it out.\n"
   "- unverified: only an invariant whose evidence is OUT OF YOUR\n"
   "  REACH. From this worktree you can read any file, diff it against trunk\n"
   "  (`jj diff -r 'trunk()..@'`), grep it, and run the project's cheap checks\n"
   (repl-clause repl)
   "  Do those BEFORE you answer: an\n"
   "  invariant one of them settles is not unverified, it is unchecked, so\n"
   "  check it. What you cannot do here — an integration-tagged or other slow\n"
   "  suite, another platform, a live system, a decision only a person can\n"
   "  make — is what may be owed. Each such row names what to run or\n"
   "  decide AND why you could not. An invariant whose only evidence is a test\n"
   "  you could not run, or one your needs says is still to be verified,\n"
   "  is unverified and never held: held means you confirmed it.\n"
   "- inherited_answered: only ids from the left-owed list or the open-beside-\n"
   "  a-repair list above, each with the evidence in the code. Leave it empty\n"
   "  when there is neither list.\n"
   "- contested_closes: only handles from the closed-by-the-warden list.\n"
   "- set_aside_ruled: one row for EVERY index in the set-aside list, each\n"
   "  with the file:line its ruling rests on. Empty when there is no list.\n"
   "- unmet_lifted: only invariants your last verdict named unmet, each with\n"
   "  what changed in the code since. Leave it empty otherwise.\n"
   "- needs: what a PERSON should do or decide — advice, a record to amend,\n"
   "  a chore before landing. Never a defect in the code; those go in\n"
   "  unraised. Never a structural pressure; that goes in pressure. Only NEW\n"
   "  advice: what an earlier verdict advised is kept by index in advice_kept,\n"
   "  never copied here. Leave it empty when there is nothing new to say.\n"
   "- advice_kept: the indexes of the earlier verdict's advice that still\n"
   "  stands. Empty when it showed none, or none still stands.\n"
   "- pressure: where a boundary of the design is under structural pressure,\n"
   "  whether findings clustered on it or you found it reading the code with\n"
   "  no finding at all. Empty when there is none.\n"
   "- sound: the findings were implementation details. THIS IS THE EXPECTED\n"
   "  OUTCOME. Name held the invariants this round actually confirmed —\n"
   "  that is the point of the verdict, not a formality.\n"
   "- strained: the design holds, but a boundary is visibly under pressure —\n"
   "  findings clustering on one cut, the same argument recurring, or a\n"
   "  pressure you found reading the code when the rounds raised nothing.\n"
   "  Ship it, but say where the pressure is, in pressure.\n"
   "- invalidated: the findings contradict a named invariant; the design itself\n"
   "  is wrong. REQUIRES a broken invariant and needs.\n"
   "- standing_challenged: the finding is right, the change is right, and the\n"
   "  PROJECT STANCE is what needs to move. Rare. REQUIRES needs.\n\n"
   "Do not reach for invalidated because the review was noisy. A design is only\n"
   "invalidated when you can name the invariant that cannot hold."))

(defn- by-id
  "A judge's `[{id <k>}]` answer as `[{:id :<k>}]`, dropping any row missing
   either half: an id with no evidence is the silence the slot replaces, and
   evidence with no id answers nothing in particular."
  [rows k]
  (into []
        (keep (fn [row]
                (let [id (str/trim (str (:id row)))
                      v  (str/trim (str (get row k)))]
                  (when-not (or (str/blank? id) (str/blank? v))
                    {:id id k v}))))
        rows))

(defn- bare-claim
  "A claim id as the design states it. The prompt renders ids in brackets and a
   judge quotes them back so."
  [x]
  (str/replace (str/trim (str x)) #"^\[|\]$" ""))

(defn ^{:malli/schema [:=> [:cat :string :any :any] :map]}
  parse
  "Last fenced ```json block -> verdict map, or nil when absent/unparseable/unknown.
   nil is a non-answer, not a verdict: the caller records nothing rather than
   inventing one."
  [text round design-seq]
  (when-let [body (some-> (when (string? text) (last (re-seq fenced-json-re text)))
                          second)]
    (try
      (let [m (json/parse-string body true)
            v (keyword (str/replace (str (:verdict m)) "_" "-"))]
        (when (verdicts v)
          (cond-> {:format :design-verdict
                   :verdict v
                   :round round
                   :design-seq design-seq
                   :reason (str (:reason m))}
            (seq (:invariants_held m))
            (assoc :invariants-held (mapv str (:invariants_held m)))

            (seq (:invariants_unverified m))
            (assoc :invariants-unverified
                   (into []
                         (keep (fn [{:keys [invariant missing]}]
                                 (when-not (str/blank? (str invariant))
                                   {:invariant (str/trim (str invariant))
                                    :missing   (str/trim (str missing))})))
                         (:invariants_unverified m)))

            (seq (:invariants_broken m))
            (assoc :invariants-broken
                   (mapv #(-> {:invariant (str (:invariant %))
                               :finding   (str (:finding %))})
                         (:invariants_broken m)))

            (seq (:claims m))
            (assoc ::claims
                   (into []
                         (keep (fn [{:keys [id status because]}]
                                 (let [id     (bare-claim id)
                                       status (keyword (str/lower-case (str/trim (str status))))]
                                   (when (and (not (str/blank? id))
                                              (#{:held :broken :unverified} status))
                                     {:id id :status status
                                      :because (str/trim (str because))}))))
                         (:claims m)))

            (seq (:load_bearing_held m))
            (assoc :load-bearing-held (mapv str (:load_bearing_held m)))

            (seq (:load_bearing_broken m))
            (assoc :load-bearing-broken
                   (mapv #(-> {:invariant (str (:invariant %))
                               :finding   (str (:finding %))})
                         (:load_bearing_broken m)))

            (seq (:findings_classified m))
            (assoc :findings-classified
                   (into []
                         (keep #(let [as (keyword (str (:as %)))]
                                  (when (#{:implementation :design :stance :baseline} as)
                                    {:finding (str (:finding %)) :as as})))
                         (:findings_classified m)))

            (seq (:unraised m))
            (assoc :unraised
                   (into []
                         (keep (fn [{:keys [where what finding]}]
                                 (when-not (or (str/blank? (str where)) (str/blank? (str what)))
                                   (cond-> {:where (str/trim (str where))
                                            :what  (str/trim (str what))}
                                     (not (str/blank? (str finding)))
                                     (assoc :finding (str/trim (str finding)))))))
                         (:unraised m)))

            (seq (:standing_answered m))
            (assoc ::standing-answers
                   (into []
                         (keep (fn [{:keys [index answer]}]
                                 (when (and (integer? index) (not (str/blank? (str answer))))
                                   {:index index :answer (str/trim (str answer))})))
                         (:standing_answered m)))

            (seq (:inherited_answered m))
            (assoc ::inherited-answers (by-id (:inherited_answered m) :evidence))

            (seq (:contested_closes m))
            (assoc ::contested-closes (by-id (:contested_closes m) :reason))

            (seq (:unmet_lifted m))
            (assoc ::unmet-lifted
                   (into []
                         (keep (fn [{:keys [invariant changed]}]
                                 (let [i (str/trim (str invariant))
                                       c (str/trim (str changed))]
                                   (when-not (or (str/blank? i) (str/blank? c))
                                     {:invariant i :changed c}))))
                         (:unmet_lifted m)))

            (not (str/blank? (str (:pressure m))))
            (assoc :pressure (str/trim (str (:pressure m))))

            (seq (:set_aside_ruled m))
            (assoc ::set-aside-ruled
                   (into []
                         (keep (fn [{:keys [index ruling evidence]}]
                                 (let [r (keyword (str/trim (str ruling)))
                                       e (str/trim (str evidence))]
                                   (when (and (integer? index) (#{:confirmed :dismissed} r)
                                              (not (str/blank? e)))
                                     {:index index :ruling r :evidence e}))))
                         (:set_aside_ruled m)))

            (seq (:advice_kept m))
            (assoc ::advice-kept (into [] (filter integer?) (:advice_kept m)))

            (not (str/blank? (str (:needs m))))
            (assoc :needs (str (:needs m))))))
      (catch Exception _ nil))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  decision?
  "True when the verdict is one a human has to answer rather than read.

   Shape-agnostic on the verdict, because one of its readers is a verdict read
   back OUT of the report: the same value is a keyword in the process that
   folded it and a string once the sealed report has been through JSON, and a reader
   that only knew the first would call a decision readable exactly where the
   report has outlived its run. `report/verdict-summary` is careful for the same
   reason."
  [v]
  (boolean (some-> (:verdict v) name keyword report/verdict-invalidates)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  still-open
  "What the verdict pass is asked to judge, out of one round's findings — the
   warden closed the rest, by a named authority. Handing a closed finding to the
   verdict would have it re-adjudicate something already decided, against a
   design it is supposed to be checking.

   Only a close is dropped, and the narrower filter is deliberate: a decline is
   a real defect this branch chose to ship and a deviation is a layer's claim it
   has stopped meeting, and both are exactly the evidence this pass is asked to
   classify as implementation-or-design. `open-across-run` drops them because it
   answers a different question — what is still OWED — and nobody owes anything
   on a decision.

   ONE round's findings. For what the whole run is still holding, which is what
   a reader of the workstream needs, see `open-across-run`."
  [findings]
  (into [] (remove #(= :closed (:disposition %))) findings))

(defn- finding-identity
  "What makes two reports across rounds the same finding. The warden's handle
   when it assigned one, since that is the only identity a re-wording cannot
   move; then the id; then the same file/line/title triple the diff loop falls
   back to.

   The triple is load-bearing rather than decorative: a finding that reached no
   warden has neither of the first two, and keying those on nil would fold every
   one of them onto a single entry — turning a run that ended holding eight
   unruled findings into a run reporting one. Splitting a re-worded finding into
   two rows over-reports; collapsing distinct ones under-reports, and this fold
   exists because under-reporting is the failure that hid a parked P1."
  [f]
  (or (:handle f) (:id f) [(:file f) (:line-start f) (:title f)]))

(defn- repairs-aimed-at
  "The findings a round's fix commits REPAIRED — `stages/repaired-ids` of each of
   its `:fixes` rows: the handed ids its fixer did not answer as absent,
   refuted, partial, residual, rerouted or disputed, named by the warden's
   handle where it assigned one and the reviewer's id otherwise.

   `:fixes` holds only what the stack KEPT. A repair it refused was rolled back
   and is recorded under `:rolled-back`, and a round that stopped before its
   fixers ran has no rows at all — so a handle here means a commit aimed at that
   finding is in the branch, which is the premise both readers below rest on."
  [fixes]
  (into #{} (comp (mapcat stages/repaired-ids) (remove nil?)) fixes))

(def ^:private beside-a-repair
  "The rulings that do not re-raise a finding as a defect of the code it was
   read at: a close says it was never this branch's, and a deviation says a
   layer's claim is overstated. Neither says a repair failed to take, so either
   one landing on a repaired handle sits beside the repair rather than undoing
   it."
  #{:closed :deviation})

(defn- beside
  "The later ruling `f` as it stands beside `fix`, the repair of the same handle.

   A deviation on the layer that OWNS the repair is closed as a duplicate of it:
   that layer's head carries the fix, so the claim the deviation qualifies holds
   there, and stamping it would publish a false `Deviation:` line. A deviation
   on any other layer — an intermediate below the owner, whose tip still holds
   the defect by the stack's cut — is true of the branch, and stays as ruled."
  [fix f]
  (if (and (= :deviation (:disposition f)) (= (:owner-layer fix) (:owner-layer f)))
    (assoc f :disposition :closed :authority "duplicate" :of nil
           :duplicate-of (finding-identity fix)
           :because (str "a repair of " (finding-identity fix) " landed at "
                         (or (:owner-layer f) "the branch") "'s head and no later round"
                         " raised it again, so the claim this qualified holds there"
                         (when-not (str/blank? (str (:because f)))
                           (str " — the warden said: " (:because f)))))
    f))

(defn- duplicate-close?
  "A close on the ground that the finding restates another."
  [f]
  (and (= :closed (:disposition f)) (= "duplicate" (some-> (:authority f) name))))

(defn- fold-rulings
  "Every finding the run raised, folded over all its rounds to one entry each
   carrying the ruling that stuck, ordered by the round that ruling landed in,
   and split by whether a repair is what ended it:

     :standing — the run's last word on the finding, whatever that word is
     :repaired — a `:fix` a commit was aimed at and no later round raised again

   The final round is the round LEAST likely to hold the run's open items: a
   finding parked in round 1 and never resolved does not appear in round 9's
   report, so reading it alone lets a run end holding eight parked findings and
   record two. What a park IS, is a thing no round will raise again — so the
   last round is exactly where it cannot be found.

   Per identity, the LATEST ruling is what `:standing` holds: a cut parked in
   round 3 and closed in round 7 is closed, and only its final disposition is
   asked about.

   Within one round a duplicate close is never the latest beside another
   ruling of its identity. Two reports the warden welded under one handle, one
   ruled `fix` and the other closed as its duplicate, are one defect being
   repaired — the close says only that the second report adds nothing, and
   taken as the last word it would read an open repair as closed.

   A `:fix` from an earlier round is `:repaired` only where a repair for it
   actually landed in that round. Then the round after it is the check — if the
   fix did not take, the next round reports it again and that later report is
   the one that survives the fold. Where no commit was ever aimed at it, the
   round after read the same code its predecessor did and had nothing to
   re-report, so the ruling is the last word on the finding and it is still
   owed. In the FINAL round there is no round after it either way, so nothing
   raised there is ever `:repaired`.

   A repair its fixer answered `:partial` landed but did not finish the finding,
   so it is no repair of it on its own. It becomes one when a later round closes
   the finding as a duplicate of ANOTHER: what the partial left is then owned by
   the finding it was closed into, and the landed part is this one's repair —
   otherwise a repair whose residual moved to a new handle is credited nowhere.

   That last condition is exactly the evidence a defect was removed, which is
   why the two halves come out of one fold rather than two: `:standing` is what
   the run is still holding and `:repaired` is what it settled, and a finding
   dropped between them would make the pair not add up.

   The latest ruling that is NOT `beside-a-repair` is the one a repair is judged
   by. A close or a deviation ruled on a repaired handle afterwards re-raises no
   defect, so the handle stays `:repaired` and that later ruling goes into
   `:standing` beside it, as `beside` leaves it — the one way a handle sits in
   both halves. Taken in place of the fix, a deviation about an intermediate
   layer counted a confirmed repair as a defect the branch kept.

   A final round whose review ABORTED (`:review-aborted?`) is no round after
   anything: the reviewer that would have re-reported a repair that did not
   take may be the one that never ran, so its silence is not evidence. The
   round before it is then the last that read the branch, and its repairs stay
   owed. What the aborted round's surviving reviewers did raise is still
   folded in, unruled, and so owed."
  [{:keys [history findings review-aborted?]}]
  (let [rounds    (conj (vec (map :findings history)) (vec findings))
        repaired  (mapv #(repairs-aimed-at (:fixes %)) history)
        ;; The last round that READ the branch, which is what a repair has to be
        ;; before to have been checked.
        last-idx  (cond-> (dec (count rounds)) review-aborted? dec)
        ;; Per identity, every ruling in round order, a round's duplicate
        ;; closes ahead of its other rulings.
        rulings   (-> (reduce (fn [acc [idx round-findings]]
                                (reduce (fn [a f]
                                          (update a (finding-identity f) (fnil conj [])
                                                  (assoc f ::round idx)))
                                        acc round-findings))
                              {}
                              (map-indexed vector rounds))
                      (update-vals #(vec (sort-by (juxt ::round (complement duplicate-close?)) %))))
        partials  (mapv (fn [h] (into #{} (comp (mapcat :partial) (keep :id)) (:fixes h))) history)
        carried?  (fn [f latest k]
                    (and (contains? (get partials (::round f) #{}) k)
                         (duplicate-close? latest)
                         (> (::round latest) (::round f))
                         (some? (:duplicate-of latest))
                         (not= (str (:duplicate-of latest)) (str k))))
        repaired? (fn [f latest]
                    (let [k (or (:handle f) (:id f))]
                      (and (= :fix (:disposition f))
                           (< (::round f) last-idx)
                           (or (contains? (get repaired (::round f) #{}) k)
                               (carried? f latest k)))))
        fates     (map (fn [rs]
                         (let [latest (peek rs)
                               defect (last (remove #(beside-a-repair (:disposition %)) rs))]
                           (cond
                             (not (and defect (repaired? defect latest))) {:standing latest}
                             (identical? defect latest)          {:repaired defect}
                             :else {:repaired defect :standing (beside defect latest)})))
                       (vals rulings))
        ordered   (fn [k] (->> (keep k fates)
                               (sort-by (juxt ::round #(str (:id %))))
                               (mapv #(dissoc % ::round))))]
    {:standing (ordered :standing)
     :repaired (ordered :repaired)}))

(defn- final-rulings
  "The run's last word on every finding it raised. See `fold-rulings`."
  [final]
  (:standing (fold-rulings final)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  settled-by-fixing
  "The defects this run REMOVED: findings a fixer was handed a commit for and
   that no later reviewer raised again. See `fold-rulings`.

   The number a reader takes `N fixed` to mean, and the only one in the run that
   has evidence behind it. `report/fix-attempts` counts dispatches — a handle
   handed out in three rounds is three — so a run that repaired two defects and
   parked two others published `7 fixed`. Here a finding is counted once, and
   only where the round after it read the repaired code and had nothing to say.

   A run's LAST round can contribute nothing: its repairs are exactly the ones
   no reviewer has read, which is what `handed-to-a-fixer` is for. So a one-round
   run settles nothing by fixing however many fixers it launched, and that is the
   honest answer rather than a gap in the fold."
  [final]
  (:repaired (fold-rulings final)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  settled-the-loop-made
  "The defects the loop itself put on the branch and took off it again: the
   part of `settled-by-fixing` the warden ruled was introduced by an earlier
   round's repair, and every defect a fixer repaired unhanded and said an
   earlier repair of this run made — its `ALSO-FIXED … repair` line (see
   `nido.review.stages/fixer-also-fixed`), as `{:title :file :also-fixed? true}`.

   A defect a fixer creates and the next round removes counts as settled like
   any other, so without this split a run whose repairs kept breaking what they
   touched reads as a run that found and fixed more. One a later fixer repairs
   before any reviewer raises it has no finding to carry the attribution, so the
   fixer's own line is the only record of it. Both attributions are judgements,
   not a diff, so a nil here means no one said so, not that the loop is
   innocent."
  [final]
  (into (filterv :introduced-by-round (settled-by-fixing final))
        (for [{:keys [fixes]} (:history final)
              {:keys [also-fixed]} fixes
              {:keys [where evidence made-by-repair?]} also-fixed
              :when made-by-repair?]
          {:title evidence :file where :also-fixed? true})))

(defn- finding-key
  "The id a finding is named by to the verdict pass and back: the warden's
   handle where it assigned one, as `fold-rulings` keys it."
  [f]
  (str (or (:handle f) (:id f))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  open-across-run
  "Everything the run is still OWED when it ends — a fixer's work nobody
   checked, a question put to a human, a finding no round ruled on. See
   `fold-rulings` for the fold.

   Owed is `stages/settled?`, not `is not closed`. The two differ for a decline
   and for a deviation, and reading the second counts a finding this run's own
   convergence check has settled as one the run is still holding — so the same
   run reports `converged` and `1 still open` about one finding, and two ledger
   entries it wrote minutes apart disagree about how much is left.
   `prompts/disposition-vocabulary` carries `:settles?` precisely so that
   convergence, the carried answers and this count cannot come to different
   views.

   What a decline and a deviation leave behind is not nothing, and it is not
   here — see `kept-across-run`.

   A row `settled` recorded under `:verified-by-verdict` is not owed: the design
   verdict read the repair beside it in the code.

   After the fold's own remainder, every park in `[:carry :parks]` the fold does
   not know — `stages/carried-parks` already drops one a later ruling settled,
   so what is left was ruled in a round the history never held, and is owed."
  [final]
  (let [{:keys [standing repaired]} (fold-rulings final)
        known (into #{} (comp (mapcat (juxt :handle :id)) (remove nil?) (map str))
                    (concat standing repaired))]
    (into (into [] (remove #(or (stages/settled? %)
                                (contains? (:verified-by-verdict final) (finding-key %))))
                standing)
          (comp (remove (fn [[k _]] (contains? known (str k))))
                (map (fn [[k p]]
                       (-> (select-keys p [:owner-layer :kind :title :because])
                           (assoc :id (str k) :handle (str k) :disposition :park)))))
          (sort-by (juxt (comp #(or % 0) :since val) (comp str key))
                   (get-in final [:carry :parks])))))

(defn- closed-across-run
  "The findings whose last ruling in the run was a warden's close — what the
   verdict pass may contest. See `closed-section`."
  [final]
  (into [] (filter #(= :closed (:disposition %))) (final-rulings final)))

(defn- fix-attempts-on
  "How many rounds of this run landed a repair aimed at `f` — `repairs-aimed-at`
   over each round in the history, which holds exactly the rounds that landed
   one. A repair the stack refused is no attempt here: nothing of it reached the
   branch."
  [final f]
  (let [k (or (:handle f) (:id f))]
    (count (filter #(contains? (repairs-aimed-at (:fixes %)) k) (:history final)))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  still-owed
  "What the WORKSTREAM is still owed when this run ends: everything the run is
   holding — `open-across-run` — and, after it, every row the last run left owed
   that this one neither raised nor answered, each marked `:inherited`. See
   `stages/unanswered-inherited` for what answers one.

   THE one derivation of the remainder. The status a run stops as, the ledger
   entry it writes, the analysis headline, the parked-blocker gate and the
   carried verdict all read it, because each used to read its own: the entry
   counted the inherited rows and the headline did not, so one run published
   `0 still open` beside an entry holding five, and a run whose only owed rows
   were a park from round 1 and an inherited one stopped `:converged`.

   An inherited row this run raised again is this run's, and its own accounting
   decides what is owed on it — deduped on the id and on the handle, since a
   `same_as` naming the row files the new finding under the row's id.

   `:handed` does not survive the carry. It claims a repair is sitting in the
   branch that no reviewer has read, and this run put the row in front of the
   reviewer of its own layer — so whatever is true of it now, unread is not.

   Each of this run's own carries `:attempts` when a repair for it has landed —
   in this run, or in the last one for a row the warden took on — so the run
   after meets a defect that has resisted two repairs as one."
  [final]
  (let [raised (mapv (fn [f]
                       (let [n (+ (fix-attempts-on final f) (or (:prior-attempts f) 0))]
                         (cond-> (dissoc f :prior-attempts) (pos? n) (assoc :attempts n))))
                     (open-across-run final))
        seen   (into #{} (comp (mapcat (juxt :id :handle)) (remove nil?)) raised)]
    (into raised
          (comp (remove #(contains? seen (:id %)))
                (map #(-> % (dissoc :handed) (assoc :inherited true))))
          (stages/unanswered-inherited final))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  kept-across-run
  "What the run DECIDED to live with — the real defects it declined and the
   layer claims it let stand. Nobody owes anything on these; that is what makes
   them not open, and it is also what makes them easy to lose.

   The other half of the remainder, and the reason `open-across-run` can afford
   to be strict about what is owed. Counted together they are one number that
   answers neither question a reader has: a park is somebody must decide and a
   decline is somebody already did, and the second is a decision to ship a
   defect, which is precisely the kind of thing a record exists to hold.

   Rulings only. A defect the design judge finds that no round raised was
   decided by nobody — it is open, and `report/verdict-summary` counts it."
  [final]
  (into [] (filter stages/kept?) (final-rulings final)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  handed-to-a-fixer
  "The findings a fix commit the FINAL round landed named as its own.

   The other half of `open-across-run`, and its question is narrow: is there a
   repair in the branch that no reviewer has read. Only the final round can be
   holding one. An earlier round's repairs were re-read by the round after it,
   and a finding raised again on top of a fix has by construction been checked
   — so counting one here sends a reader to verify a repair the run's own later
   reviewers have already read.

   One number for this and for a finding no fixer was ever launched for is the
   whole of what a run that aborted its fix plan reported: `1 fixed · 11 still
   open`, with one repaired-but-unchecked finding counted alongside nine nobody
   touched. `repairs-aimed-at` is why the final round's own `:fixes` is the
   whole record — a rolled-back repair and a plan the round never reached are
   both absent from it, and in both cases the code is exactly what the reviewers
   read.

   A final round whose review aborted read nothing whole and ran no fixer, so
   the round with the unread repairs is the one before it — the last in the
   history, as `fold-rulings` reads it."
  [final]
  (repairs-aimed-at (:fixes (if (:review-aborted? final)
                              (last (:history final))
                              final))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  repaired-unread
  "The rows of `open-across-run` that sit beside a repair no round read after
   it: one whose fixer landed an edit and left it partial or residual, and one
   the final round's repair was aimed at. The design verdict reads the code
   after the last round, so it is their only reader — see `settled`."
  [final]
  (let [handed (into #{} (map str) (handed-to-a-fixer final))
        left   (into #{} (for [{:keys [commit findings]} (stages/fix-outcomes (:history final)
                                                                              (:carry final))
                               :when commit
                               {:keys [id answer]} findings
                               :when (#{:partial :residual} answer)]
                           (str id)))]
    (filterv #(let [k (finding-key %)] (or (contains? handed k) (contains? left k)))
             (open-across-run final))))

(defn ^{:malli/schema [:=> [:cat :any :any] :boolean]}
  handed?
  "Whether a repair for this finding is sitting in the branch, unverified.
   `handed` is a `handed-to-a-fixer` set."
  [handed f]
  (contains? handed (or (:handle f) (:id f))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  ledger-findings
  "Findings trimmed to what a reader of the workstream needs and nothing that
   only makes sense inside a run. `where` is assembled here because file and
   line are two fields in the report and one fact to a reader.

   `handed` is a `handed-to-a-fixer` set, and `:handed` is the one field
   here that is not the finding's own: whether a repair for it is sitting
   unverified in the branch. Two remainders read alike in a list of titles and
   ask opposite things of whoever picks them up — one needs checking, the other
   needs doing. Empty for a list where nothing is owed and the question cannot
   arise.

   `:layer` is what makes this list joinable back onto a later run's targets —
   `nido.review.stages/prior-open` is the reader, and a label is the only identity that
   survives the repair a `:fix` row is asking for. The warden's owner where it
   assigned one, since that is where the repair goes whoever reported it; the
   reviewer that raised it otherwise, which is the best available answer for a
   finding no warden ruled on and still the layer whose reviewer read the code.

   `:attempts` is `still-owed`'s count of the repairs that landed for
   it. It rides to the next run's warden and reviewer, which otherwise meet a
   row that has resisted two repairs exactly as they meet one nobody has tried.

   `:belongs-in` is the file a fixer said the repair has to be made in, and it
   is what `nido.review.stages/prior-open` carries a row past one hop on.

   `:same-as` is the warden's recurrence mark. A blocker raised over these rows
   reads its ground from it, so a row that dropped it would put a park on
   recurrence to a person as a design question.

   `:id` is the warden's handle where it assigned one, the per-run id only
   otherwise. The next run seeds its handles from these ids, so a row written
   under the per-run id gives one park a new name every run — and the report,
   the ledger row and the blocker over it each name it differently. `:aka` is
   the per-run id when it differs: the id a re-raise at the same site derives
   again, which the next run files under `:id`."
  [handed findings]
  (into []
        (map (fn [{:keys [id handle title file line-start disposition because same-as
                          owner-layer from-layer attempts belongs-in claims] :as f}]
               (cond-> {:title (str (or title "(untitled finding)"))}
                 (or handle id) (assoc :id (str (or handle id)))
                 (and handle id (not= (str handle) (str id))) (assoc :aka (str id))
                 file        (assoc :where (str file (when line-start (str ":" line-start))))
                 disposition (assoc :disposition (keyword disposition))
                 because     (assoc :because (str because))
                 same-as     (assoc :same-as (str same-as))
                 (or owner-layer from-layer) (assoc :layer (str (or owner-layer from-layer)))
                 (handed? handed f) (assoc :handed true)
                 (and attempts (pos? attempts)) (assoc :attempts attempts)
                 (not (str/blank? (str belongs-in))) (assoc :belongs-in (str belongs-in))
                 (seq claims) (assoc :claims (mapv str claims)))))
        findings))

(def ledger-row-keys
  "What an inherited row may carry back into an entry: the ledger's own
   `ReviewFinding` keys. The carry adds what the run used it for, and none of
   that is a fact about the branch."
  [:id :aka :title :where :disposition :because :same-as :layer :attempts :inherited
   :belongs-in :raised :moved :claims])

(defn ^{:malli/schema [:=> [:cat :map [:set :string]] :map]}
  cut-row-claims
  "`entry`, a :review or :review-settled about to be written, with every finding row's :claims —
   :open and :kept, its own and inherited or carried ones alike — cut to `allowed`, the claim ids
   of the design the entry cites (`record.workstream/design-claim-ids`). A row left naming none
   carries no :claims. So a reviewer's attribution never causes the ledger to refuse the entry:
   the ledger holds :claims to the same set, and a review entry's append is best-effort, where a
   refusal would lose it whole."
  [entry allowed]
  (let [cut (fn [row]
              (let [kept (filterv (set allowed) (:claims row))]
                (if (seq kept) (assoc row :claims kept) (dissoc row :claims))))]
    (cond-> entry
      (seq (:open entry)) (update :open #(mapv cut %))
      (seq (:kept entry)) (update :kept #(mapv cut %)))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  owed-rows
  "`still-owed`, as the ledger's `:open` rows: this run's own remainder
   first, trimmed by `ledger-findings`, then every inherited row nobody
   answered. The one list the entry, the analysis payload and the gate count."
  [final]
  (let [owed   (still-owed final)
        handed (handed-to-a-fixer final)]
    (into (ledger-findings handed (remove :inherited owed))
          (map #(select-keys % ledger-row-keys))
          (filter :inherited owed))))

(defn ^{:malli/schema [:=> [:cat :any :map :any] :boolean]}
  still-answers?
  "Whether `prior` — a verdict against this run's own design record — is still
   this run's answer, so the pass need not be launched at all.

   Three things could move a verdict: the record it judges, the code it reads,
   and the findings it classifies. The record is held fixed by the caller, which
   only offers a verdict carrying the same :design-seq. The other two are what
   this asks about, and nido can answer them without an agent:

   - The tree is the one the verdict read: its `:patch-hashes` are this run's
     final round's, exactly. A branch rebased, re-cut or edited BETWEEN runs is
     code no judge read, and a run that dispatched no fixer says nothing about
     that — carried over it, a verdict republished a repaired defect as shipped
     and a sound design over a layer no judge had seen. A verdict with no
     hashes read a tree nobody recorded, and is never carried.
   - The run raised nothing and decided nothing. Every finding is settled and
     none was kept, so there is no evidence in front of this pass that was not
     in front of the last one. `still-owed` and `kept-across-run` are read
     rather than the final round's findings, because a park raised in round 1
     is never raised again and so leaves the final round empty.
   - No fix was dispatched. A fixer edits code, and a repair that moves a
     boundary is a thing no reviewer judged against the design — which is
     precisely what this pass exists to catch. A run that landed one has a tree
     the standing verdict never saw.
   - The WORKSTREAM is holding nothing either, which is why the first test
     reads `still-owed` rather than the run's own remainder: a run whose
     reviewers said nothing over a defect an earlier run ruled `:fix` is holding
     nothing of its own. Carrying the verdict there republishes a `:needs`
     naming that unrepaired defect as a thing to do, on an entry claiming
     nothing is owed.

   A DECISION is never carried. :invalidated and :standing-challenged put a
   question to a human, and re-asserting one unlooked-at would keep escalating a
   design that may since have been repaired in the code without the record being
   amended. That case is worth the minutes.

   What this cannot know is whether an invariant has been NEWLY broken — that is
   the judgment, and it costs the pass. What it knows is that this round produced
   no evidence one could have been: `tasks.nido-review/verdict-worth-running?`
   admits a clean review because a design's invariants still need confirming
   against the code, and this is the other half of that reasoning — once a verdict
   has confirmed them against this same record, a second silent review confirms
   nothing new."
  [prior final report]
  (boolean
   (and prior
        (not (decision? prior))
        (seq (:patch-hashes prior))
        (= (set (:patch-hashes prior)) (set (map str (:patch-hashes final))))
        (empty? (still-owed final))
        (empty? (kept-across-run final))
        (zero? (or (get-in report [:summary :fix-attempts]) 0)))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  carried-forward
  "`prior` re-stated as this run's verdict: the same judgment, stamped with the
   entry an agent actually reached it at.

   Its `:round` is the round it was REACHED after, not this run's: the reason
   quotes that run's rounds, and restamped it read `after round 2` over prose
   about round 3 of a run the reader cannot see.

   :carried-from is what keeps the ledger honest, and it is the reason this is a
   re-statement rather than a silence. A run that records a verdict no agent
   reached this time has to say so on the entry itself — six unmarked identical
   judgments read as six independent confirmations, which is a stronger claim
   than nido has evidence for. Appending nothing would be the other lie: a
   reader of the workstream could not tell a run whose verdict was carried from
   one whose pass never ran.

   It names the ORIGINAL entry, not the one just read, so a verdict carried
   across five runs still points at the single place a judgment was made.

   What described that run's reading goes, because this run did none: the
   :reason narrates the rounds and fixes a judge saw, and :findings-classified
   sorts findings this run never raised. Kept whole, a carry after a clean round
   read as a judgment about a fix it never made, and counted that run's
   implementation findings as this one's. The :reason becomes a pointer to the
   entry that holds the real one; `as-reached` follows it back for the next judge.

   `unstamp` because :seq and :at belong to the reader: the write schema is
   closed and refuses an entry carrying them."
  [prior]
  (let [from (or (:carried-from prior) (:seq prior))]
    (-> prior
        ws/unstamp
        (dissoc :findings-classified)
        (assoc :carried-from from
               :reason (str "Carried from entry " from ", unchanged: this run gave that"
                            " verdict nothing to revisit, and no judge read the code for it.")))))

(defn- as-reached
  "`prior` with the :reason the judge that reached it wrote. A carried entry's own
   :reason only points at entry :carried-from, and a fresh judge is asked to confirm
   or move a line of reasoning, which a pointer is not. `prior` as it is when it was
   not carried, or the original entry cannot be read — a thinner prompt, not a lost
   run."
  [cwd prior]
  (or (when-let [n (:carried-from prior)]
        (try
          (when-let [[project ws-id] (stages/project+ws-from-cwd cwd)]
            (when-let [r (:reason (ws/entry-at-seq project ws-id n))]
              (assoc prior :reason r)))
          (catch Exception _ nil)))
      prior))

(defn- claims-to-lists
  "`verdict` with the judge's per-id `::claims` answer placed in the lists the record keeps, by
   the record that states each id: a design claim's into the invariants lists, a baseline
   property's into the load-bearing ones, an id both state into both. The judge is never asked
   which list an id belongs in — asked to, it filed the design's invariants as baseline
   properties in most verdicts, and the baseline's confirmations were lost.

   A baseline property the judge could not verify is not recorded: the record keeps no such
   list, and it is not held. An id neither record states stays a claim row — `held-to-record`
   drops it to `:off-record`, or refuses the verdict when it is broken."
  [verdict claim-ids baseline-ids]
  (let [in?  (fn [ids id] (contains? (or ids #{}) id))
        row  (fn [id because k] {:invariant id k because})
        adds (for [{:keys [id status because]} (::claims verdict)
                   [ids k] [[claim-ids :invariants] [baseline-ids :load-bearing]]
                   :when (in? ids id)
                   :when (or (= :invariants k) (not= :unverified status))]
               (case status
                 :held       [(keyword (str (name k) "-held")) id]
                 :broken     [(keyword (str (name k) "-broken")) (row id because :finding)]
                 :unverified [:invariants-unverified (row id because :missing)]))
        stray (remove #(or (in? claim-ids (:id %)) (in? baseline-ids (:id %))) (::claims verdict))]
    (cond-> (reduce (fn [v [k x]] (update v k (fnil conj []) x)) (dissoc verdict ::claims) adds)
      (seq stray) (assoc ::claims (vec stray)))))

(defn- held-to-record
  "`verdict` as the ledger may record it, its ids held to the records they name, or nil when it
   cannot be. `claim-ids` is the design's claim ids and `baseline-ids` the cited baseline's —
   each nil for a record from before the shared model, whose clauses carry no ids, and then
   nothing is checked against it. `pending` is the invariants not owed yet: those holding
   `:on-completion` while a later phase of the plan remains (`pending-claims`). The judge's
   per-id answer is first placed in the lists by `claims-to-lists`.

   Each list fails differently, so each is held differently:
   - A held or unverified id no record states names nothing a reader can find. It is dropped
     and recorded under `:off-record` with the list it was in (`:claims` for the per-id
     answer), so judge drift is visible rather than banked as a confirmation or counted as
     debt — a judge owed a verification of an id no record carries, moving the owed count with
     no change to the code.
   - A load-bearing held id the design lists under :baseline :breaks (`declared-broken`) is a
     property the change makes false on purpose; confirming it banks the opposite of what the
     design says. It is dropped to `:off-record` too, marked `:declared-broken`.
   - A broken id the design does not state makes the whole answer a non-answer, because
     dropping it could turn an accusation into a clean verdict.
   - An unverified invariant in `pending` moves to `:invariants-pending`. The prompt tells the
     judge not to expect it yet, and counted as owed it put ten of twelve `verifications owed`
     on a phase that had not started.

   Ids are compared bare — see `bare-claim`."
  [verdict claim-ids baseline-ids declared-broken pending]
  (let [verdict  (claims-to-lists verdict claim-ids baseline-ids)
        stray    (::claims verdict)
        states?  (fn [ids x] (or (nil? ids) (contains? ids (bare-claim x))))
        bare     (fn [x] (if claim-ids (bare-claim x) (str x)))
        broken   (mapv #(update % :invariant bare) (:invariants-broken verdict))
        [held held-off]   ((juxt filter remove) #(states? claim-ids %) (:invariants-held verdict))
        [unver unver-off] ((juxt filter remove) #(states? claim-ids (:invariant %))
                           (:invariants-unverified verdict))
        [lb lb-off]       ((juxt filter remove) #(states? baseline-ids %) (:load-bearing-held verdict))
        [lb-broken lb]    ((juxt filter remove) #(contains? declared-broken (bare-claim %)) lb)
        {wait true unver false} (group-by #(contains? pending (bare-claim (:invariant %)))
                                          (map #(update % :invariant bare) unver))
        off      (into [] cat [(map (fn [x] {:id (bare-claim x) :listed-as :invariants-held}) held-off)
                               (map (fn [r] {:id (bare-claim (:invariant r)) :listed-as :invariants-unverified})
                                    unver-off)
                               (map (fn [x] {:id (bare-claim x) :listed-as :load-bearing-held}) lb-off)
                               (map (fn [x] {:id (bare-claim x) :listed-as :load-bearing-held
                                             :reason :declared-broken})
                                    lb-broken)
                               (map (fn [{:keys [id]}] {:id id :listed-as :claims}) stray)])]
    (when (and (every? #(states? claim-ids (:invariant %)) broken)
               (not-any? #(= :broken (:status %)) stray))
      (cond-> (dissoc verdict :invariants-held :invariants-broken :invariants-unverified
                      :load-bearing-held ::claims)
        (seq held)   (assoc :invariants-held (mapv bare held))
        (seq unver)  (assoc :invariants-unverified (vec unver))
        (seq wait)   (assoc :invariants-pending (vec wait))
        (seq broken) (assoc :invariants-broken broken)
        (seq lb)     (assoc :load-bearing-held (if baseline-ids (mapv bare-claim lb) (vec lb)))
        (seq off)    (assoc :off-record off)))))

(defn- pending-claims
  "The invariants of `design` not owed yet, as `held-to-record` compares them: every one holding
   `:on-completion` while `progress` — `record.phase/progress` — names a later phase. Empty on the
   last phase, for an unphased design, and when progress could not be read, since then whether
   one is owed is not known and it is counted as owed. A claim by its id — an envisioned design
   keys :holds by claim name, the shared model by id; a clause from before the shared model by its
   text, which is what a judge quotes back."
  [design progress]
  (cond
    (not (:next progress)) #{}
    (:envisioned design)   (into #{} (keep (fn [[k h]] (when (= :on-completion h) (str k)))) (:holds design))
    :else
    (if (contains? design :model)
      (into #{} (comp (map :id) (filter #(= :on-completion (get (:holds design) % :always))) (map str))
            (claim-model/claims design))
      (into #{} (comp (map report/invariant) (filter #(= :on-completion (:holds %)))
                      (map (comp bare-claim :invariant)))
            (:invariants design)))))

(defn- raised-identities
  "Every id and handle the run raised or was handed — every round's findings
   and the rows the last run left that this one inherited. What an `:unraised`
   row may not name."
  [final]
  (into #{}
        (comp (mapcat (juxt :id :handle)) (remove nil?) (map str))
        (concat (:findings final)
                (mapcat :findings (:history final))
                (stages/unanswered-inherited final))))

(defn- open-parks
  "The parks `final` ends holding — its own and the inherited rows nobody
   answered — less those whose id is in `answered`, the inherited rows the
   verdict settled with evidence."
  [final answered]
  (into [] (comp (filter #(= :park (:disposition %)))
                 (remove #(contains? answered (finding-key %))))
        (still-owed final)))

(defn- still-unmet
  "The invariants `prior` named unmet that a verdict may not now call met: all
   of them while any of `parks` is open, less those `lifted` — the judge's
   `unmet_lifted` rows — names with what changed. Each keeps the prior's finding
   where that is itself an open park, and names the open parks otherwise.

   Any open park, not only one naming the invariant: a park carries no claim,
   and a recurrence of the finding that showed an invariant unmet is filed under
   a new id, so a match on the prior's finding misses exactly the case this is
   for — the same gap, parked again, and the invariant called held over it."
  [prior parks lifted]
  (when (seq parks)
    (let [ids (into #{} (map finding-key) parks)
          off (into #{} (map (comp bare-claim :invariant)) lifted)]
      (into []
            (comp (remove #(contains? off (bare-claim (:invariant %))))
                  (map (fn [{:keys [invariant finding]}]
                         {:invariant invariant
                          :finding   (if (contains? ids (str finding))
                                       (str finding)
                                       (str/join ", " (sort ids)))})))
            (:invariants-unmet prior)))))

(defn- lifted-reason
  "`reason` with each of `lifted` that names an invariant `prior` held unmet
   appended, so what the judge said changed is on the entry that lifts it."
  [reason prior lifted]
  (let [was  (into #{} (map (comp bare-claim :invariant)) (:invariants-unmet prior))
        rows (filter #(contains? was (bare-claim (:invariant %))) lifted)]
    (if (seq rows)
      (str reason "\n\nNo longer unmet:\n"
           (bullets (map #(str (:invariant %) " — " (:changed %)) rows)))
      reason)))

(defn ^{:malli/schema [:=> [:cat :map :map :any [:maybe :map]] :map]}
  against-the-run
  "A parsed verdict, reconciled with the run it judged, as the ledger records
   it. Seven things the judge cannot be trusted to keep straight, each decided
   here mechanically:

   - An `:unraised` row naming a finding the run raised is a restatement, and
     is dropped: that finding is already open or kept, and counting it again
     made one set of two defects read `2 still open · 1 kept`.
   - An invariant the judge lists as held that a finding still open
     `:contradicts` moves to `:invariants-unmet`. A sound verdict had no slot
     for a design the code falls short of, so it listed the contradicted claim
     as confirmed. That applies to an unverified invariant too: a finding
     contradicting it answers the question the missing evidence was for.
   - An invariant the judge lists as unverified is not held, whatever else it
     says. Listed as both, it read as confirmed beside a `:needs` asking a
     person to go and confirm it.
   - An invariant `prior` — the verdict this one was offered as standing —
     named unmet stays in `:invariants-unmet` while a park is still open,
     unless the judge lifts it in `unmet_lifted` saying what changed; see
     `still-unmet`. A judge citing that verdict flipped such an invariant to
     held over the very park that kept it unmet, calling the evidence unchanged.
   - Standing answers name an item by index into `standing`, and are recorded
     with the item itself under `:standing` beside its text under `:item`; an
     index outside it names nothing and is dropped. The item, not its text,
     because `answers-standing?` retires it by value — recorded as the printed
     map, the answer matched no item and every answered one was republished.
   - A set-aside ruling names a reviewer's set-aside of this run by index, and
     is recorded with that set-aside's own words; an index outside them names
     nothing and is dropped, and so is a second ruling of one index.
   - An inherited answer or a contested close naming an id this run is not
     holding — no unanswered inherited row, no finding a warden closed — names
     nothing it could settle or reopen, and is dropped.
   - `:patch-hashes` is stamped when the tree the judge read is known — the
     final round's hashes, when that round landed no repair. A repair after the
     reading moved the tree, and a verdict stamped with the tree before it would
     carry onto a tree it never read."
  [v final standing prior]
  (let [raised    (raised-identities final)
        unraised  (into [] (comp (remove #(contains? raised (:finding %)))
                                 (map #(dissoc % :finding)))
                        (:unraised v))
        holding   (into (into #{} (keep :id) (stages/unanswered-inherited final))
                        (map finding-key) (repaired-unread final))
        inherited (into [] (filter #(contains? holding (:id %))) (::inherited-answers v))
        broken    (into #{} (map (comp bare-claim :invariant)) (:invariants-broken v))
        held-open (into [] (remove #(contains? broken (bare-claim (:invariant %))))
                        (still-unmet prior
                                     (open-parks final (into #{} (map :id) inherited))
                                     (::unmet-lifted v)))
        contra    (into (into {} (keep (fn [f] (when-let [c (:contradicts f)]
                                                 [(bare-claim c)
                                                  (str (or (:handle f) (:id f) (:title f)))])))
                              (open-across-run final))
                        (map (juxt (comp bare-claim :invariant) :finding))
                        held-open)
        unver     (into [] (remove #(contains? contra (bare-claim (:invariant %))))
                        (:invariants-unverified v))
        owed      (into #{} (map (comp bare-claim :invariant)) (:invariants-unverified v))
        unmet     (reduce (fn [acc i]
                            (let [f (contra (bare-claim i))]
                              (if (and f (not-any? #(= (bare-claim i) (bare-claim (:invariant %))) acc))
                                (conj acc {:invariant (str i) :finding f})
                                acc)))
                          []
                          (concat (:invariants-held v) (map :invariant (:invariants-unverified v))
                                  (map :invariant held-open)))
        held      (into [] (remove #(or (contains? contra (bare-claim %))
                                        (contains? owed (bare-claim %))))
                        (:invariants-held v))
        answered  (into [] (keep (fn [{:keys [index answer]}]
                                   (when (< -1 index (count standing))
                                     (let [s (nth standing index)]
                                       (cond-> {:item (standing-text s) :answer answer}
                                         (map? s) (assoc :standing s))))))
                        (::standing-answers v))
        asides    (vec (get-in final [:carry :set-aside]))
        ruled     (->> (::set-aside-ruled v)
                       (filter #(< -1 (:index %) (count asides)))
                       (reduce (fn [m r] (cond-> m (not (contains? m (:index r))) (assoc (:index r) r)))
                               (sorted-map))
                       vals
                       (mapv (fn [{:keys [index ruling evidence]}]
                               (let [{:keys [observation layer round]} (nth asides index)]
                                 (cond-> {:observation (str observation) :ruling ruling :evidence evidence}
                                   layer (assoc :layer (str layer))
                                   (integer? round) (assoc :round round))))))
        closed    (into #{} (map finding-key) (closed-across-run final))
        contested (into [] (filter #(contains? closed (:id %))) (::contested-closes v))
        hashes    (sort (map str (:patch-hashes final)))]
    (cond-> (-> (dissoc v ::standing-answers ::inherited-answers ::contested-closes
                        ::unmet-lifted ::set-aside-ruled :unraised :invariants-held
                        :invariants-unverified)
                (update :reason lifted-reason prior (::unmet-lifted v)))
      (seq unraised) (assoc :unraised unraised)
      (seq inherited) (assoc :inherited-answered inherited)
      (seq contested) (assoc :contested-closes contested)
      (seq ruled)    (assoc :set-aside-ruled ruled)
      (seq held)     (assoc :invariants-held held)
      (seq unver)    (assoc :invariants-unverified unver)
      (seq unmet)    (assoc :invariants-unmet unmet)
      (seq answered) (assoc :standing-answered answered)
      (and (seq hashes) (empty? (:fixes final)))
      (assoc :patch-hashes (vec hashes)))))

(defn ^{:malli/schema [:=> [:cat :map :any] :map]}
  outside-the-change
  "`v` with every `:unraised` row whose file is not among `files` — the reviewed
   range's changed paths — moved onto the end of its `:needs`, one `where — what`
   line each. Empty `files` leaves `v` as it is: nothing can be said about a
   range nobody recorded.

   `:unraised` is what the next run's reviewers are handed, and a reviewer told
   that out of range is a silence answers a row about an untouched file with
   nothing, every run, while the next verdict copies it forward as kept. A defect
   nobody reviewing this branch can raise is a person's to act on, which is what
   `:needs` is."
  [v files]
  (let [{in true out false} (group-by #(stages/in-files? files (:where %)) (:unraised v))]
    (if (or (empty? files) (empty? out))
      v
      (cond-> (assoc (dissoc v :unraised) :needs
                     (str/join "\n\n"
                               (remove str/blank?
                                       [(:needs v)
                                        (str "Outside the reviewed change, so no reviewer of it can raise these:\n"
                                             (bullets (map #(str (:where %) " — " (:what %)) out)))])))
        (seq in) (assoc :unraised (vec in))))))

(defn- reopened
  "`f` reopened as a park when its close is one the verdict contests — `contested`
   is `{handle reason}` — and `f` otherwise."
  [contested f]
  (if-let [reason (and (= :closed (:disposition f)) (contested (finding-key f)))]
    (assoc f :disposition :park
           :because (str "the design verdict contests the warden's close: " reason))
    f))

(defn- restatus
  "The status a run ends as once the verdict's answers are folded in, `owed`
   being what it is then owed. Only the three statuses that are a reading of the
   remainder move; every other one names a condition the verdict did not touch.
   An `:unresolved` run whose remainder the verdict emptied ends as its last
   round would have without it: `:clean` after a quiet round, `:converged` after
   a warden's stop. A design check the last round could not decide holds it
   `:unresolved` whatever the verdict answered: the verdict reads no checker."
  [{:keys [status findings design-undecided]} owed]
  (let [held? (or (seq owed) design-undecided)]
    (case status
      :unresolved          (cond held? :unresolved
                                 (seq findings) :converged
                                 :else :clean)
      (:converged :clean)  (if held? :unresolved status)
      status)))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map]] :map]}
  settled
  "`final`, the loop's terminal ctx, with `v` — this run's design verdict, as
   `against-the-run` records it, or carried — folded in, so that every reader of
   the remainder reads one answered set. nil `v` leaves `final` as it is.

   The verdict is the only reader after the loop that reads code, and in a quiet
   run the only one at all: no warden runs on a round with no findings, and no
   reviewer is shown a row no layer holds. So what it answers has to change
   what the run is owed, or a run ends `:unresolved` — and asks a person to
   decide — over rows its own verdict found repaired:

   - an `:inherited-answered` id naming one of the run's own `repaired-unread`
     rows goes under `:verified-by-verdict`, `{handle evidence}`, which
     `open-across-run` reads as not owed;
   - an `:inherited-answered` row is marked `:answered`, which
     `stages/unanswered-of` reads as answered — so `still-owed`, `owed-rows`, the
     gate and the next run's `prior-open` all drop it, and its `:unplaced`
     standing entry goes with it;
   - a `:contested-closes` finding is reopened as a park, in the rulings and in
     the carried parks, so the gate puts it to a person;
   - a `:standing-answered` item leaves every list `report/stopped-on` builds
     `:standing` from, so neither the report, the `:review` entry nor the next
     run's `stages/prior-standing` holds it.

   Then `:owed` and `:status` are read again — see `restatus`. This must run
   BEFORE the `:review` entry and the report's `:reason` are written: they are
   what publishes the status, and the run after reads the entry."
  [final v]
  (if-not v
    final
    (let [answers   (into {} (map (juxt :id :evidence)) (:inherited-answered v))
          contested (into {} (map (juxt :id :reason)) (:contested-closes v))
          said      (:standing-answered v)
          rows      (get-in final [:carry :inherited-open])
          verified  (select-keys answers (map finding-key (repaired-unread final)))
          answered? #(and (not (:answered %)) (contains? answers (:id %)))
          gone      (into #{} (comp (filter answered?) (map stages/unplaced-standing)) rows)
          standing  (fn [items] (into [] (remove #(or (contains? gone %)
                                                      (answers-standing? said %)))
                                      items))
          reopen    (fn [fs] (mapv #(reopened contested %) fs))
          parks     (into {}
                          (comp (filter #(and (= :closed (:disposition %))
                                              (contains? contested (finding-key %))))
                                (map (fn [f] [(finding-key f)
                                              {:since (:iter final)
                                               :owner-layer (:owner-layer f)
                                               :kind (:kind f)
                                               :title (:title f)
                                               :because (:because (reopened contested f))}])))
                          (closed-across-run final))
          final'    (cond-> final
                      (seq verified)
                      (update :verified-by-verdict merge verified)

                      (seq rows)
                      (assoc-in [:carry :inherited-open]
                                (mapv #(if (answered? %)
                                         (assoc % :answered {:by "design-verdict"
                                                             :evidence (answers (:id %))})
                                         %)
                                      rows))

                      (seq parks)
                      (-> (update :findings reopen)
                          (update :history (fn [h] (mapv #(cond-> % (:findings %) (update :findings reopen))
                                                         h)))
                          (update-in [:carry :parks] merge parks))

                      (seq (:unplaced final))
                      (update :unplaced standing)

                      (seq (get-in final [:warden :standing]))
                      (update-in [:warden :standing] standing)

                      ;; `report/stopped-on` reads a history entry's list when
                      ;; the terminal round ran no warden.
                      (some #(seq (get-in % [:warden :standing])) (:history final))
                      (update :history (partial mapv #(cond-> %
                                                        (seq (get-in % [:warden :standing]))
                                                        (update-in [:warden :standing] standing))))

                      (seq (get-in final [:carry :inherited-standing]))
                      (update-in [:carry :inherited-standing] standing))
          owed      (vec (still-owed final'))]
      (assoc final' :owed owed :status (restatus final' owed)))))

(defn- owed-and-final
  "What the design judge classifies: the final round's findings, then every row
   of the run's own remainder they do not hold — `still-owed` less its inherited
   rows, which reach the judge as questions instead. A park ruled rounds before
   the run ended is in no final round, so read off the final round alone the
   judge never sees it and leaves it out of `:needs`."
  [final]
  (let [fs   (vec (:findings final))
        seen (into #{} (comp (mapcat (juxt :handle :id)) (remove nil?) (map str)) fs)]
    (into fs
          (remove #(or (:inherited %) (some (fn [k] (contains? seen (str k)))
                                            (remove nil? [(:handle %) (:id %)]))))
          (still-owed final))))

(defn- as-questions
  "`stages/unanswered-inherited`, each row nothing in the loop could have
   answered tagged with why — see `inherited-questions`. A row whose layer has
   fallen out of the stack is in the run's `:unplaced`; a row with no
   disposition was left by a run whose warden never ruled."
  [final]
  (let [unplaced (set (:unplaced final))]
    (mapv (fn [row]
            (cond
              (contains? unplaced (stages/unplaced-standing row)) (assoc row :question :unplaced)
              (nil? (:disposition row))                          (assoc row :question :unruled)
              :else                                              row))
          (stages/unanswered-inherited final))))

(defn- moved-since
  "What changed in the stack between the tree `prior` was reached over and the
   one `final` ends on: `:labels`, the layers holding a patch that verdict never
   read, in stack order, and `:gone`, how many patches it read the stack no
   longer holds. nil when either tree is unknown — a verdict with no
   `:patch-hashes`, or a round jj could not diff — since nothing can then be
   said either way."
  [prior final]
  (let [was (set (:patch-hashes prior))
        now (into #{} (map str) (:patch-hashes final))]
    (when (and (seq was) (seq now))
      {:labels (into []
                     (comp (filter #(when-let [h (:patch-hash %)]
                                      (and (contains? now (str h)) (not (contains? was (str h))))))
                           (keep :label)
                           (distinct))
                     (concat (map :target (:reviews final)) (:skipped final)))
       :gone   (count (remove now was))})))

(defn- write-prompt!
  "Leave `prompt` in the run dir as verdict-prompt.txt, beside the reviewers'
   schemas. The agent is handed it as an argument, so agent.log never holds it,
   and what a judge was told is otherwise only inferable from the source at the
   machinery's revision. Only into a run dir that exists: one the loop did not
   make is no run's. Best-effort — a prompt that cannot be kept costs the
   reader, never the verdict."
  [run-id prompt]
  (try
    (let [dir (cstate/run-dir run-id)]
      (when (fs/directory? dir)
        (spit (str (fs/path dir "verdict-prompt.txt")) prompt)))
    (catch Exception _ nil)))

(defn- plan-progress
  "Where the workstream at `cwd` is in the plan that governs it (`standing/governing-design` —
   the plan the board shows and the gate opens), or nil when it is unphased or its
   ledger could not be read. `ws/read-ws` throws on a malformed or unreadable
   ledger, and an unread position is a prompt the pass can still answer — not a
   run lost."
  [cwd]
  (try
    (when-let [[project ws-id] (stages/project+ws-from-cwd cwd)]
      (when-let [w (ws/read-ws project ws-id)]
        (phase/progress (standing/governing-design project ws-id) (:entries w))))
    (catch Exception _ nil)))

(defn- with-advice
  "`v` with its advice as items: its own `:needs`, new in this entry, then each of
   `offered` — `advice-items` of the verdict the judge was shown — that it kept
   by index, with the entry it was first given in. `:needs` becomes their
   rendering, each kept item headed by its age, so every reader of advice reads
   it unchanged.

   Kept by index, because asked to copy earlier advice into `needs` word for word
   a judge prefixed it `Copied from the earlier verdict, still owed.` — once per
   verdict, so the label piled up and said nothing of how old the advice was."
  [v offered]
  (let [kept  (into [] (comp (filter #(< -1 % (count offered))) (distinct) (map offered))
                    (::advice-kept v))
        fresh (some-> (:needs v) str/trim not-empty)
        items (cond->> kept fresh (into [{:text fresh}]))]
    (cond-> (dissoc v ::advice-kept :needs :advice)
      (seq items) (assoc :advice items
                         :needs (str/join "\n\n" (map advice-line items))))))

(defn- amended-carry
  "`stages/across-amendment`, or nil when the ledger could not be read — for
   `plan-progress`'s reason: an unread carry is a prompt the pass can still
   answer, not a run lost."
  [cwd design]
  (try
    (stages/across-amendment cwd design)
    (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  run!
  "Run the verdict pass. Returns the verdict map, or nil when there is no design
   record to judge against, the agent no-ops, the answer is unparseable, or it
   names as broken a claim the design does not state — each means 'nothing to
   record', never a fabricated :sound.

   A launch that errored returns `{:outcome :launch-failed :because <its result
   text>}` instead — or `{:outcome :usage-limited :because … :usage-limit …}`
   (`stages/usage-limited`) when the account refused it — so the caller records
   why there is no verdict rather than calling the pass's answer empty. Told
   apart from a verdict by `:outcome`, which no verdict carries.

   A fresh verdict is recorded as `held-to-record` and `against-the-run`
   reconcile it, stamped with `run-id`; the prompt that reached it is kept in the
   run dir.

   A standing verdict this run gave no reason to revisit is carried forward
   instead of re-derived; see `still-answers?` for when that holds and
   `carried-forward` for what the entry then says. `stages/discover-prior-verdict`
   offers no verdict from an earlier phase, so none is ever carried across a gate."
  [{:keys [cwd run-id budget final report]}]
  (when-let [design (stages/discover-design-record cwd)]
    (let [;; nil for a verdict reached in another phase, which answered another
          ;; question: it is neither carried nor offered to the fresh pass as standing.
          prior    (stages/discover-prior-verdict cwd design)
          rounds   (or (get-in report [:summary :rounds]) 0)
          standing (vec (get-in report [:reason :standing]))]
      (if (still-answers? prior final report)
        (carried-forward prior)
        (let [baseline (stages/discover-baseline cwd design)
              progress (plan-progress cwd)
              amended (when-not prior (amended-carry cwd design))
              prompt (build-prompt
                      {:design design
                       :baseline baseline
                       :stance (stages/read-stance (first (stages/project+ws-from-cwd cwd)))
                       :findings (still-open (owed-and-final final))
                       :inherited (as-questions final)
                       :repaired-unread (repaired-unread final)
                       :closed (closed-across-run final)
                       :history (mapv #(dissoc % :findings :patch-hashes) (:history final))
                       :fix-outcomes (stages/fix-outcomes (:history final) (:carry final))
                       :status (:status final)
                       :rounds rounds
                       :prior (as-reached cwd prior)
                       :moved (moved-since prior final)
                       :parks (open-parks final #{})
                       :progress progress
                       :standing standing
                       :amended amended
                       :drift (:drift final)
                       :toc (:toc final)
                       :set-aside (get-in final [:carry :set-aside])
                       :repl (or (get-in report [:target :context :repl])
                                 (stages/session-repl cwd))})
              _ (write-prompt! run-id prompt)
              {:keys [num-turns result-error? result-text] :as launch}
              (let [call {:run-id run-id :cwd cwd
                          :first-message prompt :budget budget
                          ;; its own log: an ended Job's report is that log read again
                          :out-file (str (fs/path (cstate/run-dir run-id) "verdict.log"))
                          :fresh-log? true
                          :err-file (str (fs/path (cstate/run-dir run-id) "agent.err.log"))
                          ;; After the rounds, as the loop's last stage.
                          :loop-launch (some-> launch/*loop-launch*
                                               (assoc :stage :verdict :round rounds
                                                      :role :review-judge :attempt :first))}]
                (launch/answer-report (agent/launch! call) call))
              because (or (some-> result-text str/trim not-empty)
                          "the agent exited with an error and said nothing")]
          (cond
            (:usage-limit launch)
            {:outcome     :usage-limited
             :because     because
             :usage-limit (stages/usage-limited "design-verdict" launch)}

            result-error?
            {:outcome :launch-failed :because because}

            (pos? (or num-turns 0))
            (some-> (parse result-text rounds (:seq design))
                    (held-to-record (when (claim-model/by-id? design)
                                      (into #{} (map :id) (claim-model/claims design)))
                                    (when (contains? baseline :model)
                                      (into #{} (keep :id) (claim-model/claims baseline)))
                                    (set (report/broken-ids design))
                                    (pending-claims design progress))
                    (against-the-run final standing prior)
                    (outside-the-change (get-in report [:target :files]))
                    (with-advice (advice-items (or prior amended)))
                    (as-> v (cond-> v (seq (:unraised v))
                              (update :unraised #(stages/written-by cwd final %))))
                    (cond-> run-id (assoc :run-id run-id)))))))))
