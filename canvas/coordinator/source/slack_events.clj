(ns canvas.coordinator.source.slack-events
  "Self-spec: `nido.coordinator.source.slack-events` — a source plugin, and the daemon's one Slack
   Socket Mode connection.

   Push-shaped like every source: the host starts and stops the instance, and it delivers from
   the socket's callback when an owl arrives. The connection is shared — every running Slack
   instance, of either plugin, is handed every event it carries."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source]
            [canvas.integration.slack :as slack]
            [fukan.common.typing.malli]))

(Module source-slack-events
  "The `:slack-events` source and the daemon's one Socket Mode connection. HIDES the connection
   and how its events are handed to every Slack instance, resolving an owled reaction to its
   thread, retrying a thread not yet readable, and gating the socket's ack on deliver!'s answers.
   It delivers under its own source-config one thread event per newly owled message, and says in
   its source health that it is push-only and how its connection stands."
  (Operation subscribe!
    "Hand every reaction and message event of the daemon's connection to an instance's handlers,
     opening the connection when none is open. An envelope is acked only once every instance
     answered that it may be."
    {:signature [:=> [:catn [:key :string] [:handlers :map] [:app-token [:maybe :string]]] :map]
     :delegates [slack/connect!]})
  (Operation unsubscribe! "Stop handing events to an instance; the last to go closes the connection."
    {:signature [:=> [:catn [:key :string]] :any]})
  (Operation on-reaction!
    "Deliver the thread an owl reacted on, reading a thread not yet readable again a few times;
     answer whether the envelope may be acked — false when the thread stayed unreadable or
     deliver! answered :failed."
    {:signature [:=> [:catn [:source-config :map] [:event :map] [:token :any] [:deliver :any] [:opts [:? :map]]] :boolean]
     :delegates [slack/conversations-replies slack/normalise-thread]})
  (Operation start-instance!
    "Subscribe the instance to the daemon's connection, record that it is push-only, and answer
     {:stop!}, which unsubscribes it."
    {:signature [:=> [:catn [:source-config :map] [:deliver :any] [:opts :map]] :map]
     :delegates [subscribe! unsubscribe! on-reaction!]})
  (Operation register!
    "Register this plugin with the source registry, at load time."
    {:signature [:=> [:catn] :any]
     :delegates [source/register-source! start-instance!]}))
