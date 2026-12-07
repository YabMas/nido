(ns canvas.coordinator.report
  "Self-spec: `nido.coordinator.report` — the ledger's typed vocabulary.

   The first data shapes nido models. Every band above the floor speaks this namespace: a Record
   validating an entry on the way in, a Lane driving one, WorkPlane composing a workstream,
   Surface rendering it, Review judging it. It is its own band for that reason, and until now the
   model could say that six bands depend on it while being unable to name a single thing in it.

   What is modelled here is the VOCABULARY, not the shapes. `report.clj` holds 83 malli
   definitions; a few Kinds appear below, and each is here because an operation's signature wants
   a name rather than `:any`. The rest stay in the code, where they are the write contract and are
   checked on every append. A Kind carries no correspondence — nothing extracts it, nothing
   compares it — so a `:shape` copied out of the code would be an unchecked second copy, drifting
   from the day it was written. `LedgerEvent` is deliberately shapeless: the union it names is 21
   schemas long and the registry that holds them is the truth."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

;; ── the ledger's vocabulary ──────────────────────────────────────────────────

(Kind EntryKind
  "Which typed event an entry is — the key `event-schemas` registers a schema under. A kind
   absent from that registry is not invalid; it is stored as verbatim markdown."
  :keyword)

(Kind LedgerEvent
  "One typed entry payload: a triage report, a baseline, a design, a blocker, a verdict — the
   union of everything `event-schemas` registers, plus freeform markdown.

   SHAPELESS on purpose. The union is 21 schemas and they live in the code, where they are the
   write contract and are enforced on every append. Naming it here is what lets a signature say
   which of its arguments is a ledger event; copying its shape here would be a second source of
   truth that nothing checks.")

(Kind Invariant
  "One `:invariants` entry, normalised — what must hold, and when. A plain string is what every
   record written before phasing carries and means `:always`, which is why every reader goes
   through the normaliser rather than testing `string?` at the point of use."
  [:map [:invariant :string] [:holds :keyword]])

;; ── an Establish workstream's records ────────────────────────────────────────

(Kind EstablishOutcome
  "What an Establish session proposes, tagged by `:outcome`: invalidated, carrying the
   counterexample; or established, carrying the pattern, its edge cases, what it leverages — its
   own landing, further commits, both or nothing new — and the census counter a drain may start
   from."
  [:or [:map {:closed true}
        [:outcome [:= :invalidated]]
        [:counterexample [:string {:min 1}]]]
       [:map {:closed true}
        [:outcome [:= :established]]
        [:pattern [:string {:min 1}]]
        [:edge-cases [:vector {:min 1} [:string {:min 1}]]]
        [:leverages [:map {:closed true}
                     [:own-landing? :boolean]
                     [:commits [:vector [:string {:min 7}]]]]]
        [:counter [:map {:closed true} [:command [:string {:min 1}]]]]]])

(Kind EstablishBirth
  "An Establish workstream's birth: the candidate pattern it stress-tests, started as the person's
   act. The kind is the class."
  [:map {:closed true}
   [:format [:= :establish]]
   [:candidate [:string {:min 1}]]
   [:by [:= :person]]])

;; ── the module ───────────────────────────────────────────────────────────────

(Module coordinator-report
  "The ledger's typed vocabulary: what may be written, what may be read back, and how each event
   renders.

   A landing's observed steps are one kind, `:landing`, a tagged union on `:step`: `:submitted`
   carries the PR and how land! handed it over (`:via`), `:refused` the PR and land!'s words,
   `:queued` and `:ejected` the PR and the GitHub timeline event's id and time. The grant that
   opens a landing is core state and is never one of them."

  {:child [EntryKind LedgerEvent Invariant]}
  (Operation validate-event
    "THE WRITE CONTRACT. Validate a payload against the schema registered for `kind` — what may
     be appended today. Returns the report; throws with a malli explain on mismatch."
    {:signature [:=> [:catn [:kind EntryKind] [:report LedgerEvent]] LedgerEvent]
     :performs  [:throws]})
  (Operation parse-event
    "THE READ CONTRACT. Like `validate-event`, but accepts anything that was legitimately
     writable when it was written, not only what is writable now. Every reader uses this."
    {:signature [:=> [:catn [:kind EntryKind] [:report :any]] LedgerEvent]
     :performs  [:throws]})
  (Operation validate
    "The backward-compatible triage validator — `(validate-event :triage report)`."
    {:signature [:=> [:catn [:report LedgerEvent]] LedgerEvent]
     :performs  [:throws]})
  (Operation proceeds?
    "Whether a design decision lets its design proceed: it left no check it was handed `:unruled`,
     confirmed no claim on its first reading (`:read-once`), and it recommends `:proceed` or everything it found broken is the advisory `decomposable` check,
     whatever it recommended.

     ONE definition over the record alone, read by every reader that asks — the judge ending
     the round, the clearance writer and the boundary admitting its record, the position fold,
     and the gate offering a grant. A reader testing `:recommend` itself parks an advisory-only
     design for a person whose grant nothing then accepts."
    {:signature [:=> [:catn [:decision [:maybe :map]]] :boolean]})
  (Operation break-id
    "The baseline id a `:breaks` entry names, its reason and brackets taken off. The schema admits
     any string, and every reader holding :breaks to ids compares through this."
    {:signature [:=> [:catn [:entry :any]] :string]})
  (Operation broken-ids
    "The baseline ids a design declares it breaks, each `:breaks` entry read by `break-id`, in order."
    {:signature [:=> [:catn [:design [:maybe :map]]] [:vector :string]]
     :delegates [break-id]})
  (Operation accepted-unchecked-ids
    "The claim ids a design lists under :accepted-unchecked — those a person accepted as left
     unchecked, their evidence owed to the build or the landing. Empty when it lists none."
    {:signature [:=> [:catn [:design [:maybe :map]]] [:set :string]]})
  (Operation repair-before-asking
    "The repair a design decision's `:asks` waits on: its `:recommend` when that is `:amend`,
     `:recut` or `:resurvey` and the decision does not `proceeds?` anyway, else nil.

     On a repair, `:asks` is posed over the record the repair will leave. Every surface that shows
     it — the analysis headline, the design round's hand-over, the driver's park — labels it as
     waiting on that repair, so a person is never asked to grant scope over corrections nobody made."
    {:signature [:=> [:catn [:decision [:maybe :map]]] [:maybe [:enum :amend :recut :resurvey]]]})
  (Operation review-holds?
    "Whether a baseline review says its baseline was checked against the code and held: a verdict
     that holds, over a round that left none of its checks `:unruled` and none on its first reading
     (`:read-once`). The record-level reading
     every reader asking whether a baseline was verified goes through."
    {:signature [:=> [:catn [:review [:maybe :map]]] :boolean]})
  (Operation held-once?
    "Whether a baseline review would hold but for resting on a first reading of a subject or of its
     run's own amendment: the review every surface names 'sufficient on one reading — second reading
     owed' rather than plain sufficient."
    {:signature [:=> [:catn [:review [:maybe :map]]] :boolean]})
  (Operation derivations-of
    "The derivations a baseline or design is judged by, read off the record: `stratified` in place
     of `decomposable` for one that names its strata, and the set it was written under otherwise."
    {:signature [:=> [:catn [:record [:maybe :map]]] [:vector :keyword]]})
  (Operation design-checks
    "The checks a design decision rules on: its era's derivations, and the data-shaped check —
     a design's alone, never a baseline's, and advisory while it is new."
    {:signature [:=> [:catn [:design [:maybe :map]]] [:vector :keyword]]})
  (Operation entry-payload
    "For a ledger append: given an entry `kind` and raw `content`, the [extension payload] pair
     to write. A registered kind parses and validates; an unregistered one is markdown."
    {:signature [:=> [:catn [:kind EntryKind] [:content :string]] [:tuple :string :string]]
     :performs  [:throws]
     :delegates [validate-event]})
  (Operation invariant
    "Normalise one `:invariants` entry to its `{:invariant :holds}` shape."
    {:signature [:=> [:catn [:x :any]] Invariant]})
  (Operation seam-closure
    "The one-line rendering of what closes a seam, or nil for a legacy seam that names none.
     nil is a real answer: the record predates the obligation."
    {:signature [:=> [:catn [:seam :map]] [:maybe :string]]})
  (Operation effort-label
    "A TriageEffort as a human surface should say it. :squirrel renders as what it MEANS — the
     joker's name is nido jargon, and a reader of a ticket has no reason to know it."
    {:signature [:=> [:catn [:effort :keyword]] :string]})
  (Operation option-letter
    "The letter answering the branch at position `i`, or nil past the cap. Derived from position
     and never stored — a stored letter is a second source of truth for ordering."
    {:signature [:=> [:catn [:i :int]] [:maybe :string]]})
  (Operation answerable?
    "Whether a triage report's directions are what one may be WRITTEN with today, and so can be
     offered as lettered answers. The bound is asked of the write shape and nowhere else: a gate
     deciding for itself which branches it could letter would hold a second copy of it."
    {:signature [:=> [:catn [:directions :any]] :boolean]})
  (Operation triage-questions
    "A triage report's questions, in either era: each {:question <words or nil> :directions [...]}.
     A report written as one flat `:directions` list is one question with no words of its own, and
     one with none asks none. The one reading of a report's questions — no reader takes
     `:directions` or `:questions` off a report itself."
    {:signature [:=> [:catn [:report [:maybe :map]]] [:vector :map]]})
  (Operation blocker-parts
    "A blocker's question in its parts, in either era: {:question :context :recommendation? :after?}.
     A blocker written with :after gives its :needs as the one-sentence question; one written
     before is legacy, asked under a fixed line with its :needs leading the context. A summary
     that only says where the blocker came from is no context and is dropped."
    {:signature [:=> [:catn [:blocker [:maybe :map]]] :map]})
  (Operation blocker-questions
    "A blocker's questions, in either form and era, as a vector of parts {:id :question :context
     :recommendation? :options} — a blocker asking in :needs is one question, read through
     blocker-parts; one asking in :questions is each of them, the blocker's :summary leading the
     first one's context. The one reading of what a blocker asks."
    {:signature [:=> [:catn [:blocker [:maybe :map]]] [:vector :map]]
     :delegates [blocker-parts]})
  (Operation raised-mark
    "An inherited review row's date as a reader is shown it — the run that left it owed, and
     whether its layer's patch moved since — or nil for a row its `:raised` does not date. A
     park's reason and a recurrence count are readings of the code that run read."
    {:signature [:=> [:catn [:row :map]] [:maybe :string]]})
  (Operation asked-questions
    "The words of each question a blocker or an :escalate body asks, trimmed, in order — what two
     asks are compared by; a blocker written before its parts were separated is asked by its :needs."
    {:signature [:=> [:catn [:blocker [:maybe :map]]] [:vector :string]]
     :delegates [blocker-questions]})
  (Operation one-question?
    "Whether `q` is one question a person can be asked: one line, trimmed, short, ending in '?' —
     what a blocker's :needs and each of its :questions is held to on write, and what a design
     run's stop holds each question it would put to the person to."
    {:signature [:=> [:catn [:q :any]] :boolean]})
  (Operation shown-problems
    "What in `text`, words a person is shown, cites the ledger by coordinate — an entry, a question
     id, a review run, a round — each as what it names and the words naming it. The one rule for
     what shown words may not carry, applied wherever they are posed."
    {:signature [:=> [:catn [:text :any]] [:vector :string]]})
  (Operation posed-question-problems
    "What is wrong with a question a design judge posed in its parts — {:text :context? :options?}
     — each as the instruction that fixes it: a question a blocker would refuse, branches outside
     two to the authoring cap, and any part citing the ledger by coordinate. Empty when a stop may
     ask it as posed."
    {:signature [:=> [:catn [:q :any]] [:vector :string]]
     :delegates [one-question? shown-problems prose-choice?]})
  (Operation prose-choice?
    "Whether a question, asked with the branches it offers, is a choice written as prose: it offers
     no branch, yet its words enumerate two or more ('Option A … Option B', '(a) … (b)'). The one
     rule a blocker's question is held to on write and a design judge's posed question at parse."
    {:signature [:=> [:catn [:question :any] [:options [:maybe [:sequential :map]]]] :boolean]})
  (Operation writer->text
    "Who wrote an entry, a Writer, in words: its seat, the conductor, a session, or a person."
    {:signature [:=> [:catn [:writer :map]] :string]})
  (Operation blocker-question-text
    "What a blocker asks, for a heading or an index line: its one question, or its first of several
     and how many more."
    {:signature [:=> [:catn [:blocker [:maybe :map]]] :string]
     :delegates [asked-questions]})
  (Operation open-answers
    "The answers of an acceptance that chose nothing: one per question of the report, each left
     open with the question's words when it has any."
    {:signature [:=> [:catn [:report [:maybe :map]]] [:vector :map]]
     :delegates [triage-questions]})
  (Operation accepted-answers
    "An acceptance's answers, in either era: one {:question? :direction?} per question of the
     report it accepted. A stored single `:direction` is one answer; an acceptance that recorded
     neither answers nothing."
    {:signature [:=> [:catn [:accepted [:maybe :map]]] [:vector :map]]})
  (Operation findings-heading
    "What the findings under a verdict ARE. `:insufficient` reports no refused claim, so heading
     it that way would tell a reader the opposite of what the round found."
    {:signature [:=> [:catn [:verdict :keyword]] :string]})
  (Operation verdict-needs-heading
    "What a design verdict's `:needs` IS, which the verdict carrying it decides. A decision puts
     it to a person; a verdict that leaves the design standing left remainder, counted with the
     run's other kept findings and re-offered to the next run's reviewers. One heading for both
     told a reader to wait for a ruling nobody was going to be asked for."
    {:signature [:=> [:catn [:verdict :any]] :string]})
  (Operation report-title
    "Index title for the typed events carrying no top-level `:title`. nil otherwise, where the
     caller falls back to the event's own."
    {:signature [:=> [:catn [:report LedgerEvent]] [:maybe :string]]})
  (Operation landing-refusal-words
    "The words a :landing record that refuses a landing is quoted in — a :refused step's :words, or
     for an :ejected step that the merge queue removed its PR, then GitHub's :reason or that it gave
     none ([refusal-words]). nil for any other record."
    {:signature [:=> [:catn [:record [:maybe :map]]] [:maybe :string]]})
  (Operation slack-mention "The Slack mention of an owner, resolved through owner->slack-id."
    {:signature [:=> [:catn [:owner :keyword]] :string]})
  (Operation product-sections "A proposal's product text as titled sections."
    {:signature [:=> [:catn [:proposal :map]] [:vector :map]]})
  (Operation analysis-sections "A proposal's technical text as titled sections."
    {:signature [:=> [:catn [:proposal :map]] [:vector :map]]})
  (Operation product-page "What a filed proposal's page body says: callout icon, title, sections, source link."
    {:signature [:=> [:catn [:proposal :map]] :map] :delegates [product-sections]})
  (Operation report->markdown
    "Render a `:format`-tagged payload to markdown: each event type to its own headed section,
     `:markdown` to its body, anything unknown to the empty string."
    {:signature [:=> [:catn [:report [:maybe LedgerEvent]]] :string]})
  (Operation walk-passed?
    "Whether every result of a QA walk is :pass; :fail and :blocked are both not passed."
    {:signature [:=> [:catn [:walk [:maybe :map]]] :boolean]})
  (Operation qa-role-labels
    "Plan role id to how a rendering of the plan, or a brief from it, names the role: the project's
     name for it, with the plan's id beside it only where two roles share a name."
    {:signature [:=> [:catn [:roles [:maybe [:sequential :map]]]] [:map-of :string :string]]}))
