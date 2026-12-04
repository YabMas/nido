(ns canvas.tasks.nido-workstream
  "Self-spec: `tasks.nido-workstream` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.lane.landing :as landing]
            [canvas.coordinator.record.workstream :as workstream]
            [canvas.coordinator.work :as work]
            [fukan.common.typing.malli]))

(Module nido-workstream
  "bb-task entry points for the workstream ledger: append an entry, advance the"
  (Operation rebase*
    "The unit's seat verb for a rebase onto the main its workstream owes it, run in the unit's
     working copy, one step a call, answering and printing that step's outcome — a failure named in
     it, never thrown [rebase-recorded-by-the-unit]."
    {:signature [:=> [:catn [:opts :map]]
                 [:or [:map [:conflicts [:vector :string]]]
                      [:map [:restored :string]]
                      [:map [:recorded :keyword]]
                      [:map [:refused :string]]
                      [:map [:failed :string]]]]})
  (Operation entry-add*
    "Append one entry. The body comes from :file when given, else :content — the"
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation stage-advance*
    "The `stage-advance*` entry point."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation close*
    "The `close*` entry point."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation ref-add*
    "Stamp an external ref. For :adapter github this also files the :pr-opened"
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation show*
    "Print a workstream's ledger, its QA reading and plan, and the landing brief's text."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]
     :delegates [work/workstream-qa]})
  (Operation qa-notion*
    "The Notion body of the landing QA brief, as JSON: the 🧪 QA instructions callout, the plan's
     sections then what its walks recorded, each step's screenshots uploaded — or nil where no brief
     may be written. Rendered from the same value as the text show* prints."
    {:signature [:=> [:catn [:opts :map]] [:maybe :string]]
     :delegates [work/workstream-qa upload-screenshot! workstream/screenshot]})
  (Operation qa-notion
    "bb nido:workstream:qa:notion — print the landing brief's Notion body, or exit 2 saying why
     there is none."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation upload-screenshot!
    "Upload a screenshot file to Notion with the notion CLI and answer its file upload id, or why it
     could not be — never a throw."
    {:signature [:=> [:catn [:path :string] [:name :string]] [:or [:map [:id :string]] [:map [:error :string]]]]})
  (Operation screenshot-add*
    "Keep a QA walk's screenshot file through record-workstream, by digest, and print the digest a
     :qa-walk result names it by."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]
     :delegates [workstream/keep-screenshot! workstream/screenshot]})
  (Operation screenshot-add
    "bb nido:workstream:screenshot:add :file <path>"
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation entry-add
    "bb nido:workstream:entry:add :project <p> (:ws-id <id> | :ref BR-####)"
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation stage-advance
    "The `stage-advance` entry point."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation close-cmd
    "The `close-cmd` entry point."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation ref-add
    "The `ref-add` entry point."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation show-cmd
    "The `show-cmd` entry point."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation list*
    "Print the lines and the count for the rows the work plane's listing answers, those waiting
     on a person first; settled work only when asked, a ticket no workstream covers never."
    {:signature [:=> [:catn [:opts :map]] :any]
     :delegates [work/list-workstreams]})
  (Operation list-cmd
    "Print where every workstream of a project that is not settled stands, one line each: its id,
     its band, who owes the next move, what is underway and its title, as the board reads them."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation landed*
    "Record that an approved proposal is now in the tree."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation landed-cmd
    "bb nido:improvement:landed — the entry point for `landed*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation backfill-landings*
    "One-shot: discharge every approval whose note already records the outcome."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation layer-complete*
    "Record a finished stack layer under the design it was built under, within its seat when it
     names one."
    {:signature [:=> [:catn [:opts :map]] :string]})
  (Operation blocker-answer*
    "Record a person's answer to a blocker, in their words — the newest unanswered one unless named."
    {:signature [:=> [:catn [:opts :map]] :string]})
  (Operation watch-cmd
    "The `watch-cmd` entry point."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation watch*
    "Set, list or withdraw a watch on the workstream resolved from cwd (or named), through the same
     core commands the conductor's watch tools send — so a unit's process or a person sets a watch
     as the conductor does."
    {:signature [:=> [:catn [:opts :map]] :string]})
  (Operation generation-open*
    "Open the next generation of the design from a re-cut, in a person's words, from a base
     revision, retiring every seat occupant of the generation it closes — refused, as the ledger
     refuses it, while a review run of the workstream is live."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [workstream/open-generation!]})
  (Operation generation-open-cmd
    "bb nido:workstream:generation:open — the entry point for `generation-open*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation layer-complete-cmd
    "bb nido:workstream:layer:complete — the entry point for `layer-complete*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation tell*
    "Pass the person's word on to a workstream's conductor — the one named, or the one whose
     session this runs in — with the images it names by digest, copied from the side chat's image
     store into the core's, and the grants the person gave; print where it went."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [work/person-says!]})
  (Operation pr-land*
    "Land the change of the workstream of the session this runs in by its project's procedure,
     through lane-landing — where that landing names a PR (landing/names-pr?), land! is handed the
     workstream's own :github refs as :prs and settles which one lands, or the ref :pr names, which
     is refused, landing nothing, when the workstream has no such ref. What land! answered is
     recorded: an ok as the landing's :submitted step where it names a PR (a :push-main landing's
     :merged is bb nido:land's to record), and every refusal, by any procedure, as one :refused
     step — :words the refusal's sentence and way out, then GitHub's words — which leaves the
     core's :merge grant held."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [workstream/own-pr landing/names-pr? landing/land! workstream/append-entry! workstream/append-landing-refused!]})
  (Operation pr-land-cmd
    "bb nido:workstream:pr:land — the entry point for `pr-land*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation send-back*
    "Record that the person's word sent the workstream back for rework from a landing — placed
     :release-candidate, :published, :land-granted or :landing-refused — as its :sent-back, withdrawing in the same
     core commit the operator asks named and spending the :merge grant the core held when the
     position was read. Refused at any other position, sending the core nothing."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [workstream/append-sent-back!]})
  (Operation send-back-cmd
    "bb nido:workstream:send-back — the entry point for `send-back*`, which the conductor's
     send_back tool runs; a refusal exits non-zero, naming it."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation tell-cmd
    "bb nido:workstream:tell — the entry point for `tell*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation blocker-answer-cmd
    "bb nido:workstream:blocker:answer — the entry point for `blocker-answer*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation backfill-landings-cmd
    "bb nido:improvement:backfill-landings — the entry point for `backfill-landings*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})

  (Operation run-record*
    "Record what the calling run did — one record of a ledger kind, from an EDN file, or how its
     work ended — checked against the kind's schema before the core sees it."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation run-record-cmd
    "bb nido:run:record — the entry point for `run-record*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation owed*
    "Print every improvement proposal still owed, with its evidence and decision, and the frontier
     a plan records — what a planner partitions."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation owed-cmd
    "bb nido:improvement:owed — the entry point for `owed*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation plan*
    "Record one day's improvement plan, read from a file, as what the calling plan run did. Goes through record-plan!
     and never through entry:add, because only the verb derives the owed set and can
     refuse a grouping that does not cover it; a refusal names what is uncovered and
     what is claimed but not owed, because those are different mistakes."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation plan-cmd
    "bb nido:improvement:plan — the entry point for `plan*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation reserve*
    "Fix a claim's veto deadline. Exits non-zero when a decline reached it first, so a
     skill that runs this before pushing stops there without reading the output."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation reserve-cmd
    "bb nido:improvement:reserve — the entry point for `reserve*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation discharge*
    "Push a reserved claim and record a landing for every address it covers. Refuses
     without a reservation, which is what stops a declined claim reaching main."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation discharge-cmd
    "bb nido:improvement:discharge — the entry point for `discharge*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation fork*
    "Fork a unit into a child workstream, from a parent whose design stands. Prints the child's
     id; the parent's ledger is not written."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation fork-cmd
    "bb nido:workstream:fork — the entry point for `fork*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation merge*
    "Propose merging a child unit's design into its parent. Prints every conflict, by claim id
     and by law, and exits non-zero while any stands; the merged design is authored and appended
     only once none does."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation merge-cmd
    "bb nido:workstream:merge — the entry point for `merge*`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]}))
