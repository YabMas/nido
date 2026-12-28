(ns canvas.claims.push-intake
  "The claims the push-intake design commits nido to — one push-shaped intake for Slack, Notion and
   GitHub, and the retry rule beside it — declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :as boot-intake]
            [canvas.coordinator.control :as coordinator-control]
            [canvas.coordinator.daemon.brakes :as coordinator-daemon-brakes]
            [canvas.tasks.nido-trigger :as tasks-nido-trigger]
            [canvas.ui.surface :as ui-surface]
            [canvas.coordinator.lane.github :as coordinator-lane-github]
            [canvas.coordinator.lane.github-issue-intake :as coordinator-lane-github-issue-intake]
            [canvas.coordinator.lane.notion-sync :as coordinator-lane-notion-sync]
            [canvas.coordinator.record.workstream :as coordinator-record-workstream]
            [canvas.coordinator.record.tickets :as coordinator-record-tickets]
            [canvas.coordinator.source.core :as coordinator-source-core]
            [canvas.coordinator.source.github :as coordinator-source-github]
            [canvas.coordinator.source.notion :as coordinator-source-notion]
            [canvas.coordinator.source.notion-pages :as coordinator-source-notion-pages]
            [canvas.coordinator.source.slack :as coordinator-source-slack]
            [canvas.coordinator.source.slack-events :as coordinator-source-slack-events]
            [canvas.coordinator.work :as coordinator-work]
            [canvas.integration.slack :as integration-slack]
            [canvas.tasks.nido-coordinator :as tasks-nido-coordinator]))

(Claim contract-is-push
  "A source plugin's contract is start!(source-config, deliver!) answering {:stop!}: the intake host only starts and stops an instance and never calls into one to make it observe anything, so when an adapter delivers is the adapter's own decision."
  {:evidence "round" :owner coordinator-source-core/source-registry :reads [coordinator-source-core/source-registry coordinator-source-core/register-source! coordinator-source-core/poller] :kind "guarantee" :source "judged"})

(Claim no-timer-above-source
  "GitHub merges, assigned and unassigned issues, a landing pull request's merge-queue steps, and changes to a linked Notion page's status or ball holder reach the Lane modules only as events the GitHub and Notion adapters deliver, and dispatch! hands each such event of a project to that project's Lane consumers whether or not a trigger also matches it; their outbound calls (a Notion nudge, a page write) remain theirs."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/boot-intake boot-intake/dispatch! boot-intake/apply-once!] :kind "guarantee" :source "judged"})

(Claim github-and-notion-poll
  "GitHub events reach nido only from the poller source-github runs: since GitHub's webhooks cannot reach a daemon with no public URL, it takes no webhook, relay or gh webhook forward."
  {:evidence "round" :owner coordinator-source-github/source-github :reads [coordinator-source-github/source-github coordinator-source-github/pass coordinator-source-github/start-instance!] :kind "guarantee" :source "judged"})

(Claim github-and-notion-poll-notion
  "source-notion-pages learns that a linked Notion page changed only by reading the page itself, on its own poller: since Notion's webhooks cannot reach a daemon with no public URL, it takes no webhook or relay."
  {:evidence "round" :owner coordinator-source-notion-pages/source-notion-pages :reads [coordinator-source-notion-pages/source-notion-pages coordinator-source-notion-pages/pass coordinator-source-notion-pages/start-instance!] :kind "guarantee" :source "judged"})

(Claim one-event-shape
  "Every event deliver! admits is {:type :source-config :event-id :payload} whatever produced it, its :payload one the schema its :type's plugin registered accepts — the whole union written out as the Event kind. An event's id is a function of the external change it reports, not of how the change was observed, so within one source type the same change observed by a socket, a catch-up or a poll has one identity. A moved main is the exception: its remote gives a move no identity of its own, and main can return to a commit it held before, so its id adds the time of the pass that read it, and the adapter's cursor is what keeps one move from being delivered twice. Content the adapter reads when it looks — a thread's replies, a message's text, a page's properties, a title — is what that look saw, and a later look at the same change may see it edited; the queue admits the identity once, so what nido acts on is the first copy admitted. No payload of a Slack, Notion or GitHub event carries nido's own state, such as a workstream id: a consumer resolves that from the external item's identity. A source whose item is a nido record — a session failure, a drain — identifies it by that record."
  {:evidence "round" :owner coordinator-source-core/source-registry :reads [coordinator-source-core/source-registry coordinator-source-core/register-source! coordinator-source-core/emit-broadcast!] :kind "guarantee" :source "judged"})

(Claim one-event-shape-routing
  "route reads nothing of an event that says how it arrived."
  {:evidence "round" :owner coordinator-source-core/source-events :reads [coordinator-source-core/source-events coordinator-source-core/route] :kind "guarantee" :source "judged"})

(Claim deliver-parses-and-answers
  "deliver! (emit-broadcast!) is where an event an adapter turned from its platform's wire becomes trusted: it admits only an event with a registered :type, a :source-config map, a non-blank string :event-id and a :payload that the :events schema registered by that type's plugin accepts. It answers, without throwing, one of :delivered (written durably), :duplicate (its identity already taken), :rejected (malformed, and written durably to the queue's quarantine for a person to read) or :failed (nothing durable was written)."
  {:evidence "round" :owner coordinator-source-core/source-registry :reads [coordinator-source-core/source-registry coordinator-source-core/emit-broadcast! coordinator-source-core/register-source!] :kind "guarantee" :source "judged"})

(Claim event-parsed-once
  "An event is checked against the event schema once, in deliver! (emit-broadcast!): nothing after it — routing, trigger filters and payload templates, the Lane consumers, the retry rule and its settled? predicates — checks an admitted event against a schema again or refuses one as malformed. A time its consumers order or settle by is admitted only as an instant: text that reads as one, or a whole number of epoch milliseconds, which orders as it stands. A direct-target envelope (enqueue-keyed!, enqueue!) is not an event: it does not pass through deliver! and nothing parses it as one."
  {:evidence "round" :owner coordinator-source-core/source-registry :reads [coordinator-source-core/source-registry coordinator-source-core/emit-broadcast!] :kind "guarantee" :source "judged"})

(Claim event-parsed-once-drain
  "drain! reads back what admission wrote without parsing it as an event again, and quarantines only a file that does not read."
  {:evidence "round" :owner coordinator-source-core/source-queue :reads [coordinator-source-core/source-queue coordinator-source-core/drain! coordinator-source-core/quarantine!] :kind "guarantee" :source "judged"})

(Claim delivery-is-durable-before-ack
  "A poller's persisted cursor advances past a change only after deliver! answered :delivered, :duplicate or :rejected for it — each of which leaves the event durable in nido; on :failed it does not advance, so the poller's next pass observes the change again."
  {:evidence "round" :owner coordinator-source-core/source-registry :reads [coordinator-source-core/source-registry coordinator-source-core/deliver-advancing! coordinator-source-core/poll-pass!] :kind "guarantee" :source "judged"})

(Claim delivery-is-durable-before-ack-socket
  "The Socket Mode connection acknowledges a platform delivery only after deliver! answered :delivered, :duplicate or :rejected for every event taken from it — each of which leaves the event durable in nido; on :failed it does not acknowledge, so the platform delivers it again."
  {:evidence "round" :owner integration-slack/slack-socket :reads [integration-slack/slack-socket integration-slack/connect!] :kind "guarantee" :source "judged"})

(Claim event-id-taken-once
  "The queue admits each (source-config, event id) once: a second admission of an identity that is queued, claimed or retired is answered :duplicate and writes nothing, and a retired identity stays taken after its envelope's body is discarded. Instances of different source-configs observing one change each take their own identity, so each config's envelope reaches its own triggers whatever order they arrive in. This is the one dedup every adapter's events pass through; an adapter's own memory is a cursor for what to observe next, never the guard against a repeat."
  {:evidence "round" :owner coordinator-source-core/source-queue :reads [coordinator-source-core/source-queue coordinator-source-core/admit! coordinator-source-core/retire!] :kind "guarantee" :source "judged"})

(Claim dispatch-at-least-once
  "The intake host retires an envelope only once its dispatch returned. Each dispatch pass that no halt cuts short dispatches, whole, every envelope claimed and not retired — those it claims in that pass and those claimed earlier, by this host or one before it — so one whose dispatch threw is dispatched again on the next such pass, and one that a pass a halt cut short did not reach, or stopped part-way, stays claimed and is dispatched by the first such pass after resume [a-halt-stops-the-dispatch-under-way], and one envelope's thrown dispatch does not stop a pass dispatching the others. No order of dispatch is promised. This is promised of dispatches that return or throw; a dispatch that never returns is outside it."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/boot-intake boot-intake/dispatch-claims!] :kind "guarantee" :source "judged"})

(Claim fire-key-from-event
  "Every outcome a trigger-routed dispatch produces is keyed by its target and the envelope's identity, and repeats as a no-op: a unit opened by open-fire! and a run started by start-run! are admitted under a core command key of the trigger and the identity (fire-key), extended for a retry attempt by its record's attempt ordinal and how often the core refused that attempt, which only the retry rule issues (failed-reaction-retried); a pen made by enqueue-inbox! is found by the identity before one is made. No outcome's admission key is a ref, a payload id or a fresh random value; the guards that decide by ref or payload id whether a first fire produces anything — open-fire!'s :settled and :running answers, enqueue-inbox!'s one workstream per ref, and the triage gate on a payload's id — stay beside that key. A drain source's envelope goes to drain-fire! instead, which does not start again a plan it already started and keys its core commands by the drain, slice or fire they act on."
  {:evidence "round" :owner coordinator-work/coordinator-work :reads [coordinator-work/coordinator-work coordinator-work/fire-key coordinator-work/open-fire! coordinator-work/start-run! coordinator-work/enqueue-inbox! coordinator-work/drain-fire!] :kind "guarantee" :source "judged"})

(Claim fire-key-from-event-dispatch
  "dispatch! hands every outcome of a trigger-routed envelope that envelope's identity — a broadcast's event id, a direct-target envelope's enqueue key, else the id the queue gave it — and tells a first fire from a replay and from a newer identity's reaction before any first-fire guard runs, as real-change-supersedes states, an attempt being admitted by the retry rule's own check instead (failed-reaction-retried); a dispatch interrupted part-way is completed by dispatching the whole envelope again."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/boot-intake boot-intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim catch-up-or-say-so
  "An adapter whose platform allows catching up delivers after a restart what changed in the items it watches while the intake host was down, however long that was: it compares what its platform shows now with the state it persisted as last delivered from — never a fixed-size latest listing, and never re-seeding once it holds such a state. Which items an adapter watches is its own. What it catches up on is the current state, not the changes in between, so a change made and undone between two looks is not delivered; a pass that could not read or deliver an item does not advance its persisted state past it, so a later pass delivers it. An adapter that cannot catch up states in its source health that it is push-only and since when it last held its connection."
  {:evidence "round" :owner coordinator-source-core/source-registry :reads [coordinator-source-core/poller coordinator-source-core/source-registry] :kind "guarantee" :source "judged"})

(Claim catch-up-or-say-so-github
  "Holding a cursor, the GitHub poller delivers every PR merged since it, however many there were: it splits an interval whose listing comes back full and lists each half, and where it cannot list an interval whole it ends the pass in an error with the cursor kept, so no merge is passed over unsaid; with no cursor it starts at the present. It delivers each issue whose assignment differs between a listing of the open issues assigned — read page by page to its end, however many there are — and the last such listing it delivered from, each change versioned by the issue's update time as GitHub reports it — for an issue GitHub no longer shows, the update time that last listing reported for it; an assignment made and removed between two looks is not delivered."
  {:evidence "round" :owner coordinator-source-github/pass :reads [coordinator-source-github/pass] :kind "guarantee" :source "judged"})

(Claim catch-up-or-say-so-notion
  "Once it holds a listing of its view, the Notion view poller delivers each page newly in the view; its first listing is only recorded, unless its config asks to reconcile, which delivers every page in it. Beside that it delivers each page linked to a workstream, as the linked-pages reading it is handed names them, whose status or ball holder differs from what it last delivered from; other pages' statuses are not reported. A page that entered the view and left it, or a status changed and changed back, between two looks is not delivered."
  {:evidence "round" :owner coordinator-source-notion/poll-once! :reads [coordinator-source-notion/poll-once!] :kind "guarantee" :source "judged"})

(Claim catch-up-or-say-so-slack-push-only
  "The Slack owl-reaction adapter cannot catch up, and states in its source health that it is push-only and since when it last held its connection."
  {:evidence "round" :owner coordinator-source-slack-events/source-slack-events :reads [coordinator-source-slack-events/source-slack-events] :kind "guarantee" :source "judged"})

(Claim push-and-poll-may-share-a-source
  "Producers delivering under one source-config — an adapter's push channel and its poller, or an old and a new producer run side by side during a migration — may deliver the same event at once, with no coordination between them beyond event-id-taken-once; the queue admits it once and tells nothing else in the system which one delivered first."
  {:evidence "round" :owner coordinator-source-core/source-queue :reads [coordinator-source-core/source-queue coordinator-source-core/admit!] :kind "guarantee" :source "judged"})

(Claim socket-is-one-adapter
  "The Slack Socket Mode adapter delivers each owled thread from the socket's callback thread through deliver!, holding no in-memory inbox between arrival and delivery; a thread that cannot be read yet is retried by the adapter, and the envelope it came in is acked only once the thread is delivered."
  {:evidence "round" :owner coordinator-source-slack-events/source-slack-events :reads [coordinator-source-slack-events/source-slack-events] :kind "guarantee" :source "judged"})

(Claim one-socket-fans-out
  "The daemon holds one Socket Mode connection while any :slack-events or :slack-channel instance runs, whichever started first, and no instance owns it to another's exclusion: every reaction_added and message event it carries is handed to every running Slack instance, and each delivers under its own source-config what that config admits. An envelope is acked only once deliver! has answered :delivered, :duplicate or :rejected for every event an instance took from it."
  {:evidence "round" :owner integration-slack/slack-socket :reads [integration-slack/slack-socket integration-slack/connect! integration-slack/normalise-envelope] :kind "guarantee" :source "judged"})

(Claim slack-channel-over-socket
  "The :slack-channel adapter receives its channel's messages as message events of the daemon's one Socket Mode connection ([one-socket-fans-out]) and delivers each top-level message posted in its configured channel whose subtype is not in :subtypes-skip (by default the channel join, leave, topic, purpose, name and archive subtypes), identified by channel and ts; an event that reports no posted message — an edit, a deletion, a reply's echo on its root — is never delivered. It reads channel history only to catch up: after a restart or a reconnect, from its persisted ts cursor to the present, delivering what it missed as the same events; with no cursor it starts at the present. Live message events reach the connection only when the Slack app subscribes its bot to message.channels and message.groups, as nido's documented app setup does beside reaction_added; an instance whose catch-up delivers a message posted while its connection was open, and at least a minute before the present or that connection's close, says in its source health that live message events are not reaching it."
  {:evidence "round" :owner coordinator-source-slack/source-slack :reads [coordinator-source-slack/source-slack coordinator-source-slack/on-message! coordinator-source-slack/catch-up!] :kind "guarantee" :source "judged"})

(Claim retry-beside-intake
  "A retry re-attempts the reaction to an envelope the queue already admitted; it never calls deliver!, writes an envelope or asks an adapter for anything, and no source adapter or source-config holds retry state or re-delivers in order to cause one."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/boot-intake boot-intake/retry-pass!] :kind "guarantee" :source "judged"})

(Claim retry-beside-intake-admission
  "Admission stays once per (source-config, event id) whether or not a retry of that event is pending."
  {:evidence "round" :owner coordinator-source-core/source-queue :reads [coordinator-source-core/source-queue coordinator-source-core/admit!] :kind "guarantee" :source "judged"})

(Claim retry-beside-intake-reconcile
  "Reconcile mode re-delivers nothing as a retry: with :reconcile? true a :notion-view instance's first listing delivers every member already in the view, and after that it delivers what any view delivers."
  {:evidence "round" :owner coordinator-source-notion/source-notion :reads [coordinator-source-notion/source-notion coordinator-source-notion/poll-once!] :kind "guarantee" :source "judged"})

(Claim failed-reaction-retried
  "A reaction is the unit the work plane's open-fire! opens or the run its start-run! starts for a trigger-routed envelope, or the reaction real-change-supersedes arms for a newer identity. A failed turn leaves its unit open, so the intake host reads failure from idleness, not from a close: for a trigger that declares :retry, a reaction has failed when it is idle — no turn running on it, no ask awaiting the person — or closed, and its consumer's settled? answers false for the envelope's payload; where the trigger's skill registers no settled?, when its latest turn ended :failed or :aborted. A failed reaction is attempted again after a delay of :backoff doubled per attempt of its current budget and capped at :ceiling, at most :attempts times per budget (defaults 5m, 2h, 5); a budget is the attempts admitted since its record was armed or a \"Try again\" last renewed it (exhausted-is-asked), and the first attempt of a reaction real-change-supersedes arms, like the first after a \"Try again\", is due at once. Each attempt takes the next ordinal of its record — a count of every attempt the record ever admitted, kept across restarts and never reset — and is admitted in the core under the key of its target, the envelope's identity and that ordinal, extended by how often the core refused that attempt, so no two attempts of one record share a key and a refused attempt is decided afresh rather than answered by the refusal the core recorded. An attempt is a new turn of the trigger's skill on the reaction's unit while it is open, else a new unit on the item's workstream, or for a run reaction a new run. The halt and the trigger's breaker hold an attempt back as they hold a first fire back, but an attempt held back is never stored as a held fire (breaker-holds-first-fire): it waits in its own record; open-fire!'s :settled and :running answers and the triage gate, which guard a first fire and read a failed reaction's still-open unit as underway, are not applied to it — an attempt is admitted instead only while its reaction is idle and settled? answers false, asked again just before it is dispatched. A due attempt the halt or the breaker holds back, or that finds a turn running or an ask open on its unit, waits and is not counted; a reaction settled meanwhile, by a person or the conductor, is not attempted."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/boot-intake boot-intake/retry-pass!] :kind "guarantee" :source "judged"})

(Claim retry-state-durable
  "Retry state is kept under nido's home, apart from the source queue and every adapter's state, one record per reaction keyed by (project, trigger, envelope identity) — never by ref — holding the attempts made, when the next is due, the item's ref, its owner workstream once it has one ([exhausted-is-asked]), and one state of :pending, :settled, :exhausted, :superseded or :dropped. A restart of the intake host resumes every :pending record at its due time, and an attempt interrupted part-way is completed under its own key rather than counted twice."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim exhausted-is-asked
  "A reaction's retry record holds its owner workstream once it has one. A unit reaction's owner is the workstream its unit opened on, held from arming. A run reaction's owner is held from arming only where its payload's ref already names a workstream; otherwise it has none until its attempts reach the cap, when the intake host takes as owner the workstream the work plane's ensure-workstream! answers for the payload — the one its ref names, else a new one born activated — so no workstream is made for a run reaction that settles before its cap. An owner whose workstream is closed, or that a person deactivated, settles the reaction: its record becomes :settled and it is neither attempted nor asked, because a close or a deactivation is the person's (or a landing's) word that nothing more is owed there, and nido never reopens or reactivates one to retry. An owner that was never activated (a workstream reused from before activation existed) has :activated :by :nido appended before its blocker is written, since no person declined the recipe on it. When a reaction's attempts reach the cap and it is still unsettled, its record becomes :exhausted and the intake host appends a :blocker work record (report/Blocker, :format :blocker) on its owner and keeps that blocker's seq on the retry record. Its :summary names the trigger, the item's ref, the attempts made and how the last one ended, and its :needs asks whether nido should try reacting to the item again; its :options are two, A \"Try again\" and B \"Let it be\". An unanswered blocker places the open, activated owner at :blocked, owed by the person (pipeline/owed-blocker), which is how it reaches Needs you and the gate; a pause the person put on the owner holds it there until they resume, and the blocker still stands. The intake host raises no core ask for it: the core's operator ask binds an asked turn's call, and an exhausted reaction has no asked turn. Each retry pass that no halt cuts short reads the :blocker-answered naming the kept seq: the \"Try again\" label makes the record :pending with its budget renewed and its attempt ordinal kept, and its attempts are then admitted as [failed-reaction-retried] states — the blocker and its answer, being the retry rule's own entries, settle nothing ([consumer-opts-in]); \"Let it be\" makes it :dropped, and any other answer leaves it :exhausted and has the intake host append a fresh blocker restating the two options under a new kept seq. Nothing is retried while a kept blocker stands unanswered, and a record becomes :dropped only on the person's \"Let it be\"."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/boot-intake boot-intake/retry-pass!] :kind "guarantee" :source "judged"})

(Claim real-change-supersedes
  "A real change to an item is a new event identity (one-event-shape). Dispatch tells its arrival apart before any first-fire guard runs. A replay — an identity already holding a retry record — arms nothing. A newer identity — one whose item ref holds an older :pending or :exhausted record under the same project and trigger — has those older records made :superseded and its own record armed in one write, taking over the older reaction's unit and owner, and is attempted once that unit is idle and settled? answers false; open-fire!'s :running answer and the triage gate are not applied to it. Any other identity is dispatched as a first fire. Each retry pass that no halt cuts short answers a :superseded record's unanswered kept blocker with a :blocker-answered marked :by :nido, carrying no grants, whose words name the newer identity — so one trigger never has two reactions to one item pending at once and no stale ask stays on Needs you. An item with no ref is superseded by nothing."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/boot-intake boot-intake/dispatch! boot-intake/retry-pass!] :kind "guarantee" :source "judged"})

(Claim consumer-opts-in
  "A trigger opts its reactions in to the retry rule by data alone — :retry true, or a map of :attempts, :backoff and :ceiling — whatever its source; a skill may register one settled? predicate with the retry rule that reads only nido's own records and calls no external system. The retry rule calls settled? with the envelope's payload and the seqs of the entries it caused on the owner — every blocker it appended for the record or for a reaction the record took over, kept or since replaced by a fresh one, and every :blocker-answered naming one, nido's own answers to a superseded record's blocker included — and the predicate reads the owner's ledger with those entries left out, so no record the retry rule caused settles its own reaction. Nothing in the retry rule names a source type, a trigger or a skill. The skill :triage-bug registers settled? as true when, over the ticket's workstream with those entries left out, a standing verdict holds (standing/verdict) or status-of answers :triaged, :dismissed, :planning or :implementing, and false otherwise — no workstream, status-of nil, or :investigating with no verdict — so a failed triage whose unit is still open and idle with no verdict counts as unsettled, whether or not an exhausted reaction's blocker and its answer stand on that workstream. Whether a turn is running or an ask is open is the retry rule's idleness check (failed-reaction-retried), not settled?'s."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/retry-pass! boot-intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim consumer-opts-in-first-fire-guard
  "gate-decision, and the tickets view, read status-of over the whole ledger, the retry rule's entries included, and gate-decision keeps guarding the first fire."
  {:evidence "round" :owner coordinator-record-tickets/record-tickets :reads [coordinator-record-tickets/gate-decision coordinator-record-tickets/record-tickets] :kind "guarantee" :source "judged"})

(Claim applied-once-per-identity
  "No consumer applies one event twice, whatever its kind, and a dispatch of an envelope again completes what an interrupted one left undone. A trigger-routed outcome is keyed as fire-key-from-event states. A Lane consumer — the merge close with its Notion nudge, issue intake, Notion status and page sync — is handed each event id, taken without its source-config (one-event-shape), through apply-once!, one guard in dispatch!, which keeps an applied store under nido's home, apart from the core, the source queue and every adapter's state: an applied mark per project's consumer and event id is committed there once the consumer returns, a consumer holding one is not run, and one whose dispatch threw or was cut off is run again whole, under a write key of the project, the consumer and the event id that dispatch! binds while it runs. No consumer keeps a rule of its own against a repeat, save lane-github-merge's on-queue-step! [landing-steps-observed] and lane-notion-sync's record-status!, which appends no :notion-status its workstream already records under the event's id, so a consumer run again whole after an interrupted dispatch records a status once."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/dispatch! boot-intake/apply-once!] :kind "guarantee" :source "judged"})

(Claim applied-once-per-identity-keyed-writes
  "Under a bound write key, every core command a workstream write causes (an append, a create, a stage set, a send-back, a close, a delete; not a person's dismissal or its undoing, which the core is sent under a key of its own each time, since a person's press is no replay) is issued to the core under a key of that write key, the workstream and the write — its entry or command kind and what it acts on (the unit or ask, for a command on one, else the workstream), counted in order only among writes of that kind to that one target — and a create mints its id from it, so the core answers a repeated key with the outcome it recorded and a write committed once is not committed again; where a replay's consumer decides, from state changed since, on more writes of one kind to one target than the interrupted dispatch issued, those past its count are new and commit, an accepted limit of this design. A refusal a dispatch threw is not kept as a later one's answer: the store counts the thrown refusals of each refused core command key, and only that command is issued next under its key extended by its count, so every write that committed before it is issued again under the key it committed under and is answered by its recorded outcome. An outbound write (a Notion nudge or page write), and a write its consumer attempts once and best-effort (a landing's :merged, as landing-closes-by-plan states), is marked in the store under the write key before it is made and not made once marked, so a crash between the two loses that best-effort write."
  {:evidence "round" :owner coordinator-record-workstream/record-workstream :reads [coordinator-record-workstream/with-write-key coordinator-record-workstream/command-key coordinator-record-workstream/mint-id coordinator-record-workstream/refused! coordinator-record-workstream/outbound-once!] :kind "guarantee" :source "judged"})

(Claim applied-once-per-identity-keyed-writes-send-back
  "append-sent-back! issues its one core command, the :send-back, under the key command-key gives the workstream's :sent-back entry, so a dispatch made again under a bound write key never sends the workstream back twice: once the entry stands the ledger has moved and the write is refused before any command, and a command issued again repeats the key the core has answered."
  {:evidence "test" :owner coordinator-record-workstream/record-workstream :reads [coordinator-record-workstream/append-sent-back! coordinator-record-workstream/command-key] :kind "guarantee" :source "judged"})

(Claim applied-once-per-identity-settlement-choice
  "core-merged! and core-resolve! choose, from the core's state, which units or asks of a workstream they act on; under a bound write key they record that choice in the applied store before they issue any command of it, and a dispatch made again under that key acts on exactly the recorded choice, each unit or ask under its own key, whatever is open now — so a unit or ask that came into being since, such as a next phase's unit, is not acted on, and one chosen and never issued is. An ask the caller names is the caller's choice, not theirs, and is recorded nowhere."
  {:evidence "round" :owner coordinator-work/coordinator-work :reads [coordinator-work/core-merged! coordinator-work/core-resolve!] :kind "guarantee" :source "judged"})

(Claim applied-once-per-identity-queue-step
  "on-queue-step! matches a merge-queue step by GitHub's id for it against the ledger, because the steps main's merge poller recorded before this change were admitted under no envelope, as landing-steps-observed states."
  {:evidence "round" :owner coordinator-lane-github/on-queue-step! :reads [coordinator-lane-github/on-queue-step!] :kind "guarantee" :source "judged"})

(Claim lane-settles-by-version
  "notion-sync applies a report of a ticket's status only when it is newer than the newest it applied to that page from another event, so a late or interleaved report of an older change — from another watcher or source-config, under another event id — changes nothing, and a replay of the same event id finds its own earlier write as its own. It records a ticket's status as a :notion-status carrying the event id and the page's edit time; it ignores a report whose edit time is not later than the newest recorded by another event (one recorded with no edit time is older than any report), and applies a linked page's sync action for every report it admits, its own earlier one included while no newer report from another event has been recorded, so a dispatch cut off between the two completes the action."
  {:evidence "round" :owner coordinator-lane-notion-sync/lane-notion-sync :reads [coordinator-lane-notion-sync/lane-notion-sync coordinator-lane-notion-sync/newer-report? coordinator-lane-notion-sync/record-status! coordinator-lane-notion-sync/on-page-status! coordinator-lane-notion-sync/on-page-changed!] :kind "guarantee" :source "judged"})

(Claim lane-settles-by-version-issue-intake
  "Issue intake applies an assigned or unassigned event only when its version — as catch-up-or-say-so says its adapter stamps it — is later than the newest it applied to that issue from another event, an unassignment being the later at an equal version, so a late or interleaved report of an older change under another event id changes nothing and a replay of the same event id finds its own earlier write as its own; that newest version is held in a record of its own that outlives the workstream an unassignment deletes and is written after the event's workstream writes, so a dispatch cut off before it repeats those keyed writes and then records it."
  {:evidence "round" :owner coordinator-lane-github-issue-intake/lane-github-issue-intake :reads [coordinator-lane-github-issue-intake/lane-github-issue-intake coordinator-lane-github-issue-intake/on-assignment!] :kind "guarantee" :source "judged"})

(Claim refused-dispatch-shown
  "An envelope whose dispatch threw — the core refusing a command it causes, such as a close of a unit already retracted, among the causes — is logged and put to no person: the intake host logs each thrown dispatch with the envelope's identity and the refusal, records it with the claim in the source queue, and goes on as [dispatch-at-least-once] states, raising no blocker, ask, needs-you entry or notification for it. A reaction that failed after its dispatch returned is the retry rule's ([exhausted-is-asked]), not this."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/boot-intake boot-intake/dispatch-claims!] :kind "guarantee" :source "judged"})

(Claim refused-dispatch-shown-kept
  "The source queue keeps with a claim, durably, how often its dispatch threw, the last refusal and when the last attempt was, answers them for every claimed envelope whose dispatch has thrown whether or not the intake host is running, and drops them when the envelope retires."
  {:evidence "round" :owner coordinator-source-core/source-queue :reads [coordinator-source-core/source-queue coordinator-source-core/dispatch-threw! coordinator-source-core/refused coordinator-source-core/retire!] :kind "guarantee" :source "judged"})

(Claim refused-dispatch-shown-in-status
  "bb nido:coordinator:status lists every claimed envelope whose dispatch has thrown, whether or not the intake host is running: its source type and source-config — or, for a direct-target envelope, which no source delivered, the project and trigger it is aimed at — its identity, the last refusal, how often its dispatch threw and when it last did."
  {:evidence "round" :owner tasks-nido-coordinator/nido-coordinator :reads [tasks-nido-coordinator/nido-coordinator tasks-nido-coordinator/status] :kind "guarantee" :source "judged"})

(Claim breaker-holds-first-fire
  "dispatch! writes a first fire that its trigger's open breaker holds back, unless the trigger is a dry run, to the held-fires store before it returns."
  {:evidence "round" :owner boot-intake/dispatch! :reads [boot-intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim breaker-holds-first-fire-once
  "dispatch! neither starts nor stores anything for a fire whose identity already holds a held-fire record under its trigger, whatever that record's state and the breaker's."
  {:evidence "round" :owner boot-intake/dispatch! :reads [boot-intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim breaker-holds-first-fire-never-requeued
  "The intake host enqueues nothing to the source queue to hold a first fire or to release one."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/dispatch! boot-intake/held-pass!] :kind "guarantee" :source "judged"})

(Claim breaker-holds-first-fire-arms-no-retry
  "A first fire dispatch! holds back for an open breaker arms no retry record."
  {:evidence "round" :owner boot-intake/dispatch! :reads [boot-intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim breaker-holds-first-fire-not-a-retry
  "The intake host stores no retry attempt as a held fire."
  {:evidence "round" :owner boot-intake/retry-pass! :reads [boot-intake/retry-pass!] :kind "guarantee" :source "judged"})

(Claim breaker-holds-first-fire-held-record
  "The held-fires store keeps one HeldFire per (project, trigger, envelope identity) — the identity fire-key-from-event keys the fire by — under nido's home at coordinator/held/, apart from the source queue, the retry store and every adapter's state, holding the trigger, the identity, the item's ref, the payload, when it was held, and one state of :held, :firing, :fired, :discarded or :superseded."
  {:evidence "round" :owner coordinator-daemon-brakes/daemon-held-fires :reads [coordinator-daemon-brakes/hold! coordinator-daemon-brakes/HeldFire] :kind "guarantee" :source "judged"})

(Claim held-fire-decided
  "Nothing a breaker held fires on its own. A held record leaves :held only by a person's decision, Fire or Discard, or by a newer fire of the same item superseding it ([held-fire-superseded]). Fire makes a :held record :firing; Discard makes it :discarded, and nothing is ever dispatched for it; either is refused, writing nothing, on a record that is not :held. A :firing record becomes :fired once the intake host's dispatch of it returned without the breaker holding it again, and stays :firing until then unless superseded. The records awaiting a decision are every :held record and every :firing one. No blocker, ask, needs-you entry or notification is raised for a held fire: it is the trigger's, and may name an item no workstream holds yet."
  {:evidence "round" :owner coordinator-daemon-brakes/daemon-held-fires :reads [coordinator-daemon-brakes/daemon-held-fires coordinator-daemon-brakes/decide! coordinator-daemon-brakes/fired! coordinator-daemon-brakes/awaiting coordinator-daemon-brakes/HeldFire] :kind "guarantee" :source "judged"})

(Claim held-fire-decided-at-control
  "Held fires are decided where breakers are cleared and resumed: clear-breaker! and resume-trigger! change no held record; held-fires lists every record awaiting a decision with whether its trigger's breaker is open now; fire-held! is refused, writing nothing and saying why, on a record that is not :held, while the trigger's breaker is open, or when the trigger is no longer configured for its project; discard-held! is refused only on a record that is not :held."
  {:evidence "round" :owner coordinator-control/coordinator-control :reads [coordinator-control/coordinator-control coordinator-control/held-fires coordinator-control/fire-held! coordinator-control/discard-held! coordinator-control/clear-breaker! coordinator-control/resume-trigger!] :kind "guarantee" :source "judged"})

(Claim held-fire-decided-release
  "The intake host's held pass, up to the moment a halt is recorded and while the trigger's breaker is closed, dispatches each :firing record as a first fire of its trigger under its original identity and payload — the route-fire! every fire takes, its first-fire guards, queue mode and the retry rule's arrival check included — so the core admits its outcome under the key fire-key-from-event names and a release cut off part-way is completed by dispatching it again rather than starting a second reaction; a breaker that opened again in between leaves the record :firing until it closes, and a halt leaves each record not yet released :firing for the first pass after resume [a-halt-stops-the-releases-under-way]."
  {:evidence "round" :owner boot-intake/boot-intake :reads [boot-intake/boot-intake boot-intake/held-pass!] :kind "guarantee" :source "judged"})

(Claim held-fire-decided-on-dashboard
  "The ops panel shows a Held fires card listing every held record awaiting a decision with its project and trigger, the item's ref, its identity, when it was held and whether its trigger's breaker is still open, a Fire lever while that breaker is closed and a Discard lever on every :held record; each open breaker's row says how many fires it holds."
  {:evidence "round" :owner ui-surface/ui-views :reads [ui-surface/ui-views ui-surface/ops-panel-fragment] :kind "guarantee" :source "judged"})

(Claim held-fire-decided-in-terminal
  "bb nido:trigger:held lists every held record awaiting a decision, and bb nido:trigger:held:fire and bb nido:trigger:held:discard take the Fire and Discard decisions from a terminal."
  {:evidence "round" :owner tasks-nido-trigger/nido-trigger :reads [tasks-nido-trigger/nido-trigger tasks-nido-trigger/held tasks-nido-trigger/held-fire tasks-nido-trigger/held-discard] :kind "guarantee" :source "judged"})

(Claim held-fire-decided-in-status
  "bb nido:coordinator:status lists every held record awaiting a decision."
  {:evidence "round" :owner tasks-nido-coordinator/nido-coordinator :reads [tasks-nido-coordinator/nido-coordinator tasks-nido-coordinator/status] :kind "guarantee" :source "judged"})

(Claim held-fire-superseded
  "A later real change to the same item — another identity for the same project, trigger and item ref (one-event-shape) — dispatched while an earlier fire of that item is :held or :firing supersedes it: supersede!, run before the breaker is read, makes each such record :superseded, naming the newer identity, and the newer fire then goes on as any fire does — held while the breaker is open, dispatched as a first fire while it is closed. So the operator is offered at most one fire per item and trigger, the newest dispatched, and a fire of an item's older state is never released after a reaction to a newer one. A :superseded record is never dispatched and is no longer listed as awaiting a decision. A fire whose payload names no item ref supersedes nothing and is superseded by nothing. This is the held-fires store's own rule; the retry rule's real-change-supersedes acts on retry records only, and neither reads the other's records."
  {:evidence "round" :owner coordinator-daemon-brakes/daemon-held-fires :reads [coordinator-daemon-brakes/daemon-held-fires coordinator-daemon-brakes/supersede! coordinator-daemon-brakes/awaiting] :kind "guarantee" :source "judged"})

