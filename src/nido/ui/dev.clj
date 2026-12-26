(ns nido.ui.dev
  "Dev-environment state + action primitives shared across nido surfaces
   (web dashboard, TUI). Owns the in-flight app-states atom and every
   function that reads or mutates dev-resource state for a session."
  (:require [clojure.string :as str]
            [nido.platform.process :as proc]
            [nido.session.engine :as engine]
            [nido.session.lifecycle :as lifecycle]
            [nido.session.state :as state]
            [nido.coordinator.work :as work]))

;; ---------------------------------------------------------------------------
;; In-flight action tracking
;;
;; The atom records transient/sticky app states (:starting, :stopping, :failed)
;; that the TCP probe alone can't express. Both POST responses and polling
;; fragment refreshes read from here, so a clicked button gets instant
;; feedback AND the feedback persists across the 3s polling cycle until the
;; future completes.
;; ---------------------------------------------------------------------------

(defonce ^:private app-states (atom {}))

(defn ^{:malli/schema [:=> [:cat :any :any [:? :any]] :any]}
  set-app-state!
  "Store the current state for an instance. The atom value is a map
   `{:state :starting|:stopping|:restarting|:failed
     :error-msg <string?>}` so a :failed state can carry the actual
   error message to display in the UI."
  ([instance-id state] (set-app-state! instance-id state nil))
  ([instance-id state error-msg]
   (swap! app-states assoc instance-id
          (cond-> {:state state}
            error-msg (assoc :error-msg error-msg)))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  clear-app-state! [instance-id]
  (swap! app-states dissoc instance-id))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  current-app-state [instance-id]
  (get @app-states instance-id))

(defonce ^:private stops
  ;; {[project session] ns} — when this process last saw a stop of the session through, on its
  ;; monotonic clock.
  (atom {}))

(defn ^{:malli/schema [:=> [:cat :project/id :any] :any]}
  note-stopped!
  "Note that a stop of `session` has just ended, the session down. Made before the stop's pending
   mark clears, so whoever finds the mark gone finds this."
  [project session]
  (swap! stops assoc [(name project) (str session)] (System/nanoTime)))

(defn ^{:malli/schema [:=> [:cat :project/id :any :int] :boolean]}
  stopped-since?
  "Whether a stop of `session` ended after `began`, a time on this process's monotonic clock — so a
   reading begun then may still show the session up."
  [project session began]
  (let [ended (get @stops [(name project) (str session)])]
    ;; Subtracted, not compared: nanoTime may wrap.
    (boolean (and ended (<= (- began ended) 0)))))

(defonce ^:private warnings
  ;; instance-id to what the last start of it by `dev-action!` warned of, shown beside whatever state
  ;; the session is in until the next action on it
  (atom {}))

(defn ^{:malli/schema [:=> [:cat :any [:enum :resolving :resuming :stopping]] :boolean]}
  begin-act!
  "Mark an act on the workstream `k` names, \"<project>/<ws-id>\", as running in `state`, unless one
   already runs there. Answers whether it was marked: false says another act holds the mark, so the
   caller runs nothing, and the mark stands until the act that set it ends. A finished or failed
   act's state is replaced. Decided and written in one step, so of two clicks at once one runs."
  [k state]
  (let [running? #(contains? #{:resolving :resuming :stopping} (get-in % [k :state]))
        [before _] (swap-vals! app-states #(if (running? %) % (assoc % k {:state state})))]
    (not (running? before))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  pending-resolve-keys
  "The set of gate-resolve keys currently mid-flight — keys shaped
   \"<project>/<ws-id>\" (as written by the UI's gate-resolve!) whose state is
   still :resuming/:resolving. Fed into work/screen as :pending so an optimistic
   'working…' survives until the async resolve settles. A :failed resolve is NOT
   mid-flight — it drops out so the gate re-derives from disk and stays
   retryable (else a failed Apply would strand a permanent 'working…' with no
   action buttons). Filtering on state also excludes slashed-session instance-id
   keys, which never carry :resuming/:resolving."
  []
  (->> @app-states
       (filter (fn [[k v]] (and (string? k) (str/includes? k "/")
                                (#{:resuming :resolving} (:state v)))))
       (map key)
       set))

(defn ^{:malli/schema [:=> [:cat] :any]}
  pending-winddown-keys
  "The \"<project>/<ws-id>\" keys with a :stopping state mid-flight — the web's
   winddown POST writes them; work/screen marks the matching winding-down rows
   :pending? so the 5s poll shows 'stopping…' instead of a re-clickable button."
  []
  (->> @app-states
       (filter (fn [[k v]] (and (string? k) (str/includes? k "/")
                                (= :stopping (:state v)))))
       (map key)
       set))

(defn ^{:malli/schema [:=> [:cat] :map]}
  failed-ws-errors
  "Map of \"<project>/<ws-id>\" -> error message for every workstream-scoped
   action that ended :failed — a bring-down! AND a gate resolve (Apply/Reply),
   which share this key space. Fed into derive-screen so the failure renders on
   the row / gate / pane instead of vanishing silently: nothing else reads
   :failed for ws keys, and `pending-resolve-keys` deliberately drops :failed to
   keep the action retryable, so without this a failed Apply looked like the
   click did nothing at all. Re-clicking sets :resolving/:stopping, which
   overwrites the entry — retry self-clears the error."
  []
  (->> @app-states
       (filter (fn [[k v]] (and (string? k) (str/includes? k "/")
                                (= :failed (:state v)))))
       (map (fn [[k v]] [k (:error-msg v)]))
       (into {})))

(defn ^{:malli/schema [:=> [:cat :any :any :map :any :any :any] :map]}
  dev-state-for
  "Pure derivation of a session's dev-resource state from real state: the
   registry entry (looked up by worktree path) — one naming its container is a
   session of nido's runtime, up while `alive?` says that container runs, its app at
   `lifecycle/app-url` where it routes one — else a TCP probe of its app port;
   whether the background bring-up its placeholder names still runs (`alive?` over the
   entry), and the optimistic app-states. Returns {:state … :url :error-msg}.
   No :none — every session can host resources; :down just means 'not up'."
  [wt-path instance-id registry probe alive? app-state-fn]
  (let [entry      (get registry wt-path)
        port       (:app-port entry)
        live?      (if (:container entry)
                     (boolean (alive? entry))
                     (and (pos-int? port) (probe port)))
        url        (or (:url entry)
                       (when (:route entry)
                         (lifecycle/app-url (:project-name entry) (:session-name entry))))
        booting?   (and (= :booting (state/entry-phase entry)) (alive? entry))
        pending    (app-state-fn instance-id)
        pending-kw (cond (map? pending)     (:state pending)
                         (keyword? pending) pending)]
    (cond
      live?      {:state :running :url url}
      pending-kw {:state pending-kw :error-msg (when (map? pending) (:error-msg pending))}
      booting?   {:state :starting}
      :else      {:state :down})))

(defn- entry-alive?
  "Whether what registry entry `e` names runs: its session's container (`state/container-alive?`),
   or the bring-up its placeholder names (`state/boot-live?`)."
  [e]
  (if (:container e) (state/container-alive? e) (state/boot-live? e)))

(defn- coords
  "The session's worktree and the runtime it is on — or, while it is down, the one it comes up on:
   that of `ws-id`, the workstream holding it, else its own. Every read and write of a session's
   dev state here goes through this, so a start, the probe after it and the state the board shows
   all name the runtime the start used."
  [project session ws-id]
  (lifecycle/session-coords session (cond-> {:project project}
                                      ws-id (assoc :runtime-key ws-id))))

(defn ^{:malli/schema [:=> [:cat :project/id [:maybe :string] :any [:? :map]] :map]}
  session-dev-state
  "Derived dev-resource state for one session of `project`, held by workstream `ws-id`. The
   3-arity reads the live registry; the 4-arity reuses a pre-read registry so batch callers
   (a whole workstream's sessions) read the registry once, not per session.
   Resolves worktree path + the runtime it is on, or comes up on, via `coords`, then derives
   via dev-state-for, adding :warning, what its last start here warned of (`dev-action!`)."
  ([project ws-id session] (session-dev-state project ws-id session (state/read-registry)))
  ([project ws-id session registry]
   (let [{:keys [wt-path instance-id]} (coords project session ws-id)]
     (let [warning (get @warnings instance-id)]
       (cond-> (dev-state-for wt-path instance-id registry proc/tcp-open? entry-alive?
                              current-app-state)
         warning (assoc :warning warning))))))

(defn ^{:malli/schema [:=> [:cat :project/id :map] :map]}
  ws-session-dev-states
  "Map of session-name → derived dev-resource state for a workstream's sessions.
   Reads the registry once (not once per session) so a pane poll is O(1) registry
   IO + one probe per session."
  [project ws]
  (let [sessions (:sessions ws)]
    (if (empty? sessions)
      {}
      (let [registry (state/read-registry)]
        (into {} (for [{:keys [name]} sessions]
                   [name (session-dev-state project (:ws-id ws) name registry)]))))))

(defn- stop-session-blocking!
  "Down one session, note its end and clear its optimistic state. Blocking — callers own the
   thread."
  [project session opts instance-id]
  (lifecycle/down! session opts)
  (note-stopped! project session)
  (clear-app-state! instance-id))

(defn ^{:malli/schema [:=> [:cat :project/id :any] :any]}
  stop-session!
  "Bring ONE session down on a background thread, tracking optimistic state under
   its canonical instance-id and capturing a failure into it.

   The session-scoped teardown. `work/bring-down!` is the WORKSTREAM-scoped
   fan-out over the same `lifecycle/down!`: it downs every session its workstream
   owns, which is right for a closed workstream's leftovers and wrong for a
   single idle session whose siblings may be in use. Anything acting on one
   session belongs here."
  [project session]
  (let [{:keys [instance-id]} (coords project session nil)
        profile (engine/read-profile-for-session (name project) session)
        opts    (cond-> {:project project} profile (assoc :profile profile))]
    (set-app-state! instance-id :stopping)
    (future
      (try (stop-session-blocking! project session opts instance-id)
           (catch Exception e
             (set-app-state! instance-id :failed
                             (or (:error-msg (ex-data e)) (ex-message e))))))
    instance-id))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :keyword] :any]}
  dev-action!
  "Run a DEV-ENVIRONMENT lifecycle action for one session on a background
   thread, tracking optimistic state in app-states (keyed by the canonical
   instance-id). `start` reuses the session's persisted profile (so a :lite
   session doesn't get all services). `stop` brings it down. Once the act returns, that thread
   makes the workstream's selection refresh (`work/refresh-selected!`) before the pending mark
   clears. What the start warned of is kept with the session's state until the next action."
  [project ws-id session action]
  (let [{:keys [instance-id]} (coords project session ws-id)
        profile (engine/read-profile-for-session (name project) session)
        opts    (cond-> {:project project :runtime-key ws-id} profile (assoc :profile profile))
        pending (case action "start" :starting "stop" :stopping "restart" :restarting nil)]
    (when pending (set-app-state! instance-id pending))
    (swap! warnings dissoc instance-id)
    (future
      (let [warned (fn [r] (when-let [w (when (map? r) (:warning r))] (swap! warnings assoc instance-id w)) nil)
            failed (try
                     (case action
                       "start"
                       ;; Blocking: it returns once the session's services answer healthy, or throws.
                       (warned (lifecycle/up! session (assoc opts :wait true)))
                       "stop"
                       (do (lifecycle/down! session opts) (note-stopped! project session) nil)
                       "restart"
                       (warned (lifecycle/restart! session opts))
                       (do (println "[nido ui] unknown dev action:" action) nil))
                     (catch Exception e
                       [instance-id (or (:error-msg (ex-data e)) (ex-message e))]))]
        ;; The workstream's held row reads its sessions: refreshed once the act has returned and
        ;; before its pending mark clears, so a render made after that draws what it did.
        (try (work/refresh-selected! project ws-id)
             (catch Throwable t
               (println "[nido ui] refreshing" (str project "/" ws-id) "after a dev action failed:"
                        (ex-message t))))
        (if (= instance-id (first failed))
          (set-app-state! instance-id :failed (second failed))
          (do (clear-app-state! instance-id)
              (when failed (set-app-state! (first failed) :failed (second failed)))))))))
