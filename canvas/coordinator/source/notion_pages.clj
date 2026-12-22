(ns canvas.coordinator.source.notion-pages
  "Self-spec: `nido.coordinator.source.notion-pages` — a source plugin.

   The pages the linked-pages reading names, read by a poller inside this adapter, since
   Notion's webhooks cannot reach a daemon with no public URL. What a page's status or ball holder
   means to its workstream is the Lane's notion-sync."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source]
            [canvas.integration.notion :as notion]
            [fukan.common.typing.malli]))

(Module source-notion-pages
  "The `:notion-pages` source: started for a project whose notion-sync config is on, it delivers
   one event per page the linked-pages reading the intake host hands it names whose status or ball
   holder changed. It reaches neither the core nor the ledger for which pages are linked, reads no
   page without the reading, and writes no work record."
  (Operation pass
    "One pass over the instance's prior state: deliver a page-changed event, carrying the page's
     edit time, for every linked page whose facts changed, and answer {:result :state} for the poller. A page's facts
     advance only once its delivery did not answer :failed."
    {:signature [:=> [:catn [:source-config :map] [:prior :map] [:token :any] [:deliver :any] [:linked [:? :any]]] :map]
     :delegates [notion/retrieve-page]})
  (Operation start-instance!
    "Start one configured instance on its deliver function: a poller of its own runs `pass`."
    {:signature [:function [:=> [:catn [:source-config :map] [:deliver :any]] :map] [:=> [:catn [:source-config :map] [:deliver :any] [:opts :map]] :map]]
     :delegates [pass source/poller]})
  (Operation register!
    "Register this plugin with the source registry, at load time — given the linked-pages
     reading, a function of the project answering [{:br :page-id}], which boot hands in."
    {:signature [:function [:=> [:catn] :any] [:=> [:catn [:opts [:map [:linked {:optional true} :any]]]] :any]]
     :delegates [source/register-source! start-instance!]}))
