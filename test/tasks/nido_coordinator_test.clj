(ns tasks.nido-coordinator-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tasks.nido-coordinator :as sut]))

(deftest refused-dispatch-lines-test
  ;; [refused-dispatch-shown]: each claimed envelope whose dispatch threw is listed with its
  ;; source type and source-config, its identity, the last refusal, how often and when.
  (let [lines #'sut/refused-dispatch-lines]
    (testing "nothing refused: nothing is said"
      (is (nil? (lines []))))
    (testing "an unreadable queue is said, never read as none refused"
      (is (= ["Refused dispatches: the queue could not be read"] (lines nil))))
    (testing "a broadcast names its source type and source-config"
      (let [[head row] (lines [{:envelope {:id "evt-1"
                                           :broadcast {:type :github
                                                       :source-config {:type :github :project "brian"}
                                                       :payload {:kind "pr-merged"}}}
                                :count 3 :refusal "unit retracted" :at "2026-11-30T10:00:00Z"}])]
        (is (str/includes? head "(1)"))
        (doseq [s ["github" ":project \"brian\"" "evt-1" "×3" "2026-11-30T10:00:00Z" "unit retracted"]]
          (is (str/includes? row s) s))))
    (testing "a direct-target envelope names the project and trigger it is aimed at"
      (let [[_ row] (lines [{:envelope {:id "k-1" :target {:project :nido :trigger :sweep}}
                             :count 1 :refusal "boom" :at "t"}])]
        (is (str/includes? row "→ nido/sweep"))
        (is (str/includes? row "k-1"))))))

(deftest held-fire-lines-test
  ;; [held-fire-decided]: intake status lists each fire a breaker held back that awaits a
  ;; decision, with its trigger, ref, identity, held time and breaker state.
  (let [lines #'sut/held-fire-lines]
    (testing "none held: nothing is said"
      (is (nil? (lines []))))
    (testing "an unreadable store is said, never read as none held"
      (is (= ["Held fires: the store could not be read"] (lines nil))))
    (testing "a held fire names what a person decides it by"
      (with-redefs [nido.coordinator.daemon.breakers/tripped? (fn [_ _] true)]
        (let [[head row] (lines [{:project :brian :trigger :watch :ref "BR-1" :identity "page-1@E1"
                                  :held-at "2026-12-01T10:00:00Z" :state :held}])]
          (is (str/includes? head "Held fires (1)"))
          (doseq [part ["brian/watch" "BR-1" "page-1@E1" "2026-12-01T10:00:00Z" "held" "breaker OPEN"]]
            (is (str/includes? row part) part)))))))
