(ns canvas.coordinator.lane.drive
  "Self-spec: the lanes that advance work by themselves — the driver, the arc it reads, the merge
   lane, spawning, review sweeps, run cleanup, and the legacy migration."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.ledger :as ledger]
            [canvas.coordinator.reading.pipeline :as reading :refer [WorkstreamStatus]]
            [canvas.coordinator.reading.standing :as reading-standing]
            [canvas.coordinator.record.drain :as drain]
            [canvas.coordinator.record.session :as session :refer [Session]]
            [canvas.coordinator.record.standing :as standing]
            [canvas.coordinator.record.state :as cstate :refer [Path RunId]]
            [canvas.coordinator.record.tickets :as tickets :refer [TicketId]]
            [canvas.coordinator.record.workstream :as workstream :refer [Workstream]]
            [canvas.platform.io :as io]
            [fukan.common.typing.malli]))

(Module lane-pipeline
  "Where a workstream is in its life, answered for a workstream the core holds: reading-pipeline's
   reading, over the ledger, the binding, the standings and the drain and slice positions fetched
   here. And the arc a ledger travelled, which no position is read from.

   DERIVED, never stored. A stage the projection can name is not necessarily one the driver can run,
   which is why parking is the normal case rather than a failure."
  (Operation intake-kind "How a workstream came to exist, which decides how it advances."
    {:signature [:=> [:catn [:w Workstream] [:kinds :any]] [:maybe :keyword]]
     :delegates [reading/intake-kind]})
  (Operation stage-of "The arc stage an entry kind belongs to, or nil."
    {:signature [:=> [:catn [:kind :keyword]] [:maybe :keyword]]})
  (Operation stage-active
    "The spine stage something is running in right now, or nil."
    {:signature [:=> [:catn [:position [:maybe :map]] [:doing [:maybe :map]]] [:maybe :keyword]]})
  (Operation arc "A ledger read as the arc it travelled."
    {:signature [:=> [:catn [:entries :any] [:opts [:? :map]]] :any] :delegates [stage-of]})
  (Operation baseline-verified?
    "Whether the newest baseline was found sufficient and is scoped for a goal nothing has replaced
     since — standing's answer, read by the surface; nothing on the arc routes on it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :boolean]
     :delegates [workstream/latest-entry standing/of-baseline]})
  (Operation implementation-review-passed?
    "Whether the newest review over the implementation written after the newest restart passed,
     with nothing built since — what makes a workstream a release candidate once its QA passes or
     does not apply, so a candidate sent back is one again only once a review after the send-back
     passes. With `reviews`, the review is the newest among those records — the fold's clamped
     trail — while the newest build is still the whole workstream's, as record-standing reads it."
    {:signature [:function
                 [:=> [:catn [:w :any]] :boolean]
                 [:=> [:catn [:w :any] [:reviews :any]] :boolean]]
     :delegates [reading/implementation-review-passed?]})
  (Operation qa
    "A workstream's QA reading, the one reading-pipeline answers, told whether its project declares
     :qa as the registry says beside the landing declaration."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :map]
     :delegates [reading/qa workstream/read-ws workstream/recipe-binding]})
  (Operation next-action "The stage to run next and the mode it runs in, or nil at a terminus."
    {:signature [:=> [:catn [:position :any] [:kind :keyword]] [:maybe :map]]
     :delegates [reading/next-action]})
  (Operation amendment-owed
    "The stages the amendment of a goal still owes that goal's unit, in order — a rebaseline
     while the unit's newest survey stands on the replaced goal, a design while the newest one
     stands on the replaced goal or the survey is still to be written, its decision until a round
     lets it proceed — each with the live goal and the seqs it cites or
     supersedes, and no text. One function of a goal, answered for whichever unit the caller
     names; a next action whose stage is the first owed by its newest survey's unit carries them
     as :owed. Read off the ledger's goal-amendment reading, with whether standing lets the
     unit's newest design proceed."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:goal-seq :int]]
                 [:vector :map]]
     :delegates [reading/amendment-owed workstream/read-ws]})
  (Operation disposition "What a finished status means for the workstream it finished on."
    {:signature [:=> [:catn [:status :keyword]] :keyword]})
  (Operation settled-in-notion
    "The Notion status by which a person settled a workstream's ticket since its last stage choice,
     or nil — nil once it is closed, and while its current generation holds an unanswered
     blocker. `of` places a workstream this answers for where a close is."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:whole Workstream]] [:maybe :map]]
     :delegates [reading/settled-in-notion]})
  (Operation owed-blocker
    "The :seq of the blocker `:blocked` places a workstream on — its current generation's newest
     blocker no answer names — or nil. Public because the gate must answer the blocker the
     position halts on, not whatever record was appended on top of it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :int]]
     :delegates [reading/owed-blocker workstream/read-ws]})
  (Operation reviewed-under-version?
    "Whether a drain slice passed a review judged against the recipe version it runs under — a
     :review citing that version whose status advances the work. What a slice's landing waits on."
    {:signature [:=> [:catn [:project :project/id] [:w :any]] :any]})
  (Operation of "Where a workstream stands and what should happen to it next."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :map]
     :delegates [reading/of ledger/read-by reading-standing/governing-design standing/of-design drain/drain-placement drain/slice-placement
                 workstream/read-ws workstream/recipe-binding workstream/sessions]})
  (Operation slice-held
    "Why a drain's slice may not be landed now, or nil when it may: what it rests on or its review of
     its batch, as record-workstream's slice-unlandable says, else whatever reading-pipeline's
     unsettled says of where it stands. Nil for a workstream that is no slice."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]
     :delegates [of reading/unsettled drain/slice? workstream/asked-in-core? workstream/read-ws workstream/slice-unlandable]}
    (Claim slice-held-until-everything-settled
      "slice-held answers nil of a drain's slice only when record-workstream's slice-unlandable admits it and reading-pipeline's unsettled says nothing of the position `of` places it at and the core holds no question on it the person has not answered; otherwise its :message names what holds it. A machine failure the core puts to the person is no question. Of a workstream that is no slice it answers nil."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation landing-held
    "Why any workstream may not be landed now, or nil when it may: a drain's slice as slice-held says,
     any other nido's recipe runs on as reading-pipeline's unsettled says of where it stands. Nil for
     one the recipe does not run on."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]
     :delegates [of slice-held reading/unsettled reading/activated? drain/slice? workstream/asked-in-core? workstream/read-ws]}
    (Claim landing-held-by-the-one-rule
      "landing-held answers a drain's slice as slice-held does, and any other workstream nido's recipe runs on as reading-pipeline's unsettled answers the position `of` places it at, or, where that answers nil of one not closed, with a question the core holds on it that the person has not answered. A workstream the recipe does not run on it holds by nothing: having recorded no review, QA or design is not the same as having left one unsettled."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation close-held
    "Why a drain may not be closed now though its exit holds, or nil when nothing on it is open."
    {:signature [:=> [:catn [:project :project/id] [:drain-id :workstream/id]] [:maybe :map]]
     :delegates [of reading/unsettled workstream/asked-in-core?]}
    (Claim close-held-while-something-is-open
      "close-held answers words for a drain `of` places at an unanswered question or at open findings, and for one on which the core holds a question the person has not answered, and nil of every other."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation owed-by
    "Who owes a position's next move, by its mode: what a row reads off the one position it is
     placed at, which may not be the one `status` read."
    {:signature [:=> [:catn [:position [:maybe :map]]] :keyword]
     :delegates [reading/owed-by]})
  (Operation activated?
    "Whether nido's recipe runs on a workstream, read off its ledger: its newer :activated or
     :deactivated entry is :activated — or, for a drain slice, is not :deactivated, since the
     slice recipe runs on it from its start."
    {:signature [:=> [:catn [:w :any]] :boolean]
     :delegates [reading/activated?]})
  (Operation status
    "A workstream's position, who owes its next move, whether nido's recipe runs on it and
     whether a person's pause stands: the record facts every surface's activity is read beside the
     core's."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] WorkstreamStatus]
     :delegates [of reading/status-at workstream/read-ws]}))

(Module lane-runs-clean
  "Deleting terminal runs, by plan and then by execution.

   Two steps rather than one, because deleting run directories is the kind of thing you want to
   read before you do."
  (Operation parse-duration-ms "A duration like `7d` in milliseconds, or nil."
    {:signature [:=> [:catn [:s :string]] [:maybe :int]]})
  (Operation plan-clean "What would be deleted, and from where."
    {:signature [:=> [:catn [:opts :map]] [:vector :map]]
     :delegates [parse-duration-ms cstate/run-dir]})
  (Operation execute! "Delete everything the plan lists. A missing path is not an error."
    {:signature [:=> [:catn [:plan [:vector :map]]] :any]}))

