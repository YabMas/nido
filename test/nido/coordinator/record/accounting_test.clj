(ns nido.coordinator.record.accounting-test
  (:require [clojure.test :refer [deftest is]]
            [nido.coordinator.record.accounting :as sut]
            [nido.core.client :as client]
            [nido.platform.core :as core]))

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
  (let [row (:row (fact "nido/ws-1" []))]
    (with-redefs [client/accounting (fn [& _] {:rows [(assoc row :ws "nido/ws-1" :ended-at 5)]})]
      (is (= {:rows [{:ws "nido/ws-1" :ended-at 5 :row row}]} (sut/rows 0 10))))))

(deftest what-does-not-parse-is-left-out-and-listed
  (let [good (assoc (:row (fact "nido/ws-1" [{:kind :workstream :id "nido/ws-1"}])) :ws "nido/ws-1" :ended-at 5)
        op   {:ws "operator:c" :ended-at 6 :operator "c" :day "2026-12-01" :type :operator :owners []
              :conversations {"x" {"m" {:input 1}}} :usage {}}
        bad  [(dissoc good :ended-at) (assoc good :queue-ms nil) (assoc good :tokens {"m" 3})
              (assoc good :usage {:mem-peak 7}) (dissoc good :job) (dissoc op :day) :nonsense
              (assoc good :tokens {"m" {"input" 1}}) (assoc good :outcome :running) (assoc good :requests [{}])
              (assoc good :owners [{:kind :unit :id "u"}]) (assoc good :row {}) (assoc op :outcome :succeeded)]]
    (with-redefs [client/accounting (fn [& _] {:rows (into [good op] bad)})]
      (let [{:keys [rows malformed]} (sut/rows 0 10)]
        (is (= ["j" "c"] (map #(or (get-in % [:row :job]) (get-in % [:row :operator])) rows)))
        (is (= (count bad) (count malformed)))
        (is (= {:source "accounting row j of nido/ws-1" :why "its end is not an integer time"} (first malformed)))
        (is (every? (every-pred (comp string? :source) (comp string? :why)) malformed)))))
  (with-redefs [client/enclosures (fn [& _] {:enclosures [{:enclosure "e" :ws "w" :job "j" :type :review-judge :owners []}
                                                          {:enclosure "f" :ws "w" :job "k" :owners []}
                                                          {:ws "w" :job "l" :type :review-judge :owners []}
                                                          {:enclosure "g" :ws "w" :job "m" :type :review-judge
                                                           :owners [{:kind :unit :id "u"}]}]})]
    (is (= {:enclosures {"e" {:class :job :owners [] :of {:job "j" :type :review-judge}}}
            :malformed [{:source "enclosure f" :why "it names no JobType"}
                        {:source "enclosure l" :why "it has no id"}
                        {:source "enclosure g" :why "its owner chain does not read"}]}
           (sut/enclosures 0 10)))))

(deftest every-enclosure-is-read-with-whose-it-is
  (let [tmp (str (java.nio.file.Files/createTempDirectory "enclosures" (make-array java.nio.file.attribute.FileAttribute 0)))
        ws (client/ws-key :nido "ws-1")
        session (client/session-key :nido "nido--feat")
        ok! (fn [k key c] (let [r (client/command! k key c)] (is (:events r) (pr-str [key r])) r))
        attempt! (fn [k key job enc bound] (ok! k key {:command :record-attempt :job job :attempt 1 :enclosure enc
                                                      :bound bound :now 1150}))]
    (with-redefs [core/nido-root (constantly tmp)]
      (ok! ws "c" {:command :create-workstream :identity {:project :nido :created-at "t"}})
      (ok! ws "o" {:command :open-job :job "a" :type :review-judge :owner {:kind :workstream :id ws}
                   :budget-ms 60000 :spec {} :now 1000})
      (attempt! ws "r" "a" "enc-a" {:launcher {:pid 1}})
      (ok! session "s" {:command :open-session :session {:id session :project "nido" :instance-id "nido--feat"}})
      (ok! session "so" {:command :open-job :job "pg" :type :service/postgres :owner {:kind :session :id session}
                         :spec {} :now 1000})
      (attempt! session "sr" "pg" "enc-pg" {:session session})
      (is (= {:enclosures {"enc-a" {:class :job :owners [{:kind :workstream :id ws}] :of {:job "a" :type :review-judge}}
                           "enc-pg" {:class :session :owners [{:kind :session :id session}] :of {:session session}}}}
             (sut/enclosures 0 2000))
          "a Job's by its JobType; a Session service's, made for the Session, the Session's")
      (is (= session (sut/session-key "nido" "nido--feat"))))
    (with-redefs [client/enclosures (fn [& _] {:unavailable {:socket "s" :message "down"}})]
      (is (= {:unreadable "the core did not answer: down"} (sut/enclosures 0 1))))))
