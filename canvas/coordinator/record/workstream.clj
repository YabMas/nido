(ns canvas.coordinator.record.workstream
  "Self-spec: `nido.coordinator.record.workstream` — the source-agnostic spine."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.drain :as reading-drain]
            [canvas.coordinator.reading.goals :as goals]
            [canvas.coordinator.reading.ledger :as reading-ledger]
            [canvas.coordinator.reading.phase :as reading-phase]
            [canvas.coordinator.reading.standing :as standing-reading]
            [canvas.coordinator.record.clock :as clock]
            [canvas.coordinator.record.generation :as generation]
            [canvas.coordinator.record.session :as session]
            [canvas.coordinator.record.phase :as phase]
            [canvas.coordinator.record.state :as state :refer [Path]]
            [canvas.coordinator.record.entry :as entry]
            [canvas.coordinator.report :as report]
            [canvas.core.client :as client]
            [canvas.core.replica :as replica]
            [canvas.core.images :as images]
            [fukan.common.typing.malli]))

(Kind Workstream
  "A unit of work, whatever raised it: its stage, the external refs it answers to, and its
   append-only ledger.

   SOURCE-AGNOSTIC is the whole design. A Notion ticket, a GitHub issue, a Slack message and a
   scratch idea are all the same record with different `:external-refs`, which is why a lane can
   advance one without knowing where it came from.

   SHAPELESS. The closed malli schema in the code is validated on every write.")

(Kind LedgerEntry
  "One immutable append on a workstream's ledger: its `:seq`, its `:kind`, and the content
   holding what was said, kept by the core under that seq. The payload is a `LedgerEvent`; this is the envelope around it.

   Immutability is load-bearing rather than tidy: a design record CITES a baseline by seq, so an
   entry that could be rewritten would silently move the ground under every judgement made
   against it.")

(Kind UnitSession
  "One session of a workstream, as the core holds it: the session of one of its units, named as
   the core's provisioning names it, with where that provisioning has it (`:ready` is up) and
   whether its unit is open. A session no unit has is no workstream's."
  [:map [:name :string] [:unit :string] [:open? :boolean]
   [:status [:enum :none :ready :failed :stopped :destroyed]] [:cwd [:maybe :string]]])

(Kind WorkstreamUnit
  "One unit of a workstream, as the core holds it: the trigger whose fire opened it, if a fire
   did, whether it is open, and whether a landing is granted on it."
  [:map [:id :string] [:trigger {:optional true} :string] [:open? :boolean] [:landing? :boolean]])

(Module record-workstream
  "The workstream: its record, its stage, and the append-only ledger everything else cites.

   The ledger is the part with teeth, and the core holds it: identity and entries are core
   commands, committed by the core's writer and read back from its store. An append names the
   seq its author read, and the core refuses it when the ledger has moved since, so no two
   authors can number the same entry. The cross-record checks an append runs read other
   workstreams, so they run here, before the command, under a per-workstream lock that
   serialises nido's own multi-step writers; the core's compare-and-append is what makes the
   number right whatever holds the lock.

   Reads go through the READ contract, not the write one: an entry that was legitimately
   writable when it was written stays readable after the schema moves on, and a reader that
   cannot parse one gets nil rather than a throw.

   HIDES how a write's core command key is made: a fresh random one, or — while a write key is
   bound (with-write-key) — one of the write key, the workstream and the write, that command's
   key alone extended by how often a dispatch threw its refusal, and the id a create mints from it;
   and, under a bound write key, which units or asks a core-settlement function acts on — the
   ones recorded under the key when it holds a choice, else the ones it chose, recorded before
   any is acted on. The writes a
   Lane consumer makes (append-entry!, append-entry-once!, create!, advance-stage!, close!,
   delete!) keep their signatures and are keyed so inside a bound body."

  {:child [Workstream LedgerEntry UnitSession WorkstreamUnit]}
  (Operation with-write-key
    "Run a body with a write key bound beside the intake host's applied store for it — the counts
     of thrown refusals, one per refused core command key, and the choices of units or asks
     recorded under it: every core command issued in it — by a workstream write, or by the work
     plane's core-settlement (core-merged!, core-resolve!) — is keyed from the write key, the
     workstream and the write (its entry or command kind and what it acts on — the unit or ask,
     for a command on one, else the workstream — counted in order only among writes of that kind
     to that one target), and only a command whose key holds a count is extended by it, so a
     command that committed before is issued under the key it committed under; a create in it
     mints its id from that key."
    {:signature [:=> [:catn [:write-key :string] [:store :map] [:f fn?]] :any]})
  (Operation chosen-targets
    "The units or asks of a target — a workstream, or another choice a write makes once (the date a
     create mints its id under, a landing's outcome) — a command kind acts on: under a bound write
     key holding a choice for that target and kind, exactly the recorded ones, whatever is open
     now; under one holding none, those `choose` answers from the core's state, recorded in the
     applied store before any is acted on; outside a bound key, those `choose` answers."
    {:signature [:=> [:catn [:target :string] [:kind :keyword] [:choose fn?]] [:sequential :string]]})
  (Operation command-key
    "The key of the next core command of a kind on a target of a workstream: under a bound write
     key, {:key :base} — :base made of the write key, the workstream, the kind, the target and its
     place among this dispatch's writes of that kind to that target, :key that base extended by
     the count of thrown refusals the applied store holds for it; outside one, the default as
     {:key}, or nil."
    {:signature [:=> [:catn [:ws-key :any] [:kind :any] [:target :any] [:default [:? [:maybe :string]]]] [:maybe :map]]})
  (Operation refused!
    "Count, in the bound applied store, a refusal about to be thrown for a command-key, so the next
     dispatch issues that one command afresh; nothing outside a bound write key."
    {:signature [:=> [:catn [:k [:maybe :map]]] :any]})
  (Operation chosen
    "What the bound write key already chose for a target and kind (chosen-targets), or nil — none
     chosen yet, or no key bound: what tells a dispatch again that its own interrupted one began
     acting there, so it completes that work rather than stopping on state its own writes changed."
    {:signature [:=> [:catn [:target :string] [:kind :keyword]] [:maybe [:sequential :string]]]})
  (Operation outbound-once!
    "Make an outbound write (a Notion nudge, a page write), or a best-effort write attempted only
     once (a landing's :merged), at most once under the bound write key:
     marked in the applied store before it is made, never made once marked — a crash between the
     two loses that best-effort write. Outside a bound key it is made."
    {:signature [:=> [:catn [:mark :string] [:f fn?]] :any]})
  (Operation validate
    "The record, or a throw carrying malli's explanation."
    {:signature [:=> [:catn [:w Workstream]] Workstream]})
  (Operation mint-id
    "A workstream id, dated: outside a bound write key, with enough randomness that two minted in
     the same second do not collide; inside one (with-write-key), made from that key, so a create
     issued again under it mints the same id."
    {:signature [:=> [:catn] :workstream/id]
     :delegates [clock/now-iso]})
  (Operation turn-ws
    "The workstream the core turn this process runs in works on, from the environment the core
     gives every turn, or nil outside every turn."
    {:signature [:=> [:catn [:env [:? [:maybe [:map-of :string :string]]]]] [:maybe [:tuple :keyword :string]]]})
  (Operation asked-in-core?
    "Whether the core holds a question on a workstream the person has not answered."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :boolean]})
  (Operation sessions
    "The sessions of a workstream: one per unit the core holds for it, whatever became of the
     unit; none for a workstream the core holds none of."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:vector UnitSession]]})
  (Operation units
    "The units of a workstream: the trigger that opened each, whether it is open, whether a
     landing is granted on it, and whether that landing failed since the grant was last given — a
     turn of the unit, or a :landing step refused, the core marked with the occurrence of the
     grant held now; none for a workstream
     the core holds none of."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:vector WorkstreamUnit]]})
  (Operation session-places
    "Where each session of every workstream of a project ran — its workstream, its name, the
     unit's worktree and the session home nido writes for it — whether the unit is open or not,
     read in one request: what a reader of spend joins a person's conversation to its workstream
     by."
    {:signature [:=> [:catn [:project :project/id]] [:vector :map]]})
  (Operation of-session
    "The open workstream one of whose units has the named session, or nil — a person's own session
     is no workstream's."
    {:signature [:=> [:catn [:project :project/id] [:session-name :session/name]] [:maybe :workstream/id]]})
  (Operation read-ws
    "One workstream by id, or nil: its identity and its ledger's index as the core holds them,
     without the stored status fields older records carry — read through this process's copy of
     the core; a read under the workstream's lock always asks the core."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe Workstream]]
     :delegates [replica/state]})
  (Operation project-records
    "Every workstream record of a project the core holds, in id order, read in one request — the
     open ones only on request, as the core's summary says — with every closure's entry fetched
     beside it."
    {:signature [:=> [:catn [:project :project/id] [:opts [:? :map]]] [:vector Workstream]]
     :delegates [replica/project entry/prime!]})
  (Operation landings-paid
    "When an upgrade paid for the landing each workstream of a project queued last, by workstream and
     commit: none for one no upgrade has paid for."
    {:signature [:=> [:catn [:project :project/id]] [:map-of [:tuple :workstream/id :string] :int]]
     :delegates [replica/project]})
  (Operation project-work
    "Every workstream of a project the core holds, in id order, read in one request: each its
     record, its units' sessions and its turns, each turn's id, unit and status — the work a
     read model joins measured use to."
    {:signature [:=> [:catn [:project :project/id]] [:vector [:map [:record Workstream]
                                                              [:sessions [:vector UnitSession]]
                                                              [:turns [:vector :map]]]]]
     :delegates [replica/project entry/prime!]})
  (Operation recipe-binding
    "The recipe a workstream runs — :qa and :landing as its project's registry declared them when
     it was bound: as it opened, at its newest activation, or by the backfill — read from the
     core, so an edit to the registry moves no workstream already bound; nothing for one bound to
     nothing, which no reader may take for a declaration."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe [:map [:qa :any] [:landing :any]]]]
     :delegates [replica/state]})
  (Operation unbound
    "The workstreams of a project the core holds and has bound to no recipe, closed ones included,
     in id order."
    {:signature [:=> [:catn [:project :project/id]] [:vector :workstream/id]]
     :delegates [replica/project]})
  (Operation backfill-bindings!
    "Bind every workstream of a project bound to no recipe to what the registry declares now, each
     recorded as a backfill; one the core already bound keeps its binding. Answers how many it bound
     and how many the core refused."
    {:signature [:=> [:catn [:project :project/id]] [:map [:bound :int] [:refused :int]]]
     :delegates [unbound]})
  (Operation over-project
    "Call a function with a project's records read in one request, inside a view of this process's
     copy of the core: every read-ws of one of them in its extent answers from that read outside
     the append lock."
    {:signature [:=> [:catn [:project :project/id] [:f fn?]] :any]
     :delegates [project-records replica/within]})
  (Operation record-of-state
    "The workstream record a committed core state holds for an id — what read-ws answers for it —
     or nil, for a reader the core handed states in bulk."
    {:signature [:=> [:catn [:ws-id :workstream/id] [:state :map]] [:maybe Workstream]]})
  (Operation create!
    "Mint an id and persist a fresh workstream, holding no status — where it is placed, chosen to
     be or settled is what its ledger comes to record. Inside a bound write key (with-write-key)
     the id is minted from that key and the command keyed from it."
    {:signature [:=> [:catn [:project :project/id] [:base :map]] Workstream]
     :delegates [mint-id validate client/command! clock/now-iso]})
  (Operation advance-stage!
    "Choose a stage for a workstream: append a :stage-set entry naming it and who decided. A no-op
     when the newest choice already names it, so a repeated event does not litter the ledger. A
     person's choice is recorded even then, validated like any other, save their start while an
     earlier one still says where the work is: once work moved past it, a start is recorded again."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:new-stage :keyword]
                      [:by [:? [:enum :person :nido :backfill]]]] Workstream]
     :delegates [read-ws newest-choice append-lock-path]})
  (Operation set-facets!
    "Overwrite a workstream's classification facets."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:facets :map]] Workstream]
     :delegates [read-ws client/command!]})
  (Operation set-title!
    "Overwrite a workstream's generated display title, with the basis it was generated from."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:text :string]
                      [:basis :string]] Workstream]
     :delegates [read-ws client/command!]})
  (Operation clear-title!
    "Remove a workstream's generated display title."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] Workstream]
     :delegates [read-ws client/command!]})
  (Operation close!
    "Settle a workstream: append a :closed entry naming the outcome."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:outcome :keyword]] Workstream]
     :delegates [read-ws append-lock-path]})
  (Operation close-when!
    "Settle a workstream with the outcome, as close! does, when a decision on the workstream read
     under its append lock answers truthy — the reading, the decision and the close one step, so
     what the decision does on that reading is taken on a ledger no other append moves until the
     close is written. Answers whether it closed."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:outcome :keyword]
                            [:decide [:=> [:cat Workstream] :any]]] :boolean]
     :delegates [read-ws append-lock-path]})
  (Operation dismiss!
    "Take a workstream off the radar for a person: closed in the core, what runs on it stopped, and
     then settled :dismissed on its ledger."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] Workstream]
     :delegates [closure append-lock-path]})
  (Operation carry-close!
    "Close a workstream in the core as its ledger already holds it closed, where the core still
     holds it open and `over?` says nothing on it has still to finish; the asks that withdrew, nil
     where it closed nothing."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]
                            [:over? [:=> [:cat :map :keyword] :any]]] [:maybe [:vector :map]]]
     :delegates [read-ws closure append-lock-path]})
  (Operation restore!
    "Undo a dismissal for a person: reopened in the core, then on its ledger at :triaging."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] Workstream]
     :delegates [closure newest-choice append-lock-path]})
  (Operation reopen!
    "Un-settle a workstream: append a :reopened entry naming the stage chosen for it, after which
     its close no longer stands."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:stage :keyword]] Workstream]
     :delegates [read-ws closure newest-choice append-lock-path]})
  (Operation activation
    "A person's last word on nido's recipe for a workstream — :activated or :deactivated, the
     newer of the two entries — or nil when neither was said."
    {:signature [:=> [:catn [:w :any]] [:maybe [:enum :activated :deactivated]]]
     :delegates [standing-reading/activation]})
  (Operation activate!
    "Record a person's grant that nido's recipe runs on a workstream: an :activated entry, written
     only while the recipe does not run and never on a closed workstream. Given a function, it runs
     under the append lock once the grant stands, so a core command it issues follows from a ledger
     no close has moved since. Given a unit, the entry names it as the one this activation opens."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:session [:maybe :string]]
                            [:then [:? :any]] [:unit [:? :string]]] Workstream]
     :delegates [read-ws closure activation append-lock-path]})
  (Operation pause
    "A person's standing pause on a workstream: its newest :paused index row with no :resumed
     after it, or nil."
    {:signature [:=> [:catn [:w :any]] [:maybe :map]]
     :delegates [standing-reading/pause]})
  (Operation pause!
    "Record a person's choice not to push a workstream forward for now: a :paused entry with
     their note, written only while no pause stands and never on a closed workstream. Given a
     function, it runs under the append lock once the pause stands."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:note [:maybe :string]]
                            [:then [:? :any]]] Workstream]
     :delegates [read-ws closure pause append-lock-path]})
  (Operation resume!
    "Lift a person's pause: a :resumed entry, written only while a pause stands. Given a function,
     it runs under the append lock once the pause is lifted."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:then [:? :any]]] Workstream]
     :delegates [read-ws pause append-lock-path]})
  (Operation deactivate!
    "Record a person taking nido's recipe off a workstream: a :deactivated entry, written only
     while the recipe runs. Given a function, it runs under the append lock once the recipe is off."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:session [:maybe :string]]
                            [:then [:? :any]]] Workstream]
     :delegates [read-ws activation append-lock-path]})
  (Operation append-lock-path
    "The lock serialising appends to ONE workstream — per workstream, so two unrelated ones
     never queue behind each other."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] Path]
     :delegates [state/append-lock-path]})
  (Operation newest-record
    "The index row of the newest entry that records the work rather than a status decision —
     what every reader asking `what happened last` means."
    {:signature [:=> [:catn [:w Workstream]] [:maybe :map]]
     :delegates [reading-ledger/newest-record]})
  (Operation newest-goal
    "The goal the newest :intent entry states, or nil — what the work is for, once anyone has
     said."
    {:signature [:=> [:catn [:w Workstream]] [:maybe :string]]})
  (Operation append-entry!
    "Append an immutable entry and record it in the index, under the workstream's lock. Answers
     the seq the core committed it at — which entry this append wrote, since the ledger's newest
     entry, reread once the lock is released, may be another writer's."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:entry :map] [:content :string]] :int]
     :delegates [append-lock-path read-ws client/command! report/entry-payload
                 generation/opened-by generation/current generation/generation-of
                 generation/closed-design generation/fixed-ids generation/defining-ids]})
  (Operation append-stamped!
    "Append a :tension, :accord, :withdrawal, :recut or :conduct-decision whose writer its caller stamped — with
     appending!, the one path these kinds join a ledger by, which the generic appends refuse. Every other check an
     append makes holds. The payload may be a function of the workstream read under the lock, so
     a writer is stamped against the generation its entry joins."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]
                       [:payload [:or :map [:=> [:cat Workstream] :map]]]] :int]
     :delegates [append-lock-path read-ws
                 generation/opened-by generation/current generation/generation-of
                 generation/closed-design generation/fixed-ids generation/defining-ids]})
  (Operation appending!
    "Answer a function, under the workstream's append lock, of the workstream read under it, a check
     throwing what appending an entry now would throw and writing nothing, and an append against the
     ledger as the last append left it — a stamped kind on append-stamped!'s terms — so a caller
     checks every entry before writing any, writes several, and acts on each once it is taken, as
     one step no other append or design approval falls between."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:f [:=> [:cat :map] :any]]] :any]
     :delegates [append-lock-path read-ws]})
  (Operation appending-drain!
    "Answer a function, under the workstream's append lock, of the workstream read under it and an
     append that takes only a drain's kinds, and the :blocker a drain's escalated misfit raises — the
     one path a drain's kinds join a ledger by, which the generic appends refuse. Every other check
     an append makes holds."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:f [:=> [:cat :map] :any]]] :any]
     :delegates [append-lock-path read-ws]})
  (Operation appending-establish!
    "Answer a function, under the workstream's append lock, of the workstream read under it and an
     append that takes only an Establish workstream's kinds — the one path they join a ledger by,
     which the generic appends refuse. Every other check an append makes holds."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:f [:=> [:cat :map] :any]]] :any]
     :delegates [append-lock-path read-ws]})
  (Operation stands-landed?
    "Whether a workstream stands landed, its last phase included. The one landed reading of a slice."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :any]] :any]
     :delegates [read-ws reading-drain/landed?]})
  (Operation phase-opened-at
    "When the phase a workstream is in was opened, or nil in its first or with none."
    {:signature [:=> [:catn [:w :any]] [:maybe :string]]
     :delegates [reading-phase/opened-at]})
  (Operation between-phases?
    "Whether a workstream is closed between phases: one landed, the next waiting on its gate."
    {:signature [:=> [:catn [:w :any]] :boolean]
     :delegates [reading-drain/between-phases?]})
  (Operation reopened?
    "Whether a workstream is open because it was reopened, and has not landed since."
    {:signature [:=> [:catn [:w :any]] :boolean]
     :delegates [reading-drain/reopened?]})
  (Operation said-by-drain
    "What a slice's drain says of it, each worked out when asked, or nil when it is no slice or its
     drain cannot be read."
    {:signature [:=> [:catn [:project :project/id] [:w :any]] [:maybe :map]]
     :delegates [read-ws stands-landed? phase-opened-at reading-drain/slice-birth reading-drain/said-of]})
  (Operation slice-review-passed?
    "Whether a slice's newest review of its batch, in the phase it is in, passed, against the batch as
     it holds it now. A newer unresolved review withdraws an older pass. The one reading of a slice's
     readiness."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [said-by-drain reading-drain/slice-review-passed?]})
  (Operation slice-unlandable
    "Why a slice may not land yet — a plan its plan rests on not started as a landed slice
     (:rests-unlanded), else its review not passed (:not-ready) — or nil. The one predicate of a
     slice being landable: its landing's append, lane-drain's ask and the pre-push gate read it."
    {:signature [:=> [:catn [:project :project/id] [:w :any]] :any]
     :delegates [said-by-drain reading-drain/slice-unlandable]})
  (Operation holding-ledger
    "Answer a function of the workstream read under its append lock — the lock every append holds — so what it decides from that read stays true while it runs."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:f [:=> [:cat Workstream] :any]]] :any]
     :delegates [append-lock-path read-ws]})
  (Operation append-sent-back!
    "Append a :sent-back — the person's word sending a landing back for rework — only if the
     ledger's latest entry is still the one the send-back verb read the position at, through the
     core's one :send-back commit that also withdraws the operator asks named and spends the :merge
     grant the verb read held. The kind's one writer: every generic append refuses it. Answers the
     seq committed, or a refusal — the ledger moved, or the core refused — having written nothing."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:expected-seq :int] [:sent-back :map] [:opts :map]] [:or :int :map]]
     :delegates [append-lock-path read-ws client/command! report/entry-payload]})
  (Operation append-landing-refused!
    "Append a :landing :refused, under the workstream's lock, leaving the core's :merge grant held.
     Answers the seq committed, or a refusal, having written nothing."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:refused :map]] [:or :int :map]]
     :delegates [append-lock-path read-ws report/entry-payload]})
  (Operation open-phase!
    "Append a :phase-gate and reopen the workstream, under its lock and in one write of the
     record — the kind's one writer. Refused unless the workstream is closed :between-phases, the evidence is not blank, and the
     gate opens the phase immediately after the current one of the plan it cites."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:gate :map]] Workstream]
     :delegates [append-lock-path read-ws client/command! phase/progress]})
  (Operation latest-seq
    "The seq of the newest entry on a workstream's ledger as the core holds it now, or 0 — what an
     author names as the entry it read before appending after it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :int]
     :delegates [read-ws]})
  (Operation ledger-stamp
    "A value that moves whenever a workstream's ledger or identity does, for a cache keyed on what
     changed."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :any]
     :delegates [read-ws]})
  (Operation entry-text
    "The content of one entry of a workstream record, as it was written, or nil."
    {:signature [:=> [:catn [:w :any] [:seq-n :int]] [:maybe :string]]
     :delegates [entry/text]})
  (Operation check-entry
    "Throw what an append of this entry would throw now, and write nothing — for an author checking
     a record before handing it over, never a guard in place of the append's own."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:entry :map] [:content :string]] :nil]
     :delegates [read-ws report/entry-payload]})
  (Operation append-entry-holding-claim!
    "Append only while the review run named still holds the workstream's review claim: the core
     decides the claim and the write in one step, so a run whose claim lapsed and was taken by
     another writes nothing, and a newer review's entry is never followed by an older one's.
     Answers the seq committed, or a refusal naming the loop that holds the claim."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:run-id :string] [:entry :map] [:content :string]] [:or :int :map]]
     :delegates [append-lock-path read-ws client/command! report/entry-payload
                 generation/opened-by generation/current generation/generation-of
                 generation/closed-design generation/fixed-ids generation/defining-ids]})
  (Operation append-entry-at!
    "Append only if the ledger's latest entry is still the one the caller read. The optimistic
     lock that stops two people deciding the same thing from both writing the decision. Answers
     the seq committed, or a refusal naming the ledger's latest seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:expected-seq :int] [:entry :map] [:content :string]] [:or :int :map]]
     :delegates [append-lock-path read-ws client/command! report/entry-payload
                 generation/opened-by generation/current generation/generation-of
                 generation/closed-design generation/fixed-ids generation/defining-ids]})
  (Operation append-entry-once!
    "Append an entry only when none of its kind is already the one the caller's identity names — an
     entry an interrupted append wrote included, which a read holds — rather than write a second.
     Answers {:appended seq} or {:existing seq}."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:entry :map] [:content :string] [:same? :any]] :map]
     :delegates [append-lock-path read-ws entry/every-of
                 generation/opened-by generation/current generation/generation-of
                 generation/closed-design generation/fixed-ids generation/defining-ids]})
  (Operation latest-entry
    "The most recent entry of a kind, parsed through the READ contract. nil when there is none,
     and nil when the one that is there no longer parses."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:kind :keyword]] [:maybe LedgerEntry]]
     :delegates [read-ws report/parse-event]})
  (Operation unstamp
    "Strip what the readers ADD on the way out, leaving what was written. What you hand back to
     a writer, so a round trip does not persist the reader's own annotations."
    {:signature [:=> [:catn [:entry LedgerEntry]] :map]})
  (Operation entries-of
    "Every entry of a kind, oldest first, each parsed through the READ contract."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:kind :keyword]] [:sequential LedgerEntry]]
     :delegates [read-ws entry/parsed-of]})
  (Operation every-entry-of
    "Every entry of a kind as `entries-of` answers them, for a writer that appends only what is not
     there yet: refused where the content of one could not be read."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:kind :keyword]] [:sequential LedgerEntry]]
     :delegates [read-ws entry/every-of]})
  (Operation try-each!
    "Do one thing for each of several workstreams, every one tried whatever another throws, and
     throw once all were tried where any did, naming those not done."
    {:signature [:=> [:catn [:what :string] [:f :any] [:ids [:sequential :string]]] [:sequential :any]]})
  (Operation entry-at-seq
    "The entry at one position, parsed through the READ contract — how a record cites another
     and gets back what it cited rather than what has since been written."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:seq-n :int]] [:maybe LedgerEntry]]
     :delegates [read-ws report/parse-event]})
  (Operation inherited-delta
    "The design delta a forked unit's own design is laid over: the delta of the design its :fork
     cites, over what that design's workstream inherited in turn. nil for a unit not forked, or
     forked from a design written before the Design stage, which holds no delta."
    {:signature [:=> [:catn [:project :project/id] [:w :any]] [:maybe :map]]
     :delegates [read-ws]})
  (Operation design-claim-ids
    "The claim ids of the design at a position, as its effective model holds them — the one set a
     trail record's :claims may name from, which the append checks and a review entry's writer
     both read. Empty for no design, or one whose model holds no claims."
    {:signature [:=> [:catn [:w :map] [:design-seq [:maybe :int]]] [:set :string]]})
  (Operation amended-seqs
    "The positions of the entries a review loop's amender wrote, read off the index stamp the loop
     alone sets — how a reader tells an amender's rewrite from a person's reply."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:set :int]]
     :delegates [read-ws]})
  (Operation list-ids
    "Every workstream id a project has in the core, from one read of every workstream of it."
    {:signature [:=> [:catn [:project :project/id]] [:vector :workstream/id]]
     :delegates [replica/project]})
  (Operation delete!
    "Discard a workstream in the core, then remove its directory and everything in it — its
     sessions and Runs. Idempotent. An open unit or a turn still running on it stops the
     discard — a merged or retracted unit does not: the core refuses, the refusal is
     thrown, and nothing is removed."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :any]
     :delegates [client/command! state/workstream-dir]})
  (Operation find-by-ref
    "The workstream answering to an external ref from a named adapter, or nil."
    {:signature [:=> [:catn [:project :project/id] [:adapter :keyword] [:external-id :string]] [:maybe Workstream]]
     :delegates [project-records]})
  (Operation own-pr
    "The :github ref of a workstream naming a pull request — as `owner/repo#n`, or as `n` when
     exactly one of its refs has that number — or nil: what nido knows as the workstream's own PR."
    {:signature [:=> [:catn [:w :any] [:pr :string]] [:maybe :map]]})
  (Operation unspent-grants
    "The grants a person gave the sessions of a workstream that are still unspent, each as its act
     (:kind) and the :seq of the entry that gave it: the :grants of its :blocker-answered and
     :grant entries that are the person's own acts — not an answer nido recorded for an act, an
     entry nido wrote, or a grant a design round carried forward — each unspent until an entry of
     its act's spending kind follows it (:intent by an :intent, :merge by a :merged or a :sent-back). The one
     reading of a grant's spending: the conductor's refusal and instruction and the pipeline's
     position all read it here."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]]
                 [:sequential [:map [:kind :keyword] [:seq :int]]]]
     :delegates [standing-reading/unspent-grants read-ws]})
  (Operation find-by-ref-id
    "The workstream carrying this external id, whichever adapter raised it."
    {:signature [:=> [:catn [:project :project/id] [:external-id :string]] [:maybe Workstream]]
     :delegates [project-records]})
  (Operation newest-choice
    "The newest stage choice on a workstream, whatever has been recorded since."
    {:signature [:=> [:catn [:w :any]] [:maybe :map]]
     :delegates [standing-reading/newest-choice entry/parsed-of]})
  (Operation closure
    "The newest :closed entry, unless a :reopened or a :phase-gate came after it — how the ledger
     says a workstream stands settled, read off its entries and never off a stored field."
    {:signature [:=> [:catn [:w :any]] [:maybe :map]]
     :delegates [standing-reading/closure]})
  (Operation shut?
    "Whether a workstream is closed, by the core or on its ledger — for a reader that must not take
     one the core closed as open because its ledger does not say so yet."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :boolean]
     :delegates [read-ws closure]})
  (Operation find-or-mint-by-ref!
    "The workstream carrying this external id, minting a minimal one when none does — the spine
     every ticket-keyed write shares, so intake-triage and pickup-drive land on one workstream.
     Of two callers racing on one id, one mints and the other answers what it minted."
    {:signature [:=> [:catn [:project :project/id] [:external-id :string] [:ref [:? :map]]] Workstream]
     :delegates [find-by-ref-id create! client/project-states]}
    (Claim racing-mints-make-one-workstream
      "However many callers ask find-or-mint-by-ref! for one external id of a project at once, in one process or several, at most one workstream is minted for it and every one of them is answered that workstream: each looks again and mints as one step no other mint by ref of the project falls between, and that look asks the core, so a copy of the core that has not heard of the mint yet, or a view frozen before it, never makes a second."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation append-to-ref!
    "Append to whichever workstream carries this external id, minting it when none does — how an
     inbound event reaches its workstream without the caller knowing the id."
    {:signature [:=> [:catn [:project :project/id] [:external-id :string] [:entry :map] [:content :string]] [:maybe :int]]
     :delegates [find-or-mint-by-ref! append-entry!]})
  (Operation add-ref!
    "Append an external ref, deduped on adapter and id.

     A GitHub ref carries a second obligation: it IS the pull request, so stamping it also files
     the `:pr-opened` event. Those were two steps in a skill once and diverged exactly as you
     would expect — the ref is load-bearing, so it always landed; the ledger event was merely
     informative, so it was dropped on more than half the PRs. One fact, one call.

     The event cites the design the PUBLISHED work was done under — the one the publisher names
     in `:opts`, else the one an implementation record listing the PR names — and never the
     newest design, which may have been appended while that work was being done. Where nothing
     names one on a ledger holding a design, the ref is stamped and the event skipped rather
     than guessed.

     One mark per SHIPMENT, and a shipment is per design: a ref whose published design already
     has a mark outstanding (no `:merged` after it) adds none, so a stack's layers mark it once,
     while a rebuild under a newer design is marked though an earlier design's PR is still open —
     the trail counts only marks citing the current design.

     `:opts` is OPTIONAL rather than a second arity: the two-arity form is a defaults chain, and
     `[:?]` describes the contract where `[:function …]` would describe the implementation."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:ref :map]
                            [:opts [:? [:maybe :map]]]] Workstream]
     :delegates [read-ws client/command! append-entry!]})
  (Operation unit-of
    "The unit an entry belongs to, addressed by its root goal's `:seq` — or nil where the
     entry is the WORKSTREAM's rather than any unit's.

     A workstream may hold more than one goal-to-implementation unit, and this is what tells
     them apart. The unit is the citation closure rooted at a goal — an `:intent`, the one
     kind a baseline's and a design's `:intent` may cite: a baseline cites its goal, a design
     cites its baseline and its goal, an implementation and a review cite the design they were
     made under, and an intent citing `:supersedes` continues its unit while one citing
     one marked `:independent` opens another. Only the first intent on a workstream carries
     neither: the append refuses a later one that does not say which it means. The append boundary refuses a
     record reaching more goals than any one of its citations does, so the partition is
     established by CONSTRUCTION rather than asserted here. A record from before that boundary reaching several goals is the
     workstream's, like one reaching none, and so is everything citing it.

     A landing is outside the closure, not missing from it. A `:pr-opened` and a `:merged`
     NAME the design whose work they carry and stand on none of it, so they reach no root and
     are the workstream's — as are a triage, a note and a blocker, which stand on nothing at
     all.

     Resolved and never stored, for the reason every other reading over this ledger is
     derived: a field beside the citations would be a second answer to a question the graph
     already settles, and the one that drifts."
    {:signature [:=> [:catn [:w Workstream] [:seq-n :int]] [:maybe :int]]})
  (Operation goal-amendment
    "How far the amendment of a goal has got, read off citations alone and within that goal's
     unit: the live goal of the chain the given intent is on, the goal it replaced, and the
     unit's newest baseline and its newest design in the current generation's span with whether
     each still reaches a replaced goal. nil when nothing in the unit was built on a replaced goal.
     Facts only — which stages they leave owed, and whether a replacement was judged, are the
     arc's to say."
    {:signature [:=> [:catn [:w Workstream] [:goal-seq :int]] [:maybe :map]]
     :delegates [goals/amendment]})
  (Operation holds-design?
    "Whether a workstream holds a :design at all — a PRESENCE CHECK, and never a citation
     source.

     Every trail record is about work, and cites what that work named: a PR the design its
     publisher names, a merge the PR's own records, a review the design its rounds judged
     against. When nothing names one the writer skips the record and says so, because append
     order is not evidence of which design work was done under; all it needs to know is whether
     a citation was owed at all. A boolean on purpose, so no writer can read it as `which
     design`. PUBLIC because the :pr-opened writer, the merge poller and the review loop each
     ask it, and three implementations of `does this ledger hold a design` would drift."
    {:signature [:=> [:catn [:w Workstream]] :boolean]})
  (Operation keep-screenshot!
    "Keep a QA walk's screenshot under the QA screenshot root, which this module alone names, and
     answer the digest a walk result names it by — or core-images' refusal when its bytes do not
     hash to it."
    {:signature [:=> [:catn [:shot [:map [:mime :string] [:digest :string] [:data :string]]]]
                 [:or :string [:map [:refused :keyword] [:digest :any]]]]
     :delegates [images/put!]})
  (Operation screenshot
    "The QA screenshot kept by a digest, with its media type, or nil."
    {:signature [:=> [:catn [:digest :any]] [:maybe :map]]
     :delegates [images/fetch]}))
