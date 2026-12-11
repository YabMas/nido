(ns canvas.coordinator.view.spend
  "Self-spec: `nido.coordinator.view.spend` — where nido's work spent tokens and wall clock.

   One read model, read by a person (the dashboard's Spend page) and an agent
   (`bb nido:spend:show`): the core's AccountingRows, each naming whose work it was."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.accounting :as acct]
            [fukan.common.typing.malli]))

(Kind SpendFigure
  "One figure of the model, in one of three states: measured — a number; partial — a number with
   why its source missed part of what it counts; unavailable — why, and no number. A source that
   does not exist is never written as 0."
  [:or number?
   [:map {:closed true} [:value number?] [:partial :string]]
   [:map {:closed true} [:unavailable :string]]])

(Kind Stage
  "The Recipe stage a spend belongs to, as its row names it; :unattributed for a row that names
   none."
  [:or :keyword [:= :unattributed]])

(Kind Role
  "Who spent it: the workstream's conductor, a unit's seat, a review loop's judge, amender, warden
   or fixer, a person's own session, a trigger's run, the operator, or no one nido knows."
  [:enum :conductor :seat :review-judge :review-amender :review-warden :review-fixer
   :person :run :operator :unattributed])

(Kind WorkRole
  "A role a workstream's own spend is broken down by: every Role but the operator, whose spend is
   the clutch's and no workstream's, a trigger's run, which is its project's and no workstream's,
   and the unattributed, which has no workstream."
  [:enum :conductor :seat :review-judge :review-amender :review-warden :review-fixer :person])

(Kind SpendOwner
  "Whose a row is, one alternative per role, read off the row alone: a conductor's Dispose Job or
   a seat's Job, a review role's loop and Job, a person's Session; a trigger's run its project and
   UnitOfWork, and no workstream, since a run has none; the operator the clutch it is the operator
   of, and no project or workstream; and an unattributed row the reason its owner chain names no
   one of these."
  [:multi {:dispatch :role}
   [:conductor [:map {:closed true} [:role [:= :conductor]] [:project :string] [:ws :string]
                [:job :string]]]
   [:seat [:map {:closed true} [:role [:= :seat]] [:project :string] [:ws :string]
           [:job :string]]]
   [:review-judge [:map {:closed true} [:role [:= :review-judge]] [:project :string] [:ws :string]
                   [:loop :string] [:job :string]]]
   [:review-amender [:map {:closed true} [:role [:= :review-amender]] [:project :string]
                     [:ws :string] [:loop :string] [:job :string]]]
   [:review-warden [:map {:closed true} [:role [:= :review-warden]] [:project :string]
                    [:ws :string] [:loop :string] [:job :string]]]
   [:review-fixer [:map {:closed true} [:role [:= :review-fixer]] [:project :string] [:ws :string]
                   [:loop :string] [:job :string]]]
   [:person [:map {:closed true} [:role [:= :person]] [:project :string] [:ws :string]
             [:session :string]]]
   [:run [:map {:closed true} [:role [:= :run]] [:project :string] [:unit-of-work :string]
          [:trigger :string]]]
   [:operator [:map {:closed true} [:role [:= :operator]] [:clutch :string]]]
   [:unattributed [:map {:closed true} [:role [:= :unattributed]] [:why :string]]]])

(Kind Unreadable
  "A source gather could not read or parse: which, and why."
  [:map {:closed true} [:source :string] [:why :string]])

(Kind TokenKind
  "Which kind of token a count is."
  [:enum :input :output :cache-read :cache-write])

(Kind Span
  "A span of time in epoch milliseconds."
  [:map {:closed true} [:from :int] [:to :int]])

(Kind SpendInput
  "What gather read for a window, parsed: the window, the AccountingRows that ended in it, the
   comparison asked for, and every source that could not be read. The one shape model takes."
  [:map {:closed true}
   [:window Span]
   [:rows [:vector acct/RowFact]]
   [:compare {:optional true}
    [:or [:map {:closed true} [:workstreams [:tuple :string :string]]]
         [:map {:closed true} [:ranges [:tuple Span Span]]]]]
   [:unreadable [:vector Unreadable]]])

(Kind FlowSnapshot
  "The flow of the Jobs that ended in a window, dated by its end: per JobType how many ended, at
   what rate a day, how many did not succeed, and its queue wait and running time at the median
   and the 95th percentile. It is not the flow snapshot a landing records
   [flow-snapshot-and-lookback], which is a record on its workstream."
  [:map {:closed true} [:from :int] [:to :int]
   [:types [:vector [:map {:closed true} [:type :keyword] [:ended :int] [:per-day number?]
                     [:not-succeeded :int] [:queue-p50 :int] [:queue-p95 :int]
                     [:running-p50 :int] [:running-p95 :int]]]]])

(Kind JobFigures
  "What the AccountingRows of a window sum to per workstream, Recipe stage, JobType and nearest
   owner, with the window's flow snapshot."
  [:map {:closed true}
   [:by-workstream [:map-of :string acct/Figures]]
   [:by-stage [:map-of :keyword acct/Figures]]
   [:by-type [:map-of :keyword acct/Figures]]
   [:by-owner [:map-of :string acct/Figures]]
   [:flow FlowSnapshot]])

(Kind SpendTokens
  "Tokens by kind and model, each count a SpendFigure."
  [:map-of [:tuple TokenKind :string] SpendFigure])

(Kind WallClock
  "What a set of rows spent in time, each a SpendFigure: running, held for the person, and waiting
   for capacity — queued, and within it Starved."
  [:map {:closed true}
   [:running SpendFigure] [:held SpendFigure] [:queued SpendFigure] [:starved SpendFigure]])

(Kind SpendSide
  "One side of a comparison — a workstream or a date range — with the same figures either way."
  [:map {:closed true}
   [:subject [:or [:map {:closed true} [:ws :string]] Span]]
   [:tokens SpendTokens] [:wall-clock WallClock] [:waste-tokens SpendTokens]])

(Kind SpendModel
  "What the model answers for a window, every figure summed from the AccountingRows that ended in
   it [accounting-is-the-read]: tokens by kind and model per conversation a row names, per role,
   stage and workstream, with the clutch-wide operator total, each trigger run's total under its
   project, and the unattributed total; each workstream's wall clock; its repeated or wasted
   spend; daily totals per project; a comparison when two subjects were asked for; the rows'
   sums per workstream, stage, JobType and owner, with a dated flow snapshot — absent when the
   rows could not be read, since a sum of rows never read is no figure; and every source that
   could not be read."
  [:map {:closed true}
   [:window Span]
   [:conversations [:vector [:map {:closed true} [:conversation :string] [:owner SpendOwner]
                             [:tokens SpendTokens]]]]
   [:workstreams [:vector [:map {:closed true}
                           [:project :string] [:ws :string] [:tokens SpendTokens]
                           [:by-stage [:map-of Stage SpendTokens]]
                           [:by-role [:map-of WorkRole SpendTokens]]
                           [:by-job [:map-of :string SpendTokens]]
                           [:by-conversation [:map-of :string SpendTokens]]
                           [:wall-clock WallClock]
                           [:waste [:vector [:map {:closed true}
                                             [:why [:enum :later-round :timed-out-loop :relaunch
                                                    :stand-in :failed-job :cancelled-job]]
                                             [:job :string] [:tokens SpendTokens]
                                             [:running-ms SpendFigure]]]]]]]
   [:runs [:vector [:map {:closed true} [:project :string] [:unit-of-work :string] [:trigger :string]
                    [:tokens SpendTokens]]]]
   [:operator [:map {:closed true} [:tokens SpendTokens]]]
   [:unattributed [:map {:closed true} [:tokens SpendTokens]]]
   [:days [:vector [:map {:closed true} [:project :string] [:day :string] [:tokens SpendTokens]
                    [:running-ms SpendFigure]]]]
   [:compare {:optional true} [:map {:closed true} [:sides [:tuple SpendSide SpendSide]]]]
   [:jobs {:optional true} JobFigures]
   [:unreadable [:vector Unreadable]]])

(Module view-spend
  "Where nido's work spent tokens and wall clock: the one read model over the core's
   AccountingRows, read through record-accounting.

   HIDES how AccountingRows are grouped by workstream, Recipe stage, JobType, review role and
   owner, and what counts as repeated or wasted spend. Every figure is a row's or a sum of rows';
   no owner, role or stage is joined from a conversation, a ledger or a unit name.

   gather is where untrusted shape becomes trusted; model is a pure function of what it read;
   the task and the dashboard render what model answers and compute nothing of their own."
  {:child [SpendFigure Stage Role WorkRole SpendOwner Unreadable TokenKind Span SpendInput FlowSnapshot JobFigures SpendTokens WallClock SpendSide SpendModel]}
  (Operation gather
    "Read the AccountingRows that ended in a window through record-accounting, parsing each into
     the model's input and listing, with its source and why, what could not be read or parsed."
    {:signature [:=> [:catn [:root :string] [:now :int]
                      [:opts [:map [:from {:optional true} :int] [:to {:optional true} :int]
                              [:project {:optional true} :string] [:ws {:optional true} :string]
                              [:compare {:optional true} :map]]]]
                 SpendInput]
     :delegates [acct/rows]})
  (Operation model
    "The SpendModel of what gather read."
    {:signature [:=> [:catn [:input SpendInput]] SpendModel]})
  (Operation owner-of
    "A row's owner, read off the row alone: its owner chain, its JobType and, for a Job a review
     loop opened, the review role it names; unattributed, saying why, where its chain names none
     nido knows."
    {:signature [:=> [:catn [:fact acct/RowFact]] SpendOwner]}))
