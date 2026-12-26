(ns nido.platform.launch-history-test
  "An Attempt that ended long before a cutover keeps its logs on the host, in the history the clutch
   reads read-only: the launcher reads them there where the home holds none."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.core :as core]
            [nido.platform.launch :as launch]))

(deftest an-attempt-s-logs-are-read-from-the-history-where-the-home-holds-none
  (let [root (str (fs/create-temp-dir {:prefix "launch-home"}))
        hist (str (fs/create-temp-dir {:prefix "launch-history"}))
        dir  "launch/jobs/ws%2Fold-1/attempt-1"]
    (try
      (fs/create-dirs (fs/path root dir))
      (spit (str (fs/path root dir "exit")) "0")
      (fs/create-dirs (fs/path hist "jobs" "ws%2Fold-1/attempt-1"))
      (spit (str (fs/path hist "jobs" "ws%2Fold-1/attempt-1" "out")) "the old output")
      (spit (str (fs/path hist "jobs" "ws%2Fold-1/attempt-1" "err")) "the old errors")
      (with-redefs [core/nido-root (constantly root)]
        (testing "no history: nothing read, nothing unreadable"
          (with-redefs [launch/history-dir (constantly nil)]
            (let [r (launch/kept-record "ws/old-1" 1)]
              (is (nil? (:stdout r)))
              (is (empty? (:unreadable r))))))
        (testing "the history read where the home holds none"
          (with-redefs [launch/history-dir (constantly hist)]
            (let [r (launch/kept-record "ws/old-1" 1)]
              (is (= "the old output" (:stdout r)))
              (is (= "the old errors" (:stderr r))))))
        (testing "the home's own file wins"
          (spit (str (fs/path root dir "out")) "carried")
          (with-redefs [launch/history-dir (constantly hist)]
            (is (= "carried" (:stdout (launch/kept-record "ws/old-1" 1)))))))
      (finally (fs/delete-tree root) (fs/delete-tree hist)))))

(deftest a-run-s-log-is-read-from-the-history-where-the-home-holds-none-and-nothing-outside-its-trees
  (let [root (str (fs/create-temp-dir {:prefix "launch-home"}))
        hist (str (fs/create-temp-dir {:prefix "launch-history"}))]
    (try
      (fs/create-dirs (fs/path hist "runs" "r-1"))
      (spit (str (fs/path hist "runs" "r-1" "agent.log")) "old run")
      (with-redefs [core/nido-root (constantly root)
                    launch/history-dir (constantly hist)]
        (is (= (str (fs/path hist "runs" "r-1" "agent.log"))
               (str (launch/history-file (fs/path root "runs" "r-1" "agent.log")))))
        (is (= (str (fs/path root "state" "x.edn")) (str (launch/history-file (fs/path root "state" "x.edn"))))
            "nothing outside the history trees is looked for there")
        (is (= (str (fs/path root "runs" "r-2" "agent.log")) (str (launch/history-file (fs/path root "runs" "r-2" "agent.log"))))
            "absent there too: the home's path"))
      (finally (fs/delete-tree root) (fs/delete-tree hist)))))
