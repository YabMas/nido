(ns nido.coordinator.control
  "Daemon control, as a surface may ask for it: is the coordinator healthy, will this envelope
   run, pause it, resume it, clear a breaker, fire or discard what a breaker held back.

   The work plane's SECOND facade, and it exists because the first one is about the wrong
   subject. `nido.coordinator.work` is the vocabulary of workstreams, tickets and runs; nothing
   in it wants to know about a pid file or a service's container. Pushing halt and breakers through it
   to satisfy a dependency rule would have made `work` answer two unrelated questions, which is
   how a facade becomes a junk drawer.

   So: two facades over the work plane, one per question a surface actually asks. Surfaces reach
   these and not the strata beneath them; `Tasks` and `Boot` are composition roots and reach the
   daemon directly, because starting a clutch's containers is not a thing a facade should have an
   opinion about.

   The pure/impure split is deliberate and predates this namespace — it came from
   `nido.ui.health`, whose two derivations were coordinator semantics wearing a UI namespace: a
   `daemon-health` that ranks 'is anything wrong anywhere', and a `queue-blocker` that answers
   the different question 'will THIS envelope run'. Both belong to whoever owns the daemon's
   state files, which is here. The dashboard renders what they return."
  (:require
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.daemon.held-fires :as held]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.source.queue :as queue]
   [nido.platform.io :as io]))

;; ── the latest landing ─────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat] [:map [:none :boolean]]]}
  latest-landing
  "No surface waits on a landing's restart: the core pays the upgrade its landings owe by itself
   (`nido.core.landing/upgrade-due`), so there is nothing to show here."
  []
  {:none true})

;; ── health: the rail dot, and the different question underneath it ───────────

(defn ^{:malli/schema [:=> [:cat :map] :DaemonHealth]}
  daemon-health
  "Pure: derive the rail dot state from extracted inputs.
   :halted (kill switch) > :breaker (any open) > :up (alive + running) > :down.

   This is a SEVERITY ladder for one colored dot — 'is anything wrong anywhere'.
   It deliberately ranks :breaker above :up, so a single tripped trigger outranks
   an otherwise healthy daemon. Do NOT read it as a liveness predicate: use
   `queue-blocker` to ask whether a given envelope will actually be processed."
  [{:keys [alive? halted? breaker-count status]}]
  {:state (cond
            halted?                                       :halted
            (pos? (or breaker-count 0))                   :breaker
            (and alive? (= :running (:status status)))    :up
            :else                                         :down)
   :heartbeat-at (:heartbeat-at status)})

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :keyword]]}
  queue-blocker
  "Pure: why a queued envelope targeted at one trigger would NOT be processed,
   or nil when it will. The counterpart to `daemon-health` — same files, a
   different question ('will THIS run' vs 'is anything wrong anywhere'), so a
   caller never has to read the dot's severity ladder as a go/no-go.

   Mirrors what the daemon's tick actually gates on, in the order it hits them: a
   dead process stops everything (nothing consults halt or breakers), a
   live-but-halted daemon skips the drain entirely, and a routed envelope is
   finally dropped when ITS OWN trigger's breaker is open. A breaker on any OTHER
   trigger is irrelevant here — that is the distinction the rail dot cannot make."
  [{:keys [alive? halted? status trigger-tripped?]}]
  (cond
    (not alive?)                     :daemon-down
    halted?                          :halted
    (not= :running (:status status)) :daemon-down
    trigger-tripped?                 :breaker))

(defn- read-edn-safe [path]
  (try (io/read-edn path) (catch Throwable _ nil)))

(defn- intake-pid
  "The intake host's pid as its last heartbeat names it, while that process lives; nil else."
  []
  (let [pid (:pid (read-edn-safe (cstate/status-path)))
        h   (when (int? pid) (java.lang.ProcessHandle/of pid))]
    (when (and h (.isPresent h) (.isAlive ^java.lang.ProcessHandle (.get h))) pid)))

(defn ^{:malli/schema [:=> [:cat] :DaemonHealth]}
  read-daemon-health
  "Impure: read the coordinator status/halt/breaker files and derive health."
  []
  (daemon-health
   {:alive?        (boolean (intake-pid))
    :halted?       (halt/halted?)
    ;; Only AUTO-tripped breakers (real failures) light the dot — a deliberate
    ;; user-pause is a normal operational state, not a fault.
    :breaker-count (count (breakers/auto-tripped-triggers))
    :status        (read-edn-safe (cstate/status-path))}))

(defn ^{:malli/schema [:=> [:cat :project/id :keyword] [:maybe :keyword]]}
  read-queue-blocker
  "Impure: read the coordinator files and derive what, if anything, blocks a
   queued envelope for `project`/`trigger`. nil means it will run."
  [project trigger]
  (queue-blocker
   {:alive?           (boolean (intake-pid))
    :halted?          (halt/halted?)
    :status           (read-edn-safe (cstate/status-path))
    ;; Unlike the dot, a user-disabled trigger DOES block the envelope, so this
    ;; asks breakers/tripped? (auto OR manual) rather than auto-tripped-triggers.
    :trigger-tripped? (boolean (breakers/tripped? project trigger))}))

;; ── the levers ───────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat] [:maybe :int]]}
  coordinator-pid
  "The live intake host's pid, or nil when none runs — a heartbeat left by one that died answers
   nil, not the dead pid. What a host reading needs to find nido's own process among the others."
  []
  (intake-pid))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  halted?
  "True iff the coordinator is paused."
  []
  (halt/halted?))

(defn ^{:malli/schema [:=> [:cat] [:maybe :map]]}
  halt-info
  "Why and when the coordinator was paused, or nil when it is running.
   Named for the question rather than for the file it reads."
  []
  (halt/read-halt-info))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  halt!
  "Pause the coordinator. `info` carries :source (:user | :auto) and an optional
   :reason / :note; the timestamp is stamped for you."
  [info]
  (halt/halt! info))

(defn ^{:malli/schema [:=> [:cat] :any]}
  resume!
  "Un-pause the coordinator. Idempotent."
  []
  (halt/resume!))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  tripped-triggers
  "Every open breaker as {:project :trigger :info} — auto-tripped OR user-disabled,
   which is the set the daemon skips."
  []
  (breakers/tripped-triggers))

(defn ^{:malli/schema [:=> [:cat :project/id :keyword] :any]}
  clear-breaker!
  "Clear one (project, trigger)'s automatic trip — its failure count and the trip
   it caused. A person's pause, and its note, are left as they are: clearing a
   trip is a repair, and a pause is a decision only `resume-trigger!` undoes."
  [project trigger]
  (breakers/record-success! project trigger))

(defn ^{:malli/schema [:=> [:cat :project/id :keyword] :any]}
  resume-trigger!
  "Undo a person's pause on one (project, trigger), and any trip with it — the
   explicit act a surface offers only for a trigger a person paused."
  [project trigger]
  (breakers/enable! project trigger))

;; ── triggers and firing ──────────────────────────────────────────────────────
;;
;; Trigger config and firing live HERE rather than in `work`, and the dashboard's own routing
;; said so first: `/ops/halt`, `/ops/resume`, `/ops/breakers/…/clear` and `/ops/fire` were
;; already one family of "ambient ops levers". Firing an envelope at a trigger is something you
;; do to the daemon, not something you do to a workstream.

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :Trigger]]}
  triggers-for
  "Every trigger configured for `project`. Unfiltered — a caller that wants only the manual ones
   says so, because the TUI's fire picker and the dashboard's fire form disagree about that."
  [project]
  (triggers/load-for-project project))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :keyword]]}
  trigger-placeholders
  "The placeholder keys in a trigger's payload template — the fields a fire form has to collect."
  [payload]
  (triggers/placeholder-keys payload))

(defn ^{:malli/schema [:=> [:cat :project/id :keyword :map [:? :string]] :any]}
  fire!
  "Queue an envelope at `project`/`trigger` with `payload`.

   Takes the three things a caller HAS rather than the envelope map they would otherwise each
   build: three call sites were spelling `{:target {:project … :trigger …} :payload …}` by hand,
   which is the queue's wire shape leaking into two surfaces.

   With a `key`, the fire is idempotent: it answers `{:queued path}` the first time and
   `{:already-queued key}` every time after, however long after — the key stays taken once the
   envelope is drained. A caller that must fire once per something keys the fire by it."
  ([project trigger payload]
   (queue/enqueue! {:target {:project project :trigger trigger} :payload payload}))
  ([project trigger payload key]
   (queue/enqueue-keyed! key {:target {:project project :trigger trigger} :payload payload})))

;; ── held fires ───────────────────────────────────────────────────────────────
;;
;; A breaker is decided here, so what it held back is decided here too: a person fires or discards
;; each fire it held, and nothing fires on its own when the breaker clears.

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  held-fires
  "Every fire a breaker held back that awaits a person's decision or its release — :held, and
   :firing until the intake host released it — oldest first, each with :breaker-open? saying
   whether its trigger's breaker is open now."
  []
  (mapv #(assoc % :breaker-open? (boolean (breakers/tripped? (:project %) (:trigger %))))
        (held/awaiting)))

(defn ^{:malli/schema [:=> [:cat :project/id :keyword :string] :map]}
  fire-held!
  "A person's Fire on the fire `trigger` of `project` held under `identity`. Refused — writing
   nothing, {:refused why} — on a record that is not :held, while the trigger's breaker is open,
   or when the trigger is no longer configured for its project; else the record, now :firing,
   for the intake host to release."
  [project trigger identity]
  (let [project (keyword (name project))
        trigger (keyword (name trigger))
        r       (held/record project trigger identity)]
    (cond
      (nil? r) {:refused "no fire is held under that identity"}
      (not= :held (:state r)) {:refused (str "the fire is " (name (:state r)) ", not awaiting a decision")}
      (breakers/tripped? project trigger)
      {:refused (str "the breaker of " (name project) "/" (name trigger)
                     " is open — clear or resume it first")}
      (not (triggers/find-by-name (triggers/load-for-project project) trigger))
      {:refused (str "no trigger " (name trigger) " is configured for " (name project) " any more")}
      :else (held/decide! project trigger identity :fire))))

(defn ^{:malli/schema [:=> [:cat :project/id :keyword :string] :map]}
  discard-held!
  "A person's Discard on the fire `trigger` of `project` held under `identity`: :discarded, never
   dispatched. Refused — writing nothing, {:refused why} — only on a record that is not :held."
  [project trigger identity]
  (held/decide! (keyword (name project)) (keyword (name trigger)) identity :discard))
