(ns nido.session.lifecycle-test
  (:require
   [babashka.fs :as fs]
   [nido.platform.launch]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core]
   [nido.session.engine :as engine]
   [nido.session.failure]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.profiles :as profiles]
   [nido.session.state]))

(deftest symlink-worktree-creates-symlink-to-target
  (let [tmp    (fs/create-temp-dir)
        target (str (fs/create-dirs (str (fs/path tmp "fake-checkout"))))
        wt     (str (fs/path tmp "wt-link"))]
    (try
      (lifecycle/create-symlink-worktree! wt target)
      (is (fs/sym-link? wt) "wt-link should be a symlink")
      (is (= (str (fs/real-path target))
             (str (fs/real-path wt)))
          "symlink should resolve to the target dir")
      (finally (fs/delete-tree tmp)))))

(deftest symlink-worktree-refuses-if-target-missing
  (let [tmp (fs/create-temp-dir)
        wt  (str (fs/path tmp "wt-link"))]
    (try
      (is (thrown? clojure.lang.ExceptionInfo
                   (lifecycle/create-symlink-worktree! wt "/no/such/path")))
      (finally (fs/delete-tree tmp)))))

(deftest symlink-worktree-replaces-stale-symlink
  (let [tmp     (fs/create-temp-dir)
        old-tg  (str (fs/create-dirs (str (fs/path tmp "old-target"))))
        new-tg  (str (fs/create-dirs (str (fs/path tmp "new-target"))))
        wt      (str (fs/path tmp "wt-link"))]
    (try
      (lifecycle/create-symlink-worktree! wt old-tg)
      (lifecycle/create-symlink-worktree! wt new-tg)
      (is (= (str (fs/real-path new-tg))
             (str (fs/real-path wt)))
          "second call should replace the stale link, pointing at the new target")
      (finally (fs/delete-tree tmp)))))

(deftest remove-symlink-worktree-removes-link-not-target
  (let [tmp    (fs/create-temp-dir)
        target (str (fs/create-dirs (str (fs/path tmp "shared-checkout"))))
        wt     (str (fs/path tmp "wt-link"))]
    (try
      (lifecycle/create-symlink-worktree! wt target)
      (lifecycle/remove-symlink-worktree! wt)
      (is (not (fs/exists? wt)) "symlink should be removed")
      (is (fs/exists? target) "target should NOT be removed")
      (finally (fs/delete-tree tmp)))))

(deftest remove-symlink-worktree-refuses-non-symlink-paths
  (let [tmp      (fs/create-temp-dir)
        real-dir (str (fs/create-dirs (str (fs/path tmp "real-dir"))))]
    (try
      ;; calling on a real dir should be a no-op (safety: never recurse-delete a dir)
      (lifecycle/remove-symlink-worktree! real-dir)
      (is (fs/exists? real-dir)
          "real directory must NOT be deleted by remove-symlink-worktree!")
      (finally (fs/delete-tree tmp)))))

(deftest enter!-auto-up?-calls-up!-when-session-home-missing
  (let [tmp (fs/create-temp-dir)
        project-name "fakeproj"
        session-name "feat-x"
        session-home (str (fs/path tmp "sessions" project-name session-name))
        up-called?   (atom false)]
    (try
      (with-redefs [nido.platform.core/nido-home              (constantly (str tmp))
                    nido.session.state/session-home-dir (fn [_ _] session-home)
                    nido.session.lifecycle/resolve-project
                    (fn [_] [project-name {:directory (str tmp)}])
                    nido.session.lifecycle/up!
                    (fn [_n _]
                      (reset! up-called? true)
                      ;; simulate up! creating the session-home
                      (fs/create-dirs session-home))]
        (lifecycle/enter! session-name {:project project-name :auto-up? true})
        (is @up-called? "up! must be called when :auto-up? true")
        (is (= session-home
               (slurp (str (fs/path tmp ".last-cd"))))
            "after auto-up, .last-cd points at the session-home"))
      (finally (fs/delete-tree tmp)))))

(deftest enter!-worktree-falls-back-to-on-disk-path-when-session-home-missing
  (let [tmp (fs/create-temp-dir)
        project-name "fakeproj"
        project-dir  (str (fs/path tmp "src" project-name))
        session-name "feat-x"
        wt-root      (str (fs/path tmp "src" (str project-name "-worktrees")))
        wt-path      (str (fs/path wt-root session-name))
        session-home (str (fs/path tmp "sessions" project-name session-name))]
    (try
      (fs/create-dirs wt-path)               ; on-disk worktree exists
      (fs/create-dirs project-dir)
      ;; session-home is deliberately NOT created
      (with-redefs [nido.platform.core/nido-home              (constantly (str tmp))
                    nido.session.state/session-home-dir (fn [_ _] session-home)
                    nido.session.lifecycle/resolve-project
                    (fn [_] [project-name {:directory project-dir}])
                    nido.session.engine/load-session-edn
                    (fn [_] {})]              ; default worktrees-dir
        (lifecycle/enter! session-name {:project project-name :cd :worktree})
        (is (= wt-path
               (slurp (str (fs/path tmp ".last-cd"))))
            ".last-cd points at the on-disk worktree, not the session-home symlink"))
      (finally (fs/delete-tree tmp)))))

(deftest enter!-worktree-throws-focused-error-when-worktree-also-gone
  (let [tmp (fs/create-temp-dir)
        project-name "fakeproj"
        project-dir  (str (fs/path tmp "src" project-name))
        session-name "feat-x"
        session-home (str (fs/path tmp "sessions" project-name session-name))]
    (try
      (fs/create-dirs project-dir)
      (with-redefs [nido.platform.core/nido-home              (constantly (str tmp))
                    nido.session.state/session-home-dir (fn [_ _] session-home)
                    nido.session.lifecycle/resolve-project
                    (fn [_] [project-name {:directory project-dir}])
                    nido.session.engine/load-session-edn
                    (fn [_] {})]
        (let [ex (try (lifecycle/enter! session-name
                                        {:project project-name :cd :worktree})
                      nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is ex "enter! must throw when neither session-home nor worktree exists")
          (is (re-find #"Worktree no longer exists for 'feat-x'" (ex-message ex)))))
      (finally (fs/delete-tree tmp)))))

(deftest spawn-tab!-opens-warp-new-tab-at-session-home-without-handoff-file
  (let [tmp (fs/create-temp-dir)
        project-name "fakeproj"
        session-name "feat-x"
        session-home (str (fs/path tmp "sessions" project-name session-name))
        captured     (atom nil)]
    (try
      (fs/create-dirs session-home)
      (with-redefs [nido.platform.core/nido-home                 (constantly (str tmp))
                    nido.session.state/session-home-dir (fn [_ _] session-home)
                    nido.session.lifecycle/resolve-project
                    (fn [_] [project-name {:directory (str tmp)}])
                    nido.platform.launch/sh!
                    (fn [& args] (reset! captured (vec args)) nil)]
        (let [ret (lifecycle/spawn-tab! session-name {:project project-name})]
          (is (= session-home ret) "spawn-tab! returns the resolved cwd")
          (is (= ["open" (str "warp://action/new_tab?path=" session-home)]
                 (remove map? @captured))
              "opens a Warp new_tab URI at the session-home")
          (is (not (fs/exists? (str (fs/path tmp ".last-cd"))))
              "spawn-tab! must NOT write the cd-target-file handoff")))
      (finally (fs/delete-tree tmp)))))

(deftest spawn-tab!-runs-a-command-through-a-tab-config-that-deletes-itself
  (let [tmp (fs/create-temp-dir)
        user-home    (str (fs/path tmp "user"))
        session-home (str (fs/path tmp "sessions" "fakeproj" "feat-x"))
        captured     (atom nil)
        home-prop    (System/getProperty "user.home")]
    (try
      (fs/create-dirs session-home)
      (System/setProperty "user.home" user-home)
      (with-redefs [nido.platform.core/nido-home                 (constantly (str tmp))
                    nido.session.state/session-home-dir (fn [_ _] session-home)
                    nido.session.lifecycle/resolve-project
                    (fn [_] ["fakeproj" {:directory (str tmp)}])
                    nido.platform.launch/sh!
                    (fn [& args] (reset! captured (vec args)) nil)]
        (lifecycle/spawn-tab! "feat-x" {:project "fakeproj" :command "zsh \"k\""})
        (let [uri  (last (remove map? @captured))
              id   (subs uri (count "warp://tab_config/"))
              cfg  (str (fs/path user-home ".warp" "tab_configs" (str id ".toml")))
              toml (slurp cfg)]
          (is (str/starts-with? uri "warp://tab_config/nido-"))
          (is (str/includes? toml (str "directory = \"" session-home "\"")))
          (is (str/includes? toml (str "commands = [\"rm -f '" cfg "'; zsh \\\"k\\\"\"]"))
              "the command, TOML-escaped, after deleting its own config")))
      (finally
        (System/setProperty "user.home" home-prop)
        (fs/delete-tree tmp)))))

(deftest spawn-tab!-url-encodes-the-path-but-keeps-slashes-literal
  (let [tmp (fs/create-temp-dir)
        project-name "fakeproj"
        session-name "feat x"                  ; a space forces encoding
        session-home (str (fs/path tmp "sessions" project-name session-name))
        captured     (atom nil)]
    (try
      (fs/create-dirs session-home)
      (with-redefs [nido.platform.core/nido-home                 (constantly (str tmp))
                    nido.session.state/session-home-dir (fn [_ _] session-home)
                    nido.session.lifecycle/resolve-project
                    (fn [_] [project-name {:directory (str tmp)}])
                    nido.platform.launch/sh!
                    (fn [& args] (reset! captured (vec args)) nil)]
        (lifecycle/spawn-tab! session-name {:project project-name})
        (let [uri (last (remove map? @captured))]
          (is (str/starts-with? uri "warp://action/new_tab?path=/")
              "leading path slashes stay literal (Warp accepts them)")
          (is (str/includes? uri "feat%20x") "spaces are percent-encoded")
          (is (not (str/includes? uri "feat x")) "no raw space survives in the URI")))
      (finally (fs/delete-tree tmp)))))

;; bookmark-exists? — `jj bookmark list <name>` exits 0 for both hit and miss,
;; so existence is read from stdout; a non-zero exit (stale/locked working
;; copy) must propagate as an error, never be read as "missing".

(deftest bookmark-exists?-true-when-jj-reports-the-name
  (with-redefs [nido.session.lifecycle/jj!
                (fn [_dir _args & _] {:exit 0 :out "run-foo\n" :err ""})]
    (is (true? (#'lifecycle/bookmark-exists? "/proj" "run-foo")))))

(deftest bookmark-exists?-false-when-jj-stdout-blank
  (with-redefs [nido.session.lifecycle/jj!
                (fn [_dir _args & _] {:exit 0 :out "" :err "Warning: No matching bookmarks"})]
    (is (false? (#'lifecycle/bookmark-exists? "/proj" "run-foo")))))

(deftest bookmark-exists?-propagates-jj-errors-instead-of-reporting-missing
  ;; jj! throws on non-zero exit (stale working copy) — bookmark-exists? must
  ;; not swallow it into a false, which would trigger a spurious create.
  (with-redefs [nido.session.lifecycle/jj!
                (fn [_dir _args & _]
                  (throw (ex-info "jj bookmark list failed"
                                  {:exit 1 :err "The working copy is stale"})))]
    (is (thrown? clojure.lang.ExceptionInfo
                 (#'lifecycle/bookmark-exists? "/proj" "run-foo")))))

;; jj! runs against the source repo's *default* workspace, which nido never
;; edits — every call is a metadata op (bookmark list/create, workspace
;; add/forget). Snapshotting that working copy is incidental, and it trips jj's
;; stale-working-copy guard the moment concurrent session workspaces advance the
;; shared op log. The global --ignore-working-copy flag skips the snapshot, so a
;; stale default workspace never blocks session creation.

(deftest jj!-passes-ignore-working-copy-as-a-global-flag
  (let [captured (atom nil)]
    (with-redefs [nido.platform.launch/sh!
                  (fn [_opts & args]
                    (reset! captured (vec args))
                    {:exit 0 :out "" :err ""})]
      (#'lifecycle/jj! "/proj" ["bookmark" "list" "foo"])
      (is (= ["jj" "--ignore-working-copy" "bookmark" "list" "foo"] @captured)
          "--ignore-working-copy must precede the subcommand (jj global flag)"))))

;; --ignore-working-copy globally disables jj's working-copy updates, which is
;; right for metadata ops but fatal for `jj workspace add` — that command's whole
;; job is to materialize the new workspace's working copy, so jj 0.41 rejects the
;; flag there ("This command must be able to update the working copy"). :ignore-wc?
;; (default true) lets the workspace-add call opt out so :full sessions can spawn.

(deftest jj!-includes-ignore-working-copy-by-default
  (let [captured (atom nil)]
    (with-redefs [nido.platform.launch/sh!
                  (fn [_opts & args]
                    (reset! captured (vec args))
                    {:exit 0 :out "" :err ""})]
      (#'lifecycle/jj! "/proj" ["bookmark" "list" "foo"])
      (is (= "jj" (first @captured)))
      (is (some #{"--ignore-working-copy"} @captured)
          "metadata ops keep --ignore-working-copy (stale-default-workspace guard)"))))

(deftest jj!-omits-ignore-working-copy-when-ignore-wc-false
  (let [captured (atom nil)]
    (with-redefs [nido.platform.launch/sh!
                  (fn [_opts & args]
                    (reset! captured (vec args))
                    {:exit 0 :out "" :err ""})]
      (#'lifecycle/jj! "/proj"
                       ["workspace" "add" "--name" "b" "--revision" "b" "/wt"]
                       :ignore-wc? false)
      (is (not (some #{"--ignore-working-copy"} @captured))
          "workspace add must NOT get --ignore-working-copy (jj rejects it)")
      (is (= ["jj" "workspace" "add" "--name" "b" "--revision" "b" "/wt"] @captured)
          "the jj command is otherwise unchanged"))))

;; jj-worktree-poisoned? — a failed `jj workspace add` leaves the dir + `.jj/`
;; but strands `@` on the all-zeros root commit with an empty working copy. The
;; poisoned signal is `@-` (parent of the workspace's working copy) resolving to
;; the root commit. CONSERVATIVE: only true on a definitive root-parent signal;
;; any jj error or a real parent commit → false, so we never destroy a healthy
;; worktree (uncommitted work auto-snapshots, leaving `@-` at a real bookmark).

(deftest jj-worktree-poisoned?-true-when-parent-is-root-commit
  (with-redefs [babashka.fs/exists? (fn [_] true)               ; .jj/ probe → jj-workspace?
                nido.platform.launch/sh!
                (fn [_opts & _args]
                  {:exit 0 :out "0000000000000000000000000000000000000000\n" :err ""})]
    (is (true? (#'lifecycle/jj-worktree-poisoned? "/wt"))
        "an all-zeros @- (root commit) marks the worktree poisoned")))

(deftest jj-worktree-poisoned?-false-when-parent-is-real-commit
  (with-redefs [babashka.fs/exists? (fn [_] true)
                nido.platform.launch/sh!
                (fn [_opts & _args]
                  {:exit 0 :out "b3140745aabb1c2d3e4f56789a0b1c2d3e4f5678\n" :err ""})]
    (is (false? (#'lifecycle/jj-worktree-poisoned? "/wt"))
        "a real @- commit (even with uncommitted work) is NOT poisoned")))

(deftest jj-worktree-poisoned?-false-when-not-a-jj-workspace
  (let [jj-called? (atom false)]
    (with-redefs [babashka.fs/exists? (fn [_] false)            ; no .jj/ → not a jj workspace
                  nido.platform.launch/sh!
                  (fn [_opts & _args]
                    (reset! jj-called? true)
                    {:exit 0 :out "" :err ""})]
      (is (false? (#'lifecycle/jj-worktree-poisoned? "/wt"))
          "a non-jj dir is never poisoned")
      (is (false? @jj-called?)
          "must NOT invoke jj when the dir isn't a jj workspace"))))

(deftest jj-worktree-poisoned?-false-on-jj-error
  (with-redefs [babashka.fs/exists? (fn [_] true)
                nido.platform.launch/sh!
                (fn [_opts & _args]
                  {:exit 1 :out "" :err "boom"})]
    (is (false? (#'lifecycle/jj-worktree-poisoned? "/wt"))
        "conservative: a jj error must never mark a worktree poisoned")))

;; workspace-stale? — `jj workspace add` is the one nido jj call that can't take
;; --ignore-working-copy, so it snapshots the (shared) default workspace and
;; aborts with "The working copy is stale (not updated since operation …)" when
;; that workspace lags the op log. The predicate recognises exactly that failure
;; so create-jj-workspace! can self-heal it (vs every other failure, which throws).

(deftest workspace-stale?-true-on-stale-working-copy-error
  (is (true? (#'lifecycle/workspace-stale?
              {:exit 1 :out ""
               :err "Error: The working copy is stale (not updated since operation 01d4e90ca96d).\nHint: Run `jj workspace update-stale` to update it."}))))

(deftest workspace-stale?-false-on-success
  (is (false? (#'lifecycle/workspace-stale? {:exit 0 :out "" :err ""}))
      "a successful add is never 'stale' even if stderr were noisy"))

(deftest workspace-stale?-false-on-unrelated-failure
  (is (false? (#'lifecycle/workspace-stale?
               {:exit 1 :out "" :err "Error: Destination path already exists."}))
      "only the stale-working-copy failure is self-healable; other errors propagate"))

;; jj-workspace-add! — materialize the new session workspace, self-healing the
;; stale-default-workspace failure (the harness's most common session-creation
;; abort) by running the `jj workspace update-stale` the error itself prescribes
;; and retrying the add ONCE. Any other failure, or a second stale failure, throws.

(defn- scripted-jj!
  "A jj! stand-in that faithfully mimics jj!'s contract — returns the scripted
   result map, but throws on a non-zero exit unless :continue? was passed (just
   as the real jj! does). `script` maps a subcommand vector (first 2 args) to a
   0-arg thunk returning {:exit :out :err}; each subcommand's thunk is called
   fresh per invocation so it can vary across retries via a closed-over counter.
   Records every subcommand (first 2 tokens) into `calls`."
  [script calls]
  (fn [_dir args & {:keys [continue?]}]
    (let [key (vec (take 2 args))
          _   (swap! calls conj key)
          r   ((get script key (fn [] {:exit 0 :out "" :err ""})))]
      (if (and (not continue?) (not (zero? (:exit r))))
        (throw (ex-info (str "jj " (str/join " " args) " failed")
                        {:exit (:exit r) :err (:err r)}))
        r))))

(deftest jj-workspace-add!-succeeds-without-recovery-when-not-stale
  (let [calls (atom [])]
    (with-redefs [nido.session.lifecycle/jj!
                  (scripted-jj! {["workspace" "add"] (constantly {:exit 0 :out "" :err ""})}
                                calls)]
      (#'lifecycle/jj-workspace-add! "/proj" "/wt" "feat/x")
      (is (= [["workspace" "add"]] @calls)
          "a clean add neither runs update-stale nor retries"))))

(deftest jj-workspace-add!-recovers-from-stale-default-workspace
  (let [calls (atom [])
        adds  (atom 0)]
    (with-redefs [nido.session.lifecycle/jj!
                  (scripted-jj!
                   {["workspace" "add"]
                    (fn [] (if (= 1 (swap! adds inc))
                             {:exit 1 :out ""
                              :err "Error: The working copy is stale (not updated since operation 01d4e90ca96d)."}
                             {:exit 0 :out "" :err ""}))
                    ["workspace" "update-stale"]
                    (constantly {:exit 0 :out "Working copy now at: ..." :err ""})}
                   calls)]
      (#'lifecycle/jj-workspace-add! "/proj" "/wt" "feat/x")
      (is (= [["workspace" "add"]            ; first try → stale
              ["workspace" "update-stale"]   ; self-heal the default workspace
              ["workspace" "add"]]           ; retry → succeeds
             @calls)
          "stale add triggers update-stale, then exactly one retry"))))

(deftest jj-workspace-add!-propagates-non-stale-failures-without-recovery
  (let [calls (atom [])]
    (with-redefs [nido.session.lifecycle/jj!
                  (scripted-jj!
                   {["workspace" "add"]
                    (constantly {:exit 1 :out "" :err "Error: Destination path already exists."})}
                   calls)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (#'lifecycle/jj-workspace-add! "/proj" "/wt" "feat/x")))
      (is (= [["workspace" "add"]] @calls)
          "a non-stale failure must NOT run update-stale or retry"))))

(deftest jj-workspace-add!-throws-when-retry-after-update-stale-still-fails
  (let [calls (atom [])]
    (with-redefs [nido.session.lifecycle/jj!
                  (scripted-jj!
                   {["workspace" "add"]
                    (constantly {:exit 1 :out ""
                                 :err "Error: The working copy is stale (not updated since operation deadbeef)."})
                    ["workspace" "update-stale"]
                    (constantly {:exit 0 :out "" :err ""})}
                   calls)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (#'lifecycle/jj-workspace-add! "/proj" "/wt" "feat/x"))
          "if the add is still stale after update-stale, surface the failure")
      (is (= [["workspace" "add"]
              ["workspace" "update-stale"]
              ["workspace" "add"]]
             @calls)
          "recovery is attempted exactly once — no infinite retry loop"))))

(deftest effective-profile-prefers-explicit-resolved-profile
  (with-redefs [profiles/resolve-profile (fn [_ kw] {:from-kw kw})]
    ;; explicit pre-resolved :profile wins outright
    (is (= {:services []} (#'lifecycle/effective-profile "brian" {:profile {:services []}})))
    ;; no :profile → resolve the keyword (default :full)
    (is (= {:from-kw :full} (#'lifecycle/effective-profile "brian" {})))
    (is (= {:from-kw :lite} (#'lifecycle/effective-profile "brian" {:session-profile :lite})))))

(deftest worktrees-dir-falls-back-to-default-when-project-has-no-session-edn
  ;; A project can be registered in projects.edn but never configured (no
  ;; session.edn). :worktrees-dir is optional, so resolution must fall back to
  ;; the default rather than throw — read-only enumeration (the TUI project
  ;; list / board) walks every registered project and must not die on one.
  (let [tmp         (fs/create-temp-dir)
        project-dir (str (fs/path tmp "src" "unconfigured"))]
    (try
      (fs/create-dirs (str (fs/path tmp "projects")))  ; no projects/unconfigured/
      (with-redefs [nido.platform.core/nido-home (constantly (str tmp))]
        (is (= (str (fs/path tmp "src" "unconfigured-worktrees"))
               (lifecycle/worktrees-dir "unconfigured" project-dir))
            "unconfigured project resolves to the default worktrees-dir")
        (is (thrown? clojure.lang.ExceptionInfo
                     (engine/load-session-edn "unconfigured"))
            "the boot path still fails loudly — only the soft read tolerates it"))
      (finally (fs/delete-tree tmp)))))

(deftest worktrees-dir-honours-session-edn-override-when-configured
  (let [tmp         (fs/create-temp-dir)
        project-dir (str (fs/path tmp "src" "configured"))]
    (try
      (fs/create-dirs (str (fs/path tmp "projects" "configured")))
      (spit (str (fs/path tmp "projects" "configured" "session.edn"))
            (pr-str {:worktrees-dir ".worktrees"}))
      (with-redefs [nido.platform.core/nido-home (constantly (str tmp))]
        (is (= (str (fs/path project-dir ".worktrees"))
               (lifecycle/worktrees-dir "configured" project-dir))
            "a relative override still resolves against project-dir"))
      (finally (fs/delete-tree tmp)))))

(deftest session-coords-resolves-wt-path-and-canonical-instance-id
  (with-redefs [lifecycle/resolve-project (fn [_] ["brian" {:directory "/Code/brian"}])
                lifecycle/worktrees-dir   (fn [_ _] "/Code/brian/.worktrees")
                engine/runtime-key-of     (constantly nil)
                engine/resolve-instance-id (constantly nil)]
    (testing "a session that is down names the runtime its own name keys"
      (is (= {:wt-path "/Code/brian/.worktrees/feat/screen-capture"
              :instance-id "brian--feat~screen-capture"}
             (lifecycle/session-coords "feat/screen-capture" {:project "brian"}))))
    (testing "a session that is up names the runtime it is on"
      (with-redefs [engine/resolve-instance-id (constantly "brian--ws-7")]
        (is (= "brian--ws-7"
               (:instance-id (lifecycle/session-coords "feat/screen-capture" {:project "brian"}))))))))

(deftest session-weight-reads-what-was-actually-provisioned
  ;; The weight stamped on a session record must describe the environment that
  ;; `up!` really built, not the profile someone assumed. profile.edn is that
  ;; record; absent, the answer is "unknown" (nil) rather than a guess.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-home        (constantly (str tmp))
                    lifecycle/resolve-project  (fn [_] ["brian" {:directory (str tmp)}])
                    lifecycle/worktrees-dir    (fn [_ _] (str (fs/path tmp "worktrees")))]
        (let [wt (str (fs/path tmp "worktrees" "impl-x"))]
          (is (nil? (lifecycle/session-weight "impl-x" {:project "brian"}))
              "no profile.edn and no worktree ⇒ unknown")
          (fs/create-dirs wt)
          (nido.session.state/upsert-registry! wt {:instance-id "brian--impl-x"})
          (engine/write-profile-for-session!
           "brian" "impl-x" {:services :all :worktree {:strategy :git-worktree}})
          (is (= :heavy (lifecycle/session-weight "impl-x" {:project "brian"})))
          (engine/write-profile-for-session!
           "brian" "impl-x" {:services [] :worktree {:strategy :symlink :target "/tmp/x"}})
          (is (= :light (lifecycle/session-weight "impl-x" {:project "brian"})))))
      (finally (fs/delete-tree tmp)))))

(deftest session-weight-falls-back-to-the-worktree-shape
  ;; Most long-running sessions have no profile.edn — reclaim deletes the state
  ;; dir it lives in. The worktree outlives that, and its shape IS the profile's
  ;; worktree strategy: :lite symlinks the project checkout, full builds a real
  ;; worktree. Without this the panel stays empty for every such session.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-home        (constantly (str tmp))
                    lifecycle/resolve-project  (fn [_] ["brian" {:directory (str tmp)}])
                    lifecycle/worktrees-dir    (fn [_ _] (str (fs/path tmp "worktrees")))]
        (let [real   (str (fs/path tmp "worktrees" "impl-x"))
              linked (str (fs/path tmp "worktrees" "run-triage"))
              target (str (fs/create-dirs (str (fs/path tmp "checkout"))))]
          (fs/create-dirs real)
          (fs/create-sym-link linked target)
          (is (= :heavy (lifecycle/session-weight "impl-x" {:project "brian"}))
              "a real worktree ⇒ a full session, even with no profile snapshot")
          (is (= :light (lifecycle/session-weight "run-triage" {:project "brian"}))
              "a symlinked worktree is the :lite shape")))
      (finally (fs/delete-tree tmp)))))

(deftest session-weight-answers-unknown-rather-than-throwing
  ;; The daemon's orphan sweep calls this per live session. An unresolvable
  ;; project must degrade to "unknown", not abort the adoption invariant.
  (is (nil? (lifecycle/session-weight "whatever" {:project "no-such-project"}))))

;; ── advancing a remote ref ──────────────────────────────────────────────────
;;
;; Every string below was captured from jj 0.45 rather than imagined. The three
;; exit-0 cases are the point: a landing recorded on exit status alone would be
;; recorded for a bookmark that was never pushed.

(deftest a-push-that-moved-the-remote-advanced
  (is (= {:outcome :advanced}
         (lifecycle/classify-push
          {:exit 0
           :out "Changes to push to origin:\n  bookmark: main [move forward from a1 to b2]\n"
           :err ""}))))

(deftest a-remote-that-already-held-the-revision-is-not-a-failure
  ;; A retry after a crash between the push and the first ledger append finds
  ;; exactly this. Treating it as "did not move" would leave that landing
  ;; unrecorded forever.
  (is (= {:outcome :already-there}
         (lifecycle/classify-push
          {:exit 0 :out "" :err "Bookmark main@origin already matches main\nNothing changed.\n"}))))

(deftest a-bookmark-that-does-not-exist-is-not-a-successful-push
  ;; jj exits 0 and prints "Nothing changed." here, exactly as it does when the
  ;; remote already matched — so this is the case exit status cannot see.
  (is (= :no-such-bookmark
         (:outcome (lifecycle/classify-push
                    {:exit 0 :out ""
                     :err "Warning: No matching bookmarks for names: main\nNothing changed.\n"})))))

(deftest a-non-zero-exit-is-rejected-and-carries-what-jj-said
  (let [r (lifecycle/classify-push
           {:exit 1 :out "" :err "Error: Refusing to push a bookmark that moved backwards\n"})]
    (is (= :rejected (:outcome r)))
    (is (str/includes? (:detail r) "moved backwards"))))

(deftest an-output-shape-nobody-recognises-is-refused-rather-than-assumed-good
  ;; Failing closed: a landing is what gets recorded on the strength of this.
  (is (= :rejected (:outcome (lifecycle/classify-push {:exit 0 :out "???" :err ""})))))

;; destroy! used to delete the instance state dir whatever its stop left behind,
;; so a REPL that survived the stop, or could not be shown to be the session's,
;; lost the pid file that was its only record.

(defn- destroy-with-pid-left!
  "destroy! a session whose stop leaves `left` pid files; true when its state
   dir survived."
  [left]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-home            (constantly (str tmp))
                    nido.platform.core/log-step             (constantly nil)
                    lifecycle/resolve-project               (constantly ["p" {}])
                    lifecycle/with-context                  (fn [_ _] {:project-dir (str tmp) :project-name "p" :wt-path (str tmp "/wt")
                                                                       :name "wt" :own-path (str tmp "/wt") :worktrees-dir (str tmp)
                                                                       :branch "b" :instance-id "p--s"})
                    engine/refuse-backing-worktree!         (fn [& _] nil)
                    engine/read-profile-for-session         (constantly {:worktree {:strategy :symlink}})
                    lifecycle/remove-symlink-worktree!      (fn [_] nil)
                    nido.session.links/delete-links!        (fn [_] nil)]
        (let [dir (nido.session.state/instance-state-dir "p--s")]
          (fs/create-dirs dir)
          (doseq [n left] (spit (str (fs/path dir (str n ".pid"))) "4242"))
          (lifecycle/destroy! "s" {})
          (fs/exists? dir)))
      (finally (fs/delete-tree tmp)))))

(deftest destroy-keeps-the-state-of-a-process-its-stop-left-running
  (is (true? (destroy-with-pid-left! ["repl"])) "the pid file and its dir stay")
  (is (false? (destroy-with-pid-left! [])) "with nothing left on record, the dir goes"))

(deftest destroy-leaves-the-test-database-of-a-runtime-others-are-on
  ;; The runtime's test database is the one its REPL reads, so a sibling on it is still using it.
  (let [tmp     (fs/create-temp-dir)
        dropped (atom [])]
    (try
      (with-redefs [nido.platform.core/nido-home            (constantly (str tmp))
                    nido.platform.core/log-step             (constantly nil)
                    lifecycle/resolve-project               (constantly ["p" {}])
                    lifecycle/with-context                  (fn [_ _] {:project-dir (str tmp) :project-name "p" :wt-path (str tmp "/wt")
                                                                       :name "wt" :own-path (str tmp "/wt") :worktrees-dir (str tmp)
                                                                       :branch "b" :instance-id "p--ws-1"})
                    engine/refuse-backing-worktree!         (fn [& _] nil)
                    engine/read-profile-for-session         (constantly {:worktree {:strategy :symlink}})
                    engine/read-session-edn                 (constantly {:services [{:name :test-db :type :test-pg}]})
                    nido.session.test-pg/drop-session-db!   (fn [_ m] (swap! dropped conj (:instance-id m)))
                    nido.session.lifecycle/test-cluster?    (constantly true)
                    nido.platform.admission/admit!          (fn [kind _] {:id "l" :kind kind})
                    nido.platform.admission/release!        (constantly nil)
                    lifecycle/remove-symlink-worktree!      (fn [_] nil)
                    nido.session.links/delete-links!        (fn [_] nil)]
        (with-redefs [engine/sessions-on (constantly ["other"])]
          (lifecycle/destroy! "s" {})
          (is (= ["p--s"] @dropped)
              "its own test database goes; a sibling still on the runtime keeps the runtime's"))
        (reset! dropped [])
        (with-redefs [engine/sessions-on (constantly [])]
          (lifecycle/destroy! "s" {})
          (is (= ["p--s" "p--ws-1"] @dropped) "the last session off the runtime drops the runtime's too")))
      (finally (fs/delete-tree tmp)))))

(deftest a-departure-whose-restart-fails-is-kept-under-the-member-it-restarts-for
  ;; A down and a destroy of the last session that wanted services both restart the runtime for the
  ;; others: the failed start is the remaining member's, with none of the leaver's options.
  (let [tmp  (fs/create-temp-dir)
        ;; what its profile says it is: a link to a shared checkout, which holds no work of its own
        wt   (str (fs/create-sym-link (fs/path tmp "wt") (fs/create-dirs (fs/path tmp "shared"))))
        kept (atom [])]
    (try
      (with-redefs [nido.platform.core/nido-home     (constantly (str tmp))
                    nido.platform.core/log-step      (constantly nil)
                    lifecycle/resolve-project        (constantly ["p" {}])
                    lifecycle/with-context           (fn [_ _] {:project-dir (str tmp) :project-name "p" :wt-path wt
                                                                :name "wt" :own-path wt :worktrees-dir (str tmp)
                                                                :branch "b" :instance-id "p--ws-1"})
                    engine/departure-restarts?       (constantly true)
                    engine/resolve-instance-id       (constantly "p--ws-1")
                    engine/stop-session!             (fn [_] (throw (ex-info "no JVM" {})))
                    engine/sessions-on               (constantly ["other"])
                    engine/refuse-backing-worktree!  (fn [& _] nil)
                    engine/read-session-edn          (constantly {:services []})
                    engine/read-profile-for-session  (fn [_ n] (if (= "other" n)
                                                                 {:services [:repl]}
                                                                 {:worktree {:strategy :symlink}}))
                    nido.session.state/read-session  (constantly {:members {wt "wt" "/w/other" "other"}})
                    nido.session.failure/record!     (fn [m _] (swap! kept conj m) {:id "f1"})
                    nido.platform.admission/admit!   (fn [kind _] {:id "l" :kind kind})
                    nido.platform.admission/release! (constantly nil)
                    lifecycle/remove-symlink-worktree! (fn [_] nil)
                    nido.session.links/delete-links! (fn [_] nil)]
        (is (thrown-with-msg? Exception #"no JVM" (lifecycle/down! "wt" {:project "p" :path wt})))
        (lifecycle/destroy! "wt" {:project "p" :path wt})
        (is (= [[:down "other" {:project "p" :profile {:services [:repl]}}]
                [:destroy "other" {:project "p" :profile {:services [:repl]}}]]
               (mapv (juxt :verb :session :opts) @kept))
            "a destroy goes on, and still keeps the failed restart")
        (with-redefs [engine/stop-session!         (fn [_] (throw (StackOverflowError. "no JVM")))
                      nido.session.failure/record! (constantly nil)]
          (lifecycle/destroy! "wt" {:project "p" :path wt})
          (is (not (fs/exists? (nido.session.state/session-profile-path "p" "wt")))
              "nor does an Error no record could be kept of stop it")))
      (finally (fs/delete-tree tmp)))))

(deftest a-kept-failure-keeps-no-runtime-key
  ;; Whoever restores a failed start asks nido which workstream holds the session then; a key kept
  ;; from the failed start could name a workstream that has since let it go.
  (let [kept (atom nil)]
    (with-redefs [nido.session.failure/record! (fn [m _] (reset! kept m) {:id "f1"})]
      (is (thrown? clojure.lang.ExceptionInfo
                   (#'lifecycle/keeping-failure :up "s" {:project "p" :runtime-key "ws-1" :base "main"}
                                                {:project-name "p" :instance-id "p--ws-1"} true
                                                #(throw (ex-info "boom" {}))))))
    (is (= {:project "p" :base "main"} (:opts @kept)))))

(deftest a-background-boot-is-handed-the-clutch-it-boots-for
  ;; It runs from nido's checkout, which may lie outside the home, so it would resolve no clutch
  ;; from its cwd.
  (let [captured (atom nil)]
    (with-redefs [nido.platform.clutch/current (constantly [:clutch {:name "t" :home "/tmp/m-t" :machine "/tmp/m"}])
                  babashka.fs/create-dirs      (fn [& _] nil)
                  nido.platform.launch/operator-enclosure (constantly {:id "operator:clutch"})
                  nido.platform.launch/start-owned! (fn [enc argv streams ends]
                                                      (reset! captured {:enc enc :argv argv :ends ends})
                                                      {:started true :pid 4242})]
      (is (= 4242 (#'lifecycle/spawn-boot! "s" {:project-name "p" :instance-id "i"} {})))
      (is (= :enclosure (:ends @captured)) "it outlives the process that started it")
      (is (= ["env" "NIDO_HOME=/tmp/m-t" "NIDO_MACHINE=/tmp/m"] (subvec (:argv @captured) 0 3))))))
