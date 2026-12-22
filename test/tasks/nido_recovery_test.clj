(ns tasks.nido-recovery-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.coordinator.source.start-failures :as start-failures]
            [tasks.nido-recovery :as sut]))

(deftest an-earlier-recovery-s-stop-prints-the-question-its-blocker-asked
  (with-redefs [start-failures/pacing-runs     (constantly [])
                start-failures/failed-in-a-row (constantly 0)]
    (let [out (with-out-str
                (#'sut/print-recoveries
                 [{:cause "c" :ws-id "ws-1" :runs [{:state :done}]
                   :entries {:blocker [{:format :blocker :summary "Two ways to restore it."
                                        :questions [{:question "Drop the database?"}
                                                    {:question "Keep the worktree?"}]}]}}]
                 "c"))]
      (is (str/includes? out "Drop the database?"))
      (is (str/includes? out "Keep the worktree?") "every question it asked, not its summary"))))
