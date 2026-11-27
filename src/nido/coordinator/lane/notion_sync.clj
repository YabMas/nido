(ns nido.coordinator.lane.notion-sync
  "Keep a project's open workstreams in step with their Notion tickets, as a consumer of Notion
   page events: a Notion view's page-status events and the :notion-pages adapter's page-changed
   events. It records a changed status on the page's workstream for every project; given the
   project's sync config — ~/.nido/projects/<project>/notion-sync.edn, absent ⇒ off — it also
   acts on status and ball holder. Mutates only nido's own workstream records, reads Notion on no
   timer, and spawns NO agent session."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.platform.io :as io]))

(def default-terminal
  "Notion statuses that terminally close a workstream :done."
  #{"Done" "Not Done"})

(def default-status->stage
  "Non-terminal Notion status → nido spine stage. Review maps to the :done STAGE
   (workstream stays open, so a bounce back to In progress re-syncs)."
  {"Needs verification" :triage
   "Not Started"        :ready
   "On Hold"            :ready
   "In progress"        :in-progress
   "Code Review"        :in-progress
   "Review"             :done})

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  sync-action
  "Pure decision. Given a ticket's `status` (string|nil), `ballholder-ids` (set of
   Notion user-id strings, possibly empty), `me` (my user-id), the `terminal` set,
   the `status->stage` map, and the workstream's `current-stage`, return the action:
     :close-done                 — terminal status (ownership irrelevant)
     :close-dropped              — non-terminal, claimed by someone ≠ me
     [:advance <stage>]          — mine/unassigned, mapped stage differs from current
     :noop                       — unknown status, or already at the mapped stage
   Precedence is first-match: terminal, then other-claim, then the stage map."
  [{:keys [status ballholder-ids me terminal status->stage current-stage]}]
  (cond
    (contains? terminal status)
    :close-done

    (and (seq ballholder-ids) (not (contains? ballholder-ids me)))
    :close-dropped

    :else
    (let [target (get status->stage status)]
      (cond
        (nil? target)             :noop     ; unknown/absent status
        (= target current-stage)  :noop     ; idempotent
        :else                     [:advance target]))))

(defn- warn [msg]
  (binding [*err* *err*]
    (.println ^java.io.PrintWriter *err* (str "WARN: " msg))))

(defn- config-path [project]
  (str (fs/path (cstate/nido-root) "projects" (name project) "notion-sync.edn")))

;; Projects already warned about a missing :me — warn once per daemon lifetime,
;; not on every tick (load-config runs each tick, upstream of the poll throttle).
(defonce ^:private !warned-missing-me (atom #{}))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :map]}
  load-config
  "Read + default-merge notion-sync.edn for a project. Returns nil when the file
   is absent (feature off) or when :me is missing (logs a WARN — the poller cannot
   distinguish 'claimed by me' from 'claimed by someone else' without it)."
  [project]
  (let [p (config-path project)]
    (when (fs/exists? p)
      (let [raw (io/read-edn p)]
        (if (str/blank? (str (:me raw)))
          (do (when-not (contains? @!warned-missing-me project)
                (swap! !warned-missing-me conj project)
                (warn (str "notion-sync: notion-sync.edn for " project
                           " is missing :me (my Notion user id); poller disabled for this project")))
              nil)
          (merge {:poll          "10m"
                  :terminal      default-terminal
                  :status->stage default-status->stage
                  :dry-run?      false}
                 raw))))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  page-status
  "Status option name from a retrieved page, or nil."
  [page]
  (get-in page [:properties :Status :status :name]))

(defn- ballholder-people [page]
  (get-in page [:properties (keyword "Ball Holder") :people]))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  page-ballholder-ids
  "Set of Notion user-id strings on the Ball Holder property (empty when unassigned)."
  [page]
  (into #{} (keep :id) (ballholder-people page)))

(defn ^{:malli/schema [:=> [:cat :map :any] [:maybe :string]]}
  page-ballholder-name
  "Display name for the first ball holder that isn't `me` — their :name, else :id,
   else \"someone\"."
  [page me]
  (let [other (first (remove #(= me (:id %)) (ballholder-people page)))]
    (or (:name other) (:id other) "someone")))

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :string]]}
  notion-page-id
  "Page-id of the workstream's :notion external-ref, or nil."
  [ws]
  (some #(when (= :notion (:adapter %)) (:page-id %)) (:external-refs ws)))

(defn ^{:malli/schema [:=> [:cat :ProjectName [:? [:maybe :map]]] [:sequential :Workstream]]}
  open-notion-workstreams
  "Open workstreams carrying a :notion page-id: open as `core`'s :open? says when given, else as
   the ledger's closure does."
  ([project] (open-notion-workstreams project nil))
  ([project core]
   (->> (ws/project-records project {:open? true})
        (filter #(and (if core ((:open? core) project (:id %)) (nil? (ws/closure %)))
                      (notion-page-id %))))))

(defn- current-stage
  "The stage newest chosen for `w`, whatever has been recorded since — what an advance moves it
   from, and what makes a second advance to the same stage a no-op."
  [w]
  (:stage (ws/newest-choice w)))

(defn- action-desc
  "Human/ledger description of a resolved action for workstream `w`."
  [project action w status page me]
  (case (if (keyword? action) action (first action))
    :close-done    (str "notion-sync: closed :done — Notion status " status)
    :close-dropped (str "notion-sync: dropped — claimed by " (page-ballholder-name page me))
    :advance       (format "notion-sync: %s → %s — Notion status %s"
                           (some-> (current-stage w) name) (name (second action)) status)))

(defn- apply-action!
  "Effect one resolved action. dry? logs the would-do without mutating; otherwise
   mutates the workstream and appends an explanatory ledger entry. :noop → nil."
  [project w action status page me dry? core]
  (when (not= action :noop)
    (let [desc (action-desc project action w status page me)]
      (if dry?
        (println (str "[dry-run] " (:id w) " · " desc))
        (do
          (case (if (keyword? action) action (first action))
            ;; A closure is coordination: the core's, by command, when the host runs it.
            :close-done    (if core ((:close! core) project (:id w) :done) (ws/close! project (:id w) :done nil :notion))
            :close-dropped (if core ((:close! core) project (:id w) :dropped) (ws/close! project (:id w) :dropped nil :notion))
            :advance       (ws/advance-stage! project (:id w) (second action)))
          (ws/append-entry! project (:id w) {:kind :note} desc)
          (println (str "notion-sync: " (:id w) " · " desc)))))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId [:maybe :string] [:maybe :string]] :boolean]}
  record-status!
  "Append a :notion-status to workstream `ws-id` when its newest one names another status than
   `status`, the page `page-id` was observed at; whether it appended. The only way a person's
   edit of a Notion page reaches a workstream — status reads the ledger, never a source's cache —
   and the only writer of it, for every project whether or not its sync is on. Idempotent: an
   observation already recorded records nothing."
  [project ws-id page-id status]
  (boolean
   (when (and ws-id status
              (not= status (:status (last (ws/entries-of project ws-id :notion-status)))))
     (ws/append-entry! project ws-id {:kind :notion-status}
                       (pr-str {:format :notion-status :page-id page-id :status status :by :poller}))
     true)))

(defn ^{:malli/schema [:=> [:cat :ProjectName :map] :any]}
  on-page-status!
  "Consume a Notion view's page-status event of `project` — {:ws-id :page-id :status}, a linked
   page whose status differs from what its workstream last recorded — by recording it."
  [project {:keys [ws-id page-id status]}]
  (record-status! project ws-id page-id status)
  nil)

(defn- as-page
  "A page-changed event's facts in the shape the page readers above take."
  [{:keys [status ballholders]}]
  {:properties {:Status {:status (when status {:name status})}
                (keyword "Ball Holder") {:people (vec ballholders)}}})

(defn ^{:malli/schema [:=> [:cat :ProjectName :map [:maybe :map] [:? [:maybe :map]]] :any]}
  on-page-changed!
  "Consume a linked page's status-or-ball-holder change of `project`, which the :notion-pages
   source adapter delivers ({:page-id :status :ballholders}): record a changed status on each
   open workstream linked to the page, and — given the project's sync config, when it is on —
   apply `sync-action` to it; a :dry-run? config records nothing. Read-only against Notion; fail-safe per workstream —
   one failing does not stop the rest, and any failing throws once all were tried. `core`, when
   given, is {:open? :close!}: which workstreams are open, and a ticket's terminal status closing
   one, are the core's. Idempotent: an advance to the stage held, and a close of a closed
   workstream, are no-ops."
  [project {:keys [page-id status] :as event} cfg & [core]]
  (let [page   (as-page event)
        failed (volatile! [])]
    (doseq [w (open-notion-workstreams project core) :when (= page-id (notion-page-id w))]
      (try
        (when-not (:dry-run? cfg) (record-status! project (:id w) page-id status))
        (when-let [{:keys [me terminal status->stage dry-run?]} cfg]
          (apply-action! project w
                         (sync-action {:status         status
                                       :ballholder-ids (page-ballholder-ids page)
                                       :me             me
                                       :terminal       terminal
                                       :status->stage  status->stage
                                       :current-stage  (current-stage (ws/read-ws project (:id w)))})
                         status page me dry-run? core))
        (catch Throwable t
          (vswap! failed conj (:id w))
          (warn (str "notion-sync: " (:id w) " (" page-id ") — " (ex-message t) "; skipping")))))
    ;; The rest settled; an incomplete settlement fails the dispatch, so the envelope stays
    ;; claimed and is dispatched again — every settlement here repeats as a no-op.
    (when (seq @failed)
      (throw (ex-info (str "notion-sync: " page-id " not settled on " (pr-str @failed))
                      {:page-id page-id :ws-ids @failed})))
    nil))
