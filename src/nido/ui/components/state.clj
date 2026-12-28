(ns nido.ui.components.state
  "A workstream's state as a reader sees it: the words each facet is said in, and the mark that
   says it.

   One table per facet — the position, the next stage it owes, who owes it, the arc stage and the
   mark for an arc stage's record state — and every surface that says a facet asks here rather
   than wording it. That is what stops two pages describing one workstream two ways, and it is
   why the tables are private: what this publishes is the mark, never the word.

   Reads nothing. Each function takes its facet's own value, and the one call out of this level
   is `wsv/doing-label` — the single wording of what a workstream is doing, a pure function of
   the value it is given and shared with the TUI. It is a call rather than an argument for
   exactly that reason: a caller handed the wording could word it differently, and then the
   board and the pane would disagree about one workstream."
  (:require [clojure.string :as str]
            [nido.coordinator.view.workstreams :as wsv]))

;; ---------------------------------------------------------------------------
;; Where it came from, and which band it sits in

(defn ^{:malli/schema [:=> [:cat :keyword] :any]}
  origin-badge [origin]
  (let [[ch cls] (case origin
                   :notion ["N" "b-notion"] :github ["G" "b-github"]
                   :slack ["S" "b-slack"]   ["·" "b-scratch"])]
    [:span {:class (str "badge " cls)} ch]))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  stage-chip
  "A board stage as a chip. The band a row is grouped under is the board's own word rather than
   one of the workstream's own facets, which is why it is not held to a table the way a position
   is: there is nothing else that says it."
  [stage]
  [:span {:class (str "chip c-" (name stage))} (name stage)])

;; ---------------------------------------------------------------------------
;; Where the pipeline says it is

(def ^:private position-label
  "What each position reads as to a person. The keyword is the value's, this is
   the reader's — a pane that printed `:premise-retracted` would be leaking a
   vocabulary at somebody who only wants to know what is going on."
  {:intake            "Not started"
   :intent-stated     "Intent stated"
   :baselined          "Baseline written"
   :designed          "Design written"
   :design-predates-fabric "Design to envision again"
   :design-cleared    "Cleared"
   :design-approved   "Approved"
   :implemented       "Implemented"
   :implementing      "Implementing"
   :triage-awaiting   "Triage to accept"
   :reviewed          "Reviewed"
   :awaiting-gate     "Awaiting gate"
   :published         "Review not passed"
   :landing-refused   "Landing refused"
   :land-granted      "Landing"
   :release-candidate "Release candidate"
   :shipped           "Merged"
   :claim-proposed    "Claim to approve"
   :recipe-proposed   "Recipe to approve"
   :drain-exhausted   "Nothing left to drain"
   :findings-open     "Findings open"
   :blocked           "Blocked"
   :premise-retracted "Premise retracted"
   :design-retracted  "Design retracted"
   :intent-retracted  "Intent retracted"
   :design-invalidated "Design invalidated"
   :goal-superseded   "Goal moved"
   :survey-predates-merge "Merged since survey"
   :qa-owed           "QA walk owed"
   :qa-unplanned      "QA plan owed"
   :qa-failed         "QA failed"
   :review-owed       "Review owes the agent"
   :slice-started     "Slice started"
   :slice-implemented "Review owed"
   :slice-reviewed    "Slice reviewed"
   :slice-cleared     "Slice cleared"
   :slice-autonomous  "Slice cleared"
   :slice-landing     "Landing"
   :unplaceable       "Cannot place"
   :core-asking       "Asking you"
   :core-under-way    "Under way"})

(def ^:private stage-label
  {:establish-intent      "establish intent"
   :design                "envision the design"
   :decide-design         "converge it"
   :implement             "implement it"
   :review-implementation "review the diff"
   :review-slice          "review its batch"
   :publish-draft-pr      "open the draft PR"
   :walk-qa               "walk the QA plan"
   :plan-qa               "write the QA plan"
   :address-qa            "fix what QA found"
   :address-findings      "address findings"
   :answer-blocker        "your answer"
   :answer-ask            "your answer"
   :assert-gate           "your gate"
   :land                  "your landing"
   :clear-refusal         "clear the refusal and land again"
   :answer-refusal        "try again or send it back"
   :accept-triage         "your triage call"
   :land-claim            "land the drain's claim on main"
   :approve-claim         "your approval of the claim"
   :approve-recipe        "your approval of the recipe"
   :close-drain           "your close"})

(declare needs-words)

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:? :any] [:? [:maybe :keyword]]] :any]}
  position-chip
  "Where the pipeline says this row is, and what would move it — the one thing a
   board row could not say before.

   The band alone could not say it. Everything between authoring an intent and
   opening a draft PR is :in-progress, so forty rows read identically while one
   waited on a baseline, one on a decision and one on a person. The chip is muted
   by default and lit while `needs` — the activity's :needs, the category the person
   is needed in — names one, because that is the distinction a board is scanned for.
   It is the activity's answer, never the position's mode read here: a position whose
   next move is a person's on a workstream nido's recipe does not run on, or that a
   pause holds, needs nobody. The category, in needs-words, leads the title, before
   what would move it and the caller's `tip`.

   Renders nothing for a row with no position: one in a band the projection is not
   computed for."
  ([position] (position-chip position nil nil))
  ([position tip] (position-chip position tip nil))
  ([{:keys [at next] :as position} tip needs]
   (when position
     (let [title (remove nil? [(when needs (needs-words needs))
                               (when next (str "next: " (get stage-label (:stage next) (name (:stage next)))))
                               tip])]
       [:span (cond-> {:class (str "pos" (when needs " pos-you"))}
                (seq title) (assoc :title (str/join " · " title)))
        [:span.pos-at (get position-label at (name at))
         (when-let [{:keys [done of]} (:layers position)] (str " " done "/" of))]]))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :any]}
  phase-chip
  "Where a phased workstream is in its plan — `phase 2/3` — or nothing for an
   unphased one. Beside the position chip rather than inside it: the position is
   where this landing's work stands, the phase is which landing it is."
  [{:keys [current of]}]
  (when current
    [:span.phase-chip {:title "phase of the design's plan"} (str "phase " current "/" of)]))

;; ---------------------------------------------------------------------------
;; A drain's phase, and each of its slices' states

(def ^:private drain-phase-word
  "Each drain phase -> its words, the party that owes the next move, and what hovering it reads.
   The person owes it where a recipe waits on their approval or a drain on their close; nido or
   its coordinator otherwise; and a closed drain owes nothing."
  {:claim-owed      ["claim owed"       :working "the coordinator envisions what the drain establishes"]
   :claim-proposed  ["claim to approve" :you     "a claim awaits your approval as design"]
   :chartered       ["chartered"        :working "the coordinator proposes a recipe"]
   :recipe-proposed ["recipe to approve" :you    "a recipe proposal awaits your approval"]
   :awaiting-census ["awaiting census"  :working "nido takes its first census under the recipe"]
   :draining        ["draining"         :working "slices are under way"]
   :exhausted       ["census at zero"   :you     "the census reads zero — yours to close"]
   :closed          ["closed"           :ok      "the drain is closed"]})

(def ^:private slice-state-word
  "Each slice board column -> its words, the party that owes the next move, and what hovering it
   reads."
  {:building       ["building"       :working "the slice's session is building it"]
   :in-review      ["in review"      :working "implemented; its review under the recipe runs"]
   :ready-to-clear ["ready to clear" :working "its review passed; the coordinator clears it"]
   :awaiting-land  ["awaiting Land"  :you     "cleared by the coordinator — yours to land"]
   :landing        ["landing"        :working "a landing is granted and under way"]
   :landed         ["landed"         :ok      "landed"]
   :closed         ["closed"         :muted   "closed without landing — given up on"]})

(def ^:private site-state-word
  "Each drain instance status -> its words, its hue and what hovering it reads. Exempt (the
   design does not ask the claim of it) and unbatched (residue: due, in no started batch) never share either."
  {:unbatched ["residue"    :warn    "due, and no started batch holds it"]
   :planned   ["planned"    :plan    "an open plan's batch names it"]
   :in-slice  ["in a slice" :working "a slice in flight holds it"]
   :live      ["live"       :ok      "the reading of main no longer reads it due"]
   :exempt    ["exempt"     :exempt  "the design does not ask the claim of it"]})

(def ^:private owner-word
  "Who owes a drain's next move -> its words and hue."
  {:person      ["you"         :you]
   :coordinator ["coordinator" :working]
   :slice       ["slice"       :working]
   :nido        ["nido"        :muted]})

(def ^:private drain-step-word
  "A drain's phase steps, in order, each with its words."
  [[:claim "Claim"] [:chartered "Chartered"] [:recipe-approved "Recipe approved"] [:draining "Draining"]
   [:exhausted "Exhausted"] [:closed "Closed"]])

(def ^:private owed-tag-class
  {:you "tag-you" :working "tag-working" :ok "tag-ok" :muted "tag-muted"
   :plan "tag-plan" :warn "tag-warn" :exempt "tag-exempt"})

(defn- state-tag
  "One of `table`'s states as a chip in the hue of the party that owes its next move; a state the
   table does not word reads as its own name, muted."
  [table state]
  (let [[words owes title] (get table state [(name state) nil nil])]
    [:span (cond-> {:class (str "chip " (get owed-tag-class owes "tag-muted"))}
             title (assoc :title title))
     words]))

(defn ^{:malli/schema [:=> [:cat :keyword] :any]}
  drain-phase-tag
  "A drain's phase as a chip: in the person's hue while the move is theirs (a recipe to approve,
   a drain to close), the working hue while nido or the coordinator has it, ok once closed."
  [phase]
  (state-tag drain-phase-word phase))

(defn ^{:malli/schema [:=> [:cat :keyword [:? [:maybe :map]]] :any]}
  slice-state-tag
  "A drain slice's board column as a chip: the person's hue while it awaits their Land, the
   working hue while it is built, reviewed, cleared or landing, ok once landed, and muted as
   closed once it was closed without landing. A cleared slice something still holds from landing,
   its landing granted already or not, and one nido lands, is not the person's to land: `waits`,
   where the pipeline places it ({:at :stage :by}, and :why where its position alone does not say
   what holds it), is said in place of the column, in the pipeline's words for that position and in
   the hue of whom it waits on."
  [column & [{:keys [at stage by why]}]]
  (if (and at (#{:awaiting-land :landing} column))
    (state-tag {at [(position-label at (name at)) (if (= :person by) :you :working)
                    (str (if (= :landing column) "a landing is granted" "cleared by the coordinator")
                         (some->> (or why (stage-label stage)) (str " — ")))]}
               at)
    (state-tag slice-state-word column)))

(defn ^{:malli/schema [:=> [:cat :keyword] :any]}
  drain-phase-steps
  "A drain's phase as the header's five steps — Chartered, Recipe approved, Draining, Exhausted,
   Closed — each worded and marked done, current or ahead, as the items the steps control draws."
  [current]
  (let [i (or (first (keep-indexed (fn [i [k _]] (when (= k current) i)) drain-step-word)) -1)]
    (vec (map-indexed (fn [j [_ words]]
                        {:label words
                         :state (cond (< j i) :done (= j i) :current :else :ahead)})
                      drain-step-word))))

(def ^:private establish-state-word
  "Each Establish workstream state -> its words, the party that owes the next move, and what
   hovering it reads."
  {:stress-testing     ["stress-testing"   :working "its session stress-tests the candidate pattern"]
   :establish-proposed ["outcome proposed" :you     "its session proposed an outcome — yours to confirm or reject"]
   :invalidated        ["invalidated"      :muted   "the pattern was invalidated"]
   :established        ["established"      :ok      "the pattern is established — a drain may start from it"]
   :closed-unconcluded ["closed"           :muted   "closed without an outcome"]})

(defn ^{:malli/schema [:=> [:cat :keyword] :any]}
  establish-state-tag
  "An Establish workstream's state as a chip: the person's hue while a proposed outcome awaits
   them, the working hue while it stress-tests, ok once established, muted once invalidated or
   closed without an outcome."
  [state]
  (state-tag establish-state-word state))

(defn ^{:malli/schema [:=> [:cat :keyword] :any]}
  site-state-tag
  "A drain instance's status — residue, planned, in a slice, live, exempt — as a chip in its own
   hue, the same one Coverage colours the instance in; exempt (the design does not ask the claim of it) and
   residue (due, in no started batch) never share a word or a hue."
  [status]
  (state-tag site-state-word status))

(defn ^{:malli/schema [:=> [:cat :keyword] :string]}
  site-state-words
  "A drain instance's status in the words its chip (`site-state-tag`) says, where only text can
   stand: an option of a select."
  [status]
  (first (get site-state-word status [(name status)])))

(defn ^{:malli/schema [:=> [:cat :keyword] :any]}
  owner-tag
  "Who owes a drain's next move — the person, the coordinator, a slice, nido — as a chip in that
   party's hue."
  [owner]
  (let [[words hue] (get owner-word owner [(name owner) :muted])]
    [:span {:class (str "chip " (owed-tag-class hue))} words]))

;; ---------------------------------------------------------------------------
;; Whether anything is happening in it

(declare needs-mark needs-kind-mark)

(def ^:private needs-label
  "The words for each kind the person is needed in, one set every surface says them in: the three
   categories a gate is in (`nido.coordinator.view.activity/needs-categories`), and :chat, a side
   chat pinned to a workstream with something the person has not seen — which no gate carries,
   and the dashboard counts beside the gates."
  {:ask "ask" :landing "landing" :system-error "system error" :chat "unread chat"})

(def ^:private kind-heading
  "How a list of one kind's items is headed."
  {:ask "Asks" :landing "Landings" :system-error "System errors" :chat "Unread chats"})

(defn ^{:malli/schema [:=> [:cat :keyword] :string]}
  needs-kind-heading
  "The heading of a list holding only kind `kind`'s items."
  [kind]
  (get kind-heading kind (name kind)))

(defn ^{:malli/schema [:=> [:cat [:maybe :keyword]] [:maybe :string]]}
  needs-category
  "The category `needs` alone, in the words `needs-words` says it in — for a surface that already
   says the person is needed. nil for an unnamed one."
  [needs]
  (get needs-label needs))

(defn ^{:malli/schema [:=> [:cat [:maybe :keyword]] :string]}
  needs-words
  "How a surface says the person is needed in category `needs`: \"needs you · landing\", or
   \"needs you\" for an unnamed one."
  [needs]
  (if-let [w (needs-category needs)] (str "needs you · " w) "needs you"))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  gate-standing
  "How a needs-you card says where its request stands: \"working…\" while its resolve runs, parked
   on the session it waits in, else the word for the category the person is needed in."
  [{:keys [pending? session needs]}]
  (cond pending? "working…"
        session  (str "parked · " session)
        :else    (get needs-label needs "decide")))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  winddown-words
  "How a closed workstream still holding live sessions says where it stands: \"stopping…\" while
   its bring-down runs, else how it closed and how many sessions it still holds."
  [{:keys [pending? outcome session-count]}]
  (if pending?
    "stopping…"
    (str "closed:" (name (or outcome :done)) " · " session-count " live session(s)")))

(def ^:private owed-label
  {:person "you" :agent "agent" :machine "nido" :nobody "nobody"})

(defn- doing-badge
  "A merge's words — `merging · queued` — as the mark says them: muted text, in its phase's
   severity class so a stuck merge still reads red on a board that is scanned rather than read.
   It is often the last span of a `.gate-sub`, which flexes to fill the line, so it carries no
   background."
  [doing]
  (when-let [d (wsv/doing-label doing)]
    [:span {:class (str "doing-badge"
                        (when-let [phase (and (= :merge (:source doing)) (:phase doing))]
                          (str " ship-" (name phase))))}
     d]))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] :any]}
  state-mark
  "Whether anything is happening in a workstream, as one mark and no words — the one mark every
   surface puts beside a workstream, read off its activity (`status`: the activity's :needs-you,
   :stuck, :paused, :stalled, :live and :owed-by) and what is underway (`doing`):
     the mark of the category the person is needed in (`needs-kind-mark`) while they owe the
       next move, titled with its `needs-words`, and a merge's words (`doing-badge`) while a merge is underway —
       a blocked merge has to read red on a board that is scanned rather than read — side by side
       when both hold, with the stuck ⚠ between them when a run will not end: answering the ask
       ends no process;
   and where neither holds, in precedence:
     ⚠ in the failed colour when a turn is stuck — its run was ended and its process will not
       exit, so only a person ends it — ahead of a pause, which ends no process either;
     ‖ in the dormant colour while a person's pause stands;
     the breathing dot in the working colour while something is live — the one the arc's running
       stage carries;
     nothing otherwise.
   A stall needs the person as a :system-error, so it carries that category's mark, said as a
   stall in its title. What runs, and who owes the next move, are the mark's title. Only :live
   lights the working dot:
   the activity already makes everything underway live, so a second test here could only
   disagree with it."
  [{:keys [owed-by live stalled stuck paused needs-you needs]} doing]
  (let [what  (wsv/doing-label doing)
        tip   (str/join " · " (remove nil? [what (when owed-by (str "owed by " (owed-label owed-by (name owed-by))))]))
        stuck (when stuck
                [:span.st-mark.stalled {:title (str "stuck — its agent's turn was ended and its "
                                                    "process will not exit; end it by hand"
                                                    (when (seq tip) (str " · " tip)))} "⚠"])]
    (cond
      (or needs-you (= :merge (:source doing)))
      (let [dot   (when needs-you (needs-kind-mark needs (str (needs-words needs)
                                                               (when stalled " · stalled — nothing runs and nothing is owed")
                                                               (when what (str " · " what)))))
            badge (when (= :merge (:source doing)) (doing-badge doing))
            marks (remove nil? [dot stuck badge])]
        (if (next marks) (apply list (interpose " " marks)) (first marks)))
      stuck                      stuck
      paused                     [:span.st-mark.paused {:title "paused by you"} "‖"]
      live                       [:span.st-mark.live {:title (if (seq tip) tip "running")}])))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :string]]}
  round-label
  "The words beside the running stage row: where a review round has got (`design round 3 ·
   judging · 0 findings`), and nothing for any other activity. Which agent runs and on what is
   detail the person does not scan a workstream for — the running mark already says something
   runs — so it stays in the state mark's title."
  [doing]
  (when (#{:claim :core} (:source doing)) (wsv/doing-label doing)))

;; ---------------------------------------------------------------------------
;; The status section's heading

(defn ^{:malli/schema [:=> [:cat :map [:? [:maybe :map]] [:? [:maybe :map]]] :any]}
  status-heading
  "The Status section's heading, carrying the position label, which nothing replaces — what
   runs, a merge's words included, is said by the state mark beside it (`state-mark`, which is
   what reads `doing`; the heading ignores it) — and, while the workstream's
   activity (`status`) says the person owes the next move, saying so in the category they are
   needed in (`needs-words`), so the heading cannot read as a position alone while Needs you
   lists it. A position that is the core asking them says that already, so there only a category
   other than the ask is added, by itself (`needs-category`): a conductor stopped on an error.

   The position was a bold word at the top of the section body, immediately under
   a heading that said nothing. Two lines to say one thing, and the heading was
   the emptier of them — so the position moved into it and the body kept only
   what comes next."
  ([position] (status-heading position nil nil))
  ([position doing] (status-heading position doing nil))
  ([{:keys [at]} _doing status]
   (let [head  (if at (str "Status — " (get position-label at (name at))) "Status")
         needs (:needs status)
         words (when (:needs-you status)
                 (if (= :core-asking at)
                   (when (not= :ask needs) (needs-category needs))
                   (needs-words needs)))]
     (cond-> head words (str " · " words)))))

;; ---------------------------------------------------------------------------
;; The arc

(def ^:private arc-label
  "Arc stage -> its heading. A separate vocabulary from `stage-label`, which names
   the NEXT ACTION (`:design`, `:decide-design`) rather than the place a
   record belongs to. They read alike and answer different questions, so they are
   kept apart rather than merged into a table that would have to mean both."
  {:intent         "Intent"
   :baseline       "Baseline"
   :design         "Design"
   :implementation "Implementation"
   :qa             "QA"
   ;; Not a stage: the Land rung the pane draws past the arc's stages.
   :land           "Land"
   ;; Not on the arc: what happened beside it, worded for the line that lists them.
   :halt           "halt"
   :retraction     "retraction"
   :findings       "findings"
   :analysis       "analysis"
   :publication    "publication"
   :shipping       "shipping"})

(def ^:private arc-glyph
  "Stage state -> its mark. Five marks because there are five states, and no two
   of them mean the same thing: `⊘` is a stage the work went past without writing
   one, `·` is one it has not reached, and `↺` is one it wrote records for that
   the ledger no longer stands behind — owed again rather than behind you, which
   is the distinction a ✓ there would destroy."
  {:done "✓" :current "●" :stale "↺" :skipped "⊘" :ahead "·"})

(defn- land-step-word
  "One recorded landing step, as the Land rung's line says it."
  [{:keys [format step pr reason]}]
  (if (= :merged format)
    "merged"
    (case step
      :submitted (str "submitted" (when-let [n (some->> pr (re-find #"#(\d+)$") second)] (str " #" n)))
      :refused   "refused"
      :queued    "queued"
      :ejected   (str "ejected" (when reason (str " (" reason ")")))
      :renewed   "tried again"
      :landed    "landed"
      :interrupted   "interrupted"
      :prepare-again "prepared again"
      (some-> step name))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :string]]}
  land-trail
  "The words of the Land rung's line: `granted` while the core holds the person's grant, then each
   step the landing recorded, oldest first — `granted · submitted #57 · queued · ejected (CI
   failed) · queued`. An ejection keeps its place after the re-queue that follows it. Nothing for
   a landing with neither."
  [{:keys [granted? steps]}]
  (let [words (cond->> (keep land-step-word steps) granted? (cons "granted"))]
    (when (seq words) (str/join " · " words))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  arc-name
  "One arc stage's heading."
  [stage]
  (get arc-label stage (name stage)))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  arc-records-standing
  "What became of the records of an arc stage in `state`, where that has to be said beside their
   count: that they no longer stand, for a stale one. nil for every other state."
  [state]
  (when (= :stale state) "no longer stands"))

(defn ^{:malli/schema [:=> [:cat [:? :string]] :any]}
  needs-mark
  "The needs-you mark: the dot in the colour that says the next move is a person's, in no kind
   in particular — an aggregate, or a category nothing names. A mark saying one kind is that
   kind's (`needs-kind-mark`). `title` is what hovering it reads, \"needs you\" unless the caller
   says how this one waits."
  ([] (needs-mark "needs you"))
  ([title] [:span.needs {:title title}]))

(def ^:private kind-paths
  "Each needs kind's glyph, as the SVG paths drawing it in the side panel's icon form: a raised
   hand for an ask, a rocket for a landing, an octagon holding an exclamation for a system error,
   a speech bubble for an unread chat."
  {:ask          ["M18 11V6a2 2 0 0 0-2-2a2 2 0 0 0-2 2"
                  "M14 10V4a2 2 0 0 0-2-2a2 2 0 0 0-2 2v2"
                  "M10 10.5V6a2 2 0 0 0-2-2a2 2 0 0 0-2 2v8"
                  "M18 8a2 2 0 1 1 4 0v6a8 8 0 0 1-8 8h-2c-2.8 0-4.5-.86-5.99-2.34l-3.6-3.6a2 2 0 0 1 2.83-2.82L7 15"]
   :landing      ["M4.5 16.5c-1.5 1.26-2 5-2 5s3.74-.5 5-2c.71-.84.7-2.13-.09-2.91a2.18 2.18 0 0 0-2.91-.09z"
                  "m12 15-3-3a22 22 0 0 1 2-3.95A12.88 12.88 0 0 1 22 2c0 2.72-.78 7.5-6 11a22.35 22.35 0 0 1-4 2z"
                  "M9 12H4s.55-3.03 2-4c1.62-1.08 5 0 5 0"
                  "M12 15v5s3.03-.55 4-2c1.08-1.62 0-5 0-5"]
   :system-error ["M12 16h.01" "M12 8v4"
                  "M15.312 2a2 2 0 0 1 1.414.586l4.688 4.688A2 2 0 0 1 22 8.688v6.624a2 2 0 0 1-.586 1.414l-4.688 4.688a2 2 0 0 1-1.414.586H8.688a2 2 0 0 1-1.414-.586l-4.688-4.688A2 2 0 0 1 2 15.312V8.688a2 2 0 0 1 .586-1.414l4.688-4.688A2 2 0 0 1 8.688 2z"]
   :chat         ["M7.9 20A9 9 0 1 0 4 16.1L2 22Z"]})

(def needs-kinds
  "The kinds the person is needed in, in the order every surface lists them."
  [:ask :landing :system-error :chat])

(defn ^{:malli/schema [:=> [:cat :keyword [:? :string]] :any]}
  kind-mark
  "The mark of needs kind `kind` — one per kind, the only glyph any surface says that kind with:
   a 24-unit stroked SVG in currentColor, coloured --needs, since every kind is a move the
   person owes. `title` is what hovering it reads, the kind's needs-words unless the caller says
   how this one waits."
  ([kind] (kind-mark kind (needs-words kind)))
  ([kind title]
   [:span {:class (str "kind-mark kind-" (name kind)) :title title :aria-label title}
    (into [:svg {:viewBox "0 0 24 24" :fill "none" :stroke "currentColor" :stroke-width "2"
                 :stroke-linecap "round" :stroke-linejoin "round" :aria-hidden "true"}]
          (map (fn [d] [:path {:d d}]) (get kind-paths kind)))]))

(defn ^{:malli/schema [:=> [:cat] :any]}
  unread-chat-mark
  "The mark a row listing a workstream carries when a side chat pinned to it finished a turn, or
   waits on a permission, since the person last had it open: the unread-chat kind's mark, titled
   with what happened there."
  []
  (kind-mark :chat "A chat here finished, or waits on you, since you last looked"))

(defn ^{:malli/schema [:=> [:cat [:maybe :keyword] [:? :string]] :any]}
  needs-kind-mark
  "The mark of a person being needed in category `needs`: that kind's own mark when it names one,
   the needs-you dot for an unnamed one. `title` is what hovering it reads, the category's
   needs-words unless the caller says how this one waits."
  ([needs] (needs-kind-mark needs (needs-words needs)))
  ([needs title]
   (if (contains? kind-paths needs) (kind-mark needs title) (needs-mark title))))

(defn ^{:malli/schema [:=> [:cat [:? :string]] :any]}
  error-mark
  "The error mark: the machine stopped on a failure, and the person's move is its recovery — the
   system-error kind's mark. It heads a system error's account of what failed. `title` is what
   hovering it reads."
  ([] (error-mark "failed — needs recovering"))
  ([title] [:span.error-mark (kind-mark :system-error title)]))

(defn ^{:malli/schema [:=> [:cat :any :any [:? [:maybe :keyword]]] :any]}
  arc-mark
  "The mark for one arc stage: what is happening there right now if anything is — a person being
   waited on, or an agent working — and otherwise what the stage's records amount to. `now`
   outranks `state` because a stage waiting on a person is the one fact a reader scans an arc
   for. They are in the two hues that tell a person's move from an agent's: the mark of the
   category the person is needed in (`needs`) that the board rows carry, and a breathing dot in
   the working colour."
  ([state now] (arc-mark state now nil))
  ([state now needs]
   (case now
     :awaiting (needs-kind-mark needs)
     :running  [:span.arc-live {:title "an agent is working"}]
     (if (= :off state)
       ;; Not a record state: the stage is no part of this workstream's arc. Greyed by its own
       ;; mark, so no row colours it.
       [:span.arc-off {:title "does not apply to this workstream"} "–"]
       (get arc-glyph state "·")))))

;; ---------------------------------------------------------------------------
;; A change in the landing queue: where it stands, what nido is doing with it, and why it was put
;; back or stopped, in the words the landing gave.

(def ^:private landing-doing
  "What a queued change is doing at each step of the landing queue."
  {:waiting     "waiting to be prepared"
   :preparing   "being rebased and checked"
   :ready       "ready, waiting its turn"
   :landing     "running its tests"
   :pushing     "being pushed to main"
   :needs-work  "needs work before it can land"
   :asks-person "stopped, interrupted too often"})

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  queued-landing-line
  "The lines of a workstream whose change is in the landing queue, and under it why it last left a
   step unfinished, whole in its title. It names no position where the core could not say it."
  [{:keys [step position of words retry-at]}]
  (list
   [:div.gate-prev (str "Landing queue" (when position (str " " position " of " of)) " · "
                        (if (and (= :waiting step) retry-at)
                          "waiting to try again"
                          (landing-doing step (name step))))]
   (when-not (str/blank? words)
     [:div.gate-prev {:title words}
      (str (if (#{:needs-work :asks-person} step) "Why: " "Last try: ") (first (str/split-lines (str/trim words))))])))

(defn- behind-since
  "How a held-back rebase's line opens: since when its workstream is behind main, the day left out
   where it is today's and the year where it is this one. The time and the day it is are both the
   value's, as its reader's clock read them (`:since-at`, `:today`)."
  [{:keys [since-at today]}]
  (let [at    (java.time.LocalDateTime/parse since-at)
        today (java.time.LocalDate/parse today)]
    (str "Behind main since "
         (.format at (java.time.format.DateTimeFormatter/ofPattern
                      (cond (= today (.toLocalDate at))           "HH:mm"
                            (= (.getYear today) (.getYear at))    "d MMM HH:mm"
                            :else                                 "d MMM yyyy HH:mm")
                      java.util.Locale/ENGLISH)))))

(defn- held-back-shortly
  "What the newest try of a rebase said (`words`), as a row has room for it: the reason first, with
   no path and no container named. Words of a shape not known here are their first line, each path
   cut to its last name."
  [words]
  (let [line (str/trim (or (first (str/split-lines (str/trim (str words)))) ""))
        [_ why] (re-find #"^somebody is in /.*?(?:: (.*))?$" line)
        why  (some-> why (str/replace #"^a program nido did not start there, such as an editor or an agent," "a program nido did not start"))]
    (cond
      (re-find #"^whether somebody is in /.* could not be told" line) "could not tell whether somebody is in the session"
      (not (str/starts-with? line "somebody is in /"))
      (str/replace line #"(?<![\w.:/])/(?:[^\s/:,]+/)*([^\s/:,]+)" "$1")
      :else
      (or (some->> why (re-find #"^(.+) is open in the session\b") second (format "%s is open in the session"))
          (some->> why (re-find #"^(.+) works in the session's files\b") second (format "%s works in the session"))
          (when (some-> why (str/starts-with? "an nREPL client is connected")) "an nREPL client is connected to the session")
          "somebody is in the session"))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  rebase-held-back-line
  "The line a row says that nido has long not brought its workstream onto a moved main: since when,
   and why in a few words; all the newest try said is its title."
  [{:keys [words] :as held}]
  [:div.gate-prev {:title words} (str (behind-since held) ": " (held-back-shortly words))])

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  rebase-held-back-note
  "The same in the workstream's detail, with all the newest try said."
  [{:keys [words] :as held}]
  [:p.meta (str (behind-since held) ": " words)])
