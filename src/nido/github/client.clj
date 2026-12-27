(ns nido.github.client
  "Thin wrappers over the `gh` CLI. `sh!` is a redef seam so tests stub
   invocations. On a host it uses the machine's own `gh` login, and in a Job or a session the
   GH_TOKEN the core gave that container. Intake, the core, the dashboard and the cli of nido's
   runtime carry no token: each call there is handed the clutch's, in its own environment alone."
  (:require
   [cheshire.core :as json]
   [clojure.string :as str]
   [nido.platform.launch :as launch]
   [nido.platform.secrets :as secrets]
   [nido.platform.vcs-guard :as vcs-guard]))

(def ^:private no-config
  "Where gh looks for its configuration when it is handed the clutch's token: nowhere, since one that
   others may write could send its requests, and the token with them, elsewhere."
  "/nonexistent")

(defn- clutch-login
  "What a gh call needs of the clutch's GitHub credential: {:env} to run it with, nil where this
   process holds no credentials and gh finds its own login; or {:unasked} with why it has none."
  []
  (when (vcs-guard/holds-secrets?)
    (try
      (if-let [token (secrets/read-secret "nido-github")]
        {:env {"GH_TOKEN" token "GH_CONFIG_DIR" no-config}}
        {:unasked "no GitHub authentication: the clutch keeps no credential nido-github (bb nido:runtime:secret:put nido-github)"})
      (catch Exception e {:unasked (ex-message e)}))))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  sh!
  "Shell out to gh, with the clutch's token where this process holds it (`clutch-login`). Returns
   {:exit :out :err}; without a token to be had there gh is not run, and that is a failed call.
   Wrapped so tests can stub."
  [args]
  (let [{:keys [env unasked]} (clutch-login)]
    (if unasked
      {:exit 1 :out "" :err unasked}
      (launch/sh! (cond-> {:timeout-ms 120000} env (assoc :env env)) args))))

(defn- auth-error? [err]
  (boolean (and err (re-find #"(?i)auth" err))))

(defn ^{:malli/schema [:=> [:cat :string [:? :int] [:? [:maybe :string]] [:? [:maybe :string]]] :map]}
  list-merged-prs
  "Most-recent merged PRs for a repo (newest first), capped at `limit`
   (default 50) — with `since` (an ISO instant), only those merged at or after it, and with
   `until` too only those merged at or before that, which gh pages for up to `limit`. Returns {:status :ok :prs [{:number :url :title :merged-at :base}]}
   or {:error :auth|:gh}.

   `:base` is the branch the PR merged INTO, and it is not decoration: `gh pr
   list --state merged` reports every merge in the repo, including a stack's
   internal merge of one layer into the layer beneath it. Such a merge lands
   nothing on the default branch, so a caller reacting to \"merged\" without
   reading this closes work that never shipped."
  ([repo] (list-merged-prs repo 50))
  ([repo limit] (list-merged-prs repo limit nil))
  ([repo limit since] (list-merged-prs repo limit since nil))
  ([repo limit since until]
   (let [{:keys [exit out err]}
         (sh! (cond-> ["gh" "pr" "list" "--repo" repo
                       "--state" "merged"
                       "--json" "number,url,title,mergedAt,baseRefName"
                       "--limit" (str limit)]
                (and since until) (into ["--search" (str "merged:" since ".." until)])
                (and since (not until)) (into ["--search" (str "merged:>=" since)])))]
     (if (zero? exit)
       {:status :ok
        :prs    (->> (json/parse-string out true)
                     (mapv (fn [m] {:number    (:number m)
                                    :url       (:url m)
                                    :title     (:title m)
                                    :merged-at (:mergedAt m)
                                    :base      (:baseRefName m)})))}
       {:error (if (auth-error? err) :auth :gh) :detail (str/trim (or err ""))}))))

(def ^:private whole-listing
  "The --limit that asks gh for a whole listing: gh reads it page by page until the listing ends,
   and no repository's open assigned issues come near it."
  1000000)

(defn ^{:malli/schema [:=> [:cat :string :string [:? :int]] :map]}
  list-assigned-issues
  "The open issues in `repo` assigned to `assignee` (e.g. \"@me\"), each with its update time —
   with no `limit`, all of them, read page by page until the listing ends; with one, capped at
   it. Returns {:status :ok :issues [{:number :url :title :updated-at}]} or {:error :auth|:gh}."
  ([repo assignee] (list-assigned-issues repo assignee whole-listing))
  ([repo assignee limit]
   (let [{:keys [exit out err]}
         (sh! ["gh" "issue" "list" "--repo" repo
               "--assignee" assignee
               "--state" "open"
               "--json" "number,url,title,updatedAt"
               "--limit" (str limit)])]
     (if (zero? exit)
       {:status :ok
        :issues (->> (json/parse-string out true)
                     (mapv (fn [m] (cond-> {:number (:number m)
                                            :url    (:url m)
                                            :title  (:title m)}
                                     (:updatedAt m) (assoc :updated-at (:updatedAt m))))))}
       {:error (if (auth-error? err) :auth :gh) :detail (str/trim (or err ""))}))))

(defn ^{:malli/schema [:=> [:cat :string :any] :map]}
  view-issue
  "Fetch one issue's metadata, body, state, assignees and update time. Returns
   {:status :ok :issue {:number :url :title :body :state :assignees [login] :updated-at}} or
   {:error :auth|:gh :detail}."
  [repo number]
  (let [{:keys [exit out err]}
        (sh! ["gh" "issue" "view" (str number) "--repo" repo
              "--json" "number,url,title,body,state,assignees,updatedAt"])]
    (if (zero? exit)
      {:status :ok
       :issue  (let [m (json/parse-string out true)]
                 (cond-> {:number (:number m) :url (:url m) :title (:title m) :body (:body m)}
                   (:state m)     (assoc :state (:state m))
                   (:assignees m) (assoc :assignees (mapv :login (:assignees m)))
                   (:updatedAt m) (assoc :updated-at (:updatedAt m))))}
      {:error (if (auth-error? err) :auth :gh) :detail (str/trim (or err ""))})))

(defn- fail
  "A gh call that exited non-zero, as the adapter's error: :auth when gh says it is not
   authenticated, else :gh — :reason naming the step that failed, :detail gh's own words."
  [reason {:keys [err out]}]
  (let [msg (str/trim (str err (when (str/blank? err) out)))]
    {:error (if (auth-error? msg) :auth :gh) :reason reason :detail msg}))

(defn- not-found?
  "Whether gh's answer to a REST call is GitHub's 404."
  [{:keys [err out]}]
  (boolean (re-find #"HTTP 404" (str err out))))

(defn- read-json [s] (try (json/parse-string s true) (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :string :int] :map]}
  pr-stack
  "The open GitHub stack pull request `number` of `repo` belongs to: {:status :ok :stack {:number
   :base :prs [bottom … top]}}, {:status :ok :stack nil} when it is in none, or {:error :auth|:gh
   :reason :stack-read :detail}. Read from the Stacks REST API, filtered to the PR. An empty list
   and GitHub's 404 — what the API answers where stacked PRs are not enabled — both read as no
   stack, and so does a stack no longer open (every PR merged or closed), which GitHub keeps
   listing for ever. Any other answer is a failure, never read as no stack."
  [repo number]
  (let [r (sh! ["gh" "api" (str "repos/" repo "/stacks?pull_request=" number)])]
    (cond
      (and (not (zero? (:exit r))) (not-found? r)) {:status :ok :stack nil}
      (not (zero? (:exit r)))                      (fail :stack-read r)
      :else
      (let [stacks (read-json (:out r))]
        (if-not (sequential? stacks)
          {:error :gh :reason :stack-read
           :detail (str "an unreadable stack list: " (str/trim (str (:out r))))}
          {:status :ok
           :stack  (some (fn [s]
                           (let [prs (mapv :number (:pull_requests s))]
                             (when (and (:open s) (some #{number} prs))
                               {:number (:number s) :base (get-in s [:base :ref]) :prs prs})))
                         stacks)})))))

(defn ^{:malli/schema [:=> [:cat :string :int] :map]}
  pr-branches
  "Pull request `number` of `repo`: its state, whether it is a draft, its base and head branch
   names with the repositories they live in (lower-cased `owner/repo`, nil where GitHub names none
   — a deleted fork's head), its head commit and its repository's default branch, in one REST read —
   {:status :ok :state \"open\"|\"closed\" :draft? :base :base-repo :head :head-repo :head-sha
   :default-branch} or
   {:error :auth|:gh :reason :pr-read :detail}."
  [repo number]
  (let [r (sh! ["gh" "api" (str "repos/" repo "/pulls/" number)])]
    (if-not (zero? (:exit r))
      (fail :pr-read r)
      (let [m (read-json (:out r))]
        (if-not (and (map? m) (get-in m [:base :ref]) (get-in m [:head :ref]))
          {:error :gh :reason :pr-read
           :detail (str "an unreadable pull request: " (str/trim (str (:out r))))}
          {:status         :ok
           :state          (:state m)
           :draft?         (boolean (:draft m))
           :base           (get-in m [:base :ref])
           :base-repo      (some-> (get-in m [:base :repo :full_name]) str/lower-case)
           :head           (get-in m [:head :ref])
           :head-repo      (some-> (get-in m [:head :repo :full_name]) str/lower-case)
           :head-sha       (get-in m [:head :sha])
           :default-branch (get-in m [:base :repo :default_branch])})))))

(defn ^{:malli/schema [:=> [:cat :string :int :int] :map]}
  head-contains?
  "Whether pull request `a`'s head contains pull request `b`'s head commit: both heads read, then
   compared — `a` contains `b` when it is ahead of it or the same commit.
   {:status :ok :contains? bool} or {:error :auth|:gh :reason :compare :detail}."
  [repo a b]
  (let [ra (pr-branches repo a)
        rb (when (= :ok (:status ra)) (pr-branches repo b))]
    (cond
      (not= :ok (:status ra)) ra
      (not= :ok (:status rb)) rb
      :else
      (let [r (sh! ["gh" "api" (str "repos/" repo "/compare/" (:head-sha rb) "..." (:head-sha ra))
                    "--jq" ".status"])]
        (if (zero? (:exit r))
          {:status :ok :contains? (contains? #{"ahead" "identical"} (str/trim (str (:out r))))}
          (fail :compare r))))))

(defn ^{:malli/schema [:=> [:cat :string :string :string] :map]}
  commit-contains?
  "Whether commit `head` of `repo` contains `commit` — is it, or is ahead of it. A commit GitHub
   does not know was never pushed, so no head contains it.
   {:status :ok :contains? bool} or {:error :auth|:gh :reason :compare :detail}."
  [repo head commit]
  (let [r (sh! ["gh" "api" (str "repos/" repo "/compare/" commit "..." head) "--jq" ".status"])]
    (cond
      (zero? (:exit r))
      {:status :ok :contains? (contains? #{"ahead" "identical"} (str/trim (str (:out r))))}

      (re-find #"HTTP 404" (str (:err r) (:out r))) {:status :ok :contains? false}
      :else (fail :compare r))))

(defn ^{:malli/schema [:=> [:cat :string :int] :map]}
  unstack!
  "Remove GitHub stack `stack` of `repo` — its record only: every pull request stays open on the
   base it had. {:status :ok} or {:error :auth|:gh :reason :unstack :detail}."
  [repo stack]
  (let [r (sh! ["gh" "api" "--method" "POST" (str "repos/" repo "/stacks/" stack "/unstack")])]
    (if (zero? (:exit r)) {:status :ok} (fail :unstack r))))

(defn ^{:malli/schema [:=> [:cat :string :int :string] :map]}
  retarget-pr!
  "Move pull request `number` of `repo` onto base branch `base`, its head commit left where it is.
   {:status :ok} or {:error :auth|:gh :reason :retarget :detail}."
  [repo number base]
  (let [r (sh! ["gh" "pr" "edit" (str number) "--repo" repo "--base" base])]
    (if (zero? (:exit r)) {:status :ok} (fail :retarget r))))

(defn- collapse!
  "Make pull request `number` of `repo` one PR on its stack's base, if it is in an open stack:
   read its stack first — a failed read refuses — and, when it tops one, unstack it, then move its
   base to the stack's base. A PR in a stack it does not top is refused before anything is
   written, naming the top. {:status :ok :collapsed <stack-number>|nil} or the refusal, which
   stops the landing before any merge is asked for."
  [repo number]
  (let [{:keys [stack] :as read} (pr-stack repo number)]
    (cond
      (not= :ok (:status read)) read
      (nil? stack)              {:status :ok :collapsed nil}
      (not= number (peek (:prs stack)))
      {:error :gh :reason :not-top :stack (:number stack) :top (peek (:prs stack))
       :detail (str "pull request " number " is in stack " (:number stack) ", whose top is "
                    (peek (:prs stack)))}
      :else
      (let [u (unstack! repo (:number stack))]
        (if (not= :ok (:status u))
          (assoc u :stack (:number stack))
          (let [t (retarget-pr! repo number (:base stack))]
            (if (= :ok (:status t))
              {:status :ok :collapsed (:number stack)}
              (assoc t :stack (:number stack) :base (:base stack)))))))))

(defn- ready!
  "Mark pull request `number` of `repo` ready when it is a draft — gh refuses to merge a draft, and
   GitHub enqueues none. {:status :ok} or {:error :auth|:gh :reason :ready :detail}."
  [repo number]
  (let [draft (sh! ["gh" "pr" "view" (str number) "--repo" repo "--json" "isDraft" "--jq" ".isDraft"])]
    (cond
      (not (zero? (:exit draft)))                        (fail :ready draft)
      (not= "true" (str/trim (str (:out draft))))        {:status :ok}
      :else (let [r (sh! ["gh" "pr" "ready" (str number) "--repo" repo])]
              (if (zero? (:exit r)) {:status :ok} (fail :ready r))))))

(defn- squash-now!
  "Squash-merge pull request `number` of `repo` now. {:status :ok :via :squash} or the refusal."
  [repo number]
  (let [m (sh! ["gh" "pr" "merge" (str number) "--repo" repo "--squash"])]
    (if (zero? (:exit m)) {:status :ok :via :squash} (fail :merge m))))

(defn- with-collapse
  "Run `merge` on pull request `number` of `repo` once it is one PR on its base and not a draft:
   the stack it is in collapsed (`collapse!`), then readied (`ready!`). The first refusal stops it,
   so no merge is asked for while the PR is stacked, a draft, or after a collapse that failed. A
   collapse made is answered as :collapsed, on the merge's answer or the refusal after it."
  [repo number merge]
  (let [c (collapse! repo number)]
    (if (not= :ok (:status c))
      c
      (let [r (ready! repo number)
            m (if (= :ok (:status r)) (merge) r)]
        (cond-> m (:collapsed c) (assoc :collapsed (:collapsed c)))))))

(defn ^{:malli/schema [:=> [:cat :string :int] :map]}
  squash-pr!
  "Squash-merge pull request `number` of `repo` into its base branch now, as ONE merge: a stack it
   tops collapsed first and a draft marked ready, as land-pr! does. {:status :ok :via :squash
   (:collapsed n)} or {:error :auth|:gh :reason … :detail}, :detail carrying gh's refusal in its
   own words."
  [repo number]
  (with-collapse repo number #(squash-now! repo number)))

(def ^:private auto-merge-refused
  "What `gh pr merge --auto` answers where it cannot put a PR on auto-merge: GitHub's refusal on a
   repository that disables auto-merge, or gh's own demand for a merge method, which it makes only
   when the PR's base has no merge queue. Either way the repository's setup decides what follows."
  #"(?i)auto.?merge is not allowed|enablePullRequestAutoMerge|--merge, --rebase, or --squash required")

(def ^:private merge-route-query
  "Whether a repository allows auto-merge and squash merges, and the pull request's node id and
   whether its base branch has a merge queue — everything land-pr! picks its route by, in one read."
  (str "query($owner:String!,$name:String!,$number:Int!){repository(owner:$owner,name:$name){"
       "autoMergeAllowed squashMergeAllowed pullRequest(number:$number){id isMergeQueueEnabled}}}"))

(def ^:private checks-not-in
  "What GitHub answers an enqueue while a pull request's required checks have not all reported, as
   they have not in the first minute after a push. A check that failed is worded otherwise."
  #"(?i)required status checks? .*(expected|pending|in progress)")

(def ^:private checks-wait
  "How long an enqueue waits for required checks to report: `:tries` requests, `:ms` apart — three
   minutes, where they take about one."
  {:tries 13 :ms 15000})

(defn- pause! [ms] (Thread/sleep (long ms)))

(defn- enqueue!
  "Put the pull request with node id `id` on its base's merge queue, asking again while its required
   checks have yet to report, for as long as `checks-wait` allows; any other refusal, or that one
   still standing at the end, is the answer."
  [id]
  (loop [left (:tries checks-wait)]
    (let [q (sh! ["gh" "api" "graphql"
                  "-f" "query=mutation($id:ID!){enqueuePullRequest(input:{pullRequestId:$id}){mergeQueueEntry{position state}}}"
                  "-f" (str "id=" id)])]
      (cond
        (zero? (:exit q)) {:status :ok :via :queue}
        (and (< 1 left) (re-find checks-not-in (str (:err q) (:out q))))
        (do (pause! (:ms checks-wait)) (recur (dec left)))
        :else (fail :merge q)))))

(defn- merge-by-route!
  "Put pull request `number` of `repo` — one PR, on its base, not a draft — on its way:
   `gh pr merge --auto`, which on a merge-queue branch enqueues it once its checks allow. Where gh
   refuses that, the repository's setup picks the route: a base with a merge queue gets an
   `enqueuePullRequest`, and a repository with neither a queue nor auto-merge is squash-merged
   now — nothing else would ever merge it. No merge strategy is passed to the queue: its own
   decides and refuses one."
  [repo number]
  (let [auto (sh! ["gh" "pr" "merge" (str number) "--repo" repo "--auto"])]
    (cond
      (zero? (:exit auto))
      {:status :ok :via :auto}

      (not (re-find auto-merge-refused (str (:err auto) (:out auto))))
      (fail :merge auto)

      :else
      (let [[owner nm] (str/split repo #"/" 2)
            view  (sh! ["gh" "api" "graphql" "-f" (str "query=" merge-route-query)
                        "-f" (str "owner=" owner) "-f" (str "name=" nm) "-F" (str "number=" number)])
            route (when (zero? (:exit view))
                    (some-> (read-json (:out view)) :data :repository))
            {:keys [id isMergeQueueEnabled]} (:pullRequest route)]
        (cond
          (or (nil? route) (str/blank? (str id)))
          (if (zero? (:exit view))
            {:error :gh :reason :route-read
             :detail (str "could not read how " repo " merges pull request " number ": "
                          (str/trim (str (:out view))))}
            (fail :route-read view))

          isMergeQueueEnabled
          (enqueue! id)

          (:autoMergeAllowed route)
          (fail :merge auto)

          (:squashMergeAllowed route)
          (squash-now! repo number)

          :else
          {:error :gh :reason :no-route
           :detail (str repo " has no merge queue, disables auto-merge and disallows squash merges, "
                        "so nido has no merge it can run for pull request " number)})))))

(defn ^{:malli/schema [:=> [:cat :string :int] :map]}
  land-pr!
  "Put pull request `number` of `repo` on its way to its base branch as ONE merge. Its GitHub
   stack is read before anything else: a PR in an open stack is collapsed first — only when it is
   the stack's top, the stack's record removed (unstack!) and its base moved to the stack's base
   (retarget-pr!) — so no merge, auto-merge or enqueue is asked for while it is stacked, nor for
   any PR but this one; a stacked PR that is not the top is refused untouched. A draft is then
   marked ready, and the merge goes by the repository's route: auto-merge, its merge queue where
   it refuses that — waiting a few minutes for required checks that have yet to report — or a
   squash-merge now where it has neither.
   {:status :ok :via :auto|:queue|:squash (:collapsed n)} or {:error :auth|:gh :reason … :detail},
   :reason the step that refused (:stack-read :not-top :unstack :retarget :ready :merge
   :route-read :no-route) and :detail gh's refusal in its own words, since a queue's refusal
   names the protection to satisfy."
  [repo number]
  (with-collapse repo number #(merge-by-route! repo number)))

(def ^:private merge-state-query
  "Whether a pull request is open, merged or closed, and what GitHub holds to merge it."
  (str "query($owner:String!,$name:String!,$number:Int!){repository(owner:$owner,name:$name){"
       "pullRequest(number:$number){state headRefOid isInMergeQueue autoMergeRequest{enabledAt}}}}"))

(defn ^{:malli/schema [:=> [:cat :string :int] :map]}
  merge-state
  "What GitHub is doing to merge pull request `number` of `repo` now: {:status :ok :merge … :head
   <the commit its branch is at>} — :merged, :queued while it is in the merge queue, :auto while it is set to auto-merge, or :none —
   or {:error :auth|:gh :reason :merge-state :detail} when that could not be read, an answer that
   does not say it included."
  [repo number]
  (let [[owner nm] (str/split repo #"/" 2)
        r  (sh! ["gh" "api" "graphql" "-f" (str "query=" merge-state-query)
                 "-f" (str "owner=" owner) "-f" (str "name=" nm) "-F" (str "number=" number)])
        pr (when (zero? (:exit r)) (some-> (read-json (:out r)) :data :repository :pullRequest))
        ok (fn [m] {:status :ok :merge m :head (:headRefOid pr)})]
    (cond
      (not (zero? (:exit r)))              (fail :merge-state r)
      (or (not (#{"OPEN" "MERGED" "CLOSED"} (:state pr)))
          (str/blank? (:headRefOid pr))
          (and (= "OPEN" (:state pr)) (not (boolean? (:isInMergeQueue pr)))))
      {:error :gh :reason :merge-state
       :detail (str "GitHub's answer does not say whether pull request " number " is being merged: "
                    (str/trim (str (:out r))))}
      (= "MERGED" (:state pr))             (ok :merged)
      (= "CLOSED" (:state pr))             (ok :none)
      (:isInMergeQueue pr)                 (ok :queued)
      (:autoMergeRequest pr)               (ok :auto)
      :else                                (ok :none))))

(def ^:private queue-timeline-query
  "A pull request's merged flag and one page of its merge-queue adds and removals, oldest first,
   from `$cursor` on (from the start when it is absent)."
  (str "query($owner:String!,$name:String!,$number:Int!,$cursor:String){repository(owner:$owner,name:$name){"
       "pullRequest(number:$number){merged timelineItems(first:100,after:$cursor,itemTypes:"
       "[ADDED_TO_MERGE_QUEUE_EVENT,REMOVED_FROM_MERGE_QUEUE_EVENT]){pageInfo{hasNextPage endCursor} "
       "nodes{__typename "
       "... on AddedToMergeQueueEvent{id createdAt} "
       "... on RemovedFromMergeQueueEvent{id createdAt reason}}}}}}"))

(defn ^{:malli/schema [:=> [:cat :string :int] :map]}
  merge-queue-timeline
  "Pull request `number` of `repo`: whether it is merged, and its whole merge-queue timeline,
   oldest first — {:status :ok :merged? bool :events [{:type :added|:removed :id :at
   (:reason)}]} or {:error :auth|:gh :detail}. The timeline is read page by page from its start;
   :merged? is the flag of the last page's request, which was made after every event read, so a
   caller reading a removal knows whether the PR had merged by the time it was seen."
  [repo number]
  (let [[owner name] (str/split repo #"/" 2)
        page (fn [cursor]
               (sh! (cond-> ["gh" "api" "graphql"
                             "-f" (str "query=" queue-timeline-query)
                             "-f" (str "owner=" owner) "-f" (str "name=" name)
                             "-F" (str "number=" number)]
                      cursor (conj "-f" (str "cursor=" cursor)))))
        event (fn [{:keys [__typename id createdAt reason]}]
                (when-let [t (case __typename
                               "AddedToMergeQueueEvent"     :added
                               "RemovedFromMergeQueueEvent" :removed
                               nil)]
                  (cond-> {:type t :id id :at createdAt}
                    (not (str/blank? reason)) (assoc :reason reason))))]
    (loop [cursor nil events []]
      (let [{:keys [exit out err]} (page cursor)]
        (if-not (zero? exit)
          {:error (if (auth-error? err) :auth :gh) :detail (str/trim (or err ""))}
          (let [pr     (get-in (json/parse-string out true) [:data :repository :pullRequest])
                items  (:timelineItems pr)
                events (into events (keep event) (:nodes items))
                {:keys [hasNextPage endCursor]} (:pageInfo items)]
            (if (and hasNextPage (not (str/blank? endCursor)))
              (recur endCursor events)
              {:status :ok :merged? (boolean (:merged pr)) :events events})))))))
