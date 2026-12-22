(ns canvas.coordinator.record.accounting
  "Self-spec: `nido.coordinator.record.accounting` — the core's AccountingRows as facts a reader of
   spend and of the machine reads."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.client :as client]
            [canvas.core.job :as job]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Kind RowFact
  "One AccountingRow as a reader gets it: the row, the key of the stream it was recorded on, when
   its Job, Session or operator day ended, and, for a row naming a review loop, the terminal status
   the core recorded when that loop ended — absent while the loop runs."
  [:map {:closed true} [:ws :string] [:ended-at :int] [:row job/AccountingRow]
   [:loop-status {:optional true} :keyword]])

(Kind EnclosureFact
  "One Enclosure as the core records it: its class, its Owner chain, and the Job or Session it is
   the Enclosure of, or the clutch whose operator Enclosure it is."
  [:map {:closed true}
   [:class [:enum :job :session :operator]] [:owners [:vector job/Owner]]
   [:of [:or [:map {:closed true} [:job :string] [:type :keyword]]
             [:map {:closed true} [:session :string]]
             [:map {:closed true} [:operator :string]]]]])

(Kind Malformed
  "A row or an Enclosure the core answered that does not parse: which it was, and why."
  [:map {:closed true} [:source :string] [:why :string]])

(Kind Figures
  "What a set of row facts sums to: how many Jobs and Session downs, their terminal outcomes,
   Attempts, queue, starved, held and running milliseconds, tokens by model and kind, and the
   largest peak memory measured — partial where any row's usage was read only in part or not at
   all."
  [:map {:closed true}
   [:jobs :int] [:sessions :int] [:outcomes [:map-of :keyword :int]]
   [:attempts :int] [:queue-ms :int] [:starved-ms :int] [:held-ms :int]
   [:running-ms :int] [:tokens [:map-of :string [:map-of :keyword :int]]]
   [:mem-peak [:maybe :int]] [:partial :boolean]])

(Module record-accounting
  "The core's AccountingRows — one per Job that ended, one per Session down and one per operator
   day — and the Enclosures the core records, read for Spend and Machine, which are read models
   over them. It is where what the core answered is parsed: one that does not parse is left out and
   listed with why.

   HIDES that the rows and Enclosures are read through core-client from the core's store, and how
   a row's owner chain names the workstream it was for; a reader gets facts and their sums, never
   a store."
  {:child [RowFact EnclosureFact Malformed Figures]}
  (Claim accounting-answers-only-what-parses
    "Every AccountingRow and Enclosure a reader gets from record-accounting has been parsed there into a RowFact or an EnclosureFact, so no reader parses one again. One the core answered that does not parse is left out and listed beside the others as malformed, with which it was and why; a read that failed answers why instead of an empty span."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Operation enclosures
    "Every Enclosure the core records as live or ended in a span, by its id — the unit name
     metrology records its usage under — or why they could not be read."
    {:signature [:=> [:catn [:from :int] [:to :int]]
                 [:or [:map {:closed true} [:enclosures [:map-of :string EnclosureFact]]
                   [:malformed {:optional true} [:vector Malformed]]]
                  [:map {:closed true} [:unreadable :string]]]]
     :delegates [client/enclosures]})
  (Operation rows
    "Every AccountingRow of a Job, a Session or an operator day that ended in a span, oldest first,
     as RowFacts — a row naming a review loop with that loop's terminal status where it has ended —
     or why they could not be read."
    {:signature [:=> [:catn [:from :int] [:to :int]]
                 [:or [:map {:closed true} [:rows [:vector RowFact]]
                   [:malformed {:optional true} [:vector Malformed]]]
                  [:map {:closed true} [:unreadable :string]]]]
     :delegates [client/accounting]})
  (Operation project-of
    "The project a row fact was for, read from the key of the stream it was recorded on in today's
     form; nil for an operator day's."
    {:signature [:=> [:catn [:fact RowFact]] [:maybe :string]]})
  (Operation session-key
    "The id the core records a runtime's Session under, which an EnclosureFact of that Session
     names."
    {:signature [:=> [:catn [:project :any] [:instance-id :string]] :string]
     :delegates [client/session-key]})
  (Operation workstream-of
    "The workstream a row fact was for: the nearest workstream Owner its owner chain names, else the
     stream it was recorded on where that is a workstream's; nil for one no workstream owns."
    {:signature [:=> [:catn [:fact RowFact]] [:maybe :string]]})
  (Operation owner-of
    "The nearest Owner a row fact names, as \"<kind>:<id>\"."
    {:signature [:=> [:catn [:fact RowFact]] :string]})
  (Operation figures
    "What row facts sum to."
    {:signature [:=> [:catn [:facts [:sequential RowFact]]] Figures]}))
