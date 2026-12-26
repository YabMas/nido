(ns canvas.coordinator.reading.board
  "Self-spec: `nido.coordinator.reading.board` — a workstream's board row and the card it owes, as a
   pure reading."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.activity :as activity :refer [Observation]]
            [canvas.coordinator.reading.card :as card]
            [canvas.coordinator.reading.ledger :as ledger :refer [Ledger]]
            [canvas.coordinator.reading.naming :as naming]
            [canvas.coordinator.reading.phase :as phase]
            [canvas.coordinator.reading.pipeline :as pipeline]
            [canvas.coordinator.reading.standing :as standing]
            [canvas.coordinator.report.ask :as ask]
            [fukan.common.typing.malli]))

(Kind WorkstreamRow
  "One workstream as a surface shows it: its label, where it stands, whether it needs a person,
   how engaged it is, and what is underway against it right now.

   ENGAGEMENT AND ACTIVITY ARE TWO FACETS, not one. Engagement says whether anyone is engaged
   and whether they are waiting on you; activity says which of the things that can be underway
   IS. A row commonly carries an engagement and no activity — a human is in the session and has
   started nothing nido can name — and that is the resting state rather than a gap.

   DERIVED, never stored. A row is recomputed from the workstream and its sessions every time,
   which is why a board cannot show a stage the records do not support.")

(Module reading-board
  "One workstream's row on the board, whole, read over what its caller hands in: its record, its
   ledger, its units' sessions, what the core answers of it, its status and how a design of it
   stands. It fetches nothing.

   HIDES the order in which what places a row outranks what else would — a stuck run, an undecided
   proposal, the records' closure, the core's, the band its position gives — and which inputs a row
   asks for: a settled one that is not dismissed asks for neither its status nor a design's
   standing."
  {:child [WorkstreamRow]}
  (Operation entry->report
    "An index row's entry as a report to render: the event as written, or its text as markdown,
     which says so when it is a typed entry that does not read."
    {:signature [:=> [:catn [:ledger Ledger] [:entry :map]] :map]
     :delegates [ledger/cited ledger/text-at]})
  (Operation report-at
    "The entry at a seq as a report, or nil when the ledger holds none there."
    {:signature [:=> [:catn [:ledger Ledger] [:seq-n :any]] [:maybe :map]]
     :delegates [entry->report]})
  (Operation latest-report
    "A workstream's newest record of its work as a report, else its stored intake text, or nil."
    {:signature [:=> [:catn [:w [:maybe :map]] [:ledger Ledger]] [:maybe :map]]
     :delegates [ledger/newest-record entry->report]})
  (Operation answered-report
    "The report a gate's actions answer: the record the move a position owes a person was placed on,
     whatever was appended after it, else the report given."
    {:signature [:=> [:catn [:ledger Ledger] [:report [:maybe :map]] [:position [:maybe :map]]] [:maybe :map]]
     :delegates [report-at card/awaiting-human]})
  (Operation observation
    "What a workstream's activity is read from: the record facts, whether it is settled, its band,
     and what the core answers of it, with the deliberate wait it rests on."
    {:signature [:=> [:catn [:in :map] [:closed? :any] [:band [:maybe :keyword]] [:facts [:maybe :map]]] Observation]
     :delegates [card/person-lands? activity/owed-regardless?]})
  (Operation coordination "The row fields one activity sets."
    {:signature [:=> [:catn [:a :map]] :map]})
  (Operation finished?
    "Whether a workstream is finished for the board: closed for good or done, with no run of it stuck
     and no proposal of it awaiting the person."
    {:signature [:=> [:catn [:ledger Ledger] [:closure [:maybe :map]] [:stage [:maybe :keyword]] [:stuck? :any]]
                 :boolean]})
  (Operation row-settled?
    "Whether nothing is underway on a workstream: its records or the core closed it, but not between
     phases and with no proposal of it awaiting the person."
    {:signature [:=> [:catn [:ledger Ledger] [:closure [:maybe :map]] [:core-closed? :any]] :boolean]})
  (Operation phase-progress
    "Where a workstream is in its standing design's phase plan, nil when it has none that stands."
    {:signature [:=> [:catn [:ledger Ledger] [:standing-of ifn?]] [:maybe :map]]
     :delegates [standing/governing-design phase/progress]})
  (Operation claim-on-main
    "How the claim a :design states stands on main, by what was last noted of it on the drain: not
     looked for yet while nothing is noted of that design."
    {:signature [:=> [:catn [:noted [:maybe :map]] [:design :int]] :map]})
  (Operation place-claim
    "A position with how a claim waiting on the person stands on the project's main: its landing is
     the next move while main does not state it yet, could not be read or was not looked at for it."
    {:signature [:=> [:catn [:claim-landing [:maybe ifn?]] [:position [:maybe :map]]] [:maybe :map]]})
  (Operation with-status "A row with its band, position, phase and coordination."
    {:signature [:=> [:catn [:in :map] [:row :map] [:whole? :any]] :map]
     :delegates [standing/closure finished? row-settled? observation activity/of coordination
                 place-claim pipeline/owed-by phase-progress]})
  (Operation workstream-row
    "What a workstream is and where it came from; where it sits is `with-status`'s."
    {:signature [:=> [:catn [:in :map]] WorkstreamRow]
     :delegates [naming/label naming/tag naming/last-activity naming/ws-source standing/open-findings]})
  (Operation core-gate
    "The one card the asks the core holds make of a row: a stopped conductor's before any question."
    {:signature [:=> [:catn [:in :map] [:row :map]] [:maybe :map]]
     :delegates [card/error-of-asks card/gate-of-asks]})
  (Operation needs-gate
    "The card a row makes when no core ask does: its landing, its failed start or else its stall, or
     the move its position owes the person, with the Ask built for it."
    {:signature [:=> [:catn [:in :map] [:row :map]] [:maybe :map]]
     :delegates [card/landing-gate card/stall-gate card/gate-actions latest-report answered-report ask/ask]})
  (Operation row-gate
    "The card a row's activity puts on Needs you, or nil when it does not need the person."
    {:signature [:=> [:catn [:in :map] [:row :map]] [:maybe :map]]
     :delegates [core-gate needs-gate]})
  (Operation unread-gate
    "The card the core's ask makes of a workstream whose ledger cannot be read, from the core and the
     record alone."
    {:signature [:=> [:catn [:in :map]] [:maybe :map]]
     :delegates [standing/closure observation coordination core-gate naming/ws-source naming/label naming/tag]})
  (Operation settled? "Whether a row is settled with no run of it stuck."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation wind
    "The winding-down band's row of a finished workstream, less its live sessions."
    {:signature [:=> [:catn [:in :map]] :map]
     :delegates [naming/ws-source naming/label standing/closure]})
  (Operation still-live
    "A winding-down row with those of its sessions that are live, or nil when none is."
    {:signature [:=> [:catn [:wind :map] [:live [:set :string]]] [:maybe :map]]})
  (Operation entry
    "A workstream's row, whether it is settled or finished, the card it owes and its winding-down
     row."
    {:signature [:=> [:catn [:in :map]] :map]
     :delegates [workstream-row with-status settled? finished? card/owes-card? row-gate wind]}))
