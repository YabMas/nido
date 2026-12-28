(ns canvas.integration.github
  "Self-spec: `nido.github.*` — the GitHub adapter, over the `gh` CLI.

   A redef seam at the boundary, pure normalisation above it, and nothing that knows what a
   workstream is — which is what makes an adapter replaceable."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]))

(Module github-client
  "Thin wrappers over the `gh` CLI.

   On a host it uses the machine's own login, and in a Job or a session the token the core gave
   that container; the clutch's own processes hand each call the clutch's token."
  (Claim gh-is-asked-with-the-clutchs-token-or-not-at-all
    "In a process of nido's runtime that holds the clutch's credentials, intake's among them, every gh call is handed the clutch's GitHub token in its own environment alone, never in an argument and never in that process's, and reads no configuration another container could have written. Where the clutch keeps no such token, or it could not be read, gh is not run and the call answers an error saying which, never an empty listing. A process that holds no credentials of the clutch's, a Job's or a session's or one on a host, runs gh with whatever login gh itself finds there."
    {:evidence "test" :reads [github-client sh! list-merged-prs] :kind "guarantee" :source "judged"})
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
    "Put one pull request on its way to its base branch as ONE merge. A PR in an open GitHub stack
     is collapsed first — only when it is the stack's top: the stack record removed (unstack!), its
     base moved to the stack's base (retarget-pr!) — and no merge, auto-merge or enqueue is asked
     for while it is stacked, nor for any other PR. A draft is marked ready. Then: auto-merge, or —
     where the repository refuses auto-merge — an enqueue on its merge queue, asked again for up to
     three minutes while its required checks have yet to report, or a squash-merge now where it has
     neither. {:status :ok :via :auto|:queue|:squash (:collapsed n)} or
     {:error :auth|:gh :reason … :detail}, gh's refusal in :detail."
    {:signature [:=> [:catn [:repo :string] [:number :int]] :map]
     :delegates [sh! pr-stack unstack! retarget-pr! squash-pr!]})
  (Operation pr-stack
    "The open GitHub stack pull request `number` belongs to — {:status :ok :stack {:number :base
     :prs [bottom … top]}}, {:status :ok :stack nil} for none, or {:error :auth|:gh :detail}."
    {:signature [:=> [:catn [:repo :string] [:number :int]] :map] :delegates [sh!]})
  (Operation pr-branches
    "Pull request `number`'s state, its base and head branch names, and its repository's default
     branch — {:status :ok :state :base :base-repo :head :head-repo :default-branch} or {:error :auth|:gh :detail}."
    {:signature [:=> [:catn [:repo :string] [:number :int]] :map] :delegates [sh!]})
  (Operation head-contains?
    "Whether pull request `a`'s head contains pull request `b`'s head commit — read as a compare of
     the two heads. {:status :ok :contains? bool} or {:error :auth|:gh :detail}."
    {:signature [:=> [:catn [:repo :string] [:a :int] [:b :int]] :map] :delegates [sh!]})
  (Operation commit-contains?
    "Whether commit `head` contains `commit` — is it or is ahead of it; a commit GitHub does not know
     is contained in none. {:status :ok :contains? bool} or {:error :auth|:gh :detail}."
    {:signature [:=> [:catn [:repo :string] [:head :string] [:commit :string]] :map] :delegates [sh!]})
  (Operation unstack!
    "Remove GitHub stack `stack` — its record only; every pull request stays open as it was.
     {:status :ok} or {:error :auth|:gh :detail}."
    {:signature [:=> [:catn [:repo :string] [:stack :int]] :map] :delegates [sh!]})
  (Operation retarget-pr!
    "Move pull request `number`'s base to `base`, leaving its head commit where it is.
     {:status :ok} or {:error :auth|:gh :detail}."
    {:signature [:=> [:catn [:repo :string] [:number :int] [:base :string]] :map] :delegates [sh!]})
  (Operation merge-queue-timeline
    "One pull request: whether it is merged, and every add to and removal from its merge queue
     with the event's id and time (and a removal's reason), oldest first, read page by page from
     the start — the merged flag from the last page's request, made after every event read.
     {:status :ok :merged? :events} or {:error :auth|:gh :detail}."
    {:signature [:=> [:catn [:repo :string] [:number :int]] :map] :delegates [sh!]})
  (Operation merge-state
    "What GitHub is doing to merge one pull request now: {:status :ok :merge :merged|:queued|:auto|:none :head},
     or {:error :auth|:gh :reason :merge-state :detail} when that could not be read."
    {:signature [:=> [:catn [:repo :string] [:number :int]] :map] :delegates [sh!]})
  (Operation squash-pr!
    "Squash-merge one pull request into its base branch now, marking a draft ready first. A PR in
     an open GitHub stack is collapsed first as land-pr! collapses it — only when it is the
     stack's top — and no merge is asked for while it is stacked:
     {:status :ok :via :squash} or {:error :auth|:gh :detail}, gh's refusal in :detail."
    {:signature [:=> [:catn [:repo :string] [:number :int]] :map]
     :delegates [sh! pr-stack unstack! retarget-pr!]}))

(Module github-config
  "Per-project GitHub configuration. Absent means the merge poller is simply off for that
   project, which is why nil is an answer rather than an error."
  (Operation load-config "A project's GitHub configuration, validated, or nil."
    {:signature [:=> [:catn [:project :project/id]] [:maybe :map]]}))

(Module github-react
  "Pure helpers for the Notion reaction to a merged pull request."
  (Operation people-without
    "A Notion people property with one user removed, order preserved."
    {:signature [:=> [:catn [:people-prop :any] [:user-id :string]] :any]}))
