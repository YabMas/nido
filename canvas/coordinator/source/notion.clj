(ns canvas.coordinator.source.notion
  "Self-spec: `nido.coordinator.source.notion` — a source plugin.

   Started on deliver! and answering {:stop!}, as the registry's push contract has it; Notion's
   webhooks cannot reach a daemon with no public URL, so the registry's poller runs this adapter's
   pass inside it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source] [canvas.integration.notion :as notion]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Module source-notion
  "The `:notion-view` source: query a database through the views registry, retrieve each page the
   linked-pages reading names that is not in the view to read its status, diff page membership,
   page status and ball holders against the instance's own cursor, deliver one event per page newly
   in the view and, given the linked-pages reading the intake host hands it at registration, one
   per page that reading names whose status or ball holder changed, whether still in the view or
   left it. It reaches neither the core nor the ledger for which pages are linked, and writes no
   work record."
  (Operation poll-once!
    "One pass: read the instance's prior state, query the view, retrieve each linked page that left it, deliver what changed since, and
     answer the state to persist. Separated from the poller so a pass can be tested without one."
    {:signature [:=> [:catn [:source-config :map] [:token :any] [:emit-fn :any]] :map] :delegates [notion/retrieve-page status-events]})
  (Operation status-events
    "The page-status event of each observed page the linked-pages reading names — one the view query returned, or one outside the view, read by retrieving it — whose status or ball holders differ from those the
     instance's own cursor last saw, carrying the page's edit time. Lane-only: they reach
     notion-sync, which orders and records them, and no trigger."
    {:signature [:=> [:catn [:project ProjectName] [:pages :any] [:prior :map]] [:vector :map]]})
  (Operation start-instance!
    "Start one configured instance on its deliver function: a poller of its own runs each pass,
     and the handle answers {:stop!} to the host (and :poll-now! to a test)."
    {:signature [:function [:=> [:catn [:source-config :map] [:deliver :any]] :map] [:=> [:catn [:source-config :map] [:deliver :any] [:opts :map]] :map]]
     :delegates [poll-once! source/poller]})
  (Operation register!
    "Register this plugin with the source registry, at load time — given the linked-pages
     reading, `(fn [project])` answering [{:br :page-id}], which boot hands in."
    {:signature [:function [:=> [:catn] :any] [:=> [:catn [:opts [:map [:linked {:optional true} :any]]]] :any]]
     :delegates [source/register-source! start-instance!]}))
