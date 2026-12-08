(ns nido.ui.spend-views-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.ui.views :as views]))

(deftest the-spend-page-says-it-is-reading-until-a-model-is-held
  (is (str/includes? (views/spend-fragment nil) "Reading spend")))

(deftest the-spend-page-shows-each-figure-and-why-one-is-missing
  (let [html (views/spend-fragment
              {:window {:from 0 :to 86400000}
               :conversations [{:conversation "c1" :owner {:role :unattributed :why "a command Job is no role's"}
                                :tokens {[:input "m1"] 42}}]
               :workstreams [{:project "nido" :ws "ws-1" :tokens {} :by-stage {} :by-role {}
                              :by-job {"j1" {[:input "m1"] 7}} :by-conversation {}
                              :wall-clock {:running 61000 :held 0 :queued {:unavailable "rows unread"} :starved 0}
                              :waste [{:why :later-round :job "j9" :tokens {} :running-ms 3000}]}]
               :runs [{:project "nido" :unit-of-work "u9" :trigger "sweep" :tokens {}}]
               :operator {:tokens {}}
               :unattributed {:tokens {[:cache-read "*"] {:unavailable "could not read the rows"}}}
               :days [{:project "nido" :day "2027-01-01" :tokens {} :running-ms 1000}] :unreadable []})]
    (is (str/includes? html "c1"))
    (is (str/includes? html "a command Job is no role"))
    (is (str/includes? html "could not read the rows"))
    (is (str/includes? html "rows unread"))
    (is (str/includes? html "later-round"))
    (is (str/includes? html "sweep · unit u9"))
    (is (str/includes? html "By Job"))
    (is (not (str/includes? html "style=")) "house components only, no inline style")))
