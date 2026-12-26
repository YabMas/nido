(ns canvas.core.domain
  "Self-spec: `nido.core.domain`, a module of the target coordination core (the
   nido-archetecture-review design). Its claims are in canvas.claims.core-target."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [canvas.core.job :as job]
            [canvas.core.rebase :as rebase]
            [fukan.common.typing.malli]))

(Kind Watch
  "A standing wait a workstream holds: wake its conductor when a condition holds. Numbered by the
   fold, set by whoever sent :set-watch (:by — the conductor, a person, a unit's process, or the
   core itself), with the words saying what is awaited (:why), and a lapse no later than seven days
   after it was set, at which it fires as lapsed. :on is a condition of a kind the watch-kind
   registry names, parsed when the watch is set: one the core decides over a workstream's state and
   the time, or one an observer above the core attests (an :event from a source the intake host runs from
   configuration, named by its opaque id — never a source config, which the core does not parse)."
  [:map
   [:id :string]
   [:on [:multi {:dispatch :kind}
         [:review-claim-free [:map [:kind [:= :review-claim-free]] [:ws {:optional true} :string]]]
         [:session [:map [:kind [:= :session]] [:unit :any] [:status :keyword]
                    [:ws {:optional true} :string]]]
         [:entry [:map [:kind [:= :entry]] [:entry-kind :keyword] [:after :int]
                  [:ws {:optional true} :string]]]
         [:time [:map [:kind [:= :time]] [:at :int] [:ws {:optional true} :string]]]
         [:event [:map [:kind [:= :event]] [:source :string] [:filter :map]]]]]
   [:why :string]
   [:by :keyword]
   [:set-at :int]
   [:lapses-at :int]])

(Module core-domain
  "The rules a workstream and its UnitOfWorks change by. A UnitOfWork is one goal and its
   argument — intent, baseline, design, their judgements — in exactly one project, following one
   Recipe instance and owning its Jobs; a workstream is the arc composing its UnitOfWorks, with
   its halts and decisions (each naming the UnitOfWork it concerns, or none for the whole
   workstream), its landing order and its landings. A command is decided against its whole
   workstream: a pure decision from current state and command to events or a refusal, a pure fold
   of an event into state, and pure readings of that state for its callers.

   HIDES how a command against current state becomes events or a refusal and how events fold into
   state, so that an illegal state (an open ask whose Job is not Held, a workstream landed before
   its UnitOfWorks) has no command that produces it. A Job's transitions and whether its Requests
   fit it takes from core-job; it holds
   neither rule. A workstream's identity and its ledger of work records are part of its state: an
   entry is appended only after the seq its author read, so a ledger that moved under an author
   refuses the append rather than numbering past it.

   A UnitOfWork with no workstream is the second kind of stream: one fire of a :run? trigger, with
   no ledger, inbox, chat or ask, over once its Recipe is done or its Session fails to come up.

   A journal is the third: records kept across fires, and nothing else. A record is one
   polymorphic shape, a map with a keyword :kind, which is all the core reads of it; each kind's
   fields are its writer's to check. Records are only ever appended, each after the record seq its
   author read.

   It publishes ask-problems, what is wrong with the form of an ask's content, which its admission
   applies and the ask tool's hook applies before the ask reaches decide."
  {:child [Watch]}
  (Operation decide
    "Decide a command against the whole workstream: the events it yields, or a refusal naming
     why, which changes nothing."
    {:signature [:=> [:catn [:state :map] [:command :map]]
                 [:or [:map [:events [:vector :map]]] [:map [:refused :map]]]]
     :delegates [job/transition job/fits?]}
    (Claim triggers-are-recorded-when-they-change
      "decide admits :record-triggers on the triggers stream alone, recording the set of each project named whose set differs from the one the stream holds, and refuses it as unchanged when none does."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-claim-s-standing-is-noted-when-it-changes
      "decide admits :note-claim-on-main on an open workstream for a :design on its ledger that is no older than the one noted, and refuses it where that design is noted with the same standing, commits and words, so a main that moves and changes none of them records nothing."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation ask-problems
    "What is wrong with the form of an ask's content — its question and each entry of its questions
     that breaks the question's form, each option that says no consequence — each an instruction
     naming its field; none when the ask is well formed."
    {:signature [:=> [:catn [:content [:maybe :map]]] [:sequential :string]]})
  (Operation evolve
    "Fold one event into a workstream's state."
    {:signature [:=> [:catn [:state :map] [:event :map]] :map]}
    (Claim a-session-keeps-which-jobs-serve
      "The state a Session's events fold to holds, as :serving after every event, exactly the ids of its service Jobs that are not its database's, were opened after its latest down by the times recorded on both, and have not ended; no other stream's state holds :serving."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation fold
    "The state a workstream's events fold to, from its first."
    {:signature [:=> [:catn [:events [:sequential :map]]] :map]})
  (Operation step
    "Decide a command and fold what it yields: the new state and its events, or the old state and
     the refusal."
    {:signature [:=> [:catn [:state :map] [:command :map]] :any]})
  (Operation accounting-events
    "The AccountingRows a command's events fold to: one per Job they end, an amendment for an Attempt metered after its Job's row, one per Session down — the rule the log's fold applies at each transaction's end."
    {:signature [:=> [:catn [:before :map] [:after :map] [:events [:sequential :map]] [:command :map]] [:sequential :map]]})
  (Operation job-settled?
    "Whether a Job is settled: it has ended and no Attempt of it is awaited, so nothing runs it
     again. A settled Job holds only what a reader of a settled Job reads."
    {:signature [:=> [:catn [:t [:maybe :map]]] :boolean] :delegates [attempt-awaited?]})
  (Operation settle-events
    "The settling a command's events imply, given the state before and after them: every Job they
     settled sheds what its executor runs, and every client Job but a Session's service Job joins
     its stream's settled ones, of which the newest hundred are held and an older one leaves the
     state, its AccountingRow its record — derived at the transaction's end after its
     AccountingRows, by step and by a fold over facts alike, and written as no fact."
    {:signature [:=> [:catn [:before :map] [:after :map]] [:sequential :map]] :delegates [job-settled?]})
  (Operation owner-ended-events
    "The cancellations a command's events imply, given the state before them: every client Job
     whose Owner they end, and in turn every one those own — what step adds to what decide
     answered, and what a fold over facts that leave them out derives again."
    {:signature [:=> [:catn [:state :map] [:events [:sequential :map]]] [:sequential :map]]})
  (Operation attempt-unknown-key
    "The unknown an Attempt leaves on its UnitOfWork when what it did cannot be known."
    {:signature [:=> [:catn [:job :string] [:attempt :int]] :string]})
  (Operation conductor-view
    "Stream state as its conductor reads it: served, its Jobs cut to those not ended, those its
     inbox names or a running conductor Job hears, and the newest ended of each unit, of the client
     Jobs and of the conductor; the rest counted by whose they are."
    {:signature [:=> [:catn [:st [:maybe :map]]] [:maybe :map]]})
  (Operation served
    "Stream state as a reader outside the core is served it: each Job's spec without what its
     executor runs (instructions, argv, MCP servers), every other field as the core holds it."
    {:signature [:=> [:catn [:st [:maybe :map]]] [:maybe :map]]})
  (Operation awaiting-person
    "The asks awaiting the person: exactly the open operator asks."
    {:signature [:=> [:catn [:state :map]] [:sequential :map]]})
  (Operation asks-the-person?
    "Whether an open ask is the person's to answer now: on a workstream that is open, or closed
     only between the phases of its plan."
    {:signature [:=> [:catn [:state :map]] :boolean] :delegates [awaiting-person]})
  (Operation concerns-open-ask?
    "Whether an open operator ask holds a UnitOfWork still: one naming it, one naming none, or one
     binding a call of its Jobs."
    {:signature [:=> [:catn [:state :map] [:unit-id :any]] :any] :delegates [awaiting-person]})
  (Operation finished-for?
    "Whether nothing on a workstream is left to finish, were it closed for an outcome: no job runs
     or is about to resume, and between phases no question waits on the person either."
    {:signature [:=> [:catn [:state :map] [:outcome [:maybe :keyword]]] :boolean]})
  (Operation machine-ask?
    "Whether an open ask is a failure the machine raised about itself — its conductor stopped —
     rather than a question: the person's move on it is a recovery, and no surface lists it as
     needing them."
    {:signature [:=> [:catn [:ask :map]] :boolean]})
  (Operation unit-of-work-status
    "Where a UnitOfWork with no workstream stands — :starting, :running, :done, :failed or
     :cancelled — or nil on a workstream."
    {:signature [:=> [:catn [:state :map]] [:maybe :keyword]]})
  (Operation activity
    "What the core is doing on a workstream, or nothing: an ask awaiting the person — :failed? when
     one is a machine failure, :failure-only? when every one is — an Attempt stuck, a Job Starved
     for capacity, a Job running, a Dispose Job deciding, or a Session starting — the move it owes
     between Jobs named as well as the Job running. An ask carries a stuck Attempt it outranks, set
     independently of :failed?: a reader of an ask accepts both."
    {:signature [:=> [:catn [:state :map]] [:maybe :map]]
     :delegates [asks-the-person? awaiting-person machine-ask? stuck-attempt]})
  (Operation attempt-awaited?
    "Whether the core still awaits the end of a Job's current Attempt: the Job runs or was
     cancelled, and no end of that Attempt is recorded — every recorded outcome records one."
    {:signature [:=> [:catn [:job :map]] :boolean]})
  (Operation attempt-recorded?
    "Whether a Job's current Attempt has its record: the Enclosure it runs in and what it is bound
     to, committed before anything of it started."
    {:signature [:=> [:catn [:job :map]] :boolean]})
  (Operation stuck?
    "Whether a Job's current Attempt is stuck: reported alive past its kill grace after it was
     ended, and its end not recorded (attempt-awaited?) — whatever the Job's state or the
     workstream's closure."
    {:signature [:=> [:catn [:job :map]] :boolean]})
  (Operation stuck-attempt
    "The workstream's stuck Attempt, or nothing: the one reading every stuck mark comes from."
    {:signature [:=> [:catn [:state :map]] [:maybe :map]]})
  (Operation job-type
    "The JobType a Job is of: a client Job's own, a core Job's its spec names, else the conductor's
     :dispose and a unit's :agent."
    {:signature [:=> [:catn [:job :map]] [:or :keyword :string]]})
  (Operation admission-class
    "The admission class the dispatcher asks the machine's gate for a Job in, read from the
     stream's committed state: a Job opened from inside another, its owner's; a conductor's hearing
     a person's input, or one the operator owns, :person; a workstream's Job, :unit; anything else
     — a UnitOfWork's, a loop's, a Session's — :background."
    {:signature [:=> [:catn [:state :map] [:job :map]] [:enum :person :unit :background]]})
  (Operation never-admitted?
    "Whether a Job was opened to wait and has never been admitted, so none of its work exists."
    {:signature [:=> [:catn [:job :map]] :boolean]})
  (Operation arrival
    "When a Job took its place in line: its opening — or, where an operator ask cancelled the Job of
     its UnitOfWork before it while that one had never been admitted, that Job's place, so asking
     the person costs a UnitOfWork none of the wait it has done."
    {:signature [:=> [:catn [:job :map]] [:maybe :int]]})
  (Operation live-enclosures
    "Every Enclosure an Attempt of a stream's not-yet-ended Jobs recorded, with its Job, JobType and
     owner chain read by the rules a Job's AccountingRow is folded by: what the store's and the
     in-process core's enclosures read answer for a live Job."
    {:signature [:=> [:catn [:ws :string] [:state :map]] [:sequential :map]]})
  (Operation session-up-since
    "When the Session whose stream state it is last came up — its first service Job opened after
     its previous down — or nil: the one reading its row's up time is taken from."
    {:signature [:=> [:catn [:state :map]] [:maybe :int]]})
  (Operation session-chat-enclosure
    "The Enclosure the Session whose stream state it is runs its chat in now — the latest recorded
     since a down last ended its chat or left it to another Session — or nil."
    {:signature [:=> [:catn [:state :map]] [:maybe :map]]})
  (Operation session-chat-enclosures
    "Every Enclosure the Session whose stream state it is holds a chat in now: its own, and any
     that came with a chat from another Session."
    {:signature [:=> [:catn [:state :map]] [:sequential :map]]})
  (Operation session-chat-others
    "The other Sessions a chat of the Session whose stream state it is ever came from or left to:
     followed from one to the next they reach every Session that may hold a chat of its."
    {:signature [:=> [:catn [:state :map]] [:set :string]]})
  (Operation session-chat-windows
    "What the next down of the Session whose stream state it is meters its chat from: which
     conversations, in which directories, from when — its own chat's from its latest down, and each
     chat's that came from another Session from when that one accounted for it."
    {:signature [:=> [:catn [:state :map]] [:sequential :map]]})
  (Operation session-command?
    "Whether a command decided against a stream state is on a Session's stream, the one that opens
     it among them."
    {:signature [:=> [:catn [:state :map] [:command :map]] :boolean]})
  (Operation next-times
    "The latest times a core has given, to any command and to one on a Session's stream, once it
     gives the next at the system's time: later than every Session's before it for one on a
     Session's stream, and never before the latest given for any."
    {:signature [:=> [:catn [:times :map] [:session :boolean] [:wall :int]] :map]})
  (Operation session-chat-to-carry
    "What the Session `to` names records of the chat it takes over from the one whose stream state
     it is — its Enclosures, the windows that one has not accounted for, and when it left — or nil."
    {:signature [:=> [:catn [:state :map] [:to :string] [:dirs [:sequential :string]]] [:maybe :map]]})
  (Operation without-unreceived-leavings
    "A Session's stream state without each record of a chat leaving it that the Session it names,
     read in the states given, never received: such a move was never made, so the chat is on this
     one's row."
    {:signature [:=> [:catn [:state :map] [:others [:map-of :string [:maybe :map]]]] :map]})
  (Operation uncarried-chats
    "The commands that record each chat a Session's down left to another on that one, where nobody
     has: one command for the whole move, named by the Session it left and when."
    {:signature [:=> [:catn [:states [:map-of :string :map]]] [:sequential :map]]})
  (Operation session-members-up
    "The names of a Session's members that are up as the core knows it: one that runs no service
     while it is a member, one that does while its Session's state says a service Job serves; a
     Session that never opened a Job answers its serving members by the probe it is given."
    {:signature [:=> [:catn [:state :map] [:unknown-up? [:? ifn?]]] [:set :string]]}
    (Claim up-is-read-from-what-serves
      "session-members-up answers a member that runs services as up exactly when its Session's :serving names a Job, or, where its Session never opened one, when the probe it is given says so. It works the same answer out of the Jobs themselves only for a state without :serving, which a core older than that key serves."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation session-chat-conversations
    "The conversations the Session whose stream state it is recorded its chat running since a
     down last ended its chat or left it to another Session: those its next down's AccountingRow carries."
    {:signature [:=> [:catn [:state :map]] [:set :string]]})
  (Operation violations
    "Every invariant a state breaks, as data; empty when the state is legal."
    {:signature [:=> [:catn [:state :map]] [:sequential :map]]})
  (Operation session-want
    "What a unit's session should be in a state: :up, :stopped or :destroyed — or nil for a
     UnitOfWork whose first Job runs on the command executor, which owes no session."
    {:signature [:=> [:catn [:state :map] [:unit :map]] [:maybe :keyword]]})
  (Operation sessions-owed
    "Every unit whose session is not what it should be, with the want — read from the log alone;
     whether an attempt is being made is control's. A failed bring-up is not owed again until it is
     retried; a refused destroy is never owed again; a want control gave up on is owed nothing more
     until the want changes."
    {:signature [:=> [:catn [:state :map]] [:sequential :map]]})
  (Operation code-held
    "Why a UnitOfWork's Jobs may not change code, or nil when they may: the recipe runs on the
     workstream and no design of it stands cleared. A Job started while it holds runs read-only,
     save the Job started as the rebase on a UnitOfWork that owes one."
    {:signature [:=> [:catn [:state :map]] [:maybe :keyword]]})
  (Operation rebases-owed
    "The open units that owe a rebase, each with the main it owes it onto and
     who owes it: the core, or an agent. None whose change is in the landing queue short of
     needing work."
    {:signature [:=> [:catn [:state :map]] [:sequential :map]]
     :delegates [rebase/owed-by]})
  (Operation core-rebases-due
    "The rebases the core may start now: those it owes itself whose unit nothing holds still."
    {:signature [:=> [:catn [:state :map] [:now :int]] [:sequential :map]]
     :delegates [rebases-owed rebase/due?]})
  (Operation core-rebase?
    "Whether a Job is the core's own rebase of a unit, and so no turn of the unit's."
    {:signature [:=> [:catn [:job :map]] :boolean]})
  (Operation first-jobs-owed
    "The first Jobs owed: each open UnitOfWork opened with a first Job that no Job of it but its
     rebase has started yet, whose Session is ready — or which owes none, its first Job running on
     the command executor — and that owes no rebase."
    {:signature [:=> [:catn [:state :map]] [:sequential :map]]})
  (Operation latest-seq
    "The seq of the newest entry on a workstream's ledger; 0 when it holds none."
    {:signature [:=> [:catn [:state :map]] :int]})
  (Operation refused-sessions
    "Every unit whose session's destroy was refused, with the working copy kept and why — read
     whatever the stream's standing, since a refusal is terminal."
    {:signature [:=> [:catn [:state :map]] [:sequential :map]]})
  (Operation summary
    "What a reader of many workstreams needs of one, read off its state alone — project, title,
     refs, facets, birth, closure, ledger position, liveness and the asks awaiting the person, and
     whether a person owes it a move now — and, only when there is one, its refused sessions."
    {:signature [:=> [:catn [:state :map]] :map]
     :delegates [asks-the-person? awaiting-person refused-sessions]})
  (Operation exhausted?
    "Whether an Attempt's ending detail says the host refused it resources. Such an Attempt of a
     conductor's Dispose Job is no failure — it counts toward no stop ask — but defers the next
     wake."
    {:signature [:=> [:catn [:detail :map]] :boolean]})
  (Operation exhaustion-backoff-ms
    "How long the conductor waits before its next wake after its nth consecutive exhausted Dispose
     Attempt: doubling, bounded."
    {:signature [:=> [:catn [:n :int]] :int]})
  (Operation record-count
    "How many records a stream's state holds; a state stored before streams counted their records
     counts the records it carried."
    {:signature [:=> [:catn [:state :map]] :int]})
  (Operation without-records
    "A stream's state with the records a state stored before streams counted their records carried
     replaced by their count and each kind's newest seq — what a stream's state keeps now."
    {:signature [:=> [:catn [:state :map]] :map]})
  (Operation review-claim
    "The review claim that holds on a workstream's state: one taken and neither released nor
     lapsed, else nothing. Its lease is control's, which lapses a dead holder's claim by a fact."
    {:signature [:=> [:catn [:state :map]] [:maybe :map]]})
  (Operation claims-resuming
    "The keyed commands renewing every review claim whose lease was unexpired when the core last
     stopped for the time it had left then, keyed by the lease and the stop."
    {:signature [:=> [:catn [:leases [:map-of :string :map]] [:stopped-at :int]] [:sequential :map]]})
  (Operation claims-lapsing
    "The keyed commands lapsing every review claim whose lease passed more than a grace ago,
     keyed by the lease so one posted twice is decided once."
    {:signature [:=> [:catn [:leases [:map-of :string :map]] [:now :int] [:grace :int]] [:sequential :map]]})
  (Operation watch-fires
    "Whether an open watch fires on a workstream's state at a moment, and how: :lapsed once its
     lapse has come, else :fired when its condition is one the core decides over that state and
     the time and it holds; nothing otherwise, and nothing for a condition only an observer attests."
    {:signature [:=> [:catn [:state :map] [:watch Watch] [:now :int]] [:maybe :map]]})
  (Operation watch-next-due
    "The earliest moment after now at which an open watch of any of the given workstreams' states
     can come to fire with no commit to say so — its lapse or a time condition's moment — or
     nothing. A review claim ends by a commit."
    {:signature [:=> [:catn [:states [:map-of :string :map]] [:now :int]] [:maybe :int]]}))
