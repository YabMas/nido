(ns canvas.coordinator.source.github
  "Self-spec: `nido.coordinator.source.github` — a source plugin.

   GitHub's webhooks cannot reach a daemon with no public URL, so this adapter polls: it lists
   through gh, paging back to the cursor it reads in the persisted state the registry's poller
   hands its pass, and delivers what changed as events — the poller owns the cadence, the
   persistence and the breaker.
   What a merged pull request or an assigned issue means to a workstream is the Lane's."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source]
            [canvas.integration.github :as github]
            [fukan.common.typing.malli]))

(Module source-github
  "The `:github` source: started for a project whose GitHub config is present, it delivers one
   event per pull request merged in the project's repository and, when the config enables issue
   intake, one per issue that becomes or stops being an open issue assigned to its assignee,
   carrying the issue's update time."
  (Operation pass
    "One pass over the instance's prior state, as [catch-up-or-say-so] states: merges paged back
     to the cursor; assignments diffed between a complete listing, read page by page, and the
     last complete listing it delivered from, a departed issue read by viewing it, and one GitHub
     no longer shows versioned by the update time its last complete listing reported. Answers
     {:result :state} for the poller; nothing advances past a delivery that answered :failed."
    {:signature [:=> [:catn [:source-config :map] [:prior :map] [:deliver :any]] :map]
     :delegates [github/list-merged-prs github/list-assigned-issues github/view-issue]})
  (Operation start-instance!
    "Start one configured instance on its deliver function: a poller of its own runs `pass`."
    {:signature [:function [:=> [:catn [:source-config :map] [:deliver :any]] :map] [:=> [:catn [:source-config :map] [:deliver :any] [:opts :map]] :map]]
     :delegates [pass source/poller]})
  (Operation register!
    "Register this plugin with the source registry, at load time."
    {:signature [:=> [:catn] :any]
     :delegates [source/register-source! start-instance!]}))
