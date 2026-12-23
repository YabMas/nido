(ns canvas.coordinator.record.establish
  "Self-spec: `nido.coordinator.record.establish` — an Establish workstream's records: its birth
   naming the candidate pattern, the outcome its session proposes, and the person's conclusion."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.coordinator.reading.establish :as reading]
            [canvas.coordinator.report :refer [EstablishOutcome EstablishBirth]]))

(Kind EstablishAppended
  "What an Establish append answers: the new entry's seq, or a refusal naming why — :not-establish
   for a workstream whose ledger holds no :establish birth, :concluded once an outcome is
   concluded, :pending while another proposal awaits the person, :not-pending
   for a proposal that is not the one awaiting the person."
  [:or [:map {:closed true} [:seq [:int {:min 1}]]]
       [:map {:closed true}
        [:refused [:enum :not-establish :concluded :pending :not-pending]]
        [:why [:string {:min 1}]]]])

(Module record-establish
  "An Establish workstream's records, all on its own ledger: its :establish birth naming the
   candidate pattern it stress-tests, each :establish-proposed outcome its session proposes —
   invalidated with the counterexample, or established with the pattern as it now stands, the edge
   cases it covers, what it leverages — its own landing, further commits, or nothing new — and a
   census counter a drain may start from —
   each :establish-rejected naming the proposal it declines and the person's reason, and the one
   :establish-concluded by which the person confirms a proposal.

   READ, NEVER STORED. A workstream is an Establish workstream because its ledger holds an
   :establish birth entry; its outcome is the proposal its :establish-concluded cites, and it has
   none until then. Every kind here is appended only through this namespace, under the
   workstream's append lock, each append refusing a workstream that is no Establish one and
   checking what it cites. Each kind's shape is the record
   vocabulary's, and every append is validated against it by coordinator-report's write contract;
   the appends take values their caller has already parsed. The birth's writer answers the new
   workstream's id; the proposal, rejection and conclusion appends answer an EstablishAppended,
   the conclusion what its caller's decision answered instead when it declines. Whether the commits
   an established proposal names are held on main is the lane's to check, not this one's — the
   conclusion's append lets it decide, and act on the core, under the lock."
  (Operation establish?
    "Whether `w` is an Establish workstream: its ledger holds an :establish birth entry."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/establish?]})
  (Operation birth
    "The :establish birth entry, or nil."
    {:signature [:=> [:catn [:w :any]] [:maybe EstablishBirth]]})
  (Operation proposals
    "Every :establish-proposed entry, oldest first, each with how it stands: :pending, :rejected
     with the person's reason, or :concluded."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/proposals]})
  (Operation pending-proposal
    "The proposal awaiting the person — the newest :establish-proposed that no rejection or
     conclusion cites, while none is concluded — or nil."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/pending-proposal]})
  (Operation conclusion
    "The concluded outcome — the proposal the :establish-concluded cites, stamped with its seq and
     the conclusion's — or nil while none is concluded."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/conclusion]})
  (Operation establish-position
    "Where an Establish workstream stands on its outcome — :established or :invalidated once
     concluded; else :establish-proposed while a proposal awaits the person and is decidable — an
     invalidated one, or an established one whose own landing, when it leverages one, its ledger
     records merged; else
     :closed-unconcluded once its ledger records it closed — or nil while it is open and still
     stress-testing, when the standard arc places it."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/establish-position]})
  (Operation start-establish!
    "Mint an Establish workstream: its :establish birth naming the candidate pattern. Answers the
     new workstream's id."
    {:signature [:=> [:catn [:project :project/id] [:candidate [:string {:min 1}]]] :workstream/id]})
  (Operation propose-outcome!
    "The session's :establish-proposed. Refused once an outcome is concluded, or while another
     proposal is pending."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:proposal EstablishOutcome]]
                 EstablishAppended]})
  (Operation reject-proposal!
    "The person's :establish-rejected of the pending proposal, with their reason."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:proposal-seq [:int {:min 1}]]
                            [:reason [:string {:min 1}]]]
                 EstablishAppended]})
  (Operation conclude!
    "The person's :establish-concluded confirming the pending proposal — an EstablishAppended. Given
     `decide`, a function of the workstream and the pending proposal, it is called under the append
     lock once the proposal is found pending, so no rejection or other conclusion lands between its
     reading and the append: nil lets the conclusion be appended, and anything else is answered
     instead, nothing appended."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:proposal-seq [:int {:min 1}]]
                            [:decide [:? :any]]]
                 :map]}))
