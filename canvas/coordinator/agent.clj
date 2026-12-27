(ns canvas.coordinator.agent
  "Self-spec: `nido.coordinator.agent` — the job-client: a Job opened, admitted and awaited from
   outside the core (the factory design, ws-20261205-0d3cbd)."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.launch :as launch]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Kind JobAnswer
  "What launch! answers, a value and never thrown, tagged by :answer: :succeeded, carrying the
   Job's typed output whatever its JobType's :output schema makes it; :ended, the Job's other
   terminal state with the Outcome its Attempt ended with where one ran; or why nothing ran —
   :budget-refused with parse-budget-ms's refusal, :core-refused with the core's reason,
   :unreachable with the cause, or :not-started with platform-launch's reason, or :never-fits with
   the machine gate's words for a request the host could never cover."
  [:or
   [:map {:closed true} [:answer [:= :succeeded]] [:job :string] [:output :any]]
   [:map {:closed true} [:answer [:= :ended]] [:job :string]
    [:state [:enum :failed :aborted :cancelled]] [:outcome {:optional true} launch/Outcome]]
   [:map {:closed true} [:answer [:= :budget-refused]]
    [:refused [:enum :budget-undeclared :budget-unreadable]]]
   [:map {:closed true} [:answer [:= :core-refused]] [:reason :keyword]]
   [:map {:closed true} [:answer [:= :unreachable]] [:cause :string]]
   [:map {:closed true} [:answer [:= :not-started]] [:job :string]
    [:refused [:enum :unrecorded :enclosure-failed :host-refused :never-fits]] [:because :string]]])

(Kind Handed
  "What open-handed! answers, a value and never thrown, tagged by :answer: :admitted with the
   admitted Job's id, its Attempt to be started where it is handed; :core-refused with the core's
   reason; or :unreachable with the cause."
  [:or
   [:map {:closed true} [:answer [:= :admitted]] [:job :string]]
   [:map {:closed true} [:answer [:= :core-refused]] [:reason :keyword]]
   [:map {:closed true} [:answer [:= :unreachable]] [:cause :string]]])

(Kind DownCommitted
  "What commit-session-down! answers, a value and never thrown, tagged by :answer: :committed with
   the Session whose down is committed; :core-refused with the core's reason; or :unreachable with
   the cause."
  [:or
   [:map {:closed true} [:answer [:= :committed]] [:session :string]]
   [:map {:closed true} [:answer [:= :core-refused]] [:reason :keyword]]
   [:map {:closed true} [:answer [:= :unreachable]] [:cause :string]]])

(Module coordinator-agent
  "Open a Job of a named JobType from outside the core, have the core admit it, run its Attempt
   through platform-launch in the caller's process, and await it — owned by the calling Job, or,
   for a caller running in no Job, by the Owner it names (the workstream it acts for, or its
   clutch's :operator Owner). Or open a Job whose Attempt is started where it is handed — a
   Session's service Job — and answer once the core admits it. Or commit a Session's down for the
   program bringing it down, before that program stops any of its service processes. Or record
   the Enclosure a Session's chat runs in, and the conversation a chat runs. What callers
   depend on is the public vars of nido.coordinator.agent that its requirers in src/ use: these
   six, the recorder ports and operator Enclosure a process outside the core binds
   platform-launch to, a finished call's log, the registry's answers and the budget vocabulary.

   HIDES how a caller outside the core opens a Job and has the core admit it, which executor runs
   its Attempt in the caller's process and how its output is parsed to its JobType's schema, and
   the wait for both. For an agent call the executor is the adapter executor-registry gives for the
   agent the call names (the registry's default when it names none): it maps nido's data — prompt,
   answer schema, tools profile, readable and writable dirs, model tier, resume handle — onto a
   command line and reads its report back. Nothing past this module knows a provider's flags or
   output format.

   It is also how the Review band reaches the registry's policy over agents, which it may not
   reach in Core itself: `agents`, `default-agent`, `stand-in` and `executes?` pass the registry's
   answers on unchanged, over opaque agent keywords. And its callers state budgets in its
   vocabulary: parsing answers a named refusal for an absent or unparseable duration rather than
   nil, since a brake that silently is not there is worse than no brake."
  {:child [JobAnswer Handed DownCommitted]}
  (Operation parse-budget-ms
    "A duration like `30m`, `45m` or `2h` in milliseconds, or, as a value and never thrown, a
     refusal naming why there is none — no budget declared, or one it cannot read. Never nil: nil
     for an unparseable budget is how agents came to run with no wall clock at all."
    {:signature [:=> [:catn [:s [:maybe :string]]]
                 [:or :int
                  [:map {:closed true}
                   [:refused [:enum :budget-undeclared :budget-unreadable]]
                   [:budget {:optional true} :any]]]]})
  (Operation launch!
    "Open a Job of a named JobType under the calling Job or the Owner the caller names, have the
     core admit it, start its Attempt through platform-launch in this process and await it. Blocks.
     Answers, as a value and never thrown, one of three: its typed output once the Job succeeded;
     its other terminal state with the Outcome its Attempt ended with where one ran; or that nothing
     ran — its budget was refused, with parse-budget-ms's refusal, or the core refused it, with its
     reason, or could not be reached, or its Attempt did not start, with platform-launch's reason.
     Its :budget is the trigger's for a Job a trigger's fire
     starts to do its work, and otherwise its JobType's default or one the caller names; no clock of
     its caller's cuts it. A Job owned by another Job is bounded by its owner instead: it ends when
     the Job owning it ends."
    {:signature [:=> [:catn [:opts :map]] JobAnswer]
     :delegates [parse-budget-ms launch/launcher launch/start-attempt! launch/await-outcome! launch/end-unanswered! launch/end-ended! launch/start-open? launch/held-for]}
    (Claim an-ended-attempt-is-waited-out-by-its-call
      "A call whose Attempt was ended rather than exited — its deadline or heartbeat ran out, it was ended on request, or its await threw — records its Job ended, and answers, only once end-ended! confirms that its Enclosure holds no process; a container the runtime did not say has ended confirms nothing. Until then it asks again, bounded by no budget, reports the Attempt :record-stuck once when the first try does not confirm it, and says its Enclosure and the reason then and whenever the reason changes."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim an-unanswered-start-is-waited-out-by-its-call
      "A call whose Attempt's start platform-launch answered :may-run, or that threw while that start was not answered for, records its Job ended, and answers, only once end-unanswered! confirms that nothing of the Attempt runs or will. It asks again until it is confirmed, bounded by no budget, reports the Attempt :record-stuck once when the first try does not confirm it, and says its Enclosure and the reason then and whenever the reason changes. It waits on the thread that made the call."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation open-handed!
    "Open a Job whose Attempt is started where it is handed — a Session's service Job, owned by
     that Session, whose Owner it records first — and answer it once the core admits it, or with
     the core's refusal or unreachability, as a value."
    {:signature [:=> [:catn [:opts :map]] Handed]})
  (Operation recorder
    "The recorder port a process outside the core binds platform-launch to while it starts an
     Attempt of a Job it opened — one it awaits, or one handed to it: the Attempt's record
     committed through the core client before any process of it starts."
    {:signature [:=> [:catn [:stream :string] [:job :string]] :map]})
  (Operation job-end
    "How a Job of a stream ended, as the core committed it, for a reader that did not open it: its
     terminal state, why, and whether an Attempt of it was begun; nil while it has not ended, or
     where the core did not say."
    {:signature [:=> [:catn [:stream :string] [:job :string]] [:maybe :map]]})
  (Operation commit-session-down!
    "Commit a Session's down on its :session Owner, without ending that Owner, for the
     composition-root program bringing it down, which stops none of the Session's service
     processes before this answers :committed; answered as a value.
     The Session's chat ends with it."
    {:signature [:=> [:catn [:opts :map]] DownCommitted]})
  (Operation open-chat-enclosure!
    "The Enclosure a Session's chat runs in until its next down: the one
     recorded on the Session since its latest down, else a :session Enclosure owned by the Session,
     made and recorded on it now, the Session recorded first; the reaper ends it once a down of the
     Session is committed. Answered as a value: the Enclosure, the core's refusal, or that it was
     not reached."
    {:signature [:=> [:catn [:opts :map]]
                 [:or [:map {:closed true} [:answer [:= :opened]] [:enclosure :map]]
                  [:map {:closed true} [:answer [:= :core-refused]] [:reason :keyword]]
                  [:map {:closed true} [:answer [:= :unreachable]] [:cause :string]]]]})
  (Operation record-session-member!
    "Record on a Session one session it carries, as nido brought it up there — opening the Session
     first when it is not yet. Answered as a value: recorded, the core's refusal, or that it was
     not reached."
    {:signature [:=> [:catn [:opts :map]] :any]})
  (Operation record-session-stopped!
    "Record that a session was taken down on purpose while its Session goes on for another. Answered
     as record-session-member! is."
    {:signature [:=> [:catn [:opts :map]] :any]})
  (Operation record-session-member-left!
    "Record that a Session no longer carries a session. Answered as record-session-member! is."
    {:signature [:=> [:catn [:opts :map]] :any]})
  (Operation record-chat-conversation!
    "Record a chat's conversation on the Session it runs for, else on its clutch's operator: the
     conversations a Session's row, or an operator day's, is metered from. Answered as a value:
     recorded, the core's refusal, or that it was not
     reached."
    {:signature [:=> [:catn [:opts :map]]
                 [:or [:map {:closed true} [:answer [:= :recorded]]]
                  [:map {:closed true} [:answer [:= :core-refused]] [:reason :keyword]]
                  [:map {:closed true} [:answer [:= :unreachable]] [:cause :string]]]]})
  (Operation read-log
    "A call's log read again, by the adapter of the agent that wrote it, as its report — nil for
     the agent a call that names none runs on."
    {:signature [:=> [:catn [:agent [:maybe :keyword]] [:log-path :string]] :map]})
  (Operation agents
    "Every agent a one-shot call may name — the registry's answer."
    {:signature [:=> [:catn] [:set :keyword]]})
  (Operation default-agent
    "The agent a review is judged by when nothing names one — the registry's answer."
    {:signature [:=> [:catn] :keyword]})
  (Operation stand-in
    "The agent that judges in an agent's place and the refusals it stands in on, or nil — the
     registry's answer."
    {:signature [:=> [:catn [:agent :keyword]] [:maybe :map]]})
  (Operation executes?
    "Whether an agent runs commands of its own choosing — the registry's answer."
    {:signature [:=> [:catn [:agent :any]] :boolean]}))
