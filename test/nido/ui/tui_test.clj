(ns nido.ui.tui-test
  (:require
   [babashka.fs :as fs]
   [charm.components.text-input :as text-input]
   [charm.message :as msg]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.control]
   [nido.coordinator.work :as work]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as workstream]
   [nido.notion.client :as client]
   [nido.platform.project :as project]
   [nido.ui.dev]
   [nido.session.lifecycle :as lifecycle]
   [nido.ui.tui :as tui]))

(deftest origin-filter-cycles-all-then-each-origin
  (is (= [:all :notion :github :slack :scratch] (mapv :id @#'tui/origin-filters)))
  (is (= :notion  (#'tui/step-origin :all 1)))
  (is (= :scratch (#'tui/step-origin :slack 1)))
  (is (= :all     (#'tui/step-origin :scratch 1)) "wraps forward")
  (is (= :scratch (#'tui/step-origin :all -1)) "wraps back"))

;; ---------------------------------------------------------------------------
;; TUI up/add/destroy act on a person's own session, which is no workstream's
;; ---------------------------------------------------------------------------

(deftest destroy-reports-a-surviving-worktree-and-removes-nothing-itself
  ;; It used to delete-tree whatever worktree the listing still named, after destroy! returned —
  ;; a second removal path no ownership check stood in front of.
  (let [tmp (fs/create-temp-dir {:prefix "nido-tui-destroy-"})
        wt  (str (fs/path tmp "wt"))]
    (try
      (fs/create-dirs wt)
      (spit (str (fs/path wt "f")) "kept")
      (with-redefs [lifecycle/destroy!      (fn [_ _] nil)
                    lifecycle/list-all-data (constantly {:sessions [{:name "s" :worktree wt}]})]
        ;; from the confirmed destroy to the screen: what an action prints is dropped once it succeeds
        (let [[busy run] (with-redefs [charm.program/cmd   identity
                                       charm.program/batch (fn [_ work] work)]
                           (#'tui/start-session-destroy (#'tui/enter-workstream {:project "p"} "w" "w") "p" "s"))
              [shown _]  (#'tui/finish-action busy (run))]
          (is (= "Destroyed s" (:status shown)))
          (is (str/includes? (with-redefs [tui/environment-block (constantly "")] (str (#'tui/view shown))) wt)
              "the person is shown the worktree that survived")))
      (is (= "kept" (slurp (str (fs/path wt "f")))) "and left in place")
      (testing "naming the workstream that holds it, which what it leaves is kept under"
        (let [seen (atom [])]
          (with-redefs [lifecycle/destroy!         (fn [n o] (swap! seen conj [n (:workstream o)]))
                        lifecycle/list-all-data    (constantly {:sessions []})
                        work/workstream-of-session (fn [p n] (case [p n]
                                                               ["p" "held"] "ws-1"
                                                               ["p" "own"]  nil
                                                               (throw (ex-info "no core" {}))))]
            (doseq [n ["held" "own" "unread"]] (with-out-str (#'tui/destroy-session! n {:project "p"})))
            (is (= [["held" "ws-1"] ["own" nil] ["unread" nil]] @seen)))))
      (testing "nor after destroy! throws"
        (with-redefs [lifecycle/destroy! (fn [_ _] (throw (ex-info "refused" {:reason :not-owned})))]
          (is (thrown? clojure.lang.ExceptionInfo (#'tui/destroy-session! "s" {:project "p"}))))
        (is (fs/exists? (fs/path wt "f"))))
      (finally (fs/delete-tree tmp)))))

(deftest add-and-up-bring-a-persons-own-session-up
  (doseq [verb [:add :up]]
    (let [calls (atom [])]
      (with-redefs [lifecycle/up! (fn [sn opts] (swap! calls conj [:up sn opts]))]
        (#'tui/run-session-action! verb "brian" "refshot")
        (is (= [[:up "refshot" {:project "brian" :wait false}]] @calls)
            "up! alone — the session is no workstream's")))))

(deftest board-footer-has-work-verbs
  ;; The unified spine board surfaces the work verbs in one footer (no per-source
  ;; split). Coordinator levers live behind the `s` ops overlay, not inline here.
  (let [f (#'tui/footer {:screen :board :origin :all})]
    (is (not (re-find #"\[p\]romote|\[x\] dismiss" f)) "no intake gestures on the board footer")
    (is (re-find #"\[d\]one" f) "board footer surfaces done")
    (is (re-find #"\[n\]ew" f) "board footer surfaces new")
    (is (re-find #"\[s\] ops" f) "board footer points at the ops overlay")
    (is (not (re-find #"\[h\]alt" f)) "no coordinator levers on the board footer")))

(deftest board-footer-is-origin-agnostic
  ;; Origin is a filter/badge, not a screen — the footer is identical regardless
  ;; of which origin is active.
  (is (= (#'tui/footer {:screen :board :origin :all})
         (#'tui/footer {:screen :board :origin :notion}))))

(deftest down-and-destroy-touch-no-workstream
  (let [calls (atom [])]
    (with-redefs [lifecycle/down!      (fn [sn opts] (swap! calls conj [:down sn opts]))
                  tui/destroy-session! (fn [sn opts] (swap! calls conj [:destroy sn opts]))]
      (#'tui/run-session-action! :down "brian" "refshot")
      (#'tui/run-session-action! :destroy "brian" "refshot")
      (is (= [[:down "refshot" {:project "brian"}] [:destroy "refshot" {:project "brian"}]] @calls)))))

(deftest origin-badge-tags-each-source
  (is (= "N" (#'tui/origin-badge :notion)))
  (is (= "G" (#'tui/origin-badge :github)))
  (is (= "S" (#'tui/origin-badge :slack)))
  (is (= "·" (#'tui/origin-badge :scratch))))

(deftest board-rows-group-by-spine-and-filter-by-origin
  ;; :ready is no longer a band (backlog lives in Notion) — a :ready row supplied
  ;; via work/grouped simply doesn't render on the board. Feed a real :ready row
  ;; here so this genuinely proves board-rows drops it, rather than passing
  ;; vacuously because the mock never carried a :ready key at all.
  (with-redefs [nido.coordinator.work/grouped
                (fn [& _]
                  {:in-progress [{:ws-id "p1" :origin :scratch :label "spike"
                                  :needs-you false :engagement :active}]
                   :ready       [{:ws-id "r1" :origin :notion :label "BR-9 · ready row"
                                  :needs-you false :engagement :idle}]
                   :triage      {:in-flight [] :queued []}})
                nido.coordinator.work/live-session-names (constantly #{})]
    (let [all (#'tui/board-rows "brian" :all)
          labels (keep #(get-in % [:data :ws-id]) all)]
      (is (= ["p1"] (vec labels)) "in-progress renders, no :ready band")
      (is (some #(re-find #"In progress" (:title %)) all))
      (is (not (some #(re-find #"Ready to pick up" (:title %)) all)) "no :ready band header"))
    (let [scratch-only (#'tui/board-rows "brian" :scratch)
          ids (keep #(get-in % [:data :ws-id]) scratch-only)]
      (is (= ["p1"] (vec ids)) "origin filter keeps only scratch rows"))))

(deftest board-rows-leaves-intake-off-the-board
  ;; Only driven work is on the board: a triage nido has a session on is, queued triage
  ;; and incoming are not.
  (with-redefs [nido.coordinator.work/grouped
                (fn [& _]
                  {:incoming    [{:ws-id "s1" :origin :slack :label "can you link it"
                                  :needs-you true :engagement :idle}]
                   :triage      {:in-flight [{:ws-id "f1" :origin :slack :label "teacher report"
                                              :needs-you true :engagement :parked}]
                                 :queued    [{:ws-id "q1" :origin :notion :label "BR-1 · a"
                                              :needs-you true :engagement :idle}]}
                   :in-progress [{:ws-id "p1" :origin :scratch :label "spike"
                                  :needs-you false :engagement :active}]})
                nido.coordinator.work/live-session-names (constantly #{})]
    (let [rows   (#'tui/board-rows "brian" :all)
          ids    (set (keep #(get-in % [:data :ws-id]) rows))
          titles (map :title rows)]
      (is (= #{"p1" "f1"} ids))
      (is (some #(re-find #"Triage \(1\)" %) titles) "the in-flight triage band, counting only it")
      (is (not-any? #(re-find #"Queue|Incoming" %) titles) "no intake band headers"))))

(deftest board-rows-folds-a-collapsed-band
  ;; A band in the collapsed set renders its header + count and no selectable rows;
  ;; out of it, the same band renders its items.
  (with-redefs [nido.coordinator.work/grouped
                (fn [& _]
                  {:in-progress [{:ws-id "p1" :origin :scratch :label "spike"
                                  :needs-you false :engagement :active}]})
                nido.coordinator.work/live-session-names (constantly #{})]
    (let [folded (#'tui/board-rows "brian" :all #{:in-progress})
          open   (#'tui/board-rows "brian" :all #{})]
      (is (empty? (keep #(get-in % [:data :ws-id]) folded)))
      (is (some #(re-find #"▸ In progress \(1\)" (:title %)) folded))
      (is (some #(= {:nido.ui.tui/band :in-progress} (:data %)) folded)
          "the header carries its band key so the fold toggle can flip it")
      (is (= ["p1"] (vec (keep #(get-in % [:data :ws-id]) open))))
      (is (some #(re-find #"▾ In progress \(1\)" (:title %)) open)))))

(defn- board-state [origin]
  {:screen :board :origin origin :project "brian" :list (#'tui/list-component [])})

(deftest main-list-scrolls-within-terminal-height
  (let [items (mapv (fn [n] {:title (str "session-" n) :description "" :data {:name (str "session-" n)}})
                    (range 12))
        state (-> {:screen :board :origin :all :project "brian" :size [100 14]}
                  (#'tui/rebuild-list items))
        [scrolled _] (reduce (fn [[s _] _] (#'tui/update-board s (msg/key-press "down")))
                             [state nil]
                             (range 7))]
    (is (pos? (get-in scrolled [:list :height]))
        "terminal-sized main lists must set a nonzero height so charm scrolls")
    (is (pos? (get-in scrolled [:list :offset]))
        "moving beyond the visible page scrolls the list instead of leaving the cursor off-screen")
    (is (not (str/includes? (#'tui/view scrolled) "session-0"))
        "the rendered list window advances after scrolling")))

(deftest window-size-resizes-main-list-immediately
  (let [items (mapv (fn [n] {:title (str "session-" n) :description "" :data {:name (str "session-" n)}})
                    (range 12))
        state (-> {:screen :board :origin :all :project "brian" :size [100 40]}
                  (#'tui/rebuild-list items))
        old-height (get-in state [:list :height])]
    (with-redefs [nido.platform.charm-patch/clear-on-resize! (fn [] nil)]
      (let [[resized _] (#'tui/update-fn state (msg/window-size 100 14))]
        (is (< (get-in resized [:list :height]) old-height)
            "the resize event applies the new terminal height to the list immediately")))))

(deftest empty-main-list-keeps-zero-scroll-offset
  (let [state (-> {:screen :board :origin :all :project "brian" :size [100 14]}
                  (#'tui/rebuild-list []))]
    (is (= 0 (get-in (#'tui/resize-current-list state) [:list :offset]))
        "empty lists stay at offset zero")))

(deftest board-open-routes-through-open-target
  (with-redefs [nido.coordinator.work/open-target (fn [_ _] {:project :brian :session "live"})
                nido.ui.tui/selected-workstream (fn [_] {:ws-id "w1"})
                nido.ui.tui/enter-session (fn [s _ sn _] [(assoc s ::opened sn) nil])]
    (let [[s' _] (#'tui/update-board (board-state :all) (msg/key-press "o"))]
      (is (= "live" (::opened s')) "open resolves the session via work/open-target"))))

(deftest board-offers-no-intake-gestures
  ;; p (promote) and x (dismiss) were intake gestures; the board no longer binds them.
  (let [calls (atom [])]
    (with-redefs [nido.ui.tui/selected-workstream (fn [_] {:ws-id "w1" :br-id "BR-1"})
                  nido.coordinator.work/set-stage! (fn [& args] (swap! calls conj args) {:decision :promote})
                  nido.coordinator.work/dismiss!   (fn [& args] (swap! calls conj args) {:decision :dismissed})
                  nido.ui.tui/current-rows (constantly [])]
      (doseq [k ["p" "x"]]
        (#'tui/update-board (board-state :all) (msg/key-press k)))
      (is (= [] @calls)))))

(deftest board-done-sets-stage-done
  (let [calls (atom [])]
    (with-redefs [nido.ui.tui/selected-workstream (fn [_] {:ws-id "w1" :br-id "BR-1"})
                  nido.coordinator.work/set-stage! (fn [_ id target] (swap! calls conj [id target]) {:decision :done})
                  nido.ui.tui/current-rows (constantly [])]
      (#'tui/update-board (board-state :all) (msg/key-press "d"))
      (is (= [["w1" :done]] @calls) "d → set-stage! :done"))))

(deftest board-done-names-a-refusal
  ;; A slice is done only by landing and a drain only on its observed exit: set-stage! refuses
  ;; both, and the status line must say so rather than report the close.
  (with-redefs [nido.ui.tui/selected-workstream (fn [_] {:ws-id "s1"})
                nido.coordinator.work/set-stage! (fn [_ _ _] {:decision :refused :message "land it"})
                nido.ui.tui/current-rows (constantly [])]
    (let [[s' _] (#'tui/update-board (board-state :all) (msg/key-press "d"))]
      (is (str/includes? (:status s') "land it"))
      (is (not (str/starts-with? (:status s') "marked"))))))

(deftest board-d-on-winding-down-row-arms-bring-down
  ;; d on a winding-down row is contextual: it arms the bring-down busy action
  ;; instead of falling through to done-selected.
  (let [state (#'tui/rebuild-list {:screen :board :project "p" :origin :all}
                                  [{:title "x" :description ""
                                    :data {:ws-id "w" :stage :winding-down :label "leftover"
                                           :sessions ["s1"]}}])
        [state' _] (#'tui/update-fn state (msg/key-press "d"))]
    (is (= :bring-down (get-in state' [:busy :verb])))
    (is (= "leftover" (get-in state' [:busy :subject])))))

(deftest board-n-opens-create-session
  (let [[s' _] (#'tui/update-board (board-state :all) (msg/key-press "n"))]
    (is (= :create-session (:modal s')) "n opens the new-workstream modal"))
  (is (= :ops (:modal (first (#'tui/update-board (board-state :all) (msg/key-press "s")))))
      "s opens the ops overlay"))

(deftest board-tab-cycles-origin-filter
  (with-redefs [nido.ui.tui/current-rows (constantly [])]
    (let [[s' _] (#'tui/update-board (board-state :all) (msg/key-press "tab"))]
      (is (= :notion (:origin s'))))))

(deftest space-toggles-the-band-under-the-cursor
  ;; Cursor on a folded In progress header → space unfolds it (drops it from the
  ;; collapsed set); space again re-folds. A no-op when the cursor isn't on a band.
  (with-redefs [nido.ui.tui/selected-data (fn [_] {:nido.ui.tui/band :in-progress})
                nido.ui.tui/current-rows (constantly [])]
    (let [state  (assoc (board-state :all) :collapsed #{:shipping :in-progress})
          [s1 _] (#'tui/update-board state (msg/key-press " "))]
      (is (= #{:shipping} (:collapsed s1)) "space unfolds the band under the cursor")
      (let [[s2 _] (#'tui/update-board s1 (msg/key-press " "))]
        (is (= #{:shipping :in-progress} (:collapsed s2)) "space again re-folds it")))))

(deftest space-on-a-non-band-row-is-a-noop
  (with-redefs [nido.ui.tui/selected-data (fn [_] {:ws-id "w1"})
                nido.ui.tui/current-rows (constantly [])]
    (let [state  (assoc (board-state :all) :collapsed #{:in-progress})
          [s' _] (#'tui/update-board state (msg/key-press " "))]
      (is (= #{:in-progress} (:collapsed s')) "space leaves the fold set untouched on a workstream row"))))

(deftest board-footer-surfaces-the-fold-toggle
  (is (re-find #"fold" (#'tui/footer {:screen :board :origin :all}))
      "board footer documents the [space] fold toggle"))

(deftest workstream-esc-returns-to-board
  (with-redefs [nido.ui.tui/current-rows (constantly [])]
    (let [st (assoc (board-state :all) :screen :workstream :ws-id "w1" :ws-label "x")
          [back _] (#'tui/update-workstream st (msg/key-press "escape"))]
      (is (= :board (:screen back)) "esc returns to the board"))))

(deftest workstream-enter-opens-the-environment-chat
  (with-redefs [nido.coordinator.work/environment (fn [_ _] {:name "impl-br-1"})
                nido.ui.tui/enter-session (fn [s _ sn _] [(assoc s ::opened sn) nil])]
    (let [st (assoc (board-state :all) :screen :workstream :project "brian" :ws-id "w1")
          [s' _] (#'tui/update-workstream st (msg/key-press "enter"))]
      (is (= "impl-br-1" (::opened s')) "enter opens the resolved environment's chat"))))

(deftest workstream-o-opens-browser-when-running
  (let [opened (atom nil)]
    (with-redefs [nido.coordinator.work/environment (fn [_ _] {:name "impl-br-1"})
                  nido.ui.dev/session-dev-state (fn [& _] {:state :running :url "http://localhost:3100"})
                  nido.ui.tui/open-browser! (fn [url] (reset! opened url))]
      (let [st (assoc (board-state :all) :screen :workstream :project "brian" :ws-id "w1")
            [s' _] (#'tui/update-workstream st (msg/key-press "o"))]
        (is (= "http://localhost:3100" @opened) "o opens the dev URL")
        (is (str/includes? (:status s') "opening"))))))

(deftest workstream-o-hints-when-no-url
  (let [opened (atom :not-called)]
    (with-redefs [nido.coordinator.work/environment (fn [_ _] {:name "impl-br-1"})
                  nido.ui.dev/session-dev-state (fn [& _] {:state :down})
                  nido.ui.tui/open-browser! (fn [url] (reset! opened url))]
      (let [st (assoc (board-state :all) :screen :workstream :project "brian" :ws-id "w1")
            [s' _] (#'tui/update-workstream st (msg/key-press "o"))]
        (is (= :not-called @opened) "o does not open the browser when the env is down")
        (is (str/includes? (:status s') "no app URL"))))
    (testing "a running session that has no app is not told to start"
      (with-redefs [nido.coordinator.work/environment (fn [_ _] {:name "impl-br-1"})
                    nido.ui.dev/session-dev-state (fn [& _] {:state :running :url nil})
                    nido.ui.tui/open-browser! (fn [url] (reset! opened url))]
        (let [st (assoc (board-state :all) :screen :workstream :project "brian" :ws-id "w1")
              [s' _] (#'tui/update-workstream st (msg/key-press "o"))]
          (is (= :not-called @opened))
          (is (= "(impl-br-1 has no app to open)" (:status s'))))))))

(deftest workstream-d-stops-and-r-restarts-the-environment
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/environment (fn [_ _] {:name "impl-br-1"})
                  nido.ui.dev/dev-action! (fn [p w s a] (swap! calls conj [p w s a]) (future nil))]
      (let [st (assoc (board-state :all) :screen :workstream :project "brian" :ws-id "w1")]
        (#'tui/update-workstream st (msg/key-press "d"))
        (#'tui/update-workstream st (msg/key-press "r"))
        (is (= [["brian" "w1" "impl-br-1" "stop"] ["brian" "w1" "impl-br-1" "restart"]] @calls)
            "d stops and r restarts the environment via dev-action")))))

(deftest workstream-X-opens-destroy-confirm
  (with-redefs [nido.coordinator.work/environment (fn [_ _] {:name "impl-br-1"})]
    (let [st (assoc (board-state :all) :screen :workstream :project "brian" :ws-id "w1")
          [s' _] (#'tui/update-workstream st (msg/key-press "X"))]
      (is (= :confirm-destroy (:modal s')) "X opens the destroy confirmation modal")
      (is (= "impl-br-1" (-> s' :modal-target :session))))))

(deftest workstream-u-starts-the-environment
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/environment (fn [_ _] {:name "impl-br-1"})
                  nido.ui.dev/dev-action! (fn [p w s a] (swap! calls conj [p w s a]) (future nil))]
      (let [st (assoc (board-state :all) :screen :workstream :project "brian" :ws-id "w1")]
        (#'tui/update-workstream st (msg/key-press "u"))
        (is (= [["brian" "w1" "impl-br-1" "start"]] @calls) "u starts the environment via dev-action")))))

(deftest workstream-key-no-env-sets-status
  (with-redefs [nido.coordinator.work/environment (fn [_ _] nil)]
    (let [st (assoc (board-state :all) :screen :workstream :project "brian" :ws-id "w1")
          [s' cmd] (#'tui/update-workstream st (msg/key-press "u"))]
      (is (str/includes? (:status s') "no runnable version"))
      (is (nil? cmd)))))

(deftest workstream-footer-lists-environment-verbs
  (let [f (#'tui/footer {:screen :workstream})]
    (doseq [verb ["[u] start" "[d] stop" "[r] restart" "[o] browser" "[w]orktree"]]
      (is (str/includes? f verb)))))

(deftest environment-block-renders-resolved-session-facts
  (with-redefs [nido.coordinator.work/environment (fn [_ _] {:name "impl-br-1" :weight :heavy})
                nido.ui.dev/session-dev-state (fn [& _] {:state :running :url "http://impl-br-1.brian.localhost"})
                nido.session.lifecycle/list-all-data
                (fn [_] {:sessions [{:name "impl-br-1" :container "nido-t-brian-impl-br-1"
                                     :worktree "/wt/impl-br-1"}]})
                nido.session.state/session-home-dir (fn [_ _] "/home/brian/impl-br-1")
                nido.ui.tui/session-link-entries (fn [_ _] [])]
    (let [block (#'tui/environment-block "brian" "w")]
      (is (str/includes? block "running") "live dev-state status shown")
      (is (str/includes? block "http://impl-br-1.brian.localhost") "app URL shown")
      (is (str/includes? block "nido-t-brian-impl-br-1") "its container shown"))
    (with-redefs [nido.ui.dev/session-dev-state (fn [& _] {:state :running :url nil})]
      (let [block (#'tui/environment-block "brian" "w")]
        (is (str/includes? block "running"))
        (is (not (str/includes? block "http://")) "no address for a session that has no app")))))

(deftest environment-block-empty-state-when-no-env
  (with-redefs [nido.coordinator.work/environment (fn [_ _] nil)]
    (is (str/includes? (#'tui/environment-block "brian" "w") "no runnable version")
        "empty state when the workstream has no heavy session")))

(deftest session-info-body-lists-link-and-basic-info
  ;; The inline block lists the session's links plus the basic info the user
  ;; missed: app URL, container, session home, worktree.
  (with-redefs [nido.session.state/session-home-dir (fn [_ _] "/home/brian/impl-br-1")
                nido.ui.tui/session-link-entries
                (fn [_ _] [{:type :notion :url "https://notion.so/BR-1" :title "BR-1"}])
                nido.session.links/group-by-type (fn [es] {:notion es})
                nido.session.links/display-labels (fn [_ _] "Notion")]
    (let [body (#'tui/session-info-body "brian" "impl-br-1"
                                        {:worktree "/wt/impl-br-1" :container "nido-t-brian-impl-br-1"
                                         :url "http://impl-br-1.brian.localhost"})]
      (is (str/includes? body "http://impl-br-1.brian.localhost") "app URL listed")
      (is (str/includes? body "nido-t-brian-impl-br-1") "container listed")
      (is (str/includes? body "worktree") "worktree listed")
      (is (str/includes? body "https://notion.so/BR-1") "session link listed"))))

(deftest stage-picker-promotes-to-the-chosen-target
  (let [calls (atom [])]
    (with-redefs [nido.ui.tui/selected-workstream (fn [_] {:ws-id "w1" :promote-id "BR-1"})
                  nido.coordinator.work/set-stage! (fn [_ id t] (swap! calls conj [id t]) {:decision :advanced})
                  nido.ui.tui/current-rows (constantly [])]
      (let [opened (first (#'tui/open-stage-picker (board-state :all)))]
        (is (= :stage-picker (:modal opened)))
        (let [picked (assoc-in opened [:modal-target :picker]
                               (#'tui/picker-list [{:title "ready" :data :ready}]))
              [s' _] (#'tui/update-stage-picker picked (msg/key-press "enter"))]
          (is (= [["w1" :ready]] @calls) "P → set-stage! to the picked stage")
          (is (nil? (:modal s')) "picker closes after pick"))))))

(deftest s-opens-the-ops-overlay
  (let [state (#'tui/rebuild-list {:screen :board :project "p" :origin :all} [])
        [state' _] (#'tui/update-fn state (msg/key-press "s"))]
    (is (= :ops (:modal state')))))

(deftest ops-overlay-routes-to-the-levers
  (with-redefs [nido.coordinator.control/halted? (fn [] false)]
    (let [state {:screen :board :project "p" :origin :all :modal :ops}
          [s-h _] (#'tui/update-fn state (msg/key-press "h"))
          [s-esc _] (#'tui/update-fn state (msg/key-press "escape"))]
      (is (= :halt-confirm (:modal s-h)))
      (is (nil? (:modal s-esc))))))

(deftest ops-overlay-routes-c-to-clear-breaker
  (with-redefs [nido.coordinator.control/tripped-triggers
                (constantly [{:project :brian :trigger :t :info {:tripped? true}}])]
    (let [state {:screen :board :project "p" :origin :all :modal :ops}
          [s' _] (#'tui/update-fn state (msg/key-press "c"))]
      (is (= :clear-breaker (:modal s'))))))

(deftest ops-overlay-offers-each-breaker-only-the-lever-that-acts-on-it
  (let [paused  {:project :brian :trigger :smoke :info {:disabled-by-user? true :note "RAM"}}
        tripped {:project :brian :trigger :t :info {:tripped? true}}
        state   {:screen :board :project "p" :origin :all :modal :ops}
        titles  (fn [s] (map :title (get-in s [:modal-target :picker :items])))]
    (with-redefs [nido.coordinator.control/tripped-triggers (constantly [paused tripped])]
      (let [[s-c _] (#'tui/update-fn state (msg/key-press "c"))
            [s-r _] (#'tui/update-fn state (msg/key-press "r"))]
        (is (= :clear-breaker (:modal s-c)))
        (is (= 1 (count (get-in s-c [:modal-target :picker :items]))) "clear lists the trip alone")
        (is (= :resume-trigger (:modal s-r)))
        (is (= 1 (count (get-in s-r [:modal-target :picker :items]))) "resume lists the pause alone")))
    (with-redefs [nido.coordinator.control/tripped-triggers (constantly [tripped])]
      (is (nil? (:modal (first (#'tui/update-fn state (msg/key-press "r")))))
          "no pause, no resume picker"))
    (let [calls (atom [])]
      (with-redefs [nido.coordinator.control/tripped-triggers (constantly [paused])
                    nido.coordinator.control/resume-trigger!  (fn [p t] (swap! calls conj [:resume p t]))
                    nido.coordinator.control/clear-breaker!   (fn [p t] (swap! calls conj [:clear p t]))]
        (let [[s-r _] (#'tui/update-fn state (msg/key-press "r"))
              [s' _]  (#'tui/update-fn s-r (msg/key-press "enter"))]
          (is (= [[:resume :brian :smoke]] @calls) "enter on a pause resumes it, and clears nothing")
          (is (nil? (:modal s'))))))))

(deftest ops-overlay-routes-f-to-fire-trigger
  (with-redefs [nido.platform.project/list-projects (constantly {"brian" {}})
                nido.coordinator.control/triggers-for (constantly [])]
    (let [state {:screen :board :project "p" :origin :all :modal :ops}
          [s' _] (#'tui/update-fn state (msg/key-press "f"))]
      (is (= :fire-pick-trigger (:modal s'))))))

(deftest ops-overlay-routes-p-to-pickup-input
  (let [state {:screen :board :project "p" :origin :all :modal :ops}
        [s' _] (#'tui/update-fn state (msg/key-press "p"))]
    (is (= :pickup-input (:modal s')))))

(deftest system-screen-is-gone
  (is (nil? (resolve 'nido.ui.tui/enter-system)))
  (is (nil? (resolve 'nido.ui.tui/update-system))))

(deftest board-no-longer-handles-system-levers
  (doseq [k ["f" "h" "c"]]
    (let [[s' _] (#'tui/update-board (board-state :all) (msg/key-press k))]
      (is (nil? (:modal s')) (str "board key " k " no longer opens a coordinator modal")))))

(deftest board-rows-include-winding-down-band
  ;; A closed workstream still holding live sessions renders as a trailing
  ;; "Winding down" band — the one place bring-down! applies.
  (with-redefs [nido.coordinator.work/grouped
                (fn [& _] {:incoming [] :in-progress [] :shipping []
                          :triage {:in-flight [] :queued []}
                          :winding-down [{:ws-id "w" :origin :scratch
                                          :label "leftover" :outcome :done
                                          :sessions ["s1"] :stage :winding-down}]})
                nido.coordinator.work/live-session-names (constantly #{"s1"})]
    (let [titles (map :title (#'tui/board-rows :brian :all #{} {}))]
      (is (some #(str/includes? % "Winding down") titles))
      (is (some #(str/includes? % "leftover") titles)))))

;; ---------------------------------------------------------------------------
;; Task 8: composable facet sub-queue selectors
;; ---------------------------------------------------------------------------

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))] (cstate/ensure-dirs!) (f))
         (finally (fs/delete-tree tmp)))))

;; The band is status's, and a stage only places a row once a choice records it: minting a
;; workstream at a stage records nothing, so these mint it and then choose the stage.
(defn- in-progress! [opts]
  (let [w (workstream/create! :brian (assoc opts :stage :triaging))]
    (workstream/advance-stage! :brian (:id w) :in-progress)))

(deftest step-facet-cycles-all-then-present-values
  ;; pure helper: given the value list, stepping wraps through :all + values
  (is (= "Teacher" (#'tui/step-facet :all ["Teacher" "Student"] 1)))
  (is (= "Student" (#'tui/step-facet "Teacher" ["Teacher" "Student"] 1)))
  (is (= :all (#'tui/step-facet "Student" ["Teacher" "Student"] 1)) "wraps to :all"))

(deftest board-rows-filter-by-facet
  (with-tmp
    (fn []
      ;; redef the liveness oracle so the board doesn't hit lifecycle;
      ;; pass an EMPTY collapsed set so no band is folded out of the row list.
      (with-redefs [nido.coordinator.work/live-session-names (constantly #{})]
        (in-progress! { :external-refs [{:adapter :notion :id "BR-1"}]
                                    :facets {:app-domain ["Teacher"]}})
        (in-progress! { :external-refs [{:adapter :notion :id "BR-2"}]
                                    :facets {:app-domain ["Student"]}})
        (let [n-ws (fn [ff] (->> (#'tui/board-rows :brian :all #{} ff)
                                 (keep :data) (filter map?) (keep :ws-id) count))]
          (is (= 2 (n-ws {:app-domain :all})) "both visible, no constraint")
          (is (= 1 (n-ws {:app-domain "Teacher"})) "only Teacher with the Teacher selector"))))))

(deftest facet-strip-hidden-on-non-facet-origin
  ;; facet-strip should render nothing on non-facet-bearing origins (:slack,
  ;; :github, :scratch) even when dimensions are configured.
  (with-redefs [nido.coordinator.work/facet-dimensions (constantly [:app-domain])]
    (is (str/blank? (#'tui/facet-strip :brian :slack {:app-domain :all}))
        "facet-strip returns blank on :slack origin")
    (is (str/blank? (#'tui/facet-strip :brian :github {:app-domain :all}))
        "facet-strip returns blank on :github origin")
    (is (str/blank? (#'tui/facet-strip :brian :scratch {:app-domain :all}))
        "facet-strip returns blank on :scratch origin")
    (is (not (str/blank? (#'tui/facet-strip :brian :notion {:app-domain :all})))
        "facet-strip renders on :notion origin")
    (is (not (str/blank? (#'tui/facet-strip :brian :all {:app-domain :all})))
        "facet-strip renders on :all origin")))

(deftest board-rows-ignores-facets-on-non-facet-origin
  ;; A non-empty facet-filter (e.g. {:app-domain "Teacher"}) must NOT filter rows
  ;; on :slack/:github/:scratch origins — those workstreams have no facets and
  ;; would disappear otherwise.
  (with-tmp
    (fn []
      (with-redefs [nido.coordinator.work/live-session-names (constantly #{})]
        ;; Slack workstream: no facets
        (in-progress! {
                                    :external-refs [{:adapter :slack-message :id "slack-C-1.0"}]})
        ;; Notion workstream: has facets
        (in-progress! {
                                    :external-refs [{:adapter :notion :id "BR-1"}]
                                    :facets {:app-domain ["Teacher"]}})
        (let [count-ws (fn [origin ff]
                         (->> (#'tui/board-rows :brian origin #{} ff)
                              (keep :data) (filter map?) (keep :ws-id) count))]
          ;; :slack origin: facet filter is ignored → Slack ws still shows
          (is (= 1 (count-ws :slack {:app-domain "Teacher"}))
              "Slack workstream still shows on :slack origin even with Teacher facet filter active")
          ;; :notion origin: facet filter IS applied → only the Teacher ws shows
          (is (= 1 (count-ws :notion {:app-domain "Teacher"}))
              "Notion workstream shows on :notion origin with matching Teacher facet filter"))))))

;; ---------------------------------------------------------------------------
;; Task 4.4: per-session dev-environment controls in the workstream detail view
;; ---------------------------------------------------------------------------

(deftest dev-start-key-runs-dev-action
  (let [calls (atom [])]
    (with-redefs [nido.ui.dev/dev-action!
                  (fn [p w s a] (swap! calls conj [p w s a]) (future nil))]
      (#'nido.ui.tui/dev-start! "brian" "ws-1" "impl-br-1")
      (is (= [["brian" "ws-1" "impl-br-1" "start"]] @calls)))))

;; ---------------------------------------------------------------------------
;; Task 3 (pickup design): TUI pickup input box — drive a Notion ticket by
;; URL/id from the ops overlay, no board browsing.
;; ---------------------------------------------------------------------------

(deftest pickup-input-submit-drives-the-resolved-ticket
  (let [calls (atom [])]
    (with-redefs [work/pickup! (fn [project input token]
                                   (swap! calls conj [project input token])
                                   {:decision :driving :ref {:id "BR-42"} :queued {:id 1}})
                  client/keychain-token (constantly "tok-123")]
      (let [opened (first (#'tui/open-pickup-input (board-state :all)))
            typed  (assoc opened :modal-input
                          (text-input/set-value (:modal-input opened) "  BR-42  "))
            [s' _] (#'tui/update-pickup-input typed (msg/key-press "enter"))]
        (is (= [["brian" "BR-42" "tok-123"]] @calls)
            "submit trims the typed input and passes project + keychain token to pickup!")
        (is (nil? (:modal s')) "submit closes the modal")
        (is (str/includes? (:status s') "driving BR-42")
            "status reflects the :driving decision")))))

(deftest pickup-input-submit-reports-an-unresolved-ref
  (with-redefs [work/pickup! (constantly {:decision :unresolved :error :not-found})
                client/keychain-token (constantly "tok-123")]
    (let [opened (first (#'tui/open-pickup-input (board-state :all)))
          typed  (assoc opened :modal-input (text-input/set-value (:modal-input opened) "junk"))
          [s' _] (#'tui/update-pickup-input typed (msg/key-press "enter"))]
      (is (nil? (:modal s')) "submit closes the modal even when unresolved")
      (is (str/includes? (:status s') "could not resolve")
          "status reflects the :unresolved decision"))))

(deftest pickup-input-escape-cancels
  (let [opened (first (#'tui/open-pickup-input (board-state :all)))
        [s' _] (#'tui/update-pickup-input opened (msg/key-press "escape"))]
    (is (nil? (:modal s')) "esc cancels without calling pickup!")))

(deftest board-rows-draw-the-awaiting-gate-band-with-its-gate
  (with-redefs [nido.coordinator.work/grouped
                (fn [& _]
                  {:awaiting-gate [{:ws-id "g1" :origin :scratch :label "migration" :stage :awaiting-gate
                                    :phase {:current 1 :of 2 :landed? true
                                            :exit {:criterion "a quiet week"}
                                            :next {:claim "c" :exit {:criterion "nothing reads it"}}}}]
                   :triage {:in-flight [] :queued []}})
                nido.coordinator.work/live-session-names (constantly #{})]
    (let [rows (#'tui/board-rows "brian" :all)
          item (first (filter #(= "g1" (get-in % [:data :ws-id])) rows))]
      (is (some #(re-find #"Awaiting gate" (:title %)) rows))
      (is (str/includes? (:title item) "[phase 1/2]"))
      (is (= "gate: a quiet week" (:description item))))))

;; ---------------------------------------------------------------------------
;; Live-refresh tick: the board is rebuilt when its inputs move, not every tick.
;; An idle TUI on brian used to re-read 419 workstreams every 1.5s.
;; ---------------------------------------------------------------------------

(defn- tick-builds
  "Tick the board once per clock reading in `clock`, the stamp reading the
   matching entry of `stamps`; how many ticks rebuilt it."
  [stamps clock]
  (let [builds (atom 0)
        stamps (atom stamps)]
    (with-redefs [work/board-stamp (fn [_] (let [s (first @stamps)] (swap! stamps rest) s))
                  tui/current-rows (fn [_] (swap! builds inc) [])
                  tui/refresh-list (fn [s _] s)]
      (reduce #(#'tui/tick-rows %1 %2) {:screen :board :project "brian"} clock))
    @builds))

(deftest tick-skips-the-rebuild-while-the-board-stamp-holds
  (is (= 1 (tick-builds [:a :a :a] [0 1500 3000]))
      "an unchanged stamp inside the backstop costs no rebuild"))

(deftest tick-rebuilds-when-the-board-stamp-moves
  (is (= 2 (tick-builds [:a :a :b :b] [0 1500 3000 4500]))
      "a change on disk shows on the next tick"))

(deftest tick-rebuilds-after-the-backstop-whatever-the-stamp
  (is (= 2 (tick-builds [:a :a] [0 30000]))
      "what no stamp sees — a released lock, a dead port — still shows"))

(deftest a-rebuild-between-ticks-does-not-restart-the-backstop
  (let [builds (atom 0)]
    (with-redefs [work/board-stamp (constantly :a)
                  tui/current-rows (fn [_] (swap! builds inc) [])
                  tui/refresh-list (fn [s _] s)
                  tui/rebuild-list (fn [s _] s)]
      (let [ticked   (#'tui/tick-rows {:screen :board :project "brian"} 0)
            filtered (#'tui/set-facet ticked "Type" "Bug")]
        (is (= 2 @builds) "the filter change rebuilt the rows itself")
        (let [early (#'tui/tick-rows filtered 29999)]
          (is (= 2 @builds) "the stamp the last tick took still holds")
          (#'tui/tick-rows early 30000)
          (is (= 3 @builds) "30s after the last tick's rebuild, however recent the filter's"))))))

(deftest a-board-not-yet-held-waits-for-the-sweep-instead-of-building
  ;; The first build of a project with thousands of workstreams takes a minute; made on
  ;; the TUI's loop it froze the whole TUI the moment the project was opened.
  (with-redefs [work/holding?      (constantly true)
                work/held?         (constantly false)
                work/refresh-list! (fn [& _] (throw (ex-info "built on the TUI's loop" {})))
                work/board-stamp   (fn [& _] (throw (ex-info "built on the TUI's loop" {})))]
    (let [s (#'tui/enter-board {} "nido")]
      (is (= [::tui/loading] (mapv :data (#'tui/current-rows s))))
      (is (= :board (:screen (#'tui/tick-rows s 1500)))
          "a tick redraws the placeholder and refreshes nothing"))))

(deftest entering-a-session-opens-a-tab-on-it
  (let [opened (atom [])]
    (with-redefs [lifecycle/warp?      (constantly true)
                  lifecycle/spawn-tab! (fn [sn opts] (swap! opened conj [sn opts]) "/home")]
      (#'tui/enter-session {} :brian "mine" :worktree)
      (is (= [["mine" {:project :brian :cd :worktree}]] @opened)))))

(deftest a-tick-survives-the-core-restarting
  ;; Every landing restarts the core; a tick that threw while its socket was gone ended the TUI.
  (let [state (assoc (board-state :all) :status "earlier")
        down  (ex-info "the core daemon is not running" {:core :unreachable :socket "/x"})
        tick  (fn [s] (first (#'tui/update-fn s {:type :nido.ui.tui/tick})))]
    (with-redefs [work/refresh-list! (fn [& _] (throw down))]
      (let [s (tick state)]
        (is (= (:list state) (:list s)) "the board keeps what it last read")
        (is (re-find #"core is not answering" (:status s)))
        (with-redefs [work/refresh-list! (fn [& _] nil)
                      work/board-stamp   (constantly 1)
                      work/grouped       (constantly {})]
          (is (nil? (:status (tick s))) "the first tick that succeeds clears what the fault said"))))
    (with-redefs [work/refresh-list! (fn [& _] (throw (ex-info "boom" {})))]
      (is (re-find #"refresh failed: boom" (:status (tick state))) "any other failure is said too"))))

(deftest the-board-s-tick-waits-for-its-rows-to-move-not-the-clock
  ;; The feed and the sweep keep the held rows current; the board's tick waits to be told they
  ;; moved — or that a key was pressed — rather than polling the core every second and a half.
  (let [woke (fn [] (let [seen @@#'tui/nudges] (future (#'tui/await-nudge seen 5000) :woke)))
        told (atom nil)]
    (with-redefs [work/on-commit! (fn [_ f] (reset! told f))]
      (#'tui/listen-for-moves!))
    (let [w (woke)]
      (Thread/sleep 100)
      (@told "nido/ws-1")
      (is (= :timeout (deref w 300 :timeout)) "a commit that moved no held row wakes nothing")
      (@told [:outside :nido.coordinator.work/held-version])
      (is (= :woke (deref w 1000 :timeout)) "the held rows moving does"))
    (let [w (woke)]
      (Thread/sleep 100)
      (#'tui/update-fn {:screen :projects} {:type :key-press :key "x"})
      (is (= :woke (deref w 1000 :timeout)) "and so does a key: the screen may have changed"))))

(deftest a-nudge-while-no-tick-waits-is-not-lost
  ;; A commit landing while the board rebuilds must tick it again, not wait for the backstop.
  (let [seen @@#'tui/nudges]
    (#'tui/nudge!)
    (is (= :woke (deref (future (#'tui/await-nudge seen 5000) :woke) 1000 :timeout)))))

(deftest a-merge-waiting-its-turn-lights-no-dot
  ;; [merge-queued-is-underway-not-live-mark]
  (let [lit? (fn [doing] (boolean (#'tui/doing-str {:doing doing})))]
    (is (lit? {:source :claim :kind :review}))
    (is (lit? {:source :merge :phase :merging}))
    (is (not (lit? {:source :merge :phase :queued})))
    (is (not (lit? nil)))))
