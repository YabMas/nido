(ns nido.coordinator.record.establish-test
  "An Establish workstream's records are read off its own ledger, appended only through
   record-establish, and every append answers a named refusal for what its records do not support."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.record.establish :as est]
   [nido.coordinator.record.workstream :as ws]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private p :nido)

(def established
  {:outcome    :established
   :pattern    "every reader goes through the door"
   :edge-cases ["a reader inside the door itself"]
   :leverages  {:own-landing? false :commits []}
   :counter    {:command "bb countdown"}})

(def invalidated
  {:outcome :invalidated :counterexample "the cache reads around the door"})

(defn- started [] (est/start-establish! p "readers go through the door"))

(deftest an-establish-workstream-is-read-from-its-birth
  (with-tmp
    (fn [_]
      (let [id (started)
            w  (ws/read-ws p id)]
        (is (est/establish? w))
        (is (= "readers go through the door" (:candidate (est/birth w))))
        (is (nil? (est/establish-position w)) "stress-testing: the standard arc places it")
        (is (nil? (est/conclusion w)))
        (let [other (:id (ws/create! p {:external-refs []}))]
          (is (not (est/establish? (ws/read-ws p other))))
          (is (nil? (est/establish-position (ws/read-ws p other))))
          (is (= :not-establish (:refused (est/propose-outcome! p other invalidated)))
              "an append on a workstream that is no Establish one is refused by name"))))))

(deftest establish-kinds-refused-by-the-generic-append
  (with-tmp
    (fn [_]
      (let [id (started)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (ws/append-entry! p id {:kind :establish-concluded}
                                       (pr-str {:format :establish-concluded :proposal 2 :by :person}))))))))

(deftest a-proposal-awaits-the-person-until-decided
  (with-tmp
    (fn [_]
      (let [id (started)
            n  (:seq (est/propose-outcome! p id invalidated))]
        (is (pos-int? n))
        (is (= n (:seq (est/pending-proposal (ws/read-ws p id)))))
        (is (= :establish-proposed (est/establish-position (ws/read-ws p id))))
        (testing "a second proposal is refused while one is pending"
          (is (= :pending (:refused (est/propose-outcome! p id established)))))
        (testing "a rejection cites the pending proposal and records the reason"
          (is (= :not-pending (:refused (est/reject-proposal! p id (inc n) "no"))))
          (is (pos-int? (:seq (est/reject-proposal! p id n "the counterexample is a test double"))))
          (let [w (ws/read-ws p id)]
            (is (nil? (est/pending-proposal w)))
            (is (= [:rejected] (map :standing (est/proposals w))))
            (is (= "the counterexample is a test double" (:rejection (first (est/proposals w)))))
            (is (nil? (est/establish-position w)))))
        (testing "a new proposal, confirmed, is the outcome for good"
          (let [m (:seq (est/propose-outcome! p id established))]
            (is (pos-int? (:seq (est/conclude! p id m))))
            (let [w (ws/read-ws p id)]
              (is (= :established (est/establish-position w)))
              (is (= established (:proposal (est/conclusion w))))
              (is (= m (:seq (est/conclusion w))))
              (is (nil? (est/pending-proposal w))))
            (is (= :concluded (:refused (est/propose-outcome! p id invalidated))))
            (is (= :concluded (:refused (est/conclude! p id m))))))))))

(deftest an-established-proposal-leveraging-its-landing-waits-for-it
  (with-tmp
    (fn [_]
      (let [id (started)
            _  (est/propose-outcome! p id (assoc-in established [:leverages :own-landing?] true))]
        (is (nil? (est/establish-position (ws/read-ws p id)))
            "not decidable before its own landing is recorded merged")
        (ws/append-entry! p id {:kind :merged} (pr-str {:format :merged :commit "abcdef1234" :url "u" :title "t"}))
        (is (= :establish-proposed (est/establish-position (ws/read-ws p id))))))))

(deftest a-closed-workstream-with-no-outcome-reads-so
  (with-tmp
    (fn [_]
      (let [id (started)]
        (ws/close! p id :dropped)
        (is (= :closed-unconcluded (est/establish-position (ws/read-ws p id))))))))
