(ns nido.ui.drains-view-test
  "The drains index and a drain's page, rendered from view-drains' value: a row per open drain
   linking to its page, a header on every tab, Needs you only while a decision is owed, Land
   beside its checks and primary only on a cleared slice, exemption said as its own status and
   never as zero, and every fold, filter and typed reason held in a signal outside the fragment."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.drain :as source-drain]
   [nido.coordinator.view.drains :as view]
   [nido.platform.core :as core]
   [nido.review.stages :as stages]
   [nido.ui.views :as views]
   [tasks.nido-review :as review]))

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
  (with-redefs [stages/project+ws-from-cwd (fn [_] [p s])]
    (review/append-review-entry! "/wt" {:status :converged :findings []
                                        :design (stages/discover-design-record "/wt")}
                                 {:summary {:rounds 1 :fix-attempts 0} :target {:base "main" :base-rev "abc"}})))

(defn- a-drain [& [exempt]]
  (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "wrap-conn deleted"})
        v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "first cut" :recipe a-recipe}))
        c (drain/record-census! p d (cond-> {:recipe v :remaining 3 :groups [{:group "brian.a.x" :n 2} {:group "brian.b.y" :n 1}]}
                                      exempt (assoc :exempt exempt)))]
    {:d d :v v :c c}))

(defn- frag [d tab] (views/drain-fragment (view/drain p d) tab nil))

(deftest the-index-lists-each-open-drain-linking-to-its-page
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)
            html (views/drains-fragment [(view/drain p d) {:project "nido" :unreadable "ledger gone"}])]
        (is (str/includes? html (str "/structure/drains/brian/" d)))
        (is (str/includes? html "wrap-conn deleted"))
        (is (str/includes? html "exemptions not reported") "no exempt list: never zero")
        (is (str/includes? html "nido&apos;s drains could not be read: ledger gone"))
        (is (str/includes? html "<meter"))))))

(deftest the-header-is-on-every-tab-and-each-tab-is-a-link
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)]
        (doseq [tab [:overview :coverage :recipe :activity]]
          (testing tab
            (let [html (frag d tab)]
              (is (str/includes? html "<h1>wrap-conn deleted</h1>"))
              (is (str/includes? html "aria-current=\"step\"") "the phase steps")
              (is (str/includes? html "Next move:"))
              (is (re-find (re-pattern (str "aria-current=\"page\"[^>]*\\?tab=" (name tab) "\"")) html)
                  "the current tab is the URL's")
              (is (not (re-find #"<details|<dialog" html)) "no fold whose state lives in the DOM"))))))))

(deftest needs-you-only-while-a-decision-is-owed-and-land-beside-its-checks
  (with-tmp
    (fn []
      (let [{:keys [d c]} (a-drain)]
        (is (not (str/includes? (frag d :overview) "Needs you")) "nothing owed: no section")
        (is (str/includes? (frag d :overview) "Nothing waits on you"))
        (let [s (drain/start-slice! p d (drain/plan-slice! p d {:sites ["brian.a.x"] :rests-on [] :census c}) :nido)]
          (testing "an uncleared slice slice-unlandable refuses shows why, and no Land"
            (let [html (frag d :overview)]
              (is (str/includes? html "has not passed its newest review"))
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
          (drain/clear-slice! p d s [])
          (let [html (frag d :overview)]
            (is (<= 2 (count (re-seq #"the coordinator&apos;s clearance: given" html)))
                "checks beside the board's Land as well as the Needs-you card's")
            (is (str/includes? html "Needs you"))
            (is (re-find (re-pattern (str "btn btn-primary[^>]*/land/" s)) html) "primary on a cleared slice")
            (is (str/includes? html "no PR recorded"))
            (is (str/includes? html "Ready gates, judged together by that review — passed"))
            (is (str/includes? html "bb test green"))
            (is (str/includes? html "the coordinator&apos;s clearance: given"))))))))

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
        (drain/record-census! p d {:recipe v :remaining 4 :groups [{:group "brian.a.x" :n 3} {:group "brian.b.y" :n 1}]
                                   :exempt [{:site "brian.gen.z" :why "generated"}]})
        (let [html (frag d :overview)]
          (is (str/includes? html "The count rose 1"))
          (is (str/includes? html "Measured from reading #"))
          (is (str/includes? html "last checked"))
          (is (str/includes? html "Take census now"))
          (is (str/includes? html "class=\"chart drain-burndown\""))
          (is (str/includes? html "exempt sites not reported, 1") "the first reading's gap, then its count"))
        (let [dv   (update (view/drain p d) :marks conj {:kind :landing :at "2099-01-01T00:00:00Z" :ws-id "ws-late"})
              html (views/drain-fragment dv :overview nil)]
          (is (str/includes? html "ws-late landed") "a landing after the newest census is still marked"))))))

(deftest coverage-shows-exemption-as-its-own-status-with-its-why
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain [{:site "brian.gen.z" :why "generated code"}])
            html (frag d :coverage)]
        (is (str/includes? html "generated code"))
        (is (str/includes? html "tag-exempt"))
        (is (str/includes? html "data-bind=\"drFilter\""))
        (is (str/includes? html "class=\"drain-area\" data-show=\"(($drFilter === &apos;&apos; || $drFilter === &apos;exempt&apos;)")
            "an area shows only while one of its sites passes the filters")
        (is (str/includes? html "$drFilter !== &apos;&apos; || $drText !== &apos;&apos;")
            "and opens while a filter is set")
        (is (str/includes? html "brian.a") "grouped by area"))
      (let [{:keys [d]} (a-drain)]
        (is (str/includes? (frag d :coverage) "exemptions not reported"))))))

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
            page (str (views/drain-page {:scope "brian"} (view/drain p d) :coverage))]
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
            dv   (update (view/drain p d) :entries conj
                         {:seq 99 :at "2026-11-30T10:00:00Z" :kind :recut :by {:as :person} :summary "recut"}
                         {:seq 100 :at "2026-11-30T10:01:00Z" :kind :tension
                          :by {:as :seat :seat "e1" :session "s-1"} :summary "tension"})
            html (views/drain-fragment dv :activity nil)]
        (is (str/includes? html "a person"))
        (is (str/includes? html "seat `e1` (s-1)"))))))

(deftest the-mode-is-on-every-tab-with-its-switch
  ;; [mode-shown-and-switched-on-the-page]
  (with-tmp
    (fn []
      (let [{:keys [d]} (a-drain)]
        (doseq [tab [:overview :coverage :recipe :activity]]
          (testing tab
            (let [html (frag d tab)]
              (is (str/includes? html "Mode: supervised"))
              (is (str/includes? html (str "/drains/brian/" d "/mode/autonomous?tab=" (name tab))))
              (is (str/includes? html "Run autonomously")))))
        (drain/grant-autonomy! p d)
        (let [html (frag d :overview)]
          (is (str/includes? html "Mode: autonomous under recipe v"))
          (is (str/includes? html (str "/drains/brian/" d "/mode/supervised?tab=overview")))
          (is (str/includes? html "Return to supervised")))
        (testing "a lapsed autonomy is said, and offered back on Needs you"
          (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "again" :recipe a-recipe}))
          (let [html (frag d :overview)]
            (is (str/includes? html "lapsed when a newer recipe was approved"))
            (is (str/includes? html "Needs you"))
            (is (str/includes? html "Stay supervised"))))))))
