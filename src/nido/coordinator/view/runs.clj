(ns nido.coordinator.view.runs
  "Pure data layer for the TUI runs screen: reads the runs the core holds, classifies them by
   state, formats display rows, computes ages. No charm dependencies — the TUI's update/view
   functions consume this. See spec §Run overview TUI surface."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.config :as config]
   [nido.platform.io :as io]))

(defn- core-run
  "A run as the core summarises it (`records/runs`), in the shape this view reads: its id,
   project, trigger, the payload it was fired with, when it was fired, and its `:state` — the
   core's run status, :starting, :running, :done, :failed or :cancelled."
  [{:keys [id run status]}]
  (cond-> {:id            id
           :project       (keyword (str (:project run)))
           :trigger       (keyword (str (:trigger run)))
           :state         (or status :failed)
           :event-payload (or (:payload run) {})}
    (:fired-at run) (assoc :fired-at (str (:fired-at run)))))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  read-all-runs
  "Every run the core holds, for every registered project, oldest fire first. A project the
   core cannot answer for contributes none."
  []
  (->> (keys (config/read-projects))
       (mapcat (fn [p] (try (records/runs p) (catch Exception _ []))))
       (map core-run)
       (sort-by (juxt #(str (:fired-at %)) :id))
       vec))

(defn ^{:malli/schema [:=> [:cat :map] :keyword]}
  classify
  "Categorize a run by state for the overview's grouped display:
   - :needs-attention — :failed (the user should look)
   - :in-flight       — :starting, :running (the core is working it)
   - :recent          — :done (terminal happy path)
   - :archive         — :cancelled and any other terminal/unknown"
  [{:keys [state]}]
  (cond
    (= :failed state)              :needs-attention
    (#{:starting :running} state)  :in-flight
    (= :done state)                :recent
    :else                          :archive))

(defn- last-state-at [run]
  (:fired-at run))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] :map]}
  grouped-runs
  "Partition a vector of Runs into display groups.
   - :needs-attention and :in-flight include all matching runs
   - :recent caps at 10, newest first
   Excludes the :archive bucket (not shown on the overview)."
  [all-runs]
  (let [by-cat  (group-by classify all-runs)
        recent  (->> (:recent by-cat [])
                     (sort-by last-state-at #(compare %2 %1))
                     (take 10)
                     vec)]
    {:needs-attention (vec (:needs-attention by-cat []))
     :in-flight       (vec (:in-flight by-cat []))
     :recent          recent}))

(defn- state-label
  "Display label for a state keyword. Long compound names like
   `awaiting-review` show only the first segment so the bracketed
   state column stays a compact, fixed-width column."
  [state]
  (first (str/split (name state) #"-")))

(def ^:private subject-title-max 40)

(defn- truncate
  "Trim s to n chars, appending an ellipsis when it was longer."
  [s n]
  (if (> (count s) n)
    (str (subs s 0 n) "…")
    s))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  run-subject
  "A recognizable label for a run: `BR-#### · <title>` when the event-payload
   carries both, the title alone when there's no BR id, else the run-id (for
   legacy payloads that predate the :id/:title fields). Long titles truncate."
  [{:keys [id event-payload]}]
  (let [br    (:id event-payload)
        title (some-> (:title event-payload) str (truncate subject-title-max))]
    (cond
      (and br title) (str br " · " title)
      title          title
      :else          id)))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  format-row
  "Display string for a single Run: `[state-padded] project · trigger · subject`.
   Subject is a recognizable `BR-#### · title` label (see run-subject)."
  [{:keys [state project trigger] :as run}]
  (format "[%-15s] %s · %s · %s"
          (state-label state)
          (name project)
          (name trigger)
          (run-subject run)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :string]}
  format-age
  "Human-readable age string for an ISO-8601 timestamp relative to now.
   Buckets: just now (<10s), Ns ago, Nm ago, Nh ago, Nd ago."
  [iso-ts]
  (try
    (let [now     (java.time.Instant/parse (clock/now-iso))
          then    (java.time.Instant/parse iso-ts)
          seconds (.getSeconds (java.time.Duration/between then now))]
      (cond
        (< seconds 10)        "just now"
        (< seconds 60)        (str seconds "s ago")
        (< seconds 3600)      (str (quot seconds 60) "m ago")
        (< seconds 86400)     (str (quot seconds 3600) "h ago")
        :else                 (str (quot seconds 86400) "d ago")))
    (catch Exception _ "?")))

(def heartbeat-stale-after-seconds 5)

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  breaker-reason
  "Human-readable 'why' for an open breaker, from its breakers.edn entry.
   User-disabled → a deliberate pause (with the note); failure-tripped → the
   consecutive-failure count and when the last failure happened."
  [{:keys [disabled-by-user? note consecutive-failures last-failure-at]}]
  (if disabled-by-user?
    (str "paused by you" (when (seq note) (str " — " note)))
    (let [n (or consecutive-failures 0)]
      (str n " consecutive failure" (when (not= 1 n) "s")
           (when last-failure-at (str ", last " (format-age last-failure-at)))))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  read-alerts
  "Aggregate alert summary for the TUI status bar. Returns
   {:halted? :halt-source :halt-note
    :breakers <int total open>
    :breakers-paused <int user-disabled> :breakers-failing <int failure-tripped>
    :breaker-triggers [{:project :trigger :disabled? :reason} …]}."
  []
  (let [halt-info (halt/read-halt-info)
        detail    (mapv (fn [{:keys [project trigger info]}]
                          {:project   project
                           :trigger   trigger
                           :disabled? (boolean (:disabled-by-user? info))
                           :reason    (breaker-reason info)})
                        (breakers/tripped-triggers))]
    {:halted?          (boolean halt-info)
     :halt-source      (:source halt-info)
     :halt-note        (:note halt-info)
     :breakers         (count detail)
     :breakers-paused  (count (filter :disabled? detail))
     :breakers-failing (count (remove :disabled? detail))
     :breaker-triggers detail}))

(defn- read-coordinator-status*
  "Reachability core: reads ~/.nido/coordinator/status.edn and stamps
   `:reachable?` based on heartbeat freshness. Caller layers alerts on top."
  []
  (let [p (cstate/status-path)
        absent {:status :unreachable :reachable? false :heartbeat-at nil :slots-in-use 0}]
    (if-not (fs/exists? p)
      absent
      (try
        (let [s (io/read-edn p)
              hb (:heartbeat-at s)
              fresh? (and hb
                          (try
                            (let [now  (java.time.Instant/parse (clock/now-iso))
                                  then (java.time.Instant/parse hb)
                                  age  (.getSeconds (java.time.Duration/between then now))]
                              (<= age heartbeat-stale-after-seconds))
                            (catch Exception _ false)))]
          (-> s
              (assoc :reachable? (boolean fresh?))
              (cond-> (not fresh?) (assoc :status :unreachable))))
        (catch Exception _ absent)))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  read-coordinator-status
  "Read ~/.nido/coordinator/status.edn and decide reachability.
   Returns:
     {:status <kw or :unreachable> :slots-in-use <int>
      :heartbeat-at <iso or nil> :reachable? <bool>
      :alerts {:halted? <bool> :halt-source <kw or nil> :halt-note <str> :breakers <int>}}"
  []
  (-> (read-coordinator-status*)
      (assoc :alerts (read-alerts))))
