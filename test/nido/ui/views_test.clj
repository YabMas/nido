(ns nido.ui.views-test
  (:require [nido.test.old-records :as old-records]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.string :as str]
            [hiccup2.core :as h]
            [nido.coordinator.report.ask :as ask]
            [nido.coordinator.work :as work]
            [nido.ui.components.ask :as ui-ask]
            [nido.ui.components.drain :as drain-ui]
            [nido.ui.components.row :as row]
            [nido.ui.components.state :as state]
            [nido.libraries.ui.action :as action]
            [nido.libraries.ui.block :as block]
            [nido.ui.registry :as registry]
            [nido.ui.stylesheet :as stylesheet]
            [nido.ui.views :as views]))

(use-fixtures :each old-records/writes-old-records)

(def ^:private sample-gate
  {:ws-id "ws-1" :project "brian" :origin :notion :stage :triage
   :label "BR-7 · checkout off by a cent"
   :report {:format :markdown :kind :triage :at "2026-06-18T00:00:00Z" :title "Verdict"
            :markdown "# Verdict\n\nbug — reproduced."}
   :actions [{:id :apply   :label "Apply"   :kind :resume :input "apply" :style :primary}
             {:id :dismiss :label "Dismiss" :kind :mutation              :style :danger}
             {:id :reply   :label "Reply"   :kind :resume                :style :default}]
   :session "auto"})

(def ^:private triage-gate
  (assoc sample-gate
         :report {:format :triage-report :at "2026-06-18T00:00:00Z"
                  :ticket-key "BR-7" :determination :bug
                  :title "Checkout off by a cent" :summary "Rounding on each line."
                  :confidence {:level :high :reason "repro"}
                  :directions [{:label "A" :shape "round once" :effort :M
                                :confidence {:level :medium :reason "money math"}}]
                  :notion-writes {:type "bug" :effort :M
                                  :status-transition ["Needs verification" "Not started"]
                                  :title "Checkout off by a cent"
                                  :description-prepend "Rounding bug."}
                  :trail [{:ref "src/order.clj:88" :note "per-line round"}]}))

(def ^:private pane-route #'views/pane-route)

(defn- gate-in-pane
  "A gate as a person meets it now: the question card inside its workstream's pane. The
   gate's report is the entry open in the reader, so its record renders below; a gate built
   without an Ask asks the generic one, as every gate the work plane makes carries one."
  [{:keys [project ws-id origin stage label tag links report actions pending? error-msg] :as g}]
  (when g
    (let [g (cond-> g
              (nil? (:ask g)) (assoc :ask (ask/ask :generic {:report report :entries []
                                                            :actions (vec actions)})))]
      (views/workstream-pane {:project project :ws-id ws-id :origin origin :stage (or stage :triage)
                              :label label :tag tag :links links :gate g :pending? pending?
                              :error-msg error-msg
                              :report report :selected-seq (or (:seq report) 1)
                              :entries (if report
                                         [{:seq (or (:seq report) 1) :kind :report
                                           :at (:at report) :format (:format report)}]
                                         [])}
                             {}))))

(defn- tally-of
  "A tally as the server counts one (`nido.ui.server/tally`): `gates` under their :needs, the
   `unseen` chat anchors under :chat, by project."
  [gates & {:keys [unseen unavailable red-unknown]}]
  (let [add (fn [acc p k x] (update-in acc [p k] (fnil conj []) x))]
    {:by-project  (as-> {} acc
                    (reduce #(add %1 (str (:project %2)) (case (:needs %2) (:landing :system-error) (:needs %2) :ask) %2) acc gates)
                    (reduce #(add %1 (:project %2) :chat %2) acc unseen))
     :unavailable (or unavailable {})
     :red-unknown (or red-unknown {})}))

(defn- needs-screen
  "A Needs-you screen focused on `scope` (brian unless named) over `gates`."
  [gates & {:keys [scope unseen unavailable red-unknown] :as more :or {scope "brian"}}]
  (merge {:selection nil :scope scope
          :tally (tally-of gates :unseen unseen :unavailable unavailable :red-unknown red-unknown)}
         (dissoc more :unseen :unavailable :red-unknown)))

(deftest needs-fragment-lists-cards
  (let [html (views/needs-fragment (needs-screen [sample-gate]))]
    (is (str/includes? html "id=\"needs\""))
    (is (str/includes? html "BR-7"))
    (is (str/includes? html "class=\"row-st\"><span class=\"needs\"")
        "a needs-you row leads with the needs-you dot, not where it came from")
    ;; a row opens its workstream's pane beside the list, where the gate is answered
    (is (str/includes? html "href=\"/?scope=brian&amp;sel=brian:ws-1\""))
    (is (not (str/includes? html "href=\"/workstreams/brian/ws-1\"")))
    (is (not (str/includes? html "gate-card sel")) "nothing is selected, so no row is marked")))

(defn- section
  "The markup of `html`'s section of kind `k`, up to the next section."
  [html k]
  (second (re-find (re-pattern (str "(?s)id=\"needs-" (name k) "\"(.*?)(?:<section|$)")) html)))

(deftest needs-fragment-has-one-section-per-kind-in-order
  (let [landing {:project "brian" :ws-id "ws-2" :origin :scratch :stage :in-progress :label "Ship it"
                 :tag "ws-2" :needs :landing :owes :land :note "Ready to land." :ask nil
                 :actions [{:id :land :label "Land" :kind :mutation :style :primary}]}
        failed  {:project "brian" :ws-id "ws-3" :origin :scratch :stage :in-progress :label "Boot it"
                 :tag "ws-3" :needs :system-error :owes :retry-start
                 :note "A session failed to start: pg would not start" :ask nil}
        html    (views/needs-fragment (needs-screen [(assoc sample-gate :needs :ask) landing failed]
                                                    :unseen #{{:project "brian" :ws-id "ws-4"}}))]
    (is (= ["ask" "landing" "system-error" "chat"]
           (map second (re-seq #"<section class=\"needs-kind\" id=\"needs-([a-z-]+)\"" html)))
        "one section per kind, in the icons' order")
    (is (str/includes? (section html :ask) "BR-7"))
    (is (str/includes? (section html :landing) "Ready to land.") "a landing says what it waits on, asking nothing")
    (is (not (str/includes? (section html :landing) "BR-7")) "an item sits under its own kind alone")
    (is (str/includes? (section html :system-error) "pg would not start"))
    (is (str/includes? (section html :chat) "href=\"/?scope=brian&amp;sel=brian:ws-4\"")
        "an unread chat links to the workstream its chat is pinned to")
    (doseq [k [:ask :landing :system-error :chat]]
      (is (str/includes? (section html k) (str "kind-mark kind-" (name k))) "each section is headed by its kind's mark")
      (is (re-find #"id=\"needs-[a-z-]+-count\">1<" (section html k)) "and its count"))))

(deftest needs-fragment-lists-only-the-focused-project
  (let [other (assoc sample-gate :project "nido" :ws-id "ws-9" :label "Elsewhere")
        html  (views/needs-fragment (needs-screen [sample-gate other]
                                                  :unseen #{{:project "nido" :ws-id "ws-8"}}))]
    (is (str/includes? html "BR-7"))
    (is (not (str/includes? html "Elsewhere")) "another project's gate is not listed")
    (is (not (str/includes? html "ws-8")) "nor another project's unread chat")))

(deftest a-named-kind-lists-that-kind-alone
  (let [landing (assoc sample-gate :ws-id "ws-2" :needs :landing :label "Ship it")
        html    (views/needs-fragment (needs-screen [sample-gate landing] :kind :landing))]
    (is (str/includes? html "Ship it"))
    (is (not (str/includes? html "BR-7")))
    (is (= ["landing"] (map second (re-seq #"<section class=\"needs-kind\" id=\"needs-([a-z-]+)\"" html))))))

(deftest needs-fragment-says-a-project-was-not-loaded
  (let [html (views/needs-fragment (needs-screen [] :unavailable {"brian" "the core daemon is not running"}))]
    (is (str/includes? html "brian: not loaded"))
    (is (str/includes? html "0?") "an unread project's gate kinds are counted as not fully read")
    (is (not (str/includes? (section html :ask) "Nothing here."))
        "an unread project is never shown as nothing waiting"))
  (is (str/includes? (views/needs-fragment (needs-screen [])) "Nothing here.")))

(deftest a-project-read-but-for-its-red-triggers-is-not-called-unread
  (let [why    {"brian" "not recorded yet"}
        html   (views/needs-fragment (needs-screen [sample-gate] :red-unknown why))
        errors (section html :system-error)
        badges (views/rail-status-fragment {:scope "brian" :projects ["brian"] :tally (tally-of [sample-gate] :red-unknown why)})]
    (is (not (str/includes? html "not loaded")))
    (is (not (str/includes? html "could not be read")))
    (is (str/includes? errors "brian: whether a scheduled trigger failed is not known (not recorded yet)"))
    (is (not (str/includes? errors "Nothing here.")))
    (is (= 1 (count (re-seq #"is not known" (str/replace html #"title=\"[^\"]*\"" "")))) "said once, where such a failure would be listed")
    (is (= ["0?"] (map second (re-seq #"rail-badge unread[^>]*>([^<]*)<" badges))) "that kind's count alone is marked")
    (is (re-find #"switcher-count unread[^>]*>1\?<" badges))))

(deftest the-badge-says-a-project-was-not-read
  (let [unread (views/rail-status-fragment {:scope "brian" :tally (tally-of [] :unavailable {"brian" "no core"})})
        read   (views/rail-status-fragment {:scope "brian" :tally (tally-of [])})]
    (is (str/includes? unread "rail-badge unread"))
    (is (str/includes? unread "0?") "the count is marked as not fully read")
    (is (str/includes? read "rail-badge zero") "a fully read empty count keeps the zero style"))
  (is (str/includes? (views/needs-page {:scope "brian" :projects ["brian"]
                                        :tally (tally-of [sample-gate sample-gate] :unavailable {"brian" "no core"})}
                                       (needs-screen [] :unavailable {"brian" "no core"}))
                     "2?")
      "the page chrome's badge says it too"))

(deftest needs-fragment-marks-the-open-row
  (let [html (views/needs-fragment (needs-screen [sample-gate (assoc sample-gate :ws-id "ws-2")]
                                                 :selection {:project "brian" :ws-id "ws-2"}))]
    (is (= 1 (count (re-seq #"gate-card sel" html))) "exactly the selected row is marked")
    (is (re-find #"class=\"gate-card sel\"[^>]* href=\"/\?scope=brian&amp;sel=brian:ws-2\"" html))))

(deftest a-slice-raised-drain-opens-in-place-and-points-at-the-drains-page
  (let [html (views/needs-fragment (needs-screen [(assoc sample-gate :raised-by ["ws-s1" "ws-s2"])]))]
    (is (str/includes? html "sel=brian:ws-1\"") "the drain's own row opens its pane on /")
    (is (str/includes? html "href=\"/drains?scope=brian\"") "its slices' questions are one link away")
    (is (str/includes? html "2 slice questions"))))

(deftest needs-page-lays-the-selected-pane-beside-the-list
  (let [ctx    {:scope "brian" :projects ["brian"] :tally (tally-of [sample-gate])}
        pane   (views/needs-page ctx (needs-screen [sample-gate]
                                                   :selection {:project "brian" :ws-id "ws-1"
                                                               :ws {:project "brian" :ws-id "ws-1" :label "Label of ws-1"
                                                                    :stage :triage :entries []}}))
        bare   (views/needs-page ctx (needs-screen [sample-gate]))]
    (is (str/includes? pane "id=\"ws-pane\""))
    (is (str/includes? pane "Label of ws-1") "the selected workstream's own pane")
    (is (str/includes? pane "/_fragment/needs?scope=brian&amp;sel=brian:ws-1") "the list's poll keeps the selection")
    (is (str/includes? bare "Select a workstream.") "no selection: the pane's placeholder")))

(deftest a-gate-action-confirmation-keeps-the-panes-poll
  (doseq [html [(views/gate-action-confirm-fragment :dismiss "brian" "ws-1" "ws-pane")
                (views/gate-action-skip-fragment "already running" "brian" "ws-1" "ws-pane")]]
    (is (str/includes? html "/_fragment/workstream/brian/ws-1")
        "the pane comes back on its own poll, whichever page hosts it")))

(deftest needs-fragment-empty-state-is-calm
  (is (str/includes? (views/needs-fragment (needs-screen [])) "Nothing here.")))

(deftest needs-fragment-marks-pending-gate-working
  (let [html (views/needs-fragment (needs-screen [(assoc sample-gate :pending? true)]))]
    (is (str/includes? html "working…") "a resumed gate shows working in the inbox row")))

(deftest a-gate-shows-what-is-running-in-it-on-both-needs-you-surfaces
  ;; Parked-on-a-human and busy are separate facts — a claim outranks session
  ;; state, so a gate holds both at once — and the Needs-you queue and pane were
  ;; the surfaces that said only the first.
  (let [g (assoc sample-gate :doing {:source :claim :kind :diff-review} :status {:live true})]
    (is (str/includes? (views/needs-fragment (needs-screen [g]))
                       "reviewing the diff")
        "the inbox row carries the activity badge")
    (is (not (str/includes? (gate-in-pane g) "reviewing the diff"))
        "the pane does not restate it: its stage list marks what runs")))

(deftest gate-pane-renders-markdown-report-and-actions
  (let [html (gate-in-pane sample-gate)]
    (is (str/includes? html "Verdict"))
    (is (str/includes? html "bug — reproduced."))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/apply"))     ; one-click Apply button
    (is (str/includes? html "/workstreams/brian/ws-1/gate/dismiss"))
    (is (str/includes? html "data-bind=\"ask_2dbar.ws_2d1.reply\""))         ; free-text reply still present
    (is (str/includes? html "/workstreams/brian/ws-1/gate/reply"))
    (is (str/includes? html "<textarea"))
    (is (not (str/includes? html "class=\"breadcrumb\"")))))

(deftest gate-pane-curates-a-triage-report
  (let [html (gate-in-pane triage-gate)]
    (is (str/includes? html "<h2>Checkout off by a cent</h2>"))   ; §1 enriched title (heading, not the §3 li)
    (is (str/includes? html "Rounding on each line."))       ; §1 summary
    (is (str/includes? html "round once"))                   ; §2 direction
    (is (str/includes? html "Needs verification"))           ; §3 notion-writes
    (is (str/includes? html "<details"))                     ; §5 collapsed
    (is (str/includes? html "src/order.clj:88"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/apply"))
    (is (not (str/includes? html "dismiss instead")))))

(def ^:private two-question-report
  {:format :triage-report :seq 4 :at "2026-06-18T00:00:00Z"
   :ticket-key "BR-7" :determination :bug
   :title "Checkout off by a cent" :summary "Rounding on each line."
   :confidence {:level :high :reason "repro"}
   :questions [{:question "Where should the total be rounded?" :context "Each line rounds."
                :recommendation "Round once — the smallest fix." :after "The fix is built."
                :directions [{:label "Round once" :shape "On the total." :effort :S}
                             {:label "Money type" :shape "Unrepresentable." :effort :L}]}
               {:question "Should the receipt show it?" :context "c2" :after "a2"
                :directions [{:label "Show it" :shape "A line." :effort :XS}]}]
   :notion-writes {:type "bug" :effort :M :status-transition ["Needs verification" "Not started"]
                   :title "Checkout off by a cent" :description-prepend "Rounding bug."}
   :trail []})

(defn- two-question-gate []
  (let [actions (work/gate-actions :triage false nil
                                   {:report-format :triage-report :seq 4
                                    :questions (:questions two-question-report)})]
    (assoc sample-gate :report two-question-report :actions actions :session nil
           :ask (ask/ask :accept-triage {:report two-question-report :entries [two-question-report]
                                          :actions actions}))))

(deftest a-verdict-of-several-questions-is-one-stepper-card
  (let [pane (gate-in-pane (two-question-gate))
        at   #(or (str/index-of pane %) (throw (ex-info (str "missing " %) {})))]
    (is (str/includes? pane "Question <span data-text=\"$ask.ws_2d1.step + 1\">1</span> of 2")
        "it says which of how many is shown")
    (is (= 2 (count (re-seq #"class=\"qbtn qbtn-icon qc-mark\"" pane))) "one marker per question")
    (is (str/includes? pane "data-show=\"$ask.ws_2d1.step === 1\"") "only the shown question is visible")
    (is (str/includes? pane "◂ Previous"))
    (is (str/includes? pane "Next ▸"))
    (is (str/includes? pane "{&quot;ask&quot;:{&quot;ws_2d1&quot;:{&quot;step&quot;:0,&quot;answers&quot;:{&quot;q0&quot;:&quot;&quot;,&quot;q1&quot;:&quot;&quot;}}}}")
        "a choice is page state until Accept")
    (is (< (at "<strong>Round once</strong>") (at "On the total.") (at "Effort: S"))
        "an option's name in bold, then what it does, then its cost")
    (is (str/includes? pane "$ask.ws_2d1.answers.q0 = ($ask.ws_2d1.answers.q0 === &apos;A&apos;) ? &apos;&apos; : &apos;A&apos;")
        "choosing marks it, and choosing it again leaves the question open")
    (is (not (re-find #"class=\"choice[^\"]*\"[^>]*data-on:click=\"@post" pane))
        "no choice submits on its own")
    (is (not (re-find #">[A-C]\.?\s*<|>[A-C]\. " pane)) "no letter on screen")
    (is (not (str/includes? pane "option-letter")))
    (is (str/includes? pane "/workstreams/brian/ws-1/gate/apply?entry=4") "Accept posts once, at the position it was drawn at")
    (is (= 1 (count (re-seq #"class=\"btn btn-primary\"" pane))) "Accept is the one primary")
    (is (< (at "Should the receipt show it?") (at "/workstreams/brian/ws-1/gate/apply") (at "/workstreams/brian/ws-1/gate/defer"))
        "Accept and Defer sit after the questions")
    (is (str/includes? pane "Recommended</div><div class=\"md\"><p>Round once — the smallest fix.</p>"))
    (is (str/includes? pane "Once answered</div><div class=\"md\"><p>The fix is built.</p>"))
    (is (str/includes? pane "Accept the triage of “Checkout off by a cent”?") "the headline leads")))

(deftest a-pending-stepper-shows-its-choices-without-buttons
  (let [pane (gate-in-pane (assoc (two-question-gate) :pending? true))]
    (is (str/includes? pane "Round once"))
    (is (not (str/includes? pane "/workstreams/brian/ws-1/gate/")) "no action can be posted")
    (is (not (str/includes? pane "class=\"choice\" data")) "choices are not buttons")))

(deftest the-question-card-reads-only-its-arguments
  (let [g    (two-question-gate)
        html (str (h/html (block/render ui-ask/card "ws-1"
                                        {:project "brian" :ws-id "ws-1" :ask (:ask g) :actions (:actions g)}
                                        {} (fn [_ {:keys [project ws-id action]}]
                                             (str "/x/" project "/" ws-id "/" (name action))))))]
    (is (str/includes? html "/x/brian/ws-1/apply?entry=4") "every POST is built by the route it is given")
    (is (not (str/includes? html "/gate/")))
    (is (not (str/includes? html "orient")) "no orientation band")
    (is (not (str/includes? html "holds up")) "no holding line")))

(deftest the-record-names-each-question-and-no-letter
  (let [html (gate-in-pane (assoc sample-gate :report two-question-report))]
    (is (str/includes? html "<h3>Where should the total be rounded?</h3>"))
    (is (str/includes? html "<h3>Should the receipt show it?</h3>"))
    (is (not (str/includes? html "option-letter")))
    (is (str/includes? html "the largest size among the fixes you choose, or M if you defer"))))

(deftest a-legacy-triage-record-still-renders-its-directions
  (let [html (gate-in-pane triage-gate)]
    (is (str/includes? html "<h3>Solution directions</h3>"))
    (is (str/includes? html "round once"))))

(deftest needs-page-has-shell-master-detail-and-poll
  (let [html (views/needs-page {:active :needs :daemon {:state :up} :scope "brian" :projects []
                                :kind :ask :tally (tally-of [sample-gate])}
                               (needs-screen [sample-gate] :kind :ask :selection {:project "brian" :ws-id "ws-1"}))]
    (is (str/includes? html "topbar-link kind-link active")) ; chrome present + the named kind active
    (is (str/includes? html "/_fragment/needs?scope=brian&amp;kind=ask")) ; its poll keeps the kind
    (is (str/includes? html "/_fragment/needs"))         ; polls the renamed fragment
    (is (str/includes? html "BR-7"))))                   ; the selected gate fills the pane

(deftest gate-pane-pending-shows-working-without-actions
  ;; after Apply/Reply the agent is running → the pane shows "working…" and NO
  ;; action buttons, so a poll can't flip it back to a fresh Apply button.
  (let [html (gate-in-pane (assoc sample-gate :pending? true))]
    (is (str/includes? html "working…"))
    (is (not (str/includes? html "/workstreams/brian/ws-1/gate/apply")) "no action buttons while working")
    (is (not (str/includes? html "<textarea")))))

(def ^:private sample-grouped
  ;; :ready carries a real row here on purpose — ws-stage-sections must drop it
  ;; (backlog lives in Notion, not on the nido board), so the "no ready band"
  ;; assertion below actually exercises that omission instead of passing
  ;; vacuously against an empty/absent key.
  {:triage {:in-flight [{:ws-id "w1" :origin :notion :stage :triage :label "BR-1 · a" :needs-you true}]
            :queued []}
   :ready [{:ws-id "w2" :origin :notion :stage :ready :label "BR-2 · ready row" :needs-you false}]
   :in-progress [{:ws-id "w3" :origin :scratch :stage :in-progress :label "spike" :needs-you false}]})

(def ^:private sample-ws
  {:ws-id "ws-1" :project "brian" :origin :notion :stage :triage :label "BR-7 · t"
   :ledger {:key "BR-7" :status :investigating :report-count 1}
   :sessions [{:name "auto" :autonomy-level :autonomous :parked? true :status :parked :brakes {:budget "30m"}}
              {:name "me"   :autonomy-level :interactive :parked? false :status :up :brakes nil}]})

(deftest workstreams-fragment-groups-and-links
  (let [html (views/workstreams-fragment {:groups [{:project "brian" :grouped sample-grouped}]
                                          :selection nil :scope "all"})]
    (is (str/includes? html "id=\"workstreams\""))
    (is (str/includes? html "in-progress"))
    (is (not (str/includes? html "ready")) "no :ready band section")
    (is (str/includes? html "spike"))
    (is (str/includes? html "sel=brian:w3"))))          ; rows carry the selection in the view-state

(deftest screen-query-composes-the-url-contract
  ;; screen-query is the single place scope + selection are serialized — it
  ;; also produces the 5s poll URL (see workstreams-page-poll-carries-scope
  ;; below). Pin its contract directly since the poll URL is easy to silently
  ;; regress without a caller-side test noticing.
  (is (= "/" (action/url [] (#'views/screen-query {:scope "all"})))
      "scope=all is omitted")
  (is (= "/?scope=brian" (action/url [] (#'views/screen-query {:scope "brian"})))
      "a real scope is present")
  (is (= "/?sel=brian:w1" (action/url [] (#'views/screen-query {:scope "all"} {:sel "brian:w1"})))
      ":sel composes with the rest")
  (is (= "/?scope=brian&sel=brian:w1"
         (action/url [] (#'views/screen-query {:scope "brian"} {:sel "brian:w1"})))
      "scope and selection compose")
  (is (= "/?scope=a%27%29b&sel=brian:%27%29%24x%40%28"
         (action/url [] (#'views/screen-query {:scope "a')b"} {:sel "brian:')$x@("})))
      "a value closes no string and calls nothing in the expression the query is spelled into"))

(deftest workstreams-page-renders-no-tab-row
  (let [html (views/workstreams-page {:active :workstreams :needs-count 0 :daemon {:state :up}
                                      :scope "all" :projects []}
                                     {:scope "all" :selection nil
                                      :groups [{:project "brian" :grouped sample-grouped}]})]
    (is (not (str/includes? html "class=\"tabs\"")))
    (is (not (str/includes? html "tab=")))
    (is (not (str/includes? html "Intake")))))

(deftest workstreams-fragment-leaves-intake-off-the-board
  (let [grouped (assoc sample-grouped
                       :incoming  [{:ws-id "w4" :origin :slack :stage :incoming :label "slack-report"}]
                       :dismissed [{:ws-id "w5" :origin :notion :stage :dismissed :label "BR-5 · vetoed"}])
        html    (views/workstreams-fragment {:groups [{:project "brian" :grouped grouped}]
                                             :selection nil :scope "all"})]
    (is (str/includes? html "spike") "the in-progress row is on the board")
    (is (str/includes? html "BR-1 · a") "the triage nido has a session on is banded")
    (is (not (str/includes? html "slack-report")) "no incoming band")
    (is (not (str/includes? html "BR-5 · vetoed")) "no dismissed band")
    (is (not (str/includes? html "ready")) "no :ready band — the backlog lives in Notion")))

(deftest row-links-preserve-scope-and-selection
  (let [html (views/workstreams-page {:active :workstreams :needs-count 0 :daemon {:state :up}
                                      :scope "brian" :projects []}
                                     {:scope "brian"
                                      :selection {:project "brian" :ws-id "w1"}
                                      :groups [{:project "brian" :grouped sample-grouped}]})]
    (is (str/includes? html "scope=brian"))
    (is (str/includes? html "sel=brian:w1"))))

(deftest workstreams-fragment-renders-winding-down-rows
  (let [screen {:scope "all" :selection nil
                :groups [{:project "p"
                          :grouped {:winding-down
                                    [{:ws-id "w1" :origin :scratch :label "old-one"
                                      :outcome :done :sessions ["s1"]}
                                     {:ws-id "w2" :origin :scratch :label "stopping-one"
                                      :outcome :dropped :sessions ["s2"] :pending? true}]}}]}
        html (views/workstreams-fragment screen)]
    (is (str/includes? html "old-one"))
    (is (str/includes? html "closed:done · 1 live session(s)<"))
    (is (str/includes? html "/workstreams/p/w1/winddown"))
    (is (str/includes? html "stopping…") "pending row shows progress, no button")
    (is (not (str/includes? html "/workstreams/p/w2/winddown")))))

(deftest winddown-row-post-url-carries-the-screen-query
  ;; Fix 1: the button's POST url must preserve scope (as a query param) so the
  ;; winddown route's derive-screen renders the SAME screen the user was on
  ;; instead of defaulting to all/deselected.
  (let [screen {:scope "brian" :selection nil
                :groups [{:project "brian"
                          :grouped {:winding-down
                                    [{:ws-id "w1" :origin :scratch :label "old-one"
                                      :outcome :done :sessions ["s1"]}]}}]}
        html (views/workstreams-fragment screen)]
    (is (str/includes? html "/workstreams/brian/w1/winddown?scope=brian")
        "the POST url is the exact winddown route plus the preserved screen query")))

(deftest winddown-row-failed-shows-error-and-keeps-the-button
  ;; Fix 3: a failed bring-down! must be visible on the row AND retryable — the
  ;; button stays so clicking it again sets :stopping, self-clearing the error.
  (let [screen {:scope "all" :selection nil
                :groups [{:project "p"
                          :grouped {:winding-down
                                    [{:ws-id "w1" :origin :scratch :label "old-one"
                                      :outcome :done :sessions ["s1"]
                                      :error-msg "bring-down! failed: connection refused"}]}}]}
        html (views/workstreams-fragment screen)]
    (is (str/includes? html "bring-down! failed: connection refused"))
    (is (str/includes? html "/workstreams/p/w1/winddown") "the button still POSTs — retry is one click")
    (is (str/includes? html "Bring down"))
    (is (not (str/includes? html "stopping…")))))

(deftest workstreams-fragment-preserves-selection
  ;; a poll refresh keeps the open row highlighted, and each row link preserves
  ;; the view-state so selecting one lands on the SAME list.
  (let [html (views/workstreams-fragment {:groups [{:project "brian" :grouped sample-grouped}]
                                          :selection {:project "brian" :ws-id "w3"}
                                          :scope "all"})]
    (is (str/includes? html "gate-card sel") "selected row keeps its highlight")
    (is (str/includes? html "sel=brian:w3"))
    (is (not (str/includes? html "source=")) "no source filter in row links")))

(deftest workstream-pane-shows-ledger-report-and-environment
  ;; The pane shows the ledger summary + report, and — bound to the resolved
  ;; environment session — its Open-app link. One environment, no session table.
  (let [ws   (assoc sample-ws :environment {:name "auto"} :history? true
                    :report {:format :markdown :kind :triage :at "t" :title "Verdict"
                             :markdown "# Verdict\n\nbug — reproduced."})
        html (views/workstream-pane ws {"auto" {:state :running :url "http://auto.brian.localhost:3142"}})]
    (is (str/includes? html "BR-7"))
    (is (str/includes? html "investigating"))            ; ledger summary status
    (is (str/includes? html "bug — reproduced."))        ; report markdown
    (is (str/includes? html "auto"))                     ; environment session named
    (is (str/includes? html "http://auto.brian.localhost:3142")))) ; env Open-app link

(deftest workstream-pane-environment-running-shows-open-and-stop
  (let [ws   (assoc sample-ws :environment {:name "me"})
        html (views/workstream-pane ws {"me" {:state :running :url "http://me.brian.localhost:3142"}})]
    (is (str/includes? html "Environment"))              ; the environment section
    (is (str/includes? html "Open app"))
    (is (str/includes? html "http://me.brian.localhost:3142"))
    (is (str/includes? html "/workstreams/brian/ws-1/sessions/me/dev/stop"))
    (is (str/includes? html "id=\"ws-pane\""))
    (is (str/includes? html "/_fragment/workstream/brian/ws-1"))))  ; pane interval poll

(deftest workstream-pane-environment-down-shows-start
  (let [ws   (assoc sample-ws :environment {:name "me"})
        html (views/workstream-pane ws {"me" {:state :down}})]
    (is (str/includes? html "/workstreams/brian/ws-1/sessions/me/dev/start"))))

(deftest workstream-pane-environment-failed-shows-retry-and-error
  (let [ws   (assoc sample-ws :environment {:name "me"})
        html (views/workstream-pane ws {"me" {:state :failed :error-msg "boom: port never opened"}})]
    (is (str/includes? html "retry"))
    (is (str/includes? html "boom: port never opened"))
    (is (str/includes? html "/workstreams/brian/ws-1/sessions/me/dev/start"))))   ; retry POSTs to start

(deftest workstream-pane-environment-says-what-its-start-warned-of
  (doseq [state [:running :down :starting]]
    (let [html (views/workstream-pane (assoc sample-ws :environment {:name "me"})
                                      {"me" {:state state :warning "files may be missing there"}})]
      (is (str/includes? html "files may be missing there") (name state)))))

(deftest workstream-pane-shows-a-failed-gate-action-above-the-buttons
  ;; A gate resolve fails asynchronously, and this 3s-polled pane is what replaces
  ;; the optimistic confirm fragment — so it must carry the reason, or the click
  ;; reads as a no-op.
  (let [html (views/workstream-pane
              (assoc sample-ws :error-msg "Apply failed: http 400") {})]
    (is (str/includes? html "Apply failed: http 400"))
    (is (str/includes? html "action-err"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/apply")
        "the Apply button stays clickable — the failure is retryable")))

(deftest workstream-pane-hides-a-gate-error-on-a-read-back-entry
  (let [html (views/workstream-pane
              (assoc sample-ws :error-msg "Apply failed: http 400" :on-latest? false) {})]
    (is (not (str/includes? html "Apply failed: http 400"))
        "older ledger entries are read-back — no live action, so no live error")))

(deftest workstream-pane-no-dev-env-card
  ;; the standalone weight-gated card is gone
  (let [html (views/workstream-pane sample-ws {})]
    (is (not (str/includes? html "No dev environment yet")))))

(deftest workstream-pane-empty-when-nil
  (is (str/includes? (views/workstream-pane nil nil) "Select a workstream")))

(deftest workstream-pane-environment-shows-machine-facts
  (let [html (views/workstream-pane
              {:project "p" :ws-id "w" :origin :scratch :stage :in-progress :label "L"
               :environment {:name "s1" :weight :heavy}
               :sessions [{:name "s1" :autonomy-level :interactive :parked? false :status :up}]}
              {"s1" {:state :running :url "http://s1.p.localhost"}}
              {"s1" {:live? true :container "nido-t-p-s1"}})]
    (is (str/includes? html "http://s1.p.localhost"))
    (is (str/includes? html "nido-t-p-s1") "the container it runs in")
    (is (str/includes? html "restart"))))

(deftest a-running-session-without-an-app-offers-none-to-open
  (let [pane (fn [state]
               (views/workstream-pane (assoc sample-ws :environment {:name "me"}) {"me" state}))
        with (pane {:state :running :url "http://me.brian.localhost"})
        without (pane {:state :running :url nil})]
    (is (re-find #"<a[^>]*href=\"http://me.brian.localhost\"[^>]*>Open app" with))
    (is (not (str/includes? without "Open app")))
    (doseq [html [with without] verb ["stop" "restart"]]
      (is (str/includes? html (str "/workstreams/brian/ws-1/sessions/me/dev/" verb))))))

(deftest pane-renders-single-environment-block
  (let [ws  {:project "brian" :ws-id "ws-1" :origin :notion :stage :in-progress
             :label "BR-1 · x" :environment {:name "impl-br-1" :weight :heavy}
             :sessions [{:name "impl-br-1" :autonomy-level :interactive}]}
        html (views/workstream-pane ws
                                    {"impl-br-1" {:state :running :url "http://localhost:3100"}}
                                    {"impl-br-1" {:container "nido-t-brian-impl-br-1"}})]
    (is (str/includes? html "Environment") "an Environment section, not Sessions")
    (is (not (str/includes? html "<table")) "no session table")
    (is (str/includes? html "http://localhost:3100") "the environment URL is shown")))

(deftest pane-environment-empty-state
  (let [ws  {:project "brian" :ws-id "ws-1" :origin :notion :stage :triage
             :label "BR-1 · x" :environment nil :sessions []}
        html (views/workstream-pane ws {} {})]
    (is (str/includes? html "no runnable version") "empty state when no environment")))

(deftest workstreams-page-has-shell-and-poll
  (let [html (views/workstreams-page {:active :workstreams :needs-count 0 :daemon {:state :up}
                                      :scope "all" :projects []}
                                     {:scope "all" :selection nil
                                      :groups [{:project "brian" :grouped sample-grouped}]})]
    (is (str/includes? html "side-link active"))
    (is (str/includes? html "/_fragment/workstreams"))))

(deftest workstreams-page-poll-carries-scope
  ;; The 5s poll's @get URL is built by screen-query too (see workstreams-page,
  ;; the .inbox data-on-interval). Assert on the @get(...) substring itself —
  ;; not merely that "scope=brian" appears somewhere in the page, which the rail
  ;; alone would satisfy — so a regression that drops the scope from the poll
  ;; fails here.
  (let [html (views/workstreams-page {:active :workstreams :needs-count 0 :daemon {:state :up}
                                      :scope "brian" :projects []}
                                     {:scope "brian" :selection nil
                                      :groups [{:project "brian" :grouped sample-grouped}]})]
    (is (str/includes? html "@get(&apos;/_fragment/workstreams?scope=brian&apos;)")
        "hiccup escapes the quote to &apos; in the rendered attribute")))

(deftest workstreams-page-renders-no-filter-chrome
  ;; The source + facet chips are gone: no filter row, no Source label. The
  ;; :scratch in-progress row is no longer hidden behind source=notion — it's
  ;; on the board (see workstreams-fragment-leaves-intake-off-the-board).
  (let [html (views/workstreams-page {:active :workstreams :needs-count 0 :daemon {:state :up}
                                      :scope "all" :projects []}
                                     {:scope "all" :selection nil
                                      :groups [{:project "brian" :grouped sample-grouped}]})]
    (is (not (str/includes? html "filter-row")))
    (is (not (str/includes? html "filter-label")))
    (is (not (str/includes? html ">Source<")))))

;; ---------------------------------------------------------------------------
;; Ops panel — ambient chrome behind the rail health dot
;; ---------------------------------------------------------------------------

(deftest every-ops-action-carries-the-pages-scope
  ;; An ops action answers with the top bar's counts; without the page's scope they would be read
  ;; for whichever project the focus cookie last named, which another tab may have moved.
  (doseq [halt [nil {:source :person}]]
    (let [html  (str/replace
                 (views/ops-panel-fragment
                  {:scope    "nido"
                   :daemon   {:state :up}
                   :halt     halt
                   :breakers [{:project :brian :trigger :t :info {:tripped? true :disabled-by-user? true}}]
                   :triggers {:brian [{:name :one-off :payload "{}"}]}
                   :fleet    {:sessions 1 :in-use 1 :machine 10 :over? false
                              :candidates [{:project "brian" :session "s" :bytes 1 :idle-ms 0}]}})
                 #"&#39;|&apos;" "'")
          posts (re-seq #"@post\('([^']*)'\)" html)]
      (is (<= 5 (count posts)) "halt or resume, both breaker levers, the fire and the fleet's down")
      (doseq [[_ url] posts]
        (is (str/ends-with? url "?scope=nido") url)))))

(deftest ops-panel-renders-daemon-halt-breakers-and-fire
  (let [html (views/ops-panel-fragment
              {:daemon   {:state :breaker :heartbeat-at "2026-07-21T10:00:00Z"}
               :halt     nil
               :breakers [{:project :brian :trigger :triage-new
                           :info {:consecutive-failures 3 :tripped? true}}
                          {:project :brian :trigger :smoke-new-reports
                           :info {:disabled-by-user? true :note "automated triage stopped for now"}}]
               :triggers {:brian [{:name :one-off :payload "{}"}
                                  {:name :with-args :payload "{\"u\":\"{{event/url}}\"}"}
                                  {:name :two-part-name :payload "{\"u\":\"{{event/page-url}}\"}"}]}})]
    (is (str/includes? html "id=\"ops-panel\""))
    (is (str/includes? html "/ops/halt"))
    (is (str/includes? html "/ops/breakers/brian/triage-new/clear"))
    ;; A pause is a person's decision: it shows why, and offers resume — never clear, which would
    ;; read as a repair and lift it (2026-10-27: four pauses lifted that way, notes left behind).
    (is (str/includes? html "paused by you — automated triage stopped for now"))
    (is (str/includes? html "/ops/breakers/brian/smoke-new-reports/resume"))
    (is (not (str/includes? html "/ops/breakers/brian/smoke-new-reports/clear")))
    (is (not (str/includes? html "/ops/breakers/brian/triage-new/resume")))
    (is (str/includes? html "/ops/fire/brian/one-off"))
    (is (str/includes? html "/ops/fire/brian/with-args"))
    ;; hyphenated trigger/placeholder names must sanitize to JS-identifier-safe
    ;; signal names — the ONE place that mapping is built (views/fire-signal).
    (is (str/includes? html "fire_two_part_name_page_url"))))

(deftest rail-health-toggles-the-ops-panel
  (let [html (str (h/html (#'views/rail-health {:state :up})))]
    (is (str/includes? html "$opsOpen"))))

(deftest gate-action-confirm-reply-targets-the-pane
  (let [html (views/gate-action-confirm-fragment :reply "brian" "ws-1" "ws-pane")]
    (is (str/includes? html "id=\"ws-pane\""))
    (is (str/includes? html "Resuming"))))

(deftest gate-action-confirm-renders-per-action-message-and-follow-links
  (doseq [[action needle] [[:promote "Promoting"] [:apply "Applying"] [:dismiss "Dismissed"]
                           [:drop "Dropped"] [:done "done"] [:reply "Resuming"]]]
    (let [html (views/gate-action-confirm-fragment action "brian" "ws-1" "ws-pane")]
      (is (str/includes? html needle) (str action " message"))
      (is (str/includes? html "/workstreams/brian/ws-1") (str action " links to the workstream"))
      (is (str/includes? html "/workstreams") (str action " links to workstreams"))))
  (let [html (views/gate-action-confirm-fragment :wat "brian" "ws-1" "ws-pane")]
    (is (str/includes? html "id=\"ws-pane\""))))

(deftest gate-card-shows-resume-error-badge
  (let [g (assoc sample-gate :resume-error {:reason :resume-failed :message "exec failed"})
        html (views/needs-fragment (needs-screen [g]))]
    (is (str/includes? html "resume failed"))
    (is (str/includes? html "exec failed"))))

(deftest shell-renders-chrome-with-active-and-badge
  (let [html (views/shell {:active :workstreams :title "Legacy"
                           :tally (tally-of [sample-gate sample-gate sample-gate])
                           :daemon {:state :up} :scope "brian" :projects ["brian" "nido"]}
                          [:p "body-here"])]
    ;; the top bar: the needs kinds, the menu with Operations and Development
    (is (str/includes? html "href=\"/operations\""))
    (is (str/includes? html "href=\"/development\""))
    ;; the sidebar: every slice, the active one highlighted
    (doseq [label ["Domain" "Functionality" "Structure" "Presentation" "Legacy"]]
      (is (str/includes? html label)))
    (is (str/includes? html "side-link active"))
    (is (not (str/includes? html "All projects")) "there is no all-project view")
    ;; live needs badges + counts
    (is (str/includes? html "id=\"rail-needs-ask\">3<"))
    ;; daemon dot
    (is (str/includes? html "id=\"rail-health\""))
    (is (str/includes? html "dot-up"))
    (is (str/includes? html "body-here"))))

(deftest shell-ops-poll-carries-the-focus
  ;; The counts it patches are the focused project's.
  (let [html (views/shell {:active :workstreams :title "t"
                           :daemon {:state :up} :scope "brian" :projects []}
                          [:p "body"])]
    (is (str/includes? html "@get(&apos;/_fragment/ops?scope=brian&apos;)"))))

(deftest rail-status-fragment-has-both-live-bits
  (let [html (views/rail-status-fragment {:scope "brian" :tally (tally-of [sample-gate sample-gate])
                                          :daemon {:state :halted}})]
    (is (str/includes? html "id=\"rail-needs-ask\">2<"))
    (is (str/includes? html "id=\"rail-health\""))
    (is (str/includes? html "dot-halted"))))

(def ^:private two-projects
  "A tally over two projects: brian has an ask, two landings and an unread chat; nido has a system
   error; fukan has nothing."
  (tally-of [sample-gate
             (assoc sample-gate :ws-id "ws-2" :needs :landing)
             (assoc sample-gate :ws-id "ws-3" :needs :landing)
             (assoc sample-gate :project "nido" :ws-id "ws-4" :needs :system-error)]
            :unseen #{{:project "brian" :ws-id "ws-5"}}))

(deftest the-top-bar-shows-an-icon-per-kind-for-the-focused-project
  (let [html (views/shell {:active :workstreams :title "t" :tally two-projects
                           :daemon {:state :up} :scope "brian" :projects ["brian" "nido" "fukan"]}
                          [:p "body"])
        links (re-seq #"<a aria-label=\"([^\"]+)\" class=\"topbar-link kind-link\" href=\"([^\"]+)\">(.*?)</a>" html)]
    (is (= ["Asks" "Landings" "System errors" "Unread chats"] (map second links)) "four icons, in order")
    (is (= ["/?scope=brian&amp;kind=ask" "/?scope=brian&amp;kind=landing"
            "/?scope=brian&amp;kind=system-error" "/?scope=brian&amp;kind=chat"]
           (map #(nth % 2) links))
        "each links to its kind's list for the focused project")
    (doseq [[k n] {:ask 1 :landing 2 :system-error 0 :chat 1}]
      (is (str/includes? html (str "id=\"rail-needs-" (name k) "\">" n "<"))
          "each counts the focused project's items of its kind alone"))
    (is (str/includes? html "class=\"rail-badge zero\" id=\"rail-needs-system-error\"")
        "an empty kind keeps its icon, with the zero-style count")
    (doseq [k [:ask :landing :system-error :chat]]
      (is (str/includes? html (str "kind-mark kind-" (name k)))))))

(deftest the-drop-down-marks-each-project-the-person-is-needed-in
  (let [html (views/shell {:active :workstreams :title "t" :tally two-projects
                           :daemon {:state :up} :scope "brian" :projects ["brian" "nido" "fukan"]}
                          [:p "body"])
        entry #(second (re-find (re-pattern (str "(?s)id=\"switcher-needs-" % "\">(.*?)</span></a>")) html))]
    (is (str/includes? (entry "brian") "class=\"needs\"") "a project with items carries the dot")
    (is (str/includes? (entry "brian") ">4<") "and its count summed over the kinds")
    (is (str/includes? (entry "nido") ">1<"))
    (is (not (str/includes? (str (entry "fukan")) "needs")) "a project with none carries no dot"))
  (let [html (views/shell {:active :workstreams :title "t"
                           :tally (tally-of [] :unavailable {"nido" "no core"})
                           :daemon {:state :up} :scope "brian" :projects ["brian" "nido"]}
                          [:p "body"])]
    (is (re-find #"id=\"switcher-needs-nido\".*?switcher-count unread[^>]*>0\?<" html)
        "an unread project's entry is marked not fully read")))

(deftest the-live-bits-patch-every-count-and-entry-from-the-tally
  (let [html (views/rail-status-fragment {:scope "brian" :tally two-projects :projects ["brian" "nido"]
                                          :daemon {:state :up}})]
    (doseq [k [:ask :landing :system-error :chat]]
      (is (str/includes? html (str "id=\"rail-needs-" (name k) "\""))))
    (is (str/includes? html "id=\"switcher-needs-brian\""))
    (is (str/includes? html "id=\"switcher-needs-nido\""))))

(deftest a-page-whose-list-does-not-patch-the-counts-polls-them
  (let [ctx {:daemon {:state :up} :scope "brian" :projects [] :tally (tally-of [])}]
    (is (str/includes? (views/development-page ctx) "/_fragment/rail?scope=brian"))
    (is (not (str/includes? (views/needs-page ctx (needs-screen [])) "/_fragment/rail"))
        "Needs you's own poll patches them")))

(deftest sidebar-links-carry-the-focus
  (let [html (str (h/html (#'views/sidebar {:active :needs :scope "brian"})))]
    (is (re-find #"href=\"/structure\?scope=brian\"" html))
    (is (re-find #"href=\"/workstreams\?scope=brian\"" html))
    (is (not (str/includes? html "side-link active")) "no slice is active off a slice")
    (is (re-find #"Legacy</a><hr class=\"side-divider\" /><a[^>]*>Domain" html)
        "the board comes first, divided from the slices")))

(deftest switcher-stays-on-the-slice
  (let [on-slice (str (h/html (#'views/project-switcher {:active :structure :scope "brian" :projects ["brian" "nido"]})))
        off      (str (h/html (#'views/project-switcher {:active :operations :scope "brian" :projects ["brian" "nido"]})))]
    (is (re-find #"href=\"/structure\?scope=nido\"" on-slice) "picking a project keeps the slice")
    (is (re-find #"href=\"/workstreams\?scope=nido\"" off) "off a slice it opens the board")))

(deftest slice-page-points-at-the-board
  (let [html (views/slice-page {:needs-count 0 :daemon {:state :up} :scope "brian" :projects ["brian"]}
                               :domain)]
    (is (str/includes? html "<h1>Domain</h1>"))
    (is (re-find #"href=\"/workstreams\?scope=brian\">Legacy</a> holds" html))))

(deftest the-board-is-named-legacy-in-one-place
  ;; The slices table names the board; every page that shows the name reads it from there.
  (let [src (slurp "src/nido/ui/views.clj")]
    (is (= 1 (count (re-seq #"\"Legacy\"" src))) "Legacy is written once, in the slices table")
    (is (not (re-find #"\"Scratch\"" src)) "no page still names the board Scratch")))

(deftest development-page-has-the-catalog-tile
  (let [html (views/development-page {:needs-count 0 :daemon {:state :up} :scope "brian" :projects []})]
    (is (str/includes? html "href=\"/_catalog\""))
    (is (str/includes? html "UI Catalog"))))

(def ^:private ledger-entries
  [{:seq 2 :kind :impl   :at "2026-06-19T00:00:00Z" :title "Draft PR"}
   {:seq 1 :kind :triage :at "2026-06-18T00:00:00Z" :title "Verdict"}])

(deftest workstream-pane-shows-the-ledger-with-nothing-open
  ;; With History expanded: the ledger, whole, and no viewer. work/workstream
  ;; hands over no :report unless the reader asked for one.
  (let [html (views/workstream-pane (assoc sample-ws :entries ledger-entries :history? true) {})]
    (is (str/includes? html "ledger-index"))
    (is (str/includes? html "Draft PR"))
    (is (str/includes? html "Verdict"))
    (is (str/includes? html "?entry=1") "every row is a click target…")
    (is (str/includes? html "?entry=2") "…including the newest")
    (is (not (str/includes? html "ledger-row sel")) "no row is highlighted")
    (is (not (str/includes? html "viewer-bar")) "and no viewer is open")))

(deftest workstream-pane-strikes-a-superseded-row-but-keeps-it-reachable
  ;; A superseded design record stays in the ledger on purpose (/design §5). Two
  ;; rows both reading "design" read as a double-write, so the amended one is
  ;; struck and badged — and still clickable, because it is history to read back,
  ;; not history to hide.
  (let [html (views/workstream-pane
              (assoc sample-ws :history? true :entries
                     [{:seq 6 :kind :design :at "2026-08-25T00:00:00Z" :title "With the partition"}
                      {:seq 5 :kind :design :at "2026-08-25T00:00:00Z" :title "Bespoke replay"
                       :superseded-by 6}])
              {})]
    (is (str/includes? html "ledger-row superseded") "the amended row is marked")
    (is (str/includes? html "superseded by 6") "and names what replaced it")
    (is (str/includes? html "?entry=5") "still a click target — it is read-back, not hidden")
    (is (= 1 (count (re-seq #"ledger-row superseded" html)))
        "only the amended row; the amending one is current")))

(deftest workstream-pane-leaves-an-unamended-ledger-unmarked
  (let [html (views/workstream-pane (assoc sample-ws :entries ledger-entries :history? true) {})]
    (is (not (str/includes? html "superseded"))
        "no back-reference, no badge — the ordinary ledger is untouched")))

(deftest workstream-pane-indexes-a-single-entry-ledger-too
  ;; Nothing opens itself, so the index is the only way in — skipping it for a
  ;; one-entry ledger would strand that entry.
  (let [html (views/workstream-pane
              (assoc sample-ws :history? true
                     :entries [{:seq 1 :kind :impl :at "t" :title "Solo"}]) {})]
    (is (str/includes? html "ledger-index"))
    (is (str/includes? html "Solo"))))

(deftest workstream-pane-opens-a-report-in-a-closable-viewer
  (let [ws   (assoc sample-ws
                    :selected-seq 2
                    :history? true
                    :entries ledger-entries
                    :report {:format :markdown :kind :impl :at "t" :title "Draft PR"
                             :markdown "# Draft PR\n\nopened it."})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "ledger-index") "the ledger stays put under the viewer")
    (is (str/includes? html "ledger-row sel") "seq 2 highlighted")
    (is (str/includes? html "viewer-bar"))
    (is (str/includes? html "opened it.") "the open report's body")
    (is (str/includes? html "viewer-close"))
    (is (str/includes? html "viewer-close\" data-on:click=\"@get(&apos;/_fragment/workstream/brian/ws-1?history=1&apos;)")
        "closing drops ?entry and keeps the rest of the position — History stays open")))

(deftest workstream-pane-poll-url-carries-the-reading-position
  (let [ws   (assoc sample-ws :selected-seq 2 :open-rounds #{3 1} :entries ledger-entries)
        html (views/workstream-pane ws {})]
    (is (str/includes? html "/_fragment/workstream/brian/ws-1?entry=2&amp;rounds=1,3")
        "the 3s self-poll re-requests the reader's exact position, so the refresh
         lands them back on the entry they opened with the rounds they unfolded")))

(deftest workstream-pane-at-rest-polls-the-bare-url
  (let [html (views/workstream-pane (assoc sample-ws :entries ledger-entries) {})]
    (is (str/includes? html "data-live=\"3:/_fragment/workstream/brian/ws-1\"")
        "nothing open → nothing in the pushed fragment's query string")
    (is (str/includes? html "@get(&apos;/_fragment/workstream/brian/ws-1&apos;)")
        "and the poll standing in for the stream asks the same")))

(deftest workstream-pane-renders-design-card
  (let [ws   (assoc sample-ws :report
                    {:format     :design
                     :summary    "Rounding moves to a single point."
                     :shape      "One rounding boundary at the order aggregate."
                     :invariants ["a total is rounded exactly once"]
                     :standing   {:relation :challenges :note "money math needs an accumulator"}
                     :baseline   {:seq 2 :relation :revisit
                                  :breaks ["the aggregate is the only summing path"]
                                  :note "invoices need their own total"}
                     :layers     [{:claim "extract the total aggregate" :mode :judgment}]
                     :effort     :M})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "Design"))
    (is (str/includes? html "challenges"))
    (is (str/includes? html "money math needs an accumulator"))
    (is (str/includes? html "Invariants"))
    (is (str/includes? html "a total is rounded exactly once"))
    (is (str/includes? html "Intended layers"))
    (is (str/includes? html "revisit") "the relation to the current design is a chip of its own")
    (is (str/includes? html "against baseline entry 2"))
    (is (str/includes? html "the aggregate is the only summing path")
        "a :revisit shows what it breaks — that is what makes it a decision")
    (is (str/includes? html "invoices need their own total"))))

(deftest workstream-pane-still-renders-a-pre-baseline-design-card
  (let [ws   (assoc sample-ws :report
                    {:format     :design
                     :summary    "Rounding moves to a single point."
                     :shape      "One rounding boundary at the order aggregate."
                     :invariants ["a total is rounded exactly once"]
                     :standing   {:relation :conforms}
                     :assumes    [{:about "line totals computed per-item"
                                   :read ["src/order/calc.clj"]
                                   :drift "per-line rounding was copied, never decided"}]
                     :effort     :M})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "Design"))
    (is (str/includes? html "src/order/calc.clj") "the captured inference is present, if collapsed")
    (is (str/includes? html "drift from the stance:"))
    (is (not (str/includes? html "against baseline entry"))
        "no baseline to relate to, and nothing invented in its place")))

(deftest workstream-pane-renders-baseline-card
  (let [ws   (assoc sample-ws :report
                    {:format       :baseline
                     :area         "order totalling"
                     :bounded-by   "everything that reads or writes a money amount"
                     :shape        "The aggregate is the only thing that sums lines."
                     :load-bearing [{:property "the aggregate is the only summing path"
                                     :evidence ["src/order/aggregate.clj:12"]
                                     :drift    "invoice.clj re-sums defensively"}]
                     :extension-points [{:at  "the aggregate's reducer"
                                         :how "a new money kind adds a case"}]
                     :read         ["src/order/aggregate.clj"]
                     :unknowns     ["whether the CSV importer bypasses the aggregate"]})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "Baseline"))
    (is (str/includes? html "order totalling"))
    (is (str/includes? html "Bounded by:"))
    (is (str/includes? html "Load-bearing"))
    (is (str/includes? html "the aggregate is the only summing path")
        "the yardstick is never collapsed — a folded one is one nobody checks")
    (is (str/includes? html "src/order/aggregate.clj:12"))
    (is (str/includes? html "drift from the stance:"))
    (is (str/includes? html "Extension points"))
    (is (str/includes? html "not determined (1)")
        "the count is shown even folded: an empty unknowns is a smell, not a pass")))

(deftest workstream-pane-renders-baseline-health-grouped-by-axis
  (let [ws   (assoc sample-ws :report
                    {:format       :baseline
                     :area         "order totalling"
                     :bounded-by   "everything that reads or writes a money amount"
                     :shape        "The aggregate is the only thing that sums lines."
                     :load-bearing [{:property "the aggregate is the only summing path"
                                     :evidence ["src/order/aggregate.clj:12"]}]
                     :health       [{:id "invoice-resums"
                                     :observation "two summing paths where the design claims one"
                                     :axis :design
                                     :evidence ["src/order/invoice.clj:88"]}
                                    {:id "importer-untested"
                                     :observation "no test covers importer rounding"
                                     :axis :implementation
                                     :evidence ["src/order/import.clj:14"]
                                     :invisibly-incomplete? true}]
                     :read         ["src/order/aggregate.clj"]
                     :unknowns     []})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "Design health"))
    (is (str/includes? html "Implementation health"))
    (is (str/includes? html "invoice-resums"))
    (is (str/includes? html "src/order/invoice.clj:88"))
    (is (str/includes? html "invisibly incomplete"))
    (is (< (str/index-of html "Design health") (str/index-of html "Implementation health"))
        "design health leads — it is the half that can change the declared relation")))

(deftest workstream-pane-renders-a-baseline-review
  (let [ws   (assoc sample-ws :report
                    {:format :baseline-review :verdict :falsified :baseline-seq 3
                     :reason "invoice.clj sums lines directly"
                     :confirmed ["line amounts are never rounded in place"]
                     :findings [{:cites ["the aggregate is the only summing path"]
                                 :claim "invoice.clj sums lines directly"
                                 :evidence ["src/order/invoice.clj:88"]}]})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "Baseline review"))
    (is (str/includes? html "falsified"))
    (is (str/includes? html "the aggregate is the only summing path"))
    (is (str/includes? html "src/order/invoice.clj:88"))
    (is (str/includes? html "Re-survey")
        "falsified means the premise was wrong, not the design — and the two
         have different remedies")))

(deftest workstream-pane-never-folds-what-the-decision-round-derived
  (let [ws   (assoc sample-ws :report
                    {:format :design-decision :recommend :proceed :design-seq 4
                     :reason "nothing derivable blocks it"
                     :checks [{:check :relation-honest :held? true :note "within holds"}
                              {:check :goal-served :held? false
                               :note "a smaller design would also serve it"}]
                     :asks "worth doing now, at M?"})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "Design decision"))
    (is (str/includes? html "Derived — already ruled on"))
    (is (str/includes? html "relation-honest"))
    (is (str/includes? html "a smaller design would also serve it"))
    (is (str/includes? html "For you to decide"))
    (is (str/includes? html "worth doing now, at M?"))
    (is (not (str/includes? html "<details" ))
        "a reader who cannot see what was already ruled out has been handed an
         unreduced question after all")))

(deftest workstream-pane-renders-a-verdict-with-broken-load-bearing-properties
  (let [ws   (assoc sample-ws :report
                    {:format :design-verdict :verdict :invalidated :round 3
                     :reason "the change moved summing into the invoice reader"
                     :invariants-broken [{:invariant "a total is rounded exactly once"
                                          :finding "invoice re-rounds"}]
                     :load-bearing-held ["a line item's amount is never rounded in place"]
                     :load-bearing-broken [{:invariant "the aggregate is the only summing path"
                                            :finding "invoice.clj sums lines directly"}]
                     :findings-classified [{:finding "invoice re-rounds" :as :baseline}]
                     :needs "is the aggregate still the only summer?"})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "Broken without being declared"))
    (is (str/includes? html "the aggregate is the only summing path")
        "shown unfolded — a property broken without being declared is the
         finding, not a detail behind a fold")
    (is (str/includes? html "invoice.clj sums lines directly"))
    (is (str/includes? html "still standing (1)"))
    (is (str/includes? html "[baseline]") "the premise classification is visible")))

(deftest workstream-pane-renders-implementation-plan-card
  (let [ws   (assoc sample-ws :report {:format :implementation-plan :summary "Round on the total."
                                       :direction "Round once on the order total" :effort :M
                                       :steps ["add a render test" "fix the calc"]})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "Implementation plan"))
    (is (str/includes? html "Round once on the order total"))
    (is (str/includes? html "Steps"))
    (is (str/includes? html "fix the calc"))))

(def ^:private review-report
  "A :review ledger event as work/hydrate hands it to the view: the verdict + counts
   the event carries, plus the :detail read back from the report.json it points at."
  {:format :review-report :at "2026-08-10T12:00:00Z" :status :converged
   :base "main" :base-rev "be771a41f567abcdef" :rounds 2 :fix-attempts 1
   :defects-settled 1 :findings-remaining 0 :targets-reviewed 2 :targets-skipped 0
   :report-path "/runs/review-1/report.json"
   :detail {:target {:cwd "/w" :base "main" :files ["src/a.clj" "src/b.clj"]}
            :rounds [{:round 1 :status "continued"
                      :phases [{:phase "review" :status "ok"
                                :overall-correctness "incorrect"
                                :findings [{:title "[P1] Backfill races the deploy"
                                            :body "the one-shot update runs early"
                                            :priority 1 :file "/w/src/a.clj"
                                            :line-start 32 :line-end 35}]}
                               {:phase "warden" :status "ok" :decision "continue"
                                :reason "a real correctness risk" :fix-findings [0]}
                               {:phase "fix" :status "ok" :commit "553c4779beef"
                                :fixed-count 1}]}
                     {:round 2 :status "clean"
                      :phases [{:phase "review" :status "ok"
                                :overall-correctness "correct" :findings []}
                               {:phase "warden" :status "ok" :decision "stop"}]}]}})

(defn- review-pane
  "The pane with `review-report` open at ledger entry 7, `rounds` unfolded."
  [rounds]
  (views/workstream-pane (assoc sample-ws :report review-report :selected-seq 7
                                :open-rounds rounds
                                :entries [{:seq 7 :kind :review :at "t" :title "Review"}])
                         {}))

(deftest workstream-pane-renders-review-rounds-folded
  (let [html (review-pane nil)]
    (is (str/includes? html "converged") "the verdict chip")
    (is (str/includes? html "2 rounds · 1 settled (1 dispatched) · 0 remaining"))
    (is (str/includes? html "be771a41f567") "base-rev, abbreviated")
    (is (str/includes? html "2 files changed") "target file count from the report")
    (is (str/includes? html "all 2 targets read this run")
        "the chip says `converged`; only this says how much of the stack it is
         a verdict on, and a card without it reads the same either way")
    (is (str/includes? html "Round 1"))
    (is (str/includes? html "Round 2"))
    ;; a folded round is its shape: what it found, and how it came out
    (is (str/includes? html "Backfill races the deploy") "the finding's title")
    (is (not (str/includes? html "[P1] Backfill"))
        "the priority prefix codex repeats in the title is dropped — the chip says it")
    (is (str/includes? html "1 finding · incorrect · → continue (fix 0) · commit 553c4779 · 1 fixed")
        "the round's phases, summarised on one line")
    ;; …and not its argument
    (is (not (str/includes? html "the one-shot update runs early")) "no finding body")
    (is (not (str/includes? html "a real correctness risk")) "no warden reasoning")
    (is (not (str/includes? html "src/a.clj:32-35")) "no locations")
    (is (str/includes? html "?entry=7&amp;rounds=1") "clicking Round 1 unfolds it")
    (is (str/includes? html "bb nido:runs:show review-1 :json true")
        "where the full report lives: the command that reads it from the core")))

(deftest workstream-pane-unfolds-the-rounds-the-reader-asked-for
  (let [html (review-pane #{1})]
    (is (str/includes? html "src/a.clj:32-35") "location, relative to the reviewed worktree")
    (is (str/includes? html "the one-shot update runs early") "the finding body")
    (is (str/includes? html "a real correctness risk") "the warden's reasoning")
    (is (str/includes? html "→ continue (fix 0)"))
    (is (str/includes? html "commit 553c4779"))
    (is (str/includes? html "?entry=7&amp;rounds=1,2")
        "round 2 is still folded — clicking it ADDS it, leaving round 1 open")
    (is (str/includes? html "@get(&apos;/_fragment/workstream/brian/ws-1?entry=7&apos;)")
        "and clicking round 1 again folds it back, leaving the entry open")))

(deftest workstream-pane-review-without-detail-still-shows-the-verdict
  ;; Run dirs get cleaned; the event's own counts must still render, and the pane
  ;; must say why there are no rounds rather than going blank.
  (let [html (views/workstream-pane
              (assoc sample-ws :report (dissoc review-report :detail)) {})]
    (is (str/includes? html "converged"))
    (is (str/includes? html "2 rounds · 1 settled (1 dispatched) · 0 remaining"))
    (is (str/includes? html "the core holds no sealed report of this loop"))
    (is (not (str/includes? html "Round 1")))))

(def ^:private blocker-with-options
  {:format  :blocker
   :summary "Enabling the dropdown makes the analytics-warning modal reachable."
   :needs   "A product decision on the Keep Old branch."
   :options [{:label "Drop Keep Old" :summary "Collapse the modal to Continue/Cancel."
              :consequence "Retires the /keep-old route." :recommended? true}
             {:label "Implement archive-and-clone" :summary "Build the archive path."
              :consequence "Needs a prior product call on what archived means."}]})

(deftest blocker-card-letters-its-options
  (let [html (views/workstream-pane (assoc sample-ws :report blocker-with-options) {})]
    (is (str/includes? html "Options"))
    (is (str/includes? html ">A<"))
    (is (str/includes? html ">B<"))
    (is (str/includes? html "Drop Keep Old"))
    (is (str/includes? html "Collapse the modal to Continue/Cancel."))
    (is (str/includes? html "Needs a prior product call")
        "the consequence is on the card — a choice between two summaries with no
         prices is not one a human can make from the gate")
    (is (str/includes? html "recommended"))))

(deftest a-lettered-gate-answers-in-one-click
  (let [gate (assoc sample-gate
                    :stage :in-progress
                    :report blocker-with-options
                    :actions [{:id :option-a :label "A" :title "Drop Keep Old"
                               :kind :mutation :style :primary}
                              {:id :option-b :label "B" :title "Implement archive-and-clone"
                               :kind :mutation :style :default}
                              {:id :reply :label "Reply" :kind :resume :style :default}])
        html (gate-in-pane gate)]
    (is (str/includes? html "/workstreams/brian/ws-1/gate/option-a"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/option-b"))
    (is (str/includes? html ">A</button>")
        "the button is the letter alone — the branch is on the card above it, and
         a button as wide as a sentence broke the row")
    (is (str/includes? html "title=\"Drop Keep Old\"")
        "…with the branch as the hover title, which costs no layout")
    (is (str/includes? html "textarea")
        "Reply survives beside the buttons — the answer that is none of them")))

(deftest an-option-button-posts-the-report-it-was-rendered-from
  (let [gate (assoc sample-gate
                    :stage :in-progress
                    :report (assoc blocker-with-options :seq 4)
                    :actions [{:id :option-a :label "A" :title "Drop Keep Old" :kind :mutation
                               :style :primary :seq 4}
                              {:id :reply :label "Reply" :kind :resume :style :default}])
        html (gate-in-pane gate)]
    (is (str/includes? html "/workstreams/brian/ws-1/gate/option-a?entry=4")
        "the letter means nothing except relative to the report that drew it, so
         the click names that report and the resolver can refuse a stale one")
    (is (not (str/includes? html "/workstreams/brian/ws-1/gate/reply?entry="))
        "only the option buttons carry a position — Reply is free text against
         whatever is current")))

(deftest the-resting-pane-offers-the-branches-without-opening-the-entry
  (let [ws   (assoc sample-ws
                    :stage :in-progress
                    :report nil                    ; nothing open — the pane at rest
                    :action-report (assoc blocker-with-options :seq 4)
                    :sessions [{:name "auto" :parked? true}])
        html (views/workstream-pane ws {})]
    (is (str/includes? html "/workstreams/brian/ws-1/gate/option-a?entry=4"))
    (is (str/includes? html "title=\"Drop Keep Old\"")
        "derived from the report, not a fixture: the button is the bare letter
         and the branch it answers is its title")
    (is (not (str/includes? html "/gate/done"))
        "and no Done — beside A/B it reads as an answer to the question")))

(deftest the-answer-reads-back-on-the-timeline
  (let [card (fn [r] (views/workstream-pane (assoc sample-ws :report r) {}))]
    (is (str/includes?
         (card {:format :blocker-answered :blocker-seq 2 :letter "B"
                :label "Declare it cumulative" :summary "Relabel the metric."
                :resumed "impl-fu-15"})
         "impl-fu-15"))
    (is (str/includes?
         (card {:format :blocker-answered :blocker-seq 2 :letter "B"
                :label "Declare it cumulative" :summary "Relabel the metric." :resumed nil})
         "no session was live to resume")
        "an answer nobody heard says so — the next session is what acts on it")))

(deftest answering-an-option-confirms-as-a-recorded-answer
  (let [msg (views/gate-action-confirm-fragment :option-b "brian" "ws-1" "ws-pane")]
    (is (str/includes? msg "Recording your answer"))
    (is (str/includes? msg "if one is still listening")
        "honest for the unparked case, which is the common one")))

(deftest workstream-pane-renders-blocker-completed-pr-cards
  (let [pane (fn [report] (views/workstream-pane (assoc sample-ws :report report) {}))]
    (is (str/includes? (pane {:format :blocker :summary "Waiting." :needs "Stripe key"}) "Blocker"))
    (is (str/includes? (pane {:format :blocker :summary "Waiting." :needs "Stripe key"}) "Stripe key"))
    (is (str/includes? (pane {:format :implementation-completed :summary "Done."
                              :artifacts [{:kind :pr :ref "o/r#1"}]}) "Artifacts"))
    (is (str/includes? (pane {:format :pr-opened :url "http://x/1" :title "Fix it"}) "Fix it"))))

;; ---------------------------------------------------------------------------
;; Shipping badge — :blocked is loud in the board fragment
;; ---------------------------------------------------------------------------

(deftest workstream-pane-renders-stage-actions-for-the-current-entry
  ;; sample-ws is :triage (origin :notion) with a parked "auto" session → Apply /
  ;; Dismiss / Reply, all POSTing to the pane-scoped resolve route (patches #ws-pane).
  ;; Dismiss is offered for Notion-origin rows same as any other origin.
  (let [html (views/workstream-pane (assoc sample-ws :on-latest? true) {})]
    (is (str/includes? html "Apply"))
    (is (str/includes? html "Dismiss") "Notion origin: Dismiss offered")
    (is (str/includes? html "Send &amp; resume"))                       ; free-text reply
    (is (str/includes? html "/workstreams/brian/ws-1/gate/apply"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/dismiss"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/reply"))
    (is (not (str/includes? html "\"/gate/"))
        "there is no home gate route to post to")))

(deftest workstream-pane-offers-reply-to-a-conductors-escalation
  ;; No agent is parked, but a conductor's escalation is owed the person's answer.
  (let [html (views/workstream-pane (assoc sample-ws :stage :in-progress :sessions [] :on-latest? true
                                                     :replyable? true) {})]
    (is (str/includes? html "/workstreams/brian/ws-1/gate/reply"))))

(deftest workstream-pane-hides-stage-actions-on-older-entries
  (let [html (views/workstream-pane (assoc sample-ws :on-latest? false) {})]
    (is (not (str/includes? html "/workstreams/brian/ws-1/gate/"))
        "an older ledger entry shows no live actions")))

(deftest workstream-pane-stage-actions-vary-by-stage
  ;; :ready → Promote / Drop regardless of parked-ness.
  (let [html (views/workstream-pane
              (assoc sample-ws :stage :ready :sessions [] :on-latest? true) {})]
    (is (str/includes? html "Promote"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/promote"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/drop"))
    (is (not (str/includes? html "/gate/apply")) ":ready offers no Apply")))

(deftest workstream-pane-unparked-notion-triage-offers-no-reply
  ;; :triage (origin :notion) with no parked session → the off-radar Dismiss and
  ;; the accept, which needs no agent. Reply is the only one withheld: it is the
  ;; one that reaches for a session that is not there.
  (let [html (views/workstream-pane
              (assoc sample-ws :stage :triage :sessions [] :on-latest? true) {})]
    (is (str/includes? html "/workstreams/brian/ws-1/gate/dismiss"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/apply"))
    (is (not (str/includes? html "Send &amp; resume")))))

(deftest workstream-pane-unparked-slack-triage-offers-no-reply
  ;; :triage (origin :slack) with no parked session → the same set a Notion row
  ;; gets, which is the point: the accept is gated on the report rather than on
  ;; the origin or on a session. Slack rows keep the local Dismiss (nothing else
  ;; drives them off the board).
  (let [html (views/workstream-pane
              (assoc sample-ws :origin :slack :stage :triage :sessions [] :on-latest? true) {})]
    (is (str/includes? html "/workstreams/brian/ws-1/gate/dismiss"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/apply"))
    (is (not (str/includes? html "Send &amp; resume")))))

(deftest workstream-pane-renders-incoming-actions
  ;; :incoming has no ledger entries → trivially the current state → Promote/Dismiss.
  (let [html (views/workstream-pane
              {:project "brian" :ws-id "ws-1" :origin :slack :stage :incoming
               :label "can you link it" :ledger nil :report nil :entries nil :sessions []}
              {})]
    (is (str/includes? html "Promote"))
    (is (str/includes? html "Dismiss"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/promote"))
    (is (str/includes? html "/workstreams/brian/ws-1/gate/drop"))))

(deftest confirm-fragment-covers-dismiss-and-restore
  (is (str/includes? (views/gate-action-confirm-fragment :restore "brian" "ws-9" "ws-pane")
                     "Restored"))
  ;; Pin the safety claim itself, not the word "Dismissed" — the OLD copy already
  ;; contained that, so asserting it tested nothing. This sentence is the
  ;; user-facing evidence for the branch's entire guarantee.
  (is (str/includes? (views/gate-action-confirm-fragment :dismiss "brian" "ws-9" "ws-pane")
                     "Nothing written to Notion")))

;; ---------------------------------------------------------------------------
;; Bare pane — a watched Notion page with no workstream behind it
;; ---------------------------------------------------------------------------


;; ---------------------------------------------------------------------------
;; Followable external links
;; ---------------------------------------------------------------------------

(def ^:private sample-links
  [{:adapter :notion :label "notion" :id "BR-7" :title "checkout off by a cent"
    :url "https://app.notion.com/p/checkout-abc"}
   {:adapter :github :label "PR" :id "o/r#12" :title "fix rounding"
    :url "https://github.com/o/r/pull/12"}])

(deftest gate-pane-lists-external-refs
  (let [html (gate-in-pane (assoc sample-gate :links sample-links))]
    (is (str/includes? html "href=\"https://app.notion.com/p/checkout-abc\""))
    (is (str/includes? html "href=\"https://github.com/o/r/pull/12\""))
    (is (str/includes? html "target=\"_blank\""))
    (is (str/includes? html "o/r#12"))
    (is (str/includes? html "link-k"))))

(deftest gate-pane-heading-links-to-the-primary-ref
  ;; the primary (first) ref's url appears twice: on the heading label and in the links row
  (let [html (gate-in-pane (assoc sample-gate :links sample-links))]
    (is (= 2 (count (re-seq #"https://app\.notion\.com/p/checkout-abc" html))))))

(deftest gate-pane-without-links-renders-a-plain-heading
  ;; ↗ is emitted only by pane-heading and links-row, and gate-pane renders no
  ;; environment block — so its absence proves both stayed plain.
  (doseq [[what gate] [["empty links" (assoc sample-gate :links [])]
                       ["absent links" sample-gate]]]
    (let [html (gate-in-pane gate)]
      (is (not (str/includes? html "link-k")) (str what ": no links row"))
      (is (not (str/includes? html "↗")) (str what ": heading label is not an anchor")))))

(deftest workstream-pane-lists-external-refs
  (let [html (views/workstream-pane (assoc sample-ws :links sample-links) {})]
    (is (str/includes? html "href=\"https://app.notion.com/p/checkout-abc\""))
    (is (str/includes? html "href=\"https://github.com/o/r/pull/12\""))
    (is (str/includes? html "link-k"))))

(deftest workstream-pane-heading-links-to-the-primary-ref
  (let [html (views/workstream-pane (assoc sample-ws :links sample-links) {})]
    (is (= 2 (count (re-seq #"https://app\.notion\.com/p/checkout-abc" html))))))

(deftest workstream-pane-without-links-renders-a-plain-heading
  ;; sample-ws carries no :environment, so the "Open app ↗" button is not rendered
  ;; either — ↗ is again unique to pane-heading and links-row here.
  (doseq [[what ws] [["empty links" (assoc sample-ws :links [])]
                     ["absent links" sample-ws]]]
    (let [html (views/workstream-pane ws {})]
      (is (not (str/includes? html "link-k")) (str what ": no links row"))
      (is (not (str/includes? html "↗")) (str what ": heading label is not an anchor")))))

;; ── A record this reader cannot parse ───────────────────────────────────────
;; Unmerged stacks writing kinds the running daemon has never heard of is a
;; normal condition here, not an anomaly: the daemon reads src/ once at startup.
;; So the common case gets an honest answer instead of a wall of raw EDN.

(deftest an-unknown-kind-says-the-reader-is-old-not-the-record-broken
  (let [ws   (assoc sample-ws :report
                    {:format :markdown :kind :design-decision
                     :degraded {:kind :design-decision :reason :unknown-kind}
                     :markdown "{:format :design-decision,\n :recommend :proceed}"})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "Not rendered by this reader"))
    (is (str/includes? html "has no schema for"))
    (is (str/includes? html "restart the"))
    (is (str/includes? html "<pre>")
        "the payload goes in a pre — md/render would read the EDN as prose")))

(deftest a-schema-mismatch-is-named-as-a-different-failure
  (let [ws   (assoc sample-ws :report
                    {:format :markdown :kind :baseline
                     :degraded {:kind :baseline :reason :schema-mismatch}
                     :markdown "{:format :baseline}"})
        html (views/workstream-pane ws {})]
    (is (str/includes? html "disagree about a kind they both know"))
    (is (not (str/includes? html "older than the entry"))
        "restarting fixes an unknown kind and does nothing for a mismatch —
         saying the wrong remedy is worse than saying none")))

(defn- baseline-review-pane
  "The workstream pane rendered around one baseline-review record."
  [record]
  (views/workstream-pane (assoc sample-ws :report record) {}))

(deftest a-baseline-that-holds-is-not-told-to-re-survey
  ;; The guard named :accurate, the verdict that :sufficient replaced, so the
  ;; EXPECTED outcome of every run rendered with "Re-survey" printed under it.
  (let [html (baseline-review-pane {:format :baseline-review :verdict :sufficient
                           :baseline-seq 3 :reason "it holds"})]
    (is (not (str/includes? html "Re-survey")))))

(deftest a-falsified-baseline-still-is
  (let [html (baseline-review-pane {:format :baseline-review :verdict :falsified
                           :baseline-seq 3 :reason "no"
                           :findings [{:cites ["c"] :claim "x"}]})]
    (is (str/includes? html "Re-survey"))
    (is (str/includes? html "Claims the code does not support"))))

(deftest a-gap-shows-what-it-blocks-and-what-it-needs
  (let [html (baseline-review-pane {:format :baseline-review :verdict :insufficient
                           :baseline-seq 3 :reason "true, and not enough"
                           :findings [{:blocks :decomposable :cites ["c"] :claim "x"
                                       :needs "what the renderer hides"}]})]
    (is (str/includes? html "Derivations this baseline cannot support"))
    (is (str/includes? html "decomposable"))
    (is (str/includes? html "what the renderer hides"))
    (is (not (str/includes? html "Claims the code does not support")))))

;; ── The pane leads with what currently holds ────────────────────────────────

(def ^:private a-pane
  "A workstream mid-arc: a baseline that took four revisions and held, a design
   approved on it. The shape the pane exists to make legible."
  {:ws-id "ws-1" :project "nido" :origin :notion :stage :in-progress
   :label "the pipeline"
   :position {:at :design-approved
              :next {:stage :implement :mode :working-copy}
              :intake :pickup}
   :holds {:intent {:seq 1 :revisions 1 :kind :intent
                    :record {:goal "drive a workstream to a draft PR"}}
           :baseline {:seq 8 :revisions 4 :verified? true
                    :record {:area "how position is represented"}}
           :design {:seq 10 :revisions 2 :premise 8 :decided? true :cleared? true
                    :record {:summary "one projection, one driver"}}}
   :entries [] :sessions [] :on-latest? true})

(deftest the-pane-states-the-position-once-in-its-heading
  (let [html (views/workstream-pane a-pane {})]
    (is (str/includes? html "Status — Approved"))
    (is (not (str/includes? html "next · ")) "no line restates what comes next")
    (is (not (str/includes? html "class=\"posn\"")))))

(deftest the-pane-states-each-standing-record-once-with-its-revision-count
  (let [html (views/workstream-pane a-pane {})]
    (is (str/includes? html "drive a workstream to a draft PR"))
    (is (str/includes? html "how position is represented"))
    (is (str/includes? html "one projection, one driver"))
    (is (str/includes? html "entry 8 · 4 revisions")
        "the count stands in for the four superseded records, which stay in the log")
    (is (str/includes? html "verified"))
    (is (str/includes? html "approved"))))

(deftest an-absent-record-renders-as-a-gap-rather-than-vanishing
  ;; The shape of the arc has to be legible from what is MISSING too — a
  ;; workstream with no design should not look like one whose design is offscreen.
  (let [html (views/workstream-pane (update a-pane :holds dissoc :design) {})]
    (is (str/includes? html "nothing committed to"))
    (is (str/includes? html "hold empty"))))

(deftest an-unverified-baseline-says-what-it-costs
  (let [html (views/workstream-pane
              (assoc-in a-pane [:holds :baseline :verified?] false) {})]
    (is (str/includes? html "not verified"))
    (is (str/includes? html "cannot be decided"))))

(deftest the-entry-by-entry-ledger-survives-underneath
  ;; The stage view is the answer; the log is the evidence, and removing it would
  ;; make a superseded record unreachable.
  (let [html (views/workstream-pane
              (assoc a-pane :history? true :entries
                     [{:seq 2 :kind :baseline :at "2026-08-01T00:00:00Z"
                       :title "baseline" :superseded-by 4}])
              {})]
    (is (str/includes? html "ledger-index"))
    (is (str/includes? html "superseded by 4"))))

;; ── The board row says where the pipeline is ────────────────────────────────

(def ^:private a-board-screen
  {:surface :workstreams :scope "all" :selection nil})

(defn- board-row
  [position & [needs-you?]]
  (block/render row/board-row "nido:ws-1"
                {:project "nido"
                 :row (cond-> {:ws-id "ws-1" :origin :notion :label "the pipeline" :stage :in-progress
                               :status (cond-> {:needs-you (boolean needs-you?) :owed-by (if needs-you? :person :agent)}
                                         needs-you? (assoc :needs :ask))}
                        position (assoc :position position))
                 :href (str "/workstreams" (#'views/screen-query a-board-screen {:sel "nido:ws-1"}))}
                {} (fn [& _] "#")))

(deftest a-row-states-its-position-and-what-would-move-it
  ;; The band could not: everything from authoring an intent to opening a draft
  ;; PR is :in-progress, so rows waiting on a baseline, on a decision and on a
  ;; person all read the same.
  (let [html (str (h/html (board-row {:at :baselined
                                      :next {:stage :design :mode :authoring}})))]
    (is (str/includes? html "Baseline written"))
    (is (str/includes? html "envision the design"))))

(deftest a-row-waiting-on-a-human-is-lit-and-one-that-is-not-is-muted
  (let [mine  (str (h/html (board-row {:at :blocked
                                       :next {:stage :answer-blocker :mode :human}} true)))
        plain (str (h/html (board-row {:at :blocked
                                       :next {:stage :answer-blocker :mode :human}} false)))
        nido' (str (h/html (board-row {:at :baselined
                                       :next {:stage :design :mode :authoring}})))]
    (is (str/includes? mine "pos pos-you")
        "the activity says the person owes the move — that is what a board is scanned for")
    (is (not (str/includes? plain "pos-you"))
        "the position's mode alone lights nothing: the activity says whether the person is needed")
    (is (not (str/includes? nido' "pos-you")))))

(deftest a-terminal-row-names-no-next-stage
  (let [html (str (h/html (board-row {:at :shipped :next nil})))]
    (is (str/includes? html "Merged"))
    (is (not (str/includes? html "→")))))

(deftest a-row-with-no-position-renders-as-it-always-did
  ;; A band nothing draws gets no projection computed for it.
  (let [html (str (h/html (board-row nil)))]
    (is (str/includes? html "the pipeline"))
    (is (not (str/includes? html "class=\"pos")))))

(deftest the-standing-records-are-stacked-and-shown-whole
  ;; Three columns fitted the cards on screen at the cost of the thing they are
  ;; for: a baseline's area or a design's summary runs to several sentences, and a
  ;; narrow column clamped at four lines showed a fragment — which reads as a
  ;; card with nothing to say rather than one that was cut off.
  ;;
  ;; Asserted on the stylesheet because that is where the truncation was. The
  ;; server always sent the whole string; nothing server-side could catch this.
  (let [css (views/shell {:body "" :title "t"})]
    (is (str/includes? css "flex-direction:column") "one card per row")
    (is (not (str/includes? css "line-clamp"))
        "and no clamp anywhere — the records are the point of the pane")
    (is (not (str/includes? css "white-space:pre-wrap"))
        "collapsed, because a record's line breaks come from the EDN a human typed")))

(def ^:private an-arc
  ;; The unit's spine, which is the one a pane draws: intent through
  ;; implementation, each stage's own review folded into the stage it reviews.
  {:stages [{:stage :intent  :state :done    :entries 1  :visits 1 :last-seq 1 :seqs [1]}
            {:stage :baseline :state :done   :entries 4  :visits 2 :last-seq 8
             :seqs [2 3 7 8]}
            {:stage :design  :state :current :entries 2  :visits 1 :last-seq 10
             :seqs [9 10]}
            {:stage :implementation :state :ahead :entries 0 :visits 0}]
   :excursions [{:stage :halt :entries 2 :last-seq 6 :seqs [5 6]}]})

(deftest the-arc-leads-the-pane-and-the-log-sits-under-history
  (let [html (views/workstream-pane (assoc a-pane :arc an-arc) {})
        at   (fn [h] (str/index-of html (str "<h2>" h)))]
    (is (< (at "Status") (str/index-of html "class=\"arc\"") (at "History"))
        "the arc is what the pane leads with, above the log of how it got there")
    (is (< (str/index-of html "class=\"arc\"") (str/index-of html "class=\"holds\""))
        "and above the standing records, which are what each stage produced")))

(deftest every-stage-renders-including-the-ones-with-nothing-in-them
  ;; A stage that produced nothing is a fact about the arc. Rendering only the
  ;; stages that fired would draw a shorter arc for every workstream and make the
  ;; shape unreadable across two of them.
  (let [html (views/workstream-pane (assoc a-pane :arc an-arc) {})]
    (doseq [s ["Intent" "Baseline" "Design" "Implementation"]]
      (is (str/includes? html s) (str s " has a row")))))

(deftest a-design-cleared-without-a-person-says-its-round-cleared-it
  (let [cleared (assoc-in a-pane [:holds :design :decided?] false)]
    (is (str/includes? (views/workstream-pane cleared {}) "cleared by its round"))
    (is (str/includes? (views/workstream-pane
                        (assoc-in cleared [:holds :design :cleared?] false) {})
                       "not yet cleared to build"))))

(deftest a-revisited-stage-says-so-and-a-once-through-stage-does-not
  ;; The count is the arc's reason to exist. Printing it on every row would bury
  ;; the one case it is for, because one visit is what almost every row says.
  (let [html (views/workstream-pane (assoc a-pane :arc an-arc) {})]
    (is (str/includes? html "2 visits") "baseline was returned to")
    (is (= 1 (count (re-seq #"arc-v" html)))
        "and nothing else claims a re-entry")))

(deftest an-empty-stage-is-not-a-click-target
  (let [html (views/workstream-pane (assoc a-pane :arc an-arc) {})]
    (is (str/includes? html "stage=baseline") "a stage with records opens")
    (is (not (str/includes? html "stage=review"))
        "one with none does not — the click would promise a section that opens empty")))

(deftest a-stage-the-work-went-past-reads-differently-from-one-not-reached
  (let [html (views/workstream-pane
              (assoc-in a-pane [:arc] (assoc-in an-arc [:stages 1]
                                                {:stage :baseline :state :skipped
                                                 :entries 0 :visits 0}))
              {})]
    (is (str/includes? html "arc-row skipped"))
    (is (str/includes? html "no record"))
    (is (str/includes? html "arc-row ahead"))))

(deftest a-stage-says-whether-it-runs-or-waits-on-you-by-its-mark
  (let [html (views/workstream-pane
              (assoc a-pane :doing {:source :claim :kind :diff-review}
                     :arc (assoc-in an-arc [:stages 3 :now] :running)) {})]
    (is (str/includes? html "arc-live"))
    (is (re-find #"class=\"arc-d\">· reviewing the diff<" html)
        "the running stage says what runs in it, once, on its own row"))
  (let [html (views/workstream-pane
              (assoc a-pane :arc (assoc-in an-arc [:stages 3 :now] :awaiting)) {})]
    (is (re-find #"arc-row \w+ awaiting" html))
    (is (str/includes? html "title=\"needs you\""))
    (is (not (str/includes? html "arc-live")) "a stage waiting on a person is not running"))
  (let [html (views/workstream-pane
              (assoc a-pane :doing {:source :core :activity :working} :arc an-arc) {})]
    (is (not (str/includes? html "doing-line")) "activity no stage carries draws no line")))

(deftest a-stage-that-no-longer-stands-says-so
  (let [html (views/workstream-pane
              (assoc a-pane :arc (assoc-in an-arc [:stages 3]
                                           {:stage :implementation :state :stale
                                            :entries 2 :visits 1 :last-seq 12
                                            :seqs [11 12]}))
              {})]
    (is (str/includes? html "arc-row stale"))
    (is (str/includes? html "2 records · no longer stands"))))

(deftest an-excursion-is-reported-beside-the-arc-not-in-it
  (let [html (views/workstream-pane (assoc a-pane :arc an-arc) {})]
    (is (str/includes? html "off the arc"))
    (is (str/includes? html "halt ×2"))
    (is (not (str/includes? html "arc-n\">halt"))
        "a halt is something that happened, not a place the work reached")))

(deftest an-expanded-stage-lists-its-own-records-and-nothing-else
  (let [html (views/workstream-pane
              (assoc a-pane :arc an-arc :open-stage :baseline
                     :entries [{:seq 10 :kind :design   :at "t" :title "the design"}
                               {:seq 8  :kind :baseline :at "t" :title "baseline four"}
                               {:seq 2  :kind :baseline :at "t" :title "baseline one"}])
              {})]
    (is (str/includes? html "arc-sub"))
    (is (str/includes? html "baseline four"))
    (is (str/includes? html "baseline one"))
    (is (not (str/includes? html "the design"))
        "the design entry belongs to another stage's slice")))

(deftest history-is-collapsed-by-default-and-says-how-much-is-behind-it
  (let [ws   (assoc a-pane :entries [{:seq 2 :kind :baseline :at "t" :title "b"}
                                     {:seq 1 :kind :intent :at "t" :title "i"}])
        html (views/workstream-pane ws {})]
    (is (str/includes? html "hist-head"))
    (is (str/includes? html "2 ledger entries"))
    (is (not (str/includes? html "ledger-index"))
        "the log is what a reader opens, not what they scroll past")
    (is (str/includes? html "history=1") "and one click away"))
  (let [html (views/workstream-pane
              (assoc a-pane :entries [{:seq 1 :kind :intent :at "t" :title "i"}]) {})]
    (is (str/includes? html "1 ledger entry") "singular")))

(deftest the-poll-carries-the-stage-and-the-history-fold
  ;; Everything the reader can move has to survive the 3s refresh, or the pane
  ;; closes what they opened under their cursor.
  (let [html (views/workstream-pane
              (assoc a-pane :arc an-arc :open-stage :design :history? true) {})]
    (is (str/includes? html "data-live=\"3:/_fragment/workstream/nido/ws-1?stage=design&amp;history=1\""))
    (is (str/includes? html "@get(&apos;/_fragment/workstream/nido/ws-1?stage=design&amp;history=1&apos;)"))))

(deftest a-workstream-with-no-placeable-record-renders-no-arc
  ;; A legacy ledger the vocabulary cannot read gets no arc rather than an arc of
  ;; eight empty stages, which would claim the work has not started.
  (let [html (views/workstream-pane (assoc a-pane :arc {:stages [] :excursions []}) {})]
    (is (not (str/includes? html "class=\"arc\"")))))

(deftest the-pane-separates-what-is-true-now-from-what-happened
  ;; They were one stream, so the standing records and the log of every
  ;; superseded revision of them read as the same kind of thing — which is the
  ;; confusion the standing records were added to end.
  (let [html (views/workstream-pane
              (assoc a-pane :history? true :entries
                     [{:seq 2 :kind :baseline :at "2026-08-01T00:00:00Z"
                       :title "baseline"}])
              {})
        at   (fn [h] (str/index-of html (str "<h2>" h)))]
    (is (every? some? [(at "Status") (at "History") (at "Environment")])
        "three sections")
    (is (< (at "Status") (at "History") (at "Environment")) "in that order")
    ;; what currently holds is above the log of how it got there
    (is (< (str/index-of html "class=\"holds\"") (at "History")))
    (is (> (str/index-of html "ledger-index") (at "History")))))

(deftest the-actions-sit-with-the-state-they-act-on
  ;; pane-action-bar reads the CURRENT report, never the entry a reader happens
  ;; to have open. Under the log they would read as actions on the thing being
  ;; read, which is the one thing they are not.
  (let [html (views/workstream-pane
              (assoc a-pane
                     :sessions [{:name "auto" :parked? true}]
                     :entries [{:seq 2 :kind :baseline :at "2026-08-01T00:00:00Z"
                                :title "baseline"}])
              {})]
    (when-let [bar (str/index-of html "action-bar")]
      (is (< bar (str/index-of html "<h2>History</h2>"))
          "actions belong to Now"))))

(deftest the-status-heading-carries-the-position
  ;; It was a bold word at the top of a section whose heading said nothing —
  ;; two lines to say one thing, and the heading was the emptier of them.
  (is (= "Status — Review not passed" (state/status-heading {:at :published})))
  (is (= "Status — Baseline written" (state/status-heading {:at :baselined})))
  (is (= "Status" (state/status-heading nil)) "no position, no dash"))

(deftest the-status-heading-says-when-the-person-is-waited-on
  (is (= "Status — Blocked · needs you · ask"
         (state/status-heading {:at :blocked} nil {:needs-you true :owed-by :person :needs :ask})))
  (is (= "Status — Release candidate · needs you · landing"
         (state/status-heading {:at :release-candidate} nil {:needs-you true :owed-by :person :needs :landing}))
      "a landing is said as a landing, not a question")
  (is (= "Status — Blocked" (state/status-heading {:at :blocked} nil {:needs-you false}))
      "a position alone says nothing about the person: the activity does")
  (is (= "Status — Asking you" (state/status-heading {:at :core-asking} nil {:needs-you true :needs :ask}))
      "a heading that already says so does not say it twice")
  (is (= "Status — Asking you · system error"
         (state/status-heading {:at :core-asking} nil {:needs-you true :needs :system-error}))
      "a conductor stopped on an error is no question, and the position says already who is needed")
  (is (= "Status — Asking you" (state/status-heading {:at :core-asking} nil {:needs-you true}))
      "an unnamed category adds nothing"))

(deftest a-merge-waiting-its-turn-reads-as-the-board-reads-it
  (let [doing  {:source :merge :phase :queued}
        status {:owed-by :machine :live false :stalled false :paused false :needs-you false}]
    (is (= "Status — Review not passed" (state/status-heading {:at :published} doing status))
        "the heading keeps the position; the merge's words are the mark's")
    (is (= "merging · queued" (last (state/state-mark status doing))) "the row's mark is the merge badge")
    (is (not (re-find #"st-mark\.live" (pr-str (state/state-mark status doing)))) "and no working dot")))

(deftest the-arc-says-a-queued-merge-as-the-mark-does
  (let [doing {:source :merge :phase :queued}
        arc   (pr-str (#'views/arc-block {:ws-id "w"} {:stages [] :excursions [] :past {:doing doing}}
                                         [] nil false nil))]
    (is (re-find #"arc-past" arc) "said past the spine")
    (is (re-find #"merging · queued" arc) "in the merge badge's words")
    (is (not (re-find #"st-mark\.live" arc)) "with no working dot")))

(deftest the-land-rung-says-the-landings-trail
  (is (= "granted · submitted #57 · queued · ejected (CI failed) · queued"
         (state/land-trail {:granted? true
                            :steps [{:format :landing :step :submitted :pr "o/r#57"}
                                    {:format :landing :step :queued}
                                    {:format :landing :step :ejected :reason "CI failed"}
                                    {:format :landing :step :queued}]})))
  (is (= "submitted #57 · merged"
         (state/land-trail {:granted? false :steps [{:format :landing :step :submitted :pr "o/r#57"}
                                                    {:format :merged}]}))
      "no grant, no granted step")
  (is (nil? (state/land-trail {:granted? false :steps []})))
  (is (str/includes? (str (block/render row/arc-row "x:land"
                                        {:facet {:stage :land :state :current :visits 1 :entries 0
                                                 :trail {:granted? true :steps []}}
                                         :open? false}
                                        {} (fn [& _] "u")))
                     "granted")
      "the arc row shows the trail in its detail slot"))

(deftest the-arc-draws-the-land-rung-and-says-the-past-on-it-while-current
  (let [doing   {:source :merge :phase :queued}
        render  #(pr-str (#'views/arc-block {:ws-id "w"} % [] nil false nil))
        current (render {:stages [] :excursions [] :past {:doing doing :needs :ask}
                         :land {:stage :land :state :current :visits 0 :entries 0
                                :now :awaiting :needs :ask :doing doing
                                :trail {:granted? true :steps []}}})
        ahead   (render {:stages [] :excursions [] :past {:doing doing}
                         :land {:stage :land :state :ahead :visits 0 :entries 0
                                :trail {:granted? false :steps []}}})]
    (is (re-find #"Land" current) "the rung is drawn")
    (is (not (re-find #"arc-past" current)) "a current rung says the past; no separate line")
    (is (re-find #"merging · queued" current) "the merge's words on the rung's line")
    (is (re-find #"arc-past" ahead) "a rung not reached leaves main's past lines where they are")))

(deftest the-heading-keeps-the-position-through-a-landing
  (is (= "Status — Landing" (state/status-heading {:at :land-granted})))
  (is (= "Status — Merged" (state/status-heading {:at :shipped})) "a landing that ends the plan")
  (is (= "Status — Awaiting gate" (state/status-heading {:at :awaiting-gate}))
      "a phase landing keeps its position's label; the label is never replaced"))

(deftest a-merge-that-needs-you-shows-both-marks
  (let [doing  {:source :merge :phase :queued}
        status {:owed-by :person :live false :stalled false :paused false :needs-you true :needs :ask}
        mark   (pr-str (state/state-mark status doing))]
    (is (re-find #"needs you · ask" mark) "the needs-you dot, in its category")
    (is (re-find #"merging · queued" mark) "and the merge's words beside it")
    (is (not (re-find #"st-mark\.live" mark)) "and no working dot")))

(deftest no-pane-class-silently-inherits-a-bare-rule
  ;; The general form of the bug: a short class name that some other component
  ;; already owns. Every SHORT class the pane's own components introduce is
  ;; asserted to be scoped under its parent in the stylesheet, so it cannot
  ;; inherit a rule written for something else.
  (let [css (views/shell {:body "" :title "t"})]
    (doseq [c ["hk" "hs" "hb" "hf" "hc"]]
      (is (not (re-find (re-pattern (str "(?m)^\\s*\\." c " \\{")) css))
          (str "." c " must not have a bare rule of its own"))
      (is (re-find (re-pattern (str "\\.(hold|hist-head) \\." c " \\{")) css)
          (str "." c " must be scoped to the component that owns it")))))

(deftest the-arc-owns-every-name-it-styles-unscoped
  ;; The other half of the same rule. A class the arc styles at the top level is
  ;; allowed to be unscoped only if the name is the arc's alone — otherwise it is
  ;; a short name in a shared namespace, which is how `md` picked up the markdown
  ;; card's border. Asserted on the whole stylesheet, because the collision is
  ;; between components that never appear in the same function.
  (let [css (views/shell {:body "" :title "t"})]
    (doseq [c ["arc" "arc-row" "arc-g" "arc-n" "arc-m" "arc-v" "arc-sub" "hist-head"]]
      (is (re-find #"^(arc|hist)" c)
          (str "." c " carries no component prefix, so it is a name in the shared
                namespace and must be scoped instead"))
      (is (not (re-find (re-pattern (str "(?m)^\\s*\\.[a-z-]+ \\." c " \\{")) css))
          (str "." c " is styled unscoped, so no other component may also scope it")))))

;; ── Phases ──────────────────────────────────────────────────────────────────

(def ^:private awaiting-phase
  {:current 1 :of 3 :landed? true
   :exit {:kind :soak :criterion "one billing cycle with no incident"}
   :next {:claim "reads move" :exit {:kind :completion :criterion "nothing reads the old table"}}})

(deftest a-phased-row-says-which-phase-and-an-awaiting-one-its-gate
  (let [row  (fn [m] (str (h/html (block/render row/board-row "nido:ws-1"
                                                {:project "nido"
                                                 :row (merge {:ws-id "ws-1" :origin :notion :label "migration"} m)
                                                 :href "/workstreams"}
                                                {} (fn [& _] "#")))))
        live (row {:stage :in-progress :phase (assoc awaiting-phase :landed? false)})
        gate (row {:stage :awaiting-gate :phase awaiting-phase
                   :position {:at :awaiting-gate :next {:stage :assert-gate :mode :human}}})]
    (is (str/includes? live "phase 1/3"))
    (is (not (str/includes? live "one billing cycle")) "the gate shows only while it is owed")
    (is (str/includes? gate "Awaiting gate"))
    (is (str/includes? gate "your gate"))
    (is (str/includes? gate "one billing cycle with no incident"))
    (is (not (str/includes? (row {:stage :in-progress}) "phase ")) "an unphased row carries no chip")))

(deftest the-gate-is-asserted-from-an-evidence-field
  (let [html (str (h/html (#'views/ask-bar "nido" "ws-1"
                                            [{:id :assert-gate :label "Assert gate" :kind :evidence
                                              :style :primary :criterion "a quiet week"}]
                                            nil)))]
    (is (str/includes? html "data-bind=\"ask_2dbar.ws_2d1.evidence\""))
    (is (str/includes? html "a quiet week"))
    (is (str/includes? html "/workstreams/nido/ws-1/gate/assert-gate"))
    (is (not (str/includes? html "Reply &amp; resume")) "no reply box without a resume action")))

(deftest a-phase-gate-entry-renders-its-evidence
  (let [html (str (h/html (#'views/report-body {:format :phase-gate :design {:seq 3}
                                                 :opens "reads move" :evidence "zero mismatches for 7 days"})))]
    (is (str/includes? html "reads move"))
    (is (str/includes? html "zero mismatches for 7 days"))))

(def ^:private a-plan
  {:current 1 :of 3 :waiting? true
   :owed-gate {:kind :soak :criterion "a quiet week"}
   :phases [{:n 1 :claim "both write" :state :landed :exit {:kind :soak :criterion "a quiet week"}}
            {:n 2 :claim "reads move" :state :ahead :exit {:kind :soak :criterion "a billing cycle"}}
            {:n 3 :claim "old dropped" :state :ahead :exit {:kind :completion :criterion "done"}
             :undo {:how :none :why "the data is gone"}}]})

(deftest the-pane-shows-the-plan-phase-by-phase
  (let [html (str (h/html (#'views/plan-block a-plan)))]
    (is (str/includes? html "Plan — phase 1 of 3 · landed, waiting on its gate"))
    (is (str/includes? html "gate owed now: a quiet week"))
    (is (str/includes? html "gate to the next: a billing cycle"))
    (is (str/includes? html "point of no return — the data is gone"))
    (is (not (str/includes? html "gate to the next: done")) "the last phase has no gate after it"))
  (let [opened (-> a-plan
                   (assoc :current 2 :waiting? false :owed-gate nil)
                   (assoc-in [:phases 1] {:n 2 :claim "reads move" :state :current
                                          :exit {:kind :soak :criterion "a billing cycle"}
                                          :opened-by {:evidence "zero mismatches" :at "2026-09-28T10:00:00Z"}}))
        html   (str (h/html (#'views/plan-block opened)))]
    (is (str/includes? html "gate passed: a quiet week"))
    (is (str/includes? html "opened 2026-09-28 — zero mismatches"))))

(deftest the-pane-s-sentences-are-held-to-the-reading-measure
  (let [css     (str/replace (registry/assembled-stylesheet) #"(?s)/\*.*?\*/" "")
        bounded (set (for [[_ selectors body] (re-seq #"([^{}]+)\{([^{}]*)\}" css)
                           :when (str/includes? body "max-width:var(--measure)")
                           selector (str/split selectors #",")]
                       (str/trim selector)))]
    (doseq [block [".plan .cl" ".plan .pm" ".hold .hb" ".hold .hf" ".pause-line > span" ".pane p" ".ws-dock-panel p"
                   ".arc-past > span" ".error-block h3" ".error-block p" ".error-failures" ".action-err" ".md"
                   ".act-said"]]
      (is (contains? bounded block)))
    (is (str/includes? (views/gate-action-skip-fragment "already running" "brian" "ws-1" "ws-pane") "<h1 class=\"act-said\">")
        "what the pane says of an act is one of them")))

(deftest a-recipes-sentences-are-proportional-and-its-command-is-not
  (let [css  (str/replace (registry/assembled-stylesheet) #"(?s)/\*.*?\*/" "")
        mono (set (for [[_ selectors body] (re-seq #"([^{}]+)\{([^{}]*)\}" css)
                        :when (str/includes? body "font-family:var(--font-mono)")
                        selector (str/split selectors #",")]
                    (str/trim selector)))
        html (str (h/html (#'drain-ui/diff-block [[:steps [[:add "move each caller"]]]
                                                  [:counter [[:add "command: bb countdown"]]]])))]
    (is (not (contains? mono ".rd-lines")))
    (is (contains? mono ".rd-lines.rd-command"))
    (is (= ["rd-lines" "rd-lines rd-command"]
           (map second (re-seq #"<ol class=\"([^\"]*)\"" html))))))

(deftest the-ask-cards-own-rules-hold-its-answers-to-the-reading-measure
  ;; [prose-keeps-the-reading-measure-ask]
  (is (re-find #"\.qc-opts \{[^}]*max-width:var\(--measure\)" (registry/assembled-stylesheet))
      "an answer's summary and consequence are bounded by the card, whatever draws the choice"))

(deftest the-panes-gate-form-carries-the-owed-criterion
  (let [html (str (h/html (#'views/pane-action-bar "nido" "ws-1" :notion :awaiting-gate [] nil
                                                   {:at :awaiting-gate :next {:stage :assert-gate :mode :human}}
                                                   a-plan nil nil)))]
    (is (str/includes? html "a quiet week"))
    (is (str/includes? html "/workstreams/nido/ws-1/gate/assert-gate"))))

(deftest the-pane-offers-land-only-while-its-activity-names-the-landing
  (let [rc   {:at :release-candidate :next {:stage :land :mode :release}}
        bar  #(str (h/html (#'views/pane-action-bar "nido" "ws-1" :notion :shipping [] nil rc nil nil %)))]
    (is (not (str/includes? (bar nil) "/gate/land")) "a paused or unactivated candidate is offered no Land")
    (is (str/includes? (bar :landing) "/gate/land"))))

(deftest an-answer-box-promises-no-resume
  (let [answer (str (h/html (#'views/ask-bar "brian" "ws-1"
                                              [{:id :reply :label "Answer" :kind :resume :style :default}]
                                              "run-x")))
        reply  (str (h/html (#'views/ask-bar "brian" "ws-1"
                                              [{:id :reply :label "Reply" :kind :resume :style :default}]
                                              "run-x")))]
    (is (str/includes? answer "Record answer"))
    (is (not (str/includes? answer "resumes run-x"))
        "nobody hears an Answer, so it names no session it would resume")
    (is (str/includes? reply "Send &amp; resume"))
    (is (str/includes? reply "resumes run-x"))))

(def ^:private sample-ask
  {:kind :answer-blocker
   :question "Where should students see interactive elements?"
   :questions [{:question "Where should students see interactive elements?"
                :context ["Students run AI dialogues in brian-mobile."]
                :recommendation "Web only — no mobile work."
                :after "The ticket is built for the surface you choose."
                :options [{:letter "A" :label "Web only" :summary "Through the Preview tab." :recommended? true :action :option-a}
                          {:letter "B" :label "brian-mobile too" :summary "Mobile work." :consequence "A second ticket." :action :option-b}]}]
   :answer-does [{:action :option-a :label "A" :does "Records A as your answer."}]
   :goal {:goal "Let a teacher embed interactive elements." :done-when ["A teacher can attach one."]}
   :note "The conductor adds: the seat waits on this."})

(deftest a-card-leads-with-its-question
  (let [g (assoc sample-gate :ask sample-ask)]
    (is (str/includes? (views/needs-fragment (needs-screen [g]))
                       "Where should students see interactive elements?")
        "the row previews the question, not the record's first line")
    (let [pane (gate-in-pane g)
          at   #(str/index-of pane %)]
      (doseq [s ["Students run AI dialogues" "Web only" "recommended" "A second ticket."
                 "Records A as your answer." "The conductor adds" "Web only — no mobile work."
                 "The ticket is built for the surface you choose."]]
        (is (str/includes? pane s)))
      (is (< (at "<h2>Status") (at "Where should students") (at "<h2>History"))
          "the question follows the context the pane orients with, above the log"))))

(def ^:private oriented-gate
  (assoc sample-gate
         :actions [{:id :option-a :label "A" :kind :mutation :seq 3 :title "Web only"}
                   {:id :option-b :label "B" :kind :mutation :seq 3 :title "brian-mobile too"}
                   {:id :done :label "Done" :kind :mutation}
                   {:id :reply :label "Reply" :kind :resume :style :default}]
         :ask (assoc sample-ask
                     :answer-does [{:action :option-a :label "A" :does "Choosing an answer records it."}
                                   {:action :option-b :label "B" :does "Choosing an answer records it."}
                                   {:action :done :label "Done" :does "Marks the workstream done."}
                                   {:action :reply :label "Reply" :does "Sends your words to the parked session."}])
))

(deftest the-card-follows-the-whole-status-section
  ;; The context overview — status heading, stage list, standing records — is read first,
  ;; and the question is asked below it, above History.
  (let [html (views/workstream-pane
              (assoc a-pane :arc an-arc :gate (assoc oriented-gate :project "nido" :ws-id "ws-1")) {})
        at   #(or (str/index-of html %) (throw (ex-info (str "missing " %) {})))]
    (is (< (at "<h2>Status") (at "class=\"arc\"") (at "class=\"holds\"")
           (at "class=\"qcard\"") (at "<h2>History")))))

(deftest a-board-row-is-its-stage-and-one-mark
  (let [row  {:ws-id "ws-r" :origin :notion :label "BR-1 · x" :stage :in-progress
              :position {:at :design-drafted :next {:stage :decide-design :mode :mechanical}}
              :status {:owed-by :machine :live true}
              :doing {:source :claim :kind :design-round :round 3 :phase :judging :findings 0}}
        html (views/workstreams-fragment
              {:groups [{:project "nido"
                         :grouped {:in-progress [row] :triage {:in-flight [] :queued []}
                                   :incoming [] :ready []}}]
               :selection nil :scope "all"})
        sub  (second (re-find #"(?s)class=\"gate-sub\">(.*?)</div>" html))
        top  (second (re-find #"(?s)class=\"gate-top\">(.*?)</div>" html))]
    (is (re-find #"^<span class=\"row-st\"><span class=\"st-mark live\"" top)
        "a live workstream leads with the running mark, where the source badge was")
    (is (not (str/includes? top "badge b-")) "where it came from is not on the overview")
    (is (not (str/includes? sub "st-mark")) "the mark is said once")
    (is (not (re-find #">[^<]*owed:" sub)) "who owes the move is the mark's title, not text")
    (is (not (re-find #">→ " sub)) "nor is the next move")
    (is (not (str/includes? sub "doing-badge")) "nor what runs, outside a merge"))
  (let [html (views/workstreams-fragment
              {:groups [{:project "nido"
                         :grouped {:in-progress [{:ws-id "ws-s" :origin :notion :label "s" :stage :in-progress
                                                  :status {:owed-by :person :stalled true :needs-you true
                                                           :needs :system-error}}]
                                   :triage {:in-flight [] :queued []} :incoming [] :ready []}}]
               :selection nil :scope "all"})]
    (is (str/includes? html "kind-system-error") "a stalled workstream reads as a fault: a system error")
    (is (str/includes? html "stalled — nothing runs and nothing is owed") "said as a stall")
    (is (not (str/includes? html "‖")) "never as paused"))
  (let [html (views/workstreams-fragment
              {:groups [{:project "nido"
                         :grouped {:in-progress [{:ws-id "ws-p" :origin :notion :label "p" :stage :in-progress
                                                  :status {:owed-by :agent :stalled false :paused true}}]
                                   :triage {:in-flight [] :queued []} :incoming [] :ready []}}]
               :selection nil :scope "all"})]
    (is (str/includes? html "st-mark paused") "a paused workstream reads paused")
    (is (str/includes? html "‖"))))

(deftest a-pane-pauses-and-resumes
  (let [open   (views/workstream-pane (assoc a-pane :stage :in-progress) {})
        paused (views/workstream-pane (assoc a-pane :stage :in-progress :pause {:note "waiting on pricing"}) {})]
    (is (str/includes? open "/pause&apos;)") "an open workstream offers Pause")
    (is (str/includes? paused "Paused — waiting on pricing"))
    (is (str/includes? paused "/resume&apos;)") "a paused one offers Resume")
    (is (not (str/includes? (views/workstream-pane (assoc a-pane :stage :done) {}) "/pause&apos;)"))
        "a closed one offers neither")))

(deftest the-card-asks-then-offers
  (let [pane (gate-in-pane oriented-gate)
        at   #(or (str/index-of pane %) (throw (ex-info (str "missing " %) {})))]
    (testing "the context comes first, then the question; nothing restates what the pane already says"
      (is (< (at "<h2>Status") (at "Where should students")))
      (is (not (str/includes? pane "What this workstream is for")))
      (is (not (str/includes? pane "What this decision holds up")))
      (is (not (str/includes? pane "class=\"orient")))
      (is (not (str/includes? pane "action-bar")) "the card is the pane's only control"))
    (testing "each answer is its button, recommended one primary"
      (is (re-find #"class=\"choice primary\" data-on:click=\"@post\(&apos;/workstreams/brian/ws-1/gate/option-a\?entry=3&apos;, \{filterSignals[^\"]*\)\"[^>]*><span class=\"qc-opt-label\"><strong>Web only</strong>" pane))
      (is (re-find #"class=\"choice\" data-on:click=\"@post\(&apos;/workstreams/brian/ws-1/gate/option-b\?entry=3&apos;, \{filterSignals[^\"]*\)\"[^>]*><span class=\"qc-opt-label\"><strong>brian-mobile too</strong>" pane))
      (is (= 1 (count (re-seq #"option-a\?entry" pane))) "no second button for an option")
      (is (not (str/includes? pane "class=\"btn btn-primary\"")) "and no other row is primary beside it"))
    (testing "what an option does is said once"
      (is (= 1 (count (re-seq #"Choosing an answer records it\." pane)))))
    (testing "other actions and the reply sit beside what they do, after the options"
      (is (< (at "<strong>brian-mobile too</strong>") (at "Marks the workstream done.")
             (at "Sends your words to the parked session."))))
    (testing "the question line is calm, and nothing is set at the old question size"
      (is (str/includes? pane "class=\"qc-q\""))
      (is (not (str/includes? pane "fs-xl")))
      (is (not (str/includes? (views/shell {:active :needs} [:div]) "--fs-xl"))))))

(deftest a-pending-gate-offers-no-control
  (let [pane (gate-in-pane (assoc oriented-gate :pending? true))]
    (is (str/includes? pane "working… the agent is running."))
    (is (str/includes? pane "Web only") "the options still show what was on offer")
    (is (not (str/includes? pane "/workstreams/brian/ws-1/gate/")) "no gate control while the agent runs")
    (is (not (str/includes? pane "<textarea")))))

(deftest a-failed-action-shows-above-the-first-control
  (let [pane (gate-in-pane (assoc oriented-gate :error-msg "it broke"))]
    (is (< (str/index-of pane "it broke") (str/index-of pane "Where should students")))))

(deftest the-action-bar-never-accepts-a-questioned-verdict
  ;; Such a verdict is a gate, and a gate is answered on its card; the bar beside no card
  ;; offers neither the Accept nor the Defer, and no link elsewhere to find them.
  (let [html (str (h/html (#'views/pane-action-bar "brian" "ws-1" nil :triage [{:parked? true :name "s"}]
                                                   two-question-report nil nil false nil)))]
    (is (not (str/includes? html "/apply")) "the bar never accepts a verdict whose questions it hides")
    (is (not (str/includes? html "/defer")))
    (is (not (str/includes? html "Needs you ▸")) "and points nowhere else")))

(deftest the-action-bar-links-to-no-other-page
  (let [html (str (h/html (#'views/pane-action-bar "brian" "ws-1" nil :triage [] nil nil nil false nil
                                                   [{:id :wake :label "Wake" :kind :mutation}
                                                    {:id :elsewhere :label "Elsewhere" :kind :link :href "/x"}])))]
    (is (str/includes? html "/gate/wake"))
    (is (not (str/includes? html "Elsewhere")))
    (is (not (str/includes? html "href=")))))

(deftest a-gated-workstream-answers-on-its-card-and-not-beside-it
  (let [html (gate-in-pane (two-question-gate))]
    (is (str/includes? html "class=\"qcard\""))
    (is (= 1 (count (re-seq #"/workstreams/brian/ws-1/gate/apply\?entry=4" html))) "one Accept, on the card")
    (is (not (str/includes? html "action-bar")) "no action bar beside the card"))
  (let [html (gate-in-pane (assoc (two-question-gate) :error-msg "it broke"))]
    (is (= 1 (count (re-seq #"it broke" html))) "the error is said once, on the card")))

(deftest the-pane-and-its-board-row-say-the-same-thing
  (let [pane (views/workstream-pane
              {:project "nido" :ws-id "ws-c" :origin :scratch :stage :in-progress :label "c"
               :position {:at :baselined :next {:stage :design :mode :authoring}}
               :status {:owed-by :machine :live true}
               :doing {:source :claim :kind :baseline-round :round 1 :phase :judging :findings 0}
               :holds {:baseline {:seq 3 :record {:area "x"} :verified? false}}
               :entries []}
              {})
        h2   (second (re-find #"(?s)<h2>(Status.*?)</h2>" pane))]
    (is (str/includes? h2 "Status — Baseline written") "an unverified baseline is written, not done")
    (is (str/includes? h2 "st-mark live") "the heading carries the board row's mark")
    (is (not (re-find #">in-progress\b" pane)) "the board's band word is not a second status")
    (is (not (str/includes? pane "class=\"no\">not verified")) "a baseline awaiting its round is not an error")))

(deftest a-running-stage-names-a-round-and-nothing-else
  (let [pane (fn [doing]
               (views/workstream-pane
                (assoc a-pane :doing doing :arc (assoc-in an-arc [:stages 3 :now] :running)) {}))]
    (is (str/includes? (pane {:source :claim :kind :diff-review}) "class=\"arc-d\"")
        "what a review round is doing is")))

(deftest the-pane-writes-its-reading-position-into-the-location
  ;; The pane's controls patch it without navigating, so the location only says what the pane has
  ;; open because the pane writes it there; view-state/parse must read it back as that position.
  (let [html  (views/workstream-pane (assoc sample-ws :selected-seq 5 :open-stage :design
                                            :open-rounds #{3 1} :history? true)
                                     {})
        js    (-> (second (re-find #"data-init=\"(history\.replaceState[^\"]*)\"" html))
                  str
                  (str/replace #"&#39;|&apos;" "'")
                  (str/replace "&amp;" "&"))
        ;; The expression joins quoted `k=v` parts; the selection's is dropped on the
        ;; workstream's own page, whose path says it.
        parts (map second (re-seq #"'((?:sel|entry|rounds|stage|history)=[^']*)'" js))
        vs    ((requiring-resolve 'nido.ui.view-state/parse)
               {:uri "/workstreams" :query-string (str/join "&" parts)})]
    (is (seq parts) "the pane carries the location of its position")
    (is (str/includes? js "[location.pathname === '/workstreams/brian/ws-1' ? '/workstreams/brian/ws-1' : ")
        "on the workstream's own page the path stays, so a reload stays on that page")
    (is (str/includes? js " : location.pathname === '/' ? '/' : '/workstreams', [")
        "on Needs you the path stays /, so a reload stays beside the list; elsewhere it is the board")
    (is (str/includes? js "(location.pathname === '/workstreams/brian/ws-1' ? '' : 'sel=brian:ws-1')")
        "and the selection rides ?sel= only where the path does not say it")
    (is (= ["entry=5" "rounds=1,3" "stage=design" "history=1"] (rest parts)))
    (is (= {:project "brian" :ws-id "ws-1"} (:selection vs)))
    (is (= 5 (:entry vs)))
    (is (= :design (:stage vs)))
    (is (= #{1 3} (:rounds vs)))
    (is (:history? vs))))

(deftest the-pane-location-keeps-the-scope-the-location-states
  ;; The pane does not know the board's scope, so the write reads it off the location it
  ;; replaces: dropping it would let a reload refocus the board on the selection's project.
  (let [js (#'views/pane-location {:project "brian" :ws-id "ws-1" :entry 3})]
    (is (str/includes? js "new URLSearchParams(location.search).get('scope')"))
    (is (str/includes? js "'scope=' + encodeURIComponent("))
    (is (str/includes? js "'sel=brian:ws-1'"))
    (is (str/includes? js "'entry=3'"))
    (is (not (str/includes? js ";")) "one expression: Datastar splits on semicolons")))

(deftest the-pane-location-keeps-the-kind-the-location-states
  ;; Needs you named to one kind (/?kind=landing&sel=…) must reload to that kind alone: the pane
  ;; rewrites the location on every render, so it reads the kind off it as it does the scope.
  (let [js (#'views/pane-location {:project "brian" :ws-id "ws-1"})]
    (is (str/includes? js "new URLSearchParams(location.search).get('kind')"))
    (is (str/includes? js "'kind=' + encodeURIComponent("))
    (is (not (str/includes? js ";")) "one expression: Datastar splits on semicolons")))

(deftest pane-links-to-its-page
  ;; Wherever the pane is drawn it offers its workstream's own page; it is told nothing
  ;; about which page holds it — the page hides the link by a stylesheet rule.
  (let [html (views/workstream-pane sample-ws {})]
    (is (str/includes? html (str "href=\"/workstreams/" (:project sample-ws) "/" (:ws-id sample-ws) "\"")))
    (is (str/includes? html "pane-open")))
  (is (str/includes? (registry/assembled-stylesheet) ".ws-page .pane-open { display:none; }")))

(deftest workstream-page-is-the-pane-alone-at-full-width
  (let [screen {:scope "brian"
                :selection {:project (:project sample-ws) :ws-id (:ws-id sample-ws)
                            :ws sample-ws :dev-states {} :machine {}}}
        page   (str (views/workstream-page {:title "x"} screen))]
    (doseq [region (views/workstream-page-fragment sample-ws {} {})]
      (is (str/includes? page region) "the page carries each region as the page's fragment draws it"))
    (is (str/includes? page "/_fragment/workstream-page/") "the pane names the page's fragment")
    (is (str/includes? page "class=\"ws-page ws-dock\""))
    (is (str/includes? page "<dock-frame") "laid out by the dock")
    (is (not (str/includes? page "id=\"workstreams\"")) "no board")
    (is (not (str/includes? page "class=\"gate-wrap\"")) "no board grid")
    (is (str/includes? page (str "/workstreams?scope=brian&amp;sel=" (:project sample-ws) ":" (:ws-id sample-ws)))
        "a way back to the board, with this workstream selected")))

;; ── The sidebar's rail: collapsed until the person opens it, the choice kept in the browser ──

(def ^:private chrome-ctx
  {:active :workstreams :title "t" :needs-count 0 :daemon {:state :up} :scope "brian" :projects []})

(deftest the-sidebar-starts-collapsed
  ;; The server reads no preference, so it renders the sidebar without its open class; the body
  ;; seeds sideOpen from the stored choice, false when none is stored.
  (let [html (views/shell chrome-ctx [:p "body"])]
    (is (re-find #"<nav class=\"sidebar\" data-class:open=\"\$sideOpen\">" html)
        "the nav carries no open class from the server, only the binding")
    (is (str/includes? html "sideOpen: localStorage.getItem(&apos;nidoSideOpen&apos;)===&apos;true&apos;")
        "with no stored choice the signal is false")
    (is (re-find #"<body data-signals__ifmissing=\"\{opsOpen: false, sideOpen:" html)
        "the signal is declared once, on <body>, beside opsOpen")))

(deftest only-the-toggle-writes-the-stored-choice
  (let [html (views/shell chrome-ctx [:p "body"])]
    (is (= 1 (count (re-seq #"localStorage\.setItem\(&apos;nidoSideOpen&apos;" html)))
        "one writer of the key: the toggle")
    (is (re-find #"<button[^>]*class=\"[^\"]*side-toggle\"[^>]*data-on:click=\"\$sideOpen = !\$sideOpen; localStorage\.setItem" html))))

(deftest the-collapsed-rail-keeps-toggle-and-health
  (let [html  (str (h/html (#'views/sidebar {:active :workstreams :scope "brian" :daemon {:state :up}})))
        sheet (registry/assembled-stylesheet)]
    (is (str/includes? html "side-toggle"))
    (is (str/includes? html "id=\"rail-health\""))
    (is (str/includes? sheet ".sidebar:not(.open) .side-link, .sidebar:not(.open) .side-divider { display:none; }")
        "collapsed hides the slice labels")
    (is (not (re-find #"\.sidebar:not\(\.open\)[^{]*\.rail-health[ ,{]" sheet))
        "and never the health foot")
    (is (= (views/rail-status-fragment {:needs-count 0 :daemon {:state :up}})
           (views/rail-status-fragment {:needs-count 0 :daemon {:state :up}}))
        "the patched health foot takes no sidebar state")))

(deftest the-sidebar-width-is-stated-once
  ;; Each width is one :layout token; every grid reads the column as --side-w, which the open
  ;; sidebar alone sets, so no grid writes the width as a literal and the side-chat layouts follow.
  (let [sheet  (registry/assembled-stylesheet)
        rules  (str/replace sheet #"(?s):root\s*\{[^}]*\}" "")
        tokens (:tokens (stylesheet/stylesheet))]
    (is (= {:side-open-w "180px" :side-closed-w "48px"} (:layout tokens)))
    (is (not (re-find #"180px|48px" rules)) "no rule restates a width")
    (is (= 4 (count (re-seq #"grid-template-columns:var\(--side-w, var\(--side-closed-w\)\) 1fr" rules)))
        "the base grid and each side-chat variant read the width")
    (is (= 1 (count (re-seq #"--side-w:" rules))) "one rule sets the column's width")
    (is (str/includes? rules "body:has(> .sidebar.open) { --side-w:var(--side-open-w); }"))))

(deftest a-core-ask-s-button-posts-the-ask-it-answers
  (let [html (str (h/html (#'views/ask-bar "brian" "ws-1"
                                           [{:id :wake :label "Wake it again" :kind :mutation :style :primary
                                             :ask-id "conductor stopped 7"}]
                                           nil)))]
    (is (str/includes? html "/workstreams/brian/ws-1/gate/wake?ask=conductor%20stopped%207"))))

(deftest a-free-text-answer-posts-the-source-its-card-was-built-from
  (let [bar #(str (h/html (#'views/ask-bar "brian" "ws-1" [%] nil)))]
    (is (str/includes? (bar {:id :reply :label "Answer" :kind :resume :style :default :answers :ledger :seq 7})
                       "/workstreams/brian/ws-1/gate/reply?entry=7")
        "a ledger card's words answer the blocker it showed")
    (is (str/includes? (bar {:id :reply :label "Answer" :kind :resume :style :default :ask-id "a1"})
                       "/workstreams/brian/ws-1/gate/reply?ask=a1")
        "and a core card's words the ask it showed")))

(deftest a-pane-over-a-gate-asking-nothing-keeps-its-explanation-and-its-own-actions
  (let [failed  {:project "nido" :ws-id "ws-1" :needs :system-error :owes :retry-start :ask nil
                 :note "A session failed to start: pg would not start"
                 :actions [{:id :retry-start :label "Retry" :kind :mutation :style :primary}]}
        stopped {:project "nido" :ws-id "ws-1" :needs :system-error :ask nil
                 :what "Its conductor stopped" :because "The last conductor turn failed." :failures []
                 :actions [{:id :wake :label "Wake it again" :kind :mutation :style :primary :ask-id "s7"}]}
        pane    #(views/workstream-pane (assoc a-pane :gate %) {})]
    (let [html (pane failed)]
      (is (str/includes? html "pg would not start") "the failed start says why")
      (is (str/includes? html "/workstreams/nido/ws-1/gate/retry-start"))
      (is (not (str/includes? html "class=\"qcard\"")) "and is no question card"))
    (let [html (pane stopped)]
      (is (str/includes? html "Its conductor stopped"))
      (is (str/includes? html "/workstreams/nido/ws-1/gate/wake?ask=s7") "its Wake names the stop it answers"))))

;; ── QA entries and the Land row's QA line ──────────────────────────────────

(def ^:private a-digest (apply str (repeat 64 "b")))

(deftest a-qa-plan-entry-draws-its-sections-and-numbered-steps
  (let [html (str (h/html (#'views/report-body
                           {:format :qa-plan :design {:seq 4} :surface :product
                            :what-changed "A teacher sees the total."
                            :steps [{:id "open" :action "Open the order." :expected "It opens."}
                                    {:id "check" :action "Read the total." :expected "It is 12."}]
                            :also-check ["The class list still loads."]})))]
    (is (str/includes? html "What changed"))
    (is (re-find #"<ol class=\"qa-steps\"><li>Open the order\.<div class=\"meta\">Expected: It opens\.</div></li>" html))
    (is (str/includes? html "The class list still loads.")))
  (is (str/includes? (str (h/html (#'views/report-body {:format :qa-plan :design {:seq 4} :surface :none
                                                        :reason "a background job only"})))
                     "Nothing a user sees changes: a background job only")))

(deftest a-qa-plan-entry-names-who-performs-each-step
  (let [html (str (h/html (#'views/report-body
                           {:format :qa-plan :design {:seq 4} :surface :product
                            :before-you-start "Use the staging school."
                            :roles [{:id "owner" :kind "teacher" :needs "owns a course"}
                                    {:id "pupil" :kind "student" :needs "is enrolled in it"}]
                            :steps [{:id "open" :role "owner" :action "Open the course." :expected "It opens."}
                                    {:id "read" :role "pupil" :action "Read it." :expected "It shows."}]})))]
    (is (str/includes? html "<li>As <strong>teacher</strong>: owns a course</li>"))
    (is (str/includes? html "Use the staging school."))
    (is (str/includes? html "<li>As <strong>student</strong>: Read it."))))

(deftest a-qa-walk-entry-draws-one-row-per-step-with-its-screenshots
  (let [html (str (h/html (#'views/report-body
                           {:format :qa-walk :plan {:seq 5} :app "http://localhost:3100"
                            :note "played as a teacher\nafter the fix"
                            :plan-steps [{:id "open" :action "Open the order." :expected "x"}
                                         {:id "check" :action "Read the total." :expected "y"}]
                            :counted? false :earlier? true
                            :results [{:step "check" :outcome :fail :note "the total read 0" :screenshots [a-digest]}
                                      {:step "open" :outcome :pass :screenshots [a-digest]}]})))]
    (is (str/includes? html "before the newest build"))
    (is (str/includes? html "1 of 2 steps passed"))
    (is (str/includes? html "<p class=\"qa-note\">played as a teacher</p><p class=\"qa-note\">after the fix</p>")
        "the caveats, verbatim, line by line")
    (is (< (str/index-of html "Open the order.") (str/index-of html "Read the total.")) "in plan order")
    (is (re-find #"qa-step fail.*✗.*2\..*Read the total\..*the total read 0" html))
    (is (str/includes? html (str "<a href=\"/qa/screenshot/" a-digest "\" target=\"_blank\"")) "a thumbnail opens the full image")
    (is (str/includes? html (str "<img alt=\"Screenshot of step 2\" class=\"qa-thumb\" loading=\"lazy\" src=\"/qa/screenshot/" a-digest "\"")))))

(deftest a-qa-walk-the-reading-neither-counts-nor-names-earlier-is-not-said-to-precede-the-build
  (let [html (str (h/html (#'views/report-body
                           {:format :qa-walk :plan {:seq 5} :counted? false :earlier? false
                            :plan-steps [{:id "open" :action "Open the order." :expected "x"}]
                            :results [{:step "open" :outcome :pass}]})))]
    (is (str/includes? html "not counted by the QA reading"))
    (is (not (str/includes? html "before the newest build"))
        "a walk of a replaced plan was not excluded by a build")))

(deftest the-land-row-says-what-the-brief-will-report-and-opens-each-walk
  (let [render #(pr-str (#'views/arc-block {:ws-id "w" :project "nido"} % [] nil false nil))
        land   (fn [qa] {:stages [] :excursions [] :past {}
                         :land {:stage :land :state :ahead :visits 0 :entries 0
                                :trail {:granted? false :steps []} :qa qa}})
        html   (render (land {:state :passed :walks [9 7] :earlier [7] :tally {:passed 2 :of 2}}))]
    (is (str/includes? html "2 of 2 steps passed"))
    (is (str/includes? html "walk 9"))
    (is (str/includes? html "earlier walk 7"))
    (is (re-find #"entry=9" html) "each walk opens as its entry")
    (is (str/includes? (render (land {:state :owed})) "owed"))
    (is (not (str/includes? (render (land {:state :off})) "arc-qa")) "no QA line where QA is off")))

(deftest ops-panel-shows-held-fires-for-a-persons-decision
  ;; [held-fire-decided]: each held fire with its trigger, ref, identity, held time and breaker;
  ;; Fire only while the breaker is closed, Discard on every :held one; an open breaker's row
  ;; says how many it holds.
  (let [held [{:project :brian :trigger :watch :ref "BR-1" :identity "o/r#7@E1"
               :held-at "2026-12-01T10:00:00Z" :state :held :breaker-open? true}
              {:project :brian :trigger :other :ref "BR-2" :identity "page-2@E1"
               :held-at "2026-12-01T10:01:00Z" :state :held :breaker-open? false}
              {:project :brian :trigger :other :ref "BR-3" :identity "page-3@E1"
               :held-at "2026-12-01T10:02:00Z" :state :firing :breaker-open? false}]
        html (views/ops-panel-fragment
              {:daemon {:state :up} :halt nil :triggers {} :held held
               :breakers [{:project :brian :trigger :watch :info {:tripped? true}}]})]
    (is (str/includes? html "Held fires"))
    (is (str/includes? html "holds 1 fire"))
    (doseq [part ["BR-1" "o/r#7@E1" "2026-12-01T10:00:00Z" "breaker open" "breaker closed" "firing…"]]
      (is (str/includes? html part) part))
    (is (str/includes? html "/ops/held/brian/watch/o%2Fr%237%40E1/discard"))
    (is (not (str/includes? html "/ops/held/brian/watch/o%2Fr%237%40E1/fire")) "no Fire while its breaker is open")
    (is (str/includes? html "/ops/held/brian/other/page-2%40E1/fire"))
    (is (not (str/includes? html "/ops/held/brian/other/page-3%40E1/")) "a :firing record takes no decision")
    (testing "a refused decision is said"
      (is (str/includes? (views/ops-panel-fragment {:daemon {:state :up} :triggers {} :breakers []
                                                    :held [] :held-refusal "the fire is firing, not awaiting a decision"})
                         "not awaiting a decision")))
    (testing "nothing held, no card"
      (is (not (str/includes? (views/ops-panel-fragment {:daemon {:state :up} :triggers {} :breakers [] :held []})
                              "Held fires"))))))
