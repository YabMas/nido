(ns nido.coordinator.source.github
  "The :github source plugin: a project's merged pull requests and its assigned issues, as events.

   GitHub's webhooks cannot reach a daemon with no public URL, so this adapter polls — with the
   registry's poller, which owns the cadence and the breaker — and delivers what changed as
   events. What a merged pull request or an assigned issue means to a workstream is the Lane's
   (`lane.github-merge`, `lane.github-issue-intake`), which receive every event of their project.

   One instance per project and repository its github.edn names: the repository is part of the
   instance's source-config, and so of the identity its state is kept under. The rest of the
   config is read on every pass, so an edit to it takes effect without a restart.

   MERGED PULL REQUESTS are paged back to a cursor — the merge instant of the newest one delivered
   — persisted with the instance's state, so a restart delivers every merge made while the host
   was down however many there were. With no cursor it starts at the present: its first
   successful listing delivers nothing and sets the cursor. A merge listed again at the cursor's
   instant is a duplicate the queue answers.

   ASSIGNED ISSUES — the whole set, read until a listing comes back short — are diffed against
   the set the last pass held: one event when an issue becomes
   an open issue assigned to the configured assignee, one when it stops being one. With no prior
   set, the first listing delivers an assigned event for every issue assigned at it — the backlog
   is the queue, since nothing fires automatically on an issue.

   An event's id is a function of the change: a merge is its pull request; an assignment is the
   issue at the instant GitHub last updated it; an unassignment is the issue at the assignment it
   ends. The cursor advances only past what deliver! did not answer :failed for."
  (:require
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.source.registry :as sources]
   [nido.github.client :as gh]
   [nido.github.config :as gh-config]))

(def ^:private merged-page-limit
  "How many merges one listing reads. A listing that fills it is newest-first and may have left
   out older merges of the interval, so the pass lists again below its oldest until one does not."
  1000)

(def ^:private breaker-cooldown-s
  "Auth failures need a person to re-auth `gh`, so a tripped breaker backs off half an hour."
  (* 30 60))

(defn- pr-id [repo number] (str repo "#" number))

(defn- issue-on [issues]
  (into {} (map (fn [i] [(:number i) i])) issues))

(defn- merged-since
  "Every pull request merged at or after `cursor`: listed newest-first, and listed again below
   the oldest one a full listing held until a listing comes back short, so no merge of the
   interval is left out however many there were. Answers {:prs} or {:error}."
  [repo cursor]
  (loop [until nil, acc {}]
    (let [res (gh/list-merged-prs repo merged-page-limit cursor until)]
      (if (:error res)
        res
        (let [prs    (:prs res)
              acc    (into acc (map (juxt :number identity)) prs)
              oldest (some->> (keep :merged-at prs) seq (apply min-key #(.toEpochMilli (java.time.Instant/parse %))))]
          (cond
            (< (count prs) merged-page-limit) {:prs (vals acc)}
            ;; A full listing all at one instant cannot be paged below: say so, cursor kept.
            (or (nil? oldest) (= oldest until)) {:error :merged-unpageable :detail oldest}
            :else (recur oldest acc)))))))

(defn- merges!
  "Deliver every pull request merged at or after `cursor`, oldest first; answer {:cursor
   :failed? :error}."
  [repo cursor deliver]
  (if (nil? cursor)
    (let [res (gh/list-merged-prs repo 1)]
      (if (:error res)
        res
        {:cursor (or (:merged-at (first (:prs res))) (clock/now-iso))}))
    (let [res (merged-since repo cursor)]
      (if (:error res)
        res
        (let [prs (sort-by :merged-at (:prs res))]
          (reduce (fn [acc {:keys [number merged-at] :as pr}]
                    (if (= :failed (deliver (pr-id repo number)
                                            (merge {:kind "pr-merged" :repo repo :pr (pr-id repo number)}
                                                   (select-keys pr [:number :url :title :merged-at :base]))))
                      (reduced (assoc acc :failed? true))
                      (assoc acc :cursor (or merged-at (:cursor acc)))))
                  {:cursor cursor}
                  prs))))))

(def ^:private assigned-limit
  "How many assigned issues the first listing of a pass asks for. gh pages for it; a listing that
   fills it may have left issues out, so the pass asks again for twice as many until one does not."
  1000)

(defn- assigned-all
  "Every open issue assigned to `assignee`, the listing grown until it comes back short — the
   whole set, however large, which the pass diffs against. Answers {:issues} or {:error}."
  [repo assignee]
  (loop [limit assigned-limit]
    (let [res (gh/list-assigned-issues repo assignee limit)]
      (if (or (:error res) (< (count (:issues res)) limit))
        res
        (recur (* 2 limit))))))

(defn- assignments!
  "Deliver an assigned event per issue newly assigned and an unassigned one per issue no longer
   assigned, against `prior` ({number issue}, nil before the first listing); answer {:assigned
   <the set as delivered> :failed?}."
  [repo assignee prior deliver]
  (let [res (assigned-all repo assignee)]
    (if (:error res)
      res
      (let [now   (issue-on (:issues res))
            prior (or prior {})
            ev    (fn [kind {:keys [number] :as i}]
                    (merge {:kind kind :repo repo :issue (pr-id repo number)}
                           (select-keys i [:number :url :title :updated-at])))
            step  (fn [acc [kind id-of n i]]
                    (if (= :failed (deliver (id-of i) (ev kind i)))
                      (assoc acc :failed? true)
                      (update acc :assigned #(if (= kind "issue-assigned") (assoc % n i) (dissoc % n)))))
            added   (for [[n i] now :when (not (contains? prior n))]
                      ["issue-assigned"
                       #(str "issue-assigned:" (pr-id repo (:number %)) "@" (or (:updated-at %) "unknown"))
                       n i])
            removed (for [[n i] prior :when (not (contains? now n))]
                      ["issue-unassigned"
                       #(str "issue-unassigned:" (pr-id repo (:number %)) "@" (or (:updated-at %) "unknown"))
                       n i])]
        (reduce step {:assigned prior} (concat added removed))))))

(defn ^{:malli/schema [:=> [:cat :map :map :any] :map]}
  pass
  "One pass for `source-config` over its `prior` state: deliver what changed since, and answer
   {:result :state} for the poller. The repository observed is the source-config's :repo, so its
   cursor and its snapshot of issue numbers belong to that repository alone: github.edn naming
   another is another instance, with a state of its own. A project whose github.edn has gone is a
   pass that does nothing."
  [source-config prior deliver]
  (let [{:keys [issues] :as cfg} (gh-config/load-config (:project source-config))
        repo (when cfg (:repo source-config))
        emit (fn [event-id payload]
               (deliver {:type :github :source-config source-config :event-id event-id
                         :payload (assoc payload :project (name (:project source-config)))}))]
    (if-not repo
      {:result :ok :state {}}
      (let [m      (merges! repo (:merged-cursor prior) emit)
            issues? (and issues (not (false? (:enabled issues))))
            a      (when (and issues? (not (:error m)))
                     (assignments! repo (or (:assignee issues) "@me") (:assigned prior) emit))
            err    (or (:error m) (:error a))]
        {:result (cond err {:error err}
                       (or (:failed? m) (:failed? a)) {:error :deliver-failed}
                       :else :ok)
         :state  (cond-> {}
                   (:cursor m)       (assoc :merged-cursor (:cursor m))
                   (:assigned a)     (assoc :assigned (:assigned a))
                   (not issues?)     (assoc :assigned nil))}))))

(defn ^{:malli/schema [:function [:=> [:cat :map :any] :map] [:=> [:cat :map :any :map] :map]]}
  start-instance!
  "Start one configured instance on `deliver`: a poller of its own runs `pass`, every :poll of
   the project's github.edn (5m when unset). `opts` are the poller's."
  ([source-config deliver] (start-instance! source-config deliver {}))
  ([source-config deliver opts]
   (sources/poller source-config #(pass source-config % deliver)
                   (merge {:cooldown-s breaker-cooldown-s :default-poll "5m"} opts))))

(def events
  "What this source delivers, tagged by :kind: a merge carries its pull request's merge time; an
   assignment change carries the issue's update time, which issue intake orders by."
  [:or
   [:map [:kind [:= "pr-merged"]] [:project :string] [:repo :string] [:pr :string]
    [:number :int] [:url :string] [:title :string] [:merged-at :string]
    [:base {:optional true} :string]]
   [:map [:kind [:enum "issue-assigned" "issue-unassigned"]] [:project :string] [:repo :string]
    [:issue :string] [:number :int] [:url :string] [:title :string] [:updated-at :string]]])

(defn ^{:malli/schema [:=> [:cat] :any]}
  register! []
  (sources/register-source!
   {:type   :github
    :schema [:map
             [:type    [:= :github]]
             [:project keyword?]
             [:repo    string?]
             [:poll    {:optional true} string?]]
    :events events
    :start! (fn [source-config deliver] (start-instance! source-config deliver {}))}))
