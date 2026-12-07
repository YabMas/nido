(ns nido.coordinator.record.turns-test
  "What record-turns answers of the core's turns: their owner and status from the core's state,
   their runs and conversation from their directories, for one workstream or all."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.record.turns :as turns]
            [nido.core.client :as client]
            [nido.core.release :as release]))

(defn- put! [root & parts+content]
  (let [f (apply io/file root (butlast parts+content))]
    (io/make-parents f)
    (spit f (last parts+content))))

(def ^:private states
  {"nido/ws-a" {:jobs {"t-c" {:id "t-c" :unit nil :status :completed :attempt 1 :started 0}
                        "t-u" {:id "t-u" :unit "u-1" :status :asked :attempt 1 :started 1}
                        "t-r" {:id "t-r" :unit "u-1" :status :resolved :attempt 2 :started 2}}}
   "brian/ws-b" {:jobs {"t-f" {:id "t-f" :unit "u-2" :status :failed :attempt 1 :started 0}
                         "t-x" {:id "t-x" :unit "u-2" :status :cancelled :attempt 1 :started 1}
                         "t-g" {:id "t-g" :unit nil :status :running :attempt 1 :started 2}}}
   "work:nido/run-1" {:unit-of-work {:id "run-1" :project "nido" :trigger "review-analysis"}
                     :jobs {"t-run" {:id "t-run" :unit "u-9" :status :completed :attempt 1 :started 0}}}
   "loop:nido/loop-1" {}})

(defn- with-core [f]
  (let [tmp (str (fs/create-temp-dir))
        reqs (atom [])]
    (try
      (put! tmp "nido%2Fws-a" "t-c" "claude-session-id" "conv-c")
      (put! tmp "nido%2Fws-a" "t-c" "run-1" "launched" "100")
      (put! tmp "nido%2Fws-a" "t-c" "run-1" "outcome" "completed")
      (put! tmp "nido%2Fws-a" "t-u" "claude-session-id" "conv-u")
      (put! tmp "nido%2Fws-a" "t-u" "run-1" "launched" "200")
      (put! tmp "nido%2Fws-a" "t-r" "run-1" "launched" "300")
      (put! tmp "nido%2Fws-a" "t-r" "run-2" "launched" "400")
      (with-redefs [release/paths   (constantly {:turns tmp})
                    client/request! (fn [req] (swap! reqs conj req)
                                      (case (:op req)
                                        :states {:states (into {} (filter #(.startsWith ^String (key %) (:prefix req))) states)}
                                        (throw (ex-info "unexpected request" req))))]
        (f reqs))
      (finally (fs/delete-tree tmp)))))

(deftest every-workstream-and-run-turn-with-its-facts
  (with-core
    (fn [reqs]
      (let [ts (turns/turns)]
        (is (= [["brian" "ws-b" "t-f"] ["brian" "ws-b" "t-x"] ["brian" "ws-b" "t-g"]
                ["nido" "ws-a" "t-c"] ["nido" "ws-a" "t-u"] ["nido" "ws-a" "t-r"]
                ["nido" nil "t-run"]]
               (mapv (juxt :project (comp :ws :stream) :turn) ts))
            "every workstream's and run's — no loop's — each in the order its turns started")
        (testing "each turn names exactly one stream: a run's its run and trigger, a workstream's its id"
          (is (= {:kind :run :run "run-1" :trigger "review-analysis"} (:stream (last ts))))
          (is (= {:kind :ws :ws "ws-b"} (:stream (first ts)))))
        (is (= {"t-f" :failed "t-x" :cancelled "t-g" :running "t-c" :done "t-u" :asked "t-r" :running
                "t-run" :done}
               (into {} (map (juxt :turn :status)) ts))
            "the core's statuses mapped: completed done, an answered ask still running")
        (is (= {"t-c" nil "t-u" "u-1"} (select-keys (into {} (map (juxt :turn :unit)) ts) ["t-c" "t-u"])))
        (is (= [:states] (mapv :op @reqs)) "one read of the core")))))

(deftest a-turns-conversation-and-runs-from-its-directory
  (with-core
    (fn [_]
      (let [by (into {} (map (juxt :turn identity)) (turns/turns "ws-a"))]
        (is (= #{"t-c" "t-u" "t-r"} (set (keys by))) "one workstream, by its id — no run's")
        (is (= "conv-c" (get-in by ["t-c" :conversation])))
        (is (= [{:run 1 :launched-ms 100 :last-write-ms nil :asked? false}] (get-in by ["t-c" :runs])))
        (testing "a turn the core holds asked, or answered, ended its latest run asking"
          (is (= [true] (mapv :asked? (get-in by ["t-u" :runs]))))
          (is (= [true true] (mapv :asked? (get-in by ["t-r" :runs])))))
        (testing "a turn with no directory answers no conversation and no runs"
          (is (= {:conversation nil :runs []}
                 (select-keys (first (turns/turns "ws-b")) [:conversation :runs]))))))))

(deftest an-unreachable-core-throws
  (with-redefs [release/paths   (constantly {:turns "/nonexistent"})
                client/request! (constantly (client/unavailable "/sock"))]
    (is (thrown? clojure.lang.ExceptionInfo (turns/turns)))))
