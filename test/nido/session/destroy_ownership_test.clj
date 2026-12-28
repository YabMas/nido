(ns nido.session.destroy-ownership-test
  "A destroy removes only the session's own worktree. Run through the provision verb's :want
   destroyed — the path the core takes — against temp dirs laid out as a project's source checkout
   and its worktrees dir; nothing here touches a real path."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core]
   [nido.platform.jj :as pjj]
   [nido.session.agent-guidance :as agent-guidance]
   [nido.session.container]
   [nido.session.service-job]
   [nido.session.engine :as engine]
   [nido.session.launcher :as launcher]
   [nido.platform.vcs-guard :as vcs-guard]
            [nido.session.lifecycle :as lifecycle]
   [nido.session.links :as links]
   [nido.session.state :as state]
   [nido.test.repos :as repos]
   [tasks.nido-session-provision :as provision]))

(defn- jj! [dir & args]
  (apply p/shell {:dir (str dir) :out :string :err :string} "jj" "--quiet" args))

(defn- build-layout!
  "Into `root`: a project `proj` — a colocated jj checkout, `.jj/repo` and `.git` both
   directories, holding unpushed work — and its default worktrees dir beside it."
  [root]
  (let [proj (fs/path root "proj")]
    (fs/create-dirs proj)
    (fs/create-dirs (fs/path root "proj-worktrees"))
    (jj! proj "git" "init" "--colocate")
    (spit (str (fs/path proj "precious.txt")) "unpushed work")))

(defn- with-layout
  "Call `(f {:root :proj :wts :touched})` with a copy of the namespace's one layout
   (`build-layout!`) at a temp dir of the test's own, nido's home and engine pointed at it, and
   `touched` collecting every down the destroy committed and every container it stopped and removed."
  [f]
  (let [root    (fs/path (repos/copy! ::layout build-layout!))
        proj    (fs/path root "proj")
        wts     (fs/path root "proj-worktrees")
        touched (atom [])]
    (try
      (with-redefs [nido.platform.core/nido-home          (constantly (str (fs/path root "home")))
                    nido.platform.core/log-step           (constantly nil)
                    lifecycle/resolve-project             (constantly ["proj" {:directory (str proj)}])
                    engine/read-session-edn               (constantly nil)
                    engine/read-profile-for-session       (constantly nil)
                    nido.session.service-job/commit-down! (fn [& a] (swap! touched conj [:down a]) {:answer :committed})
                    nido.session.container/end-chats!     (fn [& _] {:gone 0})
                    nido.session.container/down!          (fn [& a] (swap! touched conj [:stop a]) {:container "c" :did :stopped})
                    nido.session.container/destroy!       (fn [& a] (swap! touched conj [:destroy a]) {:container "c"})]
        (f {:root root :proj proj :wts wts :touched touched}))
      (finally (fs/delete-tree root)))))

(defn- destroy-through-verb!
  "Run the provision verb's :want destroyed for `session`, with :path and any `more` arguments when
   given; its result map."
  [session path & more]
  (let [out (atom nil)]
    (with-redefs [provision/result! (fn [m code] (reset! out (assoc m ::exit code)))]
      (apply provision/provision (cond-> (into [":project" "proj" ":want" "destroyed" session] more)
                                   path (into [":path" (str path)]))))
    @out))

(defn- destroy-forced!
  "Destroy `session` at `path` with :force, which only a person's verb passes; a result map as
   `destroy-through-verb!`'s."
  [session path]
  (try (lifecycle/destroy! session {:project "proj" :path (str path) :force true})
       {:destroyed true ::exit 0}
       (catch clojure.lang.ExceptionInfo e {:error (ex-message e) :reason (:reason (ex-data e)) ::exit 1})))

(defn- refused-and-kept? [{:keys [touched]} res dir]
  (and (= :not-owned (:refused res))
       (= 1 (::exit res))
       (empty? @touched)
       (fs/exists? dir)))

(deftest a-destroy-never-removes-the-source-checkout
  (with-layout
    (fn [{:keys [proj] :as l}]
      (testing ":path the project directory itself — the 2026-11-26 loss"
        (let [res (destroy-through-verb! "proj" proj)]
          (is (refused-and-kept? l res proj) (pr-str res))
          (is (= (str proj) (:path res)) "the refusal names the directory it kept")
          (is (fs/directory? (fs/path proj ".jj" "repo")))
          (is (= "unpushed work" (slurp (str (fs/path proj "precious.txt")))))))
      (testing "a session named after the project, its default path the checkout's sibling, is not fooled"
        (is (refused-and-kept? l (destroy-through-verb! "s" proj) proj))))))

(deftest a-destroy-never-removes-a-repository-or-anything-outside-the-worktrees-dir
  (with-layout
    (fn [{:keys [root wts] :as l}]
      (testing "a directory holding a .jj/repo directory, at the session's own worktree-path"
        (let [d (fs/path wts "s1")]
          (fs/create-dirs (fs/path d ".jj" "repo"))
          (is (refused-and-kept? l (destroy-through-verb! "s1" nil) d))))
      (testing "a directory holding a .git directory, at the session's own worktree-path"
        (let [d (fs/path wts "s2")]
          (fs/create-dirs (fs/path d ".git"))
          (is (refused-and-kept? l (destroy-through-verb! "s2" nil) d))))
      (testing "a path outside the worktrees dir"
        (let [d (fs/path root "elsewhere" "s3")]
          (fs/create-dirs d)
          (spit (str (fs/path d "f")) "x")
          (is (refused-and-kept? l (destroy-through-verb! "s3" d) d))
          (is (fs/exists? (fs/path d "f")))))
      (testing "another session's worktree under the same worktrees dir"
        (let [d (fs/path wts "other")]
          (fs/create-dirs d)
          (is (refused-and-kept? l (destroy-through-verb! "mine" d) d))))
      (testing "the worktrees dir itself"
        (is (refused-and-kept? l (destroy-through-verb! "s4" wts) wts))))))

(deftest a-destroy-still-removes-the-sessions-own-jj-workspace
  (with-layout
    (fn [{:keys [proj wts touched]}]
      (doseq [n ["plain" "feat/slashed"]]
        (testing (str "session " n)
          (let [wt (fs/path wts n)]
            (fs/create-dirs (fs/parent wt))
            (jj! proj "workspace" "add" "--name" n (str wt))
            (is (fs/regular-file? (fs/path wt ".jj" "repo")) "a workspace's .jj/repo is a pointer file")
            (reset! touched [])
            (let [res (destroy-through-verb! n wt)]
              (is (= {:destroyed true ::exit 0} res))
              (is (= [:down :stop :destroy] (map first @touched)) "the session was stopped, then removed")
              (is (not (fs/exists? wt)) "its worktree is gone")
              (is (fs/exists? (fs/path proj ".jj" "repo")) "the source checkout is not")))))
      (testing "a destroy with no :path takes the session's own worktree-path"
        (let [wt (fs/path wts "nopath")]
          (jj! proj "workspace" "add" "--name" "nopath" (str wt))
          (is (= {:destroyed true ::exit 0} (destroy-through-verb! "nopath" nil)))
          (is (not (fs/exists? wt))))))))

(deftest a-destroy-removes-a-symlink-worktree-and-never-its-target
  (with-layout
    (fn [{:keys [proj wts]}]
      (let [wt (fs/path wts "linked")]
        (fs/create-sym-link wt proj)
        (with-redefs [engine/read-profile-for-session (constantly {:worktree {:strategy :symlink}})]
          (is (= {:destroyed true ::exit 0} (destroy-through-verb! "linked" wt))))
        (is (not (fs/exists? wt {:nofollow-links true})) "the link is gone")
        (is (fs/directory? (fs/path proj ".jj" "repo")) "its target, a source checkout, is not")))))

(deftest a-destroy-removes-a-symlink-worktree-whose-target-is-gone
  (with-layout
    (fn [{:keys [root wts touched]}]
      (doseq [profile [{:worktree {:strategy :symlink}} nil]]
        (testing (str "with the profile kept as " (pr-str profile))
          (let [wt (fs/path wts "dangling")]
            (fs/create-sym-link wt (fs/path root "gone"))
            (reset! touched [])
            (with-redefs [engine/read-profile-for-session (constantly profile)]
              (is (= {:destroyed true ::exit 0} (destroy-through-verb! "dangling" wt))))
            (is (= [:down :stop :destroy] (map first @touched)) "the session was stopped, then removed")
            (is (not (fs/exists? wt {:nofollow-links true})) "the link is gone")))))))

(deftest a-destroy-leaves-a-linked-checkouts-work-alone-when-the-profile-is-lost
  (with-layout
    (fn [{:keys [proj wts]}]
      (let [wt     (fs/path wts "unprofiled")
            commit #(:out (jj! proj "log" "--no-graph" "-r" "@" "-T" "commit_id"))
            before (commit)]
        (fs/create-sym-link wt proj)
        (is (= {:destroyed true ::exit 0} (destroy-through-verb! "unprofiled" wt)))
        (is (not (fs/exists? wt {:nofollow-links true})) "the link is gone")
        (is (= before (commit)) "the source checkout is on the commit it was on")
        (is (= "unpushed work" (slurp (str (fs/path proj "precious.txt")))))))))

(deftest recreating-a-poisoned-worktree-that-is-not-the-sessions-own-is-refused
  (with-layout
    (fn [{:keys [proj touched]}]
      (let [removed (atom [])]
        (with-redefs [lifecycle/jj-worktree-poisoned?               (constantly true)
                      lifecycle/remove-jj-workspace!               (fn [& a] (swap! removed conj a))]
          (is (= :not-owned
                 (try (lifecycle/up! "proj" {:project "proj" :path (str proj)}) nil
                      (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))
        (is (empty? @removed) "nothing was forgotten or removed")
        (is (empty? @touched))
        (is (fs/directory? (fs/path proj ".jj" "repo")))))))

(deftest a-destroy-judges-the-path-it-removes-not-a-lexical-reading-of-it
  (with-layout
    (fn [{:keys [root wts] :as l}]
      (testing "a symlink before `..`: /wt/link/../s is beside link's target, not /wt/s"
        (let [outside (fs/path root "outside")
              victim  (fs/path outside "s")]
          (fs/create-dirs (fs/path outside "subdir"))
          (fs/create-dirs victim)
          (spit (str (fs/path victim "f")) "x")
          (fs/create-sym-link (fs/path wts "link") (fs/path outside "subdir"))
          (is (refused-and-kept? l (destroy-through-verb! "s" (str wts "/link/../s")) victim))
          (is (fs/exists? (fs/path victim "f"))))))))

(defn- git! [dir & args]
  (:out (apply p/shell {:dir (str dir) :out :string :err :string}
               "git" "-c" "user.name=t" "-c" "user.email=t@example.com" args)))

(defn- on-disk!
  "Give session `n` whose worktree is `wt` everything a session has on disk beside it — its state,
   the record of a copy of a service in it, its links, profile, MCP config and home — and answer
   the paths."
  [n wt]
  (let [state (state/instance-state-dir (:instance-id (#'lifecycle/with-context n {:project "proj" :path (str wt)})))
        files [(fs/path state "provisioned-pg") (state/session-profile-path "proj" n)
               (launcher/session-mcp-path "proj" n) (links/links-path (state/session-key "proj" n))
               (fs/path (state/session-home-dir "proj" n) "CLAUDE.md")]]
    (doseq [f files]
      (fs/create-dirs (fs/parent f))
      (spit (str f) "{}"))
    files))

(defn- left?
  "Whether result `res` says worktree `wt` stayed, of a session stopped and nothing else removed."
  [touched res wt files]
  (and (= 1 (::exit res))
       (str/includes? (:error res) (str "its worktree " wt " was not removed"))
       (not (:destroyed res))
       (not-any? #{:destroy} (map first @touched))
       (every? fs/exists? files)))

(defn- repo-reading
  "What a destroy must leave as it was in the source repository: every commit, each bookmark's
   target, the source checkout's own commit and its files."
  [proj]
  (let [out #(:out (apply jj! proj "--ignore-working-copy" %&))]
    {:commits   (set (re-seq #"[0-9a-f]{40}" (out "log" "--no-graph" "-r" "all()" "-T" "commit_id ++ \"\\n\"")))
     :bookmarks (out "bookmark" "list" "--all" "-T" "name ++ \" \" ++ if(conflict, \"CONFLICT\", normal_target.commit_id()) ++ \"\\n\"")
     :source    (out "log" "--no-graph" "-r" "default@" "-T" "commit_id")
     :files     (into {} (for [f (fs/list-dir proj) :when (fs/regular-file? f)] [(str (fs/file-name f)) (slurp (str f))]))}))

(deftest a-destroyed-jj-workspaces-uncommitted-work-stays-in-a-commit-of-its-own
  (with-layout
    (fn [{:keys [proj wts]}]
      (let [add!  (fn [n]
                    (let [wt (fs/path wts n)]
                      (jj! proj "workspace" "add" "--name" n (str wt))
                      (spit (str (fs/path wt "mine.txt")) n)
                      (jj! wt "describe" "-m" n)
                      ;; a bookmark on the workspace's commit, and another session's commit on top
                      (jj! wt "bookmark" "create" (str "b-" n) "-r" "@")
                      (jj! proj "--ignore-working-copy" "new" "--no-edit" "-m" (str "on " n) (str "b-" n))
                      wt))
            ;; moves the commit workspace `n` is on onto another tree, from the source checkout: one
            ;; moved with its tree unchanged leaves the workspace fresh
            stale! (fn [n wt]
                     (jj! proj "--ignore-working-copy" "rebase" "-s" (str "b-" n) "-d" "default@")
                     (is (thrown-with-msg? Exception #"stale" (jj! wt "status")) "jj calls it stale"))
            show  (fn [c f] (:out (jj! proj "--ignore-working-copy" "file" "show" "-r" c (str "root:" f))))
            ;; destroys it; the one commit that added, everything else held as it was
            kept! (fn [n wt]
                    (let [before (repo-reading proj)]
                      (is (= {:destroyed true ::exit 0} (destroy-through-verb! n wt ":for-ws" "proj/ws-1")))
                      (is (not (fs/exists? wt)))
                      (let [after (repo-reading proj)]
                        (is (= (dissoc before :commits) (dissoc after :commits))
                            "no bookmark moved, the source checkout as it was")
                        (is (every? (:commits after) (:commits before)) "no commit rewritten")
                        (remove (:commits before) (:commits after)))))]
        ;; the source checkout holds work of its own jj has not seen
        (jj! proj "describe" "-m" "the source's own")
        (spit (str (fs/path proj "precious.txt")) "changed since")
        (testing "a new file, a changed one, and one over jj's own size limit"
          (let [wt (add! "fresh")]
            (spit (str (fs/path wt "new.txt")) "only here")
            (spit (str (fs/path wt "mine.txt")) "changed")
            (spit (str (fs/path wt "big.txt")) (apply str (repeat (* 2 1024 1024) "x")))
            (let [[c & more] (kept! "fresh" wt)]
              (is (and c (nil? more)))
              (testing "is found by its session, and says the workstream and the day"
                (is (= [c (str "Uncommitted work of session fresh, kept when it was destroyed\n\n"
                               "Session: fresh\nWorkstream: proj/ws-1\nDestroyed: " (java.time.LocalDate/now))]
                       (str/split (str/trim (:out (jj! proj "--ignore-working-copy" "log" "--no-graph"
                                                       "-r" "description(substring:\"Uncommitted work of session fresh,\")"
                                                       "-T" "commit_id ++ \"|\" ++ description")))
                                  #"\|"))))
              (is (= ["only here" "changed"] [(show c "new.txt") (show c "mine.txt")]))
              (is (= (* 2 1024 1024) (count (show c "big.txt")))))))
        (testing "a workspace holding nothing uncommitted leaves no commit behind"
          (is (empty? (kept! "clean" (add! "clean")))))
        (testing "a stale one, its commit moved onto another tree from elsewhere"
          (let [wt  (add! "stale")
                _   (spit (str (fs/path wt "new.txt")) "written before it went stale")
                _   (stale! "stale" wt)
                new (kept! "stale" wt)]
            (is (some #(= "written before it went stale" %)
                      (keep #(try (show % "new.txt") (catch Exception _ nil)) new)))))
        (testing "a stale one where the project's jj config has jj update stale workspaces itself"
          (let [wt (add! "auto")
                _  (spit (str (fs/path wt "new.txt")) "written before it went stale")
                _  (stale! "auto" wt)
                jj pjj/jj!]
            (with-redefs [pjj/jj! (fn [dir & args]
                                    (apply jj dir "--config" "snapshot.auto-update-stale=true" args))]
              (kept! "auto" wt))
            (is (= "written before it went stale"
                   (show "description(substring:\"Uncommitted work of session auto,\")" "new.txt")))))
        (testing "a session that came up on a workstream's runtime while the destroy waited for its lock"
          (let [wt     (add! "late")
                on     (atom nil)
                locked @#'lifecycle/with-verb-lock]
            (spit (str (fs/path wt "new.txt")) "late")
            (with-redefs [engine/runtime-key-of       (fn [_] @on)
                          lifecycle/with-verb-lock (fn [lock k verb f & more]
                                                     (apply locked lock k verb #(do (reset! on "proj/ws-late") (f)) more))]
              (is (= {:destroyed true ::exit 0} (destroy-through-verb! "late" wt))))
            (is (str/includes? (:out (jj! proj "--ignore-working-copy" "log" "--no-graph" "-T" "description"
                                          "-r" "description(substring:\"Uncommitted work of session late,\")"))
                               "Workstream: proj/ws-late"))))
        (doseq [stale? [false true]]
          (testing (str "a sparse one, its files outside the patterns included" (when stale? ", gone stale"))
            (let [n  (if stale? "sparse-stale" "sparse")
                  wt (add! n)]
              (fs/create-dirs (fs/path wt "in"))
              (spit (str (fs/path wt "in" "f.txt")) "in")
              (jj! wt "sparse" "set" "--clear" "--add" "in")
              (is (not (fs/exists? (fs/path wt "mine.txt"))) "left out of the checkout")
              (fs/create-dirs (fs/path wt "out"))
              (spit (str (fs/path wt "out" "new.txt")) "outside")
              (spit (str (fs/path wt "mine.txt")) "written over one left out")
              (when stale? (stale! n wt))
              (let [new (kept! n wt)]
                (is (some #(= ["outside" "written over one left out" "in"] %)
                          (keep #(try [(show % "out/new.txt") (show % "mine.txt") (show % "in/f.txt")]
                                      (catch Exception _ nil))
                                new)))))))
        (testing "a sparse one holding nothing uncommitted leaves no commit behind"
          (let [wt (add! "sparse-clean")]
            (jj! wt "sparse" "set" "--clear" "--add" "in")
            (is (empty? (kept! "sparse-clean" wt)))))
        (testing "one jj cannot snapshot is refused and kept"
          (let [wt (add! "broken")]
            (spit (str (fs/path wt "new.txt")) "kept")
            (with-redefs [lifecycle/set-aside! (constantly {:problem "jj could not snapshot it: x"})]
              (let [res (destroy-through-verb! "broken" wt)]
                (is (= [:uncommitted-work (str wt) 1] ((juxt :refused :path ::exit) res)) (pr-str res))))
            (is (= "kept" (slurp (str (fs/path wt "new.txt")))))))))))

(deftest a-destroy-refuses-a-jj-workspace-holding-a-repository-jj-looks-past
  (with-layout
    (fn [{:keys [proj wts touched]}]
      (let [wt   (fs/path wts "nested")
            repo (fn [& at] (let [d (apply fs/path wt at)]
                              (fs/create-dirs d)
                              (p/shell {:dir (str d) :out :string :err :string} "git" "init" "-q")
                              (spit (str (fs/path d "f.txt")) "in no commit")))
            f    (fs/path wt "deep" "sub" "f.txt")]
        (jj! proj "workspace" "add" "--name" "nested" (str wt))
        (spit (str (fs/path wt ".gitignore")) "ignored/\n")
        (spit (str (fs/path wt "mine.txt")) "mine")
        (repo "deep" "sub")
        (repo "ignored" "lib")
        (is (not (str/includes? (:out (jj! wt "file" "list")) "sub")) "jj says nothing of it")
        (let [res (destroy-through-verb! "nested" wt)]
          (is (= [:uncommitted-work (str wt) 1] ((juxt :refused :path ::exit) res)) (pr-str res))
          (is (str/includes? (str res) "deep/sub"))
          (is (not (str/includes? (str res) "ignored/lib")) "one the project ignores is no work")
          (is (= "in no commit" (slurp (str f))))
          (is (not-any? #{:destroy} (map first @touched)))
          (is (not (lifecycle/removal-begun? "nested" {:project "proj"})) "no removal began"))
        (testing "moved out, the destroy goes through"
          (fs/delete-tree (fs/path wt "deep"))
          (is (= {:destroyed true ::exit 0} (destroy-through-verb! "nested" wt)))
          (is (not (fs/exists? wt))))
        (testing "one told to force removes it, and still keeps what jj does take"
          (let [wt (fs/path wts "forced")]
            (jj! proj "workspace" "add" "--name" "forced" (str wt))
            (spit (str (fs/path wt "mine.txt")) "mine")
            (fs/create-dirs (fs/path wt "sub" ".git"))
            (is (= {:destroyed true ::exit 0} (destroy-forced! "forced" wt)))
            (is (not (fs/exists? wt)))
            (is (str/includes? (:out (jj! proj "--ignore-working-copy" "log" "--no-graph" "-r" "all()" "-T" "description"))
                               "Uncommitted work of session forced,"))))))))

(deftest a-destroy-refuses-a-git-worktree-holding-uncommitted-work
  (with-layout
    (fn [{:keys [root wts touched]}]
      (let [src  (fs/path root "gitsrc")
            wt   (fs/path wts "g")
            add! (fn [] (git! src "worktree" "add" "--force" "-B" "g" (str wt)))]
        (fs/create-dirs src)
        (git! src "init")
        (spit (str (fs/path src "a.txt")) "a")
        (spit (str (fs/path src ".gitignore")) "ignored.txt\n")
        (git! src "add" ".")
        (git! src "commit" "-m" "a")
        (with-redefs [lifecycle/resolve-project (constantly ["proj" {:directory (str src) :worktrees-dir (str wts)}])]
          (doseq [[what file] [["a new file" "new.txt"] ["a changed one" "a.txt"]]]
            (testing what
              (add!)
              (spit (str (fs/path wt file)) "work")
              (reset! touched [])
              (let [res (destroy-through-verb! "g" wt)]
                (is (= [:uncommitted-work (str wt) 1] ((juxt :refused :path ::exit) res)) (pr-str res))
                (is (re-find (re-pattern file) (:error res)) "it says what is uncommitted")
                (is (str/ends-with? (:error res) "Commit or discard it, or destroy with :force true."))
                (is (= (str/replace (:error res) ", or destroy with :force true." ".") (:why-kept res))
                    "the reason it gives apart names no forced removal [refusal-reason-names-no-forced-removal]"))
              (is (= [:down :stop] (map first @touched)) "the session is stopped all the same, and nothing of it removed")
              (is (= "work" (slurp (str (fs/path wt file)))))
              (testing "and removed when forced"
                (lifecycle/destroy! "g" {:project "proj" :path (str wt) :force true})
                (is (not (fs/exists? wt))))))
          (doseq [flags [["--assume-unchanged"] ["--skip-worktree"] ["--assume-unchanged" "--skip-worktree"]]]
            (testing (str "a changed file marked " (str/join " and " flags) ", which git status does not report")
              (add!)
              (doseq [flag flags] (git! wt "update-index" flag "a.txt"))
              (let [marks #(git! wt "ls-files" "-v")
                    held  (marks)]
                (spit (str (fs/path wt "a.txt")) "work")
                (is (str/blank? (git! wt "status" "--porcelain")))
                (let [res (destroy-through-verb! "g" wt)]
                  (is (= [:uncommitted-work (str wt) 1] ((juxt :refused :path ::exit) res)) (pr-str res))
                  (is (re-find #"a\.txt" (:error res))))
                (is (= "work" (slurp (str (fs/path wt "a.txt")))))
                (is (= held (marks)) "its index is as it was"))
              (lifecycle/destroy! "g" {:project "proj" :path (str wt) :force true})))
          (testing "a deleted file marked --skip-worktree, no sparse checkout leaving it out"
            (add!)
            (git! wt "update-index" "--skip-worktree" "a.txt")
            (fs/delete (fs/path wt "a.txt"))
            (is (str/blank? (git! wt "status" "--porcelain")))
            (let [res (destroy-through-verb! "g" wt)]
              (is (= [:uncommitted-work (str wt) 1] ((juxt :refused :path ::exit) res)) (pr-str res))
              (is (re-find #"a\.txt" (:error res))))
            (lifecycle/destroy! "g" {:project "proj" :path (str wt) :force true}))
          (testing "a repository nested in it, which git does not look into where the clutch's credentials are"
            (add!)
            (let [sub (fs/path wt "sub")]
              (fs/create-dirs sub)
              (git! sub "init")
              (spit (str (fs/path sub "s.txt")) "s")
              (git! sub "add" ".")
              (git! sub "commit" "-m" "s")
              (git! wt "add" "sub")
              (git! wt "commit" "-m" "sub")
              (spit (str (fs/path sub "s.txt")) "work")
              (testing "elsewhere git says so itself"
                (is (re-find #"1 uncommitted file: M sub" (:error (destroy-through-verb! "g" wt)))))
              (with-redefs [vcs-guard/holds-secrets? (constantly true)
                            lifecycle/git-status-unflagged (fn [_] {:exit 0 :out "" :err ""})]
                (let [res (destroy-through-verb! "g" wt)]
                  (is (= [:uncommitted-work (str wt) 1] ((juxt :refused :path ::exit) res)) (pr-str res))
                  (is (re-find #"repository of its own at sub.*`git -C sub status`.*`git submodule deinit sub`" (:error res))))
                (is (= "work" (slurp (str (fs/path sub "s.txt")))))
                (testing "one recorded and not there is none"
                  (fs/delete-tree sub)
                  (fs/create-dirs sub)
                  (is (= {:destroyed true ::exit 0} (destroy-through-verb! "g" wt))))))
            ;; the branch is not the first commit's again: every case after this makes it anew
            (git! src "worktree" "prune"))
          (testing "marked files that hold no work do not keep it"
            (add!)
            (git! wt "update-index" "--assume-unchanged" "a.txt")
            (git! wt "update-index" "--skip-worktree" ".gitignore")
            (is (= {:destroyed true ::exit 0} (destroy-through-verb! "g" wt)))
            (is (not (fs/exists? wt))))
          (let [sparse! (fn []
                          (add!)
                          (git! wt "sparse-checkout" "set" "--no-cone" "/a.txt")
                          (is (not (fs/exists? (fs/path wt ".gitignore"))) "left out of the checkout"))]
            (testing "a sparse checkout, deleting a file its patterns include"
              (sparse!)
              (git! wt "update-index" "--skip-worktree" "a.txt")
              (fs/delete (fs/path wt "a.txt"))
              (let [res (destroy-through-verb! "g" wt)]
                (is (= [:uncommitted-work (str wt) 1] ((juxt :refused :path ::exit) res)) (pr-str res))
                (is (re-find #"a\.txt" (:error res)))
                (is (not (re-find #"gitignore" (:error res))) "the one left out is no work"))
              (lifecycle/destroy! "g" {:project "proj" :path (str wt) :force true}))
            (testing "a sparse checkout with nothing changed does not keep it"
              (sparse!)
              (is (= {:destroyed true ::exit 0} (destroy-through-verb! "g" wt)))
              (is (not (fs/exists? wt)))))
          (doseq [[what break!] [["missing" fs/delete]
                                 ["naming a directory that is gone"
                                  #(spit (str %) (str "gitdir: " (fs/path root "gone") "\n"))]]]
            (testing (str "one git cannot read, its .git " what)
              (add!)
              (spit (str (fs/path wt "new.txt")) "work")
              (break! (fs/path wt ".git"))
              (reset! touched [])
              (let [state   (state/instance-state-dir (:instance-id (#'lifecycle/with-context "g" {:project "proj" :path (str wt)})))
                    profile (state/session-profile-path "proj" "g")
                    mcp     (launcher/session-mcp-path "proj" "g")
                    links   (links/links-path (state/session-key "proj" "g"))
                    kept    [(fs/path state "pg-data") profile mcp links]]
                (fs/create-dirs (first kept))
                (doseq [f (rest kept)]
                  (fs/create-dirs (fs/parent f))
                  (spit (str f) "{}"))
                (let [res (destroy-through-verb! "g" wt)]
                  (is (= [:uncommitted-work (str wt) 1] ((juxt :refused :path ::exit) res)) (pr-str res)))
                (is (= [:down :stop] (map first @touched)) "the session is stopped all the same, and nothing of it removed")
                (is (= "work" (slurp (str (fs/path wt "new.txt")))))
                (is (every? fs/exists? kept) "what it has on disk is kept")
                (run! fs/delete-tree kept))
              (testing "keeps its files and all else when forced too, and says so"
                (let [files (on-disk! "g" wt)
                      _     (reset! touched [])
                      res   (destroy-forced! "g" wt)]
                  (is (left? touched res wt files) (pr-str res))
                  (is (= "work" (slurp (str (fs/path wt "new.txt")))))
                  (testing "and once it is deleted by hand, a second run finishes"
                    (fs/delete-tree wt)
                    (is (= {:destroyed true ::exit 0} (destroy-through-verb! "g" wt)))
                    (is (some #{:destroy} (map first @touched)))
                    (is (not-any? fs/exists? files)))))
              (fs/delete-tree wt)
              (git! src "worktree" "prune")))
          (doseq [[what work more] [["holding no work" nil {}]
                                    ["holding work, though forced" "work" {:force true}]]]
            (testing (str "one someone locked keeps its files and all else, and says so, " what)
              (add!)
              (when work (spit (str (fs/path wt "new.txt")) work))
              (git! src "worktree" "lock" (str wt))
              (let [files (on-disk! "g" wt)
                    again! #(if (:force more) (destroy-forced! "g" wt) (destroy-through-verb! "g" wt))
                    _     (reset! touched [])
                    res   (again!)]
                (is (left? touched res wt files) (pr-str res))
                (is (str/includes? (:error res) (str "git worktree unlock " wt)) "it says how to go on")
                (is (= "a" (slurp (str (fs/path wt "a.txt")))))
                (when work (is (= work (slurp (str (fs/path wt "new.txt"))))))
                (testing "and a second run, once it is unlocked, finishes"
                  (git! src "worktree" "unlock" (str wt))
                  (is (= {:destroyed true ::exit 0} (again!)))
                  (is (not (fs/exists? wt)))
                  (is (some #{:destroy} (map first @touched)) "its copies are released now")
                  (is (not-any? fs/exists? files))))))
          (testing "one holding only ignored files and nido's own guidance is removed"
            (add!)
            (agent-guidance/write-codex-override! (str wt) "briefing")
            (spit (str (fs/path wt "ignored.txt")) "x")
            (is (= {:destroyed true ::exit 0} (destroy-through-verb! "g" wt)))
            (is (not (fs/exists? wt)))))))))

(deftest a-destroy-keeps-everything-of-a-jj-workspace-it-could-not-remove
  (with-layout
    (fn [{:keys [proj wts touched]}]
      (let [wt   (fs/path wts "stuck")
            held (fs/path wt "held")]
        (jj! proj "workspace" "add" "--name" "stuck" (str wt))
        (fs/create-dirs held)
        (spit (str (fs/path held "f.txt")) "x")
        (let [files (on-disk! "stuck" wt)]
          (fs/set-posix-file-permissions held "r-xr-xr-x")
          (try
            (reset! touched [])
            (let [res (destroy-through-verb! "stuck" wt)]
              (is (left? touched res wt files) (pr-str res))
              (is (str/includes? (:error res) "destroy it again, which finishes") "it says how to go on")
              (is (not (str/includes? (:error res) ":force")) "what it held is in a commit: nothing is to be forced"))
            (finally (fs/set-posix-file-permissions held "rwxr-xr-x")))
          (is (= {:destroyed true ::exit 0} (destroy-through-verb! "stuck" wt)))
          (is (not (fs/exists? wt)))
          (is (some #{:destroy} (map first @touched)))
          (is (not-any? fs/exists? files)))))))

(defn- stopped-half-way!
  "Session `n`'s jj workspace, holding uncommitted work and a file jj ignores, after a destroy that
   could not remove one directory of it and with the obstacle gone since: {:wt :commit}, the commit
   the destroy recorded its work to be in."
  [{:keys [proj wts]} n]
  (let [wt   (fs/path wts n)
        held (fs/path wt "held")]
    (jj! proj "workspace" "add" "--name" n (str wt))
    (doseq [[f text] {".gitignore" "built\n" "held/built" "x" "held/f.txt" "held" "mine.txt" "mine"}]
      (fs/create-dirs (fs/parent (fs/path wt f)))
      (spit (str (fs/path wt f)) text))
    (fs/set-posix-file-permissions held "r-xr-xr-x")
    (try (is (= 1 (::exit (destroy-through-verb! n wt))))
         (finally (fs/set-posix-file-permissions held "rwxr-xr-x")))
    (is (fs/exists? (fs/path held "f.txt")))
    {:wt wt :commit (#'lifecycle/kept-work (#'lifecycle/with-context n {:project "proj" :path (str wt)}))}))

(defn- works-kept
  "The commits that keep uncommitted work of session `n`, newest first."
  [proj n]
  (str/split-lines (str/trim (:out (jj! proj "--ignore-working-copy" "log" "--no-graph" "-T" "commit_id ++ \"\\n\""
                                        "-r" (str "description(substring:\"Uncommitted work of session " n ",\")"))))))

(defn- kept-file-of [proj commit f]
  (:out (jj! proj "--ignore-working-copy" "file" "show" "-r" commit (str "root:" f))))

(deftest a-destroy-that-stopped-half-way-is-finished-by-the-next-one-unforced
  (with-layout
    (fn [{:keys [proj] :as l}]
      (testing "nothing written since: the next one finishes and keeps nothing more"
        (let [{:keys [wt commit]} (stopped-half-way! l "again")]
          (is (= "mine" (kept-file-of proj commit "mine.txt")))
          (is (= {:destroyed true ::exit 0} (destroy-through-verb! "again" wt)))
          (is (not (fs/exists? wt)))
          (is (= [commit] (works-kept proj "again")))))
      (testing "work written since is no part of what was recorded: it is kept in a commit of its own"
        (let [{:keys [wt commit]} (stopped-half-way! l "since")]
          (spit (str (fs/path wt "later.txt")) "later")
          (is (= {:destroyed true ::exit 0} (destroy-through-verb! "since" wt)))
          (let [[newest & more] (works-kept proj "since")]
            (is (= [commit] more))
            (is (= "later" (kept-file-of proj newest "later.txt"))))
          (is (= "mine" (kept-file-of proj commit "mine.txt")))))
      (testing "one that died once jj had forgotten the workspace, its files gone"
        (let [{:keys [wt]} (stopped-half-way! l "forgotten")]
          (doseq [f (fs/list-dir wt) :when (not= ".jj" (str (fs/file-name f)))] (fs/delete-tree f))
          (jj! proj "--ignore-working-copy" "workspace" "forget" "forgotten")
          (is (= {:destroyed true ::exit 0} (destroy-through-verb! "forgotten" wt)))
          (is (not (fs/exists? wt))))))))

(deftest what-a-stopped-destroy-recorded-proves-nothing-else
  (with-layout
    (fn [{:keys [proj wts] :as l}]
      (let [forget!  (fn [n] (jj! proj "--ignore-working-copy" "workspace" "forget" n))
            empty-it! (fn [wt] (doseq [f (fs/list-dir wt) :when (not= ".jj" (str (fs/file-name f)))] (fs/delete-tree f)))
            refused? (fn [n wt] (let [res (destroy-through-verb! n wt)]
                                  (is (= [:uncommitted-work 1] ((juxt :refused ::exit) res)) (pr-str res))
                                  (is (fs/exists? wt))))
            record   (fn [n wt] (#'lifecycle/kept-file (#'lifecycle/with-context n {:project "proj" :path (str wt)})))]
        (testing "a file there that jj can no longer look at"
          (let [{:keys [wt]} (stopped-half-way! l "unseen")]
            (forget! "unseen")
            (spit (str (fs/path wt "later.txt")) "later")
            (refused? "unseen" wt)
            (is (= "later" (slurp (str (fs/path wt "later.txt")))))))
        (testing "without the record the person is asked"
          (let [{:keys [wt]} (stopped-half-way! l "unproved")]
            (empty-it! wt)
            (forget! "unproved")
            (fs/delete (record "unproved" wt))
            (refused? "unproved" wt)))
        (testing "another directory made since under the session's name"
          (let [{:keys [wt]} (stopped-half-way! l "another")]
            (empty-it! wt)
            (forget! "another")
            ;; the old one kept beside it, so the new one cannot be given its inode
            (fs/move wt (fs/path wts "another-old"))
            (fs/create-dirs (fs/path wt ".jj"))
            (refused? "another" wt)))
        (testing "an up of the session drops it, and only then"
          (let [{:keys [wt]} (stopped-half-way! l "upped")
                opts {:project "proj" :path (str wt)}]
            (is (lifecycle/removal-begun? "upped" opts))
            (with-redefs [lifecycle/make-worktree! (fn [& _] (throw (ex-info "far enough" {})))]
              (is (thrown? Exception (lifecycle/up! "upped" opts))))
            (is (not (lifecycle/removal-begun? "upped" opts)))
            (is (not (fs/exists? (record "upped" wt))))))))))

(deftest a-start-in-a-half-removed-worktree-tells-whoever-asked-for-it
  (with-layout
    (fn [l]
      (let [says?  (fn [commit s] (and (str/includes? (str s) "files may be missing there")
                                       (str/includes? (str s) (str "jj restore --from " commit))))
            left   (into {} (for [n ["up" "restart" "reset" "failing"]] [n (stopped-half-way! l n)]))
            start! (fn [n f] [(:commit (left n)) (f n {:project "proj" :path (str (:wt (left n)))})])]
        (testing "each start made in another process, whose log is not the asker's"
          (with-redefs [lifecycle/verb-here? (constantly false)
                        lifecycle/remote!    (fn [verb n _] {:session n :verb verb})]
            (doseq [[n f] {"up" lifecycle/up! "restart" lifecycle/restart! "reset" lifecycle/reset!}]
              (let [[commit r] (start! n f)]
                (is (= {:session n :verb n} (dissoc r :warning)))
                (is (says? commit (:warning r)))))
            (is (= {:session "whole" :verb "up"} (lifecycle/up! "whole" {:project "proj"}))
                "and nothing where no destroy stopped")))
        (testing "one that fails says it with why it failed, once, keeping what the failure carries"
          (with-redefs [lifecycle/make-worktree! (fn [& _] (throw (ex-info "far enough" {:reason :x})))]
            (let [[commit e] (start! "failing" #(try (lifecycle/up! %1 %2) (catch Exception e e)))]
              (is (str/includes? (ex-message e) "far enough"))
              (is (says? commit (ex-message e)))
              (is (= 2 (count (str/split (ex-message e) #"files may be missing"))))
              (is (= :x (:reason (ex-data e)))))))))))

(deftest a-destroyed-lite-session-takes-what-nido-wrote-out-of-the-checkout
  (with-layout
    (fn [{:keys [proj wts touched]}]
      (let [wt       (fs/path wts "lite")
            override (fs/path proj "AGENTS.override.md")
            link!    #(fs/create-sym-link wt proj)]
        (testing "its removed link counts as gone: the rest of the session goes with it"
          (link!)
          (let [files (on-disk! "lite" wt)]
            (agent-guidance/write-codex-override! (str proj) "briefing")
            (is (= {:destroyed true ::exit 0} (destroy-through-verb! "lite" wt)))
            (is (some #{:destroy} (map first @touched)))
            (is (not-any? fs/exists? files)))
          (is (not (fs/exists? override)) "and the briefing nido wrote for Codex"))
        (testing "a file a person wrote there stays"
          (link!)
          (spit (str override) "mine")
          (is (= {:destroyed true ::exit 0} (destroy-through-verb! "lite" wt)))
          (is (= "mine" (slurp (str override))))
          (fs/delete override))
        (testing "nido's stays while another session is registered on the same checkout"
          (link!)
          (let [other (fs/path wts "other")]
            (fs/create-sym-link other proj)
            (state/upsert-registry! (str other) {:session-name "other" :project-name "proj"})
            (agent-guidance/write-codex-override! (str proj) "briefing")
            (is (= {:destroyed true ::exit 0} (destroy-through-verb! "lite" wt)))
            (is (fs/exists? override))))))))

(deftest a-destroy-whose-down-the-core-did-not-commit-touches-nothing
  (with-layout
    (fn [{:keys [proj wts touched]}]
      (let [wt      (fs/path wts "s")
            stopped (atom [])]
        (jj! proj "workspace" "add" "--name" "s" (str wt))
        (let [files (on-disk! "s" wt)]
          (state/upsert-registry! (str wt) {:session-name "s" :project-name "proj"})
          (with-redefs [nido.session.container/down!      (fn [& a] (swap! stopped conj a) {:container "c" :did :stopped})
                        nido.session.container/end-chats! (fn [& a] (swap! stopped conj a) {:gone 0})]
            (doseq [answer [{:answer :unreachable :cause "no core"}
                            {:answer :core-refused :reason :down-needs-a-clock}]
                    run    [destroy-through-verb! destroy-forced!]]
              (testing (str (pr-str answer) (when (= run destroy-forced!) ", forced"))
                (with-redefs [nido.session.service-job/commit-down! (constantly answer)]
                  (let [res (run "s" wt)]
                    (is (= 1 (::exit res)))
                    (is (re-find #"did not commit its down \((no core|down-needs-a-clock)\)" (str (:error res))))
                    (is (re-find #"run the destroy again" (str (:error res))) "it says what to do")))
                (is (empty? @stopped) "no chat ended and no container stopped")
                (is (empty? @touched))
                (is (every? fs/exists? (conj files wt)))
                (is (contains? (state/read-registry) (str wt)) "still registered")))
            (testing "a Session the core holds none of has no down to commit"
              (with-redefs [nido.session.service-job/commit-down! (constantly {:answer :core-refused :reason :not-a-session})]
                (is (= {:destroyed true ::exit 0} (destroy-through-verb! "s" wt)))))))))))

(deftest a-destroy-that-cannot-tell-whether-its-worktree-is-there-removes-nothing
  (with-layout
    (fn [{:keys [wts touched]}]
      (let [wt (str (fs/path wts "s"))]
        (fs/create-dirs wt)
        (spit (str (fs/path wt "work.txt")) "uncommitted")
        (fs/set-posix-file-permissions wts "rw-------")
        (let [r (try (destroy-forced! "s" wt)
                     (catch Exception e {:threw (ex-message e)})
                     (finally (fs/set-posix-file-permissions wts "rwx------")))]
          (is (not (:destroyed r)))
          (is (not-any? #(= :destroy (first %)) @touched) "its container, its copies and its state stay")
          (is (= "uncommitted" (slurp (str (fs/path wt "work.txt"))))))))))
