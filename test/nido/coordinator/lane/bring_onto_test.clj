(ns nido.coordinator.lane.bring-onto-test
  "bring-onto! against real working copies, jj and git, in a home and registry of the test's own.
   Only who is in a session is told to it (`fleet/occupancy`), but for one test that asks the machine."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [nido.coordinator.lane.rebase :as lane]
            [nido.core.rebase :as rebase]
            [nido.platform.core :as core]
            [nido.session.change :as change]
            [nido.session.fleet :as fleet]
            [nido.session.state :as state]
            [nido.test.repos :as repos]))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str (str/join " " args) ": " err) {})))
    (str/trim out)))

(defn- build! [kind]
  (fn [root]
    (let [bare (str (fs/path root "origin.git")) wt (str (fs/path root "wt")) seed (str (fs/path root "seed"))]
      (sh! root "git" "init" "--bare" "-q" "-b" "main" bare)
      (sh! root "git" "clone" "-q" bare seed)
      (doseq [[k v] [["user.name" "t"] ["user.email" "t@t"]]] (sh! seed "git" "config" k v))
      (sh! seed "git" "checkout" "-q" "-B" "main")
      (spit (str (fs/path seed "base.txt")) "base\n")
      (sh! seed "git" "add" ".")
      (sh! seed "git" "commit" "-q" "-m" "base")
      (sh! seed "git" "push" "-q" "origin" "main")
      (if (= :jj kind)
        (do (sh! root "jj" "git" "clone" bare wt)
            (spit (str (fs/path wt "a.txt")) "a\n")
            (sh! wt "jj" "describe" "-m" "Write a")
            (sh! wt "jj" "new"))
        (do (sh! root "git" "clone" "-q" bare wt)
            (doseq [[k v] [["user.name" "t"] ["user.email" "t@t"]]] (sh! wt "git" "config" k v))
            (sh! wt "git" "checkout" "-q" "-b" "s")
            (spit (str (fs/path wt "a.txt")) "a\n")
            (sh! wt "git" "add" ".")
            (sh! wt "git" "commit" "-q" "-m" "Write a"))))))

(defn- move-main!
  "Origin's main gains a commit writing `path`; answers it."
  [root path text]
  (let [seed (str (fs/path root "seed"))]
    (spit (str (fs/path seed path)) text)
    (sh! seed "git" "add" ".")
    (sh! seed "git" "commit" "-q" "-m" (str "main writes " path))
    (sh! seed "git" "push" "-q" "origin" "main")
    (sh! seed "git" "rev-parse" "HEAD")))

(defn- tip [kind wt]
  (if (= :jj kind)
    (sh! wt "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id")
    (sh! wt "git" "rev-parse" "HEAD")))

(defn- in-repo
  "Call `f` with {:root :wt :unit :kind} over a fresh copy of a `kind` repository, in a home of its
   own, everybody out of every session but those `present` answers otherwise for."
  ([kind f] (in-repo kind (constantly :vacant) f))
  ([kind present f]
   (let [root (str (fs/canonicalize (repos/copy! [::repo kind] (build! kind))))
         home (str (fs/create-temp-dir {:prefix "bring-home"}))
         wt   (str (fs/path root "wt"))]
     (try
       (with-redefs [core/nido-root      (constantly home)
                     state/read-registry (constantly {})
                     fleet/session-homes (constantly {})
                     fleet/occupancy     present]
         (f {:root root :wt wt :kind kind
             :unit {:session {:name "s" :path wt} :base "c0" :own-pids #{}}}))
       (finally (fs/delete-tree root) (fs/delete-tree home))))))

(defn- bring! [unit commit]
  (let [o (lane/bring-onto! :nido unit commit)]
    (is (m/validate rebase/RebaseOutcome o) (pr-str o))
    o))

(defn- file [wt f] (let [p (fs/path wt f)] (when (fs/exists? p) (slurp (str p)))))

(deftest a-clean-rebase-keeps-what-is-uncommitted
  (doseq [kind [:jj :git]]
    (testing kind
      (in-repo kind
               (fn [{:keys [root wt unit]}]
                 (spit (str (fs/path wt "base.txt")) "edited\n")
                 (spit (str (fs/path wt "new.txt")) "untracked\n")
                 (let [main (move-main! root "m.txt" "m\n")]
                   (is (= {:outcome :rebased :onto main :from "c0"} (bring! unit main)))
                   (is (= ["edited\n" "untracked\n" "m\n"] (map #(file wt %) ["base.txt" "new.txt" "m.txt"])))
                   (is (:holds? (change/holds? :nido (:session unit) main)))
                   (is (= {:outcome :rebased :onto main :from "c0"} (bring! unit main)) "held already: done")))))))

(deftest a-rebase-names-the-base-it-moved-from-where-none-was-recorded
  ;; [moved-base-is-told-to-the-next-turn]: the next turn is told the commit its base was
  (doseq [kind [:jj :git]]
    (testing kind
      (in-repo kind
               (fn [{:keys [root wt unit]}]
                 (let [before (sh! (fs/path root "seed") "git" "rev-parse" "HEAD")
                       main   (move-main! root "m.txt" "m\n")]
                   (is (= {:outcome :rebased :onto main :from before}
                          (bring! (dissoc unit :base) main)))))))))

(deftest a-conflict-is-put-back-and-its-paths-named
  (doseq [kind [:jj :git]]
    (testing kind
      (in-repo kind
               (fn [{:keys [root wt unit]}]
                 (spit (str (fs/path wt "new.txt")) "untracked\n")
                 (let [before (tip kind wt)
                       main   (move-main! root "a.txt" "a, by main\n")]
                   (is (= {:outcome :conflicted :onto main :paths ["a.txt"]} (bring! unit main)))
                   (is (= before (tip kind wt)) "the arc is back")
                   (is (= ["a\n" "untracked\n"] (map #(file wt %) ["a.txt" "new.txt"])))
                   (is (nil? (:onto (change/rebase-standing :nido (:session unit)))))))))))

(deftest a-conflict-that-cannot-be-put-back-is-named
  ;; [a-conflict-not-put-back-is-named]
  (doseq [kind [:jj :git]]
    (testing kind
      (in-repo kind
               (fn [{:keys [root unit]}]
                 (let [m1  (move-main! root "a.txt" "a, by main\n")
                       cut (fn [main] (with-redefs [change/abandon-rebase! (fn [_ _] {:failed "disk full"})]
                                        (bring! unit main)))]
                   (is (= [:failed ["a.txt"]] ((juxt :outcome :paths) (cut m1))) "by the try that made it")
                   (is (= [:failed ["a.txt"]] ((juxt :outcome :paths) (cut m1))) "and by the next, which finds it")
                   (let [m2 (move-main! root "b.txt" "b\n")
                         o  (cut m2)]
                     (is (= [:failed nil] ((juxt :outcome :paths) o)) "it says nothing of a newer main")
                     (is (str/includes? (:words o) "a.txt")))
                   (is (= {:outcome :conflicted :onto m1 :paths ["a.txt"]} (bring! unit m1)))))))))

(deftest a-held-aside-conflict-whose-undo-fails-is-named
  (in-repo :git
           (fn [{:keys [root wt unit]}]
             (spit (str (fs/path wt "base.txt")) "edited\n")
             (let [main (move-main! root "a.txt" "a, by main\n")]
               (with-redefs [change/abandon-rebase* (fn [& _] (throw (ex-info "disk full" {})))]
                 (is (= [:failed ["a.txt"]] ((juxt :outcome :paths) (bring! unit main)))))))))

(deftest a-git-conflict-holding-tracked-edits-aside-is-a-conflict-put-back
  ;; [conflict-answers-conflicted]: rebase-onto! undoes it itself, so it is no failure
  (in-repo :git
           (fn [{:keys [root wt unit]}]
             (spit (str (fs/path wt "base.txt")) "edited\n")
             (let [before (tip :git wt)
                   main   (move-main! root "a.txt" "a, by main\n")]
               (is (= {:outcome :conflicted :onto main :paths ["a.txt"]} (bring! unit main)))
               (is (= before (tip :git wt)) "the arc is back")
               (is (= ["edited\n" "a\n"] (map #(file wt %) ["base.txt" "a.txt"])))))))

(deftest nothing-moves-while-somebody-may-be-there
  (doseq [kind [:jj :git] [seen own] [[:occupied #{}] [:unknown #{}] [:vacant nil]]]
    (testing [kind seen own]
      (in-repo kind (constantly seen)
               (fn [{:keys [root wt unit]}]
                 (let [before (tip kind wt)
                       main   (move-main! root "m.txt" "m\n")]
                   (is (= :occupied (:outcome (bring! (assoc unit :own-pids own) main))))
                   (is (= before (tip kind wt)))
                   (is (nil? (file wt "m.txt")))))))))

(deftest the-probe-is-told-the-session-s-home-and-services
  (let [asked (atom nil)]
    (in-repo :git (fn [q] (reset! asked q) :occupied)
             (fn [{:keys [wt unit]}]
               (with-redefs [state/read-registry (constantly {wt {:project-dir wt :repl-pid 11 :nrepl-port 7001}})]
                 (bring! (assoc unit :own-pids #{22}) "c1"))
               (is (= {:worktree wt :home (state/session-home-dir "nido" "s") :own-pids #{11 22} :nrepl-port 7001}
                      @asked))))))

(deftest a-workspace-the-rebase-would-carry-along-bars-it-while-somebody-is-in-it
  (let [there (atom nil)]
    (in-repo :jj (fn [{:keys [worktree]}] (if (= worktree @there) :occupied :vacant))
             (fn [{:keys [root wt unit]}]
               (let [other (str (fs/path root "other"))
                     _     (sh! wt "jj" "workspace" "add" "--name" "other" "-r" "@-" other)
                     tips  #(map (partial tip :jj) [wt other])
                     main  (move-main! root "m.txt" "m\n")
                     was   (tips)]
                 (reset! there other)
                 (is (= :occupied (:outcome (bring! unit main))))
                 (is (= was (tips)) "neither working copy moved")
                 (reset! there nil)
                 (is (= :rebased (:outcome (bring! unit main)))))))))

(deftest a-rebase-a-try-was-cut-off-in-is-put-back-first
  (doseq [kind [:jj :git]]
    (testing kind
      (in-repo kind
               (fn [{:keys [root wt unit]}]
                 (let [before (tip kind wt)
                       m1     (move-main! root "a.txt" "a, by main\n")]
                   ;; the try that rebased ends before it can put its conflict back
                   (with-redefs [change/abandon-rebase! (fn [_ _] {:failed "cut off"})]
                     (is (= :failed (:outcome (bring! unit m1)))))
                   (is (not= before (tip kind wt)))
                   (let [m2 (move-main! root "a.txt" "a\n")]
                     (is (= :rebased (:outcome (bring! unit m2))) "onto a main it does not conflict with")
                     (is (= "a\n" (file wt "a.txt"))))))))))

(deftest putting-back-a-cut-off-rebase-moves-no-occupied-workspace
  ;; [carried-workspace-occupied-is-not-moved]: the undo would put the workspace the cut-off try
  ;; carried along back, so it is asked after first
  (let [there (atom nil)]
    (in-repo :jj (fn [{:keys [worktree]}] (if (= worktree @there) :occupied :vacant))
             (fn [{:keys [root wt unit]}]
               (let [other (str (fs/path root "other"))
                     _     (sh! wt "jj" "workspace" "add" "--name" "other" "-r" "@-" other)
                     ;; read from the session's workspace: the other's files go stale as it is moved
                     tips  #(for [w ["@" "other@"]]
                              (sh! wt "jj" "--ignore-working-copy" "log" "--no-graph" "-r" w "-T" "commit_id"))
                     m1    (move-main! root "a.txt" "a, by main\n")]
                 (with-redefs [change/abandon-rebase! (fn [_ _] {:failed "cut off"})]
                   (is (= :failed (:outcome (bring! unit m1)))))
                 (reset! there other)
                 (let [was (tips)]
                   (is (= :occupied (:outcome (bring! unit m1))) "retried onto the same main")
                   (is (= was (tips)) "nothing was put back"))
                 (reset! there nil)
                 (is (= :conflicted (:outcome (bring! unit m1))) "once vacant, put back and tried again"))))))

(deftest putting-back-a-cut-off-rebase-moves-nothing-when-the-retry-would-carry-an-occupied-workspace
  ;; [carried-workspace-occupied-is-not-moved]: a workspace that came to stand on the arc the undo
  ;; brings back is one the rebase made again would rewrite, so it is asked after before the undo
  (let [there (atom nil)]
    (in-repo :jj (fn [{:keys [worktree]}] (if (= worktree @there) :occupied :vacant))
             (fn [{:keys [root wt unit]}]
               (let [old   (sh! wt "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id")
                     m1    (move-main! root "a.txt" "a, by main\n")]
                 (with-redefs [change/abandon-rebase! (fn [_ _] {:failed "cut off"})]
                   (is (= :failed (:outcome (bring! unit m1)))))
                 ;; after the cut-off try, another workspace comes to stand on the arc's old commit
                 (let [other (str (fs/path root "other"))
                       _     (sh! wt "jj" "workspace" "add" "--name" "other" "-r" old other)
                       tip!  #(sh! wt "jj" "--ignore-working-copy" "log" "--no-graph" "-r" "@" "-T" "commit_id")
                       was   (tip!)]
                   (reset! there other)
                   (is (= :occupied (:outcome (bring! unit m1))))
                   (is (= was (tip!)) "the cut-off rebase was not put back")
                   (reset! there nil)
                   (is (= :conflicted (:outcome (bring! unit m1))) "once vacant, put back and tried again")))))))

(deftest a-rebase-an-agent-left-is-never-put-back
  (doseq [kind [:jj :git]]
    (testing kind
      (in-repo kind
               (fn [{:keys [root wt unit]}]
                 (let [m1   (move-main! root "a.txt" "a, by main\n")
                       _    (is (= ["a.txt"] (:conflicts (change/rebase-onto! :nido (:session unit) m1))))
                       left (tip kind wt)
                       m2   (move-main! root "m.txt" "m\n")]
                   (is (= :failed (:outcome (bring! unit m1))) "on that main already, with conflicts to resolve")
                   (is (= :failed (:outcome (bring! unit m2))))
                   (is (= left (tip kind wt)) "the agent's rebase stands as it left it")))))))

(deftest what-cannot-be-made-is-answered
  (in-repo :git
           (fn [{:keys [wt unit]}]
             (let [before (tip :git wt)]
               (is (= :failed (:outcome (bring! unit "0123456789012345678901234567890123456789"))))
               (is (= :failed (:outcome (bring! (assoc-in unit [:session :path] (str wt "-gone")) "c1"))))
               (is (= before (tip :git wt)))))))

(deftest a-process-sitting-in-the-working-copy-is-somebody
  (let [dir     (str (fs/canonicalize (fs/create-temp-dir {:prefix "seat"})))
        sibling (str dir "-2")
        _       (fs/create-dirs sibling)
        sit     (fn [d] (p/process {:dir d} "sleep" "60"))
        ask     (fn [own] (fleet/occupancy {:worktree dir :own-pids own}))
        beside  (sit sibling)]
    (try
      (is (= :vacant (ask #{})) "one whose name this one's begins is another directory")
      (let [there (sit dir)]
        (try
          (is (= :occupied (ask #{})) "idle as it is")
          (is (= :vacant (ask #{(.pid ^Process (:proc there))})) "what nido itself runs is nobody")
          (finally (p/destroy there))))
      (finally (p/destroy beside) (fs/delete-tree dir) (fs/delete-tree sibling)))))

(deftest an-agent-s-rebase-onto-the-commit-a-cut-off-try-tried-is-never-put-back
  ;; [stranded-is-the-core-try-s-own]: the cut-off try's marker outlives its rebase, which the agent
  ;; abandons before making its own onto the same commit; the next try leaves the agent's standing
  (doseq [kind [:jj :git]]
    (testing kind
      (in-repo kind
               (fn [{:keys [root wt unit]}]
                 (let [m1 (move-main! root "a.txt" "a, by main\n")]
                   (with-redefs [change/abandon-rebase! (fn [_ _] {:failed "cut off"})]
                     (is (= :failed (:outcome (bring! unit m1)))))
                   (is (:restored (change/abandon-rebase! :nido (:session unit))) "the agent puts the try's back")
                   ;; an agent rebases later than the try: the same rewrite at the same instant is the
                   ;; very commit the undo abandoned, which jj refuses to create again
                   (Thread/sleep 1100)
                   (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido (:session unit) m1)) "and makes its own")
                   (let [left (tip kind wt)
                         m2   (move-main! root "m.txt" "m\n")]
                     (is (= :failed (:outcome (bring! unit m2))))
                     (is (= left (tip kind wt)) "the agent's rebase stands as it left it"))))))))
