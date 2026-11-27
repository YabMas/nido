(ns canvas.coordinator.source.slack
  "Self-spec: `nido.coordinator.source.slack` — a source plugin.

   It hears its channel over the daemon's one Socket Mode connection and reads history only to
   catch up — the push contract with a cursor behind it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source]
            [canvas.coordinator.source.slack-events :as slack-events]
            [fukan.common.typing.malli]))

(Module source-slack
  "The `:slack-channel` source: one event per new top-level message of its channel, received as
   message events of the daemon's one Socket Mode connection. HIDES which message events qualify
   (top-level, not a skipped subtype), the channel's ts cursor, and reading history back from it
   after a restart or a reconnect. Live message events reach it only while the Slack app
   subscribes its bot to message.channels and message.groups, which nido's documented app setup
   does; an instance whose catch-up delivers a message posted while its connection was open says
   in its source health that live message events are not reaching it."
  (Operation catch-up!
    "Deliver every qualifying message after the cursor, oldest first, advancing past each one
     deliver! did not fail; with no cursor, start at the present and read nothing."
    {:signature [:=> [:catn [:source-config :map] [:token :any] [:deliver :any]] :map]})
  (Operation on-message!
    "Deliver a live message event that qualifies for this channel; answer whether its envelope
     may be acked."
    {:signature [:=> [:catn [:source-config :map] [:event :map] [:token :any] [:deliver :any]] :boolean]})
  (Operation start-instance!
    "Subscribe to the daemon's connection and catch up from the cursor, then again each time the
     connection opens; answer {:stop!}."
    {:signature [:=> [:catn [:source-config :map] [:deliver :any] [:opts :map]] :map]
     :delegates [catch-up! on-message! slack-events/subscribe! slack-events/unsubscribe!]})
  (Operation register!
    "Register this plugin with the source registry, at load time."
    {:signature [:=> [:catn] :any]
     :delegates [source/register-source! start-instance!]}))
