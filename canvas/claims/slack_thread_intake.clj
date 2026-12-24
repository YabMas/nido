(ns canvas.claims.slack-thread-intake
  "The claims the Slack thread-intake design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.report :as report]
            [canvas.coordinator.source.slack-events :as events]
            [canvas.coordinator.work :as work]
            [canvas.integration.slack :as slack]
            [canvas.tasks.nido-coordinator :as tasks-nido-coordinator]))

(Claim owl-anywhere-the-bot-is
  "The :slack-events source's config names no channel: it emits for a reaction of its :emoji on any message — top-level or reply — in any conversation whose events reach the bot, and it never joins a conversation or invites itself."
  {:evidence "round" :owner events/source-slack-events :reads [events/on-reaction! events/subscribe!] :kind "guarantee" :source "judged"})

(Claim offline-gap-is-visible
  "While the source holds no connection its state says so with the time it was last connected; reactions made while disconnected are not recovered."
  {:evidence "round" :owner events/source-slack-events :reads [events/source-slack-events] :kind "guarantee" :source "judged"})

(Claim offline-gap-is-visible-in-status
  "bb nido:coordinator:status says of a :slack-events source whose connection is not open that it is not connected, since when, and when it was last connected; an open breaker is said beside it, never in its place."
  {:evidence "test" :owner tasks-nido-coordinator/status :reads [tasks-nido-coordinator/status] :kind "guarantee" :source "judged"})

(Claim slack-id-names-the-message
  "A Slack workstream's :slack-message external ref is either a thread id, slack-<channel>-<root ts>, or a ticket id scoping a thread id by a ticket key, both carrying the slack- prefix; message-id and ticket-id make them and parse-id parses them, answering nil for anything that is not exactly one of the two forms."
  {:evidence "round" :owner slack/slack-client :reads [slack/message-id slack/ticket-id slack/parse-id] :kind "guarantee" :source "judged"})

(Claim slack-id-names-the-message-thread-posted
  "A Slack workstream's :slack-message ref is the key of its Slack ticket record, and conclude! and apply! post into the thread whose channel and root ts the Slack adapter parses that ref to."
  {:evidence "round" :owner work/coordinator-work :reads [work/conclude! work/apply!] :kind "guarantee" :source "judged"})

(Claim thread-verdict-proposes-many
  "A :proposed-tickets record holds either a non-empty vector of tickets — each a ProposedTicket carrying :product under a key unique within the record — or a :doubt about the whole thread, never both; each ticket is validated by the existing ProposedTicket rules."
  {:evidence "round" :owner report/coordinator-report :reads [report/coordinator-report] :kind "guarantee" :source "judged"})

(Claim thread-triage-writes-many
  "The skill the documented :slack-events trigger stanza names appends its verdict as one :proposed-tickets under the event's :id, never as a :proposed-ticket. A thread workstream is one holding a unit opened by a trigger that its project's triggers declare on a :slack-events source — read off how it came to exist, since by fire-dedups-on-ref such a fire opens a unit only on a workstream it minted. conclude! and apply! on a thread workstream whose verdict is a :proposed-ticket answer {:decision :error :error :wrong-kind}, and file, link and accept nothing."
  {:evidence "round" :owner work/coordinator-work :reads [work/conclude! work/apply!] :kind "guarantee" :source "judged"})

(Claim conclude-fans-out
  "conclude! on a thread workstream whose verdict proposes tickets brings every ticket key to an initialised ticket workstream: it finds the key's workstream by its ticket-scoped slack id, minting one only when none exists, opens its ticket record and appends that ticket as its :proposed-ticket wherever either is missing, and concludes it. The thread workstream files nothing itself and holds no :notion ref, and is closed only once every key's workstream holds its ticket record and its :proposed-ticket. Re-running it mints no second workstream for a key and completes what an interrupted run left undone."
  {:evidence "round" :owner work/conclude! :reads [work/conclude!] :kind "guarantee" :source "judged"})

(Claim doubt-stays-on-the-thread
  "conclude! on a thread verdict that is a doubt posts it in the thread mentioning the owner and mints nothing; the thread workstream stays at the gate, where a Reply reaches it through the core as the person's words, for its agent to revise by."
  {:evidence "round" :owner work/conclude! :reads [work/conclude!] :kind "guarantee" :source "judged"})

(Claim thread-verdict-is-never-accepted
  "apply! on a thread workstream records no acceptance there: on a doubt it answers {:decision :error :error :doubted}, and on proposed tickets it carries out conclude!'s fan-out, each ticket being accepted only on its own workstream."
  {:evidence "round" :owner work/apply! :reads [work/apply!] :kind "guarantee" :source "judged"})
