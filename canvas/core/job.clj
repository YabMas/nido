(ns canvas.core.job
  "Self-spec: `nido.core.job` — the Job, the one primitive for work nido executes, and the
   one state machine every Job type shares (the factory design, ws-20261205-0d3cbd).

   A Job has a STATIC goal and a typed input/output contract; it is owned before it exists, flows
   through the Pipeline of its type, and runs as one or more Attempts. Pure: the core's rules
   decide over it, the dispatcher admits it, the launcher runs its Attempts."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind Owner
  "Who a Job or an Enclosure belongs to: a WorkStream, a UnitOfWork, a Job, a Session, or the
   operator — whose Owner a core store holds from its opening. Recorded before what it owns
   exists, by a program that reaches the core, and confirmed by the launcher's recorder port
   before any process starts under it; what it owns ends when it ends."
  [:map {:closed true}
   [:kind [:enum :workstream :unit-of-work :job :session :operator]]
   [:id :string]])

(Kind JobState
  "The one state machine every Job type shares. :pending (opened, not yet considered), :starved
   (waiting on capacity — a resource it requests does not fit), :running (an Attempt holds its
   execution resources), :held (waiting on the person — execution resources released, its
   environment kept), and the terminal :succeeded, :failed, :aborted (a budget, deadline or
   heartbeat ran out) and :cancelled. A terminal Job never leaves its state."
  [:enum :pending :starved :running :held :succeeded :failed :aborted :cancelled])

(Kind BoundedTimeouts
  "The clocks of a Job that must end, each milliseconds and each counted from times committed
   events carry. :budget, always present, is the time the Job may spend admitted — summed over
   its admissions, each from its committed admission to its next Hold or its end — so time
   Pending, Starved or Held spends none of it. It is fixed when the Job is opened — a trigger's
   :budget for a Job its fire starts to do its work, else its JobType's default or one its opener
   names — and no clock of its opener's cuts it: a Job owned by another Job is bounded by its
   owner, ending when its owner ends.
   :schedule-to-start, optional, bounds the wait from the Job's opening to its first admission.
   :start-to-close (one Attempt, from its committed start) and :heartbeat (the longest silence an
   Attempt may keep) are optional and are the launcher's watch."
  [:map {:closed true}
   [:budget :int]
   [:schedule-to-start {:optional true} :int]
   [:start-to-close {:optional true} :int]
   [:heartbeat {:optional true} :int]])

(Kind ServiceLifetime
  "The lifetime of a session service's Job: no clock, it runs until its Session goes down or its
   process ends."
  [:map {:closed true} [:until [:= :session-down]]])

(Kind Timeouts
  "A Job's Timeouts: BoundedTimeouts, or — for a session service's Job alone, as its JobType
   declares — ServiceLifetime."
  [:or BoundedTimeouts ServiceLifetime])

(Kind Request
  "A Job's claim on one countable resource of the catalogue — memory, CPU, a test slot, PG
   connections of a cluster, a pipeline's WIP, a trigger's in-flight count — by name and amount.
   A memory Request names the gate's :kind it is leased as, and :cap-bytes where its Job's opener
   named the memory cap of the Enclosure it runs in — what the gate requests for a kind it holds no
   measurement of; a CPU Request is in centicores (100 is one core). Either is :declared? where its
   Job's opener declared the amount rather than its JobType's figure. Tokens are never requested: they are
   metered only."
  [:map {:closed true} [:resource :string] [:amount :int]
   [:kind {:optional true} :keyword] [:cap-bytes {:optional true} :int]
   [:declared? {:optional true} :boolean]])

(Kind TerminalState
  "The states a Job ends in and never leaves."
  [:enum :succeeded :failed :aborted :cancelled])

(Kind JobType
  "A kind of work with a static goal: its input and output schemas, its executor (agent, command,
   a session service, or the person), its default Timeouts and Requests, and the Enclosure drivers
   it may run under.

   A :person Job runs no Attempt: it is Held from the moment it is admitted until the person
   answers, and their answer, validated against :output, is its output.

   :input and :output are malli schemas, and they are the trust boundary: an input is validated
   against :input when the command opening the Job is decided, and an executor's output against
   :output by the executor before the outcome is submitted. An output that fails it ends the
   Attempt :failed; nothing unvalidated reaches a Job's :output or a Recipe's advance.

   A :service JobType's Timeouts are ServiceLifetime, every other's BoundedTimeouts, and a Job
   opened of it carries Timeouts of the same alternative, checked when the opening command is
   decided."
  [:or
   [:map {:closed true}
    [:name :keyword]
    [:input :any] [:output :any]
    [:executor [:enum :agent :command :person]]
    [:timeouts BoundedTimeouts]
    [:requests [:vector Request]]
    [:enclosures [:vector :keyword]]]
   [:map {:closed true}
    [:name :keyword]
    [:input :any] [:output :any]
    [:executor [:= :service]]
    [:timeouts ServiceLifetime]
    [:requests [:vector Request]]
    [:enclosures [:vector :keyword]]]])

(Kind Launcher
  "The process that started an Attempt through platform-launch and awaits its outcome — the core,
   or a process outside it that opened the Job (a verb, the dashboard, a review): its host, its
   pid and that process's own start time, so a pid reused by another process is not read as the
   launcher alive: by the wall clock, and in the kernel's ticks since it booted where it could be
   read, which no change of the wall clock moves."
  [:map {:closed true} [:host :string] [:pid :int] [:process-started :int] [:start-ticks {:optional true} :int]])

(Kind Binding
  "What a live Attempt's life is bound to, one of two. A session service Job's Attempt is bound to
   its Session: the program bringing the Session up starts it and exits, so the reaper ends it by
   its Session and by the members of its own Enclosure, never by
   that program, and learns how it ended from the exit its wrapper kept (platform-launch's
   exit-of). Every other Attempt is bound to its Launcher, and the reaper ends its Job once
   that Launcher no longer runs, whatever the Attempt's process."
  [:or
   [:map {:closed true} [:launcher Launcher]]
   [:map {:closed true} [:session :string]]])

(Kind Attempt
  "One execution of a Job: its number, its Enclosure, what it is bound to, when it started, its
   executor state (an agent's conversation, which a later Attempt may continue), and — only once
   it has ended — when and how, how being the state its end moved the Job to (:pending for one the
   host refused resources to, whose Job waits for its next). A live Attempt carries neither; an
   ended one carries both, and,
   where its process's end was observed, :exit — the code it exited with, or :unrecorded where it
   went with none written (a SIGKILL or an out-of-memory kill), as platform-launch's exit-of reads
   a service Attempt's — and :detail, what its outcome said of why it ended (a :resource-exhausted
   end's among them)."
  [:or
   [:map {:closed true}
    [:n :int] [:enclosure :string] [:bound Binding] [:started-at :int]
    [:executor-state {:optional true} :map]]
   [:map {:closed true}
    [:n :int] [:enclosure :string] [:bound Binding] [:started-at :int]
    [:executor-state {:optional true} :map]
    [:ended-at :int]
    [:ended [:enum :succeeded :failed :aborted :cancelled :held :pending]]
    [:exit {:optional true} [:or [:map {:closed true} [:code :int]]
                                 [:map {:closed true} [:unrecorded [:= true]]]]]
    [:detail {:optional true} :map]]])

(Kind Admission
  "One interval a Job held its admission: from the commit time of the event admitting it to the
   commit time of the event that Held or ended it, absent while it still holds it. :given-back
   marks one the Job gave back before its Attempt began, the machine's gate no longer covering it:
   its time counts, and the Job is asked for again under the same lease key."
  [:map {:closed true} [:from :int] [:to {:optional true} :int] [:given-back {:optional true} :boolean]])

(Kind Job
  "One owned piece of work: id, type, Owner, the Recipe stage it serves (when it serves one),
   typed input, Requests, Timeouts, when it was opened, its Admissions, state and Attempts; a
   :succeeded Job alone carries its typed output, and no other state does. :opened-at is the
   time the event opening it was committed, folded from that event, and is the origin of
   schedule-to-start; its Admissions, folded from the events that admit, hold and end it, are
   what its :budget is counted over.

   Stored normalised: the core records a Job only as the events that open, admit, start, hold and
   end it and its Attempts, and the store folds them to one row per Job and one per Attempt; this
   value is read back from those rows, and its AccountingRow is folded once, when it terminates."
  [:or
   [:map {:closed true}
    [:id :string] [:type :keyword] [:owner Owner]
    [:stage {:optional true} :keyword]
    [:input :any] [:requests [:vector Request]] [:timeouts Timeouts] [:opened-at :int]
    [:admissions [:vector Admission]]
    [:state [:= :succeeded]] [:attempts [:vector Attempt]]
    [:output :any]]
   [:map {:closed true}
    [:id :string] [:type :keyword] [:owner Owner]
    [:stage {:optional true} :keyword]
    [:input :any] [:requests [:vector Request]] [:timeouts Timeouts] [:opened-at :int]
    [:admissions [:vector Admission]]
    [:state [:enum :pending :starved :running :held :failed :aborted :cancelled]]
    [:attempts [:vector Attempt]]]])

(Kind Pipeline
  "The queue in front of one JobType: its WIP limit and the resources its Jobs are admitted
   against, in arrival order. Where Starved is decided and queue wait is measured."
  [:map {:closed true} [:job-type :keyword] [:wip :int]])

(Kind Resource
  "One countable resource of the catalogue: its name, its scope (:machine — held through
   Platform's cross-process mechanisms, because several clutches share a machine — or :clutch —
   a counter the core keeps), its capacity, and who holds a unit of it once granted: the Job
   (:job — released when the Job is Held or terminal), the UnitOfWork the Job serves
   (:unit-of-work — released when that UnitOfWork ends, whether or not it has a workstream, and
   while its active Job is Held, taken again before that Job runs once more). A later Job
   of a UnitOfWork that already holds a unit is admitted on that unit. The catalogue's exclusives
   are clutch-scope resources of capacity one, each held by the Job: a recovery per cause, the
   merge lane, and the improvement-sweep slot, which nothing opened now requests and which is kept
   for the units whose limits already name it."
  [:map {:closed true} [:name :string] [:scope [:enum :machine :clutch]] [:capacity :int]
   [:held-by [:enum :job :unit-of-work]]])

(Kind Tokens
  "Tokens by model, then kind."
  [:map-of :string [:map-of :keyword :int]])

(Kind AccountingRow
  "One of three alternatives, told apart by which identity it names: a terminal Job's row, naming
   the Job under :job with its JobType's name as :type (never :session or :operator); a downed
   Session's row, naming the Session under :session with :type :session — its chat, since each of
   its services is a Job with a row of its own; or an operator day's row, naming its clutch under
   :operator and the UTC day under :day with :type :operator — the conversations a person ran in
   its clutch's operator Enclosure that day. Each carries its owner chain and :conversations, each
   agent conversation it metered with that conversation's Tokens; a Job's and a Session's also
   requests, queue wait (opened to its first Attempt running — pending and starved together) and,
   within it, starved time, held and running milliseconds, Attempts, terminal outcome, and peak
   memory, CPU and I/O where its Enclosure driver measured them, each marked partial where it
   could not. A Job's also names the Enclosure each Attempt ran in, its Recipe stage, the trigger
   whose fire opened the UnitOfWork it served, and — for a Job a review loop opened — that loop,
   its round, the review role it ran as and which attempt it was. These are the facts knowable
   only when the row is folded; everything a reader derives besides — the project, a loop's
   terminal status — it derives at read. A row folded before rows named
   their conversations carries :tokens in their place. This is the value core-job's
   accounting-row, session-row and operator-row return, and metered-row amends; how the store
   persists it is the store's."
  [:or
   [:map {:closed true}
    [:job :string] [:type [:and :keyword [:not= :session] [:not= :operator]]] [:owners [:vector Owner]]
    [:conversations {:optional true} [:map-of :string Tokens]]
    [:tokens {:optional true} Tokens]
    [:enclosures {:optional true} [:vector :string]]
    [:trigger {:optional true} :string]
    [:review {:optional true}
     [:map {:closed true} [:loop :string] [:round :int] [:role :keyword]
      [:attempt [:enum :first :retry :relaunch :stand-in]]]]
    [:stage {:optional true} :keyword]
    [:outcome TerminalState]
    [:requests [:vector Request]]
    [:queue-ms :int] [:starved-ms :int] [:held-ms :int] [:running-ms :int] [:attempts :int]
    [:usage [:map-of :keyword [:map [:value [:maybe :int]] [:partial :boolean]]]]]
   [:map {:closed true}
    [:session :string] [:type [:= :session]] [:owners [:vector Owner]] [:unread {:optional true} :string]
    [:conversations {:optional true} [:map-of :string Tokens]]
    [:tokens {:optional true} Tokens]
    [:outcome TerminalState]
    [:requests [:vector Request]]
    [:queue-ms :int] [:starved-ms :int] [:held-ms :int] [:running-ms :int] [:attempts :int]
    [:usage [:map-of :keyword [:map [:value [:maybe :int]] [:partial :boolean]]]]]
   [:map {:closed true}
    [:operator :string] [:day :string] [:type [:= :operator]] [:owners [:vector Owner]]
    [:conversations [:map-of :string Tokens]]
    [:usage [:map-of :keyword [:map [:value [:maybe :int]] [:partial :boolean]]]]]])

(Kind UnitOfWork
  "The smallest aggregate that imposes a change: follows one Recipe instance, holds a Session,
   owns its Jobs. The core's former 'unit', its name restored. One with no workstream is a fire
   of a :run? trigger — the core's former run stream — and ends when its Recipe is done."
  [:map {:closed true} [:id :string] [:workstream {:optional true} :string] [:recipe :map]
   [:session {:optional true} :string]])

(Module core-job
  "The Job's rules, pure: which transitions of JobState are legal and what each requires, whether
   a Job's Requests fit what the catalogue has free, which Timeout has run out, a JobType's
   memory Request from its measured rows, and the one AccountingRow a terminal Job, a downed
   Session or an operator day yields.

   HIDES the transition table of JobState — which state a launch Outcome, with what its executor
   reports, moves a Job to — the fit computation over the catalogue, the measured Request, and
   how an AccountingRow is folded from Attempts and an Enclosure's measurements."
  {:child [Owner JobState TerminalState BoundedTimeouts ServiceLifetime Timeouts Request JobType Launcher Binding Attempt Admission Job Pipeline Resource Tokens AccountingRow UnitOfWork]}
  (Operation transition
    "A Job moved by an event to its next state, or a refusal naming why the move is illegal."
    {:signature [:=> [:catn [:job Job] [:event :map]] [:or Job [:map [:refused :keyword]]]]})
  (Operation exclusive
    "The Resource a resource name is when it is one of the catalogue's exclusives —
     improvement-sweep, merge-lane, or recovery/<cause> — clutch-scope, of capacity one, held by
     the Job it is granted to; nil for any other name."
    {:signature [:=> [:catn [:resource :any]] [:maybe Resource]]})
  (Operation fits?
    "Whether every Request of a Job fits what the catalogue has free now."
    {:signature [:=> [:catn [:requests [:vector Request]] [:free [:map-of :string :int]]] :boolean]})
  (Operation expired
    "The Job clock a Job has run out at time `now`, or nil: schedule-to-start, counted from its
     :opened-at, while it has never been admitted; :budget, once its Admissions — an open one
     counted to `now` — sum to it. Nil for a Job whose Timeouts are ServiceLifetime. An Attempt's
     own clocks, start-to-close and heartbeat, are the launcher's watch, which ends the Attempt
     with a :clock Outcome. A waiting Job whose Request the host could never cover runs out of none:
     the core expires it as :never-fits, which fails it with the gate's words."
    {:signature [:=> [:catn [:job Job] [:now :int]]
                 [:maybe [:enum :schedule-to-start :budget]]]})
  (Operation accounting-row
    "The one AccountingRow of a terminal Job, folded from its record and the meter of every
     Attempt whose end was reported, with the owner chain, starved time,
     trigger and review loop the core hands it."
    {:signature [:=> [:catn [:job Job] [:measured :map]] AccountingRow]})
  (Operation conversation-key
    "The conversation an Attempt's meter is counted under on a row: the one its executor recorded,
     else <job>/<n>."
    {:signature [:=> [:catn [:job :string] [:meter :map]] :string]})
  (Operation conversations
    "A Job's Attempt meters' tokens by the conversation each is counted under."
    {:signature [:=> [:catn [:job :string] [:meters [:sequential :map]]] :map]})
  (Operation row-tokens
    "What a row spent, by model and kind: its conversations' tokens summed, with the :tokens of a
     row folded before rows named conversations."
    {:signature [:=> [:catn [:row :map]] :map]})
  (Operation stray-meter?
    "Whether a command sent on a stream under a key reports an Attempt's end with a meter under another key than that Attempt's own, which a core refuses."
    {:signature [:=> [:catn [:stream :string] [:key :string] [:command :map]] :boolean]})
  (Operation metered-row
    "A row amended by an Attempt metered after it was folded: the meter's tokens added under its
     conversation, its usage the larger."
    {:signature [:=> [:catn [:row AccountingRow] [:amendment :map]] AccountingRow]})
  (Operation measured-request
    "A JobType's memory Request, given its AccountingRows of the last fourteen days, which the
     dispatcher reads from committed state: the 95th-percentile measured peak once five rows
     measured one, else the static cost table's figure, which its JobType's default Requests carry."
    {:signature [:=> [:catn [:job-type JobType] [:rows [:vector AccountingRow]]] Request]})
  (Operation cpu-request
    "A JobType's CPU Request, in centicores, given its AccountingRows of the last fourteen days:
     its static figure, raised to the 95th-percentile CPU peak its rows measured once five rows
     measured one and never lowered by them — every such reading is partial, so a lower bound.
     The request of a Job that mostly waits on a model — an agent's, a review
     fixer's, a model call's, a review loop's — and a fukan check's is never raised: they hold it
     through long stretches that use far less, and the gate's measured load covers their bursts."
    {:signature [:=> [:catn [:job-type [:or :keyword :string]] [:rows [:sequential :map]]] Request]})
  (Operation session-row
    "The one AccountingRow of a Session's Enclosure, folded when a down of the Session is
     committed: what its chat's conversations were metered at."
    {:signature [:=> [:catn [:session :string] [:owners [:vector Owner]] [:measured :map]] AccountingRow]})
  (Operation operator-row
    "The one AccountingRow of a clutch's operator Enclosure for a finished UTC day, committed by
     the collector's :operator-days pass: what each conversation run in it that
     day spent."
    {:signature [:=> [:catn [:clutch :string] [:day :string] [:measured :map]] AccountingRow]}))
