(ns nido.coordinator.lane.github-issue-intake
  "The consumer of a project's GitHub issue events, which the :github source adapter delivers:
   a workstream per OPEN issue assigned to you — born at stage :ready, NO session spawn (you
   promote it manually) — upserted by the :github-issue ref, and DROPPED when the issue is no
   longer assigned AND its workstream is still unpromoted (stage :ready, no sessions). The
   adapter's first listing delivers the whole backlog — nothing auto-fires, so the backlog IS the
   queue. It reads GitHub on no timer."
  (:require
   [babashka.fs :as fs]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.platform.io :as io]))

(defn- issue-id [repo number] (str repo "#" number))

(defn- unpromoted?
  "A github-issue workstream still in the queue: open — as the core says, by `open?`
   (`(fn [project ws-id])`), since a person's Done or Drop closes it there alone, and on its ledger,
   where alone a dismissal closes it — never put in progress, and no sessions past its conductor's
   record."
  [open? project w]
  (and (open? project (:id w))
       (nil? (ws/closure w))
       (not (standing/ever-chose? project (:id w) :in-progress))
       (empty? (ws/sessions project (:id w)))))

(defn- upsert-issue!
  "Ensure a :ready workstream exists for one assigned issue — one per issue, found by its
   :github-issue ref — born activated, holding the :issue entry that records its arrival; one
   lacking them, which an append cut off after the create leaves, gets them now."
  [project repo {:keys [number url title]}]
  (let [id    (issue-id repo number)
        entry #(ws/append-entry! project % {:kind :issue}
                                 (pr-str {:format :issue :id id :url url :title title}))]
    (if-let [w (ws/find-by-ref project :github-issue id)]
      (do
        ;; Created and cut off before its first entry: complete the birth this event chose — born
        ;; activated — rather than read the bare workstream its own create left as one never was.
        (when (empty? (:entries w))
          (ws/append-entry! project (:id w) {:kind :activated} (pr-str {:format :activated :by :nido})))
        (when-not (some #(= :issue (:kind %)) (:entries w))
          (entry (:id w)))
        nil)
      (let [w (ws/create! project {:external-refs [{:adapter :github-issue :id id :url url :title title}]
                                   :activated? true})]
        ;; How it arrived, on the ledger: the position reads the arrival by kind, never off refs.
        (entry (:id w))
        (ws/read-ws project (:id w))))))

(defn- versions-path
  "Where issue intake keeps, per issue of `project`, the newest event it applied — a record of its
   own, apart from any workstream, so it outlives the one an unassignment deletes."
  [project]
  (str (fs/path (cstate/coordinator-root) "issue-intake" (str (name project) ".edn"))))

(defn- applied-version [project issue] (get (io/read-edn (versions-path project)) issue))

(defn- applied-version! [project issue v]
  (let [p (versions-path project)]
    (fs/create-dirs (fs/parent p))
    (io/write-edn! p (assoc (or (io/read-edn p) {}) issue v))))

(defn- instant [t] (try (java.time.Instant/parse t) (catch Exception _ nil)))

(defn- later? [a b]
  (let [ia (instant a) ib (instant b)]
    (boolean (and ia ib (.isAfter ia ib)))))

(defn- admitted?
  "Whether issue event `issue` is applied: the issue holds no applied version, its applied version
   is this very event — a replay — or the issue's update time is later than the one applied from
   another event. At an equal update time an unassignment is the later: a departed issue carries
   the update time its last complete listing reported, which may be its assignment's own."
  [project {:keys [issue event-id updated-at kind]}]
  (let [v (applied-version project issue)]
    (or (nil? v) (= event-id (:event-id v)) (later? updated-at (:updated-at v))
        (and (= "issue-unassigned" kind) (not= "issue-unassigned" (:kind v))
             (= (instant updated-at) (instant (:updated-at v))) (some? (instant updated-at))))))

(defn ^{:malli/schema [:=> [:cat :project/id :map :map] :any]}
  on-assignment!
  "Consume one GitHub issue event of `project` ({:kind :issue :event-id :updated-at …}), which
   the :github source adapter delivers — applied only when it is newer, by the issue's update
   time, than the newest applied to that issue from another event (`admitted?`), so an older
   assignment dispatched after a later unassignment changes nothing. An applied assigned issue
   gets its :ready workstream (`upsert-issue!`); an applied unassigned one has its workstream
   dropped while it is still unpromoted — delete!, not close!, so a re-assigned issue re-creates
   a fresh :ready entry. A promoted workstream, and one closed or dismissed, is left untouched. The applied version is written
   after the event's workstream writes, so a dispatch cut off before it repeats those keyed
   writes and then records it. A repeat of the event is the intake host's guard and its keyed
   writes; this keeps no rule of its own against one. Returns nil."
  [project {:keys [kind repo number issue event-id updated-at] :as ev} {:keys [open?]}]
  (when (admitted? project ev)
    (case kind
      "issue-assigned"   (upsert-issue! project repo ev)
      "issue-unassigned" (when-let [w (ws/find-by-ref project :github-issue (issue-id repo number))]
                           (when (unpromoted? open? project w) (ws/delete! project (:id w))))
      nil)
    (applied-version! project issue {:event-id event-id :updated-at updated-at :kind kind}))
  nil)
