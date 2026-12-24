(ns canvas.coordinator.source.schedule
  "Self-spec: `nido.coordinator.source.schedule` — the :schedule source plugin, nido's clock as an
   intake source."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source]
            [fukan.common.typing.malli]))

(Kind Cadence
  "When a schedule is due, as a trigger's :schedule source declares it: daily at a local time
   (:at \"HH:mm\"), weekly on days at a local time (:on [:mon …] with :at), or every interval from
   a fixed origin (:every \"6h\"), each in the configured :zone or the daemon's system zone. A
   cadence names only instants; it says nothing of what a fire runs."
  [:or [:map [:at :string] [:on {:optional true} [:vector :keyword]] [:zone {:optional true} :string]]
       [:map [:every :string]]])

(Kind MissedPolicy
  "What a schedule does with the instants that passed while nothing observed it — the machine
   asleep, the core or the intake host down, intake halted: :catch-up (the default) fires once, for
   the latest instant that passed, when it is no later than :max-late after it, and records every
   earlier one as missed; :skip fires only an instant observed within its poll's own lateness and
   records every other as missed."
  [:enum :catch-up :skip])

(Module source-schedule
  "The :schedule source: a trigger's cadence turned into one event per instant that comes due, so
   a scheduled trigger is halted, observed, braked and owned as every other trigger is. It knows
   instants and nothing of what a fire runs.

   HIDES how a cadence's instants are computed in a zone, how far its persisted cursor has
   reached, and which passed instants the missed-fire policy fired or recorded as missed. Its
   cursor is the newest instant it has settled — fired or recorded missed — and advances only
   once deliver! has made the fired instant durable, so a restart neither fires an instant twice
   nor loses one the policy says to fire."
  {:child [Cadence MissedPolicy]}
  (Operation instants-between
    "The instants a cadence names after one instant and at or before another, oldest first."
    {:signature [:=> [:catn [:source-config :map] [:after [:maybe :string]] [:until :string]] [:vector :string]]})
  (Operation next-instant
    "The first instant a cadence names after an instant."
    {:signature [:=> [:catn [:source-config :map] [:after :string]] :string]
     :delegates [instants-between]})
  (Operation settle
    "What one poll at an instant does with the instants that passed since the cursor, under the
     source's missed-fire policy: the one instant to fire, or none, and the instants recorded as
     missed."
    {:signature [:=> [:catn [:source-config :map] [:cursor [:maybe :string]] [:now :string]]
                 [:map [:fire [:maybe :string]] [:missed [:vector :string]]]]
     :delegates [instants-between]})
  (Operation poll-once!
    "One poll: settle the passed instants, deliver the one to fire, and answer the state to persist
     — the cursor, the instants recorded missed, the last delivered instant and the next one due."
    {:signature [:=> [:catn [:source-config :map] [:deliver :any]] :map]
     :delegates [settle next-instant source/deliver-advancing!]})
  (Operation start-instance!
    "Start one configured instance on its deliver function: a poller of its own runs each pass."
    {:signature [:function [:=> [:catn [:source-config :map] [:deliver :any]] :map] [:=> [:catn [:source-config :map] [:deliver :any] [:opts :map]] :map]]
     :delegates [poll-once! source/poller source/await-worker!]})
  (Operation register! "Register this plugin with the source registry, at load time."
    {:signature [:=> [:catn] :any]
     :delegates [source/register-source! start-instance!]}))
