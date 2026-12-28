(ns nido.ui.drains-view-test
  "The drains index and a drain's page, rendered from view-drains' value: a row per open drain
   linking to its page, a header on every tab, Needs you only while a decision is owed, Land
   beside its checks and primary only on a cleared slice, exemption said as its own status and
   never as zero, and every fold, filter and typed reason held in a signal outside the fragment."
  (:require
   [nido.test.drain-claim]
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [hiccup2.core :as h]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.reading.card :as card]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.qa-test :as qt]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.drain :as source-drain]
   [nido.coordinator.view.drains :as view]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.ui.components.state :as state]
   [nido.ui.views :as views]
   [nido.test.reviews :as reviews]))

(def ^:private due-all
  "Every instance these tests plan, read due by their census."
  ["g@a" "g@b" "g@brian.a.x" "g@brian.gen.z" "g@quiz"])

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))
                       source-drain/last-poll (constantly {:at "2026-11-30T10:00:00Z" :outcome {:unchanged 3}})]
           (f))
         (finally (fs/delete-tree tmp)))))

(def ^:private p :brian)

(def ^:private a-recipe
  {:steps ["move it"] :ready-gates ["bb test green" "review converged"] :standing-orders ["keep it small"]
   :counter {:command "bb countdown"}})

(defn- passed! [s]
  (reviews/review! p s :converged))

(defn- a-drain [& [exempt]]
  (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "wrap-conn deleted"}))
        v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "first cut" :recipe a-recipe}))
        c (drain/record-census! p d (cond-> {:recipe v :remaining 3 :due due-all}
                                      exempt (assoc :exempt exempt)))]
    {:d d :v v :c c}))

(defn- read-drain
  "Drain `d` as its page shows it, each slice handed in as the pipeline places it."
  [d]
  (view/drain p d (into {} (for [{:keys [ws-id]} (drain/slices (ws/read-ws p d))
                                 :let [at (pipeline/of p ws-id)]]
                             [ws-id (cond-> {:engagement :settled}
                                      (card/person-lands? at)            (assoc :lands :person)
                                      (= :slice-autonomous (:at at))     (assoc :lands :nido))]))))

(defn- frag [d tab] (views/drain-fragment (read-drain d) tab nil))

(deftest the-index-lists-each-open-drain-linking-to-its-page
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)
            html (views/drains-fragment [(read-drain d) {:project "nido" :unreadable "ledger gone"}])]
        (is (str/includes? html (str "/structure/drains/brian/" d)))
        (is (str/includes? html "wrap-conn deleted"))
        (is (str/includes? html "nido&apos;s drains could not be read: ledger gone"))
        (is (str/includes? html "<meter"))))))

(deftest an-unreadable-project-is-never-said-to-have-no-drain
  ;; [index-row-per-drain]
  (is (str/includes? (views/drains-fragment []) "No drain is open"))
  (let [html (views/drains-fragment [{:project "nido" :unreadable "ledger gone"}])]
    (is (str/includes? html "could not be read: ledger gone"))
    (is (not (str/includes? html "No drain is open")))))

(deftest the-header-is-on-every-tab-and-each-tab-is-a-link
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)]
        (doseq [tab [:overview :coverage :recipe :activity]]
          (testing tab
            (let [html (frag d tab)]
              (is (str/includes? html "<h1>wrap-conn deleted</h1>"))
              (is (re-find (re-pattern (str "aria-current=\"page\"[^>]*\\?tab=" (name tab) "\"")) html)
                  "the current tab is the URL's")
              (is (not (re-find #"<details|<dialog" html)) "no fold whose state lives in the DOM"))))))))

(deftest a-drain-with-no-exit-label-is-titled-by-its-id
  (with-tmp
    (fn []
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"}})]
        (is (str/includes? (frag d :overview) (str "<h1>" d "</h1><p class=\"meta\">" (name p) " · established by"))
            "and the line under it does not say the id again")
        (is (str/includes? (views/drains-fragment [(read-drain d)])
                           (str d "</a><div class=\"meta\">" (name p) "</div>"))
            "nor does its row in the list")))))

(deftest nothing-waits-on-you-is-never-said-while-the-next-move-is-the-persons
  ;; [next-move-derived-from-the-value-shown-replaces-empty-needs-you]
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)
            page  (fn [nxt] (views/drain-fragment (assoc (read-drain d) :needs [] :claim nil :next nxt) :overview))
            says? (fn [nxt] (str/includes? (page nxt) "Nothing waits on you"))]
        (doseq [owner [:coordinator :slice :nido]]
          (is (says? {:owner owner :why "it works"}) (str owner)))
        (doseq [why ["a question on the drain waits for your answer" "the gate of its next phase waits for you"]]
          (is (not (says? {:owner :person :why why})))
          (is (str/includes? (page {:owner :person :why why}) (str "you</span> " why))))
        (let [closed (page {:owner :nobody :why "the drain is closed"})]
          (is (str/includes? closed "<p class=\"meta\">The drain is closed.</p>"))
          (is (not (str/includes? closed "Nothing waits on you")))
          (is (not (re-find #"(?i)>nobody<" closed))))))))

(deftest needs-you-only-while-a-decision-is-owed-and-land-beside-its-checks
  (with-tmp
    (fn []
      (let [{:keys [d c]} (a-drain)]
        (is (not (str/includes? (frag d :overview) "Needs you")) "nothing owed: no section")
        (is (str/includes? (frag d :overview) "Nothing waits on you"))
        (let [s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@brian.a.x"] :rests-on [] :census c}) :nido)]
          (testing "an uncleared slice slice-unlandable refuses shows why, and no Land"
            (let [html (frag d :overview)]
              (is (str/includes? html "has not passed a review of its batch"))
              (is (not (str/includes? html (str "/land/" s))))))
          (passed! s)
          (testing "uncleared and admitted: Land only as an override behind a confirm"
            (let [html (frag d :overview)]
              (is (str/includes? html "Land without the coordinator&apos;s clearance")
                  "inside a menu")
              (is (str/includes? html "Land anyway"))
              (is (not (re-find #"btn btn-primary[^>]*/land/" html)) "never primary")
              (is (str/includes? html "the coordinator&apos;s clearance: not given")
                  "the override shows the checks land! makes beside it")
              (is (str/includes? html "every plan it rests on landed: yes"))
              (is (str/includes? html "Ready gates, judged together by that review — passed"))
              (is (str/includes? html "bb test green"))))
          (drain/clear-slice! p d s)
          (let [html (frag d :overview)]
            (is (<= 2 (count (re-seq #"the coordinator&apos;s clearance: given" html)))
                "checks beside the board's Land as well as the Needs-you card's")
            (is (str/includes? html "Needs you"))
            (is (re-find (re-pattern (str "btn btn-primary[^>]*/land/" s)) html) "primary on a cleared slice")
            (is (str/includes? html "no PR recorded"))
            (is (str/includes? html "Ready gates, judged together by that review — passed"))
            (is (str/includes? html "bb test green"))
            (is (str/includes? html "the coordinator&apos;s clearance: given"))))))))

(deftest no-land-on-a-slice-the-pipeline-places-elsewhere
  (with-tmp
    (fn []
      (with-redefs [project/qa (constantly :browser)]
        (let [{:keys [d c]} (a-drain)
              plan  (drain/plan-slice! p d {:instances ["g@brian.a.x"] :rests-on [] :census c})
              s     (drain/start-slice! p d plan :nido)
              lands #(count (re-seq (re-pattern (str "/land/" s)) (frag d :overview)))]
          (passed! s)
          (is (zero? (lands)) "QA is owed: no override")
          (drain/clear-slice! p d s)
          (is (zero? (lands)) "cleared: on neither the card nor the board")
          (ws/append-entry! p s {:kind :qa-plan}
                            (pr-str (-> (qt/none-plan 1) (dissoc :design) (assoc :batch {:plan plan}))))
          (is (= 2 (lands)) "no QA to walk: on both"))))))

(deftest a-proposal-card-carries-its-reason-counts-diff-and-reject
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)
            n (drain/propose-recipe! p d {:reason "add a gate" :recipe (update a-recipe :ready-gates conj "lint")})
            html (frag d :overview)]
        (is (str/includes? html "add a gate"))
        (is (str/includes? html "ready gates +1 −0"))
        (is (str/includes? html (str "/approve/" n)))
        (is (str/includes? html (str "/reject/" n)))
        (is (str/includes? html (str "data-bind=\"drReason_" n "\"")) "the reason lives in a signal")
        (is (str/includes? html (str "data-show=\"$drDiff_" n "\"")) "the full diff behind a control")))))

(deftest progress-freshness-and-the-burndown
  (with-tmp
    (fn []
      (let [{:keys [d v]} (a-drain)]
        (drain/record-census! p d {:recipe v :remaining 4 :due due-all
                                   :exempt [{:instance "g@brian.gen.z" :why "generated"}]})
        (let [html (frag d :overview)]
          (is (str/includes? html "The count rose 1"))
          (is (str/includes? html "Measured from reading #"))
          (is (str/includes? html "last checked"))
          (is (str/includes? html "Take census now"))
          (is (str/includes? html "class=\"chart drain-burndown\""))
          (is (str/includes? html "exempt instances") "the exempt count beside the remaining"))
        (let [dv   (update (read-drain d) :marks conj {:kind :landing :at "2099-01-01T00:00:00Z" :ws-id "ws-late"})
              html (views/drain-fragment dv :overview nil)]
          (is (str/includes? html "ws-late landed") "a landing after the newest census is still marked"))))))

(deftest coverage-shows-exemption-as-its-own-status-with-its-why
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain [{:instance "g@brian.gen.z" :why "generated code"}])
            html (frag d :coverage)]
        (is (str/includes? html "generated code"))
        (is (str/includes? html "tag-exempt"))
        (is (str/includes? html "data-bind=\"drFilter\""))
        (is (str/includes? html "$drFilter === &apos;exempt&apos;")
            "a generic shows only while one of its instances passes the filters")
        (is (str/includes? html "$drFilter !== &apos;&apos; || $drText !== &apos;&apos;")
            "and opens while a filter is set")
        (is (str/includes? html "g@brian.gen.z") "each instance by its id, grouped by generic")))))

(deftest an-instances-status-is-said-in-the-state-levels-words
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain [{:instance "g@brian.gen.z" :why "generated code"}])
            overview (frag d :overview)
            coverage (frag d :coverage)]
        (is (str/includes? overview "Misfits and residue"))
        (is (str/includes? overview (str "<td>" (h/html (state/site-state-tag :unbatched)) "</td>"))
            "a residue row says its status in the state level's chip")
        (doseq [[value words] [["unbatched" "residue"] ["planned" "planned"] ["in-slice" "in a slice"]
                               ["live" "live"] ["exempt" "exempt"]]]
          (is (str/includes? coverage (str "<option value=\"" value "\">" words "</option>"))
              "the filter offers a status in the words its chip says"))
        (is (not (str/includes? coverage "Exempt: ")) "the chip beside it says so")))))

(deftest recipe-and-activity
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)
            n (drain/propose-recipe! p d {:reason "nah" :recipe a-recipe})]
        (drain/reject-proposal! p d n "not this")
        (let [html (frag d :recipe)]
          (is (str/includes? html "Recipe v"))
          (is (str/includes? html "☐ bb test green"))
          (is (str/includes? html "first cut"))
          (is (str/includes? html "rejected: not this")))
        (let [html (frag d :activity)
              kinds (map second (re-seq #"<td>(drain|recipe proposed|recipe|census|recipe rejected)</td>" html))]
          (is (= ["drain" "recipe proposed" "recipe" "census" "recipe proposed" "recipe rejected"] kinds)))))))

(deftest the-page-seeds-its-signals-outside-the-polled-fragment
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)
            page (str (views/drain-page {:scope "brian"} (read-drain d) :coverage))]
        (is (str/includes? page "data-signals__ifmissing"))
        (is (str/includes? page (str "/_fragment/drain/brian/" d "?tab=coverage")) "the poll fetches the tab it is on")
        (is (< (str/index-of page "data-signals__ifmissing") (str/index-of page "id=\"drain-tab\"")))))))

(deftest an-escalation-card-asks-every-question-with-its-options
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)]
        (ws/append-entry! p d {:kind :blocker}
                          (pr-str {:format :blocker :summary "the counter overcounts" :after "the coordinator replans"
                                   :questions [{:id "q1" :question "Narrow the counter?"
                                                :options [{:label "Narrow" :summary "count only a.*"}
                                                          {:label "Keep" :summary "leave it"
                                                           :consequence "the census stays high"}]}
                                               {:id "q2" :question "Re-run the census now?"}]}))
        (let [html (frag d :overview)]
          (is (str/includes? html "Narrow the counter?"))
          (is (str/includes? html "Re-run the census now?"))
          (is (str/includes? html "count only a.*"))
          (is (str/includes? html "the census stays high")))))))

(deftest activity-names-a-structured-writer
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)
            dv   (update (read-drain d) :entries conj
                         {:seq 99 :at "2026-11-30T10:00:00Z" :kind :recut :by {:as :person} :summary "recut"}
                         {:seq 100 :at "2026-11-30T10:01:00Z" :kind :tension
                          :by {:as :seat :seat "e1" :session "s-1"} :summary "tension"})
            html (views/drain-fragment dv :activity nil)]
        (is (str/includes? html "a person"))
        (is (str/includes? html "seat `e1` (s-1)"))))))

(deftest a-lapsed-autonomy-is-offered-back-on-needs-you
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)]
        (drain/grant-autonomy! p d)
        (nido.test.drain-claim/claimed! p d)
        (let [html (frag d :overview)]
          (is (str/includes? html "Needs you"))
          (is (str/includes? html "Stay supervised")))))))

(deftest the-index-words-a-reading-with-no-exempt-list-as-not-reported
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)
            row (fn [x] (views/drains-fragment [(assoc-in (read-drain d) [:progress :exempt] x)]))]
        (is (str/includes? (row :not-reported) "<td>not reported</td>"))
        (is (str/includes? (row 7) "<td>7</td>"))))))

(deftest a-moved-out-instance-is-said-to-be-due-only-while-it-is
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)
            detail (fn [status]
                     (views/drain-fragment
                      (assoc (read-drain d) :instances [{:instance "g@a" :generic "g" :element "a" :status status
                                                           :by {:plans [] :slices []} :moved :out}])
                      :coverage nil))]
        (is (str/includes? (detail :unbatched) "moved out of every batch — still due"))
        (is (str/includes? (detail :live) "<p>moved out of every batch</p>"))))))

(deftest a-waiting-claims-card-offers-approve-only-for-the-words-it-shows
  ;; [waiting-claim-shown-in-its-own-words]
  (with-tmp
    (fn []
      (let [d     (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "every rule pure"})
            _     (ws/append-entry! p d {:kind :intent}
                                    (pr-str {:format :intent :goal "Rules are pure." :done-when ["Every rule is pure."]}))
            _     (ws/append-entry! p d {:kind :design}
                                    (pr-str {:format :design :envisioned true :intent {:seq 2} :summary "Three rules read a clock."
                                             :scope ["app"] :serves {} :argue [] :establishes {"rule" [1]}
                                             :design {:elements {"rule" {:doc "The rule."}}}}))
            n     (count (:entries (ws/read-ws p d)))
            sha   (apply str (repeat 10 "3fa8"))
            other (apply str (repeat 10 "b90c"))
            words [{:says "A rule is pure." :held-by "rule"}]
            show  (fn [landing] (let [v (view/drain p d {} {d landing})]
                                  [(views/drain-fragment v :overview nil) (views/drains-fragment [v])]))]
        (doseq [[landing arg] [[{:standing :held :generics words} (str n)]
                               [{:standing :landed :commits [sha] :generics words} (str n "@" sha)]]
                :let [[page index] (show landing)]]
          (testing (:standing landing)
            (is (str/includes? page (str "/approve-claim/" (str/replace arg "@" "%40") "?")) "approves what it shows")
            (is (str/includes? page "<strong>A rule is pure.</strong>"))
            (is (str/includes? page "held by rule"))
            (is (str/includes? page "Three rules read a clock."))
            (is (not (str/includes? page "not the claim&apos;s own words")))
            (is (str/includes? index "</span> 1</td>") "the index counts it")))
        (doseq [[landing why counted?] [[{:standing :missing} "the claim is not on main" false]
                                        [{:standing :several :commits [sha other]} "nido drain:claim and :commit" true]
                                        [{:standing :unread} "could not read main" false]]
                :let [[page index] (show landing)]]
          (testing (:standing landing)
            (is (str/includes? page (str "Claim to approve #" n)) "shown all the same")
            (is (str/includes? page why))
            (is (str/includes? page "not the claim&apos;s own words"))
            (is (not (str/includes? page "/approve-claim/")) "no button that would be refused")
            (is (not (re-find #"<input" page)) "and no field for a commit")
            (is (= counted? (str/includes? index "</span> 1</td>")))))))))
