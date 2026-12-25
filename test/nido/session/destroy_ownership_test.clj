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
   [nido.session.engine :as engine]
   [nido.session.launcher :as launcher]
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
   `touched` collecting every stop the destroy made."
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
                    engine/refuse-backing-worktree!       (fn [& _] nil)
                    engine/stop-session!                  (fn [& a] (swap! touched conj [:stop a]))]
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
              (is (seq @touched) "the session was stopped")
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
            (is (seq @touched) "the session was stopped")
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
                      engine/refuse-start-in-backing-worktree!     (fn [& _] nil)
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
                locked @#'lifecycle/with-session-lock]
            (spit (str (fs/path wt "new.txt")) "late")
            (with-redefs [engine/runtime-key-of       (fn [_] @on)
                          lifecycle/with-session-lock (fn [k verb f]
                                                        (locked k verb #(do (reset! on "proj/ws-late") (f))))]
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
              (is (seq @touched) "the session is stopped all the same")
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
                (is (seq @touched) "the session is stopped all the same")
                (is (= "work" (slurp (str (fs/path wt "new.txt")))))
                (is (every? fs/exists? kept) "what it has on disk is kept")
                (run! fs/delete-tree kept))
              (testing "keeps its files when forced too, and says where they are"
                (let [said (atom [])]
                  (with-redefs [nido.platform.core/log-step #(swap! said conj %)]
                    (lifecycle/destroy! "g" {:project "proj" :path (str wt) :force true}))
                  (is (= "work" (slurp (str (fs/path wt "new.txt")))))
                  (is (some #(str/includes? % (str wt " was not removed, its files are still there")) @said)
                      (pr-str @said))))
              (fs/delete-tree wt)
              (git! src "worktree" "prune")))
          (doseq [[what work more] [["holding no work" nil {}]
                                    ["holding work, though forced" "work" {:force true}]]]
            (testing (str "one someone locked keeps its files, and says where they are, " what)
              (add!)
              (when work (spit (str (fs/path wt "new.txt")) work))
              (git! src "worktree" "lock" (str wt))
              (let [said (atom []) dropped (atom [])]
                (with-redefs [nido.platform.core/log-step #(swap! said conj %)
                              lifecycle/test-cluster? (constantly true)
                              lifecycle/drop-test-databases! (fn [_ k] (swap! dropped conj k))]
                  (lifecycle/destroy! "g" (merge {:project "proj" :path (str wt)} more)))
                (is (empty? @dropped) "its test database stays with it, on a runtime of its own too")
                (is (= "a" (slurp (str (fs/path wt "a.txt")))))
                (when work (is (= work (slurp (str (fs/path wt "new.txt"))))))
                (is (some #(str/includes? % (str wt " was not removed, its files are still there")) @said)
                    (pr-str @said)))
              (git! src "worktree" "remove" "--force" "--force" (str wt))))
          (testing "one holding only ignored files and nido's own guidance is removed"
            (add!)
            (agent-guidance/write-codex-override! (str wt) "briefing")
            (spit (str (fs/path wt "ignored.txt")) "x")
            (is (= {:destroyed true ::exit 0} (destroy-through-verb! "g" wt)))
            (is (not (fs/exists? wt)))))))))
