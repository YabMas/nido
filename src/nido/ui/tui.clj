(ns nido.ui.tui
  "Tiny charm.clj-based terminal UI over the existing session lifecycle.

   Screens:
     :projects   — registered projects (one row per project) → enter drills in
     :board      — the active project's workstreams grouped by stage, filtered by
                   origin (All/Notion/GitHub/Slack/Scratch) via Tab/←→.
                   ↵ opens the workstream's session; [i] drills into detail;
                   [s] opens the ops overlay (status + halt/breaker/fire/pickup levers).
     :workstream — the highlighted workstream's sessions; ↵ enters one in chat,
                   esc returns to the board.

   The TUI itself does no service work. Action keys queue an action into
   `exit-action` and quit the program; the bb task wrapper (`tasks.nido-tui`)
   exits charm's alt-screen, runs the matching `nido:session:*` verb in the
   normal terminal, and re-enters the TUI."
  (:require
   [babashka.fs :as fs]
   [charm.components.list :as item-list]
   [charm.components.spinner :as spinner]
   [charm.components.text-input :as text-input]
   [charm.components.viewport :as viewport]
   [charm.message :as msg]
   [charm.program :as program]
   [charm.style.core :as style]
   [clojure.string :as str]
   [nido.platform.charm-patch :as charm-patch]
   [nido.coordinator.control :as control]
   [nido.coordinator.view.runs :as runs-view]
   [nido.coordinator.view.workstreams :as wsv]
   [nido.notion.client :as client]
   [nido.platform.desk :as desk]
   [nido.platform.project :as project]
   [nido.coordinator.work :as work]
   [nido.ui.dev :as dev]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.links :as links]
   [nido.session.state :as state]
   [nido.ui.components.state :as ui-state]))

;; ---------------------------------------------------------------------------
;; Action channel: update-fn writes here before returning quit-cmd; the bb
;; task wrapper reads after `program/run` returns to decide what to run next.
;; Shape: :quit | [:enter p s target]
;;        | [:up p s] | [:down p s] | [:destroy p s]
;;        | [:add p s]
;;        target = :home | :worktree
;; `:enter` is the non-Warp fallback: it quits to the wrapper, which `cd`s the
;; parent shell. In Warp `enter-session` spawns a tab in-app and never queues —
;; nido stays up (see `lifecycle/warp?` / `lifecycle/spawn-tab!`).
;; ---------------------------------------------------------------------------

(def ^:private exit-action (atom :quit))

(defn- queue-action!
  "Set the pending action and return charm's quit command."
  [action]
  (reset! exit-action action)
  program/quit-cmd)

;; ---------------------------------------------------------------------------
;; Origin filter: the board is one stage-grouped list (nido.coordinator.work/grouped); the
;; workstream's origin is a badge per row and a filter, not a separate screen.
;; ---------------------------------------------------------------------------

(def ^:private origin-filters
  [{:id :all     :label "All"}
   {:id :notion  :label "Notion"}
   {:id :github  :label "GitHub"}
   {:id :slack   :label "Slack"}
   {:id :scratch :label "Scratch"}])

;; Facets are Notion-only classifiers. The selectors only appear and apply on
;; these origins. On :slack / :github / :scratch the facet-filter STATE is kept
;; but silently ignored, so tabbing Notion→Slack→Notion preserves the selection.
(def ^:private facet-bearing-origins #{:all :notion})

(defn- step-origin [id delta]
  (let [ids (mapv :id origin-filters)
        i   (.indexOf ids id)]
    (nth ids (mod (+ (max i 0) delta) (count ids)))))

(defn- step-facet
  "Cycle a single facet selector: :all → each present value → back to :all.
   `values` is the ordered value list (may include the :unclassified sentinel)."
  [current values delta]
  (let [opts (vec (cons :all values))
        i    (.indexOf opts current)]
    (nth opts (mod (+ (max i 0) delta) (count opts)))))

(defn- default-facet-filter
  "All dimensions set to :all for `project` (empty when no facets configured)."
  [project]
  (into {} (map (fn [k] [k :all])) (work/facet-dimensions project)))

;; ---------------------------------------------------------------------------
;; Data → list rows
;; ---------------------------------------------------------------------------

;; charm's list component assumes one line of description per item; embedding
;; an extra newline confuses the diff-based redraw and produces ghost rows
;; when the cursor moves. Keep descriptions to a single line and rely on
;; glyph + dim styling (charm wraps descriptions in :fg 240) for rhythm.

(defn- project-rows []
  (let [;; Up as the core knows it (`work/live-session-names`), not registered: a reboot or a
        ;; crash leaves an entry behind for every session it stopped.
        running-by-project (into {} (for [[name _] (project/list-projects)]
                                      [name (count (try (work/live-session-names name)
                                                        (catch Exception _ #{})))]))]
    (->> (project/list-projects)
         (sort-by key)
         (mapv (fn [[name {:keys [directory]}]]
                 (let [running (or (running-by-project name) 0)
                       glyph (if (pos? running) "●" "○")]
                   {:title (str glyph "  " name)
                    :description (str directory "    " running " running")
                    :data {:name name :directory directory}}))))))

;; ---------------------------------------------------------------------------
;; Workstreams surface — list (engagement groups) + detail (its sessions)
;; ---------------------------------------------------------------------------

(def ^:private group-header-style (style/style :fg style/yellow :bold true))

(defn- group-header
  "A section divider row. The leading newline puts a blank line ABOVE the header
   (the empty :description gives one BELOW it), so sections breathe; the title is
   coloured via `group-header-style`. `::group-header` keeps it non-actionable.
   The very first row's leading blank is stripped by strip-leading-blank."
  [label]
  {:title       (str "\n" (style/render group-header-style (str "── " label " ──")))
   :description ""
   :data        ::group-header})

(defn- strip-leading-blank
  "Drop the leading newline a group-header carries, so the list doesn't open with
   a blank line under the cursor. Only touches the first row's title."
  [rows]
  (if-let [r (first rows)]
    (cons (update r :title #(if (and (string? %) (str/starts-with? % "\n")) (subs % 1) %))
          (rest rows))
    rows))

;; ---------------------------------------------------------------------------
;; Board rows — spine board: nido.coordinator.work/grouped, badged by origin, origin-filtered.
;; ---------------------------------------------------------------------------

(def ^:private origin-badges
  {:notion "N" :github "G" :slack "S" :scratch "·"})

(defn- origin-badge [origin]
  (get origin-badges origin "?"))

(defn- doing-str
  "Whether a row is in progress, for a terminal: ● while anything runs on it, as the web
   board's mark says it. A merge only waiting its turn in the queue runs nothing, so it lights no
   dot. nil when nothing is underway, so the caller appends nothing at all."
  [{:keys [doing]}]
  (when (and doing (not= [:merge :queued] ((juxt :source :phase) doing))) "  ●"))

(defn- phase-str
  "`  [phase 2/3]` for a phased row, nil for an unphased one — which landing of
   the plan this is, beside where its work stands."
  [{:keys [current of]}]
  (when current (str "  [phase " current "/" of "]")))

(defn- status-str
  "`  ‹owed: agent · stalled›` — who owes the row's next move, the category the person is needed
   in when it is theirs, and whether anything is live: the facets of status the position does not
   carry. nil for a row status was not read for."
  [{:keys [status position]}]
  (when status
    (let [{:keys [owed-by needs live stalled]} status]
      (str "  ‹" (some-> position :at name) " · owed: " (name owed-by)
           (when needs (str " · " (ui-state/needs-words needs)))
           (cond live " · live" stalled " · stalled" :else "") "›"))))

(defn- badged-item-row
  "One workstream row for the spine board: origin badge + the wsv display string.
   wsv/format-row and wsv/promote-result-message (below) are display-only helpers
   intentionally NOT re-exported through the nido.coordinator.work facade — they are pure
   presentation formatters with no model logic."
  [r]
  {:title       (str (origin-badge (:origin r)) "  " (wsv/format-row r)
                     ;; What is underway RIGHT NOW, which the engagement
                     ;; substatus in format-row cannot say: it reports :active
                     ;; for a workstream whose agent is running and for one a
                     ;; human is simply sitting in. A :shipping row reads its
                     ;; merge phase from here too — the projection folds
                     ;; ship-substate in, so the merge-lane tag this replaced
                     ;; would have printed the same state a second time.
                     (doing-str r)
                     (status-str r)
                     (phase-str (:phase r)))
   ;; A row waiting on its gate says what the gate is, where the eye already
   ;; reads a row's second line; the gate is asserted from the dashboard or
   ;; `bb nido:phase:advance`.
   ;; The stable identifier leads it — ticket id, else worktree name: the label
   ;; is a generated title, never carries one, and moves when its basis does.
   :description (str (some-> (:tag r) (str "  "))
                     (or (when (= :awaiting-gate (:stage r))
                           (some->> (get-in r [:phase :exit :criterion]) (str "gate: ")))
                         (:last-activity r) ""))
   :data        r})

(defn- filter-origin
  "Keep only rows of `origin` (or all rows when `origin` is :all)."
  [origin rows]
  (if (= :all origin) rows (filterv #(= origin (:origin %)) rows)))

(defn- band-header
  "A foldable section divider carrying its band key (so the `space` toggle knows
   which band to flip) and a ▾/▸ fold marker. Non-actionable (no :ws-id)."
  [band-key collapsed? label n]
  (assoc (group-header (str (if collapsed? "▸" "▾") " " label " (" n ")"))
         :data {::band band-key}))

(defn- band-rows
  "Header + (when expanded) item rows for a stage band; nil when the band is
   empty so callers can `concat`. A collapsed band renders just its header.
   `row-fn` renders one row (default `badged-item-row`) — the winding-down
   band uses a different renderer (see `winddown-item-row`)."
  ([band-key label rows collapsed?] (band-rows band-key label rows collapsed? badged-item-row))
  ([band-key label rows collapsed? row-fn]
   (when (seq rows)
     (cons (band-header band-key collapsed? label (count rows))
           (when-not collapsed? (mapv row-fn rows))))))

(defn- winddown-item-row
  "One winding-down row: closed workstream still holding live sessions."
  [r]
  {:title (str (origin-badge (:origin r)) "  " (:label r)
               "  [closed:" (name (or (:outcome r) :done))
               " · " (count (:sessions r)) " live]")
   :description "d brings its sessions down"
   :data r})

(defn- board-rows*
  "`board-rows` once `project` is held: the list refresh, then its rows."
  [project origin collapsed facet-filter]
  (work/refresh-list! project)
  (let [g    (work/grouped project)
        keep #(->> (filter-origin origin %)
                   (filterv (fn [r]
                              (or (not (contains? facet-bearing-origins origin))
                                  (work/facet-match? facet-filter r)))))
        band (fn [k label rows] (band-rows k label (keep rows) (contains? collapsed k)))
        rows (concat
              (band :shipping         "Shipping"           (:shipping g))
              (band :in-progress      "In progress"        (:in-progress g))
              (band :awaiting-gate    "Awaiting gate"      (:awaiting-gate g))
              (band :triage           "Triage"             (get-in g [:triage :in-flight]))
              ;; Winding-down rows carry :origin (so the origin filter composes via
              ;; `keep`) but no :facets — an ACTIVE facet selection hides them
              ;; (facet-match? treats facet-less rows as non-matching then). Acceptable:
              ;; the band only disappears while you're actively slicing by facet.
              (band-rows :winding-down "Winding down" (keep (:winding-down g))
                         (contains? collapsed :winding-down) winddown-item-row))]
    (if (empty? rows)
      [{:title "No workstreams here. [n] new · [s] ops · [f via ops] fire"
        :description "" :data ::empty}]
      (vec (strip-leading-blank rows)))))

(defn- ^{:malli/schema [:=> [:cat :any :any [:? :any] [:? :any]] :any]} board-rows
  "Rows for the spine board: work/grouped, filtered by `origin` and `facet-filter`,
   as foldable bands with origin badges. A list refresh first (`work/refresh-list!`): the
   board is one of the renders that make one."
  ([project origin] (board-rows project origin #{} {}))
  ([project origin collapsed] (board-rows project origin collapsed {}))
  ([project origin collapsed facet-filter]
   (if (and (work/holding?) (not (work/held? project)))
     ;; The first build runs on the sweep's thread; making it here would freeze the
     ;; whole TUI for as long as it takes. The tick redraws once it is held.
     [{:title       (str "Reading " project "'s workstreams…")
       :description "the first read after an upgrade can take a minute"
       :data        ::loading}]
     (board-rows* project origin collapsed facet-filter))))

;; ---------------------------------------------------------------------------
;; charm list component
;; ---------------------------------------------------------------------------

(declare facet-strip)

;; Main list rows render title + description, so charm's :height is a count of
;; visible items, not terminal lines. Keep it bounded so list-update can advance
;; :offset when the cursor moves beyond the visible page.
(defn- main-list-height [state]
  (let [term-height (or (some-> state :size second) 28)
        facet-line? (and (= :board (:screen state))
                         (not (str/blank?
                               (facet-strip (:project state)
                                            (:origin state)
                                            (or (:facet-filter state) {})))))
        chrome (+ 5
                  (if (= :board (:screen state)) 1 0)
                  (if facet-line? 1 0)
                  (if (:status state) 1 0))]
    (max 1 (quot (max 2 (- term-height chrome)) 2))))

(defn- list-component
  ([items] (list-component nil items))
  ([state items]
   (item-list/item-list items
                        :height (main-list-height state)
                        :show-descriptions true
                        :cursor-style (style/style :fg style/cyan :bold true))))

(defn- ensure-list-cursor-visible [lst]
  (let [{:keys [cursor height]} lst
        total (count (:items lst))
        visible (if (or (zero? height) (<= total height)) total height)
        offset (cond
                 (zero? height) 0
                 (zero? total) 0
                 :else (max 0 (min (:offset lst)
                                   (max 0 (- total visible)))))]
    (cond
      (zero? total)
      (assoc lst :offset 0)

      (zero? height)
      (assoc lst :offset 0)

      (< cursor offset)
      (assoc lst :offset cursor)

      (>= cursor (+ offset visible))
      (assoc lst :offset (max 0 (- cursor visible -1)))

      :else
      (assoc lst :offset offset))))

;; Single-line picker list (no descriptions) for the modal choosers. Items are
;; `{:title <string> :data <value>}`; `enter` reads `selected-item`'s :data.
;; Replaces the per-modal cursor/up/down/clamp bookkeeping with the same list
;; component the main screens use.
(defn- picker-list [items]
  (item-list/item-list items
                       :show-descriptions false
                       :cursor-style (style/style :fg style/cyan :bold true)))

(defn- picker-selected
  "The :data of the highlighted picker item, or nil when empty."
  [state]
  (some-> (:picker (:modal-target state)) item-list/selected-item :data))

(defn- picker-route
  "Route a navigation key to the modal's picker list and store it back."
  [state msg]
  (let [[lst cmd] (item-list/list-update (:picker (:modal-target state)) msg)]
    [(assoc-in state [:modal-target :picker] lst) cmd]))

(defn- rebuild-list [state items]
  (assoc state :items items :list (list-component state items)))

(defn- refresh-list
  "Update the list's items IN PLACE via `item-list/set-items`, preserving the
   cursor (clamped when the list shrinks). Used by the live-refresh tick —
   unlike `rebuild-list`, which builds a fresh component and resets the cursor
   to the top (correct for screen switches, wrong for a timer repaint)."
  [state items]
  (let [cursor (get-in state [:list :cursor] 0)
        s      (assoc state :items items)]
    (update s :list (fn [lst]
                      (-> lst
                          (item-list/set-items items)
                          (item-list/set-height (main-list-height s))
                          (item-list/select cursor)
                          ensure-list-cursor-visible)))))

(defn- resize-current-list [state]
  (if (:list state)
    (update state :list #(-> %
                             (item-list/set-height (main-list-height state))
                             ensure-list-cursor-visible))
    state))

(defn- current-rows
  "Rows for the active screen — the source the live-refresh tick re-reads.
   On :board, dispatches on origin filter for the spine board.
   On :workstream, shows the detail rows for the highlighted workstream."
  [state]
  (case (:screen state)
    :board      (board-rows (:project state) (:origin state)
                            (or (:collapsed state) #{})
                            (or (:facet-filter state) {}))
    :workstream []
    :projects   (project-rows)))

;; ---------------------------------------------------------------------------
;; Screen transitions
;; ---------------------------------------------------------------------------

(defn- enter-projects [state]
  (-> state
      (assoc :screen :projects :project nil :status nil)
      (rebuild-list (project-rows))))

(defn- enter-board
  "Drill from the projects list into a project's board, on the :all origin."
  [state project-name]
  (let [s (assoc state :screen :board :project project-name :origin :all :status nil
                 :facet-filter (default-facet-filter project-name))]
    (rebuild-list s (current-rows s))))

(defn- enter-workstream
  "Drill from the workstreams list into one workstream's environment panel."
  [state ws-id label]
  (-> state
      (assoc :screen :workstream :ws-id ws-id :ws-label label :status nil)
      (rebuild-list [])))

(defn- set-origin
  "Switch the board to `origin` filter and rebuild the list.
   Clears any open modal and stale detail context."
  [state origin]
  (let [s (assoc state :screen :board :origin origin :status nil)]
    (-> s (rebuild-list (current-rows s))
        (dissoc :modal :modal-target :modal-input :ws-id :ws-label))))

(defn- set-facet
  "Set one facet dimension's selection and rebuild the board list."
  [state facet-key value]
  (let [s (assoc-in state [:facet-filter facet-key] value)]
    (rebuild-list s (current-rows s))))

(defn- cycle-facet
  "Cycle the Nth configured facet dimension (0-based) by `delta`. No-op when the
   project has fewer than N+1 dimensions."
  [state n delta]
  (let [dims (work/facet-dimensions (:project state))]
    (if-let [k (get dims n)]
      [(set-facet state k (step-facet (get-in state [:facet-filter k] :all)
                                      (work/facet-values (:project state) k)
                                      delta)) nil]
      [state nil])))

(defn- selected-data [state]
  (some-> (item-list/selected-item (:list state)) :data))

(defn- selected-workstream
  "The highlighted workstreams-list row when it's a real workstream (carries
   :ws-id); nil for group-header / empty sentinels."
  [state]
  (let [d (selected-data state)]
    (when (and (map? d) (:ws-id d)) d)))

(defn- selected-band
  "The band key of the highlighted header row, or nil when the cursor isn't on a
   foldable band header."
  [state]
  (::band (selected-data state)))

;; ---------------------------------------------------------------------------
;; Elm: init / update / view
;; ---------------------------------------------------------------------------

;; Live-refresh: a self-perpetuating tick re-reads the active screen's rows on
;; an interval so the dashboard (run states, coordinator status, session ports)
;; stays current without a keypress. The fn blocks in a core.async go block
;; (charm's execute-cmd!), parking one go-pool thread — fine because exactly one
;; tick is ever in flight: we only re-arm on receipt.
(def ^:private refresh-ms 1500)

;; The board is rebuilt on a tick only when `work/board-stamp` has moved, or this
;; long after its last rebuild. The TUI holds its rows (`work/hold!`), which the
;; core's feed and the sweep keep current, and the stamp is the rows' version: it
;; moves when one changed. The clock is the backstop behind it.
(def ^:private board-backstop-ms 30000)

;; The board's tick does not poll: it waits to be nudged — by the held rows' version
;; moving (`work/on-commit!` tells it), a catch-up, or a key the person pressed, so a
;; screen they switch to is not left waiting behind it — or the backstop.
(defonce ^:private nudge (Object.))

(defonce ^{:private true
           :doc "How many nudges there have been: a tick waits for it to pass the count it read
                 before its rebuild, so a nudge sent while no tick waits is not lost."}
  nudges
  (atom 0))

(defn- nudge! []
  (swap! nudges inc)
  (locking nudge (.notifyAll ^Object nudge)))

(defn- await-nudge
  "Return once there has been a nudge since `seen` (a count of `nudges`) — at once when there
   already has — or after `ms`."
  [seen ms]
  (let [deadline (+ (System/currentTimeMillis) (long ms))]
    (locking nudge
      (loop []
        (let [left (- deadline (System/currentTimeMillis))]
          (when (and (= seen @nudges) (pos? left))
            (.wait ^Object nudge (long left))
            (recur)))))))

(defn- listen-for-moves!
  "Nudge the board's tick whenever this process's held rows move, or a catch-up lands."
  []
  (work/on-commit! ::board
                   (fn [k] (when (or (nil? k) (= k [:outside :nido.coordinator.work/held-version]))
                             (nudge!)))))

(defn- tick-rows
  "The live-refresh tick's rebuild at wall-clock `now` (ms): `state` with fresh
   rows, or unchanged when the board's inputs are unchanged and the backstop has
   not elapsed. Every other screen is cheap to read and is rebuilt every tick."
  [state now]
  (if (or (not= :board (:screen state))
          ;; Still being built on the sweep's thread: the placeholder, and no refresh
          ;; that would make the build here.
          (and (work/holding?) (not (work/held? (:project state)))))
    (refresh-list state (current-rows state))
    ;; The list refresh first, so the stamp is the held rows' version after it: a tick that
    ;; read the stamp before refreshing would never see what only a refresh reaches.
    (let [_      (work/refresh-list! (:project state))
          stamp' (work/board-stamp (:project state))
          {:keys [stamp built-at]} (::board-tick state)]
      (if (and (= stamp' stamp) built-at (< (- now built-at) board-backstop-ms))
        state
        (-> (refresh-list state (current-rows state))
            (assoc ::board-tick {:stamp stamp' :built-at now}))))))

(defn- tick
  "`tick-rows`, surviving a refresh that throws. The TUI is one loop, so a throw escaping a tick
   ended it — on every core upgrade a landing leaves owed, which restarts the core and leaves its socket gone for a few
   seconds. A failed tick keeps the rows on screen, says why on the status line, and the next
   tick tries again; the first that succeeds clears the message it left."
  [state now]
  (try
    (let [s (tick-rows state now)]
      (if (::tick-fault s)
        (cond-> (dissoc s ::tick-fault) (= (::tick-fault s) (:status s)) (dissoc :status))
        s))
    (catch Throwable t
      (let [why (if (= :unreachable (:core (ex-data t)))
                  "⚠ the core is not answering (restarting?) — showing what was last read; retrying"
                  (str "⚠ refresh failed: " (ex-message t) " — retrying"))]
        (assoc state :status why ::tick-fault why)))))

(defn- tick-cmd
  "The next live-refresh tick: on the board, once there has been a nudge since `seen` (`nudges`,
   read before the tick it follows rebuilt) or the backstop passes; on any other screen, after
   `refresh-ms`."
  ([] (tick-cmd nil @nudges))
  ([state seen]
   (program/cmd (fn []
                  (if (= :board (:screen state))
                    (await-nudge seen board-backstop-ms)
                    (Thread/sleep refresh-ms))
                  {:type ::tick}))))

(defn- init-fn []
  [(enter-projects {}) (tick-cmd)])

(defn- update-projects [state msg]
  (cond
    (msg/key-match? msg "enter")
    (if-let [{:keys [name]} (selected-data state)]
      [(enter-board state name) nil]
      [state nil])

    :else
    (let [[lst cmd] (item-list/list-update (:list state) msg)]
      [(assoc state :list lst) cmd])))

(defn- open-confirm-destroy [state p s]
  [(assoc state :modal :confirm-destroy :modal-target {:project p :session s}) nil])

(defn- open-create-session [state p]
  [(assoc state
          :modal :create-session
          :modal-target {:project p}
          :modal-input (text-input/text-input :prompt "name: "))
   nil])

(defn- session-facts
  "The lifecycle session map (`:name :worktree :container`)
   for `sname` in `project`, or nil. The detail rows carry the work-session shape
   (no ports), so the info panel sources its machine facts fresh from here."
  [project sname]
  (->> (:sessions (lifecycle/list-all-data {:project project}))
       (some #(when (= sname (:name %)) %))))

(defn- close-modal [state]
  (-> state (dissoc :modal :modal-target :modal-input)))

;; Defined in the View section (needs the terminal-height stash); used by
;; finish-action below to build the failure panel.
(declare text-viewport)

;; ---------------------------------------------------------------------------
;; In-app async actions (prototype: session:down)
;;
;; Unlike the heavy verbs that quit-and-re-enter via the bb wrapper, `down`
;; runs INSIDE the TUI as a charm cmd: we set `:busy`, kick off the work on a
;; background go block, and show an animated spinner until a result message
;; arrives. Four rules make this safe:
;;   • catch-don't-throw — a thrown action becomes ::action-failed, not an
;;     :error message (which charm turns into a program-stopping crash);
;;   • silence stdout — the action's println/log-step output is captured to a
;;     sink, else it prints into charm's alt-screen buffer and corrupts it;
;;   • busy-guard — while `:busy`, update-fn swallows input so a second action
;;     can't race the first (ctrl+c and the action/spinner messages still flow);
;;   • the spinner self-drives via :spinner-tick (tag-matched, so the stale
;;     ticks from a finished action are ignored).
;; The cmd fn blocks one go-pool thread for the action's duration — fine at
;; one-action-at-a-time; a future would free the pool if this ever fans out.
;; ---------------------------------------------------------------------------

(defn- destroy-session!
  "destroy!, then answer {:warning words} when the session's listed worktree survived it, which the
   screen shows the person (`finish-action`), else nil. The TUI removes nothing itself: which
   directories are a session's own to remove is session-lifecycle's to decide, and a worktree
   destroy! left behind is reported and left in place. Work the session leaves is kept under the workstream that holds it, where the core
   says which."
  [sn {:keys [project] :as opts}]
  (lifecycle/destroy! sn (if-let [ws (try (work/workstream-of-session project sn) (catch Exception _ nil))]
                           (assoc opts :workstream ws)
                           opts))
  (let [{:keys [sessions]} (lifecycle/list-all-data {:project project})
        wt (some #(when (= sn (:name %)) (:worktree %)) sessions)]
    (when (and wt (fs/exists? wt))
      {:warning (str "The worktree survived the destroy and is left in place: " wt)})))

;; Per-verb display words. `:fn` is the lifecycle call for the
;; session-shaped verbs — up!/down!/destroy-session!/up! (add) all take
;; [name {:project ...}] and log to *out* (captured below).
;; `:fn` holds the VAR (not the fn value) so the call is late-bound — invoking a
;; var resolves its current root, which keeps the table mockable and avoids
;; stale captures.
(defn- start-session-action!
  "Adapter from action-defs calling convention [sn {:project p}] to work/start!: a person's own
   session, no workstream's. Returns once the session can be entered, its services still booting —
   the board shows it starting until they are up."
  [sn {:keys [project] :as opts}]
  (work/start! project sn (assoc opts :wait false)))

(def ^:private action-defs
  {:up      {:fn #'start-session-action!                            :gerund "Starting"   :past "Started"   :failed "start"}
   :down    {:fn #'lifecycle/down!                                  :gerund "Stopping"   :past "Stopped"   :failed "stop"}
   :destroy {:fn #'destroy-session!                                 :gerund "Destroying" :past "Destroyed" :failed "destroy"}
   :add     {:fn #'start-session-action!                            :gerund "Creating"   :past "Created"   :failed "create"}
   ;; :bring-down has no :fn either — it runs work/bring-down! directly from
   ;; update-board's `d` arm (see the winding-down band above), not via
   ;; run-session-action!'s [name {:project}] calling convention.
   :bring-down {                                                     :gerund "Bringing down" :past "Brought down" :failed "bring down"}})

(defn- run-session-action!
  "Run `verb`'s lifecycle fn for session `sn` in project `p`."
  [verb p sn]
  ((:fn (get action-defs verb)) sn {:project p}))

(defn- with-spinner
  "Common scaffold for an in-app action: a fresh spinner, `:busy` state carrying
   `verb`/`subject`, and a batch of [spinner-tick, work-cmd]. `work-fn` is the
   already-built charm cmd that runs the action and returns a result message."
  [state verb subject work-cmd]
  (let [[spin spin-cmd] (spinner/spinner-init
                         (spinner/spinner :dots :style (style/style :fg style/cyan)))]
    [(assoc state :busy {:verb verb :subject subject :spinner spin})
     (program/batch spin-cmd work-cmd)]))

(defn- captured-cmd
  "A charm cmd that runs `thunk` with *out*/*err* captured to a sink (so its
   println/log-step can't corrupt charm's alt-screen buffer), then maps the
   outcome to a result message via `->msg` (fn [{:keys [ok? value error output]}])."
  [thunk ->msg]
  (program/cmd
   (fn []
     (let [sink (java.io.StringWriter.)]
       (try
         (let [value (binding [*out* sink *err* sink] (thunk))]
           (->msg {:ok? true :value value :output (str sink)}))
         (catch Throwable t
           (->msg {:ok? false :error t :output (str sink)})))))))

(defn- start-session-action
  "Begin a session-shaped verb (`:up`/`:down`/`:destroy`/`:add`) for `sn` in
   project `p`. The verb's :fn takes [name {:project ...}]; any throw is a
   failure carrying the captured output."
  [verb state p sn]
  (with-spinner
    state verb sn
    (captured-cmd
     (fn [] (run-session-action! verb p sn))
     (fn [{:keys [ok? value error output]}]
       (if ok?
         {:type ::action-done :verb verb :subject sn :warning (when (map? value) (:warning value))}
         {:type ::action-failed :verb verb :subject sn :error error :output output})))))

(defn- enter-session
  "Land the user in session `sn` (target `:home` | `:worktree`). In Warp, open
   a new tab in the *current* window in-app so nido stays up to orchestrate from
   — errors surface as a status line. Every other terminal queues an `:enter`
   action and quits, and the TUI's task names the `nido shell` command that opens
   a shell in the session's container."
  [state p sn target]
  (if (lifecycle/warp?)
    (try
      (let [path (lifecycle/spawn-tab! sn {:project p :cd target})]
        [(assoc state :status (str "Opened tab → " path)) nil])
      (catch Throwable t
        [(assoc state :status (str "✗ " (ex-message t))) nil]))
    [state (queue-action! [:enter p sn target])]))

(defn- start-session-destroy [state p sn] (start-session-action :destroy state p sn))
(defn- start-session-add     [state p sn] (start-session-action :add     state p sn))

(defn- update-spinner-tick
  "Advance the busy spinner (no-op when not busy / tag mismatch)."
  [state msg]
  (if-let [spin (-> state :busy :spinner)]
    (let [[spin' cmd] (spinner/spinner-update spin msg)]
      [(assoc-in state [:busy :spinner] spin') cmd])
    [state nil]))

(defn- action-error-content
  "Panel text for a failed action: the error, then the captured [nido] output."
  [verb subject msg]
  (let [out (:output msg)]
    (str "✗ Failed to " (get-in action-defs [verb :failed]) " " subject "\n"
         (ex-message (:error msg)) "\n\n"
         "─── captured output ───\n"
         (if (seq out) out "(no output)"))))

(defn- finish-action
  "Clear :busy on a terminal action message. On success: a status line + refresh
   so the subject's new state shows immediately (output discarded), and what the action warned of
   in a panel. On failure:
   a status line + a scrollable :action-error panel over the captured output."
  [state msg]
  (let [{:keys [verb subject]} (:busy state)
        base (dissoc state :busy)]
    (if (= ::action-done (msg/msg-type msg))
      [(cond-> (-> base
                   (assoc :status (str (get-in action-defs [verb :past]) " " subject))
                   (refresh-list (current-rows base)))
         (:warning msg)
         (assoc :modal :action-error
                :modal-target {:title "warning" :subject subject
                               :viewport (text-viewport base (str "⚠ " (:warning msg)))}))
       nil]
      [(-> base
           (assoc :status (str "Failed to " (get-in action-defs [verb :failed]) " " subject))
           (assoc :modal :action-error
                  :modal-target {:subject subject
                                 :viewport (text-viewport base (action-error-content verb subject msg))}))
       nil])))


;; ---------------------------------------------------------------------------
;; Fire-trigger modal (ops overlay, `f` key)
;;
;; Three sub-states cooperate to walk the user through:
;;   :fire-pick-project  — choose project (skipped when only one is registered)
;;   :fire-pick-trigger  — choose a :manual trigger from that project
;;   :fire-input-payload — fill placeholder kwargs one field at a time
;; The final state enqueues an envelope via `queue/enqueue!` and surfaces a
;; status-line message; the live-refresh tick picks up the result automatically.
;; Defined here (rather than alongside the other modal handlers below) so
;; update-ops can call open-fire-trigger without a forward declaration.
;; ---------------------------------------------------------------------------

(defn- queued-status
  "One-line status message confirming an envelope was enqueued."
  [project trigger-name]
  (str "queued: " (name project) "/" (name trigger-name)
       " — it'll appear on the next refresh"))

(defn- start-payload-input
  "Either enqueue immediately (no placeholders) or open the payload-input
   sub-modal seeded with the first field's text-input."
  [state project trigger]
  (let [ks (control/trigger-placeholders (:payload trigger))]
    (if (empty? ks)
      (do
        (control/fire! project (:name trigger) {})
        [(-> state
             close-modal
             (assoc :status (queued-status project (:name trigger))))
         nil])
      [(-> state
           (assoc :modal :fire-input-payload)
           (assoc :modal-target {:project project
                                 :trigger trigger
                                 :keys    ks
                                 :idx     0
                                 :values  {}})
           (assoc :modal-input
                  (text-input/text-input :prompt (str (name (first ks)) ": "))))
       nil])))

(defn- open-fire-pick-trigger
  "Load the project's manual triggers and open the trigger-picker.
   When none exist, open the picker in an error state so esc still closes."
  [state project-str]
  (let [project-kw (keyword project-str)
        trigs      (->> (control/triggers-for project-kw)
                        (filter #(= :manual (-> % :source :type)))
                        vec)]
    (if (empty? trigs)
      [(-> state
           (assoc :modal :fire-pick-trigger)
           (assoc :modal-target {:project project-kw
                                 :error "(no manual triggers for this project)"}))
       nil]
      [(-> state
           (assoc :modal :fire-pick-trigger)
           (assoc :modal-target
                  {:project project-kw
                   :picker (picker-list
                            (mapv (fn [t] {:title (name (:name t)) :data t}) trigs))}))
       nil])))

(defn- open-fire-trigger
  "Entry point bound to `f` on a workstreams board view. Routes to the project
   picker when more than one project is registered; otherwise skips
   straight to the trigger picker."
  [state]
  (let [projects (vec (sort (keys (project/list-projects))))]
    (cond
      (empty? projects)
      [state nil]

      (= 1 (count projects))
      (open-fire-pick-trigger state (first projects))

      :else
      [(-> state
           (assoc :modal :fire-pick-project)
           (assoc :modal-target
                  {:picker (picker-list (mapv (fn [p] {:title p :data p}) projects))}))
       nil])))

(defn- update-fire-pick-project [state msg]
  (cond
    (msg/key-match? msg "escape") [(close-modal state) nil]

    (msg/key-match? msg "enter")
    (if-let [p (picker-selected state)]
      (open-fire-pick-trigger state p)
      [state nil])

    :else (picker-route state msg)))

(defn- update-fire-pick-trigger [state msg]
  (let [{:keys [project picker error]} (:modal-target state)]
    (cond
      (msg/key-match? msg "escape") [(close-modal state) nil]

      (or error (nil? picker)) [state nil]

      (msg/key-match? msg "enter")
      (if-let [t (picker-selected state)]
        (start-payload-input state project t)
        [state nil])

      :else (picker-route state msg))))

(defn- update-fire-input-payload [state msg]
  (let [{:keys [project trigger keys idx values]} (:modal-target state)]
    (cond
      (msg/key-match? msg "escape")
      [(close-modal state) nil]

      (msg/key-match? msg "enter")
      (let [v        (str/trim (text-input/value (:modal-input state)))
            k        (nth keys idx)
            values'  (assoc values k v)
            next-idx (inc idx)]
        (if (< next-idx (count keys))
          [(-> state
               (assoc-in [:modal-target :values] values')
               (assoc-in [:modal-target :idx] next-idx)
               (assoc :modal-input
                      (text-input/text-input
                       :prompt (str (name (nth keys next-idx)) ": "))))
           nil]
          (do
            (control/fire! project (:name trigger) values')
            [(-> state
                 close-modal
                 (assoc :status (queued-status project (:name trigger))))
             nil])))

      :else
      (let [[ti cmd] (text-input/text-input-update (:modal-input state) msg)]
        [(assoc state :modal-input ti) cmd]))))

;; ---------------------------------------------------------------------------
;; Coordinator brakes modals (runs screen, `h` / `c` keys)
;;
;; `h` toggles the global halt: open :halt-confirm when running, or
;; :halt-resume-confirm when already halted. `c` opens :clear-breaker — a
;; picker over automatically tripped triggers; ↵ clears the highlighted one.
;; `r` opens :resume-trigger, the same picker over paused triggers; ↵ resumes
;; it. An empty list is a no-op (no modal opened) so users don't see an empty
;; picker. Modal arms are wired into `update-fn` next to the other modal
;; cases.
;; ---------------------------------------------------------------------------

(defn- open-halt-confirm [state]
  (if (control/halted?)
    [(-> state (assoc :modal :halt-resume-confirm)) nil]
    [(-> state (assoc :modal :halt-confirm)) nil]))

(defn- update-halt-confirm [state msg]
  (cond
    (or (msg/key-match? msg "y") (msg/key-match? msg "Y"))
    (do (control/halt! {:source :user :note "from TUI"})
        [(-> state (close-modal) (assoc :status "Coordinator halted.")) nil])
    :else [(close-modal state) nil]))

(defn- update-halt-resume-confirm [state msg]
  (cond
    (or (msg/key-match? msg "y") (msg/key-match? msg "Y"))
    (do (control/resume!)
        [(-> state (close-modal) (assoc :status "Coordinator resumed.")) nil])
    :else [(close-modal state) nil]))

(def ^:private breaker-levers
  "The two things a person can do to an open breaker, each offered only for the breakers it acts on:
   clearing an automatic trip, and resuming a person's pause. Clearing never lifts a pause."
  {:clear-breaker  {:holds? :tripped?          :act! #'control/clear-breaker!  :done "Breaker cleared: "}
   :resume-trigger {:holds? :disabled-by-user? :act! #'control/resume-trigger! :done "Trigger resumed: "}})

(defn- open-breaker-picker
  "A picker over the open breakers `lever` acts on, each with its reason — for a pause, the note its
   person left. None to act on opens nothing."
  [state lever]
  (let [holds? (get-in breaker-levers [lever :holds?])
        open   (filterv #(holds? (:info %)) (control/tripped-triggers))]
    (if (empty? open)
      [state nil]
      [(-> state
           (assoc :modal lever)
           (assoc :modal-target
                  {:picker (picker-list
                            (mapv (fn [{:keys [project trigger info] :as t}]
                                    {:title (str (name project) "/" (name trigger)
                                                 "  —  " (runs-view/breaker-reason info))
                                     :data  t})
                                  open))}))
       nil])))

(defn- update-breaker-picker [state msg]
  (cond
    (msg/key-match? msg "escape") [(close-modal state) nil]

    (msg/key-match? msg "enter")
    (if-let [{:keys [project trigger]} (picker-selected state)]
      (let [{:keys [act! done]} (breaker-levers (:modal state))]
        (act! project trigger)
        [(-> state (close-modal) (assoc :status (str done (name project) "/" (name trigger))))
         nil])
      [state nil])

    :else (picker-route state msg)))

(defn- open-selected
  "Open the highlighted workstream's session/chat via work/open-target."
  [state]
  (if-let [ws (selected-workstream state)]
    (if-let [{:keys [session]} (work/open-target (:project state) (:ws-id ws))]
      (enter-session state (:project state) session :home)
      [(assoc state :status "(no session to open yet)") nil])
    [(assoc state :status "(no workstream selected)") nil]))

(defn- done-selected
  "Mark the highlighted workstream done via work/set-stage! :done. A workstream-less id no-ops,
   and a refused close (a slice, or a drain whose exit is not observed) names why — surface both
   honestly rather than claiming success."
  [state]
  (if-let [ws (selected-workstream state)]
    (let [{:keys [decision message because]} (work/set-stage! (:project state) (:ws-id ws) :done)
          label    (or (:br-id ws) (:ws-id ws))]
      [(-> state (refresh-list (current-rows state))
           (assoc :status (case decision
                            :no-workstream (str "no workstream yet — " label)
                            ;; A slice is done only by landing, a drain only on its observed exit.
                            :refused       (str "not marked done — " label ": " message)
                            ;; The core refused the close, e.g. a unit still has a turn running.
                            :core-refused  (str "not marked done — " label ": the core refused (" because ")")
                            (str "marked " label " done"))))
       nil])
    [(assoc state :status "(no workstream selected)") nil]))

(defn- activate-selected
  "Hand the highlighted workstream to the core (work/activate!): its unit opened, in a session the
   core provisions."
  [state]
  (if-let [ws (selected-workstream state)]
    (let [label (or (:br-id ws) (:ws-id ws))
          msg   (try (if (:already? (work/activate! (:project state) (:ws-id ws)))
                       (str label " was already activated")
                       (str "activated " label " — the core holds its unit"))
                     (catch clojure.lang.ExceptionInfo e (str "not activated — " (ex-message e))))]
      [(-> state (refresh-list (current-rows state)) (assoc :status msg)) nil])
    [(assoc state :status "(no workstream selected)") nil]))

;; ---------------------------------------------------------------------------
;; Gate Apply/Reply — parked workstream helpers
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Dev-environment controls — wrap dev/dev-action! for the workstream detail view
;; ---------------------------------------------------------------------------

(defn- silent-dev-action!
  "dev/dev-action! with the background future's output discarded. These run
   from update-fn rather than through captured-cmd, so the future would
   otherwise inherit the real stdout and print setup-step/log-step lines over
   charm's alt-screen. `future` conveys the binding to its thread. A failure
   still surfaces: dev-action! records it in the session's dev-state, and the
   detail view's status row reads `failed`."
  [project ws-id session action]
  (let [sink (java.io.Writer/nullWriter)]
    (binding [*out* sink *err* sink]
      (dev/dev-action! project ws-id session action))))

(defn- dev-start!
  "Start the dev environment for `session` in `project`/`ws-id` (background future)."
  [project ws-id session]
  (silent-dev-action! project ws-id session "start"))

(defn- dev-stop!
  "Stop the dev environment for `session` in `project`/`ws-id` (background future)."
  [project ws-id session]
  (silent-dev-action! project ws-id session "stop"))

(defn- dev-restart!
  "Restart the dev environment for `session` in `project`/`ws-id` (background future)."
  [project ws-id session]
  (silent-dev-action! project ws-id session "restart"))

;; ---------------------------------------------------------------------------
;; Pickup — drive a Notion ticket (URL / page-id / BR-####) from the ops
;; overlay, no board browsing required. Front-end over
;; `nido.coordinator.lane.pickup/pickup!` (which resolves the ref and starts the
;; ticket). A single-field text-input like the create-session modal.
;; ---------------------------------------------------------------------------

(defn- pickup-result-status
  "One-line status message from a `pickup!` result — mirrors the CLI's
   framing (`tasks.nido-pickup`) so both surfaces read the same."
  [input result]
  (if (= :driving (:decision result))
    (str "driving " (-> result :ref :id) " → session " (:session result))
    (str "could not resolve: " input " (" (name (:error result)) ")")))

(defn- open-pickup-input
  "Open the text-input modal to collect a Notion URL / page-id / BR-#### for
   pickup."
  [state]
  [(assoc state
          :modal :pickup-input
          :modal-input (text-input/text-input :prompt "Notion URL or BR-####: "))
   nil])

(defn- update-pickup-input [state msg]
  (cond
    (msg/key-match? msg "escape")
    [(close-modal state) nil]

    (msg/key-match? msg "enter")
    (let [input (str/trim (text-input/value (:modal-input state)))]
      (if (seq input)
        (let [result (work/pickup! (:project state) input (client/keychain-token))]
          [(-> state close-modal (assoc :status (pickup-result-status input result))) nil])
        [(close-modal state) nil]))

    :else
    (let [[ti cmd] (text-input/text-input-update (:modal-input state) msg)]
      [(assoc state :modal-input ti) cmd])))

(declare open-stage-picker)

(defn- open-stage-picker
  "Open a picker over the spine stages to move the highlighted workstream to.
   :incoming and :triage are left out — they are intake, which the board does
   not offer (see work/board-bands). Empty when no workstream is selected."
  [state]
  (if-let [ws (selected-workstream state)]
    [(-> state
         (assoc :modal :stage-picker)
         (assoc :modal-target
                {:ws-id (:ws-id ws) :promote-id (:promote-id ws)
                 :picker (picker-list (into [] (comp (remove #{:incoming :triage})
                                                    (map (fn [s] {:title (name s) :data s})))
                                              work/stages))}))
     nil]
    [(assoc state :status "(no workstream selected)") nil]))

(defn- update-stage-picker [state msg]
  (cond
    (msg/key-match? msg "escape") [(close-modal state) nil]
    (msg/key-match? msg "enter")
    (if-let [target (picker-selected state)]
      (let [{:keys [ws-id promote-id]} (:modal-target state)
            {:keys [decision message]} (work/set-stage! (:project state) ws-id target)]
        [(-> state close-modal
             (refresh-list (current-rows state))
             (assoc :status (if (= :refused decision)
                              (str "not moved — " message)
                              (wsv/promote-result-message promote-id decision))))
         nil])
      [state nil])
    :else (picker-route state msg)))

(defn- toggle-band
  "Fold/unfold the band under the cursor, persisting the set on `state` so the
   live-refresh tick keeps it. No-op when the cursor isn't on a band header."
  [state]
  (if-let [band (selected-band state)]
    (let [collapsed  (or (:collapsed state) #{})
          collapsed' (if (contains? collapsed band) (disj collapsed band) (conj collapsed band))
          state'     (assoc state :collapsed collapsed')]
      [(refresh-list state' (current-rows state')) nil])
    [state nil]))

(defn- update-board [state msg]
  (cond
    (msg/key-match? msg "escape") [(enter-projects state) nil]
    (msg/key-match? msg " ") (toggle-band state)
    (or (msg/key-match? msg "enter") (msg/key-match? msg "o")) (open-selected state)
    (msg/key-match? msg "i")
    (if-let [ws (selected-workstream state)]
      [(enter-workstream state (:ws-id ws) (:label ws)) nil] [state nil])
    (msg/key-match? msg "n") (open-create-session state (:project state))
    (msg/key-match? msg "P") (open-stage-picker state)
    (msg/key-match? msg "A") (activate-selected state)
    (msg/key-match? msg "d")
    (let [sel (selected-workstream state)]
      (if (= :winding-down (:stage sel))
        (with-spinner state :bring-down (:label sel)
          (captured-cmd
           (fn [] (work/bring-down! (:project state) (:ws-id sel)))
           (fn [{:keys [ok? error output]}]
             (if ok?
               {:type ::action-done :verb :bring-down :subject (:label sel)}
               {:type ::action-failed :verb :bring-down :subject (:label sel)
                :error error :output output}))))
        (done-selected state)))
    (msg/key-match? msg "s") [(assoc state :modal :ops :status nil) nil]
    (or (msg/key-match? msg "tab") (msg/key-match? msg "right"))
    [(set-origin state (step-origin (:origin state) 1)) nil]
    (or (msg/key-match? msg "shift+tab") (msg/key-match? msg "left"))
    [(set-origin state (step-origin (:origin state) -1)) nil]
    (msg/key-match? msg "[") (cycle-facet state 0 -1)
    (msg/key-match? msg "]") (cycle-facet state 0 1)
    (msg/key-match? msg "{") (cycle-facet state 1 -1)
    (msg/key-match? msg "}") (cycle-facet state 1 1)
    :else (let [[lst cmd] (item-list/list-update (:list state) msg)]
            [(assoc state :list lst) cmd])))

(defn- with-environment
  "Resolve the workstream's environment session and hand its name to `f`
   (fn [state project ws-id session-name]). Sets a status hint when there's no
   runnable version yet."
  [state f]
  (if-let [sname (:name (work/environment (:project state) (:ws-id state)))]
    (f state (:project state) (:ws-id state) sname)
    [(assoc state :status "(no runnable version yet)") nil]))

(defn- open-browser!
  "Ask the person's desk to open `url` in their browser. No-op on blank."
  [url]
  (when (seq url)
    (desk/request! {:kind :url :url url})))

(defn- update-workstream
  "Workstream detail = the environment panel for one workstream. Keys act on the
   resolved environment (work/environment), not a list selection:
   ↵ enter chat · o open browser · w worktree · u start · d stop · r restart ·
   X destroy · esc back. Start/Stop/Restart route through dev/dev-action! (its
   `start` does a full session up + app probe). No env yet → a status hint."
  [state msg]
  (cond
    (msg/key-match? msg "escape") [(set-origin state (:origin state)) nil]
    (msg/key-match? msg "enter")
    (with-environment state
      (fn [s p _ sn] (enter-session s p sn :home)))
    (msg/key-match? msg "w")
    (with-environment state (fn [s p _ sn] (enter-session s p sn :worktree)))
    (msg/key-match? msg "o")
    (with-environment state
      (fn [s p ws-id sn]
        (let [{:keys [state url]} (dev/session-dev-state p ws-id sn)]
          (when url (open-browser! url))
          [(assoc s :status (cond url                (str "opening " sn " in browser…")
                                  (= :running state) (str "(" sn " has no app to open)")
                                  :else              "(no app URL yet — start it first)")) nil])))
    (msg/key-match? msg "u")
    (with-environment state
      (fn [s _ ws-id sn] (dev-start! (:project s) ws-id sn)
        [(assoc s :status (str "starting " sn "…")) nil]))
    (msg/key-match? msg "d")
    (with-environment state
      (fn [s _ ws-id sn] (dev-stop! (:project s) ws-id sn)
        [(assoc s :status (str "stopping " sn "…")) nil]))
    (msg/key-match? msg "r")
    (with-environment state
      (fn [s _ ws-id sn] (dev-restart! (:project s) ws-id sn)
        [(assoc s :status (str "restarting " sn "…")) nil]))
    (msg/key-match? msg "X")
    (with-environment state (fn [s p _ sn] (open-confirm-destroy s p sn)))
    :else [state nil]))

;; ---------------------------------------------------------------------------
;; Ops overlay (`s` on the board) — a read-only status/breaker panel whose keys
;; route straight to the existing coordinator-lever modal openers. Replaces the
;; old :system screen: session plumbing lives on the workstream detail view
;; (absorbed by Task 10), and per-project session links/ports are reachable via
;; `bb nido:session:link:*` / the web pane instead of a dedicated TUI screen.
;; ---------------------------------------------------------------------------

(defn- update-ops [state msg]
  (cond
    (msg/key-match? msg "escape") [(close-modal state) nil]
    (msg/key-match? msg "h") (open-halt-confirm (close-modal state))
    (msg/key-match? msg "c") (open-breaker-picker (close-modal state) :clear-breaker)
    (msg/key-match? msg "r") (open-breaker-picker (close-modal state) :resume-trigger)
    (msg/key-match? msg "f") (open-fire-trigger (close-modal state))
    (msg/key-match? msg "p") (open-pickup-input (close-modal state))
    :else [state nil]))

;; ---------------------------------------------------------------------------
;; Modals — handled before the regular screen update so input is captured.
;; ---------------------------------------------------------------------------

(defn- update-confirm-destroy [state msg]
  (cond
    (or (msg/key-match? msg "y") (msg/key-match? msg "Y"))
    (let [{:keys [project session]} (:modal-target state)]
      ;; Confirmed: close the modal and run destroy in-app (async, spinner) —
      ;; same path as up/down, just gated behind this confirmation first.
      (start-session-destroy (close-modal state) project session))

    ;; n / esc / anything else cancels
    :else
    [(close-modal state) nil]))

(defn- update-viewport-modal
  "Shared handler for read-only scrollable modals (action-error).
   `esc` closes; ↑↓ / pgup-pgdn / g-G scroll the modal's :viewport (other keys
   are swallowed by the viewport's :else)."
  [state msg]
  (if (msg/key-match? msg "escape")
    [(close-modal state) nil]
    (let [[vp cmd] (viewport/viewport-update (:viewport (:modal-target state)) msg)]
      [(assoc-in state [:modal-target :viewport] vp) cmd])))

(defn- update-create-session [state msg]
  (cond
    (msg/key-match? msg "escape")
    [(close-modal state) nil]

    (msg/key-match? msg "enter")
    (let [name (str/trim (text-input/value (:modal-input state)))
          {:keys [project]} (:modal-target state)]
      (if (seq name)
        ;; Create + start the new session in-app (async, spinner) — `up!`
        ;; creates the worktree if missing, so `add` is just `up` on a new name.
        (start-session-add (close-modal state) project name)
        [(close-modal state) nil]))

    :else
    (let [[ti cmd] (text-input/text-input-update (:modal-input state) msg)]
      [(assoc state :modal-input ti) cmd])))

(declare update-fn*)

(defn- update-fn [state msg]
  ;; a key may leave the board: a tick waiting on it is released, so the next screen refreshes
  (when (= :key-press (msg/msg-type msg)) (nudge!))
  (update-fn* state msg))

(defn- update-fn* [state msg]
  (cond
    ;; Charm fires a window-size on startup and on every resize. In alt-screen
    ;; mode charm's loop resizes JLine's Display but never clears the physical
    ;; screen, stranding the previous frame; charm-patch/clear-on-resize! does
    ;; the missing wipe + cache-invalidate. We stash the dims (the action-error
    ;; viewport sizes its scroll window from the height) and let charm's
    ;; post-update render! redraw the full frame onto the cleared screen.
    (msg/window-size? msg)
    (do (charm-patch/clear-on-resize!)
        [(-> state
             (assoc :size [(:width msg) (:height msg)])
             resize-current-list)
         nil])

    ;; In-app async action machinery (see start-session-destroy). These flow even
    ;; while :busy — they ARE the busy lifecycle — so they precede the guard.
    (spinner/tick-msg? msg)
    (update-spinner-tick state msg)

    (#{::action-done ::action-failed} (msg/msg-type msg))
    (finish-action state msg)

    ;; Live-refresh tick. Re-read the active screen's rows and splice them in
    ;; with set-items (cursor preserved). Skip the refresh while a modal OR a
    ;; busy action is in flight (list hidden; some modals own a text-input) —
    ;; but always re-arm so the dashboard is fresh the moment it clears.
    (= ::tick (msg/msg-type msg))
    ;; the nudges counted before the rebuild: one landing during it ticks again at once
    (let [seen @nudges]
      (if (or (:modal state) (:busy state))
        [state (tick-cmd state seen)]
        (let [s (tick state (System/currentTimeMillis))] [s (tick-cmd s seen)])))

    ;; ctrl+c always quits. `q` only quits when no modal is active so the
    ;; create-session text-input can accept it as a literal character.
    (msg/key-match? msg "ctrl+c")
    [state (queue-action! :quit)]

    ;; Busy-guard: while an in-app action runs, swallow all other input so a
    ;; second action can't race it (action/spinner/quit messages already
    ;; handled above).
    (:busy state)
    [state nil]

    (and (nil? (:modal state)) (msg/key-match? msg "q"))
    [state (queue-action! :quit)]

    ;; Modal takes priority over screen handlers.
    (= :confirm-destroy (:modal state))
    (update-confirm-destroy state msg)

    (= :action-error (:modal state))
    (update-viewport-modal state msg)

    (= :create-session (:modal state))
    (update-create-session state msg)

    (= :fire-pick-project (:modal state))
    (update-fire-pick-project state msg)

    (= :fire-pick-trigger (:modal state))
    (update-fire-pick-trigger state msg)

    (= :fire-input-payload (:modal state))
    (update-fire-input-payload state msg)

    (= :halt-confirm (:modal state))
    (update-halt-confirm state msg)

    (= :halt-resume-confirm (:modal state))
    (update-halt-resume-confirm state msg)

    (#{:clear-breaker :resume-trigger} (:modal state))
    (update-breaker-picker state msg)

    (= :stage-picker (:modal state))
    (update-stage-picker state msg)

    (= :pickup-input (:modal state))
    (update-pickup-input state msg)

    (= :ops (:modal state))
    (update-ops state msg)

    ;; No modal: route to the active screen's handler. Origin cycling (Tab/←→) is
    ;; owned by update-board, alongside the other board keys.
    :else
    (case (:screen state)
      :projects   (update-projects state msg)
      :board      (update-board state msg)
      :workstream (update-workstream state msg))))

;; ---------------------------------------------------------------------------
;; View
;; ---------------------------------------------------------------------------

(def ^:private title-style    (style/style :fg style/magenta :bold true))
(def ^:private subtle-style   (style/style :fg 240))
(def ^:private status-style   (style/style :fg style/yellow))
(def ^:private warning-style  (style/style :fg style/red :bold true))
(def ^:private label-style    (style/style :fg 244))

(defn- status-bar
  "Top-of-runs-screen line showing the coordinator daemon's reachability,
   slots-in-use, halt state, and breaker count.
   `:unreachable` and halted states render in warning-style (red). The breaker
   pill appears only when at least one trigger is tripped."
  []
  (let [{:keys [status reachable? slots-in-use alerts]} (runs-view/read-coordinator-status)
        {:keys [halted? halt-source halt-note breakers breakers-paused breakers-failing]} alerts]
    (str (style/render label-style "Coordinator: ")
         (style/render (if halted? warning-style
                         (if reachable? status-style warning-style))
                       (if halted?
                         (str "halted"
                              (when halt-source (str " (" (name halt-source) ")")))
                         (name status)))
         (when (and halted? halt-note) (str " — " halt-note))
         "  •  "
         (style/render label-style "Slots: ")
         (or slots-in-use 0)
         ;; Split the breaker pill: failures need attention (red ⚠), paused
         ;; triggers are deliberate (dim). Press `c` to see the per-trigger why.
         (when (pos? breakers)
           (str "  •  "
                (when (pos? breakers-failing)
                  (style/render warning-style (str "⚠ " breakers-failing " failing")))
                (when (and (pos? breakers-failing) (pos? breakers-paused)) " · ")
                (when (pos? breakers-paused)
                  (style/render label-style (str breakers-paused " paused"))))))))

(def ^:private active-tab-style   (style/style :fg style/cyan :bold true))
(def ^:private inactive-tab-style (style/style :fg 240))

(defn- origin-strip
  "One-line origin filter rendered above the board list: each origin label, the
   active one bracketed + bright, the rest dim. Pure string (modulo styling)."
  [active-id]
  (->> origin-filters
       (map (fn [{:keys [id label]}]
              (if (= id active-id)
                (style/render active-tab-style (str "[" label "]"))
                (style/render inactive-tab-style (str " " label " ")))))
       (str/join "  ")))

(defn- facet-strip
  "One-line composable facet selectors under the origin strip. One segment per
   configured dimension: `Domain: [All]` etc., active value bracketed + bright.
   Empty string when the project has no facet dimensions, or when `origin` is
   not a facet-bearing origin (i.e. not :all or :notion)."
  [project origin facet-filter]
  (let [dims (work/facet-dimensions project)]
    (if (or (empty? dims) (not (contains? facet-bearing-origins origin)))
      ""
      (->> dims
           (map (fn [k]
                  (let [label (-> (name k) (str/replace "-" " "))
                        val   (get facet-filter k :all)
                        shown (cond (= val :all) "All"
                                    (keyword? val) (str/capitalize (name val))
                                    :else (str val))]
                    (str (style/render inactive-tab-style (str label ": "))
                         (style/render active-tab-style (str "[" shown "]"))))))
           (str/join "   ")))))

(defn- header [state]
  (style/render title-style
                (case (:modal state)
                  :confirm-destroy "nido — confirm destroy"
                  :create-session  (str "nido — " (-> state :modal-target :project)
                                        " · new session")
                  :action-error        (str "nido — " (-> state :modal-target (:title "action failed")) " · " (-> state :modal-target :subject))
                  :fire-pick-project
                  "nido — fire trigger · pick project"
                  :fire-pick-trigger
                  (str "nido — fire trigger · "
                       (name (-> state :modal-target :project)))
                  :fire-input-payload
                  (str "nido — fire trigger · "
                       (name (-> state :modal-target :project)) " · "
                       (name (-> state :modal-target :trigger :name)))
                  :halt-confirm         "nido — halt coordinator?"
                  :halt-resume-confirm  "nido — resume coordinator?"
                  :clear-breaker        "nido — clear breaker"
                  :resume-trigger       "nido — resume paused trigger"
                  :stage-picker         "nido — promote to…"
                  :pickup-input         (str "nido — " (:project state) " · pickup")
                  :ops                  (str "nido — " (:project state) " · ops")
                  (case (:screen state)
                    :projects   "nido — projects"
                    :board      (str "nido — " (:project state) " · " (name (:origin state)))
                    :workstream (str "nido — " (:project state) " · " (:ws-label state))))))

(defn- footer [state]
  (style/render subtle-style
                (case (:modal state)
                  :confirm-destroy    "[y] destroy  [n/esc] cancel"
                  :create-session     "[↵] create  [esc] cancel"
                  :action-error           "[↑↓/pgup/pgdn] scroll  [esc] dismiss"
                  :fire-pick-project  "[↑↓] move  [↵] pick  [esc] cancel"
                  :fire-pick-trigger  "[↑↓] move  [↵] pick  [esc] cancel"
                  :fire-input-payload "[↵] next field  [esc] cancel"
                  :halt-confirm         "[y] halt  [n/esc] cancel"
                  :halt-resume-confirm  "[y] resume  [n/esc] cancel"
                  :clear-breaker        "[↑↓] move  [↵] clear  [esc] cancel"
                  :resume-trigger       "[↑↓] move  [↵] resume  [esc] cancel"
                  :stage-picker         "[↑↓] move  [↵] promote here  [esc] cancel"
                  :pickup-input         "[↵] pickup  [esc] cancel"
                  :ops                  "[h]alt  [c]lear breaker  [r]esume trigger  [f]ire  [p]ickup  [esc] back"
                  (case (:screen state)
                    :projects   "[↵] open  [q]uit"
                    :board      "[↵/o] open  [i]nspect  [n]ew  [P] promote to…  [A]ctivate recipe  [d]one/bring-down  [space] fold  [⇄ tab] origin  [ [ ] ] domain  [ { } ] type  [s] ops  [esc] back  [q]uit"
                    :workstream "[↵] chat  [o] browser  [w]orktree  [u] start  [d] stop  [r] restart  [X] destroy  [esc] back  [q]uit"))))

(defn- info-row [label value]
  (str (style/render label-style (format "%-13s" label)) " " value))

(defn- session-link-entries
  "Read the highlighted session's links. Returns [] when any error escapes —
   the panel must never throw."
  [project session]
  (try
    (links/read-links (state/session-key (name project) session))
    (catch Exception _ [])))

(def ^:private link-indent "              ")

(defn- render-link-rows
  "Sequence of strings — one type-header row plus one row per link.
   Empty when entries is empty; only types with entries are emitted."
  [entries]
  (when (seq entries)
    (apply concat
           (for [[t ls] (links/group-by-type entries)]
             (cons (str link-indent
                        (style/render label-style
                                      (links/display-labels t (name t))))
                   (for [{:keys [url title]} ls]
                     (str link-indent "  " url
                          (when (seq title) (str " — " title)))))))))

(defn- session-info-body
  "The inline session-info block for the selected detail row. `data` is the
   lifecycle session map (`:worktree :container`) with `:url`, its app's address;
   what is nil — the container of a session that is down, the address of one with
   no app — falls back to `—`. The
   session name + status already show on the list row above, so this block leads
   straight with the machine facts and links."
  [project session data]
  (let [{:keys [worktree container url]} data
        dash      "—"
        home      (state/session-home-dir project session)
        entries   (session-link-entries project session)
        link-rows (render-link-rows entries)]
    (str/join "\n"
              (concat
               [(info-row "app"          (or url dash))
                (info-row "container"    (or container dash))
                (info-row "session home" home)
                (info-row "worktree"     (or worktree dash))]
               (when link-rows
                 (cons (info-row "links" "") link-rows))))))

(defn- ^{:malli/schema [:=> [:cat :any :any] :any]} environment-block
  "The workstream's environment panel body: a live status line (from the probed
   dev-state) plus the resolved session's machine facts (app URL, container, home,
   worktree, links). The empty-state string when the workstream has no runnable
   version yet. Reads dev-state + lifecycle facts; the view calls it each render."
  [project ws-id]
  (if-let [sname (:name (work/environment project ws-id))]
    (let [st    (dev/session-dev-state project ws-id sname)
          glyph (case (:state st)
                  :running                          "●"
                  (:starting :stopping :restarting) "◐"
                  "○")
          head  (info-row "status" (str glyph "  " (clojure.core/name (or (:state st) :down))))]
      (str head "\n" (when-let [w (:warning st)] (str (info-row "warning" w) "\n"))
           (session-info-body project sname (assoc (session-facts project sname) :url (:url st)))))
    (style/render subtle-style "no runnable version yet")))

(defn- text-viewport
  "Viewport over `content`, sized to the stashed terminal height (minus
   header/footer chrome); falls back to 22 visible lines before the first
   window-size message arrives. Used by the action-error panel."
  [state content]
  (let [h  (or (some-> state :size second) 28)
        vh (max 5 (- h 6))]
    (viewport/viewport content :height vh)))

(defn- modal-body [state]
  (case (:modal state)
    :confirm-destroy
    (let [{:keys [project session]} (:modal-target state)]
      (str (style/render warning-style "destroy ")
           project "/" session
           (style/render warning-style " ?")))

    :action-error
    (viewport/viewport-view (:viewport (:modal-target state)))

    :create-session
    (text-input/text-input-view (:modal-input state))

    :fire-pick-project
    (item-list/list-view (:picker (:modal-target state)))

    :fire-pick-trigger
    (let [{:keys [picker error]} (:modal-target state)]
      (if error
        error
        (item-list/list-view picker)))

    :fire-input-payload
    (let [{:keys [trigger keys idx values]} (:modal-target state)
          k (nth keys idx)]
      (str "Trigger: " (name (:name trigger)) "\n"
           "Payload field " (inc idx) " of " (count keys)
           ": " (name k) "\n\n"
           (text-input/text-input-view (:modal-input state))
           (when (seq values)
             (str "\n\nFilled so far:\n"
                  (str/join "\n"
                            (for [[fk v] values]
                              (str "  " (name fk) " = " v)))))))

    :halt-confirm
    "Halt the coordinator? New envelopes will queue; existing in-flight\nRuns continue to terminal state."

    :halt-resume-confirm
    (str "Resume coordinator?\n\n"
         (when-let [h (control/halt-info)]
           (str "Currently halted by " (name (:source h))
                (when (:note h) (str " (" (:note h) ")"))
                ".")))

    (:clear-breaker :resume-trigger)
    (item-list/list-view (:picker (:modal-target state)))

    :stage-picker
    (item-list/list-view (:picker (:modal-target state)))

    :pickup-input
    (text-input/text-input-view (:modal-input state))

    :ops
    (str (status-bar) "\n\n"
         (when-let [h (control/halt-info)]
           (str "halted by " (name (:source h))
                (when (:note h) (str " — " (:note h))) "\n\n"))
         (let [tripped (control/tripped-triggers)]
           (if (seq tripped)
             (str "breakers:\n"
                  (str/join "\n" (for [{:keys [project trigger info]} tripped]
                                   (str "  " (name project) "/" (name trigger)
                                        "  —  " (runs-view/breaker-reason info)))))
             "no breakers tripped")))))

(defn- busy-label [verb]
  (str (get-in action-defs [verb :gerund] "Working on") " "))

(defn- view [state]
  (cond
    ;; In-app action in flight: spinner panel, input swallowed by the guard.
    (:busy state)
    (let [{:keys [verb subject spinner]} (:busy state)]
      (str (header state) "\n\n"
           (spinner/spinner-view spinner) "  "
           (busy-label verb) subject " …\n\n"
           (style/render subtle-style "please wait — this can't be interrupted")))

    (:modal state)
    (str (header state) "\n\n"
         (modal-body state) "\n\n"
         (footer state))

    :else
    (str (header state) "\n"
         (when (= :board (:screen state))
           (str (origin-strip (:origin state)) "\n"
                (let [fs (facet-strip (:project state) (:origin state) (or (:facet-filter state) {}))]
                  (if (str/blank? fs) "" (str fs "\n")))))
         "\n"
         (if (= :workstream (:screen state))
           (str (environment-block (:project state) (:ws-id state)) "\n\n")
           (str (item-list/list-view (:list state)) "\n\n"))
         (when-let [s (:status state)]
           (str (style/render status-style s) "\n"))
         (footer state))))

;; ---------------------------------------------------------------------------
;; Entry point
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat] :any]}
  run-once
  "Run the TUI once. Returns the queued action — :quit | [:verb project session...].

   Alt-screen (full-screen) mode. charm's alt-screen path historically stranded
   the previous frame on resize (it resizes JLine's Display but never clears the
   physical screen); `nido.platform.charm-patch` vendors the fix — its create-renderer
   wrapper captures the renderer, and `update-fn`'s window-size handler calls
   `clear-on-resize!` to wipe + invalidate the cache before charm's render!.
   `install!` is idempotent, so calling it on every run-once is safe."
  []
  (reset! exit-action :quit)
  (charm-patch/install!)
  ;; The board re-renders on every tick, so this process holds its rows.
  (work/hold!)
  (listen-for-moves!)
  (program/run {:init     init-fn
                :update   update-fn
                :view     view
                :alt-screen true})
  @exit-action)
