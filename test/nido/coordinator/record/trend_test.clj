(ns nido.coordinator.record.trend-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.trend :as trend]
   [nido.platform.core :as core]))

(defn- run [kind day status rounds minutes]
  {:kind kind :day day :status status :outcome (#'trend/outcome status)
   :rounds rounds :minutes minutes})

(deftest a-run-is-converged-handed-or-failed
  (is (= :converged (#'trend/outcome "proceed")))
  (is (= :handed (#'trend/outcome "asked")))
  (is (= :handed (#'trend/outcome "stalled")))
  (is (= :handed (#'trend/outcome "timed-out")) "a run out of its wall clock leaves its record to a person")
  (is (= :failed (#'trend/outcome "interrupted"))))

(deftest an-implementation-review-on-the-fabric-is-a-diff-run
  (is (= {:run-id "fabric-review-1" :kind :diff :day "2026-12-13" :status "agent"
          :outcome :handed :rounds 5 :minutes 30.0}
         (trend/figures {:loop {:id "fabric-review-1" :started-at "2026-12-13T10:00:00Z"}
                         :status :agent :ended-at "2026-12-13T10:30:00Z" :rounds 5})))
  (let [fabric #(:outcome (trend/figures {:loop {:id "fabric-review-1" :started-at "2026-12-13T10:00:00Z"}
                                          :status % :ended-at "2026-12-13T10:30:00Z"}))]
    (is (= :handed (fabric :person)))
    (is (= :converged (fabric :clean)))
    (is (= :converged (fabric :converged)))
    (is (= :failed (fabric :undecidable)) "a review that could not read or launch says nothing of convergence")
    (is (= :failed (fabric :stalled)) "a fabric review's other statuses are failed, not handed")
    (is (= :failed (fabric :timed-out)))))

(deftest a-report-names-its-loop-by-its-run-id
  (is (= {:run-id "design-loop-1" :kind :design :day "2026-10-21" :status "asked"
          :outcome :handed :rounds 2 :minutes 30.0}
         (trend/figures {:loop {:id "design-loop-1" :started-at "2026-10-21T20:00:00Z"}
                         :status :asked :ended-at "2026-10-21T20:30:00Z" :rounds 2})))
  (is (nil? (trend/figures {:loop {:id "design-loop-1" :started-at "2026-10-21T20:00:00Z"}
                            :status :running}))
      "a run still going has no outcome to count")
  (is (nil? (trend/figures {:loop {:id "nido-session-recovery-1" :started-at "2026-10-21T20:00:00Z"}
                            :status :done}))))

(deftest failed-runs-are-left-out-of-the-rates
  (let [s (trend/summary [(run :diff "2026-10-01" "clean" 2 10)
                          (run :diff "2026-10-01" "asked" 4 20)
                          (run :diff "2026-10-01" "interrupted" 1 nil)])]
    (is (= 3 (:runs s)))
    (is (= 2 (:decided s)))
    (is (= 0.5 (:handed s)))
    (is (= 3.0 (:median-rounds s)))))

(defn- fortnight [kind start-day status rounds minutes]
  (let [d (java.time.LocalDate/parse start-day)]
    (for [i (range 12)] (run kind (str (.plusDays d i)) status rounds minutes))))

(deftest a-handed-share-up-ten-points-is-a-regression
  (let [runs (concat (fortnight :design "2026-09-25" "proceed" 2 6)
                     (fortnight :design "2026-10-09" "asked" 2 6))]
    (is (= [{:kind :design :measure :handed :before 0.0 :now 1.0}]
           (trend/regression runs "2026-10-22")))))

(deftest rounds-and-minutes-up-by-half-are-regressions
  (let [runs (concat (fortnight :diff "2026-09-25" "clean" 2 10)
                     (fortnight :diff "2026-10-09" "clean" 3 30))]
    (is (= #{:median-rounds :median-minutes}
           (set (map :measure (trend/regression runs "2026-10-22")))))))

(deftest too-few-runs-are-not-judged
  (let [runs (concat (take 5 (fortnight :diff "2026-09-25" "clean" 2 10))
                     (fortnight :diff "2026-10-09" "asked" 9 90))]
    (is (empty? (trend/regression runs "2026-10-22")))))

(deftest a-release-is-dated-and-lapses
  (let [root (str (fs/create-temp-dir))]
    (with-redefs [cstate/nido-root (constantly root)]
      (is (false? (trend/released? :nido "2026-10-22")))
      (trend/release! :nido "2026-10-25" "measuring the stall fix")
      (is (true? (trend/released? :nido "2026-10-25")))
      (is (false? (trend/released? :nido "2026-10-26"))))))

(deftest recent-runs-are-read-off-the-loop-streams-the-core-holds
  (with-redefs [core/nido-root (constantly (str (fs/create-temp-dir)))]
    (let [today (str (java.time.LocalDate/now))
          start (str today "T08:00:00Z")]
      (records/end-loop! (records/open-loop! :nido "design-loop-a" {:ws "nido/ws-1" :kind :design-round
                                                                    :started-at start})
                         :asked (str today "T08:30:00Z") 2)
      (records/open-loop! :brian "review-b" {:ws "brian/ws-1" :kind :diff-review :started-at start})
      (records/import-loop! :brian "review-old" {:kind :diff-review :started-at "2020-01-01T00:00:00Z"}
                            [] :clean "2020-01-01T01:00:00Z" 1)
      (is (= [{:run-id "design-loop-a" :kind :design :day today :status "asked"
               :outcome :handed :rounds 2 :minutes 30.0}]
             (trend/read-recent! 7))
          "a running loop has no outcome yet, and one started before the window is outside it"))))
