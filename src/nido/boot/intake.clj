(ns nido.boot.intake
  "The intake host: the supervised bb process that runs the sources and triggers and turns each
   arrival into core commands.

   HIDES which sources and triggers run, their limits and breakers, and how an arrival becomes
   commands. A fire whose trigger spawns opens a unit in the core, which provisions its session
   and starts the trigger's skill as the unit's first turn; a queue-mode fire pens a workstream for
   the person and opens nothing; a fire its trigger's breaker holds back is stored for a person to
   fire or discard, and released by the host once fired; a merge or a ticket's terminal status settles the workstream in
   the core; a GitHub or Notion page event is handed to its project's Lane consumers. It reads no
   external system on a timer — its sources do, inside their adapters — and writes no
   coordination state of its own.

   The sources are push-shaped: each instance is started on deliver! and delivers when it decides
   to — a polling adapter on a thread of its own — so the host never calls into one to make it
   observe anything. One loop, one second apart: start and stop the instances the triggers want,
   dispatch what the queue holds, then the throttled passes. A pass that waits on the network runs
   on its own thread, one at a time."
  (:refer-clojure :exclude [run!])
  (:require
   [babashka.fs :as fs]
   [clojure.set :as set]
   [clojure.string :as str]
   [nido.boot.attention :as attention]
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.daemon.collector :as collector]
   [nido.coordinator.daemon.held-fires :as held]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.daemon.heartbeat :as heartbeat]
   [nido.coordinator.lane.github-issue-intake :as github-issue-intake]
   [nido.coordinator.lane.github-merge :as github-merge]
   [nido.coordinator.lane.notion-sync :as notion-sync]
   [nido.coordinator.lane.reaction-retry :as retry]
   [nido.coordinator.lane.titles :as titles]
   [nido.coordinator.record.loop-import :as loop-import]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.tickets :as tickets]
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.drain :as drain-source]
   [nido.coordinator.source.events :as events]
   [nido.coordinator.source.github :as github-source]
   [nido.coordinator.source.improvement :as improvement-source]
   [nido.coordinator.source.notion :as nsource]
   [nido.coordinator.source.notion-pages :as notion-pages-source]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.review-queue-nightly :as review-queue-nightly-source]
   [nido.coordinator.source.slack :as slack-source]
   [nido.coordinator.source.slack-events :as slack-events-source]
   [nido.coordinator.source.start-failures :as start-failures-source]
   [nido.coordinator.source.sweep :as sweep-source]
   [nido.coordinator.work :as work]
   [nido.coordinator.work.core :as wcore]
   [nido.github.config :as gh-config]
   [nido.notion.views :as views]
   [nido.platform.desk :as desk]
   [nido.platform.io :as io]
   [nido.platform.project :as project]
   [nido.review.reconcile :as review-reconcile]
   [nido.review.tree :as review-tree]
   [nido.session.engine :as engine]
   [nido.session.reclaim :as reclaim]))

(def ^:private defaults
  {:poll-ms                 1000
   ;; Orphaned per-session state dirs older than the grace window are reclaimed hourly: a
   ;; session's state dir exists for its whole boot before its registry entry does.
   :reclaim-interval-ms     (* 60 60 1000)
   :reclaim-min-age-ms      (* 60 60 1000)
   :review-settle-interval-ms (* 60 60 1000)
   ;; Un-promoted inbox entries are dropped after three days.
   :inbox-expiry-ms         (* 3 24 60 60 1000)
   :inbox-sweep-interval-ms (* 30 60 1000)
   :titles-interval-ms      (* 5 60 1000)
   :attention-interval-ms   15000
   :drain-wakes-interval-ms 60000})

(defn- warn [& parts]
  (binding [*out* *err*] (println (apply str "nido intake: " parts))))

(defn- registered-projects []
  (mapv keyword (keys (project/list-projects))))

(defn- load-all-triggers []
  (into {} (map (fn [p] [p (triggers/load-for-project p)])) (registered-projects)))

;; ── a fire, as core commands ─────────────────────────────────────────────────

;; ── the retry rule's reactions ───────────────────────────────────────────────

(defn- owner-ended?
  "Whether owner workstream `ws-id` is closed or a person deactivated it — their word that
   nothing more is owed there, which settles a reaction it owns."
  [project ws-id]
  (let [w (ws/read-ws project ws-id)]
    (boolean (or (nil? w) (:closed? (wcore/state project ws-id)) (ws/closure w)
                 (= :deactivated (ws/activation w))))))

(defn- answer-superseded!
  "Answer, as nido, every blocker superseded record `r` asked and left standing unanswered — the
   ones it kept, and one a stop wrote before its seq was kept, found by the record's ask key: no
   person's act and no grants, its words naming the newer identity that took the reaction over."
  [r]
  (let [project (keyword (:project r))
        owner   (:owner r)]
    (when owner
      (let [asked    (retry/caused-seqs (dissoc r :lineage) (ws/entries-of project owner :blocker) [])
            answered (set (map :blocker-seq (ws/entries-of project owner :blocker-answered)))]
        (doseq [b (sort asked) :when (not (answered b))]
          (ws/append-entry! project owner {:kind :blocker-answered}
                            (pr-str {:format :blocker-answered :blocker-seq b :by :nido
                                     :summary (str "A newer change to the item (" (:superseded-by r)
                                                   ") took this reaction over; this question no longer"
                                                   " stands.")})))))))

(defn- reaction-of [{:keys [project trigger payload event-id]} p]
  {:project project :trigger (:name trigger) :identity event-id
   :ref (:id (work/external-ref payload)) :payload payload :skill (:skill trigger) :policy p})

(defn- arm-reaction!
  "Arm the reaction an opted-in fire just opened."
  [{:keys [trigger event-id] :as routed} target owner]
  (when-let [p (and event-id (retry/policy (:retry trigger)))]
    (retry/arm! (assoc (reaction-of routed p) :target target :owner owner))))

(defn- arrival
  "What an opted-in fire `routed` is to the retry rule, told apart before any first-fire guard:
   :replay — its identity already holds a retry record, so it starts nothing; :newer — its item's
   older reaction under the same trigger is :pending or :exhausted, so it takes that reaction
   over; nil — a first fire, or a trigger that does not opt in."
  [{:keys [project trigger payload event-id]}]
  (when (and event-id (retry/policy (:retry trigger)))
    (cond
      (retry/record project (:name trigger) event-id) :replay
      (seq (retry/older project (:name trigger) (:id (work/external-ref payload)) event-id)) :newer)))

(defn- hold-fire!
  "Store `routed`, a first fire its trigger's breaker holds back, for a person to decide. Answers
   :held — whether this dispatch wrote the record or an earlier one had."
  [{:keys [project trigger payload event-id]} label]
  (if (str/blank? (str event-id))
    ;; Unreachable from the queue, which stamps every envelope with its identity; a fire with
    ;; none could not be keyed, held or released under one.
    (warn "trigger breaker open — no identity to hold " label " by; skipping")
    (let [answer (held/hold! {:project project :trigger (:name trigger) :identity event-id
                              :ref (:id (work/external-ref payload)) :payload payload})]
      (println "nido intake:" label "breaker open —"
               (if (= :held answer) "held for a person to fire or discard" "already held")
               event-id)))
  :held)

(defn- route-fire!
  "One routed fire. An identity the held-fires store already records starts nothing and stores
   nothing — unless this is the intake host's release of it (`:release?`, `held-pass!`). Then,
   before the breaker or any first-fire guard: for a trigger that opts into retry, a replay
   starts nothing (`arrival`); a fire whose reaction already exists (`work/own-reaction`) has the
   rest of its dispatch completed — its outcome answered, its retry armed. Any other fire
   supersedes its item's held fires under the trigger, and a newer identity takes its item's
   older retry over. Otherwise: held for a person when its breaker is open — answering :held —
   said when it is a dry run, penned when its trigger queues, skipped when its ticket is
   settled, else started in the core — as a run when its trigger is a `:run?` one, as a
   workstream's unit otherwise."
  [routed & [{:keys [release?]}]]
  (let [tname (-> routed :trigger :name)
        label (str (name (:project routed)) "/" (name tname))
        start! (fn []
                 (if (-> routed :trigger :run?)
                   (let [{:keys [result run-id]} (work/start-reaction! routed)]
                     (println "nido intake:" label "run" (name result) (or (-> routed :payload :id) ""))
                     (when (= :opened result)
                       (arm-reaction! routed {:kind :run :run-id run-id :turn (str run-id " first")}
                                      (some->> (work/external-ref (:payload routed))
                                               ((fn [r] (ws/find-by-ref (:project routed) (:adapter r) (:id r))))
                                               :id))))
                   (let [{:keys [result ws-id unit]} (work/open-reaction! routed)]
                     (when (#{:opened :running} result)
                       (println "nido intake:" label (name result) (or (-> routed :payload :id) "")))
                     (when (= :opened result)
                       (arm-reaction! routed {:kind :unit :ws-id ws-id :unit unit :turn (str unit " first")}
                                      ws-id)))))]
    (cond
      (:error routed) (warn "dropping envelope — " (pr-str routed))
      ;; A held fire's envelope dispatched again — whatever its record's state, breaker open or
      ;; not. The one fire that passes is the release of a record a person chose to fire.
      (and (not release?) (:event-id routed) (held/record (:project routed) tname (:event-id routed)))
      (println "nido intake:" label "held fire — starts nothing" (:event-id routed))
      ;; Sorted before the breaker too: a newer change it dropped would leave the older retry to
      ;; be attempted after it. Taken over, the newer attempt is what the breaker holds back.
      (= :replay (arrival routed)) (println "nido intake:" label "repeat — starts nothing" (:event-id routed))
      ;; The fire already produced its reaction — found by its target and identity — and a stop
      ;; came before the rest of its dispatch: completed, past every first-fire guard, which would
      ;; read its own reaction as another one underway.
      (work/own-reaction routed)
      (do (println "nido intake:" label "replay — completing its dispatch" (:event-id routed)) (start!))
      :else
      (do
        ;; A later change to the item, read before the breaker: the operator is offered at most
        ;; one fire per item and trigger, and an older one is never released after a newer.
        (when-let [eid (:event-id routed)]
          (held/supersede! (:project routed) tname (:id (work/external-ref (:payload routed))) eid))
        (cond
          (= :newer (arrival routed))
          (do (retry/supersede! (reaction-of routed (retry/policy (-> routed :trigger :retry))))
              (println "nido intake:" label "newer change takes over its retry" (:event-id routed)))
          ;; A dry run's fire is only ever said, held or not.
          (and (breakers/tripped? (:project routed) tname) (-> routed :trigger :dry-run?))
          (warn "trigger breaker open — dry run, skipping " label)
          (breakers/tripped? (:project routed) tname) (hold-fire! routed label)
          (-> routed :trigger :dry-run?) (println "nido intake: dry run —" label "would fire")
          (= :queue (-> routed :trigger :intake)) (work/enqueue-inbox! routed)
          (and (= :triage-bug (-> routed :trigger :skill))
               (some->> (-> routed :payload :id) (tickets/gate-decision (:project routed)) (not= :spawn)))
          (println "nido intake: triage gate skip —" label (-> routed :payload :id))
          :else (start!))))))

(defn- trigger-of [triggers-by-project project tname]
  (some #(when (= (name tname) (name (:name %))) %) (get triggers-by-project (keyword project))))

(defn- reaction-settled?
  "Whether reaction `r`, idle as `reading` read it, is settled: its skill's settled? over the
   owner's ledger with the rule's own entries left out, or — no predicate registered — its last
   turn did not end :failed."
  [r reading]
  (if-let [pred (retry/settled-fn (:skill r))]
    (let [of (fn [kind] (when (:owner r) (ws/entries-of (:project r) (:owner r) kind)))]
      (boolean (pred (keyword (:project r)) (:payload r)
                     (retry/caused-seqs r (of :blocker) (of :blocker-answered)))))
    (not= :failed (:outcome reading))))

(defn- keep-blocker!
  "Append blocker `body` on `owner` for record `r` and keep its seq — or, where a blocker of the
   same ask (`:retry :key`) already stands there, unkept by a pass a stop cut short, keep that
   one's seq instead of asking twice."
  [r project owner body]
  (let [k   (get-in body [:retry :key])
        old (some #(when (= k (get-in % [:retry :key])) (:seq %)) (ws/entries-of project owner :blocker))]
    (retry/blocker-kept! r (or old (ws/append-entry! project owner {:kind :blocker} (pr-str body))))))

(defn- unsettled-now?
  "Read again, just before acting for reaction `r`: true while it is idle and unsettled; false
   while a turn runs or an ask is open on it — it waits — and, settled meanwhile, it is settled
   and false."
  [r]
  (let [reading (work/reaction-reading (keyword (:project r)) (:target r))]
    (cond
      (not (:idle? reading)) false
      (reaction-settled? r reading) (do (retry/settle! r) false)
      :else true)))

(defn- ask-exhausted!
  "Put an exhausted reaction to the person, once it is read again idle and unsettled: a :blocker on
   its owner — held from arming, or for a run reaction with none the workstream its payload's ref
   names or a new one — whose seq the record keeps. A closed or deactivated owner settles it
   instead; a never-activated one is activated by nido first."
  [r]
  (when (unsettled-now? r)
    (let [project (keyword (:project r))
          owner   (or (:owner r)
                      (:id (work/ensure-workstream! project (:payload r)
                                                    {:fired-by (work/fire-key "retry-owner" project (:trigger r)
                                                                              {:event-id (:identity r)} nil)})))]
      (if (owner-ended? project owner)
        (retry/settle! r)
        (let [body (retry/exhausted! r owner)]
          (when (nil? (ws/activation (ws/read-ws project owner)))
            (ws/append-entry! project owner {:kind :activated} (pr-str {:format :activated :by :nido})))
          (keep-blocker! (retry/record project (:trigger r) (:identity r)) project owner body))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  retry-pass!
  "One pass of the retry rule beside dispatch: hear how each awaited reaction ended, put each
   exhausted one to the person, read the person's answers to the blockers it kept, and dispatch
   each attempt now due — through the trigger's breaker, not the triage gate, admitted only while
   its reaction is idle and unsettled and its trigger is no dry run. An attempt held back waits
   and is not counted. A reaction
   whose owner closed or was deactivated is settled, neither attempted nor asked. A superseded
   record's kept blocker still unanswered is answered, as nido."
  [triggers-by-project]
  (retry/heal!)
  (doseq [r (retry/records)]
    (try
      (let [project (keyword (:project r))]
        (cond
          (and (= :superseded (:state r)) (not (:stale-answered? r)))
          (do (answer-superseded! r) (retry/stale-answered! r))

          (and (#{:pending :exhausted} (:state r)) (:owner r) (owner-ended? project (:owner r)))
          (retry/settle! r)

          (and (= :pending (:state r)) (:awaiting? r))
          (let [reading (work/reaction-reading project (:target r))]
            (when (:idle? reading)
              (when (= :exhausted (retry/ended! r (if (reaction-settled? r reading) :settled :failed)
                                                (:outcome reading)))
                (ask-exhausted! (retry/record project (:trigger r) (:identity r))))))

          (and (= :pending (:state r)) (:at-cap? r))
          (ask-exhausted! r)

          ;; An ask owed and not yet kept — the record says which (:asking), whatever earlier
          ;; budgets' blockers and answers it holds — is asked, or found where a stop left it.
          (and (= :exhausted (:state r)) (:asking r))
          (ask-exhausted! r)

          (= :exhausted (:state r))
          (let [kept   (last (:blockers r))
                answer (some #(when (= kept (:blocker-seq %)) %)
                             (ws/entries-of project (:owner r) :blocker-answered))]
            (when answer
              (let [label (some-> (:label answer) str/trim)]
                (if (#{"Try again" "Let it be"} label)
                  (retry/answered! r label)
                  ;; Any other answer owes a restated ask, put as every ask is.
                  (do (retry/answered! r label)
                      (ask-exhausted! (retry/record project (:trigger r) (:identity r))))))))))
      (catch Throwable t
        (warn "retry of " (:trigger r) " / " (:identity r) " — " (ex-message t)))))
  (doseq [{:keys [record attempt]} (retry/due)]
    (try
      (let [project (keyword (:project record))
            trigger (trigger-of triggers-by-project project (:trigger record))
            reading (work/reaction-reading project (:target record))]
        (cond
          (nil? (retry/policy (:retry trigger))) nil          ; no longer opted in: waits
          (breakers/tripped? project (:name trigger)) nil
          ;; A dry run's fire is only ever said: its attempt waits, uncounted, as the breaker's does.
          (:dry-run? trigger) nil
          (not (:idle? reading)) nil
          (reaction-settled? record reading) (retry/settle! record)
          :else
          (let [routed {:project project :trigger trigger :payload (:payload record)
                        :event-id (:identity record) :attempt attempt
                        :refusals (retry/refusals record attempt)}
                {:keys [result target]} (work/attempt! routed (:target record)
                                                       #(retry/plan! record attempt (:refusals routed) %))]
            (println "nido intake: retry" (str (name project) "/" (:trigger record))
                     "attempt" attempt (name result) (or (:ref record) ""))
            (if (= :opened result)
              (retry/attempted! record attempt target)
              (retry/refused! record attempt)))))
      (catch Throwable t
        (warn "retry attempt of " (:trigger record) " / " (:identity record) " — " (ex-message t))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  held-pass!
  "One pass releasing what a person chose to fire: each :firing held record whose trigger is still
   configured and whose breaker is closed is dispatched as a first fire of its trigger under its
   original identity and payload — `route-fire!`, past the held-record check that answers its
   envelope dispatched again — and made :fired once that dispatch returned without the breaker
   holding it again. A release cut off part-way is dispatched again by the next pass, the core
   answering what it already committed under the fire's key. Nothing :held is dispatched."
  [triggers-by-project]
  (doseq [r (held/awaiting) :when (= :firing (:state r))]
    (try
      (let [project (keyword (name (:project r)))
            trigger (trigger-of triggers-by-project project (:trigger r))]
        ;; A trigger no longer configured, or open again since the person's Fire: it waits.
        (when (and trigger (not (breakers/tripped? project (:name trigger))))
          (let [routed {:project project :trigger trigger :payload (:payload r)
                        :priority (or (:priority (:payload r)) (:priority trigger) 0)
                        :session-profile (:session-profile trigger)
                        :uncapped? (boolean (:uncapped? trigger))
                        :event-id (:identity r)}]
            (println "nido intake: releasing held fire" (str (name project) "/" (name (:trigger r)))
                     (:identity r))
            (when-not (= :held (route-fire! routed {:release? true}))
              (held/fired! r)))))
      (catch Throwable t
        (warn "release of held fire " (:trigger r) " / " (:identity r) " — " (ex-message t))))))

(defn ^{:malli/schema [:=> [:cat :ProjectName] [:vector :map]]}
  linked-pages
  "The linked-pages reading the intake host hands the Notion adapters: for each open workstream of
   `project` carrying a Notion ref (`notion-sync/open-notion-workstreams`, open as its ledger
   says), the BR its ref names and the page id (`notion-sync/ref-page-id`, as notion-sync matches a
   report by), nil when the ref names only the BR."
  [project]
  (vec (distinct
        (for [w (notion-sync/open-notion-workstreams project)
              r (:external-refs w)
              :when (and (= :notion (:adapter r)) (:id r))]
          {:br (:id r) :page-id (notion-sync/ref-page-id r)}))))

(def ^:private core-settlement
  "How the Lane consumers read and settle a workstream: in the core."
  {:open?   (fn [project ws-id] (work/core-open? project ws-id))
   :merged! (fn [project ws-id] (work/core-merged! project ws-id "github"))
   :close!  (fn [project ws-id outcome]
              (work/core-resolve! project ws-id (if (= :done outcome) :done :drop) nil))})

;; ── the applied store ────────────────────────────────────────────────────────
;;
;; One guard for every Lane consumer against applying one event twice: a mark per consumer and
;; event id, committed once the consumer returned, kept under nido's home apart from the core, the
;; source queue and every adapter's state. Beside the mark, what a dispatch under that write key
;; must issue the same way again: how often a dispatch threw each refused core command, the units
;; or asks a core-settlement chose, and which outbound writes it made. Only the dispatch thread
;; writes it.

(defn- applied-dir [] (str (fs/path (cstate/coordinator-root) "applied")))

(defn- applied-path [write-key]
  (let [md (java.security.MessageDigest/getInstance "SHA-1")
        h  (apply str (map #(format "%02x" %) (.digest md (.getBytes (str write-key) "UTF-8"))))]
    (str (fs/path (applied-dir) (str h ".edn")))))

(defn- applied-read [write-key] (or (io/read-edn (applied-path write-key)) {:write-key write-key}))

(defn- applied-update! [write-key f & args]
  (fs/create-dirs (applied-dir))
  (io/write-edn! (applied-path write-key) (apply f (applied-read write-key) args)))

(defn- applied-store
  "The applied store's functions for one write key, as record-workstream's with-write-key takes
   them."
  [write-key]
  {:refusals (fn [k] (get-in (applied-read write-key) [:refusals k]))
   :refused! (fn [k] (applied-update! write-key update-in [:refusals k] (fnil inc 0)))
   :choice   (fn [target kind] (get-in (applied-read write-key) [:choices [target kind]]))
   :choose!  (fn [target kind ids] (applied-update! write-key assoc-in [:choices [target kind]] (vec ids)))
   :marked?  (fn [mark] (contains? (:marks (applied-read write-key)) mark))
   :mark!    (fn [mark] (applied-update! write-key update :marks (fnil conj #{}) mark))})

(defn- write-key
  "A consumer's identity for one event: its project's, so two projects watching one repository or
   page each apply it, and no source-config's, so two configs of one project apply it once. Every
   entry of the applied store — the mark, the refusal counts, the choices, the outbound marks — and
   every core command key a write under it issues derives from it. `event-id` is the envelope's own
   identity, its `:id` — what routing keys a trigger's fire by — never a field read inside it."
  [project consumer event-id]
  ;; An identity-less key would be one key for every event of the consumer: refused, not bound.
  (when (str/blank? (str event-id))
    (throw (ex-info (str "no envelope identity to key " (name consumer) " of " project " by")
                    {:project project :consumer consumer})))
  (str project "|" (name consumer) "|" event-id))

(defn ^{:malli/schema [:=> [:cat :ProjectName :keyword :string fn?] :any]}
  apply-once!
  "Run `project`'s Lane consumer `consumer` on event `event-id` once: not at all when the applied
   store holds its mark; else under its write key (record-workstream's with-write-key), the mark
   committed once it returns. One that throws, or is cut off, is run again whole by the next
   dispatch — its committed writes answered by the core with what they recorded."
  [project consumer event-id f]
  (let [k (write-key project consumer event-id)]
    (when-not (:applied? (applied-read k))
      (ws/with-write-key k (applied-store k) f)
      (applied-update! k assoc :applied? true))))

(defn- consume!
  "Hand a broadcast to the Lane consumers of its kind, for its project — every GitHub and Notion
   page event, whether or not a trigger also matches it — each through the applied store's guard
   (`apply-once!`), keyed by the project, the consumer and the event id without its source-config. No consumer
   keeps a rule of its own against a repeat."
  [{{:keys [type source-config payload]} :broadcast :as env}]
  (let [project (:project source-config)
        eid     (:id env)
        once    (fn [consumer f] (apply-once! project consumer eid f))]
    (case [type (:kind payload)]
      [:github "pr-merged"]
      (when-let [cfg (gh-config/load-config project)]
        (once :github-merge #(github-merge/on-merged! project cfg payload core-settlement)))

      [:github "merge-queue-step"]
      (once :github-merge-queue #(github-merge/on-queue-step! project payload))

      ([:github "issue-assigned"] [:github "issue-unassigned"])
      (once :github-issue-intake #(github-issue-intake/on-assignment! project (assoc payload :event-id eid)))

      [:notion-pages "page-changed"]
      (once :notion-sync
            #(notion-sync/on-page-changed! project (assoc payload :event-id eid)
                                           (notion-sync/load-config project) core-settlement))

      [:notion-view "page-status"]
      (once :notion-sync
            #(notion-sync/on-page-status! project (assoc payload :event-id eid)
                                          (notion-sync/load-config project) core-settlement))

      nil)))

(defn ^{:malli/schema [:=> [:cat :map :map] :any]}
  dispatch!
  "Route one drained envelope: a drain source's fire to lane-drain, which no trigger names; an
   envelope of the retired run machinery — a ship, a run to submit, a restore's continuation — is
   dropped with a word, since the core runs every turn; everything else is a source event for
   trigger matching, and — a GitHub or Notion page event — for its project's Lane consumers. A
   fire whose identity already holds a held record starts nothing and stores nothing; only
   `held-pass!` releases one."
  [env triggers-by-project]
  (cond
    (#{:ship :submit-run :execute-run :resume-turn} (:type env))
    (warn "dropping a " (name (:type env)) " envelope: the core runs turns now")

    ;; Under a write key of the fire's identity, as a Lane consumer runs: every workstream write
    ;; and core command the fire causes — the slice's create, its birth, the drain's
    ;; :slice-started, the unit it opens, a wake — is keyed from the fire, so a dispatch of it again
    ;; is answered with what the interrupted one committed rather than making a second slice.
    (= :drain (get-in env [:broadcast :type]))
    (let [payload (get-in env [:broadcast :payload])
          k       (write-key (:project payload) :drain (:id env))]
      (ws/with-write-key k (applied-store k) #(work/drain-fire! payload)))

    :else (do (consume! env)
              (doseq [routed (events/route env triggers-by-project)] (route-fire! routed)))))

(defn- refusal-of
  "What a thrown dispatch is kept as: the message of `t`, each cause beneath it and each exception
   suppressed into any of them — so a refusal the core gave, wrapped or aggregated on its way out
   of a consumer, is what intake status shows, not only the wrapper's words."
  [^Throwable t]
  (letfn [(msgs [^Throwable t]
            (when t
              (concat [(or (ex-message t) (str (class t)))]
                      (mapcat msgs (.getSuppressed t))
                      (msgs (.getCause t)))))]
    (str/join " ← " (distinct (msgs t)))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  dispatch-claims!
  "One dispatch pass: claim what the queue holds, then dispatch, whole and each on its own, every
   envelope claimed and not retired — claimed in this pass or earlier, by this host or one before
   it — retiring each only once its dispatch returned. One whose dispatch throws stays claimed,
   said with a word and counted beside its claim for intake status to list, and is dispatched
   again on the next pass; it stops no other. No order of
   dispatch is promised: every outcome an envelope produces is keyed by its identity, and a Lane
   consumer that settles an item changing more than once orders its changes itself."
  [triggers-by-project]
  (queue/drain!)
  (doseq [env (queue/claimed)]
    (try (dispatch! env triggers-by-project)
         (queue/retire! env)
         (catch Throwable t
           (warn "dispatch failed, left claimed — " (or (:id env) (:queue/claim env)) " — "
                 (refusal-of t))
           (try (queue/dispatch-threw! env (refusal-of t))
                (catch Throwable t2 (warn "thrown dispatch not recorded — " (ex-message t2))))))))

;; ── sources ──────────────────────────────────────────────────────────────────

(defonce ^:private !sources (atom {}))

(defn- instance-key [sc] (str (name (:type sc)) ":" (sources/config-hash sc)))

(defn- source-configs
  "The sources to run: every enabled trigger's registered source, each project's board views no
   trigger polls (their page snapshot is what the board reads), one drain census per project — a
   trigger's own before the default — and, for each project whose github.edn names a repo or
   whose notion-sync is on, its :github or :notion-pages adapter."
  [triggers-by-project]
  (let [trigger-sources (for [[p ts] triggers-by-project, t ts
                              :let [src (assoc (:source t) :project p)]
                              :when (and (not= :manual (:type src)) (not (false? (:enabled? t)))
                                         (sources/lookup (:type src)))]
                          src)
        ;; A view counts as polled only by an instance this host starts — the same sources as
        ;; `trigger-sources` — so a disabled trigger's view still gets its board poll.
        polled (into #{} (for [src trigger-sources :when (= :notion-view (:type src))]
                           [(:project src) (:view src)]))
        configs (distinct
                 (concat
                  trigger-sources
                  (for [p (keys triggers-by-project), v (sort (views/board-views p))
                        :when (not (polled [p v]))]
                    {:type :notion-view :view v :project p :poll (views/board-poll p)})
                  (when (sources/lookup :drain)
                    (for [p (keys triggers-by-project)] {:type :drain :project p :poll "2m"}))
                  (when (sources/lookup :github)
                    (for [p (keys triggers-by-project)
                          :let [c (try (gh-config/load-config p)
                                       (catch Throwable t (warn "github config for " p " — " (ex-message t))))]
                          :when (:repo c)]
                      {:type :github :project p :repo (:repo c) :poll (or (:poll c) "5m")}))
                  (when (sources/lookup :notion-pages)
                    (for [p (keys triggers-by-project)
                          :let [c (try (notion-sync/load-config p)
                                       (catch Throwable t (warn "notion-sync config for " p " — " (ex-message t))))]
                          :when c]
                      {:type :notion-pages :project p :poll (or (:poll c) "10m")}))))
        first-drain (into {} (comp (filter #(= :drain (:type %))) (map (juxt :project identity)))
                          (reverse configs))]
    (remove #(and (= :drain (:type %)) (not (identical? % (first-drain (:project %))))) configs)))

(defn- stop-source! [k]
  (when-let [{:keys [stop!]} (get @!sources k)] (try (stop!) (catch Exception _ nil)))
  (swap! !sources dissoc k))

(defn- reconcile-sources! [triggers-by-project]
  (let [want (into {} (map (juxt instance-key identity)) (source-configs triggers-by-project))]
    (doseq [k (set/difference (set (keys @!sources)) (set (keys want)))] (stop-source! k))
    (doseq [[k sc] want :when (not (contains? @!sources k))]
      ;; Push-shaped: an instance is handed deliver! and decides for itself when it delivers.
      ;; The host only ever starts and stops one.
      (let [handle ((:start! (sources/lookup (:type sc))) sc sources/emit-broadcast!)]
        (swap! !sources assoc k {:stop! (:stop! handle) :source-config sc})))))

;; ── throttled passes ─────────────────────────────────────────────────────────

(defonce ^:private !last (atom {}))
(defonce ^:private !background (atom {}))
(defonce ^:private !in-background? (atom false))

(defn- due? [k now-ms interval-ms]
  (let [last-ms (get @!last k)]
    (when (or (nil? last-ms) (>= (- now-ms last-ms) interval-ms))
      (swap! !last assoc k now-ms)
      true)))

(defn- off-the-loop
  "Run `f` on its own thread under `k` unless its last run is still going; in line when the loop is
   driven by a test. What it throws is said, never thrown into the loop."
  [k f]
  (let [run #(try (f) (catch Throwable t (warn (pr-str k) " threw — " (ex-message t))))]
    (if-not @!in-background?
      (run)
      (let [prior (get @!background k)]
        (when (or (nil? prior) (realized? prior))
          (swap! !background assoc k (future (run))))))))

(defn- hygiene! [now-ms]
  (when (due? :reclaim now-ms (:reclaim-interval-ms defaults))
    (let [{:keys [deleted]} (reclaim/reclaim-orphans! {:min-age-ms (:reclaim-min-age-ms defaults)
                                                       :now-ms now-ms})]
      (when (seq deleted)
        (println "nido intake: reclaimed" (count deleted) "orphan state dir(s):" (str/join ", " (map first deleted)))))
    ;; Before the reap: a tree is reaped once its loop's stream has ended, and a loop from before
    ;; streams has one only once it is imported.
    (try (loop-import/import-all! (cstate/runs-dir))
         (catch Exception e (println "nido intake: importing the old review loops failed:" (ex-message e))))
    (review-tree/reap-ended! (cstate/runs-dir))
    (reclaim/forget-dangling-everywhere!))
  (when (due? :settle-reviews now-ms (:review-settle-interval-ms defaults))
    (review-reconcile/settle-abandoned! {})
    (review-reconcile/end-dead-loops!))
  (when (due? :expire-inbox now-ms (:inbox-sweep-interval-ms defaults))
    (doseq [p (registered-projects)]
      (work/expire-stale! p (:inbox-expiry-ms defaults) now-ms)))
  (when (due? :drain-wakes now-ms (:drain-wakes-interval-ms defaults))
    (doseq [p (registered-projects)] (work/drain-wakes! p))))

(defonce ^:private !attention-seen (atom nil))

(defn- notify-attention!
  "Post a desktop notification for each ask, halt or tripped breaker that appeared since the last
   look."
  [now-ms]
  (when (due? :attention now-ms (:attention-interval-ms defaults))
    (let [current (attention/items {:gates (work/all-gates) :halt (halt/read-halt-info)
                                    :breakers (breakers/auto-tripped-triggers)
                                    :casualties (:casualties (work/owed-revivals))})]
      (doseq [n (attention/coalesce (attention/arrivals @!attention-seen current))]
        (desk/request! (assoc n :kind :notify)))
      (reset! !attention-seen (set (keys current))))))

(defn- heartbeat!
  "Write the host's heartbeat — its pid, whether it runs or is halted, and when — where the
   surfaces read the coordinator's liveness from."
  [halted?]
  (try (heartbeat/write! {:pid (.pid (java.lang.ProcessHandle/current))
                          :status (if halted? :halted :running)})
       (catch Throwable t (warn "heartbeat not written — " (ex-message t)))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  tick!
  "One pass of the loop: a dispatch pass, a retry pass and a held pass. A halt stops intake —
   every source instance is stopped, nothing is dispatched, no retry attempt is made and no held
   fire is released — and nothing else."
  []
  (let [now-ms (System/currentTimeMillis)
        tbp    (load-all-triggers)]
    (heartbeat! (boolean (halt/read-halt-info)))
    (off-the-loop :attention #(notify-attention! now-ms))
    ;; Halted, no instance observes anything; each catches up from its cursor once resumed.
    (when (halt/read-halt-info) (doseq [k (keys @!sources)] (stop-source! k)))
    (when-not (halt/read-halt-info)
      (reconcile-sources! tbp)
      (off-the-loop :dispatch #(do (dispatch-claims! tbp) (retry-pass! tbp) (held-pass! tbp)))
      (off-the-loop :titles #(when (due? :titles now-ms (:titles-interval-ms defaults))
                               (let [ps (registered-projects)]
                                 (doseq [p ps] (titles/refresh-project! p))
                                 (titles/write-tab-titles! ps))))
      (off-the-loop :hygiene #(hygiene! now-ms)))))

(defn- pg-service-clusters
  "Each cluster a :postgresql service `svc` can run on, as {home role}: shared — where it declares
   :mode :shared — whose clusters are clones of the template, so its `tmpl` role; and state, for
   every service, since a private mode puts it there and `session:isolate` overrides any session's
   service to :isolated — the template's role where it is cloned from it, else the service's own
   :db-user."
  [svc tmpl]
  (cond-> {"state" (if (:clone-from-template svc) tmpl (or (:db-user svc) "user"))}
    (= :shared (:mode svc)) (assoc "shared" tmpl)))

(defn- home-db-users
  "The role each cluster home's clusters are initialized with, for every cluster one project's
   session.edn can put there: templates — its template's :db-user; shared and state — its
   :postgresql services' (`pg-service-clusters`), the first service's where several are declared;
   test-pg — its :test-pg service's :db-user. A home the project can put no cluster in is absent;
   an undeclared :db-user is \"user\", the default each home's initdb takes."
  [sedn]
  (let [svcs (:services sedn)
        tmpl (or (get-in sedn [:templates :pg :db-user]) "user")
        test-pg (first (filter #(= :test-pg (:type %)) svcs))]
    (cond-> (apply merge-with (fn [a _] a) {}
                   (for [svc svcs :when (= :postgresql (:type svc))] (pg-service-clusters svc tmpl)))
      (get-in sedn [:templates :pg]) (assoc "templates" tmpl)
      test-pg (assoc "test-pg" (or (:db-user test-pg) "user")))))

(defn- declared-db-users
  "Each project's {home :db-user} (`home-db-users`), as [project homes] pairs in project-name
   order; a project whose session.edn does not read is left out."
  []
  (for [p (sort (map name (keys (project/list-projects))))
        :let [sedn (try (engine/read-session-edn p) (catch Exception _ nil))]
        :when sedn]
    [p (home-db-users sedn)]))

(defn- cluster-db-users
  "The :db-user the collector logs in to each cluster home's clusters as — one login per home —
   from `declared` ([project homes] pairs in name order): the first project by name that
   declares a cluster in the home; a home no project declares a cluster in gets \"user\", the
   default every home's initdb takes."
  ([] (cluster-db-users (declared-db-users)))
  ([declared]
   (merge (zipmap ["state" "shared" "templates" "test-pg"] (repeat "user"))
          (apply merge-with (fn [a _] a) {} (map second declared)))))

(defn- db-user-conflicts
  "Each cluster home whose projects in `declared` declare more than one :db-user, as {:home :login
   :by} — the login the collector uses there (`cluster-db-users`), and {db-user [project …]} — in
   home order. One login per home cannot reach both: a cluster that refuses it goes unmeasured."
  [declared]
  (let [login (cluster-db-users declared)]
    (for [home ["state" "shared" "templates" "test-pg"]
          :let [by (reduce (fn [m [p homes]] (if-let [u (get homes home)] (update m u (fnil conj []) p) m))
                           (sorted-map) declared)]
          :when (< 1 (count by))]
      {:home home :login (login home) :by by})))

(defn- warn-db-user-conflicts!
  "Warn, once at start, of each cluster home whose projects declare different :db-users, naming
   the login the collector uses there and the projects whose clusters may refuse it."
  [declared]
  (doseq [{:keys [home login by]} (db-user-conflicts declared)]
    (warn "cluster home " home " — projects declare different :db-users ("
          (str/join "; " (for [[u ps] by] (str u ": " (str/join ", " ps))))
          "); the collector logs in to every cluster there as " login
          ", so a cluster of " (str/join ", " (mapcat val (dissoc by login)))
          " that refuses it is not measured")))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run!
  "Run the intake host until the process ends: register the source plugins, warn of any cluster
   home whose projects declare different :db-users (`db-user-conflicts`), start the collector
   (`nido.coordinator.daemon.collector/start!`) on threads of its own, then tick every `:poll-ms`."
  [& {:keys [poll-ms] :or {poll-ms (:poll-ms defaults)}}]
  (cstate/ensure-dirs!)
  (println "nido intake: starting (poll" poll-ms "ms)")
  ;; The :github adapter reads a landing PR's merge queue; which PRs are landing is the core's
  ;; :merge grant and the ledger's :submitted, neither of which a source reaches, so it is handed in.
  (github-source/register! {:landings (fn [project repo]
                                        (github-merge/landing-prs project repo
                                                                  (fn [p ws-id] (work/core-landing? p ws-id))))})
  ;; Likewise the Notion adapters read which pages are linked — nido's own records — from a
  ;; reading handed in, not from the ledger.
  (nsource/register! {:linked linked-pages})
  (notion-pages-source/register! {:linked linked-pages})
  (doseq [register! [slack-source/register! slack-events-source/register!
                     improvement-source/register! sweep-source/register!
                     review-queue-nightly-source/register! start-failures-source/register!
                     drain-source/register!]]
    (register!))
  ;; Measurement runs beside the loop on threads of its own: nothing in tick! or the halt stops it.
  (let [declared (declared-db-users)
        _ (warn-db-user-conflicts! declared)
        stop-collector! (collector/start! {:db-user-by-home (cluster-db-users declared)})]
    (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop-collector!)))
  (retry/register-settled! :triage-bug work/triage-settled?)
  (.addShutdownHook (Runtime/getRuntime) (Thread. #(doseq [k (keys @!sources)] (stop-source! k))))
  (reset! !in-background? true)
  (loop []
    (try (tick!) (catch Throwable t (warn "tick failed — " (ex-message t))))
    (Thread/sleep (long poll-ms))
    (recur)))
