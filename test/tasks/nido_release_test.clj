(ns tasks.nido-release-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.test.repos :as repos]
            [tasks.nido-release :as release]))

(deftest the-first-tag-of-a-day-counts-one
  (is (= "release/2026-12-16-1" (release/next-tag "2026-12-16" [])))
  (is (= "release/2026-12-16-1" (release/next-tag "2026-12-16" ["release/2026-12-15-4"]))))

(deftest the-next-tag-counts-past-the-largest-of-its-day
  (is (= "release/2026-12-16-11"
         (release/next-tag "2026-12-16" ["release/2026-12-16-2" "release/2026-12-16-10"
                                         "release/2026-12-17-30" "v1.0" "release/2026-12-16-x"])))
  (let [existing ["release/2026-12-16-1" "release/2026-12-16-3"]]
    (is (not (some #{(release/next-tag "2026-12-16" existing)} existing)))))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply process/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(defn- build-repo!
  "Fill `root` with a checkout `co` of `origin.git`, whose main holds two commits."
  [root]
  (let [origin (str (fs/path root "origin.git"))
        co     (str (fs/path root "co"))]
    (sh! root "git" "init" "--bare" "-b" "main" origin)
    (sh! root "jj" "git" "clone" origin co)
    (spit (str (fs/path co "a.txt")) "a")
    (sh! co "jj" "commit" "-m" "one")
    (spit (str (fs/path co "b.txt")) "b")
    (sh! co "jj" "commit" "-m" "two")
    (sh! co "jj" "bookmark" "set" "main" "-r" "@-")
    (sh! co "jj" "git" "push" "-b" "main")))

(defn- released-repo!
  "A test's own copy of a checkout of an origin whose main holds two commits, built once a process:
   {:root :origin :co :main :older}."
  []
  (let [root (repos/copy! ::repo build-repo!)
        co   (str (fs/path root "co"))]
    {:root root :origin (str (fs/path root "origin.git")) :co co
     :main  (sh! co "jj" "log" "--no-graph" "-r" "main@origin" "-T" "commit_id")
     :older (sh! co "jj" "log" "--no-graph" "-r" "main@origin-" "-T" "commit_id")}))

(defn- local-tag [co tag]
  (sh! co "jj" "tag" "list" (str "exact:" tag) "-T" "if(!remote, name ++ \"\\n\")"))

(deftest a-release-tag-a-failed-push-left-locally-is-not-in-the-way
  (let [{:keys [root co main older]} (released-repo!)
        tag "release/2026-12-17-1"]
    (try
      ;; an earlier release's tag of this name, made locally and never pushed, names another commit
      (sh! co "jj" "tag" "set" tag "-r" older)
      (is (= {} (#'release/publish-tag! co tag main)))
      (is (= main (get (#'release/origin-tags co) tag)) "origin holds the tag on the released commit")
      (finally (fs/delete-tree root)))))

(deftest a-release-tag-origin-did-not-take-is-not-kept-locally
  (let [{:keys [root origin co main]} (released-repo!)
        tag "release/2026-12-17-1"]
    (try
      (fs/delete-tree origin)
      (let [{:keys [failed]} (#'release/publish-tag! co tag main)]
        (is (str/includes? (str failed) (str "origin does not hold " tag)) failed))
      (testing "the local tag is deleted again, so a later release does not find it in the way"
        (is (str/blank? (local-tag co tag))))
      (finally (fs/delete-tree root)))))

(defn- origin-tag
  "The commit origin's own repository names by tag `tag`, read from origin, not from a checkout."
  [origin tag]
  (let [{:keys [out]} (process/shell {:dir origin :out :string :err :string :continue true}
                                     "git" "rev-parse" "--verify" "--quiet" (str "refs/tags/" tag "^{commit}"))]
    (not-empty (str/trim (str out)))))

(defn- second-checkout!
  "Another checkout of `origin` beside the test's first, as a second release would run in."
  [root origin]
  (let [co2 (str (fs/path root "co2"))]
    (sh! root "jj" "git" "clone" origin co2)
    co2))

(deftest two-releases-racing-for-one-name-both-end-tagged-and-the-first-tag-stays
  (let [{:keys [root origin co main older]} (released-repo!)
        co2  (second-checkout! root origin)
        date "2026-12-17"
        t1   "release/2026-12-17-1"
        t2   "release/2026-12-17-2"]
    (try
      ;; both releases read origin's tags before either publishes: both are about to take t1
      (let [seen-by-1 (#'release/origin-tags co)
            seen-by-2 (#'release/origin-tags co2)]
        (is (= t1 (release/next-tag date (keys seen-by-1)) (release/next-tag date (keys seen-by-2))))
        (is (= {:tag t1} (#'release/publish-release! co older date seen-by-1)) "the first release takes t1")
        (is (= {:tag t2} (#'release/publish-release! co2 main date seen-by-2))
            "the second release, refused t1, takes the next name"))
      (testing "origin's first tag is unmoved, and the loser holds the next name"
        (is (= older (origin-tag origin t1)))
        (is (= main (origin-tag origin t2))))
      (testing "the loser's checkout holds t1 as origin does, so nothing it pushes later moves it"
        (is (= older (#'release/local-tag-target co2 t1)))
        (sh! co2 "jj" "git" "push" "--tracked")
        (sh! co2 "jj" "git" "push" "--deleted")
        (is (= older (origin-tag origin t1))))
      (finally (fs/delete-tree root)))))

(deftest two-releases-published-at-the-same-time-each-hold-a-tag-of-their-own
  (let [{:keys [root origin co main older]} (released-repo!)
        co2   (str (second-checkout! root origin))
        date  "2026-12-17"
        seen  (#'release/origin-tags co)
        [r1 r2] (mapv deref [(future (#'release/publish-release! co older date seen))
                             (future (#'release/publish-release! co2 main date seen))])]
    (try
      (is (every? :tag [r1 r2]) [r1 r2])
      (is (= #{"release/2026-12-17-1" "release/2026-12-17-2"} (set (map :tag [r1 r2]))))
      (is (= older (origin-tag origin (:tag r1))))
      (is (= main (origin-tag origin (:tag r2))))
      (finally (fs/delete-tree root)))))

(deftest two-releases-sharing-one-checkout-and-one-name-both-end-tagged
  (let [{:keys [root origin co main older]} (released-repo!)
        date "2026-12-17"
        t1   "release/2026-12-17-1"
        t2   "release/2026-12-17-2"]
    (try
      ;; both releases read origin's tags in the one checkout before either publishes
      (let [seen (#'release/origin-tags co)]
        (is (= {:tag t1} (#'release/publish-release! co older date seen)) "the first release takes t1")
        (is (= {:tag t2} (#'release/publish-release! co main date seen))
            "the second, finding t1 published from its own checkout, takes the next name"))
      (is (= older (origin-tag origin t1)) "origin's first tag is unmoved")
      (is (= main (origin-tag origin t2)))
      (is (= older (#'release/local-tag-target co t1)) "the checkout holds t1 as origin does")
      (finally (fs/delete-tree root)))))
