(ns nido.ui.drain-controls-test
  "The drain pages' new house controls — tabs, stat, steps, chart — and the marks that say a
   drain's phase steps, a site's status, a slice's column and the next move's owner."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [hiccup2.core :as h]
   [nido.coordinator.reading.pipeline :as pipeline]
   [nido.ui.components.control :as c]
   [nido.ui.components.state :as state]))

(defn- html [x] (str (h/html x)))

(deftest tabs-mark-the-current-view-and-link-every-one
  (let [s (html (c/tabs {} [{:label "Overview" :href "/a?tab=overview" :current? true}
                            {:label "Coverage" :href "/a?tab=coverage"}]))]
    (is (str/includes? s "aria-current=\"page\""))
    (is (= 1 (count (re-seq #"aria-current" s))))
    (is (str/includes? s "href=\"/a?tab=coverage\""))))

(deftest a-stat-signs-its-changes-in-the-hue-their-direction-deserves
  (let [s (html (c/stat {:value 41 :label "remaining" :changes [{:delta -3 :label "since last"}
                                                                {:delta 2 :label "since start"}]}))]
    (is (str/includes? s "−3 since last"))
    (is (str/includes? s "+2 since start"))
    (is (str/includes? s "stat-good"))
    (is (str/includes? s "stat-bad")))
  (is (str/includes? (html (c/stat {:value "exemptions not reported" :label "exempt"}))
                     "exemptions not reported")))

(deftest steps-name-the-current-one
  (let [s (html (c/steps {} (state/drain-phase-steps :draining)))]
    (is (str/includes? s "aria-current=\"step\""))
    (is (= ["Claim" "Chartered" "Recipe approved" "Draining" "Exhausted" "Closed"]
           (map :label (state/drain-phase-steps :draining))))
    (is (= [:done :done :done :current :ahead :ahead] (map :state (state/drain-phase-steps :draining))))
    (is (= [:current :ahead :ahead :ahead :ahead :ahead] (map :state (state/drain-phase-steps :claim))))
    (is (= [:done :done :done :done :done :current] (map :state (state/drain-phase-steps :closed))))))

(deftest the-chart-breaks-per-segment-marks-events-and-never-draws-a-gap-at-zero
  (let [x (c/chart {:label "census"
                    :series [{:label "v3" :points [[0 30] [1 28]]} {:label "v9" :points [[2 27] [3 20]]}]
                    :marks [{:x 1.5 :label "recipe v9"} {:x 3 :label "ws-a landed"}]
                    :second {:label "exempt" :points [[0 nil] [1 nil] [2 6] [3 7]]}})
        s (html x)]
    (is (not (str/includes? s "style=")) "no style attribute")
    (is (= 2 (count (re-seq #"class=\"chart-line\"" s))) "a line per segment")
    (is (= 2 (count (re-seq #"chart-mark" s))))
    (is (= 2 (count (re-seq #"chart-gap" s))) "each missing reading a gap")
    (let [label (second (re-find #"aria-label=\"([^\"]*)\"" s))]
      (is (str/includes? label "v3 30, 28"))
      (is (str/includes? label "recipe v9"))
      (is (str/includes? label "exempt not reported, not reported, 6, 7")))
    (is (nil? (c/chart {:series []})) "nothing to draw draws nothing")))

(deftest a-stepped-series-holds-each-value-until-its-next-change
  (let [s (html (c/chart {:label "live" :series [{:label "live" :step? true :points [[0 0] [10 2]]}]}))]
    (is (str/includes? s "points=\"8.0,132.0 472.0,132.0 472.0,8.0\"")
        "0 held until the change, then 2 — never a slope between them")))

(deftest site-statuses-and-owners-are-said-by-the-state-level
  (let [exempt  (html (state/site-state-tag :exempt))
        residue (html (state/site-state-tag :unbatched))
        cls     #(second (re-find #"class=\"([^\"]*)\"" %))]
    (is (str/includes? exempt "exempt"))
    (is (str/includes? residue "residue"))
    (is (not= (cls exempt) (cls residue)) "exempt and residue never share a hue"))
  (is (str/includes? (html (state/slice-state-tag :closed)) "closed"))
  (is (str/includes? (html (state/slice-state-tag :closed)) "tag-muted"))
  (is (str/includes? (html (state/slice-state-tag :in-review)) "in review"))
  ;; [drain-words-own-table]: a cleared slice something still holds says what, never that it is yours to land
  (doseq [[waits words hue] [[{:at :qa-unplanned :stage :plan-qa :by :nido} "QA plan owed" "tag-working"]
                             [{:at :qa-owed :stage :walk-qa :by :nido} "QA walk owed" "tag-working"]
                             [{:at :slice-cleared :by :agent :why "ws-1 rests on plans not yet landed: 4"}
                              "rests on plans not yet landed" "tag-working"]
                             [{:at :blocked :stage :answer-blocker :by :person} nil "tag-you"]]
          :let [h (html (state/slice-state-tag :awaiting-land waits))]]
    (is (str/includes? h (or words "chip")))
    (is (str/includes? h hue))
    (is (not (re-find #"awaiting Land|yours to land" h))))
  (doseq [column [:awaiting-land :landing]
          :let [h (html (state/slice-state-tag column {:at :slice-implemented :stage :review-slice :by :nido}))]]
    (is (str/includes? h "Review owed") "a fix built after its review passed owes the review again")
    (is (str/includes? h "review its batch"))
    (is (not (str/includes? h "slice-implemented"))))
  (doseq [at (filter #(str/starts-with? (name %) "slice-") (keys @#'pipeline/next-by-position))]
    (is (not (str/includes? (html (state/slice-state-tag :landing {:at at :by :nido})) (name at)))
        (str at " is said in words, never as its keyword")))
  (is (str/includes? (html (state/slice-state-tag :awaiting-land nil)) "yours to land"))
  (let [h (html (state/slice-state-tag :landing {:at :qa-owed :stage :walk-qa :by :nido}))]
    (is (str/includes? h "QA walk owed") "one whose landing was granted before it settled says so too")
    (is (not (str/includes? h "under way"))))
  (is (not (re-find #"tag-you|yours" (html (state/slice-state-tag :awaiting-land {:at :slice-autonomous :by :nido :why "nido lands it"})))))
  (is (str/includes? (html (state/slice-state-tag :building {:at :qa-owed})) "building") "no other column is reworded")
  (is (str/includes? (html (state/owner-tag :person)) "tag-you")))
