(ns tasks.nido-test-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [tasks.nido-test :as nido-test]))

(def ^:private real-home
  (str (fs/path (System/getProperty "user.home") ".nido")))

(deftest this-suite-runs-in-the-home-made-for-it
  ;; The claim the runner exists for, checked from inside the run it governs.
  (is (= (System/getenv "NIDO_TEST_HOME") (core/nido-home)))
  (is (not= (str (fs/canonicalize real-home)) (str (fs/canonicalize (core/nido-home)))))
  (is (= #{"brian" "nido"} (set (keys (config/read-projects))))
      "the registry the tests see is the fixture's, not the machine's")
  (is (fs/starts-with? (fs/canonicalize (System/getenv "CODEX_HOME"))
                       (fs/canonicalize (core/nido-home)))
      "the legacy session registry is read from inside the test home")
  (is (fs/starts-with? (fs/canonicalize (fs/create-temp-dir))
                       (fs/canonicalize (core/nido-home)))
      "a temp home a test makes for itself is inside the run's, and removed with it"))

(deftest home-refusal
  (let [tmp (fs/create-temp-dir)
        home (str tmp)]
    (try
      (testing "a home bb nido:test did not make is refused, even when named as the run's"
        (is (re-find #"was not made by bb nido:test" (nido-test/home-refusal home home))))
      (testing "the marked home made for the run is accepted"
        (spit (str (fs/path tmp ".nido-test-home")) "")
        (is (nil? (nido-test/home-refusal home home))))
      (testing "no home was made — the suite was not started through bb nido:test"
        (is (re-find #"no test home" (nido-test/home-refusal nil home))))
      (testing "a blank expected home is no home made"
        (is (re-find #"no test home" (nido-test/home-refusal "" home)))
        (is (re-find #"no test home" (nido-test/home-refusal "  " home))))
      (testing "NIDO_HOME was pointed somewhere other than the home made for the run"
        (is (re-find #"is not the one made" (nido-test/home-refusal home real-home)))
        (let [other (fs/create-temp-dir)]
          (try
            (spit (str (fs/path other ".nido-test-home")) "")
            (is (re-find #"is not the one made" (nido-test/home-refusal home (str other)))
                "another marked home is still not the one made for this run")
            (finally (fs/delete-tree other)))))
      (testing "the real home is refused by name, marker or not"
        (is (re-find #"is the real one" (nido-test/home-refusal real-home real-home))))
      (testing "the marked home is accepted named through a symlink on either side"
        (let [link (str (fs/path (fs/create-temp-dir) "link"))]
          (try
            (fs/create-sym-link link home)
            (is (nil? (nido-test/home-refusal link home)))
            (is (nil? (nido-test/home-refusal home link)))
            (finally (fs/delete-tree (fs/parent link))))))
      (when (and (fs/exists? "/private/tmp")
                 (= "/private/tmp" (str (fs/canonicalize "/tmp"))))
        (testing "the marked home is accepted named through /tmp while NIDO_HOME names it through /private/tmp"
          ;; made in this child's temp dir, which bb nido:test names through /tmp — inside its home
          (let [made        (fs/create-temp-dir {:prefix "nido-test-refusal-"})
                via-tmp     (str made)
                via-private (str "/private" via-tmp)]
            (try
              (is (.startsWith via-tmp "/tmp/") "the temp dir is named through /tmp")
              (is (= (str (fs/canonicalize via-tmp)) (str (fs/canonicalize via-private)))
                  "both names are the one directory")
              (is (not= via-tmp via-private))
              (is (re-find #"was not made by bb nido:test" (nido-test/home-refusal via-tmp via-private))
                  "unmarked, it is refused under either name")
              (spit (str (fs/path made ".nido-test-home")) "")
              (is (nil? (nido-test/home-refusal via-tmp via-private)))
              (is (nil? (nido-test/home-refusal via-private via-tmp)))
              (finally (fs/delete-tree made))))))
      (finally (fs/delete-tree tmp)))))

(deftest shard-plan-is-longest-first
  (let [plan nido-test/shard-plan
        every-once? (fn [nses shards] (= (sort (map str nses)) (sort (map str (apply concat shards)))))]
    (testing "heaviest first, each onto the lightest shard so far, ties to the lowest-numbered"
      (is (= '[[a d] [b c]]
             (plan '[a b c d] '{a 10 b 8 c 5 d 2} 2))
          "a(10)→0, b(8)→1, c(5)→1 (8<10), d(2)→0 (10<13)"))
    (testing "ties in weight are broken by name, ties in total by the lowest-numbered shard"
      (is (= '[[x] [y] [z]] (plan '[z y x] '{x 5 y 5 z 5} 3))))
    (testing "no recorded time: every namespace weighs 1, placed in name order round the shards"
      (is (= '[[a c e] [b d]] (plan '[e d c b a] {} 2))))
    (testing "a namespace with no recorded time weighs the median of the others'"
      ;; recorded 2, 6, 100 → median 6: n weighs 6, ties with c by weight and goes after it by name
      (is (= '[[big] [c n s]] (plan '[big c s n] '{big 100 c 6 s 2} 2))))
    (testing "no more shards than namespaces, and none empty"
      (let [p (plan '[a b] {} 5)]
        (is (= 2 (count p)))
        (is (every? seq p)))
      (is (= [] (plan [] {} 4)) "no namespace, no shard")
      (is (every? seq (plan '[a b c] '{a 0 b 0 c 0} 3)) "a recorded 0 still weighs something"))
    (testing "every namespace in exactly one shard, and the same arguments give the same plan"
      (let [nses    (mapv #(symbol (str "ns-" %)) (range 40))
            timings (into {} (map (fn [n] [n (mod (hash (str n)) 97)])) (take 30 nses))
            p       (plan nses timings 7)]
        (is (= 7 (count p)))
        (is (every? seq p))
        (is (every-once? nses p))
        (is (= p (plan nses timings 7)))
        (is (= p (plan (reverse nses) timings 7)) "the order the namespaces arrive in does not matter")))))

(deftest a-named-set-narrows-the-suite
  (let [narrow    #'tasks.nido-test/narrow
        named-set #'tasks.nido-test/named-set
        nses      '[a.x-test a.y-test b.z-test]]
    (is (= '[a.x-test b.z-test] (narrow nses nil (named-set {:namespaces '[a.x-test b.z-test]})))
        "only the named namespaces")
    (is (= '[a.x-test] (narrow nses "a." (named-set {:namespaces '[a.x-test b.z-test]})))
        "a prefix and a set narrow together")
    (is (= [] (vec (narrow nses nil (named-set {:namespaces []}))))
        "an empty set names nothing, which is not the same as naming no set")
    (is (= nses (vec (narrow nses nil (named-set {})))) "no set runs everything")))
