(ns nido.coordinator.record.phase-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.reading.phase :as reading-phase]
   [nido.coordinator.record.phase :as phase]))

(def ^:private plan
  {:format :design
   :phases [{:claim "both writers maintain the new column" :exit {:kind :soak :criterion "a week"}}
            {:claim "reads move to the new column"          :exit {:kind :soak :criterion "a cycle"}}
            {:claim "the old column is dropped"             :exit {:kind :completion :criterion "done"}}]})

(defn- rows [& kinds]
  (vec (map-indexed (fn [i k] (if (map? k) (assoc k :seq (inc i)) {:kind k :seq (inc i)})) kinds)))

(defn- gate [claim] {:kind :phase-gate :opens claim})

(deftest an-unphased-design-has-no-progress
  (is (nil? (phase/progress {:format :design} (rows :design :merged))))
  (is (nil? (phase/progress nil [])))
  (is (= :done (phase/landing-outcome {:format :design} (rows :design))))
  (is (= :done (phase/landing-outcome nil []))))

(deftest a-plan-starts-on-its-first-phase-unlanded
  (is (= {:current 1 :of 3 :landed? false
          :exit (get-in plan [:phases 0 :exit]) :next (get-in plan [:phases 1])}
         (phase/progress plan (rows :intent :baseline :design)))))

(deftest a-merge-lands-the-current-phase-without-moving-it
  (let [p (phase/progress plan (rows :design :pr-opened :merged))]
    (is (= 1 (:current p)))
    (is (:landed? p))))

(deftest merges-never-decide-which-phase-is-current
  (testing "a findings round merging again on the same workstream"
    (is (= 1 (:current (phase/progress plan (rows :design :merged :findings :pr-opened :merged)))))))

(deftest a-gate-opens-the-phase-it-names-and-resets-the-landing
  (let [p (phase/progress plan (rows :design :merged (gate "reads move to the new column")))]
    (is (= 2 (:current p)))
    (is (not (:landed? p)) "the :merged before the gate was the previous phase's landing")
    (is (= "the old column is dropped" (:claim (:next p))))
    (is (= "a cycle" (:criterion (:exit p))) "the gate owed now is the current phase's exit"))
  (is (:landed? (phase/progress plan (rows :design :merged (gate "reads move to the new column") :merged)))))

(deftest a-gate-for-a-phase-this-plan-does-not-have-is-not-counted
  (is (= 1 (:current (phase/progress plan (rows :design :merged (gate "a claim a superseded design made")))))))

(deftest a-repeated-claim-is-opened-one-phase-per-gate
  (let [twice {:format :design
               :phases [{:claim "A" :exit {:kind :soak :criterion "a week"}}
                        {:claim "B" :exit {:kind :soak :criterion "a week"}}
                        {:claim "B" :exit {:kind :completion :criterion "done"}}]}
        p     (phase/progress twice (rows :design :merged (gate "B")))]
    (is (= 2 (:current p)) "the gate opened phase 2, not the claim's last position")
    (is (= (get-in twice [:phases 2]) (:next p)))
    (is (= :between-phases (phase/landing-outcome twice (rows :design :merged (gate "B")))))
    (is (= 3 (:current (phase/progress twice (rows :design :merged (gate "B") :merged (gate "B"))))))))

(deftest the-last-phase-has-no-next
  (let [p (phase/progress plan (rows :design :merged (gate "reads move to the new column")
                                     :merged (gate "the old column is dropped")))]
    (is (= 3 (:current p)))
    (is (nil? (:next p)))))

(deftest a-landing-closes-between-phases-until-the-last
  (is (= :between-phases (phase/landing-outcome plan (rows :design))))
  (is (= :between-phases (phase/landing-outcome plan (rows :design :merged (gate "reads move to the new column")))))
  (is (= :done (phase/landing-outcome plan (rows :design :merged (gate "reads move to the new column")
                                                  :merged (gate "the old column is dropped"))))))

(deftest a-design-is-delivered-once-a-merge-follows-its-last-phase
  (testing "unphased: any :merged after the design"
    (is (phase/delivered? {:seq 1} (rows :design :review :merged))
        "a merged design judging later work is how four unrelated runs got a vacuous :sound")
    (is (not (phase/delivered? {:seq 3} (rows :design :merged :design)))
        "a :merged BEFORE the newest design landed the old one; the new design is live")
    (is (not (phase/delivered? {:seq 1} (rows :design :review)))
        "unlanded work is judged against its design"))
  (testing "phased: only the landing of the last phase delivers it"
    (let [d (assoc plan :seq 1)]
      (is (not (phase/delivered? d (rows :design :merged)))
          "phase 2's work still answers to this record")
      (is (phase/delivered?
           d (rows :design :merged (gate "reads move to the new column") :merged
                   (gate "the old column is dropped") :merged)))
      (is (not (phase/delivered?
                d (rows :design :merged (gate "reads move to the new column") :merged
                        (gate "the old column is dropped"))))
          "the last phase is open and has not landed")))
  (is (not (phase/delivered? nil (rows :merged)))))

(deftest a-gate-joins-its-phase-by-number-not-by-wording
  ;; An amendment reworded phase 2's claim after its gate was asserted; joined by
  ;; the text, the gate was uncounted and the judge was told phase 1 of 2 over a
  ;; phase that had landed and been gated.
  (let [reworded (assoc-in plan [:phases 1 :claim] "reads move, reworded by an amendment")
        g        {:kind :phase-gate :phase 2 :opens "reads move to the new column"}]
    (is (= 2 (:current (phase/progress reworded (rows :design :merged g)))))
    (is (= {1 (assoc g :seq 3)} (phase/opened-by reworded (rows :design :merged g)))
        "the board shows the gate against the phase it opened")
    (is (= 1 (:current (phase/progress plan (rows :design :merged (assoc g :phase 7)))))
        "a phase this plan does not have was a superseded plan's, and is not counted")))

(deftest a-record-with-no-time-that-reads-was-made-since
  (let [opened "2026-01-02T00:00:00Z"]
    (is (true? (reading-phase/made-since? opened {:at opened})))
    (is (false? (reading-phase/made-since? opened {:at "2026-01-01T00:00:00Z"})))
    (is (true? (reading-phase/made-since? nil {:at "2026-01-01T00:00:00Z"})) "in the first phase, all is")
    (doseq [at [nil "" "soon"]]
      (is (true? (reading-phase/made-since? opened {:at at})))
      (is (true? (reading-phase/made-since? at {:at "2026-01-01T00:00:00Z"}))))))
