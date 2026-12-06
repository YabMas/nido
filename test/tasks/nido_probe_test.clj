(ns tasks.nido-probe-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.record.records :as records]
   [nido.platform.core :as core]
   [tasks.nido-probe :as probe]))

(deftest probe-samples-the-tree-the-judge-read-not-the-one-the-stream-opened-with
  (let [tmp    (str (fs/create-temp-dir {:prefix "nido-probe"}))
        judged (str (fs/create-dirs (fs/path tmp "judged")))
        cwd    (str (fs/create-dirs (fs/path tmp "session")))]
    (try
      (with-redefs [core/nido-root (constantly (str (fs/path tmp "home")))]
        (let [k (records/open-loop! :nido "design-loop-1" {:ws "nido/ws-1" :kind :design-round})]
          (records/append-loop! k [{:kind :report-opened :report {:run-id "design-loop-1" :target {:cwd cwd}}}
                                   ;; `report/with-judged-tree`, after the stream opened.
                                   {:kind :report-amended :changes {:target {:cwd cwd :code-cwd judged}}}])
          (is (= judged (#'probe/worktree-of {"design-loop-1" k} "design-loop-1")))))
      (finally (fs/delete-tree tmp)))))

(deftest a-runs-own-reading-tree-is-not-its-worktree-in-any-home
  (let [tmp  (str (fs/create-temp-dir {:prefix "probe-"}))
        tree (str (fs/create-dirs (fs/path tmp ".nido-mothership" "runs" "design-loop-1" "tree")))
        wt   (str (fs/create-dirs (fs/path tmp "wt")))]
    (try
      (with-redefs [core/nido-root (constantly (str (fs/path tmp "home")))]
        (let [k (records/open-loop! :nido "design-loop-1" {:ws "nido/ws-1" :kind :design-round})]
          (records/append-loop! k [{:kind :report-opened
                                    :report {:run-id "design-loop-1" :target {:code-cwd tree :cwd wt}}}])
          (is (nil? (#'probe/worktree-of {"design-loop-1" k} "design-loop-1"))
              "the tree produced for the run, named by its id, whatever home it was made in"))
        (let [moved (str (fs/create-dirs (fs/path tmp ".nido-mothership" "review-trees" "design-loop-3" "tree")))
              k     (records/open-loop! :nido "design-loop-3" {:ws "nido/ws-1" :kind :design-round})]
          (records/append-loop! k [{:kind :report-opened
                                    :report {:run-id "design-loop-3" :target {:code-cwd moved :cwd wt}}}])
          (is (nil? (#'probe/worktree-of {"design-loop-3" k} "design-loop-3"))
              "nor the tree produced beside the run's directory"))
        (let [k (records/open-loop! :nido "design-loop-2" {:ws "nido/ws-1" :kind :design-round})]
          (records/append-loop! k [{:kind :report-opened
                                    :report {:run-id "design-loop-2" :target {:code-cwd wt :cwd wt}}}])
          (is (= wt (#'probe/worktree-of {"design-loop-2" k} "design-loop-2")))))
      (finally (fs/delete-tree tmp)))))
