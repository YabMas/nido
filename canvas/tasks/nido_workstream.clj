(ns canvas.tasks.nido-workstream
  "Self-spec: `tasks.nido-workstream` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :as pipeline]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.lane.landing :as landing]
            [canvas.coordinator.record.workstream :as workstream]
            [canvas.coordinator.work :as work]
            [canvas.tasks.nido-envision :as nido-envision]
            [fukan.common.typing.malli]))

(Module nido-workstream
  "bb-task entry points for the workstream ledger: append an entry, advance the"
  (Operation rebase*
    "The unit's seat verb for a rebase onto the main its workstream owes it, run in the unit's
     working copy, one step a call, answering and printing that step's outcome — a failure named in
     it, never thrown."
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
  (Operation settle-closed-cmd
    "bb nido:workstream:settle-closed [:project <p>] [:apply true]"
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [work/closed-with-asks work/settle-closed!]})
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
    "Land the change of the workstream of the session this runs in by its project's procedure — in a
     turn the core runs, only from a session of the turn's own workstream —
     through lane-landing — where that landing names a PR (landing/names-pr?), land! is handed the
     workstream's own :github refs as :prs and settles which one lands, or the ref :pr names, which
     is refused, landing nothing, when the workstream has no such ref. Either way the
     change is first seen reviewed as it is (review-first!) — but where a PR is needed and the
     workstream records none — and what that refuses reaches no land!. land! is told the working
     copy's finished commit (change/arc-tip), which the PR must hold; a working copy whose finished
     commit cannot be read lands no PR. What land! answered is
     recorded: an ok as the landing's :submitted step where it names a PR (a :push-main landing
     is queued, and the core records how its attempts end), and every refusal, by any procedure, as one :refused
     step — :words the refusal's sentence and way out, then GitHub's words — which leaves the
     core's :merge grant held. A landing handed to GitHub before is answered as landing/on-its-way
     answers it, with nothing reviewed, landed or recorded."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [workstream/own-pr nido-envision/review-first! landing/names-pr? landing/on-its-way landing/land! workstream/append-entry! workstream/append-landing-refused! pipeline/landing-held pipeline/slice-held]}
    (Claim the-landing-verb-lands-nothing-unsettled
      "After its change is seen reviewed, and before it hands anything to lane-landing's land!, pr-land* refuses a workstream lane-pipeline's landing-held says may not be landed, in its words, whichever procedure its project lands by and whatever :merge grant it holds — recorded like every refusal it makes, save on a drain's slice [a-held-slices-landing-waits-under-its-grant], and leaving the grant held."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-held-slices-landing-waits-under-its-grant
      "A refusal pr-land* throws of a drain's slice while lane-pipeline's slice-held says it may not be landed is answered in its words and appends no :landing step, so it does not fail the landing granted: the :merge grant, the person's or nido's, stands with its landing under way, and is landed under without being given again once slice-held answers nil."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation bindings-cmd
    "bb nido:workstream:bindings — how many workstreams of each registered project the core has
     bound to no recipe, after binding them when asked to backfill."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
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
  (Operation run-record*
    "Record what the calling run did — one record of a ledger kind, from an EDN file, or how its
     work ended — checked against the kind's schema before the core sees it."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation run-record-cmd
    "bb nido:run:record — the entry point for `run-record*`."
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
