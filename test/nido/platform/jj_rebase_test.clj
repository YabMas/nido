(ns nido.platform.jj-rebase-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.jj :as jj]
            [nido.test.repos :as repos]))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true
                                               :extra-env {"JJ_USER" "t" "JJ_EMAIL" "t@t"}} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(defn- commit-id [dir r] (sh! dir "jj" "log" "--no-graph" "-r" r "-T" "commit_id"))

(defn- build!
  "Under `root`: an origin with one commit on main, a checkout `co` of it whose working copy sits on
   a commit of its own writing `own.txt` (`text`), and origin's main moved on by another clone
   writing `path`."
  [root text path]
  (let [origin (str (fs/path root "origin.git"))
        seed   (str (fs/path root "seed"))
        co     (str (fs/path root "co"))]
    (sh! root "git" "init" "--bare" "-b" "main" origin)
    (sh! root "jj" "git" "clone" origin seed)
    (spit (str (fs/path seed "base.txt")) "base\n")
    (sh! seed "jj" "commit" "-m" "base")
    (sh! seed "jj" "bookmark" "set" "main" "-r" "@-")
    (sh! seed "jj" "git" "push" "-b" "main")
    (sh! root "jj" "git" "clone" origin co)
    (spit (str (fs/path co "own.txt")) text)
    (sh! co "jj" "commit" "-m" "own")
    (spit (str (fs/path seed path)) "moved\n")
    (sh! seed "jj" "commit" "-m" "move")
    (sh! seed "jj" "bookmark" "set" "main" "-r" "@-")
    (sh! seed "jj" "git" "push" "-b" "main")
    (sh! co "jj" "git" "fetch")))

(defn- repo!
  "The test's own copy of what `build!` makes of `text` and `path`."
  [text path]
  (let [co (str (fs/path (repos/copy! [::repo text path] #(build! % text path)) "co"))]
    {:co co :main (commit-id co "main@origin")}))

(deftest a-clean-rebase-answers-its-own-operation
  (let [{:keys [co main]} (repo! "mine\n" "other.txt")
        r (jj/rebase-onto-main! co main)]
    (is (string? (:op r)) (pr-str r))
    (is (= main (commit-id co "heads(::@ & ::main@origin)")) "the working copy now holds main")
    (testing "and reverting that operation puts the checkout back"
      (sh! co "jj" "op" "revert" (:op r))
      (is (str/blank? (sh! co "jj" "log" "--no-graph" "-r" (str main " & ::@") "-T" "commit_id"))))))

(deftest a-conflicting-rebase-is-undone
  (let [{:keys [co main]} (repo! "mine\n" "own.txt")
        before (commit-id co "@")
        r (jj/rebase-onto-main! co main)]
    (is (str/includes? (str (:failed r)) "conflicts") (pr-str r))
    (is (= before (commit-id co "@")) "the working copy is where it was")))

(deftest a-rebase-that-leaves-the-commit-out-fails
  (let [{:keys [co]} (repo! "mine\n" "other.txt")
        r (jj/rebase-onto-main! co "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef")]
    (is (:failed r))))

(deftest a-rebase-whose-undo-fails-says-it-was-not-undone
  (let [{:keys [co main]} (repo! "mine\n" "own.txt")
        real jj/jj!
        r (with-redefs [jj/jj! (fn [dir & args]
                                 (if (= ["op" "revert"] (take 2 args))
                                   {:exit 1 :out "" :err "refused"}
                                   (apply real dir args)))]
            (jj/rebase-onto-main! co main))]
    (is (:not-undone r) (pr-str r))
    (is (str/includes? (str (:failed r)) "NOT undone") (pr-str r))))

(deftest a-rebase-whose-operation-cannot-be-found-says-so
  (let [{:keys [co main]} (repo! "mine\n" "other.txt")
        real jj/jj!
        r (with-redefs [jj/jj! (fn [dir & args]
                                 (if (= ["op" "log"] (take 2 args))
                                   {:exit 1 :out "" :err "op log unreadable"}
                                   (apply real dir args)))]
            (jj/rebase-onto-main! co main))]
    (is (string? (:op-unknown r)) (pr-str r))
    (is (not (contains? r :op)) "never read as a rebase that recorded nothing")))

(deftest a-fetch-of-origin-that-changes-nothing-is-recorded
  (let [{:keys [co]} (repo! "mine\n" "other.txt")
        before (System/currentTimeMillis)
        r (jj/fetch-origin! co)
        {:keys [started succeeded]} (jj/origin-fetch co)]
    (is (zero? (:exit r)) (pr-str r))
    (is (and started (>= started before)))
    (is (and succeeded (>= succeeded started)))))

(deftest a-fetch-runs-under-the-bound-asked-for
  (let [{:keys [co]} (repo! "mine\n" "other.txt")
        seen (atom nil)
        real nido.platform.launch/sh!]
    (with-redefs [nido.platform.launch/sh! (fn [opts & args]
                                             (when (some #{"fetch"} args) (reset! seen (:timeout-ms opts)))
                                             (apply real opts args))]
      (jj/fetch-origin! co {:ignore-working-copy? true :timeout-ms 1234})
      (is (= 1234 @seen) "the bound asked for is the one the fetch runs under"))))

(deftest a-rebase-onto-an-older-revision-moves-only-the-arc
  ;; a clutch following releases: its checkout sits on origin's main, and the release it follows is
  ;; older — only the checkout's own commits move, onto the release
  (let [{:keys [co main]} (repo! "mine\n" "other.txt")
        release (commit-id co "main@origin-")
        _  (sh! co "jj" "rebase" "-b" "@" "-d" "main@origin")
        r  (jj/rebase-onto-main! co release release)]
    (is (contains? r :op) (pr-str r))
    (is (= release (commit-id co "@--")) "the arc sits on the release")
    (is (str/blank? (sh! co "jj" "log" "--no-graph" "-r" (str main " & ::@") "-T" "commit_id"))
        "main's newer commit is no longer under the working copy")
    (is (= "mine\n" (slurp (str (fs/path co "own.txt")))))))

(deftest a-merge-of-newer-main-under-an-arc-already-on-the-release-is-refused
  ;; a documentation-only arc already based on the release, holding a merge whose other parent is
  ;; origin's main past it: the arc's root is on the release already, so the rebase moves nothing,
  ;; and only the target being an ancestor would let main's newer code reach the release
  (let [{:keys [co main]} (repo! "mine\n" "other.txt")
        release (commit-id co "main@origin-")
        _      (sh! co "jj" "new" "@-" "main@origin" "-m" "merge main")
        _      (sh! co "jj" "new")
        before (commit-id co "@")
        r      (jj/rebase-onto-main! co release release)]
    (is (str/includes? (str (:failed r)) "origin's main past") (pr-str r))
    (is (str/includes? (str (:failed r)) (subs main 0 12)) "it names main's commit it would carry")
    (is (not (:not-undone r)) (pr-str r))
    (is (= before (commit-id co "@")) "the working copy is where it was")))
