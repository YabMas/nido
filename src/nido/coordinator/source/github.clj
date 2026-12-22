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

   ASSIGNED ISSUES — a complete listing, read page by page to its end, up to a bound of a million
   issues past which the pass ends in an error — are diffed against the last complete listing the
   pass delivered from: one event when an issue becomes an open issue assigned to the configured
   assignee, one when it stops being one, the departed issue viewed for
   the update time its change was stamped with. With no prior listing, the first delivers an
   assigned event for every issue assigned at it — the backlog is the queue, since nothing fires
   automatically on an issue. Every issue event carries the issue's update time.

   A LANDING PR'S MERGE QUEUE is read whole, every pass, for each pull request the landings reading
   boot hands in names — the PR a workstream the core reports as landing submitted — one event per
   add to or removal from its queue, identified by GitHub's id for that queue event. A PR whose
   timeline went unread, or one of whose steps deliver! answered :failed for, is held in the
   instance's state and its queue read on every pass, named by the reading or not, until a pass
   reads it with no step failing: the reading can stop naming it before then — a merge in another
   repository closing its workstream — and a step observed and not made durable is observed again.
   The adapter reaches neither the core nor the ledger for it: a PR the reading never named is never
   read.

   An event's id is a function of the change: a merge is its pull request; an assignment is the
   issue at the instant GitHub last updated it; an unassignment is the issue at the instant its
   view says GitHub last updated it; a queue step is GitHub's id for it. The cursor advances only
   past what deliver! did not answer :failed for; the listing kept advances issue by issue, each
   only once its own delivery did not fail, persisted with that delivery (`sources/deliver-advancing!`)
   so a stop before the pass ends leaves the listing no older than what the queue holds; a hold is
   persisted as it is taken; a held PR is let go only once its steps are durable."
  (:require
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.source.registry :as sources]
   [nido.github.client :as gh]
   [nido.github.config :as gh-config]))

(def ^:private merged-page-limit
  "How many merges one listing reads. A listing that fills it may have left out merges of its
   interval — in whatever order gh lists them — so the pass splits that interval and lists each
   half, until every listing comes back short."
  1000)

(def ^:private whole-listing-limit
  "How many items a listing meant to be whole asks for at first. gh stops paging where the listing
   ends, so asking for this many costs only the pages there are."
  1000000)

(defn- whole-listing
  "What `(list-up-to limit)` answers once it comes back short of its limit, and so is the whole
   listing: one that fills its limit is asked for again with twice as much. Its items are under
   `k`; an error is answered as it is."
  [k list-up-to]
  (loop [limit whole-listing-limit]
    (let [res (list-up-to limit)]
      (if (or (:error res) (< (count (k res)) limit))
        res
        (recur (* 2 limit))))))

;; A cut-off listing read as whole would report every issue it left out as unassigned.
(def ^:private assigned-listing-bound
  "The most open assigned issues a listing may hold and still be diffed; a longer one is an error."
  1000000)

(defn- assigned-listing
  "Every open issue in `repo` assigned to `assignee`, read page by page to the listing's end, or
   {:error} when there are more than `assigned-listing-bound`. One more than the bound is asked
   for, so a listing cut off there is told from one that ends there."
  [repo assignee]
  (let [res (gh/list-assigned-issues repo assignee (inc assigned-listing-bound))]
    (if (and (not (:error res)) (< assigned-listing-bound (count (:issues res))))
      {:error  :listing-past-bound
       :detail (str "more than " assigned-listing-bound " open issues of " repo " assigned to " assignee)}
      res)))

(defn- pr-id [repo number] (str repo "#" number))

(defn- issue-on [issues]
  (into {} (map (fn [i] [(:number i) i])) issues))

(defn- instant [s] (java.time.Instant/parse s))

(defn- iso-seconds [^java.time.Instant i]
  (str (.truncatedTo i java.time.temporal.ChronoUnit/SECONDS)))

(defn- merged-since
  "Every pull request merged at or after `cursor`, up to now. Each listing is bounded by merge
   time, so one that comes back short holds every merge of its interval whatever order gh lists
   them in; one that fills the cap is split in two at the interval's midpoint, each half listed
   the same way, so no merge of the interval is left out however many there were — and none
   relies on the listing's order. An interval one second wide that still fills the cap cannot be
   split, so its merges are picked out of the repository's whole listing of merged pull requests,
   which no search caps. Answers {:prs} or {:error}."
  [repo cursor]
  (letfn [(listed [lo hi]
            (let [res (gh/list-merged-prs repo merged-page-limit lo hi)]
              (cond
                (:error res) res
                (< (count (:prs res)) merged-page-limit) res
                :else
                (let [a (instant lo) b (instant hi)
                      secs (.getSeconds (java.time.Duration/between a b))]
                  (if (< secs 2)
                    (let [all (whole-listing :prs #(gh/list-merged-prs repo %))]
                      (if (:error all)
                        all
                        {:prs (filterv (fn [{:keys [merged-at]}]
                                         (let [at (.truncatedTo (instant merged-at) java.time.temporal.ChronoUnit/SECONDS)]
                                           (not (or (.isBefore at a) (.isAfter at b)))))
                                       (:prs all))}))
                    (let [mid   (iso-seconds (.plusSeconds a (quot secs 2)))
                          older (listed lo mid)]
                      (if (:error older)
                        older
                        (let [newer (listed mid hi)]
                          (if (:error newer)
                            newer
                            {:prs (concat (:prs older) (:prs newer))})))))))))]
    ;; Whole seconds, as a search range reads them; the cursor rounded down stays inclusive.
    (let [res (listed (iso-seconds (instant cursor)) (iso-seconds (instant (clock/now-iso))))]
      (if (:error res)
        res
        {:prs (vals (into {} (map (juxt :number identity)) (:prs res)))}))))

(defn- merges!
  "Deliver every pull request merged at or after `cursor`, oldest first; answer {:cursor
   :failed? :error}. With no cursor it seeds at the present — the listing only says the
   repository answers — so no merge from before the seed is delivered, on this pass or the next:
   a cursor at the newest historical merge would be met again by the inclusive bound."
  [repo cursor deliver]
  (cond
    (nil? cursor)
    (let [res (gh/list-merged-prs repo 1)]
      (if (:error res)
        res
        {:cursor (clock/now-iso)}))
    :else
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

(defn- departed
  "Issue `i`, assigned at the last complete listing and absent from this one, as it stands now —
   viewed, so its unassignment carries the update time GitHub stamped on it. An issue the view
   cannot find (deleted, or moved) keeps the update time its last complete listing reported — a
   function of the change alone, so every look at the departure names it alike — and issue intake
   orders an unassignment after an assignment of the same time. Answers the issue or {:error}."
  [repo i]
  (let [res (gh/view-issue repo (:number i))]
    (cond
      (not (:error res))                       (merge i (select-keys (:issue res) [:url :title :updated-at]))
      (= :auth (:error res))                   res
      (re-find #"(?i)could not resolve|not found" (str (:detail res))) i
      :else                                    res)))

(defn- assignments!
  "Deliver an assigned event per issue newly assigned and an unassigned one per issue no longer
   assigned, diffing a complete listing — every open issue assigned to `assignee`, read page by
   page to its end, up to `assigned-listing-bound` — against `prior` ({number issue}), the last complete listing it delivered
   from (nil before the first). Answers {:assigned :failed?}: :assigned is the state each issue was
   last delivered from — this listing's, for every issue whose delivery did not fail, and the
   prior listing's for one whose delivery failed — so nothing advances past a failed delivery and
   nothing delivered is forgotten; or {:error} when
   there are more issues than the bound, or when a departed issue is assigned again on a second listing, read after the departures were viewed:
   its view saw the reassignment, not the unassignment, so nothing is delivered from that pass."
  [repo assignee prior deliver]
  (let [listing #(assigned-listing repo assignee)
        res     (listing)]
    (if (:error res)
      res
      (let [now   (issue-on (:issues res))
            prior (or prior {})
            ev    (fn [kind {:keys [number] :as i}]
                    (merge {:kind kind :repo repo :issue (pr-id repo number)}
                           (select-keys i [:number :url :title :updated-at])))
            id    (fn [kind i] (str kind ":" (pr-id repo (:number i)) "@" (:updated-at i)))
            gone  (reduce (fn [acc [n i]]
                            (if (contains? now n)
                              acc
                              (let [d (departed repo i)]
                                (if (:error d) (reduced d) (conj acc d)))))
                          [] prior)
            ;; A departure's version is read by the view after the listing: an issue assigned
            ;; again in between is viewed at that reassignment's time, which is not this
            ;; unassignment's. Listed again and found assigned, the observation is not one
            ;; change: deliver nothing, advance nothing, and diff again on the next pass.
            gone  (if (or (map? gone) (empty? gone))
                    gone
                    (let [again (listing)]
                      (cond
                        (:error again) again
                        (some (set (keys (issue-on (:issues again)))) (map :number gone))
                        {:error :assignment-moved
                         :detail (str "issues assigned again while their departure was read: "
                                      (filterv (set (keys (issue-on (:issues again)))) (map :number gone)))}
                        :else gone)))]
        (if (map? gone)
          gone
          ;; Each issue advances by its own delivery: one delivered moves to this listing, one
          ;; that failed keeps what the last listing said of it, so the next pass diffs each
          ;; against the state it was last delivered from.
          (let [kept    (into {} (map (fn [[n i]] [n (get now n i)])) prior)
                steps   (doall
                         (concat
                          (for [[n i] now :when (not (contains? prior n))]
                            [(deliver (id "issue-assigned" i) (ev "issue-assigned" i) [[[:assigned n] i]]) #(assoc % n i)])
                          (for [i gone]
                            [(deliver (id "issue-unassigned" i) (ev "issue-unassigned" i) [[[:assigned (:number i)]]])
                             #(dissoc % (:number i))])))
                failed? (boolean (some (comp #{:failed} first) steps))]
            (cond-> {:assigned (reduce (fn [acc [answer step]] (if (= :failed answer) acc (step acc)))
                                       kept steps)}
              failed? (assoc :failed? true))))))))

(defn- queue-steps!
  "Deliver one event per add to and removal from the merge queue of each pull request `landings`
   names for this pass — `(landings project repo)`, the PRs whose landing the core reports as
   underway — and of each PR `held` names, read whole by its timeline, before the merges are
   listed, so a removal read beside the merge it was is read while the grant that names its PR
   stands. A timeline that cannot be read is warned about. Answers {:failed? :held}, :held the PR
   numbers whose timeline went unread or one of whose steps deliver! answered :failed for — the
   PRs the next pass reads again whether or not the reading still names them."
  [project repo landings held deliver]
  (reduce
   (fn [acc n]
     (let [res  (gh/merge-queue-timeline repo n)
           ;; A hold is persisted as it is taken: a merge delivered later in this pass can end
           ;; the reading that names this PR, and only the hold would then still read its queue.
           hold (fn [acc]
                  (let [acc (update acc :held conj n)]
                    (sources/advance! [[[:held-queues] (vec (sort (into (set held) (:held acc))))]])
                    acc))]
       (if (:error res)
         (do (binding [*out* *err*]
               (println (str "WARN: github source: merge-queue timeline of " (pr-id repo n) " unread — "
                             (:error res) " " (:detail res))))
             (hold acc))
         (if (some #{:failed}
                   (doall (for [{:keys [type id at reason]} (:events res)]
                            (deliver (str "queue:" (pr-id repo n) ":" id)
                                     (cond-> {:kind "merge-queue-step" :repo repo :pr (pr-id repo n)
                                              :number n :step (name type) :queue-event id :at at}
                                       reason (assoc :reason reason))))))
           (hold (assoc acc :failed? true))
           acc))))
   {:held #{}}
   (distinct (concat (when landings (landings project repo)) (sort held)))))

(defn ^{:malli/schema [:=> [:cat :map :map :any [:? :any]] :map]}
  pass
  "One pass for `source-config` over its `prior` state: deliver what changed since, and answer
   {:result :state} for the poller. The repository observed is the source-config's :repo, so its
   cursor and its snapshot of issue numbers belong to that repository alone: github.edn naming
   another is another instance, with a state of its own. A project whose github.edn has gone is a
   pass that does nothing. `landings` is the reading `queue-steps!` asks which PRs to read the
   merge queue of; the prior state's :held-queues are read as well, and the PRs this pass leaves
   held are the state's :held-queues."
  [source-config prior deliver & [landings]]
  (let [{:keys [issues] :as cfg} (gh-config/load-config (:project source-config))
        repo (when cfg (:repo source-config))
        ;; An event delivered with an `advance` moves the persisted state with it
        ;; (`sources/deliver-advancing!`), so a stop after its delivery leaves no state behind it.
        emit (fn [event-id payload & [advance]]
               (let [e {:type :github :source-config source-config :event-id event-id
                        :payload (assoc payload :project (name (:project source-config)))}]
                 (if advance (sources/deliver-advancing! deliver e advance) (deliver e))))]
    (if-not repo
      {:result :ok :state {}}
      (let [q      (queue-steps! (:project source-config) repo landings (:held-queues prior) emit)
            m      (merges! repo (:merged-cursor prior) emit)
            issues? (and issues (not (false? (:enabled issues))))
            a      (when (and issues? (not (:error m)))
                     (assignments! repo (or (:assignee issues) "@me") (:assigned prior) emit))
            err    (or (:error m) (:error a))
            held   (vec (sort (:held q)))]
        ;; :held-queues was advanced as each hold was taken, so it is the poller's for the rest of
        ;; the pass: only another advance releases the queues this pass read whole.
        (sources/advance! [[[:held-queues] held]])
        {:result (cond err {:error err}
                       (or (:failed? q) (:failed? m) (:failed? a)) {:error :deliver-failed}
                       :else :ok)
         :state  (cond-> {:held-queues held}
                   (:cursor m)       (assoc :merged-cursor (:cursor m))
                   (:assigned a)     (assoc :assigned (:assigned a))
                   (not issues?)     (assoc :assigned nil))}))))

(defn ^{:malli/schema [:function [:=> [:cat :map :any] :map] [:=> [:cat :map :any :map] :map]]}
  start-instance!
  "Start one configured instance on `deliver`: a poller of its own runs `pass`, every :poll of
   the project's github.edn (5m when unset). `opts` are the poller's, and :landings the reading
   `pass` reads merge queues by."
  ([source-config deliver] (start-instance! source-config deliver {}))
  ([source-config deliver {:keys [landings] :as opts}]
   (sources/poller source-config #(pass source-config % deliver landings)
                   (merge {:default-poll "5m" :deliver deliver} (dissoc opts :landings)))))

(def events
  "What this source delivers, tagged by :kind: a merge carries its pull request's merge time; an
   assignment change carries the issue's update time, which issue intake orders by; a merge-queue
   step carries GitHub's id and time for it, and a removal the reason GitHub gives."
  [:or
   [:map [:kind [:= "pr-merged"]] [:project :string] [:repo :string] [:pr :string]
    [:number :int] [:url :string] [:title :string] [:merged-at sources/Instant]
    [:base {:optional true} :string]]
   [:map [:kind [:enum "issue-assigned" "issue-unassigned"]] [:project :string] [:repo :string]
    [:issue :string] [:number :int] [:url :string] [:title :string] [:updated-at sources/Instant]]
   [:map [:kind [:= "merge-queue-step"]] [:project :string] [:repo :string] [:pr :string]
    [:number :int] [:step [:enum "added" "removed"]] [:queue-event :string] [:at sources/Instant]
    [:reason {:optional true} :string]]])

(defn ^{:malli/schema [:function [:=> [:cat] :any] [:=> [:cat [:map [:landings {:optional true} :any]]] :any]]}
  register!
  "Register this plugin with the source registry. `:landings`, `(fn [project repo])` answering the
   pull requests whose merge queue to read, is the reading boot hands in — this adapter reaches
   neither the core nor the ledger; without it no queue is read."
  ([] (register! {}))
  ([{:keys [landings]}]
   (sources/register-source!
    {:type   :github
     :schema [:map
              [:type    [:= :github]]
              [:project keyword?]
              [:repo    string?]
              [:poll    {:optional true} string?]]
     :events events
     :start! (fn [source-config deliver] (start-instance! source-config deliver {:landings landings}))})))
