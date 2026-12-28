(ns nido.ui.server
  "HTTP server for the nido dashboard."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [hiccup2.core :as h]
            [nido.notion.client :as client]
            [nido.coordinator.view.host :as host-view]
            [nido.coordinator.view.machine :as machine-view]
            [nido.coordinator.view.queues :as queues-view]
            [nido.coordinator.view.schedules :as schedules-view]
            ;; loaded for the built-in triggers it registers as it loads (`triggers/register-builtins!`):
            ;; the dashboard's schedules and red-schedule cards read every trigger the intake host
            ;; runs, the built-in nightly suite among them, and this process is not the intake host
            [nido.boot.intake]
            [nido.coordinator.view.spend :as spend-view]
            [nido.platform.admission :as admission]
            [nido.platform.core :as core]
            [nido.platform.enclosure.container :as container]
            [nido.platform.runtime :as runtime]
            [nido.platform.host :as host]
            [nido.platform.process :as proc]
            [nido.platform.project :as project]
            [nido.session.fleet :as fleet]
            [nido.session.preview :as preview]
            [nido.ui.dev :as dev]
            [nido.coordinator.control :as control]
            [nido.coordinator.control.release :as control-release]
            [nido.libraries.dock.frame :as frame]
            [nido.libraries.ui.catalog-page :as catalog-page]
            [nido.libraries.ui.wire :as wire]
            [nido.ui.catalog :as catalog]
            [nido.ui.catalog.chat :as catalog-chat]
            [nido.ui.chat-host :as chat-host]
            [nido.ui.side-chat :as side-chat]
            [nido.ui.person-key :as person-key]
            [nido.ui.presentation :as presentation]
            [nido.ui.session-route :as session-route]
            [nido.ui.structure :as structure]
            [nido.ui.domain :as domain]
            [nido.libraries.ui.block :as block]
            [nido.ui.components.ask :as ask]
            [nido.ui.components.drain :as drain]
            [nido.ui.forms :as forms]
            [nido.ui.held :as held]
            [nido.ui.live :as live]
            [nido.ui.views :as views]
            [nido.ui.view-state :as view-state]
            [nido.coordinator.work :as work]
            [nido.review.envision :as envision]
            [org.httpkit.server :as http]))

;; ---------------------------------------------------------------------------
;; Response helpers

(defn- drain-tab
  "The drain-page tab a request names in ?tab=, overview when it names none."
  [req]
  (keyword (or (second (re-find #"(?:^|&)tab=([a-z]+)" (str (:query-string req)))) "overview")))

(defn- drain-tab-events
  "Drain `ws-id` of `project`'s tab `tab` as its poll and its acts answer it, naming `notice`: the
   fragment patching #drain-tab, and the page signals its controls live in, seeded only where the
   page lacks them — a proposal, slice or area the page did not have at load gets its own."
  [project ws-id tab notice]
  (if-let [d (work/drain project ws-id)]
    (str (wire/patch-elements-event (views/drain-fragment d tab notice))
         (wire/patch-signals-event (drain/signals d) {:only-if-missing? true}))
    (wire/patch-elements-event
     "<div id=\"drain-tab\"><p class=\"meta\">No drain here: it is no drain, or it could not be read.</p></div>")))

(defn- html-response [status body]
  {:status status
   :headers {"Content-Type" "text/html; charset=utf-8"}
   :body body})

(defn- page-response
  "A full page under the chrome: 200, remembering `focus` so the next bare URL
   opens on the same project."
  [focus body]
  (assoc-in (html-response 200 body) [:headers "Set-Cookie"]
            (str view-state/focus-cookie "=" (java.net.URLEncoder/encode (str focus) "UTF-8")
                 "; Path=/; Max-Age=31536000; SameSite=Lax")))

(defn- sse-fragment
  "One event patching `html-fragment` into the page by its ids."
  [html-fragment]
  (wire/patch-elements-event html-fragment))

(defn- sse-response [body]
  {:status 200
   :headers {"Content-Type" "text/event-stream"
             "Cache-Control" "no-cache"
             "Connection" "keep-alive"}
   :body body})

(defn- png-resource-response
  "Serve a classpath PNG resource. Both circular crops of resources/nido-icon.png
   are cut by `clojure -M scripts/gen-favicon.clj`: `favicon.png` is zoomed hard
   to fill the disc at tab size; `nido-logo.png` is looser (keeps the gold ring)
   for the larger rail home-button mark."
  [resource-name]
  (if-let [res (io/resource resource-name)]
    {:status 200
     :headers {"Content-Type" "image/png"
               "Cache-Control" "public, max-age=86400"}
     :body (io/input-stream res)}
    {:status 404 :body ""}))

(defn- qa-screenshot-response
  "A QA walk's screenshot by `digest`, read through the work plane and answered as the image its bytes
   are (`chat-host/image-answer`) — or 404 when no image is kept by it."
  [digest]
  (chat-host/image-answer (work/qa-screenshot digest) :public))

;; ---------------------------------------------------------------------------
;; Routing

(defn- parse-path
  "Parse a URI path into segments, ignoring empty strings."
  [uri]
  (vec (remove str/blank? (str/split uri #"/"))))

;; ---------------------------------------------------------------------------
;; Rail seam + context

(defn ^{:malli/schema [:=> [:cat] :map]}
  read-rail-daemon "Seam over health for stubbing in tests." [] (control/read-daemon-health))

(defn- tally
  "What needs the person, counted once for a request, by project and kind: every project's gates
   (`gates`, as read-gates answered them) under their :needs, and the workstream anchors
   side-chat's `unseen` names under :chat. `{:by-project {<project> {<kind> [<item> …]}}
   :unavailable {<project> <why>} :red-unknown {<project> <why>}}` — a project whose gates could
   not be read stays named in :unavailable rather than counted as having none, and one read but
   for whether its scheduled triggers are red in :red-unknown. Every count, home section and drop-down mark
   a page shows is read from this one value, so no two of them can disagree."
  [{:keys [gates unavailable red-unknown]} unseen]
  (let [add (fn [acc project kind item] (update-in acc [(name project) kind] (fnil conj []) item))]
    {:by-project  (as-> {} acc
                    (reduce (fn [acc g] (add acc (:project g) (work/needs-kind g) g)) acc gates)
                    (reduce (fn [acc a] (add acc (:project a) :chat a))
                            acc (sort-by (juxt :project :ws-id) unseen)))
     :unavailable (or unavailable {})
     :red-unknown (or red-unknown {})}))

(defn- read-tally
  "The tally of a request that reads no screen: the gates read-gates answers and side-chat's
   unseen, now."
  []
  (tally (work/read-gates) (side-chat/unseen)))

(defn- finding-key
  "Where a Mark as done that was refused, or whose conductor was not told, keeps its reason: a key
   of its own, never the \"<project>/<ws-id>\" one, which holds the pending mark of a resolve or
   wind-down that may still be running."
  [project ws-id]
  (str project "/" ws-id "/finding-done"))

(defn- ws-error
  "Why the last acts on workstream `ws-id` failed, of `errors` (`dev/failed-ws-errors`): its gate
   resolve's or wind-down's reason and its Mark as done's, or nil when neither failed."
  [errors project ws-id]
  (not-empty (str/join " · " (keep errors [(str project "/" ws-id) (finding-key project ws-id)]))))

(defn ^{:malli/schema [:=> [:cat :any [:? :map]] :Screen]}
  derive-screen
  "Impure wiring: gather what only IO can produce (grouped rows, gates, in-flight
   resolve keys), hand off to the pure work/screen, then attach the selection
   detail. Selection detail is attached HERE (not in work) because it needs the
   dev layer, which work must not depend on. Every /workstreams + / render route
   runs through this one function, so no two render sites disagree.

   It refreshes no held row and builds none: the bands are the rows as held (`work/all-grouped`),
   a project whose rows are not held yet drawn as loading, and the feed, the sweep and the POST
   that acted keep them. `{:board? false}` is a screen with no board: no bands, only the gates,
   which the core answers (`work/read-gates`) beside what the rows already held owe the person —
   what Needs you and every page's rail badge render."
  ([view-state] (derive-screen view-state {}))
  ([view-state {:keys [board?] :or {board? true}}]
  (let [{:keys [gates unavailable] :as reading} (work/read-gates)
        groups (if board? (work/all-grouped) [])
        pending (dev/pending-resolve-keys)
        screen (work/screen view-state
                            {:groups           groups
                             :gates            gates
                             :unavailable      unavailable
                             :pending          pending
                             :winddown-pending (dev/pending-winddown-keys)})
        sel (:selection view-state)
        ws-errors (dev/failed-ws-errors)
        unseen (side-chat/unseen)
        ;; A gate whose Apply/Reply failed keeps its buttons (it stays retryable) and
        ;; carries the reason — the resolve is async, so this is the only place the
        ;; user ever learns the click did something and that something went wrong.
        with-error (fn [g]
                     (let [err (ws-error ws-errors (:project g) (:ws-id g))]
                       (cond-> g
                         (and err (not (:pending? g))) (assoc :error-msg err))))
        ;; Every project's gates as the home list shows them, whatever the view is focused on:
        ;; the tally counts each project for the drop-down, and lists the focused one.
        all-gates (mapv with-error (:gates (work/screen {:scope "all"} {:gates gates :pending pending})))]
    (-> screen
        ;; The workstreams whose rows carry the side chat's mark: a chat pinned there has news.
        (assoc :chats-unseen unseen)
        (assoc :tally (tally (assoc reading :gates all-gates) unseen))
        (assoc :kind (:kind view-state))
        (assoc :selection
               (when sel
                 ;; The two pages that draw a pane beside their list; every other render with a
                 ;; selection (the list polls among them) only needs to know which row is open.
                 (let [ws (when (#{:needs :workstreams} (:surface view-state))
                            (work/workstream (:project sel) (:ws-id sel) (:entry view-state)))]
                   (cond-> {:project (:project sel) :ws-id (:ws-id sel)}
                     ws (assoc :ws (cond-> (assoc ws :open-rounds (:rounds view-state)
                                                     :open-stage  (:stage view-state)
                                                     :history?    (:history? view-state)
                                                     :pending?    (contains? (dev/pending-resolve-keys)
                                                                             (str (:project sel) "/" (:ws-id sel))))
                                     (ws-error ws-errors (:project sel) (:ws-id sel))
                                     (assoc :error-msg (ws-error ws-errors (:project sel) (:ws-id sel))))
                               :dev-states (dev/ws-session-dev-states (:project sel) ws)
                               :machine (work/machine-facts (:project sel) (map :name (:sessions ws))))))))
        (update :gates #(mapv with-error %))
        (update :groups
                (fn [groups]
                  (mapv (fn [{:keys [project] :as g}]
                          (if (:loading? g)
                            g
                            (update-in g [:grouped :winding-down]
                                       (fn [rows]
                                         (mapv (fn [row]
                                                 (let [err (get ws-errors (str project "/" (:ws-id row)))]
                                                   (cond-> row
                                                     (and err (not (:pending? row))) (assoc :error-msg err))))
                                               rows)))))
                        groups)))))))

(defn- project-names [] (vec (sort (map (comp name key) (project/list-projects)))))

(defn- view-state
  "The request's view-state with its focus settled on a project nido knows: the
   one the request names (view-state/parse), or the first project when it names
   none or one since removed. Every view has a focused project."
  [req]
  (let [vs    (view-state/parse req)
        known (project-names)]
    (assoc vs :scope (if (some #{(:scope vs)} known) (:scope vs) (first known)))))

(defn- needs-screen
  "The screen Needs you renders: the gates read from the core, with no board behind them, and
   the tally of what needs the person in every project — the focused one's listed, the others
   counted for the drop-down."
  [vs]
  (derive-screen vs {:board? false}))

(defn- with-chat-rows
  "`screen` with the focused project's held rows, by ws-id, of the workstreams its unread-chat
   items name — what such an item is listed as. Read only when there is one: the gates carry
   their own rows, and a chat item is the only one that needs a workstream's."
  [{:keys [scope tally] :as screen}]
  (if-let [items (seq (get-in tally [:by-project scope :chat]))]
    (let [wanted (into #{} (map :ws-id) items)
          ;; Rows as held, never a first build: an item whose project is still loading is listed
          ;; without its row.
          rows   (if (and (work/holding?) (not (work/held? scope)))
                   []
                   (try (work/list-workstreams (keyword scope)) (catch Throwable _ [])))]
      (assoc screen :chat-rows (into {} (comp (filter #(wanted (str (:ws-id %))))
                                              (map (juxt (comp str :ws-id) identity)))
                                     rows)))
    screen))

(defn- typed-nido
  "What a command of nido's for this clutch begins with, typed on the machine the clutch runs on:
   whole, whatever clutch the `nido` of the person's shell drives there, if it has one."
  []
  (str "docker exec " (:cli (runtime/names (str (System/getenv "NIDO_CLUTCH")))) " nido"))

(defn- key-command
  "The command that hands a browser this clutch's dashboard key."
  []
  (str (typed-nido) " ui:open"))

(defn- acting
  "What a page says of a click refused for want of the key (`views/shell`): the command, or none in a
   preview; nil outside the runtime, where no key is asked."
  []
  (when (container/runtime?) {:command (when-not (preview/previewing?) (key-command))}))

(defn- rail-ctx
  "Chrome context: the slice or page that is `active`, the focused project, the tally of what
   needs the person the screen was derived with — so the top bar and the home list count from one
   value — and the chat's side panel, open or closed as the request's page last left it."
  [req active focus screen]
  {:side-chat   (side-chat/panel req (side-chat/open? req))
   :active      active
   :scope       focus
   :kind        (:kind screen)
   :tally       (:tally screen)
   :daemon      (read-rail-daemon)
   :acting      (acting)
   :projects    (project-names)})

(defn- rail-status
  "The top bar's live bits for `focus`, from `tally`."
  [focus tally]
  (views/rail-status-fragment {:scope focus :tally tally :projects (project-names)
                               :daemon (read-rail-daemon)}))

(defn- needs-fragment-response [screen]
  (sse-response
   (sse-fragment
    (str (views/needs-fragment screen)
         (rail-status (:scope screen) (:tally screen))))))

(defn- workstreams-fragment-response
  "SSE patching the board to `screen`, and with `toast` its pane to that #ws-pane."
  ([screen] (workstreams-fragment-response screen nil))
  ([screen toast]
   (work/with-request-read
    #(sse-response
      (sse-fragment
       (str (views/workstreams-fragment screen)
            (rail-status (:scope screen) (:tally screen))
            toast))))))

(def ^:private live-bound-ms
  "How long a renewal of a live reading — the host, the sessions, the queues, the release — may take
   before it has failed: well past what its probes take on a loaded host."
  30000)

(defn- read-fleet
  "The fleet card's facts, read now, of the sessions the core holds up, as the board shows them
   [shown-from-the-log-acted-on-by-the-runtime].

   `totals` is asked for no project on purpose: its `:typical` estimates the
   cost of an INCOMING session, and this card is not about one. Without it
   `over-budget?` reads as \"the machine is already past the line\", which is
   what ambient chrome should say."
  [_]
  (let [rows (fleet/snapshot (machine-view/container-usage (str (fs/path (core/nido-home) "metrology"))
                                                           (System/currentTimeMillis))
                             (let [up (memoize work/live-session-names)]
                               #(contains? (up (:project-name %)) (:session-name %))))
        t    (fleet/totals rows nil)]
    (assoc (select-keys t [:sessions :fleet :in-use :machine])
           :over?       (fleet/over-budget? t)
           :signals-ok? (fleet/signals-ok? rows)
           :candidates  (vec (fleet/candidates rows)))))

(defn- fleet-context
  "The fleet card's facts as last read and when, `[facts Taken]`, the facts nil before the first.

   The panel it rides in carries halt/resume and breaker-clear — the levers you reach for when
   something is already wrong — so no request for it waits on this reading, and one that fails
   costs this card alone. Renewed at under the panel's 5 s poll, so each poll starts one."
  []
  (let [[facts taken] (held/newest :fleet {:every-ms 4000 :bound-ms live-bound-ms :read read-fleet})]
    ;; Each candidate carries whatever its own stop is doing. Resolved at
    ;; RENDER rather than on click: a row that cannot be acted on has to
    ;; say so before it is pressed, not after. A stop that ended after this
    ;; reading began still shows as under way: the reading may hold the session
    ;; up, and only one begun later can say it is gone. That holds whatever state
    ;; the session is in since — started again, or a failure marked before or after
    ;; the stop. Its state is read before its end is asked for, as the stop notes
    ;; its end before it clears its state.
    [(some-> facts
             (update :candidates
                     (partial mapv (fn [{:keys [project session] :as c}]
                                     (let [{:keys [state error-msg]}
                                           (dev/current-app-state (:instance-id c))]
                                       (cond-> c
                                         (= :failed state) (assoc :error-msg error-msg)
                                         (or (= :stopping state)
                                             (dev/stopped-since? project session (:began taken)))
                                         (-> (assoc :pending? true) (dissoc :error-msg))))))))
     taken]))

(defn- ops-context
  "What the ops panel shows, for a page focused on project `scope`."
  [scope]
  (let [[fleet taken] (fleet-context)]
    {:scope       scope
     :daemon      (read-rail-daemon)
     :halt        (control/halt-info)
     :fleet       fleet
     :fleet-taken taken
     :breakers    (control/tripped-triggers)
     :held        (try (control/held-fires) (catch Throwable _ []))
     :triggers    (into {}
                        (for [[pname _] (project/list-projects)]
                          [(keyword pname)
                           (->> (control/triggers-for (keyword pname))
                                (filter #(= :manual (-> % :source :type)))
                                vec)]))}))

(defn- feed-position
  "The recovery feed position a request names in ?feed=, or nil for the newest."
  [req]
  (not-empty (or (get-in req [:params "feed"])
                 (some-> (re-find #"(?:^|&)feed=([^&]*)" (str (:query-string req))) second
                         (java.net.URLDecoder/decode "UTF-8")))))

(defn- session-recovery
  "The recovery overview at a feed position, or nil when it could not be read — a
   broken recovery reading must not take the rest of Operations down with it."
  [feed-from]
  (try (work/session-recovery {:feed-from feed-from})
       (catch Throwable t
         (binding [*out* *err*]
           (println (str "[nido] reading session recovery failed: " (ex-message t))))
         nil)))

(defn- review-queues
  "Every project's latest review-queue grooming, or nil when it could not be read
   — like recovery, a broken reading must not take the rest of Operations down."
  []
  (try (work/review-queues)
       (catch Throwable t
         (binding [*out* *err*]
           (println (str "[nido] reading the review queue failed: " (ex-message t))))
         nil)))

(defonce ^:private review-queue-requested
  ;; project → the plan run that was newest when a run was asked for (nil when
  ;; there was none). A request stands until a different run is newest: the
  ;; envelope sits on the queue for a few seconds before the daemon makes a run
  ;; of it, and offering the button again in that window queues a second one.
  (atom {}))

(defn- requested-projects [queues]
  (let [newest (into {} (map (juxt :project :run-id)) queues)]
    (swap! review-queue-requested
           (fn [m] (into {} (filter (fn [[p before]] (= before (get newest p)))) m)))
    (set (keys @review-queue-requested))))

(defn- review-queue-fragment-response []
  (work/with-request-read
   #(let [qs (review-queues)]
      (sse-response (sse-fragment (views/review-queue-fragment qs (requested-projects qs)))))))

;; ── the host ─────────────────────────────────────────────────────────────────

(def ^:private host-rate-window-ms
  "How old the previous reading may be and still measure the coordinator's CPU share against. A
   page opened after an hour unwatched would otherwise show the hour's average as now."
  30000)

(defn- read-host-now
  "The host read now, with the coordinator's pid and the gate's status beside it, and the reading
   `before` holds as :previous where it is recent, because a CPU share is a rate. A gate that cannot
   be read costs its own line, never the host's figures."
  [before]
  (let [pid  (try (control/coordinator-pid) (catch Throwable _ nil))
        now  (host/read-host {:path (core/nido-home) :cpu-pids (if pid #{pid} #{})})
        then (:current before)]
    {:current  now
     :previous (when (and then (<= 0 (- (:at-ms now) (:at-ms then)) host-rate-window-ms)) then)
     :pid      pid
     :gate     (try (admission/status) (catch Throwable _ nil))}))

(defn- host-model
  "The host card's model from the host as last read, and when: `[HostModel Taken]`, the model nil
   before the first. Renewed at under the home's 5 s poll, so each poll starts one."
  []
  (let [[{:keys [current previous pid gate]} taken]
        (held/newest :host {:every-ms 4000 :bound-ms live-bound-ms :read read-host-now})]
    [(when current
       (try (host-view/host-model current previous pid {:gate gate})
            (catch Throwable _ {:unreadable :host})))
     taken]))

;; ── the queues ───────────────────────────────────────────────────────────────

(defn- queues-model
  "The queues as last read and when, `[model ages]`: the model nil before the first, and ages the
   page's Taken as :queues."
  []
  (let [[model taken] (held/newest :queues {:every-ms 4000 :bound-ms live-bound-ms
                                            :read (fn [_] (queues-view/read-at (System/currentTimeMillis)
                                                                               (admission/status)))})]
    [model {:queues taken}]))

;; ── the release ──────────────────────────────────────────────────────────────

(defn- release-standing
  "The clutch's ReleaseStanding as last read, its freshness judged now, and when it was read:
   `[ReleaseStanding Taken]`, the standing nil before the first."
  []
  (let [[standing taken] (held/newest :release {:every-ms 15000 :bound-ms live-bound-ms
                                                :read (fn [_] (control-release/standing))})]
    [(some-> standing (control-release/standing-at (System/currentTimeMillis))) taken]))

(defn- last-update []
  (try (control-release/last-update) (catch Throwable _ nil)))

;; ── the machine ──────────────────────────────────────────────────────────────

(def ^:private model-every-ms
  "How old a Machine or Spend model may be before a request asks for a newer one. Computing one
   reads an hour of raw points or a window of rows, so it is done at most this often per subject."
  60000)

(def ^:private model-bound-ms
  "How long computing a Machine or Spend model may take before it has failed."
  600000)

(defn- machine-window
  "The window a request names in ?window=, the hour when it names none it knows."
  [req]
  (or (some-> (re-find #"(?:^|&)window=(1h|24h|7d)(?:&|$)" (str (:query-string req))) second keyword)
      :1h))

(defn- compute-machine
  "One window's model, now: the fleet's snapshot and the gate's status handed to the read model,
   which View may not read itself. Neither read throwing costs more than its own section."
  [window]
  (let [root (str (fs/path (core/nido-home) "metrology"))
        fleet (try (let [rows (fleet/snapshot (machine-view/container-usage root (System/currentTimeMillis)))]
                     {:readable? (fleet/signals-ok? rows) :rows rows})
                   (catch Throwable _ nil))
        gate (try (admission/status) (catch Throwable _ nil))]
    (machine-view/model (machine-view/gather root (System/currentTimeMillis) window {:fleet fleet :gate gate}))))

(defn- machine-model
  "The newest model computed for `window` and when, `[MachineModel Taken]`, the model nil before
   its first."
  [window]
  (held/newest [:machine window] {:every-ms model-every-ms :bound-ms model-bound-ms
                                  :read (fn [_] (compute-machine window))}))

;; ── spend ────────────────────────────────────────────────────────────────────

(defn- spend-subject
  "The window and subject the Spend page's query asks for: `days` back from now (1 unless it
   names 1 to 400) and the workstream `ws`, if any."
  [req]
  (let [q    (str (:query-string req))
        days (some-> (re-find #"(?:^|&)days=(\d{1,3})(?:&|$)" q) second parse-long)
        ws   (some-> (re-find #"(?:^|&)ws=([A-Za-z0-9-]+)" q) second)]
    [(if (and days (<= 1 days 400)) days 1) ws]))

(defn- spend-query [[days ws]] [[:days days] [:ws ws]])

(defn- compute-spend [[days ws]]
  (let [now (System/currentTimeMillis)]
    (spend-view/model (spend-view/gather (str (core/nido-home)) now
                                         (cond-> {:from (- now (* days 86400000)) :to now}
                                           ws (assoc :ws ws))))))

(defn- spend-model
  "The newest spend model computed for `subject` and when, `[SpendModel Taken]`, the model nil
   before its first."
  [subject]
  (held/newest [:spend subject] {:every-ms model-every-ms :bound-ms model-bound-ms
                                 :read (fn [_] (compute-spend subject))}))

(defn- schedules-model
  "Every scheduled trigger as the schedules view reads it, nil when it could not be read."
  []
  (try (schedules-view/schedules) (catch Throwable _ nil)))

(defn- held-of-records
  "The reading `k` the home shows of nido's records, `read` taking it, and when it was taken. Each
   goes through everything recorded so far, so no request takes one itself."
  [k read]
  (held/newest k {:every-ms 4000 :bound-ms live-bound-ms :read (fn [_] (work/with-request-read read))}))

(defn- held-notices
  "What a notice says of the list `read` answers, as last read: nothing before its first reading, nil
   once a reading fails, which the notice says, until one succeeds."
  [k read]
  (let [[found {:keys [at failed]}] (held-of-records k read)]
    (cond failed nil, at found, :else [])))

(defn- operations-home-cards []
  (let [[host host-taken]         (host-model)
        [release release-taken]   (release-standing)
        [recovery recovery-taken] (held-of-records :recovery #(work/session-recovery nil))]
    ;; Notices are no workstream's question, so they are here rather than in the needs-you list. An
    ;; unreadable record costs its notice, never the page.
    (views/operations-home-cards recovery
                                 (review-queues)
                                 {:casualties (try (:casualties (work/shown-revivals)) (catch Throwable _ []))
                                  :refused    (held-notices :refused-sessions #(work/refused-sessions))
                                  :flaky      (held-notices :flaky-tests #(work/flaky-tests))
                                  :upgrade    (try (work/failed-upgrade) (catch Throwable t {:unreadable (or (ex-message t) (str t))}))
                                  :cut-off    (try (runtime/recovery-given-up) (catch Throwable _ nil))
                                  :nido       (typed-nido)}
                                 host
                                 release
                                 (schedules-model)
                                 {:host host-taken :release release-taken :recovery recovery-taken})))

(defn- release-fragment-response []
  (let [[standing taken] (release-standing)]
    (sse-response (sse-fragment (views/release-fragment standing (last-update) taken)))))

(defn- operations-home-fragment-response []
  (sse-response (sse-fragment (views/operations-home-fragment (operations-home-cards)))))

(defn- recovery-fragment-response [feed-from]
  (sse-response (sse-fragment (views/recovery-fragment (session-recovery feed-from)))))

(defn- ops-fragment-response
  "The ops panel, with the top bar's live bits for the project `req` is focused on — the poll that
   keeps them live on a page that polls no list. `held-refusal`, the reason a person's decision on
   a held fire was refused, is said on the panel."
  [req & [held-refusal]]
  (work/with-request-read
   #(sse-response
     (sse-fragment
      (let [scope (:scope (view-state req))]
        (str (views/ops-panel-fragment (cond-> (ops-context scope)
                                         held-refusal (assoc :held-refusal held-refusal)))
             (rail-status scope (read-tally))))))))

;; ---------------------------------------------------------------------------
;; Routing

(defn- pane-ws
  "Workstream `ws-id` as its pane draws it, at the reader's position `pos` (`:entry` the ledger
   entry open in the viewer, `:rounds` the review rounds unfolded in it, `:stage` the arc stage
   expanded, `:history?` the raw ledger index showing), a failed gate action riding along as
   :error-msg — with its sessions' dev-env states and machine facts: `[ws dev-states facts]`."
  [project ws-id {:keys [entry rounds stage history?]}]
  (let [ws  (work/workstream project ws-id entry)
        k   (str project "/" ws-id)
        err (ws-error (dev/failed-ws-errors) project ws-id)]
    [(cond-> ws
       rounds   (assoc :open-rounds rounds)
       stage    (assoc :open-stage stage)
       history? (assoc :history? true)
       err      (assoc :error-msg err)
       (contains? (dev/pending-resolve-keys) k) (assoc :pending? true))
     (dev/ws-session-dev-states project ws)
     (work/machine-facts project (map :name (:sessions ws)))]))

(defn- page-fragment
  "SSE patching workstream `ws-id`'s own page by id — #ws-pane, #ws-pane-tail and #ws-ask — from
   the pane read at `pos`, or with `toast`, a #ws-pane of its own, in the pane's place. Nothing of
   the dock frame around them, which is the browser's."
  ([project ws-id pos] (page-fragment project ws-id pos nil))
  ([project ws-id pos toast]
   (let [[ws dev facts]  (pane-ws project ws-id pos)
         [pane & others] (views/workstream-page-fragment ws dev facts)]
     (apply str (map sse-fragment (cons (or toast pane) others))))))

(defn- ws-pane-fragment-response
  "SSE that patches #ws-pane with a freshly-rendered workstream pane (ws detail +
   per-session dev-env state). `pos` is the reader's position in the pane, straight
   off the query string: `:entry` is the ledger entry open in the viewer (nil — the
   default — opens nothing), `:rounds` the review rounds unfolded inside it,
   `:stage` the arc stage expanded, `:history?` whether the raw ledger index is
   showing. A failed gate action rides along as :error-msg — this poll is what
   replaces the optimistic confirm fragment, so it has to carry the bad news too.

   An action answers with it too, its `signals` riding on the post: from the workstream's own
   page they name that page (`frame/page-of`), and the answer is then that page's regions
   (`page-fragment`)."
  ([project ws-id] (ws-pane-fragment-response project ws-id nil nil))
  ([project ws-id pos] (ws-pane-fragment-response project ws-id pos nil))
  ([project ws-id pos signals]
   (work/with-request-read
     #(sse-response
       (if (= "workstream" (frame/page-of signals))
         (page-fragment project ws-id pos)
         (let [[ws dev facts] (pane-ws project ws-id pos)]
           (sse-fragment (views/workstream-pane ws dev facts))))))))

(defn- ws-page-fragment-response
  "SSE for the workstream page's fragment, the URL its pane is kept current from: the page's
   regions (`page-fragment`) at the reader's position `pos`."
  [project ws-id pos]
  (work/with-request-read #(sse-response (page-fragment project ws-id pos))))

(defn- parse-json-text
  "A Datastar JSON signal body, already read, as a map, or {} when absent or unparseable."
  [raw]
  (or (try (some-> raw (json/parse-string true)) (catch Exception _ nil)) {}))

(defn- parse-json-body
  "Read a Datastar JSON signal body into a map, or {} when absent/unparseable."
  [body]
  (parse-json-text (some-> body slurp)))

(def ^:private valid-severities #{:blocker :tweak :nice-to-have})

(defn ^{:malli/schema [:=> [:cat :string] :any]}
  parse-findings-lines
  "Parse a textarea of findings, one per line `severity | area | summary`. Blank
   lines are skipped; a blank/unknown severity defaults to :tweak; a blank area is
   omitted. Returns a vector of {:summary :severity (:area)} maps."
  [s]
  (->> (str/split-lines (or s ""))
       (map str/trim)
       (remove str/blank?)
       (mapv (fn [line]
               (let [[sev area summary] (map str/trim (str/split line #"\|" 3))
                     sev-kw (keyword (str/lower-case (or sev "")))]
                 (cond-> {:summary  (or (not-empty summary) line)
                          :severity (if (valid-severities sev-kw) sev-kw :tweak)}
                   (not-empty area) (assoc :area area)))))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  resolve-failure-msg
  "Error message for a work/resolve-gate! result that did NOT do what the
   optimistic confirmation toast promised, or nil when it settled fine. These
   resolvers signal failure by VALUE (a :decision), not by throwing, so this is
   the only place the difference is drawn.

   :no-workstream counts as a failure: the resolver matched no workstream, so the
   click did literally nothing — clearing the state on
   that leaves the '✓ Restored'/'✓ Dismissed' toast standing as the last word.
   :already-in-flight counts as a failure for the same reason — the click added
   nothing, so the '✓' toast must not stand as the last word."
  [{:keys [decision error status because]}]
  (case decision
    :no-workstream          "Nothing happened — no workstream behind this row."
    :already-in-flight      "Skipped — a session for this ticket is already in flight."
    :option-stale           (str "That option is no longer on the table — the report "
                                 "moved on since this page rendered. Re-read the gate.")
    ;; Nothing was written — not to Notion, not to the ticket, not to the ledger —
    ;; so the sentence has to say so: a reader who left it there would believe a
    ;; ticket had been routed.
    :triage-stale           (str "Nothing was applied — the ledger moved on since this "
                                 "page rendered, so this would have accepted a verdict "
                                 "you were not looking at. Re-read the gate.")
    ;; A gate that will not open writes nothing; the reason is the ledger's own.
    :phase-refused          (str "The gate did not open — " because)
    :core-refused           (str "The core refused it — " because)
    :between-phases         (str "Not restored — this workstream is between phases, not "
                                 "dismissed. Assert its gate to open the next one.")
    :nothing-to-land        (str "Nothing to land — this workstream no longer owes a landing. "
                                 "It may have merged already.")
    :review-not-passed      (str "Not granted — its implementation review has not passed. "
                                 "Land is offered once it has.")
    :land-stale             (str "Not granted — the ledger moved on since this page rendered. "
                                 "Re-read the gate.")
    :not-landable           (str "Not granted — only an activated workstream at a published PR "
                                 "has a seat to land it. Land it from its session, or activate it.")
    :unresolved             (str "Couldn't resolve the ticket in Notion"
                                 (when error (str ": " (name error))))
    (:notion-failed :error) (str "Apply failed"
                                 (when error (str ": " (name error)))
                                 (when status (str " " status)))
    nil))

(defn- refresh-acted!
  "The selection refresh a POST that acted on workstream `ws-id` makes once its act has taken
   effect (`work/refresh-selected!`), so a render made after it draws the act's effect on the held
   row rather than waiting for the feed or the sweep to carry it there. Made on whichever thread
   ran the act — the request's, or the background thread of a resolve or a wind-down, before its
   pending mark clears. A refresh that fails leaves the held row to the feed and the sweep: the
   act itself was made, so its failure is only logged."
  [project ws-id]
  (try (work/refresh-selected! project ws-id)
       (catch Throwable t
         (binding [*out* *err*]
           (println (str "[nido ui] refreshing " project "/" ws-id " after an act failed: "
                         (or (ex-message t) (str t))))))))

(def ^:dynamic *run-resolve*
  "How gate-resolve! runs a resolve it started: handed the resolve as a function of no arguments,
   it runs it off the request thread — a background future. A test seam: a test binds it to call
   the function in place, so the resolve has settled when the request answers."
  (fn [f] (future (f))))

(defn- gate-resolve!
  "Run work/resolve-gate! through `*run-resolve*` — on a background thread — tracking optimistic state per
   (project,ws-id) so the inbox/pane reflect 'working…' until it settles.
   Returns true if it actually started a resolve, false if the guard dropped it.

   While an act on the workstream runs, a wind-down included, another is dropped rather than run
   beside it (`dev/begin-act!`), so a double click acts once and no act clears another's mark.

   The guard is keyed per WORKSTREAM, not per action. A caller that returns false must not
   render the per-action success toast: the click landed while a DIFFERENT
   action was in flight and this one never ran (see resolve-failure-msg's
   :already-in-flight case)."
  [project ws-id action-id input]
  (let [k (str project "/" ws-id)]
    (if-not (dev/begin-act! k (if (or (= :reply action-id) (work/option-action? action-id))
                                :resuming :resolving))
      false
      (do
        (dev/clear-app-state! (finding-key project ws-id))
        (*run-resolve*
         (fn []
           (let [msg (try (resolve-failure-msg (work/resolve-gate! project ws-id action-id input))
                          (catch Exception e (or (:reason (ex-data e)) (ex-message e))))]
             ;; Before the mark clears: a render made once it has draws the resolve's effect.
             (refresh-acted! project ws-id)
             (if msg
               (dev/set-app-state! k :failed msg)
               (dev/clear-app-state! k)))))
        true))))

(defn- gate-decoding
  "Which of the ask blocks' declared actions a gate click on `action-id` was sent by, as the
   block and the action's key — what its body is decoded against."
  [action-id]
  (cond
    (= :reply action-id)                             [ask/bar :reply]
    (= :assert-gate action-id)                       [ask/bar :evidence]
    (#{:answer-questions :apply} action-id)          [ask/card :submit]
    :else                                            [ask/card :click]))

(declare click-payload*)

(defn- click-payload
  "What a gate click carries besides its action id, from the fields `decoded` — the body read
   through the decoder of the block action that sent it — and the request's ?entry=: the reply's
   text for :reply, the evidence's for :assert-gate, and for every button that answers a ledger
   question the :seq of the report it was rendered from, the same reading position every other
   surface rides, so the resolver can refuse an answer whose question the ledger has since moved
   past. An answer — an option, a reply, Send answers, Wake or Withdraw — also carries the source
   its card was built from, ?entry= or the core ask's ?ask=, as {:seq :ask} beside its text or
   answers, so it resolves on that source alone. nil for every other action: those resolve
   entirely nido-side.

   Which buttons those are is asked of the descriptor, not listed here. Every
   position-carrying button is rendered by the same branch of `action-button`
   (the one that appends ?entry= when a descriptor has a :seq), so a second list
   of ids kept in this namespace is a list that can disagree with it, and a
   button rendered with its position but read back without one resolves as
   stale every time."
  [req action-id decoded]
  (let [{:keys [entry ask]} (view-state/parse req)
        ;; The source the answering card was built from — its core ask, or the ledger record —
        ;; which the resolver acts on alone.
        source (cond-> {} entry (assoc :seq entry) ask (assoc :ask ask))]
    (cond
      (= :reply action-id)
      (if (seq source) (assoc source :text (:text decoded)) (:text decoded))
      (= :assert-gate action-id)               (:text decoded)
      ;; A card's questions are sent together, each as its letter, its note, both or neither.
      (= :answer-questions action-id)
      (assoc source :answers (ask/picks decoded))
      ;; An option, Wake or Withdraw on a core ask's card names that ask.
      (and ask (or (work/option-action? action-id) (#{:wake :withdraw} action-id)))
      source
      :else (click-payload* req action-id decoded))))

(defn- click-payload*
  "`click-payload` for every click that names no core ask."
  [req action-id decoded]
  (cond
    ;; An Accept that submits questions also carries the card's choices, one letter
    ;; per question, as the answers in order, a blank for a question left open. What each letter
    ;; means is the resolver's to read off the ledger; this only keeps the order. An Accept
    ;; from a card with no questions to submit carries none, and resolves on its position.
    (and (= :apply action-id) (:answers decoded))
    {:seq     (:entry (view-state/parse req))
     :answers (mapv :letter (ask/picks (select-keys decoded [:answers])))}
    (work/position-carrying-action? action-id) (:entry (view-state/parse req))))

(defn- decode-failure-msg
  "Why a posted body was refused, in a sentence the page it was posted from can show."
  [{:keys [failure key]}]
  (case failure
    :unparseable "the click carried no readable page state; reload the page and try again"
    :missing     (str "the click did not carry its " (name key) "; reload the page and try again")
    :invalid     (str "the click's " (name key) " was not what this action takes")))

(defn- gate-action-response-fragment
  "The pane/gate fragment for a POST'd gate action: the per-action success toast
   when `started?` (gate-resolve! actually kicked off the resolve), else the
   honest :already-in-flight copy — reusing resolve-failure-msg so that sentence
   has one source of truth, not a second copy written at the call site. `page?`:
   posted from the workstream's own page, whose fragment the toast then polls."
  [started? action-id project ws-id pane-id page?]
  (if started?
    (views/gate-action-confirm-fragment action-id project ws-id pane-id page?)
    (views/gate-action-skip-fragment
     (resolve-failure-msg {:decision :already-in-flight}) project ws-id pane-id page?)))

(defn- gate-toast-response
  "SSE answering a gate action with `toast`, the #ws-pane it swaps in: alone for the board's pane;
   for the workstream's own page (`page?`), with that page's other regions as they stand now the
   action was taken, so its Ask reads as resolving rather than still open to answer."
  [project ws-id toast page?]
  (if page?
    (work/with-request-read #(sse-response (page-fragment project ws-id nil toast)))
    (sse-response (sse-fragment toast))))

(defn- handle-post [{:keys [uri body] :as req}]
  (let [segs (parse-path uri)]
    (cond
      ;; POST /workstreams/:project/:ws-id/gate/:action — resolve a gate action from
      ;; the overview/detail pane (the stage-appropriate action bar below the reader).
      ;; :reply carries the reply textarea's input.
      ;; The confirmation patches #ws-pane — on the workstream's own page, its other regions with
      ;; it — and the list's 5s poll drops the resolved row.
      (and (= 5 (count segs)) (= "workstreams" (first segs)) (= "gate" (nth segs 3)))
      (let [project   (nth segs 1)
            ws-id     (nth segs 2)
            action-id (keyword (nth segs 4))
            [blk k]   (gate-decoding action-id)
            ;; Read once: the body is a stream, and a second slurp of it is empty.
            raw       (some-> body slurp)
            decoded   (block/decode-action blk k raw ws-id)
            page?     (= "workstream" (frame/page-of (parse-json-text raw)))]
        (gate-toast-response
         project ws-id
         (if-let [fields (:ok decoded)]
           (gate-action-response-fragment
            (gate-resolve! project ws-id action-id (click-payload req action-id fields))
            action-id project ws-id "ws-pane" page?)
           (views/gate-action-skip-fragment (decode-failure-msg decoded) project ws-id "ws-pane" page?))
         page?))

      ;; POST /workstreams/:project/:ws-id/sessions/:session/dev/:action
      (and (= 7 (count segs)) (= "workstreams" (first segs))
           (= "sessions" (nth segs 3)) (= "dev" (nth segs 5)))
      (let [project (nth segs 1) ws-id (nth segs 2)
            session (java.net.URLDecoder/decode (nth segs 4) "UTF-8")
            action  (nth segs 6)]
        ;; The act runs on a background thread, which refreshes the workstream when it returns.
        (dev/dev-action! project ws-id session action)
        (ws-pane-fragment-response project ws-id nil (parse-json-body body)))

      ;; POST /workstreams/pickup/:project — resolve a pasted Notion ref, start its ticket,
      ;; and patch #pickup-result with the continuing/new report.
      (and (= 3 (count segs)) (= "workstreams" (first segs)) (= "pickup" (nth segs 1)))
      (let [project (nth segs 2)
            input   (str/trim (str (:ticket (:ok (forms/posted (forms/form :pickup) (some-> body slurp))))))
            opts    {:project project}]
        (if (str/blank? input)
          (sse-response
           (sse-fragment
            (views/pickup-result-fragment {:decision :unresolved :error :unrecognized-input}
                                          opts)))
          (let [result (work/pickup! (keyword project) input (client/keychain-token))]
            (sse-response
             (sse-fragment
              (views/pickup-result-fragment result opts))))))

      ;; POST /ops/fleet/:project/:session/down — down ONE idle session from the
      ;; fleet card. Session-scoped on purpose: work/bring-down! is the workstream
      ;; fan-out and would take this session's siblings with it. The session name
      ;; is URL-encoded because branch-prefixed names carry slashes.
      (and (= 5 (count segs)) (= "ops" (first segs)) (= "fleet" (nth segs 1))
           (= "down" (nth segs 4)))
      (let [project (nth segs 2)
            session (java.net.URLDecoder/decode (nth segs 3) "UTF-8")]
        (dev/stop-session! project session)
        (ops-fragment-response req))

      ;; POST /workstreams/:project/:ws-id/pause|resume — the person's pause, from the pane.
      (and (= 4 (count segs)) (= "workstreams" (first segs)) (#{"pause" "resume"} (nth segs 3)))
      (let [project (nth segs 1) ws-id (nth segs 2)]
        (if (= "pause" (nth segs 3))
          (work/pause! project ws-id nil)
          (work/resume! project ws-id))
        (refresh-acted! project ws-id)
        (ws-pane-fragment-response project ws-id nil (parse-json-body body)))

      ;; POST /workstreams/:project/:ws-id/winddown — bring a closed workstream's
      ;; leftover sessions down. Optimistic :stopping keyed "project/ws-id" (same
      ;; key-space as gate-resolve!) marks the row pending until down! settles. While another act on
      ;; the workstream runs, nothing is started and the pane says so, as it does for a dropped gate
      ;; click; a second click on this one needs no word, since its row reads 'stopping…'.
      (and (= 4 (count segs)) (= "workstreams" (first segs)) (= "winddown" (nth segs 3)))
      (let [project (nth segs 1) ws-id (nth segs 2) k (str project "/" ws-id)
            begun?  (dev/begin-act! k :stopping)]
        (when begun?
          (dev/clear-app-state! (finding-key project ws-id))
          (future
            (let [err (try (doseq [session (:downed (work/bring-down! project ws-id))]
                             (dev/note-stopped! project session))
                           (catch Exception e (ex-message e)))]
              (refresh-acted! project ws-id)
              ;; a row whose every session is down leaves the board, and its error with it
              (when err (binding [*out* *err*] (println (str "[nido ui] winding down " k ": " err))))
              (if err
                (dev/set-app-state! k :failed err)
                (dev/clear-app-state! k)))))
        (workstreams-fragment-response
         (derive-screen (view-state req))
         (when-not (or begun? (contains? (dev/pending-winddown-keys) k))
           (gate-action-response-fragment false nil project ws-id "ws-pane" false))))

      ;; POST /workstreams/:project/:ws-id/findings — file a staging findings round
      (and (= 4 (count segs)) (= "workstreams" (first segs)) (= "findings" (nth segs 3)))
      (let [project (nth segs 1)
            ws-id   (nth segs 2)
            raw     (some-> body slurp)
            {{:keys [findings staging]} :ok :as posted} (forms/posted (forms/form :findings) raw)
            items   (parse-findings-lines findings)]
        (when (:failure posted)
          (println "[nido ui] findings not filed:" (decode-failure-msg posted)))
        (when (seq items)
          (try
            (work/file-findings! (keyword project) ws-id
                                 {:items items :staging-ref (not-empty staging)})
            (catch Exception e
              (println "[nido ui] work/file-findings! failed:" (ex-message e)))))
        (refresh-acted! project ws-id)
        (ws-pane-fragment-response project ws-id nil (parse-json-text raw)))

      ;; POST /workstreams/:project/:ws-id/findings/:round/:id/done — the person marks one finding of
      ;; the round done, saying what fixed it when they typed it. :round is the seq of the entry that
      ;; filed the round.
      (and (= 7 (count segs)) (= "workstreams" (first segs)) (= "findings" (nth segs 3))
           (parse-long (nth segs 4)) (= "done" (nth segs 6)))
      (let [project (nth segs 1)
            ws-id   (nth segs 2)
            round   (parse-long (nth segs 4))
            id      (java.net.URLDecoder/decode ^String (nth segs 5) "UTF-8")
            raw     (some-> body slurp)
            posted  (forms/posted (forms/form :finding-done ws-id round id) raw)
            {:keys [refused unsettled untold]}
            (if (:failure posted)
              {:refused (decode-failure-msg posted)}
              (try (work/finding-done! (keyword project) ws-id round id (:by (:ok posted)))
                   (catch Exception e {:refused (or (ex-message e) (str e))})))
            failed  (cond refused              (str "Not marked done: " refused)
                          (or unsettled untold) (str "Marked done, but "
                                                     (str/join "; and " (cond-> []
                                                                          unsettled (conj unsettled)
                                                                          untold    (conj (str "the conductor was not told: " untold))))))]
        ;; on the pane, where every failed act on a workstream says why, until the next one
        (if failed
          (dev/set-app-state! (finding-key project ws-id) :failed failed)
          (dev/clear-app-state! (finding-key project ws-id)))
        (refresh-acted! project ws-id)
        (ws-pane-fragment-response project ws-id nil (parse-json-text raw)))

      ;; POST /operations/release/update — the person's Update: the gated upgrade onto the release
      ;; image built from what this clutch follows (main, or the newest release tag) in the origin store. The only caller of update!; a refusal is
      ;; kept as the newest upgrade's outcome, so the page says it.
      (= ["operations" "release" "update"] segs)
      (do (let [r (control-release/update!)]
            (when-let [why (:refused r)]
              (binding [*out* *err*] (println (str "[nido ui] update refused: " why)))))
          (release-fragment-response))

      ;; POST /operations/review-queue/:project/run — fire a grooming. The plan run
      ;; reads the queue and drafts; nothing it does writes to Notion.
      (and (= 4 (count segs)) (= ["operations" "review-queue"] (subvec segs 0 2))
           (= "run" (nth segs 3)))
      (let [project (keyword (nth segs 2))
            qs      (review-queues)]
        (when-not (contains? (requested-projects qs) project)
          (swap! review-queue-requested assoc project
                 (:run-id (first (filter #(= project (:project %)) qs))))
          (control/fire! project :review-queue
                         {:id (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss")
                                       (java.time.LocalDateTime/now))}))
        (review-queue-fragment-response))

      ;; POST /operations/review-queue/:project/:run-id/items/:n?verdict= — decide one write
      (and (= 6 (count segs)) (= ["operations" "review-queue"] (subvec segs 0 2))
           (= "items" (nth segs 4)))
      (let [verdict (keyword (or (get-in req [:params "verdict"])
                                 (second (re-find #"verdict=([a-z]+)" (str (:query-string req))))))]
        (work/decide-review-item! (nth segs 3) (or (parse-long (nth segs 5)) -1) verdict)
        (review-queue-fragment-response))

      ;; POST /operations/review-queue/:project/:run-id/approve-all — approve every undecided write
      (and (= 5 (count segs)) (= ["operations" "review-queue"] (subvec segs 0 2))
           (= "approve-all" (nth segs 4)))
      (let [run-id (nth segs 3)
            q      (first (filter #(= run-id (:run-id %)) (review-queues)))]
        (doseq [it (concat (mapcat :items (:tickets q)) (:general q))
                :when (nil? (:decision it))]
          (work/decide-review-item! run-id (:n it) :approved))
        (review-queue-fragment-response))

      ;; POST /operations/review-queue/:project/:run-id/apply — freeze the decisions and
      ;; fire the apply run, which carries out exactly the approved writes.
      (and (= 5 (count segs)) (= ["operations" "review-queue"] (subvec segs 0 2))
           (= "apply" (nth segs 4)))
      (let [project (keyword (nth segs 2))]
        (try (work/begin-review-apply! (nth segs 3) #(control/fire! project %1 %2 %3))
             (catch Throwable t
               ;; The plan stays frozen and unfired; the page offers Apply again.
               (binding [*out* *err*]
                 (println (str "[nido] firing the review-queue apply failed: " (ex-message t))))))
        (review-queue-fragment-response))

      ;; POST /drains/start — the person starts a drain: the exit criterion and what established
      ;; the pattern ride the JSON signal body; the project is the focused one, or the one the
      ;; person picked when nothing is focused. The pattern's source is the one the person chose
      ;; — a workstream unless they chose a landed commit — and only that field is handed on, so
      ;; a value left in the other field never rides along.
      ;; Every drains POST carries ?scope= and answers the list under that scope.
      (= ["drains" "start"] segs)
      (let [scope   (:scope (view-state/parse req))
            posted  (forms/posted (forms/form :drain-start) (some-> body slurp))
            {:keys [project exit source ws commit]} (:ok posted)
            commit? (= "commit" source)
            {:keys [refused]} (if (:failure posted)
                                {:refused (decode-failure-msg posted)}
                                (work/start-drain!
                                 (or scope (not-empty project))
                                 {:exit                  exit
                                  :established-by-ws     (when-not commit? ws)
                                  :established-by-commit (when commit? commit)}))]
        (work/with-request-read
         #(sse-response (sse-fragment (views/drains-fragment (work/drains scope) refused scope)))))

      ;; POST /establish/start — the person starts an Establish workstream on the candidate pattern
      ;; the JSON signal body carries, in the focused project. Answers the Establish list under
      ;; that scope, naming a refusal.
      (= ["establish" "start"] segs)
      (let [scope (:scope (view-state req))
            posted (forms/posted (forms/form :establish-start) (some-> body slurp))
            {:keys [refused]} (if (:failure posted)
                                {:refused (decode-failure-msg posted)}
                                (work/start-establish! scope {:candidate (:candidate (:ok posted))}))]
        (work/with-request-read
         #(sse-response (sse-fragment (views/establish-fragment (work/establishes scope) refused scope)))))

      ;; POST /establish/:project/:ws-id/:act/:seq — the person confirms or rejects (its reason
      ;; riding the signal body) an Establish workstream's
      ;; pending proposal. Answers the Establish list under the request's scope, naming a refusal.
      (and (= 5 (count segs)) (= "establish" (first segs)) (#{"confirm" "reject"} (nth segs 3)))
      (let [[_ project ws-id act n] segs
            scope  (:scope (view-state req))
            posted (when (= "reject" act) (forms/posted (forms/form :establish-reject ws-id n) (some-> body slurp)))
            {:keys [refused]} (if (:failure posted)
                                {:refused (decode-failure-msg posted)}
                                (work/establish-act! project ws-id (keyword act)
                                                     (if posted (str n " " (:reason (:ok posted))) n)))]
        (work/with-request-read
         #(sse-response (sse-fragment (views/establish-fragment (work/establishes scope) refused scope)))))

      ;; POST /drains/:project/:ws-id/:act[/:arg]?tab= — the person's acts on a drain from its
      ;; page: approve or reject (its reason riding the signal body) a recipe proposal, land a
      ;; slice, close the drain, take its census now. Answers the tab it was posted from, naming a
      ;; refusal when the records did not support it.
      (and (#{4 5} (count segs)) (= "drains" (first segs)))
      (let [[_ project ws-id act arg] segs
            arg   (some-> ^String arg (java.net.URLDecoder/decode "UTF-8"))
            tab   (drain-tab req)
            posted (when (= "reject" act) (forms/posted (forms/form :drain-reject arg) (some-> body slurp)))
            {:keys [refused]}
            (case act
              "census" (do (work/drain-census! (keyword project) ws-id envision/read-drain) {})
              "reject" (if (:failure posted)
                         {:refused (decode-failure-msg posted)}
                         (work/drain-act! project ws-id :reject (str arg " " (:reason (:ok posted)))))
              (work/drain-act! project ws-id (keyword act) arg))]
        (work/with-request-read
         #(sse-response (drain-tab-events project ws-id tab refused))))

      ;; POST /ops/held/:project/:trigger/:identity/fire|discard — a person's decision on a fire a
      ;; breaker held back. The identity is URL-encoded: an envelope id may carry slashes.
      (and (= 6 (count segs)) (= "ops" (first segs)) (= "held" (nth segs 1))
           (#{"fire" "discard"} (nth segs 5)))
      (let [project  (keyword (nth segs 2))
            trigger  (keyword (nth segs 3))
            identity (java.net.URLDecoder/decode ^String (nth segs 4) "UTF-8")
            {:keys [refused]} (if (= "fire" (nth segs 5))
                                (control/fire-held! project trigger identity)
                                (control/discard-held! project trigger identity))]
        (ops-fragment-response req refused))

      ;; POST /ops/... — ambient ops levers (halt/resume, breaker clear, fire).
      ;; Every lever responds with the refreshed ops fragment + rail status.
      (= "ops" (first segs))
      (do
        (cond
          (= ["ops" "halt"] segs)   (control/halt! {:source :user :note "from dashboard"})
          (= ["ops" "resume"] segs) (control/resume!)
          ;; /ops/breakers/:project/:trigger/clear — an automatic trip only
          (and (= 5 (count segs)) (= "breakers" (second segs)) (= "clear" (nth segs 4)))
          (control/clear-breaker! (keyword (nth segs 2)) (keyword (nth segs 3)))
          ;; /ops/breakers/:project/:trigger/resume — a person's pause
          (and (= 5 (count segs)) (= "breakers" (second segs)) (= "resume" (nth segs 4)))
          (control/resume-trigger! (keyword (nth segs 2)) (keyword (nth segs 3)))
          ;; /ops/fire/:project/:trigger — placeholder values ride the JSON signal body
          (and (= 4 (count segs)) (= "fire" (second segs)))
          (let [project (keyword (nth segs 2))
                tname   (keyword (nth segs 3))
                trig    (->> (control/triggers-for project)
                             (filter #(= tname (:name %))) first)
                ks      (control/trigger-placeholders (or (:payload trig) "{}"))
                body*   (parse-json-body body)
                payload (into {} (for [k ks]
                                   [k (str (get body* (keyword (views/fire-signal tname k)) ""))]))]
            (control/fire! project tname payload))
          :else nil)
        (ops-fragment-response req))

      ;; POST /_catalog/nowhere/… — where a catalog scene's buttons post. Every control a
      ;; block renders is present and shaped exactly as it is on a real page; this is what
      ;; makes clicking one change nothing. Nothing is read and nothing is written.
      (and (= "_catalog" (first segs)) (= "nowhere" (second segs)))
      {:status 204 :headers {}}

      :else
      (html-response 404 (views/not-found-page (acting))))))

(defn- ws-redirect
  "302 to the workstream's own page — where a gate is answered."
  [project ws-id]
  {:status 302 :headers {"Location" (str "/workstreams/" project "/" ws-id)}})

;; ---------------------------------------------------------------------------
;; The page list

(defn ^{:malli/schema [:=> [:cat] :map]}
  page-routes
  "Every page the dashboard renders to a browser, and every route it answers that a census leaves
   out, with why. `:pages` are `{:path :title}`; a parameterised one also carries `:instance`, called with
   `{:project p}` to answer one concrete path of it (nil when there is none), and `:found-by`,
   saying how. `:left-out` are `{:route :why}`. What a census measures.

   Kept by hand beside `handle-get`, which dispatches on the path by `case`: a page route added
   there and not here is not measured. nido.ui.server-pages-test renders every page listed here
   through `handle-request`, and fails on a route server.clj names that is on neither list."
  []
  {:pages
   [{:path "/" :title "Needs you"}
    {:path "/workstreams" :title "Workstreams board"}
    {:path "/workstreams/:project/:ws-id" :title "A workstream's page"
     :instance (fn [{:keys [project]}]
                 (some->> (work/newest-workstream project) (str "/workstreams/" (name project) "/")))
     :found-by "the project's newest workstream the core holds (work/newest-workstream)"}
    {:path "/operations" :title "Operations"}
    {:path "/operations/recovery" :title "Session recovery"}
    {:path "/operations/machine" :title "Machine"}
    {:path "/operations/queues" :title "Queues"}
    {:path "/operations/schedules" :title "Schedules"}
    {:path "/operations/spend" :title "Spend"}
    {:path "/operations/review-queue" :title "Review queue"}
    {:path "/operations/release" :title "nido release"}
    {:path "/structure" :title "Structure"}
    {:path "/structure/establish" :title "Establish"}
    {:path "/structure/drains" :title "Drains"}
    {:path "/structure/drains/:project/:ws-id" :title "A drain's page"
     :instance (fn [{:keys [project]}]
                 (some->> (first (remove :unreadable (work/drains (name project))))
                          :ws-id (str "/structure/drains/" (name project) "/")))
     :found-by "the project's first open drain (work/drains)"}
    {:path "/presentation" :title "Presentation"}
    {:path "/domain" :title "Domain"}
    {:path "/functionality" :title "Functionality"}
    {:path "/development" :title "Development"}
    {:path "/_catalog" :title "Component catalog"}]
   :left-out
   [{:route "/_enter"
     :why "hands a browser the clutch's key and goes on to the board: a page only at the address `nido ui:open` prints, refused without the key"}
    {:route "/_guest/…"
     :why "the address a frame loads a forwarded app at, standing for that app's own route here"}
    {:route "/favicon.png, /favicon.ico, /nido-logo.png" :why "images a page loads, not pages"}
    {:route "/qa/screenshot/:digest" :why "a QA walk's screenshot, an image a pane loads, not a page"}
    {:route wire/bundle-path :why "Datastar, the script every page loads, not a page"}
    {:route "/_dock/:asset" :why "the dock frame's scripts and styles, which a page loads, not pages"}
    {:route "/_live" :why "the one stream a page opens once it has loaded, pushing the fragments it names"}
    {:route "/system, /drains, /gate/:project/:ws-id" :why "redirects to a listed page"}
    {:route "/_fragment/…" :why "SSE fragments a page's own polls request after it has loaded"}
    {:route "/structure/explorer/:project/…"
     :why "fukan's explorer, forwarded; loaded inside /structure's frame"}
    {:route "/domain/explorer/:project/…"
     :why "fukan's explorer drawing the vocabulary, forwarded; loaded inside /domain's frame"}
    {:route "/presentation/app/:project/…"
     :why "the project's own catalog app, forwarded; loaded inside /presentation's frame"}
    {:route "/_catalog/preview/…"
     :why "the catalog's preview, forwarded; loaded inside /_catalog's frame"}
    {:route "/_chat/…, /_catalog/chat/…"
     :why "the side chats' streams and posts, opened by a page once it has loaded"}]})

(defn- handle-get [{:keys [uri] :as req}]
  (let [segments (parse-path uri)]
    (case segments
      ;; GET /favicon.{png,ico} — the nido icon (browsers auto-request .ico)
      ["favicon.png"] (png-resource-response "favicon.png")
      ["favicon.ico"] (png-resource-response "favicon.png")
      ;; GET /nido-logo.png — looser circular mark for the rail home button
      ["nido-logo.png"] (png-resource-response "nido-logo.png")

      ;; GET / — Needs you (home): the list, and beside it the pane of the workstream ?sel=
      ;; names, so a person works the list without leaving it.
      []
      (let [vs     (view-state req)
            screen (with-chat-rows (needs-screen vs))]
        (page-response (:scope vs) (views/needs-page (rail-ctx req :needs (:scope vs) screen) screen)))

      ;; GET /_catalog — the component catalog and its chat. Linked from nothing: a dev surface
      ;; a person reaches by typing it, served on every dashboard rather than behind a flag that
      ;; would make two dashboards differ. Its scene page reads nothing but its query string; the
      ;; chat beside it is nido.ui.catalog.chat's.
      ["_catalog"]
      ;; its script and its scenes' posts are relative, so they need the page without a slash
      (if (str/ends-with? uri "/")
        {:status 302 :headers {"Location" (str "/_catalog" (some->> (:query-string req) (str "?")))}}
        (html-response 200 (catalog-chat/page (:query-string req)
                                            ;; The catalog's own chat is the panel here; the
                                            ;; dashboard's would be a second one beside it.
                                            #(let [vs (view-state req)]
                                               (dissoc (rail-ctx req :development (:scope vs) (needs-screen vs))
                                                       :side-chat)))))

      ;; GET /development — pages for working on the dashboard itself, one tile each
      ["development"]
      (let [vs (view-state req)]
        (page-response (:scope vs) (views/development-page
                                    (rail-ctx req :development (:scope vs) (needs-screen vs)))))

      ;; GET /structure — the focused project's declared design on main, in fukan's explorer
      ["structure"]
      (let [vs (view-state req)]
        (page-response (:scope vs) (views/structure-page
                                    (rail-ctx req :structure (:scope vs) (needs-screen vs))
                                    (structure/ensure! (:scope vs))
                                    structure/default-view)))

      ;; GET /presentation — the focused project's component catalog, as its own app serves it
      ["presentation"]
      (let [vs (view-state req)]
        (page-response (:scope vs) (views/presentation-page
                                    (rail-ctx req :presentation (:scope vs) (needs-screen vs))
                                    (presentation/target (:scope vs)))))

      ;; GET /domain — the focused project's Lexicon vocabulary on main, as fukan reads it
      ;; (?reread=1 reads a reading fukan did not finish again, then lands on the plain page so
      ;; the page's own reload while it reads never asks again)
      ["domain"]
      (let [vs (view-state req)]
        (if (re-find #"(?:^|&)reread=1(?:&|$)" (str (:query-string req)))
          (do (domain/ensure! (:scope vs) {:reread? true})
              {:status 302 :headers {"Location" (str "/domain?scope="
                                                     (java.net.URLEncoder/encode (str (:scope vs)) "UTF-8"))}})
          (page-response (:scope vs) (views/domain-page
                                      (rail-ctx req :domain (:scope vs) (needs-screen vs))
                                      (domain/ensure! (:scope vs))
                                      domain/default-view))))

      ;; GET /functionality — the focused project's other slice. Nothing populates it yet; the
      ;; board (/workstreams) holds the work meanwhile.
      ["functionality"]
      (let [vs (view-state req)]
        (page-response (:scope vs) (views/slice-page
                                    (rail-ctx req (:surface vs) (:scope vs) (needs-screen vs))
                                    (:surface vs))))

      ;; GET /system — dissolved; the rail lost the destination, redirect callers on.
      ["system"]
      {:status 302 :headers {"Location" "/workstreams"}}

      ;; GET /workstreams — overview (selection, if any, comes from ?sel=)
      ["workstreams"]
      (let [vs     (view-state req)
            screen (derive-screen vs)]
        (page-response (:scope vs) (views/workstreams-page (rail-ctx req :workstreams (:scope vs) screen) screen)))

      ;; GET /structure/establish — the Structure slice's Establish tab: each Establish workstream
      ;; of the focused project, and the start of one
      ["structure" "establish"]
      (let [vs (view-state req)]
        (page-response (:scope vs) (views/establish-page
                                    (rail-ctx req :structure (:scope vs) (needs-screen vs))
                                    (work/establishes (:scope vs)))))

      ["_fragment" "establish"]
      (let [scope (:scope (view-state req))]
        (sse-response (sse-fragment (views/establish-fragment (work/establishes scope) nil scope))))

      ;; GET /structure/drains — the Structure slice's drains: each open drain of the focused
      ;; project with its slices beneath it
      ["structure" "drains"]
      (let [vs (view-state req)]
        (page-response (:scope vs) (views/drains-page
                                    (rail-ctx req :structure (:scope vs) (needs-screen vs))
                                    (work/drains (:scope vs))
                                    (filterv #(= :established (:state %)) (work/establishes (:scope vs))))))

      ;; GET /drains — where the drains page lived before it joined the Structure slice
      ["drains"]
      {:status 302 :headers {"Location" (str "/structure/drains"
                                             (when-let [q (:query-string req)] (str "?" q)))}}

      ["_fragment" "drains"]
      (let [scope (:scope (view-state/parse req))]
        (sse-response (sse-fragment (views/drains-fragment (work/drains scope) nil scope))))

      ;; GET /_fragment/workstreams — SSE workstreams refresh
      ["_fragment" "workstreams"]
      (workstreams-fragment-response (derive-screen (view-state req)))

      ;; GET /_fragment/needs — queue + badge, across every project
      ["_fragment" "needs"]
      (needs-fragment-response (with-chat-rows (needs-screen (view-state req))))

      ;; GET /operations — the home: one card per operational concern
      ["operations"]
      (html-response 200 (views/operations-home-page
                          (let [vs (view-state req)] (rail-ctx req :operations (:scope vs) (needs-screen vs)))
                          (operations-home-cards)))

      ;; GET /_fragment/operations — SSE card-grid refresh
      ["_fragment" "operations"]
      (operations-home-fragment-response)

      ;; GET /operations/machine?window=1h|24h|7d — what nido's work used of the machine
      ["operations" "machine"]
      (let [w               (machine-window req)
            [machine taken] (machine-model w)]
        (html-response 200 (views/machine-page
                            (let [vs (view-state req)]
                              (assoc (rail-ctx req :operations (:scope vs) (needs-screen vs)) :window w))
                            machine taken)))

      ["_fragment" "operations" "machine"]
      (let [[machine taken] (machine-model (machine-window req))]
        (sse-response (sse-fragment (views/machine-fragment machine taken))))

      ;; GET /operations/queues — what the factory's Jobs wait on now
      ["operations" "queues"]
      (let [[model ages] (queues-model)]
        (html-response 200 (views/queues-page
                            (let [vs (view-state req)] (rail-ctx req :operations (:scope vs) (needs-screen vs)))
                            model ages)))

      ["_fragment" "operations" "queues"]
      (let [[model ages] (queues-model)]
        (sse-response (sse-fragment (views/queues-fragment model ages))))

            ;; GET /operations/spend — where tokens and wall clock went
      ["operations" "spend"]
      (let [subject       (spend-subject req)
            [spend taken] (spend-model subject)]
        (html-response 200 (views/spend-page
                            (let [vs (view-state req)]
                              (assoc (rail-ctx req :operations (:scope vs) (needs-screen vs))
                                     :spend-query (spend-query subject) :spend-ws (second subject)))
                            spend taken)))

      ["_fragment" "operations" "spend"]
      (let [[spend taken] (spend-model (spend-subject req))]
        (sse-response (sse-fragment (views/spend-fragment spend taken))))

      ;; GET /operations/schedules — every scheduled trigger, its next fire and its last run
      ["operations" "schedules"]
      (html-response 200 (views/schedules-page
                          (let [vs (view-state req)] (rail-ctx req :operations (:scope vs) (needs-screen vs)))
                          (schedules-model)))

      ["_fragment" "operations" "schedules"]
      (sse-response (sse-fragment (views/schedules-fragment (schedules-model))))

      ;; GET /operations/recovery — session recovery and its activity feed
      ["operations" "recovery"]
      (html-response 200 (views/recovery-page
                          (let [vs (view-state req)] (rail-ctx req :operations (:scope vs) (needs-screen vs)))
                          (session-recovery (feed-position req))))

      ["_fragment" "operations" "recovery"]
      (recovery-fragment-response (feed-position req))

      ;; GET /operations/release — the release this clutch runs, how it stands to main, its update
      ["operations" "release"]
      (let [[standing taken] (release-standing)]
        (html-response 200 (views/release-page
                            (let [vs (view-state req)] (rail-ctx req :operations (:scope vs) (needs-screen vs)))
                            standing (last-update) taken)))

      ["_fragment" "operations" "release"]
      (release-fragment-response)

      ;; GET /operations/review-queue — run the grooming and go through its plan
      ["operations" "review-queue"]
      (let [qs (review-queues)]
        (html-response 200 (views/review-queue-page
                            (let [vs (view-state req)] (rail-ctx req :operations (:scope vs) (needs-screen vs)))
                            qs (requested-projects qs))))

      ["_fragment" "operations" "review-queue"]
      (review-queue-fragment-response)

      ;; GET /_fragment/rail — the top bar's live bits alone: the poll of a page whose own
      ;; list poll does not patch them (views/topbar).
      ["_fragment" "rail"]
      (sse-response (sse-fragment (rail-status (:scope (view-state req)) (read-tally))))

      ;; GET /_fragment/ops — SSE ops-panel refresh (patches #ops-panel + rail).
      ;; Scope rides ?scope=, parsed the same way every other view-state is —
      ;; so the shell's poll (see views/shell) patches the focused project's counts
      ;; rather than another project's.
      ["_fragment" "ops"]
      (ops-fragment-response req)

      ;; Otherwise, dispatch on structure
      (cond
        ;; GET /structure/drains/:project/:ws-id?tab= — one drain's page, on the tab the URL names
        (and (= 4 (count segments)) (= ["structure" "drains"] (subvec segments 0 2)))
        (let [vs      (view-state req)
              project (nth segments 2)]
          (page-response (:scope vs)
                         (views/drain-page (rail-ctx req :structure (:scope vs) (needs-screen vs))
                                           (work/drain project (nth segments 3))
                                           (drain-tab req))))

        ;; GET /_fragment/drain/:project/:ws-id?tab= — SSE refresh of that tab (patches #drain-tab)
        (and (= 4 (count segments)) (= ["_fragment" "drain"] (subvec segments 0 2)))
        (sse-response (drain-tab-events (nth segments 2) (nth segments 3) (drain-tab req) nil))

        ;; GET /_fragment/workstream/:project/:ws-id — SSE pane refresh (patches #ws-pane)
        (and (= 4 (count segments)) (= "_fragment" (first segments)) (= "workstream" (nth segments 1)))
        (ws-pane-fragment-response (nth segments 2) (nth segments 3) (view-state req))

        ;; GET /_fragment/workstream-page/:project/:ws-id — SSE refresh of the workstream's own
        ;; page (patches #ws-pane, #ws-pane-tail and #ws-ask; never the dock frame around them)
        (and (= 4 (count segments)) (= "_fragment" (first segments)) (= "workstream-page" (nth segments 1)))
        (ws-page-fragment-response (nth segments 2) (nth segments 3) (view-state req))

        ;; GET wire/bundle-path — the script every page loads, the release's own copy
        (= wire/bundle-path uri)
        (wire/bundle)

        ;; GET /_dock/:asset — the dock frame's scripts and styles (nido.libraries.dock.frame/asset)
        (and (= 2 (count segments)) (= "_dock" (first segments)))
        (if-let [{:keys [content-type body]} (frame/asset (second segments))]
          {:status 200 :headers {"Content-Type" content-type "Cache-Control" "no-cache"} :body body}
          {:status 404 :headers {"Content-Type" "text/plain"} :body "not found"})

        ;; GET /workstreams/:project/:ws-id — the workstream's own page: its pane alone. The
        ;; workstream it shows is the selection view-state/parse reads off the path, the one
        ;; the chat beside it reads; the focus follows that workstream's project. The screen
        ;; is the board's with this workstream selected, so the pane is drawn from the same
        ;; value.
        (and (= 3 (count segments)) (= "workstreams" (first segments)))
        (let [parsed  (view-state req)
              project (get-in parsed [:selection :project])
              vs      (assoc parsed :scope project)
              screen  (derive-screen vs)]
          (page-response project (views/workstream-page (rail-ctx req :workstreams project screen) screen)))

        ;; GET /qa/screenshot/:digest — a QA walk's screenshot, through the work plane, as the
        ;; image its bytes are. A digest names its bytes, so it never changes.
        (and (= 3 (count segments)) (= ["qa" "screenshot"] (subvec segments 0 2)))
        (qa-screenshot-response (nth segments 2))

        ;; GET /gate/:project/:ws-id — legacy deep link → the workstream it names
        (and (= 3 (count segments)) (= "gate" (first segments)))
        (ws-redirect (nth segments 1) (nth segments 2))

        :else
        (html-response 404 (views/not-found-page (acting)))))))

(defn- below-prefix
  "The rest of `uri`, a path, below its first three segments, as it was written: a slash it ends in and
   an empty segment are the app's to read, and one it sends to itself with a slash would else be
   asked again without it for ever."
  [uri]
  (str (second (re-find #"^/*(?:[^/]+/+){2}[^/]+/(.*)$" (str uri)))))

(defn- presentation-forward
  "A request under /presentation/app/<project>/, whatever its method, answered by that project's
   catalog app; nil for any other. The bare prefix redirects to its slash, because a catalog's
   requests are relative and resolve under it only then."
  [{:keys [uri request-method query-string body headers] :as req}]
  (let [segs (parse-path uri)]
    (when (and (<= 3 (count segs)) (= ["presentation" "app"] (subvec segs 0 2)))
      (cond
        (and (= 3 (count segs)) (not (str/ends-with? uri "/")))
        {:status 302 :headers {"Location" (str uri "/" (some->> query-string (str "?")))}}

        (not (#{:get :post} request-method))
        {:status 405 :headers {"Allow" "GET, POST"} :body ""}

        :else
        (person-key/passed-on req (presentation/forward (java.net.URLDecoder/decode ^String (nth segs 2) "UTF-8")
                              {:method       request-method
                               :path         (below-prefix uri)
                               :query-string query-string
                               :body         (some-> body slurp)
                               :content-type (get headers "content-type")}))))))

(defn- explorer-forward
  "A request under /structure/explorer/<project>/ or /domain/explorer/<project>/, answered by the
   explorer that slice shows; nil for any other. Its requests are relative, so the bare prefix
   redirects to its slash."
  [{:keys [uri request-method query-string] :as req}]
  (let [segs (parse-path uri)
        ask  (when (<= 3 (count segs))
               (case (subvec segs 0 2)
                 ["structure" "explorer"] structure/forward
                 ["domain" "explorer"]    domain/forward
                 nil))]
    (when ask
      (cond
        (not (#{:get :head} request-method))
        {:status 405 :headers {"Allow" "GET"} :body ""}

        (and (= 3 (count segs)) (not (str/ends-with? uri "/")))
        {:status 302 :headers {"Location" (str uri "/" (some->> query-string (str "?")))}}

        :else
        (person-key/passed-on req (ask (nth segs 2) (below-prefix uri) query-string))))))

(defn- guest-forward
  "Request `req` passed on to the guest's app its path names; nil where it names none. All a guest's
   request reaches (`handle-request`)."
  [req]
  (or (catalog-chat/preview-forward req (typed-nido))
      (presentation-forward req)
      (explorer-forward req)))

(defn- key-cookie
  "The name of the cookie an earlier release had a browser hold the clutch's dashboard key in, which
   authorizes nothing and is cleared wherever it is still sent (`without-old-cookie`)."
  []
  (str "nido_key_" (str/replace (str (or (System/getenv "NIDO_CLUTCH") "legacy")) #"[^A-Za-z0-9_]" "_")))

(defn- without-old-cookie
  "Response `resp` to `req`, telling a browser that still sends `key-cookie` to forget it: a browser
   sends a cookie to every port of its host name, so whatever else is published on localhost is
   handed the key in it."
  [{:keys [headers]} resp]
  (cond-> resp
    (and (map? resp) (re-find (re-pattern (str "(?:^|;\\s*)" (key-cookie) "=")) (str (get headers "cookie"))))
    (assoc-in [:headers "Set-Cookie"] (str (key-cookie) "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0"))))

(defn- same-key? [a b]
  (boolean (and (string? a) (string? b)
                (java.security.MessageDigest/isEqual (.getBytes ^String a "UTF-8") (.getBytes ^String b "UTF-8")))))

(defn- dead-end?
  "Whether `req` is a post to /_catalog/nowhere, where a catalog scene's controls post and nothing is
   read or written."
  [{:keys [request-method uri]}]
  (and (= :post request-method) (= ["_catalog" "nowhere"] (take 2 (parse-path uri)))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string]] [:maybe :map]]}
  person-key-refusal
  "The response refusing request `req` for want of the clutch's dashboard key `the-key`
   (`runtime/ui-key`), or nil where it may go on: every request that is not a read (GET, HEAD) —
   an answer, a hold, an Update, a session verb — carries the key as its x-nido-key header, which the
   dashboard's own pages send once the person's browser was handed it (`nido.ui.person-key`), and
   which no cookie stands in for. A guest's request (`person-key/guest?`) goes to its own app and to
   nothing of the dashboard's, and a scene's post to the catalog's dead end does nothing: neither acts
   on nido, and neither is asked for it. A read asks for none and acts on nothing, though opening a chat's stream
   or an explorer by GET can start its agent's container, held to its memory cap; no other GET starts one. Outside the runtime, where there is no key, nothing is asked. In
   it, a key that cannot be read refuses every such request. Pure."
  [{:keys [request-method headers] :as req} the-key]
  (when (and (not (#{:get :head} request-method))
             (container/runtime?)
             (not (person-key/guest? req))
             (not (dead-end? req))
             (not (same-key? the-key (get headers "x-nido-key"))))
    {:status 403 :headers {"Content-Type" "text/plain; charset=utf-8"}
     :body (if (preview/previewing?)
             "nido: this is a preview of a session's code, which only reads: nothing pressed here acts.\n"
             (str "nido: this browser has not been given the dashboard's key, so it reads but does not act.\n"
                  "On the machine the clutch runs on, run\n  " (key-command) "\nand open the address it prints in this browser.\n"))}))

(defn- enter-route
  "/_enter?key=<key>: the address `nido ui:open` prints. With the clutch's key it answers the page that
   keeps it in this browser's storage for the dashboard's origin (`person-key/enter-page`), never
   stored by a cache nor named to another site; with any other, 403."
  [{:keys [uri query-string]} the-key]
  (when (= "/_enter" uri)
    (let [k (some->> query-string (re-find #"(?:^|&)key=([0-9a-f]+)") second)]
      (if (same-key? the-key k)
        {:status 200 :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"
                               "Referrer-Policy" "no-referrer"}
         :body (person-key/enter-page)}
        {:status 403 :headers {"Content-Type" "text/plain; charset=utf-8"} :body "nido: not the dashboard's key\n"}))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  wrap-person-key
  "Wrap a handler so a request that acts goes on only with the clutch's dashboard key
   (`person-key-refusal`), /_enter hands a browser that key (`enter-route`), and a cookie an earlier
   release kept it in is cleared (`without-old-cookie`). A key that could not be read (`runtime/ui-key`)
   lets nothing act, and why is printed."
  [handler]
  (fn [req]
    (let [k (when (container/runtime?)
              (try (runtime/ui-key)
                   (catch Exception e (binding [*out* *err*] (println "[nido] the dashboard's key:" (ex-message e))) nil)))]
      (without-old-cookie req
                          (or (enter-route req k)
                              (person-key-refusal req k)
                              (handler req))))))

(def ^:private page-policy
  "The Content-Security-Policy of the dashboard's own pages: Datastar and the dock's scripts from the
   dashboard itself, and the inline scripts its pages carry."
  (wire/script-policy [(person-key/script) (catalog/host-script) (catalog-page/picker-script)]))

(defn ^{:malli/schema [:=> [:cat fn?] fn?]}
  wrap-page-policy
  "Wrap a handler so every page it answers runs the dashboard's own scripts alone (`page-policy`): the
   key its browser holds is readable to any script of it. Any other answer runs none
   (`wire/inert-headers`), and none is taken for another type than it says. One that
   carries a policy keeps it: a guest, which has no origin. A stream that stays open writes
   its own head (`nido.ui.live`, the chat host), and says the same."
  [handler]
  (fn [req]
    (let [resp (handler req)
          type (str/lower-case (str (get-in resp [:headers "Content-Type"])))]
      (cond-> resp
        (map? resp)
        (update :headers #(merge (cond (str/starts-with? type "text/html") (assoc wire/inert-headers "Content-Security-Policy" page-policy)
                                       (str/starts-with? type "text/event-stream") (dissoc wire/inert-headers "Content-Security-Policy")
                                       :else wire/inert-headers)
                                 %))))))

(def ^:private named-in-paths
  "Where a path names a project, and behind it a workstream: what the path begins with, and how many
   names follow."
  [[["workstreams"] 2] [["gate"] 2] [["drains"] 2] [["establish"] 2] [["structure" "drains"] 2]
   [["_fragment" "workstream"] 2] [["_fragment" "workstream-page"] 2] [["_fragment" "drain"] 2]
   [["ops" "fleet"] 1] [["ops" "fire"] 1] [["ops" "breakers"] 1] [["ops" "held"] 1]
   [["operations" "review-queue"] 1]
   [["structure" "explorer"] 1] [["domain" "explorer"] 1] [["presentation" "app"] 1]])

(defn- names-nothing?
  "Whether path `uri` has, where a project or a workstream is named, what can be the name of none
   (`view-state/known-form`). Such a name is looked up nowhere."
  [uri]
  (let [segs (parse-path uri)]
    (boolean (some (fn [[start n]]
                     (when (= start (take (count start) segs))
                       (some (complement view-state/known-form) (take n (drop (count start) segs)))))
                   named-in-paths))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  handle-request [{:keys [request-method uri] :as req}]
  (cond
    (names-nothing? uri)
    {:status 404 :headers {"Content-Type" "text/plain; charset=utf-8"} :body "nido: no project or workstream has that name.\n"}

    (or (person-key/guest? req)
        ;; in a preview's process: its frame's request, which a dashboard passed on
        (and (preview/for-a-guest? req) (not (catalog-chat/of-the-scenes? req))))
    ;; no guest reaches what follows, whatever its path names
    (or (person-key/preflight req)
        (when (person-key/guest? req) (guest-forward req))
        {:status 404 :headers {"Content-Type" "text/plain; charset=utf-8"} :body "nido: nothing is served here.\n"})
    :else
    ;; The streams first: theirs are the responses that stay open.
    (or (when (and (= :get request-method) (= "/_live" (:uri req)))
          ;; through the var, so a redefined handler renders the next pass
          (live/stream req #'handle-request))
        (catalog-chat/handle! req)
        (side-chat/handle! req)
        (guest-forward req)
        (case request-method
          :post (handle-post req)
          ;; A GET is a render: its history derivations share one read of the runs.
          (work/with-request-read #(handle-get req))))))

;; ---------------------------------------------------------------------------
;; Whose requests are answered

(defn- clutch-name [] (System/getenv "NIDO_CLUTCH"))

(defn- own-names
  "The names the dashboard is reached by, lower-case: the loopback interface's, where a browser or a
   desk's forward finds it; in nido's runtime the dashboard's container's own, by which the clutch's
   other containers ask it; and in a preview's process those the preview is reached by
   (`preview/own-names`). Each exact: a session's app is under a name of localhost's too. The port
   is not asked for, since a desk may forward it to another."
  []
  (into #{"localhost" "127.0.0.1" "[::1]"}
        (map str/lower-case)
        (cond (preview/previewing?) (preview/own-names)
              (container/runtime?)  (some-> (clutch-name) not-empty runtime/names :dashboard vector))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  foreign-refusal
  "Why ring request `req` is not answered, in one line, or nil: any web page can make the browser it
   is open in send this server a request, and can point a name of its own at it.
   - Any request under a name that is not one of `own-names`.
   - One that may act — any method but GET and HEAD — which the browser says another origin's page
     sent: an Origin that is not the request's own Host, port included, since another port of this
     machine is another program's page, or a Sec-Fetch-Site other than same-origin and none.
   - One that only reads, which the browser says another origin's page makes for itself, in a frame,
     as an image or by a script: some start a helper process, and a framed page can be made to be
     clicked. A link followed into the dashboard is answered.
   A guest is a page of no origin (`person-key/as-guest`), so it says of itself what another site's
   page would; what tells them apart is the address it was handed. A request under one
   (`person-key/guest?`) whose Origin names none is the guest's, and goes to its app alone; one whose
   Origin names another page's is that page's, and refused whatever it does.
   A request that says nothing of these comes from no browser page, and is answered."
  [{:keys [request-method headers] :as req}]
  (let [header  (fn [k] (some-> (get headers k) str/trim not-empty str/lower-case))
        host    (header "host")
        origin  (header "origin")
        site    (header "sec-fetch-site")
        foreign (and site (not (#{"same-origin" "none"} site)))]
    (cond
      (and host (not ((own-names) (str/replace host #":\d*$" ""))))
      (str "the dashboard answers to localhost and 127.0.0.1, not to " host)

      (and (contains? #{nil "null"} origin) (person-key/guest? req))
      nil

      (and (person-key/guest? req) (not= origin (str "http://" host)))
      (str "only the app's own page may ask here; this came from " origin)

      (#{:get :head} request-method)
      (when (and foreign (not= "document" (header "sec-fetch-dest")))
        "another site's page asked for this, not a person following a link")

      (or foreign (and origin (not= origin (str "http://" host))))
      (str "only the dashboard's own pages may act; this came from " (or origin "another site's page")))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  wrap-own-pages
  "Wrap a handler so a request `foreign-refusal` names a reason for is refused with it, 403, before
   the handler sees it, and leaves one line in the daemon log. A request under a guest's address
   (`person-key/guest-address`) goes on as the guest's, for what that address stands for."
  [handler]
  (fn [asked]
    (if-let [why (foreign-refusal (person-key/guest-asked asked))]
      (do (println (str "[nido] refused " (name (:request-method asked)) " " (pr-str (:uri asked)) ": " (pr-str why)))
          {:status 403 :headers {"Content-Type" "text/plain; charset=utf-8"} :body (str "nido: " why ".\n")})
      (handler (person-key/guest-asked asked)))))

;; ---------------------------------------------------------------------------
;; Slow-request log

(def ^:private slow-request-ms
  "Wall-clock threshold, in milliseconds, above which a request is logged.

   NIDO_SLOW_REQUEST_MS overrides it; 0 logs every request, which is how you
   turn this into a plain access log for a session. The default sits above a
   healthy render (~300ms on an unloaded machine) and below the latency a person
   actually notices, so a quiet log is a real statement that the dashboard was
   fast rather than an artefact of a threshold nothing could cross."
  (or (some-> (System/getenv "NIDO_SLOW_REQUEST_MS") parse-long) 750))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  wrap-slow-request-log
  "Wrap a handler so requests slower than `slow-request-ms` print one line to the
   daemon log: when, what, how long, and the load average at the time.

   Timed around the handler alone, so the number is the server's own think-time
   and excludes the queueing and transfer a browser also sees. That is the point
   of measuring here rather than in the browser: a page that is slow in Chrome
   and fast in this log is slow for a reason outside this process, and the two
   measurements together say which.

   A failing handler is timed and logged too, then rethrown — an exception after
   a two-second stall is exactly the event worth having a line for, and swallowing
   it here would change what the server returns."
  [handler]
  (fn [req]
    (let [start (System/nanoTime)
          log!  (fn [_outcome]
                  ;; Nothing this does may reach the caller: a logger that can
                  ;; throw turns an observed request into a failed one, which is
                  ;; the one thing instrumentation must never do.
                  (try
                    (let [ms (/ (- (System/nanoTime) start) 1e6)]
                      (when (>= ms slow-request-ms)
                        (println (format "[nido] slow %-4s %6.0fms load=%s %s%s"
                                         (name (:request-method req :get))
                                         ms
                                         (if-let [l (proc/load-average)] (format "%.2f" l) "?")
                                         (:uri req)
                                         (if-let [q (:query-string req)] (str "?" q) "")))))
                    (catch Throwable _ nil)))]
      (try
        (let [resp (handler req)]
          (log! :ok)
          resp)
        (catch Throwable t
          (log! :error)
          (throw t))))))

;; ---------------------------------------------------------------------------
;; Server lifecycle

(defn- poll-key
  "What a polling fragment's response is read from, for `req` — its path, query string and focus
   cookie — when `req` is a GET of one of the fragments the board's pages poll: Needs you's, the
   board list's, or a workstream pane's. nil for every other request, and for one a dashboard passed on
   to this preview for a frame, which is answered less than a person's. Those fragments read nothing
   else of the request: view-state/parse reads only these three."
  [{:keys [request-method uri query-string headers] :as req}]
  (when (and (= :get request-method)
             (not (preview/for-a-guest? req))
             (let [segs (parse-path uri)]
               (or (#{["_fragment" "needs"] ["_fragment" "workstreams"]} segs)
                   (and (= 4 (count segs)) (= ["_fragment" "workstream"] (subvec segs 0 2))))))
    [uri query-string
     (some->> (get headers "cookie")
              (re-find (re-pattern (str "(?:^|;\\s*)" view-state/focus-cookie "=([^;]*)")))
              second)]))

(defonce ^:private polls-in-flight
  ;; poll-key -> the FutureTask computing that poll's response, while it computes.
  (java.util.concurrent.ConcurrentHashMap.))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  coalesce-polls
  "Wrap a handler so concurrent requests for the same polling fragment (`poll-key`) share one
   computation: a request arriving while one is computing is answered with that computation's
   response, or rethrows its failure, and starts none. The computation leaves the in-flight table
   before it finishes, so a request arriving after it has finished computes afresh — no response
   is answered from a computation that had finished before the request arrived. Every other
   request passes through."
  [handler]
  (fn [req]
    (if-let [k (poll-key req)]
      (let [self (volatile! nil)
            task (java.util.concurrent.FutureTask.
                  ^java.util.concurrent.Callable
                  (fn [] (try (handler req)
                              (finally (.remove ^java.util.concurrent.ConcurrentHashMap polls-in-flight
                                                k @self)))))
            _    (vreset! self task)
            prior (.putIfAbsent ^java.util.concurrent.ConcurrentHashMap polls-in-flight k task)
            ^java.util.concurrent.FutureTask t (or prior task)]
        (when-not prior (.run task))
        (try (.get t)
             (catch java.util.concurrent.ExecutionException e
               (throw (or (.getCause e) e)))))
      (handler req))))

(defonce ^:private server-atom (atom nil))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  start!
  "Start the dashboard server on `:port` of the interface NIDO_UI_BIND names — the loopback
   interface where it names none. In nido's runtime it names every interface of the dashboard's
   container (`nido.platform.runtime/role-argv`), which the runtime's host publishes on its own
   loopback alone; on the clutch's network every session and Job container reaches it as
   nido-<c>-dashboard, and only a holder of the clutch's key acts through it
   (`wrap-person-key`). From another machine it is reached through the port a desk forwards over
   its ssh connection, never over the network directly. The port is the session route's
   front (`session-route/front!`): a connection naming a session's app is joined
   to that app, every other to this server's own loopback port. Every request runs through
   handle-request and its wrappers — the refusal of other sites' requests before any that acts
   (`wrap-own-pages`), then the person's key, then the slow-request log around the poll
   coalescing — called through their vars, so a definition evaluated at the REPL
   answers the next request."
  [{:keys [port] :or {port 8800}}]
  (when-let [old @server-atom]
    (old))
  ;; The dashboard renders the board on every poll, so it holds its rows (`work/hold!`).
  (work/hold!)
  ;; Through the vars, on every request: a value captured here would go on answering with the code
  ;; the server started on, whatever the REPL redefines.
  ;; The published port is the session route's front, which joins a connection naming a session's
  ;; app to that app and every other to this server, on a loopback port of its own.
  (let [inner   (http/run-server (fn [req] ((#'wrap-page-policy (#'session-route/wrap (#'wrap-own-pages (#'wrap-person-key (#'wrap-slow-request-log (#'coalesce-polls #'handle-request)))))) req))
                                 {:ip "127.0.0.1" :port 0})
        front   (session-route/front! {:ip (or (System/getenv "NIDO_UI_BIND") "127.0.0.1") :port port
                                       :inner-port (:local-port (meta inner))})
        stop-fn (fn [] (front) (inner))]
    (reset! server-atom stop-fn)
    (println (str "[nido] Dashboard running at http://localhost:" port))
    ;; what a turn left owing that ended, or runs on, since the dashboard before this one went
    (future (try (side-chat/catch-up!) (catch Throwable _ nil)))
    stop-fn))

(defn ^{:malli/schema [:=> [:cat] :any]}
  stop! []
  (when-let [stop-fn @server-atom]
    (stop-fn)
    (reset! server-atom nil)
    (work/release!)
    (println "[nido] Dashboard stopped")))
