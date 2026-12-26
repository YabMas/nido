(ns nido.platform.jj-main-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.jj :as jj]))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true
                                               :extra-env {"JJ_USER" "t" "JJ_EMAIL" "t@t"}} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(defn- commit-id [dir r] (sh! dir "jj" "log" "--no-graph" "-r" r "-T" "commit_id"))

(defn- push-main! [seed file]
  (spit (str (fs/path seed file)) (str file "\n"))
  (sh! seed "jj" "commit" "-m" file)
  (sh! seed "jj" "bookmark" "set" "main" "-r" "@-")
  (sh! seed "jj" "git" "push" "-b" "main")
  (commit-id seed "main"))

(deftest a-reader-sees-origin-s-main-not-the-person-s-checkout
  ;; The person's checkout sits on an old main with an edit of its own and is never fetched; the
  ;; reader's workspace follows origin, and leaves the person's working copy as it was.
  (let [root   (fs/create-temp-dir {:prefix "jj-main"})
        origin (str (fs/path root "origin.git"))
        seed   (str (fs/path root "seed"))
        co     (str (fs/path root "co"))
        path   (str (fs/path root "home" "projects" "p" "main"))]
    (try
      (sh! root "git" "init" "--bare" "-b" "main" origin)
      (sh! root "jj" "git" "clone" origin seed)
      (let [first-main (push-main! seed "base.txt")]
        (sh! root "jj" "git" "clone" origin co)
        (spit (str (fs/path co "mine.txt")) "a person's edit\n")
        (let [person-at (commit-id co "@")
              moved     (push-main! seed "later.txt")]
          (testing "made on first use, at main as origin holds it now"
            (is (= path (jj/on-main! co path "nido-main")))
            (is (= moved (commit-id path "@-")))
            (is (fs/exists? (fs/path path "later.txt")))
            (is (not (fs/exists? (fs/path path "mine.txt"))) "the person's edit is not main's"))
          (testing "the person's checkout is untouched"
            (is (= person-at (commit-id co "@")))
            (is (fs/exists? (fs/path co "mine.txt"))))
          (testing "moved onto main again once origin moves on"
            (let [again (push-main! seed "newest.txt")]
              (is (= path (jj/on-main! co path "nido-main")))
              (is (= again (commit-id path "@-")))
              (is (fs/exists? (fs/path path "newest.txt")))))
          (testing "and left where it is when main has not moved"
            (let [at (commit-id path "@")]
              (jj/on-main! co path "nido-main")
              (is (= at (commit-id path "@")))))
          (is (not= first-main (commit-id path "@-")))))
      (finally (fs/delete-tree root)))))

(deftest a-workspace-whose-directory-is-gone-is-made-again
  (let [root   (str (fs/create-temp-dir {:prefix "jj-main-lost"}))
        at     (fn [& ps] (str (apply fs/path root ps)))
        listed (fn [co] (set (str/split-lines (sh! co "jj" "workspace" "list" "-T" "name ++ \"\\n\""))))]
    (try
      (sh! root "git" "init" "--bare" "-b" "main" (at "origin.git"))
      (sh! root "jj" "git" "clone" (at "origin.git") (at "seed"))
      (let [main (push-main! (at "seed") "base.txt")
            co   (at "there" "code" "p")
            path (at "there" "home" "main")]
        (fs/create-dirs (fs/parent co))
        (sh! root "jj" "git" "clone" "--colocate" (at "origin.git") co)
        (is (= path (jj/on-main! co path "nido-main")))
        (testing "lost on its own machine"
          (fs/delete-tree path)
          (is (= path (jj/on-main! co path "nido-main")))
          (is (= main (commit-id path "@-"))))
        (testing "listed where the repository was carried from, as after a clutch's import"
          (let [here (at "here" "p") main-here (at "here" "machine" "homes" "c" "main")]
            (fs/create-dirs (fs/parent here))
            (fs/copy-tree co here)
            (fs/move (at "there") (at "gone"))
            (is (contains? (listed here) "nido-main"))
            (is (= main-here (jj/on-main! here main-here "nido-main")))
            (is (= main (commit-id main-here "@-")))
            (testing "one that stands in another directory is left there"
              (is (nil? (jj/on-main! here (at "elsewhere" "main") "nido-main")))
              (is (= main-here (jj/on-main! here main-here "nido-main")))))))
      (finally (fs/delete-tree root)))))
