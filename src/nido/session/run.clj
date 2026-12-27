(ns nido.session.run
  "Run a project-declared :project-commands entry inside a session's worktree.
   The generic 'adopt a target-project command' primitive: nido resolves where
   to run (the session worktree) and forwards the command via nido.session.commands;
   the command's behaviour and output belong to the target project.

   A command declaring `:checkout :committed` runs instead in a throwaway git
   checkout of the session's committed tip, reachable as {{session.checkout}}.
   A jj-workspace worktree nests inside the colocated source repo, and one jj made
   without a git worktree of its own (every workspace before jj 0.47) leaves git
   run in it bound to the PARENT repo. Either way its git index is not the
   session's committed tip, so a command that needs `git` to see exactly those
   files as a checkout of their own (brian's CI lists its image context with
   `git ls-files`) gets them from this checkout."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.admission :as admission]
   [nido.platform.core :as core]
   [nido.platform.docker-gate :as docker-gate]
   [nido.platform.enclosure.container :as container]
   [nido.platform.launch :as launch]
   [nido.platform.lock :as lock]
   [nido.platform.vcs-guard :as vcs-guard]
   [nido.session.commands :as commands]
   [nido.platform.config :as config]
   [nido.session.engine :as engine]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.service-job :as service-job]
   [nido.platform.project :as project]
   [nido.session.state :as state]))

(defn ^{:malli/schema [:=> [:cat :project/id :Path :string :Path] :map]}
  session-context
  "Substitution context for a session-scoped project-command. Adds the
   :session layer (so commands can template {{session.worktree}}) on top of
   the :project layer the existing template steps already use."
  [project-name project-dir session-name worktree]
  {:project {:name project-name :dir project-dir}
   :session {:name session-name :worktree worktree}})

(defn- below
  "The names on the way from the directory `root` down to `dir`, once per way of matching the two —
   each as named, then as resolved — that puts `dir` under `root`, each with that form of `root`."
  [root dir]
  (let [forms (fn [p] (distinct [(fs/normalize (fs/absolutize p)) (fs/path (lifecycle/canonical p))]))]
    (for [d (forms dir), r (forms root)
          :when (and (fs/starts-with? d r) (not= d r))]
      [r (mapv str (fs/relativize r d))])))

(defn- home-session
  "The [project session] whose session home holds `dir`, or nil: the deepest directory on the way
   down that carries a `worktree` link, no link followed, so what lies below it — `worktree/src`,
   `.claude` — is no part of the session's name."
  [dir]
  (some (fn [[root names]]
          (let [at (fn [i] (apply fs/path root (subvec names 0 i)))
                i  (->> (range 1 (inc (count names)))
                        (take-while #(not (fs/sym-link? (at %))))
                        (filter #(and (<= 2 %) (fs/exists? (fs/path (at %) "worktree") {:nofollow-links true})))
                        last)]
            (when i [(first names) (str/join "/" (subvec names 1 i))])))
        (below (state/sessions-root) dir)))

(defn- retained-session
  "The [project session] whose worktree holds `dir`, read from the disk alone, since a stopped
   session keeps its worktree but not its registry entry: the outermost checkout under a project's
   worktrees directory on the way down to `dir`. Nil when there is none."
  [dir]
  (some (fn [[project {:keys [directory]}]]
          (some (fn [[root names]]
                  (some (fn [i]
                          (let [at (apply fs/path root (subvec names 0 i))]
                            (when (some #(fs/exists? (fs/path at %)) [".jj" ".git"])
                              [project (str/join "/" (subvec names 0 i))])))
                        (range 1 (inc (count names)))))
                (below (lifecycle/worktrees-dir project directory) dir)))
        (config/read-projects)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:tuple :project/id :string]]]}
  session-at
  "The [project session] the directory `dir` is in — its home or its worktree, running or stopped —
   or nil. A directory named under a session home is that home's session, whatever it links to."
  [dir]
  (or (home-session dir)
      (when-let [{:keys [project session]} (lifecycle/session-from-cwd dir)] [project session])
      (retained-session dir)))

(defn- resolve-project-dir
  [project-name]
  (or (get-in (config/read-projects) [project-name :directory])
      (throw (ex-info (str "Project not registered: " project-name)
                      {:hint "Run `bb nido:project:add <name> <directory>` first."
                       :project-name project-name}))))

(def ^:private vcs-ms
  "The deadline of one git or jj command a committed checkout is made or removed with."
  600000)

(defn- sh!
  "Run argv in `dir`, returning its trimmed stdout. Throws on a non-zero exit,
   naming the command and its stderr."
  [dir & argv]
  (let [r (launch/sh! {:dir (str dir) :timeout-ms vcs-ms} argv)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str (str/join " " argv) " failed in " dir ": " (str/trim (:err r)))
                      {:reason :checkout :dir (str dir) :argv (vec argv) :err (:err r)})))
    (str/trim (:out r))))

(defn ^{:malli/schema [:=> [:cat :Path]
                       [:map [:git-dir :string] [:commit :string] [:dirty [:maybe :string]]]]}
  committed-tip
  "What a committed checkout of `worktree` is made from: the git directory that
   holds its commits, the commit, and — when the working copy carries changes no
   commit holds — the listing of those changes (nil when clean).

   For a jj workspace the commit is `@` after jj has snapshotted the files, so
   on a clean working copy its tree is exactly the files on disk. Untracked but
   ignored files are in no commit, and so in no checkout."
  [worktree]
  (if (fs/exists? (fs/path worktree ".jj"))
    ;; `jj diff -s` first: it snapshots, so `@` read after it is the tree on disk.
    (let [dirty (not-empty (sh! worktree "jj" "diff" "-s"))]
      {:dirty   dirty
       :commit  (sh! worktree "jj" "log" "-r" "@" "--no-graph" "-T" "commit_id")
       :git-dir (sh! worktree "jj" "git" "root")})
    {:dirty   (not-empty (sh! worktree "git" "status" "--porcelain"))
     :commit  (sh! worktree "git" "rev-parse" "HEAD")
     :git-dir (sh! worktree "git" "rev-parse" "--path-format=absolute" "--git-common-dir")}))

(defn ^{:malli/schema [:=> [:cat :project/id :string :Path] :Path]}
  checkout-root
  "Where one run's committed checkout of `worktree` is made. In nido's runtime, on the code
   volume in the temporary directory the clutch's CI gate gives the asker working in `worktree`
   (`docker-gate/ci-tmpdir`): a project command bind-mounts the checkout's files into CI's
   containers, and that gate binds only under the asker's own worktree and that directory. On a
   host, under nido's home, which Docker Desktop shares by default."
  [project-name session-name worktree]
  (let [run (str (System/currentTimeMillis) "-" (rand-int 1000000))]
    (if (container/runtime?)
      (str (fs/path (docker-gate/ci-tmpdir "/nido/code" (str worktree)) "run-checkouts" run))
      (str (fs/path (core/nido-home) "run-checkouts" project-name session-name run)))))

(defn- git-at [git-dir & args]
  ;; hooksPath off: a checkout made for one command must run none of the
  ;; project's hooks (brian's post-checkout/commit hooks expect a dev tree).
  (apply sh! (core/nido-home) "git" (str "--git-dir=" git-dir) "-c" "core.hooksPath=/dev/null" args))

(defn- keep-outputs!
  "Copy each path in `keep` (relative) from `dir` into `worktree`, replacing what
   the worktree had there; a path the command did not write is skipped. Never
   throws: a failed copy must not stop the checkout being removed."
  [dir worktree keep]
  (doseq [rel keep
          :let [from (fs/path dir rel) to (fs/path worktree rel)]
          :when (fs/exists? from)]
    (try
      (fs/delete-tree to)
      (some-> (fs/parent to) fs/create-dirs)
      (if (fs/directory? from)
        (fs/copy-tree from to {:replace-existing true})
        (fs/copy from to {:replace-existing true}))
      (catch Exception e
        (binding [*out* *err*]
          (println (str "nido: could not keep " rel " from the checkout: " (ex-message e))))))))

(defn ^{:malli/schema [:=> [:cat :project/id :string :Path [:sequential :string] [:=> [:cat :Path] :any]] :any]}
  with-committed-checkout*
  "Call (f checkout-dir) with a detached git worktree of `worktree`'s committed
   tip, removing it afterwards whatever f does; one whose run is killed first is removed with its CI
   Job's end, which can tell by the lock held here (`container/checkout-lock`). The checkout's directory has the
   worktree's basename, so a command that names things after its checkout's
   directory names them as it would in the worktree.

   `keep` names paths, relative to the checkout, that the command writes for a
   reader to open afterwards (test reports); they are copied into the worktree
   before the checkout goes, so they land where they did when the command ran
   there. They should be paths the project ignores, or the copy dirties the
   working copy the next run is gated on.

   Refuses a dirty working copy — prints its changes and returns {:exit 1}
   without calling f: the checkout would silently drop them, and a command run
   on it would report on code nobody committed."
  [project-name session-name worktree keep f]
  (let [{:keys [dirty commit git-dir]} (committed-tip worktree)]
    (if dirty
      (do (binding [*out* *err*]
            (println (str "nido: working copy is dirty — commit your changes first. This command "
                          "runs on a checkout of the committed tip, which would not hold them:"))
            (println dirty))
          {:exit 1})
      (let [root (checkout-root project-name session-name worktree)
            dir  (str (fs/path root (fs/file-name worktree)))]
        (lock/with-lock* (container/checkout-lock (str (fs/file-name root))) (str "a checkout of " session-name) {}
         (fn []
        (fs/create-dirs root)
        (try
          (core/log-step (str "Checking out " (subs commit 0 (min 12 (count commit)))
                              " at " dir))
          (git-at git-dir "worktree" "add" "--detach" "--quiet" dir commit)
          (f dir)
          (finally
            (keep-outputs! dir worktree keep)
            (try (git-at git-dir "worktree" "remove" "--force" dir)
                 (catch Exception _ nil))
            (fs/delete-tree root)
            (try (git-at git-dir "worktree" "prune") (catch Exception _ nil))))))))))

(defn ^{:malli/schema [:=> [:cat [:tuple :project/id :any] :Path [:sequential :string] :map] [:tuple [:sequential :string] :map]]}
  ci-job
  "The argv and runner options a CI command — one whose declaration says `:ci-gate true` — runs
   with as its Job, given the `argv` and `opts` its runner was handed: working in the session's
   `worktree`, so it runs in the session's image (the image recorded for that worktree) and its
   directory is the CI gate's scope — where the gate lets it bind from — opened with :ci caps, so it
   is on the CI gate's network with the gate as DOCKER_HOST, and naming its `command` ([project ref]),
   by whose declaration the core says what one of its containers may take; changing, as it starts, into the
   directory the command runs in (`opts` :dir, a committed checkout under the gate's temporary
   directory for the worktree), else the worktree. Pure."
  [command worktree argv opts]
  [(into ["bash" "-c" "cd \"$1\" && shift && exec \"$@\"" "nido-ci" (str (or (:dir opts) worktree))] argv)
   (-> opts (assoc :dir (str worktree)) (update :caps assoc :ci true :ci-command command))])

(defn- command-runner
  "The runner of `ref`, declared `cmd-def`, as the :test-suite Job it is — when it is project
   `project-name`'s declared test suite ({:project-command ref} under :test-command), or its CI
   (`:ci-gate true`), which runs as a CI Job (`ci-job`) in `worktree` [jobs-by-type] — else nil."
  [project-name ref cmd-def worktree]
  (let [suite? (= ref (:project-command (project/test-command project-name)))
        ci?    (true? (:ci-gate cmd-def))]
    (when (or suite? ci?)
      (let [r (or (service-job/command-runner :test-suite)
                  (throw (ex-info (str "No job port is bound in this process: " (name ref) " is "
                                       project-name "'s " (if ci? "CI" "test suite")
                                       ", run only as a :test-suite Job")
                                  {:reason :no-job-port :ref ref})))]
        (if ci?
          (fn [argv opts] (apply r (ci-job [project-name ref] worktree argv opts)))
          r)))))

(defn- reserve!
  "Wait until the machine's containers have room for the `:memory` command `ref` declares, saying on
   stderr what it waits for, and hold that room until this process ends. A command declaring none
   waits for nothing, and neither does a project's CI (`:ci-gate true`): its Job requests that memory,
   which would be counted twice. Its own deadline starts only after."
  [ref cmd-def]
  (when-let [bytes (when-not (:ci-gate cmd-def) (commands/memory-bytes ref cmd-def))]
    (let [say (fn [& xs] (binding [*out* *err*] (println (str "nido: " (apply str xs))) (flush)))
          t0  (System/currentTimeMillis)
          waited? (volatile! false)]
      (admission/reserve-container!
       {:memory-bytes bytes
        :on-wait (fn [why]
                   (vreset! waited? true)
                   (say (name ref) " waits for " (:memory cmd-def) " of memory — " why))})
      (when @waited?
        (say (name ref) " has its memory after " (quot (- (System/currentTimeMillis) t0) 1000) " s")))))

(defn ^{:malli/schema [:function [:=> [:cat :project/id :string :any] :any]
                       [:=> [:cat :project/id :string :any [:map-of :string :string]] :any]
                       [:=> [:cat :project/id :string :any [:map-of :string :string]
                             [:maybe [:sequential :string]]] :any]]}
  run-command-in-session!
  "Resolve the session worktree and run the named :project-commands entry there
   with live (inherited) IO — as a :test-suite Job when it is the project's declared
   test suite or its CI (`command-runner`) — with `extra-env` added to its environment when given —
   the shell it starts is given an environment built from this process's own, so a
   caller that must hand the command a variable (a test-slot hold) passes it here — and `args`,
   words, handed to the command after its own. One declaring a `:memory` starts once the machine's
   containers have room for that much, which this process then holds until it ends (`reserve!`):
   a process runs one such command.
   Returns the command's result map (:exit ...).
   Throws, running nothing, in a container that holds the clutch's credentials — the cli's — unless
   the command is the suite or the CI, whose Job is a container of its own.
   Throws if the project is unregistered, the worktree is missing, or the ref
   is not a declared command. A command with `:checkout :committed` runs with
   {{session.checkout}} bound to a checkout of the committed tip, and copies
   the paths its `:keep` names back into the worktree; see
   with-committed-checkout*."
  ([project-name session-name ref]
   (run-command-in-session! project-name session-name ref {}))
  ([project-name session-name ref extra-env]
   (run-command-in-session! project-name session-name ref extra-env nil))
  ([project-name session-name ref extra-env args]
  (let [project-dir (resolve-project-dir project-name)
        worktree    (lifecycle/worktree-path project-name project-dir session-name)]
    (when-not (fs/exists? worktree)
      (throw (ex-info (str "Worktree not found for " project-name "/" session-name)
                      {:worktree worktree
                       :hint "Bring the session up first: bb nido:session:up :project <p> <session>"})))
    (let [session-edn (engine/load-session-edn project-name)
          commands    (:project-commands session-edn)
          cmd-def     (commands/resolve-command commands ref)
          runner      (command-runner project-name ref cmd-def worktree)
          context     (session-context project-name project-dir session-name worktree)
          _           (when (and (nil? runner) (vcs-guard/holds-secrets?))
                        (throw (ex-info (str "`" (name ref) "` runs the project's own programs, which none does beside the"
                                             " clutch's credentials, as here: run it in the session — `nido shell :project "
                                             project-name " " session-name "`, then `nido run " (name ref) "`")
                                        {:reason :beside-credentials :project project-name :session session-name :ref ref})))
          run!        (fn [ctx]
                        (reserve! ref cmd-def)
                        (commands/run-command! commands ref ctx
                                               (cond-> {:continue? true :out :inherit :err :inherit
                                                        :extra-env extra-env :args args
                                                        :memory-reserved? true}
                                                 runner (assoc :runner runner))))]
      (case (:checkout cmd-def)
        nil        (run! context)
        :committed (with-committed-checkout* project-name session-name worktree
                     (vec (:keep cmd-def))
                     #(run! (assoc-in context [:session :checkout] %)))
        (throw (ex-info (str "Unknown :checkout for project-command " ref)
                        {:ref ref :checkout (:checkout cmd-def)
                         :hint "The only :checkout nido knows is :committed."})))))))
