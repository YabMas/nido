(ns nido.domain.model-jvm-test
  "The core held to its declared domain at a depth babashka has no time for: the property of
   `nido.domain.model-test`, over many more generated workstreams, in the JVM suite."
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [nido.domain.model-test :as mt]
            [verdict.check :as check]))

(deftest the-core-keeps-its-declared-domain-at-depth
  (doseq [seed [1000 2000]]
    (let [result (check/run mt/spec {:cases 1000 :seed seed :observe mt/multi-call-asks})
          unknown (mt/unknown-failures result)
          c (check/coverage mt/spec result)]
      (is (empty? unknown) (pr-str (mapv #(select-keys % [:failure :shrunk]) unknown)))
      (println "domain coverage, 1000 cases at seed" seed ":" (:steps result) "steps,"
               (:admitted result) "admitted; asks binding several calls:" (reduce + (:observed result))
               "; never fired:" (:consequences-never-fired c) "; edges never taken:" (:edges-never-taken c)))))

(def ^:private queued
  "The actions that bring a change into the landing queue and start its first step."
  [:workstream/create :unit-of-work/open :session/came-up :grant/give :job/ended :landing/prepare])

(def ^:private in-the-lane
  (into queued [:landing/prepared :landing/land :landing/admit-push :landing/push-taken :landing/landed]))

(def queue-draws
  "The draws over the landing queue's own actions, each [cases actions]: between them they reach what
   the draws over every action leave (`mt/of-the-queue?`)."
  {:lane        [170 (into in-the-lane [:grant/spend :landing/queue :landing/prepare-again :landing/push-refused
                                        :landing/needs-work :landing/interrupted :landing/upgrade-answered])]
   :push        [300 (into in-the-lane [:landing/push-refused :landing/needs-work :unit-of-work/retract])]
   :withdrawn   [150 (into in-the-lane [:grant/spend :landing/interrupted])]
   :interrupted [120 (into queued [:grant/spend :landing/interrupted :operator-ask/answer])]
   :stopped     [60 (into queued [:landing/prepared :unit-of-work/record-unknown :job/start-in-unit :job/asked
                                  :landing/queue :session/failed])]
   :asked       [200 (into queued [:job/asked :operator-ask/raise :grant/spend])]
   :dismissed   [100 (into in-the-lane [:landing/push-refused :workstream/dismiss])]
   :settled     [100 (into in-the-lane [:job/start-conductor-turn :job/asked :operator-ask/raise])]
   :by-hand     [10 [:workstream/create :landing/landed-by-hand :landing/refused-by-hand :landing/upgrade-answered]]})

(def ^:private by-scenario
  "The queue's paths left to a scenario, by its name in `nido.domain.landing`: each is drawn only by
   luck, five interruptions deep or before the workstream is recorded at all."
  {[:landing/step :asks-person :waiting] "asked"
   'landing/ask-lets-go                  "push-unknown"
   'landing/kept-somewhere               "by-hand"})

(deftest the-landing-queue-is-reached-to-its-end
  (let [runs (doall (pmap (fn [[k [cases actions]]]
                            (let [r (check/run mt/spec {:cases cases :seed 1 :actions actions})]
                              {:draws k :result r :coverage (check/coverage mt/spec r)}))
                          queue-draws))
        unreached (fn [list]
                    (->> (map (comp set list :coverage) runs)
                         (reduce set/intersection)
                         (filter mt/of-the-queue?)
                         (remove by-scenario)))]
    (doseq [{:keys [draws result]} runs]
      (is (empty? (mt/unknown-failures result))
          (pr-str draws (mapv #(select-keys % [:failure :shrunk]) (mt/unknown-failures result)))))
    (doseq [list [:actions-never-admitted :cases-never-taken :edges-never-taken :consequences-never-triggered
                  :consequences-never-fired :obligations-never-discharged :requirements-never-refused]]
      (testing (name list)
        (is (empty? (unreached list)))))))
