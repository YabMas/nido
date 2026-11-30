(ns tasks.nido-coordinator-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tasks.nido-coordinator :as sut]))

(def ^:private hold
  {:project "nido" :ws-id "ws-20260923-48ad37" :address "ws-20260923-05d20a/1#0"
   :started-at "2026-09-23T11:00:13Z"})

(deftest sweep-hold-lines-test
  (testing "nothing holds the sweep: nothing is said"
    (is (= [] (sut/sweep-hold-lines []))))
  (testing "unreadable holds are said, never read as no hold"
    (is (= ["Improvement sweep: holds could not be read"] (sut/sweep-hold-lines nil))))
  (testing "a stuck hold is flagged with the close that releases it"
    (let [[flag remedy :as lines]
          (sut/sweep-hold-lines [(assoc hold :state :stuck :ended-at "2026-09-23T11:08:59Z")])]
      (is (= 2 (count lines)))
      (is (str/includes? flag "STUCK"))
      (is (str/includes? flag "ws-20260923-48ad37"))
      (is (str/includes? flag "2026-09-23T11:08:59Z"))
      (is (str/includes? remedy "bb nido:workstream:close :project nido :ws-id ws-20260923-48ad37 :outcome vetoed"))))
  (testing "a stuck hold with no session history still says what holds it"
    (is (str/includes? (first (sut/sweep-hold-lines [(assoc hold :state :stuck)])) "no session is working on it")))
  (testing "a working or gated hold is reported without a remedy"
    (is (= 1 (count (sut/sweep-hold-lines [(assoc hold :state :working)]))))
    (is (str/includes? (first (sut/sweep-hold-lines [(assoc hold :state :waiting-on-you)]))
                       "parked at a gate"))))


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
