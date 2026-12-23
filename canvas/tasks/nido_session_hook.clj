(ns canvas.tasks.nido-session-hook
  "Self-spec: `tasks.nido-session-hook` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb, run by Claude Code rather than by a person: it is the
   command nido's session hooks name."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.session-events :as events]
            [canvas.platform.secrets :as secrets]
            [canvas.session.state :as state]
            [fukan.common.typing.malli]))

(Module nido-session-hook
  "The ingress for what a Claude Code session says about itself: SessionStart, UserPromptSubmit,
   Stop, Notification (waiting on a person) and PermissionDenied, whoever started the session.

   It also tells a conversation where its session's services are once they moved while it ran.

   HIDES the hook payload's shape. It records and lets the session proceed — always, including
   when it cannot record — so a nido fault can never hold a person's session or answer for them."
  (Operation ->event
    "The event a hook payload records, or nil for a hook it does not record — the facts the
     driver reads, and nothing else of the payload."
    {:signature [:=> [:catn [:hook-name :string] [:payload :map]] [:maybe :map]]})
  (Operation export-notion-token!
    "Append the Notion token to the env file Claude Code sources before a session's commands,
     narrowing the file to its owner first; answer whether it wrote. Never throws."
    {:signature [:=> [:catn [:env-file [:maybe :string]] [:token [:maybe :string]]] :boolean]})
  (Operation addresses-note
    "What a chat is told of its services' addresses when they are not those it was given, and of its
     database connection when its database is not on the port it started with."
    {:signature [:=> [:catn [:now :map] [:started :map]] :string]})
  (Operation hook*
    "Record one hook's payload; answer what to print — the supervisor briefing at SessionStart, at a
     prompt its services' addresses when they changed since the conversation was told them, else
     nothing. At SessionStart, hand the session nido's Notion token unless it has one.
     Never throws."
    {:signature [:=> [:catn [:hook-name :string] [:raw [:maybe :string]]] [:maybe :string]]
     :delegates [->event events/append! events/events-since export-notion-token! secrets/read-secret
                 addresses-note state/read-registry state/entry-phase state/session-home-dir]})
  (Operation hook-cmd
    "Run as the hook: read stdin, record, print, exit 0."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [hook*]}))
