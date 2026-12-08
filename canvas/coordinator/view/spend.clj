(ns canvas.coordinator.view.spend
  "Self-spec: `nido.coordinator.view.spend` — where nido's work spent tokens and wall clock.

   One read model, read by a person (the dashboard's Spend page) and an agent
   (`bb nido:spend:show`): Metrology's agent-conversation series joined to the work they were for."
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
  "The phase of nido's recipe a spend belongs to."
  [:enum :intent :survey :design :build :review :qa :landing :unattributed])

(Kind Role
  "Who spent it: the workstream's conductor, a unit's seat, a review loop's judge, amender, warden
   or fixer, a specialist subagent, a person's own session, a trigger's run, the operator, or no
   one nido knows."
  [:enum :conductor :seat :review-judge :review-amender :review-warden :review-fixer
   :specialist :person :run :operator :unattributed])

(Kind WorkRole
  "A role a workstream's own spend is broken down by: every Role but the operator, whose spend is
   the clutch's and no workstream's, a trigger's run, which is its project's and no workstream's,
   and the unattributed, which has no workstream."
  [:enum :conductor :seat :review-judge :review-amender :review-warden :review-fixer
   :specialist :person])

(Kind SpendOwner
  "Whose a conversation is, one alternative per role, each carrying exactly what that role is
   owned through: a conductor's or seat's turn, a review role's loop and launch, a specialist's
   parent conversation and agent type, a person's session; a trigger's run its project, run id,
   trigger and turn, and no workstream, since a run has none; the operator the clutch it is the
   operator of, and no project or workstream, since its chat runs for the whole clutch; and an
   unattributed conversation the reason it has no owner."
  [:multi {:dispatch :role}
   [:conductor [:map {:closed true} [:role [:= :conductor]] [:project :string] [:ws :string]
                [:turn :string]]]
   [:seat [:map {:closed true} [:role [:= :seat]] [:project :string] [:ws :string]
           [:turn :string]]]
   [:review-judge [:map {:closed true} [:role [:= :review-judge]] [:project :string] [:ws :string]
                   [:loop :string] [:launch :string]]]
   [:review-amender [:map {:closed true} [:role [:= :review-amender]] [:project :string]
                     [:ws :string] [:loop :string] [:launch :string]]]
   [:review-warden [:map {:closed true} [:role [:= :review-warden]] [:project :string]
                    [:ws :string] [:loop :string] [:launch :string]]]
   [:review-fixer [:map {:closed true} [:role [:= :review-fixer]] [:project :string] [:ws :string]
                   [:loop :string] [:launch :string]]]
   [:specialist [:map {:closed true} [:role [:= :specialist]] [:project :string] [:ws :string]
                 [:parent :string] [:agent-type :string]]]
   [:person [:map {:closed true} [:role [:= :person]] [:project :string] [:ws :string]
             [:session :string]]]
   [:run [:map {:closed true} [:role [:= :run]] [:project :string] [:run :string]
          [:trigger :string] [:turn :string]]]
   [:operator [:map {:closed true} [:role [:= :operator]] [:clutch :string]]]
   [:unattributed [:map {:closed true} [:role [:= :unattributed]] [:why :string]]]])

(Kind Unreadable
  "A source gather could not read or parse: which, and why."
  [:map {:closed true} [:source :string] [:why :string]])

(Kind TokenKind
  "Which kind of token a count is."
  [:enum :input :output :cache-read :cache-write])

(Kind AgentSeries
  "One agent conversation as the store holds it, one alternative per kind: a conversation, its
   unit read back into provider and conversation id; or a subagent, which carries its parent, agent
   type and agent id together. Each has the time of its first message as its points carry it — a
   conversation also the directory that point's label names, where it names one —
   its last point before the window where the store holds one, and each pass's cumulative tokens
   by kind and model and cumulative busy milliseconds in the window, oldest first — on a bucketed
   tier the first bucket's first reading among them as :reading-only wherever it was read before
   the window's end, a reading its next point's spend may be measured from and at which no spend
   is placed. A conversation
   also carries, where the store holds them, its totals over all of its units and models — each
   kind under the model \"*\" — in the same shape: what the conversation spent, whichever unit or
   model a message was counted under at each pass."
  [:multi {:dispatch :kind}
   [:conversation
    [:map {:closed true}
     [:kind [:= :conversation]]
     [:unit :string] [:provider [:enum :claude :codex]] [:conversation :string]
     [:first-message-at [:maybe :int]] [:dir [:maybe :string]]
     [:before [:maybe [:map {:closed true}
                       [:at :int]
                       [:tokens [:map-of [:tuple TokenKind :string] :int]]
                       [:busy-ms :int]]]]
     [:points [:vector [:map {:closed true}
                        [:at :int]
                        [:tokens [:map-of [:tuple TokenKind :string] :int]]
                        [:busy-ms :int]
                        [:reading-only {:optional true} [:= true]]]]]
     [:totals {:optional true}
      [:map {:closed true}
       [:before [:maybe [:map {:closed true}
                         [:at :int]
                         [:tokens [:map-of [:tuple TokenKind :string] :int]]
                         [:busy-ms :int]]]]
       [:points [:vector [:map {:closed true}
                          [:at :int]
                          [:tokens [:map-of [:tuple TokenKind :string] :int]]
                          [:busy-ms :int]
                          [:reading-only {:optional true} [:= true]]]]]]]]]
   [:subagent
    [:map {:closed true}
     [:kind [:= :subagent]]
     [:unit :string] [:provider [:enum :claude :codex]] [:conversation :string]
     [:parent :string] [:agent-type :string] [:agent-id :string]
     [:first-message-at [:maybe :int]]
     [:before [:maybe [:map {:closed true}
                       [:at :int]
                       [:tokens [:map-of [:tuple TokenKind :string] :int]]
                       [:busy-ms :int]]]]
     [:points [:vector [:map {:closed true}
                        [:at :int]
                        [:tokens [:map-of [:tuple TokenKind :string] :int]]
                        [:busy-ms :int]
                        [:reading-only {:optional true} [:= true]]]]]]]])

(Kind TurnStream
  "The stream a core turn belongs to, one alternative per kind: a workstream's, naming it, or a
   trigger run's, naming the run and its trigger — exactly one, never both and never neither."
  [:multi {:dispatch :kind}
   [:ws [:map {:closed true} [:kind [:= :ws]] [:ws :string]]]
   [:run [:map {:closed true} [:kind [:= :run]] [:run :string] [:trigger :string]]]])

(Kind TurnFact
  "A core turn: its project and the stream it belongs to, its conversation where its executor
   recorded one, how it ended, and each run's launch, last write and whether it ended asking."
  [:map {:closed true}
   [:project :string] [:stream TurnStream]
   [:turn :string] [:unit [:maybe :string]]
   [:conversation [:maybe :string]]
   [:status [:enum :running :done :asked :failed :cancelled]]
   [:runs [:vector [:map {:closed true} [:launched-at :int] [:last-write-at [:maybe :int]]
                    [:asked? :boolean]]]]])

(Kind LoopFact
  "A review loop: whose, its kind, and when and how it ended."
  [:map {:closed true}
   [:project :string] [:ws :string] [:loop :string] [:kind [:enum :baseline :design :diff]]
   [:started-at :int] [:ended-at [:maybe :int]]
   [:status [:maybe [:enum :cleared :asked :timed-out :failed :stopped :other]]]])

(Kind LaunchFact
  "One :agent-launch record: its loop, the conversation it started where its provider started
   one, its stage and round, which attempt it was, its role, and when and how it ended."
  [:map {:closed true}
   [:loop :string] [:launch :string] [:conversation [:maybe :string]]
   [:stage :keyword] [:round :int] [:attempt [:enum :first :retry :relaunch :stand-in]]
   [:role [:enum :review-judge :review-amender :review-warden :review-fixer]]
   [:started-at :int] [:ended-at [:maybe :int]] [:outcome :keyword]])

(Kind SessionFact
  "A person's session's conversation, from the session-event hook: where it ran, whose that
   directory is — a workstream's unit's session home or worktree, or neither — and when it was
   prompted and when it stopped."
  [:map {:closed true}
   [:conversation :string] [:cwd :string]
   [:owner [:multi {:dispatch :kind}
            [:session [:map {:closed true} [:kind [:= :session]] [:project :string] [:ws :string]
                       [:session :string]]]
            [:none [:map {:closed true} [:kind [:= :none]]]]]]
   [:prompts [:vector :int]] [:stops [:vector :int]]])

(Kind LedgerMark
  "A ledger entry as the model reads it: its seq, kind and time, and for a blocker when it was
   answered."
  [:map {:closed true}
   [:seq :int] [:kind :keyword] [:at :int]
   [:answered-at {:optional true} [:maybe :int]]])

(Kind Span
  "A span of time in epoch milliseconds."
  [:map {:closed true} [:from :int] [:to :int]])

(Kind SpendInput
  "What gather read for a window, parsed: the window and its tier — with :held-to, where that
   tier's newest pass bucket ends, when it ends before the window does — when the store's agent series
   began, the times of the :agents passes in the window and of the last one before it, each agent
   conversation's series, the machine's clutches — each by its name and its operator directory,
   <home>/operator, or the legacy home as \"legacy\" where the machine registers none — nido's
   records of turns, loops, loop launches, session-event conversations and ledgers, the comparison
   asked for, and every source that could not be read. The one shape model takes."
  [:map {:closed true}
   [:window [:map {:closed true} [:from :int] [:to :int] [:tier [:enum :raw :1m :1h]]
             [:held-to {:optional true} :int]]]
   [:since [:maybe :int]]
   [:passes [:vector :int]]
   [:conversations [:vector AgentSeries]]
   [:clutches [:vector [:map {:closed true} [:name :string] [:operator-dir :string]]]]
   [:turns [:vector TurnFact]] [:loops [:vector LoopFact]] [:launches [:vector LaunchFact]]
   [:sessions [:vector SessionFact]]
   [:ledgers [:map-of :string [:vector LedgerMark]]]
   [:rows {:optional true} [:vector acct/RowFact]]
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
  "An elapsed span and its split into agent working, waiting on a person and neither, each a
   SpendFigure; the admission wait is always unavailable, saying why."
  [:map {:closed true}
   [:span SpendFigure] [:working SpendFigure] [:waiting SpendFigure] [:neither SpendFigure]
   [:admission [:map {:closed true} [:unavailable :string]]]])

(Kind SpendSide
  "One side of a comparison — a workstream or a date range — with the same figures either way."
  [:map {:closed true}
   [:subject [:or [:map {:closed true} [:ws :string]] Span]]
   [:tokens SpendTokens] [:wall-clock WallClock] [:waste-tokens SpendTokens]])

(Kind SpendModel
  "What the model answers for a window: tokens by kind and model, per conversation — each with
   when it began and how long it was busy — turn, role, stage and workstream, with the clutch-wide
   operator total, each trigger run's total under its project, and the unattributed total; each
   workstream's wall clock split into
   agent working, waiting on a person and neither, and its admission wait; its repeated or wasted
   spend; daily totals per project; a comparison when two subjects were asked for; the window, with
   :held-to where its tier holds no pass past; when the store's agent series begin; and every
   source that could not be read; and, where gather read the AccountingRows, what they sum to per
   workstream, stage, JobType and owner, with a dated flow snapshot [accounting-is-the-read]."
  [:map {:closed true}
   [:window [:map {:closed true} [:from :int] [:to :int] [:tier [:enum :raw :1m :1h]]
             [:held-to {:optional true} :int]]]
   [:since [:maybe :int]]
   [:conversations [:vector [:map {:closed true} [:unit :string] [:owner SpendOwner]
                             [:started-at [:maybe :int]] [:busy-ms SpendFigure]
                             [:tokens SpendTokens]]]]
   [:workstreams [:vector [:map {:closed true}
                           [:project :string] [:ws :string] [:tokens SpendTokens]
                           [:by-stage [:map-of Stage SpendTokens]]
                           [:by-role [:map-of WorkRole SpendTokens]]
                           [:by-turn [:map-of :string SpendTokens]]
                           [:by-conversation [:map-of :string SpendTokens]]
                           [:wall-clock WallClock]
                           [:waste [:vector [:map {:closed true}
                                             [:why [:enum :later-round :timed-out-loop :relaunch
                                                    :stand-in :failed-turn :cancelled-turn]]
                                             [:ref :string] [:tokens SpendTokens]
                                             [:wall-ms SpendFigure]]]]]]]
   [:runs [:vector [:map {:closed true} [:project :string] [:run :string] [:trigger :string]
                    [:tokens SpendTokens]]]]
   [:operator [:map {:closed true} [:tokens SpendTokens]]]
   [:unattributed [:map {:closed true} [:tokens SpendTokens]]]
   [:days [:vector [:map {:closed true} [:project :string] [:day :string] [:tokens SpendTokens]
                    [:working-ms SpendFigure]]]]
   [:compare {:optional true} [:map {:closed true} [:sides [:tuple SpendSide SpendSide]]]]
   [:jobs {:optional true} JobFigures]
   [:unreadable [:vector Unreadable]]])

(Module view-spend
  "Where nido's work spent tokens and wall clock: the one read model over Metrology's agent
   series and nido's records of turns, loops, sessions and ledgers.

   HIDES how a conversation is joined to its owner — a core turn's recorded conversation, a loop
   launch's record, a person's session by the directory it ran in, the operator by the directory
   its agent series names, a subagent through its parent —
   how a stage is read off a workstream's ledger, the order of precedence that splits wall clock,
   which tier a window is read from, and what counts as repeated or wasted spend.

   gather is where untrusted shape becomes trusted; model is a pure function of what it read;
   the task and the dashboard render what model answers and compute nothing of their own."
  (Operation gather
    "Read a window's agent series through read-span — each with its last point before the
     window, the pass marker's among them — from the store of the clutch that runs the machine's
     :agents pass, resolved through the clutch registry whichever clutch gather runs in; from that
     registry too, the machine's clutches by name and operator directory; and its
     own clutch's records through Record — turns, loops and their launch records, session-event
     conversations, ledgers, and the AccountingRows that ended in the window — parsing each into the model's input and listing, with its source and
     why, what could not be read or parsed."
    {:signature [:=> [:catn [:root :string] [:now :int]
                      [:opts [:map [:from {:optional true} :int] [:to {:optional true} :int]
                              [:project {:optional true} :string] [:ws {:optional true} :string]
                              [:compare {:optional true} :map]]]]
                 SpendInput]})
  (Operation model
    "The SpendModel of what gather read."
    {:signature [:=> [:catn [:input SpendInput]] SpendModel]})
  (Operation owner-of
    "A conversation's owner, from the facts gather read: a core turn that recorded it, a loop
     launch that recorded it, the session whose home or worktree it ran in, the clutch among the
     input's clutches whose operator directory its agent series names, or its parent's for a subagent; else
     unattributed, saying why."
    {:signature [:=> [:catn [:conversation :map] [:facts :map]] SpendOwner]}))
