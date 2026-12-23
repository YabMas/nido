(ns canvas.coordinator.reading.establish
  "Self-spec: `nido.coordinator.reading.establish` — where an Establish workstream stands on its
   outcome, as a pure reading."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.ledger :as ledger :refer [Ledger]]
            [canvas.coordinator.reading.standing :as standing]
            [fukan.common.typing.malli]))

(Module reading-establish
  "What an Establish workstream's records say of its outcome, derived from the ledger it is handed:
   the outcomes proposed, the person's rejections and the conclusion."
  (Operation establish?
    "Whether the ledger holds an :establish birth entry."
    {:signature [:=> [:catn [:ledger Ledger]] :any]})
  (Operation proposals
    "Every proposed outcome, oldest first, each with how it stands: :pending, :rejected with the
     person's reason, or :concluded."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [ledger/of-kind]})
  (Operation pending-proposal
    "The proposal awaiting the person, or nil."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [proposals]})
  (Operation conclusion
    "The concluded outcome, or nil while none is."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [proposals ledger/of-kind]})
  (Operation establish-position
    "Where an Establish workstream stands on its outcome — :established, :invalidated,
     :establish-proposed or :closed-unconcluded — or nil while it is still stress-testing, when the
     standard arc places it, and for a workstream that is no Establish one."
    {:signature [:=> [:catn [:ledger Ledger]] :any]
     :delegates [establish? conclusion pending-proposal standing/closure]}))
