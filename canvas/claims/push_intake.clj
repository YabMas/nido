(ns canvas.claims.push-intake
  "The claims the push-intake design commits nido to — one push-shaped intake for Slack, Notion and
   GitHub, and the retry rule beside it — declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :as boot-intake]
            [canvas.coordinator.lane.github :as coordinator-lane-github]
            [canvas.coordinator.lane.github-issue-intake :as coordinator-lane-github-issue-intake]
            [canvas.coordinator.lane.notion-sync :as coordinator-lane-notion-sync]
            [canvas.coordinator.record.tickets :as coordinator-record-tickets]
            [canvas.coordinator.source.core :as coordinator-source-core]
            [canvas.coordinator.source.github :as coordinator-source-github]
            [canvas.coordinator.source.notion :as coordinator-source-notion]
            [canvas.coordinator.source.notion-pages :as coordinator-source-notion-pages]
            [canvas.coordinator.source.slack :as coordinator-source-slack]
            [canvas.coordinator.source.slack-events :as coordinator-source-slack-events]
            [canvas.coordinator.work :as coordinator-work]
            [canvas.integration.slack :as integration-slack]))

(Claim contract-is-push
  "A source plugin's contract is start!(source-config, deliver!) answering {:stop!}: the intake host starts and stops instances and never calls into one to make it observe anything, so when an adapter delivers is the adapter's own decision."
  {:about [coordinator-source-core/source-registry boot-intake/boot-intake] :evidence "round"})

(Claim no-timer-above-source
  "No code outside the Source band reads Slack, Notion or GitHub on a timer: GitHub merges, assigned and unassigned issues, and changes to a linked Notion page's status or ball holder arrive as events from the GitHub and Notion adapters, and the Lane modules that act on them are consumers of those events, each handed every such event of its project whether or not a trigger also matches it; their outbound calls (a Notion nudge, a page write) remain theirs."
  {:about [boot-intake/boot-intake coordinator-source-github/source-github coordinator-source-notion-pages/source-notion-pages coordinator-lane-github/lane-github-merge coordinator-lane-github-issue-intake/lane-github-issue-intake coordinator-lane-notion-sync/lane-notion-sync] :evidence "round"})

(Claim github-and-notion-poll
  "GitHub and Notion events reach nido only from pollers inside their Source-band adapters: the daemon runs no webhook listener and uses no relay or gh webhook forward, since neither platform's webhooks can reach a daemon with no public URL."
  {:about [coordinator-source-github/source-github coordinator-source-notion-pages/source-notion-pages coordinator-source-core/source-registry] :evidence "round"})

(Claim one-event-shape
  "An event is {:type :source-config :event-id :payload} whatever produced it; its event id and payload are a function of the external change alone, so the same change observed by a webhook, a socket or a poll yields the same event, and routing reads nothing that says how it arrived."
  {:about [coordinator-source-core/emit-broadcast! coordinator-source-core/source-events] :evidence "round"})

(Claim deliver-parses-and-answers
  "An adapter turns its platform's wire into an event; deliver! is where that event becomes trusted: it checks it against the event schema (a registered :type, a :source-config map, a non-blank string :event-id, a :payload map) and answers, without throwing, one of :delivered (written durably), :duplicate (its identity already taken), :rejected (malformed, and written durably to the queue's quarantine for a person to read) or :failed (nothing durable was written)."
  {:about [coordinator-source-core/emit-broadcast! coordinator-source-core/source-queue] :evidence "round"})

(Claim delivery-is-durable-before-ack
  "An adapter acknowledges a platform delivery (a Socket Mode envelope, a future webhook response) or advances its poll cursor past a change only after deliver! answered :delivered, :duplicate or :rejected for it — each of which leaves the event durable in nido; on :failed it neither acknowledges nor advances, so the platform redelivers it or the next poll observes it again."
  {:about [coordinator-source-core/emit-broadcast! coordinator-source-slack-events/source-slack-events integration-slack/slack-socket] :evidence "round"})

(Claim event-id-taken-once
  "The queue takes each (source-config, event id) once: a second deliver! of an identity that is queued, claimed or retired answers :duplicate and writes nothing, and a retired identity stays taken after its envelope's body is discarded. Instances of different source-configs observing one change each take their own identity, so each config's envelope reaches its own triggers whatever order they arrive in. This is the one dedup for every adapter; an adapter's own memory is a cursor for what to observe next, never the guard against a repeat."
  {:about [coordinator-source-core/source-queue coordinator-source-core/emit-broadcast!] :evidence "round"})

(Claim dispatch-at-least-once
  "An envelope stays claimed until dispatch of it returns and is retired only then; an envelope still claimed when the intake host starts is dispatched again, in whole, to every target it routes to. Together with the queue's admission and fire-key-from-event, every admitted envelope is dispatched at least once and produces each of its outcomes at most once."
  {:about [coordinator-source-core/drain! boot-intake/boot-intake] :evidence "round"})

(Claim dispatch-in-admission-order
  "Envelopes of one source-config are dispatched in the order the queue admitted them: a later one is never dispatched while an earlier one of the same source-config is claimed and unretired. An envelope whose dispatch threw is dispatched again on the intake host's next dispatch pass, ahead of every later envelope of its source-config. This order is what keeps a Lane consumer, which settles by an item's current state rather than by event identity, from re-applying an older change over a newer one, so dispatch-at-least-once's at-most-once outcomes hold for it."
  {:about [coordinator-source-core/drain! boot-intake/boot-intake] :evidence "round"})

(Claim fire-key-from-event
  "Every envelope has an identity — a broadcast its event id, a direct-target envelope the key its caller enqueued it under, else the id the queue gave it — and every outcome a trigger-routed dispatch produces is keyed by its target and that identity, and repeats as a no-op; a retry attempt adds its record's attempt ordinal to that key, and only the retry rule issues one (failed-reaction-retried): a unit opened by open-fire! and a run started by start-run! are admitted under a core command key of the trigger and the identity; a pen made by enqueue-inbox! is found by the identity before one is made; a Lane consumer acts on an event only through a settlement that answers the already-settled state unchanged. No outcome's admission key is a ref, a payload id or a fresh random value; the guards that decide by ref or payload id whether a first fire produces anything — open-fire!'s :settled and :running answers, enqueue-inbox!'s one workstream per ref, and the triage gate on a payload's id — stay beside that key, and dispatch tells a first fire from a replay and from a newer identity's reaction before any of them, as real-change-supersedes states; an attempt is admitted by the retry rule's own check instead (failed-reaction-retried). A dispatch interrupted part-way is completed by dispatching the whole envelope again. A drain source's envelope goes to the work plane's drain instead, which does not start again a plan it already started and keys its core commands by the drain, slice or fire they act on."
  {:about [coordinator-work/open-fire! coordinator-work/start-run! coordinator-work/enqueue-inbox! boot-intake/boot-intake] :evidence "round"})

(Claim catch-up-or-say-so
  "An adapter whose platform allows catching up delivers after a restart what changed while the intake host was down, by a cursor persisted with its state and read back until it reaches the present — not by a fixed-size latest listing and not by re-seeding — so a GitHub poller pages merged PRs and issue changes back to its cursor however many there were. An adapter that cannot catch up states in its source health that it is push-only and since when it last held its connection; the Slack owl-reaction adapter is such an adapter."
  {:about [coordinator-source-core/source-registry coordinator-source-github/source-github coordinator-source-slack-events/source-slack-events] :evidence "round"})

(Claim push-and-poll-may-share-a-source
  "Producers delivering under one source-config — an adapter's push channel and its poller, or an old and a new producer run side by side during a migration — may deliver the same event at once, with no coordination between them beyond event-id-taken-once; nothing else in the system is told which one delivered first."
  {:about [coordinator-source-core/source-queue coordinator-source-core/source-registry] :evidence "round"})

(Claim socket-is-one-adapter
  "The Slack Socket Mode adapter delivers each owled thread from the socket's callback thread through deliver!, holding no in-memory inbox between arrival and delivery; a thread that cannot be read yet is retried by the adapter, and the envelope it came in is acked only once the thread is delivered."
  {:about [coordinator-source-slack-events/source-slack-events] :evidence "round"})

(Claim one-socket-fans-out
  "The daemon holds one Socket Mode connection while any :slack-events or :slack-channel instance runs, whichever started first, and no instance owns it to another's exclusion: every reaction_added and message event it carries is handed to every running Slack instance, and each delivers under its own source-config what that config admits. An envelope is acked only once deliver! has answered :delivered, :duplicate or :rejected for every event an instance took from it."
  {:about [coordinator-source-slack-events/source-slack-events coordinator-source-slack/source-slack integration-slack/slack-socket] :evidence "round"})

(Claim slack-channel-over-socket
  "The :slack-channel adapter receives its channel's messages as message events of the daemon's one Socket Mode connection ([one-socket-fans-out]) and delivers each one that qualifies under the filtering it applies now — a top-level message of its configured channel whose subtype is not in :subtypes-skip (by default the channel join, leave, topic, purpose, name and archive subtypes) — identified by channel and ts. It reads channel history only to catch up: after a restart or a reconnect, from its persisted ts cursor to the present, delivering what it missed as the same events; with no cursor it starts at the present."
  {:about [coordinator-source-slack/source-slack integration-slack/slack-socket] :evidence "round"})

(Claim duplicate-delivery-tested
  "The landed tree carries a test, run by bb nido:test, that delivers one external event twice through deliver! and the intake host's dispatch and observes one fire; bb nido:test and bb nido:design:check are green on that tree."
  {:about [coordinator-source-core/source-queue boot-intake/boot-intake] :evidence "round"})

(Claim retry-beside-intake
  "A retry re-attempts the reaction to an envelope the queue already admitted; it never calls deliver!, writes an envelope or asks an adapter for anything, and no source adapter or source-config holds retry state or re-delivers in order to cause one. Admission stays once per (source-config, event id) whether or not a retry of that event is pending. Reconcile mode re-delivers nothing as a retry: with :reconcile? true a :notion-view instance's first listing delivers every member already in the view, and after that it delivers what any view delivers."
  {:about [coordinator-source-core/source-queue coordinator-source-core/emit-broadcast! coordinator-source-notion/source-notion boot-intake/boot-intake] :evidence "round"})

(Claim failed-reaction-retried
  "A reaction is the unit open-fire! opens or the run start-run! starts for a trigger-routed envelope, or the reaction real-change-supersedes arms for a newer identity. A failed turn leaves its unit open, so failure is read from idleness, not from a close: for a trigger that declares :retry, a reaction has failed when it is idle — no turn running on it, no ask awaiting the person — or closed, and its consumer's settled? answers false for the envelope's payload; where the trigger's skill registers no settled?, when its latest turn ended :failed. A failed reaction is attempted again after a delay of :backoff doubled per attempt of its current budget and capped at :ceiling, at most :attempts times per budget (defaults 5m, 2h, 5); a budget is the attempts admitted since its record was armed or a \"Try again\" last renewed it (exhausted-is-asked), and the first attempt of a reaction real-change-supersedes arms is due at once. Each attempt takes the next ordinal of its record — a count of every attempt the record ever admitted, kept across restarts and never reset — and is admitted in the core under the key of its target, the envelope's identity and that ordinal, so no two attempts of one record share a key. An attempt is a new turn of the trigger's skill on the reaction's unit while it is open, else a new unit on the item's workstream, or for a run reaction a new run. The halt and the trigger's breaker apply to an attempt as to a first fire; open-fire!'s :settled and :running answers and the triage gate, which guard a first fire and read a failed reaction's still-open unit as underway, are not applied to it — an attempt is admitted instead only while its reaction is idle and settled? answers false, asked again just before it is dispatched. A due attempt the halt or the breaker holds back, or that finds a turn running or an ask open on its unit, waits and is not counted; a reaction settled meanwhile, by a person or the conductor, is not attempted."
  {:about [boot-intake/boot-intake coordinator-work/open-fire! coordinator-work/start-run!] :evidence "round"})

(Claim retry-state-durable
  "Retry state is kept under nido's home, apart from the source queue and every adapter's state, one record per reaction keyed by (project, trigger, envelope identity) — never by ref — holding the attempts made, when the next is due, the item's ref, its owner workstream once it has one ([exhausted-is-asked]), and one state of :pending, :settled, :exhausted, :superseded or :dropped. A restart of the intake host resumes every :pending record at its due time, and an attempt interrupted part-way is completed under its own key rather than counted twice."
  {:about [boot-intake/boot-intake] :evidence "round"})

(Claim exhausted-is-asked
  "A reaction's retry record holds its owner workstream once it has one. A unit reaction's owner is the workstream its unit opened on, held from arming. A run reaction's owner is held from arming only where its payload's ref already names a workstream; otherwise it has none until its attempts reach the cap, when the intake host takes as owner the workstream ensure-workstream! answers for the payload — the one its ref names, else a new one born activated — so no workstream is made for a run reaction that settles before its cap. An owner whose workstream is closed, or that a person deactivated, settles the reaction: its record becomes :settled and it is neither attempted nor asked, because a close or a deactivation is the person's (or a landing's) word that nothing more is owed there, and nido never reopens or reactivates one to retry. An owner that was never activated (a workstream reused from before activation existed) has :activated :by :nido appended before its blocker is written, since no person declined the recipe on it. When a reaction's attempts reach the cap and it is still unsettled, its record becomes :exhausted and the intake host appends a :blocker work record (report/Blocker, :format :blocker) on its owner and keeps that blocker's seq on the retry record. Its :needs names the trigger, the item's ref, the attempts made and how the last one ended; its :options are two, A \"Try again\" and B \"Let it be\". An unanswered blocker places the open, activated owner at :blocked, owed by the person (pipeline/owed-blocker), which is how it reaches Needs you and the gate; a pause the person put on the owner holds it there until they resume, and the blocker still stands. No core command is added: the core's operator ask binds an asked turn's call, and an exhausted reaction has no asked turn. Each pass the intake host reads the :blocker-answered naming the kept seq: the \"Try again\" label makes the record :pending with its budget renewed and its attempt ordinal kept, and its attempts are then admitted as [failed-reaction-retried] states — the blocker and its answer, being the retry rule's own entries, settle nothing ([consumer-opts-in]); \"Let it be\" makes it :dropped, and any other answer leaves it :exhausted and has the intake host append a fresh blocker restating the two options under a new kept seq. Nothing is retried while a kept blocker stands unanswered, and a record becomes :dropped only on the person's \"Let it be\"."
  {:about [boot-intake/boot-intake coordinator-work/open-fire! coordinator-work/start-run!] :evidence "round"})

(Claim real-change-supersedes
  "A real change to an item is a new event identity (one-event-shape). Dispatch tells its arrival apart before any first-fire guard runs. A replay — an identity already holding a retry record — arms nothing. A newer identity — one whose item ref holds an older :pending or :exhausted record under the same project and trigger — has those older records made :superseded and its own record armed in one write, taking over the older reaction's unit and owner, and is attempted once that unit is idle and settled? answers false; open-fire!'s :running answer and the triage gate are not applied to it. Any other identity is dispatched as a first fire. Each pass the intake host answers a :superseded record's unanswered kept blocker with a :blocker-answered marked :by :nido, carrying no grants, whose words name the newer identity — so one trigger never has two reactions to one item pending at once and no stale ask stays on Needs you. An item with no ref is superseded by nothing."
  {:about [boot-intake/boot-intake coordinator-work/open-fire!] :evidence "round"})

(Claim consumer-opts-in
  "A trigger opts its reactions in by data alone — :retry true, or a map of :attempts, :backoff and :ceiling — whatever its source; a skill may register one settled? predicate with the retry rule that reads only nido's own records and calls no external system. The retry rule calls settled? with the envelope's payload and the seqs of the entries it caused on the owner — its kept blockers and every :blocker-answered naming one — and the predicate reads the owner's ledger with those entries left out, so no record the retry rule caused settles its own reaction. Nothing in the retry rule names a source type, a trigger or a skill. Notion bug-report triage is the first consumer: brian's :triage-new declares :retry, and :triage-bug registers settled? as true when, over the ticket's workstream with those entries left out, a standing verdict holds (standing/verdict) or status-of answers :triaged, :dismissed, :planning or :implementing, and false otherwise — no workstream, status-of nil, or :investigating with no verdict — so a failed triage whose unit is still open and idle with no verdict counts as unsettled, whether or not an exhausted reaction's blocker and its answer stand on that workstream. Whether a turn is running or an ask is open is the retry rule's idleness check (failed-reaction-retried), not settled?'s; gate-decision is unchanged and keeps guarding the first fire."
  {:about [boot-intake/boot-intake coordinator-record-tickets/gate-decision] :evidence "round"})

(Claim retry-tested
  "The landed tree carries tests, run by bb nido:test, that fail an opted-in reaction once and observe a second attempt while the queue admitted the event once and answered :duplicate to its re-delivery; that exhaust the cap of a unit reaction and of a run reaction, and observe in each the blocker on its owner placing it at :blocked; that exhaust a :triage-bug reaction's cap, answer its blocker \"Try again\", and observe a further attempt actually run, admitted under an attempt ordinal no earlier attempt of that record used; that close an owner while its reaction is pending and observe the record :settled with no attempt and no blocker; and that dispatch a new identity for the item while a retry is pending and the older reaction's unit is still open and idle, and observe the older record :superseded and the newer identity attempted on that unit."
  {:about [boot-intake/boot-intake coordinator-source-core/source-queue] :evidence "round"})
