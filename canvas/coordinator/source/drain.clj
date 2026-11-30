(ns canvas.coordinator.source.drain
  "Self-spec: `nido.coordinator.source.drain` — the :drain source plugin."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.coordinator.record.state :refer [WorkstreamId]]
            [canvas.platform.project :refer [ProjectName]]))

(Kind Reading
  "One census reading as a counter's output is trusted: the count remaining, the counted groups,
   and — only where the counter reports them — the sites it exempts, each with why. A site is
   either counted or exempt, never both, and each exempt site is named once. A reading with no
   :exempt has reported no exemptions, which no reader takes for zero; an empty :exempt reports
   that none are exempt."
  [:map
   [:remaining nat-int?]
   [:groups [:vector [:map [:group [:string {:min 1}]] [:n nat-int?]]]]
   [:exempt {:optional true} [:vector [:map [:site [:string {:min 1}]] [:why [:string {:min 1}]]]]]])

(Module source-drain
  "Polls open drains: takes census readings by running the current recipe's counter against the
   project's main and parsing its output — the one place that output is trusted — each reading
   citing the recipe whose counter it ran, and fires at most one thing per drain per poll, within
   the drain's in-flight cap: the start of a slice the coordinator planned and no start has
   consumed, a landing, or — when the drain's census reading fails — that failure, naming the drain
   and its cause, which lane-drain consumes as a brake. It plans nothing itself — the coordinator plans, this source schedules."
  {:child [Reading]}
  (Operation landed?
    "Whether slice workstream `slice-ws-id` has landed: its ledger records a :merged, or it was closed done. What the source's scheduling, lane-drain's closing and the drains page read as landed."
    {:signature [:=> [:catn [:project ProjectName] [:slice-ws-id :any]] :any]})
  (Operation next-start
    "The open plan of drain `w` a slice should start from now, or nil: the oldest whose rested-on plans stand as it asks — started for :on-top, landed for :after-landing, so a plan resting on a withdrawn plan or on a slice closed without landing is never started — and whose start lane-drain has not refused, while fewer than `cap` of the drain's slices are in flight. What the source starts, and what the drain page reads nido's next move off."
    {:signature [:=> [:catn [:project ProjectName] [:w :any] [:cap :any]] :any]})
  (Operation open-drains
    "The ids of `project`'s drains that are not closed."
    {:signature [:=> [:catn [:project ProjectName]] :any]})
  (Operation poll-once!
    "One poll over the project's open drains: take each one's census, fire at most one thing for it, and answer the state to persist. A drain whose poll throws is logged and skipped."
    {:signature [:function [:=> [:catn [:source-config :any] [:emit-fn :any]] :any] [:=> [:catn [:source-config :any] [:emit-fn :any] [:run :any]] :any]]})
  (Operation read-counter
    "A counter's printed `out` as a Reading — {:remaining n :groups [...]} and, only where the counter printed one, :exempt [{:site s :why w} ...] — or {:failed cause} with cause :unreadable (not EDN) or :invalid (EDN that is not a Reading: an exempt entry without its site or why, a site exempt twice, or a site both exempt and counted). `:groups` may be left out and reads as []; an absent :exempt stays absent."
    {:signature [:=> [:catn [:out :any]] :any]})
  (Operation register!
    ""
    {:signature [:=> [:catn] :any]})
  (Operation run-counter
    "Run `command` in `dir` under bash and read what it printed: a reading, or {:failed cause} with :counter-failed when it could not run, exited non-zero or ran past the timeout."
    {:signature [:=> [:catn [:dir :any] [:command :any]] :any]})
  (Operation last-poll
    "When the source last read drain `ws-id`'s census and what that reading came to — {:at :outcome}, the outcome {:census seq}, {:unchanged seq} or {:failed cause} — read from the source instance's state; nil before any poll of it."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId]] :any]})
  (Operation take-census!
    "Run drain `ws-id`'s current recipe's counter against the project's main checkout and append the reading, citing the recipe — unless it reads the same as the newest under that recipe (its :remaining, :groups and :exempt, whether present included) and no slice of the drain has landed since that one was taken. `run` (default `run-counter`) is the injection seam a test substitutes. Answers {:census seq} for an appended reading, {:unchanged seq} for a repeated one, {:failed cause} for a failed one, and {:failed :no-recipe} for a drain with none."
    {:signature [:function [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId]] :any] [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId] [:run :any]] :any]]}))
