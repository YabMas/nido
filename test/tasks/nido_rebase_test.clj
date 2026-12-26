(ns tasks.nido-rebase-test
  "The core's rebase step: what it tells bring-onto!, and that it reports the answer unchanged."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.lane.rebase :as lrebase]
            [nido.core.client :as core-client]
            [nido.executor.command :as command]
            [nido.platform.clutch :as clutch]
            [nido.platform.launch :as launch]
            [tasks.nido-rebase :as sut]))

(def ^:private unit {:base "c0" :session {:name "s1" :cwd "/w/s1"}})

(defn- step
  "What the step asked of bring-onto! and reported, with `outcome` its answer."
  [outcome]
  (let [asked (atom nil)
        out (with-redefs [core-client/state      (fn [k] (is (= "nido/ws-1" k)) {:state {:units {"u1" unit}}})
                          launch/call!           (fn [& _] (throw (ex-info "nothing is run" {})))
                          lrebase/bring-onto!    (fn [p u c] (reset! asked [p u c]) outcome)]
              (with-out-str (sut/step-cmd ":project" "nido" ":ws-id" "ws-1" ":unit" "u1" ":onto" "c1")))]
    {:asked @asked :report (command/read-report out)}))

(deftest every-outcome-is-reported-as-it-was-answered
  (doseq [o [{:outcome :rebased :onto "c1" :from "c0"}
             {:outcome :conflicted :onto "c1" :paths ["a b.txt" "c.clj"]}
             {:outcome :occupied :onto "c1" :words "somebody is in /w/s1"}
             {:outcome :failed :onto "c1" :words "git said \"no\"\nand stopped"}]]
    (let [{[p u c] :asked :keys [report]} (step o)]
      (is (= o report))
      (is (= [:nido {:name "s1" :path "/w/s1"} "c0" "c1"] [p (:session u) (:base u) c])))))

(deftest a-step-that-cannot-read-its-unit-reports-a-failure
  (with-redefs [core-client/state (fn [_] {:unavailable {:socket "x" :message "the core is not running"}})]
    (let [r (command/read-report (with-out-str (sut/step-cmd ":project" "nido" ":ws-id" "ws-1" ":unit" "u1" ":onto" "c1")))]
      (is (= [:failed "c1"] [(:outcome r) (:onto r)]))
      (is (str/includes? (:words r) "not running")))))

(deftest who-is-there-is-the-cores-to-say
  ;; [the-step-asks-the-core-who-is-there]
  (let [q      {:worktree "/w/s1" :home "/h/s1" :nrepl-ports [7888]}
        ask    (get-in (step {:outcome :occupied :onto "c1" :words "x"}) [:asked 1 :occupancy])
        answer (fn [a] (with-redefs [core-client/runtime! (fn [verb arg] (is (= [:occupancy q] [verb arg])) a)] (ask q)))]
    (is (= {:seen :vacant} (answer {:seen :vacant})))
    (is (= {:seen :occupied :why "a shell"} (answer {:seen :occupied :why "a shell"})))
    (doseq [a [{:unavailable {:socket "x" :message "m"}} {:refused "no container's token"} nil]]
      (is (= :unknown (:seen (answer a))) (pr-str a)))))

(deftest the-figures-are-printed-with-what-they-count
  (let [lines (#'sut/figure-lines {:project "nido" :from 0 :to 86400000 :since 3600000
                                   :turns {:all 773 :moved-main-alone 408}
                                   :delay {:rebases 104 :median-ms 1500000 :p90-ms 6000000}
                                   :owed {:all 439 :rebased 104 :failed 2 :overtaken 322 :dropped 1 :open 10
                                          :answered 106 :agent 53 :agent-share (/ 53 439.0)}})]
    (is (some #(str/includes? % "408 of 773") lines))
    (is (some #(str/includes? % "median 25 min, p90 100 min, over 104") lines))
    (is (some #(str/includes? % "53 of 439 owed (12%)") lines) "the fraction and its percentage over all owed")
    (is (str/includes? (last lines) "nothing before it is counted"))))

(deftest the-figures-jvm-is-told-the-callers-clutch
  ;; [across-clutches-by-owner]: it runs in nido's source, whose clutch may be another
  (when (System/getProperty "babashka.version")
    (let [env (atom nil)]
      (with-redefs [clutch/child-env (fn [] {"NIDO_HOME" "/homes/mine"})
                    launch/sh!       (fn [opts & _] (reset! env (:env opts)) {:exit 0 :out "FIGURES {:project \"p\"}" :err ""})]
        (is (= {:project "p"} (#'sut/figures "p" 0 1)))
        (is (= {"NIDO_HOME" "/homes/mine"} @env))))))
