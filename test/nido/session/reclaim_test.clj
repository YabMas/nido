(ns nido.session.reclaim-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [nido.platform.config :as config]
   [clojure.test :refer [deftest is]]
   [nido.platform.io :as io]
   [nido.platform.process :as proc]
   [nido.session.reclaim :as reclaim]
   [nido.session.state :as state]
   [nido.test.repos :as repos]))

(defn- mk-dir! [root id mtime-ms]
  (let [d (str (fs/path root id))]
    (fs/create-dirs d)
    (fs/set-last-modified-time d mtime-ms)
    d))

(deftest reclaim-orphans-respects-age-grace-and-registry
  ;; The age grace is the load-bearing safety property: a session's state dir
  ;; exists for the whole boot (PGDATA clone + app migrate) BEFORE its registry
  ;; entry is written, so a young, untracked dir may be a live boot in flight
  ;; and must NOT be deleted. Only old + untracked dirs are reclaimed.
  (let [tmp     (fs/create-temp-dir)
        now     1000000000000              ; fixed clock for the test
        hour    (* 60 60 1000)
        tracked-dir (mk-dir! tmp "tracked"      (- now (* 2 hour)))  ; old but registered
        old-orph    (mk-dir! tmp "old-orphan"   (- now (* 2 hour)))  ; old + untracked → reclaim
        young-orph  (mk-dir! tmp "young-orphan" now)]                ; untracked but mid-boot → keep
    (try
      (with-redefs [state/state-dir     (constantly (str tmp))
                    state/read-registry (constantly {"/proj" {:instance-id "tracked"}})]
        (let [{:keys [deleted]} (reclaim/reclaim-orphans! {:min-age-ms hour :now-ms now})]
          (is (= ["old-orphan"] (mapv first deleted))
              "only the old, untracked dir is reclaimed")
          (is (not (fs/exists? old-orph))   "old orphan deleted")
          (is (fs/exists? young-orph)       "young orphan (possible live boot) preserved")
          (is (fs/exists? tracked-dir)      "registered session preserved regardless of age")))
      (finally (fs/delete-tree tmp)))))

(deftest reclaim-orphans-zero-age-deletes-all-untracked
  ;; With no grace (min-age 0) every untracked dir goes; tracked stays.
  (let [tmp     (fs/create-temp-dir)
        now     1000000000000
        tracked (mk-dir! tmp "tracked" now)
        o1      (mk-dir! tmp "orphan-1" now)
        o2      (mk-dir! tmp "orphan-2" now)]
    (try
      (with-redefs [state/state-dir     (constantly (str tmp))
                    state/read-registry (constantly {"/proj" {:instance-id "tracked"}})]
        (let [{:keys [deleted]} (reclaim/reclaim-orphans! {:min-age-ms 0 :now-ms now})]
          (is (= #{"orphan-1" "orphan-2"} (set (map first deleted))))
          (is (and (not (fs/exists? o1)) (not (fs/exists? o2))) "both orphans deleted")
          (is (fs/exists? tracked) "tracked dir preserved")))
      (finally (fs/delete-tree tmp)))))

(deftest reclaim-orphans-keeps-a-dir-whose-recorded-process-still-runs
  ;; Registry absence is not proof nothing runs out of the dir. A boot killed
  ;; before it registered leaves a detached JVM whose pid only the dir records;
  ;; deleting it made the JVM invisible to nido (perf-claim, 2026-09-07..11).
  ;; A live pid keeps the dir and is reported; a dead one does not.
  (let [tmp  (fs/create-temp-dir)
        now  1000000000000
        hour (* 60 60 1000)
        pid-file-live (mk-dir! tmp "pid-file-live" (- now (* 2 hour)))
        pid-file-dead (mk-dir! tmp "pid-file-dead" (- now (* 2 hour)))
        edn-live      (mk-dir! tmp "edn-live"      (- now (* 2 hour)))]
    (try
      (spit (str (fs/path pid-file-live "repl.pid")) "4242\n")
      (spit (str (fs/path pid-file-dead "repl.pid")) "999")
      (io/write-edn! (str (fs/path edn-live "session.edn"))
                     {:service-states {:repl {:pid 5151 :port 1} :pg {:mode :shared}}})
      ;; the dirs' mtimes moved when the files landed; restore "old"
      (doseq [d [pid-file-live pid-file-dead edn-live]]
        (fs/set-last-modified-time d (- now (* 2 hour))))
      (with-redefs [state/state-dir       (constantly (str tmp))
                    state/read-registry   (constantly {})
                    proc/process-alive?   (fn [pid] (contains? #{4242 5151} pid))]
        (let [{:keys [deleted live]} (reclaim/reclaim-orphans! {:min-age-ms hour :now-ms now})]
          (is (= ["pid-file-dead"] (mapv first deleted))
              "an orphan whose recorded process is gone is still reclaimed")
          (is (= {"edn-live" #{5151} "pid-file-live" #{4242}}
                 (into {} (map (fn [[id _ pids]] [id pids])) live))
              "each kept dir is reported with the pids that kept it")
          (is (fs/exists? pid-file-live) "a pid file naming a live process keeps the dir")
          (is (fs/exists? edn-live) "so does a session.edn naming one")
          (is (not (fs/exists? pid-file-dead)))))
      (finally (fs/delete-tree tmp)))))

(deftest forced-reclaim-lists-but-keeps-a-dir-whose-process-runs
  (let [tmp  (fs/create-temp-dir)
        live (mk-dir! tmp "live" 0)
        dead (mk-dir! tmp "dead" 0)]
    (try
      (spit (str (fs/path live "repl.pid")) "4242")
      (with-redefs [state/state-dir     (constantly (str tmp))
                    state/read-registry (constantly {})
                    proc/process-alive? (fn [pid] (= 4242 pid))]
        (let [out (with-out-str (reclaim/reclaim! :force? true))]
          (is (re-find #"live .*kept: pid 4242 still running" out)
              "the listing says why the dir survives")
          (is (fs/exists? live) "a forced reclaim still spares it")
          (is (not (fs/exists? dead)))))
      (finally (fs/delete-tree tmp)))))

(deftest reclaim-keeps-a-down-session-whose-worktree-exists
  ;; A graceful down and a host boot both clear the registry entry and leave the dir; the dir of a
  ;; session whose worktree still exists is a down session's, and a :clone session was promised
  ;; its PGDATA back. Only a dir whose worktree is gone, or that names none, is reclaimed.
  (let [tmp  (fs/create-temp-dir)
        wt   (str (fs/create-dirs (fs/path tmp "wt")))
        root (str (fs/create-dirs (fs/path tmp "state")))
        ;; writing a record into a dir moves its mtime to the wall clock, so the clock here is it
        now  (+ (System/currentTimeMillis) 60000)
        down (mk-dir! root "down" now)
        gone (mk-dir! root "gone" now)
        old  (mk-dir! root "legacy" now)
        none (mk-dir! root "none" now)]
    (try
      (io/write-edn! (str (fs/path down "worktree.edn")) {:worktree wt})
      (io/write-edn! (str (fs/path gone "worktree.edn")) {:worktree (str (fs/path tmp "missing"))})
      (io/write-edn! (str (fs/path old "session.edn")) {:project-dir wt})
      (with-redefs [state/state-dir     (constantly root)
                    state/read-registry (constantly {})]
        (let [{:keys [deleted]} (reclaim/reclaim-orphans! {:min-age-ms 0 :now-ms now})]
          (is (= #{"gone" "none"} (set (map first deleted))))
          (is (fs/exists? down) "a worktree record naming an existing dir keeps it")
          (is (fs/exists? old) "a session.edn written before the record existed keeps it too")))
      (finally (fs/delete-tree tmp)))))

(deftest reclaim-keeps-a-down-session-that-ran-out-of-a-runtime-checkout
  ;; Such a runtime's :project-dir is a checkout inside its state dir, which the down deletes: the
  ;; worktrees that say the session is only down are its members'. Its isolation override and
  ;; PGDATA are in that dir, so deleting it returns the session to the shared cluster.
  (let [tmp      (fs/create-temp-dir)
        wt       (str (fs/create-dirs (fs/path tmp "wt")))
        left     (str (fs/create-dirs (fs/path tmp "left")))
        root     (str (fs/create-dirs (fs/path tmp "state")))
        now      (+ (System/currentTimeMillis) 60000)
        checkout (fn [id] (str (fs/create-dirs (fs/path root id "checkout"))))
        runtime  (fn [id members] {:project-dir (checkout id) :members members})
        down!    (fn [id]
                   (fs/delete-tree (fs/path root id "checkout"))
                   (state/delete-session! id))
        sweep!   #(set (map first (:deleted (reclaim/reclaim-orphans! {:min-age-ms 0 :now-ms now}))))]
    (try
      (with-redefs [state/state-dir     (constantly root)
                    state/read-registry (constantly {})]
        (state/write-session! "p--down" (runtime "p--down" {wt "down"}))
        (state/write-pg-mode-override! "p--down" :isolated)
        (down! "p--down")
        ;; Up since before the record named members: it names the checkout until the down.
        (state/write-session! "p--older" (runtime "p--older" {wt "older"}))
        (io/write-edn! (str (fs/path root "p--older" "worktree.edn"))
                       {:worktree (checkout "p--older")})
        (down! "p--older")
        ;; One member left while another stayed, whose worktree then went.
        (state/write-session! "p--left" (runtime "p--left" {left "left" (str (fs/path tmp "gone")) "gone"}))
        (state/update-session! "p--left" #(update % :members dissoc left))
        (down! "p--left")
        (state/write-session! "p--gone" (runtime "p--gone" {(str (fs/path tmp "gone")) "gone"}))
        (down! "p--gone")
        (is (= #{"p--gone"} (sweep!)) "only the one no existing worktree was ever on")
        (is (= {:mode :isolated} (state/read-pg-mode-override "p--down"))
            "its next start is still isolated"))
      (finally (fs/delete-tree tmp)))))

(defn- sh! [dir & args]
  (let [r (apply p/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str (str/join " " args) ": " (:err r)) {})))
    (:out r)))

(defn- build-colocated-repo!
  "At `root`: a colocated jj repo `repo` with one commit, and workspaces `kept` and `lost` beside
   it, `lost` holding a file nobody committed."
  [root]
  (let [repo (str (fs/path root "repo"))
        lost (str (fs/path root "lost"))]
    (sh! root "jj" "git" "init" "--colocate" "repo")
    (spit (str (fs/path repo "a.txt")) "a\n")
    (sh! repo "jj" "commit" "-m" "base")
    (sh! repo "jj" "workspace" "add" "--name" "kept" (str (fs/path root "kept")))
    (sh! repo "jj" "workspace" "add" "--name" "lost" lost)
    (spit (str (fs/path lost "written.txt")) "work nobody committed\n")
    (sh! lost "jj" "status")))

(defn- colocated-repo!
  "A copy of the namespace's one starting repo (`build-colocated-repo!`): a colocated jj repo at
   <root>/repo with one commit, and workspaces `kept` and `lost` beside it, `lost` holding a file
   nobody committed. Answers {:root :repo :kept :lost}; the caller removes `root`."
  []
  (let [root (repos/copy! ::colocated-repo build-colocated-repo!)]
    {:root root
     :repo (str (fs/path root "repo"))
     :kept (str (fs/path root "kept"))
     :lost (str (fs/path root "lost"))}))

(defn- workspace-names [repo]
  (set (str/split-lines (sh! repo "jj" "workspace" "list" "-T" "name ++ \"\\n\""))))

(deftest a-workspace-whose-directory-is-gone-is-forgotten
  ;; Reclaim deletes a runtime checkout with its state dir, destroy skips the forget for a
  ;; worktree already gone, and an agent's scratchpad workspace has no owner in nido: each
  ;; leaves a registration every later jj operation carries.
  (let [{:keys [root repo kept lost]} (colocated-repo!)]
    (try
      (fs/delete-tree lost)
      (is (= ["lost"] (reclaim/forget-dangling-workspaces! repo)))
      (is (= #{"default" "kept"} (workspace-names repo)))
      (is (fs/exists? kept) "a workspace whose directory exists is left alone")
      (is (= 1 (count (str/split-lines
                       (sh! repo "jj" "log" "--no-graph" "-r"
                            "heads(all()) ~ ::(default@ | kept@)" "-T" "commit_id ++ \"\\n\""))))
          "the lost workspace's non-empty working-copy commit survives as a head")
      (is (not (str/includes? (sh! repo "git" "worktree" "list" "--porcelain") "prunable"))
          "the git worktree backing it is pruned too")
      (is (= [] (reclaim/forget-dangling-workspaces! repo)) "a second sweep finds nothing")
      (finally (fs/delete-tree root)))))

(deftest a-git-worktree-is-pruned-from-a-workspace-without-a-git-dir-of-its-own
  ;; A registered project can be a non-colocated workspace of a colocated repo: it has no .git,
  ;; and the git worktree behind a lost workspace is the repo's to prune all the same.
  (let [{:keys [root repo lost]} (colocated-repo!)
        home (str (fs/path root "home"))]
    (try
      (sh! repo "jj" "workspace" "add" "--no-colocate" "--name" "home" home)
      (is (not (fs/exists? (fs/path home ".git"))))
      (fs/delete-tree lost)
      (is (= ["lost"] (reclaim/forget-dangling-workspaces! home)))
      (is (not (str/includes? (sh! repo "git" "worktree" "list" "--porcelain") "prunable"))
          "the git worktree backing it is pruned")
      (finally (fs/delete-tree root)))))

(deftest a-git-worktree-left-by-a-forget-elsewhere-is-pruned
  ;; A forget made outside the sweep leaves nothing for it to forget, and the git worktree behind
  ;; the workspace is pruned all the same.
  (let [{:keys [root repo lost]} (colocated-repo!)]
    (try
      (fs/delete-tree lost)
      (sh! repo "jj" "workspace" "forget" "lost")
      (is (str/includes? (sh! repo "git" "worktree" "list" "--porcelain") "prunable"))
      (is (= [] (reclaim/forget-dangling-workspaces! repo)))
      (is (not (str/includes? (sh! repo "git" "worktree" "list" "--porcelain") "prunable")))
      (finally (fs/delete-tree root)))))

(deftest a-repo-jj-will-not-read-answers-nil
  (let [root (str (fs/create-temp-dir {:prefix "nido-reclaim"}))]
    (try
      (is (nil? (reclaim/forget-dangling-workspaces! root)))
      (finally (fs/delete-tree root)))))

(deftest every-registered-jj-project-is-swept
  (let [{:keys [root repo lost]} (colocated-repo!)
        plain (str (fs/path root "plain"))]
    (try
      (fs/create-dirs plain)
      (fs/delete-tree lost)
      (with-redefs [config/read-projects (constantly {"jjproj"  {:directory repo}
                                                      "plain"   {:directory plain}
                                                      "nodir"   {}})]
        (is (= {"jjproj" ["lost"]} (reclaim/forget-dangling-everywhere!))
            "a project that is not a jj repo, or names no directory, is not swept"))
      (finally (fs/delete-tree root)))))
