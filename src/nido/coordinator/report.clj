(ns nido.coordinator.report
  "Typed triage report: the schema the triage-bug skill emits, validated at the
   ledger boundary, plus a format-agnostic markdown renderer. See spec
   docs/superpowers/specs/2026-06-22-typed-triage-report-and-action-primitive-design.md."
  (:require
   [clojure.edn :as edn]
   [clojure.pprint :as pprint]
   [clojure.string :as str]
   [malli.core :as m]
   [malli.util :as mu]))

(def Confidence
  [:map {:closed true}
   [:level  [:enum :high :medium :low]]
   [:reason string?]])

(def option-letters
  "The letters an enumerated question is answered BY — a blocker's :options and a
   triage report's :directions alike. Derived from position and never stored: a
   letter written into the record is a second source of truth for ordering, and
   the two disagree the moment a branch is inserted or dropped.

   It is the whole alphabet, and NOT the same number as `authoring-branch-cap`.
   That conflation is what this pair was split to end: how many branches may be
   WRITTEN is a judgement about questions, and how many a STORED record can be
   answered by is a limit on this vocabulary. Holding them as one number meant an
   authoring rule decided what an already-written record could be answered by —
   so tightening the rule silently made existing records unanswerable, with their
   branches still described on the card and no way to pick one."
  (mapv str "ABCDEFGHIJKLMNOPQRSTUVWXYZ"))

(def authoring-branch-cap
  "How many branches an enumerated question may be WRITTEN with. Six is not a
   technical limit — a question with seven branches is a conversation, not a
   question with an answer, and offering it as seven buttons pretends otherwise.

   It bounds appending and decides nothing about what an already-stored record may
   be answered by; `option-letters` is what decides that, and it is far longer, so
   lowering this cap can never strand a record that is already written."
  6)

(defn ^{:malli/schema [:=> [:cat :keyword] :string]}
  effort-label
  "A TriageEffort as a human surface should say it. Every size renders as itself;
   `:squirrel` renders as what it MEANS, because the joker's name is nido jargon
   and a reader of a ticket has no reason to know it."
  [effort]
  (if (= :squirrel effort) "size deferred" (name effort)))

(defn ^{:malli/schema [:=> [:cat :int] [:maybe :string]]}
  option-letter
  "The letter for the branch at position `i`, or nil past the cap."
  [i]
  (get option-letters i))

(def Effort
  "Concrete T-shirt size."
  [:enum :XS :S :M :L :XL])

(def TriageEffort
  "Triage may decline to size when the implementation direction is ambiguous —
   :squirrel is the joker that defers sizing to the implementation-plan event."
  [:enum :XS :S :M :L :XL :squirrel])

(def Direction
  "One candidate way to fix what triage found — a branch a human picks BETWEEN at
   the gate.

   Its `:effort` is a TriageEffort, `:squirrel` included, and that is deliberate.
   A human clicks a branch to settle the DIRECTION; the size is downstream of that
   choice, not the point of it. A report that deferred its sizing is precisely the
   one where the direction is the live question, so a branch nobody can size yet is
   still an answer — it is recorded, and the size follows from the design record the
   impl session writes (`/continue-ticket`), which is what :squirrel has always
   meant."
  [:map {:closed true}
   [:label      string?]
   [:shape      string?]
   [:effort     TriageEffort]
   [:confidence Confidence]])

(def AppDomain
  "Notion App Domain multi_select value used for routing."
  [:enum "Student" "Teacher" "Backend" "Misc"])

(def Owner
  "Semantic triage owner; the skill maps it to a Notion Ball Holder user-id."
  [:enum :ataberk :eric :jaap])

(def owner->user-id
  "Semantic triage owner → Notion Ball Holder user-id. Single source; the skill emits
   the keyword and nido resolves it at apply time."
  {:ataberk "3eb98667-d12e-4e9e-9342-48fec803b571"
   :eric    "955b4c25-7bce-4ca2-ab5e-d99acbcd423a"
   :jaap    "169d872b-594c-8160-b432-000250f98e86"})

(def owner->slack-id
  "Owner → Slack member id, beside owner->user-id so an owner's identities live in one place.
   Every mention nido posts resolves through `slack-mention`; an owner absent here has no
   Slack identity and cannot be mentioned."
  {:jaap "U08720YNAT1"})

(defn ^{:malli/schema [:=> [:cat :keyword] :string]}
  slack-mention
  "The Slack mrkdwn that mentions `owner`, e.g. \"<@U08720YNAT1>\"."
  [owner]
  (str "<@" (owner->slack-id owner) ">"))

(def Routing
  "Where triage routed the report. nil on a TriageReport means no routing (Slack,
   or a legacy pre-routing report). :depth :shallow = Ball Holder + App Domain only
   (Notion status stays Needs verification); :deep = full triage (status → Not started)."
  [:map {:closed true}
   [:owner      Owner]
   [:app-domain AppDomain]
   [:depth      [:enum :shallow :deep]]])

(def NotionWrites
  "Nil/omitted for Slack runs (no Notion writes)."
  [:map {:closed true}
   [:type               [:maybe string?]]
   [:effort             TriageEffort]
   [:status-transition  {:optional true} [:maybe [:tuple string? string?]]]
   [:title              string?]
   [:description-prepend string?]])

(def Violation
  "A concrete rule this behaviour breaks, with where the rule is written and the
   evidence. Cites the *checkable* layer — a lane or a reference doc — never the
   stance: a priming document cannot adjudicate a line, and asking it to produces
   confabulated specificity."
  [:map {:closed true}
   [:rule     string?]
   [:source   string?]      ; e.g. "docs/reference/malli.md" / "lane-malli"
   [:evidence string?]])    ; file:line

(def DesignFrame
  "The design reading of a triage deepdive. :defect-layer is the bit that routes
   the work: :implementation means the design is right and the code doesn't honour
   it (a fix), :design means the code faithfully implements a design that is wrong
   (a decision), and :intent means the design faithfully serves a GOAL that is
   wrong — the layer below a decision, and the one a round could not report at all
   until an intent could be superseded. :unknown is honest for a shallow route,
   which does not root-cause.

   :governing cites the stance — what frames this area — because that is what makes
   :defect-layer answerable at all. :violated cites the checkable layer, because
   that is the only layer a diff can actually break."
  [:map {:closed true}
   [:defect-layer [:enum :implementation :design :intent :unknown]]
   [:governing    {:optional true} [:vector string?]]
   [:violated     {:optional true} [:vector Violation]]
   [:note         {:optional true} string?]])

(def AnswerableDirections
  "The `:directions` slot of the write shape: no more branches than a question may
   be written with.

   This is an AUTHORING bound and nothing else. What an already-stored report may
   be answered by is `answerable?`, which asks a different and looser question —
   are there letters to reach them all — so tightening this can never reach back
   and strand a record that is already written."
  [:vector {:max authoring-branch-cap} Direction])

(def TriageQuestion
  "One question a triage puts to a person: one per independent defect the ticket carries. Its
   :directions are alternatives to EACH OTHER — fixes of the same defect, of which one is built —
   and a question may carry a single \"do this\" direction. Two independent fixes are two
   questions, because one pick across them drops one of them.

   The same parts every question nido asks carries (see Blocker): the question in one sentence,
   its context, what happens after it, and the recommended answer only when the triage genuinely
   holds a view on which fix is right — never as filler."
  [:map {:closed true}
   [:question       [:and string? [:fn {:error/message "a question is never blank"} (complement str/blank?)]]]
   [:context        string?]
   [:recommendation {:optional true} string?]
   [:after          string?]
   ;; At least one, and the needs-you card depends on it: a triage card's Accept reads only the
   ;; letters chosen back, so a question with no direction could only be answered in words that
   ;; Accept would drop. The card offers words only where its send records them (`:words?`).
   [:directions     [:vector {:min 1 :max authoring-branch-cap} Direction]]])

(def ^:private triage-report-common
  "Everything a triage report holds except its questions, whose shape is what the eras differ
   in: a flat `:directions` list before, `:questions` after."
  [[:format        [:= :triage-report]]
   [:ticket-key    string?]
   [:determination [:enum :bug :not-a-bug :needs-info]]
   [:title         string?]          ; §1 enriched title
   [:summary       string?]          ; §1 enriched description (markdown text)
   [:confidence    Confidence]       ; §1
   [:routing       {:optional true} [:maybe Routing]] ; §2 — absent on pre-routing reports, nil for Slack
   [:design-frame  {:optional true} DesignFrame] ; absent on pre-design-spine reports
   [:notion-writes [:maybe NotionWrites]] ; §3 — nil for slack
   [:defer-note    {:optional true} string?]   ; why the plan was deferred (paired with :squirrel)
   [:trail         [:vector [:map {:closed true}
                             [:ref  string?]
                             [:note string?]]]]]) ; §5 log-only

(def TriageReport
  "The §1–3 + §5 report. No §4 field — the dismiss recommendation is dropped at the
   schema level. `:at` is NOT here: the ledger stamps it at read time.

   Each question's `:directions` is capped at the letter set, off the same constant
   Blocker's `:options` uses. The cap belongs on the report rather than on the render: a
   seventh branch lettered nowhere would still be described on the card, so the
   card and the buttons would disagree about the question with nothing on screen
   saying why. Bounding it here is the one place that can say so once."
  (into [:map {:closed true}]
        (conj triage-report-common [:questions [:vector TriageQuestion]])))

(def ^:private TriageReportUncapped
  "The pre-2026-09 TriageReport: `:directions` was uncapped. Read-era only — see
   `read-schemas`."
  (into [:map {:closed true}]
        (conj triage-report-common [:directions [:vector Direction]])))

(def ^:private TriageReportAny
  "Every triage report ever writable: by questions, or by one directions list of either cap."
  [:or TriageReport TriageReportUncapped])

(def ^:private proposed-ticket-common
  "Fields shared by both proposed-ticket templates."
  [[:format      [:= :proposed-ticket]]
   [:title       :string]
   [:ticket-type :string]                        ; Notion Type: "bug" | "improvement"
   [:priority    {:optional true} [:maybe :string]]
   [:source-url  :string]])

(def BugProposal
  "Bug template: a defect, root-caused. :fix carries the file:line targets."
  (into [:map {:closed true}]
        (concat proposed-ticket-common
                [[:problem    :string]
                 [:root-cause :string]
                 [:fix        :string]
                 [:watch-out  {:optional true} [:maybe :string]]])))

(def ChangeProposal
  "Improvement template: a request for new/better behavior. :proposed-change
   carries the file:line touchpoints."
  (into [:map {:closed true}]
        (concat proposed-ticket-common
                [[:request         :string]
                 [:proposed-change :string]
                 [:rationale       :string]
                 [:watch-out       {:optional true} [:maybe :string]]])))

(def ^:private code-reference
  "What a product section may not hold: a backtick, a path with a source-file extension, or a
   name:number coordinate. These are the marks of text written for an engineer, and a product
   section is read by someone who never opens the code. A clock time (10:30) is not a coordinate:
   the name must contain a letter."
  #"`|[\w./-]+\.(?:cljs|cljc|clj|edn|js|jsx|mjs|cjs|ts|tsx|css|scss|sass|sql|py|rb|java|kt|swift|php|rs|sh|html|xml|json|toml|ya?ml)\b|\b[\w./-]*[A-Za-z][\w./-]*:\d+\b")

(def ^:private ProductText
  [:and :string
   [:fn {:error/message "product text names code — no backticks, source-file paths or name:line"}
    #(not (re-find code-reference %))]])

(defn- bug-product
  "A bug's product sections, each section's text held to `text`."
  [text]
  [:map {:closed true}
   [:where           text]
   [:what-happens    text]
   [:expected        text]
   [:steps           {:optional true} [:vector {:min 1} text]]
   [:who-is-affected text]])

(defn- improvement-product
  "An improvement's product sections, each section's text held to `text`."
  [text]
  [:map {:closed true}
   [:where     text]
   [:today     text]
   [:asked-for text]
   [:why       text]])

(def ProductSections
  "The reader-facing description of a bug, in product terms: what someone using brian meets and
   expects. Filed as the Notion page body; never carries a cause or a code name."
  (bug-product ProductText))

(def ImprovementProduct
  "The reader-facing description of an improvement, in product terms: where it lands, how it
   works today, what is asked for, and why it matters and to whom. Filed as the Notion page body.
   No steps: there is nothing to reproduce."
  (improvement-product ProductText))

(defn- proposal-conclusion
  "Fields saying how triage concluded: a :product of `product-schema` to file (with the
   :app-domain it concerns), or a :doubt to put to the owner instead. Optional here so the
   read-era schema can share them; `one-conclusion` is what makes exactly one of the two required
   on write."
  [product-schema]
  [[:product    {:optional true} product-schema]
   [:app-domain {:optional true} AppDomain]
   [:doubt      {:optional true} :string]])

(def ^:private ProposedTicketAny
  "Every proposal ever written: those from before :product/:doubt existed, and improvements filed
   under the bug's product sections before they had their own. Product text reads as any string:
   what counts as naming code is a rule on writing, and it has grown since records were written."
  [:multi {:dispatch :ticket-type}
   ["bug"         (into BugProposal (proposal-conclusion (bug-product :string)))]
   ["improvement" (into ChangeProposal (proposal-conclusion [:or (improvement-product :string)
                                                             (bug-product :string)]))]])

(def ^:private ProposedTicketCurrent
  "What a proposal may be written as: each type's own product sections."
  [:multi {:dispatch :ticket-type}
   ["bug"         (into BugProposal (proposal-conclusion ProductSections))]
   ["improvement" (into ChangeProposal (proposal-conclusion ImprovementProduct))]])

(defn- one-conclusion?
  [{:keys [product doubt app-domain]}]
  (if product
    (and (nil? doubt) (some? app-domain))
    (and (string? doubt) (nil? app-domain))))

(def ^:private one-conclusion
  [:fn {:error/message "exactly one of :product (with :app-domain) or :doubt"} one-conclusion?])

(def ProposedTicket
  "A grounded ticket the triage-slack skill proposes. The template is chosen by :ticket-type —
   \"bug\" (problem/root-cause/fix, filed as ProductSections) or \"improvement\"
   (request/proposed-change/rationale, filed as ImprovementProduct); no default, so the skill has
   to classify.

   It carries two texts for two readers. The technical fields are for whoever reviews the gate;
   exactly one of :product (filed as the Notion page, with its :app-domain) or :doubt (put to the
   owner in the Slack thread, nothing filed) says how triage concluded. The gate card shows both
   texts (proposed-ticket->markdown); the page shows only `product-page`."
  [:and ProposedTicketCurrent one-conclusion])

(def ^:private ProposedTicketRead
  "A ProposedTicket as any verdict on disk may hold it: an improvement may carry the bug's product
   sections it was written with before improvements had their own."
  [:and ProposedTicketAny one-conclusion])

(def ^:private TicketKey
  "Names one ticket within a thread's verdict; it becomes part of that ticket's Slack id, so it is
   only what the Slack adapter's ticket id accepts."
  [:re #"^[a-z0-9][a-z0-9-]*$"])

(defn- proposed-tickets
  "A thread's verdict whose tickets are each `ticket-schema`."
  [ticket-schema]
  [:and
   [:map {:closed true}
    [:format     [:= :proposed-tickets]]
    [:title      :string]
    [:source-url :string]
    [:tickets    {:optional true}
     [:vector {:min 1}
      [:map {:closed true}
       [:key    TicketKey]
       [:ticket [:and ticket-schema [:fn {:error/message "a thread's ticket concludes with :product"}
                                     #(some? (:product %))]]]]]]
    [:doubt      {:optional true} :string]]
   [:fn {:error/message "exactly one of :tickets or :doubt"}
    (fn [{:keys [tickets doubt]}] (not= (some? tickets) (some? doubt)))]
   [:fn {:error/message "ticket keys must be unique"}
    (fn [{:keys [tickets]}] (or (nil? tickets) (apply distinct? (map :key tickets))))]])

(def ProposedTickets
  "A Slack THREAD's triage verdict: either the tickets the thread holds — each a ProposedTicket
   concluding with :product, under a key unique within the record — or one :doubt about the whole
   thread. Never both, never an empty list. Concluding it gives every ticket a workstream of its
   own, where that ticket is filed, gated and driven exactly as a single proposal is."
  (proposed-tickets ProposedTicket))

(def ^:private ProposedTicketsRead
  "A thread's verdict as written before improvements had their own product sections."
  (proposed-tickets ProposedTicketRead))

(def ^:private standing-principles
  [:principles {:optional true} [:vector string?]])

(def Standing
  "How this change relates to the project's stance (its durable architectural
   convictions). :extends and :challenges MUST carry the note: a commitment added
   or contradicted without saying why is exactly the silent-erosion case the
   relation exists to prevent. :conforms is the normal case and needs no note."
  [:multi {:dispatch :relation}
   [:conforms   [:map {:closed true}
                 [:relation [:= :conforms]]
                 standing-principles]]
   [:extends    [:map {:closed true}
                 [:relation [:= :extends]]
                 standing-principles
                 [:note string?]]]
   [:challenges [:map {:closed true}
                 [:relation [:= :challenges]]
                 standing-principles
                 [:note string?]]]])

(def Assumption
  "One inferred fact about the area's *current* design, plus what it was read
   from. The current design is deliberately unwritten — each change infers the
   slice it needs — so this is where that inference is captured rather than lost
   with the session. :drift names where the current design departs from the
   stance: is-vs-ought, stated instead of silently codified."
  [:map {:closed true}
   [:about string?]
   [:read  [:vector string?]]
   [:drift {:optional true} string?]])

(def Rejected
  "An alternative the design gave up and why. :area names the area of the design — an element id,
   or a claim id — whose approach it was, when a step-back on that area replaced it: what makes the
   record say what approach replaced what, and what resets the area's heat."
  [:map {:closed true}
   [:alternative string?]
   [:why-not     string?]
   [:area        {:optional true} string?]])

(def StepBack
  "One step a design decision took on a hot area (`record/hot-areas`): the area by its element or
   claim id, the step — :restate its approach, :recut, :resurvey, or :ask a person one area-level
   question — and the classes of finding that made the area hot, as the judge words them."
  [:map {:closed true}
   [:area    string?]
   [:step    [:enum :restate :recut :resurvey :ask]]
   [:classes [:vector string?]]])

(def Layer
  "One intended layer of the vertical cut — claim + review mode only. Bookmarks,
   slugs and ordering are /stack's mechanics, not the design's claim."
  [:map {:closed true}
   [:claim string?]
   [:mode  [:enum :mechanical :judgment]]])

(def SeamLegacy
  "LEGACY READ SHAPE — a seam from before :closed-by existed, when visibility was
   the whole of the obligation. Not registered for writing; see Seam."
  [:map {:closed true}
   [:what        string?]
   [:visible-how string?]])

(def Seam
  "Deliberate, visible incompleteness. /spin-out's veto turns on this: invisibly
   incomplete is a defect, visibly incomplete is a decision — so say how a reader
   sees it.

   :closed-by is the second half of that, and it was missing. Visibility told a
   reader the seam was intentional; nothing told anyone it would ever be closed,
   because :seams lives in a record that stops being read the moment the
   workstream merges. So a seam names its closure and there are exactly three
   honest answers: a phase of this record's own plan closes it, a spun-out
   follow-up closes it (and then the ref is the deferral — \"later\" in a PR
   comment is a wish), or nothing closes it, which is a decision that has to
   carry its reason.

   The :phase case names a phase by its :claim; workstream/append-entry! rejects
   one that names no phase on the same record, which is also what stops a record
   with no phase plan from claiming a phase will close anything."
  [:multi {:dispatch :closed-by}
   [:phase     [:map {:closed true}
                [:what        string?]
                [:visible-how string?]
                [:closed-by   [:= :phase]]
                [:phase       string?]]]
   [:spun-out  [:map {:closed true}
                [:what        string?]
                [:visible-how string?]
                [:closed-by   [:= :spun-out]]
                [:ref         string?]]]
   [:permanent [:map {:closed true}
                [:what        string?]
                [:visible-how string?]
                [:closed-by   [:= :permanent]]
                [:why         string?]]]])

(def Invariant
  "One invariant, with the moment it holds. A design that lands once has only one
   such moment, which is why this used to be a bare string and why a bare string
   is still what an unphased record writes.

   A phase plan has several landings, and between them some invariants are false
   BY DESIGN — during an expand/migrate/contract, \"there is exactly one writer\"
   is deliberately untrue for the whole middle phase. Without :holds the review
   warden reads that deliberate state as an invalidated design and escalates a
   decision that was already made.

     :always         holds at EVERY phase boundary, so review checks it every time
     :on-completion  holds only once the last phase lands; checked there, and
                     nowhere before"
  [:map {:closed true}
   [:invariant string?]
   [:holds     [:enum :always :on-completion]]])

(def Gate
  "A phase's exit criterion: what must be observed of the RUNNING system before
   the next phase may start. This is the field that separates a phase from a
   to-do — a phase carrying no gate is a wish with an ordinal, the same failure
   /spin-out §6 names for a deferral filed without its :reason.

   :kind is required because it decides how the criterion is checked, and getting
   that wrong is how a gate becomes a formality:

     :observation  a measurement on the live system (a counter, a discrepancy
                   rate, an error budget)
     :soak         elapsed time with nothing observed — a period, not a metric
     :completion   a finite job done (a backfill drained, N of N callers moved)

   nido observes no production today, so nothing here is machine-checked: the
   criterion is asserted with its evidence when the phase advances, the way a
   spin-out's :reason is required and not verified."
  [:map {:closed true}
   [:kind      [:enum :observation :soak :completion]]
   [:criterion string?]])

(def PhaseUndo
  "How this phase is taken back, answered before it ships rather than during the
   incident. Every branch carries its own justification, because the three
   answers are not interchangeable and the difference is the whole value of a
   phase plan — it is what tells you WHICH phase is the one you cannot undo.

     :revert   roll back to the previous phase; :by says how
     :forward  no way back, but a further landing fixes it; :by says what
     :none     the point of no return; :why says what makes it irreversible"
  [:multi {:dispatch :how}
   [:revert  [:map {:closed true} [:how [:= :revert]]  [:by  string?]]]
   [:forward [:map {:closed true} [:how [:= :forward]] [:by  string?]]]
   [:none    [:map {:closed true} [:how [:= :none]]    [:why string?]]]])

(def Phase
  "One landing of a phased change — the temporal cut, /phase's unit, sibling of
   Layer. The two are not the same unit and the difference is sharp: /land
   collapses a stack into a single PR before merging it, so no intermediate
   layer state is ever observed by a running system, and a layer's obligation is
   only that the build is green there. (That collapse is what buys the weaker
   obligation. A merge queue merges its entries one at a time, so a stack
   enqueued as n PRs lands in pieces and every layer boundary becomes a deploy
   boundary.) A phase boundary IS a deploy, so its obligation is that the system
   is habitable there.

   :claim is about the RUNNING system, not the diff — what is true in production
   once this lands. One sentence, no \"and\", same test as a layer's.

   :habitable is what makes \"could you live here indefinitely?\" answerable from
   the record instead of from memory. It is the field that catches the phase that
   is really half a phase."
  [:map {:closed true}
   [:claim     string?]
   [:habitable string?]
   [:exit      Gate]
   [:undo      PhaseUndo]])

(defn ^{:malli/schema [:=> [:cat :any] :Invariant]}
  invariant
  "Normalise one :invariants entry to {:invariant <string> :holds <keyword>}.

   A plain string is what every record written before phasing carries, and it
   means :always — a change that lands once has exactly one moment for an
   invariant to hold at, so there was nothing else it could have meant. Every
   reader goes through here rather than testing string? at the point of use,
   which is how the two shapes stay one concept."
  [x]
  (if (string? x) {:invariant x :holds :always} x))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  seam-closure
  "The one-line rendering of what closes `seam`, or nil for a legacy seam that
   names no closure. nil is a real answer here and is rendered as absence rather
   than as \"unknown\": the record predates the obligation, so saying nothing is
   more honest than implying its author declined to answer."
  [{:keys [closed-by phase ref why]}]
  (case closed-by
    :phase     (str "closed by phase — " phase)
    :spun-out  (str "spun out as " ref)
    :permanent (str "permanent — " why)
    nil))

(def Supersedes
  "Set when this record amends one the review found wrong. The superseded entry
   stays in the ledger — a design is amended and cited, never silently rewritten."
  [:map {:closed true}
   [:seq int?]
   [:why string?]
   ;; What a person has already granted that this amendment carries — cost, a :revisit of the
   ;; baseline — in their words. Read on a design a person wrote, as a :design-approved's :note
   ;; is: it narrows what a design round asks, and is evidence for no check. Ignored on a record
   ;; the loop's amender wrote, which may not grant anything.
   [:granted {:optional true} string?]
   ;; The entries whose question a person answered, when this record carries their answer: the
   ;; asking decision, or any entry of the chain that asks it. A round pairs the answer with these
   ;; alone. Ignored on a record the loop's amender wrote, which answers nothing.
   [:answers {:optional true} [:vector {:min 1} [:map {:closed true} [:seq int?]]]]])

(def Intent
  "What the task is FOR, and what would make it done. Authored BEFORE the design
   that cites it, and closed against everything that needs the change to fill in
   — the same test the baseline is held to, for the same reason.

   It exists because intent was the last yardstick a round could not resolve from
   durable state. Everything else a decision is judged against — the baseline, the
   stance, the rejected alternatives — is written down and citable; the goal
   arrived as an argument typed by whoever ran the round. Two decisions over
   identical records could therefore disagree, and on this workstream's own ledger
   two of them did.

   Authoring order carries as much weight as the content. Goals written after the
   design are goals the design satisfies, which is the same contamination that
   moved the current-design inference out of :assumes and into its own event. The
   ledger cannot check when you wrote it, but it can check that you cited it, and
   the schema can refuse anything that only makes sense once you know the answer.

   :done-when is what makes the goal falsifiable. A goal nobody can fail to meet
   cannot tell an over-serving design from a right-sized one, which is the whole
   job of the goal-served check."
  [:map {:closed true}
   [:format    [:= :intent]]
   [:goal      string?]
   [:done-when [:vector {:min 1} string?]]
   [:context   {:optional true} string?]
   ;; The goal this one replaces, when it replaces one. The same {:seq :why} the
   ;; other two foundations carry, and it arrives for the reason theirs did: a
   ;; goal that moved mid-flight had no legal way to be recorded, so the only
   ;; doors were a spin-out — wrong when the work stays here — or a retraction,
   ;; which discards a design that may still be mostly right.
   ;;
   ;; It carries no classification of the amendment. What survives a goal change
   ;; is not predicted by how far the goal moved: a narrowing can admit a cleaner
   ;; interface and cost more than a widening does. So the record says what
   ;; changed and why, and each rung above concludes for itself.
   [:supersedes {:optional true} Supersedes]
   ;; A second unit of work on the same workstream, independent of the goal already
   ;; there. A marker rather than a citation: the unit it opens stands on nothing.
   ;; Once a workstream holds a goal, one of this and :supersedes is owed — the
   ;; append refuses a later intent carrying neither, because only its author knows
   ;; whether it amends the goal there or opens another.
   [:independent {:optional true} [:= true]]])

(def IntentRelation
  "Which entry states what this change is for. :seq names an :intent entry, and
   the append boundary refuses anything else — a triage report is not a goal:
   each of its :directions is a branch a human picks BETWEEN at the gate, so one
   report stands for several possible units rather than stating the goal of one.

   A citation rather than a lookup, for the reason the baseline is one: resolving
   'the latest intent' would let an entry appended later silently change what an
   already-judged decision was judged against."
  [:map {:closed true}
   [:seq int?]])

(def Route
  "Where one health observation from the cited baseline goes. The baseline
   observes and never routes, because routing needs the change; this is the
   other half of that split, and the reason the observations carry ids.

   Four destinations, and the asymmetry between them is deliberate. :fix-here is
   the conservative default and defends itself — you are doing the work. The
   other three are all forms of NOT doing it here, so each has to say why, the
   same way :conforms needs no note and :extends does.

   :spin-out additionally requires a :ref. 'We should clean this up later' in a
   PR comment is a wish; the doctrine's rule is that there is no spin-out
   without a ref, and this is where it stops being a matter of nerve.

   :constrains is the destination for an observation that is not work at all —
   it bounds what this change may leave behind. An observation the baseline
   marked :invisibly-incomplete? can never be spun out, and the ledger enforces
   that when the design is appended."
  [:multi {:dispatch :to}
   [:fix-here   [:map {:closed true}
                 [:health-id string?]
                 [:to        [:= :fix-here]]
                 [:why       {:optional true} string?]]]
   [:constrains [:map {:closed true}
                 [:health-id string?]
                 [:to        [:= :constrains]]
                 [:why       string?]]]
   [:spin-out   [:map {:closed true}
                 [:health-id string?]
                 [:to        [:= :spin-out]]
                 [:why       string?]
                 [:ref       string?]]]
   [:declined   [:map {:closed true}
                 [:health-id string?]
                 [:to        [:= :declined]]
                 [:why       string?]]]])

(def lenses
  "The borrowed perspectives a baseline may read a claim or a module through.

   Each lens is one source's view of ONE subject, with a closed set of verdicts.
   That shape is the point, and it replaced a single flat :kind that had crushed
   three unrelated questions into one enum: essential/derived/accidental is not a
   property of design claims in general, it is Out of the Tar Pit's verdict about
   STATE, and it means nothing applied to anything else.

   Registered as data so the set is extendable. Adding a perspective is adding an
   entry — the schema, the prompts and the weakening detector all derive from
   here, and none of them names a lens.

   Deliberately small to begin with. A lens nobody uses is noise in every prompt,
   and the five here are the ones with the sharpest verdicts: two for what the
   parts hold and do, one for the quality of a boundary, one for the arrangement,
   and one for the LEVEL — because state, control and depth are all properties of
   a PART, a baseline that never judges the arrangement has described a list, and
   one that never judges how the parts stack has described a plan view."
  {:tarpit/state
   {:source     "Out of the Tar Pit (Moseley & Marks)"
    :applies-to :claim
    :question   "does the problem require this state, or is holding it our doing?"
    :verdicts   {:essential  "irreducible input — cannot be computed from anything else held"
                 :derived    "computable from essential state by a stated relation"
                 :accidental "held for implementation reasons: a cache, a denormalisation, a second copy"}}

   :tarpit/control
   {:source     "Out of the Tar Pit (Moseley & Marks)"
    :applies-to :claim
    :question   "did the problem ask for this ordering, or did we impose it?"
    :verdicts   {:required "the problem itself demands this order"
                 :imposed  "sequenced because of how it was built; two things ordered that need not be"}}

   :ousterhout/depth
   {:source     "A Philosophy of Software Design (Ousterhout)"
    :applies-to :module
    :question   (str "is the interface small against what the module does? "
                     "INTERFACE MEANS WHAT IS DEPENDED ON FROM OUTSIDE — Parnas's "
                     "'what others may assume' — not what the namespace happens to "
                     "make public. A var published and called by nobody outside is "
                     "not interface; it is a visibility choice.")
    :verdicts   {:deep    "a small interface over substantial functionality"
                 :shallow "the interface costs about what it hides — the boundary buys nothing"}}

   :parnas/dependency
   {:source     "On the Criteria To Be Used in Decomposing Systems into Modules (Parnas)"
    :applies-to :claim
    :question   "does the caller depend on the interface, or on the secret behind it?"
    :verdicts   {:on-interface "the caller depends only on what the module publishes"
                 :on-secret    "the caller depends on a decision the module was supposed to hide"
                 :cyclic       "the dependency runs both ways, so neither module hides anything from the other"}}

   ;; The one lens a survey OWES rather than may offer: every stratum a baseline lists is read
   ;; through it, which is what makes looking for structural tension an obligation with a fixed
   ;; point — one reading per stratum — instead of an audit with none.
   :stratified/level
   {:source     (str "Lisp: A Language for Stratified Design (Abelson & Sussman); "
                     "Grokking Simplicity, ch. 8-9 (Normand)")
    :applies-to :stratum
    :question   (str "is this one level — a vocabulary the strata resting on it are written in, "
                     "and use through its interface alone?")
    :verdicts   {:sound    "one vocabulary, used through its interface alone by what rests on it"
                 :mixed    "more than one level: some of its modules are written in what others of its modules provide"
                 :bypassed "code resting on it reaches past it into what it rests on, whether or not an edge declares the reach"
                 :wide     "its interface offers what nothing above is written in, or what the level above could build by combining what it already provides"
                 :not-a-level "nothing resting on it is written in its vocabulary, and it is not the one level the program is written at: a feature split off that level, a helper, an output sink, or a cut made only to satisfy a law"}}})

(defn- reading-schema
  "The Reading shape for a subset of the registry. Built from the data rather
   than written out, so a new lens needs no schema edit."
  [subset]
  (into [:multi {:dispatch :lens}]
        (for [[lens {:keys [verdicts]}] (sort-by key subset)]
          [lens [:map {:closed true}
                 [:lens    [:= lens]]
                 [:verdict (into [:enum] (sort (keys verdicts)))]
                 ;; A verdict with no reason is a label, and labels are what
                 ;; reading through a borrowed perspective is meant to replace.
                 [:because string?]]])))

(defn- lenses-for [applies-to]
  (into {} (filter #(= applies-to (:applies-to (val %)))) lenses))

(def ClaimReading  (reading-schema (lenses-for :claim)))
(def ModuleReading (reading-schema (lenses-for :module)))

(def ElementReading
  "A reading an element of the shared model may carry: a module's depth, or a stratum's level.
   One schema over both subjects, because an element's sort is a sibling field the reading cannot
   see; the survey prompt names which lens reads which sort."
  (reading-schema (merge (lenses-for :module) (lenses-for :stratum))))

(def Module
  "One module of the area's decomposition, in Parnas's sense: a module is what it
   HIDES, not what it contains.

   :hides is the design decision nothing outside may depend on — a storage
   choice, a wire format, an ordering, an algorithm. :interface is what the rest
   of the system is allowed to know. A module that hides nothing is a file; two
   modules that hide the same decision are one module with a boundary drawn through
   it, and both are findings.

   Named separately from :load-bearing because the decomposition is structure
   rather than a claim about behaviour, and because it is what the design round's
   `decomposable` check reads."
  [:map {:closed true}
   [:id        string?]
   [:module    string?]
   [:hides     string?]
   [:interface string?]
   [:readings  {:optional true} [:vector ModuleReading]]])

(def LoadBearing
  "One property the CURRENT code already relies on — not what ought to hold, but
   what would break if you violated it. This is the field that makes the routing
   question answerable by derivation instead of taste: behaviour that violates one
   of these is an implementation defect, and behaviour that honours every one of
   them and is still wrong indicts the design itself.

   :falsified-by is the anti-theatre rule, and it replaced a file:line citation
   for a reason worth stating. Requiring a coordinate meant only claims WITH a
   coordinate could be made, which silently excluded every claim about the
   decomposition — a composition property is true of no single line — and
   admitted a stream of implementation archaeology instead. So the obligation is
   now to name the COUNTEREXAMPLE: the thing that, if it exists, makes this
   false. It is a harder obligation than pointing, not a softer one, because a
   counterexample has to be constructed rather than located.

   :readings are where the analysis lives: this property, read through borrowed
   perspectives (see `lenses`). Optional and plural — not every claim takes every
   lens, some take none, and one may take two. What is NOT allowed is a verdict
   without a reason.

   :evidence stays, and is now optional: where you looked, when there is
   somewhere to look."
  [:map {:closed true}
   ;; A short stable slug, and the thing that lets any of this converge. Health
   ;; observations have carried one from the start, so a design record can route
   ;; them; a claim needs one so a REVIEW can say which claim it refuted, and so
   ;; the next round can say whether that claim is still wrong.
   ;;
   ;; Without it nothing survives an amendment. Measured over five rounds on one
   ;; baseline: of six claims, one kept its text and NONE kept an evidence
   ;; reference — so "you fixed this and it is still wrong" was indistinguishable
   ;; from "here is something new", and the stall detector could never fire.
   [:id           string?]
   [:property     string?]
   [:falsified-by string?]
   [:readings     {:optional true} [:vector ClaimReading]]
   [:evidence     {:optional true} [:vector string?]]
   [:drift        {:optional true} string?]])

(def ExtensionPoint
  "Somewhere the current design already admits extension, and how. The mirror of
   :load-bearing — that names what cannot move, this names where it can. A change
   landing on one of these extends the design; one that needs a point which is not
   here is asking for the design to be revisited.

   Deliberately NOT called a seam. In /design and /spin-out a seam is a *change's*
   own visible incompleteness, which is a different thing, and one word for both
   would collide two ideas this vocabulary was built to keep apart."
  [:map {:closed true}
   [:at  string?]
   [:how string?]])

(def HealthObservation
  "One thing about the area's health that the baseline ENCOUNTERED while
   establishing what the operating design is. Deliberately not an audit: a pass
   that goes looking will always find something, and the area would then be
   reviewed in full at the start of every workstream that touches it. Bounded by
   the same :bounded-by as everything else in the record.

   :axis carries the weight, because the two halves fail differently and the
   remedy differs with them. A strong design shakily implemented is debt — no
   threat to what is about to be built, and the most routable class there is. A
   weak design cleanly implemented is the dangerous one: it looks healthy,
   everything downstream inherits it, and it is what should turn a change's
   declared relation from :within into :revisit. Collapsing them yields the
   useless baseline output ('this area is a bit messy') instead of the useful one
   ('the boundary is in the wrong place, and the code honouring it is why nobody
   noticed').

   :invisibly-incomplete? marks the class /spin-out's veto turns on — an
   inconsistency a future reader would read as intentional. It is an is-claim
   about the code, true whoever is building whatever, which is why it can be
   stated here without the record crossing into routing.

   :id is how a design record names this observation when it routes it, so it
   has to be unique within the baseline.

   :about names the strata the observation is about, by the ids the baseline's
   model lists. A tension a stratification reading finds carries it, so the
   observations one stratum gathers can be read together across workstreams."
  [:map {:closed true}
   [:id          string?]
   [:observation string?]
   [:axis        [:enum :design :implementation]]
   [:evidence    [:vector {:min 1} string?]]
   [:invisibly-incomplete? {:optional true} boolean?]
   [:about       {:optional true} [:vector {:min 1} string?]]])

(defn- distinct-record-ids?
  "Ids are unique within a baseline, per kind. A duplicate makes `which claim did
   you refute` unanswerable, which is the one question the id exists to answer."
  [{:keys [load-bearing modules]}]
  (and (or (< (count load-bearing) 2) (apply distinct? (map :id load-bearing)))
       (or (< (count modules) 2) (apply distinct? (map :id modules)))))

(defn- distinct-health-ids?
  "Health observation ids are unique within one baseline. A duplicate would make
   'routed exactly once' unanswerable for the design record that cites it."
  [{:keys [health]}]
  (or (< (count health) 2) (apply distinct? (map :id health))))

;; ── The shared model ────────────────────────────────────────────────────────
;;
;; The part a baseline and a design have in common: the area as declared ELEMENTS and the
;; CLAIMS made about them. A baseline's model is the area as it is; a design's is the area as
;; the change leaves it. One schema for both, so a claim is the same thing whichever record
;; states it — and so one record can be derived from another and two can be combined by id.

(def Evidence
  "What checks a claim. Recorded, never inferred, because how much of a design still rests on
   a round's judgement is a question the ledger has to be able to answer on its own.

     :round  a round's judgement is the only check
     :test   named tests cover it
     :law    a named law in the declared design checks it"
  [:multi {:dispatch :by}
   [:round [:map {:closed true} [:by [:= :round]]]]
   [:test  [:map {:closed true} [:by [:= :test]] [:tests [:vector {:min 1} string?]]]]
   [:law   [:map {:closed true} [:by [:= :law]] [:law string?]]]])

(def Element
  "One declared element of the area, named by its canvas identity — `ns/name` as the declared
   design lists it — with its sort. A module may say what it hides and what the rest may assume
   of it, and carry readings of its depth; those are optional because an operation, a kind and a
   role hide nothing of their own.

   A role states who plays it under :plays, and only a role does: its players are authored, never
   derived, so the record carries the membership a claim about the role binds, and a later
   combination can see it change.

   A stratum is a level of the code, and its :interface is the vocabulary it provides to the
   strata written in it — the claim a level makes. Its readings are of its level.

   :read-at is where the author looked, as on a claim: an :interface or :hides is as universal as
   any statement — `the rest calls only these` is refuted by one outside caller — and the search
   that established it has to be somewhere the next reader can run it again.

   :defines-generation marks an element whose change makes a new generation of the design: within
   a generation the marked ids hold, and changing them takes a :generation entry. The mark says
   only that; how a marked element is carried is decided above the ledger. Absent means unmarked —
   there is no `false`, so a record says nothing about an element it does not mark."
  [:map {:closed true}
   [:id        string?]
   [:sort      [:enum :module :operation :kind :role :stratum]]
   [:hides     {:optional true} string?]
   [:interface {:optional true} string?]
   [:plays     {:optional true} [:vector {:min 1} string?]]
   [:readings  {:optional true} [:vector ElementReading]]
   [:read-at   {:optional true} [:vector string?]]
   [:defines-generation {:optional true} [:= true]]])

(def Claim
  "One claim about the area, the same in a baseline and a design.

   :id is stable across amendments — it is how a round names what it confirmed or refuted, and
   how two records are combined. :about names the elements or roles the claim is about, by the
   ids the model lists, and is never empty: a claim about nothing declared is prose. :falsified-by
   is the counterexample a reviewer goes looking for. :read-at is where the author looked, when
   there was somewhere to look."
  [:map {:closed true}
   [:id           string?]
   [:about        [:vector {:min 1} string?]]
   [:statement    string?]
   [:falsified-by string?]
   [:evidence     Evidence]
   [:readings     {:optional true} [:vector ClaimReading]]
   [:read-at      {:optional true} [:vector string?]]
   [:drift        {:optional true} string?]])

(defn- distinct-model-ids?
  "Element ids are unique among elements and claim ids among claims. A duplicate makes `which
   claim did you confirm` unanswerable, and a combination by id ambiguous."
  [{:keys [elements claims]}]
  (and (or (< (count elements) 2) (apply distinct? (map :id elements)))
       (or (< (count claims) 2) (apply distinct? (map :id claims)))))

(defn- subjects-listed?
  "Every id a claim is about is an element the same model lists. What the declared design holds
   is a round's question; that a claim names something the record itself declares is this one's."
  [{:keys [elements claims]}]
  (let [ids (into #{} (map :id) elements)]
    (every? #(every? ids (:about %)) claims)))

(def Removed
  "The ids a model states as gone from the model it is laid over, elements and claims apart. Only a
   design says it: a design restates nothing it keeps, so an id missing from its model is carried,
   and taking one out has to be said."
  [:map {:closed true}
   [:elements {:optional true} [:vector {:min 1} string?]]
   [:claims   {:optional true} [:vector {:min 1} string?]]])

(defn- removals-not-restated?
  "Nothing a model states as removed does it also state. An id both stated and removed says two
   opposite things about one element or claim, and a combination by id could take either."
  [{:keys [elements claims removed]}]
  (and (not-any? (set (:elements removed)) (map :id elements))
       (not-any? (set (:claims removed)) (map :id claims))))

(def Model
  "The area as elements and the claims made about them, and — in a design — the ids it states as
   removed from the model it is laid over."
  [:and
   [:map {:closed true}
    [:elements [:vector {:min 1} Element]]
    [:claims   [:vector {:min 1} Claim]]
    [:removed  {:optional true} Removed]]
   [:fn {:error/message "element ids and claim ids must each be unique within a model"}
    distinct-model-ids?]
   [:fn {:error/message "every claim must be about an element the model lists"}
    subjects-listed?]
   [:fn {:error/message "a model never states an id it also states as removed"}
    removals-not-restated?]])

;; ── Strata ──────────────────────────────────────────────────────────────────
;;
;; A record written since strata entered the model says which levels it touches, in :strata —
;; possibly none. The field is also what marks the era: a record without it was written before, and
;; is read and judged as it was then. Absence of :layers could not mark it, since most designs of
;; every era carry none.

(defn- strata-listed?
  "The strata a record names are exactly the stratum elements its model lists, each once. :strata
   is the record's statement of which levels it touches and :model is where each is described, so
   the two may not say different things."
  [{:keys [strata model]}]
  (and (or (< (count strata) 2) (apply distinct? strata))
       (= (set strata)
          (into #{} (comp (filter #(= :stratum (:sort %))) (map :id)) (:elements model)))))

(defn- readings-fit-strata?
  "A stratum is read only through a lens about a level, and such a lens reads only a stratum. A
   reading cannot see the sort of the element it is on, so the pairing is held here."
  [{:keys [model]}]
  (let [level? #(= :stratum (:applies-to (get lenses (:lens %))))]
    (every? (fn [{:keys [sort readings]}]
              (if (= :stratum sort) (every? level? readings) (not-any? level? readings)))
            (:elements model))))

(def ^:private strata-checks
  "What every record naming its strata is held to, baseline or design."
  [[:fn {:error/message "the strata a record names are exactly the stratum elements its model lists, each once"}
    strata-listed?]
   [:fn {:error/message "a stratum is read only through a lens about a level, and such a lens reads only a stratum"}
    readings-fit-strata?]])

(defn- strata-read-as-levels?
  "Every stratum a baseline lists says what it provides, and carries a reading of its level. The
   reading is owed rather than offered: it is the one place a survey is obliged to look for
   structural tension, and one reading per stratum is what keeps that obligation from becoming an
   audit with no end."
  [{:keys [model]}]
  (every? (fn [{:keys [sort interface readings]}]
            (or (not= :stratum sort)
                (and interface (some #(= :stratified/level (:lens %)) readings))))
          (:elements model)))

(defn- health-about-listed-strata?
  "A health observation about a stratum names one the baseline lists."
  [{:keys [health strata]}]
  (let [listed (set strata)]
    (every? #(every? listed (:about %)) health)))

(defn- tensions-reach-health?
  "A stratum read as anything but sound is named by a health observation. The reading is where a
   survey finds a structural tension; health is the only thing a design is obliged to route, so a
   tension left in a reading alone would be seen and never decided — today's levels kept by
   default, which is the one outcome looking was meant to stop."
  [{:keys [model health]}]
  (let [named (into #{} (mapcat :about) health)]
    (every? (fn [{:keys [id sort readings]}]
              (or (not= :stratum sort)
                  (every? #(or (not= :stratified/level (:lens %)) (= :sound (:verdict %))) readings)
                  (contains? named id)))
            (:elements model))))

(def ^:private baseline-fields
  "The fields a :baseline carries in every era from the decomposition onward.
   Spliced rather than repeated, so the pre-intent read shape and the current
   write shape cannot drift in anything but the one field that separates them."
  [[:format           [:= :baseline]]
    [:area             string?]
    [:bounded-by       string?]
    ;; The same boundary decision as `:bounded-by`, made RUNNABLE. `:bounded-by` says in prose
    ;; why the boundary sits where it does — which is the claim, and stays required. `:scope` is
    ;; the fukan selection that fetches that region of the project's DECLARED design: datalog
    ;; `:where` clauses binding `?n`, e.g. `[(Band ?n) (named ?n "Lane")]`.
    ;;
    ;; It exists because a scope should be ESTABLISHED, not configured. A session told its scope
    ;; up front was told by someone who had not read the code yet; the baseline round is the one
    ;; place that reads before it decides, and it already makes this decision as its first claim.
    ;; Recording it runnably is what lets every later session on this workstream be briefed with
    ;; the part of the design that governs the area, instead of all of it or none of it.
    ;;
    ;; OPTIONAL, and empty for a project that declares no design at all — most of them. A
    ;; baseline of an unmodelled project is not deficient, it just has nothing to select from.
    [:scope            {:optional true} [:vector any?]]
    [:shape            string?]
    ;; The decomposition and what it buys. Required, because they are the level
    ;; this record exists to operate at: a baseline that lists properties without
    ;; saying what the modules are and how they combine has described an
    ;; implementation, and every judgement made against it will be made about
    ;; the implementation too.
    [:modules          [:vector {:min 1} Module]]
    [:composition      string?]
    [:load-bearing     [:vector {:min 1} LoadBearing]]
    [:extension-points {:optional true} [:vector ExtensionPoint]]
    [:health           {:optional true} [:vector HealthObservation]]
    [:governing        {:optional true} [:vector string?]]
    [:drift            {:optional true} [:vector string?]]
    [:read             [:vector {:min 1} string?]]
    [:unknowns         {:optional true} [:vector string?]]
    ;; The baseline this one corrects, when it corrects one. Optional, and every
    ;; baseline written before this field existed carries none — which is the
    ;; case that matters, because it is what stops a reader inferring the edge
    ;; from append order instead.
    ;;
    ;; The baseline round already appends a corrected baseline per amendment and
    ;; said nothing about what it corrected, so a design citing the baseline the
    ;; round has since repaired had no way to be told which record would
    ;; re-establish its premise. Same {:seq :why} a design already carries: an
    ;; author names what they superseded, and nobody derives it.
    [:supersedes       {:optional true} Supersedes]])

(defn- baseline-shape
  "One baseline era: the common fields plus what that era adds, under the two
   uniqueness checks every era is held to."
  [extra]
  [:and (into [:map {:closed true}] (concat baseline-fields extra))
   [:fn {:error/message "health observation ids must be unique within a baseline"}
    distinct-health-ids?]
   [:fn {:error/message "claim and module ids must be unique within a baseline"}
    distinct-record-ids?]])

(def BaselinePreIntent
  "READ SHAPE — a baseline from before it named the intent it was scoped for.
   Identical to the current shape but for that one field, which is why both are
   built from `baseline-fields`. Not writable: a survey whose subject is
   remembered rather than recorded is what the citation exists to end."
  (baseline-shape []))

(def Baseline
  "An area's current design, as it is — the yardstick every later judgement in the
   workstream is made against. Authored BEFORE the design record and independent
   of it, which is the whole point: an inference made by someone who already knows
   the fix is an inference bent toward the fix.

   :health is the one field that is a judgement rather than a reading, and it is
   still an `is`: whether what is here holds, not whether it should be different.
   It never carries a destination — routing needs the change, and a baseline by
   someone who already knows the change is worth nothing. The design record that
   cites this baseline is what routes them.

   THE TEST FOR WHAT BELONGS HERE: every field must be fillable without knowing the
   change. That is why nothing about effort, direction or intended shape appears —
   those are the design record's business, and a field that needs them has crossed
   from `is` to `ought`.

   Scoped to the design that GOVERNS the behaviour, not to the files a change would
   touch. Those differ, and the difference is where design flaws hide: the blast
   radius is defined by the fix, while the flaw is routinely upstream of it. Hence
   :bounded-by — the scoping decision is the first claim this record makes, and the
   only guard against both failure modes (reading the whole codebase, and reading
   three files and calling it a design).

   Per workstream, and never written into the codebase. A checked-in current design
   rots and then lies, which is worse than one that is absent, because it is
   citable. /design §4 anticipates harvesting a written one from records like these
   later; this is not that."
  (baseline-shape [[:intent IntentRelation]]))

(defn- modules-say-what-they-hide?
  "Every module a baseline lists says what it hides and what the rest may assume of it. A module
   that hides nothing is a file, and a survey of files has described the implementation. A design
   names the modules its baseline describes without re-describing them, so it is held to this only
   for a module it adds — at the append, where the baseline it cites can be read."
  [{:keys [model]}]
  (every? #(or (not= :module (:sort %)) (and (:hides %) (:interface %)))
          (:elements model)))

(def ForkRelation
  "The :fork entry, on this workstream's own ledger, a child unit's first baseline was derived
   from. The :fork entry is what names the parent workstream and the records it forked; the
   baseline cites it rather than restating them, so there is one place a lineage is written."
  [:map {:closed true}
   [:seq int?]])

(def ^:private baseline-model-fields
  "The fields a baseline in the shared model carries in either tier. Spliced rather than repeated,
   so the tier before strata and the tier with them differ only in :strata."
  [[:format           [:= :baseline]]
   [:intent           IntentRelation]
   [:area             string?]
   [:bounded-by       string?]
   [:scope            {:optional true} [:vector any?]]
   [:shape            string?]
   [:model            Model]
   [:extension-points {:optional true} [:vector ExtensionPoint]]
   [:health           {:optional true} [:vector HealthObservation]]
   [:governing        {:optional true} [:vector string?]]
   [:drift            {:optional true} [:vector string?]]
   [:read             [:vector {:min 1} string?]]
   [:unknowns         {:optional true} [:vector string?]]
   [:supersedes       {:optional true} Supersedes]
   [:fork             {:optional true} ForkRelation]
   ;; The commit the survey describes, stamped by the verb that appends it — the tree its rounds
   ;; read (`nido.review.tree/reading`). A baseline derived from another (a fork's, an amender's)
   ;; carries none and names its :supersedes chain's.
   [:surveyed-at      {:optional true} [:re #"^[0-9a-f]{7,64}$"]]])

(def ^:private baseline-model-checks
  [[:fn {:error/message "health observation ids must be unique within a baseline"}
    distinct-health-ids?]
   [:fn {:error/message "every module a baseline lists must say what it hides and what the rest may assume of it"}
    modules-say-what-they-hide?]
   [:fn {:error/message "a baseline's model is laid over nothing, so it states no removals"}
    #(nil? (get-in % [:model :removed]))]])

(def BaselineModel
  "A baseline in the shared model: the area as declared elements and the claims it relies on,
   beside what only a baseline says — its area and boundary, its shape, where the design admits
   extension, its health, what it read and what it could not determine.

   The modules, load-bearing properties and composition of the survey shape are gone from it,
   not duplicated: a module is an element, a property is a claim about the elements it concerns,
   and the composition is a claim about the elements it composes. So the claim a baseline makes
   and the claim a design makes are one form, and nothing structural about the area lives
   outside :model.

   :fork is present on a baseline derived when its unit was forked, and names that :fork entry; a
   surveyed baseline names none. A baseline's model is laid over nothing, so it states no
   removals.

   READ SHAPE since strata entered the model: a baseline written now also carries :strata, and is
   `BaselineStrata`."
  (into [:and (into [:map {:closed true}] baseline-model-fields)] baseline-model-checks))

(def BaselineStrata
  "A baseline in the shared model that says which levels its bound reaches: :strata names the
   declared strata the area's modules belong to — floor first, and empty where none is declared —
   and each is a stratum element its model lists, saying what it provides and read through the
   stratification lens. Its health observations may name the strata they are about.

   The record that is judged by the stratified derivation rather than decomposable, because it
   carries :strata; one written before is judged as it was then."
  (into [:and (into [:map {:closed true}] (conj baseline-model-fields [:strata [:vector string?]]))]
        (concat baseline-model-checks
                strata-checks
                [[:fn {:error/message "every stratum a baseline lists says what it provides and carries a reading of its level"}
                  strata-read-as-levels?]
                 [:fn {:error/message "a health observation about a stratum names one the baseline lists"}
                  health-about-listed-strata?]
                 [:fn {:error/message "a stratum read as anything but sound is named by a health observation, so the design has to route it"}
                  tensions-reach-health?]])))

(def LoadBearingLegacy
  "READ SHAPE — a property from before the baseline moved up a level, carrying a
   required file:line citation and no classification. Not writable."
  [:map {:closed true}
   [:property string?]
   [:evidence [:vector {:min 1} string?]]
   [:drift    {:optional true} string?]])

(def BaselineLegacy
  "READ SHAPE — a baseline from before :modules, :composition and the claim
   vocabulary existed, when a load-bearing property was prose plus a coordinate.
   Not writable; kept so every baseline already on a ledger stays readable."
  [:and
   [:map {:closed true}
    [:format           [:= :baseline]]
    [:area             string?]
    [:bounded-by       string?]
    [:shape            string?]
    [:load-bearing     [:vector {:min 1} LoadBearingLegacy]]
    [:extension-points {:optional true} [:vector ExtensionPoint]]
    [:health           {:optional true} [:vector HealthObservation]]
    [:governing        {:optional true} [:vector string?]]
    [:drift            {:optional true} [:vector string?]]
    [:read             [:vector {:min 1} string?]]
    [:unknowns         {:optional true} [:vector string?]]
    ;; The baseline this one corrects, when it corrects one. Optional, and every
    ;; baseline written before this field existed carries none — which is the
    ;; case that matters, because it is what stops a reader inferring the edge
    ;; from append order instead.
    ;;
    ;; The baseline round already appends a corrected baseline per amendment and
    ;; said nothing about what it corrected, so a design citing the baseline the
    ;; round has since repaired had no way to be told which record would
    ;; re-establish its premise. Same {:seq :why} a design already carries: an
    ;; author names what they superseded, and nobody derives it.
    [:supersedes       {:optional true} Supersedes]]
   [:fn {:error/message "health observation ids must be unique within a baseline"}
    distinct-health-ids?]])

(def LoadBearingKindEra
  "READ SHAPE — a property from the brief era between the baseline moving up a
   level and the flat :kind being replaced by readings. It carries a
   counterexample, like a current one, and a single classification where a
   current one carries perspectives."
  [:map {:closed true}
   [:property     string?]
   [:kind         [:enum :essential-state :derived :module-boundary :composition :accidental]]
   [:falsified-by string?]
   [:evidence     {:optional true} [:vector string?]]
   [:drift        {:optional true} string?]])

(def ModuleNoId
  "READ SHAPE — a module from before claims and modules carried ids."
  [:map {:closed true}
   [:module    string?]
   [:hides     string?]
   [:interface string?]
   [:readings  {:optional true} [:vector ModuleReading]]])

(def LoadBearingNoId
  "READ SHAPE — a claim from before ids, carrying a counterexample and readings
   but nothing that survives being amended."
  [:map {:closed true}
   [:property     string?]
   [:falsified-by string?]
   [:readings     {:optional true} [:vector ClaimReading]]
   [:evidence     {:optional true} [:vector string?]]
   [:drift        {:optional true} string?]])

(def BaselineNoIds
  "READ SHAPE — a baseline with a decomposition and readings but no ids on its
   claims or modules. Not writable; the era lasted one afternoon and produced the
   measurements that ended it."
  [:and
   [:map {:closed true}
    [:format           [:= :baseline]]
    [:area             string?]
    [:bounded-by       string?]
    [:shape            string?]
    [:modules          [:vector {:min 1} ModuleNoId]]
    [:composition      string?]
    [:load-bearing     [:vector {:min 1} LoadBearingNoId]]
    [:extension-points {:optional true} [:vector ExtensionPoint]]
    [:health           {:optional true} [:vector HealthObservation]]
    [:governing        {:optional true} [:vector string?]]
    [:drift            {:optional true} [:vector string?]]
    [:read             [:vector {:min 1} string?]]
    [:unknowns         {:optional true} [:vector string?]]
    ;; The baseline this one corrects, when it corrects one. Optional, and every
    ;; baseline written before this field existed carries none — which is the
    ;; case that matters, because it is what stops a reader inferring the edge
    ;; from append order instead.
    ;;
    ;; The baseline round already appends a corrected baseline per amendment and
    ;; said nothing about what it corrected, so a design citing the baseline the
    ;; round has since repaired had no way to be told which record would
    ;; re-establish its premise. Same {:seq :why} a design already carries: an
    ;; author names what they superseded, and nobody derives it.
    [:supersedes       {:optional true} Supersedes]]
   [:fn {:error/message "health observation ids must be unique within a baseline"}
    distinct-health-ids?]])

(def BaselineKindEra
  "READ SHAPE — a baseline with a decomposition but with :kind on its properties.
   Not writable.

   Its era lasted hours, and a record was written in it. That is the whole
   argument for this file's read shapes existing: entries are immutable, so the
   reader's question is whether a record was valid when written, and a schema
   tightened without one silently deletes history — latest-entry swallows a parse
   failure, so the record does not error, it stops being there."
  [:and
   [:map {:closed true}
    [:format           [:= :baseline]]
    [:area             string?]
    [:bounded-by       string?]
    [:shape            string?]
    [:modules          [:vector {:min 1} ModuleNoId]]
    [:composition      string?]
    [:load-bearing     [:vector {:min 1} LoadBearingKindEra]]
    [:extension-points {:optional true} [:vector ExtensionPoint]]
    [:health           {:optional true} [:vector HealthObservation]]
    [:governing        {:optional true} [:vector string?]]
    [:drift            {:optional true} [:vector string?]]
    [:read             [:vector {:min 1} string?]]
    [:unknowns         {:optional true} [:vector string?]]
    ;; The baseline this one corrects, when it corrects one. Optional, and every
    ;; baseline written before this field existed carries none — which is the
    ;; case that matters, because it is what stops a reader inferring the edge
    ;; from append order instead.
    ;;
    ;; The baseline round already appends a corrected baseline per amendment and
    ;; said nothing about what it corrected, so a design citing the baseline the
    ;; round has since repaired had no way to be told which record would
    ;; re-establish its premise. Same {:seq :why} a design already carries: an
    ;; author names what they superseded, and nobody derives it.
    [:supersedes       {:optional true} Supersedes]]
   [:fn {:error/message "health observation ids must be unique within a baseline"}
    distinct-health-ids?]])

(def BaselineAny
  "The READ contract for :baseline — every era.

   Dispatch reads the record rather than trusting a version marker: :strata marks the newest,
   a decomposition means it is not the oldest shape, a :kind on any property means
   it predates readings, and an absent :intent means it predates the citation.

   The :intent clause is LAST of the survey-shape tests because it is the only one that asks
   after a field the newer shape adds rather than one an older shape still
   carries: a legacy baseline has no :intent either, and testing for it first
   would read every one of them as merely pre-intent and then fail on the
   decomposition it has never had."
  [:multi {:dispatch (fn [b]
                       (cond
                         (contains? b :strata)                   :strata
                         ;; Before the survey shapes, and not for recency: a model baseline
                         ;; carries no :modules, so the legacy test below would claim it.
                         (contains? b :model)                    :model
                         (not (contains? b :modules))            :legacy
                         (some :kind (:load-bearing b))          :kind-era
                         (not-every? :id (:load-bearing b))      :no-ids
                         (not (contains? b :intent))             :pre-intent
                         :else                                   :current))}
   [:strata     BaselineStrata]
   [:model      BaselineModel]
   [:current    Baseline]
   [:pre-intent BaselinePreIntent]
   [:no-ids     BaselineNoIds]
   [:kind-era   BaselineKindEra]
   [:legacy     BaselineLegacy]])

(defn ^{:malli/schema [:=> [:cat :any] :string]}
  break-id
  "The baseline id a `:breaks` entry names: what precedes its first whitespace or em dash, with the
   brackets a prompt renders around an id taken off. The schema admits any string, and an author
   writes `turn-is-a-process — a turn is now…` as readily as the bare id; every reader that holds
   :breaks to an id compares this, or an entry with its reason attached names nothing."
  [entry]
  (-> (str entry) str/trim (str/replace #"[\[\]]" "") (str/split #"[\s—]+" 2) first str))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :string]]}
  broken-ids
  "The baseline ids a design declares it breaks — each `:baseline :breaks` entry read by `break-id`,
   in order. Empty for a design that declares none."
  [design]
  (mapv break-id (get-in design [:baseline :breaks])))

(def BaselineRelation
  "How this change relates to the area's CURRENT design — the layer-2 question,
   and deliberately NOT :standing, which relates it to the project's stance. The
   two are independent: a change can conform to the stance perfectly and still
   require the current design to be torn up, and it is the second question that
   decides whether a bug is a fix or a decision.

     :within   the design already accommodates this. A defect here is an
               implementation defect; a feature here needs no new boundary.
     :extends  the design holds, and this lands where it already admits change —
               or adds a point that contradicts nothing already load-bearing.
     :revisit  a load-bearing property has to change. A defect here indicts the
               design; a feature here is asking the core to move.

   :revisit REQUIRES :breaks, naming properties from the cited baseline that
   cannot survive. Without it \"the design needs revisiting\" is a feeling, and
   deriving that answer instead of feeling it is the only reason the baseline
   exists. :extends requires a note for the same reason Standing/:extends does —
   a commitment added without saying why is the silent-erosion case.

   :seq points at the :baseline entry this was judged against. The schema sees
   one record and cannot resolve it; append-entry! checks that it names a real
   baseline on the same workstream."
  [:multi {:dispatch :relation}
   [:within  [:map {:closed true}
              [:seq      int?]
              [:relation [:= :within]]
              [:note     {:optional true} string?]]]
   [:extends [:map {:closed true}
              [:seq      int?]
              [:relation [:= :extends]]
              [:at       {:optional true} string?]
              [:note     string?]]]
   [:revisit [:map {:closed true}
              [:seq      int?]
              [:relation [:= :revisit]]
              [:breaks   [:vector {:min 1} string?]]
              [:note     string?]]]])

(def ^:private design-common
  "The fields a :design record carries in every era. The three that differ across
   eras and across the phased/unphased split — :invariants, :seams, :phases — are
   spliced in per shape rather than repeated.

   :routes is here rather than spliced because routing the cited baseline's health
   observations is orthogonal to how many landings a change has: a phased design
   answers for them exactly as an unphased one does."
  [[:format     [:= :design]]
   [:summary    string?]
   [:shape      string?]
   [:standing   Standing]
   [:baseline   BaselineRelation]
   [:routes     {:optional true} [:vector Route]]
   [:rejected   {:optional true} [:vector Rejected]]
   [:layers     {:optional true} [:vector Layer]]
   [:open       {:optional true} [:vector string?]]
   [:supersedes {:optional true} Supersedes]
   [:effort     Effort]])

(def UnphasedDesign
  "A change that reaches production in ONE landing — the ordinary case, and
   unchanged by phasing. :invariants stays a vector of plain strings precisely
   because there is only one moment for them to hold at: asking such a record to
   say WHEN each invariant holds would be ceremony with one legal answer."
  (into [:map {:closed true}]
        (concat design-common
                [[:intent     IntentRelation]
                 [:invariants [:vector {:min 1} string?]]
                 [:seams      {:optional true} [:vector Seam]]])))

(def PhasedDesign
  "A change that reaches production in more than one landing, each of which the
   system has to live in. Two fields tighten, and both tighten for the same
   reason — a phase plan creates intermediate states that are correct by design,
   and a record that cannot express that is read as a broken one.

   :invariants moves to the Invariant map, so each says whether it holds at every
   phase boundary or only on completion. Without it the warden judges the middle
   of a migration against the end of it.

   :phases has :min 2 because one phase is not a plan, it is a shipment. There is
   no ceiling in the schema and none in the doctrine either: what says a plan has
   gone wrong is not its length but whether its phases share a cause — phases that
   would each be answered by moving the same boundary are one boundary in the
   wrong place, however few of them there are, and a genuinely long migration with
   a distinct habitable state per landing is not mis-scoped for having them. Same
   test /stack applies to layers and /spin-out to what leaves the branch."
  (into [:map {:closed true}]
        (concat design-common
                [[:intent     IntentRelation]
                 [:invariants [:vector {:min 1} Invariant]]
                 [:phases     [:vector {:min 2} Phase]]
                 [:seams      {:optional true} [:vector Seam]]])))

(defn- holds-cover-claims?
  "A phased design says when EVERY claim it makes holds, and names no claim it does not make."
  [{:keys [holds model]}]
  (= (set (keys holds)) (into #{} (map :id) (:claims model))))

(def MergeRelation
  "The child unit a merged design combined: its workstream, and the design on that ledger. With the
   :fork entry on the same ledger it is what the combination is recomputed from, which is how the
   append holds a merged design's model to it."
  [:map {:closed true}
   [:ws-id  string?]
   [:design [:map {:closed true} [:seq int?]]]])

(def AcceptedUnchecked
  "One claim of a design that a person accepted as left unchecked by the design review — its
   evidence is owed to the build or to the landing gate, which reading the code cannot supply.

     :id       the claim, one the design's :model makes
     :until    when the evidence is owed: :build (the implementation shows it) or :landing (a run
               before the landing does)
     :because  the person's words, or where they said it — what an amender reads as theirs

   A judge still reads the claim, and a reading that refutes it is a finding like any other. What
   the acceptance settles is the unchecked ruling: the review loop does not hand the claim to an
   amender for coming back unchecked reading after reading, and does not hold the design back from
   clearing on it. No amender writes this field or rewords a claim it lists that no finding refutes
   (`nido.review.record/person-moves`)."
  [:map {:closed true}
   [:id      string?]
   [:until   [:enum :build :landing]]
   [:because string?]])

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:set :string]]}
  accepted-unchecked-ids
  "The claim ids `design` lists under :accepted-unchecked; empty when it lists none."
  [design]
  (into #{} (map :id) (:accepted-unchecked design)))

(def HeldChange
  "An amendment's declaration that it changed a clause a person's grant holds, `<claim>#<n>`: as
   keeping the meaning they granted, or as applying their answer at entry :answer. The next round's
   judge rules each."
  [:multi {:dispatch :as}
   [:keeps-meaning  [:map {:closed true} [:clause [:re #"^.+#[1-9][0-9]*$"]] [:as [:= :keeps-meaning]]]]
   [:applies-answer [:map {:closed true} [:clause [:re #"^.+#[1-9][0-9]*$"]] [:as [:= :applies-answer]]
                     [:answer pos-int?]]]])

(def ^:private design-model-fields
  "The fields a design in the shared model carries in either phasing: the design's own decisions,
   and its :model in place of :invariants — each invariant is a claim, with an id and the elements
   it is about. :merges is present on a design a merge appended, naming the child it combined.
   :accepted-unchecked lists the claims a person accepted as unchecked (`AcceptedUnchecked`).
   :held-changes is an amendment's declarations of the grant-held clauses it changed (`HeldChange`)."
  (concat design-common
          [[:intent IntentRelation]
           [:model  Model]
           [:merges {:optional true} MergeRelation]
           [:seams  {:optional true} [:vector Seam]]
           [:accepted-unchecked {:optional true} [:vector {:min 1} AcceptedUnchecked]]
           [:held-changes {:optional true} [:vector {:min 1} HeldChange]]]))

(def UnphasedDesignModel
  "A design in the shared model that lands once. Its claims hold at the one moment there is."
  (into [:map {:closed true}] design-model-fields))

(def PhasedDesignModel
  "A design in the shared model with a phase plan. When each claim holds is its own map, keyed by
   claim id, rather than a field on the claim: a claim is the same form in a baseline, which has no
   phases, and the phase plan is this record's own decision about it."
  [:and
   (into [:map {:closed true}]
         (concat design-model-fields
                 [[:phases [:vector {:min 2} Phase]]
                  [:holds  [:map-of string? [:enum :always :on-completion]]]]))
   [:fn {:error/message "a phased design says when every claim holds, and names no claim it does not make"}
    holds-cover-claims?]])

(def DesignModel
  "A design in the shared model, phased or not. Dispatched on :phases for the reason the survey
   shapes are: the two make different claims about when the design is true.

   READ SHAPE since strata entered the model: a design written now names its strata instead of
   its cut, and is `DesignStrata`."
  [:multi {:dispatch (fn [r] (if (contains? r :phases) :phased :unphased))}
   [:phased   PhasedDesignModel]
   [:unphased UnphasedDesignModel]])

(def ^:private design-strata-fields
  "What a design naming its strata carries in either phasing: the shared-model design's fields,
   less :layers, plus :strata.

   :layers goes because it is the one field that described something a landing destroys — the cut
   is collapsed before the stack merges, so a judgement about it was a judgement nothing could
   inherit. The strata it touches are what survives, and /stack draws its cut from them."
  (concat (remove #(= :layers (first %)) design-model-fields)
          [[:strata [:vector string?]]]))

(def UnphasedDesignStrata
  "A design naming its strata that lands once."
  (into [:map {:closed true}] design-strata-fields))

(def PhasedDesignStrata
  "A design naming its strata, with a phase plan; when each claim holds is keyed by claim id, as in
   `PhasedDesignModel`."
  [:and
   (into [:map {:closed true}]
         (concat design-strata-fields
                 [[:phases [:vector {:min 2} Phase]]
                  [:holds  [:map-of string? [:enum :always :on-completion]]]]))
   [:fn {:error/message "a phased design says when every claim holds, and names no claim it does not make"}
    holds-cover-claims?]])

(def DesignStrata
  "A design that names the strata its change touches — floor first, empty where it touches none
   declared — each a stratum element its model lists, and states no cut. The record the design
   round judges by the stratified check; one without :strata is judged as it was when written."
  (into [:and [:multi {:dispatch (fn [r] (if (contains? r :phases) :phased :unphased))}
               [:phased   PhasedDesignStrata]
               [:unphased UnphasedDesignStrata]]]
        strata-checks))

(def DesignVisionLegacy
  "LEGACY READ SHAPE — a :design record from before the baseline event existed:
   no :baseline, and carrying the :assumes that the baseline replaced.

   Not registered for writing. It exists so history stays readable, which is not
   a courtesy: ws/latest-entry and work/entry->report validate on READ and
   swallow the failure, so without this every design record written before the
   cutover would quietly vanish from the panes and from the review warden — the
   design would not be contradicted, it would simply stop being there."
  [:map {:closed true}
   [:format     [:= :design]]
   [:summary    string?]
   [:shape      string?]
   [:invariants [:vector {:min 1} string?]]
   [:standing   Standing]
   [:assumes    {:optional true} [:vector Assumption]]
   [:rejected   {:optional true} [:vector Rejected]]
   [:layers     {:optional true} [:vector Layer]]
   [:seams      {:optional true} [:vector SeamLegacy]]
   [:open       {:optional true} [:vector string?]]
   [:supersedes {:optional true} Supersedes]
   [:effort     Effort]])

(def DesignVisionRead
  "The wide READ shape for a post-baseline :design record: anything that was
   writable in any era since the baseline event landed. Two widenings, each
   naming the tightening that made it necessary —

     :invariants accepts a plain string OR an Invariant map, because every record
     written before :holds existed carries strings and means :always by them.

     :seams accepts SeamLegacy OR Seam, because every record written before
     :closed-by existed carries the two-field shape.

   Both are wide here and strict in the write shapes above. A record that omits
   what it should carry must fail on write, where the author can fix it — not on
   read, months later, where the only available behaviour is to make the design
   silently disappear from the panes and the warden."
  (into [:map {:closed true}]
        (concat design-common
                [[:invariants [:vector {:min 1} [:or string? Invariant]]]
                 [:phases     {:optional true} [:vector {:min 1} Phase]]
                 [:seams      {:optional true} [:vector [:or Seam SeamLegacy]]]])))

(def DesignVisionReadCurrent
  "The wide READ shape for a design written since :intent became required — the
   pre-intent read shape plus the citation. Built from that shape rather than
   beside it, so the two cannot drift: a widening added for some later tightening
   reaches both tiers automatically."
  (into DesignVisionRead [[:intent IntentRelation]]))

(defn- envisioned-holds-its-claims?
  "A phase plan and its :holds come together, and :holds names only claims `design` rests on: a
   premise of its :argue, or a claim its own :design delta gives."
  [{:keys [phases holds argue] :as design}]
  (and (= (some? phases) (some? holds))
       (every? (into (set (mapcat :premises argue))
                     (keep (fn [[k v]] (when (some? v) k)))
                     (get-in design [:design :claims]))
               (keys holds))))

(def DesignEnvisioned
  "The design one workstream commits to, ENVISIONED on the fabric — the write contract since the
   Design stage became one stage (`nido.review.envision`), in every project.

   It records only what is the workstream's own. The design's elements and claims live in the
   project's design — its canvas, edited in the worktree, or, for a project with no canvas, the
   facts nido holds, to which `:design` is this change's delta (elements and claims by name; a
   name mapped to nil removes it). What the record adds:

   - `:scope`, the namespaces the change touches: which part of the design must cover the code, and
     whose public functions the design must account for;
   - `:serves`, for each design element, the Done-when parts (1-based, in the cited intent's order)
     it serves — every part served by at least one;
   - `:argue`, one argument per element and part it serves: the design claims that, held together,
     meet the part, and why.

   No baseline: the stage surveys the design it reads rather than a record of it. The stage's
   rounds judge the rest, and its clearance names the claims it cleared.

   `:merges` is present on a design a merge appended (`nido.review.merge`), naming the child design
   it combined.

   `:establishes` names, per element, the parts it establishes with no argument owed — the holder
   of a generic the change states (a drain's claim): linked to the part, wanted, owing nothing. A
   design argues at least one part or establishes one.

   `:phases` and `:holds` are /phase's plan, in the shapes the shared-model design gave them: two or
   more landings (`Phase`), and when each claim holds, keyed by claim name. They come together, and
   `:holds` names only claims the design rests on — a premise it argues, or a claim its own delta
   gives. The design nido or the canvas holds outside the change is not the plan's to schedule."
  [:and
  [:map {:closed true}
   [:format     [:= :design]]
   [:envisioned [:= true]]
   [:intent     IntentRelation]
   [:summary    [:string {:min 1}]]
   [:scope      [:vector {:min 1} [:string {:min 1}]]]
   [:serves     [:map-of [:string {:min 1}] [:vector {:min 1} pos-int?]]]
   [:argue      [:vector
                 [:map {:closed true}
                  [:element  [:string {:min 1}]]
                  [:part     pos-int?]
                  [:premises [:vector [:string {:min 1}]]]
                  [:because  [:string {:min 1}]]]]]
   [:establishes {:optional true} [:map-of [:string {:min 1}] [:vector {:min 1} pos-int?]]]
   [:design     {:optional true} :map]
   [:merges     {:optional true} MergeRelation]
   [:rejected   {:optional true} [:vector Rejected]]
   [:open       {:optional true} [:vector string?]]
   [:supersedes {:optional true} Supersedes]
   [:effort     {:optional true} Effort]
   [:phases     {:optional true} [:vector {:min 2} Phase]]
   [:holds      {:optional true} [:map-of [:string {:min 1}] [:enum :always :on-completion]]]]
  [:fn {:error/message "a phase plan comes with when each claim holds, and :holds names only claims the design argues or gives"}
   envisioned-holds-its-claims?]
  [:fn {:error/message "a design argues how an element meets a part, or establishes one (:establishes) — at least one"}
   (fn [d] (boolean (or (seq (:argue d)) (seq (:establishes d)))))]])

(def DesignVisionAny
  "The READ contract for :design — anything that was legitimately writable at the
   time it was written.

   Deliberately NOT how the write contract is relaxed. Dispatching the one schema
   on whether :baseline happens to be present would make the requirement
   toothless in the exact case it exists for: a session that skips the baseline
   omits the field, lands in the lenient branch, and validates. Strict on write,
   wide on read — the tightening has teeth going forward and costs no history.

   The :current branch is a read shape rather than a write shape for the same
   reason at one more remove: the write shape splits on :phases, and reading a
   record through the branch it was WRITTEN by would mean re-deriving the era it
   was written in from the fields it happens to carry.

   Each tightening added a tier, dispatched newest first on the field it
   introduced: :strata, then :model, then :intent, then :baseline. A tier is
   the read shape that preceded the next tightening, UNCHANGED — so a tightening
   adds a tier rather than rewriting one."
  [:multi {:dispatch (fn [r] (cond
                               (contains? r :envisioned) :envisioned
                               (contains? r :strata)   :strata
                               (contains? r :model)    :model
                               (contains? r :intent)   :current
                               (contains? r :baseline) :pre-intent
                               :else                   :legacy))}
   [:envisioned DesignEnvisioned]
   [:strata     DesignStrata]
   [:model      DesignModel]
   [:current    DesignVisionReadCurrent]
   [:pre-intent DesignVisionRead]
   [:legacy     DesignVisionLegacy]])

(def ImplementationPlan
  "LEGACY — superseded by DesignVision (:design). Kept registered so ledgers
   written before the cutover still read + render as typed events; nothing emits
   this kind any more."
  [:map {:closed true}
   [:format    [:= :implementation-plan]]
   [:summary   string?]
   [:direction string?]
   [:effort    Effort]
   [:steps     {:optional true} [:vector string?]]])

(def ClaimIds
  "The claims of the cited design a trail record bears on — a review finding row, a finished
   layer, a finished implementation, a QA plan step — as their ids, one or more. Absent means the
   record did not say; an empty vector says nothing and is refused. Which ids may be named is the
   ledger's to check at append (`record.workstream`): only the claims of the design the record
   cites, which a schema seeing one record cannot know."
  [:vector {:min 1} [:string {:min 1}]])

(def DesignDelta
  "Did what landed match what the design record said? Asked once, at ship time,
   while the author still holds the whole change — a week later it costs a re-read.

   :held? false REQUIRES :deviations: a design that didn't hold, with nothing
   named, records only that someone felt uneasy. The point of the field is that
   the record stops aging into fiction — the next change in this area infers its
   :assumes from code, and declares :conforms against a stance nobody re-checked."
  [:multi {:dispatch :held?}
   [true  [:map {:closed true}
           [:held? [:= true]]
           [:deviations {:optional true} [:vector string?]]
           [:note {:optional true} string?]]]
   [false [:map {:closed true}
           [:held? [:= false]]
           [:deviations [:vector {:min 1} string?]]
           [:note {:optional true} string?]]]])

(def ImplementationCompleted
  "NOTE: :design-delta is a FIELD here, deliberately, not a ledger kind of its
   own. nido.coordinator.lane.ship/classify-outcome routes a merge Run by
   latest-ledger-kind — a separate :design-delta entry would become the latest
   entry, miss the :implementation-completed case, and misroute shipping
   branches to :blocked."
  [:map {:closed true}
   [:format       [:= :implementation-completed]]
   [:summary      string?]
   [:artifacts    [:vector [:map {:closed true}
                            [:kind [:enum :commit :pr :branch]]
                            [:ref  string?]
                            [:url  {:optional true} string?]]]]
   [:design-delta {:optional true} DesignDelta]
   [:open         {:optional true} [:vector string?]]
   ;; Derived, never authored: the union of the :claims its design's layers name, stamped by
   ;; the ledger at append (`record.workstream`), which refuses one supplied.
   [:claims       {:optional true} ClaimIds]
   ;; The design this work was done under. OPTIONAL in the schema and REQUIRED at
   ;; the append boundary whenever the workstream holds a design, because the rule
   ;; is conditional on the ledger and a schema sees one record. Absent on every
   ;; record written before the citation existed, which is what keeps those
   ;; readable; `reentry/generation` is their attribution and only theirs.
   [:design {:optional true} [:map {:closed true} [:seq int?]]]])

(def Attempt
  "One thing the machinery already did about this halt, before it gave up.

   A halt says what it NEEDS. It did not say what had already been tried, and the
   difference is what makes an escalation actionable: `the design round ran four
   rounds and ended :disputed on decomposable` and `the design round refused to
   start` are the same question with completely different answers, and a human
   handed only the question cannot tell them apart. Without this they read the
   run log to find out, which is the work the halt exists to save.

   :outcome is the terminal itself rather than a paraphrase of it, so the record
   a human reads and the value the driver classified are the same thing."
  [:map {:closed true}
   [:stage   keyword?]
   [:outcome keyword?]
   [:rounds  {:optional true} pos-int?]
   [:detail  {:optional true} string?]])

(def grantable-kinds
  "The person's acts a grant may hand to a seat: :intent, one goal amendment the seat writes; :merge,
   one landing of the workstream's own PR, through `nido:workstream:pr:land`. Closing, approving a
   design and recording a landing are not here, and so stay the person's own."
  #{:intent :merge})

(def ^{:malli/schema [:set :keyword]} answer-grants
  "The acts answering a question may hand to a seat: `grantable-kinds` without :merge. Landing is
   an act of its own, never a branch of a question."
  (disj grantable-kinds :merge))

(def ^:private names-goal-pattern
  "The words a goal and its criteria go by, each a whole word."
  (re-pattern (str "(?i)(?<![a-z])(?:"
                   "(?:goal|intent|intention|objective|requirement|scope|doel|doelstelling|eis)(?:s|en)?"
                   "|(?:acceptatie)?criteri(?:a|on|um)"
                   "|done[- ]when|definition of done|klaar als"
                   ")(?![a-z])")))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  names-goal?
  "Whether `text` — a string, or a record or ask read as one — speaks of a goal: of the goal
   itself or of what says it is met, its criteria, which an :intent states as its :done-when — in
   English or Dutch, as the person may write it. Read to tell whether the person has had a say on a
   workstream's goal, so it errs towards yes."
  [text]
  (boolean (and text (re-find names-goal-pattern
                              (if (string? text) text (pr-str text))))))

(def BlockerOption
  "One answerable branch of a blocker — what the human is picking BETWEEN.

   :summary is required, and that is the whole point of the shape. A branch
   named 'Keep Old' says nothing about what agreeing to it commits you to, and a
   one-click gate that resumes an agent on a name alone is how the wrong branch
   gets taken by a click. :consequence carries what taking it costs — size,
   follow-on decisions, what it forecloses — because a choice between two
   summaries with no prices is not a choice a human can make from the gate.

   :recommended? is what the agent's own derivation supports. It is a hint, not
   a default: nothing auto-selects it, and the gate still waits.

   :grants names the person's acts choosing the option hands to the seat — an option that says
   'amend the goal to …' grants :intent, so the seat writes the amendment the person chose instead
   of handing it back as a command to run. The card says so beside the option, the answer
   records it, and the commit gate lets the seat append one entry of each kind granted
   (conductor/granted?). Only `answer-grants` may be written (`refuse-landing-answer`): no
   question offers the landing. The schema keeps :merge because questions written while an option
   could carry it still read; choosing such an option answers and lands nothing.

   No option approves a design: a design is built when its decision round proceeds, and an
   option picked over a design question is an answer the next round reads. Blockers written
   while an option could carry :approves-design still read — read schemas are open."
  [:map {:closed true}
   [:label           string?]
   [:summary         string?]
   [:consequence     {:optional true} string?]
   [:recommended?    {:optional true} boolean?]
   [:grants          {:optional true} [:vector {:min 1} (into [:enum] grantable-kinds)]]])

(def BlockerQuestion
  "One question of a blocker that asks several (Blocker :questions), in a question's own parts:
   the question in one sentence, the context that is this question's alone, the answer the writer
   supports for it, and its branches when it has any. :id is its place, q1, q2… in order, by
   which an answer names the question it answers. The blocker's :summary is the context the
   questions share and its :after what follows the answers, so neither is repeated here."
  [:map {:closed true}
   [:id             [:re #"^q[1-9][0-9]*$"]]
   [:question       string?]
   [:context        {:optional true} string?]
   [:recommendation {:optional true} string?]
   [:options        {:optional true}
    [:vector {:min 2 :max authoring-branch-cap} BlockerOption]]])

(defn- one-question-form?
  "A question body asks in exactly one form: one question in :needs or several in :questions."
  [body]
  (not= (contains? body :needs) (contains? body :questions)))

(def Blocker
  "A halt that needs a human, in four parts: :needs is the one-sentence question, :summary its
   context, :recommendation the answer the writer supports — present only when the writer genuinely
   holds a view, never filler, so it is optional — and :after what follows the answer.
   :options is that same question in answerable form — the branches the agent can already see, which
   the gate renders as A/B/… and answers with one click (nido.coordinator.work/option-input
   builds the resume text nido-side from the option the human picked).

   :options is optional because not every blocker is a choice — 'I need the
   Stripe key' has no branches. But a blocker that DOES enumerate branches must
   carry them here rather than in prose: validate-event rejects the prose form
   (enforce-blocker-options), because a choice written as an essay can only be
   answered by typing an essay back at it.

   A blocker that must ask several things asks them in :questions instead — two or more, each in
   its own parts (BlockerQuestion) — and then carries no :needs and no top-level :options: the
   two forms are exclusive, so one decision cannot be asked twice. `blocker-questions` reads
   either form."
  [:and
   [:map {:closed true}
   [:format  [:= :blocker]]
   ;; The question's CONTEXT: what the work is, where it stands, what makes this a question.
   [:summary string?]
   ;; The question itself, one sentence ending in '?'. A blocker written before the parts were
   ;; separated holds situation, reasoning and question together here — see `blocker-parts`.
   [:needs   {:optional true} string?]
   ;; The several questions, in order, when the blocker asks more than one.
   [:questions {:optional true} [:vector {:min 2} BlockerQuestion]]
   ;; The answer the writer's own reasoning supports, in words.
   [:recommendation {:optional true} string?]
   ;; What happens once the person answers: what runs, what waits. Its presence is what tells a
   ;; blocker written in parts from one written before (`blocker-parts`), so the write contract
   ;; requires it (`enforce-blocker-parts`) while the schema, which reads both eras, cannot.
   [:after   {:optional true} string?]
   ;; What was already attempted. Optional because a halt raised at hour zero has
   ;; tried nothing and should not have to claim otherwise — but a halt the
   ;; machinery reached after four rounds says so here, and a reader can tell the
   ;; two apart without opening a run log.
   [:tried   {:optional true} [:vector Attempt]]
   [:options {:optional true}
    [:vector {:min 2 :max authoring-branch-cap} BlockerOption]]
   ;; The ids of the parked findings a review run's halt asks about, under the
   ;; identity a park keeps across runs. Absent on every other halt. It is how
   ;; the next run tells a question already standing unanswered from a new one.
   [:parks   {:optional true} [:vector string?]]
   ;; The stop nido observed a session in, which this blocker asks a person about. :dialog — a
   ;; driven session stopped on a dialog, :since the instant the listing first showed it waiting.
   ;; :dead-turn — a session's process gone inside a turn, :since the instant that turn began.
   ;; Absent on every other blocker. It ties one question to one stop, so a stop is asked about
   ;; once whatever became of the question, and its ending answers it.
   [:stop    {:optional true} [:map {:closed true}
                               [:kind    [:enum :dialog :dead-turn]]
                               [:session string?]
                               [:since   string?]]]
   ;; The conductor's instruction this blocker raises because no session nido drives is owed it,
   ;; by its id in the workstream's seat-message log — the seat and generation are that row's,
   ;; read from it. Absent on every other blocker. One blocker per instruction is read by it.
   [:seat-message {:optional true} [:map {:closed true} [:id string?]]]
   ;; The design-decision :ask this blocker parks while the review run that asked it goes on
   ;; amending, by the run and the decision's entry. Absent on every other blocker. Its branches are
   ;; about that run, so picking one answers nothing about the design (`nido.review.record`).
   [:standing-ask {:optional true} [:map {:closed true}
                                    [:run-id       [:string {:min 1}]]
                                    [:decision-seq int?]]]
   ;; The one blocker a design review run appends when it stops for the person: the run, the
   ;; decision it stopped at, and per question of the blocker, in order, the ids of the run's chain
   ;; it asks — several when the reconciling read merged questions about one decision. Questions it
   ;; ordered to the amender and did not amend ride along as :ordered-questions, for the next run.
   ;; Absent on every other blocker.
   [:design-ask {:optional true} [:map {:closed true}
                                  [:run-id       [:string {:min 1}]]
                                  [:decision-seq int?]
                                  [:questions    [:vector [:vector {:min 1} [:re #"^q\d+$"]]]]
                                  [:ordered-questions {:optional true}
                                   [:vector [:map {:closed true} [:id [:re #"^q\d+$"]] [:answer int?]
                                             [:text {:optional true} [:re #"\S"]]]]]]]
   ;; The design run could not reconcile its questions against the person's answers in two reads,
   ;; and puts them as they stand: they may repeat an answered question or ask one decision twice.
   [:unreconciled {:optional true} true?]
   ;; The retry rule's ask this blocker is: its reaction's record and how many asks the record
   ;; kept before it. Absent on every other blocker. One blocker is written per key, so an ask
   ;; whose seq the record did not keep before a stop is found again rather than asked twice.
   [:retry   {:optional true} [:map {:closed true} [:key string?]]]]
   [:fn {:error/message "a blocker asks in :needs or in :questions, exactly one of them, and top-level :options only beside :needs"}
    (fn [b] (and (one-question-form? b) (not (and (:questions b) (:options b)))))]])

(def BlockerAnswer
  "The answer to one question of a multi-question blocker: the question it answers by id, and the
   branch picked — letter, label and summary copied in — or the person's words as :summary, or
   neither for a question left open."
  [:and
   [:map {:closed true}
    [:question-id [:re #"^q[1-9][0-9]*$"]]
    [:letter  {:optional true} string?]
    [:label   {:optional true} string?]
    [:summary {:optional true} string?]]
   [:fn {:error/message "a branch answer names both its letter and its label, a worded one neither"}
    (fn [{:keys [letter label]}] (= (some? letter) (some? label)))]])

(def Grant
  "A person's grant given in words outside any blocker: the workstream's chat passing on their word
   with the acts it hands the seats (conductor/tell!). Written only by that verb, never by an
   agent's generic append, which refuses the kind as a person's act. :words is what the person
   said, kept so a reader sees what was granted on what. Spent as a blocker answer's grant is."
  [:map {:closed true}
   [:format  [:= :grant]]
   [:grants  [:vector {:min 1} (into [:enum] grantable-kinds)]]
   [:words   [:string {:min 1}]]
   [:session {:optional true} string?]])

(def BlockerAnswered
  "The human's answer to a blocker that named its branches — written by nido at
   the moment the gate button is clicked (nido.coordinator.work/choose-option!), or for a person's
   words by `bb nido:workstream:blocker:answer` — never by an agent.

   It exists because the QUESTION outlives the agent that asked it. A blocker is
   a durable ledger entry; the session that wrote it is not — runs fail, budgets
   kill, sessions get torn down — and answering only by resuming a parked agent
   makes the answer available exactly when it is least needed. Recorded here, the
   decision stands whether or not anyone was still listening: it is what the next
   session picking this workstream up reads, and it is what stops the gate asking
   a question that has already been settled.

   The branch is copied in rather than referenced, for the same reason the resume
   text repeats it: a reader of the timeline should not have to open the entry
   this points at to learn what was decided. `:blocker-seq` is the position it
   answers, so the two can always be read together."
  [:and
   [:map {:closed true}
   [:format      [:= :blocker-answered]]
   [:blocker-seq int?]
   ;; A branch picked at the gate carries its letter and label. An answer a person gave in
   ;; words — in the session's chat, recorded by `bb nido:workstream:blocker:answer` — has neither, and
   ;; :summary is then the answer itself, in their words.
   [:letter      {:optional true} string?]
   [:label       {:optional true} string?]
   [:summary     {:optional true} string?]
   ;; A blocker that asked in :questions is answered one question at a time: one answer per
   ;; question, in order, in place of the letter, label and summary above — a reader renders the
   ;; whole answer from these rather than a stored copy of them.
   [:answers     {:optional true} [:vector {:min 2} BlockerAnswer]]
   ;; The picked branch's :grants, copied in: what the person handed the seat by picking it.
   [:grants      {:optional true} [:vector {:min 1} (into [:enum] grantable-kinds)]]
   ;; The session told about it, or nil when there was none to tell — the honest
   ;; record of whether this answer reached an agent or is waiting to be read.
   [:resumed     {:optional true} [:maybe string?]]
   ;; The person's act at a step a conductor escalated at, when that act — not a reply — is what
   ;; answered the blocker. nido writes it; the act's own entry is the answer's record.
   [:act         {:optional true} [:map {:closed true} [:seq int?]]]
   ;; nido's own answer, to a blocker whose question no longer stands — a seat that could not be
   ;; started and has since been occupied, or an escalation on a person's turn the person then
   ;; answered by prompting that session again. No person's act gave it, so it is handed back as
   ;; no act.
   [:by          {:optional true} [:= :nido]]
   ;; nido's withdrawal of its own stand-in question — an escalation it parked when the conductor
   ;; left a hand-back undecided — once the conductor decided a later hand-back: that hand-back and
   ;; the :conduct-decision entry deciding it. Always :by :nido.
   [:superseded  {:optional true} [:map {:closed true} [:hand-back [:string {:min 1}]] [:seq int?]]]
   ;; The prompt that answered an escalation decided on a person's turn: the session it was typed
   ;; into, its conversation and when.
   [:prompt      {:optional true} [:map {:closed true}
                                   [:session string?]
                                   [:conversation {:optional true} string?]
                                   [:at string?]]]]
   [:fn {:error/message "a branch answer names both its letter and its label, a worded one neither"}
    (fn [{:keys [letter label]}] (= (some? letter) (some? label)))]
   [:fn {:error/message "an answer carries :summary or :answers, exactly one, and :answers no letter"}
    (fn [{:keys [summary answers letter]}]
      (and (not= (some? summary) (some? answers)) (not (and answers letter))))]
   [:fn {:error/message "a withdrawal is nido's, and carries no branch, answers or grants"}
    (fn [{:keys [superseded by letter answers grants]}]
      (or (nil? superseded) (and (= :nido by) (nil? letter) (nil? answers) (nil? grants))))]])

(def TriageAnswer
  "The answer to one question of an accepted triage: the question's words when it had any, and
   the direction chosen — copied in, letter and all, so the timeline reads without the report —
   or none, for a question the person left open. :squirrel is a size a chosen direction may
   defer, and stays one here."
  [:map {:closed true}
   [:question  {:optional true} string?]
   [:direction {:optional true}
    [:map {:closed true}
     [:letter string?]
     [:label  string?]
     [:shape  string?]
     [:effort TriageEffort]]]])

(def TriageAccepted
  "The human's acceptance of a triage verdict at the gate — written by nido at the
   moment the button is clicked, never by an agent.

   It is what the ledger of a triaged ticket never held. Every other answer at a
   gate appends an entry naming what was decided; accepting a triage verdict wrote
   only to Notion and to the ticket status record, so a later session reading the
   ledger could not tell an accepted verdict from an unanswered one, or say when a
   person looked at it.

   `:answers` holds one answer per question of the report, in its order, and an
   answer with no direction is the other answer to that question: the routing was
   accepted and that question deliberately left open. Nothing separate marks the
   deferral; a report that asked no question has no :answers.

   Each branch is copied in rather than referenced, as a blocker's answer is, so a
   reader of the timeline learns what was decided without opening the entry this
   points at. It is the ONLY durable record of the choice: a direction's size
   lands on the ticket because that is a consequence a ticket is about, but which
   branch was taken is the decision itself and lives here alone."
  [:map {:closed true}
   [:format     [:= :triage-accepted]]
   ;; The report accepted, by position. What was on screen, not what is latest —
   ;; the two are the same at the moment of a click that was allowed through, and
   ;; naming it is what lets a reader pair the two entries afterwards. Absent when
   ;; the ledger held no report to cite: the ticket was accepted as reported, from
   ;; its intake text alone.
   [:triage-seq {:optional true} int?]
   ;; One answer per question of the report, in its order; absent when it asked none.
   [:answers    {:optional true} [:vector TriageAnswer]]])

(def ^:private TriageAcceptedDirection
  "The acceptance before questions: at most one chosen `:direction`, its effort concrete. Read-era
   only; `accepted-answers` reads it as one answer."
  [:map {:closed true}
   [:format     [:= :triage-accepted]]
   [:triage-seq {:optional true} int?]
   [:direction  {:optional true}
    [:map {:closed true}
     [:letter string?]
     [:label  string?]
     [:shape  string?]
     [:effort Effort]]]])

(def PrOpened
  [:map {:closed true}
   [:format  [:= :pr-opened]]
   [:url     string?]
   [:title   string?]
   [:summary {:optional true} string?]
   ;; The design this work was done under. OPTIONAL in the schema and REQUIRED at
   ;; the append boundary whenever the workstream holds a design, because the rule
   ;; is conditional on the ledger and a schema sees one record. Absent on every
   ;; record written before the citation existed, which is what keeps those
   ;; readable; `reentry/generation` is their attribution and only theirs.
   [:design {:optional true} [:map {:closed true} [:seq int?]]]])

(def Merged
  "The landing: appended by the GitHub poller at the moment it closes the
   workstream (nido.coordinator.lane.github-merge/react-to-merge!), or by
   `bb nido:land:record` for a landing that fast-forwarded main with no pull
   request.

   Nido-emitted, and every field is something the writer already holds — nothing
   here needs judgement. That is the point: the events an agent has to remember
   to write are the events that go missing (28 workstreams carried a PR ref and
   13 carried the matching :pr-opened), so the one event that ends the timeline
   is written by the code that ends the work.

   What landed is named exactly once — the pull request a merge carried, or the
   commit main was fast-forwarded to. Every reader of a landing reads its kind,
   never which of the two it names."
  [:and
   [:map {:closed true}
    [:format    [:= :merged]]
    [:pr        {:optional true} string?]    ; owner/repo#number — the poller's correlation key
    [:commit    {:optional true} string?]    ; the commit id main was fast-forwarded to
    [:url       string?]
    [:title     string?]
    [:merged-at {:optional true} [:maybe string?]]
    ;; The design this work was done under. OPTIONAL in the schema and REQUIRED at
    ;; the append boundary whenever the workstream holds a design, because the rule
    ;; is conditional on the ledger and a schema sees one record. Absent on every
    ;; record written before the citation existed, which is what keeps those
    ;; readable; `reentry/generation` is their attribution and only theirs.
    [:design {:optional true} [:map {:closed true} [:seq int?]]]]
   [:fn {:error/message "a landing names the pull request it merged or the commit it landed as — exactly one"}
    #(= 1 (count (filter % [:pr :commit])))]])

(def landing-vias
  "How a landing's PR was handed to GitHub — landing/land!'s :via for a PR procedure."
  [:enum :auto :queue :squash])

(def landing-durings
  "Which half of a landing nido runs itself an attempt ended in."
  [:enum :prepare :land])

(def Landing
  "One step of a landing, as nido observed it at a moment — written by whatever observed it,
   never by a seat's account of what it did. Between the person's grant (core state, never
   copied here) and the :merged that ends it.

     :submitted  pr:land handed the PR to GitHub, and land! answered ok — :via says how
     :refused    pr:land's land! refused the landing, in its own :words — of no :pr when the
                 workstream records none to land
     :queued     the merge poller saw the PR added to its merge queue — GitHub's event :event-id
     :ejected    the merge poller saw the PR removed from its merge queue while it stayed unmerged
     :renewed    the person pressed Try again at a refused landing: their Land stands, and the
                 refusals in a row start again after it

   A landing nido runs itself, through its landing queue or started by hand, is kept by the core as
   each attempt ends — :during its preparation or its landing, of which :unit, with the
   milliseconds each part of it took in :ms:

     :landed        main took :commit; :flaky names the tests that passed only when run again
     :refused       only work on the change can settle it, for :cause, in :words
     :interrupted   the attempt said nothing of the change, for :cause: no refusal
     :prepare-again the check no longer clears, main or a review having moved: the queue prepares it again

   A queue step carries the GitHub timeline event it was read from, by id, which is what keeps
   it written once however many polls see it. Flat at rest, like Merged: the step is a field."
  [:multi {:dispatch :step}
   [:submitted [:map {:closed true}
                [:format [:= :landing]]
                [:step   [:= :submitted]]
                [:pr     [:string {:min 1}]]
                [:via    landing-vias]]]
   [:refused   [:map {:closed true}
                [:format [:= :landing]]
                [:step   [:= :refused]]
                [:pr     {:optional true} [:string {:min 1}]]
                [:during {:optional true} landing-durings]
                [:unit   {:optional true} [:string {:min 1}]]
                [:cause  {:optional true} :keyword]
                [:ms     {:optional true} [:map-of :keyword :int]]
                [:words  [:string {:min 1}]]]]
   [:landed    [:map {:closed true}
                [:format [:= :landing]]
                [:step   [:= :landed]]
                [:during landing-durings]
                [:unit   {:optional true} [:string {:min 1}]]
                [:commit [:string {:min 1}]]
                [:flaky  [:vector [:map {:closed true} [:ns :string] [:test :string]]]]
                [:ms     [:map-of :keyword :int]]]]
   [:interrupted [:map {:closed true}
                  [:format [:= :landing]]
                  [:step   [:= :interrupted]]
                  [:during landing-durings]
                  [:unit   {:optional true} [:string {:min 1}]]
                  [:cause  :keyword]
                  [:words  [:string {:min 1}]]
                  [:ms     [:map-of :keyword :int]]]]
   [:prepare-again [:map {:closed true}
                    [:format [:= :landing]]
                    [:step   [:= :prepare-again]]
                    [:during landing-durings]
                    [:unit   {:optional true} [:string {:min 1}]]
                    [:words  :string]
                    [:ms     [:map-of :keyword :int]]]]
   [:queued    [:map {:closed true}
                [:format   [:= :landing]]
                [:step     [:= :queued]]
                [:pr       [:string {:min 1}]]
                [:event-id [:string {:min 1}]]
                [:event-at [:string {:min 1}]]]]
   [:ejected   [:map {:closed true}
                [:format   [:= :landing]]
                [:step     [:= :ejected]]
                [:pr       [:string {:min 1}]]
                [:event-id [:string {:min 1}]]
                [:event-at [:string {:min 1}]]
                [:reason   {:optional true} [:string {:min 1}]]]]
   [:renewed   [:map {:closed true}
                [:format [:= :landing]]
                [:step   [:= :renewed]]]]])

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :string]]}
  landing-refusal-words
  "The words of a :landing record `r` that refuses a landing — the one reading the conductor's
   brief and the board row both quote it in: a :refused step's :words; for an :ejected step, that
   the merge queue removed its PR, then GitHub's :reason, or that GitHub gave none. nil for any
   other record."
  [{:keys [format step words pr reason]}]
  (when (= :landing format)
    (case step
      :refused words
      :ejected (str "The merge queue removed " pr " without merging it. "
                    (if (str/blank? (str reason))
                      "GitHub gave no reason."
                      (str "GitHub's reason: " reason)))
      nil)))

(def PhaseGate
  "A phase's gate met, and the next phase of the plan opened on the strength of it.

   The only record of a plan moving forward. `nido.coordinator.record.phase` reads
   the current phase off these and nothing else — never off how many :merged the
   ledger holds, which a findings round or a landing recorded twice also add to.

   :phase is the number of the phase it opened, and is the gate's identity: an
   amendment that rewords a phase's :claim does not un-open it. :opens names that
   phase by its :claim, for a reader, and is what a gate written before :phase
   existed is joined by. :evidence is what the person looked at: nido observes no
   production, so a gate is asserted rather than checked, and the record is what
   lets a reader tell a number from a vibe. Written only by
   `record.workstream/open-phase!`, which the generic appends refuse to stand in
   for."
  [:map {:closed true}
   [:format   [:= :phase-gate]]
   [:design   [:map {:closed true} [:seq int?]]]
   [:phase    {:optional true} pos-int?]
   [:opens    [:string {:min 1}]]
   [:evidence [:string {:min 1}]]])

(def sent-back-positions
  "The positions a workstream is sent back from: those at which a landing is requested of the
   person or granted by them, or was refused."
  #{:release-candidate :published :land-granted :landing-refused})

(def SentBack
  "The person's word sent the workstream back for rework from a landing position. :words are
   theirs, as the conductor heard them; :from is the position it was sent back from.

   A restart for the position's trail (`lane.reentry/restart`): what it owes — the rework, its
   review and, on a PR-landing project, its publication — is written after it, so nothing before
   it is a stage passed. It spends the person's :merge grant (`record.workstream/unspent-grants`).
   Written only by `record.workstream/append-sent-back!`, which the generic appends refuse to
   stand in for."
  [:map {:closed true}
   [:format [:= :sent-back]]
   [:words  [:string {:min 1}]]
   [:from   (into [:enum] (sort sent-back-positions))]])

(def ShipSubmitted
  "The branch handed to the merge lane by `nido ship`. Carries no judgement — the
   session name is the whole fact — but it is load-bearing twice over: it marks
   where a shipment began on the timeline, and it RESETS the ledger fingerprint
   that nido.coordinator.lane.ship/classify-outcome reads. Without it a re-ship after a
   halt inherits the previous attempt's trailing :implementation-completed, and a
   drive-home that writes nothing at all reads as success."
  [:map {:closed true}
   [:format  [:= :ship-submitted]]
   [:session string?]])

(def ^:private ReviewFinding
  "One finding a review run handed to the workstream, trimmed to what a reader
   needs and nothing that only makes sense inside a run. Shared by the two lists
   below because they hold the same thing and differ only in what is owed on it."
  [:map {:closed true}
   ;; The warden's handle where it gave one — the identity a finding keeps
   ;; across rounds and runs — else the reviewer's id.
   [:id          {:optional true} [:maybe string?]]
   ;; The reviewer's id for its latest raising, when that differs from `:id`.
   ;; A re-raise at the same site derives this id again, so it is what lets a
   ;; later run recognise one without a warden saying `same_as`.
   [:aka         {:optional true} string?]
   [:title       string?]
   [:where       {:optional true} [:maybe string?]]
   [:disposition {:optional true} [:maybe keyword?]]
   ;; The warden's own words on why it ruled this way — written for whoever
   ;; picks the finding up, and until now readable only inside report.json.
   [:because     {:optional true} [:maybe string?]]
   ;; The handle of the earlier finding the warden said this one is — a defect
   ;; fixed once and back. It is what makes a park a question about the remedy
   ;; rather than about the design, so a row that drops it reaches the gate as
   ;; a design question the run never raised.
   [:same-as     {:optional true} [:maybe string?]]
   ;; A repair for this one is in the branch and nothing checked it. The rest
   ;; of the list needs doing; this needs reading. Present only when true.
   [:handed      {:optional true} boolean?]
   ;; Which layer owes it — the warden's owner where it assigned one, the
   ;; reviewer that raised it otherwise. The one identity a repair cannot move:
   ;; a patch hash is about content that a fix by definition changes, so a later
   ;; run joining this list back onto its own targets has nothing else to join
   ;; on. Absent on a branch with no layers and on a finding no layer owns.
   [:layer       {:optional true} [:maybe string?]]
   ;; This row is a PREVIOUS run's open finding that the run writing the entry
   ;; neither raised nor answered. Present only when true. A defect is never
   ;; carried a second time: one whose owning layer was seeded to a reviewer and
   ;; put in front of a warden, and still went unreported and unruled, is not
   ;; evidence enough to hold the branch open for ever. A PARK is carried until
   ;; a person answers on the ledger — no quiet run answers a question put to
   ;; one — and so is a row carrying `:belongs-in`, below. It says to a reader
   ;; that the last two runs were both asked.
   [:inherited   {:optional true} boolean?]
   ;; How many repairs for it have landed, across the runs that held it.
   ;; Present only when there was one: a row that has resisted two repairs is
   ;; a different question from one nobody has tried.
   [:attempts    {:optional true} pos-int?]
   ;; The file a fixer said the repair has to be made in — one its own layer may
   ;; not edit. A row carrying it is not dropped after one hop the way
   ;; `:inherited` says: the layer that reads the defect is not the one that may
   ;; repair it, so a quiet run answers nothing, and only a repair, a ruling or
   ;; a person does.
   [:belongs-in  {:optional true} [:maybe string?]]
   ;; An inherited row's date: the :review entry of the run that first left it
   ;; owed, and its layer's patch hash in that entry. Kept as it is across every
   ;; hop after, so a park carried for five runs is still dated by the first.
   [:raised      {:optional true} [:map {:closed true}
                                   [:seq int?]
                                   [:patch-hash {:optional true} string?]]]
   ;; Whether that layer's patch differs from `:raised`'s, as the run writing the
   ;; entry last read it; absent when either hash is unknown.
   [:moved       {:optional true} boolean?]
   ;; The claims of the cited design the finding contradicts or puts at risk, as its
   ;; reviewer named them, cut to the design's own before the row is written.
   [:claims      {:optional true} ClaimIds]])

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  raised-mark
  "An inherited row's date as a reader is shown it — the run that left it owed,
   and whether its layer's patch moved since — or nil for a row `:raised` does
   not date. A park's `:because` and a recurrence count both rest on the code
   that run read, so a row whose layer has moved since is a reading of code that
   may be gone."
  [{:keys [raised moved]}]
  (when-let [n (:seq raised)]
    (str "raised by the run at entry " n
         (case moved
           true  "; its layer has changed since"
           false "; its layer is unchanged since"
           nil))))

(def ReviewerAnswer
  "A row the last run left owed that a reviewer of this run answered repaired: the row's id, the
   evidence it gave, and the layer and round it answered in."
  [:map {:closed true}
   [:id       string?]
   [:evidence string?]
   [:by       {:optional true} string?]
   [:round    {:optional true} int?]])

(def ReviewReport
  "The review-loop outcome as one terminal ledger event (verdict + counts). Names
   its loop by :run-id rather than embedding the rounds. `:at` is stamped by the ledger."
  [:map {:closed true}
   [:format             [:= :review-report]]
   ;; Every terminal status the loop can reach, and the enum is CLOSED — an
   ;; append it refuses is swallowed to stderr by design, so a status missing
   ;; here does not fail, it erases. That is what happened to :unfixable, which
   ;; three namespaces produced and consumed for as long as it existed while
   ;; this list did not admit it: every run that ended on it lost its :review
   ;; entry, and the loss looked exactly like a run that never wrote one.
   ;; nido.review.loop/engine-statuses and nido.review.stages/stage-statuses are
   ;; the producing side, declared as data for this reason; the Report band may
   ;; not read them, so a test asserts this admits their union.
   [:status             [:enum :converged :unresolved :escalated :clean :no-progress
                               :max-iters :review-failed :dry-run
                               ;; A cap reached holding no finding, only layers
                               ;; read quiet once and owed their second reading.
                               :owed-second-reading
                               ;; Rounds that found nothing kept leaving the
                               ;; same thing open (nido.review.loop/stalled?).
                               :stalled
                               ;; Findings raised in four consecutive rounds
                               ;; that no repair moved, or a park that stood
                               ;; that long. The loop has nothing further to
                               ;; offer them and is handing them over.
                               :unfixable
                               :fix-noop :fix-unrouted :fix-declined
                               ;; A fixer was killed on its per-launch budget
                               ;; with the tree still where the reviewers left
                               ;; it. Distinct from :fix-declined, which is a
                               ;; fixer reading the findings and arguing back:
                               ;; nothing was decided here, and what the run
                               ;; wants is more room rather than a different
                               ;; answer. A kill that HAD written to the tree is
                               ;; not this — its work lands and the round goes on.
                               :fix-timed-out
                               ;; A fixer was launched and claude refused it
                               ;; before a turn — on a round that landed nothing,
                               ;; or twice running on one layer. Nothing was
                               ;; attempted there, so it says the MACHINERY
                               ;; failed, not that the defect resisted; the
                               ;; entry's `:launch-failed` names the layer.
                               :fix-launch-failed
                               :workspace-drifted
                               ;; The fix stage rewrote a lower layer and jj's
                               ;; rebase of the layers above it conflicted. The
                               ;; branch is holding conflict markers, so it is
                               ;; not reviewable until a human resolves them.
                               :fix-conflicted
                               ;; The stack was ALREADY holding conflict markers
                               ;; when the run asked, before a reviewer read a
                               ;; line. Distinct from :fix-conflicted, which is
                               ;; this run having caused them: the two want the
                               ;; same repair from a human and say different
                               ;; things about what put it there.
                               :stack-conflicted
                               ;; A layer's brief names a stratum the governing
                               ;; design does not declare, refused before a
                               ;; reviewer read a line. `:stratum-undeclared`
                               ;; names the layers and the strata.
                               :stratum-undeclared
                               ;; codex could not be RUN at all — a billing
                               ;; quota, a rate limit, a credential. Split from
                               ;; :review-failed, which is this run breaking:
                               ;; nothing here is evidence about the branch, and
                               ;; what it asks of a reader is to wait or to
                               ;; authenticate rather than to open the diff.
                               ;; `:unavailable` carries the sentence that said
                               ;; so.
                               :reviewer-unavailable
                               ;; A reviewer killed on its wall-clock budget, or a
                               ;; run that reached its own: nothing past that point
                               ;; was judged.
                               :timed-out
                               ;; A reviewer stopped because the run's review
                               ;; claim went unrenewed, or a run that lapsed
                               ;; between rounds: no clock was reached.
                               :claim-lapsed
                               ;; jj refused a step the loop needed on the stack
                               ;; — landing a repair, reading what a fixer wrote,
                               ;; putting the working copy back — after the
                               ;; reviewers had read it and the warden had ruled.
                               ;; Also split from :review-failed, and the other
                               ;; way: the review happened and stands, and
                               ;; `:errored` quotes jj.
                               :stack-unmovable
                               ;; Every repair the fix stage produced conflicted
                               ;; the layers above it and was rolled back, so the
                               ;; branch is intact and unchanged. Distinct from
                               ;; :fix-declined: the fixers agreed with the
                               ;; findings and the stack refused the edits.
                               :fix-rolled-back
                               :warden-indeterminate
                               ;; The account's usage limit refused the warden
                               ;; or a fixer. Nothing past it was decided, and
                               ;; asking again before `:usage-limit`'s reset
                               ;; meets the same refusal.
                               :usage-limited
                               ;; A run in which every diff was empty. Distinct
                               ;; from :clean, which is a reviewer's verdict on
                               ;; code it read.
                               :nothing-to-review
                               ;; pre-rename ledger entries stay readable
                               :arbiter-indeterminate :judge-indeterminate]]
   [:base               string?]
   [:base-rev           [:maybe string?]]
   [:rounds             int?]
   ;; How many repairs the run DISPATCHED — one per finding per round it was
   ;; handed to a fixer in. Not defects fixed, which is the one thing a name with
   ;; `fixed` in it would be read as: a handle handed out in three rounds is
   ;; three here and its defect may still be on the branch.
   [:fix-attempts       int?]
   ;; How many defects the run REMOVED: a repair was aimed at the finding and no
   ;; later reviewer raised it again. The number a reader takes the one above to
   ;; mean, and the only one with evidence behind it — a fixer's own success
   ;; report is a claim about its work, and the round after it is the check.
   ;; A run's last round can contribute nothing, so a one-round run settles
   ;; nothing by fixing however many fixers it launched.
   [:defects-settled    int?]
   ;; How many of those the loop's OWN repairs had put there, on the warden's
   ;; attribution: a fixer's edit created the defect and a later round's fixer
   ;; removed it. Without it a run whose repairs kept breaking what they touched
   ;; reads as a run that found and fixed more. Optional, and omitted at zero.
   [:defects-introduced {:optional true} int?]
   [:findings-remaining int?]
   ;; How many of the remaining a fixer already landed a repair for that no round
   ;; re-reviewed. It is the overlap between `:fix-attempts` and the count above,
   ;; and naming it is what makes them add up: `1 dispatched · 11 remaining` out
   ;; of eleven findings is one finding counted twice, and a run that aborted its
   ;; fix plan mid-way reported nine findings nobody touched as the same kind of
   ;; thing. Optional, and omitted at zero: a converged run has no such overlap.
   [:remaining-handed {:optional true} int?]
   ;; How many of the remaining are questions put to a HUMAN — parked, because
   ;; the finding contradicts a named invariant and the loop has no standing to
   ;; answer it. The other half of the split `:remaining-handed` began: one
   ;; number over a remainder reads as one kind of thing, and a run that stops
   ;; ON a park is stopping for the one item nobody else can move. Optional and
   ;; omitted at zero, like its sibling.
   [:remaining-parked {:optional true} int?]
   ;; How many findings the run DECIDED to live with — declined defects and
   ;; layer claims it let stand. Not part of `:findings-remaining`, because
   ;; nothing is owed on a decision; carried beside it because a run that
   ;; declines its way to `converged` and one that fixes its way there are the
   ;; same status and different behaviour. Optional and omitted at zero.
   [:findings-kept {:optional true} int?]
   ;; How many targets a reviewer opened this run, and how many the loop declined
   ;; to re-open because an earlier run had already converged them at this exact
   ;; patch. The pair is what the status is a status OF: `clean` over three of
   ;; eight targets and `clean` over all eight were the same entry, and the
   ;; difference is the whole of what the verdict is worth.
   ;;
   ;; Both or neither, and carried at zero — `0 skipped` is the entry asserting
   ;; the whole stack was read, which is the claim a reader cannot otherwise
   ;; make. Absent only on a run that resolved no targets at all.
   [:targets-reviewed {:optional true} int?]
   [:targets-skipped  {:optional true} int?]
   ;; How many targets were read at a patch the run held converged and raised a
   ;; defect the run had not met: the two-reading rule's misses, summed across
   ;; runs into a rate against the targets read. Omitted at zero.
   [:targets-converged-then-found {:optional true} int?]
   ;; The remaining findings themselves, not only how many. A count answers
   ;; "did this run finish clean"; it cannot answer "what is it waiting for",
   ;; which for a run that ended holding a park is the only question there is.
   ;; Optional because a run with nothing open omits it rather than carrying [].
   [:open {:optional true} [:sequential ReviewFinding]]
   ;; The rows the last run left owed that this run's reviewers answered repaired — why they are
   ;; not in :open, and who closed them.
   [:inherited-answered {:optional true} [:vector ReviewerAnswer]]
   ;; The decided-and-kept ones, in their own list for the same reason `:open`
   ;; exists: the count says a defect was kept, and only this says which one.
   ;; A decline is the entry here a later reader is most likely to want to argue
   ;; with, so it travels with the `:because` the warden gave it.
   [:kept {:optional true} [:sequential ReviewFinding]]
   ;; What the run's last warden knew was open and was handing to nobody: no
   ;; finding covers it, no fixer was launched at it, so it appears in none of
   ;; the lists above and in none of the counts. Beside it, the rows of `:open`
   ;; the last round could place on no layer of the stack — counted, and handed
   ;; to nobody all the same. It is here because it is here or nowhere — a
   ;; warden told its prose was the only channel wrote a ten-item list into a
   ;; `reason` that reached the run's report.json and stopped, and that
   ;; directory is routinely reclaimed before anyone reads the workstream.
   ;;
   ;; `:why-no-finding` is what makes an item decidable rather than a worry:
   ;; outside the change, no layer owns it, not a fixer's work. Optional,
   ;; because an item stated without one is still worth more than the silence
   ;; this replaces.
   [:standing {:optional true}
    [:sequential
     [:map {:closed true}
      [:what           string?]
      [:why-no-finding {:optional true} [:maybe string?]]]]]
   ;; The change ids jj left conflicted, on the two statuses that end holding
   ;; them and nowhere else. Where to go, named: the status alone says the stack
   ;; is broken and leaves finding it as an exercise, on a nine-layer branch
   ;; whose conflict is mid-stack and which `jj resolve --list` reports as clean.
   [:conflicted {:optional true} [:sequential string?]]
   ;; On :stratum-undeclared, each layer whose `Stratum:` named a stratum the
   ;; governing design's `:strata` does not, and those strata: the work to
   ;; amend the design for, or the brief to correct.
   [:stratum-undeclared {:optional true}
    [:sequential [:map {:closed true} [:layer string?] [:strata [:sequential string?]]]]]
   ;; The repairs a fixer wrote that the stack would not take. Nothing in the
   ;; counts above says one was ever attempted — the rebase refused it and it
   ;; was put back, so the branch is exactly what was reviewed and the findings
   ;; it was aimed at come back looking like findings nobody touched. On
   ;; :fix-rolled-back that is the whole of what the run did.
   ;;
   ;; `:commit` is what the repair was on before `jj op restore` undid it. The
   ;; commit stays in the operation log, so the id is what recovers the edit
   ;; itself, and it is here rather than the fixer's account for that reason:
   ;; `jj show` is the record, the account is a claim about it and stays in
   ;; report.json. `:conflicted` is what the rebase collided with, which is
   ;; where the layer order is wrong.
   [:rolled-back {:optional true}
    [:sequential
     [:map {:closed true}
      ;; Absent on a branch with no layers, which is what the fix plan calls
      ;; nil and most sessions are.
      [:layer      {:optional true} string?]
      [:round      {:optional true} int?]
      [:commit     {:optional true} string?]
      [:conflicted [:sequential string?]]
      ;; The findings the refused repair was for, by the same handle-or-id
      ;; `:open` names them under, so a reader can join the two lists.
      [:handed     [:sequential string?]]]]]
   ;; The layers whose last fixer launch never started — claude refused it
   ;; before a turn, so the findings it was handed were never read by anything
   ;; that could repair them. The status says the machinery failed on
   ;; `:fix-launch-failed`; on any other status a row here is a layer whose
   ;; open findings are untried rather than resisted. `:exit-code` and the
   ;; round's fix-<layer>-round-N.err.log are what say why, and only the first
   ;; outlives the run dir.
   [:launch-failed {:optional true}
    [:sequential
     [:map {:closed true}
      ;; Absent on a branch with no layers, as on `:rolled-back`.
      [:layer     {:optional true} string?]
      [:round     int?]
      [:exit-code {:optional true} int?]
      [:handed    [:sequential string?]]]]]
   ;; The two revisions on the one status that ends because they differ:
   ;; `:reviewed-at` is what the round pinned before it fanned out, `:now` is
   ;; what the fix stage found. The status says the tree moved and the pair says
   ;; WHICH move, which is the difference between an entry a reader can act on
   ;; and one that sends them to read the stage source. `:now` is maybe-string
   ;; because a workspace that cannot be asked answers nothing, and a guard is
   ;; not allowed to fail on its own inability to run. `:reviewed-at` is absent
   ;; on a round that could not pin one, which the staleness check still stops.
   ;;
   ;; `:stale?` is jj refusing the working copy outright — another operation
   ;; rewrote its commit — so no jj command, re-running the review included,
   ;; works until `jj workspace update-stale` has. `:recover` is the stage's
   ;; own sentence on what to do, present whenever a re-run alone is not the
   ;; answer: it names that command, and the patch holding a fixer's edits
   ;; that no commit does. The patch sits in the run dir, which is routinely
   ;; reclaimed, so naming it here is what tells a reader to save it first.
   [:drift {:optional true}
    [:map {:closed true}
     [:reviewed-at {:optional true} string?]
     [:now [:maybe string?]]
     [:stale? {:optional true} boolean?]
     ;; On a stale copy: the operation jj says it was last updated at, and the
     ;; operations recorded since, newest first — the rewrite that staled it is
     ;; among them, and `:args` is its command line. A drift that recurs on one
     ;; workspace is attributable from these and from nothing else the run keeps.
     [:since-op {:optional true} string?]
     [:moved-by {:optional true}
      [:sequential
       [:map {:closed true}
        [:op          string?]
        [:at          {:optional true} string?]
        [:description {:optional true} string?]
        [:args        {:optional true} string?]]]]
     [:recover {:optional true} string?]]]
   ;; The account limit that refused an agent, on the one status that ends that
   ;; way. `:agent` is which launch met it; `:resets-at` (an ISO instant, from
   ;; claude's own `resetsAt`) is when a re-run can next be answered, and absent
   ;; when claude named none. `:message` is claude's sentence verbatim.
   [:usage-limit {:optional true}
    [:map {:closed true}
     [:agent     string?]
     [:type      {:optional true} string?]
     [:resets-at {:optional true} string?]
     [:message   {:optional true} string?]]]
   ;; What the loop did to the BRANCH, as against what it found in it. A recut
   ;; the reshape stage carried out rewrote the layers the reader is about to
   ;; look at, and it reached report.json and stopped — so the entry said `0
   ;; fixed` about a run that had squashed two layers together. Refused recuts
   ;; are not here: those become parks and travel in `:open`.
   [:reshaped {:optional true}
    [:sequential
     [:map {:closed true}
      [:round int?]
      ;; Which move, in the reshape stage's own vocabulary — fold, move,
      ;; reorder. Not an enum: it is produced two bands up in a `case` this band
      ;; may not read, and a word a closed enum refused would lose the whole
      ;; entry over a label.
      [:outcome string?]
      [:title string?]
      ;; The layers the move was between, named as the stack names them. A fold
      ;; leaves only one of them standing, so this is the only record of what
      ;; the other one was.
      [:lower {:optional true} string?]
      [:upper {:optional true} string?]
      ;; The one file a `move` carried down, absent on the other two remedies.
      [:file {:optional true} string?]]]]
   ;; Why no reviewer ran, on the one status that ends that way. `:message` is
   ;; the line the reviewer printed, kept verbatim because it is the only place
   ;; the remedy and the reset hour exist — a quota exhaustion recorded as
   ;; `codex review failed` left both in a 500 KB log nothing pointed at.
   ;; `:signal` is nido's own reading of that line, beside it rather than
   ;; inferred from it: whether to wait or to authenticate is what a reader
   ;; came for, and the prose it would be inferred from is a vendor's to reword.
   [:unavailable {:optional true}
    [:map {:closed true}
     ;; Not an enum, and unlike :status that is the safe choice rather than a
     ;; concession: the producing side is a signature table in a provider adapter
     ;; that this band may not read, and a value a closed enum refused would
     ;; lose the WHOLE entry — status, counts, findings — over one descriptive
     ;; field.
     [:signal   keyword?]
     [:message  string?]
     ;; When the reviewer said to come back, in the words it said it — codex
     ;; prints a human date ("Sep 7th, 2026 9:42 AM"), and parsing it to an
     ;; instant would be nido inventing a precision the source does not carry.
     ;; Absent when nothing said; a credential failure has no reset time.
     [:retry-at {:optional true} string?]]]
   ;; The readings a stand-in made because the configured reviewer could not be run, per stand-in —
   ;; beside :unavailable rather than inside it, since that says NO reviewer could run and this is
   ;; a run that completed on a reviewer nobody chose. Absent when every reading was the
   ;; configured reviewer's.
   [:stood-in {:optional true}
    [:vector [:map {:closed true}
              [:reviewer   keyword?]
              [:instead-of keyword?]
              [:readings   pos-int?]]]]
   ;; The phase whose throw ended the run, and what it said — on every status a
   ;; throw ends a run on, and nowhere else. The message is the whole diagnosis
   ;; — what refused, in its own words, and the remedy nido appended — and
   ;; without it here its only copy is report.json, in a run dir that is
   ;; routinely reclaimed. `:phase` says whether the run was reading the branch
   ;; or rewriting it when it stopped.
   [:errored {:optional true}
    [:map {:closed true}
     [:round   int?]
     [:phase   string?]
     [:message string?]]]
   ;; Each layer the run ended over, bottom first, as {:label :patch-hash} — the
   ;; composition pass excluded, a layer nothing could hash without its hash.
   ;; What the next run on the workstream reads its own stack against
   ;; (`nido.review.stages/stack-since-last-review`): a stack recut or a layer
   ;; put back between runs was otherwise visible only by joining two run dirs'
   ;; reports with review-cache.edn by hand, and the earlier dir is routinely gone.
   [:layers {:optional true} [:vector [:map {:closed true}
                                       [:label      string?]
                                       [:patch-hash {:optional true} string?]]]]
   ;; The loop this is the outcome of, by run id: its stream in the core holds the
   ;; rounds, which are too big to embed. An entry written before entries named
   ;; their loop carries its run directory's :report-path instead — read for the
   ;; run id in its name, never opened.
   [:run-id             {:optional true} string?]
   [:report-path        {:optional true} [:maybe string?]]
   ;; Dormant extension point: no caller populates :summary yet (review-event omits it).
   ;; Kept for a future emitter wanting a one-line human note on the timeline card.
   [:summary            {:optional true} string?]
   ;; The design this work was done under. OPTIONAL in the schema and REQUIRED at
   ;; the append boundary whenever the workstream holds a design, because the rule
   ;; is conditional on the ledger and a schema sees one record. Absent on every
   ;; record written before the citation existed, which is what keeps those
   ;; readable; `reentry/generation` is their attribution and only theirs.
   [:design {:optional true} [:map {:closed true} [:seq int?]]]
   ;; The drain recipe version a slice's review from before claims was judged against — its
   ;; :recipe entry's seq on the drain: read, never written.
   [:recipe {:optional true} [:map {:closed true} [:seq int?]]]
   ;; `:none` on a run judged against no design — a plain workstream's, which owes
   ;; none (`tasks.nido-review/no-yardstick`). Said rather than left to the absence
   ;; of `:design`, which every record written before the citation also shows:
   ;; without it a design-less run and an unattributed old one read the same.
   [:yardstick {:optional true} [:= :none]]])

(def ReviewReportPreSettled
  "The shape :review was written in while the dispatch count was called
   `:findings-fixed` and nothing counted the defects that came off the branch.
   Every run up to that rename is in it.

   Derived from the current schema rather than copied, because the other 40
   entries are identical and a second copy of them rots: a status added to the
   enum, or a field added to a finding, would silently stop applying to every
   entry written before today. The two count keys ARE the era, and they are the
   only thing stated here."
  (-> (into [] (remove #(and (vector? %)
                             (#{:fix-attempts :defects-settled} (first %))))
            ReviewReport)
      (conj [:findings-fixed int?])))

(def ReviewSettled
  "What a review run that never finished left the workstream, written by whoever
   settled it — `nido.review.reconcile` — out of its run dir.

   A :review's shape and not a :review, and the difference is the point. A
   :review is a run's own verdict, and its presence on the ledger is what places
   a driven workstream past the review: `nido.coordinator.lane.pipeline` reads
   the kind, never the payload. A run killed mid-fix reached no verdict, so it
   may not advance anything — but it may be holding rulings nobody acted on,
   repairs already in the branch and parks a person owes an answer, and those
   are what the next run inherits. `nido.review.stages/prior-open` reads the
   newer of the two kinds.

   `:status` is the two ends no run reaches: `:orphaned`, a run nobody can
   account for, and `:interrupted`, one a person stopped. `:fix-attempts` is nil
   when the fix phase the run stopped in kept no account of itself — a report
   written before the stage said what it dispatched — because zero there would
   be a count nobody made. Every other count is derived from the rounds the
   report folded, the same derivation a finished run's entry makes.

   `:stopped` is where it stopped: the round, the phase, the process that died
   (`nido.review.provenance/host`) when nobody stopped it, the fixer that was
   running with the operation that undoes it, and the repairs that round had
   already landed that no reviewer read."
  (-> (into [] (remove #(and (vector? %) (#{:status :fix-attempts} (first %))))
            ReviewReport)
      (conj [:status [:enum :orphaned :interrupted]]
            [:fix-attempts [:maybe int?]]
            [:stopped {:optional true}
             [:map {:closed true}
              [:round int?]
              [:phase {:optional true} string?]
              [:at {:optional true} string?]
              [:host {:optional true}
               [:map {:closed true}
                [:pid int?]
                [:parent-pid {:optional true} int?]
                [:parent-command {:optional true} string?]
                [:core {:optional true} [:map-of keyword? string?]]
                [:session {:optional true}
                 [:map {:closed true}
                  [:project {:optional true} [:maybe string?]]
                  [:session string?]]]]]
              [:fixing {:optional true}
               [:map {:closed true}
                [:layer {:optional true} [:maybe string?]]
                [:handed [:sequential string?]]
                [:op {:optional true} [:maybe string?]]]]
              [:landed {:optional true}
               [:sequential
                [:map {:closed true}
                 [:layer {:optional true} [:maybe string?]]
                 [:commit {:optional true} [:maybe string?]]
                 [:handed [:sequential string?]]]]]]])))

(def FabricReview
  "An implementation review on the fabric (`nido.review.implementation`): what the change put at
   stake in the design, judged into the fabric, and who owes what after it. The judgements
   themselves live in the fabric ledger, traced at what they read; this is the review's outcome,
   which places the workstream. `:at` is stamped by the ledger.

   `:status`: `:clean` (nothing at stake was due), `:converged` (every at-stake claim is live now),
   `:agent` (the workstream's agent owes `:agent`), `:person` (only the person's answers are owed),
   `:stalled`, `:undecidable`."
  [:map {:closed true}
   [:format    [:= :fabric-review]]
   [:status    [:enum :clean :converged :agent :person :stalled :timed-out :undecidable]]
   [:base      string?]
   [:rounds    int?]
   [:run-id    {:optional true} string?]
   [:at-stake  [:vector string?]]
   [:live      [:vector string?]]
   [:unaccounted [:vector string?]]
   [:agent     [:vector [:map
                         [:id string?]
                         [:why [:enum :disputed :compound :unanswered :waiting :unaccounted :unresolved :gap :stale
                                     :refuted-argument :argument]]
                         [:because {:optional true} [:maybe string?]]
                         [:statement {:optional true} string?]
                         [:owner {:optional true} string?]
                         [:reads {:optional true} [:vector string?]]
                         [:where {:optional true} string?]]]]
   [:fixer     [:vector string?]]
   [:person    [:vector string?]]
   [:judged    int?]
   [:dropped   int?]
   ;; claims at stake that fail at the change's base too — main's, owed by nobody here — and where
   ;; the run lists them with what was found
   [:pre-existing {:optional true} int?]
   ;; standing checks a review from before claims ran beside the agenda — a drain slice's recipe
   ;; items — and whether each held: read, never written
   [:checks {:optional true} [:vector [:map {:closed true} [:id string?] [:holds? boolean?] [:reason string?]]]]
   [:pre-existing-at {:optional true} string?]
   [:error     {:optional true} string?]
   [:fukan     {:optional true} any?]
   [:design    {:optional true} [:map {:closed true} [:seq int?]]]
   ;; a drain slice's batch the review held it to as :must-hold: its plan, and the instances it held
   ;; then — what `ws/slice-review-passed?` reads
   [:batch     {:optional true} [:map {:closed true} [:plan pos-int?] [:instances [:vector string?]]]]
   ;; the recipe version a slice's review from before claims was judged against: read, never written
   [:recipe    {:optional true} [:map {:closed true} [:seq int?]]]])

(def ReviewReportAny
  "The READ contract for :review — an implementation review on the fabric, or a run of the review
   loop before it, dispatched on the count key that was renamed, which is what that era changed."
  [:multi {:dispatch (fn [r] (cond (= :fabric-review (:format r)) :fabric
                                   (contains? r :fix-attempts)     :current
                                   :else                           :pre-settled))}
   [:fabric      FabricReview]
   [:current     ReviewReport]
   [:pre-settled ReviewReportPreSettled]])

(def ClassifiedFinding
  "What KIND of thing a finding turned out to be. :baseline is the premise case —
   the finding shows a property the baseline claimed is simply not true of the code.
   It matters that it is not :design: the remedy is to re-survey, and a sound
   design resting on a wrong premise is a different failure from a wrong design."
  [:map {:closed true}
   [:finding string?]
   [:as      [:enum :implementation :design :stance :baseline]]])

(def BrokenInvariant
  [:map {:closed true}
   [:invariant string?]
   [:finding   string?]])

(def UnraisedDefect
  "A located defect the design judge found in the code that no round of the run
   raised. The one part of a verdict that counts as a defect the branch keeps —
   advice, landing chores and questions for a person go in `:needs`, which
   counts as nothing. `:written-by` is the layer whose commits last wrote the
   line, where a blame could say (`nido.review.stages/written-by`)."
  [:map {:closed true}
   [:where string?]
   [:what  string?]
   [:written-by {:optional true} string?]])

(def UnverifiedInvariant
  "An invariant the design judge could not confirm from what it could read, and
   the evidence that would confirm it — a run it could not make, a platform it
   could not reach. Somebody owes that evidence before the branch ships, so it is
   open work, never held and never kept."
  [:map {:closed true}
   [:invariant string?]
   [:missing   string?]])

(def OffRecordId
  "An id the design judge named that the record it was named against does not
   state — `:listed-as` is the list it was in, `:claims` for the per-id answer
   that names an id no record states. Dropped from that list and kept here, so a
   judge owing a verification of an id no record carries is visible as drift
   rather than banked as a confirmation or counted as debt.

   `:reason :declared-broken` marks a baseline property the judge listed as held
   that the design names under :baseline :breaks: the record states it, and the
   design says the change makes it false."
  [:map {:closed true}
   [:id        string?]
   [:listed-as [:enum :invariants-held :invariants-unverified :load-bearing-held :claims]]
   [:reason    {:optional true} [:enum :declared-broken]]])

(def StandingAnswer
  "One of the terminal warden's standing items the judge answered from the code.
   `:item` is the warden's text, verbatim, for a person to read; `:standing` is
   the item itself, which is what retires it — see
   `nido.review.verdict/answers-standing?`. Absent on an item that was only ever
   a sentence, and on answers recorded before it was carried. Items the judge
   did not answer are still open and are not listed."
  [:map {:closed true}
   [:item   string?]
   [:standing {:optional true}
    [:map {:closed true}
     [:what           string?]
     [:why-no-finding {:optional true} [:maybe string?]]]]
   [:answer string?]])

(def SetAsideRuling
  "A reviewer's set-aside of the run, ruled by the design judge: `:confirmed`
   (it is also a row in `:unraised` or in `:needs`) or `:dismissed`, with the
   file:line that shows it. `:observation` is the reviewer's own words, so the
   next run's reviewers can be shown a dismissal and know what it was about."
  [:map {:closed true}
   [:observation string?]
   [:layer {:optional true} [:maybe string?]]
   [:round {:optional true} [:maybe int?]]
   [:ruling [:enum :confirmed :dismissed]]
   [:evidence string?]])

(def AdviceItem
  "One piece of a verdict's advice to a person. `:since-seq` is the verdict
   entry it was first given in; absent, it is the entry that holds it."
  [:map {:closed true}
   [:text string?]
   [:since-seq {:optional true} int?]])

(def InheritedAnswer
  "A row the last run left owed that the judge found settled in the code, by the
   row's id, with the evidence. The verdict is the only reader a row placed on no
   layer reaches, so this is what stops such a row holding a quiet run open."
  [:map {:closed true}
   [:id       string?]
   [:evidence string?]])

(def ContestedClose
  "A finding a warden closed that the judge, having read the code, says is not
   settled — by the finding's handle, with why. It reopens as a park."
  [:map {:closed true}
   [:id     string?]
   [:reason string?]])

(def ^:private design-verdict-fields
  "What a design verdict may carry, in the order the prompt's JSON template asks
   a judge for it. Every one of these reaches every branch of `DesignVerdict`,
   and the list is held once so that it cannot stop being true of one of them.

   Each branch naming its own fields is how three verdicts were lost. The sets
   drifted — :sound admitted no break, :invalidated no held invariant — and a
   closed map turns one unasked-for key into a refusal of the WHOLE entry, so a
   judge answering exactly what the template asked for had four minutes of
   reading code thrown away at the ledger and left only in its run dir."
  [[:round int?]
   [:design-seq {:optional true} [:maybe int?]]
   ;; The entry an agent actually reached this judgment at, present exactly when
   ;; no agent ran for it: the pass is skipped when the run gave a standing
   ;; verdict nothing to revisit. It is what stops a held position reading as
   ;; repeated independent confirmation — six unmarked identical verdicts claim
   ;; six readings of the code, and only the first of them is one.
   [:carried-from {:optional true} int?]
   ;; The run whose judge reached this verdict, which a carry keeps as it keeps
   ;; :carried-from. The next judge is shown it beside the entry, because :round
   ;; numbers that run's rounds and reads as this run's without it. A verdict
   ;; recorded before it was kept names none.
   [:run-id {:optional true} string?]
   ;; The patch hashes of the tree the judge read — `stages/content-hashes` of
   ;; the final round, sorted. Absent when that is not known, and then the
   ;; verdict is never carried: a verdict carries only over the tree it read.
   [:patch-hashes {:optional true} [:vector string?]]
   [:reason string?]
   [:invariants-held {:optional true} [:vector string?]]
   [:invariants-broken {:optional true} [:vector BrokenInvariant]]
   ;; Held by the design, contradicted by a finding still open: the design
   ;; stands and the code falls short of it. Never listed as held.
   [:invariants-unmet {:optional true} [:vector BrokenInvariant]]
   [:invariants-unverified {:optional true} [:vector UnverifiedInvariant]]
   ;; Unverified, and holding :on-completion while a later phase of the plan
   ;; remains: not owed yet, so never counted beside :invariants-unverified.
   [:invariants-pending {:optional true} [:vector UnverifiedInvariant]]
   [:load-bearing-held {:optional true} [:vector string?]]
   [:load-bearing-broken {:optional true} [:vector BrokenInvariant]]
   [:findings-classified {:optional true} [:vector ClassifiedFinding]]
   [:unraised {:optional true} [:vector UnraisedDefect]]
   [:standing-answered {:optional true} [:vector StandingAnswer]]
   [:inherited-answered {:optional true} [:vector InheritedAnswer]]
   [:contested-closes {:optional true} [:vector ContestedClose]]
   [:set-aside-ruled {:optional true} [:vector SetAsideRuling]]
   [:off-record {:optional true} [:vector OffRecordId]]
   ;; Where a boundary is under structural pressure, found with or without a
   ;; finding — its own field, so it is not advice beside a landing chore.
   [:pressure {:optional true} string?]
   [:needs {:optional true} string?]
   ;; :needs as items, each with the entry it was first given in. :needs is
   ;; their rendering, the newest first, and what every reader of advice reads.
   [:advice {:optional true} [:vector AdviceItem]]])

(defn- design-verdict-branch
  "One verdict's branch of `DesignVerdict`: every field, with `required` naming
   the ones this verdict cannot be written without and the schema each takes
   there. What a verdict REQUIRES is the only thing that tells it from another."
  [verdict required]
  (into [:map {:closed true}
         [:format  [:= :design-verdict]]
         [:verdict [:= verdict]]]
        (map (fn [[k :as field]] (if-let [s (get required k)] [k s] field)))
        design-verdict-fields))

(def DesignVerdict
  "Whether a review round's findings were the ironing-out of implementation
   details of a sound design, or evidence the design itself is wrong. Emitted
   after the rounds terminate, judged against the workstream's :design record.

   :sound is the expected case and names the invariants this round CONFIRMED —
   trust accumulating, rather than a clean run evaporating. :strained exists so
   the gap between fine and wrong isn't rounded to fine every time, which is how
   a design decays with nobody deciding to let it. :invalidated and
   :standing-challenged are decisions, not fixes, so both REQUIRE :needs — the
   question put to the human.

   The verdict WORD is the judge's conclusion about whether the design can hold.
   The lists beside it are what it found standing and not standing AS WRITTEN,
   which is a different question — a judge reaches :sound over a named break by
   classifying the break as implementation, and :invalidated over invariants
   that mostly held. So every list reaches every branch: one that refused a list
   would refuse the verdict, not the list.

   Nothing rewrites the word to agree with the lists either. Raising a :sound
   verdict that names an undeclared load-bearing break to :strained would put a
   reading in the record that no judge made — :strained claims a boundary is
   under visible pressure, where both such verdicts say in :reason why the
   design is unaffected and give the repair in :needs.

   :needs is optional on :sound and :strained rather than absent. The prompt asks
   for it unconditionally, and a :strained verdict's needs is the most actionable
   paragraph the pass produces: it is what says where the pressure is and what to
   do about it. It is prose for a person and never a count; what the judge found
   wrong IN THE CODE is `:unraised`, one row per located defect, because one
   free-text slot was counted as a kept defect whether it held a defect, a
   landing chore, a record edit or a restatement of a finding still open."
  [:multi {:dispatch :verdict}
   [:sound               (design-verdict-branch :sound nil)]
   [:strained            (design-verdict-branch :strained nil)]
   [:invalidated         (design-verdict-branch
                          :invalidated
                          {:invariants-broken [:vector {:min 1} BrokenInvariant]
                           :needs             string?})]
   [:standing-challenged (design-verdict-branch
                          :standing-challenged
                          {:needs string?})]])

(def RecordFinding
  "One finding from a judgment over a RECORD rather than over a diff.

   :cites is required and non-empty, and it carries the whole anti-theatre rule.
   A pre-implementation round has no diff to be wrong about, so an agent asked
   'is this any good?' produces fluent, unfalsifiable findings forever. A finding
   has to name the thing it falsifies — a load-bearing property, a health
   observation, an invariant, a stance principle, an :open item, or a rejected
   alternative whose reason no longer holds. A finding citing nothing is not a
   finding, and the schema is where that stops being a hope.

   :check, on a design decision's finding, is the derived check it shows broken.
   It is what ties the claim a finding names to that check, so a check broken
   against one claim is not re-identified by a finding about another.

   :filed-under is the check a design decision's judge filed a finding under while ruling that
   same check held. Such a finding carries no :check: it ties to no broken check, and is repaired
   like any check-less defect.

   :for-person, on an :ask's finding, marks one whose only repair is the question in :asks.
   Absent, the finding is a derivable defect, which the round repairs before the person is asked.
   :weight, on every :for-person finding, says what its answer could do: :invalidating when it
   could discard or re-scope the design beyond the claim it is filed on — the goal it serves, its
   relation to the baseline, a decomposition it rests on, its standing — and :detail otherwise.
   :weight-missing marks one the judge left unweighed, read :invalidating.
   :question, on a :for-person finding, is the id of the question in :questions that puts it to the
   person: the question its :weight is the weight of, carried by that id from one reading to the
   next and gone once the question is settled.
   :judge-marked false is the judge's own for_person false on an :ask's finding that the question
   would otherwise have taken by a cite quoting the intent. The judge's mark stands and the finding
   stays derivable; this keeps the disagreement readable.

   :claim-paired marks a :claim-id the judge did not give: nido paired the finding with the one
   claim its prose names. Read it as nido's attribution, not the judge's.

   :routed-claim, on a routing-coherent finding, is the claim-id its judge gave beside the route it
   cites: the claim the repair runs through, which the finding does not refute.

   :needs, on a baseline refutation, is the repair its judge asked for — what the claim would have
   to say to be true. It is what tells a narrowing the amender was asked for from one it chose.

   :refutes-interface, on a baseline refutation of an element, marks one quoting the element's
   :interface rather than its readings — nido's reading of the cites, not the judge's word
   (`nido.review.record/interface-marked`)."
  [:map {:closed true}
   [:claim-id   {:optional true} string?]
   [:claim-paired {:optional true} [:= true]]
   [:routed-claim {:optional true} string?]
   [:check      {:optional true} keyword?]
   [:filed-under {:optional true} keyword?]
   [:cites      [:vector {:min 1} string?]]
   [:claim      string?]
   [:evidence   {:optional true} [:vector string?]]
   [:needs      {:optional true} string?]
   [:for-person {:optional true} [:= true]]
   [:weight     {:optional true} [:enum :invalidating :detail]]
   [:weight-missing {:optional true} [:= true]]
   [:question   {:optional true} string?]
   [:judge-marked {:optional true} [:= false]]
   [:refutes-interface {:optional true} [:= true]]])

(def derivations
  "What a baseline exists to let the decision round work out. A baseline is
   SUFFICIENT when these can be derived against it — not when nothing true is
   left to say about the area, which is never.

   The set for a record written before strata; `derivations-of` picks a record's."
  [:relation-honest :goal-served :decomposable :routing-coherent])

(def strata-derivations
  "The derivations for a record that names its strata. `stratified` stands where
   `decomposable` stood: it asks where the change sits among levels that survive a
   landing, where `decomposable` asked how the change would be cut into layers that
   do not."
  [:relation-honest :goal-served :stratified :routing-coherent])

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :keyword]]}
  derivations-of
  "The derivations `record` — a baseline or a design — is judged by, read off the record: one that
   carries :strata is judged by `strata-derivations`, and one written before by `derivations`, as it
   was then."
  [record]
  (if (contains? record :strata) strata-derivations derivations))

(def BlockedFinding
  "A gap in a baseline, named by the derivation it blocks.

   :blocks is the whole of this record's bounding, and it replaced a bare
   `:underscoped`. Completeness has no fixed point: measured against an area, a
   judge finds true things to add forever, and five rounds of exactly that
   produced twenty-four findings without one repeating. Sufficiency has four,
   because there are four derivations and a gap either blocks one or is
   something the baseline merely does not mention.

   So a gap must say which derivation cannot be made and what the baseline would
   have to say for it to be. A true observation blocking none of them is not a
   finding here — at most it is a health observation, and more often it is the
   next baseline's business."
  [:map {:closed true}
   [:blocks   (into [:enum] (distinct (concat derivations strata-derivations)))]
   [:cites    [:vector {:min 1} string?]]
   [:claim    string?]
   [:needs    string?]
   [:evidence {:optional true} [:vector string?]]
   ;; The subject the gap sits in, when it sits in one. A judgement that both found against an id
   ;; and confirmed it has found, and only a kept id lets anything read it that way.
   [:claim-id {:optional true} string?]])

(def JudgedBy
  "Which reviewer answered: `:reviewer`, and — when it stood in for the configured one, which could
   not be run — `:instead-of` and `:because`, the line that made it stand in. Not an enum: the
   reviewers are the installed agents, which this band may not read, and a closed enum
   refusing a new one would lose the whole judgement over its signature.

   Kept on the judgement because a record's confirmations settle subjects for later rounds whoever
   made them, and a stand-in judging for a quota-blocked reviewer is not the instrument a reader of
   the ledger would otherwise assume — on a design run, it can be the amender's own model.

   `:executes?` is whether that reviewer could run commands of its choosing, as against only read
   the tree. A clause about what a host does is observed by one and inferred by the other, so a
   reader weighing two readings that disagree needs to know which was which. Absent on a judgement
   from before it was kept, which says neither."
  [:map {:closed true}
   [:reviewer   keyword?]
   [:executes?  {:optional true} boolean?]
   [:instead-of {:optional true} keyword?]
   [:because    {:optional true} string?]])

(def JudgedTree
  "The revision a judge read, as the round chose it. `:rev` is the commit: the worktree's fork point
   with main when `:ahead` is present — that many paths of the worktree differ from it, or
   `:unknown` — with the worktree's spec dirs laid over it when `:overlay` names them; otherwise the
   working-copy commit of the tree the round was pointed at, uncommitted edits and all. Absent when
   no revision could be read, and `:unresolved` says why the fork point could not be, when that is
   why the worktree was read in its place.

   Beside `:code-identity`, not instead of it: the identity pins the content and is present only
   when the tree held still, while this names WHICH tree, so a reader can tell a confirmation made
   at the base from one made at the tip without the judge's transcript."
  [:map {:closed true}
   [:rev        {:optional true} string?]
   [:overlay    {:optional true} [:vector string?]]
   [:ahead      {:optional true} [:or int? [:= :unknown]]]
   [:unresolved {:optional true} string?]])

(def Ruling
  "What a judge said about the subjects it was asked to check, beyond the findings — on a baseline
   review and a design decision alike, and optional on both because a judgement from before rulings
   were counted carries none.

   :confirmed is only what held AND names where it was read: `:checked-at` gives, per confirmed id,
   the file:line references the judge read to confirm it, and for a subject stating an :interface
   the search that enumerated it, after `nido.review.settled/enumeration-mark`. A confirmation
   citing nothing is the judge's word, and is counted as no ruling at all.
   :unchecked is what the judge declared it could not check here, and why — evidence that is not
   in the code (production data, a deploy history), say. A ruling, visibly not a confirmation.
   :tool-failure on one marks a tool the judge needed failing (a sandbox denial, say), kept only
   when the judge's own stream shows a call of its denied or errored — a refusal it predicted and
   never met is a plain unchecked.
   :refused-reads is every path the judge's own stream shows a file tool was refused — a read nido
   did not grant, so what the judge needed there went unread however it ruled. Kept by the round
   from the stream, never the judge's word, and named in the entry's title.
   :unruled is every check the judge left without any ruling: not confirmed with evidence, not
   found against, not declared unchecked (nor, on a decision, :owed). Derived by the round, never
   by the judge, and it is what stops the judgement holding — see `review-holds?` and `proceeds?`.
   :unchecked-over-held is those of them the judge declared unchecked for a tool failure while
   holding every clause it was listed: two rulings that cannot both stand, so neither is taken.
   :read-once is every id the judgement was asked to rule on and confirmed (or, on a decision, held
   :owed) that no reading before it by another judge, at the same content and tree, had: a first
   reading. Derived by the round, and it stops the judgement holding too — one clean reading of a record is a sample, and the round
   reads it again. Only asked ids, because the reading after it pairs them: an id it is not asked
   about is not :unruled when it goes unconfirmed, so its silence would clear it unread.
   :first-reading is the same set on every judgement, whatever its verdict: a first reading is a
   sample in a round with findings as surely as in a clean one, so it ends no refutation run
   (`nido.review.record/refuted-running`), and :read-once, which stops a holding only, cannot say so.
   :amendment-read-once marks the first judgement of a record its own run amended, whatever it
   confirmed: an amendment can change what the checks read without moving any subject, so
   settlement alone would let one clean reading of it hold. It stops the judgement holding, and
   the round reads the record again.
   :overturns names each earlier run's finding against an id this judgement confirmed or held :owed: the
   reversal, recorded where it was made. :restated? on it says the record — any subject, or its
   relation to its baseline and :breaks — has been reworded since the finding: a confirmed
   repair, not judges disagreeing. Absent on a row recorded before it was carried, which
   says neither. :answered? says the words stand but the design's intent was restated or a person
   answered since, which is not judges disagreeing either. :overrides-settled is its mirror: each id this judgement
   was shown as settled and found against anyway, naming the confirmation that had settled it —
   a settlement that was shielding a false claim, recorded where it was caught.
   :splits and :unpaired are where this judgement and the reading before it of the same record at
   the same tree disagree: :splits each id that reading held or owed and this one refuted, with the
   judge that held it when that was kept, :unpaired
   each id it ruled holds where that reading ruled owed, or the reverse. A split never pairs, so the
   id is read again; holds and owed both say the claim is sound, so from independent judges they
   pair. Both are kept because otherwise the later ruling silently replaces the earlier one.
   :paired-with names, per id this judgement confirmed, the confirmation standing on one reading —
   or, per id it confirmed or held owed, the owed ruling standing on one —
   at the same content and tree, by another judge than this one, that it completes — the entry, and the run that made it when it
   carries one, since a second reading often comes from a later run than the first and nothing
   else joins the two. :contradicts-read-once is the other answer to such a confirmation: per id
   this judgement refuted, the single confirmation it denies. Derived by the round, as :splits
   is, but naming the entry, which :splits does not. :contradicts-held-clause is the same denial a
   clause at a time: each clause this judgement ruled false that its run last ruled held in the same
   words, naming the entry that held it — a held clause beside a false one confirms nothing by id,
   so nothing else withdraws it. :by-inference on one says this judgement could not run commands,
   the one that held it could, and that holding cited what running a command showed (:observed):
   a reading of the text against an observation, which a reader weighs as such.
   :spent is each subject this judgement still holds open — refutes, or asks a person about — that
   its lineage has refuted that many readings running, counting this judgement, among those an
   amender is offered a weakening, withdrawal or restatement for (`nido.review.record/spent`) —
   reworded and refuted again, recorded where a hand amender reads
   before writing the next rewording. :spent-awaiting is those of them this judgement held only as
   a person's question, or an :ask on the ledger still holds for one: their count stopped when it was asked and is owed an answer, not a
   rewording. Derived by the round.
   :incomplete-clauses names, per subject, the clauses its prompt listed to be ruled one by one
   that the judgement left open — no ruling, held citing nothing, held with no whole-tree search
   where the clause owed one — or ruled false under a confirmation. Such a subject is :unruled and
   none of its confirmation is counted (`nido.review.record/held-to-clauses`); the clauses of a
   phase or an :open note are named here only. :clause-readings is each listed clause the judgement
   ruled — false, or held citing what a held ruling owes — with the words it ruled on and the part
   of its subject they are, which is
   what a later reading of the same clause is compared against: its key is a position, and an amendment moves what sits there.
   A held one carries :observed when it cited something no file:line names — what running a
   command showed.
   :confirmed-over-findings is each confirmation whose evidence reads a site the
   same judgement's own finding against another subject cites — recorded, not ruled, since a
   chokepoint both pass through shares a site as surely as a confirmation denying the finding
   does. All three derived by the round."
  [[:checked-at {:optional true} [:map-of string? [:vector {:min 1} string?]]]
   [:incomplete-clauses {:optional true} [:map-of string? [:vector {:min 1} string?]]]
   [:clause-readings {:optional true} [:map-of string? [:map {:closed true}
                                                        [:ruling [:enum :held :false]]
                                                        [:text string?]
                                                        [:field {:optional true} keyword?]
                                                        [:observed {:optional true} [:= true]]]]]
   [:confirmed-over-findings {:optional true} [:vector [:map {:closed true}
                                                        [:id string?] [:site string?]]]]
   [:unchecked  {:optional true} [:vector [:map {:closed true} [:id string?] [:reason string?]
                                           [:tool-failure {:optional true} [:= true]]]]]
   [:unruled    {:optional true} [:vector string?]]
   [:refused-reads {:optional true} [:vector {:min 1} string?]]
   [:unchecked-over-held {:optional true} [:vector string?]]
   [:read-once  {:optional true} [:vector string?]]
   [:first-reading {:optional true} [:vector string?]]
   [:amendment-read-once {:optional true} [:= true]]
   [:overturns  {:optional true} [:vector [:map {:closed true}
                                           [:id string?] [:seq int?] [:ws-id string?]
                                           [:restated? {:optional true} boolean?]
                                           [:answered? {:optional true} [:= true]]]]]
   [:overrides-settled {:optional true} [:vector [:map {:closed true}
                                                  [:id string?] [:seq int?] [:ws-id string?]]]]
   [:splits     {:optional true} [:vector [:map {:closed true}
                                           [:id string?] [:was [:enum :holds :owed]]
                                           [:held-by {:optional true} string?]]]]
   [:unpaired   {:optional true} [:vector [:map {:closed true}
                                           [:id string?]
                                           [:was [:enum :holds :owed]]
                                           [:now [:enum :holds :owed]]]]]
   [:paired-with {:optional true} [:vector [:map {:closed true}
                                            [:id string?] [:seq int?] [:ws-id string?]
                                            [:run-id {:optional true} string?]]]]
   [:contradicts-read-once {:optional true} [:vector [:map {:closed true}
                                                      [:id string?] [:seq int?] [:ws-id string?]]]]
   [:contradicts-held-clause {:optional true} [:vector [:map {:closed true}
                                                        [:clause string?] [:seq int?]
                                                        [:by-inference {:optional true} [:= true]]]]]
   [:spent      {:optional true} [:map-of string? pos-int?]]
   [:spent-awaiting {:optional true} [:vector string?]]
   ;; Each subject the round withheld from its judge as settled, and the judgement that settled
   ;; it — :ws-id when that sits on another ledger. Present only on a record whose judge ran in
   ;; the round, [] when settlement ran and skipped nothing; recorded, never read back
   ;; (`nido.review.settled` derives settlement from the judgements themselves).
   [:settled-skips {:optional true} [:vector [:map {:closed true}
                                              [:id string?] [:settled-by int?]
                                              [:ws-id {:optional true} string?]]]]])

(def BaselineReview
  "The verification round over a baseline: is this true, and is it ENOUGH?

   The second half used to read 'complete enough to decide against', and a judge
   asked that optimises the completeness and drops the decision. Measured against
   a real area it is right to do so — there is always another true thing to say —
   and the round never terminates. So the question is asked the way it is meant:
   can the decision this baseline exists to support be made against it?

   Three verdicts, and only the middle one is new. :falsified — a stated property
   is not true of the code; unchanged, and always a defect. :insufficient — the
   baseline is true as far as it goes and a NAMED derivation cannot be made against
   it. :sufficient — true, and enough; the expected outcome, naming what it
   CONFIRMED, for the same reason the design verdict's :sound does.

   Both failures mean re-survey, never redesign."
  (let [common [[:format       [:= :baseline-review]]
                [:baseline-seq int?]
                [:reason       string?]
                [:confirmed    {:optional true} [:vector string?]]
                ;; The tree the judge read, as `nido.review.settled/code-identity`
                ;; names it. Present only when the reading taken as the judge
                ;; launched equals the one taken as it returned: a review without
                ;; it read no single tree, and settles nothing.
                [:code-identity {:optional true} string?]
                ;; Each declared element's identity as the judge read it, by id, as
                ;; `nido.review.settled/subject-identities` names them. Present only in a project
                ;; that declares a design, and only beside a :code-identity — the tree that did not
                ;; move is what makes these the identities the judge read throughout.
                [:subject-identities {:optional true} [:map-of string? string?]]
                ;; The run whose round appended this, and — for a design run's re-survey — the
                ;; design run it was nested in. What a run's rounds did is read back by these
                ;; (`nido.review.record/run-figures`); a review appended before they existed
                ;; names neither.
                [:run-id     {:optional true} string?]
                [:within-run {:optional true} string?]
                ;; Who answered and which revision it read; a review appended before either was
                ;; kept names neither.
                [:judged-by  {:optional true} JudgedBy]
                [:tree       {:optional true} JudgedTree]
                ;; The review whose verdict this one restates, present exactly when no judge ran:
                ;; every subject was settled and nothing else in the record moved since that one
                ;; held. It names the review a judge reached, so a verdict carried five times
                ;; does not read as five readings of the code.
                [:carried-from {:optional true} int?]]
        common (into common Ruling)
        shape  (fn [verdict & extra]
                 (into [:map {:closed true}]
                       (concat common [[:verdict [:= verdict]]] extra)))]
    [:multi {:dispatch :verdict}
     [:sufficient   (shape :sufficient)]
     ;; A falsified review may carry gaps beside its refutations; an insufficient one carries
     ;; only gaps, since one refutation makes the review falsified.
     [:falsified    (shape :falsified    [:findings [:vector {:min 1} [:or BlockedFinding RecordFinding]]])]
     [:insufficient (shape :insufficient [:findings [:vector {:min 1} BlockedFinding]])]]))

(def BaselineReviewLegacy
  "READ SHAPE — a round from before the terminal question was sufficiency, whose
   verdicts were :accurate and :underscoped. Not writable."
  (let [common [[:format       [:= :baseline-review]]
                [:baseline-seq int?]
                [:reason       string?]
                [:confirmed    {:optional true} [:vector string?]]]
        shape  (fn [verdict & extra]
                 (into [:map {:closed true}]
                       (concat common [[:verdict [:= verdict]]] extra)))]
    [:multi {:dispatch :verdict}
     [:accurate    (shape :accurate)]
     [:falsified   (shape :falsified   [:findings [:vector {:min 1} RecordFinding]])]
     [:underscoped (shape :underscoped [:findings [:vector {:min 1} RecordFinding]])]]))

(def BaselineReviewAny
  "The READ contract for :baseline-review — dispatched on the verdict, which is
   what the era changed."
  [:multi {:dispatch (fn [r] (if (#{:accurate :underscoped} (:verdict r)) :legacy :current))}
   [:current BaselineReview]
   [:legacy  BaselineReviewLegacy]])

(def DerivedCheck
  "One thing the decision round worked out for itself, so a human does not have
   to. The four are the derivable no-answers — each is decidable from the records
   plus the code, and none of them is a matter of taste:

     :relation-honest  — the design declares :within, but its own shape needs a
                         load-bearing property to move
     :goal-served      — the goal is met by a strictly smaller design the record
                         already rejected, for a reason that no longer holds
     :decomposable     — the layering cannot be stated, so there is nothing to
                         approve yet (a design written before strata)
     :stratified       — a part of the change sits in the wrong level, widens a
                         level's interface without saying why, or ignores a
                         levelling that would make it markedly simpler (a design
                         naming its strata)
     :routing-coherent — the health routes make this two stories rather than one
     :data-shaped      — the design's data does not carry its reasoning: a value in
                         motion admits states the goal rules out, state at rest is
                         not flat, or no boundary parses what enters (a design's
                         alone)

   :status has three values, not two. A round that COULD NOT derive a check is
   not a round that derived it and found it wanting, and collapsing the two lets
   an absent yardstick read as a failed one — the single confusion this whole
   arc exists to prevent, applied to the check itself.

   :checks is required and non-empty. A decision round that derived nothing did
   not reduce anything, and handing a human an unreduced question is the rubber
   stamp this round exists to avoid."
  [:map {:closed true}
   [:check  [:enum :relation-honest :goal-served :decomposable :stratified :routing-coherent
             :data-shaped]]
   [:status [:enum :held :broken :underivable]]
   [:note   string?]])

(def DerivedCheckPreUnderivable
  "READ SHAPE — a check from before the third outcome existed, carrying :held?
   as a boolean. Not writable.

   The era exists because records in this shape are real: dogfooding a record
   kind on the workstream that designs it writes immutable entries under an
   unmerged contract, so \"nothing has merged, we can still change the shape\"
   was false the first time a round ran."
  [:map {:closed true}
   [:check [:enum :relation-honest :goal-served :decomposable :routing-coherent]]
   [:held? boolean?]
   [:note  string?]])

(def TrajectoryRound
  "One round of the loop that produced a decision, as the human reading that
   decision needs it.

   A looped round hands over a verdict that several agents argued their way to,
   and the verdict alone does not say whether it was argued to honestly. These
   are the three things that decide that, and none is derivable from the final
   record: what the round found, what it gave up to make the finding go away,
   and what it refused to accept.

   :weakened is the one that changes how the rest should be read. A decision
   reached by amending the record down to where nothing could refute it is not
   the same decision as one reached by correcting it, and the final record looks
   identical either way.

   :asked is what the round found that was the person's — left out of :found, which is what the
   round handed an amender. :quiet marks a round that would have ended the run on a first reading
   and was read again instead, :recommend what that reading recommended and :asks, on an ask, its
   question — the next reading may recommend otherwise, and a split between the two is otherwise
   invisible; :round is the run's own round number."
  [:map {:closed true}
   [:round    int?]
   [:quiet    {:optional true} boolean?]
   [:recommend {:optional true} string?]
   [:asks     {:optional true} string?]
   [:found    {:optional true} [:vector string?]]
   [:asked    {:optional true} [:vector string?]]
   [:amended  {:optional true} boolean?]
   [:weakened {:optional true} [:vector string?]]
   [:disputed {:optional true} [:vector string?]]])

(def StratumReading
  "What one declared stratum's judge concluded about a design, as the decision records it: a closed
   verdict and its reason, or the outcome that stood in for one when the judge did not answer.

     :fits      what the design needs from the level is built from what it provides, or the level
                grows with a stated reason
     :widens    the design asks the level for something outside its vocabulary, unargued
     :misplaced a part placed in the level belongs in another
     :not-a-level nothing resting on the stratum is written in its vocabulary, and it is not the
                one level the program is written at

   Evidence the deciding judge weighed, never a decision of its own."
  [:or
   [:map {:closed true}
    [:stratum string?]
    [:verdict [:enum :fits :widens :misplaced :not-a-level]]
    [:reason  string?]]
   [:map {:closed true}
    [:stratum string?]
    [:outcome keyword?]
    [:detail  {:optional true} string?]]])

(def DesignDecision
  "The pre-implementation decision round — the only point in the lifecycle where
   'don't build this' is still cheap, and the one round that is a DECISION rather
   than a verification.

   Which is why it never decides. Asked 'should we?', a model returns yes-with-
   suggestions forever, so the question is split by who can answer it: everything
   derivable is derived into :checks, and :asks carries the irreducible judgement
   — worth doing, now, at this cost — to a human. :asks is required, and never
   blank, only on an :ask, which stops for it: the driver parks it as a blocker,
   and the person's answer is read by the next round, which must still proceed
   before anything is built. On any other branch it is absent when nothing is left
   for a person — an answer already covers it — and otherwise recorded for nobody
   in particular: a :proceed clears the design (`DesignCleared`) without stopping,
   which the judge is told before it answers.

   :recommend is what the derivation supports. :proceed means nothing derivable
   blocks it. The other four each name a different remedy, and saying the wrong
   one is worse than saying nothing: :amend fixes the record, :recut redoes the
   decomposition, :resurvey fixes the premise and leaves the commitment alone,
   and :ask stops for a person — a defect whose only repair is a decision the
   record may not make for itself (scope, what the intent means, worth at this
   cost), which an amender handed it would settle by guessing. Its :findings may
   be empty: a doubt the build must not start without is an :ask whether or not
   it breaks a check."
  (let [common [[:format     [:= :design-decision]]
                [:design-seq int?]
                [:reason     string?]
                [:checks     [:vector {:min 1} DerivedCheck]]
                ;; Optional because a round can still be run once, by hand, and
                ;; a one-shot round has no trajectory to report — not because
                ;; a looped one may omit it.
                [:trajectory {:optional true} [:vector TrajectoryRound]]
                ;; The claim ids the judge checked and found to hold. An observation, like a
                ;; baseline review's :confirmed, and optional because a design listing
                ;; invariants with no ids has nothing to name.
                [:confirmed  {:optional true} [:vector string?]]
                ;; What the judge read its confirmations against, as a baseline review records
                ;; it: the tree, when it did not move under the judge, and beside it each declared
                ;; element's identity in a project that declares a design.
                [:code-identity      {:optional true} string?]
                [:subject-identities {:optional true} [:map-of string? string?]]
                ;; The claims the judge found SOUND as commitments the code at the tree it read does
                ;; not yet meet — what the build owes. Ruled, and never settled: the tree they were
                ;; confirmed at is one they are not true of.
                [:owed               {:optional true} [:vector string?]]
                ;; Per :owed id, the file:line references the judge read to hold it owed — what an
                ;; owed ruling that reverses an earlier finding (:overturns) rests on.
                [:owed-at            {:optional true} [:map-of string? [:vector {:min 1} string?]]]
                ;; The run whose round appended this decision, by which that run's rounds are read
                ;; back; a decision appended before it existed names none.
                [:run-id             {:optional true} string?]
                ;; What each declared stratum the design names concluded, read by a judge of its own
                ;; before the deciding one — present when the design named any.
                [:strata-read        {:optional true} [:vector StratumReading]]
                ;; relation-honest ruled one baseline id at a time: each id the baseline names, and
                ;; whether this design stops it being true. What the design's :breaks is held to.
                ;; Optional because a decision made before the ruling was asked, or against a
                ;; baseline naming no ids, carries none.
                ;; :cause is the judge's stated ground for reversing the previous decision's ruling.
                [:relation-rulings   {:optional true}
                 [:vector [:map {:closed true}
                           [:id     string?]
                           [:ruling [:enum :breaks :stands]]
                           [:reason string?]
                           [:cause  {:optional true} string?]]]]
                ;; The judge's inconsistencies, recorded where they were made and never enforced.
                ;; :relation-reversals is each ruling that reversed the previous decision's on an id
                ;; the record did not move, gave no cause, and was not taken — :relation-rulings holds
                ;; the earlier ruling in its place. :relation-contradicted is each id whose ruling
                ;; contradicted the decision's own held relation-honest, re-asked once.
                ;; :relation-misread is each id relation-honest called absent from a :breaks that
                ;; lists it, while every ruling agreed with :breaks.
                [:relation-reversals {:optional true}
                 [:vector [:map {:closed true}
                           [:id     string?]
                           [:ruling [:enum :breaks :stands]]
                           [:reason string?]]]]
                [:relation-contradicted {:optional true} [:vector string?]]
                [:relation-misread      {:optional true} [:vector string?]]
                ;; Each baseline id left with no :relation-rulings entry after the judge was asked
                ;; twice. Derived by the round, and it stops a proceed as :unruled does. Apart from
                ;; :unruled because an id can be a design element as well: confirmed or :owed as
                ;; that, and still unruled as what the baseline records — two questions, two lists.
                [:relation-unruled      {:optional true} [:vector string?]]
                ;; The cited survey's claims this design rests on (`report.model/premises`), each
                ;; checked against the code and ruled: :confirmed with where it was read, :refuted
                ;; when a finding of this decision names its id, :unchecked with why. A premise the
                ;; judge left without a ruling is :unchecked with that said. :out-of-reach marks an
                ;; :unchecked the judge itself ruled, with a reason: beyond what any reading of the
                ;; code decides, so owed by no later round. What the clearance's :premises is taken
                ;; from. Optional: a decision over a design with no premises, or made before
                ;; premises were checked, carries none.
                [:premise-rulings       {:optional true}
                 [:vector [:map {:closed true}
                           [:id     string?]
                           [:ruling [:enum :confirmed :refuted :unchecked]]
                           [:reason string?]
                           [:checked-at {:optional true} [:vector string?]]
                           [:out-of-reach {:optional true} [:= true]]]]]
                ;; The survey :seq the premises were read from.
                [:premise-baseline      {:optional true} int?]
                ;; The step the judge took on each hot area it found against. Asked for, never
                ;; enforced: no decision is refused for lacking one, and only a step carried out —
                ;; a :recut or :resurvey recorded, an :ask, or a :rejected entry under the area —
                ;; resets the area's heat (`record/heat`).
                [:step-back             {:optional true} [:vector StepBack]]
                ;; Each check the judge answered that the round's prompt never defined — a
                ;; `decomposable` on a record naming its strata, or `stratified` on one that does not.
                ;; Dropped from :checks, and named here so the drop is visible.
                [:unasked-checks        {:optional true}
                 [:vector [:enum :relation-honest :goal-served :decomposable :stratified :routing-coherent
                           :data-shaped]]]
                ;; What the judge recommended when nido read it as something else: a :recut with no
                ;; check of the decomposition broken is recorded as an :amend.
                [:judge-recommended     {:optional true} [:enum :recut :proceed :amend :ask]]
                ;; Each element fixed in the generation whose secret the judge read this design as
                ;; moving, and what moved. Present only on a :recut: within its generation no
                ;; amendment may move what a generation-defining element hides.
                [:secrets-moved         {:optional true}
                 [:vector [:map {:closed true} [:id string?] [:because string?]]]]
                ;; Each id the judge's first answer both confirmed and filed a finding against. It
                ;; was asked again, and this decision is the second answer when that one was usable.
                [:self-contradicted     {:optional true} [:vector string?]]
                ;; On an :ask, the entry whose question this one poses again: the standing unanswered
                ;; ask it shares a question's id with. The first entry of the chain, so every re-ask
                ;; of one question names the same seq and the ledger reads one open question rather
                ;; than a count of rounds.
                [:reasks                {:optional true} int?]
                ;; On an :ask, the claim ids the judge named its question to be about (asks_about).
                ;; An amender of the design leaves them as they stand: rewording one answers the
                ;; question before the person has.
                [:asks-about            {:optional true} [:vector string?]]
                ;; The :ask the reading before this one made of the same record, when this one
                ;; recommends otherwise: which entry, and its question — carried in :asks too, so
                ;; the recommendation that stops the run still shows what the person is owed. The
                ;; two readings agreeing claim by claim does not answer it.
                [:unpaired-recommend    {:optional true}
                 [:map {:closed true}
                  [:was  [:= :ask]]
                  [:seq  {:optional true} int?]
                  [:asks [:re #"\S"]]
                  ;; The reading before weighed a finding it put to the person :invalidating: the
                  ;; heavier weight of the two readings stands.
                  [:invalidating {:optional true} true?]]]
                ;; The :ask the reading before this one made of the same record, when this one asks
                ;; too in other words: which entry, and its question — carried in :asks after this
                ;; one's own, so a question only the reading before raised still reaches the person.
                ;; :agreed when both asked about the same claims under the same checks: :asks then
                ;; holds this one's wording once, and the reading before's is only here.
                [:paired-ask            {:optional true}
                 [:map {:closed true}
                  [:seq    {:optional true} int?]
                  [:asks   [:re #"\S"]]
                  [:agreed {:optional true} true?]
                  [:invalidating {:optional true} true?]]]
                ;; Each question and alternative :asks poses, by an id kept along the chain of asks
                ;; it re-poses, so the next reading is held to each one (`questions-carried`).
                ;; :repeats names the question of an earlier ask, by its entry and id, that a person
                ;; has already granted or answered and this one asks again.
                ;; A question a design judge posed (in the retired design rounds) is :text one sentence
                ;; stating the decision, :context what answering it needs, and :options its branches,
                ;; the one its derivation supports marked; :posed says a judge posed it under that
                ;; rule, which a question carried from anywhere else — an amend stage's line, a held
                ;; clause, a settlement, a decision recorded before the rule — lacks.
                [:questions             {:optional true}
                 [:vector [:map {:closed true} [:id [:re #"^q\d+$"]] [:text [:re #"\S"]]
                           [:context {:optional true} [:re #"\S"]]
                           [:options {:optional true}
                            [:vector {:min 2 :max authoring-branch-cap} BlockerOption]]
                           [:posed {:optional true} true?]
                           [:repeats {:optional true}
                            [:map {:closed true} [:seq int?] [:id [:re #"^q\d+$"]]]]]]]
                ;; Each question of the run's chain left out of what reaches the person as answered,
                ;; in one shape: :settled-by the person's entry that answers it, :source who said so
                ;; — the judge, or the reconciling read (`nido.review.record/reconcile-asks`) — and
                ;; :applied-in the design entry carrying the change that applies the answer, where
                ;; that is how it is settled. The second shape is a decision's written before every
                ;; settlement named the person's entry, kept readable.
                [:settled-questions     {:optional true}
                 [:vector [:or
                           [:map {:closed true} [:id [:re #"^q\d+$"]] [:source [:enum :judge :reconciled]]
                            [:settled-by int?] [:by {:optional true} [:re #"\S"]] [:applied-in {:optional true} int?]]
                           [:map {:closed true} [:id [:re #"^q\d+$"]] [:by [:re #"\S"]]
                            [:answer {:optional true} int?]]]]]
                ;; Each question of the chain a stop's reconciling read ordered to the amender as
                ;; applying a person's answer, :answer, that the stop did not amend: not asked, and
                ;; handed to the next run's amender as its first step.
                [:ordered-questions     {:optional true}
                 [:vector [:map {:closed true} [:id [:re #"^q\d+$"]] [:answer int?]
                           [:text {:optional true} [:re #"\S"]]]]]
                ;; The run stopped at this decision and its reconciled set kept nothing for the
                ;; person: :asks says so, and no question of it stands open.
                [:asks-settled          {:optional true} true?]
                ;; The claims the questions a stop's reconciled set kept are about, as its reading
                ;; named them: what an amender is still held to over this decision — a question it
                ;; settled or ordered holds nothing (`nido.review.record/ledger-asked`).
                [:kept-claims           {:optional true} [:vector [:re #"\S"]]]
                ;; Each kept question's claim, by the question's id, where the reading named one: a
                ;; later settlement of that question releases its claim alone.
                [:question-claims       {:optional true} [:map-of [:re #"^q\d+$"] [:re #"\S"]]]
                ;; The judge's ruling on each grant-held clause the design's amendment declared
                ;; changing (:held-changes on the design): holds, refuted — the clause goes back, the
                ;; amender's — or alters-grant, the person's question, weighed.
                [:held-change-rulings   {:optional true}
                 [:vector [:map {:closed true}
                           [:clause [:re #"^.+#[1-9][0-9]*$"]]
                           [:ruling [:enum :holds :refuted :alters-grant]]
                           [:why    string?]
                           [:weight {:optional true} [:enum :invalidating :detail]]]]]
                ;; Each open question of the standing ask the reading neither kept nor settled: kept
                ;; on :questions in the standing ask's words, and appended to :asks.
                [:carried-questions     {:optional true} [:vector [:re #"^q\d+$"]]]
                ;; Each question this decision added to the standing ask it re-poses: it is not a
                ;; repeat, and its headline says so.
                [:widens                {:optional true} [:vector [:re #"^q\d+$"]]]
                ;; As on a baseline review.
                [:judged-by          {:optional true} JudgedBy]
                [:tree               {:optional true} JudgedTree]]
        common (into common Ruling)
        ;; Never blank where present: a blank asks is the judge saying nothing is left for a person,
        ;; and stored it reads as a question nobody can answer.
        asks   [:asks {:optional true} [:re #"\S"]]
        shape  (fn [recommend & extra]
                 (into [:map {:closed true}]
                       (concat common [[:recommend [:= recommend]]] extra)))]
    [:multi {:dispatch :recommend}
     [:proceed  (shape :proceed  asks)]
     [:amend    (shape :amend    asks [:findings [:vector {:min 1} RecordFinding]])]
     [:recut    (shape :recut    asks [:findings [:vector {:min 1} RecordFinding]])]
     [:resurvey (shape :resurvey asks [:findings [:vector {:min 1} RecordFinding]])]
     [:ask      (shape :ask      [:asks [:re #"\S"]] [:findings {:optional true} [:vector RecordFinding]])]]))

(def DesignDecisionPreUnderivable
  "READ SHAPE for :design-decision — the same record with two-outcome checks.
   Not writable; it keeps every decision already recorded readable after the
   third outcome was added."
  (let [common [[:format     [:= :design-decision]]
                [:design-seq int?]
                [:reason     string?]
                [:checks     [:vector {:min 1} DerivedCheckPreUnderivable]]
                [:asks       string?]]
        shape  (fn [recommend & extra]
                 (into [:map {:closed true}]
                       (concat common [[:recommend [:= recommend]]] extra)))]
    [:multi {:dispatch :recommend}
     [:proceed  (shape :proceed)]
     [:amend    (shape :amend    [:findings [:vector {:min 1} RecordFinding]])]
     [:recut    (shape :recut    [:findings [:vector {:min 1} RecordFinding]])]
     [:resurvey (shape :resurvey [:findings [:vector {:min 1} RecordFinding]])]]))

(def DesignDecisionAny
  "The READ contract for :design-decision — current shape first, so a record
   satisfying both reads as current. Dispatches on the check shape actually
   present rather than on the record, because that is what changed."
  [:multi {:dispatch (fn [r] (if (some #(contains? % :status) (:checks r))
                               :current :pre-underivable))}
   [:current         DesignDecision]
   [:pre-underivable DesignDecisionPreUnderivable]])

(def FindingItem
  [:map {:closed true}
   [:id       string?]
   [:summary  string?]
   [:severity [:enum :blocker :tweak :nice-to-have]]
   [:area     {:optional true} string?]])

(def FindingsRound
  "One staging-review findings round, filed by a human after reviewing the
   deployed staging build. Immutable snapshot; each item's resolution is a
   later :findings-resolved entry. `:at` is stamped by the ledger at read time."
  [:map {:closed true}
   [:format      [:= :findings]]
   [:round       int?]                        ; 1-based; increments per round on this workstream
   [:staging-ref {:optional true} string?]    ; where it was reviewed (URL / build / env)
   [:note        {:optional true} string?]    ; overall reviewer note
   ;; The design whose phase landed, when the round was filed on a workstream closed between
   ;; phases: resolving the round's last item returns it to that phase's gate.
   [:between-phases {:optional true} pos-int?]
   [:items       [:vector FindingItem]]])

;; The improvement sweep's records — a review-loop analysis, a decision about one of its
;; proposals, a landing, a day's plan, a claim's reservation. The sweep that wrote and read them is
;; retired (2026-12-14), and nothing writes them now; their schemas and renderings stay so the
;; records already in ledgers and run histories still read as what they are rather than as
;; entries of an unknown kind.

(def ReviewObservation
  "One thing the analysis noticed about how the review loop behaved. `:where`
   names the machinery it is about — a stage, a prompt, the cache — so a reader
   can go to the code rather than re-derive which part misbehaved.

   `:evidence` is required and is what separates this from an opinion: it must
   point at something in the analysed run (a round, a finding id, a log line),
   not at a general belief about how review ought to work."
  [:map {:closed true}
   [:kind     [:enum :waste :miss :misfire :friction :working-well]]
   [:where    string?]                        ; e.g. "warden prompt" / "answered-cache" / "fix stage"
   [:summary  string?]
   [:evidence string?]
   [:proposal {:optional true} string?]])     ; what to change; absent = noticed, not yet answered

(def ReviewAnalysis
  "What one finished review loop says about the review loop itself.

   The loop reviews other people's code; this is the record of it being read
   back. Written nido-side by the `analyze-review-loop` skill from the run's
   report.json, never from the reviewed worktree — so the analysed branch is
   named here and nowhere reachable.

   `:verdict` is about the RUN, not about the code that was reviewed: :healthy
   means the machinery did its job whatever it found, and :degraded means it
   spent rounds, agents or human attention without earning them. `:at` is
   stamped by the ledger."
  [:map {:closed true}
   [:format           [:= :review-analysis]]
   [:verdict          [:enum :healthy :degraded :broken]]
   [:run-id           string?]
   [:status           string?]                    ; the analysed run's terminal status
   [:rounds           int?]
   [:reviewed         {:optional true} string?]   ; "<project>/<session>" — a name, never a path
   [:summary          string?]
   [:observations     [:vector ReviewObservation]]
   [:report-path      {:optional true} [:maybe string?]]
   [:artifact         {:optional true} string?]])

(def ImprovementDecision
  "A human decided what to do about ONE proposal a review-loop analysis made.

   The proposal is named by where it sits, not by an identifier: :observation is
   its index in the :observations vector of the :review-analysis entry at
   :analysis-seq, on this workstream. Entries are immutable, so that position is
   as stable as the record, and nothing has to mint or store a proposal id —
   which is what lets a decision be made about a record that was written before
   anyone thought to decide about it.

   :at-seq is the entry the surface RENDERED the proposal from, and it is what
   makes the decision honest rather than merely durable, the same way it does
   for a design approval. A decision taken against a page the ledger has since
   moved past is not a decision about what is there now, so the click carries
   the position it was read at and the append refuses when that is no longer the
   latest. It is usually equal to :analysis-seq and must not be assumed to be:
   the analysis is one entry among many on a workstream that keeps growing.

   :decided-by is stamped nido-side, never read from the request — the same
   reasoning as the text an option button resumes an agent with. A browser sends
   an id and nothing else, so a decision cannot arrive claiming an author.

   :note is where a decline says why. Optional because an approval usually needs
   no words: the proposal is the words."
  [:map {:closed true}
   [:format       [:= :improvement-decision]]
   ;; The run or workstream holding the analysis, for a decision kept apart from it (the
   ;; improvement journal); absent, the analysis is on the ledger this entry is on.
   [:holder       {:optional true} string?]
   [:analysis-seq int?]
   [:observation  int?]                      ; 0-based index into :observations
   [:verdict      [:enum :approved :declined]]
   [:at-seq       int?]
   [:decided-by   string?]
   [:note         {:optional true} string?]])

(def ImprovementLanded
  "An approved proposal is now in nido's main, and here is what carries it.

   The record an approval could not make. Approving is a judgement — it says
   this ought to be done — and nothing in nido acts on one (FU-32), so a
   proposal decided months ago and one landed this morning were the same row on
   the operations surface: `approved`, and no way to ask which. A reader with
   that surface in front of them could not answer the only question they came
   with, and the honest reading of the silence was the wrong one.

   Separate from the decision rather than a third :verdict on it, because it is
   a different kind of claim by a different author. A verdict is what a human
   decided; this is a fact about the repository, checkable by anyone holding it,
   and it can be wrong in a way a decision cannot — the rev may not exist.
   Folding it into the enum would also make it a decision that supersedes the
   approval, when what it does is DISCHARGE it.

   :rev is what a later reader has to be able to reach. A change id rather than
   a commit id where there is a choice: rebasing rewrites the commit and the
   change id survives it, and this record outlives several rebases.

   Optional only because this vocabulary arrived after the work it describes.
   Sixty-one proposals were carried out while an approval was the only thing the
   ledger could say, and their accounts are prose — `already closed: the warden
   keys on :handle` — naming a behaviour rather than a change. A closed schema
   that demanded :rev of those would force the writer to invent one, and an
   invented change id in a durable record is worse than a missing one: it reads
   as retrievable and is not. The verb that recorded a landing required it, so
   every landing it recorded names a change; only the backfill omitted it.

   :note is for what the landing did NOT cover — the proposal narrowed on the
   way in, the second half deferred. Optional because the usual case is that the
   proposal was carried out as written."
  [:map {:closed true}
   [:format       [:= :improvement-landed]]
   ;; As on :improvement-decision: the analysis's holder, when the landing is kept apart from it.
   [:holder       {:optional true} string?]
   [:analysis-seq int?]
   [:observation  int?]                      ; addressed exactly as the decision is
   [:rev          {:optional true} string?]
   [:landed-by    string?]
   [:note         {:optional true} string?]])

(def ImprovementClaim
  "One claim on a day's plan: what a reader is told a single change would close,
   and the proposals it covers.

   A `^:multi` on :disposition rather than one map with an optional :ref, because
   the three dispositions differ in what they OWE. :land and :no-op answer for
   themselves — the statement is the whole of a :no-op, and a :land claim is
   answered by the landing that discharges it. :file says the work is real and is
   not the sweep's to make, and a :file claim naming no record is not a
   disposition, it is a drop: an address out of the owed set with the work it
   named held nowhere. Making that a shape the schema refuses is cheaper than
   making it a rule a verb remembers to check.

   :addresses are proposal addresses (`<ws-id>/<seq>.<observation>`), which stay
   the unit of RECORD while the claim becomes the unit of scheduling."
  (let [common [[:statement string?]
                [:addresses [:vector {:min 1} string?]]]
        shape  (fn [disposition & extra]
                 (into [:map {:closed true} [:disposition [:= disposition]]]
                       (concat common extra)))]
    [:multi {:dispatch :disposition}
     [:land  (shape :land)]
     [:no-op (shape :no-op)]
     [:file  (shape :file [:ref string?])]]))

(def PlanFrontier
  "The state a plan was derived at, in the two halves owedness is derived FROM.

   Both are needed and an earlier design record carried only the first. What is
   owed is a join over proposals and attempts: a proposal is owed when nothing
   has landed it, and an attempt is read from a claim workstream's `:closed`,
   which is mutable. So a claim closing between one derivation and the next moves
   what is owed without moving any ledger position — a frontier of positions
   alone cannot replay it, and a plan that cannot be replayed cannot be checked."
  [:map {:closed true}
   [:proposals [:vector [:map {:closed true} [:ws-id string?] [:at-seq int?]]]]
   [:attempts  [:vector [:map {:closed true} [:ws-id string?] [:closed? boolean?]]]]])

(def ImprovementPlan
  "One day's partition of the owed proposals into claims — the record that takes
   the per-proposal approval's place.

   A judgement, and therefore stored. Everything else about a proposal is derived
   from the ledger on every read, and this deliberately is
   not: which proposals share a cause is a reading of their text that no
   derivation reproduces, and it is what the sweep acts on. It joins
   :improvement-decision as a stored judgement rather than sitting apart from one.

   :claims is ordered, and the order is the firing order — no ordinal field,
   because a vector already has one and a second copy could disagree with it.

   Addresses are unique ACROSS the plan, which the schema checks. Covering the
   owed set exactly once is the plan's central claim, and half of it is a
   property of this record alone: an address in two claims is a malformed plan
   whoever wrote it. The other half — that the claims cover everything owed —
   needs the ledger and belongs to the verb that appends this."
  [:and
   [:map {:closed true}
    [:format   [:= :improvement-plan]]
    [:date     string?]
    [:frontier PlanFrontier]
    [:claims   [:vector {:min 1} ImprovementClaim]]]
   [:fn {:error/message "an address may appear in only one claim of a plan"}
    (fn [{:keys [claims]}]
      (let [as (mapcat :addresses claims)]
        (= (count as) (count (distinct as)))))]])

(def ImprovementClaimReserved
  "A claim's veto deadline has passed: it was eligible when this was written, and
   what follows is allowed to reach main.

   The entry exists so the deadline is a moment a reader can point at. A decline
   arriving after it is late, and 'late' is otherwise a claim about an interval
   inside an agent that nobody can observe — the board can only say what a
   decline did if there is a record it can compare against.

   :addresses is what the claim covered when the reservation was taken, rather
   than a pointer to the plan's own list, because that is the set the landing
   will be recorded for and a reader answering 'what did this authorise' should
   not have to re-derive it."
  [:map {:closed true}
   [:format    [:= :improvement-claim-reserved]]
   ;; The run or workstream holding the plan, for a reservation kept apart from the claim.
   [:holder    {:optional true} string?]
   [:plan-seq  int?]
   [:claim     int?]
   [:addresses [:vector {:min 1} string?]]])

(def Retraction
  "A named earlier entry is not true, and here is what shows it.

   The one thing the ledger's vocabulary could not say. Supersession says a
   record is BETTER than its predecessor and is silent about whether the
   predecessor was wrong — so nothing distinguished a baseline polished by a
   review round from one abandoned as false, and no reader could tell a live
   premise from a dead one.

   :evidence is required and non-empty on purpose, and it is the whole guard
   against this becoming noise. A retraction cascades: everything standing on
   the retracted record stops being decidable, and work that cites it cannot
   land. A judgement with that reach must carry the counterexample that earned
   it, the same way a load-bearing property carries what would falsify it. A
   retraction nobody could check is an assertion, and an assertion should not
   be able to stop a branch.

   Deliberate only. Nothing infers one from a record being superseded,
   corrected, aged, or from the code having changed underneath it — see the
   design at ws-20260825-3f2464. A version-strict rule would fire on every
   amendment a review round makes and be switched off inside a week."
  [:map {:closed true}
   [:format   [:= :retraction]]
   [:retracts [:map {:closed true} [:seq int?]]]
   [:because  string?]
   [:evidence [:vector {:min 1} string?]]
   [:found-during {:optional true}
    [:enum :baseline :design :implementation :review :landing]]])

(def DesignApproved
  "A human approved this design, at this position in the ledger.

   READ-ONLY HISTORY. Nothing writes one any more — a design is built when its decision round
   proceeds, and a person's judgement reaches a round as a blocker's answer — so the write
   contract refuses every append (`DesignApprovedRefused`) and this is the read contract alone:
   ledgers written while a grant was a person's move still hold them, and they keep counting
   toward a design's clearance and answering a verdict appended before them.

   Before this, approval existed only as an argument to a resume: work/approve
   resumed the parked agent and wrote nothing, so `was this decided` was nowhere
   a reader could ask it. A landing gate needs that answer, and a decision whose
   only record is a live process is lost when the process dies.

   :at-seq is the entry the Approve was RENDERED from, and it is what makes the
   grant honest rather than merely durable. A decision made against a stale page
   is not a decision about what is there now — so the click carries the position
   it was read at, and a grant whose position is no longer the ledger's latest
   is refused naming what moved rather than appended.

   :design names what was approved, by number. Not `the latest design`, for the
   same reason no other citation in this ledger is.

   :carried marks a grant the design round wrote rather than a gate, after a round
   found nothing that stops the design: either a person wrote it carrying their
   grant (`:supersedes :granted`), and :note is that grant word for word, or a
   person granted the design it replaces — :from, when that design is of this
   generation; one of an earlier generation is reached through the supersession
   chain and never cited — and the move it declares has not changed since, and
   :note is that grant's. Parking either for a second
   approval asked the person nothing they had not answered.

   :overrules marks a grant a person gave although the decision at :at-seq did not let the
   design proceed — it sent the record back, or proceeded on a reading that does not count.
   What that decision answered and the findings it left open are read off it, not copied
   here: the person's choice to build over it is the one fact no other record holds."
  [:map {:closed true}
   [:format  [:= :design-approved]]
   [:design  [:map {:closed true} [:seq int?]]]
   [:at-seq  int?]
   [:note    {:optional true} string?]
   [:carried {:optional true} [:= true]]
   [:from    {:optional true} [:map {:closed true} [:seq int?]]]
   [:overrules {:optional true} [:= true]]])

(def DesignApprovedRefused
  "The write contract for :design-approved: nothing is admitted. See `DesignApproved`."
  [:fn {:error/message (str "a :design-approved is no longer written: a design is built when its"
                            " decision round proceeds, and a person's judgement reaches the round"
                            " as a blocker's answer")}
   (constantly false)])

(defn- retired-write
  "The write contract of a kind only the retired record rounds wrote — the survey, its review and
   the design decision, which the Design stage replaced: nothing is admitted. Every one already on
   a ledger reads under `read-schemas`."
  [kind]
  [:fn {:error/message (str "a " kind " is no longer written: the Design stage envisions a design"
                            " on the fabric (/design) and `bb nido:review:design` converges it")}
   (constantly false)])

(def DesignCleared
  "A decision round found this design implementable: it recommended proceeding and
   nothing blocked it.

   RECORDED rather than recomputed, and that is the whole of why it exists. The
   three parts could be composed on demand from records that stay put — a
   decision recommending :proceed, declarations frozen in the design — but the
   composition does not survive its own ordering. A :conforms/:within design
   starts its first round; a verdict invalidates it before the round appends;
   the round then appends :proceed. Nothing was superseded, so a freshness test
   accepts it — yet clearance was false before the append, because no decision
   existed, and false after it, because an invalidating verdict stays unanswered
   until an APPROVAL names the design and a proceeding decision is not one. The
   composition reports a moment that never happened.

   So the answer is appended when it is reached, exactly as a grant is, and
   every later reader asks a citation instead of recomputing a predicate.

   The position is NOT STORED. The reading and the write are two operations with
   a ledger between them, so the append goes through `append-entry-at!` with the
   position `standing` was read at: an unmoved ledger has an unmoved answer, and
   one that moved takes the position and the write is refused rather than
   recording a clearance for a design something has since reached. What that
   makes true is that the entry's own place in the ledger IS the snapshot — a
   stored copy would be a second one the append never compares, free to
   disagree with the position it actually guarded."
  [:map {:closed true}
   [:format [:= :design-cleared]]
   [:design [:map {:closed true} [:seq int?]]]
   ;; The cited survey's claims the design rests on (`report.model/premises`) that the design
   ;; rounds confirmed against the code — in the proceeding round, or in an earlier round of the
   ;; same design — keyed on the survey's :seq. Standing counts the clearance toward cleared only
   ;; when this, with :out-of-reach, covers every premise the reading derives. Optional because a
   ;; clearance written before premises were confirmed carries none, and then counts only for a
   ;; design that has no premises.
   [:premises {:optional true}
    [:map {:closed true}
     [:baseline [:map {:closed true} [:seq int?]]]
     [:confirmed [:vector string?]]
     ;; The premises a design round ruled out of the code's reach and none has confirmed since:
     ;; owed by no round, and named to whoever lands the design.
     [:out-of-reach {:optional true} [:vector string?]]]]
   ;; An envisioned design's clearance: the fabric reading that cleared it — the fukan that read it
   ;; and how many records the workstream's fabric ledger held — and the claims that served the
   ;; change, each with its statement, which every later reader of "the design's claims" reads.
   [:fabric {:optional true}
    [:map {:closed true}
     [:fukan   {:optional true} :any]
     [:records int?]]]
   [:claims {:optional true}
    [:vector [:map {:closed true} [:id [:string {:min 1}]] [:statement :string]]]]])

(def ^:private advisory-checks
  "The derived checks that may not block: `decomposable` alone.

   `relation-honest`, `goal-served` and `routing-coherent` judge what the change
   COMMITS TO. `decomposable` judges how the work is cut into layers — and
   layers do not survive: the stack is collapsed into one commit before it lands,
   so a bad cut costs the attention of the reviewers reading it now and nothing
   afterwards. By the time a round can report the cut is wrong, that attention is
   already spent, and another round of re-cutting spends more than it saves.

   Measured before this existed: `decomposable` was 143 of the 357 findings the
   design round had produced, it was the sole complaint in 41 of 193
   finding-bearing rounds, and it was the only check still open at the terminal
   round of 16 of the 61 runs that ended badly. Two prompt-level bars against
   over-splitting were already in place through all of that, which is why the
   rule is enforced and not only asked for."
  #{:decomposable})

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  proceeds?
  "Does this design decision let its design proceed?

   It does when it recommends :proceed, and when everything the round found is filed under an
   advisory check, whatever it recommended but :ask — a complaint about the cut alone may not
   hold a design. Everything means each broken check and each finding: a finding naming no check
   refutes a claim, and a claim refuted blocks as it does for `nido.review.record/outstanding`,
   whatever check also broke beside it. False when nothing broke on a round that did not say
   :proceed: a clean round reads as its own recommendation.

   Never while the round left a check it was handed :unruled, or a baseline id :relation-unruled — a
   decision that did not rule on either has not derived that nothing blocks it, whatever it
   recommended — nor while it is the first reading of a claim it confirmed (:read-once), or of a
   record its own run amended (:amendment-read-once), nor while the reading before it in its run
   asked a person a question this one answers by not asking (:unpaired-recommend): that question
   is still a person's, and a design is built only once a round proceeds with it answered. Nor
   while it refuted a premise (:premise-rulings): the survey the design rests on is wrong there, and
   its repair, the re-survey, comes first whatever else the round found or recommended. Nor while
   it holds questions a stop ordered to the amender (:ordered-questions): those answers are owed to
   the design as an amendment the next run makes, and a cleared design is judged by no next run.

   ONE definition, over the record alone, for every reader that asks it: the
   judge that ends the round, the clearance writer and the boundary that admits
   its record, and the position fold. A reader testing the recorded :recommend
   instead is how an advisory-only design came to be parked for a person."
  [decision]
  (let [broken (filter #(= :broken (:status %)) (:checks decision))]
    ;; An :ask is exempt from the advisory reading: it names a question for a person, and a
    ;; question is not answered by the check it happens to break being the cut.
    (boolean (and (not= :ask (:recommend decision))
                  (empty? (:unruled decision))
                  (empty? (:relation-unruled decision))
                  (empty? (:read-once decision))
                  (not (:amendment-read-once decision))
                  (not (:unpaired-recommend decision))
                  (empty? (:ordered-questions decision))
                  (not-any? #(= :refuted (:ruling %)) (:premise-rulings decision))
                  (or (= :proceed (:recommend decision))
                      (and (seq broken)
                           (every? (comp advisory-checks :check)
                                   (concat broken (:findings decision)))))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe [:enum :amend :recut :resurvey]]]}
  repair-before-asking
  "The repair this design decision's :asks waits on — its :recommend, when that is :amend, :recut
   or :resurvey and the decision does not proceed anyway — or nil when :asks is a question a person
   can answer now.

   On a repair :asks, when present, is posed over the record as it will be once repaired. Shown as a question open now, it asks a person to grant scope over corrections nobody
   has made, and a run the cap ended at its judgement makes none. A surface showing :asks labels it
   as conditional when this is non-nil."
  [decision]
  (let [r (:recommend decision)]
    (when (and (#{:amend :recut :resurvey} r) (not (proceeds? decision)))
      r)))

(def Fork
  "Where a child unit came from, written once on the child workstream's own ledger: the parent
   workstream, and the design on its ledger the child was forked from.

   The one entry whose citations name another workstream. It names an immutable entry, so nothing
   appended to the parent since can change what this says. Nothing is written on the parent: a
   fork is a separate workstream so that every reader of the parent, which takes its governing
   design, answers as it did before."
  [:map {:closed true}
   [:format [:= :fork]]
   [:parent [:map {:closed true}
             [:ws-id  string?]
             [:design [:map {:closed true} [:seq int?]]]]]])

(def ForkRead
  "The READ shape of :fork: a fork written before the Design stage also cited the parent's
   baseline, which its child's first baseline was derived from."
  [:map {:closed true}
   [:format [:= :fork]]
   [:parent [:map {:closed true}
             [:ws-id    string?]
             [:baseline {:optional true} [:map {:closed true} [:seq int?]]]
             [:design   [:map {:closed true} [:seq int?]]]]]])

(def SessionDiagnosis
  "Why a recovery's session starts failed, and what the recovery does about it.

   Written by the recovery agent before it acts, and what both recovery verbs
   refuse without: restoring or landing an undiagnosed failure is repair by
   guesswork, and a recovery Run that ends without one is failed. :verdict is
   the class the repair follows — a nido defect is phoned home to the mothership
   (recorded first as a :session-phoned-home), a project defect becomes a PR in
   that project, a one-off is remediated and restored.

   :failures names the kept failures it is about by id; :evidence is what the
   verdict rests on, so a later recovery of the same cause can tell a real
   one-off from a defect called one three times."
  [:map {:closed true}
   [:format   [:= :session-diagnosis]]
   [:failures [:vector {:min 1} string?]]
   [:verdict  [:enum :nido-defect :project-defect :one-off]]
   [:cause    string?]
   [:evidence [:vector {:min 1} string?]]
   [:remedy   string?]
   ;; Read by nothing now: what holds a cause is a :session-phoned-home. Kept so a diagnosis that
   ;; carries it, as one written before that record did, still reads.
   [:release  {:optional true} string?]])

(def SessionPhonedHome
  "A recovery phoned a defect in nido's source home to the mothership.

   Written by `bb nido:phonehome :kind defect`, never by the agent, and BEFORE the message is
   handed off: nothing is sent unless this is written. :failures are the cause's owed failures
   when it was written, :release the release the recovery's clutch ran, and :defect the message
   with the :id it is sent under. The recovery source holds a cause whose owed failures are all
   named by such a record under the release the clutch runs now, and the clutch's intake host
   hands every such :defect off again under its :id — once, since a hand-off under an id already
   handed off does nothing — so a send a crash cut off after this was written is still made."
  [:map {:closed true}
   [:format   [:= :session-phoned-home]]
   [:failures [:vector {:min 1} string?]]
   [:release  string?]
   [:defect   [:map {:closed true}
               [:id   string?]
               [:body string?]]]])

(def SessionRestored
  "What one restore did with each kept failure it covered.

   Written by `bb nido:recovery:restore`, never by the agent: an outcome is a
   fact the verb observed. :restored means the session's start returned and
   whatever the failure interrupted was handed to the daemon — :continuation
   says what. :withdrawn means there is no work left for this restore to
   continue: the workstream the failure's origin names was closed after the
   failure, or — with :continuation {:continued-by <run-id>} — another Run already
   carries on the failed Run's work, so nothing was started — or, with :why
   :no-person, the start was kept as a person's in a session nobody had typed
   into in the day before it failed. :not-restored
   names, under :failure-left, the failure its own attempt kept.

   A failure named :restored or :withdrawn here is settled — at once on a recovery
   run, once its workstream closed on a recovery from before runs; one named only
   :not-restored is still owed. :continuation {:continued-by …} is only on the latter."
  [:map {:closed true}
   [:format   [:= :session-restored]]
   [:outcomes [:vector {:min 1}
               [:map {:closed true}
                [:failure      string?]
                [:outcome      [:enum :restored :withdrawn :not-restored]]
                [:continuation {:optional true} [:map-of keyword? any?]]
                [:failure-left {:optional true} string?]
                [:why          {:optional true} [:enum :no-person]]
                [:note         {:optional true} string?]]]]])

(def StartFailure
  "A session start that failed, as the core knows it: the index of a kept failure, appended to the
   project's recovery journal by the intake host when it sees the failure kept
   (`start-failures/observe!`) — the process whose start failed may not reach the core, so the one
   that watches what it keeps records it, once per :id. What the failure was is here; what it left
   behind (the error chain, its log tails, the options to start it again with) stays in the kept
   failure under the same :id, read only by what restores or diagnoses it.

   :failed-at is when it failed, :origin on whose behalf the start ran (as kept), :cause the cause
   it is recovered under (`failure/cause`) and :message its innermost error."
  [:map {:closed true}
   [:format    [:= :start-failure]]
   [:id        string?]
   [:failed-at string?]
   [:project   string?]
   [:session   {:optional true} [:maybe string?]]
   [:verb      {:optional true} [:maybe keyword?]]
   [:origin    {:optional true} [:maybe :map]]
   [:cause     {:optional true} [:maybe string?]]
   [:message   {:optional true} [:maybe string?]]])

(def RecoveryKept
  "What a clutch split left in this clutch's keeping for one project's failures, appended to the
   project's recovery journal by the intake host from the file the split handed over
   (`start-failures/record-kept!`) — no core serves a clutch while it splits. :settled are failures
   settled by recoveries that moved to another clutch: they read as settled here, whatever became
   of those recoveries. :held are :session-phoned-home records of recoveries in another clutch,
   narrowed to this project's failures: each failure they name stays held under its :release. :key
   is the digest of what it keeps, so the same hand-off is recorded once."
  [:map {:closed true}
   [:format  [:= :recovery-kept]]
   [:key     string?]
   [:settled {:optional true} [:vector {:min 1} string?]]
   [:held    {:optional true} [:vector {:min 1}
                               [:map
                                [:failures [:vector {:min 1} string?]]
                                [:release  string?]
                                [:defect   {:optional true} :map]]]]])

(def RecoveryDismissed
  "A person dismissed a recovery run that ended leaving its cause owed — stopped for a person, or
   failed — so that what it named is settled without being restored. Appended to the project's
   recovery journal, since the run itself is over and takes no more records; :recovery is the
   run's id.

   Settles exactly what a :closed recovery does: every failure the run named. A failure of the same
   cause that it did not name is still owed, and fires a recovery of its own."
  [:map {:closed true}
   [:format   [:= :recovery-dismissed]]
   [:recovery string?]
   [:by       [:enum :person]]
   [:note     {:optional true} string?]])

;; ── Status changes a person or nido decides, recorded where status reads them ──
;;
;; Each of these was a field overwritten in place on the workstream record — and an overwritten
;; field is a second answer to where a workstream is, read by whoever remembered it existed.
;; Recorded here, the fold reads them like any other fact.

(def Closed
  "A workstream settled, written as `workstream/close!` decides it.

   :outcome is the close's vocabulary unchanged: :between-phases is a landing whose plan has more,
   and names under :design the design whose plan it paused. :by says who settled it — a close a
   person chose and one a poller observed are different facts for whoever reads why."
  [:map {:closed true}
   [:format  [:= :closed]]
   [:outcome [:enum :done :dropped :dismissed :vetoed :orphaned :between-phases]]
   [:design  {:optional true} [:map {:closed true} [:seq int?]]]
   [:by      {:optional true} [:enum :person :nido :notion :backfill]]
   [:note    {:optional true} string?]])

(def Reopened
  "A settled workstream put back to work — a findings round on a landed change, a gate opened, a
   dismissal undone. The close before it settles nothing any more."
  [:map {:closed true}
   [:format [:= :reopened]]
   [:stage  {:optional true} keyword?]
   [:by     {:optional true} [:enum :person :nido :notion :backfill]]
   [:note   {:optional true} string?]])

(def StageSet
  "The board stage a workstream is put at by a decision rather than by its records: a person
   moving it, the merge lane taking it to :shipping, or the backfill naming the stage a stored
   override held when the ledger began to record it.

   Never a position. The arc is the fold's; this is the one input to the board's band the arc
   does not determine."
  [:map {:closed true}
   [:format [:= :stage-set]]
   [:stage  keyword?]
   [:by     [:enum :person :nido :backfill]]])

(def FindingsResolved
  "Findings items a later change resolved: the round they belong to and what resolved them. The
   items still open are the round's items no resolution names."
  [:map {:closed true}
   [:format [:= :findings-resolved]]
   [:round  int?]
   [:items  [:vector {:min 1} string?]]
   [:by     string?]])

(def Scratch
  "A one-off's birth: the workstream was minted with no ticket, for a session, and may be
   discarded with it. The kind is the marker; it carries no position of its own."
  [:map {:closed true}
   [:format  [:= :scratch]]
   [:session {:optional true} string?]])

(def Paused
  "A person's deliberate choice not to push this workstream forward for now: while it stands no
   conductor drives it and it reads paused, not stalled. A :resumed entry lifts it."
  [:map {:closed true}
   [:format [:= :paused]]
   [:by     [:= :person]]
   [:note   {:optional true} string?]])

(def Resumed
  "A person lifted the standing pause on this workstream."
  [:map {:closed true}
   [:format [:= :resumed]]
   [:by     [:= :person]]])

(def Deactivated
  "A person took nido's recipe off this workstream: no conductor drives it, nothing is owed on it,
   and the designs it holds no longer gate its landing. An :activated entry after it turns the
   recipe back on."
  [:map {:closed true}
   [:format  [:= :deactivated]]
   [:by      [:= :person]]
   [:session {:optional true} string?]
   [:note    {:optional true} string?]])

(def Activated
  "That nido's recipe runs on this workstream: from here a conductor drives it and its seats are
   instructed stage by stage. Written by nido at the workstream's birth — every workstream but a
   one-off a person starts by hand is born running it — or by a person's activate verb. A
   workstream whose ledger holds none is a plain one — nothing is owed and no conductor drives
   it; a Run's own session is driven by its Run either way. `:unit` is the unit the activation
   opens, absent where it opens none (a birth) and on an entry of before it was recorded."
  [:map {:closed true}
   [:format  [:= :activated]]
   [:by      [:enum :person :nido]]
   [:unit    {:optional true} string?]
   [:session {:optional true} string?]
   [:note    {:optional true} string?]])

(def Rebased
  "A unit brought onto its project's newest noted main: the core appends it, in the commit that
   sets the unit's base — when the unit's rebase verb records the rebase, or, `:by :core`, when the
   core's own rebase of it ended cleanly. The core runs no check, so that entry says `:checked?
   false` [core-rebase-recorded-as-unchecked]; `:from` is the commit the arc stood on before. Never
   written by hand."
  [:map {:closed true}
   [:format [:= :rebased]]
   [:unit   string?]
   [:onto   string?]
   [:by       {:optional true} [:= :core]]
   [:checked? {:optional true} [:= false]]
   [:from     {:optional true} string?]])

(def RebaseFailed
  "A unit's rebase onto its project's newest noted main that could not finish and was abandoned,
   with why: the core appends it, in the commit that records the failed attempt, which discharges
   the rebase owed for that commit until main moves again. Never written by hand."
  [:map {:closed true}
   [:format [:= :rebase-failed]]
   [:unit   string?]
   [:onto   string?]
   [:reason string?]])

(def NotionStatus
  "The status a Notion page showed when the poller saw it change — or, from the backfill, the
   status the cache held when the ledger began to record it. Written by nido, never by an agent:
   an observation of a page a person edits, and the only way that edit reaches a workstream."
  [:map {:closed true}
   [:format  [:= :notion-status]]
   [:page-id string?]
   ;; nil when the page shows no status since that edit
   [:status  [:maybe string?]]
   ;; the report it records — its event id and the page's edit time — which notion-sync orders
   ;; later reports against; absent on one recorded before reports carried them
   [:event-id    {:optional true} string?]
   [:edited-time {:optional true} string?]
   [:by      {:optional true} [:enum :poller :backfill]]])

(def Issue
  "How a workstream raised from a GitHub issue arrived: the issue it was minted for. Written by the
   issue intake as it mints the workstream, and by the backfill for one minted before — the
   ledger's record of the arrival, so nothing reading where a workstream stands reads its refs."
  [:map {:closed true}
   [:format [:= :issue]]
   [:id     string?]
   [:url    {:optional true} string?]
   [:title  {:optional true} string?]])

(def LayerCompleted
  "One finished layer of a stack built under a design: which layer, of how many the cut planned.

   :design cites the design the layer was built under, as :implementation-completed does. :of is
   the cut /stack drew for that design, repeated on every layer entry; the earliest one under a
   design is the count read, so a re-cut is a new design rather than a new count.

   :seat names the seat whose layer it is, on a workstream carried by seats; :layer and :of are
   then its position and count among that seat's layers, not the whole stack's, so two seats'
   layers at one position are two layers. Absent, the layer belongs to the workstream's one stack."
  [:and
   [:map {:closed true}
    [:format   [:= :layer-completed]]
    [:design   [:map {:closed true} [:seq int?]]]
    [:layer    pos-int?]
    [:of       pos-int?]
    [:seat     {:optional true} [:string {:min 1}]]
    [:bookmark {:optional true} string?]
    [:commit   {:optional true} string?]
    ;; The claims of the cited design the layer works toward, as its builder named them.
    [:claims   {:optional true} ClaimIds]]
   [:fn {:error/message "a layer's index is at most the number of layers the cut planned"}
    (fn [{:keys [layer of]}] (<= layer of))]])

(def build-kinds
  "Every kind that records the change being built: a finished layer, and the whole implementation.
   The one statement of which records are a build — the review's pass is withdrawn by a newer one,
   and a QA walk observes only the build it follows — read through `standing`, never restated."
  #{:implementation-completed :layer-completed})

;; ── QA: the plan a reviewer is handed, and the walk that exercised it ─────────────────────

(def QaRole
  "One role a QA plan's steps are performed as. :id is the plan's own name for it, which a step's
   :role and a walk's cast cite; :kind is the project's name for the role (as the project's
   `docs/reference/qa-roles.md` names it, where it has one); :needs is the state the account
   playing it must be in — 'a teacher who owns a course with one published quiz'."
  [:map {:closed true}
   [:id    [:string {:min 1}]]
   [:kind  [:string {:min 1}]]
   [:needs [:string {:min 1}]]])

(def QaStep
  "One step of a QA plan: one action a reviewer takes, and what they should see. :id is the
   plan's own name for the step, which a walk's result cites; :role the id of the plan's role the
   step is performed as; :claims the ids of the cited design's claims the step exercises."
  [:map {:closed true}
   [:id       [:string {:min 1}]]
   [:role     {:optional true} [:string {:min 1}]]
   [:action   [:string {:min 1}]]
   [:expected [:string {:min 1}]]
   [:claims   {:optional true} ClaimIds]])

(defn- qa-plan-role-problems
  "What is wrong with the roles of QA plan `plan`, one sentence each naming the step or role — []
   when nothing is. A :product plan declares at least one role, each id once, and every step names
   one of them by :role; a :none plan declares none. Total over any value, so the write contract
   can ask it before the schema has said the plan is a map at all."
  [plan]
  (if-not (map? plan)
    []
    (let [roles (when (sequential? (:roles plan)) (:roles plan))
          steps (when (sequential? (:steps plan)) (:steps plan))
          ids   (keep #(when (map? %) (:id %)) roles)
          known (set ids)]
      (if (= :none (:surface plan))
        (cond-> []
          (contains? plan :roles) (conj "a :none plan declares no :roles — nothing is walked"))
        (vec (concat
               (when (and (= :product (:surface plan)) (empty? roles))
                 ["a :product plan declares at least one role in :roles, each {:id :kind :needs}"])
               (for [[r c] (frequencies ids) :when (> c 1)]
                 (str "role `" r "` is declared " c " times"))
               (for [{:keys [id role]} (filter map? steps)
                     :when (not (contains? known role))]
                 (if (nil? role)
                   (str "step `" id "` names no :role")
                   (str "step `" id "` names role `" role "`, which the plan does not declare")))))))))

(def ^:private QaPlanPreRoles
  "The :qa-plan shape written before a plan declared its roles: no :roles, and steps that name no
   role. Read era only — every :qa-plan recorded before roles is in this shape."
  [:and
   [:map {:closed true}
    [:format           [:= :qa-plan]]
    [:design           [:map {:closed true} [:seq int?]]]
    [:surface          [:enum :product :none]]
    [:reason           {:optional true} [:string {:min 1}]]
    [:what-changed     {:optional true} [:string {:min 1}]]
    [:before-you-start {:optional true} [:string {:min 1}]]
    [:steps            {:optional true} [:vector [:map {:closed true}
                                                  [:id       [:string {:min 1}]]
                                                  [:action   [:string {:min 1}]]
                                                  [:expected [:string {:min 1}]]]]]
    [:also-check       {:optional true} [:vector [:string {:min 1}]]]
    [:not-in-change    {:optional true} [:vector [:string {:min 1}]]]]
   [:fn (fn [{:keys [surface steps]}] (or (not= :product surface) (seq steps)))]
   [:fn (fn [{:keys [surface reason]}] (or (not= :none surface) (some? reason)))]
   [:fn (fn [{:keys [steps]}] (= (count steps) (count (distinct (map :id steps)))))]])

(def QaPlan
  "What a reviewer of the change is to do and see, in `docs/reference/qa-brief.md`'s sections, as
   the change's author records it — before or after the build, owed once its implementation review
   passes. It cites exactly one yardstick: {:design {:seq N}}, the design it plans, or — on a drain
   slice, which holds no design of its own — {:batch {:plan P}}, the batch the slice makes live. A
   slice's plan from before claims cited {:recipe {:seq V}}, which is read and never counted. The QA reading reads only the plans citing the workstream's QA yardstick, newest first.

   :surface :product is a change a user sees, and carries its steps and the :roles they are
   performed as — each step naming one by :role, so who performs a step is data a walk is held to
   (`qa-plan-role-problems`); :none is a change nothing a user sees moves, and carries the :reason
   that becomes the brief's one line, and no roles. Step ids are unique within a plan, because a
   walk's result names its step by id. A plan written before roles reads under its own era."
  [:and
   [:map {:closed true}
    [:format           [:= :qa-plan]]
    [:design           {:optional true} [:map {:closed true} [:seq int?]]]
    [:recipe           {:optional true} [:map {:closed true} [:seq int?]]]
    [:batch            {:optional true} [:map {:closed true} [:plan pos-int?]]]
    [:surface          [:enum :product :none]]
    [:reason           {:optional true} [:string {:min 1}]]
    [:what-changed     {:optional true} [:string {:min 1}]]
    [:before-you-start {:optional true} [:string {:min 1}]]
    [:roles            {:optional true} [:vector QaRole]]
    [:steps            {:optional true} [:vector QaStep]]
    [:also-check       {:optional true} [:vector [:string {:min 1}]]]
    [:not-in-change    {:optional true} [:vector [:string {:min 1}]]]]
   [:fn {:error/message "a QA plan cites exactly one of {:design {:seq N}}, {:batch {:plan P}} and {:recipe {:seq V}}"}
    (fn [plan] (= 1 (count (select-keys plan [:design :recipe :batch]))))]
   [:fn {:error/message "a :product plan carries at least one step"}
    (fn [{:keys [surface steps]}] (or (not= :product surface) (seq steps)))]
   [:fn {:error/message "a :none plan carries the :reason nothing a user sees changes"}
    (fn [{:keys [surface reason]}] (or (not= :none surface) (some? reason)))]
   [:fn {:error/message "step ids are unique within a plan"}
    (fn [{:keys [steps]}] (= (count steps) (count (distinct (map :id steps)))))]
   [:fn {:error/message "a :product plan declares its roles, and every step names one of them"}
    (fn [plan] (empty? (qa-plan-role-problems plan)))]])

(defn- qa-plan-citation
  "What QA plan `plan` plans, as its renderings print it: \"design N\" for a plan citing a design,
   \"batch plan P\" for a slice's plan citing its batch, \"recipe version V\" for one from before
   claims."
  [{:keys [design recipe batch]}]
  (cond
    batch  (str "batch plan " (:plan batch))
    recipe (str "recipe version " (:seq recipe))
    :else  (str "design " (:seq design))))

(def QaPlanAny
  "Every :qa-plan that was writable when it was written: today's, or one from before roles."
  [:or QaPlan QaPlanPreRoles])

(def qa-outcomes
  "What a walk records of a step: :pass, or a failing outcome — :fail, or :blocked for a step the
   walk could not carry out. Everything reading a walk counts every outcome but :pass as not
   passed."
  #{:pass :fail :blocked})

(def QaResult
  "One step of a walk: the step it carried out, by the plan's id, what happened, and the
   screenshots it took — each named by the digest `bb nido:workstream:screenshot:add` printed."
  [:map {:closed true}
   [:step        [:string {:min 1}]]
   [:outcome     (into [:enum] (sort qa-outcomes))]
   [:screenshots [:vector {:min 1} [:re #"^[0-9a-f]{64}$"]]]
   [:note        {:optional true} [:string {:min 1}]]])

(def QaCast
  "Who played one role of the plan in a walk: the plan's role id, and the account in the walked
   environment that played it — as the walker can name it to a person, a login or an email."
  [:map {:closed true}
   [:role    [:string {:min 1}]]
   [:account [:string {:min 1}]]])

(def QaWalk
  "A walk of a :product plan through agent-browser against the session's running app: exactly
   one result for every step of the plan it cites, each with at least one screenshot, and — for a
   plan that declares roles — its :cast, one entry for every role a step of the plan is performed
   as. Whether the plan it cites is a :product plan, the results cover it and the cast casts it is
   checked at the append, against the plan; whether every screenshot's bytes are kept is the
   writing verb's to check. A walk of a plan from before roles carries no cast."
  [:map {:closed true}
   [:format  [:= :qa-walk]]
   [:plan    [:map {:closed true} [:seq int?]]]
   [:app     {:optional true} [:string {:min 1}]]
   [:cast    {:optional true} [:vector {:min 1} QaCast]]
   [:results [:vector {:min 1} QaResult]]
   [:note    {:optional true} [:string {:min 1}]]])

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  walk-passed?
  "Whether every result of the walk `walk` is :pass."
  [walk]
  (boolean (and (seq (:results walk)) (every? #(= :pass (:outcome %)) (:results walk)))))

;; ── Generations: a design's generation-defining elements, and the talk that moves them ──
;;
;; A generation is a span of one workstream's ledger within which the ids its designs mark
;; generation-defining hold. These are the entries that open one and the ones its participants
;; settle disagreements with. Which entries belong to which generation is the ledger's reading;
;; these say only what each entry carries.

(def SeatId
  "A seat's id: the id of an element a generation fixes, or — for the whole seat of a generation
   fixing none — the generation's own number."
  [:or [:string {:min 1}] pos-int?])

(def ^:private SeatWriter
  [:map {:closed true} [:as [:= :seat]] [:seat SeatId] [:session [:string {:min 1}]]])

(def ^:private ConductorWriter
  [:map {:closed true} [:as [:= :conductor]] [:session [:string {:min 1}]]])

(def Writer
  "Who wrote an entry, as the verb that appends it stamped it from where it ran — never as the
   writer said. A seat's occupant writes as its seat, the conductor as the conductor, any other
   session by its name, and a person from outside every session."
  [:multi {:dispatch :as}
   [:seat      SeatWriter]
   [:conductor ConductorWriter]
   [:session   [:map {:closed true} [:as [:= :session]] [:session [:string {:min 1}]]]]
   [:person    [:map {:closed true} [:as [:= :person]]]]])

(def ^:private Participant
  "The writers a tension, an accord and a withdrawal may have: those carrying the workstream."
  [:multi {:dispatch :as}
   [:seat      SeatWriter]
   [:conductor ConductorWriter]])

(def ^:private tension-fields
  "What a tension says, wherever it is carried: on its own entry, or by value on a :generation."
  [[:by        Participant]
   [:to        [:or [:= :conductor] [:string {:min 1}] pos-int?]]
   [:about     [:vector {:min 1} [:string {:min 1}]]]
   [:statement [:string {:min 1}]]])

(def Recut
  "A proposal that the current generation's generation-defining ids are wrong, naming the ids it
   proposes instead and why. Anyone may write one; it changes nothing on its own — the ids, the
   seats and their occupants stand. A person once opened a generation from one; no verb does now.

   :tensions cites the tensions it was raised from, when it was raised from any."
  [:map {:closed true}
   [:format   [:= :recut]]
   [:by       Writer]
   [:ids      [:vector {:min 1} [:string {:min 1}]]]
   [:why      [:string {:min 1}]]
   [:tensions {:optional true} [:vector {:min 1} [:map {:closed true} [:seq int?]]]]])

(def Tension
  "A disagreement raised by a seat or the conductor, addressed to a seat or to the conductor, about
   the elements or claims named under :about. :to is a seat's id — an element's, or the generation's
   number for its whole seat — or :conductor. Whether it is open is
   never stored: an :accord from its addressee or a :withdrawal from its raiser settles it."
  (into [:map {:closed true} [:format [:= :tension]]] tension-fields))

(def Accord
  "A tension settled by its addressee: what was agreed, which is what the seats rely on after."
  [:map {:closed true}
   [:format  [:= :accord]]
   [:by      Participant]
   [:tension [:map {:closed true} [:seq int?]]]
   [:terms   [:string {:min 1}]]])

(def Withdrawal
  "A tension withdrawn by the one who raised it."
  [:map {:closed true}
   [:format  [:= :withdrawal]]
   [:by      Participant]
   [:tension [:map {:closed true} [:seq int?]]]
   [:note    {:optional true} string?]])

(def ConductDecision
  "The conductor's answer to one hand-back: instructions to one or more seats, an escalation
   naming what the person is needed for, or a hold naming the open blocker the workstream waits
   on, which sends nothing. :position and :next are what the pipeline derived when it
   was decided — a reading kept for the record, never the workstream's current position. :by is
   :nido for what nido writes when a conductor turn ends leaving its hand-back unanswered: a
   :covered naming the later hand-back that supersedes it — the same session's, decided, or the
   person's act that overtook an escalation decided on it (`conductor/decide!`) — or an
   escalation once the conductor was offered it again and still decided nothing — or a hold, in
   place of that escalation, while a blocker is open. An escalation's :summary and :options are those of the blocker it parks on, when it
   parks one. An escalation cites the :blocker it parked the workstream on, which is appended
   before it, so no accepted escalation is ever without its blocker."
  [:map {:closed true}
   [:format    [:= :conduct-decision]]
   [:hand-back [:string {:min 1}]]
   [:position  :keyword]
   [:next      {:optional true} [:maybe :map]]
   ;; The move a person owed when it was decided (`pipeline/of`'s :owes): an escalation over it
   ;; rides on that move's Ask as a note while that same move is owed, and on no other.
   [:owes      {:optional true} [:map {:closed true} [:stage :keyword] [:seq int?]]]
   [:by        [:enum :conductor :nido]]
   [:decision  [:or [:tuple [:= :instruct]
                     ;; :slice names the slice whose seat a drain's coordinator instructs.
                     [:vector {:min 1} [:map {:closed true} [:seat SeatId] [:slice {:optional true} [:string {:min 1}]]
                                        [:text [:string {:min 1}]]]]]
                    ;; :summary and :options are the blocker's own, for an escalation that
                    ;; becomes the question (`ask-guidance/guidance :escalation`); one riding on a move
                    ;; already owed is a note, and only its :needs is read.
                    ;; An escalation that parks is a question in its parts, like the blocker it parks
                    ;; (`enforce-blocker-parts`): the one-sentence question, its context, the
                    ;; recommended answer and what follows it. Older decisions carry :needs
                    ;; alone, so the parts are optional here and required on write
                    ;; (`enforce-escalation-parts`).
                    ;; It asks in a blocker's two forms — one :needs, or two or more :questions —
                    ;; and never both; the blocker it parks copies whichever it holds.
                    [:tuple [:= :escalate] [:and
                                            [:map {:closed true}
                                             [:needs   {:optional true} [:string {:min 1}]]
                                             [:questions {:optional true} [:vector {:min 2} BlockerQuestion]]
                                             [:summary {:optional true} [:string {:min 1}]]
                                             [:recommendation {:optional true} [:string {:min 1}]]
                                             [:after   {:optional true} [:string {:min 1}]]
                                             [:options {:optional true}
                                              [:vector {:min 2 :max authoring-branch-cap} BlockerOption]]]
                                            [:fn {:error/message "an escalation asks in :needs or in :questions, exactly one of them, and top-level :options only beside :needs"}
                                             (fn [b] (and (one-question-form? b) (not (and (:questions b) (:options b)))))]]]
                    [:tuple [:= :covered] [:map {:closed true} [:by [:string {:min 1}]]]]
                    ;; Answered while blocked: nothing is sent, and the workstream waits on the
                    ;; open blocker it names.
                    [:tuple [:= :hold] [:map {:closed true} [:blocker int?]]]]]
   [:parked    {:optional true} [:map {:closed true} [:seq int?]]]])

;; ── drains ──────────────────────────────────────────────────────────────────
;;
;; A drain rolls a pattern established elsewhere out over a codebase in slices. Every kind below is
;; appended only through `nido.coordinator.record.drain`, which the ledger enforces: the slice-start
;; gate, the brakes and the closure read these entries, so none may be written on a turn's own word.

(def ^:private DrainWsId [:string {:min 1}])

(def DrainBy
  "Who an entry of a drain says wrote it, as the verb that appends it stamped it: the drain's
   coordinator, a slice's session, the person, or nido itself."
  [:enum :coordinator :slice :person :nido])

(def DrainRecipeBody
  "What a recipe says, wherever it is carried: the steps every slice follows, the ready gates a
   slice must pass before it may land (tests and reviews among them), the standing orders every
   slice brief carries verbatim and the template a slice plan fills. The census is the drain's
   reading — its claim's instances in the fabric's reading of main — so a `:counter` is optional
   and no longer read; a recipe from before claims carries one."
  [:map {:closed true}
   [:steps           [:vector {:min 1} [:string {:min 1}]]]
   [:ready-gates     [:vector {:min 1} [:string {:min 1}]]]
   [:standing-orders [:vector [:string {:min 1}]]]
   [:plan-template   {:optional true} [:string {:min 1}]]
   [:counter         {:optional true} [:map {:closed true} [:command [:string {:min 1}]]]]])

(def DrainBirth
  "A drain's birth: what established the pattern it rolls out — a workstream or a landed commit —
   and, optionally, a label for its exit. The exit itself is derived — every instance of the
   drain's claim live or exempt — so a drain from before claims carries its free-text criterion
   and a new one need not. The kind is the class."
  [:map {:closed true}
   [:format         [:= :drain]]
   [:established-by [:or [:map {:closed true} [:ws-id DrainWsId]]
                         [:map {:closed true} [:commit [:string {:min 7}]]]]]
   [:exit           {:optional true} [:string {:min 1}]]
   [:by             [:= :person]]])

(def SliceBirth
  "A slice's birth: the drain it belongs to, the recipe version (the :recipe entry's seq on the
   drain) it starts under, and the plan on the drain it was started from."
  [:map {:closed true}
   [:format [:= :slice]]
   [:drain  DrainWsId]
   [:recipe pos-int?]
   [:plan   pos-int?]])

(def RecipeProposed
  "The coordinator's proposal of a recipe or of a change to one, and why. It becomes the drain's
   recipe only by the person's approval."
  [:map {:closed true}
   [:format [:= :recipe-proposed]]
   [:reason [:string {:min 1}]]
   [:recipe DrainRecipeBody]
   ;; the claim approval it is a method for; absent on a proposal from before claims
   [:claim  {:optional true} pos-int?]
   [:by     [:= :coordinator]]])

(def RecipeRejected
  "The person declining a pending recipe proposal, with their reason. The proposal is no longer
   pending; the drain keeps the recipe it had."
  [:map {:closed true}
   [:format   [:= :recipe-rejected]]
   [:proposal pos-int?]
   [:reason   [:string {:min 1}]]
   [:by       [:= :person]]])

(def Recipe
  "The drain's recipe from here on: the person's approval of the proposal it cites, carrying that
   proposal's recipe. Its seq is the recipe version."
  [:map {:closed true}
   [:format   [:= :recipe]]
   [:proposal pos-int?]
   [:recipe   DrainRecipeBody]
   [:by       [:= :person]]])

(def Census
  "One reading of the drain, taken by nido on main under the recipe it cites: the instances of the
   drain's generics the fabric's reading binds (`:bound`), those still due (`:due`, their ids;
   `:remaining` their count), those exempt — the design does not ask the claim of them (D7), each
   with why — each generic's statement (`:generics`), the fabric laws main's model breaks
   (`:laws`, when any), and which generics are computed (`:computed`), each owing a graduation to
   a law at a canvas drain's exit. A reading from before claims was a
   counter's: `:groups` and site exemptions, which are read and never written."
  [:map {:closed true}
   [:format    [:= :census]]
   [:recipe    pos-int?]
   [:remaining nat-int?]
   [:bound     {:optional true} nat-int?]
   [:due       {:optional true} [:vector [:string {:min 1}]]]
   [:generics  {:optional true} [:map-of [:string {:min 1}] :string]]
   ;; instances that left their role while holding (fukan's :unbound) — present only when some did
   [:unbound   {:optional true} [:vector [:string {:min 1}]]]
   ;; instances that held until their element left the code, deleted or renamed — present only when
   ;; some did; named for the coordinator, never a figure the drain's exit reads
   [:absent    {:optional true} [:vector [:string {:min 1}]]]
   ;; the fabric laws main's model breaks or could not decide — present only when some did; a
   ;; reading the census keeps, never a figure the drain's exit reads (record-drain's census-laws)
   [:laws      {:optional true} [:map {:closed true}
                                 [:broken nat-int?]
                                 [:undecided nat-int?]
                                 [:rows [:vector [:map
                                                  [:structure :string]
                                                  [:law :string]
                                                  [:key {:optional true} :string]
                                                  [:offenders {:optional true} nat-int?]
                                                  [:undecided {:optional true} :keyword]]]]]]
   ;; the generics a rule answers rather than a judge — present only when some are (D9)
   [:computed  {:optional true} [:vector [:string {:min 1}]]]
   [:groups    {:optional true} [:vector any?]]
   [:exempt    {:optional true} [:vector [:or
                                          [:map {:closed true}
                                           [:instance [:string {:min 1}]]
                                           [:why      [:string {:min 1}]]]
                                          [:map {:closed true}
                                           [:site [:string {:min 1}]]
                                           [:why  [:string {:min 1}]]]]]]
   [:by        [:= :nido]]])

(def SlicePlanned
  "A slice the coordinator wants: its BATCH — the ids of the due instances it is to make live, or,
   for the drain's graduation (`:graduation`), the graduation claim of each generic it replaces
   with a law — the plans of the slices it rests on, whether it starts on top of their unlanded work or after they
   land, the census it was planned from, and the plan it replaces when it replaces one. A plan from
   before claims named sites instead, which no reader acts on."
  [:map {:closed true}
   [:format   [:= :slice-planned]]
   [:instances {:optional true} [:vector {:min 1} [:string {:min 1}]]]
   [:sites    {:optional true} [:vector {:min 1} [:string {:min 1}]]]
   [:rests-on [:vector pos-int?]]
   [:start    [:enum :on-top :after-landing]]
   [:census   pos-int?]
   [:replaces {:optional true} pos-int?]
   [:note     {:optional true} [:string {:min 1}]]
   ;; the drain's GRADUATION (D9): the slice replaces each computed generic the drain's exit owes a
   ;; graduation for with a law, in a canvas-only commit naming the drain; :instances then name
   ;; each generic's graduation claim
   [:graduation {:optional true} [:= true]]
   [:by       [:= :coordinator]]])

(def SliceWithdrawn
  "The coordinator withdrawing a plan no start has consumed."
  [:map {:closed true}
   [:format [:= :slice-withdrawn]]
   [:plan   pos-int?]
   [:why    [:string {:min 1}]]
   [:by     [:= :coordinator]]])

(def SliceStarted
  "A slice started from the plan it cites, as the workstream named."
  [:map {:closed true}
   [:format [:= :slice-started]]
   [:plan   pos-int?]
   [:ws-id  DrainWsId]
   [:by     DrainBy]])

(def SliceRebased
  "A slice moving to a newer recipe version of its drain."
  [:map {:closed true}
   [:format [:= :slice-rebased]]
   [:recipe pos-int?]
   [:by     DrainBy]])

(def Misfit
  "A slice meeting an instance of its batch its recipe does not establish as it stands. A misfit
   from before claims named a site."
  [:map {:closed true}
   [:format [:= :misfit]]
   [:slice  DrainWsId]
   [:instance {:optional true} [:string {:min 1}]]
   [:site   {:optional true} [:string {:min 1}]]
   [:note   [:string {:min 1}]]
   [:by     [:= :slice]]])

(def ResidueDisposition
  "Where a residue item goes: a follow-up slice, citing the plan that covers it, or the closing
   residue slice."
  [:multi {:dispatch :to}
   [:follow-up [:map {:closed true} [:to [:= :follow-up]] [:plan pos-int?]]]
   [:closing   [:map {:closed true} [:to [:= :closing]]]]])

(def MisfitAnswered
  "The coordinator's answer to one misfit, by D7: the claim changed (`:design-change`, citing the
   drain's newer :design), what disputes the misfit (`:disputed`; the instance stays due), the
   instance moved off its batch (`:moved`, citing the :moved entry; it stays due), or a question
   escalated to the person (`:escalated`, citing as :blocker the :blocker it raised on the drain —
   absent on one written before escalations raised one). `:proposed` and `:carved` are answers
   from before claims, never written."
  [:map {:closed true}
   [:format [:= :misfit-answered]]
   [:misfit pos-int?]
   [:answer [:multi {:dispatch :as}
             [:design-change [:map {:closed true} [:as [:= :design-change]] [:design pos-int?]]]
             [:disputed  [:map {:closed true} [:as [:= :disputed]] [:rebuttal [:string {:min 1}]]]]
             [:moved     [:map {:closed true} [:as [:= :moved]] [:move pos-int?]]]
             [:escalated [:map {:closed true} [:as [:= :escalated]] [:asks [:string {:min 1}]]]]
             [:proposed  [:map {:closed true} [:as [:= :proposed]] [:proposal pos-int?]]]
             [:carved    [:map {:closed true} [:as [:= :carved]] [:site [:string {:min 1}]]]]]]
   [:blocker {:optional true} pos-int?]
   [:by     [:= :coordinator]]])

(def Moved
  "The coordinator moving one instance between batches: off the plan it cites as `:from` (absent
   for an instance in no batch), to another plan naming it, to the drain's closing batch, or out of
   every batch. A move never unbinds: the instance stays due in the drain's reading until it holds."
  [:map {:closed true}
   [:format   [:= :moved]]
   [:instance [:string {:min 1}]]
   [:from     {:optional true} pos-int?]
   [:to       [:or [:map {:closed true} [:plan pos-int?]] [:enum :closing :out]]]
   [:by       [:= :coordinator]]])

(def SliceCleared
  "The coordinator clearing a ready slice for landing. A clearance from before claims named the
   residue it left."
  [:map {:closed true}
   [:format  [:= :slice-cleared]]
   [:slice   DrainWsId]
   [:residue {:optional true} [:vector [:string {:min 1}]]]
   [:by      [:= :coordinator]]])

(def SliceReturned
  "The coordinator sending a slice back to its own conductor with what it still owes (`:note`). It
   withdraws every clearance given the slice before it, and carries no grant: it is the
   coordinator's word, never the person's."
  [:map {:closed true}
   [:format [:= :slice-returned]]
   [:slice  DrainWsId]
   [:note   [:re #"\S"]]
   [:by     [:= :coordinator]]])

(def Residue
  "One item of the drain's residue: a site, and the clearance or carved misfit answer that left it."
  [:map {:closed true}
   [:format [:= :residue]]
   [:site   [:string {:min 1}]]
   [:from   pos-int?]
   [:by     [:= :coordinator]]])

(def ResidueDisposed
  "The coordinator's disposition of one residue item; the newest one for an item is where it goes."
  [:map {:closed true}
   [:format      [:= :residue-disposed]]
   [:residue     pos-int?]
   [:disposition ResidueDisposition]
   [:by          [:= :coordinator]]])

(def ExitObserved
  "The drain's exit observed against the census it cites — reading zero — before its close, by the
   person, or by nido closing a drain the person made autonomous; carrying the charter's exit label
   where it has one, and the commit that graduated its computed generics to laws where the exit owed
   one (D9) — comma-separated where more than one did."
  [:map {:closed true}
   [:format    [:= :exit-observed]]
   [:exit      {:optional true} [:string {:min 1}]]
   [:census    pos-int?]
   [:graduated {:optional true} [:string {:min 1}]]
   [:by        [:enum :person :nido]]])

(def Graduated
  "The coordinator recording a canvas drain's graduation (D9): the canvas-only commit on main,
   naming the drain, that replaced each of its computed generics with a law — and those generics."
  [:map {:closed true}
   [:format   [:= :graduated]]
   [:commit   [:string {:min 1}]]
   [:generics [:vector {:min 1} [:string {:min 1}]]]
   [:by       [:= :coordinator]]])

(def ClaimApproved
  "The person approving the drain's CLAIM — the generic(s) a :design entry on the drain states — as
   design, before any recipe: what the drain establishes. Where the design is held by nido (no
   canvas), the entry's `:design` delta was folded into the project's held design at once
   (`:held true`). In a canvas project the claim landed on main as a canvas-only commit naming the
   drain, which `:commit` cites."
  [:map {:closed true}
   [:format [:= :claim-approved]]
   [:design pos-int?]
   [:held   {:optional true} [:= true]]
   [:commit {:optional true} [:string {:min 7}]]
   [:by     [:= :person]]])

(def AutonomyGranted
  "The person granting the drain autonomy on the claim approval it cites (`:claim`): while that is
   the drain's current claim and no :autonomy-revoked is newer, nido lands its cleared slices and
   closes it on its observed exit, whatever recipe version — each signed off by the person — it
   runs. `:recipe` is the version it ran when granted. A grant from before claims cites only
   `:recipe`, and lapsed when the drain's claim was approved."
  [:map {:closed true}
   [:format [:= :autonomy-granted]]
   [:claim  {:optional true} pos-int?]
   [:recipe pos-int?]
   [:by     [:= :person]]])

(def AutonomyRevoked
  "The person returning the drain to supervised: landing a slice and closing the drain are theirs
   again."
  [:map {:closed true}
   [:format [:= :autonomy-revoked]]
   [:by     [:= :person]]])

(def LandingGranted
  "nido's request to land a slice of an autonomous drain: the key its :merge grant on the slice is
   given under. At most three per slice. A renewal names in :renews the occurrence of the failed
   grant it spends before giving again."
  [:map {:closed true}
   [:format [:= :landing-granted]]
   [:slice  DrainWsId]
   [:by     [:= :nido]]
   [:renews {:optional true} pos-int?]])

(def StartRefused
  "lane-drain refusing a planned slice's start because the work its plan rests on cannot be read or
   merged. Until a newer plan replaces it, source-drain fires no start of that plan again."
  [:map {:closed true}
   [:format [:= :start-refused]]
   [:plan   pos-int?]
   [:cause  [:enum :base-failed]]
   [:detail string?]
   [:by     [:= :nido]]])

(def EstablishOutcome
  "What an Establish session proposes, tagged by `:outcome`: invalidated, carrying the
   counterexample that broke the candidate pattern; or established, carrying the pattern as it now
   stands, the edge cases it covers, what it leverages — the workstream's own landing
   (`:own-landing?`), further commits on main (`:commits`), both, or nothing new — and the census
   counter a drain may start from."
  [:or [:map {:closed true}
        [:outcome        [:= :invalidated]]
        [:counterexample [:string {:min 1}]]]
       [:map {:closed true}
        [:outcome    [:= :established]]
        [:pattern    [:string {:min 1}]]
        [:edge-cases [:vector {:min 1} [:string {:min 1}]]]
        [:leverages  [:map {:closed true}
                      [:own-landing? :boolean]
                      [:commits [:vector [:string {:min 7}]]]]]
        [:counter    [:map {:closed true} [:command [:string {:min 1}]]]]]])

(def EstablishBirth
  "An Establish workstream's birth: the candidate pattern it stress-tests, started as the person's
   act. The kind is the class."
  [:map {:closed true}
   [:format    [:= :establish]]
   [:candidate [:string {:min 1}]]
   [:by        [:= :person]]])

(def EstablishProposed
  "The Establish session's proposed outcome. It awaits the person until a rejection or the
   conclusion cites it."
  [:map {:closed true}
   [:format   [:= :establish-proposed]]
   [:proposal EstablishOutcome]
   [:by       [:= :session]]])

(def EstablishRejected
  "The person declining a pending Establish proposal, with their reason. The workstream goes on
   stress-testing."
  [:map {:closed true}
   [:format   [:= :establish-rejected]]
   [:proposal pos-int?]
   [:reason   [:string {:min 1}]]
   [:by       [:= :person]]])

(def EstablishConcluded
  "The person confirming the pending Establish proposal it cites: that proposal is the
   workstream's outcome, for good."
  [:map {:closed true}
   [:format   [:= :establish-concluded]]
   [:proposal pos-int?]
   [:by       [:= :person]]])

(def establish-kinds
  "Every kind an Establish workstream's records are written in. The ledger's generic appends refuse
   each: they are appended only through `nido.coordinator.record.establish`."
  #{:establish :establish-proposed :establish-rejected :establish-concluded})

(def drain-kinds
  "Every kind a drain's records are written in. The ledger's generic appends refuse each: they are
   appended only through `nido.coordinator.record.drain`."
  #{:drain :slice :recipe-proposed :recipe-rejected :recipe :census :slice-planned :slice-withdrawn :slice-started
    :slice-rebased :misfit :misfit-answered :slice-cleared :slice-returned :residue :residue-disposed
    :exit-observed :start-refused :autonomy-granted :autonomy-revoked :landing-granted
    :claim-approved :moved :graduated})

(def Generation
  "A person having opened a new generation of the workstream's design from a :recut: a record no
   longer written, read on the ledgers that hold one.

   :recut cites the proposal of the generation this closes, and is the only entry of that
   generation it cites. :words are the person's, :ids the generation-defining ids they approve —
   which the new generation's designs are then held to. Everything else the new generation inherits
   it carries BY VALUE: the claims the closing generation saw falsified and what falsified each,
   the tensions the :recut names as its cause, and the base revision the conductor chose to build
   from. A new generation keeps the workstream's intent and baseline; its first design supersedes
   the last design of the one it closes."
  [:map {:closed true}
   [:format    [:= :generation]]
   [:recut     [:map {:closed true} [:seq int?]]]
   [:words     [:string {:min 1}]]
   [:ids       [:vector {:min 1} [:string {:min 1}]]]
   [:base-rev  [:string {:min 1}]]
   [:falsified {:optional true}
    [:vector {:min 1} [:map {:closed true} [:claim [:string {:min 1}]] [:by [:string {:min 1}]]]]]
   [:tensions  {:optional true} [:vector {:min 1} (into [:map {:closed true}] tension-fields)]]])

(def ^:private GenerationRetired
  "The write contract of a :generation: nothing is admitted."
  [:fn {:error/message "a :generation is no longer written: a workstream's design is amended by a later design"}
   (constantly false)])

(def AgentLaunch
  "One agent launch a review loop made, kept on that loop's stream by
   `nido.coordinator.agent/launch!` as the launch ended: the loop, a unique id for the launch, the
   conversation its provider started (nil where it named none), the agent it ran on, the loop's
   stage and round that made it, the review role it ran as, which attempt it was, when it started
   and ended (epoch ms) and how it ended — the launch report's :status. Written only by launch!."
  [:map {:closed true}
   [:format       [:= :agent-launch]]
   [:loop         [:string {:min 1}]]
   [:launch       [:string {:min 1}]]
   [:conversation [:maybe :string]]
   [:provider     :keyword]
   [:stage        :keyword]
   [:round        :int]
   [:role         [:enum :review-judge :review-amender :review-warden :review-fixer]]
   [:attempt      [:enum :first :retry :relaunch :stand-in]]
   [:started-at   :int]
   [:ended-at     :int]
   [:outcome      :keyword]])

(def event-schemas
  "Entry :kind → its Malli schema. Drives ledger-boundary validation + rendering.
   A :kind absent here is stored as verbatim markdown (legacy / freeform)."
  {:triage                   TriageReport
   :fork                     Fork
   :intent                   Intent
   :baseline                 (retired-write :baseline)
   ;; The envisioned design is the one shape written: the Design stage writes it, and a fork's or
   ;; a merge's design is derived in it. Every earlier shape reads (`read-schemas`).
   :design                   DesignEnvisioned
   :implementation-plan      ImplementationPlan
   :implementation-completed ImplementationCompleted
   :blocker                  Blocker
   :blocker-answered         BlockerAnswered
   :grant                    Grant
   :triage-accepted          TriageAccepted
   :pr-opened                PrOpened
   :merged                   Merged
   :landing                  Landing
   :phase-gate               PhaseGate
   :sent-back                SentBack
   :ship-submitted           ShipSubmitted
   :review                   FabricReview
   :review-settled           ReviewSettled
   :baseline-review          (retired-write :baseline-review)
   :design-decision          (retired-write :design-decision)
   :design-verdict           DesignVerdict
   :findings                 FindingsRound
   :review-analysis          ReviewAnalysis
   :improvement-decision     ImprovementDecision
   :improvement-landed       ImprovementLanded
   :improvement-plan         ImprovementPlan
   :improvement-claim-reserved ImprovementClaimReserved
   :proposed-ticket          ProposedTicket
   :proposed-tickets         ProposedTickets
   :retraction               Retraction
   :design-approved          DesignApprovedRefused
   :design-cleared           DesignCleared
   :session-diagnosis        SessionDiagnosis
   :session-phoned-home      SessionPhonedHome
   :session-restored         SessionRestored
   :recovery-dismissed       RecoveryDismissed
   :recovery-kept            RecoveryKept
   :start-failure            StartFailure
   :closed                   Closed
   :reopened                 Reopened
   :stage-set                StageSet
   :findings-resolved        FindingsResolved
   :scratch                  Scratch
   :activated                Activated
   :deactivated              Deactivated
   :paused                   Paused
   :resumed                  Resumed
   :notion-status            NotionStatus
   :rebased                  Rebased
   :rebase-failed            RebaseFailed
   :layer-completed          LayerCompleted
   :qa-plan                  QaPlan
   :qa-walk                  QaWalk
   :issue                    Issue
   :generation               GenerationRetired
   :recut                    Recut
   :tension                  Tension
   :accord                   Accord
   :withdrawal               Withdrawal
   :conduct-decision         ConductDecision
   :drain                    DrainBirth
   :slice                    SliceBirth
   :recipe-proposed          RecipeProposed
   :recipe-rejected          RecipeRejected
   :recipe                   Recipe
   :census                   Census
   :slice-planned            SlicePlanned
   :slice-withdrawn          SliceWithdrawn
   :slice-started            SliceStarted
   :slice-rebased            SliceRebased
   :misfit                   Misfit
   :misfit-answered          MisfitAnswered
   :slice-cleared            SliceCleared
   :slice-returned           SliceReturned
   :residue                  Residue
   :residue-disposed         ResidueDisposed
   :moved                    Moved
   :exit-observed            ExitObserved
   :graduated                Graduated
   :claim-approved           ClaimApproved
   :start-refused            StartRefused
   :autonomy-granted         AutonomyGranted
   :autonomy-revoked         AutonomyRevoked
   :landing-granted          LandingGranted
   :establish                EstablishBirth
   :establish-proposed       EstablishProposed
   :establish-rejected       EstablishRejected
   :establish-concluded      EstablishConcluded
   :agent-launch             AgentLaunch})

(def read-schemas
  "Kinds whose READ contract is wider than their write contract, because records
   written before a tightening must stay readable. Consulted only by parse-event;
   a kind absent here reads under the same schema it was written by.

   This map is the standing acknowledgement of something the ledger otherwise
   pretends is not true: entries are immutable, so a schema is not one contract
   but one per era, and the reader's job is 'was this valid when written', not
   'would I accept this today'. Every entry here should name the tightening that
   put it here, and may be dropped once no record of the old shape survives."
  {;; Two tightenings on :design, one era each. :baseline became required —
   ;; DesignVisionLegacy is the pre-baseline shape, which also carries the
   ;; :assumes the baseline event replaced. Then :intent became required, and
   ;; DesignVisionPreIntent is everything written between the two.
   :design DesignVisionAny
   ;; :status replaced :held? on a derived check, adding :underivable as a third
   ;; outcome. Records in the two-outcome shape exist — a round writes them as
   ;; soon as it runs, merged or not.
   :design-decision DesignDecisionAny
   ;; The baseline moved up a level: :modules and :composition became required and
   ;; a load-bearing property gained a kind and a counterexample in place of its
   ;; required coordinate. Every baseline written before that is in the old shape.
   :baseline BaselineAny
   ;; The terminal question became sufficiency, so :accurate and :underscoped
   ;; stopped being writable. Rounds in that shape exist on every workstream a
   ;; loop has touched.
   :baseline-review BaselineReviewAny
   ;; Directions became answerable, which capped how many a report may be WRITTEN
   ;; with. A report written before that could enumerate any number and reads
   ;; under the uncapped shape — and stays fully answerable, because the letters
   ;; that answer branches are a longer vocabulary than the cap on writing them.
   ;; Questions replaced the flat list. Every report before carries :directions and reads as
   ;; one question (`triage-questions`).
   :triage TriageReportAny
   ;; Acceptances recorded one optional :direction before a report could ask several questions.
   :triage-accepted [:or TriageAccepted TriageAcceptedDirection]
   ;; `:findings-fixed` became `:fix-attempts` — the count never was defects
   ;; removed — and `:defects-settled`, which is, joined it as required. Every
   ;; :review entry written before that rename is in the old shape, and they are
   ;; the run history of every branch the loop has ever reviewed.
   :review ReviewReportAny
   ;; :product/:doubt became one-required. Every proposal written before that
   ;; carries neither, and is still the gate's card for its workstream. An
   ;; improvement written before improvements had their own product sections
   ;; carries the bug's. The source files a product text may not name grew in number,
   ;; so product text written before reads whatever it names.
   :proposed-ticket ProposedTicketAny
   :proposed-tickets ProposedTicketsRead
   ;; Nothing writes a grant any more; the ledgers written while a person granted designs still
   ;; hold them, and read under the shape they were written in.
   :design-approved DesignApproved
   ;; Nothing opens a generation any more; a ledger one was opened on keeps its spans.
   :generation Generation
   ;; A :product plan came to declare the :roles its steps are performed as, each step naming one.
   ;; Every plan recorded before that names none, and its QA reading must not change.
   :qa-plan QaPlanAny
   ;; A fork stopped citing the parent's baseline once a child envisioned its own design rather
   ;; than starting from a derived baseline.
   :fork ForkRead})

(def ^:private compiled-schemas
  "[contract kind] → a delay of the compiled schema that pair validates under,
   where contract is :write (what may be appended now) or :read (what was
   legitimately writable when it was written). An absent pair is an unregistered
   kind.

   Compiled instances, never the forms in `event-schemas`/`read-schemas`:
   `m/validate` handed a schema FORM recompiles that form on every call — ~3ms
   against ~0.02ms for an instance — and the ledger validates once per entry it
   reads, which a board render does hundreds of times. The registries above stay
   declarative forms because that is what they are for; this is the one place
   they become validators, so it is the one place that has to hold instances.

   Each is a delay so requiring this namespace costs nothing: a task validating
   one kind must not compile the whole registry (bb.edn keeps per-task :requires
   narrow for the same reason).

   A :read schema has every map opened. `read-schemas` keeps a record written
   before a tightening readable by code written after it; this keeps a record
   written after a widening readable by code written before it, which is the
   common case and not the edge one: the coordinator daemon loads `src/` once
   and reads entries that sessions on newer code append. Closed, an optional
   key it has never heard of made a valid entry unparseable, and standing,
   which fails closed on an unparseable entry, then blocked the approval of a
   design every fact of which it held. A key the reader does not know is one
   it does not read. Writes stay closed, so nothing unknown is recorded. Not
   covered: a value an enum gained since the reader was loaded still fails."
  (into {}
        (mapcat (fn [kind]
                  (let [write (event-schemas kind)
                        read  (or (read-schemas kind) write)]
                    (cond-> [[[:read kind] (delay (mu/open-schema (m/schema read)))]]
                      write (conj [[:write kind] (delay (m/schema write))])))))
        (into #{} (concat (keys event-schemas) (keys read-schemas)))))

(defn- schema-for
  "The compiled schema `kind` validates under `contract`. Throws for a kind the
   registry does not know — the refusal both entry points made before they
   shared this lookup."
  [contract kind]
  (if-let [s (get compiled-schemas [contract kind])]
    @s
    (throw (ex-info "No schema for entry kind" {:kind kind}))))

(defn- validate-against
  [schema kind report]
  (if (m/validate schema report)
    report
    (throw (ex-info "Invalid event report"
                    {:explain (m/explain schema report) :report report :kind kind}))))

(def ^:private prose-enumerated-options
  "What a choice looks like when it was written as prose: 'Option A' / 'option 2',
   '(a)' / '(2)', or a bare 'a)' / '2)' opening a branch. Deliberately narrow — it
   matches the enumeration marker itself, not hedging words like 'optional' or
   'either' — because a false positive here refuses to record a halt, and an
   unrecorded halt is worse than an unstructured one. The bare form needs nothing
   word-like before it and whitespace after it, and the parenthesised form nothing
   word-like before it, so 'f(a)' or 'a)' closing a clause is not read as a marker."
  #"(?i)\boption\s+(a|b|1|2)\b|(?<!\w)\((a|b|1|2)\)|(?<![\w(])(a|b|1|2)\)(?=\s)")

(defn- prose-option-markers
  "The DISTINCT enumeration markers `text` names, case-folded so 'Option A' and
   'option a' count once. A single marker is not an enumeration — \"obtain the
   key for Option A\" names one branch without offering a choice between
   branches — so only two or more are evidence that prose is standing in for
   :options."
  [text]
  (into #{} (map (fn [[_ & groups]] (str/lower-case (some identity groups))))
        (re-seq prose-enumerated-options (str text))))

(defn- ^{:malli/schema [:=> [:cat :any [:maybe [:sequential :map]]] :boolean]}
  prose-choice?
  "Whether `question`, asked with the branches `options`, is a choice written as prose: it offers no
   branch, yet its words enumerate two or more (`prose-option-markers`). The one rule
   `enforce-blocker-options` holds a blocker's question to on write."
  [question options]
  (and (empty? options) (>= (count (prose-option-markers question)) 2)))

(defn- enforce-blocker-options
  "THE FORCING FUNCTION. A blocker whose prose enumerates branches ('Option A …
   Option B …') is a CHOICE, and a choice recorded as prose can only be answered
   by typing an essay back at it — which is exactly the answer that does not
   arrive. Reject it on write so the agent re-emits the same halt as :options,
   which the gate renders as A/B/… and resumes on one click.

   Two conditions, and both are about keeping a false positive from eating a
   halt. It reads :needs ALONE, because :needs is the question and :summary is
   the narrative around it — a credential blocker may well say \"Option A and
   Option B both fail without the test key\" while asking for nothing but the
   key. And it takes TWO distinct markers, because one names a branch rather
   than enumerating a choice.

   Write-contract only (validate-event, never parse-event): blockers recorded
   before this rule existed stay readable. A blocker asking in :questions is held to it question by
   question."
  [{:keys [needs options questions] :as report}]
  (if (and (not (prose-choice? needs options))
           (not-any? #(prose-choice? (:question %) (:options %)) questions))
    report
    (throw (ex-info
            (str "This blocker enumerates options in prose. Put each branch in "
                 ":options — [{:label \"<the branch, a few words>\" "
                 ":summary \"<what taking it means>\" "
                 ":consequence \"<what it costs / forecloses>\" "
                 ":recommended? true}] (2–" authoring-branch-cap " of them) — and "
                 "leave :needs as the question itself. The gate renders them as "
                 "A/B/… and resumes you with the one the human picks; written as "
                 "prose, the only way to answer is a free-text essay.")
            {:kind :blocker :report report}))))

(def escalation-summary
  "The fixed headline escalation blockers carried before an escalation said what it was about. It
   says how a question arrived, not what it is, so it is never context."
  "the conductor escalated a hand-back")

(defn- provenance-only?
  "True when a blocker's `summary` only says where the blocker came from — the escalation
   headline, or the sentence a conductor wrote when an escalation carried no summary. Neither is
   context: a question must not say how it reached the person."
  [summary]
  (let [t (str/trim (str summary))]
    (or (= escalation-summary t)
        (str/starts-with? t "Raised by the workstream's conductor"))))

(def ^:private needs-max
  "The longest a blocker's question may be written. One sentence a person reads at a glance; what
   it presupposes belongs in :summary."
  240)

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  one-question?
  "True when `q` is one question a person can be asked: one line, trimmed, of at most `needs-max`
   characters, ending in '?' — what a blocker's :needs and each of its :questions is held to on
   write."
  [q]
  (let [t (str/trim (str q))]
    (and (not (str/includes? t "\n")) (<= (count t) needs-max) (str/ends-with? t "?"))))

(defn- questions-problems
  "What is wrong with a body's :questions, each as the instruction that fixes it: ids missing or
   out of order, and every question that is left out or is not one question, named by its id, or
   by its place when it has none. Empty for a body that asks in :needs."
  [questions]
  (let [ids      (mapv :id questions)
        expected (mapv #(str "q" %) (range 1 (inc (count questions))))]
    (into (if (= ids expected)
            []
            [(str ":questions are numbered q1, q2… in order, each in its :id, not "
                  (str/join ", " (map #(or % "(no :id)") ids)))])
          (keep (fn [[place {:keys [id question]}]]
                  (when-not (one-question? question)
                    (str ":questions " (or id place)
                         (if (nil? question)
                           " has no :question — write it there, "
                           " is not one question — each is ")
                         "one sentence of at most " needs-max
                         " characters ending in '?'; move its situation and reasoning to its :context"))))
          (map vector expected questions))))

(defn- blocker-part-problems
  "What is missing or malformed in a blocker written today, each as the instruction that fixes it.
   A blocker asks in :needs or in :questions, and each question is held to the same sentence."
  [{:keys [needs questions summary after] :as blocker}]
  (cond-> (if (contains? blocker :questions)
            (questions-problems questions)
            [])
    (and (not (contains? blocker :questions)) (not (one-question? needs)))
    (conj (str ":needs is the question alone — one sentence of at most " needs-max
               " characters ending in '?'; move the situation and your reasoning to :summary"))
    (or (str/blank? summary) (provenance-only? summary))
      (conj (str ":summary is the context the answer depends on — what the work is, where it "
                 "stands, what makes this a question — never where the blocker came from"))
    (str/blank? after)
    (conj ":after says what happens once the person answers: what runs next, what waits")))

(defn- enforce-escalation-parts
  "A conductor's :escalate that parks the workstream is the question its blocker will ask, so it is
   held to the same parts on write (`enforce-blocker-parts`), with the same instruction for a
   refusal. One decided while the next move is already a person's (`:next`'s :mode :human) parks
   nothing and rides on that move's card as a note, so it is a note — not held to a question's
   parts; but questions it writes in :questions are still questions, each held to the sentence."
  [{[verb body] :decision :as report}]
  (if-let [problems (and (= :escalate verb)
                         (seq (if (= :human (get-in report [:next :mode]))
                                (questions-problems (:questions body))
                                (blocker-part-problems body))))]
    (throw (ex-info (str "This escalation is not written in its parts. " (str/join "; " problems)
                         ". If you genuinely hold a view on which answer is right, put it in :recommendation. "
                         "See resources/asking/escalation.md.")
                    {:kind :conduct-decision :report report :problems (vec problems)}))
    report))

(defn- enforce-blocker-parts
  "THE OTHER FORCING FUNCTION. A blocker asks a person a question in four parts — the question in
   one sentence, its context, the recommended answer and what happens after — so the card can set
   the question apart from what supports it. A writer that puts all four in :needs produces a
   paragraph nobody can scan; refuse it on write with the fix spelled out, so the agent re-emits
   the halt at once. The message IS the instruction, not a schema dump, because an agent that
   cannot read why it was refused cannot halt cleanly.

   Write-contract only: a blocker recorded before the parts existed is legacy, read by
   `blocker-parts`."
  [report]
  (if-let [problems (seq (blocker-part-problems report))]
    (throw (ex-info
            (str "This blocker is not written in its parts. "
                 (str/join "; " problems)
                 ". If you genuinely hold a view on which answer is right, put it in :recommendation. "
                 "See resources/asking/ask.md.")
            {:kind :blocker :report report :problems (vec problems)}))
    report))

(defn- with-parts-filled
  "`blocker` with a stand-in for each part it leaves out — its question when it asks in neither
   form, its :summary, an :after given as nil, the :question of each of its :questions — and each
   of those numbered by its place. A part that is there with the wrong type is left as it is."
  [{:keys [needs questions summary after] :as blocker}]
  (cond-> blocker
    (nil? summary) (assoc :summary "")
    (nil? after)   (assoc :after "")
    (and (nil? needs) (not (contains? blocker :questions))) (assoc :needs "")
    (vector? questions)
    (assoc :questions
           (vec (map-indexed
                 (fn [i {:keys [id question] :as q}]
                   (if (map? q)
                     (cond-> q
                       (or (nil? id) (string? id)) (assoc :id (str "q" (inc i)))
                       (nil? question)             (assoc :question ""))
                     q))
                 questions)))))

(declare blocker-questions)

(defn- refuse-landing-answer
  "Refuse a `kind` record in which answering a question grants the landing: a blocker or a
   conductor's :escalate with an option whose :grants holds :merge, or a :blocker-answered that
   hands it over. The person lands with the Land button, which is offered
   when the work is ready. Write-contract only: records written before this read as they were."
  [kind report]
  (let [options (case kind
                  :blocker          (mapcat :options (blocker-questions report))
                  :conduct-decision (let [[verb body] (:decision report)]
                                      (when (= :escalate verb) (mapcat :options (blocker-questions body))))
                  :blocker-answered [report]
                  nil)]
    (when (some #{:merge} (mapcat :grants options))
      (throw (ex-info (str "Answering a question never lands the work: leave :merge out of :grants. "
                           "Ask only what must be decided. Once the review and QA pass, nido offers "
                           "the person its Land button.")
                      {:kind kind :report report})))
    report))

(defn- refuse-partless-blocker
  "Refuse a blocker whose only fault under the schema is a part left out or a question misnumbered
   with the instruction its parts carry (`enforce-blocker-parts`). Asked before the schema, which
   would refuse it with a dump that says nothing of what belongs there. One that still fails the
   schema with those parts filled in is malformed in another way, and is the schema's."
  [report]
  (let [valid? (partial m/validate (schema-for :write :blocker))]
    (when (and (map? report)
               (not (valid? report))
               (valid? (with-parts-filled report)))
      (enforce-blocker-parts report))))

(defn ^{:malli/schema [:=> [:cat :EntryKind :LedgerEvent] :LedgerEvent]}
  validate-event
  "THE WRITE CONTRACT. Validate `report` (parsed EDN) against the schema registered
   for entry `kind` — what may be appended today. Returns the report on success;
   throws ex-info carrying a malli :explain on mismatch (the bb task prints it so
   the emitting skill can fix + retry). Throws for an unregistered kind.

   Some kinds carry a rule the schema cannot express — see
   enforce-blocker-options, enforce-blocker-parts and refuse-landing-answer. Those run AFTER the schema, on the write path
   only — but for a blocker with a part left out (refuse-partless-blocker)."
  [kind report]
  (when (= :blocker kind) (refuse-partless-blocker report))
  (when (and (= :triage kind) (contains? report :directions))
    (throw (ex-info (str "A triage report asks :questions now, not one :directions list: write one "
                         "question per independent defect — {:question \"…?\" :context … "
                         ":after … :directions [<the alternatives that fix that "
                         "defect>]}, plus :recommendation only when you genuinely hold a view on which fix is right — "
                         "and :questions [] when you route without directions. See "
                         "the triage-bug skill's report template.")
                    {:kind :triage :report report})))
  (when (= :qa-plan kind)
    (when-let [problems (seq (qa-plan-role-problems report))]
      (throw (ex-info (str "This QA plan does not cast its steps: " (str/join "; " problems)
                           ". Declare :roles [{:id :kind :needs}] — the project's name for each role and the "
                           "state its account must be in — and give every step the :role it is performed as.")
                      {:kind :qa-plan :report report :problems (vec problems)}))))
  (cond-> (refuse-landing-answer kind (validate-against (schema-for :write kind) kind report))
    (= :blocker kind)          (-> enforce-blocker-options enforce-blocker-parts)
    (= :conduct-decision kind) enforce-escalation-parts))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  answerable?
  "True when every one of `directions` has a letter to be answered by — asked of a
   STORED report, whatever era wrote it.

   Deliberately NOT the authoring bound. A rule about what may be appended must
   not decide what an already-written record can be answered by; that conflation
   is what made a tightening reach backwards and leave stored reports with their
   branches described on the card and no button under any of them.

   What it does guard is the one shape that cannot be rendered honestly: branches
   the letters cannot reach at all, where the card would letter some and the
   action bar would answer the same some, leaving the rest described and
   unpickable. Since the alphabet is far longer than anything a question may be
   written with, no report that can be written — and none that has been — falls
   outside it."
  [directions]
  (<= (count directions) (count option-letters)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :map]]}
  triage-questions
  "A triage report's questions, in either era: each {:question <words or nil> :context
   :recommendation :after :directions}. A report written as one flat `:directions` list is one
   question with no words of its own, and one with none asks none.

   THE one reading of a report's questions: no reader takes `:directions` or `:questions` off a
   report itself, so the two eras cannot be told apart anywhere but here."
  [report]
  (cond
    (contains? report :questions) (vec (:questions report))
    (seq (:directions report))    [{:question nil :directions (vec (:directions report))}]
    :else                         []))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :map]]}
  accepted-answers
  "An acceptance's answers, in either era: one {:question? :direction?} per question of the report
   it accepted. A stored single `:direction` is one answer; an acceptance that recorded neither
   answers nothing — the routing accepted, no question asked or none recorded."
  [accepted]
  (cond
    (contains? accepted :answers) (vec (:answers accepted))
    (:direction accepted)         [{:direction (:direction accepted)}]
    :else                         []))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :map]]}
  open-answers
  "The answers of an acceptance that chose nothing: one per question of `report`, each left open
   and carrying the question's words when it has any. What every acceptance written without a
   gate's choices records, so a reader tells \"left open\" from \"never asked\" by the count."
  [report]
  (mapv (fn [{:keys [question]}] (cond-> {} (not (str/blank? question)) (assoc :question question)))
        (triage-questions report)))

(def legacy-blocker-question
  "The question line of a blocker written before its parts were separated, whose :needs holds the
   whole of what it says and is read as body text."
  "This work is waiting on your answer.")

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :map]}
  blocker-parts
  "A blocker's question in its parts, in either era: {:question :context [strings]
   :recommendation? :after?}. A blocker written with :after gives its :needs as the one-sentence
   question; one written before is legacy — asked under `legacy-blocker-question`, its :needs
   leading the context, because a paragraph set as a heading cannot be scanned. A :summary that
   only says where the blocker came from is no context and is dropped."
  [{:keys [needs summary recommendation after]}]
  (let [ctx (when-not (or (str/blank? summary) (provenance-only? summary)) summary)]
    (if (str/blank? after)
      {:question legacy-blocker-question
       :context  (vec (remove str/blank? [needs ctx]))}
      (cond-> {:question (str/trim (str needs)) :context (if ctx [ctx] []) :after after}
        (not (str/blank? recommendation)) (assoc :recommendation recommendation)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :map]]}
  blocker-questions
  "What a blocker — or a conductor's :escalate body, which asks in the same forms — asks, in
   either form and era, as one part per question {:id :question :context [strings]
   :recommendation? :options [branches]}. One asking in :needs is one question, q1, read through
   `blocker-parts` (an :after it carries rides along); one asking in :questions is each of them,
   trimmed, the blocker's :summary leading the first one's context and its :after left on the
   blocker, since it follows every answer.

   THE one reading of a blocker's questions: nothing outside the write contract takes :needs or
   :questions off a blocker or an escalation to show, compare or match what it asks."
  [{:keys [questions summary options] :as blocker}]
  (if (seq questions)
    (let [shared (when-not (or (str/blank? summary) (provenance-only? summary)) summary)]
      (vec (map-indexed
            (fn [i {:keys [id question context recommendation] q-options :options}]
              (cond-> {:id       id
                       :question (str/trim (str question))
                       :context  (vec (remove str/blank? [(when (zero? i) shared) context]))
                       :options  (vec q-options)}
                (not (str/blank? recommendation)) (assoc :recommendation recommendation)))
            questions)))
    (if blocker
      [(assoc (blocker-parts blocker) :id "q1" :options (vec options))]
      [])))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :string]]}
  asked-questions
  "The words of each question a blocker or an :escalate body asks, trimmed, in order — what two
   asks are compared by. One written before its parts were separated asks no question of its own,
   so its :needs, the first of its context, stands for it."
  [blocker]
  (mapv (fn [{:keys [question context]}]
          (str/trim (str (if (= legacy-blocker-question question) (first context) question))))
        (blocker-questions blocker)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :string]}
  blocker-question-text
  "What a blocker asks, for a heading or an index line: its one question, or its first of several
   followed by how many more (`asked-questions`)."
  [blocker]
  (let [[q & more] (asked-questions blocker)]
    (str q (when (seq more) (str " (+" (count more) " more)")))))

(defn ^{:malli/schema [:=> [:cat :EntryKind :any] :LedgerEvent]}
  parse-event
  "THE READ CONTRACT. Like validate-event, but accepts anything that was
   legitimately writable when it was written (read-schemas), not only what is
   writable now.

   Every reader must use this rather than validate-event. Both readers validate
   on read and SWALLOW the failure — ws/latest-entry returns nil, work/entry->report
   degrades to raw markdown — so tightening a write schema without widening the
   read one does not surface as an error anywhere. It deletes history from the
   panes and from the review warden, silently, which is the failure mode the
   ledger's immutability is supposed to rule out."
  [kind report]
  (validate-against (schema-for :read kind) kind report))

(defn ^{:malli/schema [:=> [:cat :LedgerEvent] :LedgerEvent]}
  validate
  "Backward-compatible triage validator — delegates to (validate-event :triage report)."
  [report]
  (validate-event :triage report))

(defn ^{:malli/schema [:=> [:cat :EntryKind :string] [:tuple :string :string]]}
  entry-payload
  "For a ledger append: given an entry `kind` and raw `content` string, return
   [ext payload]. A registered (typed) kind parses `content` as EDN, validates it
   (throws ex-info with :explain on mismatch), and returns [\"edn\" <pprinted report>].
   Any other kind returns [\"md\" content] verbatim."
  [kind content]
  (if (event-schemas kind)
    (let [report (validate-event kind (edn/read-string content))]
      ["edn" (with-out-str (pprint/pprint report))])
    ["md" content]))

(def ^:private owner-display
  {:ataberk "Ataberk" :eric "Eric" :jaap "Jaap"})

(defn- triage->markdown [{:keys [title determination summary confidence
                                 routing design-frame notion-writes trail] :as report}]
  (str/join
   "\n"
   (concat
    [(str "# Triage: " title)
     (str "**Determination:** " (name determination)
          "  ·  **Confidence:** " (name (:level confidence)) " — " (:reason confidence))]
    (when routing
      [(str "**Routing:** " (owner-display (:owner routing) (name (:owner routing)))
            " · " (:app-domain routing) " · " (name (:depth routing)))])
    ["" summary ""]
    (when-let [{:keys [defect-layer governing violated note]} design-frame]
      (concat
       ["## Design frame"
        (str "**Defect layer:** " (name defect-layer)
             (when note (str " — " note)))]
       (when (seq governing)
         [(str "Governed by: " (str/join ", " governing))])
       (when (seq violated)
         (cons "Violates:"
               (for [{:keys [rule source evidence]} violated]
                 (str "- " rule " (" source ") — `" evidence "`"))))
       [""]))
    (mapcat (fn [{:keys [question context recommendation after directions]}]
              (concat
               [(str "## " (or question "Solution directions"))]
               (remove str/blank? [context])
               (for [[i {:keys [label shape effort confidence]}] (map-indexed vector directions)]
                 (str "- " (option-letter i) ". **" label "** — " shape ". Effort: " (name effort)
                      ". Confidence: " (name (:level confidence)) " — " (:reason confidence)))
               (when-not (str/blank? recommendation) [(str "_Recommended:_ " recommendation)])
               (when-not (str/blank? after) [(str "_Once answered:_ " after)])
               [""]))
            (triage-questions report))
    (when notion-writes
      (remove nil?
              ["" "## Proposed Notion writes (on `apply`)"
               (str "- Type: " (or (:type notion-writes) "unchanged"))
               (str "- Effort: " (name (:effort notion-writes)))
               (when-let [[from to] (:status-transition notion-writes)]
                 (str "- Status: `" from "` → `" to "`"))
               (str "- Title: " (:title notion-writes))]))
    ["" "## Investigation trail"]
    (for [{:keys [ref note]} trail]
      (str "- `" ref "` — " note)))))

(defn- first-line
  "First non-blank, trimmed line of `s`, or nil."
  [s]
  (some->> (some-> s str/split-lines) (map str/trim) (some not-empty)))

(defn- health->markdown
  "Health grouped by axis, design first. The axis is the routing signal, so it is
   the heading rather than a suffix — a reader scanning for what threatens the
   change should not have to read every line to find the ones that do."
  [health]
  (mapcat (fn [[axis label]]
            (when-let [items (seq (filter #(= axis (:axis %)) health))]
              (cons (str "\n### " label)
                    (for [{:keys [id observation evidence invisibly-incomplete? about]} items]
                      (str "- `" id "` " observation
                           (when (seq about)
                             (str " *(about " (str/join ", " (map #(str "`" % "`") about)) ")*"))
                           " — " (str/join ", " (map #(str "`" % "`") evidence))
                           (when invisibly-incomplete?
                             "\n  - invisibly incomplete: deferring this leaves the branch untrue"))))))
          [[:design "Design health"] [:implementation "Implementation health"]]))

(defn- intent->markdown
  [{:keys [goal done-when context]}]
  (str/join
   "\n"
   (concat
    ["# Intent — what this is for" "" goal "" "## Done when"]
    (for [d done-when] (str "- " d))
    (when context ["\n## Context" context]))))

(defn- fork->markdown
  [{{:keys [ws-id baseline design]} :parent}]
  (str "# Fork — where this unit came from\n\n"
       "Forked from workstream " ws-id
       (when baseline (str ", at its baseline (entry " (:seq baseline) ")"))
       (if baseline " and" ", at") " its design (entry " (:seq design) ")."))

(defn- readings->markdown
  [readings]
  (apply str (for [{:keys [lens verdict because]} readings]
               (str "\n  - " (namespace lens) "/" (name lens)
                    " → **" (name verdict) "** — " because))))

(defn- model->markdown
  "A model's elements and claims, for a baseline or a design. `holds` is a phased design's map of
   claim id to when it holds; a claim holding at every boundary says nothing."
  [{:keys [elements claims]} holds]
  (concat
   ["## Elements"]
   (for [{:keys [id sort hides interface plays readings read-at]} elements]
     (str "- `" id "` *(" (name sort) ")*"
          (when (seq plays) (str " played by " (str/join ", " (map #(str "`" % "`") plays))))
          (when hides (str " hides " hides))
          (when interface (str "\n  - interface: " interface))
          (readings->markdown readings)
          (when (seq read-at) (str "\n  - " (str/join ", " (map #(str "`" % "`") read-at))))))
   ["" "## Claims"]
   (for [{:keys [id about statement falsified-by evidence readings read-at drift]} claims]
     (str "- `" id "` " statement
          "\n  - about: " (str/join ", " (map #(str "`" % "`") about))
          (when falsified-by (str "\n  - falsified by: " falsified-by))
          "\n  - checked by: " (case (:by evidence)
                                 :round "a round"
                                 :test  (str "tests " (str/join ", " (map #(str "`" % "`") (:tests evidence))))
                                 :law   (str "law `" (:law evidence) "`"))
          (when (= :on-completion (get holds id))
            "\n  - holds on completion — not at every phase boundary")
          (readings->markdown readings)
          (when (seq read-at) (str "\n  - " (str/join ", " (map #(str "`" % "`") read-at))))
          (when drift (str "\n  - drift from the stance: " drift))))))

(defn- strata->markdown
  "The strata a record names, floor first. Present only on a record that names them — possibly
   none — so an empty vector says something a missing one does not."
  [strata none]
  (str "**Strata:** " (if (seq strata) (str/join " → " (map #(str "`" % "`") strata)) none)))

(defn- baseline->markdown
  [{:keys [area bounded-by shape modules composition load-bearing extension-points
           health governing drift read unknowns model strata]}]
  (str/join
   "\n"
   (concat
    ["# Baseline — the current design"
     (str "**Area:** " area)
     (str "*Bounded by: " bounded-by "*")]
    (when (seq governing)
      [(str "**Governed by:** " (str/join ", " governing))])
    (when strata [(strata->markdown strata "none declared within its bound")])
    ["" "## Shape" shape ""]
    (when model (model->markdown model nil))
    (when (seq modules)
      (cons "## Modules — what each one hides"
            (for [{:keys [module hides interface readings]} modules]
              (str "- **" module "** hides " hides
                   "\n  - interface: " interface
                   (apply str (for [{:keys [lens verdict because]} readings]
                                (str "\n  - " (namespace lens) "/" (name lens)
                                     " → **" (name verdict) "** — " because)))))))
    (when composition
      ["" "## Composition — how they produce the behaviour" composition])
    ;; Only the survey shape carries load-bearing properties; a model states them as claims.
    (when (seq load-bearing)
      (concat
       ["" "## Load-bearing — what breaks if you violate it"]
       (for [{:keys [property falsified-by readings evidence] lb-drift :drift} load-bearing]
         (str "- " property
              (when falsified-by (str "\n  - falsified by: " falsified-by))
              (readings->markdown readings)
              (when (seq evidence)
                (str "\n  - " (str/join ", " (map #(str "`" % "`") evidence))))
              (when lb-drift (str "\n  - drift from the stance: " lb-drift))))))
    (when (seq extension-points)
      (cons "\n## Extension points — where the design already admits change"
            (for [{:keys [at how]} extension-points]
              (str "- " at " — " how))))
    (when (seq health)
      (cons "\n## Health — what the baseline ran into" (health->markdown health)))
    (when (seq drift)
      (cons "\n## Drift from the stance" (for [d drift] (str "- " d))))
    (when (seq unknowns)
      (cons "\n## Not determined" (for [u unknowns] (str "- " u))))
    ["\n## Read" (str/join ", " (map #(str "`" % "`") read))])))

(defn- baseline-relation->markdown
  ;; :seq is bound as entry-seq — {:keys [seq ...]} would shadow clojure.core/seq
  ;; and the next line calls it.
  [{:keys [relation at breaks note] entry-seq :seq}]
  (str "**Against the baseline:** " (name relation) " (entry " entry-seq ")"
       (when at (str " — at: " at))
       (when (seq breaks)
         (str "\n> Breaks: " (str/join "; " breaks)))
       (when note (str "\n> " note))))

(defn- phases->markdown
  "A phase plan's section, or nil for none."
  [phases]
  (when (seq phases)
    (cons "\n## Phases"
          (map-indexed
           (fn [i {:keys [claim habitable exit undo]}]
             (str (inc i) ". " claim
                  "\n   - live meanwhile: " habitable
                  "\n   - exit (" (name (:kind exit)) "): " (:criterion exit)
                  "\n   - undo: " (case (:how undo)
                                     :revert  (str "revert — " (:by undo))
                                     :forward (str "forward only — " (:by undo))
                                     :none    (str "**point of no return** — " (:why undo)))))
           phases))))

(defn- envisioned->markdown
  "An envisioned design: what it is for and what it supersedes or merges, its summary, the
   namespaces it touches, what each element serves and the argument for it, the delta it lays over
   the project's design, when each claim holds through its phase plan, and what it rejected and
   left open. Its claims' statements live in the project's design, so they are named, not stated."
  [{:keys [intent supersedes merges summary scope serves argue design holds phases rejected open
           effort]}]
  (str/join
   "\n"
   (concat
    ["# Design (envisioned)"
     (str "**For:** entry " (:seq intent) (when effort (str "  ·  **Effort:** " (name effort))))]
    (when supersedes [(str "*Supersedes entry " (:seq supersedes) " — " (:why supersedes) "*")])
    (when merges [(str "*Merges " (:ws-id merges) "'s design at entry " (get-in merges [:design :seq]) "*")])
    ["" summary "" "## Scope"]
    (for [n scope] (str "- `" n "`"))
    ["" "## Serves"]
    (for [[e parts] (sort-by key serves)]
      (str "- `" e "` — Done-when part" (when (next parts) "s") " " (str/join ", " parts)))
    ["" "## Argued"]
    (for [{:keys [element part premises because]} argue]
      (str "- `" element "` meets part " part " on "
           (if (seq premises) (str/join ", " (map #(str "`" % "`") premises)) "no claim")
           " — " because
           (when-let [h (seq (keep #(when (= :on-completion (get holds %)) %) premises))]
             (str " *(holds on completion: " (str/join ", " h) ")*"))))
    (when (seq (:elements design))
      (cons "\n## Elements this design gives"
            (for [[n e] (sort-by key (:elements design))]
              (if e (str "- `" n "` — " (:doc e)) (str "- `" n "` — *removed*")))))
    (when (seq (:claims design))
      (cons "\n## Claims this design gives"
            (for [[n c] (sort-by key (:claims design))]
              (if c
                (str "- `" n "` (owner `" (:owner c) "`) — " (:doc c)
                     (when (= :on-completion (get holds n)) " *(holds on completion)*"))
                (str "- `" n "` — *removed*")))))
    (phases->markdown phases)
    (when (seq rejected)
      (cons "\n## Rejected"
            (for [{:keys [alternative why-not]} rejected]
              (str "- **" alternative "** — " why-not))))
    (when (seq open)
      (cons "\n## Open" (for [o open] (str "- " o)))))))

(defn- design->markdown
  [{:keys [summary shape invariants standing baseline intent assumes routes
           rejected layers phases seams open supersedes effort model holds strata]}]
  (str/join
   "\n"
   (concat
    ["# Design"
     (str "**Stance:** " (name (:relation standing))
          (when-let [ps (seq (:principles standing))]
            (str " — " (str/join ", " ps)))
          "  ·  **Effort:** " (name effort))]
    (when-let [n (:note standing)] [(str "> " n)])
    (when baseline [(baseline-relation->markdown baseline)])
    (when intent [(str "**For:** entry " (:seq intent))])
    (when strata [(strata->markdown strata "touches no declared stratum")])
    (when supersedes
      [(str "*Supersedes entry " (:seq supersedes) " — " (:why supersedes) "*")])
    ["" summary "" "## Shape" shape ""]
    ;; A design in the shared model states its invariants as claims; the shape it replaces
    ;; carries them as a list.
    (if model
      (model->markdown model holds)
      (cons "## Invariants"
            (for [i invariants]
              (let [{t :invariant h :holds} (invariant i)]
                (str "- " t
                     (when (= :on-completion h)
                       " *(holds on completion — not at every phase boundary)*"))))))
    (phases->markdown phases)
    (when (seq assumes)
      (cons "\n## Assumes — the current design, as inferred"
            (for [{:keys [about read drift]} assumes]
              (str "- " about
                   (when (seq read)
                     (str " — read: " (str/join ", " (map #(str "`" % "`") read))))
                   (when drift (str "\n  - drift from the stance: " drift))))))
    (when (seq routes)
      (cons "\n## Routed from the baseline's health"
            (for [{:keys [health-id to why ref]} routes]
              (str "- `" health-id "` → **" (name to) "**"
                   (when why (str " — " why))
                   (when ref (str " (" ref ")"))))))
    (when (seq rejected)
      (cons "\n## Rejected"
            (for [{:keys [alternative why-not]} rejected]
              (str "- **" alternative "** — " why-not))))
    (when (seq layers)
      (cons "\n## Intended layers"
            (map-indexed (fn [i {:keys [claim mode]}]
                           (str (inc i) ". " claim " *(" (name mode) ")*"))
                         layers)))
    (when (seq seams)
      (cons "\n## Seams"
            (for [{:keys [what visible-how] :as seam} seams]
              (str "- " what " — visible as: " visible-how
                   (when-let [c (seam-closure seam)] (str "; " c))))))
    (when (seq open)
      (cons "\n## Open" (for [o open] (str "- " o)))))))

(defn- plan->markdown [{:keys [summary direction effort steps]}]
  (str/join "\n"
    (concat
     ["# Implementation plan"
      (str "**Direction:** " direction "  ·  **Effort:** " (name effort))
      "" summary]
     (when (seq steps) (concat ["" "## Steps"] (for [s steps] (str "- " s)))))))

(defn- completed->markdown [{:keys [summary artifacts design-delta open]}]
  (str/join "\n"
    (concat
     ["# Implementation completed" "" summary "" "## Artifacts"]
     (for [{:keys [kind ref url]} artifacts]
       (str "- " (name kind) " `" ref "`" (when url (str " — " url))))
     (when design-delta
       (let [{:keys [held? deviations note]} design-delta]
         (concat
          ["" (str "## Design " (if held? "held" "did NOT hold"))]
          (when note [note])
          (when (seq deviations)
            (cons "Deviations from the record:"
                  (for [d deviations] (str "- " d)))))))
     (when (seq open) (concat ["" "## Still open"] (for [o open] (str "- " o)))))))

(defn- options->markdown
  "A question's branches as lettered paragraphs, the recommended one marked."
  [options]
  (map-indexed
   (fn [i {:keys [label consequence recommended?] :as opt}]
     (str/join "\n"
       (remove nil?
         [(str "**" (option-letter i) " — " label "**"
               (when recommended? "  · recommended"))
          (:summary opt)
          (when consequence (str "_" consequence "_"))
          ""])))
   options))

(defn- blocker->markdown [{:keys [summary recommendation after tried options] :as blocker}]
  (let [asked (blocker-questions blocker)]
    (str/join "\n"
      (concat
       (if (next asked)
         (cons (str "# Blocker" "\n\n" summary)
               (for [{:keys [id question context recommendation options]} asked
                     :let [own (if (= id "q1") (rest context) context)]]
                 (str/join "\n"
                   (concat
                    ["" (str "## " (str/upper-case id) " — " question)]
                    (when (seq own) (cons "" own))
                    (when-not (str/blank? recommendation) ["" (str "_Recommended:_ " recommendation)])
                    (when (seq options) (cons "" (options->markdown options)))))))
         (concat
          ["# Blocker" "" summary "" "## Needs" (blocker-question-text blocker)]
          (when-not (str/blank? recommendation) ["" "## Recommended" recommendation])))
       (when-not (str/blank? after) ["" "## Once answered" after])
       ;; Before the options, because it is context for the choice rather than a
       ;; footnote to it — the same reason a design decision prints its trajectory
       ;; above its ask. A reader who has already been asked the question is
       ;; answering it.
       (when (seq tried)
         (cons "\n## Already tried"
               (map (fn [{:keys [stage outcome rounds detail]}]
                      (str "- **" (name stage) "** → `" (name outcome) "`"
                           (when rounds (str " after " rounds " round"
                                             (when (not= 1 rounds) "s")))
                           (when detail (str " — " detail))))
                    tried)))
       (when (seq options)
         (cons "\n## Options" (options->markdown options)))))))

(defn- blocker-answered->markdown [{:keys [blocker-seq letter label summary resumed answers]}]
  (str/join "\n"
    (remove nil?
      (concat
       [(if letter (str "# Answered: " letter " — " label) "# Answered")
        (str "_answers the blocker at entry " blocker-seq
             (if resumed (str "; resumed " resumed) "; no session was live to resume")
             "_")
        ""]
       (if (seq answers)
         (for [{:keys [question-id letter label summary]} answers]
           (str "- **" (str/upper-case question-id) "** — "
                (cond letter  (str letter " — " label (when summary (str ": " summary)))
                      summary summary
                      :else   "_left open_")))
         [summary])))))

(defn- grant->markdown [{:keys [grants words session]}]
  (str/join "\n"
    (remove nil?
      [(str "# Granted: " (str/join ", " (map name grants)))
       (when session (str "_through the chat, " session "_"))
       "" words])))

(defn- triage-accepted->markdown [{:keys [triage-seq] :as accepted}]
  (let [answers (accepted-answers accepted)
        chosen  (filter :direction answers)]
    (str/join "\n"
      (concat
       [(cond
          (empty? chosen)        "# Accepted: no direction chosen"
          (= 1 (count answers))  (let [d (:direction (first chosen))]
                                   (str "# Accepted: direction " (:letter d) " — " (:label d)))
          :else                  (str "# Accepted: " (count chosen) " of " (count answers)
                                      " questions answered"))
        (str "_accepts the triage report at entry " triage-seq
             (when (empty? chosen) "; the implementation direction is left open") "_")]
       (when (or (> (count answers) 1) (seq chosen))
         (cons ""
               (for [{:keys [question direction]} answers]
                 (str "- " (when question (str question " — "))
                      (if direction
                        (str "**" (:letter direction) ". " (:label direction) "** ("
                             (effort-label (:effort direction)) "): " (:shape direction))
                        "left open")))))))))

(defn- pr-opened->markdown [{:keys [url title summary]}]
  (str/join "\n"
    (remove nil? ["# PR opened" (str "**" title "** — " url) (when summary (str "\n" summary))])))

(defn- by-line [by] (when by (str "_by " (name by) "_")))

(defn- closed->markdown [{:keys [outcome design by note]}]
  (str/join "\n" (remove nil? [(str "# Closed: " (name outcome))
                                (when design (str "_pauses the plan of the design at entry " (:seq design) "_"))
                                (by-line by) note])))

(defn- reopened->markdown [{:keys [stage by note]}]
  (str/join "\n" (remove nil? [(str "# Reopened" (when stage (str " at " (name stage))))
                                (by-line by) note])))

(defn- stage-set->markdown [{:keys [stage by]}]
  (str/join "\n" (remove nil? [(str "# Stage set: " (name stage)) (by-line by)])))

(defn- findings-resolved->markdown [{:keys [round items by]}]
  (str/join "\n" [(str "# Findings resolved (round " round ")")
                   (str "Resolved by " by ": " (str/join ", " items))]))

(defn- scratch->markdown [{:keys [session]}]
  (str "# One-off" (when session (str " for session " session))))

(defn- deactivated->markdown [{:keys [session note]}]
  (str/join "\n" (remove nil? ["# Pipeline deactivated by a person"
                               (when session (str "_from session " session "_"))
                               note])))

(defn- activated->markdown [{:keys [session note]}]
  (str/join "\n" (remove nil? ["# Pipeline activated by a person"
                               (when session (str "_from session " session "_"))
                               note])))

(defn- notion-status->markdown [{:keys [page-id status by]}]
  (str/join "\n" (remove nil? [(str "# Notion status: " (or status "none")) (str "_page " page-id "_")
                                (when by (str "_observed by " (name by) "_"))])))

(defn- layer-completed->markdown [{:keys [design layer of seat bookmark commit]}]
  (str/join "\n" (remove nil? [(str "# Layer " layer "/" of (when seat (str " of seat `" seat "`")) " done")
                                (str "_under the design at entry " (:seq design) "_")
                                (when (or bookmark commit)
                                  (str/join " · " (remove nil? [(when bookmark (str "`" bookmark "`")) commit])))])))

(defn- landing-step-words
  "One landing step as a line: what was observed, of which PR."
  [{:keys [step pr via words reason commit flaky during]}]
  (case step
    :landed    (str "Landed `" (subs commit 0 (min 12 (count commit))) "`"
                    (when (seq flaky)
                      (str ", these passing only when run again: "
                           (str/join ", " (map #(str (:ns %) "/" (:test %)) flaky)))))
    :interrupted   (str (if (= :prepare during) "Preparing the landing" "The landing")
                        " was interrupted, with no answer about the change: " words)
    :prepare-again (str "The check no longer cleared it, so the change is prepared again: " words)
    :submitted (str "Submitted `" pr "`" (case via :auto " for auto-merge" :queue " to its merge queue"
                                              :squash ", squash-merged" ""))
    :refused   (str "Landing" (when pr (str " `" pr "`")) " refused: " words)
    :queued    (str "`" pr "` queued to merge")
    :ejected   (str "`" pr "` ejected from the merge queue" (when reason (str " (" reason ")")))
    :renewed   "The person pressed Try again: their Land stands, and nido lands it again"
    (str (some-> step name) " `" pr "`")))

(defn- landing->markdown [{:keys [event-at] :as report}]
  (str/join "\n" (remove nil? ["# Landing" (landing-step-words report)
                                (when event-at (str "GitHub: " event-at))])))

(defn- merged->markdown [{:keys [pr commit url title merged-at]}]
  (str/join "\n"
    (remove nil? ["# Merged"
                  (str "**" title "** — " url)
                  (str "`" (or pr commit) "`" (when merged-at (str " · " merged-at)))])))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  writer->text
  "Who wrote an entry (a Writer), in words: its seat, the conductor, a session, or a person."
  [{:keys [as seat session]}]
  (case as
    :seat      (str "seat `" seat "` (" session ")")
    :conductor (str "the conductor (" session ")")
    :session   (str "session " session)
    :person    "a person"))

(defn- addressee->text [to]
  (cond (= :conductor to) "the conductor"
        (int? to)         (str "the whole seat of generation " to)
        :else             (str "seat `" to "`")))

(defn- ids->text [ids] (str/join ", " (map #(str "`" % "`") ids)))

(defn- generation->markdown [{:keys [recut words ids base-rev falsified tensions]}]
  (str/join "\n"
    (concat ["# Generation opened"
             ""
             (str "From the re-cut at entry " (:seq recut) ", on `" base-rev "`.")
             ""
             words
             ""
             (str "**Generation-defining** — " (ids->text ids))]
            (when (seq falsified)
              (concat ["" "## Falsified"] (map #(str "- `" (:claim %) "` — " (:by %)) falsified)))
            (when (seq tensions)
              (concat ["" "## Tensions that caused it"]
                      (map #(str "- " (writer->text (:by %)) " to " (addressee->text (:to %))
                                 " on " (ids->text (:about %)) ": " (:statement %))
                           tensions))))))

(defn- recut->markdown [{:keys [by ids why tensions]}]
  (str/join "\n"
    (remove nil? ["# Re-cut proposed"
                  ""
                  (str "_by " (writer->text by) "_")
                  ""
                  why
                  ""
                  (str "**Generation-defining** — " (ids->text ids))
                  (when (seq tensions)
                    (str "\nRaised from the tensions at entries "
                         (str/join ", " (map :seq tensions)) "."))])))

(defn- tension->markdown [{:keys [by to about statement]}]
  (str/join "\n" ["# Tension"
                  ""
                  (str "_" (writer->text by) " to " (addressee->text to) ", on " (ids->text about) "_")
                  ""
                  statement]))

(defn- accord->markdown [{:keys [by tension terms]}]
  (str/join "\n" ["# Accord"
                  ""
                  (str "_" (writer->text by) " settles the tension at entry " (:seq tension) "_")
                  ""
                  terms]))

(defn- withdrawal->markdown [{:keys [by tension note]}]
  (str/join "\n" (remove nil? ["# Tension withdrawn"
                                ""
                                (str "_" (writer->text by) " withdraws the tension at entry "
                                     (:seq tension) "_")
                                (when note (str "\n" note))])))

(defn- conduct-decision->markdown [{:keys [hand-back position by decision parked]}]
  (let [[verb body] decision]
    (str/join "\n"
              (remove nil?
               (concat [(case verb
                          :instruct "# Conductor instructs"
                          :covered  "# Hand-back covered"
                          :hold     "# Conductor holds"
                          "# Conductor escalates")
                        ""
                        (str "_" (if (= :nido by) "nido, for a conductor turn that reached no decision"
                                     "the conductor")
                             " · hand-back `" hand-back "` · at " (name position) "_")
                        ""]
                       (case verb
                         :instruct (map #(str "- **" (addressee->text (:seat %)) "** — " (:text %)) body)
                         :covered  [(str "The later hand-back `" (:by body)
                                         "` supersedes this one; nothing is asked.")]
                         :hold     [(str "Nothing is sent: the workstream waits on the blocker at entry "
                                         (:blocker body) ".")]
                         [(let [qs (blocker-questions body)]
                            (if (next qs)
                              (str/join "\n" (for [{:keys [id question]} qs]
                                               (str "**" (str/upper-case id) "** — " question)))
                              (str "**Needs** — " (blocker-question-text body))))
                          (when parked (str "\nParked on the blocker at entry " (:seq parked) "."))]))))))

(defn- phase-gate->markdown [{:keys [design opens evidence]}]
  (str/join "\n" ["# Phase gate met"
                  ""
                  (str "Opens **" opens "** — under the design at entry " (:seq design) ".")
                  ""
                  (str "**Evidence** — " evidence)]))

(defn- sent-back->markdown [{:keys [words from]}]
  (str/join "\n" ["# Sent back for rework"
                  ""
                  (str "From **" (name from) "**, in the person's words:")
                  ""
                  (str "> " (str/replace words "\n" "\n> "))]))

(defn- ship-submitted->markdown [{:keys [session]}]
  (str/join "\n" ["# Ship submitted" "" (str "`" session "` handed to the merge lane.")]))

(defn- review-findings->markdown
  "One of the review entry's two finding lists. The disposition leads because it
   is what tells the reader which list they are in even when the two are read
   apart, and `because` is the warden's own words on the ruling.

   `_(repaired, unverified)_` marks the one row that asks the opposite thing of
   a reader: a repair for it is already in the branch and nothing checked it, so
   it wants reading rather than doing.

   `_(carried from the previous run)_` marks a row this run did not raise. Its
   reviewer was handed the finding and reported nothing, so the row is a
   previous run's ruling standing unanswered rather than a fresh reading — which
   is the difference between two people having seen the defect and one having
   seen it twice."
  [heading findings]
  (str "\n## " heading "\n"
       (str/join "\n"
                 (for [{:keys [title where disposition because handed inherited]} findings]
                   (str "- " (when disposition (str "**" (name disposition) "** — "))
                        title
                        (when where (str "  `" where "`"))
                        (when handed "  _(repaired, unverified)_")
                        (when inherited "  _(carried from the previous run)_")
                        (when because (str "\n  - " because)))))))

(defn- loop-report-command
  "The command printing the report of the loop an entry names — by :run-id, or, for an entry from
   before entries named their loop, the run id in its :report-path's name — or nil. A reader is
   pointed at the loop's stream in the core, never at a file."
  [run-id report-path]
  (when-let [id (or (some-> run-id str not-empty)
                    (some->> report-path str (re-find #"/runs/([^/]+)/report\.json$") second))]
    (str "bb nido:runs:show " id " :json true")))

(defn- fabric-review->markdown
  [{:keys [status base rounds at-stake live unaccounted agent fixer person judged dropped error run-id
           pre-existing pre-existing-at checks]}]
  (str/join "\n"
    (remove nil?
      [(str "# Implementation review: " (name status))
       (str "Against `" (subs base 0 (min 12 (count base))) "`, " rounds " reading" (when (not= 1 rounds) "s")
            ": " (count at-stake) " claim" (when (not= 1 (count at-stake)) "s") " at stake, "
            (count live) " live, " judged " judgement" (when (not= 1 judged) "s") " recorded"
            (when (pos? dropped) (str ", " dropped " defect" (when (not= 1 dropped) "s")
                                      " out of the design's scope")) ".")
       (when error (str "\n" error))
       (when (seq checks)
         (str "\n## Standing checks\n"
              (str/join "\n" (for [{:keys [id holds? reason]} checks]
                               (str "- " (if holds? "holds" "**fails**") " — " id
                                    (when-not holds? (str "\n  - " reason)))))))
       (when pre-existing
         (str "\n" pre-existing " claim" (when (not= 1 pre-existing) "s")
              " at stake fail on main too — main's, owed by nobody here: `" pre-existing-at "`"))
       (when (seq fixer) (str "\n## Broken, for the fixer\n" (str/join "\n" (map #(str "- `" % "`") fixer))))
       (when (seq agent)
         (str "\n## Owed by the workstream's agent\n"
              (str/join "\n" (for [{:keys [id why because statement where]} agent]
                               (str "- **" (name why) "** `" id "`"
                                    (when statement (str " — " statement))
                                    (when where (str "  `" where "`"))
                                    (when because (str "\n  - " because)))))))
       (when (seq unaccounted)
         (str "\n## Public functions the design does not account for\n"
              (str/join "\n" (map #(str "- `" % "`") unaccounted))))
       (when (seq person)
         (str "\n## Assumptions for the person to accept or reject\n"
              (str/join "\n" (map #(str "- `" % "`") person))))
       (when (seq at-stake)
         (str "\n## At stake\n" (str/join "\n" (for [c at-stake]
                                                  (str "- `" c "`" (when (some #{c} live) " — live"))))))
       (when run-id (str "\nRun `" run-id "`."))])))

(defn- review->markdown [{:keys [status base base-rev rounds findings-fixed
                                 fix-attempts defects-settled defects-introduced
                                 findings-remaining findings-kept remaining-handed
                                 remaining-parked targets-reviewed targets-skipped
                                 run-id report-path
                                 summary open kept conflicted drift reshaped
                                 rolled-back launch-failed standing errored
                                 stratum-undeclared]}]
  (str/join "\n"
    (remove nil?
      [(str "# Review: " (name status))
       ;; What the run REMOVED leads, and what it dispatched follows in
       ;; parentheses, because they are different sizes and the first is the one
       ;; a reader takes "fixed" to mean. An entry written before the rename has
       ;; only the dispatch count, under the name that overstated it, and renders
       ;; as that alone — inventing a settled count for it would be this renderer
       ;; asserting something the record does not say.
       ;;
       ;; `:findings-remaining` overlaps the dispatch count — a repair landed in
       ;; the final round is dispatched AND still owed, because nothing re-read
       ;; the layer — and a reader given only the pair reads them as a partition.
       ;;
       ;; The remainder is then split by what it wants: a parked finding is
       ;; waiting on a decision only a human can make, a handed one is waiting
       ;; to be checked, and whatever is left is work the run was cut off
       ;; before it reached. One number for all three is what let a run report
       ;; the question it had stopped for as though it were unfinished work.
       (str (if fix-attempts
              (str defects-settled " defect" (when (not= 1 defects-settled) "s")
                   " settled ("
                   (when (pos? (or defects-introduced 0))
                     (str defects-introduced " made by the loop's own repairs; "))
                   fix-attempts " repair"
                   (when (not= 1 fix-attempts) "s") " dispatched)")
              (str findings-fixed " dispatched"))
            "  ·  " findings-remaining " remaining"
            (let [split (remove nil?
                                [(when (pos? (or remaining-parked 0))
                                   (str remaining-parked " waiting on you"))
                                 (when (pos? (or remaining-handed 0))
                                   (str remaining-handed " already repaired, unverified"))])]
              (when (seq split) (str " (" (str/join "; " split) ")")))
            ;; Its own count rather than part of the remainder: these were
            ;; decided, so nobody is waiting on them, and a reader sent to look
            ;; at one finds a question already answered.
            (when (pos? (or findings-kept 0))
              (str "  ·  " findings-kept " kept"))
            "  ·  " rounds " rounds")
       ;; What the status above is a status OF. A run that re-read every target
       ;; says so; one that skipped some names how many, because those carry an
       ;; earlier run's verdict rather than this one's.
       (when targets-reviewed
         (str (if (pos? (or targets-skipped 0))
                (str targets-reviewed " of " (+ targets-reviewed targets-skipped)
                     " targets read this run · " targets-skipped
                     " carried from an earlier run")
                (str "all " targets-reviewed " target"
                     (when (not= 1 targets-reviewed) "s") " read this run"))))
       (str "base " base (when base-rev (str "@" base-rev)))
       ;; Directly under the header, because on this status it IS the header's
       ;; content: `workspace-drifted` names a difference between two revisions
       ;; and the entry used to carry neither of them.
       (when drift
         (str (when (:reviewed-at drift) (str "reviewed at " (:reviewed-at drift) " · "))
              "the tree was at " (or (:now drift) "a revision jj would not name")
              " when the repairs were due"
              (when (:recover drift) (str "\n\n" (:recover drift)))))
       ;; Under the header for the reason `drift` is: on a status a throw ended
       ;; the run on, the message is what the status is ABOUT — which step, what
       ;; refused it, and what to run first — and the counts beside it only say
       ;; how far the round had got.
       (when errored
         (str "\nThe " (:phase errored) " phase of round " (:round errored)
              " stopped on an error:\n\n" (:message errored)))
       ;; Above the findings, because it is a fact about the branch rather than
       ;; about the review: whoever reads this next is looking at a stack the
       ;; loop reshaped, and the counts below say nothing about that.
       (when (seq reshaped)
         (str "\n## The loop reshaped the stack\n"
              (str/join "\n"
                        (for [{:keys [round outcome title lower upper file]} reshaped]
                          (str "- **" outcome "** round " round
                               (when (and lower upper) (str "  `" lower "` … `" upper "`"))
                               (when file (str "  `" file "`"))
                               "\n  - " title)))))
       ;; What is still owed, in the entry itself. The counts above say a run
       ;; stopped with something left; only this says what, and recovering it
       ;; otherwise means opening a report.json that the run dir may no longer
       ;; have. A park is the case that matters: the loop has no move for it, so
       ;; the entry is the whole handover to the human who does.
       (when (seq open) (review-findings->markdown "Still open" open))
       ;; The decisions, under their own heading. Under "Still open" they read
       ;; as work outstanding, and left out entirely the entry says nothing was
       ;; agreed at all — and agreeing to ship a known defect is the thing here
       ;; most worth being able to point at later.
       (when (seq kept) (review-findings->markdown "Decided and kept" kept))
       ;; Under the findings and before the machinery, because it is the same
       ;; kind of thing as "Still open" and reaches the reader through no other
       ;; route: nothing raised it, so it is in none of the counts above and in
       ;; none of the lists. The heading says handed to nobody rather than
       ;; open, so a reader does not go looking for the finding behind it.
       (when (seq standing)
         (str "\n## Left standing — open, and handed to nobody\n"
              "The run's last warden knew about these and raised none of them,"
              " so no finding covers them and no count above includes them.\n"
              (str/join "\n"
                        (for [{:keys [what why-no-finding]} standing]
                          (str "- " what
                               (when why-no-finding
                                 (str "\n  - " why-no-finding)))))))
       ;; Under the findings, because this is what explains one of them: a
       ;; repair was written for it and the stack refused it, so the finding is
       ;; open for a reason nothing else in the entry states. The counts read
       ;; identically to a round in which no fixer was ever launched, and the
       ;; layer order is what has to move rather than the code.
       (when (seq rolled-back)
         (str "\n## Repairs the stack refused\n"
              "A fixer wrote each of these and the rebase would not take it, so"
              " it was put back — the branch is exactly what was reviewed and"
              " the findings below them are untouched.\n"
              (str/join "\n"
                        (for [{:keys [layer round commit conflicted handed]} rolled-back]
                          (str "- **" (or layer "the branch") "**"
                               (when round (str " round " round))
                               (when commit (str "  `" commit "`"))
                               (when (seq conflicted)
                                 (str "\n  - conflicted "
                                      (str/join ", " (map #(str "`" % "`") conflicted))))
                               (when (seq handed)
                                 (str "\n  - handed " (str/join ", " handed))))))))
       ;; Beside the refused repairs and for the same reason — it explains why a
       ;; finding above is open — with the opposite reading: there a repair was
       ;; written and refused, here nothing ever read the findings, so they are
       ;; untried rather than resisted.
       (when (seq launch-failed)
         (str "\n## Fixers that never started\n"
              "claude refused each launch before a turn, so no fixer read the"
              " findings it was handed. The err.log for that layer and round, in"
              " the run dir, says why.\n"
              (str/join "\n"
                        (for [{:keys [layer round exit-code handed]} launch-failed]
                          (str "- **" (or layer "the branch") "** round " round
                               (when (some? exit-code) (str "  exit " exit-code))
                               (when (seq handed)
                                 (str "\n  - handed " (str/join ", " handed))))))))
       ;; Above the summary and above the report link, because it is the one
       ;; thing here that must be acted on before anything else is read: the
       ;; branch is holding conflict markers in committed text.
       (when (seq conflicted)
         (str "\n## The stack is conflicted\n"
              "These changes are holding conflict markers in committed text."
              " Resolve them before reviewing again — `jj resolve --list`"
              " will not show them, they are mid-stack.\n"
              (str/join "\n" (for [c conflicted] (str "- `" c "`")))))
       (when (seq stratum-undeclared)
         (str "\n## A layer names a stratum the design does not declare\n"
              "Amend the design to declare it, or correct the layer's `Stratum:`."
              " Nothing was reviewed.\n"
              (str/join "\n" (for [{:keys [layer strata]} stratum-undeclared]
                               (str "- **" layer "** — " (str/join ", " strata))))))
       (when summary (str "\n" summary))
       (when-let [c (loop-report-command run-id report-path)] (str "\nfull report → `" c "`"))])))

(defn- record-findings->markdown
  "Findings from a round over a record. What each one CITES leads, because that
   is what makes it a finding rather than an opinion."
  [heading findings]
  (when (seq findings)
    (cons (str "\n## " heading)
          (for [{:keys [cites claim evidence blocks needs]} findings]
            (str "- **" (str/join "; " cites) "** — " claim
                 ;; A gap's whole content is which derivation it blocks and what
                 ;; the baseline would have to say. Both were on the record and
                 ;; neither reached a reader.
                 (when blocks
                   (str "\n  - blocks `" (name blocks) "` — needs " needs))
                 (when (seq evidence)
                   (str "\n  - " (str/join ", " (map #(str "`" % "`") evidence)))))))))

(def verdict-holds
  "The verdicts that say somebody checked this baseline against the code and it
   held. :accurate is the older one — the same answer under the question the
   round asked before it asked about sufficiency. The baseline was still checked,
   and re-checking it under the newer question is the baseline loop's business,
   not a reason to refuse to decide against it.

   Named, and named ONCE, because both readers of it had it as a literal and
   both were era-lagged: the renderer guarded its re-survey note on
   `(not= :accurate verdict)`, so the expected outcome of every run printed
   `Re-survey` beneath it, and the design round's premise gate carried its own
   copy of the same set."
  #{:sufficient :accurate})

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  review-holds?
  "Whether a baseline review says the baseline was checked against the code and held: a verdict in
   `verdict-holds`, over a round that left none of its checks :unruled and none on its first reading
   (:read-once), and that is not the first reading of a record its own run amended
   (:amendment-read-once). A sufficient verdict with a check nobody ruled on is a judge that stopped reading,
   not a baseline that held; one resting on a single confirmation is a sample of it.

   The record-level reading for every reader that asks whether a baseline was verified; the
   verdict alone answers only what the judge SAID."
  [review]
  (boolean (and (verdict-holds (:verdict review))
                (empty? (:unruled review))
                (empty? (:read-once review))
                (not (:amendment-read-once review)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  held-once?
  "Whether a baseline review would hold (`review-holds?`) but for resting on a first reading — of a
   subject (:read-once) or of an amendment its own run made (:amendment-read-once). Every surface
   that names such a review says 'sufficient on one reading — second reading owed', because the
   bare verdict reads as a baseline a design may rest on, and one was written on exactly that."
  [review]
  (boolean (and (verdict-holds (:verdict review))
                (empty? (:unruled review))
                (or (seq (:read-once review)) (:amendment-read-once review)))))

(def ^:private held-once-words " on one reading — second reading owed")

(defn- proceeds-once?
  "Whether a design decision would proceed (`proceeds?`) but for resting on a first reading — of a
   claim it confirmed (:read-once) or of an amendment its own run made (:amendment-read-once). The
   design decision's `held-once?`: such a decision is appended as the reading it is and clears
   nothing, so a surface that names it says so rather than titling it the proceed it is not —
   one was listed plain 'proceed' beside the clearing decision its second reading became."
  [decision]
  (boolean (and (or (seq (:read-once decision)) (:amendment-read-once decision))
                (proceeds? (dissoc decision :read-once :amendment-read-once)))))

(defn- asks-once?
  "Whether a design decision is an :ask resting on a first reading — of a claim it confirmed
   (:read-once) or of an amendment its own run made (:amendment-read-once). Such an ask is read
   again before it reaches anyone, as a held proceed is (`proceeds-once?`), and a surface titling it
   a plain ask shows a person a question nobody has put to them yet."
  [decision]
  (boolean (and (= :ask (:recommend decision))
                (or (seq (:read-once decision)) (:amendment-read-once decision)))))

(def verdict-invalidates
  "The design verdicts that put the design itself in question rather than its
   execution — the two a human has to answer rather than read.

   Named here for the same reason `verdict-holds` is, and it had gone the same
   way: `review.verdict/decision?` carried the set as a literal, and standing
   needed the identical reading to decide whether a design still stands. A second
   copy is a second answer to `did the round invalidate this`, and the two would
   part company the first time a fifth verdict was added.

   Here rather than beside the loop that writes them, because the readers are in
   different bands: Record may not reach Review, and both may reach Report. The
   schema for these verdicts already lives here, which is the same argument one
   level down — what a verdict MEANS belongs with what a verdict IS."
  #{:invalidated :standing-challenged})

(defn ^{:malli/schema [:=> [:cat :keyword] :string]}
  findings-heading
  "What the findings under a verdict ARE. :insufficient does not report claims
   the code refuses — every claim held — so heading them that way tells a reader
   the opposite of what the round found."
  [verdict]
  (case verdict
    :insufficient "Derivations this baseline cannot support"
    :underscoped  "What the bound leaves out"
    "Claims the code does not support"))

(defn ^{:malli/schema [:=> [:cat :any] :string]}
  verdict-needs-heading
  "What a design verdict's `:needs` IS, which the verdict carrying it decides.

   Under :invalidated or :standing-challenged it is a question only a person can
   close, and the gate offers them the branches. Under :sound or :strained it is
   the judge's advice — a landing chore, a record to amend, a question worth
   asking — and nobody is being asked to rule on it. Headed as a decision it
   told a reader to wait for a ruling that was never going to be asked for.

   What no reviewer raised is not here: that is `:unraised`, see
   `UnraisedDefect`, and it has its own heading.

   Shape-agnostic, because both callers render an entry that may have been
   through EDN or JSON."
  [verdict]
  (if (some-> verdict name keyword verdict-invalidates)
    "Needs a decision"
    "Advice — no defect"))

(def unraised-heading
  "The heading over a design verdict's `:unraised`, wherever it is rendered."
  "What no reviewer raised")

(defn- refused-words
  "What a judgement's title adds when its judge was refused reads: the bare verdict reads as a
   judgement over everything it was handed, and this one was not."
  [{:keys [refused-reads]}]
  (when (seq refused-reads)
    (str " — " (count refused-reads) (if (= 1 (count refused-reads)) " read" " reads") " refused")))

(defn- unruled-words
  "What a judgement's title adds when it left subjects without a ruling: titled by its verdict alone,
   a round whose subjects went unruled reads as one that held — 'Baseline review: sufficient' was
   the title of every round of a run that ended :unruled."
  [{:keys [unruled]}]
  (when (seq unruled)
    (str " — " (count unruled) " not ruled on")))

(defn- refused->markdown
  "A judgement's :refused-reads, at the top of its report: each path its judge was refused, so a
   reader weighs every ruling under it knowing what the judge could not open."
  [{:keys [refused-reads]}]
  (when (seq refused-reads)
    (concat ["\n## ⚠ Refused reads — nido did not grant these, so what rests on them went unread"
             (str "A claim left unchecked for it stands only on two earlier independent readings;"
                  " one read once is still owed its second.")]
            (for [path refused-reads] (str "- " path)))))

(defn- ruling->markdown
  "What a judgement left without a confirmation, as lines under their own headings: the checks
   nobody ruled on, the baseline ids no relation ruling covers, and those the judge said it could
   not check. Rendered beside the confirmed list because that list reads as the whole check, and it
   is only the part that held. An id may sit under both of the first two, or under the second and
   as :confirmed or :owed: each heading names the question it is open on. An unruled id the judge
   held clause by clause and called unreadable (:unchecked-over-held) says so, since a bare id there
   reads as a judge that said nothing of it."
  [{:keys [unruled relation-unruled unchecked unchecked-over-held]}]
  (concat
   (when (seq unruled)
     (cons "\n## Not ruled on — neither confirmed nor found against"
           (for [id unruled]
             (str "- " id (when (some #{id} unchecked-over-held)
                            " — every clause held, yet called unchecked for a tool failure")))))
   (when (seq relation-unruled)
     (cons "\n## Relation not ruled on — whether this design stops what the baseline records"
           (for [id relation-unruled] (str "- " id))))
   (when (seq unchecked)
     (cons "\n## Not checkable here"
           (for [{:keys [id reason]} unchecked] (str "- " id " — " reason))))))

(defn- baseline-review->markdown
  [{:keys [verdict baseline-seq reason confirmed findings] :as review}]
  (str/join
   "\n"
   (remove nil?
     (concat
      [(str "# Baseline review: " (name verdict) (when (held-once? review) held-once-words)
            (unruled-words review) (refused-words review))
       (str "of entry " baseline-seq)
       (when-let [n (:carried-from review)]
         (str "carried from the review at entry " n " — no judge ran"))]
      (refused->markdown review)
      ["" reason]
      (when (seq confirmed)
        (cons "\n## Confirmed against the code"
              (for [c confirmed] (str "- " c))))
      (ruling->markdown review)
      (record-findings->markdown (findings-heading verdict) findings)
      (when-not (verdict-holds verdict)
        ["\n> Re-survey — the design may be sound on a bad premise."])))))

(defn- quiet-asks
  "A quiet round's question on the one line its trajectory row has: whitespace run together, and cut
   at 240 characters. The whole of it is in the ask the person reads below, or on the round's entry."
  [asks]
  (let [s (str/replace (str/trim asks) #"\s+" " ")]
    (if (> (count s) 240) (str (subs s 0 240) "…") s)))

(defn- trajectory->markdown
  "How the decision was arrived at, round by round.

   Placed BEFORE the ask, deliberately. A reader who has already been asked the
   question is answering it; this is context for the answer, not a footnote to
   it, and a weakening discovered after you have decided is discovered too late."
  [trajectory]
  (when (seq trajectory)
    (cons "\n## How this was arrived at"
          (for [{:keys [round found amended weakened disputed quiet recommend asks]} trajectory]
            (str "- **round " round "** — "
                 (cond
                   (and quiet (= "ask" recommend))
                   (str "asked" (when-not (str/blank? asks) (str ": " (quiet-asks asks))) "; read again")
                   (and quiet (= "proceed" recommend)) "proceeded; read again"
                   quiet       "would have ended on a first reading; read again"
                   (seq found) (str "found " (str/join ", " found))
                   :else       "nothing left to derive")
                 (when amended "; the record was amended")
                 (when (seq weakened)
                   (str "\n  - ⚠ weakened: " (str/join "; " weakened)))
                 (when (seq disputed)
                   (str "\n  - disputed: " (str/join "; " disputed))))))))

(defn- design-decision->markdown
  [{:keys [recommend design-seq reason checks asks findings trajectory owed] :as decision}]
  (str/join
   "\n"
   (remove nil?
     (concat
      [(str "# Design decision: " (name recommend) (when (proceeds-once? decision) held-once-words)
            (unruled-words decision) (refused-words decision))
       (str "of entry " design-seq)]
      (refused->markdown decision)
      ["" reason
       "\n## Derived — already ruled on, so you do not have to"]
      (for [{:keys [check status held? note]} checks]
        (str "- " (case (or status (if held? :held :broken))
                    :held "✓" :broken "✗" :underivable "—")
             " " (name check) " — " note))
      (record-findings->markdown "What the derivation found" findings)
      (ruling->markdown decision)
      (when (seq owed)
        (cons "\n## Sound commitments the code does not meet yet — owed to the build"
              (for [id owed] (str "- " id))))
      (trajectory->markdown trajectory)
      ["\n## For you to decide" asks]
      (when-let [added (seq (filter (comp (set (:widens decision)) :id) (:questions decision)))]
        (cons (str "\n## Added to the question already standing"
                   (when-let [n (:reasks decision)] (str " since entry " n)))
              (for [{:keys [text]} added] (str "- " text))))
      (when-let [again (seq (filter :repeats (:questions decision)))]
        (cons "\n## Asked again after you answered it"
              (for [{:keys [text repeats]} again]
                (str "- " text " — " (:id repeats) " of entry " (:seq repeats)))))))))

(defn- design-verdict->markdown
  [{:keys [verdict round reason invariants-held invariants-broken invariants-unmet
           invariants-unverified invariants-pending load-bearing-held load-bearing-broken
           findings-classified unraised standing-answered set-aside-ruled pressure off-record needs
           carried-from]}]
  (str/join
   "\n"
   (remove nil?
     (concat
      [(str "# Design verdict: " (name verdict))
       (str "after round " round
            (when carried-from
              (str " · carried from entry " carried-from
                   " — the same tree, not read again")))
       "" reason]
      (when (seq invariants-held)
        (cons "\n## Invariants this round confirmed"
              (for [i invariants-held] (str "- " i))))
      (when (seq invariants-broken)
        (cons "\n## Invariants contradicted"
              (for [{:keys [invariant finding]} invariants-broken]
                (str "- " invariant "\n  - by: " finding))))
      (when (seq invariants-unmet)
        (cons "\n## Invariants the code does not meet yet — the design stands"
              (for [{:keys [invariant finding]} invariants-unmet]
                (str "- " invariant "\n  - open: " finding))))
      (when (seq invariants-unverified)
        (cons "\n## Invariants not verified — the evidence is owed before merge"
              (for [{:keys [invariant missing]} invariants-unverified]
                (str "- " invariant "\n  - missing: " missing))))
      (when (seq invariants-pending)
        (cons "\n## Not owed yet — holds on completion, and a later phase remains"
              (for [{:keys [invariant missing]} invariants-pending]
                (str "- " invariant "\n  - missing: " missing))))
      (when (seq load-bearing-held)
        (cons "\n## Load-bearing properties still standing"
              (for [i load-bearing-held] (str "- " i))))
      (when (seq load-bearing-broken)
        (cons "\n## Load-bearing properties broken without being declared"
              (for [{:keys [invariant finding]} load-bearing-broken]
                (str "- " invariant "\n  - by: " finding))))
      (when (seq findings-classified)
        (cons "\n## Findings by layer"
              (for [{:keys [finding as]} findings-classified]
                (str "- [" (name as) "] " finding))))
      (when (seq unraised)
        (cons (str "\n## " unraised-heading)
              (for [{:keys [where what]} unraised] (str "- " where " — " what))))
      (when (seq standing-answered)
        (cons "\n## Standing items the verdict answered"
              (for [{:keys [item answer]} standing-answered]
                (str "- " item "\n  - " answer))))
      (when (seq set-aside-ruled)
        (cons "\n## What reviewers set aside, ruled"
              (for [{:keys [observation ruling evidence]} set-aside-ruled]
                (str "- [" (name ruling) "] " observation "\n  - " evidence))))
      (when pressure ["\n## Where the design is under pressure" pressure])
      (when needs [(str "\n## " (verdict-needs-heading verdict)) needs])
      (when-let [off (seq (remove :reason off-record))]
        (cons "\n## Named by the judge, stated by no record — dropped"
              (for [{:keys [id listed-as]} off] (str "- " id " (as " (name listed-as) ")"))))
      (when-let [off (seq (filter :reason off-record))]
        (cons "\n## Held by the judge, declared broken by the design — dropped"
              (for [{:keys [id listed-as]} off] (str "- " id " (as " (name listed-as) ")"))))))))

(defn- findings->markdown [{:keys [round staging-ref note items]}]
  (str/join "\n"
    (remove nil?
      (concat
        [(str "# Findings round " round)
         (str (count items) " item(s)"
              (when staging-ref (str "  ·  staging → " staging-ref)))
         (when note (str "\n" note))
         ""]
        (for [{:keys [id summary severity area]} items]
          (str "- **" (name severity) "** "
               (when area (str "(" area ") ")) "[" id "] " summary))))))

(defn- review-analysis->markdown
  "An analysis, whole. Every observation renders with its evidence, because
   evidence is what the producing skill makes required and what separates an
   observation from an opinion — a reader deciding whether to act on a proposal
   is deciding about the evidence, and this render used to drop it.

   Ordered summary → evidence → proposal, which is the order the decision is
   made in: what happened, what shows it, what to do about it."
  [{:keys [verdict run-id status rounds reviewed summary observations report-path artifact]}]
  (str/join "\n"
    (remove nil?
      (concat
        [(str "# Review-loop analysis — " (name verdict))
         (str "`" run-id "` · ended " status " after " rounds
              " round" (when (not= 1 rounds) "s")
              (when reviewed (str "  ·  reviewed " reviewed)))
         ""
         summary
         ""]
        (for [{:keys [kind where summary evidence proposal]} observations]
          (str "- **" (name kind) "** (" where ") " summary
               (when-not (str/blank? (str evidence)) (str "\n  — " evidence))
               (when proposal (str "\n  → " proposal))))
        [(when artifact (str "\n" artifact))
         (when-let [c (loop-report-command run-id report-path)] (str "\n`" c "`"))]))))

(defn- improvement-decision->markdown
  [{:keys [analysis-seq observation verdict decided-by note]}]
  (str/join "\n"
    (remove nil?
      [(str "# Proposal " analysis-seq "." observation " — " (name verdict))
       (str "by " decided-by)
       (when note (str "\n" note))])))

(defn- improvement-landed->markdown
  [{:keys [analysis-seq observation rev landed-by note]}]
  (str/join "\n"
    (remove nil?
      [(str "# Proposal " analysis-seq "." observation " — landed")
       (str (when rev (str "`" rev "` ")) "by " landed-by)
       (when note (str "\n" note))])))

(defn- improvement-plan->markdown
  [{:keys [date claims]}]
  (str/join "\n"
    (concat
      [(str "# Improvement plan " date)
       (str (count claims) " claim" (when (not= 1 (count claims)) "s")
            " · " (count (mapcat :addresses claims)) " proposals")
       ""]
      (mapcat (fn [i {:keys [statement disposition addresses ref]}]
                [(str "## " (inc i) ". " statement)
                 (str "**" (name disposition) "** — " (str/join ", " addresses)
                      (when ref (str "  ·  filed as " ref)))
                 ""])
              (range) claims))))

(defn- improvement-claim-reserved->markdown
  [{:keys [plan-seq claim addresses]}]
  (str/join "\n"
    [(str "# Claim " (inc claim) " of plan " plan-seq " — reserved")
     "Eligible when reserved; a decline after this entry is late."
     ""
     (str "Covers: " (str/join ", " addresses))]))

(defn- proposed-ticket-head
  [{:keys [title ticket-type priority]}]
  [(str "# " title)
   (str "**Type:** " ticket-type
        (when priority (str "  ·  **Priority:** " priority)))
   ""])

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]}
  product-sections
  "The :product of a proposal as titled sections — {:heading s :text s} or {:heading s
   :items [s]} — in the order a reader of the ticket meets them. [] for a doubt. Its headings
   follow the product's shape, not :ticket-type: an improvement written before it had its own
   sections is shown as written."
  [{:keys [product]}]
  (let [{:keys [where what-happens expected steps who-is-affected today asked-for why]} product]
    (cond
      (nil? product)
      []

      (contains? product :asked-for)
      [{:heading "Where" :text where}
       {:heading "How it works today" :text today}
       {:heading "What's asked for" :text asked-for}
       {:heading "Why it matters" :text why}]

      :else
      (cond-> [{:heading "Where" :text where}
               {:heading "What happens" :text what-happens}
               {:heading "Expected" :text expected}]
        (seq steps) (conj {:heading "Steps to reproduce" :items steps})
        true        (conj {:heading "Who is affected" :text who-is-affected})))))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]}
  analysis-sections
  "The technical half of a proposal as titled sections, for the engineering notes an accepted
   proposal adds to its page. :watch-out only when present."
  [{:keys [ticket-type problem root-cause fix request proposed-change rationale watch-out]}]
  (cond-> (if (= "improvement" ticket-type)
            [{:heading "Request" :text request}
             {:heading "Proposed change" :text proposed-change}
             {:heading "Rationale" :text rationale}]
            [{:heading "Problem" :text problem}
             {:heading "Root cause" :text root-cause}
             {:heading "Fix" :text fix}])
    (not (str/blank? watch-out)) (conj {:heading "Watch out" :text watch-out})))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  product-page
  "What a filed proposal's page body says: the callout's icon and title and its sections, plus
   the report's source link. Holds nothing the page also carries as a property — title, type,
   priority, app domain — because a reader sees those above the body."
  [{:keys [ticket-type source-url] :as proposal}]
  {:icon     (if (= "improvement" ticket-type) "💡" "🐞")
   :title    (if (= "improvement" ticket-type) "Improvement request" "Bug report")
   :sections (product-sections proposal)
   :link     {:text "Reported in Slack" :url source-url}})

(defn- sections->markdown [sections]
  (mapcat (fn [{:keys [heading text items]}]
            (if items
              (cons (str "**" heading "**") (map-indexed #(str (inc %1) ". " %2) items))
              [(str "**" heading "** — " text)]))
          sections))

(defn- proposed-ticket->markdown
  "The gate card: both texts, so the reviewer sees what was filed and why."
  [{:keys [app-domain doubt source-url] :as report}]
  (str/join "\n"
    (concat
      (proposed-ticket-head report)
      (cond
        doubt      ["## Doubt" doubt ""]
        (:product report) (concat [(str "## Ticket text" (when app-domain (str "  ·  " app-domain)))]
                                  (sections->markdown (product-sections report))
                                  [""])
        :else      [])
      ["## Technical analysis"]
      (sections->markdown (analysis-sections report))
      ["" (str "Source: " source-url)])))

(defn- proposed-tickets->markdown
  "The gate card for a thread's verdict: its doubt, or the tickets it gives a workstream each."
  [{:keys [title doubt tickets source-url]}]
  (str/join "\n"
    (concat
      [(str "# " title) ""]
      (if doubt
        ["## Doubt" doubt ""]
        (concat [(str "## " (count tickets) " ticket" (when (not= 1 (count tickets)) "s")
                      " — each filed and gated on its own workstream")]
                (for [{:keys [key ticket]} tickets]
                  (str "- **" (:title ticket) "** (" (:ticket-type ticket) ", `" key "`)"))
                [""]))
      [(str "Source: " source-url)])))

(defn ^{:malli/schema [:=> [:cat [:maybe [:sequential :map]]] [:map-of :string :string]]}
  qa-role-labels
  "Plan role id → how a rendering of the plan, or a brief from it, names that role among the
   plan's `roles`: the project's name for it, with the plan's id beside it only where two roles
   share a name, so 'teacher (owner)' and 'teacher (colleague)' stay two people."
  [roles]
  (let [shared (set (keep (fn [[k c]] (when (> c 1) k)) (frequencies (map :kind roles))))]
    (into {} (map (fn [{:keys [id kind]}] [id (if (shared kind) (str kind " (" id ")") kind)])) roles)))

(defn- qa-plan-sections
  "A :product plan's sections, in `docs/reference/qa-brief.md`'s order and headings, as
   [heading lines] pairs — a section the plan does not carry is left out. Before you start lists
   each role the plan declares with the state its account needs, then the plan's own prose. Steps
   are numbered, each the role it is performed as, one action, then what should happen. A plan
   from before roles renders as it always did."
  [{:keys [what-changed before-you-start roles steps also-check not-in-change]}]
  (let [label (qa-role-labels roles)
        bys   (concat (for [{:keys [id needs]} roles] (str "- As " (label id) ": " needs))
                      (when before-you-start [before-you-start]))]
    (cond-> []
      what-changed     (conj ["What changed" [what-changed]])
      (seq bys)        (conj ["Before you start" bys])
      (seq steps)      (conj ["Steps" (map-indexed (fn [i {:keys [role action expected]}]
                                                     (str (inc i) ". "
                                                          (when role (str "As " (get label role role) ": "))
                                                          action " Expected: " expected))
                                                   steps)])
      (seq also-check) (conj ["Also check" (map #(str "- " %) also-check)])
      (seq not-in-change) (conj ["Not in this change" (map #(str "- " %) not-in-change)]))))

(defn- qa-plan->markdown
  [{:keys [surface reason steps] :as plan}]
  (str/join "\n"
    (concat
      [(str "# QA plan — " (if (= :product surface) "a change a user sees" "nothing a user sees changes"))
       ""
       (str "Plans " (qa-plan-citation plan) ".")
       ""]
      (if (= :none surface)
        [(str "Nothing a user sees changes: " reason)]
        (concat
          (mapcat (fn [[h ls]] (concat [(str "## " h)] ls [""])) (qa-plan-sections plan))
          ["## Step ids"]
          (for [{:keys [id role action]} steps]
            (str "- `" id "`" (when role (str " as `" role "`")) " — " action)))))))

(defn- qa-walk->markdown
  [{:keys [plan app cast results note]}]
  (str/join "\n"
    (concat
      [(str "# QA walk of plan " (:seq plan) " — "
            (if (walk-passed? {:results results}) "every step passed"
                (str (count (remove #(= :pass (:outcome %)) results)) " of " (count results)
                     " steps not passed")))
       ""]
      (when app [(str "Walked against " app) ""])
      (when (seq cast)
        (concat ["Cast:"] (for [{:keys [role account]} cast] (str "- `" role "` — " account)) [""]))
      (for [{:keys [step outcome screenshots note]} results]
        (str "- `" step "` " (name outcome) " — " (str/join ", " (map #(subs % 0 12) screenshots))
             (when note (str " — " note))))
      (when note ["" note]))))

(defn ^{:malli/schema [:=> [:cat [:maybe :LedgerEvent]] :string]}
  report->markdown
  "Render a `:format`-tagged report payload to markdown. Each event type → its own
   headed markdown; :markdown → its body; nil/unknown → \"\"."
  [report]
  (case (:format report)
    :markdown                 (or (:markdown report) "")
    :triage-report            (triage->markdown report)
    :intent                   (intent->markdown report)
    :fork                     (fork->markdown report)
    :baseline                 (baseline->markdown report)
    :design                   (if (:envisioned report) (envisioned->markdown report) (design->markdown report))
    :implementation-plan      (plan->markdown report)
    :implementation-completed (completed->markdown report)
    :blocker                  (blocker->markdown report)
    :blocker-answered         (blocker-answered->markdown report)
    :grant                    (grant->markdown report)
    :conduct-decision         (conduct-decision->markdown report)
    :triage-accepted          (triage-accepted->markdown report)
    :pr-opened                (pr-opened->markdown report)
    :merged                   (merged->markdown report)
    :landing                  (landing->markdown report)
    :phase-gate               (phase-gate->markdown report)
    :sent-back                (sent-back->markdown report)
    :ship-submitted           (ship-submitted->markdown report)
    :review-report            (review->markdown report)
    :fabric-review            (fabric-review->markdown report)
    :baseline-review          (baseline-review->markdown report)
    :design-decision          (design-decision->markdown report)
    :design-verdict           (design-verdict->markdown report)
    :findings                 (findings->markdown report)
    :review-analysis          (review-analysis->markdown report)
    :improvement-decision     (improvement-decision->markdown report)
    :improvement-landed       (improvement-landed->markdown report)
    :improvement-plan         (improvement-plan->markdown report)
    :improvement-claim-reserved (improvement-claim-reserved->markdown report)
    :proposed-ticket          (proposed-ticket->markdown report)
    :proposed-tickets         (proposed-tickets->markdown report)
    :closed                   (closed->markdown report)
    :reopened                 (reopened->markdown report)
    :stage-set                (stage-set->markdown report)
    :findings-resolved        (findings-resolved->markdown report)
    :scratch                  (scratch->markdown report)
    :activated                (activated->markdown report)
    :deactivated              (deactivated->markdown report)
    :paused                   (str "# Paused by a person" (when-let [n (:note report)] (str "\n" n)))
    :resumed                  "# Resumed by a person"
    :notion-status            (notion-status->markdown report)
    :rebased                  (str "# Rebased onto main\nunit `" (:unit report) "` onto `" (:onto report) "`"
                                   (when (= :core (:by report))
                                     (str (when (:from report) (str ", from `" (:from report) "`"))
                                          "\nMade by the core. Nothing was checked after it.")))
    :rebase-failed            (str "# Rebase onto main failed\nunit `" (:unit report) "` onto `" (:onto report)
                                   "` — abandoned\n\n" (:reason report))
    :layer-completed          (layer-completed->markdown report)
    :qa-plan                  (qa-plan->markdown report)
    :qa-walk                  (qa-walk->markdown report)
    :generation               (generation->markdown report)
    :recut                    (recut->markdown report)
    :tension                  (tension->markdown report)
    :accord                   (accord->markdown report)
    :withdrawal               (withdrawal->markdown report)
    :issue                    (str "# Issue " (:id report)
                                   (when-let [t (:title report)] (str "\n\n" t)))
    ""))

(def ^:private index-title-cap
  "The index is a table, one row per entry. Several of these titles are drawn
   from prose fields with no length discipline of their own — a design's :shape
   and a baseline's :area are paragraphs — so first-line is not enough on its
   own: a paragraph written without newlines is one line, and it is the whole
   paragraph."
  110)

(defn- clamp
  "Bound a title to one index row, ellipsis included so a reader can see it was
   cut rather than wondering whether the record just says that."
  [s]
  (when s
    (if (> (count s) index-title-cap)
      (str (str/trimr (subs s 0 (dec index-title-cap))) "…")
      s)))

(defn ^{:malli/schema [:=> [:cat :LedgerEvent] [:maybe :string]]}
  report-title
  "Index title for the typed events that carry no top-level :title — design / plan
   / completed / blocker. nil otherwise (triage, pr-opened, merged and markdown carry a usable :title that
   the caller falls back to).

   Every branch is clamped: the index is a table, and a title that wraps to six
   lines makes the entry list unreadable exactly when there are many entries to
   scan, which is when the index matters."
  [report]
  (clamp
   (case (:format report)
    :intent                   (str "Intent: " (first-line (:goal report)))
    :baseline                 (str "Baseline: " (first-line (:area report)))
    :design                   (first-line (if (:envisioned report) (:summary report) (:shape report)))
    :implementation-plan      (:direction report)
    :implementation-completed (first-line (:summary report))
    :blocker                  (first-line (blocker-question-text report))
    :blocker-answered         (cond
                                (:letter report)  (str "Answered " (:letter report) " — " (:label report))
                                (:answers report) (str "Answered " (count (filter #(or (:letter %) (:summary %))
                                                                                   (:answers report)))
                                                       " of " (count (:answers report)) " questions")
                                :else             (str "Answered: " (first-line (:summary report))))
    :grant                    (str "Granted " (str/join ", " (map name (:grants report)))
                                   ": " (first-line (:words report)))
    :closed                   (str "Closed: " (name (:outcome report)))
    :reopened                 (str "Reopened" (some->> (:stage report) name (str " at ")))
    :stage-set                (str "Stage set: " (name (:stage report)))
    :landing                  (str "Landing: " (landing-step-words report))
    :findings-resolved        (str "Findings round " (:round report) ": "
                                   (count (:items report)) " resolved")
    :scratch                  "One-off"
    :activated                "Pipeline activated"
    :deactivated              "Pipeline deactivated"
    :paused                   "Paused"
    :resumed                  "Resumed"
    :notion-status            (str "Notion status: " (or (:status report) "none"))
    :rebased                  (str "Rebased " (:unit report) " onto " (subs (str (:onto report)) 0 (min 12 (count (str (:onto report)))))
                                   (when (= :core (:by report)) " by the core, nothing checked"))
    :rebase-failed            (str "Rebase of " (:unit report) " failed: " (first-line (:reason report)))
    :layer-completed          (str "Layer " (:layer report) "/" (:of report)
                                   (some->> (:seat report) (str " of "))  " done")
    :qa-plan                  (if (= :none (:surface report))
                                (str "QA plan: nothing a user sees — " (first-line (:reason report)))
                                (str "QA plan: " (count (:steps report)) " step"
                                     (when (not= 1 (count (:steps report))) "s")
                                     (some->> (:what-changed report) first-line (str " — "))))
    :qa-walk                  (str "QA walk of plan " (get-in report [:plan :seq]) ": "
                                   (if (walk-passed? report)
                                     "passed"
                                     (str (count (remove #(= :pass (:outcome %)) (:results report)))
                                          " step(s) not passed")))
    :generation             (str "Generation opened: " (first-line (:words report)))
    :recut                    (str "Re-cut proposed: " (first-line (:why report)))
    :tension                  (str "Tension to " (addressee->text (:to report)) ": "
                                   (first-line (:statement report)))
    :accord                   (str "Accord on entry " (:seq (:tension report)) ": "
                                   (first-line (:terms report)))
    :withdrawal               (str "Tension at entry " (:seq (:tension report)) " withdrawn")
    :conduct-decision         (let [[verb body] (:decision report)]
                                (case verb
                                  :instruct (str "Conductor instructs " (str/join ", " (map (comp addressee->text :seat) body)))
                                  :covered  "Hand-back covered by a later one"
                                  :hold     (str "Conductor holds on the blocker at entry " (:blocker body))
                                  (str "Conductor escalates: " (first-line (blocker-question-text body)))))
    :issue                    (str "Issue " (:id report))
    :triage-accepted          (let [answers (accepted-answers report)
                                    chosen  (keep :direction answers)]
                                (cond
                                  (empty? chosen)       "Accepted: no direction chosen"
                                  (= 1 (count answers)) (str "Accepted: direction " (:letter (first chosen))
                                                             " — " (:label (first chosen)))
                                  :else                 (str "Accepted: " (count chosen) " of "
                                                             (count answers) " questions answered")))
    :review-report            (str "Review: " (name (:status report)))
    :fabric-review            (str "Implementation review: " (name (:status report)))
    :baseline-review          (str "Baseline review: " (name (:verdict report))
                                   (when (held-once? report) held-once-words)
                                   (unruled-words report) (refused-words report))
    :design-decision          (str "Design decision: " (name (:recommend report))
                                   (when (or (proceeds-once? report) (asks-once? report)) held-once-words)
                                   (when-let [n (:reasks report)]
                                     (str " — as asked at entry " n (when (seq (:widens report)) ", widened")))
                                   (unruled-words report) (refused-words report))
    :design-verdict           (str "Design verdict: " (name (:verdict report)))
    :findings                 (str "Findings round " (:round report)
                                   " (" (count (:items report)) " items)")
     :review-analysis          (str "Review-loop analysis: " (name (:verdict report))
                                    " (" (count (:observations report)) " observations)")
     :improvement-decision     (str "Proposal " (:analysis-seq report) "." (:observation report)
                                    " " (name (:verdict report)))
     :improvement-landed       (str "Proposal " (:analysis-seq report) "." (:observation report)
                                    " landed"
                                    (when-let [r (:rev report)] (str " (" r ")")))
     :improvement-plan         (str "Improvement plan " (:date report)
                                    " (" (count (:claims report)) " claim"
                                    (when (not= 1 (count (:claims report))) "s") ")")
     :improvement-claim-reserved (str "Claim " (inc (:claim report))
                                      " of plan " (:plan-seq report) " reserved")
     :ship-submitted           "Ship submitted"
     :drain                    (str "Drain chartered" (when (:exit report) (str ": " (first-line (:exit report)))))
     :slice                    (str "Slice of " (:drain report) " (recipe " (:recipe report) ")")
     :recipe-proposed          (str "Recipe proposed: " (first-line (:reason report)))
     :recipe-rejected          (str "Proposal " (:proposal report) " rejected: " (first-line (:reason report)))
     :recipe                   (str "Recipe approved (proposal " (:proposal report) ")")
     :census                   (str "Census: " (:remaining report) " remaining")
     :slice-planned            (let [xs (or (:instances report) (:sites report))]
                                 (str "Slice planned: " (str/join ", " (take 3 xs)) (when (< 3 (count xs)) ", …")))
     :slice-withdrawn          (str "Plan " (:plan report) " withdrawn")
     :slice-started            (str "Slice started: " (:ws-id report))
     :slice-rebased            (str "Rebased to recipe " (:recipe report))
     :misfit                   (str "Misfit: " (first-line (or (:instance report) (:site report))))
     :misfit-answered          (str "Misfit " (:misfit report) " answered " (name (get-in report [:answer :as])))
     :slice-cleared            (str "Slice cleared: " (:slice report)
                                    (when (seq (:residue report)) (str " (" (count (:residue report)) " residue)")))
     :slice-returned           (str "Slice returned: " (:slice report) " — " (first-line (str/triml (:note report))))
     :residue                  (str "Residue: " (first-line (:site report)))
     :residue-disposed         (str "Residue " (:residue report) " → " (name (get-in report [:disposition :to])))
     :moved                    (str "Moved " (:instance report) (when (:from report) (str " off plan " (:from report)))
                                    " → " (let [t (:to report)] (if (map? t) (str "plan " (:plan t)) (name t))))
     :exit-observed            (str "Exit observed at census " (:census report)
                                    (when-let [g (:graduated report)] (str ", graduated as " (str/join ", " (map #(subs % 0 (min 8 (count %))) (str/split g #", "))))))
     :graduated                (str "Graduated to a law: " (str/join ", " (:generics report))
                                    " (" (subs (:commit report) 0 (min 8 (count (:commit report)))) ")")
     :claim-approved           (str "Claim approved: design " (:design report)
                                    (if (:commit report) (str ", landed as " (subs (:commit report) 0 8)) ", folded into the held design"))
     :start-refused            (str "Start of plan " (:plan report) " refused: " (first-line (:detail report)))
     :autonomy-granted         (str "Autonomy granted under recipe " (:recipe report))
     :autonomy-revoked         "Returned to supervised"
     :landing-granted          (str "nido granted the landing of " (:slice report))
     :establish                (str "Establish: " (first-line (:candidate report)))
     :establish-proposed       (str "Proposed " (name (get-in report [:proposal :outcome])) ": "
                                    (first-line (or (get-in report [:proposal :pattern])
                                                    (get-in report [:proposal :counterexample]))))
     :establish-rejected       (str "Proposal " (:proposal report) " rejected: " (first-line (:reason report)))
     :establish-concluded      (str "Concluded on proposal " (:proposal report))
     :phase-gate               (str "Phase gate met — opens " (first-line (:opens report)))
     :sent-back                (str "Sent back for rework: " (first-line (:words report)))
     nil)))
