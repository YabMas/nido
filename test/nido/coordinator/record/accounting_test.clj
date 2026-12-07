(ns nido.coordinator.record.accounting-test
  (:require [clojure.test :refer [deftest is]]
            [nido.coordinator.record.accounting :as sut]
            [nido.core.client :as client]))

(defn- fact [ws owners & {:as row}]
  {:ws ws :ended-at 1 :row (merge {:job "j" :type :implement :owners owners :outcome :succeeded
                                   :requests [] :queue-ms 0 :starved-ms 0 :held-ms 0 :running-ms 0
                                   :attempts 1 :tokens {} :usage {}}
                                  row)})

(deftest a-row-is-for-the-workstream-its-owner-chain-names
  (is (= "nido/ws-1" (sut/workstream-of (fact "nido/ws-1" [{:kind :job :id "p"} {:kind :workstream :id "nido/ws-1"}]))))
  (is (= "nido/ws-1" (sut/workstream-of (fact "nido/ws-1" []))) "else the workstream stream it was recorded on")
  (is (nil? (sut/workstream-of (fact "work:nido/r-1" [{:kind :unit-of-work :id "work:nido/r-1"}])))
      "a UnitOfWork no workstream owns is no workstream's")
  (is (nil? (sut/workstream-of (fact "session:nido/i" [{:kind :session :id "session:nido/i"}]))))
  (is (= "job:p" (sut/owner-of (fact "nido/ws-1" [{:kind :job :id "p"} {:kind :workstream :id "nido/ws-1"}])))))

(deftest figures-sum-the-rows-and-say-what-was-not-measured
  (let [f (sut/figures [(fact "w" [] :outcome :succeeded :running-ms 10 :attempts 2
                              :tokens {"m" {:input 1 :output 2}} :usage {:mem-peak {:value 5 :partial false}})
                        (fact "w" [] :outcome :failed :running-ms 20 :tokens {"m" {:input 3}}
                              :usage {:mem-peak {:value 9 :partial false}})
                        (fact "w" [] :type :session :outcome :succeeded)])]
    (is (= {:jobs 2 :sessions 1 :outcomes {:succeeded 2 :failed 1} :attempts 4 :running-ms 30
            :tokens {"m" {:input 4 :output 2}} :mem-peak 9 :partial true}
           (select-keys f [:jobs :sessions :outcomes :attempts :running-ms :tokens :mem-peak :partial]))
        "the Session's row measured no peak, so the sum is partial")))

(deftest rows-say-why-they-could-not-be-read
  (with-redefs [client/accounting (fn [& _] {:unavailable {:socket "s" :message "down"}})]
    (is (= {:unreadable "the core did not answer: down"} (sut/rows 0 1))))
  (with-redefs [client/accounting (fn [& _] {:rows [{:ws "nido/ws-1" :ended-at 5 :job "j" :type :land}]})]
    (is (= {:rows [{:ws "nido/ws-1" :ended-at 5 :row {:job "j" :type :land}}]} (sut/rows 0 10)))))
