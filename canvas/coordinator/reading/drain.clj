(ns canvas.coordinator.reading.drain
  "Self-spec: `nido.coordinator.reading.drain` — where a drain and its slices stand, as a pure reading."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.ledger :as ledger :refer [Ledger]]
            [canvas.coordinator.reading.phase :as phase]
            [canvas.coordinator.reading.standing :as standing]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module reading-drain
  "Where a drain and its slices stand on their recipes, read off the ledgers it is handed. A drain's
   position is its own ledger's alone; a slice's joins its ledger with what its drain says of it and
   its units, both handed in. It fetches nothing, so the core can derive it as a relation, and the
   work plane's readers, through record-drain and record-workstream, are told the same."
  (Operation slice-birth
    "The slice's birth entry — its drain, starting recipe version and plan — or nil."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [ledger/of-kind]})
  (Operation recipe
    "The drain's current recipe, its newest, or nil."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [ledger/newest-where]})
  (Operation version
    "The drain's recipe version: the seq of its current recipe, or nil while it has none."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [recipe]})
  (Operation proposals
    "Every recipe proposal, oldest first, each marked with how it stands: approved, rejected with its
     reason, pending, or passed over."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [ledger/of-kind version]})
  (Operation pending-proposals
    "The proposals newer than the current recipe that nothing approved or rejected."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [proposals]})
  (Operation newest-census
    "The newest census citing the current recipe, or nil."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [ledger/newest-where version]})
  (Operation claim-approval
    "The drain's newest claim approval, or nil while none is."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [ledger/newest-where]})
  (Operation pending-claim
    "The drain's claim waiting on the person: its newest design that establishes something, written
     after its newest claim approval, or nil."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [ledger/newest-where claim-approval]})
  (Operation standing-returns
    "The returns of a slice newer than its newest clearance, in the phase it is in, oldest first."
    {:signature [:=> [:catn [:ledger Ledger] [:slice-id :any] [:opened [:maybe :string]]] :any]
     :delegates [ledger/of-kind phase/made-since?]})
  (Operation cleared?
    "Whether a slice stands cleared: cleared in the phase it is in, and not returned since."
    {:signature [:=> [:catn [:ledger Ledger] [:slice-id :any] [:opened [:maybe :string]]] :any]
     :delegates [ledger/of-kind phase/made-since? standing-returns]})
  (Operation landing-requests
    "nido's landing requests on the drain for a slice's landing of the phase it is in, oldest first."
    {:signature [:=> [:catn [:ledger Ledger] [:slice-id :any] [:opened [:maybe :string]]] :any]
     :delegates [ledger/of-kind phase/made-since?]})
  (Operation batch-held
    "The instances a plan's batch holds after the drain's moves, oldest first."
    {:signature [:=> [:catn [:plan :any] [:moves :any]] [:vector :string]]})
  (Operation drain-standing
    "Where the drain stands beneath its pending proposals: its claim first, then its recipe, its
     census and what is left."
    {:signature [:=> [:catn [:ledger Ledger]] :keyword]
     :delegates [newest-census pending-claim claim-approval version]})
  (Operation exit-holds?
    "Whether the drain's exit holds: its newest census under the current recipe reads zero and names
     no instance unbound."
    {:signature [:=> [:catn [:ledger Ledger]] :boolean]
     :delegates [newest-census]})
  (Operation autonomy
    "The drain's mode: autonomous on a claim and version, or supervised, with what a grant lapsed from."
    {:signature [:=> [:catn [:ledger Ledger]] :map]
     :delegates [ledger/entry-at claim-approval version]})
  (Operation autonomous?
    "Whether the drain is autonomous now."
    {:signature [:=> [:catn [:ledger Ledger]] :boolean]
     :delegates [autonomy]})
  (Operation graduation-owed
    "The computed generics the drain's exit owes a graduation for, sorted."
    {:signature [:=> [:catn [:ledger Ledger]] [:vector :string]]
     :delegates [ledger/of-kind claim-approval]})
  (Operation drain-position
    "Where the drain stands on the drain recipe: its claim, then a pending proposal, then its
     standing, an autonomous drain whose exit holds and owes no graduation closing."
    {:signature [:=> [:catn [:ledger Ledger]] :keyword]
     :delegates [drain-standing pending-proposals autonomous? exit-holds? graduation-owed]})
  (Operation drain-placement
    "What places the drain on its recipe: its position, with the seqs of the records a person may owe
     a move over."
    {:signature [:=> [:catn [:ledger Ledger]] :map]
     :delegates [drain-position pending-proposals pending-claim newest-census]})
  (Operation between-phases?
    "Whether the workstream is closed between phases: one landed, the next waiting on its gate."
    {:signature [:=> [:catn [:ledger Ledger]] :boolean]
     :delegates [standing/closure]})
  (Operation landed?
    "Whether the workstream stands landed, its last phase included."
    {:signature [:=> [:catn [:ledger Ledger]] :boolean]
     :delegates [standing/closure standing/governing-design between-phases? phase/since-opened? phase/landing-outcome]}
    (Claim landed-means-its-last-phase
      "landed? answers true for a workstream in exactly these cases: it is closed done; or it is not closed between phases, its ledger holds a :merged written after its newest :phase-gate — any :merged where it holds no gate — and its governing design plans no phase after the one it is in, a workstream with no phased design having the one. So a merge of any phase but the plan's last leaves it unlanded, between phases and while the next is open, and one reopened after it landed stands landed still."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation reopened?
    "Whether the workstream is open because it was reopened: it is closed no more, and no :merged came
     after its newest :reopened."
    {:signature [:=> [:catn [:ledger Ledger]] :boolean]
     :delegates [standing/closure]})
  (Operation rests-unlanded
    "The plans a plan rests on that were not started as a slice that stands landed."
    {:signature [:=> [:catn [:plan :any] [:landed-plan? :any]] [:vector :any]]})
  (Operation said-of
    "What a drain's ledger says of one of its slices, each worked out when asked: whether it is
     cleared, whether the drain is autonomous, how often its landing was requested, the batch its plan
     holds now, and the plans that one rests on that have not landed."
    {:signature [:=> [:catn [:ledger Ledger] [:slice-id :any] [:opened [:maybe :string]] [:plan-seq :any] [:landed? :any]] :map]
     :delegates [cleared? autonomous? landing-requests batch-held rests-unlanded ledger/cited ledger/of-kind]})
  (Operation slice-review-passed?
    "Whether the slice's newest review of its batch, in the phase it is in, passed, held to every
     instance the batch holds now."
    {:signature [:=> [:catn [:ledger Ledger] [:batch :any]] :boolean]
     :delegates [slice-birth ledger/newest-where phase/since-opened?]})
  (Operation slice-unlandable
    "Why the slice may not land yet, or nil when it may: a plan its plan rests on has not landed, else
     its review has not passed."
    {:signature [:=> [:catn [:ledger Ledger] [:drain :any]] :any]
     :delegates [slice-birth slice-review-passed?]})
  (Operation landing-under-way?
    "Whether a slice whose units these are has a landing under way: a unit holds the :merge grant, and
     none holding it has that grant's landing failed."
    {:signature [:=> [:catn [:units :any]] :boolean]})
  (Operation slice-closed?
    "Whether the slice's own ledger closed it for good, and nothing opened it since."
    {:signature [:=> [:catn [:ledger Ledger]] :boolean]
     :delegates [standing/closure]})
  (Operation slice-placement
    "What places the slice on its recipe: its position, and whether its newest review of its batch
     passed against the batch as its drain holds it now, where that batch can be read."
    {:signature [:=> [:catn [:ledger Ledger] [:held :map]] :map]
     :delegates [slice-position slice-review-passed?]})
  (Operation slice-position
    "Where the slice stands on the slice recipe: closed, landing, cleared, reviewed, implemented, being
     implemented or started."
    {:signature [:=> [:catn [:ledger Ledger] [:held :map]] :keyword]
     :delegates [slice-closed? landing-under-way? slice-unlandable slice-review-passed? ledger/current-span phase/since-opened?]}
    (Claim a-closed-slice-no-longer-follows-its-drain
      "slice-position answers :slice-closed for a slice whose own ledger closed it for good, and asks nothing of its drain or its units, so no later entry on the drain moves it. A slice whose ledger reopened it after that close, one closed :between-phases and one the core closed while its ledger did not are placed as a slice never closed is."
      {:evidence "test" :kind "guarantee" :source "judged"})))
