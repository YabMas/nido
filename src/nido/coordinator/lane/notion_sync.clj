(ns nido.coordinator.lane.notion-sync
  "Keep a project's Notion-linked workstreams in step with their tickets, as a consumer of Notion
   page events: a Notion view's page-status events and the :notion-pages adapter's page-changed
   events, each a report of a linked page's status and ball holders at an edit. It orders the
   reports by the page's edit time (`newer-report?`), so a late report of an older change from
   another watcher changes nothing, and records each one it admits on the page's workstream for
   every project; given the project's sync config — ~/.nido/projects/<project>/notion-sync.edn,
   absent ⇒ off — it also acts on status and ball holder. A repeat of one event is the intake
   host's guard, not this. Mutates only nido's own workstream records, reads Notion on no timer,
   and spawns NO agent session."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.notion.client :as notion]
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

(defn ^{:malli/schema [:=> [:cat :ProjectName] [:maybe :map]]}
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

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  ref-page-id
  "The page id a :notion ref names: its stored :page-id, else the id carried in its :url. The one
   reading of it — the linked-pages reading the Notion adapters watch by, the page a report is
   matched to here, and the page a merge's nudge is written to all take it from this.

   The URL fallback is load-bearing rather than belt-and-braces. A ref is stamped with a :page-id
   only when the spawning event's payload carried one, and the older spawn paths emitted just the
   BR-####; workstreams holding a :notion ref with a :url and no :page-id would otherwise have
   their page watched and no report of it matched."
  [ref]
  (or (:page-id ref) (notion/extract-page-id (:url ref))))

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :string]]}
  notion-page-id
  "Page id of the workstream's :notion external-ref (`ref-page-id`), or nil."
  [ws]
  (some #(when (= :notion (:adapter %)) (ref-page-id %)) (:external-refs ws)))

(defn ^{:malli/schema [:=> [:cat :ProjectName [:? [:maybe :map]]] [:sequential :Workstream]]}
  open-notion-workstreams
  "Open workstreams carrying a :notion ref — a page-id, or only the BR it names: open as `core`'s
   :open? says when given, else as the ledger's closure does. The intake host composes from it the
   linked-pages reading it hands the Notion adapters."
  ([project] (open-notion-workstreams project nil))
  ([project core]
   (->> (ws/project-records project {:open? true})
        (filter #(and (some (fn [r] (= :notion (:adapter r))) (:external-refs %))
                      (if core ((:open? core) project (:id %)) (nil? (ws/closure %))))))))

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
  "Effect one resolved action, described by `desc`. dry? logs the would-do without mutating;
   otherwise mutates the workstream and appends an explanatory ledger entry. :noop → nil."
  [project w action desc dry? core]
  (when (not= action :noop)
    (if dry?
      (println (str "[dry-run] " (:id w) " · " desc))
      (do
        (case (if (keyword? action) action (first action))
          ;; A closure is coordination: the core's, by command, when the host runs it.
          :close-done    (if core ((:close! core) project (:id w) :done) (ws/close! project (:id w) :done nil :notion))
          :close-dropped (if core ((:close! core) project (:id w) :dropped) (ws/close! project (:id w) :dropped nil :notion))
          :advance       (ws/advance-stage! project (:id w) (second action)))
        (ws/append-entry! project (:id w) {:kind :note} desc)
        (println (str "notion-sync: " (:id w) " · " desc))))))

(defn- instant [s]
  (try (java.time.Instant/parse s) (catch Exception _ nil)))

(defn- later?
  "Whether edit time `a` is later than `b`; an edit time that does not read is never later."
  [a b]
  (let [ia (instant a) ib (instant b)]
    (boolean (and ia ib (.isAfter ia ib)))))

(defn- recorded [project ws-id] (ws/entries-of project ws-id :notion-status))

(defn- admits?
  "Whether recorded :notion-status entries `rs` admit report `event` (`newer-report?`). Its own
   earlier record is left out of the comparison and is no pass: a replay is compared against the
   other events' reports like a first dispatch."
  [rs {:keys [event-id edited-time]}]
  (let [newest (->> rs (remove #(= event-id (:event-id %))) (keep :edited-time)
                    (filter instant)
                    (reduce (fn [m t] (if (or (nil? m) (later? t m)) t m)) nil))]
    (boolean (or (nil? newest) (later? edited-time newest)))))

(defn ^{:malli/schema [:=> [:cat :Workstream :map] :boolean]}
  newer-report?
  "Whether `event`, a report of a linked page at an edit ({:event-id :edited-time}), is admitted to
   workstream `w`: its edit time later than the newest recorded by another event — a replay
   finds its own earlier write as its own, never as an older report, and is still compared
   against every other event's. One recorded
   before reports carried an edit time is older than any report. So a late or interleaved report
   of an older change, from another watcher or source-config, changes nothing."
  [w event]
  (admits? (recorded (:project w) (:id w)) event))

(defn- record-admitted!
  "Append `event`'s :notion-status to `ws-id` unless `rs` already records it; whether it
   appended. A report naming no status — the page's status cleared — is recorded too, with a nil
   :status, so its edit time is the version a later report is ordered against (`admits?`)."
  [project ws-id rs {:keys [event-id edited-time page-id status]}]
  (boolean
   (when (not-any? #(= event-id (:event-id %)) rs)
     (ws/append-entry! project ws-id {:kind :notion-status}
                       (pr-str {:format :notion-status :page-id page-id :status status
                                :event-id event-id :edited-time edited-time :by :poller}))
     true)))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :map] :any]}
  record-status!
  "Append a :notion-status carrying `event`'s status, event id and edit time to workstream
   `ws-id`, for a report `newer-report?` admits and not yet recorded there — whatever status it
   names; whether it appended. The only way a person's edit of a Notion page reaches a workstream
   — status reads the ledger, never a source's cache — and the only writer of it, for every
   project whether or not its sync is on. A report naming no status is recorded with a nil
   :status: the page shows none since that edit."
  [project ws-id event]
  (let [rs (recorded project ws-id)]
    (boolean (and (admits? rs event) (record-admitted! project ws-id rs event)))))

(defn- as-page
  "A report's facts in the shape the page readers above take."
  [{:keys [status ballholders]}]
  {:properties {:Status {:status (when status {:name status})}
                (keyword "Ball Holder") {:people (vec ballholders)}}})

(defn- settle-report!
  "Settle one report of a linked page — {:event-id :page-id :edited-time :status :ballholders} —
   on every open workstream linked to the page (and `also`, a workstream the report names): for a
   report `newer-report?` admits, record it and, given the project's sync config, apply
   `sync-action` to its status and ball holders — on a replay of its own recorded report too, so a
   dispatch cut off between the two completes the action. Which workstreams it settles is chosen
   once under the bound write key, so a dispatch again settles those, one its own close took off
   the open ones included. A :dry-run? config records nothing.
   Fail-safe per workstream — one failing does not stop the rest, and any failing throws once all
   were tried."
  [project {:keys [page-id status] :as event} cfg core also]
  (let [page   (as-page event)
        failed (volatile! [])
        ;; Chosen once under the write key: a dispatch of this event again settles the
        ;; workstreams its interrupted one chose — one it closed itself among them, so what that
        ;; close left undone is completed — not those open now.
        targets (ws/chosen-targets
                 (str "notion-sync/" page-id) :settle
                 #(distinct (concat (keep (fn [w] (when (= page-id (notion-page-id w)) (:id w)))
                                          (open-notion-workstreams project core))
                                    (when (and also (if core ((:open? core) project also)
                                                        (let [w (ws/read-ws project also)] (and w (nil? (ws/closure w))))))
                                      [also]))))]
    (doseq [ws-id targets]
      (try
        (let [rs (recorded project ws-id)]
          (when (admits? rs event)
            (when-not (:dry-run? cfg) (record-admitted! project ws-id rs event))
            (when-let [{:keys [me terminal status->stage dry-run?]} cfg]
              (let [w      (ws/read-ws project ws-id)
                    decide #(let [a (sync-action {:status         status
                                                  :ballholder-ids (page-ballholder-ids page)
                                                  :me             me
                                                  :terminal       terminal
                                                  :status->stage  status->stage
                                                  :current-stage  (current-stage w)})]
                              [(pr-str a) (if (= :noop a) "" (action-desc project a w status page me))])
                    ;; Chosen once per event and workstream: a dispatch of this event again
                    ;; applies what this one decided, not what its own advance — the stage it
                    ;; already set, read back as current — would decide (a :noop, its note lost).
                    [a desc] (if dry-run? (decide) (ws/chosen-targets ws-id :notion-action decide))]
                (apply-action! project w (edn/read-string a) desc dry-run? core)))))
        (catch Throwable t
          (vswap! failed conj [ws-id t])
          (warn (str "notion-sync: " ws-id " (" page-id ") — " (ex-message t) "; skipping")))))
    ;; The rest settled; an incomplete settlement fails the dispatch, so the envelope stays
    ;; claimed and is dispatched again — its committed writes answered by their keys. Each
    ;; workstream's own failure rides along suppressed, so what refused it is what is shown.
    (when (seq @failed)
      (let [e (ex-info (str "notion-sync: " page-id " not settled on " (pr-str (mapv first @failed)))
                       {:page-id page-id :ws-ids (mapv first @failed)})]
        (doseq [[_ t] @failed] (.addSuppressed e t))
        (throw e)))
    nil))

(defn ^{:malli/schema [:=> [:cat :ProjectName :map [:maybe :map] [:? [:maybe :map]]] :any]}
  on-page-status!
  "Consume a Notion view's page-status event of `project` — a linked page's report of its status
   and ball holders at an edit, the same sync facts the :notion-pages report of that edit carries:
   settled as `settle-report!` says, on the page's workstreams and the one carrying its BR, which
   this consumer resolves itself — no payload carries nido's own state. So whichever watcher's
   report of an edit is recorded first, the edit's sync action is the one both reports call for,
   and it is applied. `core`, when given, is {:open? :close!}."
  [project {:keys [br] :as event} cfg & [core]]
  (settle-report! project event cfg core (some->> br (ws/find-by-ref-id project) :id)))

(defn ^{:malli/schema [:=> [:cat :ProjectName :map [:maybe :map] [:? [:maybe :map]]] :any]}
  on-page-changed!
  "Consume a linked page's status-or-ball-holder change of `project`, which the :notion-pages
   source adapter delivers ({:event-id :page-id :edited-time :status :ballholders}): settled as
   `settle-report!` says. Read-only against Notion. `core`, when given, is {:open? :close!}: which
   workstreams are open, and a ticket's terminal status closing one, are the core's."
  [project event cfg & [core]]
  (settle-report! project event cfg core nil))
