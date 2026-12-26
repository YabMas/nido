(ns nido.coordinator.source.main-test
  "The :main source watches a project's main on its remote [main-move-observed]."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.source.main :as src]
            [nido.coordinator.source.state :as sst]
            [nido.platform.project :as project]))

(defmacro with-instance
  "Run `body` with `poll!` one pass of a :main instance of project p whose remote main reads as
   @`tip`, `delivered` an atom of what it delivered, and `answer` an atom of what deliver! answers."
  [[poll! tip delivered answer] & body]
  `(let [~tip (atom "c1") ~delivered (atom []) ~answer (atom :delivered)
         states# (atom {}) clock# (atom 0)
         cfg# (with-meta {:type :main :project :p}
                {:read-tip (fn [_#] {:commit @~tip})
                 :now-ms (fn [] (swap! clock# inc))
                 :poller-opts {:manual? true}})]
     (with-redefs [sst/read-state   (fn [k#] (get @states# k#))
                   sst/write-state! (fn [k# s#] (swap! states# assoc k# s#))
                   project/get-project (fn [_#] {:directory "/c/p"})]
       (let [{~poll! :poll-now!} (src/start-instance! cfg# (fn [e#] (let [a# @~answer]
                                                                   (when (not= :failed a#) (swap! ~delivered conj e#))
                                                                   a#)))]
         ~@body))))

(deftest the-first-pass-records-the-tip-and-delivers-nothing
  (with-instance [poll! tip delivered _]
    (poll!)
    (is (empty? @delivered))
    (poll!)
    (is (empty? @delivered) "an unmoved main delivers nothing")))

(deftest a-moved-main-is-delivered-once-naming-its-commit
  (with-instance [poll! tip delivered _]
    (poll!)
    (reset! tip "c2")
    (poll!)
    (poll!)
    (is (= 1 (count @delivered)) "the cursor advanced past it")
    (let [{:keys [event-id payload]} (first @delivered)]
      (is (= {:kind "main-moved" :adapter :main :project "p" :commit "c2"} (select-keys payload [:kind :adapter :project :commit])))
      (is (int? (:observed-at payload)))
      (is (= event-id (:id payload) (str "p/c2/" (:observed-at payload))) "identified by project, commit and pass time"))
    (testing "a return to an earlier commit is a move too"
      (reset! tip "c1")
      (poll!)
      (is (= ["c2" "c1"] (map (comp :commit :payload) @delivered))))))

(deftest the-tip-is-the-commit-last-seen
  (with-instance [poll! tip delivered answer]
    (is (nil? (src/tip :p)) "none before a pass has read it")
    (poll!)
    (is (= "c1" (src/tip :p)))
    (reset! tip "c2")
    (poll!)
    (is (= "c2" (src/tip :p)))))

(deftest a-delivery-that-failed-advances-nothing-and-is-made-again
  (with-instance [poll! tip delivered answer]
    (poll!)
    (reset! tip "c2")
    (reset! answer :failed)
    (poll!)
    (is (empty? @delivered))
    (reset! answer :delivered)
    (poll!)
    (is (= ["c2"] (map (comp :commit :payload) @delivered)))
    (poll!)
    (is (= 1 (count @delivered)))))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str (str/join " " args) ": " err) {})))
    (str/trim out)))

(deftest the-tip-is-read-without-touching-the-checkout
  (let [root (fs/create-temp-dir {:prefix "main-src"})]
    (try
      (let [bare (str (fs/path root "origin.git")) seed (str (fs/path root "seed")) co (str (fs/path root "co"))]
        (sh! root "git" "init" "--bare" "-q" "-b" "main" bare)
        (sh! root "git" "init" "-q" "-b" "main" seed)
        (spit (str (fs/path seed "a")) "a")
        (sh! seed "git" "add" ".")
        (sh! seed "git" "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" "a")
        (sh! seed "git" "remote" "add" "origin" bare)
        (sh! seed "git" "push" "-q" "origin" "main")
        (sh! root "git" "clone" "-q" bare co)
        (spit (str (fs/path seed "b")) "b")
        (sh! seed "git" "add" ".")
        (sh! seed "git" "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" "b")
        (sh! seed "git" "push" "-q" "origin" "main")
        (let [moved (sh! seed "git" "rev-parse" "HEAD")
              refs  (sh! co "git" "show-ref")]
          (is (= {:commit moved} (#'src/read-tip co)) "the remote's main, newer than the checkout knows")
          (is (= refs (sh! co "git" "show-ref")) "no ref of the checkout moved")
          (sh! co "git" "remote" "set-url" "origin" "../origin.git")
          (is (= {:commit moved} (#'src/read-tip co))
              "a remote named relative to the checkout is read from the checkout, not the daemon's cwd")))
      (is (= :no-checkout (:error (#'src/read-tip nil))))
      (finally (fs/delete-tree root)))))

(deftest the-cursor-is-the-project-s-whatever-the-configuration
  (let [keys (atom #{})]
    (with-redefs [sst/read-state   (fn [_] nil)
                  sst/write-state! (fn [k _] (swap! keys conj k))
                  project/get-project (fn [_] {:directory "/c/p"})]
      (doseq [cfg [{:type :main :project :p} {:type :main :project :p :poll "30s"}]]
        ((:poll-now! (src/start-instance! (with-meta cfg {:read-tip (fn [_] {:commit "c1"})
                                                          :poller-opts {:manual? true}})
                                          (fn [_] :delivered))))))
    (is (= 1 (count @keys)) "one cursor per project")))
