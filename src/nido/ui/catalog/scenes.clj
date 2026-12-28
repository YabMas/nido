(ns nido.ui.catalog.scenes
  "Every dashboard block's named renderings over literal sample data, and the registry the
   catalog is a reading of.

   HIDES the sample data — which values make a block show the state worth looking at. A scene is
   a literal value and a router that goes nowhere, so rendering one needs no ledger, no
   registry, no session and no clock. That is not a convenience: it is how
   `blocks-render-from-a-value` is checked. A block that started reading something would make a
   scene throw here before it misled anyone on a real page.

   A scene's `:note` says what the scene is FOR — the state it exists to show — because that is
   what a person reviewing the block reads before they look at it. A scene that needs no note is
   usually a scene that shows nothing new.

   `:name` on a block is the published function's own name, and the catalog test holds the
   registry to covering every one of them."
  (:require [nido.libraries.ui.action :as action]
            [nido.libraries.ui.block :as block]
            [nido.ui.components.ask :as ask]
            [nido.ui.components.chat :as chat]
            [nido.ui.components.control :as c]
            [nido.ui.components.dialog :as dialog]
            [nido.ui.components.domain :as domain]
            [nido.ui.components.drain :as drain]
            [nido.ui.components.finding :as finding]
            [nido.ui.components.notice :as notice]
            [nido.ui.components.row :as row]
            [nido.ui.components.state :as state]))

;; ---------------------------------------------------------------------------
;; Routers that go nowhere
;;
;; A block that is clickable takes how a click is routed. A scene gives it one that posts to the
;; catalog's own dead end, so the markup is the markup the app renders — every data-on:click
;; present, every URL shaped as the real one — and clicking changes nothing. The card's stepper
;; and its choices are page state, so Previous/Next and marking a question answered work for
;; real in the catalog without any of this being reached.

(def ^:private scene-image
  "A stand-in picture for the image scenes: a scene has no conversation to fetch an image from,
   so the router names this one, drawn here, for every digest."
  (str "data:image/svg+xml;base64,"
       (.encodeToString
        (java.util.Base64/getEncoder)
        (.getBytes
         "<svg xmlns='http://www.w3.org/2000/svg' width='160' height='100'><rect width='160' height='100' fill='darkslateblue'/><circle cx='50' cy='40' r='14' fill='lightsteelblue'/><path d='M0 100 L60 55 L95 80 L120 62 L160 100 Z' fill='slateblue'/></svg>"
         "UTF-8"))))

(defn- nowhere-router
  "A block's router that goes nowhere: every action to the catalog's own dead end, its params
   in the path so the URL is shaped like the real one, relative to the catalog's own page so it
   stays under whatever prefix the page is served at — but an image, which is the stand-in
   picture, since a scene that showed a broken one would say nothing about how images read."
  [action params]
  (if (= :image action)
    scene-image
    (str "_catalog/nowhere/" (name action)
         (apply str (for [[_ v] (sort-by key params)] (str "/" (if (keyword? v) (name v) v)))))))

(defn- registered
  "A block registration's own scenes, as the catalog's group entry under the name its namespace
   publishes it by: each a thunk rendering the registration over the scene's props, on an
   instance id of its own."
  [published-as blk]
  {:name   published-as
   :note   (:doc blk)
   :scenes (vec (map-indexed
                 (fn [i {:keys [title note props]}]
                   {:title  title
                    :note   note
                    :render #(block/render blk (or (:ws-id props) (str "scene-" i)) props {}
                                           nowhere-router)})
                 (:scenes blk)))})

(def ^:private no-click
  "The Datastar expression a scene gives a row whose click patches a fragment in place."
  "$catalogNowhere = true")

;; ---------------------------------------------------------------------------
;; State marks

(def ^:private origins [:notion :github :slack :scratch nil])

(def ^:private board-stages
  [:triage :in-progress :awaiting-gate :shipping :winding-down :done :ready])

(def ^:private positions
  "Every position the pipeline can place a workstream at, in pipeline order. The scene over this
   is the one a person reads when they are judging the WORDS rather than the layout."
  [:intake :intent-stated :baselined :designed :design-predates-fabric :design-cleared
   :design-approved :implementing :implemented :reviewed :triage-awaiting :awaiting-gate
   :published :shipped :findings-open :blocked :premise-retracted :design-retracted
   :intent-retracted :design-invalidated :goal-superseded :survey-predates-merge :unplaceable])

(defn- rail
  "Several renderings side by side, each under the value that produced it — how a mark vocabulary
   is actually judged: not one at a time, but against its siblings."
  [label-fn xs render-fn]
  (into [:div.scene-rail]
        (for [x xs]
          [:div.scene-rail-i
           [:span.scene-label (label-fn x)]
           (render-fn x)])))

(defn- state-scenes []
  [{:name "origin-badge"
    :note "Where a workstream came from. One hue and one letter each. A workstream's own page
           carries it beside its title; the overview rows do not — they lead with the status
           mark instead."
    :scenes [{:title "every origin"
              :note "Four sources and the fallback. A scratch workstream and an unknown origin
                     both read as ·, which is deliberate — neither came from anywhere a person
                     can click through to."
              :render #(rail (fn [o] (if o (name o) "nil")) origins state/origin-badge)}]}
   {:name "stage-chip"
    :note "Which band of the board a row is grouped under."
    :scenes [{:title "every board stage"
              :note "Only triage, in-progress and ready have a hue of their own; the rest fall
                     through to the base chip. Worth seeing together: the three that are coloured
                     are not obviously the three that matter most."
              :render #(rail name board-stages state/stage-chip)}]}
   {:name "position-chip"
    :note "Where the pipeline says the work stands. Muted by default, lit only when the
           workstream's activity says the person owes the next move."
    :scenes [{:title "nido's move, and yours"
              :note "The whole point of the chip is this contrast — a board is scanned for the
                     lit ones. If they do not separate at a glance, the chip has failed."
              :render #(rail (fn [p] (name (:mode (:next p))))
                             [{:at :baselined :next {:stage :design :mode :authoring}}
                              {:at :blocked :next {:stage :answer-blocker :mode :human}}]
                             (fn [p] (state/position-chip p nil ({:human :ask :release :landing} (:mode (:next p))))))}
             {:title "with layers, and with a caller's tip"
              :note "A layered position carries done/of inside the chip; the second arity adds a
                     caller's phrase to the title, after the next move."
              :render #(list (state/position-chip {:at :implementing
                                                   :layers {:done 2 :of 5}
                                                   :next {:stage :implement :mode :authoring}})
                             " "
                             (state/position-chip {:at :blocked
                                                   :next {:stage :answer-blocker :mode :human}}
                                                  "waiting since Tuesday" :ask))}
             {:title "no position"
              :note "A band the projection is not computed for. It must render nothing at all
                     rather than an empty chip."
              :render #(or (state/position-chip nil) [:span.scene-empty "renders nothing"])}]}
   {:name "phase-chip"
    :note "Which landing of a phased plan this is. Beside the position chip, not inside it."
    :scenes [{:title "phased, and not"
              :render #(list (state/phase-chip {:current 2 :of 3}) " "
                             (or (state/phase-chip {}) [:span.scene-empty "unphased: nothing"]))}]}
   {:name "drain-phase-tag"
    :note "Where a drain stands on its recipe. The person's hue where the move is theirs — a recipe
           to approve, a drain to close — the working hue while nido or the coordinator has it."
    :scenes [{:title "every phase"
              :note "Hover each: the title says who owes the move."
              :render #(rail name [:chartered :recipe-proposed :awaiting-census :draining :exhausted
                                   :closed :unknown]
                             state/drain-phase-tag)}]}
   {:name "slice-state-tag"
    :note "Which board column one slice of a drain sits in. Awaiting Land is the person's, so it
           alone is in the person's hue; landed is done; closed — given up on — is muted."
    :scenes [{:title "every column"
              :render #(rail name [:building :in-review :ready-to-clear :awaiting-land :landing
                                   :landed :closed]
                             state/slice-state-tag)}
             {:title "cleared, and still held from landing"
              :note "In the pipeline's words for where it stands; the person's hue only for a question."
              :render #(rail (fn [w] (name (:at w)))
                             [{:at :qa-unplanned :stage :plan-qa :by :nido}
                              {:at :qa-owed :stage :walk-qa :by :nido}
                              {:at :qa-failed :stage :address-qa :by :nido}
                              {:at :slice-implemented :stage :review-slice :by :nido}
                              {:at :review-owed :stage :address-findings :by :nido}
                              {:at :findings-open :stage :address-findings :by :nido}
                              {:at :slice-cleared :by :agent :why "it rests on plans not yet landed: 4"}
                              {:at :slice-autonomous :by :nido :why "nido lands it"}
                              {:at :blocked :stage :answer-blocker :by :person}]
                             (fn [w] (state/slice-state-tag :awaiting-land w)))}]}
   {:name "drain-phase-steps"
    :note "A drain's phase as the five steps its page's header shows, each done, current or ahead —
           the items the steps control draws."
    :scenes [{:title "draining, and closed"
              :render #(list (c/steps {} (state/drain-phase-steps :draining))
                             (c/steps {} (state/drain-phase-steps :closed)))}]}
   {:name "site-state-tag"
    :note "A drain instance's status, in the hue Coverage colours it. Exempt — the design does not
           ask the claim of it — and residue — due, in no started batch — never share a word or a
           hue."
    :scenes [{:title "every status"
              :render #(rail name [:unbatched :planned :in-slice :live :exempt]
                             state/site-state-tag)}]}
   {:name "site-state-words"
    :note "The same statuses in the same words, where only text can stand: Coverage's status filter."
    :scenes [{:title "every status"
              :render #(rail name [:unbatched :planned :in-slice :live :exempt]
                             (fn [st] [:span (state/site-state-words st)]))}]}
   {:name "establish-state-tag"
    :note "Where an Establish workstream stands on its candidate pattern. A proposed outcome is the
           person's to confirm or reject, so it alone is in the person's hue."
    :scenes [{:title "every state"
              :render #(rail name [:stress-testing :establish-proposed :invalidated :established
                                   :closed-unconcluded]
                             state/establish-state-tag)}]}
   {:name "owner-tag"
    :note "Who owes a drain's next move. Only the person's is lit."
    :scenes [{:title "every owner"
              :render #(rail name [:person :coordinator :slice :nido] state/owner-tag)}]}
   {:name "needs-mark"
    :note "The next move is a person's, in no kind in particular: the dot an aggregate — a
           project's drop-down entry — carries, and the mark of a category nothing names."
    :scenes [{:title "plain, and titled by its caller"
              :note "Hover each: the first reads its default title, the second its caller's."
              :render #(list (state/needs-mark) " " (state/needs-mark "waiting on you"))}]}
   {:name "error-mark"
    :note "The machine stopped on a failure and the person's move is its recovery: the mark that
           heads a system error's account of what failed, in the pane."
    :scenes [{:title "plain, and titled by its caller"
              :render #(list (state/error-mark) " " (state/error-mark "its conductor stopped"))}]}
   {:name "kind-mark"
    :note "Each kind the person is needed in has one mark, the only glyph any surface says it with —
           all four in the needs colour, since each is a move the person owes."
    :scenes [{:title "each kind"
              :note "Hover each: the title is the kind's needs-words."
              :render #(rail str state/needs-kinds (fn [k] (state/kind-mark k)))}]}
   {:name "unread-chat-mark"
    :note "The mark a board row, a needs-you row and a winding-down row carry for a side chat pinned
           to the workstream that finished, or waits on the person, since they last looked."
    :scenes [{:title "the one mark"
              :render #(state/unread-chat-mark)}]}
   {:name "needs-kind-mark"
    :note "The mark a board row, a needs-you row and an arc stage say the person is needed with:
           the kind's own mark, and the plain needs-you dot for a category no kind names."
    :scenes [{:title "each category, and an unnamed one"
              :render #(rail str [:ask :landing :system-error :chat nil] state/needs-kind-mark)}]}
   {:name "needs-kinds"
    :note "The kinds, in the order the top bar's icons and the home page's sections list them."
    :scenes [{:title "in order"
              :render #(into [:span] (interpose " " (map state/kind-mark state/needs-kinds)))}]}
   {:name "needs-kind-heading"
    :note "What a list holding only one kind's items is headed with."
    :scenes [{:title "each kind"
              :render #(rail str state/needs-kinds
                             (fn [k] [:span (state/kind-mark k) " " (state/needs-kind-heading k)]))}]}
   {:name "needs-category"
    :note "The category alone, for a surface that already says the person is needed — the status
           heading of a conductor stopped on an error."
    :scenes [{:title "each kind"
              :render #(list (for [k [:ask :landing :system-error :chat]] [:p (state/needs-category k)]))}
             {:title "in the status heading"
              :render #(vector :h2 (state/status-heading {:at :core-asking} nil
                                                         {:needs-you true :needs :system-error}))}]}
   {:name "needs-words"
    :note "The words for the category the person is needed in — an ask, a landing, a system error
           — which every surface's needs-you mark, heading and card say alike."
    :scenes [{:title "each category"
              :note "One concept, three kinds: the title tells a question from a landing from a
                     failure, so a scan of the dots can be followed by a hover that sorts them."
              :render #(rail str [:ask :landing :system-error :chat nil]
                             (fn [n] [:span (state/needs-kind-mark n) " "
                                      (state/needs-words n)]))}]}
   {:name "gate-standing"
    :note "Where a needs-you card's request stands, in words: its resolve running, the session it
           is parked on, or the category the person is needed in."
    :scenes [{:title "working, parked, each category"
              :render #(rail str [{:pending? true} {:session "impl-1"} {:needs :ask}
                                  {:needs :landing} {:needs :system-error}]
                             (fn [g] [:span (state/gate-standing g)]))}]}
   {:name "winddown-words"
    :note "Where a closed workstream still holding live sessions stands: stopping, or how it closed
           and how many sessions it still holds."
    :scenes [{:title "holding sessions, and stopping"
              :render #(rail str [{:outcome :done :session-count 2} {:pending? true}]
                             (fn [r] [:span (state/winddown-words r)]))}]}
   {:name "queued-landing-line"
    :note "Where a change in the landing queue stands: its place, what nido is doing with it, and
           why it was last put back or stopped."
    :scenes [{:title "each step"
              :render #(rail str [:waiting :preparing :ready :landing :pushing :needs-work :asks-person]
                             (fn [step] [:div (state/queued-landing-line {:step step :position 2 :of 3})]))}
             {:title "put back, and stopped"
              :note "What stopped it is quoted by its first line, whole in the title."
              :render #(rail str [{:step :waiting :retry-at 1 :position 1 :of 2 :words "The Job died."}
                                  {:step :needs-work :position 1 :of 1 :words "2 tests failed"}]
                             (fn [q] [:div (state/queued-landing-line q)]))}]}
   {:name "rebase-held-back-line"
    :note "Since when nido has not brought a workstream onto a moved main, and why."
    :scenes [{:title "a shell left open, and who is there not told"
              :render #(rail str ["somebody is in /code/a: a shell is open in the session's container nido-m-nido-a"
                                  "somebody is in /code/a: a program nido did not start there, such as an editor or an agent, works in the session's files from nido-m-nido-b"
                                  "whether somebody is in /code/a could not be told: the core did not answer"
                                  "the working copy /code/nido-worktrees/a is not there"]
                             (fn [w] (state/rebase-held-back-line {:since-at "2026-09-21T15:33:20" :today "2026-12-28" :words w})))}]}
   {:name "rebase-held-back-note"
    :note "The same in the workstream's detail, which has room for all the newest try said."
    :scenes [{:title "a shell left open"
              :render #(state/rebase-held-back-note
                        {:since-at "2026-09-21T15:33:20" :today "2026-12-28"
                         :words "somebody is in /code/nido-worktrees/a: a shell is open in the session's container nido-m-nido-a"})}]}
   {:name "state-mark"
    :note "Whether anything is happening right now, as one mark and no words. What runs and who
           owes the next move are the mark's title — hover to read them."
    :scenes [{:title "needs you, running, paused, stalled, stuck, quiet"
              :note "The six a board row can be in, and stuck beside needs you. Needing the person
                     outranks the rest, since it is what a board is scanned for; a run that will
                     not end is marked beside it, because answering ends no process. Paused is a
                     person's decision and stalled
                     is a fault, so they must not read alike — and quiet must render nothing at
                     all: a row where nothing is happening is the common case, and a mark on
                     every row would drown the five that mean something."
              :render #(rail first
                             [["needs you" {:owed-by :person :needs-you true} nil]
                              ["live" {:owed-by :agent :live true} {:source :claim :kind :diff-review
                                                                    :progress {:round 2 :phase :fixing
                                                                               :findings 3}}]
                              ["paused" {:owed-by :agent :paused true} nil]
                              ["stalled" {:owed-by :person :stalled true :needs-you true :needs :system-error} nil]
                              ["stuck" {:owed-by :agent :stuck true} nil]
                              ["stuck, needs you" {:owed-by :person :needs-you true :needs :ask :stuck true} nil]
                              ["quiet" {:owed-by :person} nil]]
                             (fn [[_ st doing]]
                               (or (state/state-mark st doing)
                                   [:span.scene-empty "nothing"])))}]}
   {:name "round-label"
    :note "The words beside a running arc stage — where a review round has got, and nothing for
           any other activity."
    :scenes [{:title "a round, and everything else"
              :render #(rail first
                             [["claim" {:source :claim :kind :design
                                        :progress {:round 3 :phase :judging :findings 0}}]
                              ["core" {:source :core :activity :working}]]
                             (fn [[_ d]] (if-let [l (state/round-label d)]
                                           [:span l]
                                           [:span.scene-empty "nothing"])))}]}
   {:name "land-trail"
    :note "The words of the Land rung's line: the person's grant while the core holds it, then each
           step the landing recorded, oldest first. An ejection keeps its place after the
           re-queue."
    :scenes [{:title "under way, ejected and re-queued, merged, and nothing"
              :render #(rail first
                             [["granted" {:granted? true :steps []}]
                              ["under way" {:granted? true
                                            :steps [{:format :landing :step :submitted :pr "o/r#57"}
                                                    {:format :landing :step :queued}
                                                    {:format :landing :step :ejected :reason "CI failed"}
                                                    {:format :landing :step :queued}]}]
                              ["merged" {:granted? false
                                         :steps [{:format :landing :step :submitted :pr "o/r#57"}
                                                 {:format :merged}]}]
                              ["never granted" {:granted? false :steps []}]]
                             (fn [[_ t]] (if-let [l (state/land-trail t)]
                                           [:span l]
                                           [:span.scene-empty "nothing"])))}]}
   {:name "status-heading"
    :note "The Status section's heading, carrying the position itself. A string, not markup —
           the pane wraps it."
    :scenes [{:title "every position, as a person reads it"
              :note "This is the wording review. Read the right-hand column alone and ask whether
                     each phrase says where the work stands to somebody who has never seen the
                     pipeline's keywords."
              :render #(into [:div]
                             (for [p (cons nil positions)]
                               [:div.scene-pair
                                [:span.scene-label (if p (str p) "nil")]
                                [:span (state/status-heading (when p {:at p}))]]))}]}
   {:name "arc-name"
    :note "An arc stage's heading."
    :scenes [{:title "the five stages, the Land rung, and an unknown one"
              :note "An unknown stage prints its own keyword rather than vanishing: an arc
                     written by a newer nido should degrade to something a person can act on."
              :render #(rail str [:intent :baseline :design :implementation :qa :land :rebaseline]
                             (fn [s] [:span (state/arc-name s)]))}]}
   {:name "arc-records-standing"
    :note "What a stale stage says of its records beside their count. Every other state says nothing."
    :scenes [{:title "a stale stage, and a current one"
              :render #(rail first [["stale" :stale] ["current" :current]]
                             (fn [[_ s]] (if-let [w (state/arc-records-standing s)]
                                           [:span w]
                                           [:span.scene-empty "nothing"])))}]}
   {:name "arc-mark"
    :note "The mark for one arc stage. What is happening now outranks what the records say."
    :scenes [{:title "every record state"
              :note "Five record marks and the greyed – of a stage that does not apply: ⊘
                     is a stage the work went past without writing one, · one it has not reached,
                     ↺ one whose records the ledger no longer stands behind."
              :render #(rail str [:done :current :stale :skipped :ahead :off]
                             (fn [s] (state/arc-mark s nil)))}
             {:title "what is happening now"
              :note "Waiting on a person — the needs-you dot, yellow — and an agent working — a
                     breathing dot, blue. Both outrank the record state beneath them, so they are
                     what a reader scanning an arc lands on."
              :render #(rail str [:awaiting :running]
                             (fn [n] (state/arc-mark :done n)))}
             {:title "waiting on the person, by category"
              :note "The awaiting stage's title says what the person is needed for, in the words
                     the board row and the Needs you card use."
              :render #(rail str [:ask :landing :system-error]
                             (fn [k] (state/arc-mark :current :awaiting k)))}]}])

;; ---------------------------------------------------------------------------
;; Controls

(defn- control-scenes []
  [{:name "button"
    :note "The house button, in its three emphases. A decision has at most one primary; danger is
           an action that destroys or stops something."
    :scenes [{:title "default, primary, danger"
              :render #(rail name [:default :primary :danger]
                             (fn [e] (c/button {:emphasis e "data-on:click" no-click} (name e))))}
             {:title "disabled"
              :note "A step that cannot be taken yet, such as Previous on the first question."
              :render #(c/button {:disabled true} "◂ Previous")}]}
   {:name "link-button"
    :note "Navigation drawn as a button, for a link that sits among actions."
    :scenes [{:title "default and primary"
              :render #(rail name [:default :primary]
                             (fn [e] (c/link-button {:emphasis e :href "#"} "Open app ↗")))}]}
   {:name "quiet-button"
    :note "A borderless button for chrome: a toggle, a tool, a row that opens. Accent-tinted while
           it is on."
    :scenes [{:title "off, and on"
              :render #(rail first [["off" "false"] ["on" "true"]]
                             (fn [[_ p]] (c/quiet-button {:aria-pressed p} [:span "⌖"] "Pick")))}]}
   {:name "icon-button"
    :note "A quiet button that shows only a glyph. It cannot be drawn without the label that names
           it to a reader who cannot see the glyph."
    :scenes [{:title "close, remove, a stepper mark"
              :render #(list (c/icon-button {:label "Close"} "✕") " "
                             (c/icon-button {:label "Attach a file"} "+") " "
                             (c/icon-button {:label "Question 1" :aria-current "step"} "●") " "
                             (c/icon-button {:label "Question 2"} "○"))}]}
   {:name "choice"
    :note "A selectable option card: its words, in the card that answers with it."
    :scenes [{:title "plain, recommended, chosen, static"
              :note "Chosen follows a page expression; static is an option that cannot be acted
                     on while its agent runs."
              :render #(into [:div.scene-rail]
                             [(c/choice {} [:strong "Keep it"])
                              (c/choice {:primary? true} [:strong "Ship it"])
                              (c/choice {:chosen "true"} [:strong "Chosen"])
                              (c/choice {:static? true} [:strong "Working…"])])}]}
   {:name "text-input"
    :note "A one-line field. One look, one size; how wide it is is the layout's."
    :scenes [{:title "empty, with a placeholder"
              :render #(c/text-input {:placeholder "Paste a ticket URL…"})}]}
   {:name "textarea"
    :note "A multi-line field, in the same look and size as the one-line field."
    :scenes [{:title "with a placeholder"
              :render #(c/textarea {:rows "3" :placeholder "Tell the agent what to do next…"})}]}
   {:name "select"
    :note "A choice among fixed values, in the same look as a text field."
    :scenes [{:title "projects"
              :render #(c/select {} [["nido" "nido"] ["brian" "brian"]])}]}
   {:name "dropdown"
    :note "A compact choice for chrome: as wide as its longest option, beside the actions it sits with."
    :scenes [{:title "a chat's role, beside New chat"
              :render #(into [:div.scene-rail]
                             [(c/dropdown {:aria-label "Role"} [["operator" "Operator"] ["ui" "UI specialist"]])
                              (c/button {} "New chat")])}]}
   {:name "labelled"
    :note "A field with its label above it."
    :scenes [{:title "a labelled field"
              :render #(c/labelled "Staging URL" (c/text-input {:placeholder "https://…"}))}]}
   {:name "form-section"
    :note "A small form: its heading, then its fields and actions."
    :scenes [{:title "pick up a ticket"
              :render #(c/form-section "Pick up a ticket"
                                       (c/text-input {:placeholder "Paste a Notion URL…"})
                                       [:div (c/button {} "Drive →")])}]}
   {:name "meter"
    :note "A fraction as a bar, its value the element's own. Past what it is measured against, it
           turns the warning colour."
    :scenes [{:title "under, and over"
              :render #(rail first [["62%" 0.62 false] ["104%" 1.04 true]]
                             (fn [[l v o]] [:div {:class "scene-meter"}
                                            (c/meter {:value v :over? o :aria-label l})]))}]}
   {:name "sparkline"
    :note "A series of readings as a line, oldest at the left — a drain's census under its recipe.
           The points are the SVG's own geometry, and the readings are its accessible name."
    :scenes [{:title "falling, flat, and one reading"
              :render #(rail first [["falling" [12 9 9 5 2]] ["flat" [4 4 4]] ["one" [3]]]
                             (fn [[l vs]] (c/sparkline {:values vs :label l})))}]}
   {:name "tabs"
    :note "A row of tabs, each a link to its view, the current one marked as the page's current.
           A tab is kept by the URL, so a poll never resets it."
    :scenes [{:title "Overview current"
              :render #(c/tabs {} [{:label "Overview" :href "#" :current? true}
                                   {:label "Coverage" :href "#"} {:label "Recipe" :href "#"}
                                   {:label "Activity" :href "#"}])}]}
   {:name "stat"
    :note "One key figure with its label beneath and its signed changes beside it, each in the hue
           its direction deserves; a figure that cannot be given says so in words."
    :scenes [{:title "falling, rising, flat, not reported"
              :note "Remaining falls as progress; a rise is flagged in the warning hue."
              :render #(into [:div.scene-rail]
                             [(c/stat {:value 41 :label "remaining"
                                       :changes [{:delta -3 :label "since last"} {:delta -12 :label "since start"}]})
                              (c/stat {:value 44 :label "remaining" :changes [{:delta 3 :label "since last"}]})
                              (c/stat {:value 12 :label "drained" :good :up :changes [{:delta 0 :label "since last"}]})
                              (c/stat {:value "exemptions not reported" :label "exempt"})])}]}
   {:name "figure"
    :note "One measured number, saying whether its source measured it whole: a partial one is marked
           and a missing one is a dash, never a zero — each with why as its title."
    :scenes [{:title "measured, partial, unavailable"
              :render #(into [:div.scene-rail]
                             [(c/figure {:text "3.2 GB"})
                              (c/figure {:text "1.7 GB" :state :partial
                                         :why "read from its live members' /proc/<pid>/io"})
                              (c/figure {:state :unavailable
                                         :why "the gate keeps no history of who waited"})])}]}
   {:name "as-of"
    :note "When a value shown was taken, said only where it is old or could not be renewed; the
           reason a renewal failed is its title."
    :scenes [{:title "old, refresh failed, never read"
              :note "A value that is current says nothing."
              :render #(into [:div.scene-rail]
                             [(c/as-of {:at 1798113730000 :old? true})
                              (c/as-of {:at 1798113730000 :old? true :failed "no answer within 30 s"})
                              (c/as-of {:at nil :failed "jj exited 1"})])}]}
   {:name "steps"
    :note "A sequence in a row, each step done, current or ahead; the current one is the page's
           current step to assistive technology."
    :scenes [{:title "the second of four"
              :render #(c/steps {} [{:label "Drafted" :state :done} {:label "Reviewed" :state :current}
                                    {:label "Landed" :state :ahead} {:label "Closed" :state :ahead}])}]}
   {:name "chart"
    :note "Readings over time: a line per segment, broken where the series restarts, marks at the
           events between, and an optional second series on its own scale whose missing readings
           are gaps marked not reported — never points at zero."
    :scenes [{:title "a burndown across a recipe change, with exemptions"
              :render #(c/chart {:label "census"
                                 :series [{:label "recipe v3" :points [[0 30] [1 28] [2 25]]}
                                          {:label "recipe v9" :points [[3 27] [4 22] [5 18]]}]
                                 :marks [{:x 2.5 :label "recipe v9 approved"} {:x 4 :label "ws-a landed"}]
                                 :second {:label "exempt" :points [[0 nil] [1 nil] [2 nil] [3 6] [4 6] [5 7]]}})}
             {:title "one reading"
              :render #(c/chart {:label "census" :series [{:label "v1" :points [[0 4]]}]})}
             {:title "a count that holds between its changes, drawn as steps"
              :render #(c/chart {:label "live scopes" :series [{:label "live" :step? true :points [[0 0] [3 2] [5 1] [8 1]]}]})}]}
   {:name "hidden-input"
    :note "A value the page's script writes and a signal reads. It renders nothing visible."
    :scenes [{:title "hidden"
              :render #(list (c/hidden-input {"data-bind" "catalogNowhereValue"})
                             [:span.scene-empty "renders nothing visible"])}]}
   {:name "file-input"
    :note "The picker a visible control opens. Hidden, out of the tab order."
    :scenes [{:title "with the control that opens it"
              :render #(list (c/file-input {:accept "image/png"})
                             (c/icon-button {:label "Attach a file"} "+"))}]}])

;; ---------------------------------------------------------------------------
;; Drains
;;
;; Two drains, as nido.coordinator.view.drains reads them: one just chartered, its first recipe
;; awaiting the person, and one draining under recipe v3 — a slice cleared and awaiting Land, a
;; slice still building, an exempt instance, and a newer recipe proposed. Their times are days old,
;; so every "… ago" a scene shows reads the same on every render.

(def ^:private drain-recipe
  {:steps           ["move each caller onto with-conn" "delete the wrap-conn call"]
   :ready-gates     ["bb test green" "review converged"]
   :standing-orders ["keep each slice to one area"]
   :counter         {:command "bb countdown wrap-conn"}})

(def ^:private drain-recipe-diff
  [[:steps [[:add "move each caller onto with-conn"] [:add "delete the wrap-conn call"]]]
   [:ready-gates [[:add "bb test green"] [:add "review converged"]]]
   [:standing-orders [[:add "keep each slice to one area"]]]
   [:counter [[:add "command: bb countdown wrap-conn"]]]])

(def ^:private chartered-drain
  (let [proposal {:seq 2 :reason "first cut" :at "2026-12-04T09:20:00Z"
                  :counts {:steps {:add 2 :del 0} :ready-gates {:add 2 :del 0}
                           :standing-orders {:add 1 :del 0} :counter {:add 1 :del 0}}
                  :diff drain-recipe-diff}]
    {:project "brian" :ws-id "ws-20261204-f6b571" :position :recipe-proposed :closed? false
     :charter {:exit "no handler opens its own connection"
               :established-by {:ws-id "ws-20261201-e57ab1"} :at "2026-12-04T09:15:00Z"}
     :steps {:current :chartered} :mode {:mode :supervised} :version nil :recipe nil
     :next {:owner :person :why "1 decision owed you"}
     :needs [(assoc proposal :kind :proposal)]
     :proposals [(-> proposal (dissoc :counts) (assoc :recipe drain-recipe :standing :pending))]
     :recipes [] :readings [] :marks [] :start nil :census nil :progress nil
     :instances [] :slices [] :plans [] :misfits [] :residue [] :moved-out [] :escalations []
     :tally {:exempt 0 :live 0 :in-slice 0 :planned 0 :unbatched 0 :total 0}
     :poll {:at "2026-12-04T10:00:00Z" :outcome {:unchanged 1}}
     :entries [{:seq 1 :at "2026-12-04T09:15:00Z" :kind :drain :by :person
                :summary "Drain chartered: no handler opens its own connection"}
               {:seq 2 :at "2026-12-04T09:20:00Z" :kind :recipe-proposed :by :coordinator
                :summary "Recipe proposed: first cut"}]}))

(defn- claiming-drain
  "A drain whose first claim waits on the person, standing as `landing` says for approving."
  [landing]
  (let [claim (merge {:kind :claim :seq 3 :at "2026-12-04T09:20:00Z" :generics [] :commits []
                      :summary "Handlers open connections in eleven places today, and three never close them. This makes the pool the only way to get one."}
                     landing)]
    (-> chartered-drain
        (merge {:position :claim-proposed :steps {:current :claim} :proposals [] :claim claim
                :needs (if (= :missing (:standing claim)) [] [claim])
                :entries [{:seq 3 :at "2026-12-04T09:20:00Z" :kind :design :by :coordinator
                           :summary "Handlers take a connection from the pool"}]}))))

(def ^:private draining-drain
  (let [passed  {:status :converged :findings-remaining 0 :remaining-parked 0 :passed? true}
        gates   (:ready-gates drain-recipe)
        cleared {:rests-landed? true :review passed :cleared? true :gates gates}
        newer   (update drain-recipe :ready-gates conj "lint clean")
        newer-diff [[:steps [[:same "move each caller onto with-conn"] [:same "delete the wrap-conn call"]]]
                    [:ready-gates [[:same "bb test green"] [:same "review converged"] [:add "lint clean"]]]
                    [:standing-orders [[:same "keep each slice to one area"]]]
                    [:counter [[:same "command: bb countdown wrap-conn"]]]]
        ledger  "ws-20261206-e116fc"
        invoice "ws-20261207-2b531f"]
    {:project "brian" :ws-id "ws-20261201-9d89ff" :position :recipe-proposed :closed? false
     :charter {:exit "wrap-conn deleted" :established-by {:commit "abcdef1"} :at "2026-12-01T08:00:00Z"}
     :steps {:current :draining} :mode {:mode :supervised} :version 3 :recipe drain-recipe
     :next {:owner :person :why "2 decisions owed you"}
     :needs [{:kind :proposal :seq 11 :reason "count generated code apart" :at "2026-12-08T16:40:00Z"
              :counts {:steps {:add 0 :del 0} :ready-gates {:add 1 :del 0}
                       :standing-orders {:add 0 :del 0} :counter {:add 0 :del 0}}
              :diff newer-diff}
             {:kind :land :ws-id ledger :checks cleared :instances ["pure@ledger"] :pr nil :moved-off []}]
     :proposals [{:seq 2 :reason "first cut" :at "2026-12-01T08:10:00Z" :recipe drain-recipe :standing :approved}
                 {:seq 11 :reason "count generated code apart" :at "2026-12-08T16:40:00Z" :recipe newer
                  :standing :pending :diff newer-diff}]
     :recipes [{:seq 3 :at "2026-12-01T09:00:00Z" :proposal 2 :reason "first cut" :recipe drain-recipe
                :diff drain-recipe-diff}]
     :readings [{:seq 4 :at "2026-12-02T10:00:00Z" :remaining 8 :recipe 3 :exempt 0}
                {:seq 5 :at "2026-12-04T10:00:00Z" :remaining 6 :recipe 3 :exempt 0}
                {:seq 7 :at "2026-12-06T10:00:00Z" :remaining 4 :recipe 3 :exempt 1}
                {:seq 9 :at "2026-12-08T10:00:00Z" :remaining 3 :recipe 3 :exempt 1}]
     :marks [{:kind :recipe :at "2026-12-01T09:00:00Z" :seq 3}]
     :start {:seq 4 :at "2026-12-02T10:00:00Z" :remaining 8}
     :census {:seq 9 :remaining 3 :bound 5 :at "2026-12-08T10:00:00Z"
              :due ["pure@invoice" "pure@ledger" "pure@report"]
              :exempt [{:instance "pure@schema" :why "the design does not ask the claim of it"}]
              :generics {"pure" "The handler opens no connection of its own."}
              :laws {:broken 1 :undecided 1
                     :rows [{:structure "fukan.fabric.claim/Claim" :law "a claim's owner is an element" :key "owner-element" :offenders 2}
                            {:structure "fukan.fabric.role/Role" :law "a role's player satisfies it" :undecided :over-budget}]}}
     :progress {:exempt 1 :untouched 1 :rose? false :remaining 3 :drained 5 :start 8 :since-start -5
                :rise 0 :since-previous -1 :in-flight 2}
     :instances [{:instance "pure@invoice" :generic "pure" :element "invoice" :status :in-slice
                  :by {:plans [8] :slices [invoice]}}
                 {:instance "pure@ledger" :generic "pure" :element "ledger" :status :in-slice
                  :by {:plans [6] :slices [ledger]}}
                 {:instance "pure@report" :generic "pure" :element "report" :status :unbatched
                  :by {:plans [] :slices []}}
                 {:instance "pure@schema" :generic "pure" :element "schema" :status :exempt
                  :by {:plans [] :slices []} :why "the design does not ask the claim of it"}]
     :slices [{:ws-id ledger :column :awaiting-land :position :slice-cleared :version 3 :plan 6
               :instances ["pure@ledger"] :started-at "2026-12-06T11:00:00Z" :doing nil
               :landing? false :misfits 0 :checks cleared :cleared? true :lands :person :unlandable nil
               :review passed :rests-on [] :landed-at nil :pr nil :moved-off []}
              {:ws-id invoice :column :building :position :slice-started :version 3 :plan 8
               :instances ["pure@invoice"] :started-at "2026-12-07T11:00:00Z" :doing nil
               :landing? false :misfits 0 :cleared? false :review nil :rests-on [] :landed-at nil
               :pr nil :moved-off []
               :checks {:rests-landed? false :review nil :cleared? false :gates gates}
               :unlandable {:reason :not-ready
                            :message (str invoice " has not passed its newest review under recipe"
                                          " version 3, the version it runs under")}}]
     :plans [{:seq 6 :instances ["pure@ledger"] :rests-on [] :start :after-landing :state :started
              :slice ledger}
             {:seq 8 :instances ["pure@invoice"] :rests-on [] :start :after-landing :state :started
              :slice invoice}]
     :misfits [] :residue [{:instance "pure@report"}] :moved-out [] :escalations []
     :tally {:exempt 1 :live 0 :in-slice 2 :planned 0 :unbatched 1 :total 4}
     :poll {:at "2026-12-08T10:00:00Z" :outcome {:unchanged 3}}
     :entries [{:seq 1 :at "2026-12-01T08:00:00Z" :kind :drain :by :person :summary "Drain chartered: wrap-conn deleted"}
               {:seq 2 :at "2026-12-01T08:10:00Z" :kind :recipe-proposed :by :coordinator :summary "Recipe proposed: first cut"}
               {:seq 3 :at "2026-12-01T09:00:00Z" :kind :recipe :by :person :summary "Recipe approved (proposal 2)"}
               {:seq 4 :at "2026-12-02T10:00:00Z" :kind :census :by :nido :summary "Census: 8 remaining"}
               {:seq 6 :at "2026-12-05T09:00:00Z" :kind :slice-planned :by :coordinator :summary "Slice planned: pure@ledger"}
               {:seq 9 :at "2026-12-08T10:00:00Z" :kind :census :by :nido :summary "Census: 3 remaining"}
               {:seq 10 :at "2026-12-08T15:00:00Z" :kind :slice-cleared :by :coordinator :summary (str "Slice cleared: " ledger)}
               {:seq 11 :at "2026-12-08T16:40:00Z" :kind :recipe-proposed :by :coordinator
                :summary "Recipe proposed: count generated code apart"}]}))

(defn- drain-router
  "A drain's router that goes nowhere: a link to the catalog's dead end, and an act a request
   posting there — the drain component asks its router for an act's whole request."
  [action params]
  (let [url (nowhere-router action params)]
    (if (#{:drain-act :drain-start} action) (action/request :post url) url)))

(defn- drain-tab-scene [title note d tab & [notice]]
  {:title title :note note :render #(drain/tab d tab drain-router notice)})

(defn- drain-scenes []
  [{:name "signals"
    :note "The page state a drain's tabs read — folds, the coverage filter and text, the selected
           slice, confirms and typed reasons — as the JSON the page seeds outside the polled tab,
           only where missing. First in this group, so the tab scenes below it read live signals."
    :scenes [{:title "both sample drains' signals, seeded here"
              :note "Seeded for both drains, so every fold and confirm below works on this page."
              :render #(list [:div {:hidden true "data-signals__ifmissing" (drain/signals chartered-drain)}]
                             [:div {:hidden true "data-signals__ifmissing" (drain/signals draining-drain)}]
                             [:pre.mono (drain/signals draining-drain)])}]}
   {:name "index"
    :note "The Structure slice's Drain tab: one row per open drain, linking to its page — progress
           as a meter, the census as a sparkline, slices in flight, the exempt figure and the
           decisions it owes the person."
    :scenes [{:title "a chartered drain, and one draining"
              :note "The chartered drain has no census yet, and says so rather than drawing an
                     empty meter; its exempt figure is not reported, never zero."
              :render #(drain/index [chartered-drain draining-drain] drain-router nil)}
             {:title "a project that could not be read, and a refused act"
              :render #(drain/index [draining-drain {:project "nido" :unreadable "the ledger is gone"}]
                                    drain-router "the drain could not be started: no exit criterion")}
             {:title "none open"
              :render #(drain/index [] drain-router nil)}]}
   {:name "start-form"
    :note "The person's start of a drain, below the index: its exit criterion, and what established
           the pattern — an Establish workstream that concluded, or a landed commit."
    :scenes [{:title "open, unscoped, no Establish concluded yet"
              :note "Open because no drain is; the project is chosen here."
              :render #(drain/start-form drain-router {:scope "all" :projects [["brian" "brian"] ["nido" "nido"]]}
                                         true [])}
             {:title "folded, scoped, with an Establish workstream to choose"
              :render #(drain/start-form drain-router {:scope "brian"} false
                                         [{:ws-id "ws-20261201-e57ab1" :candidate "handlers take a connection"}])}]}
   {:name "tab"
    :note "One tab of a drain's page, under the header every tab carries: the exit criterion, what
           established it, the phase steps, the mode with its switch, the next move and the tabs."
    :scenes [(drain-tab-scene "overview, a recipe to approve and a slice to land"
                              "Needs you leads while a decision is owed: here a newer recipe's
                               proposal and a cleared slice. Land is primary only on the cleared
                               slice; the building one says why it cannot land."
                              draining-drain :overview)
             (drain-tab-scene "overview, a claim to approve"
                              "The claim in its own words, who holds it, and why: Approve takes exactly these."
                              (claiming-drain {:standing :landed :commits ["3fa81c07d2e5b90c4417aa6e3fa81c07d2e5b90c"]
                                               :generics [{:says "A handler that needs a connection takes it from the pool."
                                                           :held-by "handler"}]})
                              :overview)
             (drain-tab-scene "overview, a claim that is not on main yet"
                              "Shown, but owed by nobody here: no Approve, and the index does not count it."
                              (claiming-drain {:standing :missing}) :overview)
             (drain-tab-scene "overview, a claim several commits could be"
                              "The person names one on the command line; the page never asks for a commit."
                              (claiming-drain {:standing :several
                                               :commits ["3fa81c07d2e5b90c4417aa6e3fa81c07d2e5b90c"
                                                         "b90c4417aa6e3fa81c07d2e5b90c4417aa6e3fa8"]})
                              :overview)
             (drain-tab-scene "overview, chartered and awaiting its first recipe"
                              "No census yet, so no progress; the proposal is the one move."
                              chartered-drain :overview)
             (drain-tab-scene "coverage"
                              "Sites by area, each in its status's hue; exempt is its own status
                               with its why, never folded into a count."
                              draining-drain :coverage)
             (drain-tab-scene "recipe" "The recipe as a document, its versions and its proposals."
                              draining-drain :recipe)
             (drain-tab-scene "activity" "The drain's ledger in time order, each entry by who wrote it."
                              draining-drain :activity)
             (drain-tab-scene "an act refused" "What an act was refused for, under the header."
                              draining-drain :overview "Land refused: the slice has not passed its review")]}])

(defn- finding-scenes []
  [{:name "open-findings"
    :note "What a findings round still owes, on the workstream's page while it is open."
    :scenes [{:title "three findings, the blocker first"
              :note  "Each is marked done on its own, with what fixed it when the person says so. Mark as done asks first; only Yes, it's done posts."
              :render #(finding/open-findings
                        {:round 2 :items [{:id "f1" :severity :nice-to-have :summary "The total could say which currency it is in"}
                                          {:id "f2" :severity :blocker :area "Login" :summary "Save answers with an error when the name is empty"}
                                          {:id "f3" :severity :tweak :area "Orders" :summary "The date column wraps on a narrow window"}]}
                        "fdAsk"
                        (fn [id] {:by (str "fd_" id) :done "@post('_catalog/nowhere/finding-done')"}))}]}])

;; A vocabulary as fukan's `domain` verb reads it from fukan's reference shop: one vocabulary
;; drawing on another, a value shape spoken only through the attribute that embeds it, and
;; words nothing speaks.
(def ^:private shop-readings
  (let [attr (fn [kind spoken? & {:as more}]
               (merge {:kind kind :spoken? spoken? :takes 0 :gives 0 :views 0 :namespaces []} more))]
    {:vocabularies {"shop" {:draws-on ["web"] :shapes {"address" :value "customer" :entity "order" :entity
                                                       "line" :entity}}
                    "web"  {:draws-on [] :shapes {"web.session" :entity}}}
     :coverage
     {"shop" {:spoken 6 :total 10 :through 2
              :shapes {"address"  {:sort :value :spoken 2 :total 2 :through 2
                                   :attributes {"address/city"   (attr "stored" true :through ["customer/address"])
                                                "address/street" (attr "stored" true :through ["customer/address"])}}
                       "customer" {:sort :entity :spoken 3 :total 4 :through 0
                                   :attributes {"customer/id"      (attr "stored" true :takes 6 :gives 4 :views 1)
                                                "customer/name"    (attr "stored" true :takes 2 :gives 6 :views 2)
                                                "customer/address" (attr "stored" true :gives 4 :views 1)
                                                "customer/orders"  (attr "many" false :refers-to "order")}}
                       "order"    {:sort :entity :spoken 1 :total 2 :through 0
                                   :attributes {"order/id"    (attr "stored" true :takes 12 :gives 8 :views 3)
                                                "order/lines" (attr "many" false :refers-to "line")}}
                       "line"     {:sort :entity :spoken 0 :total 2 :through 0
                                   :attributes {"line/id"    (attr "stored" false)
                                                "line/order" (attr "ref" false :refers-to "order")}}}}
      "web"  {:spoken 0 :total 1 :through 0
              :shapes {"web.session" {:sort :entity :spoken 0 :total 1 :through 0
                                      :attributes {"web.session/id" (attr "stored" false)}}}}}
     :domain-map  {:entities ["customer" "line" "order" "web.session"]
                   :parts [["customer" "order"] ["order" "line"]]
                   :references [["customer" "order"] ["line" "order"] ["order" "line"]]}
     :context-map [["shop.billing" "customer"] ["shop.checkout" "order"]]
     :footprint   [["shop.billing" "customer"] ["shop.checkout" "customer"] ["shop.checkout" "order"]]
     :languages   [["shop.billing" "shop"] ["shop.front" "shop"] ["shop.front" "web"]]
     :translators [{:ns "shop.front" :fn "receipt" :vocabularies ["shop" "web"]}]
     :unread-claims []
     :unspoken [["shop" "customer" "customer/orders"] ["shop" "order" "order/lines"]
                ["shop" "line" "line/id"] ["shop" "line" "line/order"] ["web" "web.session" "web.session/id"]]}))

;; ---------------------------------------------------------------------------
;; The registry

(defn ^{:malli/schema [:=> [:cat] :any]}
  groups
  "One group per block vocabulary. The chat panel comes first, because the catalog is where a
   person talks to it about changes; the rest follow in the order the levels stack: the marks a row is
   written in, the rows a page is written in, and the Ask a gate is answered on.

   A group is {:id :title :note :blocks}, and a block is {:name :note :scenes} where `:name` is
   the published function's own name — which is what lets the catalog test hold this registry to
   covering every one of them. A scene is {:title :note :render}, and `:render` is a thunk so
   that a broken block fails where it is rendered rather than when this registry is read."
  []
  [{:id "chat" :title "Chat"
    :note "A conversation with an agent. The panel is a block over a transcript, so every state
           here is a literal transcript; the buttons post to a dead end."
    :blocks [(registered "panel" chat/panel) (registered "change-bar" chat/change-bar)]}
   {:id "control" :title "Controls"
    :note "The house controls every page and block is built from: one function per kind, each
           styled by one rule. A control drawn anywhere else is drawn wrong."
    :blocks (control-scenes)}
   {:id "state" :title "State marks"
    :note "A workstream's state as a reader sees it. Every one of these is judged against its
           siblings rather than alone — a mark only means something relative to the other marks
           on the same row."
    :blocks (state-scenes)}
   {:id "row" :title "Rows"
    :note "The scannable lists. A row is read in a column of forty others, so what matters is
           which one your eye lands on: compare the ordinary row against the ones that need
           something."
    :blocks [(registered "board-row" row/board-row) (registered "gate-row" row/gate-row)
             (registered "winddown-row" row/winddown-row) (registered "arc-row" row/arc-row)]}
   {:id "ask" :title "The Ask"
    :note "One decision, offered for answer. Datastar is live on this page, so the stepper, the
           choices and the answered-markers work exactly as they do on a real gate; the buttons
           post to a dead end."
    :blocks [(registered "card" ask/card) (registered "bar" ask/bar)]}
   {:id "drain" :title "Drains"
    :note "A drain as the person operates it: the index of open drains, the start of one, and a
           drain's page one tab at a time, over two sample drains. Every act posts to a dead end."
    :blocks (drain-scenes)}
   {:id "findings" :title "Findings"
    :note "What a findings round still owes, as the workstream's page shows it."
    :blocks (finding-scenes)}
   {:id "domain" :title "Domain"
    :note "A project's Lexicon vocabulary as fukan reads it from the code: what the Domain slice
           shows over the value fukan's domain verb prints."
    :blocks [{:name "readings"
              :note "Each vocabulary with its shapes — entities, then value shapes — how much of each
                     the code speaks, and the words nothing speaks; a shape opens onto its
                     attributes. Then where the words are written, how far they travel, who speaks
                     which vocabulary and the translators between them, each only when non-empty."
              :scenes [{:title "fukan's reference shop"
                        :note "Two vocabularies; the address value shape is spoken only through
                               customer/address, and the web vocabulary not at all."
                        :render #(domain/readings shop-readings)}
                       {:title "a vocabulary nothing speaks yet"
                        :note "No signature speaks a word, so every cross-vocabulary reading is
                               empty and left out."
                        :render #(domain/readings (assoc shop-readings :context-map [] :footprint []
                                                         :languages [] :translators []))}]}]}
   {:id "notice" :title "Notice"
    :note "What the dashboard says over a page, in its corner, of something pressed there, and what
           Operations says on a card of something nido could not do itself. Dismissing one here changes
           nothing."
    :blocks [{:name "refused-act"
              :note "A click the server refused, which without it would look like nothing at all."
              :scenes [{:title "a browser without the dashboard's key"
                        :note "What everyone's first click meets after a clutch has moved: the command is
                               the whole way out, so it is selected with one click."
                        :render #(notice/refused-act "docker exec nido-brian-cli nido ui:open" "$catalogNowhere = true")}
                       {:title "a preview" :note "No key helps here, so none is offered."
                        :render #(notice/refused-act nil "$catalogNowhere = true")}]}
             {:name "preview-standing"
              :note "What stands in the catalog's frame while the preview of a change does not answer. It
                     asks again by itself, so each gives way to the next, and the last to the scenes."
              :scenes (for [[title standing busy?]
                            [["the first turn" {:status :stopped} true]
                             ["not running" {:status :stopped} false]
                             ["starting" {:status :starting} false]
                             ["waiting for memory" {:status :waiting} false]
                             ["did not start" {:status :failed :why "The preview exited while starting: Unable to resolve symbol: rail"} false]
                             ["its session is down" {:status :ended :why "No preview starts: session nido/catalog-design is down." :run "session:up :project nido catalog-design"} false]
                             ["runs and does not answer" {:status :serving} false]]]
                        {:title title :render #(do [:p.meta.notice-text (notice/preview-standing standing busy? "docker exec nido-brian-cli nido")])})}
             {:name "ops-notice"
              :note "A notice among Operations' cards: it opens no page, so its lines say what to do."
              :scenes [{:title "a command to run"
                        :render #(notice/ops-notice {:title "Host casualties" :headline "2 sessions to revive"
                                               :lines [(list "on the machine the clutch runs on, run " [:code "docker exec nido-brian-cli nido session:revive"])
                                                       "brian/quiz-timer, nido/landing-order"]})}]}
             {:name "failed-upgrade"
              :note "Shown while the newest landing is on main but nido's own services do not run it."
              :scenes [{:title "an upgrade that failed"
                        :note "The previous release still serves; the next landing tries again, and the
                               command does not wait for it."
                        :render #(notice/failed-upgrade
                                  {:commit "4be1f20c9d7731a8e65b0c2f9914d3a7705e6c18"
                                   :words  "the new release did not serve within 5 minutes; the previous one was put back"}
                                  "docker exec nido-brian-cli nido")}
                       {:title "it could not be read"
                        :note "Said, since no card would read as no failed upgrade."
                        :render #(notice/failed-upgrade {:unreadable "the core did not answer within 10 s"} "docker exec nido-brian-cli nido")}]}
             {:name "cut-off-upgrade"
              :note "Shown once nido has stopped trying to put back an upgrade that was cut off part-way.
                     From here on only a person moves it."
              :scenes [{:title "given up after five recoveries"
                        :render #(notice/cut-off-upgrade
                                  {:words "intake, dashboard set aside, and 5 recoveries failed: no space left on device"}
                                  "docker exec nido-brian-cli nido")}]}]}
   {:id "dialog" :title "Dialog"
    :note "A native dialog the platform opens, focuses and closes. Open one and press Escape."
    :blocks [(registered "dialog" dialog/dialog)]}])
