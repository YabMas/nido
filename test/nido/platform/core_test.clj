(ns nido.platform.core-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]))

(defn- nido-tree! [dir]
  (fs/create-dirs dir)
  (spit (str (fs/path dir "bb.edn")) "{}")
  (str (fs/canonicalize dir)))

(deftest a-front-outlives-the-worktree-that-started-it
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [root (nido-tree! (fs/path tmp "nido"))
            ws   (nido-tree! (fs/path tmp "nido-worktrees" "recover-x"))]
        (fs/create-dirs (fs/path root ".jj" "repo"))
        (fs/create-dirs (fs/path ws ".jj"))
        (spit (str (fs/path ws ".jj" "repo")) "../../../nido/.jj/repo")
        (testing "a jj workspace's lasting tree is its source checkout"
          (is (= root (core/lasting-source-dir ws))))
        (testing "the source checkout is its own lasting tree"
          (is (= root (core/lasting-source-dir root))))
        (testing "a source without a bb.edn is no nido tree to run from: the workspace stays"
          (fs/delete (fs/path root "bb.edn"))
          (is (= ws (core/lasting-source-dir ws)))))
      (testing "a tree with no jj at all — a core release — is its own"
        (let [release (nido-tree! (fs/path tmp "release"))]
          (is (= release (core/lasting-source-dir release)))))
      (finally (fs/delete-tree tmp)))))
