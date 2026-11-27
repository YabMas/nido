(ns canvas.integration.github
  "Self-spec: `nido.github.*` — the GitHub adapter, over the `gh` CLI.

   A redef seam at the boundary, pure normalisation above it, and nothing that knows what a
   workstream is — which is what makes an adapter replaceable."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Module github-client
  "Thin wrappers over the `gh` CLI.

   Uses the machine's existing auth rather than a nido-owned token, which is the whole reason
   this adapter needs no Keychain module of its own."
  (Operation sh! "Shell out to gh. A redef seam."
    {:signature [:=> [:catn [:args :any]] :map]})
  (Operation list-merged-prs
    "A repo's most recently merged pull requests — with a cursor, those merged at or after it,
     and with an upper bound too, at or before that."
    {:signature [:=> [:catn [:repo :string] [:limit [:? :int]] [:since [:? [:maybe :string]]]
                 [:until [:? [:maybe :string]]]] :map]
     :delegates [sh!]})
  (Operation list-assigned-issues
    "The open issues assigned to someone, each with its update time — with no :limit, all of
     them, read page by page until the listing ends."
    {:signature [:=> [:catn [:repo :string] [:assignee :string] [:limit [:? :int]]] :map]
     :delegates [sh!]})
  (Operation view-issue "One issue's metadata, body, state, assignees and update time."
    {:signature [:=> [:catn [:repo :string] [:number :any]] :map] :delegates [sh!]})
  (Operation land-pr!
    "Put one pull request on its way to the base branch: auto-merge, or — where the repository
     refuses auto-merge — an enqueue on its merge queue by the node id it reads itself.
     {:status :ok :via :auto|:queue} or {:error :auth|:gh :detail}, gh's refusal in :detail."
    {:signature [:=> [:catn [:repo :string] [:number :int]] :map] :delegates [sh!]})
  (Operation merge-queue-timeline
    "One pull request: whether it is merged, and every add to and removal from its merge queue
     with the event's id and time (and a removal's reason), oldest first, read page by page from
     the start — the merged flag from the last page's request, made after every event read.
     {:status :ok :merged? :events} or {:error :auth|:gh :detail}."
    {:signature [:=> [:catn [:repo :string] [:number :int]] :map] :delegates [sh!]})
  (Operation squash-pr!
    "Squash-merge one pull request into its base branch now, marking a draft ready first:
     {:status :ok :via :squash} or {:error :auth|:gh :detail}, gh's refusal in :detail."
    {:signature [:=> [:catn [:repo :string] [:number :int]] :map] :delegates [sh!]}))

(Module github-config
  "Per-project GitHub configuration. Absent means the merge poller is simply off for that
   project, which is why nil is an answer rather than an error."
  (Operation load-config "A project's GitHub configuration, validated, or nil."
    {:signature [:=> [:catn [:project ProjectName]] [:maybe :map]]}))

(Module github-react
  "Pure helpers for the Notion reaction to a merged pull request."
  (Operation people-without
    "A Notion people property with one user removed, order preserved."
    {:signature [:=> [:catn [:people-prop :any] [:user-id :string]] :any]}))
