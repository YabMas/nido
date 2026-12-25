(ns nido.coordinator.reading.schedule-test
  "When a scheduled trigger is red, over its runs built here as plain values."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.reading.schedule :as schedule]))

(defn- run [trigger day status & [subject]]
  {:id (str trigger "-" day) :status status
   :run {:trigger trigger :fired-at (str "2026-12-" day "T00:00:00Z") :payload {}}
   :output (when subject {:subject subject})})

(def ^:private recorded [{:name "nightly" :schedule {:at "00:00"}} {:name "weekly" :schedule {:every "7d"}} {:name "by-hand"}])

(defn- red [runs] (mapv (juxt :trigger :subject :green-subject) (:red (schedule/red "p" recorded runs))))

(deftest a-trigger-is-read-off-its-own-runs-alone
  (let [failed [(run "nightly" 10 :done "a") (run "nightly" 11 :failed "b")]]
    (is (= [["nightly" "b" "a"]] (red failed)))
    (testing "another trigger's later run moves nothing of it"
      (is (= [["nightly" "b" "a"]] (red (conj failed (run "weekly" 12 :done "c"))))))
    (testing "a run still going hides nothing, one that completed clears it"
      (is (= [["nightly" "b" "a"]] (red (conj failed (run "nightly" 12 :running)))))
      (is (= [] (red (conj failed (run "nightly" 12 :done "c"))))))
    (testing "a cancelled run is a finished one that did not fail"
      (is (= [] (red (conj failed (run "nightly" 12 :cancelled))))))
    (testing "a trigger nothing schedules is never red"
      (is (= [] (red [(run "by-hand" 11 :failed "b")]))))))

(deftest runs-are-asked-for-only-when-something-is-scheduled
  (let [never (delay (throw (ex-info "the runs were read" {})))]
    (is (= {:red []} (schedule/red "p" [{:name "by-hand"}] never)))
    (is (= [:unknown] (keys (schedule/red "p" nil never))) "no trigger set recorded: not known, never none")))
