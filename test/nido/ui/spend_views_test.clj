(ns nido.ui.spend-views-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.ui.views :as views]))

(deftest the-spend-page-says-it-is-reading-until-a-model-is-held
  (is (str/includes? (views/spend-fragment nil) "Reading spend")))

(deftest the-spend-page-shows-each-figure-and-why-one-is-missing
  (let [html (views/spend-fragment
              {:window {:from 0 :to 86400000 :tier :1m} :since 0
               :conversations [{:unit "agent/claude/c1" :owner {:role :unattributed :why "no record names it"}
                                :started-at 0 :busy-ms 1000 :tokens {[:input "m1"] 42}}]
               :workstreams [] :operator {:tokens {}}
               :unattributed {:tokens {[:cache-read "*"] {:unavailable "could not read turns"}}}
               :days [] :unreadable []})]
    (is (str/includes? html "agent/claude/c1"))
    (is (str/includes? html "no record names it"))
    (is (str/includes? html "could not read turns"))
    (is (not (str/includes? html "style=")) "house components only, no inline style")))
