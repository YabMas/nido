(ns nido.session.reclaim-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [nido.platform.config :as config]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.lock :as lock]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.reclaim :as reclaim]
   [nido.session.state :as state]
   [nido.test.containers :as containers]
   [nido.test.repos :as repos]))

(defn- mk-dir! [root id mtime-ms]
  (let [d (str (fs/path root id))]
    (fs/create-dirs d)
    (fs/set-last-modified-time d mtime-ms)
    d))

(deftest reclaim-orphans-respects-age-grace-and-registry
  ;; The age grace is the load-bearing safety property: a session's state dir
  ;; exists for the whole boot (services provisioned + app migrate) BEFORE its registry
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

(deftest reclaim-keeps-a-down-session-whose-worktree-exists
  ;; A graceful down and a host boot both clear the registry entry and leave the dir; the dir of a
  ;; session whose worktree still exists is a down session's. Only a dir whose worktree is gone,
  ;; or that names none, is reclaimed.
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
  ;; worktrees that say the session is only down are its members'.
  (let [tmp      (fs/create-temp-dir)
        wt       (str (fs/create-dirs (fs/path tmp "wt")))
        left     (str (fs/create-dirs (fs/path tmp "left")))
        root     (str (fs/create-dirs (fs/path tmp "state")))
        now      (+ (System/currentTimeMillis) 60000)
        checkout (fn [id] (str (fs/create-dirs (fs/path root id "checkout"))))
        runtime  (fn [id members] {:project-dir (checkout id) :members members})
        down!    (fn [id]
                   (fs/delete-tree (fs/path root id "checkout"))
                   (fs/delete (state/session-state-file id)))
        sweep!   #(set (map first (:deleted (reclaim/reclaim-orphans! {:min-age-ms 0 :now-ms now}))))]
    (try
      (with-redefs [state/state-dir     (constantly root)
                    state/read-registry (constantly {})]
        (state/write-session! "p--down" (runtime "p--down" {wt "down"}))
        (down! "p--down")
        ;; One member left while another stayed, whose worktree then went.
        (state/write-session! "p--left" (runtime "p--left" {left "left" (str (fs/path tmp "gone")) "gone"}))
        (state/write-session! "p--left" (runtime "p--left" {(str (fs/path tmp "gone")) "gone"}))
        (down! "p--left")
        (state/write-session! "p--gone" (runtime "p--gone" {(str (fs/path tmp "gone")) "gone"}))
        (down! "p--gone")
        (is (= #{"p--gone"} (sweep!)) "only the one no existing worktree was ever on"))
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

(deftest a-workspace-that-cannot-be-looked-for-is-not-forgotten
  (let [{:keys [root repo lost]} (colocated-repo!)
        vol (str (fs/path root "vol")) away (str (fs/path vol "away")) off (str (fs/path root "off"))]
    (try
      (fs/create-dirs vol)
      (sh! repo "jj" "workspace" "add" "--name" "away" away)
      (fs/move vol off)
      (fs/delete-tree lost)
      (with-redefs [core/nido-home (constantly (str (fs/path root "home")))]
        (is (= ["lost"] (reclaim/forget-dangling-workspaces! repo)) "only the one known to be gone"))
      (fs/move off vol)
      (is (= #{"default" "kept" "away"} (workspace-names repo)))
      (sh! away "jj" "status")
      (sh! away "git" "status")
      (is (not (str/includes? (sh! repo "git" "worktree" "list" "--porcelain") "/lost")))
      (finally (fs/delete-tree root)))))

(deftest a-workspace-below-what-cannot-be-read-is-kept-and-said
  (let [{:keys [root repo]} (colocated-repo!)
        shut (str (fs/path root "shut"))
        mode #(fs/set-posix-file-permissions shut %)]
    (try
      (fs/create-dirs shut)
      (sh! repo "jj" "workspace" "add" "--name" "away" (str (fs/path shut "away")))
      (mode "---------")
      (let [said (java.io.StringWriter.)]
        (is (= [] (binding [*out* said *err* said] (reclaim/forget-dangling-workspaces! repo))))
        (is (re-find #"keeps the workspaces away " (str said))))
      (is (contains? (workspace-names repo) "away"))
      (finally (mode "rwx------") (fs/delete-tree root)))))

(deftest a-workspace-deleted-with-the-directory-it-lay-in-is-forgotten-where-that-was-nidos
  (let [{:keys [root repo]} (colocated-repo!)
        home (str (fs/path root "home")) tree (str (fs/path home "runs" "r1" "tree"))
        else (str (fs/path root "else" "tree")) said (atom [])]
    (try
      (doseq [[n d] [["tree" tree] ["else" else]]]
        (fs/create-dirs (fs/parent d))
        (sh! repo "jj" "workspace" "add" "--name" n d)
        (fs/delete-tree (fs/parent d)))
      (with-redefs [core/nido-home (constantly home) core/log-step #(swap! said conj %)]
        (is (= ["tree"] (reclaim/forget-dangling-workspaces! repo)))
        (is (not (str/includes? (sh! repo "git" "worktree" "list" "--porcelain") "/r1/tree")))
        (is (some #(str/includes? % "keeps the workspaces else —") @said) (pr-str @said)))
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

(deftest an-orphans-container-goes-with-its-anonymous-volumes-alone
  (let [tmp (fs/create-temp-dir) now 1000000000000 d (mk-dir! tmp "brian--x" now) calls (atom [])]
    (spit (str (fs/path d "session.edn")) (pr-str {:project-name "brian" :name "x"}))
    (fs/set-last-modified-time d now)
    (try
      (with-redefs [state/state-dir     (constantly (str tmp))
                    state/read-registry (constantly {})
                    nido.session.declared/release! (fn [& _] [])
                    nido.platform.launch/call! (fn [argv _] (swap! calls conj argv)
                                                 {:exit 0 :out (if (containers/whose? argv) "i1\tlegacy\tsession\tbrian/x\t" "")})]
        (reclaim/reclaim-orphans! {:min-age-ms 0 :now-ms now}))
      ;; -v takes what has no name; a named volume goes only by a volume rm
      (is (= [["rm" "-f" "-v"]] (map #(take 3 (rest %)) (filter #(#{"rm" "volume"} (second %)) @calls))))
      (finally (fs/delete-tree tmp)))))

(deftest an-orphan-whose-container-the-runtime-did-not-remove-is-kept
  ;; r4-sessions I6: from the cli, which reaches no runtime, `docker rm` always failed and the dir
  ;; naming the still-running container was deleted anyway, so nothing named it for removal again.
  (let [tmp  (fs/create-temp-dir)
        now  1000000000000
        d    (mk-dir! tmp "brian--x" now)
        rms  (atom [])]
    (spit (str (fs/path d "session.edn")) (pr-str {:project-name "brian" :name "x"}))
    (fs/set-last-modified-time d now)   ; the spit moved it: past the (zero) grace again
    (try
      (with-redefs [state/state-dir     (constantly (str tmp))
                    state/read-registry (constantly {})
                    nido.session.declared/release! (fn [& _] [])
                    nido.platform.launch/call! (fn [argv _] (when (= "rm" (second argv)) (swap! rms conj argv))
                                                 (if (containers/whose? argv)
                                                   {:exit 0 :out "i1\tlegacy\tsession\tbrian/x\t"}
                                                   {:exit 1 :err "Cannot connect to the Docker daemon"}))]
        (is (= [] (:deleted (reclaim/reclaim-orphans! {:min-age-ms 0 :now-ms now}))))
        (is (fs/exists? d) "the dir that names the container is kept for a reclaim that reaches the runtime")
        (is (= [["docker" "rm" "-f" "-v" "i1"]] @rms) "by its id"))
      (with-redefs [state/state-dir     (constantly (str tmp))
                    state/read-registry (constantly {})
                    nido.platform.launch/call! (fn [_ _] {:exit 1 :err "Cannot connect to the Docker daemon"})]
        (is (= [] (:deleted (reclaim/reclaim-orphans! {:min-age-ms 0 :now-ms now}))) "nor where whose it is could not be read"))
      (with-redefs [state/state-dir     (constantly (str tmp))
                    state/read-registry (constantly {})
                    nido.session.declared/release! (fn [& _] [])
                    nido.platform.launch/call! (fn [_ _] {:exit 1 :err "Error: No such container: nido-legacy-brian-x"})]
        (is (= ["brian--x"] (mapv first (:deleted (reclaim/reclaim-orphans! {:min-age-ms 0 :now-ms now}))))
            "a container already gone is no reason to keep it"))
      (finally (fs/delete-tree tmp)))))

(defn- reclaimed
  "What a sweep of state dir `id`, recording a session p/`name` with a copy of pg in the worktrees
   `wts`, deletes, and the releases it makes: {:deleted :released}. `f` runs before it."
  [wts f]
  (let [tmp (fs/create-temp-dir) released (atom [])
        d   (mk-dir! tmp "p--s" 1000)]
    (try
      (spit (str (fs/path d "session.edn")) (pr-str {:project-name "p" :name "s"}))
      (spit (str (fs/path d "worktree.edn")) (pr-str {:worktrees wts}))
      (spit (str (fs/path d "provisioned-pg")) (pr-str {:state :done :container "nido-legacy-p-pg" :release [["drop"]]}))
      (f d)
      (with-redefs [state/state-dir     (constantly (str tmp))
                    state/read-registry (constantly {})
                    nido.session.declared/release! (fn [_ _ _ session _] (swap! released conj session) [])
                    nido.platform.launch/call! (fn [_ _] {:exit 1 :err "Error: No such container: x"})]
        {:deleted (mapv first (:deleted (reclaim/reclaim-orphans! {:min-age-ms 0}))) :released @released})
      (finally (fs/delete-tree tmp)))))

(deftest a-session-whose-worktree-could-not-be-looked-for-keeps-its-database
  (let [root (str (fs/create-temp-dir)) wts (str (fs/path root "p-worktrees")) wt (str (fs/path wts "s"))
        kept {:deleted [] :released []}
        perm #(fs/set-posix-file-permissions % %2)]
    (try
      (fs/create-dirs wt)
      (doseq [[what dir p] [["an ancestor denies search" root "rw-------"]
                            ["the directory it lies in denies search" wts "rw-------"]
                            ["that directory denies reading" wts "---------"]]]
        (testing what
          (perm dir p)
          (try (is (= kept (reclaimed [wt] identity))) (finally (perm dir "rwx------")))))
      (testing "the volume it lies on is not there"
        (is (= kept (reclaimed [(str root "/not-mounted/p-worktrees/s")] identity))))
      (testing "the record naming it does not read"
        (is (= kept (reclaimed [wt] #(spit (str (fs/path % "worktree.edn")) "{:worktrees [\"")))))
      (testing "whose copies it records does not read"
        (fs/create-dirs (fs/path root "gone-from"))
        (is (= kept (reclaimed [(str root "/gone-from/s")] #(spit (str (fs/path % "session.edn")) "{}")))))
      (testing "looked for, and not there"
        (fs/delete-tree wt)
        (is (= {:deleted ["p--s"] :released ["s"]} (reclaimed [wt] identity))))
      (finally (fs/delete-tree root)))))

(deftest a-state-dir-kept-for-a-worktree-that-cannot-be-looked-for-is-said
  (let [root (str (fs/create-temp-dir)) said (atom [])
        sweep (fn [wts] (reset! said []) (with-redefs [core/log-step #(swap! said conj %)] (reclaimed wts identity)))]
    (try
      (is (= [] (:deleted (sweep [(str root "/not-mounted/s")]))))
      (is (some #(and (str/includes? % "p--s kept") (str/includes? % (str root "/not-mounted is not there"))) @said) (pr-str @said))
      (sweep [root (str root "/not-mounted/s")])
      (is (= [] @said) "a session that is only down is kept without a word")
      (testing "by the reclaim a person runs, too"
        (let [tmp (fs/create-temp-dir)]
          (try
            (spit (str (fs/path (mk-dir! tmp "p--s" 1000) "worktree.edn")) (pr-str {:worktrees [(str root "/not-mounted/s")]}))
            (is (str/includes? (with-out-str (with-redefs [state/state-dir (constantly (str tmp)) state/read-registry (constantly {})
                                                           core/log-step println]
                                               (reclaim/reclaim!)))
                               "p--s kept"))
            (finally (fs/delete-tree tmp)))))
      (finally (fs/delete-tree root)))))

(defn- two-orphans
  "What `sweep`, over the state dirs of sessions p/a and p/b, whose worktrees are gone, leaves of
   them. `releasing` is called with a session's name as its copies are released, and with its worktree."
  [sweep releasing]
  (let [tmp (fs/create-temp-dir) wts (str (fs/create-dirs (fs/path tmp "wts"))) root (str (fs/path tmp "state"))]
    (try
      (doseq [n ["a" "b"] :let [d (mk-dir! root (str "p--" n) 1000)]]
        (spit (str (fs/path d "session.edn")) (pr-str {:project-name "p" :name n :project-dir (str wts "/" n)})))
      (with-redefs [state/state-dir     (constantly root)
                    state/read-registry (constantly {})
                    nido.session.declared/release! (fn [_ _ _ session _] (releasing session wts) [])
                    nido.platform.launch/call! (fn [_ _] {:exit 1 :err "Error: No such container: x"})]
        (with-out-str (sweep))
        (set (map (comp str fs/file-name) (fs/list-dir root))))
      (finally (fs/delete-tree tmp)))))

(def ^:private sweeps {"the sweep" #(reclaim/reclaim-orphans! {:min-age-ms 0}) "the reclaim" #(reclaim/reclaim! :force? true)})

(deftest a-session-brought-up-again-while-others-are-reclaimed-keeps-what-it-has
  (doseq [[what sweep] sweeps]
    (testing what
      (let [released (atom [])]
        (is (= #{"p--b"} (two-orphans sweep (fn [n wts] (swap! released conj n) (fs/create-dirs (fs/path wts "b"))))))
        (is (= ["a"] @released))))))

(deftest a-state-dir-that-names-a-live-session-is-kept-whatever-its-own-id
  (doseq [[what sweep] sweeps]
    (testing what
      (let [released (atom [])
            sweep #(with-redefs [state/read-registry (constantly {"/w" {:instance-id "p--other" :project-name "p" :session-name "b"}})] (sweep))]
        (is (= #{"p--b"} (two-orphans sweep (fn [n _] (swap! released conj n)))))
        (is (= ["a"] @released))))))

(deftest an-orphan-is-reclaimed-under-its-sessions-lock
  (doseq [[what sweep] sweeps]
    (testing what
      (testing "one whose session a verb of this process is at work on is kept"
        (let [held (promise) done (promise)
              verb (future (lifecycle/holding-session! "p--b" :up #(do (deliver held true) @done)))]
          @held
          (is (= #{"p--b"} (try (two-orphans sweep (fn [& _])) (finally (deliver done true) @verb))))))
      (testing "or one of another process"
        (let [other (p/process ["sleep" "60"]) f (#'lock/lock-path (str "session-" (state/file-safe "p--b")))]
          (try
            (fs/create-dirs (fs/parent f))
            (spit (str f) (pr-str {:pid (.pid ^Process (:proc other)) :label "up p--b"}))
            (is (= #{"p--b"} (two-orphans sweep (fn [& _]))))
            (finally (p/destroy other) (fs/delete-if-exists f)))))
      (testing "and no verb of it begins meanwhile"
        (let [refused (atom 0)]
          (is (= #{} (two-orphans sweep (fn [n _] @(future (try (lifecycle/holding-session! (str "p--" n) :up (fn []))
                                                                (catch Exception _ (swap! refused inc))))))))
          (is (= 2 @refused)))))))
