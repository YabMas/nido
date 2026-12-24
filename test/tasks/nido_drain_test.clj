(ns tasks.nido-drain-test
  "The drain verbs' arguments: what a lever hands lane-drain is what was typed."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.drain :as lane]
   [tasks.nido-drain :as task]))

(deftest a-return-hands-over-the-note-as-typed-and-nothing-else
  (let [asked (atom [])]
    (with-redefs [lane/return! (fn [& args] (swap! asked conj (vec args)) 7)]
      (doseq [note ["3 gates still owe a run" "[pr] state what was measured" ":ready was said too early"]]
        (reset! asked [])
        (is (= "7\n" (with-out-str (task/return-cmd ":project" "brian" ":drain" "ws-d" ":slice" "ws-s" ":note" note))))
        (is (= [[:brian "ws-d" "ws-s" note]] @asked)))
      (testing "an option it does not take is refused, a grant among them"
        (reset! asked [])
        (with-redefs-fn {#'task/refusing (fn [f] (try (f) (catch clojure.lang.ExceptionInfo e (ex-message e))))}
          #(is (str/includes? (task/return-cmd ":project" "brian" ":drain" "ws-d" ":slice" "ws-s" ":note" "land it" ":grants" "merge")
                              "unknown option :grants")))
        (is (empty? @asked))))))
