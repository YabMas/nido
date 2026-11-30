(ns canvas.coordinator.source.github
  "Self-spec: `nido.coordinator.source.github` — a source plugin.

   GitHub's webhooks cannot reach a daemon with no public URL, so this adapter polls: it lists
   through gh, paging back to the cursor it reads in the persisted state the registry's poller
   hands its pass, and delivers what changed as events — the poller owns the cadence, the
   persistence and the breaker.
   What a merged pull request, an assigned issue or a merge-queue step means to a workstream is
   the Lane's."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source]
            [canvas.integration.github :as github]
            [fukan.common.typing.malli]))

(Module source-github
  "The `:github` source: started for a project whose GitHub config is present, it delivers one
   event per pull request merged in the project's repository and, when the config enables issue
   intake, one per issue that becomes or stops being an open issue assigned to its assignee,
   carrying the issue's update time — and one per add to or removal from the merge queue of each
   pull request the landings reading boot hands in names, identified by GitHub's id for that
   queue event. It reaches neither the core nor the ledger for which PRs are landing; without the
   reading it reads no queue."
  (Operation pass
    "One pass over the instance's prior state, as [catch-up-or-say-so] states: merges paged back
     to the cursor; assignments diffed between a complete listing, read page by page, and the
     last complete listing it delivered from, a departed issue read by viewing it, and one GitHub
     no longer shows versioned by the update time its last complete listing reported. Answers
     {:result :state} for the poller; nothing advances past a delivery that answered :failed.
     Before the merges, the merge queue of each PR the landings reading names is read whole and
     each step delivered; a timeline that cannot be read is warned about and read on the next pass."
    {:signature [:=> [:catn [:source-config :map] [:prior :map] [:deliver :any] [:landings [:? :any]]] :map]
     :delegates [github/list-merged-prs github/list-assigned-issues github/view-issue
                 github/merge-queue-timeline]})
  (Operation start-instance!
    "Start one configured instance on its deliver function: a poller of its own runs `pass`."
    {:signature [:function [:=> [:catn [:source-config :map] [:deliver :any]] :map] [:=> [:catn [:source-config :map] [:deliver :any] [:opts :map]] :map]]
     :delegates [pass source/poller]})
  (Operation register!
    "Register this plugin with the source registry, at load time — given the landings reading,
     `(fn [project repo])` answering the PRs whose merge queue to read, which boot hands in."
    {:signature [:function [:=> [:catn] :any] [:=> [:catn [:opts [:map [:landings {:optional true} :any]]]] :any]]
     :delegates [source/register-source! start-instance!]}))
