(ns tasks.nido-release-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.jj :as jj]
            [nido.platform.lock :as lock]
            [nido.platform.verdict :as verdict]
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
  "Fill `root` with a checkout `co` of `origin.git`, whose main holds two commits, and a second
   checkout `co2` of it, as a second release would run in."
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
    (sh! co "jj" "git" "push" "-b" "main")
    (sh! root "jj" "git" "clone" origin (str (fs/path root "co2")))))

(defn- released-repo!
  "A test's own copy of a checkout of an origin whose main holds two commits, built once a process:
   {:root :origin :co :main :older}."
  []
  (let [root (repos/copy! ::repo build-repo!)
        co   (str (fs/path root "co"))]
    {:root root :origin (str (fs/path root "origin.git")) :co co :co2 (str (fs/path root "co2"))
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

;; The checkout's own tags have no part in publishing: a release the checkout cannot make a local
;; tag for still leaves origin holding its tag.
(deftest a-release-needs-no-tag-of-the-checkouts-own
  (let [{:keys [root origin co main older]} (released-repo!)
        tag "release/2026-12-17-1"
        jj! jj/jj!]
    (try
      (sh! co "jj" "tag" "set" tag "-r" older)
      (with-redefs [jj/jj! (fn [d & args]
                             (if (and (some #{"tag"} args) (some #{"set" "delete"} args))
                               {:exit 1 :out "" :err "no local tag can be made"}
                               (apply jj! d args)))]
        (is (= {:tag tag} (#'release/publish-release! co main "2026-12-17" {}))))
      (is (= main (sh! origin "git" "rev-parse" (str "refs/tags/" tag))))
      (finally (fs/delete-tree root)))))

;; another release takes the name, on this commit or another, after this one's last read of origin
(deftest a-push-never-moves-a-tag-and-tells-one-it-created-from-one-already-there
  (let [{:keys [root origin co main older]} (released-repo!)
        tag "release/2026-12-17-1"]
    (try
      (is (= {:created? true} (#'release/push-tag! co tag older)))
      (is (= {:created? false} (#'release/push-tag! co tag older)) "origin held it there already")
      (let [{:keys [created? why]} (#'release/push-tag! co tag main)]
        (is (false? created?))
        (is (not (str/blank? why))))
      (is (= older (sh! origin "git" "rev-parse" (str "refs/tags/" tag))) "origin's tag is unmoved")
      (finally (fs/delete-tree root)))))

(deftest a-release-tag-origin-did-not-take-is-not-kept-locally
  (let [{:keys [root co main]} (released-repo!)
        tag "release/2026-12-17-1"]
    (try
      (sh! co "jj" "tag" "set" tag "-r" main)
      ;; origin refuses the push, and is read again
      (let [{:keys [failed]} (with-redefs [release/push-tag! (constantly {:created? false :why "origin refused the push"})]
                               (#'release/publish-tag! co tag main))]
        (is (str/includes? (str failed) (str "origin does not hold " tag)) failed))
      (testing "the local tag is deleted again, so a later release does not find it in the way"
        (is (str/blank? (local-tag co tag))))
      (finally (fs/delete-tree root)))))

(declare origin-release-tags)

(defn- origin-tag
  "The commit origin's own repository names by tag `tag`, read from origin, not from a checkout."
  [origin tag]
  (let [{:keys [out]} (process/shell {:dir origin :out :string :err :string :continue true}
                                     "git" "rev-parse" "--verify" "--quiet" (str "refs/tags/" tag "^{commit}"))]
    (not-empty (str/trim (str out)))))

(deftest two-releases-racing-for-one-name-both-end-tagged-and-the-first-tag-stays
  (let [{:keys [root origin co co2 main older]} (released-repo!)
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
  (let [{:keys [root origin co co2 main older]} (released-repo!)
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

;; another release publishes the same commit under the name this one is about to take, between
;; this release's own check and its push: origin holds the name on the commit, not by this push
(deftest a-commit-another-release-published-meanwhile-under-the-same-name-is-refused
  (let [{:keys [root co co2 main]} (released-repo!)
        tag "release/2026-12-17-1"]
    (try
      (is (= {} (#'release/publish-tag! co2 tag main)) "the other release publishes it")
      (is (= {:released-as tag} (#'release/publish-tag! co tag main))
          "this one, which read origin's tags before that, is told the commit is released already")
      (finally (fs/delete-tree root)))))

(deftest a-commit-already-released-under-another-name-is-not-tagged-again
  (let [{:keys [root origin co co2 main]} (released-repo!)
        date "2026-12-17"
        seen (#'release/origin-tags co)]
    (try
      (is (= {:tag "release/2026-12-17-1"} (#'release/publish-release! co2 main date seen)))
      (is (= {:released-as "release/2026-12-17-1"} (#'release/publish-release! co main date seen)))
      (is (= ["release/2026-12-17-1"] (origin-release-tags origin)) "no second tag names it")
      (finally (fs/delete-tree root)))))

;; ── a whole release, in a checkout of the test's own ─────────────────────────

(defn- run-release
  "Run a whole release of `rev` from checkout `co` as the mothership, with locks kept under
   `locks`, the verdict `verdict-of` answers and whatever `redefs` replaces besides:
   {:exit :out :err :fetched}, where :fetched counts the fetches of origin it made."
  [co locks verdict-of rev]
  (let [out (java.io.StringWriter.) err (java.io.StringWriter.) fetched (atom 0)
        fetch jj/fetch-origin!]
    (with-redefs [lock/locks-dir                 (constantly (fs/path locks))
                  release/not-the-mothership     (constantly nil)
                  release/nido-checkout          (constantly {:dir co})
                  release/verify-child!          (constantly 0)
                  verdict/verdict-of             verdict-of
                  jj/fetch-origin!               (fn [& args] (swap! fetched inc) (apply fetch args))]
      (let [exit (binding [*out* out *err* err] (#'release/release* rev))]
        {:exit exit :out (str out) :err (str err) :fetched @fetched}))))

(def ^:private green (constantly {:verdict :green}))

(defn- origin-release-tags
  "The release tags origin's own repository holds, read from origin."
  [origin]
  (remove str/blank? (str/split-lines (sh! origin "git" "tag" "-l" "release/*"))))

(defn- hold-lock!
  "Start another process that takes the release lock file `path` as a release does — through the
   release's own take — and keeps it: its babashka process, once the lock holds its pid."
  [path]
  (let [script (str "(require 'tasks.nido-release)"
                    "(when-not (#'tasks.nido-release/try-lock! " (pr-str (str path)) ") (System/exit 3))"
                    "(Thread/sleep 60000)")
        p      (process/process ["bb" "--config" (str (fs/absolutize "bb.edn")) "-e" script])
        pid    (.pid ^java.lang.Process (:proc p))
        until  (+ (System/currentTimeMillis) 60000)]
    (loop []
      (cond
        (= pid (:pid (#'release/lock-holder path))) p
        (> (System/currentTimeMillis) until) (throw (ex-info "the other process never took the lock" {}))
        :else (do (Thread/sleep 100) (recur))))))

(deftest a-release-while-another-holds-the-checkout-is-refused-and-touches-nothing
  (let [{:keys [root origin co main]} (released-repo!)
        locks  (str (fs/path root "locks"))
        path   (with-redefs [lock/locks-dir (constantly (fs/path locks))] (#'release/checkout-lock co))
        _      (fs/create-dirs locks)
        other  (hold-lock! path)
        pid    (.pid ^java.lang.Process (:proc other))]
    (try
      (let [{:keys [exit err fetched]} (run-release co locks green nil)]
        (is (= 2 exit))
        (is (str/includes? err "another release is running") err)
        (is (str/includes? err (str "pid " pid)) "it names the release that holds the lock")
        (is (zero? fetched) "it fetched nothing")
        (is (empty? (origin-release-tags origin)) "it published nothing"))
      (testing "once the other release has ended — killed, its lock let go with it — a release runs"
        (.destroyForcibly ^java.lang.Process (:proc other))
        @other
        (let [{:keys [exit out]} (run-release co locks green nil)]
          (is (zero? exit) out)
          (is (= [main] (vals (#'release/origin-tags co))))))
      (finally (.destroyForcibly ^java.lang.Process (:proc other)) (fs/delete-tree root)))))

(deftest a-release-leaves-the-checkout-unlocked-however-it-ends
  (let [{:keys [root co]} (released-repo!)
        locks (str (fs/path root "locks"))
        path  (with-redefs [lock/locks-dir (constantly (fs/path locks))] (#'release/checkout-lock co))
        free? #(when-let [ch (#'release/try-lock! path)] (#'release/unlock! path ch) true)]
    (try
      (is (= 2 (:exit (run-release co locks (constantly nil) nil))) "refused: no verdict")
      (is (free?))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                            (run-release co locks (fn [_] (throw (ex-info "boom" {}))) nil))
          "a throw, which `release` turns into a failure")
      (is (free?))
      (finally (fs/delete-tree root)))))

(deftest every-home-locks-the-one-same-file-for-a-checkout
  (let [{:keys [root co]} (released-repo!)]
    (try
      (let [a (with-redefs [lock/locks-dir (constantly (fs/path root "home-a" "locks"))] (#'release/checkout-lock co))
            b (with-redefs [lock/locks-dir (constantly (fs/path root "home-b" "locks"))] (#'release/checkout-lock co))]
        (is (= (str a) (str b)) "two homes registering the checkout lock the same file")
        (is (str/starts-with? (str a) (str (fs/canonicalize co))) "the lock lives with the checkout"))
      (finally (fs/delete-tree root)))))

(deftest a-release-refused-names-the-holder-even-once-it-has-let-go
  (let [{:keys [root co]} (released-repo!)
        path  (#'release/checkout-lock co)
        other (hold-lock! path)
        pid   (.pid ^java.lang.Process (:proc other))]
    (try
      (.destroyForcibly ^java.lang.Process (:proc other))
      @other
      (is (= pid (:pid (#'release/lock-holder path)))
          "what the holder wrote stays once it has let go, so a release it refused can still name it")
      (finally (.destroyForcibly ^java.lang.Process (:proc other)) (fs/delete-tree root)))))

(deftest a-release-that-finds-no-free-name-fails-loudly-and-tags-nothing
  (let [{:keys [root origin co main older]} (released-repo!)
        locks (str (fs/path root "locks"))]
    (try
      ;; every name it tries, another release has just published, on another commit
      (with-redefs [release/publish-tag! (fn [_ _ _] {:taken older})]
        (let [{:keys [exit err]} (run-release co locks green nil)]
          (is (= 1 exit))
          (is (str/includes? err "no free release tag name could be found") err)
          (is (str/includes? err "10 names tried") err)))
      (is (not-any? #{main} (vals (#'release/origin-tags co))) "the green commit stays untagged")
      (is (empty? (origin-release-tags origin)))
      (finally (fs/delete-tree root)))))

;; Two releases of one commit from two checkouts, either side of midnight: each takes a name of its
;; own date, so neither push collides, and each checked origin's tags before the other pushed.
(defn- publish-meanwhile
  "A push-tag! that, the first time it pushes from `dir`, first has `other` run — another release
   publishing between this one's checks and its push."
  [dir other]
  (let [push! @#'release/push-tag!
        once  (atom false)]
    (fn [d tag commit]
      (when (and (= (str d) (str dir)) (compare-and-set! once false true))
        (other))
      (push! d tag commit))))

(deftest a-commit-released-under-another-date-at-the-same-time-is-refused-and-keeps-both-tags
  (let [{:keys [root origin co co2 main]} (released-repo!)
        other "release/2026-12-17-1"
        mine  "release/2026-12-18-1"]
    (try
      (let [seen (#'release/origin-tags co)
            r    (with-redefs [release/push-tag! (publish-meanwhile co #(is (= {} (#'release/publish-tag! co2 other main))))]
                   (#'release/publish-release! co main "2026-12-18" seen))]
        (is (= {:released-as other :kept mine} r)))
      (is (= [other mine] (origin-release-tags origin)) "no published tag is deleted")
      (is (= main (origin-tag origin other)))
      (is (= main (origin-tag origin mine)))
      (finally (fs/delete-tree root)))))

(deftest a-whole-release-that-finds-its-commit-released-at-the-same-time-says-which-tag
  (let [{:keys [root origin co co2 main]} (released-repo!)
        locks (str (fs/path root "locks"))
        other "release/2000-01-01-1"]
    (try
      (with-redefs [release/push-tag! (publish-meanwhile co #(#'release/publish-tag! co2 other main))]
        (let [{:keys [exit err]} (run-release co locks green nil)]
          (is (= 2 exit))
          (is (str/includes? err (str "released meanwhile as " other)) err)
          (is (str/includes? err "both tags stay") err)))
      (is (= 2 (count (origin-release-tags origin))) "neither published tag is deleted")
      (finally (fs/delete-tree root)))))

(deftest a-release-whose-fetch-of-origin-fails-after-its-push-fails
  (let [{:keys [root co main]} (released-repo!)
        fetch jj/fetch-origin!
        calls (atom 0)]
    (try
      (with-redefs [jj/fetch-origin! (fn [& args]
                                       (if (> (swap! calls inc) 1)
                                         {:exit 1 :out "" :err "no route to origin"}
                                         (apply fetch args)))]
        (let [r (#'release/publish-release! co main "2026-12-18" (#'release/origin-tags co))]
          (is (:failed r) (pr-str r))
          (is (str/includes? (:failed r) "could not be fetched") (pr-str r))))
      (finally (fs/delete-tree root)))))

(deftest a-release-whose-fetch-of-origin-fails-before-its-push-pushes-nothing
  (let [{:keys [root origin co main]} (released-repo!)]
    (try
      (with-redefs [jj/fetch-origin! (constantly {:exit 1 :out "" :err "no route to origin"})]
        (let [r (#'release/publish-release! co main "2026-12-18" {})]
          (is (str/includes? (str (:failed r)) "could not be fetched") (pr-str r))))
      (is (empty? (origin-release-tags origin)))
      (finally (fs/delete-tree root)))))
