(ns canvas.boot.intake
  "Self-spec: `nido.boot.intake`, part of the core cut-over design (workstream ws-20261122-3274ad). Its
   claims are in canvas.claims.core-cutover, but for those written inside the element they are on."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.source.core :as queue]
            [canvas.coordinator.daemon.brakes :as brakes]
            [canvas.coordinator.lane.restore :as restore]
            [canvas.platform.clutch :as clutch]))

(Module boot-intake
  "The intake host: the supervised bb process that runs the sources and triggers and turns each
   arrival into core commands.

   It reads no external system on a timer: every source is started on deliver! and stopped,
   and polls, where it must, inside its own adapter.

   HIDES which source instances run — for the enabled triggers and each project
   whose GitHub or notion-sync config is on — and how a routed envelope becomes core commands and
   Lane consumer calls, how a due retry attempt is dispatched, how a fire its trigger's breaker
   holds back is stored and a person's Fire of one released, and its applied store: the applied
   mark for each Lane consumer and event id, how often a dispatch threw the refusal of each refused
   core command key, the units or asks a core-settlement function chose under a write key, and
   each outbound write marked under a write key; and the work every clutch runs whatever its
   projects declare.

   The triggers it matches are every registered project's declared triggers merged with the
   built-in ones nido's code declares for the current clutch, a built-in taking the place of a
   declared trigger of its name. Two sources are reserved to the built-ins — :session-failure
   and :phonehome — and the merge drops every declared trigger on a reserved source in every
   home, so only the built-in triggers below hold them, and each reserved source is started at
   most once in a home. In every clutch: the :session-recovery trigger, on the :session-failure
   source, with today's skill, profile, session-name prefix, payload and limits, filed under every
   registered project; the :session-failure source is started once for the clutch, and each of its
   events is routed to the project its payload names. In a home whose registry holds the nido
   project: one trigger of the nido project on the :phonehome source for each kind phonehome
   carries, sharing the one :phonehome source started for the nido project, filtered by the
   message's :kind — a :defect opening a nido workstream whose first turn is the fix-nido-defect
   skill, with the :full profile. A declared trigger on a source no plugin is registered for — the
   retired :improvement-sweep, say — is kept as declared and starts nothing."
  (Operation dispatch!
    "Route one drained envelope: a drain fire to lane-drain, an envelope of the retired run
     machinery dropped with a word, anything else a source event for trigger matching over the
     declared and built-in triggers — and a GitHub or Notion page event, whether or not a trigger
     matches it, for its project's Lane consumers. An event whose payload is marked :lane-only?
     (the :notion-view source's page-status) goes to its project's Lane consumers alone, never to
     trigger matching. A fire whose identity already holds a held record starts nothing and
     stores nothing; only held-pass! releases one."
    {:signature [:=> [:catn [:envelope :map] [:triggers-by-project :map]] :any]})
  (Operation dispatch-claims!
    "One dispatch pass: claim what the queue holds and dispatch, whole and independently, every
     envelope claimed and not retired — those claimed in this pass and earlier — retiring each
     only once its dispatch returned; one that throws stays claimed and stops no other. No order
     is promised. A Lane consumer is run through the applied store's
     guard."
    {:signature [:=> [:catn [:triggers-by-project :map]] :any] :delegates [dispatch! apply-once! queue/drain! queue/claimed queue/retire! queue/dispatch-threw!]}
    (Claim a-halt-stops-the-dispatch-under-way
      "A dispatch pass reads the halt before each envelope and, within one, right before each thing it starts, and once it reads one recorded it starts nothing further. What it starts is the firing of one open watch, the hand-over of the event to its project's Lane consumers, a drain fire's slice, and the unit or run of one trigger the event matches. What it started before stays. An envelope it did not reach, or stopped part-way, stays claimed, is not counted as a dispatch that threw, and is dispatched whole by the first pass after the halt is lifted, under the same identity, so what it had already started is answered rather than started again."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation apply-once!
    "Run one project's Lane consumer on one event once: not at all when the applied store holds
     its mark; else under its write key (record-workstream's with-write-key) — the project, the
     consumer and the event id without its source-config — the mark committed once it returns. One that throws, or is cut
     off, is run again whole by the next dispatch, its committed writes answered by the core with
     what they recorded."
    {:signature [:=> [:catn [:project :project/id] [:consumer :keyword] [:event-id :string] [:f fn?]] :any]})
  (Operation retry-pass!
    "One pass of the retry rule beside dispatch: count each attempt a stop cut off after its
     admission, hear how each awaited reaction ended, put each
     exhausted one to the person on its owner, read the answers to the blockers it kept, and
     dispatch each attempt due — through the trigger's breaker, not the triage gate, only while
     its reaction is idle and unsettled. A closed or deactivated owner settles its reaction."
    {:signature [:=> [:catn [:triggers-by-project :map]] :any]}
    (Claim a-halt-stops-the-retries-under-way
      "A retry pass reads the halt before each retry record and right before each attempt, and once it reads one recorded it makes no further attempt and puts no further exhausted reaction to the person. An attempt it did not reach stays due and is counted neither as made nor as refused, so the first pass after the halt is lifted makes it."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation held-pass!
    "One pass releasing what a person chose to fire: each :firing held record whose trigger's
     breaker is closed is dispatched as a first fire under its original identity, past the
     held-record check that answers a re-dispatched envelope — the one fire that passes it — and made :fired
     once that dispatch returned without the breaker holding it again.
     Nothing :held is dispatched."
    {:signature [:=> [:catn [:triggers-by-project :map]] :any]
     :delegates [brakes/awaiting brakes/fired!]}
    (Claim a-halt-stops-the-releases-under-way
      "A held pass reads the halt before each release and right before the unit or run it opens, and once it reads one recorded it releases nothing further. A record it did not release stays :firing, so the first pass after the halt is lifted releases it."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation tick!
    "One pass of the loop: a dispatch pass, a retry pass and a held pass. A halt holds back all three — no envelope
     is dispatched and no retry attempt is made — and starts and hands off nothing; the host calls
     into no adapter to make it observe anything. Any other pass starts the
     sources of the merged enabled triggers — a Slack source only once clutch's claim-source! has
     made it the current clutch's, and never one it refuses — and hands phonehome again every
     defect lane-restore's hand-off-phoned-home! finds recorded under the release the clutch runs.
     Halted or not, a pass records the triggers it loaded in the core when they changed."
    {:signature [:=> [:catn] :any]
     :delegates [clutch/claim-source! restore/hand-off-phoned-home!]}
    (Claim a-projects-trigger-set-enters-as-a-fact
      "tick! sends the core the triggers of every registered project, built-ins included, each by its name, its cadence where a :schedule fires it, and whether it is enabled, whenever they differ from what this host last recorded, halted or not. While they are as recorded it sends nothing."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-source-that-does-not-start-holds-up-no-other
      "Where starting one configured source throws — it is another clutch's, or its token cannot be read — tick! starts every other one, goes on with the rest of the pass, takes nothing the failed instance delivers once its start has thrown, and tries it again at the next pass. It says why once, and again only when the reason changes, or the source had started or, at a pass in between, halted or not, was no longer configured. An event an instance delivered before its start threw stands, and is admitted no second time when the next start delivers it again."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation linked-pages
    "The linked-pages reading the intake host hands the Notion adapters at registration: the BR
     and page id of each Notion ref an open workstream of the project carries, composed from
     notion-sync's open-notion-workstreams — so neither adapter reads nido's own records."
    {:signature [:=> [:catn [:project :project/id]] [:vector :map]]})
  (Operation sources-for
    "The source configs intake would start in a home holding the named projects alone, the
     built-ins included: by default every declared trigger enabled — what moves
     with the group — or, asked for enabled ones only, the sources those projects would start today."
    {:signature [:function
                 [:=> [:catn [:projects [:sequential :keyword]]] [:sequential :map]]
                 [:=> [:catn [:projects [:sequential :keyword]] [:enabled-only? :boolean]] [:sequential :map]]]})
  (Operation event-watches!
    "Fire every open :event watch of the projects held that an event just admitted from the source
     its watch names satisfies — admitted after the watch was set, accepted by the watch's filter —
     by one :fire-watch command keyed by the watch, carrying the event. Such watches name only
     sources tick! already starts from configuration, whose ids the host records in the core; a
     watch starts none."
    {:signature [:=> [:catn [:event :map]] :any]})
  (Operation run!
    "Run the intake host until the process ends: register the source plugins — the :github adapter
     given its landings reading and the Notion adapters their linked-pages reading — start the
     collector, then tick."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]}
    (Claim intake-host-serves-no-person
      "run! says that the intake host serves no person before it starts its loop, so what a source,
       a fire or a pass of that host sends the core — a merge seen, for one — is no person's input
       [background-process-sends-no-input]."
      {:evidence "round" :kind "guarantee" :source "judged"})))
