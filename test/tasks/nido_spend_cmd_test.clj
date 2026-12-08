(ns tasks.nido-spend-cmd-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [tasks.nido-spend-cmd :as cmd]))

(def ^:private window-opts @#'cmd/window-opts)
(def ^:private render @#'cmd/render)

(def ^:private day 86400000)

(deftest the-window-is-the-last-day-unless-asked-otherwise
  (is (= {:from (- 1000000000 day) :to 1000000000} (window-opts {} 1000000000)))
  (is (= {:from (- 1000000000 (* 7 day)) :to 1000000000} (window-opts {:days 7} 1000000000)))
  (let [{:keys [from to]} (window-opts {:from "2026-12-01" :to "2026-12-02"} 0)]
    (is (= (- to from) (* 2 day)) "the :to day is included"))
  (testing "a comparison of two workstreams, or of two ranges, which the window then spans"
    (is (= {:workstreams ["ws-a" "ws-b"]} (:compare (window-opts {:compare "ws-a,ws-b"} 0))))
    (let [o (window-opts {:compare "2026-12-01..2026-12-01,2026-12-03..2026-12-03"} 0)]
      (is (= 2 (count (get-in o [:compare :ranges]))))
      (is (<= (:from o) (get-in o [:compare :ranges 0 :from])))
      (is (>= (:to o) (get-in o [:compare :ranges 1 :to]))))))

(deftest it-prints-every-figure-as-the-model-answers-it
  (let [why "a row's usage was read in part"
        lines (render {:window {:from 0 :to day}
                       :conversations [{:conversation "c1" :owner {:role :operator :clutch "m"}
                                        :tokens {[:input "m1"] 1234567}}]
                       :workstreams [{:project "nido" :ws "ws-1" :tokens {[:output "m1"] {:value 5 :partial why}}
                                      :by-stage {} :by-role {} :by-job {"j1" {[:input "m1"] 3}} :by-conversation {}
                                      :wall-clock {:running 60000 :held 0 :queued 1000 :starved 0}
                                      :waste [{:why :failed-job :job "j2" :tokens {} :running-ms 61000}]}]
                       :runs [{:project "nido" :unit-of-work "u9" :trigger "sweep" :tokens {}}]
                       :operator {:tokens {[:input "*"] {:unavailable "the core did not answer"}}}
                       :unattributed {:tokens {}}
                       :days [] :unreadable [{:source "accounting" :why "core down"}]})
        text (str/join "\n" lines)]
    (is (str/includes? text "1,234,567"))
    (is (str/includes? text (str "5 (partial: " why ")")))
    (is (str/includes? text "— (the core did not answer)"))
    (is (str/includes? text "accounting — core down"))
    (is (str/includes? text "running 60s · held for a person 0s · queued 1s"))
    (is (str/includes? text "failed-job j2 · running 61s"))
    (is (str/includes? text "job j1"))
    (is (str/includes? text "sweep · unit u9"))
    (is (str/includes? text "c1 · operator of m"))))
