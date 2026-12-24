(ns canvas.coordinator.reading.standing
  "Self-spec: `nido.coordinator.reading.standing` — whether a record still holds, as a pure reading."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.ledger :as ledger :refer [Ledger]]
            [canvas.coordinator.report.model :as model]
            [fukan.common.typing.malli]))

(Kind Standing
  "Whether a stamped record still holds, and what stops it if it does not — decided, decidable,
   buildable, cleared, the premises it rests on and which are confirmed, what blocks it, who
   approved it."
  [:map [:decided? :boolean]
        [:decidable? :boolean]
        [:blocked [:maybe :any]]
        [:approved-by [:maybe :any]]])

(Module reading-standing
  "Whether a design or baseline record still stands, derived from the citations of the ledger it is
   handed, and what else that ledger's entries say now: what a findings round owes, where a choice
   of stage holds, which verdict waits, how the QA reads.

   DERIVED, never stored. A stored standing is a second source of truth that goes stale the
   moment anything is appended after it — and what makes a design stop standing is precisely a
   later entry, so the stored copy would be wrong exactly when it mattered.

   It fetches nothing and says, per reading, which kinds of entry its caller must hand it, so the
   core can derive it as a relation and the work plane's readers, through record-standing, are told
   the same."

  {:child [Standing]}
  (Operation of-design
    "Whether a stamped design record still holds, and what its standing rests on — the designs and
     decisions it weighs read from the current generation's span, intents and baselines whole.
     Cleared only when its clearance records every premise the design rests on as confirmed; no
     baseline round's verdict enters it."
    {:signature [:=> [:catn [:ledger Ledger] [:design :map]] Standing]
     :delegates [ledger/of-kind ledger/current-span model/premises survey-predates-merge]})
  (Operation mark
    "What a standing entry cites that of-design follows, and none of what it says; that it does not
     read, where that makes standing indeterminate."
    {:signature [:=> [:catn [:row :map] [:entry [:maybe :map]]] :map]})
  (Operation places?
    "Whether a mark can move the footing of a design it is not about: any but an approval, a verdict
     or a clearance that reads."
    {:signature [:=> [:catn [:mark :map]] :boolean]})
  (Operation chains
    "The :supersedes chains of a workstream's baselines or of its intents, each with its marks."
    {:signature [:=> [:catn [:marks [:sequential :map]]] [:sequential :map]]})
  (Operation footings
    "What each design of the current span rests on: the baseline and goal chains it is in, by name,
     the retractions naming it or what it is written over, the newest merge before it, the
     generation openings and every entry that does not read."
    {:signature [:=> [:catn [:marks [:sequential :map]]] [:sequential :map]]
     :delegates [ledger/current-span]})
  (Operation of-design-on
    "of-design over the ledger one design's footing makes and the claims it rests on, or nil when
     the design does not read."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:design-seq :int]
                        [:marks [:sequential :map]] [:premises [:sequential :string]] [:entry :any]]
                 [:maybe Standing]]
     :delegates [of-design ledger/handed ledger/entry-at]})
  (Claim standing-recomputes-only-what-a-step-touches
    "A design's standing over its footing — the marks footings gives it, those of the chains it names and those about the design — is its standing over the whole ledger, and an appended entry that reads changes the footing of no design but those it bears on: an approval, a verdict or a clearance the design it cites, a retraction the designs resting on what it retracts, a baseline or an intent those on its :supersedes chain, a merge none written before it; so standing keyed by footing recomputes only the designs a step touches. A test asserts both, the first over generated ledgers."
    {:evidence "test" :reads [mark places? chains footings of-design-on] :kind "guarantee" :source "judged"})
  (Operation survey-predates-merge
    "Whether a baseline describes the area as it stood before the workstream's own change landed:
     the newest :merged, and the baseline in its :supersedes chain appended before it, or nil. A
     restatement carries its source's reading of the code whatever revision it is stamped with, so
     a record written after the merge over such a survey no longer stands."
    {:signature [:=> [:catn [:ledger Ledger] [:baseline :map]] [:maybe [:map [:merged :int] [:surveyed :int]]]]
     :delegates [ledger/of-kind]})
  (Operation proceeding-decision
    "The newest decision round naming a design, when it lets the design proceed — the record a
     person owes the grant over; nil when it does not or none named it."
    {:signature [:=> [:catn [:ledger Ledger] [:design-seq :int]] [:maybe :map]]
     :delegates [ledger/newest-where]})
  (Operation of-baseline
    "Whether a stamped baseline still stands — scoped for a goal nothing has replaced since, and not
     retracted — and whether a review found it sufficient at its own number, which nothing on the
     arc routes on."
    {:signature [:=> [:catn [:ledger Ledger] [:baseline :map]] :map]
     :delegates [ledger/of-kind ledger/current-span survey-predates-merge]})
  (Operation of-intent
    "Whether an intent is still a goal work may rest on: not retracted, or retracted and replaced
     by an intent superseding it."
    {:signature [:=> [:catn [:ledger Ledger] [:intent :map]] :map]
     :delegates [ledger/of-kind ledger/current-span]})
  (Operation open-findings
    "The items of the newest findings round of the current generation's span that no later
     resolution entry names — the one reading of what a findings round still owes, for the
     position and the board's count alike."
    {:signature [:=> [:catn [:ledger Ledger]] [:set :string]]
     :delegates [ledger/of-kind ledger/current-span]})
  (Operation newest-choice
    "The newest stage choice on the ledger, with the stage it names, or nil when none was made."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :map]]
     :delegates [ledger/entry-at]})
  (Operation chosen-stage
    "The board stage a person or nido chose, while that choice still says where the work is: no
     record of the work is newer than it."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :keyword]]
     :delegates [newest-choice]})
  (Operation ever-chose?
    "Whether a stage was ever chosen for the workstream — what tells work started once from work
     never started."
    {:signature [:=> [:catn [:ledger Ledger] [:stage :keyword]] :boolean]
     :delegates [ledger/of-kind]})
  (Operation restored-at
    "The number of the newest reopen that undid a dismissal, or 0: what was recorded before it
     no longer counts toward where the ticket's triage stands."
    {:signature [:=> [:catn [:ledger Ledger]] :int]
     :delegates [ledger/entry-at]})
  (Operation verdict
    "The newest verdict a person accepts or dismisses, and whether one did — or that the ticket
     was accepted as reported, with no verdict to cite."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :map]]
     :delegates [restored-at ledger/of-kind]})
  (Operation person-started-at
    "When a person last started the workstream, as the ledger records it — its :activated entry, or
     a person's :in-progress choice or reopen, whichever is newest — or nil. What a conductor reads,
     beside a typed prompt, as a person's grant to conduct."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :string]]
     :delegates [ledger/entry-at]})
  (Operation newest-findings
    "The newest findings round of the current generation's span as written — its number and the
     phase it belongs to are what the next round and its settling derive from. Fails closed on a
     round that cannot be read."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :map]]
     :delegates [ledger/of-kind ledger/current-span]})
  (Operation newest-build
    "The index row of the newest record of the change being built — a kind the registry's
     build-kinds names — or nil: what a review is judged after and a QA walk observes."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :map]]})
  (Operation qa*
    "The QA reading over a ledger holding a workstream's current span and QA yardstick, told by its caller
     whether the project declares :qa: its state — :off, :not-applicable, :owed, :failed or :passed
     — the newest plan citing that yardstick it stands on, with that plan's surface, the
     plan's walks recorded after the newest build, and, as :earlier, those recorded before it."
    {:signature [:=> [:catn [:ledger Ledger] [:yardstick [:maybe :map]] [:declared? :any]] :map]
     :delegates [ledger/of-kind ledger/current-span newest-build]})
  (Operation born-scratch?
    "Whether the workstream was born a one-off: its ledger holds the birth entry."
    {:signature [:=> [:catn [:w :any]] :boolean]})
  (Operation drain?
    "Whether the workstream is a drain: its ledger holds a :drain birth."
    {:signature [:=> [:catn [:ledger Ledger]] :boolean]})
  (Operation slice?
    "Whether the workstream is a drain's slice: its ledger holds a :slice birth."
    {:signature [:=> [:catn [:ledger Ledger]] :boolean]})
  (Operation governing-design
    "The design that governs the workstream — the one the ledger's current-design names over the
     current span — read whole, or nil when there is none or it does not read."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :map]]
     :delegates [ledger/current-design ledger/cited]})
  (Operation qa-yardstick
    "What the workstream's QA plans cite and its QA reading counts them by: a slice's batch, else its
     governing design, else nil."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :map]]
     :delegates [slice? governing-design ledger/of-kind]})
  (Operation closure
    "The newest :closed entry, unless a :reopened or a :phase-gate came after it; one that does not
     read is still closed."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :map]]
     :delegates [ledger/entry-at]})
  (Operation activation
    "A person's last word on nido's recipe for the workstream, or nil when neither was said."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe [:enum :activated :deactivated]]]})
  (Operation pause
    "A person's standing pause: the newest :paused row with no :resumed after it, or nil."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :map]]})
  (Operation unspent-grants
    "The grants a person gave the workstream's sessions that are still unspent, oldest first: each
     until an entry of its act's spending kind follows it."
    {:signature [:=> [:catn [:ledger Ledger]] [:sequential [:map [:kind :keyword] [:seq :int]]]]
     :delegates [ledger/of-kind]}))
