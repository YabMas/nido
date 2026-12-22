(ns canvas.coordinator.record.standing
  "Self-spec: `nido.coordinator.record.standing` — whether a record still holds."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.standing :as reading :refer [Standing]]
            [canvas.coordinator.record.drain :as drain]
            [canvas.coordinator.record.entry :as entry]
            [canvas.coordinator.record.generation :as generation]
            [canvas.coordinator.record.workstream :as workstream]
            [fukan.common.typing.malli]))

(Module record-standing
  "Whether a design or baseline record still stands, answered for a workstream the core holds: what
   reading-standing derives, over the ledger fetched for it — the workstream's index rows and the
   parsed entries of the kinds that reading names. It decides nothing of its own but which design
   governs a workstream and what its QA plans are counted by, both read here for every reader."

  (Operation of-design
    "Whether a stamped design record still holds, and what its standing rests on — the designs and
     decisions it weighs read from the current generation's span, intents and baselines whole.
     Cleared only when its clearance records every premise the design rests on as confirmed; no
     baseline round's verdict enters it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:design :map]] Standing]
     :delegates [reading/of-design workstream/read-ws entry/parsed-of]})
  (Operation survey-predates-merge
    "Whether a baseline describes the area as it stood before the workstream's own change landed:
     the newest :merged, and the baseline in its :supersedes chain appended before it, or nil. A
     restatement carries its source's reading of the code whatever revision it is stamped with, so
     a record written after the merge over such a survey no longer stands."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:w :any] [:bls [:sequential :map]]
                        [:baseline :map]]
                 [:maybe [:map [:merged :int] [:surveyed :int]]]]
     :delegates [reading/survey-predates-merge entry/parsed-of]})
  (Operation governing-design
    "The design that governs a workstream — the one record-generation's current-design names over
     the current span — read whole, or nil. Every reader of the governing design takes it from
     here or from `governing`, never from the newest :design entry."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]
     :delegates [workstream/read-ws workstream/entry-at-seq generation/current-design]})
  (Operation governing
    "The governing design with its standing, or nil when none governs."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe [:map [:design :map] [:standing Standing]]]]
     :delegates [governing-design of-design]})
  (Operation proceeding-decision
    "The newest decision round naming a design, when it lets the design proceed — the record a
     person owes the grant over; nil when it does not or none named it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:design-seq :int]] [:maybe :map]]
     :delegates [reading/proceeding-decision workstream/entries-of]})
  (Operation proceeding?
    "Whether the newest decision round naming a design lets it proceed — the round's answer as
     it stands now, so a later sendback retracts an earlier proceed."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:design-seq :int]] :boolean]
     :delegates [proceeding-decision]})
  (Operation of-baseline
    "Whether a stamped baseline still stands — scoped for a goal nothing has replaced since, and not
     retracted — and whether a review found it sufficient at its own number, which nothing on the
     arc routes on."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:baseline :map]] :map]
     :delegates [reading/of-baseline workstream/read-ws entry/parsed-of]})
  (Operation of-intent
    "Whether an intent is still a goal work may rest on: not retracted, or retracted and replaced
     by an intent superseding it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:intent :map]] :map]
     :delegates [reading/of-intent workstream/read-ws entry/parsed-of]})
  (Operation open-findings
    "The items of the newest findings round of the current generation's span that no later
     resolution entry names — the one reading of what a findings round still owes, for the
     position and the board's count alike."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:set :string]]
     :delegates [reading/open-findings workstream/read-ws entry/parsed-of]})
  (Operation ever-chose?
    "Whether a stage was ever chosen for the workstream — what tells work started once from work
     never started."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:stage :keyword]] :boolean]
     :delegates [reading/ever-chose? workstream/read-ws entry/parsed-of]})
  (Operation chosen-stage
    "The board stage a person or nido chose, while that choice still says where the work is: no
     record of the work is newer than it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:w :any]] [:maybe :keyword]]
     :delegates [reading/chosen-stage entry/parsed-of]})
  (Operation restored-at
    "The number of the newest reopen that undid a dismissal, or 0: what was recorded before it
     no longer counts toward where the ticket's triage stands."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:w :any]] :int]
     :delegates [reading/restored-at entry/parsed-of]})
  (Operation verdict
    "The newest verdict a person accepts or dismisses, and whether one did — or that the ticket
     was accepted as reported, with no verdict to cite."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:w :any]] [:maybe :map]]
     :delegates [reading/verdict workstream/entries-of]})
  (Operation born-scratch?
    "Whether the workstream was born a one-off: its ledger holds the birth entry."
    {:signature [:=> [:catn [:w :any]] :boolean]})
  (Operation activated?
    "Whether nido's recipe runs on the workstream: the newer of its :activated and :deactivated
     entries is an :activated one. Nothing drives, and nothing is owed on, one where it does not."
    {:signature [:=> [:catn [:w :any]] :boolean]
     :delegates [workstream/activation]})
  (Operation paused?
    "Whether a person's pause stands on the workstream."
    {:signature [:=> [:catn [:w :any]] :boolean]
     :delegates [workstream/pause]})
  (Operation deactivated?
    "Whether a person took nido's recipe off the workstream: the newer of its :activated and
     :deactivated entries is a :deactivated one. Its designs then no longer gate its landing."
    {:signature [:=> [:catn [:w :any]] :boolean]
     :delegates [workstream/activation]})
  (Operation person-started-at
    "When a person last started the workstream, as the ledger records it — its :activated entry, or
     a person's :in-progress choice or reopen, whichever is newest — or nil. What a conductor reads,
     beside a typed prompt, as a person's grant to conduct."
    {:signature [:=> [:catn [:w :any]] [:maybe :string]]
     :delegates [reading/person-started-at entry/parsed-of]})
  (Operation newest-findings
    "The newest findings round of the current generation's span as written — its number and the
     phase it belongs to are what the next round and its settling derive from. Fails closed on a
     round that cannot be read."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:w :any]] [:maybe :map]]
     :delegates [reading/newest-findings workstream/entries-of]})
  (Operation newest-build
    "The index row of the newest record of the change being built — a kind the registry's
     build-kinds names — or nil: what a review is judged after and a QA walk observes."
    {:signature [:=> [:catn [:w :any]] [:maybe :map]]
     :delegates [reading/newest-build]})
  (Operation qa-yardstick
    "What a workstream's QA plan cites and the QA reading counts plans by: for a slice, the recipe
     version it runs under on its drain, as {:recipe {:seq v}}; for every other workstream its
     governing design, as {:design {:seq n}} — or nil when it has neither. A slice's yardstick is
     never a :design, and nothing is written on its ledger to make one."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:w :any]] [:maybe :map]]
     :delegates [drain/slice? drain/slice-version governing-design]})
  (Operation qa*
    "The QA reading over a workstream's current span and QA yardstick, told by its caller
     whether the project declares :qa: its state — :off, :not-applicable, :owed, :failed or :passed
     — the newest plan citing that yardstick it stands on, with that plan's surface, the
     plan's walks recorded after the newest build, and, as :earlier, those recorded before it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:w :any] [:yardstick [:maybe :map]]
                        [:declared? :any]] :map]
     :delegates [reading/qa* workstream/entries-of]})
  (Operation qa
    "The QA reading, reading the workstream's current span and QA yardstick itself."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:declared? :any]] :map]
     :delegates [qa* qa-yardstick generation/current-span]})
  (Claim standing-has-one-derivation
    "Whether a design, a baseline or an intent stands, which findings are open, where a stage choice holds, which verdict waits and how the QA reads are each derived once, in reading-standing, from the ledger handed to it; record-standing's operation of the same name fetches that ledger — the index rows and every parsed entry of the kinds the reading weighs — and answers what the reading answers for it; a test asserts the two equal over the same ledgers."
    {:evidence "test" :kind "guarantee" :source "judged"}))
