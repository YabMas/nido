(ns canvas.coordinator.reading.pipeline
  "Self-spec: `nido.coordinator.reading.pipeline` — where a workstream is in its life and what should
   happen to it next, as a pure reading."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.establish :as establish]
            [canvas.coordinator.reading.goals :as goals]
            [canvas.coordinator.reading.ledger :as ledger :refer [Ledger]]
            [canvas.coordinator.reading.reentry :as reentry]
            [canvas.coordinator.reading.standing :as standing]
            [fukan.common.typing.malli]))

(Kind WorkstreamStatus
  "What a workstream's records say about where it stands and who owes it: its position, who owes
   its next move, whether nido's recipe runs on it, and whether a person's pause stands.

   RECORD FACTS ONLY. Position is the fold over the ledger; owed-by is read off the mode the
   position's next stage runs in. Whether anything runs is the core's, never a record fact, and
   `view-activity/of` reads these facts beside it as one answer."
  [:map {:closed true}
   [:position :map]
   [:owed-by [:enum :person :agent :machine :nobody]]
   [:activated? :boolean]
   [:drain? :boolean]
   [:paused :boolean]])

(Module reading-pipeline
  "Where a workstream is in its life, what should happen to it next and who owes that, derived from
   the ledger it is handed and the few facts the ledger does not hold.

   DERIVED, never stored. The arc is what the entries say happened, so a position cannot drift from
   the record it is read out of. It fetches nothing, so the core can derive it as a relation and the
   work plane's readers, through lane-pipeline, are told the same."
  {:child [WorkstreamStatus]}
  (Operation lands-pr?
    "Whether a landing declaration lands a PR, without saying which procedure it is: true for a PR
     procedure, false for one that pushes main; a refusal answered as that refusal."
    {:signature [:=> [:catn [:landing :any]] [:or :boolean [:map [:error :keyword]]]]})
  (Operation intake-kind "How a workstream came to exist, which decides how it advances."
    {:signature [:=> [:catn [:ledger Ledger] [:kinds :any]] [:maybe :keyword]]})
  (Operation owed-blocker
    "The :seq of the blocker `:blocked` places a workstream on — its current generation's newest
     blocker no answer names — or nil."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :int]]
     :delegates [ledger/current-span ledger/of-kind]})
  (Operation settled-in-notion
    "The Notion status by which a person settled a workstream's ticket since its last stage choice,
     or nil — nil once it is closed, and while its current generation holds an unanswered blocker."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :map]]
     :delegates [standing/closure owed-blocker ledger/newest]})
  (Operation implementation-review-passed?
    "Whether the newest review over the implementation written after the newest restart passed, with
     nothing built since. With `reviews`, the review is the newest among those records, while the
     newest build is still the ledger's."
    {:signature [:function
                 [:=> [:catn [:ledger Ledger]] :boolean]
                 [:=> [:catn [:ledger Ledger] [:reviews :any]] :boolean]]
     :delegates [reentry/restart standing/newest-build ledger/entry-at]})
  (Operation qa
    "A workstream's QA reading, told whether the recipe it is bound to declares :qa; owed and blocked
     for one bound to no recipe."
    {:signature [:=> [:catn [:ledger Ledger] [:binding [:maybe :map]]] :map]
     :delegates [standing/qa* standing/qa-yardstick ledger/current-span]})
  (Operation next-action "The stage to run next and the mode it runs in, or nil at a terminus."
    {:signature [:=> [:catn [:position :any] [:kind :keyword]] [:maybe :map]]})
  (Operation unsettled
    "What has not settled on the workstream placed at `position` — a review not passed, QA owed or
     failed, findings or a question open — in words, or nil when nothing is left but its landing. The
     one rule of when a workstream may be landed."
    {:signature [:=> [:catn [:position [:maybe :map]]] [:maybe :string]]
     :delegates [next-action]}
    (Claim unsettled-is-the-one-landing-rule
      "unsettled answers nil of a placed position only where the workstream is closed — a ticket settled in Notion closes none, and is read by where the workstream's own records place it — or its next action is :land — or it is a refused landing whose review passed — and the QA reading the position carries is neither :owed nor :failed. Of any other it answers words naming what has not settled: a review not passed, QA not planned, not walked or failed, findings open, a question unanswered. QA the project does not ask for (:off), or that a plan of surface :none answers for (:not-applicable), counts as settled."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation amendment-owed
    "The stages the amendment of a goal still owes that goal's unit, in order, each with the live goal
     and the seqs it cites or supersedes, and no text."
    {:signature [:=> [:catn [:ledger Ledger] [:goal-seq :int]] [:vector :map]]
     :delegates [goals/amendment standing/proceeding-decision ledger/current-span]})
  (Operation of
    "Where a workstream stands and what should happen to it next, over its ledger and `held`: the
     recipe it is bound to, how its designs stand by seq, its position on a drain's or a slice's own
     recipe with the seqs of the drain records a person may owe a move over, and its sessions' names.
     A workstream that is not there, or is bound to no recipe, is :unplaceable."
    {:signature [:=> [:catn [:ledger Ledger] [:held :map]] :map]
     :delegates [intake-kind next-action settled-in-notion implementation-review-passed? amendment-owed
                 lands-pr? standing/governing-design standing/of-baseline standing/of-intent
                 standing/closure standing/verdict standing/proceeding-decision standing/open-findings
                 standing/unspent-grants standing/qa* standing/qa-yardstick reentry/of*
                 reentry/current-standing reentry/standing-trail-records reentry/trail-standing
                 establish/establish-position establish/establish? establish/pending-proposal
                 ledger/newest ledger/of-kind ledger/current-span]}
    (Claim a-position-refuses-a-standing-it-was-not-handed
      "of throws, naming the design, when held holds no standing of the governing design, so a caller that forgot to hand one over never gets a position read past it; a test asserts it."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation owed-by
    "Who owes a position's next move, by its mode; :nobody when it names none."
    {:signature [:=> [:catn [:position [:maybe :map]]] :keyword]})
  (Operation activated?
    "Whether nido's recipe runs on a workstream: its newer :activated or :deactivated entry is
     :activated — or, for a drain slice, is not :deactivated."
    {:signature [:=> [:catn [:ledger Ledger]] :boolean]
     :delegates [standing/activation standing/slice?]})
  (Operation status-at
    "A given position with who owes its next move, whether nido's recipe runs on the workstream and
     whether a person's pause stands."
    {:signature [:=> [:catn [:ledger Ledger] [:position :map]] WorkstreamStatus]
     :delegates [owed-by activated? standing/pause]})
  (Operation status
    "status-at the position `of` answers."
    {:signature [:=> [:catn [:ledger Ledger] [:held :map]] WorkstreamStatus]
     :delegates [status-at of]})
  (Claim position-has-one-derivation
    "Where a workstream is and what it owes next, who owes it, how its QA reads and what an amendment still owes are each derived once, in reading-pipeline, from the ledger handed to it and, where the ledger does not say, the recipe the workstream is bound to, how its designs stand, its position on a drain's or a slice's own recipe and its sessions' names; lane-pipeline's operation of the same name fetches those and answers what the reading answers for them; a test asserts the two equal over the same ledgers, entries that do not read among them."
    {:evidence "test" :kind "guarantee" :source "judged"}))
