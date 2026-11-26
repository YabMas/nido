(ns nido.coordinator.lane.github-issue-intake
  "The consumer of a project's GitHub issue events, which the :github source adapter delivers:
   a workstream per OPEN issue assigned to you — born at stage :ready, NO session spawn (you
   promote it manually) — upserted by the :github-issue ref, and DROPPED when the issue is no
   longer assigned AND its workstream is still unpromoted (stage :ready, no sessions). The
   adapter's first listing delivers the whole backlog — nothing auto-fires, so the backlog IS the
   queue. It reads GitHub on no timer."
  (:require
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]))

(defn- issue-id [repo number] (str repo "#" number))

(defn- unpromoted?
  "A github-issue workstream still in the queue: open, never put in progress, and no sessions
   past its conductor's record."
  [project w]
  (and (nil? (ws/closure w))
       (not (standing/ever-chose? project (:id w) :in-progress))
       (empty? (ws/sessions project (:id w)))))

(defn- upsert-issue!
  "Ensure a :ready workstream exists for one assigned issue, holding the :issue entry that records
   its arrival. Idempotent via find-by-ref on the :github-issue adapter — and an existing one
   lacking the entry, which an append interrupted after the mint leaves, gets it now: the next
   poll is the only writer that would ever complete it."
  [project repo {:keys [number url title]}]
  (let [id    (issue-id repo number)
        entry #(ws/append-entry! project % {:kind :issue}
                                 (pr-str (cond-> {:format :issue :id id}
                                           url   (assoc :url url)
                                           title (assoc :title title))))]
    (if-let [w (ws/find-by-ref project :github-issue id)]
      (when-not (some #(= :issue (:kind %)) (:entries w))
        (entry (:id w))
        nil)
      (let [w (ws/create! project {:external-refs [(cond-> {:adapter :github-issue :id id}
                                                      url   (assoc :url url)
                                                      title (assoc :title title))]
                                   :activated? true})]
        ;; How it arrived, on the ledger: the position reads the arrival by kind, never off refs.
        (entry (:id w))
        (ws/read-ws project (:id w))))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :map] :any]}
  on-assignment!
  "Consume one GitHub issue event of `project`, which the :github source adapter delivers: an
   issue that became an open issue assigned to you gets its :ready workstream (`upsert-issue!`);
   one that stopped being one has its workstream dropped while it is still unpromoted — delete!,
   not close!, so a re-assigned issue re-creates a fresh :ready entry. A promoted workstream is
   left untouched. Idempotent, so an event dispatched again changes nothing. Returns nil."
  [project {:keys [kind repo number] :as issue}]
  (case kind
    "issue-assigned"   (do (upsert-issue! project repo issue) nil)
    "issue-unassigned" (when-let [w (ws/find-by-ref project :github-issue (issue-id repo number))]
                         (when (unpromoted? project w) (ws/delete! project (:id w)))
                         nil)
    nil))
