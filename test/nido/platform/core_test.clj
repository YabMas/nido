(ns nido.platform.core-test
  (:require
   [babashka.classpath :as cp]
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]))

(defn- nido-tree! [dir]
  (fs/create-dirs dir)
  (spit (str (fs/path dir "bb.edn")) "{}")
  (str (fs/canonicalize dir)))

(defn- release! [home rev]
  (let [dir (nido-tree! (fs/path home "core" "releases" rev))]
    (core/mark-source! dir (str home))
    dir))

(defn- install! [home release]
  (let [link (fs/path home "core" "current")]
    (fs/delete-if-exists link)
    (fs/create-sym-link link release)
    (str link)))

(defn- workspace!
  "A jj workspace under `tmp` whose source checkout is <tmp>/nido: [workspace source]."
  [tmp]
  (let [source (nido-tree! (fs/path tmp "nido"))
        ws     (nido-tree! (fs/path tmp "nido-worktrees" "recover-x"))]
    (fs/create-dirs (fs/path source ".jj" "repo"))
    (fs/create-dirs (fs/path ws ".jj"))
    (spit (str (fs/path ws ".jj" "repo")) "../../../nido/.jj/repo")
    [ws source]))

(defn- in-home
  "Call `(f tmp home)` with a temporary directory and the nido home in it, which has no release."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [home (str (fs/create-dirs (fs/path (fs/canonicalize tmp) "home")))]
        (with-redefs [core/nido-home (constantly home)] (f tmp home)))
      (finally (fs/delete-tree tmp)))))

(deftest a-release-s-lasting-tree-is-its-own
  (in-home
   (fn [_ home]
     (let [own (release! home "r1")]
       (is (= own (core/lasting-source-dir own)) "with none installed")
       (install! home (release! home "r2"))
       (is (= own (core/lasting-source-dir own)) "whatever release the clutch has installed since")
       (testing "and by default the caller is the tree this process was loaded from"
         (with-redefs-fn {#'core/running-tree own}
           #(is (= own (core/lasting-source-dir)))))))))

(deftest a-caller-running-no-release-gets-the-installed-one
  (in-home
   (fn [tmp home]
     (let [[ws source] (workspace! tmp)
           release     (release! home "r1")
           link        (install! home release)]
       (doseq [dir [ws source]]
         (is (= release (core/lasting-source-dir dir)) "never its checkout"))
       (is (= release (core/lasting-source-dir link)) "the release's directory, never the link to it")
       (testing "a link whose release is gone installs none"
         (fs/delete-tree release)
         (is (= source (core/lasting-source-dir ws))))))))

(deftest with-no-release-anywhere-a-front-outlives-the-worktree-that-started-it
  (in-home
   (fn [tmp _]
     (let [[ws source] (workspace! tmp)]
       (testing "a jj workspace's lasting tree is its source checkout"
         (is (= source (core/lasting-source-dir ws))))
       (testing "the source checkout is its own lasting tree"
         (is (= source (core/lasting-source-dir source))))
       (testing "a source without a bb.edn is no nido tree to run from: the workspace stays"
         (fs/delete (fs/path source "bb.edn"))
         (is (= ws (core/lasting-source-dir ws))))))))

(deftest a-process-started-through-the-link-keeps-the-release-it-loaded
  ;; The services start through core/current, and an upgrade moves it while they still run.
  (in-home
   (fn [_ home]
     (let [r1   (release! home "r1")
           r2   (release! home "r2")
           link (install! home r1)]
       (fs/copy-tree (fs/path (core/loaded-root) "src" "nido" "platform") (fs/path r1 "src" "nido" "platform"))
       (let [script (str (fs/path home "ask.clj"))]
         (spit script (str "(require '[nido.platform.core :as core] '[babashka.fs :as fs])\n"
                           "(println (core/lasting-source-dir))\n"
                           "(fs/delete " (pr-str link) ")\n"
                           "(fs/create-sym-link " (pr-str link) " " (pr-str r2) ")\n"
                           "(println (core/lasting-source-dir))\n"))
         (let [{:keys [exit out err]} (p/sh {:extra-env {"NIDO_HOME" home}} "bb" "--classpath" (str link "/src") script)]
           (is (zero? exit) err)
           (is (= [r1 r1] (str/split-lines out)) "before the link moves and after")))))))

(deftest a-service-knows-the-release-it-loaded-after-its-link-moves
  ;; A service's classpath names `core/current`, which an upgrade points at the next release while
  ;; this one still runs the code it loaded.
  (fs/with-temp-dir [d {}]
    (let [tree! (fn [n] (let [src (fs/path d "releases" n "src")]
                          (doseq [f ["nido/platform/core.clj" "nido/platform/clutch.clj"]]
                            (fs/create-dirs (fs/parent (fs/path src f)))
                            (fs/copy (fs/path (core/loaded-root) "src" f) (fs/path src f)))
                          (str (fs/canonicalize (fs/path d "releases" n)))))
          [r1 r2] (mapv tree! ["r1" "r2"])
          link    (str (fs/path d "current"))]
      (fs/create-sym-link link r1)
      (let [out (:out (p/shell {:out :string :err :string}
                               "bb" "--classpath" (str link "/src:" (cp/get-classpath)) "-e"
                               (pr-str '(require 'nido.platform.core)
                                       (list 'do (list 'babashka.fs/delete link) (list 'babashka.fs/create-sym-link link r2)
                                             '(println (nido.platform.core/loaded-root))))))]
        (is (= r1 (last (str/split-lines out))))))))
