(ns canvas.claims.slack-thread-intake
  "The claims the Slack thread-intake design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.source.core :as source]
            [canvas.coordinator.source.slack-events :as events]
            [canvas.integration.slack :as slack]
            [canvas.coordinator.lane.drive :as drive]
            [canvas.coordinator.work :as work]
            [canvas.coordinator.report :as report]
            [canvas.coordinator.lane.work :as lane]
            ))

(Claim owl-anywhere-the-bot-is
  "The :slack-events source's config names no channel: it emits for a reaction of its :emoji on any message — top-level or reply — in any conversation whose events reach the bot, and it never joins a conversation or invites itself."
  {:about [events/source-slack-events slack/slack-socket] :evidence "round" :reads [events/source-slack-events slack/slack-socket] :kind "guarantee" :source "judged"})

(Claim offline-gap-is-visible
  "While the source holds no connection its state says so with the time it was last connected, and the coordinator's source health shows it; reactions made while disconnected are not recovered."
  {:about [events/source-slack-events] :evidence "round" :owner events/source-slack-events :reads [events/source-slack-events] :kind "guarantee" :source "judged"})

(Claim slack-id-names-the-message
  "A Slack workstream's :slack-message external ref is either a thread id, slack-<channel>-<root ts>, or a ticket id scoping a thread id by a ticket key; both are made and parsed only by the Slack adapter, whose parse answers nil for anything that is not exactly one of the two forms. No code outside it reads a slack id's parts; the one test over its text outside the adapter is the record band's slack- prefix check, which tells a Slack ref from a Notion one when it mints a workstream for a bare id — the record band may not depend on the adapter, and both forms carry the prefix. The ref is the key of the workstream's Slack ticket record, and the channel and root ts it parses to are the thread conclude! and apply! post into."
  {:about [slack/slack-client work/conclude!] :evidence "round" :reads [slack/slack-client work/conclude!] :kind "guarantee" :source "judged"})

(Claim thread-verdict-proposes-many
  "A :proposed-tickets record holds either a non-empty vector of tickets — each a ProposedTicket carrying :product under a key unique within the record — or a :doubt about the whole thread, never both; each ticket is validated by the existing ProposedTicket rules."
  {:about [report/coordinator-report] :evidence "round" :owner report/coordinator-report :reads [report/coordinator-report] :kind "guarantee" :source "judged"})

(Claim thread-triage-writes-many
  "The skill the documented :slack-events trigger stanza names appends its verdict as one :proposed-tickets under the event's :id, never as a :proposed-ticket. A thread workstream is one holding a run whose :source :type is :slack-events — read off how it came to exist, since by fire-dedups-on-ref such a run lands only on a workstream its own fire minted. conclude! and apply! on a thread workstream whose verdict is a :proposed-ticket answer {:decision :error :error :wrong-kind}, and file, link and accept nothing."
  {:about [work/conclude! work/apply!] :evidence "round" :reads [work/conclude! work/apply!] :kind "guarantee" :source "judged"})

(Claim conclude-fans-out
  "conclude! on a thread workstream whose verdict proposes tickets brings every ticket key to an initialised ticket workstream: it finds the key's workstream by its ticket-scoped slack id, minting one only when none exists, opens its ticket record and appends that ticket as its :proposed-ticket wherever either is missing, and concludes it. The thread workstream files nothing itself and holds no :notion ref, and is closed only once every key's workstream holds its ticket record and its :proposed-ticket. Re-running it mints no second workstream for a key and completes what an interrupted run left undone."
  {:about [work/conclude!] :evidence "round" :owner work/conclude! :reads [work/conclude!] :kind "guarantee" :source "judged"})

(Claim doubt-stays-on-the-thread
  "conclude! on a thread verdict that is a doubt posts it in the thread mentioning the owner and mints nothing; the thread workstream stays at the gate, where a Reply resumes its session to revise."
  {:about [work/conclude!] :evidence "round" :owner work/conclude! :reads [work/conclude!] :kind "guarantee" :source "judged"})

(Claim thread-verdict-is-never-accepted
  "apply! on a thread workstream records no acceptance there: on a doubt it answers {:decision :error :error :doubted}, and on proposed tickets it carries out conclude!'s fan-out, each ticket being accepted only on its own workstream."
  {:about [work/apply!] :evidence "round" :owner work/apply! :reads [work/apply!] :kind "guarantee" :source "judged"})

