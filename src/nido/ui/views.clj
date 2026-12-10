(ns nido.ui.views
  "Hiccup view functions for the nido dashboard."
  (:require [clojure.string :as str]
            [hiccup2.core :as h]
            [nido.coordinator.report :as report]
            [nido.coordinator.view.recoveries :as recoveries-view]
            [nido.coordinator.view.runs :as runs-view]
            [nido.coordinator.view.workstreams :as wsv]
            [nido.coordinator.control :as control]
            [nido.platform.process :as process]
            [nido.ui.markdown :as md]
            [nido.libraries.ui.wire :as wire]
            [nido.ui.registry :as registry]
            [nido.ui.components.control :as c]
            [nido.ui.components.state :as state]
            [nido.ui.components.row :as row]
            [nido.libraries.ui.block :as block]
            [nido.ui.components.ask :as ask]
            [nido.coordinator.work :as work]))

(defn- when-visible
  "Poll expression `expr` guarded so a hidden tab skips it: an open tab nobody looks at polled
   the pane every 3s and the board every 5s, each poll most of a CPU-second in the dashboard."
  [expr]
  (str "!document.hidden && " expr))

;; ---------------------------------------------------------------------------
;; Layout

;; ---------------------------------------------------------------------------
;; Shell (persistent rail + content area) — replaces per-page headers.

(defn- tally-items
  "The items of kind `kind` the tally holds for `project`."
  [tally project kind]
  (get-in tally [:by-project project kind] []))

(defn- gate-kind? [kind] (not= :chat kind))

(defn- unread-reason
  "Why `project`'s gates could not be read, or nil when they were: what a gate kind's count of it
   is marked by."
  [tally project]
  (get-in tally [:unavailable project]))

(defn- kinds-count
  "How many items of `kinds` the tally holds for `project`."
  [tally project kinds]
  (reduce + 0 (map #(count (tally-items tally project %)) kinds)))

(defn- count-badge
  "A count in the top bar's badge style, under `id`. `unread` — why its project's gates could not
   be read, when they could not — marks it as not fully read rather than the zero style, so an
   unread project never shows as nothing needing you."
  [id n unread]
  (if unread
    [:span {:id id :class "rail-badge unread" :title (str "not fully read: " unread)} (str n "?")]
    [:span {:id id :class (str "rail-badge" (when (zero? n) " zero"))} n]))

(defn- kind-badge
  "The top bar's count of kind `kind` for the focused project. A gate kind of a project whose gates
   could not be read is counted as not fully read."
  [{:keys [tally scope]} kind]
  (count-badge (str "rail-needs-" (name kind)) (count (tally-items tally scope kind))
               (when (gate-kind? kind) (unread-reason tally scope))))

(defn- kind-links
  "The top bar's needs kinds: one icon per kind, in needs-kinds' order, each beside the focused
   project's count of that kind alone and linking to the home page's list of that kind. An icon
   is always shown; one whose count has the zero style is dimmed (the stylesheet reads the badge),
   so a patch of the badges alone keeps the dimming true."
  [{:keys [active kind scope] :as ctx}]
  (for [k state/needs-kinds]
    [:a {:class (str "topbar-link kind-link" (when (and (= :needs active) (= k kind)) " active"))
         :href  (str "/?scope=" scope "&kind=" (name k))
         :aria-label (state/needs-kind-heading k)}
     (state/kind-mark k) (kind-badge ctx k)]))

(defn- switcher-mark
  "What a drop-down entry says of its project: the needs-you dot and its count summed over the
   kinds while it has any item, nothing when it has none — and, for a project whose gates could
   not be read, its count marked as not fully read."
  [tally project]
  (let [n      (kinds-count tally project state/needs-kinds)
        unread (unread-reason tally project)]
    [:span {:id (str "switcher-needs-" project) :class "switcher-needs"}
     (when (pos? n) (state/needs-mark (str n " need you")))
     (cond
       unread    [:span {:class "switcher-count unread" :title (str "not fully read: " unread)} (str n "?")]
       (pos? n)  [:span.switcher-count n])]))

(defn- rail-health [{:keys [state]}]
  (let [s (name (or state :down))]
    [:div {:id "rail-health" :class "rail-health"}
     (c/quiet-button {:class "rail-health-btn" "data-on:click" "$opsOpen = !$opsOpen"
                      :title "ops panel"}
                     [:span {:class (str "dot dot-" s)}] [:span.rail-health-l s])]))

(def ^:private slices
  "The sidebar: the focused project seen as a system, one slice per perspective.

   Legacy is the workstream board, standing in until the other three have
   content — Domain and Functionality render a placeholder (see
   `slice-page`); Structure frames fukan's explorer (`structure-page`); Presentation frames the
   project's component catalog as its own app serves it (`presentation-page`). It comes first and stands apart from them, because it is not
   a perspective on the system but the work as it was listed before there were
   any. It keeps the /workstreams path because every workstream link in the
   dashboard already points there."
  [[:workstreams   "/workstreams"   "Legacy"]
   [:domain        "/domain"        "Domain"]
   [:functionality "/functionality" "Functionality"]
   [:structure     "/structure"     "Structure"]
   [:presentation  "/presentation"  "Presentation"]])

(def ^:private slice-path (into {} (map (juxt first second)) slices))

(def ^:private slice-label
  "A slice's name, as the sidebar shows it — the one place a page reads its own name or another
   slice's from, so renaming a slice is one edit to `slices`."
  (into {} (map (juxt first #(nth % 2))) slices))

(defn- project-switcher
  "Which project the sidebar is about. Picking one stays on the slice you are
   reading; from a page that is not a slice it opens the board. A selection is
   dropped: it names a workstream of the project being left. Each entry says where
   the person is needed in its project (`switcher-mark`), from the request's tally."
  [{:keys [active scope projects tally]}]
  (let [path (slice-path active "/workstreams")]
    [:details.switcher {"data-on:click__outside" "el.open = false"}
     [:summary {:title "focused project"} [:span scope] " ▾"]
     [:div.menu
      (for [p projects]
        [:a {:href (str path "?scope=" p) :class (when (= p scope) "active")}
         [:span.switcher-name p] (switcher-mark tally p)])]]))

(defn- topbar
  "The top bar: the project switcher, what needs the person in the focused project — one icon
   and count per kind — and the menu holding nido's own pages. A page whose own list poll does
   not patch the counts (`:rail-polled?`) gets a poll of its own for them."
  [{:keys [active scope rail-polled?] :as ctx}]
  [:header (cond-> {:class "topbar"}
             (not rail-polled?)
             (assoc :data-on-interval__duration.5s (when-visible (str "@get('/_fragment/rail?scope=" scope "')"))))
   [:a.topbar-brand {:href "/" :title "nido"}
    [:img.topbar-logo {:src "/nido-logo.png" :alt "nido" :width 44 :height 44}]]
   (project-switcher ctx)
   [:div.topbar-gap]
   (kind-links ctx)
   [:details.gear {"data-on:click__outside" "el.open = false"}
    [:summary {:title "menu" :aria-label "menu"} "⚙"]
    [:div.menu
     [:a {:href "/operations" :class (when (= :operations active) "active")} "Operations"]
     [:a {:href "/development" :class (when (= :development active) "active")} "Development"]]]])

(def ^:private side-open-storage-key
  "The localStorage key holding whether the person left the sidebar open — the one place that
   choice is kept, since the server reads no preference."
  "nidoSideOpen")

(def ^:private chrome-signals-init
  "data-signals__ifmissing for <body>: the chrome's client state. `sideOpen` is seeded from the
   person's stored choice, and with none stored the sidebar starts collapsed. <body> is never
   patched, so __ifmissing only seeds it on a full page load."
  (str "{opsOpen: false, sideOpen: localStorage.getItem('" side-open-storage-key "')==='true'}"))

(defn- sidebar
  "The focused project's slices, and the daemon's state at the foot. Every link
   carries the focus, so the sidebar reads the same on every page — on a page
   that is not a slice, none is active.

   Collapsed — how it starts until the person opens it — it is a rail showing only its toggle and
   the health foot. Whether it is open is the `open` class Datastar sets from `$sideOpen`, on the
   nav rather than <body>: hiccup writes an element's attributes sorted, so a class binding on
   <body> would run before <body>'s own signals are seeded. The class stays outside #rail-health,
   which renders the same either way."
  [{:keys [active scope daemon]}]
  [:nav.sidebar {"data-class:open" "$sideOpen"}
   (c/icon-button {:class "side-toggle"
                   "data-on:click" (str "$sideOpen = !$sideOpen; localStorage.setItem('"
                                        side-open-storage-key "', $sideOpen)")
                   "data-attr:aria-expanded" "$sideOpen"
                   :aria-expanded "false"
                   :title "Show or hide the sidebar" :label "Toggle the sidebar"}
                  "☰")
   (for [[id href label] slices]
     (list
      [:a {:class (str "side-link" (when (= id active) " active"))
           :href  (str href "?scope=" scope)}
       label]
      (when (= :workstreams id) [:hr.side-divider])))
   (rail-health daemon)])

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  rail-status-fragment
  "The live top-bar elements, for SSE patching alongside a surface fragment: the focused
   project's count of each kind, each drop-down entry's mark, and the daemon's health — all from
   the one `:tally` the request counted. Patched by id, so a link's place and the drop-down's
   being open are left as the page has them."
  [{:keys [daemon tally projects] :as ctx}]
  (str (h/html (for [k state/needs-kinds] (kind-badge ctx k)))
       (h/html (for [p projects] (switcher-mark tally p)))
       (h/html (rail-health daemon))))

(defn ^{:malli/schema [:=> [:cat :any :keyword] :string]}
  fire-signal
  "Signal name for one fire-form input: JS-identifier-safe (hyphens → underscores).
   The /ops/fire route reads the SAME name back out of the signal body — keep the
   two sides on this one fn."
  [trigger-name k]
  (str "fire_" (str/replace (name trigger-name) "-" "_")
       "_" (str/replace (name k) "-" "_")))

(defn- fleet-idle-str [{:keys [idle-ms]}]
  (if (nil? idle-ms)
    "no agent"
    (let [h (quot idle-ms 3600000)]
      (if (>= h 48) (str (quot h 24) "d") (str h "h")))))

(defn- ops-post
  "`@post(…)` expression for ops action `path`, carrying the focused project `scope` of the page
   it was drawn on: the action answers with the top bar's counts, and without it they would be
   read for whichever project the focus cookie last named, not the page's."
  [scope path]
  (str "@post('" path (when scope (str "?scope=" (java.net.URLEncoder/encode (str scope) "UTF-8"))) "')"))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:? [:maybe :string]]] :any]}
  fleet-card
  "Fleet memory: what every live session costs together, and what is idle enough
   to reclaim.

   Deliberately carries NO per-session memory column. `work/all-machine-rows`
   already owns that number and already renders it on the workstream pane and
   the winding-down band; a third copy here would drift from the two already on
   the board. What this card knows that the board cannot is the AGGREGATE — the
   machine total every session adds up against — and which sessions nothing is
   driving. That is the question the board has no way to ask.

   This is where the 2026-07-21 dissolve-system design put it: `/system` was the
   only surface that revealed the RAM-eater, and its global, not-per-workstream
   residue was rehomed to exactly this ambient chrome.

   `nil` renders as unavailable rather than as an empty fleet — a probe that
   failed must not read as a machine with nothing on it. `scope` is the focused project of the
   page it is drawn on, which its actions carry."
  ([fleet] (fleet-card fleet nil))
  ([{:keys [sessions in-use machine over? candidates signals-ok?] :as fleet} scope]
  [:div.card {:class (when over? "fleet-over")}
   [:strong "Fleet"]
   (if (nil? fleet)
     [:div [:span.meta "unavailable"]]
     (let [frac (when (and in-use machine (pos? machine))
                  (min 1.0 (/ (double in-use) machine)))
           more (max 0 (- (count candidates) 3))]
       (list
        [:div.fleet-head
         [:span (process/human-bytes in-use) " / " (process/human-bytes machine)]
         [:span.fleet-pct.meta (when frac (str (Math/round (* 100.0 frac)) "%"))]]
        (c/meter {:value (or frac 0) :over? (boolean over?) :class "fleet-meter"
                  :aria-label "Memory the fleet uses, of the machine's"})
        [:div.meta (str sessions " live session" (when (not= 1 sessions) "s"))]
        (cond
          (seq candidates)
          (list
           [:div.meta.fleet-note "Nothing driving these:"]
           (for [c (take 3 candidates)]
             (list
              [:div.fleet-cand
               [:span.nm (str (:project c) "/" (:session c))]
               [:span.sz (process/human-bytes (:bytes c)) " · " (fleet-idle-str c)]
               (if (:pending? c)
                 [:span.meta "stopping…"]
                 (c/button
                  {"data-on:click"
                   (ops-post scope (str "/ops/fleet/" (:project c) "/"
                                        (java.net.URLEncoder/encode (str (:session c)) "UTF-8")
                                        "/down"))}
                  "down"))]
              ;; A stop that failed keeps its button — the action stays retryable —
              ;; and says why. The panel polls every 5s, so this is the only place
              ;; the click's outcome is ever reported.
              (when-let [err (:error-msg c)]
                [:div.meta.meta-failed err])))
           (when (pos? more) [:div.meta (str "+" more " more")]))

          ;; A blind probe also produces no candidates, and "nothing is idle" is a
          ;; claim the snapshot cannot make from an absent signal. Same defect as
          ;; the predicate's, one layer up: silence must not be read as an answer.
          (false? signals-ok?)
          [:div.meta.fleet-note "Idle check unavailable."]

          :else
          [:div.meta.fleet-note "Nothing idle — every session was touched today."]))))]))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  ops-panel-fragment
  "The ambient ops chrome: daemon state, halt/resume, open breakers with why
   each is open — clear for a trip, resume for a person's pause — and how many fires each holds,
   the held fires awaiting a person's decision (`:held`, from control/held-fires) — Fire while
   its breaker is closed, Discard on every one not yet fired — with `:held-refusal` the reason the
   last decision was refused, and a fire form per manual trigger (placeholder-less →
   one click; placeholder-carrying → one input per {{event/*}} key, signals
   fire_<trigger>_<key>). No route of its own — lives behind the rail dot. `:scope` is the
   focused project of the page it is drawn on, which every action it posts carries."
  [{:keys [daemon halt breakers held held-refusal triggers fleet scope]}]
  (str
   (h/html
    [:div {:id "ops-panel" :class "ops-panel"}
     [:div.card
      [:span {:class (str "dot dot-" (name (or (:state daemon) :down)))}]
      " daemon " (name (or (:state daemon) :down))
      (when-let [hb (:heartbeat-at daemon)] [:span.meta " · heartbeat " hb])]
     [:div.card
      (if halt
        (list [:span "⏸ halted by " (name (:source halt))
               (when (:note halt) (str " — " (:note halt)))]
              (c/button {:emphasis :primary "data-on:click" (ops-post scope "/ops/resume")} "Resume"))
        (list [:span "running"]
              (c/button {:emphasis :danger "data-on:click" (ops-post scope "/ops/halt")} "Halt")))]
     (fleet-card fleet scope)
     [:div.card
      [:strong "Breakers"]
      (if (seq breakers)
        ;; A pause is a person's decision and a trip is a fault, so each gets its own lever:
        ;; clearing a trip never lifts a pause, and only "resume" does.
        (for [{:keys [project trigger info]} breakers
              :let [lever (fn [verb label]
                            (c/button {"data-on:click"
                                       (ops-post scope (str "/ops/breakers/" (name project) "/" (name trigger) "/" verb))}
                                      label))]]
          [:div.actions
           [:span.mono (str (name project) "/" (name trigger))]
           [:span.meta (str " — " (runs-view/breaker-reason info))]
           (let [n (count (filter #(and (= (name project) (name (:project %)))
                                        (= (name trigger) (name (:trigger %))))
                                  held))]
             (when (pos? n)
               [:span.meta (str " · holds " n " fire" (when (not= 1 n) "s"))]))
           (when (:tripped? info) (lever "clear" "clear"))
           (when (:disabled-by-user? info) (lever "resume" "resume"))])
        [:span.meta "none tripped"])]
     ;; What an open breaker held back. Clearing or resuming the breaker fires none of it: a
     ;; person decides each one here, or with bb nido:trigger:held:fire / :discard.
     (when (or (seq held) held-refusal)
       [:div.card
        [:strong "Held fires"]
        (when held-refusal [:div.meta.meta-failed held-refusal])
        (for [{:keys [project trigger ref identity held-at state breaker-open?]} held
              :let [lever (fn [verb label]
                            (c/button {"data-on:click"
                                       (ops-post scope (str "/ops/held/" (name project) "/" (name trigger) "/"
                                                            (java.net.URLEncoder/encode (str identity) "UTF-8")
                                                            "/" verb))}
                                      label))]]
          [:div.actions
           [:span.mono (str (name project) "/" (name trigger))]
           [:span (str " " (or ref "—"))]
           [:span.meta (str " · " identity " · held " held-at
                            " · breaker " (if breaker-open? "open" "closed"))]
           (if (= :firing state)
             [:span.meta " · firing…"]
             (list (when-not breaker-open? (lever "fire" "Fire"))
                   (lever "discard" "Discard")))])])
     [:div.card
      [:strong "Fire trigger"]
      (for [[project ts] triggers
            {:keys [name payload] :as _t} ts]
        (let [ks (control/trigger-placeholders (or payload "{}"))]
          [:div.fire-row
           [:span.mono (str (clojure.core/name project) "/" (clojure.core/name name))]
           (for [k ks]
             (c/text-input {"data-bind" (fire-signal name k)
                            :placeholder (clojure.core/name k)}))
           (c/button {"data-on:click"
                      (ops-post scope (str "/ops/fire/" (clojure.core/name project)
                                           "/" (clojure.core/name name)))}
                     "fire")]))]])))

(defn ^{:malli/schema [:=> [:cat :map :any] :any]}
  shell
  "Page chrome: top bar, sidebar, content area. `ctx` carries
   {:active :title :tally :kind :daemon :scope :projects}, where :scope is the
   focused project — always one project, never \"all\" — :tally what needs the person, by
   project and kind, as the server counted it for the request, :rail-polled? true on a page whose
   own list poll patches the top bar's counts, and :bleed?, true for a page
   that fills the content area edge to edge and scrolls within itself, and :side-chat, the chat's
   side panel (hiccup) when the page carries one — the grid gives it a column; `content` is hiccup.
   The top bar's counts are the focused project's, so the ops poll that patches them carries its
   scope."
  [{:keys [title bleed? side-chat] :as ctx} & content]
  (str
   (h/html
    [:html {:lang "en"}
     [:head
      [:meta {:charset "utf-8"}]
      [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
      [:link {:rel "icon" :type "image/png" :href "/favicon.png"}]
      [:title (or title "nido") " — nido"]
      (wire/script)
      [:style (h/raw (registry/assembled-stylesheet))]]
     [:body {:data-signals__ifmissing chrome-signals-init}
      (topbar ctx)
      (sidebar ctx)
      (into [:main {:class (str "content" (when bleed? " bleed"))}] content)
      side-chat
      [:div.ops-wrap {:data-show "$opsOpen"
                      :data-on-interval__duration.5s (when-visible (str "$opsOpen && @get('/_fragment/ops?scope=" (:scope ctx) "')"))}
       [:div {:id "ops-panel"} [:p.meta "…"]]]]])))

(defn ^{:malli/schema [:=> [:cat :map :keyword] :any]}
  slice-page
  "A slice with nothing populating it yet: its name, and where the focused
   project's workstreams are meanwhile."
  [{:keys [scope] :as ctx} slice]
  (let [label (slice-label slice)]
    (shell
     (assoc ctx :active slice :title label)
     [:h1 label]
     [:p.meta "Nothing populates this slice yet. "
      [:a {:href (str (slice-path :workstreams) "?scope=" scope)} (slice-label :workstreams)]
      " holds " scope "'s workstreams meanwhile."])))

(defn- structure-tabs
  "The Structure slice's three tabs over the focused project, in order: Explore — its declared
   design, and Explorer chats over its code — Establish — the sessions stress-testing a candidate
   pattern — and Drain — the drains rolling an established pattern out across it."
  [scope current]
  (let [q (str "?scope=" (java.net.URLEncoder/encode (str scope) "UTF-8"))]
    (c/tabs {:class "structure-tabs" :aria-label "Structure views"}
            [{:label "Explore" :href (str "/structure" q) :current? (= :explore current)}
             {:label "Establish" :href (str "/structure/establish" q) :current? (= :establish current)}
             {:label "Drain" :href (str "/structure/drains" q) :current? (= :drains current)}])))

(defn- explore-start
  "The start of an Explorer chat on the focused project: a side chat, pinned to this tab, that
   reads a copy of the project's main and changes nothing. It opens the chat panel on it."
  [scope]
  [:div.structure-head
   [:p.meta (str "Ask about " scope "'s code, or bounce ideas on how to restructure it.")]
   (c/button {"data-on:click" (str "window.dispatchEvent(new Event('nido-chat-open')); "
                                   "@post('/_chat/new?role=explorer', {filterSignals: {include: /^$/}})")}
             "Explore with an agent")])

(defn ^{:malli/schema [:=> [:cat :map :map :string] :any]}
  structure-page
  "The Structure slice's Explore tab: the focused project's declared design on `main`, in fukan's
   explorer framed edge to edge beneath the slice's three tabs and the start of an Explorer chat
   on the project. `explorer` is what `nido.ui.structure/ensure!` answered; `view` is the query the
   frame opens on. A project with no design, or no `main`, gets a sentence instead — anything the
   explorer itself has to say, starting or failing, it says inside the frame."
  [{:keys [scope] :as ctx} {:keys [status]} view]
  (case status
    (:starting :serving :failed)
    (shell (assoc ctx :active :structure :title "Structure" :bleed? true)
           [:div.structure-wrap
            [:div (structure-tabs scope :explore) (explore-start scope)]
            [:iframe.structure-frame
             {:src   (str "/structure/explorer/" (java.net.URLEncoder/encode (str scope) "UTF-8")
                          "/?" view)
              :title (str scope "'s declared design")}]])
    (shell (assoc ctx :active :structure :title "Structure")
           (structure-tabs scope :explore)
           (explore-start scope)
           [:h1 "Structure"]
           [:p.meta (if (= :no-main status)
                      (str scope " has no main bookmark to read a design from.")
                      (str scope " declares no design on main — nothing for fukan to draw."))])))

(defn ^{:malli/schema [:=> [:cat :map :map] :any]}
  presentation-page
  "The Presentation slice: the focused project's component catalog, framed edge to edge at the
   `:src` its `target` names (see `nido.ui.presentation/target`), or the target's `:why` when there
   is nothing to frame."
  [{:keys [scope] :as ctx} {:keys [src why]}]
  (if src
    (shell (assoc ctx :active :presentation :title "Presentation" :bleed? true)
           [:iframe.presentation-frame {:src src :title (str scope "'s component catalog")}])
    (shell (assoc ctx :active :presentation :title "Presentation")
           [:h1 "Presentation"]
           [:p.meta why])))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  development-page
  "Pages for working on nido's own dashboard, one tile each."
  [ctx]
  (shell
   (assoc ctx :active :development :title "Development")
   [:div.ops-col
    [:h1 "Development"]
    [:div.ops-cards
     [:a.ops-card {:href "/_catalog"}
      [:div.ops-card-title "UI Catalog"]
      [:div.meta "Every dashboard component in its scenes, with a chat beside it."]]]]))

;; ---------------------------------------------------------------------------
;; Components

;; ---------------------------------------------------------------------------
;; Fragments (for SSE updates)

;; ---------------------------------------------------------------------------
;; Gate inbox (cross-project human-decision queue over nido.coordinator.work)

(defn- pause-line
  "The pane's pause control under its Status heading: while a person's pause stands, that it does
   and why, with Resume; otherwise a quiet Pause. Pausing is the person's choice not to push the
   workstream forward for now, so it is offered on every open workstream and asks nothing."
  [project ws-id pause]
  (let [post (fn [verb] (str "@post('/workstreams/" project "/" ws-id "/" verb "')"))]
    (if pause
      [:div.pause-line
       [:span (str "Paused" (when-let [n (:note pause)] (str " — " n)))]
       (c/button {:class "pause-ctl" "data-on:click" (post "resume")} "Resume")]
      [:div.pause-line
       (c/button {:class "pause-ctl" "data-on:click" (post "pause") :title "stop pushing this forward for now"} "Pause")])))

(defn- links-row
  "The workstream's followable external refs under a pane heading — one anchor per
   ref, keyed by its adapter label. Renders nothing when there are none, so a
   ref-less workstream gets no empty box."
  [links]
  (when (seq links)
    [:div.links
     (for [{:keys [label id title url]} links]
       [:div.link-row
        [:span.link-k label]
        [:a {:href url :target "_blank" :title title} (or id url) " ↗"]])]))

(defn- ws-page-href
  "The path of workstream `ws-id`'s own page — where a link that names one workstream as a
   destination goes. The board's rows link to ?sel= instead: opening a row there is glancing,
   and keeps the board beside it."
  [project ws-id]
  (str "/workstreams/" project "/" ws-id))

(defn- pane-heading
  "A detail pane's <h1>: origin badge + label, with the label linking out to the
   primary (first) external ref when there is one, the stable tag beneath it,
   selectable in one click for pasting into a terminal, and a link to the
   workstream's own page. The badge stays outside the anchor so only the title is
   clickable. The page link is drawn wherever the pane is; the workstream's page
   hides it by a stylesheet rule, so the pane never needs to know which page holds it."
  [project ws-id origin label links tag]
  (let [primary (:url (first links))]
    (list
     [:h1 (state/origin-badge origin) " "
      (if primary
        [:a {:href primary :target "_blank"} label " ↗"]
        label)]
     [:p.pane-tag (when tag [:span.pane-tag-id tag])
      [:a.pane-open {:href (ws-page-href project ws-id)} "open page →"]])))

(defn- screen-query
  "Query string (leading ?) rebuilding the active scope from the screen, with
   optional overrides. `:sel` adds the selection (\"project:ws-id\"). The single
   place scope and selection are serialized — so a row link, a poll refresh, and
   a deep link all carry the identical view-state. Scope \"all\" is omitted,
   keeping /workstreams clean."
  [{:keys [scope kind]} & [overrides]]
  (let [sel   (:sel overrides)
        pairs (cond-> []
                (and scope (not= "all" scope)) (conj (str "scope=" scope))
                kind (conj (str "kind=" (name kind)))
                sel (conj (str "sel=" sel)))]
    (if (seq pairs) (str "?" (str/join "&" pairs)) "")))

;; The workstream pane's READING POSITION —
;; {:project :ws-id :entry :rounds :stage :history?} — and the one expression
;; that navigates to it. Everything the reader can move is in that map: which
;; ledger entry is open (nil = none, the resting state), which of its review
;; rounds are unfolded, which arc stage is expanded, and whether the raw ledger
;; index is showing. Every affordance in the pane
;; (an index row, a stage, a round's fold, the viewer's close, the 3s poll) is the same
;; position with one field changed, so none of them can disagree about where the
;; reader is — and the poll, which re-renders the whole pane, lands them back
;; exactly where they were rather than resetting the fold under their cursor.

(defn- position-params
  "The reading position's query params, omitting whatever is at rest."
  [{:keys [entry rounds stage history?]}]
  (cond-> []
    entry        (conj (str "entry=" entry))
    (seq rounds) (conj (str "rounds=" (str/join "," (sort rounds))))
    stage        (conj (str "stage=" (name stage)))
    history?     (conj "history=1")))

(defn- pane-fragment-url
  "The URL of the pane fragment at reading position `pos`. Omits whatever is at rest, so a pane
   nobody has opened anything in polls the bare URL."
  [{:keys [project ws-id] :as pos}]
  (let [ps (position-params pos)]
    (str "/_fragment/workstream/" project "/" ws-id
         (when (seq ps) (str "?" (str/join "&" ps))))))

(defn- pane-fragment
  "`@get(…)` expression for the pane fragment at reading position `pos`."
  [pos]
  (str "@get('" (pane-fragment-url pos) "')"))

(defn- no-router
  "The router for a block that declares no action: nothing is ever routed through it."
  [action _params]
  (throw (ex-info (str "no route for " action) {:action action})))

(defn- pane-location
  "Expression replacing the page's location with the URL of reading position `pos`,
   which view-state/parse reads back as that position. The pane runs it on every
   render: its controls patch the pane without navigating, so without it the
   location would keep only what the page was loaded at — and the location is what
   the side chat reads where the person is from.

   Only the position moves. The path stays: the workstream's own page
   (/workstreams/:project/:ws-id) parses to the same selection, and rewriting it
   would send a reload back to the board; Needs you (/) hosts the pane beside its
   list and stays /, or a reload would open the board instead; anywhere else — the
   board — the selection rides ?sel=. And the `?scope=` the location states stays, read from the location
   because the pane does not know it: without it parse would focus the selection's
   project, and a reload would draw another project's board beside the pane. The `?kind=`
   stays the same way: Needs you named to one kind would otherwise reload to all four.

   One expression, no statements: Datastar splits an expression on semicolons."
  [{:keys [project ws-id] :as pos}]
  (let [own   (str "/workstreams/" project "/" ws-id)
        own?  (str "location.pathname === '" own "'")
        home? "location.pathname === '/'"
        scope "new URLSearchParams(location.search).get('scope')"
        kind  "new URLSearchParams(location.search).get('kind')"
        ps    (concat [(str "(" scope " ? 'scope=' + encodeURIComponent(" scope ") : '')")
                       (str "(" kind " ? 'kind=' + encodeURIComponent(" kind ") : '')")
                       (str "(" own? " ? '' : 'sel=" project ":" ws-id "')")]
                      (map #(str "'" % "'") (position-params pos)))]
    (str "history.replaceState(history.state, '', [" own? " ? '" own "' : " home? " ? '/' : '/workstreams', ["
         (str/join ", " ps) "].filter(Boolean).join('&')].filter(Boolean).join('?'))")))

(defn- at-entry
  "`pos` with ledger entry `seq` open (nil closes the viewer). Clears the round
   folds either way: they index into the report being closed."
  [pos seq]
  (assoc pos :entry seq :rounds nil))

(defn- toggle-round
  "`pos` with review round `n` flipped between folded and not. Rounds are numbered
   within the open entry's report, so this only ever means anything alongside an
   :entry — which is the only place the fold is rendered."
  [pos n]
  (let [open (set (:rounds pos))]
    (assoc pos :rounds (if (open n) (disj open n) (conj open n)))))

(defn- at-stage
  "`pos` with arc stage `st` expanded, or collapsed again when it already was.
   Clears any open entry: the entry a reader had open belonged to the stage they
   just closed, and leaving it open would strand a viewer under a section that is
   no longer on the page."
  [pos st]
  (assoc pos :stage (when-not (= st (:stage pos)) st) :entry nil :rounds nil))

(defn- toggle-history
  "`pos` with the raw ledger index shown or hidden. Independent of everything else
   in the position — the log is a second way to reach the same entries, not a
   different place to be."
  [pos]
  (update pos :history? not))

(declare ask-bar)

(defn- error-block
  "A workstream's error in its pane: what failed and why — each failed turn's reason and the last
   its run wrote to stderr. Its recovery is the gate's action, which the pane's action bar offers
   beneath it."
  [{:keys [what because failures]}]
  [:div.card.error-block
   [:h3 (state/error-mark) " " what]
   [:p because]
   (when (seq failures)
     (into [:ul.error-failures]
           (for [{:keys [turn outcome why stderr]} failures]
             [:li [:code turn] " " (name outcome) " — " why
              (when stderr [:pre.error-stderr stderr])])))])

(defn- needs-item
  "One item of a kind's section: a gate as its needs-you row, an unread chat as the row of the
   workstream its chat is pinned to (the screen's `:chat-rows`, else the workstream named by its
   id). Either opens that workstream's pane beside the list (/?sel=), where the gate is answered
   or the chat is read in the side panel, and the open one is marked."
  [{:keys [selection chats-unseen chat-rows] :as screen} kind item]
  (let [project (str (:project item))
        ws-id   (str (:ws-id item))
        sel     (str project ":" ws-id)
        open?   (and (= project (str (:project selection))) (= ws-id (str (:ws-id selection))))
        href    (str "/" (screen-query screen {:sel sel}))]
    (if (gate-kind? kind)
      (list
       (block/render row/gate-row sel
                     {:gate  (assoc item :selected? open?)
                      :href  href
                      :chat? (contains? chats-unseen {:project project :ws-id ws-id})}
                     {} no-router)
       ;; A drain its slices raised escalations through: their questions are answered on
       ;; the drains page, which lists them beside the drain's own.
       (when (seq (:raised-by item))
         [:a.gate-tag {:href (str "/drains?scope=" project)}
          (str (count (:raised-by item)) " slice question" (when (< 1 (count (:raised-by item))) "s")
               " on the drains page →")]))
      (block/render row/board-row sel
                    {:project   project
                     :row       (or (get chat-rows ws-id) {:ws-id ws-id :label ws-id})
                     :href      href
                     :selected? open?
                     :chat?     true}
                    {} no-router))))

(defn- needs-section
  "One kind's section of the home list: headed by its mark, its words and the focused project's
   count of it, then its items. A gate kind of a project whose gates could not be read names the
   project as not loaded rather than reading as empty."
  [{:keys [tally scope] :as screen} kind]
  (let [items  (tally-items tally scope kind)
        unread (when (gate-kind? kind) (unread-reason tally scope))]
    [:section.needs-kind {:id (str "needs-" (name kind))}
     [:h3.inbox-head (state/kind-mark kind) " " (state/needs-kind-heading kind) " "
      (count-badge (str "needs-" (name kind) "-count") (count items) unread)]
     (cond
       (or (seq items) unread)
       (list
        (when unread
          [:div.gate-err {:data-unavailable scope}
           (str "⚠ " scope ": not loaded — its gates could not be read (" unread ")")])
        (for [item items] (needs-item screen kind item)))
       :else [:p.empty "Nothing here."])]))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  needs-fragment
  "The home list — initial render + SSE refresh: what needs the person in the focused project, one
   section per kind — ask, landing, system error, unread chat — in that order, or the one kind
   the request names alone. Every section and its count is read from the screen's tally. Each
   row opens that workstream's pane beside the list (/?sel=), and the open one is marked."
  [{:keys [kind] :as screen}]
  (str
   (h/html
    [:div {:id "needs"}
     [:div {:id "needs-you"}
      (for [k (if kind [kind] state/needs-kinds)]
        (needs-section screen k))]])))

(defn- gate-action-fragment
  "Shared shape for the immediate, action-keyed gate-action pane fragment:
   headline `msg` over ws-id + the follow-it links. `pane-id` is the element it
   patches — \"ws-pane\", the workstream pane the action was taken from. It keeps
   the pane's own poll, so the pane comes back showing the act's effect on whichever
   page hosts it."
  [msg project ws-id pane-id]
  (str
   (h/html
    [:div {:id pane-id :data-on-interval__duration.3s (when-visible (pane-fragment {:project project :ws-id ws-id}))}
     [:h1 msg]
     [:p.meta "ws " ws-id]
     [:p "Follow it: "
      [:a {:href (ws-page-href project ws-id)} "open workstream →"]
      " · "
      [:a {:href "/workstreams"} "workstreams →"]]])))

(defn ^{:malli/schema [:=> [:cat :any :ProjectName :WorkstreamId :string] :any]}
  gate-action-confirm-fragment
  "Immediate, action-keyed confirmation toast for an action that actually ran.
   :promote is intentionally destination-neutral: a :ready ticket provisions the
   work session, an :incoming Slack report starts triage."
  ([action-id project ws-id pane-id]
   (gate-action-fragment
    (cond
      (work/option-action? action-id)
      ;; Honest for both outcomes: the answer is always recorded on the ledger,
      ;; and the resume happens only if a session is still parked to hear it.
      ;; Which letter it was is on the card the reader is looking at; repeating it
      ;; here would be the one copy free to be wrong.
      "Recording your answer… resuming the agent if one is still listening."

      :else
      (case action-id
        :promote "Promoting…"
        ;; Says what actually happens. It used to promise the agent was resumed
        ;; to write the verdict, and apply! is defined as accepting the verdict
        ;; WITHOUT resuming anybody — so the one sentence a reader got about this
        ;; button described a different button.
        :apply   "Applying the routing and recording your acceptance on the ledger."
        :defer   "Applying the routing with every question left open for whoever builds it."
        :dismiss "✓ Dismissed — off your radar. Nothing written to Notion."
        :restore "✓ Restored — back in the triage queue."
        :start-triage "Starting triage… spawning the agent to investigate."
        :drop    "✓ Dropped — not pursued."
        :done    "✓ Marked done."
        :reply   (str "Resuming the session if one is listening… With nobody listening, your "
                      "words are recorded on the ledger as the blocker's answer.")
        :wake    "Waking its conductor — its next turn hears everything it has yet to hear."
        :land        "Granting the landing — the seat lands it by the procedure its project declares."
        :assert-gate (str "Recording the gate with your evidence and opening the next "
                          "phase — its implementation is owed next.")
        "Done."))
    project ws-id pane-id)))

(defn ^{:malli/schema [:=> [:cat :string :ProjectName :WorkstreamId :string] :any]}
  gate-action-skip-fragment
  "Rendered instead of gate-action-confirm-fragment when the gate action did NOT
   actually run — e.g. server/gate-resolve!'s in-flight guard dropped a
   cross-action click. Same shape as the confirm toast, but `msg` is the
   caller-supplied honest copy (server/resolve-failure-msg's :already-in-flight
   sentence) rather than a per-action success claim about something that never
   happened."
  ([msg project ws-id pane-id]
   (gate-action-fragment msg project ws-id pane-id)))

(defn- conf-chip [{:keys [level]}]
  [:span {:class (str "chip c-conf-" (name level))} (name level)])

(defn- triage-report-card
  "Curated render of a typed triage report: determination + confidence chips, summary,
   directions, an On-apply block, and a collapsed investigation trail (§5)."
  [{:keys [title determination summary confidence design-frame notion-writes trail] :as report}]
  [:div.md
   (when title [:h2 title])
   [:div.report-meta
    [:span {:class (str "chip c-det-" (name determination))} (name determination)]
    (conf-chip confidence)
    (when-let [layer (:defect-layer design-frame)]
      [:span {:class (str "chip c-layer-" (name layer))} (name layer) " defect"])
    [:span.meta (:reason confidence)]]
   (md/render summary)
   (let [questions (report/triage-questions report)] (list
   (when design-frame
     (let [{:keys [governing violated note]} design-frame]
       [:div
        [:h3 "Design frame"]
        (when note [:p note])
        (when (seq governing)
          [:p.meta "Governed by: " (str/join ", " governing)])
        (when (seq violated)
          (into [:ul]
                (for [{:keys [rule source evidence]} violated]
                  [:li rule " " [:span.meta "(" source ")"] " — " [:code evidence]])))]))
   ;; One section per question the report asks, each its directions. The letters a choice is
   ;; recorded by stay in the record and off the screen: what is read is the label.
   (for [{:keys [question context recommendation after directions]} questions
         :when (seq directions)]
     [:div
      [:h3 (or question "Solution directions")]
      (md/render context)
      (when-not (str/blank? recommendation) [:div [:span.meta "Recommended:"] (md/render recommendation)])
      (when-not (str/blank? after) [:div [:span.meta "Once answered:"] (md/render after)])
      (into [:div.options]
            (for [{:keys [label shape effort confidence]} directions]
              [:div.option
               [:div.option-head
                [:strong label]
                [:span.meta (report/effort-label effort)
                 (when confidence (str " · " (name (:level confidence)) " confidence"))]]
               (md/render shape)]))])
   (when notion-writes
     [:div
      [:h3 "On apply →"]
      (into [:ul]
            (concat
             [[:li "Type: " (or (:type notion-writes) "unchanged")]
              ;; What the ticket's size will be, which is not simply the report's
              ;; once directions can be chosen: the largest chosen size lands
              ;; (work/accepted-report). Asked of report/answerable? rather than of
              ;; the buttons, which this block cannot see — it is the predicate
              ;; gate-actions offers Accept under.
              [:li "Effort: "
               (if (and (some (comp seq :directions) questions)
                        (every? (comp report/answerable? :directions) questions))
                 (str "the largest size among the fixes you choose, or "
                      (if (= :squirrel (:effort notion-writes))
                        "left open if you defer"
                        (str (name (:effort notion-writes)) " if you defer")))
                 (report/effort-label (:effort notion-writes)))]]
             (when-let [[from to] (:status-transition notion-writes)]
               [[:li "Status: " [:code from] " → " [:code to]]])
             [[:li "Title: " (:title notion-writes)]]))])
   (when (seq trail)
     [:details.trail
      [:summary "Investigation trail (" (count trail) ")"]
      (into [:ul]
            (for [{:keys [ref note]} trail]
              [:li [:code ref] " — " note]))])))])

(defn- intent-card
  "What the task is for. Never folded: it is the yardstick goal-served is checked
   against, and a collapsed yardstick is one nobody checks."
  [{:keys [goal done-when context]}]
  [:div.md
   [:h2 "Intent — what this is for"]
   (md/render goal)
   [:h3 "Done when"]
   (into [:ul] (for [d done-when] [:li d]))
   (when context [:details.trail [:summary "Context"] (md/render context)])])

(defn- baseline-card
  "Curated render of a baseline: the area and what bounded it, the shape, then the
   two lists that do the routing work — what cannot move, and where it can. Both
   are always shown; they are what every later judgement in the workstream is made
   against, and a collapsed yardstick is one nobody checks.

   `read` and `unknowns` collapse together into the provenance fold: they matter
   when the baseline is doubted, and are noise the rest of the time. An empty
   `unknowns` is a smell rather than a clean bill of health — a baseline that found
   nothing it could not determine usually did not look — so the fold says how many
   there were instead of hiding the count."
  [{:keys [area bounded-by shape load-bearing extension-points health governing
           drift read unknowns]}]
  [:div.md
   [:h2 "Baseline — the current design"]
   [:div.report-meta
    [:span.chip "area"]
    [:span.meta area]
    (when (seq governing)
      [:span.meta " · governed by: " (str/join ", " governing)])]
   [:p.meta "Bounded by: " bounded-by]
   [:h3 "Shape"]
   (md/render shape)
   [:h3 "Load-bearing"]
   (into [:ul]
         (for [{:keys [property evidence] lb-drift :drift} load-bearing]
           [:li property
            [:span.meta " — " (str/join ", " evidence)]
            (when lb-drift [:div.meta "drift from the stance: " lb-drift])]))
   (when (seq extension-points)
     [:div [:h3 "Extension points"]
      (into [:ul]
            (for [{:keys [at how]} extension-points]
              [:li at " — " how]))])
   (when (seq health)
     [:div [:h3 "Health"]
      (for [[axis label] [[:design "Design health"] [:implementation "Implementation health"]]
            :let [items (filter #(= axis (:axis %)) health)]
            :when (seq items)]
        [:div
         [:h4 label]
         (into [:ul]
               (for [{:keys [id observation evidence invisibly-incomplete?]} items]
                 [:li [:code id] " " observation
                  [:span.meta " — " (str/join ", " evidence)]
                  (when invisibly-incomplete?
                    [:div.meta "invisibly incomplete — deferring this leaves the branch untrue"])]))])])
   (when (seq drift)
     [:div [:h3 "Drift from the stance"] (into [:ul] (for [d drift] [:li d]))])
   [:details.trail
    [:summary "Read (" (count read) ") · not determined (" (count unknowns) ")"]
    (into [:ul] (for [r read] [:li [:code r]]))
    (when (seq unknowns)
      (into [:ul] (for [u unknowns] [:li u])))]])

(defn- design-card
  "Curated render of a typed design record: stance + effort chips, the shape and
   its invariants (always shown — they are what review checks against), then the
   optional sections. `assumes` is collapsed: it is the captured inference, useful
   when a design is questioned and noise the rest of the time."
  [{:keys [summary shape invariants standing baseline intent assumes routes
           rejected layers phases seams open supersedes effort]}]
  [:div.md
   [:h2 "Design"]
   [:div.report-meta
    [:span {:class (str "chip c-rel-" (name (:relation standing)))}
     (name (:relation standing))]
    [:span.meta "Effort: " (name effort)]
    (when-let [ps (seq (:principles standing))]
      [:span.meta " · " (str/join ", " ps)])]
   (when-let [n (:note standing)] [:blockquote n])
   (when baseline
     (let [{:keys [relation at breaks note]} baseline]
       [:div
        [:p.report-meta
         [:span {:class (str "chip c-rel-" (name relation))} (name relation)]
         [:span.meta "against baseline entry " (:seq baseline)
          (when at (str " — at: " at))]]
        (when (seq breaks)
          [:div [:p.meta "Load-bearing properties this breaks:"]
           (into [:ul] (for [b breaks] [:li b]))])
        (when note [:blockquote note])]))
   (when intent
     [:p.meta "For: entry " (:seq intent)])
   (when supersedes
     [:p.meta "Supersedes entry " (:seq supersedes) " — " (:why supersedes)])
   (md/render summary)
   [:h3 "Shape"]
   (md/render shape)
   [:h3 "Invariants"]
   (into [:ul]
         (for [i invariants]
           (let [{t :invariant h :holds} (report/invariant i)]
             [:li t (when (= :on-completion h)
                      [:span.meta " (holds on completion)"])])))
   (when (seq phases)
     [:div [:h3 "Phases"]
      (into [:ol]
            (for [{:keys [claim habitable exit undo]} phases]
              [:li claim
               [:ul
                [:li [:span.meta "live meanwhile: "] habitable]
                [:li [:span.meta "exit (" (name (:kind exit)) "): "] (:criterion exit)]
                [:li [:span.meta "undo: "]
                 (case (:how undo)
                   :revert  (str "revert — " (:by undo))
                   :forward (str "forward only — " (:by undo))
                   :none    [:strong "point of no return — " (:why undo)])]]]))])
   (when (seq layers)
     [:div [:h3 "Intended layers"]
      (into [:ol]
            (for [{:keys [claim mode]} layers]
              [:li claim " " [:span.meta "(" (name mode) ")"]]))])
   (when (seq routes)
     [:div [:h3 "Routed from the baseline's health"]
      (into [:ul]
            (for [{:keys [health-id to why ref]} routes]
              [:li [:code health-id] " → "
               [:span {:class (str "chip c-route-" (name to))} (name to)]
               (when why [:span.meta " — " why])
               (when ref [:span.meta " (" ref ")"])]))])
   (when (seq rejected)
     [:div [:h3 "Rejected"]
      (into [:ul]
            (for [{:keys [alternative why-not]} rejected]
              [:li [:strong alternative] " — " why-not]))])
   (when (seq seams)
     [:div [:h3 "Seams"]
      (into [:ul]
            (for [{:keys [what visible-how] :as seam} seams]
              [:li what " — visible as: " visible-how
               (when-let [c (report/seam-closure seam)]
                 [:span.meta "; " c])]))])
   (when (seq open)
     [:div [:h3 "Open"] (into [:ul] (for [o open] [:li o]))])
   (when (seq assumes)
     [:details.trail
      [:summary "Assumes — current design, as inferred (" (count assumes) ")"]
      (into [:ul]
            (for [{:keys [about read drift]} assumes]
              [:li about
               (when (seq read)
                 [:span.meta " — read: " (str/join ", " read)])
               (when drift [:div.meta "drift from the stance: " drift])]))])])

(defn- plan-card [{:keys [summary direction effort steps]}]
  [:div.md
   [:h2 "Implementation plan"]
   [:div.report-meta [:span.meta "Direction: " direction " · Effort: " (name effort)]]
   (md/render summary)
   (when (seq steps)
     [:div [:h3 "Steps"] (into [:ul] (for [s steps] [:li s]))])])

(defn- completed-card [{:keys [summary artifacts design-delta open]}]
  [:div.md
   [:h2 "Implementation completed"]
   (md/render summary)
   [:h3 "Artifacts"]
   (into [:ul]
         (for [{:keys [kind ref url]} artifacts]
           [:li [:strong (name kind)] " " [:code ref]
            (when url [:span " — " [:a {:href url :target "_blank"} url]])]))
   (when design-delta
     (let [{:keys [held? deviations note]} design-delta]
       [:div
        [:h3 "Design " [:span {:class (str "chip c-held-" (if held? "yes" "no"))}
                        (if held? "held" "did not hold")]]
        (when note [:p note])
        (when (seq deviations)
          (into [:ul] (for [d deviations] [:li d])))]))
   (when (seq open)
     [:div [:h3 "Still open"] (into [:ul] (for [o open] [:li o]))])])

(defn- option-card
  "One lettered branch of a blocker. The letter is the whole affordance: it is
   what the button below the report says, so a reader picks by matching a letter
   rather than by re-reading two paragraphs of prose to work out which button is
   which. Derived from position (report/option-letter) at both ends."
  [i {:keys [label consequence recommended?] :as opt}]
  [:div.option
   [:div.option-head
    [:span.option-letter (report/option-letter i)]
    [:strong label]
    (when recommended? [:span.chip.c-opt-rec "recommended"])]
   (md/render (:summary opt))
   (when-not (str/blank? consequence) [:div.meta (md/render consequence)])])

(defn- blocker-card
  "A blocker as it reads back on the timeline: its context, then each question it asks with its
   own branches (report/blocker-questions) — under Needs when it asks one. The agent's prose in
   it renders as Markdown."
  [{:keys [summary] :as blocker}]
  (let [qs (report/blocker-questions blocker)]
    (into [:div.md [:h2 "Blocker"] (md/render summary)]
          (if (next qs)
            (for [{:keys [id question context recommendation options]} qs
                  :let [own (if (= "q1" id) (rest context) context)]]
              [:div
               [:h3 (str (str/upper-case id) " — " question)]
               (map md/render own)
               (when recommendation [:div.meta [:strong "Recommended: "] (md/render recommendation)])
               (when (seq options) (into [:div.options] (map-indexed option-card options)))])
            [[:h3 "Needs"]
             (md/render (report/blocker-question-text blocker))
             (when (seq (:options (first qs)))
               [:div
                [:h3 "Options"]
                (into [:div.options] (map-indexed option-card (:options (first qs))))])]))))

(defn- blocker-answered-card
  "The human's answer to a blocker, as it reads back on the timeline. `:resumed`
   is stated either way — an answer nobody was live to hear is still the decision,
   and the next session to pick this workstream up is what acts on it."
  [{:keys [blocker-seq letter label summary resumed answers]}]
  [:div.md
   [:h2 "Answered"]
   (cond
     ;; One answer per question of a blocker that asked several, each the branch picked, the
     ;; person's words, or left open.
     (seq answers)
     (into [:ul]
           (for [{:keys [question-id letter label summary]} answers]
             [:li [:strong (str/upper-case question-id)] " — "
              (cond letter  (list [:span.option-letter letter] " " [:strong label] (when summary (str ": " summary)))
                    summary summary
                    :else   [:span.meta "left open"])]))
     letter
     [:div.option
      [:div.option-head
       [:span.option-letter letter]
       [:strong label]]
      (md/render summary)]
     ;; An answer a person gave in words, recorded from the session's chat.
     :else [:blockquote (md/render summary)])
   [:p.meta "answers the blocker at entry " blocker-seq
    (if resumed
      (list " · resumed " [:code resumed])
      " · no session was live to resume — the next one reads it here")]])

(defn- triage-accepted-card
  "A human's acceptance of a triage verdict, as it reads back on the timeline: one line per
   question it answered, either the fix chosen or that the question was left open. An open
   question is written out rather than left blank, because leaving it open is an answer too."
  [{:keys [triage-seq] :as accepted}]
  (let [answers (report/accepted-answers accepted)]
    [:div.md
     [:h2 "Accepted"]
     (if (seq answers)
       (into [:div.options]
             (for [{:keys [question direction]} answers]
               [:div.option
                (when question [:p.meta question])
                (if direction
                  (list [:div.option-head
                         [:strong (:label direction)]
                         [:span.meta (report/effort-label (:effort direction))]]
                        (md/render (:shape direction)))
                  [:p "Left open — for whoever builds it."])]))
       [:p "No direction chosen — the routing stands and the implementation "
        "direction is left open."])
     [:p.meta "accepts the triage report at entry " triage-seq]]))

(defn- pr-opened-card [{:keys [url title summary]}]
  [:div.md
   [:h2 "PR opened"]
   [:p [:strong title] " — " [:a {:href url :target "_blank"} url]]
   (when summary (md/render summary))])

(defn- merged-card [{:keys [pr commit url title merged-at]}]
  [:div.md
   [:h2 "Merged"]
   [:p [:strong title] " — " [:a {:href url :target "_blank"} url]]
   [:p [:code (or pr commit)] (when merged-at (str " · " merged-at))]])

(defn- ship-submitted-card [{:keys [session]}]
  [:div.md
   [:h2 "Ship submitted"]
   [:p [:code session] " handed to the merge lane."]])

;; --- review report ---------------------------------------------------------
;; The ledger event carries the verdict + counts; work/hydrate attaches `:detail`
;; — the review-loop's own report (target, rounds, phases, findings), sealed on its
;; loop stream in the core — when the core holds it. The card reads top-down like the terminal frontend:
;; verdict, then one block per round, each round three phase lines deep.

(def ^:private review-status-tone
  "Terminal review status → chip tone. Only a run that produced no review at all
   is an error — whether the review broke or no reviewer could be run; the rest
   of the non-clean statuses stopped short of converging, which is a result, not a
   failure (mirrors nido.review's own reading — see tasks.nido-review/exit-code)."
  {:converged :ok :clean :ok :dry-run :ok
   :review-failed :bad :reviewer-unavailable :bad :timed-out :bad :claim-lapsed :bad})

(defn- review-chip [tone text]
  [:span {:class (str "chip c-rv-" (name tone))} text])

(defn- review-glyph
  "Phase status → its mark. Same vocabulary as the terminal render (review/render)
   so a review reads identically in the pane and in the loop that produced it."
  [status]
  (case status "ok" "✓" ("error" "refused" "failed" "unjudged") "✗" "running" "…" "·"))

(defn- rel-path
  "`file` relative to the reviewed worktree — findings carry absolute paths, and
   the worktree prefix is noise the reader already knows. Unchanged when it sits
   outside `cwd` (or `cwd` is unknown)."
  [cwd file]
  (let [f (str file)]
    (if (and (not (str/blank? (str cwd))) (str/starts-with? f (str cwd "/")))
      (subs f (inc (count (str cwd))))
      f)))

(defn- review-phase-note
  "The one-line outcome of a phase: what each layer found for review, the
   warden's decision, where each fix landed. nil while it is still running.

   `fix-findings` and `commit` are read alongside their replacements so a
   report written before layers existed still renders."
  [{:keys [phase findings overall-correctness decision rulings fix-findings
           commit fixes fixed-count layers status]}]
  (case phase
    "review" (when (= "ok" status)
               (let [skipped (count (filter #(= "skipped" (:status %)) layers))]
                 (str (count findings) " finding" (when (not= 1 (count findings)) "s")
                      (when (pos? skipped) (str " · " skipped " layer"
                                                (when (not= 1 skipped) "s") " skipped"))
                      (when overall-correctness (str " · " overall-correctness)))))
    ("warden" "arbiter" "judge") (when decision
               (str "→ " decision
                    (when-let [n (seq (filter #(= "fix" (name (or (:disposition %) ""))) rulings))]
                      (str " (fix " (count n) ")"))
                    (when (seq fix-findings)
                      (str " (fix " (str/join "," fix-findings) ")"))))
    "fix"    (cond
               (seq fixes)       (str/join " · "
                                          (map #(str (or (:layer %) "branch") " "
                                                     (subs (str (:commit %)) 0
                                                           (min 8 (count (str (:commit %))))))
                                               fixes))
               commit            (str "commit " (subs commit 0 (min 8 (count commit)))
                                      (when fixed-count (str " · " fixed-count " fixed")))
               (= "ok" status)   "no changes")
    nil))

(defn- finding-title
  "A codex finding's title. Codex repeats the priority as a `[P2] ` prefix; the
   chip beside it already says that, so the prefix is dropped rather than printed
   twice."
  [title]
  (str/replace (str title) #"^\[P\d\]\s*" ""))

(defn- finding-chip [priority]
  [:span {:class (str "chip c-p" (min 3 (or priority 3)))} "P" (if priority priority "?")])

(defn- review-finding-line
  "A finding at a glance: severity + title, one line. This is all a folded round
   shows — the shape of what the review found, without its argument."
  [{:keys [title priority]}]
  [:li.rv-finding-line (finding-chip priority) " " [:strong (finding-title title)]])

(defn- review-finding
  "One codex finding in full: severity + title, then where it is and what it says."
  [cwd {:keys [title body priority file line-start line-end]}]
  [:li.rv-finding
   [:div (finding-chip priority) " " [:strong (finding-title title)]]
   (when file
     [:div.rv-loc (rel-path cwd file) ":" line-start
      (when (and line-end (not= line-end line-start)) (str "-" line-end))])
   (when-not (str/blank? body)
     [:div.rv-prose (md/render body)])])

(defn- review-phase
  "One phase of a round: its line, then what it produced — the review's findings,
   the warden's reasoning. Only ever rendered inside an unfolded round, so both
   run inline: the reader asked for exactly this."
  [cwd {:keys [phase findings reason status error] :as ph}]
  [:div.rv-phase
   [:div.rv-phase-head
    [:span.rv-glyph (review-glyph status)]
    [:span.rv-label phase]
    [:span.meta (review-phase-note ph)]]
   (when (seq findings)
     (into [:ul.rv-findings] (map #(review-finding cwd %) findings)))
   (when-not (str/blank? reason)
     [:div.rv-prose (md/render reason)])
   (when error [:div.error-msg error])])

(defn- review-round
  "One round, folded or not.

   FOLDED (the default) it is a summary: the round's status, its phases' outcomes
   on one line — findings count, the warden's decision, the fix's commit — and its
   findings as titles with their severity. That is the shape of the round; a
   converged review is mostly rounds you never need to read past this.

   UNFOLDED it is the phases in full, findings bodies and the warden's reasoning
   included. `toggle` is the @get that flips it, nil where the surface has no
   position to navigate to (the gate pane) — there the round renders unfolded,
   since a reader who cannot open it must not be shown the closed half."
  [cwd open? toggle {:keys [round status phases]}]
  (let [findings (mapcat :findings phases)]
    [:div.rv-round
     [:div (cond-> {:class (str "rv-round-head" (when toggle " rv-foldable"))}
             toggle (assoc "data-on:click" toggle))
      (when toggle [:span.rv-mark (if open? "▾" "▸")])
      [:strong "Round " round]
      (review-chip (case status "clean" :ok "failed" :bad "running" :run :neutral)
                   status)
      (when-not open?
        [:span.meta (str/join " · " (keep review-phase-note phases))])]
     (if open?
       (into [:div] (map #(review-phase cwd %) phases))
       (when (seq findings)
         (into [:ul.rv-findings] (map review-finding-line findings))))]))

(defn- review-card
  "Curated render of a `:review` ledger event: the verdict + counts the event
   itself carries, then the per-round detail (review · warden · fix, each round's
   findings under it) once `:detail` is hydrated. Degrades to the verdict alone
   when the core holds no sealed report of the loop.

   Rounds start FOLDED — see review-round — and unfold through `pos`, the pane's
   reading position, so the 3s poll re-renders them exactly as the reader left
   them. A nil `pos` (the gate pane, which has no such position) renders every
   round unfolded: with nothing to click, the detail has to be on the page."
  [{:keys [status base base-rev rounds findings-fixed fix-attempts defects-settled
           findings-remaining findings-kept remaining-handed
           targets-reviewed targets-skipped run-id report-path summary detail]} pos]
  (let [cwd    (get-in detail [:target :cwd])
        files  (get-in detail [:target :files])
        rounds* (:rounds detail)
        open   (set (:rounds pos))]
    [:div.md
     [:h2 "Review"]
     [:div.report-meta
      (review-chip (get review-status-tone status :warn) (name status))
      ;; Defects removed leads and repairs dispatched follows, because they are
      ;; different sizes and only the first has a later reviewer's silence
      ;; behind it. An entry from before the rename carries only the dispatch
      ;; count and shows that alone.
      ;;
      ;; `remaining` overlaps the dispatch count, and the parenthesis says by
      ;; how much: a repair landed in the final round is dispatched and still
      ;; owed, since nothing re-read the layer.
      ;;
      ;; `kept` is its own number rather than part of `remaining`: a declined
      ;; defect was decided, so the branch owes nothing on it and nobody should
      ;; be sent to look. It is shown at all because deciding to ship a defect
      ;; is a fact about the branch, and a card that omits it reads identically
      ;; to one where the reviewers found nothing.
      [:span.meta rounds " round" (when (not= 1 rounds) "s")
       ;; A run settled from its run dir can hold a nil dispatch count — a fix
       ;; phase that kept no account — and says `unknown` rather than falling
       ;; through to the pre-rename count it does not have.
       " · " (if findings-fixed
               (str findings-fixed " dispatched")
               (str defects-settled " settled (" (if (some? fix-attempts) fix-attempts "unknown")
                    " dispatched)"))
       " · " findings-remaining " remaining"
       (when (pos? (or remaining-handed 0))
         (str " (" remaining-handed " already repaired, unverified)"))
       (when (pos? (or findings-kept 0))
         (str " · " findings-kept " kept"))]]
     [:p.meta "base " base
      (when base-rev (str " @ " (subs base-rev 0 (min 12 (count base-rev)))))
      (when (seq files) (str " · " (count files) " file"
                             (when (not= 1 (count files)) "s") " changed"))
      ;; What the verdict is a verdict on. A skipped target carries an earlier
      ;; run's answer, so a chip reading `clean` over three of eight targets and
      ;; one over all eight are the same chip and different evidence.
      (when targets-reviewed
        (str " · " (if (pos? (or targets-skipped 0))
                     (str targets-reviewed " of "
                          (+ targets-reviewed targets-skipped)
                          " targets read this run")
                     (str "all " targets-reviewed " target"
                          (when (not= 1 targets-reviewed) "s") " read this run"))))]
     (when summary (md/render summary))
     (if (seq rounds*)
       (into [:div.rv-rounds]
             (map (fn [{:keys [round] :as r}]
                    (review-round cwd
                                  (or (nil? pos) (contains? open round))
                                  (when pos (pane-fragment (toggle-round pos round)))
                                  r))
                  rounds*))
       [:p.empty (if (str/blank? (str (or run-id report-path)))
                   "No round detail — this event names no loop."
                   "No round detail — the core holds no sealed report of this loop.")])
     (when-let [id (or run-id (some->> report-path str (re-find #"/runs/([^/]+)/report\.json$") second))]
       [:p.meta "full report → " [:code (str "bb nido:runs:show " id " :json true")]])]))

(defn- design-verdict-card
  "A carried verdict is labelled on the meta line rather than rendered as a
   fresh one. The card's whole claim is that a judge read this code against this
   record; a carry is the same judgment standing, and letting the two look alike
   turns a held position into repeated confirmation."
  [{:keys [verdict round reason invariants-held invariants-broken invariants-unmet
           invariants-unverified load-bearing-held load-bearing-broken findings-classified
           unraised standing-answered needs carried-from]}]
  [:div.md
   [:h2 "Design verdict"]
   [:div.report-meta
    [:span {:class (str "chip c-verdict-" (name verdict))} (name verdict)]
    [:span.meta "after round " round]
    (when carried-from
      [:span.meta "· still standing from entry " carried-from])]
   (md/render reason)
   (when (seq invariants-held)
     [:div [:h3 "Confirmed this round"]
      (into [:ul] (for [i invariants-held] [:li i]))])
   (when (seq invariants-broken)
     [:div [:h3 "Contradicted"]
      (into [:ul]
            (for [{:keys [invariant finding]} invariants-broken]
              [:li invariant [:div.meta "by: " finding]]))])
   (when (seq invariants-unmet)
     [:div [:h3 "Not met yet — the design stands"]
      (into [:ul]
            (for [{:keys [invariant finding]} invariants-unmet]
              [:li invariant [:div.meta "open: " finding]]))])
   (when (seq invariants-unverified)
     [:div [:h3 "Not verified — evidence owed before merge"]
      (into [:ul]
            (for [{:keys [invariant missing]} invariants-unverified]
              [:li invariant [:div.meta "missing: " missing]]))])
   (when (seq load-bearing-broken)
     [:div [:h3 "Broken without being declared"]
      [:p.meta "Properties the area relied on that this change did not say it
                would move — the design failing to be what it said it was."]
      (into [:ul]
            (for [{:keys [invariant finding]} load-bearing-broken]
              [:li invariant [:div.meta "by: " finding]]))])
   (when (seq load-bearing-held)
     [:details.trail
      [:summary "Load-bearing properties still standing (" (count load-bearing-held) ")"]
      (into [:ul] (for [i load-bearing-held] [:li i]))])
   (when (seq findings-classified)
     [:details.trail
      [:summary "Findings by layer (" (count findings-classified) ")"]
      (into [:ul]
            (for [{:keys [finding as]} findings-classified]
              [:li [:span.meta "[" (name as) "] "] finding]))])
   (when (seq unraised)
     [:div [:h3 report/unraised-heading]
      (into [:ul] (for [{:keys [where what]} unraised] [:li [:code where] " — " what]))])
   (when (seq standing-answered)
     [:details.trail
      [:summary "Standing items answered (" (count standing-answered) ")"]
      (into [:ul] (for [{:keys [item answer]} standing-answered]
                    [:li item [:div.meta answer]]))])
   (when needs
     [:div [:h3 (report/verdict-needs-heading verdict)] (md/render needs)])])

(defn- record-findings-list
  "Findings from a round over a record. What each cites leads, because that is
   what separates a finding from an opinion here."
  [findings]
  (into [:ul]
        (for [{:keys [cites claim evidence blocks needs]} findings]
          [:li [:strong (str/join "; " cites)]
           (md/render claim)
           ;; A gap says which derivation it blocks and what the baseline would
           ;; have to say; without those two a reader sees a claim and no reason.
           (when blocks
             [:div "blocks " [:code (name blocks)] " — needs " needs])
           (when (seq evidence)
             [:div.meta (str/join ", " evidence)])])))

(defn- baseline-review-card
  [{:keys [verdict baseline-seq reason confirmed findings]}]
  [:div.md
   [:h2 "Baseline review"]
   [:div.report-meta
    [:span {:class (str "chip c-verdict-" (name verdict))} (name verdict)]
    [:span.meta "of entry " baseline-seq]]
   (md/render reason)
   (when (seq findings)
     [:div [:h3 (report/findings-heading verdict)]
      (record-findings-list findings)])
   (when-not (report/verdict-holds verdict)
     [:blockquote "Re-survey — the design may be sound on a bad premise."])
   (when (seq confirmed)
     [:details.trail
      [:summary "Confirmed against the code (" (count confirmed) ")"]
      (into [:ul] (for [c confirmed] [:li c]))])])

(defn- design-decision-card
  "The pre-implementation decision. What was DERIVED is never folded: it is the
   whole point of the round, and a reader who cannot see what was already ruled
   out has been handed an unreduced question after all."
  [{:keys [recommend design-seq reason checks asks findings]}]
  [:div.md
   [:h2 "Design decision"]
   [:div.report-meta
    [:span {:class (str "chip c-recommend-" (name recommend))} (name recommend)]
    [:span.meta "of entry " design-seq]]
   (md/render reason)
   [:h3 "Derived — already ruled on"]
   (into [:ul]
         (for [{:keys [check status held? note]} checks]
           [:li [:span.meta (case (or status (if held? :held :broken))
                              :held "✓ " :broken "✗ " :underivable "— ")]
            (name check)
            [:div.meta note]]))
   (when (seq findings)
     [:div [:h3 "What the derivation found"] (record-findings-list findings)])
   [:div [:h3 "For you to decide"] (md/render asks)]])

(defn- degraded-card
  "A typed entry this reader could not parse. Shown as what it is — an intact
   record and an inadequate reader — with the payload in a <pre> rather than
   through md/render, which would read the EDN as prose: its * and _ as emphasis,
   its - lines as a list.

   Naming which of the two failures it is matters: an unknown kind means this
   process predates the record and the fix is to restart it on newer code, while
   a schema mismatch means the record and this reader disagree about a kind they
   both know, which is a different problem with a different owner."
  [{:keys [markdown]} {:keys [kind reason]}]
  [:div.md
   [:h2 "Not rendered by this reader"]
   [:blockquote
    (case reason
      :unknown-kind
      (list "This reader has no schema for " [:code (str kind)]
            " — it is older than the entry. The record is intact; restart the "
            "daemon on code that knows this kind.")
      (list "This entry does not match the schema this reader has for "
            [:code (str kind)] " — the two disagree about a kind they both know."))]
   [:pre markdown]])

(defn- qa-plan-card
  "A :qa-plan entry: its sections in `docs/reference/qa-brief.md`'s order and its numbered steps,
   each one action then what should happen — or, for a :none plan, the one line saying why
   nothing a user sees changes."
  [{:keys [surface reason design recipe what-changed before-you-start steps also-check not-in-change]}]
  [:div.md
   [:h2 "QA plan"]
   [:div.report-meta
    [:span.chip (if (= :product surface) "a change a user sees" "nothing a user sees changes")]
    [:span.meta (if recipe
                  (str "plans recipe version " (:seq recipe))
                  (str "plans design " (:seq design)))]]
   (if (= :none surface)
     [:p "Nothing a user sees changes: " reason]
     (list
      (when what-changed [:div [:h3 "What changed"] [:p what-changed]])
      (when before-you-start [:div [:h3 "Before you start"] [:p before-you-start]])
      (when (seq steps)
        [:div [:h3 "Steps"]
         (into [:ol.qa-steps]
               (for [{:keys [action expected]} steps]
                 [:li action [:div.meta "Expected: " expected]]))])
      (when (seq also-check) [:div [:h3 "Also check"] (into [:ul] (for [a also-check] [:li a]))])
      (when (seq not-in-change)
        [:div [:h3 "Not in this change"] (into [:ul] (for [a not-in-change] [:li a]))])))])

(defn- qa-note
  "A walk's note as written — each of its lines a paragraph, so the walker's line breaks stand."
  [note]
  (into [:div] (for [l (str/split-lines (str note)) :when (not (str/blank? l))] [:p.qa-note l])))

(def ^:private qa-outcome-marks {:pass "✓" :fail "✗" :blocked "⊘"})

(defn- qa-screenshot-href [digest] (str "/qa/screenshot/" digest))

(defn- qa-walk-card
  "A :qa-walk entry, hydrated with its plan's steps (`:plan-steps`), whether the QA reading
   counts it (`:counted?`) and whether it names it as walked before the newest build (`:earlier?`;
   neither is said of a walk outside the plan and span it reads): its caveats — the walker's
   note, verbatim, and the app it was walked against — and one row per step in plan order: outcome mark, step number and action, the note,
   and its screenshots as thumbnails, each opening the full image."
  [{:keys [plan app results note plan-steps counted? earlier?]}]
  (let [by-step (into {} (map (juxt :step identity)) results)
        passed  (count (filter #(= :pass (:outcome %)) results))]
    [:div.md
     [:h2 "QA walk of plan " (:seq plan)]
     [:div.report-meta
      [:span.chip (cond counted? "walks the build that lands"
                        earlier? "before the newest build"
                        :else    "not counted by the QA reading")]
      [:span.meta passed " of " (count results) " steps passed"]]
     (when app [:p.meta "Walked against " app])
     (when note [:div [:h3 "How it was walked"] (qa-note note)])
     (into [:ol.qa-walk]
           (for [[i {:keys [id action]}] (map-indexed vector (or (seq plan-steps)
                                                                  (map (fn [r] {:id (:step r) :action (:step r)}) results)))
                 :let [{:keys [outcome note screenshots]} (get by-step id)]]
             [:li {:class (str "qa-step " (some-> outcome name))}
              [:div.qa-step-head
               [:span.qa-o {:title (some-> outcome name)} (qa-outcome-marks outcome "?")]
               [:span.qa-n (str (inc i) ".")]
               [:span action]]
              (when note (qa-note note))
              (when (seq screenshots)
                (into [:div.qa-shots]
                      (for [d screenshots]
                        [:a {:href (qa-screenshot-href d) :target "_blank" :title "open the full screenshot"}
                         [:img.qa-thumb {:src (qa-screenshot-href d) :alt (str "Screenshot of step " (inc i))
                                         :loading "lazy"}]])))]))]))

(defn- report-body
  "Dispatch a gate/ledger report on :format — each typed event gets its curated card,
   markdown reports render through md/render. `pos` is the workstream pane's reading
   position, for the one card that folds (review — see review-card); the gate pane,
   which has no position of its own, omits it."
  ([report] (report-body report nil))
  ([report pos]
   (if-let [d (:degraded report)]
     (degraded-card report d)
     (case (:format report)
     :triage-report            (triage-report-card report)
     :intent                   (intent-card report)
     :baseline                 (baseline-card report)
     :design                   (design-card report)
     :implementation-plan      (plan-card report)
     :implementation-completed (completed-card report)
     :blocker                  (blocker-card report)
     :blocker-answered         (blocker-answered-card report)
     :triage-accepted          (triage-accepted-card report)
     :pr-opened                (pr-opened-card report)
     :merged                   (merged-card report)
     :landing                  (md/render (report/report->markdown report))
     :ship-submitted           (ship-submitted-card report)
     :baseline-review          (baseline-review-card report)
     :design-decision          (design-decision-card report)
     :design-verdict           (design-verdict-card report)
     :review-report            (review-card report pos)
     :findings                 (md/render (report/report->markdown report))
     :phase-gate               (md/render (report/report->markdown report))
     :proposed-ticket          (md/render (report/report->markdown report))
     :proposed-tickets         (md/render (report/report->markdown report))
     :qa-plan                  (qa-plan-card report)
     :qa-walk                  (qa-walk-card report)
     (md/render (:markdown report))))))

;; Defined below with the Workstreams page, which hosts the same pane.
(declare workstream-pane)

(defn ^{:malli/schema [:=> [:cat :map :map] :any]}
  needs-page
  "Home: the list of what waits on you, inside the shell, rendered from the screen, beside the
   pane of the workstream a row selects — the same workstream-pane the board page draws, so the
   context a reader re-orients by is the workstream's and is drawn once. The poll query carries
   the selection so the 3s refresh keeps the open row marked; the pane polls itself."
  [ctx {:keys [selection] :as screen}]
  (let [q (screen-query screen (when-let [id (:ws-id selection)]
                                 {:sel (str (:project selection) ":" id)}))]
    (shell
     (assoc ctx :active :needs :title "Needs you" :rail-polled? true)
     [:div.gate-wrap
      [:div.queue-col
       [:div.inbox {:data-on-interval__duration.3s (when-visible (str "@get('/_fragment/needs" q "')"))}
        (h/raw (needs-fragment screen))]]
      [:div.pane (h/raw (workstream-pane (:ws selection) (:dev-states selection) (:machine selection)))]])))

;; ---------------------------------------------------------------------------
;; Workstreams (overview + ledger) — replaces the board + ws-detail.

;; Section fold state. One boolean signal per stage — $wsFold<Suffix>, true =
;; collapsed — declared on the PERSISTENT page chrome (.gate-wrap), never inside
;; the 5s-polled #workstreams fragment (so a poll can't reset it). Datastar v1.0.1
;; has no data-persist plugin, so persistence rides plain localStorage: seed on
;; load via data-signals__ifmissing, rewrite on every toggle. The suffix must be a
;; safe JS identifier (":in-progress" → "InProgress"), so it's derived from a fixed
;; table shared by the initializer, the per-section toggles, and the persist write.
(def ^:private ws-fold-stages
  [[:shipping    "Shipping"]
   [:in-progress "InProgress"]
   [:awaiting-gate "AwaitingGate"]
   [:triage "Triage"]
   [:winding-down "WindingDown"]])

(defn- ws-fold-signal
  "Collapsed-flag signal name for a stage, e.g. :in-progress → \"wsFoldInProgress\"."
  [stage]
  (str "wsFold" (some (fn [[s suf]] (when (= s stage) suf)) ws-fold-stages)))

(def ^:private ws-fold-storage-key "nidoWsFold")

(def ^:private ws-fold-signals-init
  "data-signals__ifmissing expression for the persistent chrome: seed each stage's
   collapsed flag from localStorage on load. `===true` coerces a missing/false key
   to expanded, so every band starts open. __ifmissing makes the whole thing a no-op once the signals exist — so
   a full-page reload restores state without clobbering it."
  (str "{"
       (str/join ", "
                 (for [[_ suf] ws-fold-stages]
                   (str "wsFold" suf
                        ": (JSON.parse(localStorage.getItem('" ws-fold-storage-key
                        "')||'{}')." suf ")===true")))
       "}"))

(def ^:private ws-fold-persist-js
  "JS appended to every section toggle: after a flag flips, write the full fold
   state back to localStorage so both a reload and the 5s poll restore it."
  (str "localStorage.setItem('" ws-fold-storage-key "', JSON.stringify({"
       (str/join ", " (for [[_ suf] ws-fold-stages] (str suf ":$wsFold" suf)))
       "}))"))

(defn- board-sections
  "Flatten one {:project :grouped} into [{:project :stage :rows}], taking the
   band list + order from work/board-bands — the single place it lives. Kept as
   a plain fn (not inline hiccup) so the fragment's `for` stays readable."
  [{:keys [project grouped]}]
  (for [[stage rows] (work/board-bands grouped)]
    {:project project :stage stage :rows rows}))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  workstreams-fragment
  "The board's stage-grouped selectable list across projects, rendered from
   the screen. Selection is threaded from the screen so a poll refresh keeps
   the open row's highlight instead of clearing it."
  [{:keys [groups selection] :as screen}]
  (let [sel-id (:ws-id selection)
        wd-q   (screen-query screen)]
    (str
     (h/html
      [:div {:id "workstreams"}
       ;; The fold signals live on the persistent chrome (see workstreams-page);
       ;; here we only re-bind the click toggle, the reactive fold marker, and the
       ;; row list's data-class reveal. These re-attach to the already-declared
       ;; signals on every 5s poll, which is harmless — the state persists.
       ;; A project whose rows this process has not built yet: still loading, never a project
       ;; with no workstreams. The sweep builds it; a later poll draws its bands.
       (for [{:keys [project]} (filter :loading? groups)]
         [:div.ws-section
          [:p.meta (str "Reading " project "'s workstreams… the first read after an upgrade can take a minute.")]])
       (for [{:keys [project stage rows]} (mapcat board-sections (remove :loading? groups))]
         (let [sig (ws-fold-signal stage)]
           [:div.ws-section
            [:h3.ws-fold-header
             {"data-on:click" (str "$" sig " = !$" sig ", " ws-fold-persist-js)}
             [:span.ws-fold-mark {:data-show (str "!$" sig)} "▾"]
             [:span.ws-fold-mark {:data-show (str "$" sig)} "▸"]
             [:span.ws-fold-label (name stage)]
             ;; Count lives in the header (outside the animated wrapper) so it stays
             ;; visible whether the section is open or collapsed.
             [:span.ws-fold-count (str "(" (count rows) ")")]]
            ;; Animated reveal. The wrapper is collapsed by DEFAULT in CSS and gets
            ;; .ws-open only when the signal says expanded — so the server-rendered
            ;; state (which can't know localStorage) paints hidden, never as a
            ;; full-height list. On reload, expanded sections slide in and collapsed
            ;; ones stay shut: no flash of unfolded content. The 5s poll re-applies
            ;; the class in the same task before paint, so it never re-animates.
            [:div.ws-section-rows {:data-class (str "{'ws-open': !$" sig "}")}
             (for [r rows]
               (case stage
                 :winding-down (block/render row/winddown-row (str project ":" (:ws-id r))
                                             {:row (assoc r :project project)
                                              :chat? (contains? (:chats-unseen screen) {:project (name project) :ws-id (str (:ws-id r))})}
                                             {} (fn [_ {:keys [project ws-id]}]
                                                  (str "/workstreams/" project "/" ws-id "/winddown" wd-q)))
                 (block/render row/board-row (str project ":" (:ws-id r))
                               {:project project :row r
                                :href (str "/workstreams"
                                           (screen-query screen {:sel (str project ":" (:ws-id r))}))
                                :selected? (= sel-id (:ws-id r))
                                :chat? (contains? (:chats-unseen screen) {:project (name project) :ws-id (str (:ws-id r))})}
                               {} no-router)))]]))]))))

(defn- session-dev-cell
  "DEV ENVIRONMENT controls (start/stop/restart/Open-app) for the workstream's
   environment block, driven by the session's derived dev-resource state. Actions
   POST to the per-session lifecycle route; the session name is URL-encoded so a
   slash-namespaced name (feat/foo) stays a single path segment."
  [project ws-id session {:keys [state url error-msg]}]
  (let [enc (java.net.URLEncoder/encode (str session) "UTF-8")
        act (fn [a] (str "@post('/workstreams/" project "/" ws-id
                         "/sessions/" enc "/dev/" a "')"))]
    (case state
      :running
      [:div.actions
       (c/link-button {:emphasis :primary :href url :target "_blank"} "Open app ↗")
       (c/button {"data-on:click" (act "stop")} "stop")
       (c/button {"data-on:click" (act "restart")} "restart")]
      (:starting :stopping :restarting) [:span.meta "working…"]
      :failed
      [:div
       (c/button {:emphasis :primary "data-on:click" (act "start")} "retry")
       (when error-msg [:div.error-msg error-msg])]
      ;; :down or nil
      (c/button {:emphasis :primary "data-on:click" (act "start")} "start"))))

(defn- day [at] (when at (let [s (str at)] (subs s 0 (min 10 (count s))))))

(defn- hold-card
  "One standing record: what it is, which entry it is, how many revisions it took,
   and a line of what it says. `foot` is the record-specific verdict line."
  [k {:keys [seq revisions]} body foot]
  [:div.hold
   [:div.hh [:span.hk k]
    [:span.hs (str "entry " seq
                   (when (and revisions (> revisions 1))
                     (str " · " revisions " revisions")))]]
   [:div.hb body]
   (when foot [:div.hf foot])])

(defn- holds-block
  "The intent, the baseline and the design that CURRENTLY hold.

   Three cards, never three lists. A baseline that took seven rounds appended seven
   superseding records and the reader wants the seventh; the other six are in the
   log below, marked superseded, exactly where they were. An absent record renders
   as an empty card rather than vanishing, so the shape of the arc is legible from
   what is missing as much as from what is there.

   Stacked one per row and shown whole. Three columns fitted them on screen at
   the cost of the thing they are for: an area or a summary runs to several
   sentences, and a narrow column clamped at four lines showed a fragment of
   one — which reads as a card that has nothing to say rather than one that
   was cut off. The text itself is collapsed rather than preserved — a record's
   line breaks come from the EDN a human typed, not from the prose."
  [{:keys [intent baseline design]}]
  [:div.holds
   (if intent
     (hold-card "intent" intent
                (or (get-in intent [:record :goal])
                    (get-in intent [:record :title])
                    "—")
                (when (= :triage (:kind intent))
                  [:span.meta "from triage — the design may cite it"]))
     [:div.hold.empty [:div.hh [:span.hk "intent"]] [:div.hb "not stated"]])
   (if baseline
     (hold-card "baseline" baseline
                (or (get-in baseline [:record :area]) "—")
                (if (:verified? baseline)
                  [:span.ok "✓ verified — a decision can be made against it"]
                  [:span.meta "not verified yet — a design citing it cannot be decided until it is"]))
     [:div.hold.empty [:div.hh [:span.hk "baseline"]] [:div.hb "no baseline yet"]])
   (if design
     (hold-card "design" design
                (or (get-in design [:record :summary]) "—")
                (cond
                  (:blocked design)
                  [:span.no (or (:detail (:blocked design)) "does not stand")]
                  (:cleared? design)
                  [:span.ok (str (if (:decided? design) "✓ approved" "✓ cleared by its round")
                                 (when-let [p (:premise design)]
                                   (str " · on the baseline at entry " p))
                                 (when-let [u (seq (:unconfirmed design))]
                                   (str " · " (count u) " premise(s) for a round to confirm before it lands"))
                                 (when-let [o (seq (:out-of-reach design))]
                                   (str " · " (count o) " premise(s) out of the code's reach, for you to vouch for")))]
                  :else
                  [:span.no "not yet cleared to build"]))
     [:div.hold.empty [:div.hh [:span.hk "design"]] [:div.hb "nothing committed to"]])])

(defn- ledger-index
  "The workstream's ledger: every entry, newest first. A row @gets the pane with
   ?entry=<seq>, which OPENS that entry in the viewer below — the ledger itself
   stays put, whole, whether or not something is open. It renders for a
   single-entry ledger too: nothing opens by default now, so the index is the only
   way to reach the one entry there is.

   A row a later entry amended is struck through and badged with the seq that
   replaced it. It stays clickable and stays in place: a superseded record is
   history the ledger keeps on purpose (/design §5), so this marks it as read-back
   rather than hiding it. The relation is computed in work/mark-superseded — no
   row can see it alone."
  [pos entries]
  (into [:div.ledger-index]
        (for [{:keys [seq kind at title superseded-by]} entries]
          [:a {:class (str "ledger-row"
                           (when (= seq (:entry pos)) " sel")
                           (when superseded-by " superseded"))
               "data-on:click" (pane-fragment (at-entry pos seq))}
           [:span.lk (clojure.core/name kind)]
           [:span.meta (day at)]
           [:span.lt title]
           (when superseded-by
             [:span.lx (str "superseded by " superseded-by)])])))

(defn- report-viewer
  "The reader for ONE ledger entry — opened from the index, and closable again.
   Separate from the ledger by design: reading an entry is optional, so the viewer
   is a panel that appears over the pane's resting state rather than a permanent
   half of it. Its ✕ @gets the pane with no ?entry, i.e. back to rest.

   `entry` is the index row the viewer is showing, for the title bar; nil when the
   report is the intake fallback (no ledger to have a row in), which is not
   closable — there is nothing to close back to."
  [pos entry report]
  [:div.viewer
   (when entry
     [:div.viewer-bar
      [:span.lk (clojure.core/name (:kind entry))]
      [:span.meta (day (:at entry))]
      [:span.lt (:title entry)]
      (c/icon-button {:class "viewer-close" :label "close"
                      "data-on:click" (pane-fragment (at-entry pos nil))}
                     "✕")])
   (report-body report pos)])

(defn- arc-entry-rows
  "The entries of one stage, newest first, as rows that open into the viewer. The
   same affordance the ledger index offers, over a stage's slice of it — which is
   the whole of what `history at stage granularity` means here."
  [pos entries seqs]
  (let [want (set seqs)]
    (into [:div.ledger-index]
          (for [{:keys [seq kind at title superseded-by]} entries
                :when (want seq)]
            [:a {:class (str "ledger-row" (when (= seq (:entry pos)) " sel")
                             (when superseded-by " superseded"))
                 "data-on:click" (pane-fragment (at-entry pos seq))}
             [:span.lk (clojure.core/name kind)]
             [:span.meta (day at)]
             [:span.lt title]
             (when superseded-by [:span.lx (str "superseded by " superseded-by)])]))))

(defn- land-qa-line
  "The Land row's QA line: what the brief a landing writes will report — the tally of the report's
   newest walk, and every walk the report is built from, each opening as its entry under the QA
   stage — or the QA reading's state where there is no report. Nothing where QA is :off."
  [pos {:keys [state walks earlier tally]}]
  (when (and state (not= :off state))
    [:div.arc-qa
     [:span.arc-qa-l "QA"]
     (if tally
       [:span (str (:passed tally) " of " (:of tally) " steps passed")]
       [:span (case state
                :not-applicable "nothing a user sees changes"
                :failed         "a walk of the build failed"
                :owed           "owed"
                (name state))])
     (for [s walks]
       [:a.arc-qa-w {"data-on:click" (pane-fragment (assoc pos :stage :qa :entry s :rounds nil))}
        (str (if (some #{s} earlier) "earlier walk " "walk ") s)])]))

(defn- arc-block
  "The arc: every stage in order, the expanded one showing its records, and the
   open record shown under the stage it belongs to.

   This is what the pane leads with. The Status heading above says where the
   workstream IS; this says how it got there — which stages produced something,
   which were skipped, and which it has been sent back to. The two are the same
   ledger read two ways and cannot disagree, because both fold the one
   correspondence nido.coordinator.lane.pipeline keeps.

   `report-here?` says whether the open entry belongs to the expanded stage. When
   it does the viewer renders inside the expansion, next to the row that opened
   it; when it does not, the entry was reached from the raw index and the viewer
   renders down there instead. One viewer either way — reading an entry twice on
   one page is worse than reaching it from two places.

   After the stages, the Land rung — no stage, but drawn and opened like one. While it is
   current it says what the arc carries past its stages, so the :past lines are not drawn again;
   otherwise they are drawn below it."
  [pos {:keys [stages excursions past land]} entries report report-here? doing-label]
  [:div
   (into [:div.arc]
         (mapcat (fn [{:keys [stage seqs] :as facet}]
                   (cond-> [(block/render row/arc-row (str (:ws-id pos) ":" (name stage))
                                          {:facet facet :round-label doing-label
                                           :open? (= stage (:stage pos))}
                                          {} (fn [_ {:keys [stage]}]
                                               (pane-fragment-url (at-stage pos stage))))]
                     (= :land stage)
                     (conj (land-qa-line pos (:qa facet)))
                     (= stage (:stage pos))
                     (conj [:div.arc-sub
                            (arc-entry-rows pos entries seqs)
                            (when report-here?
                              (report-viewer pos (first (filter #(= (:entry pos) (:seq %)) entries))
                                             report))])))
                 (cond-> stages land (conj land))))
   ;; The person awaited past the spine — a landing, or a blocker after the implementation —
   ;; where no stage is the one the work is in, so the arc still says what the activity does.
   (when-let [n (when-not (= :current (:state land)) (:needs past))]
     [:div.arc-past (state/arc-mark nil :awaiting n) [:span (state/needs-words n)]])
   ;; A merge underway lies past the spine as well: the arc says it in the mark's own words —
   ;; the merge badge alone, read off no status, so it can light no working dot.
   (when-let [d (when-not (= :current (:state land)) (:doing past))]
     [:div.arc-past (state/state-mark nil d)])
   (when (seq excursions)
     [:p.meta "off the arc · "
      (str/join " · " (map (fn [{:keys [stage entries]}]
                             (str (name stage) " ×" entries))
                           excursions))])])

(defn- pane-route
  "POST target for the pane-scoped resolve route — responses patch #ws-pane so the
   action stays inside the overview/detail pane rather than the home gate inbox."
  [project ws-id action-id]
  (str "/workstreams/" project "/" ws-id "/gate/" (name action-id)))

(defn- gate-router
  "The ask blocks' router: their one action name, :gate, to the pane-scoped resolve route."
  [_action {:keys [project ws-id action]}]
  (pane-route project ws-id action))

(defn- ask-bar
  "The gate's action set, rendered through the ask's bar registration on the workstream's id."
  [project ws-id actions session]
  (block/render ask/bar ws-id {:project project :ws-id ws-id :actions (vec actions) :session session}
                {} gate-router))

(defn- plan-block
  "A phased workstream's plan, phase by phase: which landed, which is underway, which
   are ahead, the gate each one's successor waits on, and the evidence a person gave
   for each gate already passed. Leads with where the plan stands, because the arc
   below draws only the phase underway — earlier phases are read here, not there.

   The gate owed NOW is marked where it sits: under the landed phase whose exit it is."
  [{:keys [current of waiting? phases]}]
  [:div.plan
   [:h3 (str "Plan — phase " current " of " of
             (if waiting? " · landed, waiting on its gate" ""))]
   (into [:ol]
         (for [{:keys [n claim exit undo state opened-by]} phases]
           [:li {:class (name state)}
            [:div.ph [:span.mk (case state :landed "✓" :current "●" "·")]
             [:span.cl (str n ". " claim)]]
            (when opened-by
              [:div.pm (str "opened " (some-> (:at opened-by) (subs 0 10)) " — " (:evidence opened-by))])
            (when (and exit (< n of))
              [:div {:class (str "pm" (when (and waiting? (= n current)) " owed"))}
               (cond (and waiting? (= n current)) "gate owed now: "
                     (< n current)                  "gate passed: "
                     :else                          "gate to the next: ")
               (:criterion exit) " (" (name (:kind exit)) ")"])
            (when (= :none (:how undo))
              [:div.pm.pnr (str "point of no return — " (:why undo))])]))])

(defn- pane-action-bar
  "Stage-appropriate gate actions rendered below the reader pane, driven by
   `work/gate-actions` (different stages → different actions; a parked triage adds
   Apply/Reply). Takes `origin` for call-site compatibility; it no longer changes
   the action set. Buttons POST to the pane-scoped route. Shown only for the CURRENT
   ledger entry — callers gate on :on-latest?. Renders nothing when the stage offers
   no actions.

   Only ever called for a real (non-bare) workstream — bare-pane-body computes its
   own action set via work/gate-actions directly and calls action-bar itself, so
   its copy and its buttons read off the same value and can never disagree.

   `report` is the workstream's CURRENT report (ws :action-report), NOT the entry
   the viewer has open — the resting pane has nothing open and still acts on the
   workstream as it stands. It reaches gate-actions because a parked :in-progress
   gate showing a design decision offers a different question from one showing a
   blocker that named its branches, and the pane and the gate inbox must not
   disagree about which. Callers still gate on :on-latest?, so an older entry
   being read renders no action bar at all — except over a held gate's actions, which act on
   that gate whatever entry is open, as its card would.

   `position` is the workstream's pipeline position — the pane already has it for
   its heading — and is here because one of the buttons is owed by a PERSON
   rather than by a parked agent (work/awaiting-human). `needs` is the category its
   activity needs the person in: with no gate held, a :system-error is a failed start, offered
   Retry, and Land is offered only for
   a :landing, never on the position alone.

   `held` is the actions of a gate the pane holds that asks nothing — a stopped conductor's
   Wake, a failed start's Retry, a landing's Land — offered as that gate was built, so each
   click carries what its card named."
  ([project ws-id origin stage sessions report position plan replyable? needs]
   (pane-action-bar project ws-id origin stage sessions report position plan replyable? needs nil))
  ([project ws-id origin stage sessions report position plan replyable? needs held]
  (let [parked? (or (boolean (some :parked? sessions)) (boolean replyable?))
        session (:name (first (filter :parked? sessions)))]
    (ask-bar project ws-id
                ;; Rendered only where the pane holds no Ask: an action that
                ;; answers a verdict's questions, or Defer, which accepts with every one left open,
                ;; would accept questions nobody was shown, so neither is offered here, nor the send
                ;; of a blocker's several answers — a gate's are the question card's.
                (into []
                 (remove (fn [{:keys [answers id]}] (or (= :questions answers) (#{:defer :answer-questions} id))))
                 (or held
                 (work/gate-actions stage parked? origin
                                   {:report-format (:format report)
                                    :options       (:options report)
                                    :questions     (report/triage-questions report)
                                    :several?      (work/asks-several? report)
                                    ;; The pane draws the same button the inbox
                                    ;; does, off the same reading of the same
                                    ;; position — a design decision is owed a
                                    ;; person whether or not an agent is parked.
                                    ;; A release candidate offers Land, the landing the person is
                                    ;; needed for; a failed start no ask carries offers Retry, the
                                    ;; system error only they clear — what the Needs you card offers.
                                    :awaiting      (case needs
                                                     :system-error :retry-start
                                                     :landing      :land
                                                     (work/awaiting-human position))
                                    ;; Land only while the activity names the landing, as the
                                    ;; Needs you card offers it: never on the position alone.
                                    :landable?     (= :landing needs)
                                    :gate-criterion (get-in plan [:owed-gate :criterion])
                                    :seq           (:seq report)})))
                session))))

(defn- file-findings-form
  "Findings-filing form shown on a shipped (:done) workstream's pane. One finding
   per line `severity | area | summary`. @post → /workstreams/:project/:ws-id/findings,
   which files the round (reopening the workstream) and patches #ws-pane. The
   `findings`/`staging` signals auto-serialize into the JSON body (Datastar default)."
  [project ws-id]
  [:div.card
   (c/form-section
    "File staging findings"
    [:p.meta "One per line:  severity | area | summary   (severity: blocker · tweak · nice-to-have)"]
    (c/textarea {"data-bind" "findings" :rows "5" :aria-label "Findings, one per line"
                 :placeholder "blocker | Login | Save button 500s"})
    (c/text-input {"data-bind" "staging" :aria-label "Staging ref"
                   :placeholder "staging ref (optional)"})
    [:div (c/button {"data-on:click" (str "@post('/workstreams/" project "/" ws-id "/findings')")}
                    "File findings & reopen")])])

(defn- bare-pane-body
  "The pane for a bare watched-view row: a page in a watched Notion view that no
   nido workstream covers, so there is no ledger, report, session or environment
   to render. A bare row's :stage can be :triage, :ready, :in-progress, :done —
   session/notion-stage's range — OR :dismissed, the nido-side veto to-spine
   folds in ahead of that range (work/bare-pane). Not just :triage, the only
   stage the board ever offers Start-triage/Dismiss for, and not just :dismissed,
   the only stage that offers Restore. work/gate-actions is computed ONCE here
   and threaded to both the copy and the action bar, so the two can never
   disagree: a stage with no workstream-less action (e.g. bare :ready, whose
   normal Promote/Drop would only ever no-op — see workstream-less-actions) gets
   an explicit 'nothing to do' line instead of a card that promises an action no
   button beneath it can perform, while a stage with a live action set outside
   Start-triage/Dismiss (:dismissed's [:restore]) gets neither canned line —
   just the action bar itself.

   Keeps the 3s poll for two reasons: it is what carries :error-msg back from a
   failed action, and it is what upgrades this pane to the full one once Start
   triage's workstream exists (work/workstream resolves the page to it)."
  [{:keys [project ws-id origin label tag stage br-id notion-status error-msg]}]
  (let [actions       (work/gate-actions stage false origin {:bare? true})
        start-triage? (some #(= :start-triage (:id %)) actions)]
    [:div {:id "ws-pane"
           :data-on-interval__duration.3s
           (when-visible (str "@get('/_fragment/workstream/" project "/" ws-id "')"))}
     [:h1 (state/origin-badge origin) " " label]
     (when-let [t (or tag br-id)] [:p.pane-tag t])
     [:p.meta (str/join " · " (keep identity [(name stage)
                                              (when notion-status
                                                (str "notion: " notion-status))]))]
     [:div.card
      [:strong "No nido workstream yet"]
      (if (= :triage stage)
        [:p "This ticket is in the watched Notion view but nido has never triaged it."]
        [:p (str "Notion has this ticket at " (or notion-status "an unrecorded status")
                 " — nido never picked it up.")])
      ;; Gated separately: start-triage? describes the Start-triage/Dismiss buttons
      ;; specifically, while "nothing to do" must describe the action set as a
      ;; whole — else a non-empty, non-start-triage set (e.g. :dismissed's
      ;; [:restore]) reads as "nothing to do" while a live button sits right below.
      (cond
        start-triage?    [:p.meta "Start triage spawns the triage agent now. Dismiss takes it off the "
                           "board without writing anything to Notion."]
        (empty? actions) [:p.meta "Nothing to do from here — the ticket is tracked in Notion, not nido."]
        :else            nil)]
     (when error-msg [:div.action-err "⚠ " error-msg])
     (ask-bar project ws-id actions nil)]))

(defn ^{:malli/schema [:=> [:cat :map [:? :any]] :any]}
  workstream-pane
  "Read-only ledger pane: header · stage · ledger summary · report · the one
   ENVIRONMENT block (the workstream's `:environment` session — dev-env controls,
   URL, ports, mem/heap facts), or 'no runnable version yet'. A `:bare?` ws (a
   watched Notion page with no workstream) renders bare-pane-body instead; a
   label-less ws renders the empty placeholder. `session-dev-states`
   is a map of session-name → {:state … :url :error-msg} (the view does no IO).
   `machine-facts` is a map of session-name → {:pg-port :nrepl-port :app-port
   :repl-rss :pg-rss :heap-max} (also no IO — a projection the caller injects).
   A ws carrying `:gate` (it waits on the person) renders its question card after the
   status section and before History, and the card is then the pane's only control; `:pending?` marks an action
   on it still resolving. `:error-msg` (a gate action that came back failed) renders
   at the top of the card, or above the action bar when there is no gate — the
   buttons stay clickable to retry either way.
   Polls its own fragment AT THE READER'S POSITION (`:selected-seq` + `:open-rounds`
   — see pane-fragment), so transient dev-env states (starting…) self-advance
   without the refresh closing whatever the reader has open."
  ([ws session-dev-states] (workstream-pane ws session-dev-states {}))
  ([{:keys [project ws-id origin stage label tag links ledger report action-report entries selected-seq open-rounds open-stage history? sessions environment on-latest? error-msg bare? br-id notion-status position holds arc doing plan status replyable? gate pending? pause]
     :or {on-latest? true}} session-dev-states machine-facts]
   (let [pos  {:project project :ws-id ws-id :entry selected-seq :rounds open-rounds
               :stage open-stage :history? history?}
         ;; Does the open entry belong to the expanded stage? Decides which of the
         ;; two places that can reach an entry renders the viewer, so that opening
         ;; one never shows it twice and never shows it somewhere the reader is
         ;; not looking.
         in-stage? (boolean (and report selected-seq open-stage
                                 (some #(and (= open-stage (:stage %))
                                             (some #{selected-seq} (:seqs %)))
                                       (conj (:stages arc) (:land arc)))))]
     (str
      (h/html
       (if-not label
         [:div {:id "ws-pane"} [:p.empty "Select a workstream."]]
         (if bare?
           (bare-pane-body {:project project :ws-id ws-id :origin origin :label label :tag tag
                            :stage stage :br-id br-id :notion-status notion-status
                            :error-msg error-msg})
           [:div {:id "ws-pane" :data-on-interval__duration.3s (when-visible (pane-fragment pos))
                  ;; Re-run by Datastar whenever a patch changes it: the position moved.
                  :data-init (pane-location pos)}
            (pane-heading project ws-id origin label links tag)
            (links-row links)

            ;; Two sections, and the split is the pane's whole claim: what is
            ;; TRUE of this workstream, and what HAPPENED to it. They were one
            ;; stream, so the standing records and the log of every superseded
            ;; revision of them read as the same kind of thing — which is exactly
            ;; the confusion the standing records were added to end.
            [:h2 (state/status-heading position doing status) " " (state/state-mark status doing)]
            (when-not (= :done stage) (pause-line project ws-id pause))
            ;; The arc leads. The heading above states where the workstream is;
            ;; this states how it got there, and it is the one thing on the page
            ;; that can show the work having been sent back to an earlier stage.
            (when plan (plan-block plan))
            (when (seq (:stages arc))
              (arc-block pos arc entries report in-stage? (state/round-label doing)))
            (when (seq holds) (holds-block holds))
            ;; A gate that asks nothing — a stopped conductor, a failed start, a landing — says
            ;; what it is: what failed and why, or the card's note. Its controls are the action
            ;; bar's below, never a question card.
            (when (and gate (not (:ask gate)))
              (if (:what gate)
                (error-block gate)
                (when-let [n (not-empty (str (:note gate)))] [:p.meta.gate-note n])))
            ;; What waits on the person comes after the context that orients them,
            ;; and above the log. A card over an Ask owns the gate's error line and every
            ;; control, so the pane offers neither of its own beside it.
            (when (:ask gate)
              (block/render ask/card ws-id
                            {:project project :ws-id ws-id :ask (:ask gate) :actions (vec (:actions gate))
                             :pending? (boolean (or (:working? gate) pending?))
                             :error-msg error-msg :session (:session gate)}
                            {} gate-router))
            ;; The actions belong HERE and not under the log, because they act on
            ;; the workstream as it stands — pane-action-bar reads :action-report,
            ;; the CURRENT report, never the entry a reader happens to have open.
            ;; Left below the ledger they read as actions on the thing being read,
            ;; which is the one thing they are not.
            (when (and error-msg (or (and gate (not (:ask gate))) (and on-latest? (not gate))))
              [:div.action-err "⚠ " error-msg])
            (cond
              ;; A gate asking nothing offers its own actions — the ones its card was built with.
              (and gate (not (:ask gate)))
              (if (or (:working? gate) pending?)
                [:p.meta (state/gate-standing {:pending? true :needs (:needs gate)})]
                (pane-action-bar project ws-id origin stage sessions action-report position plan replyable?
                                 (:needs status) (:actions gate)))
              (and on-latest? (not gate))
              (pane-action-bar project ws-id origin stage sessions action-report position plan replyable? (:needs status)))
            (when (= :done stage) (file-findings-form project ws-id))

            ;; Collapsed by default. The arc above is the reading a driver
            ;; wants — the raw log is one row per append, which is the ledger's
            ;; own order rather than the work's, and it is what you open when the
            ;; arc is not enough rather than what you scroll past to reach it.
            [:h2 "History"]
            [:span.hist-head {"data-on:click" (pane-fragment (toggle-history pos))}
             (if history? "▾" "▸")
             [:span.hc (str (count entries) " ledger entr"
                            (if (= 1 (count entries)) "y" "ies"))]
             (when ledger [:span.hc (str "· " (:report-count ledger) " report(s)")])]
            (when history?
              [:div
               (when ledger
                 [:div.card [:strong "ledger "] (:key ledger) " · " (some-> ledger :status name)])
               (when (seq entries) (ledger-index pos entries))])
            ;; Reached from the raw index rather than from a stage — the arc
            ;; showed it already when it could.
            (when (and report (not in-stage?))
              (report-viewer pos (first (filter #(= (:entry pos) (:seq %)) entries)) report))

            [:h2 "Environment"]
            (if-let [env-name (:name environment)]
              (let [dev (get session-dev-states env-name)
                    {:keys [pg-port nrepl-port app-port repl-rss pg-rss heap-max]}
                    (get machine-facts env-name)]
                [:div.card.env
                 [:div.env-head [:strong env-name] " " (session-dev-cell project ws-id env-name dev)]
                 (when-let [url (:url dev)]
                   [:div [:a {:href url :target "_blank"} url]])
                 [:div.mono (str/join " · " (keep (fn [[l p]] (when p (str l " " p)))
                                                  [["pg" pg-port] ["repl" nrepl-port] ["app" app-port]]))]
                 [:div.meta (list (when repl-rss (str "jvm " (process/human-bytes repl-rss) " "))
                                  (when pg-rss (str "pg " (process/human-bytes pg-rss) " "))
                                  (when heap-max (str "max " heap-max)))]])
              [:p.empty "no runnable version yet"])])))))))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :any]}
  pickup-bar
  "Paste-a-ticket bar at the top of /workstreams. Binds a `pickup` signal, POSTs
   it to /workstreams/pickup/<project> (Enter or the button), and reserves an
   empty #pickup-result the SSE response patches. Lives on the page chrome, NOT
   inside workstreams-fragment, so the 5s poll never clobbers the result."
  [project]
  (let [post (str "@post('/workstreams/pickup/" project "')")]
    [:div.pickup
     (c/form-section
      "Drive a ticket"
      [:div.pickup-row
       (c/text-input {"data-bind" "pickup" :aria-label "Ticket to drive"
                      "data-on:keydown" (str "evt.key === 'Enter' && (" post ")")
                      :placeholder "paste Notion URL / page id / BR-#…"})
       (c/button {"data-on:click" post} "Drive →")])
     [:div {:id "pickup-result" :class "pickup-result"}]]))

(defn ^{:malli/schema [:=> [:cat :map :map] :string]}
  pickup-result-fragment
  "HTML string (root #pickup-result) reporting the outcome of a pickup POST.
   `result` is pickup!'s return; opts is {:project <str>}."
  [result {:keys [project]}]
  (str
   (h/html
    [:div {:id "pickup-result" :class "pickup-result"}
     (if (= :unresolved (:decision result))
       [:p.meta
        (case (:error result)
          :no-token           "No Notion token in keychain."
          (:not-found
           :not-a-ticket)     (h/raw "Couldn't find that ticket.")
          :unrecognized-input "Paste a Notion URL, page id, or BR-####."
          :awaiting-gate      "Its technical analysis is waiting in the gate — accept it there to start."
          :ticket-unreadable  "Couldn't read the ticket to put it on the ledger — try again."
          :name-held          "Its session name belongs to another workstream."
          :closed             "Its workstream is closed."
          "Notion lookup failed — try again.")]
       (let [{:keys [continuing? ws-id ref]} result
             {:keys [id title]} ref]
         [:div
          (if continuing?
            [:p "✓ Continuing " [:strong id] " \"" title "\" → "
             [:a {:href (ws-page-href project ws-id)} "workstream ↗"]
             " (session spinning up…)"]
            [:p "✓ Started " [:strong id] " \"" title "\" → "
             [:a {:href (ws-page-href project ws-id)} "workstream ↗"]
             " (session spinning up…)"])]))])))

(defn ^{:malli/schema [:=> [:cat :map :map] :any]}
  workstreams-page
  "Overview + ledger pane, rendered from the screen. The list, its poll query,
   and the pane all derive from the one screen value, so overview and detail
   never disagree and a poll preserves the selection."
  [ctx {:keys [selection] :as screen}]
  (let [sel-id  (:ws-id selection)
        q       (screen-query screen (when sel-id {:sel (str (:project selection) ":" sel-id)}))
        project (:scope screen)]
    (shell
     (assoc ctx :active :workstreams :title (slice-label :workstreams) :rail-polled? true)
     ;; Section-fold signals are declared here, on the stable page chrome that the
     ;; 5s poll never replaces (the poll only patches #workstreams inside .inbox).
     ;; __ifmissing seeds them from localStorage on load without clobbering live
     ;; state; a full-page reload re-runs this and restores the persisted fold.
     [:div.gate-wrap {:data-signals__ifmissing ws-fold-signals-init}
      [:div.queue-col
       (pickup-bar project)
       [:div.inbox {:data-on-interval__duration.5s (when-visible (str "@get('/_fragment/workstreams" q "')"))}
        (h/raw (workstreams-fragment screen))]]
      [:div.pane (h/raw (workstream-pane (:ws selection) (:dev-states selection) (:machine selection)))]])))

(defn ^{:malli/schema [:=> [:cat :map :map] :any]}
  workstream-page
  "One workstream's own page, rendered from the screen: its pane alone, filling the
   content area, under a way back to the board. The pane is drawn by the same call,
   from the same selection, as the board's pane beside its list — this page only
   places it — so its poll and actions, which patch #ws-pane alone, work here as
   they do there."
  [ctx {:keys [selection] :as screen}]
  (let [{:keys [project ws-id ws]} selection]
    (shell
     (assoc ctx :active :workstreams :title (or (:label ws) ws-id))
     [:div.ws-page
      [:p.ws-page-crumb
       [:a {:href (str "/workstreams" (screen-query screen {:sel (str project ":" ws-id)}))}
        "← board"]]
      (h/raw (workstream-pane ws (:dev-states selection) (:machine selection)))])))

;; ---------------------------------------------------------------------------
;; Operations — session recovery

(defn- ago [iso]
  (if (str/blank? (str iso)) "" (runs-view/format-age iso)))

(defn- until [iso]
  (try
    (let [secs (.getSeconds (java.time.Duration/between (java.time.Instant/now)
                                                        (java.time.Instant/parse iso)))]
      (cond
        (<= secs 0)     "now"
        (< secs 3600)   (str "in " (max 1 (quot secs 60)) "m")
        (< secs 86400)  (str "in " (quot secs 3600) "h")
        :else           (str "in " (quot secs 86400) "d")))
    (catch Exception _ "?")))

(def ^:private recovery-state-label
  {:needs-you  "needs you"
   :recovering "recovering"
   :waiting    "waiting"
   :owed       "owed"
   :restored   "restored"
   :dismissed  "dismissed"})

(defn- recovery-state-chip [state]
  [:span {:class (str "prop-verdict rec-" (name state))} (recovery-state-label state state)])

(defn- recovery-did
  "What the recovery did about a cause, in the words its records use."
  [{:keys [landed prs restores]}]
  (let [parts (concat
               (for [{:keys [commit url title]} landed]
                 [:span "landed "
                  [:a {:href url :target "_blank"} (subs (str commit) 0 (min 8 (count (str commit))))]
                  (when title (str " " title))])
               (for [{:keys [url title]} prs]
                 [:span "PR " [:a {:href url :target "_blank"} (or title url)]])
               (when (seq restores)
                 [[:span (str/join " · " (for [[k n] (sort-by key restores)]
                                           (str n " " (name k))))]]))]
    (when (seq parts)
      (into [:p.rec-did] (interpose " · " parts)))))

(defn- recovery-row
  [{:keys [state cause ws-id needs sessions failures message first-at last-at runs
           due-at failed-in-a-row diagnosis closed] :as r}]
  [:div {:class (str "prop rec" (when (#{:restored :dismissed} state) " settled"))}
   [:div.prop-head
    (recovery-state-chip state)
    [:span.prop-where (str/join ", " sessions)]
    [:span.meta (str (count failures) " failed start" (when (not= 1 (count failures)) "s")
                     (when last-at (str " · last " (ago last-at))))]]
   (when message [:p.prop-ev message])
   (when diagnosis
     [:p.prop-fix [:b (name (:verdict diagnosis))] " — " (:cause diagnosis)
      (when-let [remedy (:remedy diagnosis)] [:span.meta (str " · " remedy)])])
   (recovery-did r)
   (when (and needs (= :needs-you state)) [:p.prop-fix [:b "needs you"] " — " needs])
   ;; A run that stopped for a person, or keeps failing, is retried until something settles it.
   (when (and ws-id (#{:needs-you :waiting} state))
     [:p.prop-fix "Or stop retrying it — settle what it named without restoring it: "
      [:code (str "bb nido:recovery:dismiss :run " ws-id)]])
   [:div.prop-meta
    [:span.mono (str "cause " cause)]
    (when (= :waiting state)
      [:span (str failed-in-a-row " failed recover" (if (= 1 failed-in-a-row) "y" "ies")
                  " · next " (until due-at))])
    (when (pos? (or runs 0)) [:span (str runs " recovery run" (when (not= 1 runs) "s"))])
    (when closed [:span (str "closed " (name (:outcome closed)) " " (ago (:at closed)))])
    (when first-at [:span (str "first " (ago first-at))])
    ;; A run has no page of its own: its id is shown, and what it asks is above.
    (when ws-id [:span.mono (str "run " ws-id)])]])

(defn- feed-href
  "The recovery page at feed position `pos`; the newest page when nil."
  [pos]
  (if pos
    (str "/operations/recovery?feed=" (java.net.URLEncoder/encode (str pos) "UTF-8"))
    "/operations/recovery"))

(defn- activity-line
  [{:keys [at kind session message verdict text outcomes state reason outcome commit url count]}]
  [:div.rec-evt
   [:span.rec-evt-at (ago at)]
   [:span {:class (str "rec-evt-kind rec-k-" (name kind))} (str/replace (name kind) "-" " ")]
   [:span.rec-evt-what
    (case kind
      :failure-kept   (str session " — " message)
      :recovery-fired (str "for " count " failure" (when (not= 1 count) "s"))
      :recovery-ended (str (name state) (when reason (str " · " (name reason))))
      :diagnosed      (str (name verdict) " — " text)
      :restore        (str/join " · " (for [[k n] (sort-by key outcomes)] (str n " " (name k))))
      :parked         text
      :landed         (list [:a {:href url :target "_blank"} (subs (str commit) 0 (min 8 (clojure.core/count (str commit))))]
                            (str " " text))
      :pr-opened      [:a {:href url :target "_blank"} text]
      :closed         (name outcome)
      "")]])

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :string]}
  recovery-fragment
  "Session recovery, as the Operations page shows it: what is being recovered,
   what needs a person, what is waiting, what came back, and the trail of what
   happened. Patched under #recovery by the page's poll.

   Settled causes and the feed fold away; a cause that needs someone or is in
   flight does not. `overview` nil means it could not be read — said, rather
   than rendered as a section with nothing in it."
  [overview]
  (let [{:keys [counts causes feed]} overview
        activity (:events feed)
        {live false settled true} (group-by #(boolean (#{:restored :dismissed} (:state %))) causes)]
    (str
     (h/html
      [:div {:id "recovery"}
       [:h3.rec-title "Session recovery"]
       (if (nil? overview)
         [:p.ops-empty "Session recovery could not be read — see the coordinator log."]
         (list
          [:div.ops-head
           [:strong (str (:needs-you counts) " need you")]
           [:span.prop-verdict.rec-recovering (str (:recovering counts) " recovering")]
           [:span.prop-verdict.rec-waiting (str (:waiting counts) " waiting")]
           [:span.meta (str (:owed counts) " failed start" (when (not= 1 (:owed counts)) "s")
                            " not yet settled · " (:restored counts) " restored in the last "
                            recoveries-view/window-days " days")]]
          (if (and (empty? causes) (empty? activity) (nil? (:from feed)))
            [:p.ops-empty "No session has failed to start."]
            (list
             (for [r live] (recovery-row r))
             (when (seq settled)
               [:details.trail
                [:summary (str (clojure.core/count settled) " settled in the last "
                               recoveries-view/window-days " days")]
                (for [r settled] (recovery-row r))])
             [:details.trail {:open (boolean (or (seq live) (:from feed)))}
              [:summary (str "Activity" (when (:from feed) " · older"))]
              [:div.rec-feed (for [e activity] (activity-line e))]
              [:div.prop-meta.rec-feed-nav
               (when (:from feed) [:a {:href (feed-href nil)} "newest"])
               (when (:next feed) [:a {:href (feed-href (:next feed))} "older →"])]]))))]))))

(defn- hold-row
  "One improvement hold as one line: the attempt run working on it, which has no workstream page
   to link to. A hold is a run not yet over, so it is always working (`work/improvement-holds`)."
  [{:keys [ws-id title started-at]}]
  [:p.meta "Sweep working on run " ws-id " — " title
   (when started-at (str " · started " (ago started-at)))])

(defn ^{:malli/schema [:=> [:cat [:maybe [:vector :map]]] :string]}
  sweep-fragment
  "What holds the improvement sweep, patched under #sweep by the page's poll.
   Sits under the backlog heading because the backlog is what a hold stops.

   Nothing is rendered when nothing holds it: a free sweep needs no one, and the
   backlog's own counts say what it has to do. `holds` nil means the holds could
   not be read — said, because an empty section would read as a free sweep."
  [holds]
  (str
   (h/html
    [:div {:id "sweep"}
     (if (nil? holds)
       [:p.ops-empty "What holds the improvement sweep could not be read — see the dashboard log."]
       (map hold-row holds))])))

;; ---------------------------------------------------------------------------
;; Operations — nido's own improvement backlog

(defn- prop-decision-chip [{:keys [verdict decided-by]}]
  [:span {:class (str "prop-verdict v-" (name verdict))}
   (name verdict) (when decided-by (str " · " decided-by))])

(defn- prop-outcome-chip
  "What became of the decision, beside what the decision was.

   Three states, and the middle one is the whole reason this exists. A declined
   proposal is finished. A landed one is finished. An APPROVED one is a promise
   the board is holding, and nothing in nido carries it out — so it sat under
   the same green `approved` chip as one that had shipped, and a reader could
   not tell the two apart from the surface that was asking them to decide."
  [{:keys [verdict]} landed disposition]
  (cond
    ;; Without a rev for a landing recorded before there was anything to record
    ;; it in. Saying "landed" and nothing more is the whole of what is known;
    ;; the note beneath carries the account that era did write.
    landed              [:span.prop-verdict.prop-landed
                         (str "landed" (when-let [r (:rev landed)] (str " · " r)))]
    ;; A plan settled it, and settling it meant deciding nothing would be
    ;; written. There is no landing to point at and there never will be, so
    ;; unless the chip says so the row reads as one still owed.
    (= :file disposition)  [:span.prop-verdict.prop-disposed "filed as follow-up"]
    (= :no-op disposition) [:span.prop-verdict.prop-disposed "no change needed"]
    (= :approved verdict) [:span.prop-verdict.prop-waiting "not yet implemented"]
    :else nil))

(defn- prop-note
  "A decision's or a landing's own words. Both were written to the ledger and
   neither was ever rendered — including the reason a decline gives, which is
   the one field the vocabulary makes a decline meaningless without."
  [label note]
  (when-not (str/blank? (str note))
    [:p.prop-note [:b (str label ": ")] note]))

(defn- proposal-card
  "One proposal, with what earned it and what was decided.

   Evidence is rendered, not folded away. It is the whole reason a proposal is
   worth acting on — the producing skill makes it mandatory and calls it what
   separates an observation from an opinion — and a surface that hides it asks
   for a decision about a claim while showing only the claim."
  [{:keys [project ws-id analysis-seq observation at-seq kind where summary evidence
           proposal run-id reviewed rounds status at decision landed disposition
           reserved? blocked] :as _p}]
  (let [addr (str analysis-seq "." observation)
        base (str "/operations/" project "/" ws-id "/" analysis-seq "/" observation
                  "?entry=" at-seq)
        ;; Settled means nothing further is owed — declined, or approved and
        ;; landed. An approval on its own is not settled however old it is.
        ;;
        ;; A decline is NOT settled once a claim covering this address has been
        ;; reserved. The veto deadline has passed, so the landing happens anyway,
        ;; and rendering it as settled would tell a reader they stopped something
        ;; they did not. It settles when the landing lands.
        late?    (and (= :declined (:verdict decision)) reserved?)
        settled? (or landed
                     (#{:file :no-op} disposition)
                     (and (= :declined (:verdict decision)) (not late?)))]
    [:div {:class (str "prop" (when settled? " settled"))}
     [:div.prop-head
      [:span {:class (str "chip c-" (name kind))} (name kind)]
      [:span.prop-where where]
      (when decision (prop-decision-chip decision))
      ;; NOT gated on a decision. Most of what has landed was never decided —
      ;; the sweep carries an undecided proposal exactly as it carries an
      ;; approved one — and gating the outcome chip on the verdict is what left
      ;; the landed majority rendering as though nothing had happened to them.
      (prop-outcome-chip decision landed disposition)]
     [:p.prop-sum summary]
     (when-not (str/blank? (str evidence)) [:p.prop-ev evidence])
     [:p.prop-fix proposal]
     [:div.prop-meta
      [:span (str "proposal " addr)]
      (when reviewed [:span (str "reviewed " reviewed)])
      (when status [:span (str status " · " rounds " round" (when (not= 1 rounds) "s"))])
      (when at [:span (subs (str at) 0 (min 10 (count (str at))))])
      (when run-id [:span.mono (subs (str run-id) 0 (min 14 (count (str run-id))))])]
     (prop-note "decided" (:note decision))
     (prop-note "landed" (:note landed))
     (when late?
       [:div.prop-note
        [:strong "declined too late"]
        " — a claim covering this proposal was already reserved, so the change lands anyway. "
        "The other proposals that claim covered return to the backlog."])
     ;; The run is over, so it asks nothing any more: this row is the only place its question shows.
     (when (and blocked (not landed) (not= :declined (:verdict decision)))
       [:div.prop-note
        [:strong "the run implementing this stopped for you"]
        " — " (or (:needs blocked) (:summary blocked))
        [:span.meta (str " · run " (:run blocked))]])
     ;; Decline is offered wherever nothing has landed, not only where nothing
     ;; has been decided. Approval is no longer what lets the sweep carry a
     ;; proposal — a decline is what stops it — so a veto that could not be
     ;; reached for an already-approved row would be no veto at all, and most of
     ;; the backlog is approved.
     (when-not landed
       [:div.actions.prop-acts
        (when-not decision
          (c/button {:emphasis :primary "data-on:click" (str "@post('" base "&verdict=approved')")} "Approve"))
        (when-not (= :declined (:verdict decision))
          (c/button {"data-on:click" (str "@post('" base "&verdict=declined')")} "Decline"))])]))

(defn- proposal-band
  "Which of the three bands a row is in: what you still owe an answer, what you
   answered and nobody has carried out, and what is finished.

   `:waiting` is a band rather than a shade of `decided`, because it is the only
   one that is nobody's turn. An open proposal is waiting on a reader and a
   settled one is waiting on no one; an approved-and-unlanded proposal is
   waiting on work that no part of nido will start by itself (FU-32), so it
   disappears unless something keeps saying it is there.

   WHAT BECAME OF A ROW IS ASKED BEFORE WHO DECIDED IT, and that order is the
   whole correctness of this. Under the veto model an approval is no longer what
   lets the sweep carry a proposal — a decline is what stops it — so the sweep
   lands proposals nobody ever decided, and asking `(nil? decision)` first put
   every one of them in the band marked as the reader's to answer. It read 82
   awaiting a human when 34 were open and none of them needed anyone.

   A plan settles a row too, and settles it by writing nothing: `:file` and
   `:no-op` mean nothing landed and nothing is going to, so they record no
   landing, so the row stays in the backlog for as long as the ledger stands
   unless the disposition is read here.

   A row whose implementing run stopped on a blocker is `:open` whatever was decided: the run
   asked a person something, and nothing carries the row again until a person answers it.

   `:queued` is what a plan put in a `:land` claim. It is still owed — the sweep
   has not carried it — but it is not the reader's to answer: under the veto
   model it goes ahead unless declined. Counting it as open read 487 awaiting a
   person the day a hand-condensed plan queued 477 of them. `:open` plus
   `:queued` is the owed set."
  [{:keys [decision landed disposition blocked]}]
  (cond
    landed                            :settled
    (= :declined (:verdict decision)) :settled
    (#{:file :no-op} disposition)     :settled
    blocked                           :open
    (= :land disposition)             :queued
    (nil? decision)                   :open
    :else                             :waiting))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  operations-fragment
  "The proposal list, patched by the poll. Open first, then approved-and-not-done
   — a question you have not answered and a promise nobody has kept are both
   live, and only the finished rows fold away.

   The middle band used to be folded into the trail with the settled ones, on
   the reasoning that a decided proposal is a record. It is not: approving is
   the start of the work rather than the end of it, and putting it behind a
   disclosure marked `already decided` is how three approvals could sit
   untouched with the board reporting nothing awaiting anyone."
  [proposals]
  (let [{:keys [open queued waiting settled] :or {open [] queued [] waiting [] settled []}}
        (group-by proposal-band proposals)]
    (str
     (h/html
      [:div {:id "operations"}
       [:div.ops-head
        [:strong (str (count open) " awaiting you")]
        (when (seq queued)
          [:span.meta (str (count queued) " queued for implementation")])
        (when (seq waiting)
          [:span.prop-verdict.prop-waiting
           (str (count waiting) " approved, not yet implemented")])
        [:span.meta (str (count settled) " settled · " (count proposals) " in all")]]
       (if (empty? proposals)
         [:p.ops-empty "No review-loop analysis has proposed anything yet."]
         (list (for [p open] (proposal-card p))
               (when (seq queued)
                 [:details.trail
                  [:summary (str (count queued) " queued for implementation — the sweep carries "
                                 "these unless you decline one")]
                  (for [p queued] (proposal-card p))])
               (when (seq waiting)
                 (list
                  [:p.meta.prop-band-note
                   "Approved — nothing in nido acts on an approval, so these are "
                   "waiting on someone to do them."]
                  (for [p waiting] (proposal-card p))))
               (when (seq settled)
                 [:details.trail
                  [:summary (str (count settled) " settled")]
                  (for [p settled] (proposal-card p))])))]))))

(defn- ops-card
  "One concern on the Operations home: its name, the one number that says
   whether it needs a person, and the line under it. `tone` colours the number —
   :you when something waits on a reader, :busy when nido is working, nil when
   the concern asks nothing."
  [{:keys [href title headline tone lines]}]
  [:a.ops-card {:href href}
   [:div.ops-card-title title]
   [:div {:class (str "ops-card-num" (when tone (str " ops-" (name tone))))} headline]
   (for [l lines :when l] [:div.meta l])])

(defn- review-queue-card
  "The review-queue card: what the latest grooming is waiting on. Undecided
   items are the only thing on it that asks for a person."
  [queues]
  (let [q (first (sort-by (comp name :project) queues))
        {:keys [stage counts]} q
        more (when (next queues) (str "+" (dec (count queues)) " more project(s)"))]
    (ops-card
     {:href     "/operations/review-queue"
      :title    "Review queue"
      :headline (case stage
                  nil        "could not be read"
                  :none      "never groomed"
                  :planning  "planning…"
                  :failed    "last run failed"
                  :deciding  (str (:undecided counts) " to decide")
                  :unfired   "apply not queued"
                  :applying  "applying…"
                  :applied   (str (:applied counts) " applied"))
      :tone     (case stage
                  (nil :failed :unfired) :you
                  :deciding     (when (pos? (:undecided counts)) :you)
                  (:planning :applying) :busy
                  nil)
      :lines    [(when q (str (name (:project q)) " · " (count (:tickets q)) " tickets in Review"))
                 (when (= :deciding stage)
                   (str (:approved counts) " approved · " (:skipped counts) " skipped"))
                 more]})))

(defn- gate-line
  "The memory admission gate in one line: whether it measured, what it holds and what waits. Absent
   when the model was not asked for it; said when it could not be read. Unmeasured names the
   readings it could not take — each waived as a reason to hold a start back, while the reading
   that was taken still refuses — so it never claims starts go ahead."
  [host]
  (when (contains? host :gate)
    (if-let [{:keys [measured? unmeasured leases waiters]} (:gate host)]
      (str "memory gate " (if measured?
                            "measured"
                            (str "unmeasured — cannot read " (str/join " or " (map name (sort unmeasured)))
                                 ", which holds no start back"))
           " · " (count leases) (if (= 1 (count leases)) " lease" " leases")
           " · " (count waiters) " waiting")
      "memory gate could not be read")))

(defn- duration-words
  "`ms` as a person reads an idle time: minutes under two hours, hours under two days, else days."
  [ms]
  (cond (nil? ms)                "never seen"
        (< ms (* 2 3600000))     (str (quot ms 60000) " min")
        (< ms (* 2 86400000))    (str (quot ms 3600000) " h")
        :else                    (str (quot ms 86400000) " days")))

(defn- gate-readings
  "The readings the gate took, each beside its name; a reading it could not take is named in
   `gate-line`, never written here as a value."
  [{:keys [available-bytes pressure]}]
  (str/join " · " (remove nil? [(when available-bytes (str (process/human-bytes available-bytes) " available"))
                                (when pressure (format "memory pressure %.1f%%" (double pressure)))])))

(defn- gate-section
  "The gate on the Machine page: whether it measured, naming each reading it could not take, the
   readings it took, then each lease and each waiter, the waiters in the order they will be
   admitted."
  [{:keys [gate] :as host}]
  (when (contains? host :gate)
    (list
     [:h3 "Memory admission"]
     (if-not gate
       [:p.ops-empty "The memory gate could not be read."]
       (list
        [:div.meta (gate-line host)
         (let [r (gate-readings gate)] (when (seq r) (str " · " r)))]
        (when (and (empty? (:leases gate)) (empty? (:waiters gate)))
          [:p.ops-empty "Nothing holds a lease, and nothing waits."])
        (when (seq (:leases gate))
          [:table
           [:tr [:th "kind"] [:th "reserved"] [:th "pid"] [:th "nested in"]]
           (for [{:keys [kind cost-bytes first-measurement? holder nested-in]} (:leases gate)]
             [:tr [:td (name kind)]
              [:td (if first-measurement? "nothing — its first measurement" (process/human-bytes cost-bytes))]
              [:td holder]
              [:td.mono (or nested-in "—")]])])
        (when (seq (:waiters gate))
          (list
           [:div.meta "Waiting, in the order they will start:"]
           [:table
            [:tr [:th "kind"] [:th "priority"] [:th "pid"] [:th "nested in"]]
            (for [{:keys [kind priority holder nested-in]} (:waiters gate)]
              [:tr [:td (name kind)] [:td priority] [:td holder] [:td.mono (or nested-in "—")]])])))))))

(defn- host-figures
  "The host's figures as lines, shared by the card and its page so the two cannot disagree. A
   figure the host did not give says so rather than reading as zero."
  [{:keys [cores load memory disk coordinator kinds] :as host}]
  (let [bytes process/human-bytes]
    [(if load
       (format "load %.1f · 15m %.1f / %d cores" (:one load) (:fifteen load) cores)
       (str cores " cores · load, memory and processes cannot be read on this host"))
     (when memory
       (str "memory " (bytes (:used-bytes memory)) " used · " (bytes (:available-bytes memory)) " available"
            (when (pos? (:swap-used-bytes memory)) (str " · swap " (bytes (:swap-used-bytes memory))))))
     (if disk
       (str "disk " (bytes (:used-bytes disk)) " / " (bytes (:total-bytes disk)))
       "disk cannot be read")
     (when coordinator
       (if-let [share (:cpu-share coordinator)]
         (format "coordinator %d%% of a core" (Math/round (* 100.0 share)))
         "coordinator CPU: measuring…"))
     (when kinds
       (str/join " · " (for [{:keys [kind rss-bytes] n :count} kinds]
                         (str (name kind) " " n " (" (bytes rss-bytes) ")"))))
     (gate-line host)]))

(defn- host-card
  "The host card: what the machine nido runs on has left, and what nido's processes cost — a live
   glance that opens the Machine page. Toned only when a threshold in `nido.coordinator.view.host`
   is crossed; the reasons are its headline."
  [{:keys [unreadable need] :as host}]
  (ops-card
   {:href     "/operations/machine"
    :title    "Host"
    :headline (cond unreadable  "could not be read"
                    need        (str/join " · " (:reasons need))
                    (:load host) (format "load %.1f / %d cores" (:one (:load host)) (:cores host))
                    :else        (str (:cores host) " cores"))
    :tone     (:tone need)
    :lines    (when-not unreadable (host-figures host))}))

(defn- notice-card
  "An operational notice: something to know that asks no move on any workstream. Not a link —
   it has no page of its own; its lines say what to do, or link to the workstream it is about."
  [{:keys [title headline lines]}]
  [:div.ops-card
   [:div.ops-card-title title]
   [:div.ops-card-num headline]
   (for [l lines :when l] [:div.meta l])])

(defn- casualties-notice
  "The workstreams that died with the host, and the command that brings them back. A command and no
   button: reviving opens terminal tabs, which only a process in the person's terminal session
   can do, and the dashboard runs inside the daemon."
  [casualties]
  (notice-card
   {:title    "Host casualties"
    :headline (str (count casualties) (if (= 1 (count casualties)) " session" " sessions") " to revive")
    :lines    [(list "run " [:code "nido session:revive"] " in a terminal — "
                     [:code ":dry-run true"] " to preview")
               (str/join ", " (map #(str (:project %) "/" (or (:session %) (:instance-id %))) casualties))]}))

(defn- refused-notice
  "The unit sessions whose destroy was refused because their working copy is not the session's own
   to remove: each names its workstream, its unit and the path kept. Nothing retries them, so this
   is where a person learns of one. `refused` is nil when it could not be read, which is said."
  [refused]
  (notice-card
   {:title    "Refused destroys"
    :headline (if (nil? refused)
                "could not be read"
                (str (count refused) (if (= 1 (count refused)) " session" " sessions") " kept"))
    :lines    (for [{:keys [project ws run? unit path closed? discarded?]} refused]
                (list (str project "/" ws) (cond run? " (run)" discarded? " (discarded)" closed? " (closed)")
                      " · unit " unit " — kept " [:code (str path)]))}))

(defn- fetched-words
  "When origin was last fetched, as a person reads it: `ms` epoch millis, or nil when unknown."
  [ms]
  (if ms (str (runs-view/format-age (str (java.time.Instant/ofEpochMilli ms))) " ago") "never"))

(defn- release-headline
  "What the nido release card says of a ReleaseStanding: current only for a fresh reading 0
   behind; otherwise how far behind main, as of when origin was last fetched while the reading is
   not fresh; or that it could not be read."
  [{:keys [reading behind fresh fetched-at]}]
  (cond
    (not= :read reading)          "could not be read"
    (and (zero? behind) fresh)    "current"
    :else                         (str behind " behind main"
                                       (when-not fresh (str ", as of " (fetched-words fetched-at))))))

(defn- release-card
  "The nido release card: whether the release this clutch's services run is current or behind
   nido's main — never current over a fetch of origin that is not fresh — opening its page."
  [standing]
  (ops-card
   {:href     "/operations/release"
    :title    "nido release"
    :headline (if standing (release-headline standing) "could not be read")
    :tone     (when (or (nil? standing) (not= :read (:reading standing)) (pos? (:behind standing))) :you)
    :lines    (cond
                (nil? standing) nil
                (= :read (:reading standing)) [(:release standing)]
                :else [(:release standing) (str (name (:part standing)) ": " (:why standing))])}))

(defn ^{:malli/schema [:=> [:cat :any [:maybe :map] [:maybe [:vector :map]] [:maybe [:vector :map]] [:maybe :map] :HostModel [:maybe :ReleaseStanding]] :any]}
  operations-home-cards
  "The card for each operational concern, read from the same values their own
   pages render — so a card and the page behind it cannot disagree about a count.
   A value that could not be read (nil) is said on its card rather than shown as
   zero, since zero is the reading that nothing needs anyone.

   `notices` — {:casualties [..] :refused [..]} — are what nido wants a person to know that is no
   workstream's question, so they are here and never in the needs-you list. Shown only when there
   is one: a notice of nothing is noise. `:refused` is nil when it could not be read, which its
   notice says rather than showing none.

   `host` is `nido.coordinator.view.host/host-model`'s answer, `{:unreadable :host}` included.
   `release` is the clutch's ReleaseStanding (`nido.coordinator.control.release/standing`), nil
   when it could not be asked: its card says whether the clutch runs nido's main."
  [proposals recovery holds queues {:keys [casualties] :as notices} host release]
  (let [{:keys [open queued waiting]} (group-by proposal-band proposals)
        stuck (count (filter #(#{:stuck :waiting-on-you} (:state %)) holds))
        {:keys [needs-you recovering waiting-rec]}
        (let [c (:counts recovery)]
          {:needs-you (:needs-you c) :recovering (:recovering c) :waiting-rec (:waiting c)})]
    [(ops-card
      {:href     "/operations/improvements"
       :title    "Improvement backlog"
       :headline (str (count open) " awaiting you")
       :tone     (when (seq open) :you)
       :lines    [(when (seq queued)
                    (str (count queued) " queued for implementation"))
                  (when (seq waiting)
                    (str (count waiting) " approved, not yet implemented"))
                  (cond (nil? holds)  "sweep state could not be read"
                        (pos? stuck)  (str "sweep held: " stuck " need" (when (= 1 stuck) "s") " you")
                        :else         nil)
                  (str (count proposals) " proposals in all")]})
     (ops-card
      {:href     "/operations/recovery"
       :title    "Session recovery"
       :headline (if recovery (str needs-you " need you") "could not be read")
       :tone     (cond (nil? recovery)     :you
                       (pos? needs-you)    :you
                       (pos? recovering)   :busy)
       :lines    (when recovery
                   [(str recovering " recovering · " waiting-rec " waiting")
                    (str (:restored (:counts recovery)) " restored in the last "
                         recoveries-view/window-days " days")])})
     ;; Only where some project declares the grooming trigger: a card for a job
     ;; nothing can run would offer a button that fires at nothing.
     (when (or (nil? queues) (seq queues))
       (if (nil? queues)
         (review-queue-card [{:stage nil}])
         (review-queue-card queues)))
     (host-card host)
     (release-card release)
     (ops-card
      {:href     "/operations/queues"
       :title    "Queues"
       :headline "what Jobs wait on"
       :lines    ["each resource's holders and waiters, in admission order"]})
     (ops-card
      {:href     "/operations/spend"
       :title    "Spend"
       :headline "tokens · wall clock"
       :lines    ["where nido's work spent them, by workstream, stage and role"]})
     (when (seq casualties) (casualties-notice casualties))
     (let [refused (:refused notices [])]
       (when (or (nil? refused) (seq refused)) (refused-notice refused)))]))

(defn ^{:malli/schema [:=> [:cat [:vector :any]] :string]}
  operations-home-fragment
  "The home's card grid, patched under #ops-home by the home's poll."
  [cards]
  (str (h/html [:div {:id "ops-home" :class "ops-cards"} (seq (remove nil? cards))])))

(defn ^{:malli/schema [:=> [:cat :map [:vector :any]] :any]}
  operations-home-page
  "Operations' home: one card per concern nido operates on itself — each saying
   whether it needs a person — and each opening its own page.

   A home rather than one long page, because the concerns share nothing but the
   fact that none of them is a workstream: recovery is what is happening now, the
   backlog is a queue of decisions, and a third concern stacked under both is a
   section nobody scrolls to."
  [ctx cards]
  (shell
   (assoc ctx :active :operations :title "Operations")
   [:div.ops-col {:data-on-interval__duration.5s (when-visible "@get('/_fragment/operations')")}
    [:h1 "Operations"]
    (h/raw (operations-home-fragment cards))]))

(defn- ops-crumb [title]
  [:div.ops-crumb [:a {:href "/operations"} "Operations"] " / " title])

(defn- update-outcome-line
  "How the newest update went, in a line."
  [{:keys [outcome release why checkout-back]}]
  (let [back (if checkout-back "the checkout was put back" "the checkout was NOT put back")]
    (case outcome
      :running    "An update is running. The dashboard restarts when the upgrade swaps its release; this page comes back on its own."
      :upgraded   (str "Updated: release " release " is live.")
      :restored   (str "The upgrade did not keep the new release; " release " serves again (" why "); " back ".")
      :unrestored (str "The upgrade failed and the previous release " (or release "—") " could not be brought back to serving ("
                       why "); " back ". Run bb nido:core:status in a terminal.")
      :refused    (if checkout-back
                    (str "The update changed nothing: " why ".")
                    (str "The update was refused and left its checkout changed — its rebase could not be undone: "
                         why ". Repair the checkout in a terminal."))
      :unknown    (str "How the update ended is not known: " why ".")
      nil)))

(defn ^{:malli/schema [:=> [:cat [:maybe :ReleaseStanding] [:maybe :UpdateOutcome]] :string]}
  release-fragment
  "The clutch's nido release: which release runs, the main commit it contains, origin's main as
   last fetched and when, how far behind it is, how the newest update went, and — while the
   release is behind and no update runs — the action that starts one, which POSTs
   /operations/release/update."
  [standing last-update]
  (let [{:keys [reading release base main source fetched-at behind part why]} standing
        short #(when % (subs % 0 (min 12 (count %))))
        running? (= :running (:outcome last-update))]
    (str
     (h/html
      [:div {:id "release"}
       (cond
         (nil? standing)
         [:p.ops-empty "The release could not be read — see the dashboard log."]

         (not= :read reading)
         (list [:div.ops-head [:strong "nido release could not be read"]]
               [:p.meta (str (name part) ": " why)]
               (when release [:p.meta (str "release " release)]))

         :else
         (list
          [:div.ops-head [:strong (release-headline standing)]]
          [:table
           [:tr [:th "release"] [:td.mono release]]
           [:tr [:th "contains main at"] [:td.mono (short base)]]
           [:tr [:th "origin's main"] [:td.mono (short main)]]
           [:tr [:th "origin fetched"] [:td (fetched-words fetched-at)]]
           [:tr [:th "checkout"] [:td.mono source]]]))
       (when last-update
         (list [:h3.rec-title "Last update"]
               [:p.meta (update-outcome-line last-update)]
               [:p.meta (list "output: " [:code (:log last-update)])]))
       (when (and (= :read reading) (pos? behind) (not running?))
         [:div.actions
          (c/button {:emphasis :primary "data-on:click" "@post('/operations/release/update')"}
                    (str "Update to main (" behind " behind)"))])
       (when (and (= :read reading) (pos? behind) (not running?))
         [:p.meta "Brings this clutch's nido checkout onto origin's main and runs the gated core upgrade from it; a release that does not serve is rolled back and the checkout put back."])]))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :ReleaseStanding] [:maybe :UpdateOutcome]] :any]}
  release-page
  "The nido release page: release-fragment, refreshed by a poll."
  [ctx standing last-update]
  (shell
   (assoc ctx :active :operations :title "nido release")
   [:div.ops-col {:data-on-interval__duration.5s (when-visible "@get('/_fragment/operations/release')")}
    (ops-crumb "nido release")
    (h/raw (release-fragment standing last-update))]))

(defn ^{:malli/schema [:=> [:cat :map :any [:maybe [:vector :map]]] :any]}
  improvements-page
  "Every proposal nido's review-loop analyses have made, and what was decided.

   Its unit is the proposal rather than the workstream: these records are not a
   stage of any arc, and they are read ACROSS workstreams — the same defect
   proposed by four runs is four rows here and four unrelated workstreams there.
   Unscoped, and the poll is too: the project a proposal is filed under is always
   nido whatever it reviewed.

   What holds the improvement sweep sits above the backlog, because the backlog
   is what a hold stops."
  [ctx proposals holds]
  (shell
   (assoc ctx :active :operations :title "Improvement backlog")
   [:div.ops-col {:data-on-interval__duration.5s (when-visible "@get('/_fragment/operations/improvements')")}
    (ops-crumb "Improvement backlog")
    ;; Rendered inline, not left as a placeholder for the first poll to fill:
    ;; the poll is a refresh, and a surface that is blank until it fires reads
    ;; as a surface with nothing on it.
    (h/raw (sweep-fragment holds))
    (h/raw (operations-fragment proposals))]))

;; ── the Machine page ─────────────────────────────────────────────────────────

(defn- clock-time
  "Epoch ms as the host's local date and minute."
  [ms]
  (when ms
    (.format (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm")
             (java.time.LocalDateTime/ofInstant (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault)))))

(defn- fmt-bytes [v] (process/human-bytes (long v)))
(defn- fmt-rate [v] (str (process/human-bytes (long v)) "/s"))
(defn- fmt-pct [v] (format "%.1f%%" (* 100.0 v)))
(defn- fmt-ratio [v] (format "%.2f" (double v)))
(defn- fmt-secs [v]
  (let [v (double v)]
    (cond (< v 120) (format "%.1f s" v)
          (< v 7200) (format "%.1f min" (/ v 60))
          :else (format "%.1f h" (/ v 3600)))))

(defn- fig
  "A model Figure through the house figure control, its number written by `fmt`."
  [f fmt]
  (cond (number? f) (c/figure {:text (fmt f)})
        (contains? f :value) (c/figure {:text (fmt (:value f)) :state :partial :why (:partial f)})
        :else (c/figure {:state :unavailable :why (:unavailable f)})))

(defn- owner-label
  "Whose a unit is, as the core records it: a Job by its JobType, id and nearest owner; a Session;
   the operator; or unattributed, saying why."
  [{:keys [kind lane job owners session clutch why]}]
  (case kind
    :job          (str (subs (str lane) 1) " job " job
                       (when-let [{k :kind id :id} (first owners)] (str " · " (name k) " " id)))
    :session      (str "session " session)
    :operator     (str "operator " clutch)
    (str "unattributed — " why)))

(defn- section-of
  "A model section's rows through `f`, or why they could not be read."
  [sec f]
  (if-let [why (:unreadable sec)]
    [:p.ops-empty (str "Could not be read: " why)]
    (f (:rows sec))))

(def ^:private host-now-figures
  [[:cpu-busy "CPU busy" fmt-pct] [:load1-per-core "load per core 1m" fmt-ratio]
   [:load5-per-core "5m" fmt-ratio] [:load15-per-core "15m" fmt-ratio]
   [:psi-cpu-some "PSI cpu some" fmt-pct] [:psi-memory-some "memory some" fmt-pct]
   [:psi-memory-full "memory full" fmt-pct] [:psi-io-some "io some" fmt-pct]
   [:psi-io-full "io full" fmt-pct] [:mem-available "memory available" fmt-bytes]
   [:mem-total "of" fmt-bytes] [:swap-used "swap used" fmt-bytes]
   [:disk-read "disk read" fmt-rate] [:disk-write "write" fmt-rate]])

(def ^:private trend-format
  {:cpu-busy fmt-pct :load1-per-core fmt-ratio :load5-per-core fmt-ratio :load15-per-core fmt-ratio
   :psi-cpu-some fmt-pct :psi-memory-some fmt-pct :psi-memory-full fmt-pct :psi-io-some fmt-pct
   :psi-io-full fmt-pct :mem-available fmt-bytes :mem-total fmt-bytes :swap-used fmt-bytes
   :disk-read fmt-rate :disk-write fmt-rate :disk-free fmt-bytes})

(def ^:private charted
  "The trends drawn as charts; every trend's spikes are listed beneath them, and its p50, p95 and
   max are in the table."
  [:cpu-busy :load1-per-core :psi-cpu-some :psi-memory-some :psi-io-some :mem-available :swap-used
   :disk-read :disk-write])

(defn- trend-name [{:keys [metric unit]}] (str (name metric) (when unit (str " " unit))))

(defn- host-section [{:keys [host]}]
  (list
   [:h3 "The host now"]
   [:div.meta "cores " (fig (:cores host) str)]
   (for [[k label fmt] host-now-figures]
     [:span.meta (str label " ") (fig (get-in host [:now k]) fmt) " · "])
   (when (seq (:mounts host))
     [:table
      [:tr [:th "mount"] [:th "free"] [:th "size"]]
      (for [{:keys [unit free size]} (:mounts host)]
        [:tr [:td.mono unit] [:td (fig free fmt-bytes)] [:td (fig size fmt-bytes)]])])))

(defn- spike-events [{:keys [events]}]
  (if (empty? events)
    "no session or run started or stopped in its span"
    (str/join ", " (for [{:keys [event owner]} events] (str (name event) " " (owner-label owner))))))

(defn- trends-section [{:keys [host]}]
  (let [by (into {} (map (juxt :metric identity)) (remove :unit (:trends host)))]
    (list
     [:h3 "Over the window"]
     (for [k charted :let [{:keys [points spikes]} (by k)] :when (seq points)]
       (list
        [:div.meta (name k)]
        (c/chart {:label (name k)
                  :series [{:label (name k) :points (mapv (juxt :t :v) points)}]
                  :marks (for [sp spikes] {:x (:t sp) :label (str "spike at " (clock-time (:t sp)) ": " (spike-events sp))})})))
     ;; Every trend the model carries, charted or not, with each of its spikes and the events beside it.
     (for [{:keys [metric spikes] :as tr} (:trends host), sp spikes]
       [:div.meta (str "spike " (trend-name tr) " " (clock-time (:t sp)) " · "
                       ((trend-format metric fmt-ratio) (:v sp)) " — " (spike-events sp))])
     [:table
      [:tr [:th "trend"] [:th "p50"] [:th "p95"] [:th "max"] [:th "spikes"]]
      (for [{:keys [metric p50 p95 max spikes] :as tr} (:trends host)
            :let [fmt (trend-format metric fmt-ratio)]]
        [:tr [:td (trend-name tr)] [:td (fig p50 fmt)] [:td (fig p95 fmt)] [:td (fig max fmt)]
         [:td (count spikes)]])])))

(def ^:private top-consumers 25)

(defn- owners-section [{:keys [owners]}]
  (list
   [:h3 "Top consumers by owner"]
   [:div.meta (str (count owners) " units; the " (min top-consumers (count owners)) " holding the most memory now:")]
   [:table
    [:tr [:th "owner"] [:th "workstream"] [:th "memory now"] [:th "peak"] [:th "mean memory in window"]
     [:th "CPU in window"] [:th "CPU lifetime"] [:th "read in window"] [:th "written in window"]
     [:th "read"] [:th "written"] [:th "connections"]]
    (for [{:keys [unit owner workstream mem-now mem-peak mem-mean-window cpu-seconds-window cpu-seconds
                  io-read-window io-write-window io-read io-write] :as row}
          (take top-consumers owners)]
      [:tr [:td {:title unit} (owner-label owner)]
       [:td.mono (when workstream (str/join "/" workstream))]
       [:td (fig mem-now fmt-bytes)] [:td (fig mem-peak fmt-bytes)] [:td (fig mem-mean-window fmt-bytes)]
       [:td (fig cpu-seconds-window fmt-secs)] [:td (fig cpu-seconds fmt-secs)]
       [:td (fig io-read-window fmt-bytes)] [:td (fig io-write-window fmt-bytes)]
       [:td (fig io-read fmt-bytes)] [:td (fig io-write fmt-bytes)]
       [:td (when (contains? row :connections)
              (list (fig (:connections row) str) " of " (fig (:max-connections row) str)))]])]))

(defn- rollup-table [label rows key-label]
  [:table
   [:tr [:th label] [:th "units"] [:th "memory now"] [:th "largest unit's peak"] [:th "CPU"]
    [:th "read"] [:th "written"] [:th "mean memory in window"]]
   (for [{:keys [units mem-now largest-unit-peak cpu-seconds io-read io-write mean-mem] :as r} rows]
     [:tr [:td (key-label r)] [:td units]
      [:td (fig mem-now fmt-bytes)] [:td (fig largest-unit-peak fmt-bytes)] [:td (fig cpu-seconds fmt-secs)]
      [:td (fig io-read fmt-bytes)] [:td (fig io-write fmt-bytes)] [:td (fig mean-mem fmt-bytes)]])])

(defn- rollups-section [{:keys [rollups]}]
  (list
   [:h3 "By workstream"]
   (section-of (:workstreams rollups)
               #(rollup-table "workstream" % (fn [{:keys [key title stage]}]
                                               (str (or title (str/join "/" key)) " · " (some-> stage name)))))
   [:h3 "By lane"]
   (rollup-table "lane" (:lanes rollups) #(subs (str (:key %)) 1))
   [:h3 "By stage"]
   (section-of (:stages rollups) #(rollup-table "stage" % (comp name :key)))))

(defn- members-section [{:keys [jvms databases]}]
  (list
   [:h3 "JVMs"]
   (if (empty? jvms)
     [:p.ops-empty "No JVM is running."]
     [:table
      [:tr [:th "unit owner"] [:th "pid"] [:th "heap used"] [:th "heap capacity"] [:th "GC"] [:th "threads"]
       [:th "metaspace"] [:th "memory"]]
      (for [{:keys [unit owner label figures]} jvms]
        [:tr [:td {:title unit} (owner-label owner)] [:td label]
         [:td (fig (:heap-used figures) fmt-bytes)] [:td (fig (:heap-capacity figures) fmt-bytes)]
         [:td (fig (:gc-seconds figures) fmt-secs)] [:td (fig (:threads figures) str)]
         [:td (fig (:metaspace-used figures) fmt-bytes)] [:td (fig (:mem-now figures) fmt-bytes)]])])
   [:h3 "Databases"]
   (if (empty? databases)
     [:p.ops-empty "No database is running."]
     [:table
      [:tr [:th "cluster"] [:th "database"] [:th "size"] [:th "memory"]]
      (for [{:keys [unit owner label figures]} databases]
        [:tr [:td {:title unit} (owner-label owner)] [:td label]
         [:td (fig (:size figures) fmt-bytes)] [:td (fig (:mem-now figures) fmt-bytes)]])])))

(defn- landed-section [{:keys [landed]}]
  (list
   [:h3 "The cost of each landed change"]
   (section-of landed
               (fn [rows]
                 (if (empty? rows)
                   [:p.ops-empty "Nothing has landed."]
                   [:table
                    [:tr [:th "since"] [:th "landed"] [:th "change"] [:th "workstream"] [:th "units"] [:th "CPU"]
                     [:th "read"] [:th "written"] [:th "largest unit's peak"] [:th "mean memory"] [:th "disk"]]
                    (for [{:keys [from at landed-as landing-title title project ws-id units cpu-seconds io-read io-write
                                  largest-unit-peak mean-mem disk grain]} rows]
                      [:tr [:td (clock-time from)] [:td (clock-time at)] [:td.mono {:title (or landing-title "")} landed-as]
                       [:td {:title (str project "/" ws-id)} (or title ws-id)] [:td units]
                       [:td (fig cpu-seconds fmt-secs) (when grain [:span.meta {:title grain} " ·"])]
                       [:td (fig io-read fmt-bytes)] [:td (fig io-write fmt-bytes)]
                       [:td (fig largest-unit-peak fmt-bytes)] [:td (fig mean-mem fmt-bytes)]
                       [:td (fig disk fmt-bytes)]])])))))

(defn- waste-section [{:keys [waste] :as m}]
  (list
   [:h3 "Idle and resident"]
   (section-of (:idle waste)
               (fn [rows]
                 (if (empty? rows)
                   [:p.ops-empty "No session is idle past the declared period."]
                   (list
                    [:div.meta "Up, and nobody has driven them for a while — candidates to stop to make room. Offered, never stopped from here:"]
                    [:table
                     [:tr [:th "session"] [:th "its units now"] [:th "repl RSS (the fleet's measure)"] [:th "idle"]]
                     (for [{:keys [project session mem repl-rss idle-ms units]} rows]
                       [:tr [:td {:title (str/join ", " units)} (str project "/" session)]
                        [:td (fig mem fmt-bytes)] [:td (fig repl-rss fmt-bytes)] [:td (duration-words idle-ms)]])]))))
   (gate-section m)
   [:h3 "Spent on failed or redone work"]
   [:div.meta "CPU of Jobs that ended failed, aborted or cancelled, and of review loops' relaunch and stand-in attempts: "
    (fig (:failed-or-redone-cpu waste) fmt-secs)]
   (section-of (:failed-or-redone waste)
               (fn [rows]
                 (when (seq rows)
                   [:table
                    [:tr [:th "owner"] [:th "why"] [:th "CPU"]]
                    (for [{:keys [units owner why cpu-seconds]} rows]
                      [:tr [:td {:title (str/join ", " units)} (owner-label owner)] [:td why] [:td (fig cpu-seconds fmt-secs)]])])))))

(defn- saturation-section [{:keys [saturation]}]
  (list
   [:h3 "Saturation"]
   [:div.meta "CPU busy " (fig (:cpu-busy saturation) fmt-pct)
    " · load per core " (fig (:load-per-core saturation) fmt-ratio)
    (for [[k f] (sort-by key (:psi saturation))] (list " · " (name k) " " (fig f fmt-pct)))]
   [:div.meta "Jobs that ended in the window: mean queue wait " (fig (:queue-wait saturation) fmt-secs)
    ", of it starved " (fig (:starved-wait saturation) fmt-secs)
    " · slot occupancy " (fig (:slot-occupancy saturation) fmt-pct)]
   (when (seq (:concurrency saturation))
     (list [:div.meta "Job Enclosures live at each pass, stepping where a pass changed them"]
           (c/chart {:label "live Job Enclosures"
                     :series [{:label "live" :step? true :points (mapv vec (:concurrency saturation))}]})))
   [:h3 "Waits per trigger"]
   (section-of (:trigger-waits saturation)
               (fn [rows]
                 (if (empty? rows)
                   [:p.ops-empty "No Job a trigger's fire opened ended in this window."]
                   [:table
                    [:tr [:th "trigger"] [:th "Jobs"] [:th "mean queue wait"] [:th "mean starved"]]
                    (for [{:keys [trigger jobs queue-wait starved-wait]} rows]
                      [:tr [:td trigger] [:td (str jobs)] [:td (fig queue-wait fmt-secs)] [:td (fig starved-wait fmt-secs)]])])))))

(defn- unattributed-section [{:keys [unattributed malformed]}]
  (list
   [:h3 "Unattributed"]
   [:div.meta (str (:units unattributed) " units no Enclosure the core records is: memory now ")
    (fig (:mem-now unattributed) fmt-bytes) " · CPU " (fig (:cpu-seconds unattributed) fmt-secs)]
   (when (seq malformed)
     (list [:h3 "Left out"]
           (for [{:keys [source why]} malformed] [:div.meta (str source " — " why)])))))

(defn ^{:malli/schema [:=> [:cat [:maybe :MachineModel]] :string]}
  machine-fragment
  "The Machine page's body for one window, patched under #machine by its poll: the host now, its
   trends with spikes and the events beside them, the top consumers by owner, the rollups, JVMs
   and databases, the cost of each landed change, the idle-resident sessions and the gate, waste
   and saturation — each figure as the model gives it, a partial or unavailable one saying why.
   `machine` is nil until the window's first model is computed."
  [machine]
  (str
   (h/html
    [:div {:id "machine"}
     (cond
       (nil? machine)
       [:p.ops-empty "This window's model is being computed; it appears within a minute."]

       (:unreadable machine)
       [:p.ops-empty (str "The machine could not be read: " (:unreadable machine))]

       :else
       (list
        [:div.meta (str "Computed " (clock-time (:at machine)) " · read from "
                        (case (:tier machine) :raw "raw points" :1m "1-minute buckets" :1h "hour buckets")
                        (when-let [f (:store-from machine)]
                          (str " · measured since " (clock-time f)
                               (when (not= f (:store-begun-by machine)) (str "–" (clock-time (:store-begun-by machine)))))))]
        [:div.meta "≈ marks a partial figure and — an unavailable one; each says why on hover."]
        (host-section machine)
        (trends-section machine)
        (owners-section machine)
        (rollups-section machine)
        (members-section machine)
        (landed-section machine)
        (waste-section machine)
        (saturation-section machine)
        (unattributed-section machine)))])))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :MachineModel]] :any]}
  machine-page
  "The machine on its own page: tabs for the window — 1h, 24h, 7d — kept in the URL, over the
   model's body. `ctx` carries the window under `:window`."
  [ctx machine]
  (let [w (name (or (:window ctx) (:window machine) :1h))]
    (shell
     (assoc ctx :active :operations :title "Machine")
     [:div.ops-col {:data-on-interval__duration.15s
                    (when-visible (str "@get('/_fragment/operations/machine?window=" w "')"))}
      (ops-crumb "Machine")
      (c/tabs {} (for [k ["1h" "24h" "7d"]]
                   {:label k :href (str "/operations/machine?window=" k) :current? (= k w)}))
      (h/raw (machine-fragment machine))])))

;; ---------------------------------------------------------------------------
;; Queues — what the factory's Jobs wait on now. Every figure is the queues read model's
;; (`nido.coordinator.view.queues/read-at`); the page lays them out and computes none.

(defn- queue-dur
  "Milliseconds as a person reads a wait: 850ms, 12s, 4m, 2h05."
  [ms]
  (cond (nil? ms) "—"
        (< ms 1000) (str ms "ms")
        (< ms 60000) (str (quot ms 1000) "s")
        (< ms 3600000) (str (quot ms 60000) "m")
        :else (format "%dh%02d" (quot ms 3600000) (quot (mod ms 3600000) 60000))))

(defn- queue-who
  "A holder's or waiter's cells: its stream, its Job and its JobType."
  [{:keys [ws job type by]}]
  (list [:td.mono ws] [:td.mono (or job (str "(its " (name by) ")"))] [:td (some-> type name)]))

(defn- cores
  "Centicores as a person reads them: 2.5 cores."
  [c]
  (if c (format "%.1f cores" (/ (double c) 100)) "?"))

(defn- queue-resource [{:keys [resource capacity held machine-scope? full? holders waiting]}]
  [:div.ops-card-body
   [:h3 resource " "
    [:span.meta (cond machine-scope? "machine-scope · the machine's gate decides it"
                      capacity       (str held " / " capacity " held" (when full? " · full"))
                      :else          (str held " held · no capacity declared"))]]
   [:table
    [:tr [:th ""] [:th "stream"] [:th "job"] [:th "type"] [:th "state"] [:th "for"]]
    (for [h holders]
      [:tr [:td "holds"] (queue-who h)
       [:td (str (if (= :job (:by h)) "running" (str "held by its " (name (:by h))))
                 (when (:amount h) (str " · " (cores (:amount h)))))]
       [:td (queue-dur (:for-ms h))]])
    (for [w waiting]
      [:tr [:td (str "#" (:position w))] (queue-who w)
       [:td (str (name (:state w)) (when (:backing-off? w) " · backing off")
                 (when (:amount w) (str " · " (cores (:amount w)))))]
       [:td (queue-dur (:for-ms w))]])]])

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  queues-fragment
  "The Queues page's body, patched under #queues by its poll: each resource of the catalogue a Job
   holds or waits on — those with waiters first — with its holders and its waiters in the order they
   will be admitted; the machine's gate, its memory and its CPU; and how long each JobType waited to
   start over the window, each as the read model gives it."
  [{:keys [resources unreadable gate queue-times times-unreadable window-ms]}]
  (str
   (h/html
    [:div {:id "queues"}
     [:h3 "Catalogue"]
     (cond
       unreadable        [:p.ops-empty (str "The catalogue could not be read: " unreadable)]
       (empty? resources) [:p.ops-empty "Nothing holds or waits on any resource."]
       :else             (map queue-resource resources))
     [:h3 "Machine gate"]
     (let [{:keys [measured? unmeasured available-bytes pressure cpu leases waiters]} gate]
       (list
        [:div.meta (str "Machine-wide, every clutch · "
                        (if measured? "measured" (str "UNMEASURED — could not read " (str/join ", " (map name (sort unmeasured)))))
                        " · available " (if available-bytes (format "%.1f GiB" (/ (double available-bytes) 1073741824)) "?")
                        " · pressure " (if pressure (format "%.2f" pressure) "?")
                        " · " (count leases) " leases · " (count waiters) " waiting")]
        [:div.meta (str "CPU · capacity " (cores (:capacity cpu)) " · load " (cores (:load cpu))
                        " · reserved " (cores (:reserved cpu)))]
        (when (some :cpu leases)
          [:table [:tr [:th "lease"] [:th "kind"] [:th "cpu"] [:th "beyond its parent"] [:th "pid"]]
           (for [{:keys [id kind holder] c :cpu x :excess} leases :when c]
             [:tr [:td.mono id] [:td (name kind)] [:td (cores c)] [:td (if x (cores x) "—")] [:td holder]])])
        (when (seq waiters)
          [:table [:tr [:th "kind"] [:th "priority"] [:th "cpu"] [:th "pid"]]
           (for [{:keys [kind priority holder] c :cpu} waiters]
             [:tr [:td (name kind)] [:td priority] [:td (if c (cores c) "—")] [:td holder]])])))
     [:h3 (str "Queue time by JobType · last " (quot (or window-ms 0) 3600000) "h")]
     (cond
       times-unreadable     [:p.ops-empty (str "Queue times could not be read: " times-unreadable)]
       (empty? queue-times) [:p.ops-empty "No Job ended in the window."]
       :else
       [:table [:tr [:th "type"] [:th "jobs"] [:th "p50"] [:th "p95"] [:th "max"]]
        (for [{:keys [type jobs p50-ms p95-ms max-ms]} queue-times]
          [:tr [:td (name type)] [:td jobs] [:td (queue-dur p50-ms)] [:td (queue-dur p95-ms)] [:td (queue-dur max-ms)]])])])))

(defn ^{:malli/schema [:=> [:cat :map :map] :any]}
  queues-page
  "The queues on their own page, polled every five seconds."
  [ctx model]
  (shell
   (assoc ctx :active :operations :title "Queues")
   [:div.ops-col {:data-on-interval__duration.5s (when-visible "@get('/_fragment/operations/queues')")}
    (ops-crumb "Queues")
    (h/raw (queues-fragment model))]))

;; ---------------------------------------------------------------------------
;; Spend — where tokens and wall clock went. Every figure is the spend model's
;; (`nido.coordinator.view.spend/model`); the page lays them out and computes none.

(defn- spend-number [n] (if (integer? n) (format "%,d" n) (str n)))

(defn- spend-duration [ms]
  (let [s (quot (long ms) 1000)]
    (cond (< s 120) (str s "s")
          (< s 7200) (str (quot s 60) "m")
          :else (format "%dh%02dm" (quot s 3600) (quot (mod s 3600) 60)))))

(defn- spend-figure
  "A SpendFigure as a cell's content: its number, or why it is partial or unavailable."
  [f fmt]
  (cond
    (number? f)          (fmt f)
    (:unavailable f)     [:span.meta {:title (:unavailable f)} (str "— " (:unavailable f))]
    (contains? f :value) (list (fmt (:value f)) " " [:span.meta {:title (:partial f)} (str "(partial: " (:partial f) ")")])
    :else                (pr-str f)))

(defn- spend-instant [ms] (when ms (str (java.time.Instant/ofEpochMilli ms))))

(def ^:private spend-kind-order {:input 0 :output 1 :cache-read 2 :cache-write 3})

(defn- spend-tokens-table
  "SpendTokens as a table: one row per kind and model."
  [toks]
  (if (empty? toks)
    [:p.meta "No spend."]
    [:table
     [:tr [:th "kind"] [:th "model"] [:th "tokens"]]
     (for [[[k m] f] (sort-by (fn [[[k m]]] [(spend-kind-order k 9) m]) toks)]
       [:tr [:td (name k)] [:td.mono m] [:td (spend-figure f spend-number)]])]))

(defn- spend-wall-clock [{:keys [running held queued starved]}]
  [:div.meta (list "running " (spend-figure running spend-duration)
                   " · held for a person " (spend-figure held spend-duration)
                   " · queued " (spend-figure queued spend-duration)
                   " (starved " (spend-figure starved spend-duration) ")")])

(defn- spend-owner [{:keys [role] :as o}]
  (str (name role)
       (case role
         :operator     (str " of " (:clutch o))
         :unattributed (str " — " (:why o))
         :run          (str " · " (:project o) " · " (:trigger o) " · unit " (:unit-of-work o))
         (str " · " (:project o) "/" (:ws o)
              (cond (:loop o) (str " · loop " (:loop o) " · job " (:job o))
                    (:job o) (str " · job " (:job o))
                    (:session o) (str " · session " (:session o)))))))

(defn- spend-breakdown [title by]
  (when (seq by)
    (list [:h4 title]
          (for [[k toks] (sort-by (comp str key) by)]
            (list [:div.meta (if (keyword? k) (name k) (str k))] (spend-tokens-table toks))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :SpendModel]] :string]}
  spend-fragment
  "The Spend page's body, patched under #spend by its poll: the model's sections — the operator's
   and the unattributed totals, each trigger run's under its project, each workstream's tokens by
   stage, role and Job, its wall clock and its repeated or wasted spend, every conversation, the
   daily totals and a comparison — each partial or unavailable figure saying why. Nil while the
   model is still being read."
  [spend]
  (str
   (h/html
    [:div {:id "spend"}
     (if (nil? spend)
       [:p.ops-empty "Reading spend… the model is computed off the request, at most once a minute."]
       (let [{:keys [window conversations workstreams runs operator unattributed days compare unreadable]} spend]
         (list
          [:div.meta (str (spend-instant (:from window)) " → " (spend-instant (:to window))
                          " · from the AccountingRows of the Jobs, Session downs and operator days that ended in it")]
          (when (seq unreadable)
            (list [:h3 "Could not be read"]
                  (for [{:keys [source why]} unreadable] [:div.meta (str source " — " why)])))
          (when (:sides compare)
            (list [:h3 "Comparison"]
                  (for [{:keys [subject tokens wall-clock waste-tokens]} (:sides compare)]
                    (list [:h4 (if (:ws subject) (:ws subject)
                                   (str (spend-instant (:from subject)) " → " (spend-instant (:to subject))))]
                          (spend-tokens-table tokens)
                          (spend-wall-clock wall-clock)
                          [:div.meta "repeated or wasted"]
                          (spend-tokens-table waste-tokens)))))
          [:h3 "Operator (clutch-wide)"]
          (spend-tokens-table (:tokens operator))
          [:h3 "Unattributed"]
          (spend-tokens-table (:tokens unattributed))
          (when (seq runs)
            (list [:h3 "Trigger runs"]
                  (for [{:keys [project unit-of-work trigger tokens]} runs]
                    (list [:div.meta (str project " · " trigger " · unit " unit-of-work)]
                          (spend-tokens-table tokens)))))
          (for [{:keys [project ws tokens by-stage by-role by-job wall-clock waste]} workstreams]
            (list [:h3 (str project "/" ws)]
                  (spend-wall-clock wall-clock)
                  (spend-tokens-table tokens)
                  (spend-breakdown "By stage" by-stage)
                  (spend-breakdown "By role" by-role)
                  (spend-breakdown "By Job" by-job)
                  (when (seq waste)
                    (list [:h4 "Repeated or wasted"]
                          (for [{:keys [why job tokens running-ms]} waste]
                            (list [:div.meta (list (name why) " · " job " · running "
                                                   (spend-figure running-ms spend-duration))]
                                  (spend-tokens-table tokens)))))))
          [:h3 "Daily"]
          (if (empty? days)
            [:p.meta "No workstream or trigger-run spend in this window."]
            [:table
             [:tr [:th "day"] [:th "project"] [:th "running"] [:th "tokens"]]
             (for [{:keys [day project tokens running-ms]} days]
               [:tr [:td day] [:td project] [:td (spend-figure running-ms spend-duration)]
                [:td (spend-tokens-table tokens)]])])
          [:h3 (str "Conversations — " (count conversations))]
          [:table
           [:tr [:th "conversation"] [:th "owner"] [:th "tokens"]]
           (for [{:keys [conversation owner tokens]} conversations]
             [:tr [:td.mono conversation] [:td (spend-owner owner)] [:td (spend-tokens-table tokens)]])])))])))

(def ^:private spend-windows [[1 "1 day"] [7 "7 days"] [30 "30 days"]])

(defn ^{:malli/schema [:=> [:cat :map [:maybe :SpendModel]] :any]}
  spend-page
  "Where tokens and wall clock went, on its own page under Operations: the window and subject
   kept in the URL — `?days=n`, `?ws=<id>` — over the model's body. `ctx` carries the page's
   `:spend-query`, the query string its poll asks the fragment with."
  [ctx spend]
  (let [q (:spend-query ctx)]
    (shell
     (assoc ctx :active :operations :title "Spend")
     [:div.ops-col {:data-on-interval__duration.30s
                    (when-visible (str "@get('/_fragment/operations/spend" (when (seq q) (str "?" q)) "')"))}
      (ops-crumb "Spend")
      [:div.ops-head
       (for [[n label] spend-windows]
         (c/link-button {:href (str "/operations/spend?days=" n
                                    (when-let [w (:spend-ws ctx)] (str "&ws=" w)))}
                        label))]
      (h/raw (spend-fragment spend))])))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map]] :any]}
  recovery-page
  "Session recovery on its own page: what is being recovered, what needs a
   person, and the activity trail."
  [ctx recovery]
  (shell
   (assoc ctx :active :operations :title "Session recovery")
   ;; The poll asks for the feed page the reader is on, so reading an older page
   ;; does not snap back to the newest every five seconds.
   [:div.ops-col {:data-on-interval__duration.5s
                  (when-visible (str "@get('/_fragment/operations/recovery"
                       (when-let [pos (-> recovery :feed :from)]
                         (str "?feed=" (java.net.URLEncoder/encode (str pos) "UTF-8")))
                       "')"))}
    (ops-crumb "Session recovery")
    (h/raw (recovery-fragment recovery))]))

(defn- rq-base [project run-id]
  (str "/operations/review-queue/" (name project) "/" run-id))

(def ^:private rq-kind-label
  {:priority "priority" :brief "QA brief" :correct "correct" :follow-up "follow-up"
   ;; kinds only plans from before the Priority buckets carry, kept so the log renders them
   :rank "rank" :blocker "release blocker"
   :delete "delete" :fold "fold"
   :clear-rank "clear rank" :schema "schema" :view-sort "view sort"})

(defn- rq-item
  "One proposed write: what it does, the full text behind it folded under the
   summary, and — while the plan is being decided — the two answers. After the
   apply run reaches it, what happened instead of the buttons."
  [project run-id stage {:keys [n kind summary detail decision result]}]
  (let [post (fn [v] (str "@post('" (rq-base project run-id) "/items/" n "?verdict=" v "')"))]
    [:div {:class (str "rq-item" (when (= :skipped decision) " rq-skipped"))}
     [:div.prop-head
      [:span.meta (str "[" n "]")]
      [:span {:class (str "chip rq-k-" (name (or kind :other)))}
       (get rq-kind-label kind (some-> kind name))]
      [:span.rq-sum summary]
      (case decision
        :approved [:span.prop-verdict.v-approved "approved"]
        :skipped  [:span.prop-verdict.prop-disposed "skipped"]
        nil)
      (when-let [{:keys [outcome note]} result]
        [:span {:class (str "prop-verdict rq-o-" (name outcome))}
         (str (name outcome) (when note (str " — " note)))])]
     (when-not (str/blank? (str detail))
       ;; A signal rather than <details>: the 5s poll re-patches #review-queue, and
       ;; a native element's open state is DOM state the patch overwrites, so an
       ;; expanded brief snapped shut under the reader. __ifmissing keeps the
       ;; signal across patches; the text is hidden by CSS and revealed by class,
       ;; so a poll never flashes it open.
       (let [sig (str "rqOpen" n)]
         [:div.rq-detail {:data-signals__ifmissing (str "{" sig ": false}")}
          [:span.rq-toggle {"data-on:click" (str "$" sig " = !$" sig)}
           [:span {:data-show (str "!$" sig)} "show"]
           [:span {:data-show (str "$" sig)} "hide"]]
          ;; Line by line rather than pre-wrapped: a brief's line breaks are its
          ;; structure (sections, numbered steps), and the stylesheet keeps no
          ;; pre-wrap rule.
          [:div.rq-pre {:data-class (str "{'rq-shown': $" sig "}")}
           (for [l (str/split-lines (str detail))]
             [:div (if (str/blank? l) (h/raw "&nbsp;") l)])]]))
     (when (= :deciding stage)
       [:div.actions
        (c/button {:emphasis (if (not= :approved decision) :primary :default)
                   "data-on:click" (post "approved")} "Approve")
        (c/button {"data-on:click" (post "skipped")} "Skip")])]))

(defn- rq-ticket [project run-id stage {:keys [priority priority-was rank br title url lifecycle qa why items]}]
  [:div.prop
   [:div.prop-head
    [:span.rq-rank (cond (and priority (not= priority priority-was))
                         (str (or priority-was "no Priority") " → " priority)
                         priority priority
                         rank     (str "#" rank)
                         :else    "–")]
    [:a.prop-where {:href url :target "_blank"} br]
    [:span.rq-title title]
    (when lifecycle [:span.meta lifecycle])
    (when qa [:span {:class (str "prop-verdict rq-qa-" (name qa))} (str "QA: " (name qa))])]
   (when why [:p.rq-why why])
   (if (seq items)
     (for [it items] (rq-item project run-id stage it))
     [:p.meta "Nothing to change."])])

(defn- rq-stage-line [{:keys [stage started-at counts]} requested?]
  (cond
    requested?          "Requested — the daemon starts the run within a few seconds."
    (= :none stage)     "Never groomed."
    (= :planning stage) (str "Reading the queue and drafting a plan (started " (ago started-at) ").")
    (= :failed stage)   (str "The run that started " (ago started-at) " ended without a plan — see its session.")
    (= :deciding stage) (str (:items counts) " proposed writes · " (:approved counts) " approved · "
                             (:skipped counts) " skipped · " (:undecided counts) " undecided")
    (= :unfired stage)  "Apply was pressed but could not be queued."
    (= :applying stage) (str "Applying " (:approved counts) " approved writes · "
                             (:applied counts) " done so far"
                             (when (pos? (:failed counts)) (str " · " (:failed counts) " failed")))
    (= :applied stage)  (str (:applied counts) " applied · " (:failed counts) " failed · "
                             (:skipped counts) " skipped")))

(def ^:private rq-decider-label {:nightly "decided by nido" :person "decided by a person"})

(defn- local-minute
  "An ISO instant as `yyyy-MM-dd HH:mm` on this machine's clock — the clock the
   nightly grooming's `:at` is read on unless its source names a zone — or nil."
  [iso]
  (try (.format (.atZone (java.time.Instant/parse (str iso)) (java.time.ZoneId/systemDefault))
                (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm"))
       (catch Exception _ nil)))

(defn- rq-log-line
  "One grooming in the log: when, how it was started, who decided it, and what came of it."
  [{:keys [started-at nightly? decided-by stage counts]}]
  [:li
   [:b (or (local-minute started-at) "–")]
   (str " · " (if nightly? "nightly" "started from this page")
        " · " (get rq-decider-label decided-by "undecided")
        " · "
        (case stage
          :applied  (str (:applied counts) " applied · " (:failed counts) " failed · "
                         (:passed counts) " skipped")
          :applying (str "applying " (:approved counts) " writes")
          :unfired  "apply not queued"
          :deciding (if (zero? (:items counts)) "nothing to write" "plan awaiting a decision")
          :planning "planning"
          :failed   "ended without a plan"
          (some-> stage name)))])

(defn- rq-section
  "One project's grooming: where it stands, the levers that fit that stage, the
   queue by Priority bucket with each ticket's proposed writes, the flags, and the log
   of its recent groomings."
  [{:keys [project stage run-id tickets general flags counts nightly? decided-by log] :as q} requested?]
  (let [run-url   (str "/operations/review-queue/" (name project) "/run")
        idle?     (and (not requested?) (#{:none :failed :deciding :applied} stage))]
    [:div.rq-section
     [:div.ops-head
      [:strong (str "Review queue · " (name project))]
      [:span.meta (rq-stage-line q requested?)
       (when-let [l (get rq-decider-label decided-by)] (str " · " l))]]
     [:div.actions.rq-levers
      (when idle?
        (c/button {:emphasis (if (#{:none :applied :failed} stage) :primary :default)
                   "data-on:click" (str "@post('" run-url "')")}
                  (if (= :none stage) "Run grooming" "Run a fresh grooming")))
      (when (and (= :deciding stage) (pos? (:undecided counts)))
        (c/button {"data-on:click" (str "@post('" (rq-base project run-id) "/approve-all')")}
                  (str "Approve the " (:undecided counts) " undecided")))
      (when (and (= :deciding stage) (zero? (:undecided counts)) (pos? (:approved counts)))
        (c/button {:emphasis :primary "data-on:click" (str "@post('" (rq-base project run-id) "/apply')")}
                  (str "Apply " (:approved counts) " approved")))
      (when (= :unfired stage)
        (c/button {:emphasis :primary "data-on:click" (str "@post('" (rq-base project run-id) "/apply')")}
                  "Apply again"))]
     (when (and nightly? (#{:planning :deciding} stage) (not requested?))
       [:p.meta "Nightly grooming — nido approves every undecided write and applies the plan once it is done."])
     (when (and (= :deciding stage) (not requested?) (not nightly?))
       [:p.meta (if (pos? (:undecided counts))
                  "Approve or skip every item to apply. Nothing is written to Notion until you press Apply."
                  "Nothing is written to Notion until you press Apply.")])
     (when (= :unfired stage)
       [:p.meta "Your decisions are frozen, but the apply run was never queued. Apply again queues it with the same decisions."])
     (when (seq tickets)
       (list
        ;; Tickets arrive sorted by bucket, so a bucket is a run of them. A plan from
        ;; before the buckets has none, and keeps its ranked order list.
        (if (some :priority tickets)
          (for [grp (partition-by :priority tickets)]
            (list [:h3.rec-title (or (:priority (first grp)) "No Priority")]
                  (for [t grp] (rq-ticket project run-id stage t))))
          (list
           [:h3.rec-title "Order"]
           [:ol.rq-order
            (for [{:keys [br title why]} tickets]
              [:li [:b br] " " title (when why [:span.meta (str " — " why)])])]
           [:h3.rec-title "Tickets"]
           (for [t tickets] (rq-ticket project run-id stage t))))))
     (when (seq general)
       (list [:h3.rec-title "Across the queue"]
             [:div.prop (for [it general] (rq-item project run-id stage it))]))
     (when (seq flags)
       (list [:h3.rec-title "Flags — for a person, not acted on"]
             [:ul.rq-flags (for [f flags] [:li f])]))
     (when (seq log)
       (list [:h3.rec-title "Log"]
             [:ul.rq-log (for [e log] (rq-log-line e))]))]))

(defn ^{:malli/schema [:=> [:cat [:maybe [:vector :map]] [:set :any]] :string]}
  review-queue-fragment
  "The review-queue page's body, patched under #review-queue by its poll.
   `requested` is the projects whose run was asked for and has not appeared yet —
   so the button is not offered twice for one click. `queues` nil means they
   could not be read, said rather than rendered as a queue with nothing in it."
  [queues requested]
  (str
   (h/html
    [:div {:id "review-queue"}
     (cond
       (nil? queues)   [:p.ops-empty "The review queue could not be read — see the dashboard log."]
       (empty? queues) [:p.ops-empty "No project declares the :review-queue trigger."]
       :else           (for [q queues] (rq-section q (contains? requested (:project q)))))])))

(defn ^{:malli/schema [:=> [:cat :map [:maybe [:vector :map]] [:set :any]] :any]}
  review-queue-page
  "The review-queue grooming: run it, go through what it proposes ticket by
   ticket, approve or skip each write, and apply what was approved."
  [ctx queues requested]
  (shell
   (assoc ctx :active :operations :title "Review queue")
   [:div.ops-col {:data-on-interval__duration.5s (when-visible "@get('/_fragment/operations/review-queue')")}
    (ops-crumb "Review queue")
    (h/raw (review-queue-fragment queues requested))]))

(defn ^{:malli/schema [:=> [:cat :map :any] :any]}
  proposal-result-fragment
  "What a decision click patches back. The row is replaced by the same card, now
   carrying its decision — or, when the ledger moved under the reader, by the
   refusal saying so, because a decision made against a page that has moved is
   not a decision about what is there now."
  [result proposals]
  (if (= :stale (:decision result))
    (str (h/html [:div {:id "operations"}
                  [:div.card
                   [:strong "The page moved."]
                   [:p.meta (str "This workstream's ledger is now at entry " (:latest result)
                                 ". Nothing was recorded — the next poll shows what is there now.")]]])
         (operations-fragment proposals))
    (operations-fragment proposals)))

(defn ^{:malli/schema [:=> [:cat] :any]}
  not-found-page []
  (shell {:title "404"} [:h1 "Not found"]))

;; ---------------------------------------------------------------------------
;; Drains — an index of drains, and a page per drain (nido.coordinator.view.drains)
;;
;; The index is one row per open drain, each linking to the drain's own page. A drain's page opens
;; with its header — what the drain is for, its phase steps and who owes its next move — then its
;; tabs, each named by the URL (?tab=), so the five-second poll re-renders the tab it is on and
;; never another. Every fold, filter, selection, confirm and typed reason inside the polled
;; fragment lives in a page signal seeded on the chrome outside it, only when missing, so the
;; poll's morph never shuts or erases what the person has open. Everything here is read from the
;; one drain value and stored nowhere.

(defn- drains-scope-query
  "The query that keeps a drains-index request under the scope the page was rendered for — the
   poll and the start, so a response never renders another scope's drains."
  [scope]
  (if (and scope (not= "all" scope)) (str "?scope=" scope) ""))

(def ^:private drain-tabs
  "A drain page's tabs, in order, each with its words."
  [[:overview "Overview"] [:coverage "Coverage"] [:recipe "Recipe"] [:activity "Activity"]])

(defn- drain-href [{:keys [project ws-id]} tab]
  (str "/structure/drains/" project "/" ws-id (when tab (str "?tab=" (name tab)))))

(defn- drain-act-url
  "Where an act on drain `d` posts from tab `tab`: answered with that tab's fragment."
  [{:keys [project ws-id]} tab act & [arg]]
  (str "/drains/" project "/" ws-id "/" act (when arg (str "/" arg)) "?tab=" (name tab)))

(defn- sig
  "A page signal's name for `parts`: letters, digits and underscores only."
  [& parts]
  (str/replace (str/join "_" (map str parts)) #"[^A-Za-z0-9_]" "_"))

(defn- js-str
  "`s` as a single-quoted JavaScript string literal, for a data-* expression."
  [s]
  (str "'" (str/replace (str s) #"['\\\\]" "") "'"))

(defn- post [url] (str "@post('" url "')"))

(defn- established-by [{:keys [project]} {:keys [ws-id commit]}]
  (cond
    ws-id  (list "workstream " [:a.mono {:href (ws-page-href project ws-id)} ws-id])
    commit (list "commit " [:span.mono commit])
    :else  "nothing recorded"))

(defn- exempt-words
  "The exempt figure: the count, or the words saying the reading reported none — never zero."
  [x]
  (if (= :not-reported x) "exemptions not reported" (str x)))

;; ── the index ──────────────────────────────────────────────────────────────

(defn- index-row [{:keys [charter progress readings version slices needs] :as d}]
  (let [current (filterv #(= version (:recipe %)) readings)
        flying  (count (remove #(#{:landed :closed} (:column %)) slices))]
    [:tr.drain-row
     [:td [:a {:href (drain-href d nil)} (:exit charter)]
      [:div.meta (str (:project d) " · " (:ws-id d))]]
     [:td (if progress
            (list (c/meter {:value (if (pos? (:start progress)) (/ (:drained progress) (:start progress)) 1)
                            :aria-label "drained of the start"})
                  [:div.meta (str (:drained progress) " of " (:start progress) " drained · "
                                  (:remaining progress) " remaining")])
            [:span.meta "no census under its recipe"])]
     [:td (c/sparkline {:values (mapv :remaining current) :label "census under the current recipe"})]
     [:td (str flying) [:div.meta "in flight"]]
     [:td (exempt-words (or (:exempt progress) :not-reported)) [:div.meta "exempt"]]
     [:td (when (seq needs) (list (state/owner-tag :person) " " (str (count needs))))
      (when (:rose? progress)
        [:div.meta.meta-failed (str "rose " (:since-previous progress) " since the last reading")])]]))

(defn ^{:malli/schema [:=> [:cat [:vector :map] [:? [:maybe :string]] [:? [:maybe :string]]] :string]}
  drains-fragment
  "The drains index, patched by the poll: one row per open drain — its exit criterion, its
   progress as a meter of drained out of its start, its census as a sparkline, its slices in
   flight, its exempt figure and how many decisions it owes the person — each linking to the
   drain's own page; a project whose drains could not be read, with why; and what an act was
   refused for. `scope` is the scope the index was requested under."
  [drains & [notice _scope]]
  (let [{bad true ok false} (group-by #(contains? % :unreadable) drains)]
    (str
     (h/html
      [:div {:id "drains"}
       (when notice [:p.meta.meta-failed notice])
       (for [{:keys [project unreadable]} bad]
         [:p.meta.meta-failed (str project "'s drains could not be read: " unreadable)])
       (if (empty? ok)
         [:p.ops-empty "No drain is open. Start one below once a pattern is established."]
         [:table.drain-index
          [:thead [:tr [:th "drain"] [:th "progress"] [:th "census"] [:th "slices"] [:th "exempt"] [:th "needs you"]]]
          [:tbody (map index-row ok)]])]))))

(defn- drain-start-form
  "The person's start of a drain: the project (fixed by the scope when it names one), the exit
   criterion, and what established the pattern — one choice between a workstream, chosen among
   the Establish workstreams in `established` that concluded their pattern established, and a
   landed commit, with the field for the chosen one. Posts to /drains/start, which routes through
   lane-drain's start. Folded below the drains while any is open, open when none is."
  [{:keys [scope projects]} open? established]
  (let [scoped? (and scope (not= "all" scope))]
    [:details.drain-start (when open? {:open true})
     [:summary "Start a drain"]
     (c/form-section
      "What the drain rolls out"
      (if scoped?
        [:p.meta (str "in " scope)]
        (c/labelled "Project"
                    (c/select {"data-bind" "drain_project"} (cons ["" "project…"] projects))))
      (c/labelled "Exit criterion"
                  (c/text-input {"data-bind" "drain_exit"
                                 :placeholder "what is true when the drain is done"}))
      (c/labelled "Established by"
                  (c/select {"data-bind" "drain_source"}
                            [["ws" "a workstream"] ["commit" "a landed commit"]]))
      [:div {"data-show" "$drain_source !== 'commit'"}
       (if (seq established)
         (c/labelled "Established by the Establish workstream"
                     (c/select {"data-bind" "drain_established_ws"}
                               (cons ["" "workstream…"]
                                     (for [{:keys [ws-id candidate]} established]
                                       [ws-id (str candidate " — " ws-id)]))))
         [:p.meta "No Establish workstream of this project concluded its pattern established yet."])]
      [:div {"data-show" "$drain_source === 'commit'"}
       (c/labelled "Landed commit"
                   (c/text-input {"data-bind" "drain_established_commit" :placeholder "rev"}))]
      [:div (c/button {"data-on:click" (str "@post('/drains/start" (drains-scope-query scope) "')")}
                      "Start the drain")])]))

(defn ^{:malli/schema [:=> [:cat :map [:vector :map] [:vector :map]] :any]}
  drains-page
  "The Structure slice's Drain tab: every open drain of the focused project, one row each linking
   to its page — with the start of a drain below them, folded while any is open, whose workstream
   source is a choice among `established`, the focused project's Establish workstreams that
   concluded their pattern established."
  [ctx drains established]
  (shell
   (assoc ctx :active :structure :title "Drains")
   (structure-tabs (:scope ctx) :drains)
   [:div.ops-col {:data-on-interval__duration.5s (when-visible (str "@get('/_fragment/drains"
                                                                     (drains-scope-query (:scope ctx))
                                                                     "')"))}
    [:h1 "Drains"]
    (h/raw (drains-fragment drains nil (:scope ctx)))
    (drain-start-form ctx (empty? (remove :unreadable drains)) established)]))

;; ── the Establish tab ───────────────────────────────────────────────────────

(defn- establish-scope-query [scope]
  (if (and scope (not= "all" scope)) (str "?scope=" (java.net.URLEncoder/encode (str scope) "UTF-8")) ""))

(defn- establish-reason-signal
  "The signal a rejection's reason is typed into, for proposal `n` of workstream `ws-id`."
  [ws-id n]
  (sig "esReason" ws-id n))

(defn- establish-act-url [{:keys [project ws-id]} act n scope]
  (str "/establish/" project "/" ws-id "/" act "/" n (establish-scope-query scope)))

(defn- outcome-block
  "A proposed or concluded outcome, as the person reads it to decide."
  [{:keys [outcome counterexample pattern edge-cases leverages counter]}]
  (if (= :invalidated outcome)
    [:div.establish-outcome
     [:p [:strong "Invalidated. "] "Counterexample: " counterexample]]
    [:div.establish-outcome
     [:p [:strong "Established. "] pattern]
     [:div.meta "Edge cases"]
     [:ul (for [e edge-cases] [:li e])]
     [:p.meta "Leverages: "
      (let [{:keys [own-landing? commits]} leverages]
        (str/join ", " (cond-> []
                         own-landing? (conj "this workstream's own landing")
                         (seq commits) (conj (str "commits " (str/join ", " commits)))
                         (and (not own-landing?) (empty? commits)) (conj "nothing new"))))]
     [:p.meta "Census counter: " [:span.mono (:command counter)]]]))

(defn- establish-row [scope {:keys [project ws-id candidate state pending conclusion] :as e}]
  [:div.establish-row
   [:div.establish-row-head
    [:a {:href (ws-page-href project ws-id)} candidate]
    " " (state/establish-state-tag state)
    [:div.meta ws-id]]
   (when pending
     (let [n (:seq pending)
           r (establish-reason-signal ws-id n)]
       [:div.establish-decide {:data-signals__ifmissing (str "{\"" r "\": \"\"}")}
        [:h3.drain-section-h (str "Proposal #" n)]
        (outcome-block (:proposal pending))
        [:div.establish-acts
         (c/button {:emphasis :primary
                    "data-on:click" (post (establish-act-url e "confirm" n scope))}
                   "Confirm")
         (c/textarea {"data-bind" r :rows "2" :placeholder "why you reject it"})
         (c/button {"data-on:click" (post (establish-act-url e "reject" n scope))
                    "data-attr:disabled" (str "!$" r " || !$" r ".trim()")}
                   "Reject with this reason")]]))
   (when conclusion
     (list (outcome-block (:proposal conclusion))
           (when (= :established state)
             (c/link-button {:href (str "/structure/drains" (establish-scope-query scope))}
                            "Start a drain from it"))))])

(defn ^{:malli/schema [:=> [:cat [:vector :map] [:? [:maybe :string]] [:? [:maybe :string]]] :string]}
  establish-fragment
  "The Establish tab's list, patched by the poll: one row per Establish workstream of the focused
   project — its candidate pattern, its state as a chip, linking to its workstream — and, on a row
   whose proposal awaits the person, the proposal (the counterexample, or the pattern, edge cases,
   leveraged commits and counter) with Confirm and Reject with a reason; on an established row, the
   start of a drain from it. And what an act was refused for. `scope` is the scope the list was
   requested under."
  [establishes & [notice scope]]
  (let [{bad true ok false} (group-by #(contains? % :unreadable) establishes)]
    (str
     (h/html
      [:div {:id "establishes"}
       (when notice [:p.meta.meta-failed notice])
       (for [{:keys [project unreadable]} bad]
         [:p.meta.meta-failed (str project "'s Establish workstreams could not be read: " unreadable)])
       (if (empty? ok)
         [:p.ops-empty "No pattern is being stress-tested. Start one below."]
         (map #(establish-row scope %) ok))]))))

(defn ^{:malli/schema [:=> [:cat :map [:vector :map]] :any]}
  establish-page
  "The Structure slice's Establish tab: the Establish list, and the start of an Establish
   workstream on a candidate pattern."
  [ctx establishes]
  (let [scope (:scope ctx)]
    (shell
     (assoc ctx :active :structure :title "Establish")
     (structure-tabs scope :establish)
     [:div.ops-col {:data-signals__ifmissing "{\"establish_candidate\": \"\"}"
                    :data-on-interval__duration.5s
                    (when-visible (str "@get('/_fragment/establish" (establish-scope-query scope) "')"))}
      [:h1 "Establish"]
      [:p.meta "Each row is a session stress-testing a candidate pattern until it is invalidated or "
       "established. Its session proposes the outcome; you confirm or reject it here."]
      (h/raw (establish-fragment establishes nil scope))
      (c/form-section
       "Stress-test a candidate pattern"
       (c/labelled "Candidate pattern"
                   (c/textarea {"data-bind" "establish_candidate" :rows "3"
                                :placeholder "the way of structuring the code you want tested"}))
       [:div (c/button {:emphasis :primary
                        "data-on:click" (str "@post('/establish/start" (establish-scope-query scope) "')")
                        "data-attr:disabled" "!$establish_candidate || !$establish_candidate.trim()"}
                       "Start an Establish session")])])))

;; ── a recipe diff ───────────────────────────────────────────────────────────

(def ^:private recipe-field-label
  {:steps "steps" :ready-gates "ready gates" :standing-orders "standing orders"
   :plan-template "plan template" :counter "census counter"})

(def ^:private diff-mark
  {:add ["rd-add" "+" "added"] :del ["rd-del" "−" "removed"] :same ["rd-same" " " "unchanged"]})

(defn- diff-block
  "A recipe diff as view-drains reads it — [field lines] — line by line, each line marked."
  [diff]
  [:div.recipe-diff
   (for [[k lines] diff]
     [:div.rd-field
      [:div.rd-field-h (get recipe-field-label k (name k))]
      (if (empty? lines)
        [:p.meta "empty in both"]
        [:ol.rd-lines
         (for [[mark line] lines
               :let [[cls sign words] (diff-mark mark)]]
           [:li {:class cls :title words} [:span.rd-sign sign] line])])])])

(defn- diff-counts-line [counts]
  (str/join " · " (for [[k {:keys [add del]}] counts :when (pos? (+ add del))]
                    (str (get recipe-field-label k (name k)) " +" add " −" del))))

;; ── the header ─────────────────────────────────────────────────────────────

(defn- slice-doing
  "What runs on a slice or the drain, from what the work plane handed the view."
  [o]
  (when o
    (list (state/state-mark (select-keys o [:live :stuck]) (:doing o))
          (when-let [w (wsv/doing-label (:doing o))] (list " " [:span.meta w])))))

(defn- mode-words
  "Drain mode `m` (record-drain's `autonomy`) as the header says it."
  [{:keys [mode version lapsed-from]}]
  (cond
    (= :autonomous mode) (str "autonomous under recipe v" version " — nido lands each cleared slice and closes the drain")
    lapsed-from          (str "supervised — autonomy under recipe v" lapsed-from " lapsed when a newer recipe was approved")
    :else                "supervised — landing a slice and closing the drain are yours"))

(defn- mode-line
  "The drain's mode, on every tab, with the switch the person may make: Run autonomously on a
   supervised drain with a recipe version, Return to supervised on an autonomous one."
  [{:keys [mode version closed?] :as d} tab]
  [:p.drain-mode "Mode: " (mode-words mode) " "
   (when-not closed?
     (cond
       (= :autonomous (:mode mode))
       (c/quiet-button {"data-on:click" (post (drain-act-url d tab "mode" "supervised"))} "Return to supervised")
       version
       (c/quiet-button {"data-on:click" (post (drain-act-url d tab "mode" "autonomous"))} "Run autonomously")))])

(defn- drain-header [{:keys [charter version steps next] :as d} tab]
  [:header.drain-head
   [:h1 (:exit charter)]
   [:p.meta
    (str (:project d) " · " (:ws-id d)) " · established by " (established-by d (:established-by charter))
    (when (:at charter) (str " · chartered " (ago (:at charter))))
    " · " (if version
            [:a {:href (drain-href d :recipe)} (str "recipe v" version)]
            "no recipe yet")]
   (c/steps {:class "drain-steps"} (state/drain-phase-steps (:current steps)))
   (mode-line d tab)
   [:p.drain-next "Next move: " (state/owner-tag (:owner next)) " " (:why next)
    (for [s (:slices next)]
      (list " · " [:a.mono {:href (ws-page-href (:project d) (:ws-id s))} (:ws-id s)] " "
            (state/slice-state-tag (:column s)) " " (slice-doing (:doing s))))]
   (c/tabs {:class "drain-tabs"}
           (for [[k words] drain-tabs] {:label words :href (drain-href d k) :current? (= k tab)}))])

;; ── Overview: needs you ────────────────────────────────────────────────────

(defn- reject-controls
  "Reject with a reason: the reason is typed into a signal held outside the polled fragment."
  [d tab n]
  (let [s (sig "drReason" n)]
    [:div.drain-reject
     (c/textarea {"data-bind" s :rows "2" :placeholder "why you reject it"})
     (c/button {"data-on:click" (post (drain-act-url d tab "reject" n))
                "data-attr:disabled" (str "!$" s " || !$" s ".trim()")}
               "Reject with this reason")]))

(defn- drain-proposal-card [d tab {n :seq :keys [reason at counts diff]}]
  (let [open (sig "drDiff" n)]
    [:div.drain-need
     [:h3.drain-section-h (str "Recipe proposal #" n)]
     [:p reason]
     [:p.meta (str "proposed " (ago at)) (when (seq counts) (str " · " (diff-counts-line counts)))]
     (c/quiet-button {"data-on:click" (str "$" open " = !$" open) "data-attr:aria-pressed" (str "$" open)}
                     "Full diff")
     [:div {"data-show" (str "$" open)} (diff-block diff)]
     [:div.drain-acts
      (c/button {:emphasis :primary "data-on:click" (post (drain-act-url d tab "approve" n))} "Approve")]
     (reject-controls d tab n)]))

(defn- review-words [{:keys [status findings-remaining remaining-parked passed?]}]
  (if status
    (str (name status) (if passed? " — passed" " — not passed") " · "
         findings-remaining " finding" (when (not= 1 findings-remaining) "s") " remaining · "
         remaining-parked " parked")
    "no review under its recipe version yet"))

(defn- checks-block
  "The three checks land! makes, and the ready gates as one list under the review's one verdict —
   no pass or fail shown per gate."
  [{:keys [rests-landed? review cleared? gates]} version]
  [:div.drain-checks
   [:ul.drain-list
    [:li (str "every plan it rests on landed: " (if rests-landed? "yes" "no"))]
    [:li (str "its newest review under recipe v" version ": " (review-words review))]
    [:li (str "the coordinator's clearance: " (if cleared? "given" "not given"))]]
   (when (seq gates)
     (list [:div.meta (str "Ready gates, judged together by that review — "
                           (if (:passed? review) "passed" "not passed") ":")]
           [:ul.drain-list (for [g gates] [:li g])]))])

(defn- pr-line [pr]
  (if pr [:a {:href pr} pr] [:span.meta "no PR recorded"]))

(defn- disposition-words [{:keys [to plan]}]
  (case to
    :follow-up (str "to a follow-up slice, plan #" plan)
    :closing   "to the closing residue slice"
    (if to (name to) "no disposition yet")))

(defn- land-card [d tab {:keys [ws-id checks sites pr residue]}]
  (let [s (first (filter #(= ws-id (:ws-id %)) (:slices d)))]
    [:div.drain-need
     [:h3.drain-section-h "Land " [:a.mono {:href (ws-page-href (:project d) ws-id)} ws-id]]
     (checks-block checks (:version s))
     [:p "Sites: " (str/join ", " sites)]
     [:p "PR: " (pr-line pr)]
     (when (seq residue)
       [:div [:div.meta "The residue its clearance leaves:"]
        [:ul.drain-list (for [r residue] [:li [:span.mono (:site r)] " — " (disposition-words (:disposition r))])]])
     [:div.drain-acts
      (c/button {:emphasis :primary "data-on:click" (post (drain-act-url d tab "land" ws-id))} "Land")]]))

(defn- escalation-card [d {:keys [ws-id questions]}]
  [:div.drain-need
   [:h3.drain-section-h "Escalation on " [:a.mono {:href (ws-page-href (:project d) ws-id)} ws-id]]
   (for [{:keys [question context recommendation options]} questions]
     (list
      (for [c context] [:p.meta c])
      [:p question]
      (when recommendation [:p.meta (str "Recommended: " recommendation)])
      (when (seq options)
        [:ul.drain-list
         (for [o options]
           [:li (:label o) (when (:recommended? o) " (recommended)")
            (when (:summary o) [:span (str " — " (:summary o))])
            (when (:consequence o) [:span.meta (str " — " (:consequence o))])])])))
   [:div.drain-acts (c/link-button {:emphasis :primary :href (ws-page-href (:project d) ws-id)} "Answer")]])

(defn- close-card [d tab {:keys [census residue]}]
  [:div.drain-need
   [:h3.drain-section-h "Close the drain"]
   [:p (str "The census reads " (:remaining census) " (reading #" (:seq census) ", " (ago (:at census)) ").")]
   (if (seq residue)
     [:div [:div.meta "Residue no landed slice covers yet — the close is refused until it is:"]
      [:ul.drain-list (for [r residue] [:li [:span.mono (:site r)] " — " (disposition-words (:disposition r))])]]
     [:p.meta "Every residue item is covered by a landed slice."])
   [:div.drain-acts
    (c/button {:emphasis :primary "data-on:click" (post (drain-act-url d tab "close"))} "Close the drain")]])

(defn- autonomy-card [d tab {:keys [lapsed-from version]}]
  [:div.drain-need
   [:h3.drain-section-h "Run autonomously again?"]
   [:p (str "You trusted recipe v" lapsed-from " to land its slices and close the drain. Recipe v" version
            " was approved since, so the drain is supervised until you trust it too.")]
   [:div.drain-acts
    (c/button {:emphasis :primary "data-on:click" (post (drain-act-url d tab "mode" "autonomous"))}
              "Run autonomously")
    (c/button {"data-on:click" (post (drain-act-url d tab "mode" "supervised"))} "Stay supervised")]])

(defn- drain-needs-section [d tab]
  (let [needs (:needs d)]
    (if (seq needs)
      [:section.drain-section
       [:h2 "Needs you"]
       (for [n needs]
         (case (:kind n)
           :escalation (escalation-card d n)
           :proposal   (drain-proposal-card d tab n)
           :land       (land-card d tab n)
           :close      (close-card d tab n)
           :autonomy   (autonomy-card d tab n)))]
      [:section.drain-section
       [:p.meta "Nothing waits on you. " (state/owner-tag (get-in d [:next :owner])) " " (get-in d [:next :why])]])))

;; ── Overview: progress ─────────────────────────────────────────────────────

(defn- epoch [iso] (try (.toEpochMilli (java.time.Instant/parse iso)) (catch Exception _ nil)))

(defn- burndown [{:keys [readings marks]}]
  (let [rs     (filter #(epoch (:at %)) readings)
        series (for [xs (partition-by :recipe rs)]
                 {:label (str "recipe v" (:recipe (first xs)))
                  :points (mapv (fn [r] [(epoch (:at r)) (:remaining r)]) xs)})
        timed  (filter #(epoch (:at %)) marks)]
    (c/chart {:class "drain-burndown"
              :label "census readings, remaining per recipe version, with exempt sites"
              :series (vec series)
              :marks (mapv (fn [m] {:x (epoch (:at m))
                                    :label (if (= :landing (:kind m))
                                             (str (:ws-id m) " landed")
                                             (str "recipe v" (:seq m) " approved"))})
                           timed)
              :second {:label "exempt sites"
                       :points (mapv (fn [r] [(epoch (:at r)) (:exempt r)]) rs)}})))

(defn- poll-words [{:keys [at outcome]}]
  (when at
    (str "last checked " (ago at) " — "
         (cond (:census outcome)    "a new reading"
               (:unchanged outcome) "unchanged"
               (:failed outcome)    (str "failed (" (name (:failed outcome)) ")"
                                         (when-let [x (:detail outcome)] (str ": " x)))
               :else                "no outcome"))))

(defn- take-words [{:keys [running? started-at outcome at]}]
  (cond
    running? (str "taking the census now — started " (ago started-at))
    outcome  (str "your take " (ago at) ": "
                  (cond (:census outcome)    (str "a new reading, #" (:census outcome))
                        (:unchanged outcome) "unchanged"
                        :else                (str "failed (" (some-> (:failed outcome) name) ")"
                                                  (when-let [x (:detail outcome)] (str ": " x)))))))

(defn- progress-section [{:keys [progress start census poll take] :as d} tab]
  [:section.drain-section
   [:h2 "Progress"]
   (if-not progress
     [:p.meta "No census under the current recipe yet."]
     (list
      [:div.drain-stats
       (c/stat {:value (:remaining progress) :label "remaining"
                :changes [{:delta (:since-previous progress) :label "since the last reading"}
                          {:delta (:since-start progress) :label "since the start"}]})
       (c/stat {:value (:drained progress) :label "drained" :good :up})
       (c/stat {:value (:in-flight progress) :label "in flight"})
       (c/stat {:value (:untouched progress) :label "untouched"})
       (c/stat {:value (exempt-words (:exempt progress)) :label "exempt"})]
      (when (:rose? progress)
        [:p.meta.meta-failed (str "The count rose " (:since-previous progress)
                                  " since the reading before, under the same recipe.")])
      [:p.meta (str "Measured from reading #" (:seq start) ", " (:remaining start) " remaining, taken "
                    (ago (:at start)) ". Reads " (:remaining census) " since " (ago (:at census)) ".")]))
   [:p.meta (or (poll-words poll) "the source has not polled this drain yet")]
   [:div.drain-acts
    (c/button {"data-on:click" (post (drain-act-url d tab "census"))
               "data-attr:disabled" (str (boolean (:running? take)))}
              "Take census now")
    (when take [:span.meta (str " " (take-words take))])]
   (when (seq (:readings d)) (burndown d))])

;; ── Overview: the slices board ─────────────────────────────────────────────

(def ^:private board-columns
  [:building :in-review :ready-to-clear :awaiting-land :landing :landed :closed])

(defn- override-menu
  "Land on a slice not cleared that slice-unlandable admits: an override inside a menu, behind a
   confirm naming the coordinator's clearance as the check not passed."
  [d tab ws-id]
  (let [m (sig "drMenu" ws-id) k (sig "drConfirm" ws-id)]
    [:div.drain-override
     (c/quiet-button {"data-on:click" (str "$" m " = !$" m) "data-attr:aria-pressed" (str "$" m)} "More ▾")
     [:div {"data-show" (str "$" m " && !$" k)}
      (c/quiet-button {"data-on:click" (str "$" k " = true")} "Land without the coordinator's clearance…")]
     [:div.drain-confirm {"data-show" (str "$" k)}
      [:p (str "The coordinator's clearance has not passed for " ws-id ". Land it anyway, as your override?")]
      (c/button {:emphasis :danger "data-on:click" (str "$" k " = false; $" m " = false; "
                                                        (post (drain-act-url d tab "land" ws-id)))}
                "Land anyway")
      " "
      (c/button {"data-on:click" (str "$" k " = false")} "Cancel")]]))

(defn- land-control
  "What the board offers on slice `s` for its landing: nothing once it is landed, closed or
   landing; the reason slice-unlandable refuses it; else Land — primary when cleared, the override
   menu otherwise — with the checks land! makes beside it."
  [d tab {:keys [ws-id column unlandable cleared? checks version]}]
  (cond
    (#{:landed :closed :landing} column) nil
    unlandable                           [:span.meta (:message unlandable)]
    :else
    (list (checks-block checks version)
          (if cleared?
            (c/button {:emphasis :primary "data-on:click" (post (drain-act-url d tab "land" ws-id))} "Land")
            (override-menu d tab ws-id)))))

(defn- slices-board [d tab]
  (let [by (group-by :column (:slices d))
        planned (filter #(= :open (:state %)) (:plans d))]
    [:section.drain-section
     [:h2 "Slices"]
     (if (and (empty? (:slices d)) (empty? planned))
       [:p.meta "No slice planned or started yet."]
       [:table.drain-board
        [:thead [:tr [:th "slice"] [:th "column"] [:th "sites"] [:th "doing"] [:th "PR"] [:th ""]]]
        [:tbody
         (for [p planned]
           [:tr [:td.mono (str "plan #" (:seq p))] [:td [:span.meta "planned"]]
            [:td (str/join ", " (:sites p))]
            [:td (when (= (:seq p) (get-in d [:next-start :seq])) [:span.meta "nido starts it next"])]
            [:td] [:td]])
         (for [col board-columns, s (get by col)]
           [:tr
            [:td.mono [:a {:href (ws-page-href (:project d) (:ws-id s))} (:ws-id s)]
             [:div.meta (str "plan #" (:plan s) (when (pos? (:misfits s)) (str " · " (:misfits s) " open misfit"
                                                                              (when (< 1 (:misfits s)) "s"))))]]
            [:td (state/slice-state-tag (:column s))]
            [:td (str/join ", " (:sites s))]
            [:td (slice-doing (:doing s))]
            [:td (when-not (#{:closed} (:column s)) (pr-line (:pr s)))]
            [:td (land-control d tab s)]])]])]))

(defn- misfits-and-residue [{:keys [misfits residue]}]
  (when (or (seq misfits) (seq residue))
    [:section.drain-section
     [:h2 "Misfits and residue"]
     [:table.drain-mr
      [:thead [:tr [:th "site"] [:th "slice"] [:th "what"] [:th "note"] [:th "answer or disposition"] [:th "open"]]]
      [:tbody
       (for [m misfits]
         [:tr [:td.mono (:site m)] [:td.mono (:slice m)] [:td "misfit"] [:td (:note m)]
          [:td (if-let [a (:answer m)] (str (name (:as a)) (when-let [x (or (:site a) (:asks a) (:proposal a))] (str " — " x)))
                       "not yet answered")]
          [:td (if (:answer m) "no" "yes")]])
       (for [r residue]
         [:tr [:td.mono (:site r)] [:td.mono (or (:slice r) "")] [:td "residue"] [:td ""]
          [:td (disposition-words (:disposition r))]
          [:td (if (:open? r) "yes" "no — a landed slice covers it")]])]]]))

(defn- overview-tab [d tab]
  (list (drain-needs-section d tab) (progress-section d tab) (slices-board d tab) (misfits-and-residue d)))

;; ── Coverage ───────────────────────────────────────────────────────────────

(def ^:private site-statuses [:untouched :planned :in-slice :landed :residue :exempt])

(defn- site-visible
  "The expression a site of `status` named `site` is shown under: the status filter and the text."
  [status site]
  (str "($drFilter === '' || $drFilter === '" (name status) "') && "
       "($drText === '' || " (js-str (str/lower-case site)) ".includes($drText.toLowerCase()))"))

(defn- site-detail [d {:keys [site status why by n]}]
  [:div.drain-site-detail {"data-show" (str "$drSel === " (js-str site))}
   [:h3.drain-section-h site " " (state/site-state-tag status)]
   [:p.meta (str n " counted in the newest reading")]
   (when why [:p (str "Exempt: " why)])
   (when (seq (:plans by)) [:p "Plans naming it: " (str/join ", " (map #(str "#" %) (:plans by)))])
   (when (seq (:slices by))
     [:p "Slices planning it: " (interpose ", " (for [s (:slices by)] [:a.mono {:href (ws-page-href (:project d) s)} s]))])
   (when (seq (:residue by)) [:p "Residue items: " (str/join ", " (map #(str "#" %) (:residue by)))])])

(defn- coverage-tab
  "Sites by area. An area shows while any of its sites passes the filters, and opens while a
   filter is set, so a filter shows the sites it matches without a click per area."
  [d]
  (let [{:keys [tally sites]} d
        areas (sort-by key (group-by :area sites))]
    [:section.drain-section
     [:h2 "Coverage"]
     [:p.drain-tally
      (for [st site-statuses]
        (list (state/site-state-tag st) " "
              (if (and (= :exempt st) (= :not-reported (:exempt tally)))
                "exemptions not reported"
                (str (get tally st 0)))
              "  "))
      [:span.meta (str " · " (:total tally) " sites")]]
     [:div.drain-filters
      (c/labelled "Status" (c/select {"data-bind" "drFilter"}
                                     (cons ["" "every status"] (for [st site-statuses] [(name st) (name st)]))))
      (c/labelled "Site" (c/text-input {"data-bind" "drText" :placeholder "filter by name"}))]
     (if (empty? sites)
       [:p.meta "No site known yet: no reading, plan or residue names one."]
       [:div.drain-areas
        (for [[a xs] areas
              :let [f (sig "drArea" a) counts (frequencies (map :status xs))]]
          [:div.drain-area {"data-show" (str/join " || " (for [{:keys [site status]} xs]
                                                           (str "(" (site-visible status site) ")")))}
           (c/quiet-button {"data-on:click" (str "$" f " = !$" f) "data-attr:aria-pressed" (str "$" f)}
                           [:span.mono a] " "
                           (for [st site-statuses :when (counts st)]
                             (list (state/site-state-tag st) " " (str (counts st)) " ")))
           [:ul.drain-sites {"data-show" (str "$" f " || $drFilter !== '' || $drText !== ''")}
            (for [{:keys [site status n] :as x} (sort-by :site xs)]
              [:li {"data-show" (site-visible status site)}
               (c/quiet-button {"data-on:click" (str "$drSel = " (js-str site))} [:span.mono site])
               " " (state/site-state-tag status) " " [:span.meta (str n)]
               (when (= :exempt status) [:span.meta (str " — " (:why x))])])]])])
     (for [s sites] (site-detail d s))]))

;; ── Recipe ─────────────────────────────────────────────────────────────────

(defn- recipe-document [{:keys [recipe version]}]
  (if-not recipe
    [:p.meta "No recipe is approved yet."]
    [:div.drain-recipe
     [:h3.drain-section-h (str "Recipe v" version)]
     [:div.meta "Steps"]
     [:ol (for [s (:steps recipe)] [:li s])]
     [:div.meta "Ready gates"]
     [:ul.drain-gates (for [g (:ready-gates recipe)] [:li (str "☐ " g)])]
     [:div.meta "Standing orders"]
     (if (seq (:standing-orders recipe))
       [:ul.drain-list (for [o (:standing-orders recipe)] [:li o])]
       [:p.meta "none"])
     (c/quiet-button {"data-on:click" "$drCounter = !$drCounter" "data-attr:aria-pressed" "$drCounter"}
                     "Census counter")
     [:pre.drain-counter {"data-show" "$drCounter"} (get-in recipe [:counter :command])]]))

(defn- recipe-tab [d tab]
  (let [{pending :pending rejected :rejected over :passed-over} (group-by :standing (:proposals d))]
    [:section.drain-section
     [:h2 "Recipe"]
     (recipe-document d)
     (when (seq pending)
       (list [:h3 "Pending"]
             (for [n (filter #(= :proposal (:kind %)) (:needs d))] (drain-proposal-card d tab n))))
     [:h3 "Versions"]
     (if (empty? (:recipes d))
       [:p.meta "none yet"]
       (for [r (reverse (:recipes d))]
         [:div.drain-version
          [:p [:strong (str "v" (:seq r))] (str " — approved " (ago (:at r)) " from proposal #" (:proposal r))]
          [:p (:reason r)]
          (diff-block (:diff r))]))
     (when (seq rejected)
       (list [:h3 "Rejected"]
             (for [p rejected]
               [:p (str "#" (:seq p) " — " (:reason p)) [:div.meta (str "rejected: " (:rejection p))]])))
     (when (seq over)
       (list [:h3 "Passed over"]
             (for [p over] [:p.meta (str "#" (:seq p) " — " (:reason p))])))]))

;; ── Activity ───────────────────────────────────────────────────────────────

(defn- by-words
  "Who wrote a ledger entry: a Writer in report's words, or the name of the role that stamped it."
  [by]
  (if (map? by) (report/writer->text by) (some-> by name)))

(defn- activity-tab [{:keys [entries]}]
  [:section.drain-section
   [:h2 "Activity"]
   [:table.drain-activity
    [:thead [:tr [:th "#"] [:th "when"] [:th "by"] [:th "what"] [:th ""]]]
    [:tbody
     (for [{n :seq :keys [at by kind summary]} entries]
       [:tr [:td.mono (str n)] [:td (ago at) [:div.meta at]] [:td (by-words by)]
        [:td (str/replace (name kind) "-" " ")] [:td summary]])]]])

;; ── the page ───────────────────────────────────────────────────────────────

(defn- tab-of [tab] (if (some #(= tab (first %)) drain-tabs) tab :overview))

(defn ^{:malli/schema [:=> [:cat :map :keyword [:? [:maybe :string]]] :string]}
  drain-fragment
  "One tab of one drain's page, patched by the poll: its header (on every tab), then Overview
   (needs you, progress, the slices board, misfits and residue), Coverage (sites by area), Recipe
   (the recipe as a document, its versions and proposals) or Activity (its ledger in time order)
   — and what an act was refused for. Every act it renders posts for this drain and tab, and is
   answered with this fragment."
  [drain tab & [notice]]
  (let [tab (tab-of tab)]
    (str
     (h/html
      [:div {:id "drain-tab"}
       (drain-header drain tab)
       (when notice [:p.meta.meta-failed notice])
       (case tab
         :overview (overview-tab drain tab)
         :coverage (coverage-tab drain)
         :recipe   (recipe-tab drain tab)
         :activity (activity-tab drain))]))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  drain-signals
  "The page signals the fragment's folds, filter, selection, confirms and typed reasons live in,
   as a JSON object: declared on the chrome outside the polled fragment, and sent beside every
   fragment the poll or an act answers, each time seeded only when missing — so a control a later
   poll brings has its signal, and no fold, confirm or typed reason is overwritten."
  [d]
  (let [kv (fn [k v] (str "\"" k "\": " v))]
    (str "{"
         (str/join ", "
                   (concat [(kv "drFilter" "\"\"") (kv "drText" "\"\"") (kv "drSel" "\"\"") (kv "drCounter" "false")]
                           (for [a (distinct (map :area (:sites d)))] (kv (sig "drArea" a) "false"))
                           (for [p (:proposals d) :when (= :pending (:standing p))
                                 x [(kv (sig "drDiff" (:seq p)) "false") (kv (sig "drReason" (:seq p)) "\"\"")]]
                             x)
                           (for [s (:slices d)
                                 x [(kv (sig "drMenu" (:ws-id s)) "false") (kv (sig "drConfirm" (:ws-id s)) "false")]]
                             x)))
         "}")))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map] :keyword] :any]}
  drain-page
  "One drain's page: its header — the exit criterion, what established it, when it was
   chartered, its recipe version, its phase steps and its next move — the tabs, and the tab the
   URL names, with the page signals its folds, filter and typed text are held in."
  [ctx drain tab]
  (let [tab (tab-of tab)]
    (shell
     (assoc ctx :active :structure :title (if drain (get-in drain [:charter :exit]) "Drain"))
     (structure-tabs (:scope ctx) :drains)
     (if-not drain
       [:p.meta "No drain here: it is no drain, or it could not be read."]
       [:div.drain-page {:data-signals__ifmissing (drain-signals drain)
                         :data-on-interval__duration.5s
                         (when-visible (str "@get('/_fragment/drain/" (:project drain) "/" (:ws-id drain)
                                            "?tab=" (name tab) "')"))}
        (h/raw (drain-fragment drain tab nil))]))))
