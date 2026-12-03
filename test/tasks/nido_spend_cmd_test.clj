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
  (let [why "the agent series began at 2026-12-04T00:00:00Z; spend before it is in no figure"
        lines (render {:window {:from 0 :to day :tier :raw} :since nil
                       :conversations [{:unit "agent/claude/c1" :owner {:role :operator :clutch "m"}
                                        :started-at 0 :busy-ms 61000 :tokens {[:input "m1"] 1234567}}]
                       :workstreams [{:project "nido" :ws "ws-1" :tokens {[:output "m1"] {:value 5 :partial why}}
                                      :by-stage {} :by-role {} :by-turn {} :by-conversation {}
                                      :wall-clock {:span 60000 :working 0 :waiting 0 :neither 60000
                                                   :admission {:unavailable "nido keeps no record"}}
                                      :waste []}]
                       :operator {:tokens {[:input "*"] {:unavailable "not begun"}}}
                       :unattributed {:tokens {}}
                       :days [] :unreadable [{:source "turns" :why "core down"}]})
        text (str/join "\n" lines)]
    (is (str/includes? text "1,234,567"))
    (is (str/includes? text (str "5 (partial: " why ")")))
    (is (str/includes? text "— (not begun)"))
    (is (str/includes? text "turns — core down"))
    (is (str/includes? text "admission wait — (nido keeps no record)"))
    (is (str/includes? text "agent series: not begun"))))
