(ns nido.platform.runtime-release-target-test
  "What a clutch's release follows, read in a real origin store (`nido.platform.runtime`): main for
   the mothership, the newest release tag — which main holds — for every other clutch, never main."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.runtime :as runtime]))

(defn- call [argv opts]
  (let [r @(p/process argv {:out :string :err :string :in "" :dir (:dir opts)})]
    (select-keys r [:exit :out :err])))

(defn- sh! [& args]
  (let [{:keys [exit out err]} (call (vec args) {})]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(defn- store!
  "An origin store holding main (base, c1, c2), a commit off main, and `tags` {name index-or-:off}."
  [tags]
  (let [root (str (fs/create-temp-dir {:prefix "release-target"}))
        seed (str root "/seed") store (str root "/origin.git")
        commit! #(sh! "git" "-C" seed "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "--allow-empty" "-m" %)]
    (sh! "git" "init" "-q" "-b" "main" seed)
    (doseq [m ["base" "c1" "c2"]] (commit! m))
    (let [main (str/split-lines (sh! "git" "-C" seed "rev-list" "--reverse" "main"))]
      (sh! "git" "-C" seed "checkout" "-q" "-b" "side")
      (commit! "off")
      (let [off (sh! "git" "-C" seed "rev-parse" "HEAD")]
        (doseq [[t i] tags] (sh! "git" "-C" seed "tag" t (if (= :off i) off (nth main i))))
        (sh! "git" "init" "-q" "--bare" store)
        (sh! "git" "--git-dir" store "fetch" "-q" seed "+refs/heads/main:refs/heads/main" "+refs/tags/*:refs/tags/*")
        {:store store :main main :off off}))))

(defn- in-store [{:keys [store]} f] (with-redefs [runtime/origin-store store] (f)))

(deftest the-mothership-follows-main-every-other-clutch-the-newest-release
  (is (false? (runtime/follows-releases? [:clutch {:mothership? true}])))
  (is (false? (runtime/follows-releases? [:legacy "/h"])))
  (is (true? (runtime/follows-releases? [:clutch {:mothership? false}])))
  (is (true? (runtime/follows-releases? [:refused {:why "x"}])) "never main by default")
  (let [{:keys [main] :as s} (store! {"release/2026-12-09-9" 1 "release/2026-12-09-10" 2 "release/2026-12-08-30" 0
                                      "v2" 2 "release/x" 1})]
    (in-store s
      (fn []
        (is (= ["release/2026-12-08-30" "release/2026-12-09-9" "release/2026-12-09-10"] (runtime/release-tags call))
            "by date, then n; a name that is no release tag is none")
        (is (= {:target "main@origin" :commit (last main)} (runtime/release-target call false)))
        (is (= {:target "release/2026-12-09-10" :commit (nth main 2)} (runtime/release-target call true)))
        (is (= "release/2026-12-09-10" (runtime/tag-naming call (nth main 2))))
        (is (nil? (runtime/tag-naming call "0000000000000000000000000000000000000000")))))))

(deftest a-follower-with-no-release-or-one-off-main-upgrades-onto-nothing
  (testing "no release tag"
    (let [s (store! {})]
      (in-store s #(is (re-find #"no release tag" (:refused (runtime/release-target call true)))))))
  (testing "the only release names a commit main does not hold"
    (let [s (store! {"release/2026-12-10-1" :off})]
      (in-store s #(is (re-find #"no release tag origin holds names a commit nido's main holds" (:refused (runtime/release-target call true))))))))

(deftest a-tag-that-could-not-be-read-is-not-passed-over-for-an-older-release
  (let [s    (store! {"release/2026-12-09-1" 1 "release/2026-12-10-1" 2})
        deaf (fn [part] (fn [argv opts] (if (some #(str/includes? (str %) part) argv) {:timed-out true} (call argv opts))))]
    (in-store s
      (fn []
        (doseq [part ["refs/tags/release/2026-12-10-1" "for-each-ref"]]
          (let [r (runtime/release-target (deaf part) true "2026-12-21")]
            (is (nil? (:target r)) part)
            (is (re-find #"did not answer within its deadline" (str (:refused r))) part)))))))

(deftest a-pushed-tag-off-main-or-from-the-future-is-passed-over-never-followed-nor-freezing
  ;; core N5 (round 6): any holder of the clutch's GitHub token can push a release/* name
  (let [{:keys [main] :as s} (store! {"release/2026-12-09-1" 1 "release/2026-12-10-1" :off
                                      "release/9999-12-31-1" 0})]
    (in-store s
      (fn []
        (is (= {:target "release/2026-12-09-1" :commit (nth main 1)} (runtime/release-target call true "2026-12-21"))
            "the newest tag main holds, dated no later than today")
        (is (re-find #"dated after 2026-12-01" (str (:refused (runtime/release-target call true "2026-12-01"))))
            "every tag in the future: nothing to follow")))))
