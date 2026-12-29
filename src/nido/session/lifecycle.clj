(ns nido.session.lifecycle
  "Bundled per-session workflow: a single command creates a worktree,
   starts an isolated nido session against it, and the inverse tears it
   all down. Sessions are named (the name is the git branch / jj bookmark
   and the leaf path under the project's worktrees directory by default).
   Which runtime a session is on is the engine's: it is keyed by the key a caller passes, else
   the one the session is up under, else the session's own name (see `with-context`).

   Worktree backend depends on the source VCS:
   - jj-colocated source (has `.jj/repo/`) → `jj workspace add` produces a
     jj-only workspace (`.jj/` inside, no `.git/`). Agents in the worktree
     use `jj st` / `jj log` / `jj git push`.
   - plain git source → `git worktree add` (legacy path).
   `destroy!` detects the layer per worktree, so legacy git worktrees keep
   tearing down with `git worktree remove` even after the source becomes
   jj-colocated.

   The worktree is an implementation detail — what the user manages here is
   the *session*: one container of nido's runtime (`nido.session.container`).
   Lifecycle:

     up       — create worktree (if missing) + bring the session's container and its
                project's services up; idempotent
     down     — stop the container, leave worktree + state on disk
     reset    — stop, release the session's copies of its project's services, up
     destroy  — remove the container, release its copies, remove the worktree
     status   — print state for one named session
     list-all — list all sessions for a project

   In nido's runtime every verb that makes runtime commands — up, down, restart, reset, destroy,
   a project service's — runs in a verb container of its own (`nido.platform.runtime/
   start-session-verb!`): detached from whoever asked, so neither a core upgrade nor a closed
   terminal ends a bring-up half done, and reaching the runtime through nido's gate. Whoever calls
   a verb — the core, intake, the dashboard, the TUI, a chat, a recovery's Job, a person's cli —
   starts one: directly where it reaches the runtime, through the core (the job port's
   `:session-verb`) where it does not. It runs the verb here, in that container (NIDO_VERB names
   it), and the caller waits on its exit, printing its output, or — `:wait false` — returns as it
   starts."
  (:refer-clojure :exclude [reset!])
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.desk :as desk]
   [nido.platform.enclosure.container :as container]
   [nido.platform.io :as io]
   [nido.platform.jj :as pjj]
   [nido.platform.vcs-guard :as vcs-guard]
            [nido.platform.launch :as launch]
   [nido.platform.lock :as lock]
   [nido.platform.presence :as presence]
   [nido.platform.process :as proc]
   [nido.platform.runtime :as runtime]
   [nido.session.container :as csession]
   [nido.session.declared :as declared]
   [nido.session.agent-guidance :as agent-guidance]
   [nido.session.engine :as engine]
   [nido.session.failure :as failure]
   [nido.session.launcher :as launcher]
   [nido.session.links :as links]
   [nido.session.profiles :as profiles]
   [nido.session.run-link :as run-link]
   [nido.session.service-job :as service-job]
   [nido.session.state :as state]))

;; ---------------------------------------------------------------------------
;; Project & worktree path resolution
;; ---------------------------------------------------------------------------

(defn- abs-path [s]
  (str (fs/normalize (fs/absolutize s))))

(defn- inside? [child parent]
  (str/starts-with? (abs-path child) (abs-path parent)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :project/id]]}
  resolve-project
  "Resolve the active nido project. Order:
     1. explicit :project opt
     2. cwd is at or inside a registered project's :directory
     3. exactly one project registered → use it
   Returns [project-name {:directory ... ...}]."
  [opts]
  (let [projects (config/read-projects)
        explicit (some-> (:project opts) name)
        cwd (System/getProperty "user.dir")
        from-cwd (some (fn [[name entry]]
                         (when (inside? cwd (:directory entry)) name))
                       projects)
        single (when (= 1 (count projects)) (first (keys projects)))
        chosen (or explicit from-cwd single)]
    (when-not chosen
      (throw (ex-info "Could not resolve project — pass :project <name>."
                      {:registered (vec (keys projects))})))
    (when-not (contains? projects chosen)
      (throw (ex-info (str "Unknown project: " chosen)
                      {:registered (vec (keys projects))})))
    [chosen (get projects chosen)]))

(defn ^{:malli/schema [:=> [:cat :project/id :Path] :Path]}
  worktrees-dir
  "Base directory for this project's worktrees. Resolution:
     - session.edn :worktrees-dir absolute path or `~/...` → used as-is
     - session.edn :worktrees-dir relative path             → resolved
                                                              against project-dir
     - unset                                                → default
                                                              <parent>/<project>-worktrees
   The relative form lets a project keep its worktrees inside its own
   checkout (e.g. \".worktrees\" so files like .claude/ apply to them).

   `:worktrees-dir` is optional, so this reads session.edn softly: a registered
   but unconfigured project (no session.edn) resolves to the default rather than
   throwing, which keeps read-only enumeration (the TUI project list / board)
   alive. Booting such a session still fails loudly in `load-session-edn`."
  [project-name project-dir]
  (let [session-edn (engine/read-session-edn project-name)
        configured (:worktrees-dir session-edn)]
    (cond
      (and configured (or (str/starts-with? configured "/")
                          (str/starts-with? configured "~")))
      (str (fs/expand-home configured))

      configured
      (str (fs/path project-dir configured))

      :else
      (str (fs/path (str (fs/parent project-dir))
                    (str project-name "-worktrees"))))))

(defn ^{:malli/schema [:=> [:cat :project/id :Path :string] :Path]}
  worktree-path
  "Filesystem path for a named session's worktree."
  [project-name project-dir name]
  (str (fs/path (worktrees-dir project-name project-dir) name)))

(defn ^{:malli/schema [:=> [:cat :any] :Path]}
  canonical
  "Absolute, symlink-resolved path string. Falls back to abs-path when the
   path doesn't exist on disk (e.g. in tests / not-yet-created dirs)."
  [p]
  (try (str (fs/canonicalize p))
       (catch Exception _ (abs-path p))))

(defn ^{:malli/schema [:=> [:cat [:? :any]] [:maybe :map]]}
  session-from-cwd
  "Resolve which session a cwd belongs to via the worktree-keyed registry
   (longest-prefix wins), deriving the session name by relativizing the
   matched worktree path against the project's worktrees-dir. Home-independent.
   Returns {:project :session :worktree :instance-id} or nil.

   Nil whenever the registry cannot NAME the session the caller is standing in.
   Callers guard on nil and fall back to what they were given; none can guard
   against a confident wrong answer, which is what a session name escaping its
   worktrees-dir — `..`, `../nido` — used to be. Such a name reaches no
   workstream, no state dir and no session home, so every write keyed on it
   lands nowhere and reports success."
  ([] (session-from-cwd (System/getProperty "user.dir")))
  ([cwd]
   (let [cwd*     (str (canonical cwd) "/")
         projects (config/read-projects)
         ;; One session.edn read per project rather than per registry entry —
         ;; a project's lite sessions all canonicalize to the same root, so the
         ;; same base is asked for repeatedly within one resolution.
         base-of  (memoize
                   (fn [project]
                     (canonical (worktrees-dir project
                                               (:directory (get projects project))))))
         match    (->> (state/read-registry)
                       (filter
                        (fn [[wt entry]]
                          (let [project (:project-name entry)
                                wt*     (canonical wt)]
                            (and
                             ;; Only entries for a registered project are
                             ;; resolvable nido sessions; skip foreign/legacy
                             ;; entries (e.g. a codex worktree with
                             ;; :project-name nil) so cwd inside one resolves to
                             ;; nil rather than crashing in worktrees-dir /
                             ;; load-session-edn.
                             (get projects project)
                             (str/starts-with? cwd* (str wt* "/"))
                             ;; A `:lite` worktree is a symlink to the project
                             ;; checkout, so it canonicalizes to the checkout
                             ;; ROOT — which prefixes every worktree the project
                             ;; owns, and is the identical path for every lite
                             ;; session running at once. Such an entry answers
                             ;; the bare checkout, and every worktree under it,
                             ;; with a session picked arbitrarily from the ones
                             ;; that tied. Containment is what refuses it.
                             (str/starts-with? wt* (str (base-of project) "/"))))))
                       (sort-by (fn [[wt _]] (count (canonical wt))))
                       last)]
     (when match
       (let [[wt entry] match
             project (:project-name entry)]
         {:project     project
          :session     (str (fs/relativize (base-of project) (canonical wt)))
          :worktree    wt
          :instance-id (:instance-id entry)})))))

;; ---------------------------------------------------------------------------
;; Git worktree primitives
;; ---------------------------------------------------------------------------

(def ^:private vcs-ms
  "The deadline of one git or jj command a session's checkout is made or removed with: a fetch,
   a worktree or workspace add, a read."
  600000)

(defn- git!
  "Run a git command in project-dir, with `env` added and `in` on its stdin when given. Throws on
   non-zero exit unless :continue?."
  [project-dir args & {:keys [continue? env in] :or {continue? false}}]
  (let [result (apply launch/sh! (cond-> {:dir project-dir :timeout-ms vcs-ms}
                                   env (assoc :env env)
                                   in  (assoc :in in))
                      "git" args)]
    (when (and (not continue?) (not (zero? (:exit result))))
      (throw (ex-info (str "git " (str/join " " args) " failed")
                      {:exit (:exit result) :err (:err result)})))
    result))

(defn- branch-exists? [project-dir branch]
  (zero? (:exit (git! project-dir
                      ["rev-parse" "--verify" "--quiet"
                       (str "refs/heads/" branch)]
                      :continue? true))))

(defn- fetch-base!
  "If base is an origin/* ref, fetch it so the worktree branches from the
   fresh upstream tip. For local refs, no-op. Best-effort: a failed fetch
   logs a warning rather than aborting (so offline work still functions)."
  [project-dir base]
  (when-let [[_ remote-branch] (re-matches #"origin/(.+)" base)]
    (core/log-step (str "git fetch origin " remote-branch))
    (let [r (git! project-dir ["fetch" "origin" remote-branch] :continue? true)]
      (when-not (zero? (:exit r))
        (core/log-step (str "warning: fetch failed, using local " base
                            (when-let [e (:err r)] (str " — " (str/trim e)))))))))

(defn- create-git-worktree!
  "Create a git worktree at wt-path. Checks out branch if it exists locally,
   otherwise creates a new branch from base."
  [project-dir wt-path branch base]
  (fs/create-dirs (str (fs/parent wt-path)))
  (if (branch-exists? project-dir branch)
    (do
      (core/log-step (str "git worktree add " wt-path " " branch " (existing branch)"))
      (git! project-dir ["worktree" "add" wt-path branch]))
    (do
      (fetch-base! project-dir base)
      (core/log-step (str "git worktree add " wt-path " -b " branch " " base))
      (git! project-dir ["worktree" "add" wt-path "-b" branch base]))))

(defn- present?
  "Whether anything is at `path` itself, a symlink whose target is gone included. Throws where that
   cannot be told: what goes with a worktree goes only once it is known to be gone."
  [path]
  (or (fs/sym-link? path) (presence/present? path)))

(defn ^{:malli/schema [:=> [:cat :Path :Path] :any]}
  create-symlink-worktree!
  "Symlink wt-path to an existing checkout at target. Refuses if target
   is missing — we never silently point at non-existent code. Replaces a
   stale symlink at wt-path if one exists."
  [wt-path target]
  (when-not (fs/exists? target)
    (throw (ex-info (str "Symlink worktree target does not exist: " target)
                    {:wt-path wt-path :target target})))
  (fs/create-dirs (str (fs/parent wt-path)))
  (when (present? wt-path)
    (fs/delete wt-path))
  (fs/create-sym-link wt-path target)
  wt-path)

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  remove-symlink-worktree!
  "Delete the symlink at wt-path, whether or not its target is still there. Refuses to
   recurse — the symlink target is shared state we never own. Safe no-op if wt-path doesn't
   exist or isn't a symlink (prevents accidental deletion of real dirs)."
  [wt-path]
  (when (fs/sym-link? wt-path)
    (fs/delete wt-path)))

(defn- remove-git-worktree!
  "Remove a git worktree. Forced (dev worktrees often have local edits). One git will not remove —
   its `.git` is missing or names nothing, or someone locked it (`git worktree lock`), which one
   --force does not override — stays on disk, its branch with it; answers what git said then, else
   nil. Optionally also delete the named branch."
  [project-dir wt-path branch delete-branch?]
  (let [err (when (fs/exists? wt-path)
              (core/log-step (str "git worktree remove --force " wt-path))
              (:err (git! project-dir ["worktree" "remove" "--force" wt-path] :continue? true)))]
    (if (fs/exists? wt-path)
      (str "git said: " (str/trim (str err)))
      (when delete-branch?
        (core/log-step (str "git branch -D " branch))
        (git! project-dir ["branch" "-D" branch] :continue? true)
        nil))))

;; ---------------------------------------------------------------------------
;; jj workspace primitives
;; ---------------------------------------------------------------------------

(defn- jj!
  "Run a jj command in `dir`. Throws on non-zero exit unless :continue?.

   `dir` is the source repo's *default* workspace, which nido never edits. Metadata
   ops (bookmark list/create, workspace forget) pass `--ignore-working-copy` so jj's
   incidental snapshot of that default working copy — possibly stale once concurrent
   session workspaces advance the shared op log — doesn't trip the stale-working-copy
   guard and abort session creation. Pass `:ignore-wc? false` for a command that MUST
   update a working copy (`jj workspace add`), since jj rejects the flag there."
  [dir args & {:keys [continue? ignore-wc?] :or {continue? false ignore-wc? true}}]
  (let [argv (cond->> args
               ignore-wc? (cons "--ignore-working-copy"))
        result (apply pjj/jj! dir argv)]
    (when (and (not continue?) (not (zero? (:exit result))))
      (throw (ex-info (str "jj " (str/join " " args) " failed")
                      {:exit (:exit result) :err (:err result)})))
    result))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  classify-push
  "What a `jj git push` actually did, read from its output rather than its exit
   code. Pure, and separated from the push for that reason: this is the fact a
   landing is recorded on, and a fact that can only be established by pushing is
   one nobody can test.

   Reading the OUTPUT is not fastidiousness. jj exits 0 for three outcomes that
   a landing must tell apart:

     Changes to push to origin: …          the remote moved          :advanced
     Bookmark x@origin already matches x   the remote already had it :already-there
     Warning: No matching bookmarks…       nothing was pushed at all :no-such-bookmark

   The last two both print `Nothing changed.`, so a caller keying on exit status
   would record a landing for a bookmark it never managed to set.

   :advanced and :already-there are BOTH safe to record against, and collapsing
   them would be the subtler bug: a process that dies between a successful push
   and its first ledger append leaves a retry finding the remote already at that
   revision, so a rule of `record only if it moved` would leave that landing
   unwritten forever.

   A non-zero exit is `:rejected` and carries what jj said. Neither convention
   already in this namespace fits a push — the local commands throw on any
   non-zero exit, which would abort a landing on a transient timeout, and
   `fetch-base!` swallows failure so offline work still functions, which would
   let a rejected push be recorded as a landing. The caller is handed the
   outcome and decides."
  [{:keys [exit out err]}]
  (let [text (str out "\n" err)]
    (cond
      (not (zero? exit))
      {:outcome :rejected :detail (str/trim text)}

      (str/includes? text "No matching bookmarks")
      {:outcome :no-such-bookmark :detail (str/trim text)}

      (re-find #"already matches" text)
      {:outcome :already-there}

      (str/includes? text "Changes to push to origin")
      {:outcome :advanced}

      :else
      {:outcome :rejected :detail (str "unrecognised push result: " (str/trim text))})))

(defn ^{:malli/schema [:=> [:cat :Path :string :string] :map]}
  advance-remote!
  "Point `bookmark` at `rev` in `worktree` and push it to origin. Returns what
   `classify-push` made of the result.

   The first operation in nido that advances a remote ref. Everything nido has
   pushed until now was pushed by an agent following a skill's prose, which is
   why no landing could be made conditional on a check the system enforces: the
   party running the push was the party choosing whether to obey the gate.

   Never throws on a push that did not land. The outcome is the caller's to
   read, because the caller is the only one that knows what an unpushed
   revision means for the record it was about to write."
  [worktree bookmark rev]
  (jj! worktree ["bookmark" "set" bookmark "-r" rev])
  (classify-push (jj! worktree ["git" "push" "-b" bookmark] :continue? true)))

(defn- jj-source-repo?
  "True if `dir` is a jj-colocated source repo. The source's `.jj/repo` is a
   directory (the actual jj data); a workspace's `.jj/repo` is a pointer file."
  [dir]
  (fs/directory? (str (fs/path dir ".jj" "repo"))))

(defn- jj-workspace?
  "True if `wt-path` is a jj workspace (has a `.jj/` dir of any shape)."
  [wt-path]
  (fs/exists? (str (fs/path wt-path ".jj"))))

(defn- jj-worktree-poisoned?
  "True when `wt-path` is a jj workspace whose working copy was never
   materialized — a failed `jj workspace add` leaves the dir + `.jj/` but
   strands `@` on the root commit (all-zeros) with nothing checked out.
   Such a worktree exists on disk yet can't host a session.

   CONSERVATIVE: only true on a DEFINITIVE root-parent signal (jj succeeds
   AND reports `@-` as the all-zeros commit). On any jj error or ambiguity
   it returns false — we never destroy a worktree we can't positively prove
   is empty, so a healthy worktree with uncommitted work is never at risk."
  [wt-path]
  (and (jj-workspace? wt-path)
       (let [r (jj! wt-path ["log" "-r" "@-" "--no-graph" "-T" "commit_id"] :continue? true)]
         (and (zero? (:exit r))
              (boolean (re-matches #"0+" (str/trim (str (:out r)))))))))

(defn- bookmark-exists?
  "True if a jj bookmark named `branch` exists in `project-dir`.

   `jj bookmark list <name>` exits 0 whether or not the name matches — a
   miss yields empty stdout, a hit yields the name. So existence is read
   from stdout, and any non-zero exit means jj couldn't answer (stale or
   locked working copy, corrupt repo, …). We deliberately don't pass
   `:continue?` here: `jj!` throws on that, surfacing the real failure
   rather than silently reporting the bookmark as missing — which would
   trigger a spurious `bookmark create` that fails the same way."
  [project-dir branch]
  (let [r (jj! project-dir ["bookmark" "list" branch "-T" "name ++ \"\\n\""])]
    (not (str/blank? (:out r)))))

(defn- git-ref->jj-revset
  "Translate a git-style ref (`origin/main`) into jj revset syntax
   (`main@origin`). Other refs pass through unchanged — jj accepts
   bookmark names, change/commit IDs, and arbitrary revsets directly."
  [ref]
  (if-let [[_ branch] (re-matches #"origin/(.+)" ref)]
    (str branch "@origin")
    ref))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  workspace-stale?
  "True when a non-zero jj result is the stale-working-copy failure: another
   operation rewrote the invoking workspace's working-copy commit and the files
   on disk were never updated to match. jj's message is `The working copy is
   stale (not updated since operation …). … Run `jj workspace update-stale` to
   update it.`

   The one jj failure that names its own remedy, and whether running the remedy
   is safe is the caller's to decide. `jj-workspace-add!` runs it, because the
   workspace it snapshots holds nothing jj has not recorded. A caller whose
   files on disk may be an agent's unrecorded edits must not: jj 0.45's update
   records them as a divergent copy of the working-copy commit and checks the
   other copy out, so the edits leave the disk."
  [result]
  (and (not (zero? (:exit result)))
       (str/includes? (str (:err result)) "working copy is stale")))

(defn- jj-workspace-add!
  "Materialize the new session workspace at `wt-path` on bookmark `branch`,
   self-healing the harness's most common session-creation abort.

   `jj workspace add` is the only nido jj call that can't take the global
   --ignore-working-copy shield (jj rejects it — the command's whole job is
   to update a working copy). So it snapshots the source repo's *default*
   workspace first, and when that workspace lags the shared op log — routine
   once a concurrent session advances it — jj aborts with the stale-working-
   copy error. The fix is mechanical and is the very command the error
   prescribes: `jj workspace update-stale` fast-forwards the default
   workspace to the latest op (it leaves untracked files alone). So on a
   stale failure we run it and retry the add exactly ONCE.

   The stale check fires at jj's pre-op snapshot, before the destination is
   created, so the retry starts from a clean slate. Any other failure — or a
   second stale failure after update-stale — throws, so we never loop."
  [project-dir wt-path branch]
  (core/log-step (str "jj workspace add " wt-path
                      " --name " branch " --revision " branch))
  (let [add-args ["workspace" "add" "--name" branch "--revision" branch wt-path]
        r (jj! project-dir add-args :continue? true :ignore-wc? false)]
    (cond
      (zero? (:exit r)) r

      (workspace-stale? r)
      (do
        (core/log-step (str "default workspace is stale — running "
                            "`jj workspace update-stale` and retrying the add"))
        (jj! project-dir ["workspace" "update-stale"] :ignore-wc? false)
        (jj! project-dir add-args :ignore-wc? false))

      :else
      (throw (ex-info "jj workspace add failed"
                      {:exit (:exit r) :err (:err r)})))))

(defn- create-jj-workspace!
  "Create a jj workspace at wt-path tracking bookmark `branch`. If the
   bookmark doesn't exist yet, fetch `base` (when it's a remote ref) and
   create the bookmark at it. The workspace lands at a new empty change on
   top of the bookmark, mirroring `git worktree add`'s behavior of putting
   you on a fresh branch tip ready to commit."
  [project-dir wt-path branch base]
  (fs/create-dirs (str (fs/parent wt-path)))
  (when-not (bookmark-exists? project-dir branch)
    (fetch-base! project-dir base)
    (let [jj-base (git-ref->jj-revset base)]
      (core/log-step (str "jj bookmark create " branch " -r " jj-base))
      (jj! project-dir ["bookmark" "create" branch "-r" jj-base])))
  (jj-workspace-add! project-dir wt-path branch))

(defn- delete-but-ignores!
  "Delete everything in `dir` but its `.jj/` and the `.gitignore` files under it, with the
   directories holding one."
  [dir]
  (doseq [f (fs/list-dir dir) :let [n (str (fs/file-name f))] :when (not= ".jj" n)]
    (if (fs/directory? f {:nofollow-links true})
      (do (delete-but-ignores! f)
          (when (empty? (fs/list-dir f)) (fs/delete f)))
      (when-not (= ".gitignore" n) (fs/delete f)))))

(defn- remove-jj-workspace!
  "Delete the files of the jj workspace at `wt-path`, forget it, `workspace-name`, then delete the
   directory. Optionally delete the bookmark too. `jj workspace forget` only drops jj's
   metadata pointer — the on-disk dir must be removed separately. In that order, so a removal that
   fails partway leaves a workspace jj still answers for, and the next one can tell what is in it:
   the `.gitignore` files go after all else, or what they left out would read as new work, and
   `.jj/` last."
  [project-dir wt-path workspace-name branch delete-branch?]
  (when (fs/exists? wt-path)
    (core/log-step (str "rm -rf " wt-path))
    (delete-but-ignores! wt-path)
    (doseq [f (fs/list-dir wt-path) :when (not= ".jj" (str (fs/file-name f)))]
      (fs/delete-tree f))
    (core/log-step (str "jj workspace forget " workspace-name))
    (jj! project-dir ["workspace" "forget" workspace-name] :continue? true)
    (fs/delete-tree wt-path))
  (when delete-branch?
    (core/log-step (str "jj bookmark delete " branch))
    (jj! project-dir ["bookmark" "delete" branch] :continue? true)))

;; ---------------------------------------------------------------------------
;; Uncommitted work a removal would take with it
;; ---------------------------------------------------------------------------

(def ^:private snapshot-config
  "What a last snapshot takes whatever the project's own jj config says: every file not ignored, up
   to a size past jj's default of 1MiB, over which jj leaves a new file out with a warning only; and
   a stale workspace reported as one, never updated by jj itself, which would put its files in a
   commit of jj's own that says nothing of the session."
  ["--config" "snapshot.auto-track=\"all()\"" "--config" "snapshot.max-new-file-size=\"100MiB\""
   "--config" "snapshot.auto-update-stale=false"])

(defn- kept-title
  "How the commit `set-aside!` keeps session `name`'s work in begins, which finds it again."
  [name]
  (str "Uncommitted work of session " name ","))

(defn- set-aside!
  "Put the uncommitted work of session `name`'s jj workspace at `wt-path` in a commit of its own,
   on top of the one its files were checked out from, its description naming the session, the
   `workstream` it was for when known, and the day: {:kept commit-id :at commit-id} once every file
   there is in it, {:at commit-id}, the commit the workspace is on, when there was none, {:problem
   why} when jj could not take it whole. `proved` is the commit an earlier destroy, stopped while it
   removed these files, recorded their work to be in (`kept-work`), else nil: while the workspace is
   still on it, files that are only gone since are that destroy's doing and no work. The commit is opened
   before jj looks at the files, so a snapshot rewrites no commit that stood already: no bookmark
   moves, and nothing built on the workspace's commit is rebased. A sparse workspace is widened to
   the whole tree first, since a snapshot sees no file outside its patterns; widening leaves a file
   already on disk as it is."
  [name wt-path workstream proved]
  (let [run     (fn [& args] (jj! wt-path (concat snapshot-config args) :continue? true :ignore-wc? false))
        meta!   (fn [& args] (jj! wt-path args :continue? true))
        id      (fn [r] (let [r (meta! "log" "--no-graph" "-r" r "-T" "commit_id")] (when (zero? (:exit r)) (not-empty (:out r)))))
        before  (id "@")
        again?  (and proved (= proved before))
        message (str (kept-title name) " kept when it was destroyed\n\n"
                     "Session: " name "\n"
                     (when workstream (str "Workstream: " workstream "\n"))
                     "Destroyed: " (java.time.LocalDate/now)
                     (when again? (str "\n\nWritten after a destroy that stopped part-way had kept the rest in "
                                       proved ". The files this shows as deleted are ones that destroy removed.")))
        open!   (fn [on] (let [r (meta! "new" "-m" message on)] (when-not (zero? (:exit r)) r)))
        failed  (when before (open! before))
        opened  (when-not failed (id "@"))
        snap!   (fn []
                  (let [sparse (meta! "sparse" "list")
                        r      (cond
                                 (not (zero? (:exit sparse)))          sparse
                                 (not= "." (str/trim (:out sparse))) (run "sparse" "reset"))]
                    (if (or (nil? r) (zero? (:exit r))) (run "status") r)))
        r       (or failed (snap!))
        ;; a stale workspace's files are those of the commit it had at an operation jj names: the
        ;; commit is opened on that one, since updating it would snapshot into a commit since moved
        op      (when (workspace-stale? r) (second (re-find #"since operation ([0-9a-f]+)" (str (:err r)))))
        had     (when op (:out (meta! "--at-op" op "log" "--no-graph" "-r" "@" "-T" "commit_id")))
        hidden? (when (seq had) (= "true" (:out (meta! "log" "--no-graph" "-r" had "-T" "hidden"))))
        failed  (when (seq had) (open! had))
        _       (when (and (seq had) (not failed)) (meta! "abandon" opened))
        r       (cond failed failed (seq had) (snap!) :else r)
        kept    (id "@")
        clean?  (or (= "true" (:out (meta! "log" "--no-graph" "-r" "@" "-T" "empty")))
                    (and again?
                         (let [d (meta! "diff" "--summary" "--from" proved "--to" "@")]
                           (and (zero? (:exit d))
                                (every? #(str/starts-with? % "D ") (remove str/blank? (str/split-lines (str (:out d)))))))))]
    (cond
      (nil? before)          {:problem (str "jj could not say which commit it is on: " (:err (meta! "log" "-r" "@")))}
      (not (zero? (:exit r))) {:problem (str "jj could not snapshot it: " (:err r))}
      (str/includes? (str (:err r)) "Refused to snapshot")
      {:problem (str "jj left files out of its snapshot: " (:err r))}
      ;; nothing to keep: the workspace is as it was
      clean? (do (meta! "edit" before)
                 (meta! "abandon" kept)
                 (when hidden? (meta! "abandon" had))
                 {:at before})
      :else {:kept kept :at kept})))

(defn- git-status-unflagged
  "`git status` of the worktree at `wt-path`, answered as `git!` does, with nothing hidden by a
   flag on a tracked file: git reports no edit to one marked assume-unchanged or skip-worktree. The
   flags are cleared in a copy of the index, so the worktree's own stays as it was. A skip-worktree
   file that is not on disk keeps its flag only where the worktree's sparse-checkout patterns leave
   it out; any other was deleted."
  [wt-path]
  (let [run     (fn [args & more]
                  (apply git! wt-path (into ["-c" "core.fsmonitor=false"] args) :continue? true more))
        status  ["status" "--porcelain" "--untracked-files=all" "--ignore-submodules=none"]
        listed  (run ["ls-files" "-v" "-z"])
        ;; each entry is a tag, a space and the path: a lowercase tag is assume-unchanged, S is
        ;; skip-worktree, s both
        entries (for [e (str/split (str (:out listed)) #"\u0000") :when (< 2 (count e))]
                  [(subs e 0 1) (subs e 2)])
        assumed (for [[tag path] entries :when (re-matches #"[a-z]" tag)] path)
        skips   (for [[tag path] entries :when (#{"S" "s"} tag)] path)
        absent  (remove #(fs/exists? (fs/path wt-path %) {:nofollow-links true}) skips)
        ;; which of the absent the sparse checkout's patterns include; nil when it is not sparse
        ruled   (when (and (seq absent)
                           (= "true" (str/trim (str (:out (run ["config" "--type=bool" "--get" "core.sparseCheckout"]))))))
                  (run ["sparse-checkout" "check-rules" "-z"] :in (str (str/join "\u0000" absent) "\u0000")))
        left-out (if ruled
                   (reduce disj (set absent) (str/split (str (:out ruled)) #"\u0000"))
                   #{})
        skipped (remove left-out skips)]
    (cond
      (not (zero? (:exit listed)))            listed
      (and ruled (not (zero? (:exit ruled)))) ruled
      (and (empty? assumed) (empty? skipped)) (run status)
      :else
      (let [index (run ["rev-parse" "--git-path" "index"])]
        (if-not (zero? (:exit index))
          index
          (fs/with-temp-dir [tmp {}]
            (let [copy   (str (fs/path tmp "index"))
                  env    {"GIT_INDEX_FILE" copy}
                  clear! (fn [flag paths]
                           (when (seq paths)
                             (let [r (run ["update-index" flag "-z" "--stdin"]
                                          :env env :in (str (str/join "\u0000" paths) "\u0000"))]
                               (when-not (zero? (:exit r)) r))))]
              ;; its mtime with it: git reads by it which files may have changed since unseen
              (fs/copy (fs/path wt-path (str/trim (:out index))) copy {:copy-attributes true})
              ;; one flag a call: update-index applies only the first it is given
              (or (clear! "--no-assume-unchanged" assumed)
                  (clear! "--no-skip-worktree" skipped)
                  (run status :env env)))))))))

(defn- nested-repositories
  "The paths in the git worktree at `wt-path` that hold a repository of their own the worktree records — a
   submodule that is checked out — or {:err} where git could not say."
  [wt-path]
  (let [{:keys [exit out err]} (git! wt-path ["ls-files" "--stage" "-z"] :continue? true)]
    (if (zero? (or exit 1))
      (vec (distinct (for [e (str/split (str out) #"\u0000")
                           :let [[_ path] (re-matches #"(?s)160000 [^\t]*\t(.+)" e)]
                           :when (and path (fs/exists? (fs/path wt-path path ".git") {:nofollow-links true}))]
                       path)))
      {:err err})))

(defn- git-work-problem
  "What the git worktree at `wt-path` holds that no commit does — changed files, those git was told
   not to look at included, and new ones not ignored — in words, or that git could not say; nil when
   it holds nothing. Git is not asked about one whose `.git` is missing: it would answer for
   whatever repository lies above it. Where this process holds the clutch's credentials, git does not
   look for changes inside a repository nested there (`nido.platform.vcs-guard`), so one that is there
   counts as work."
  [wt-path]
  (let [{:keys [exit out err]} (if (fs/exists? (fs/path wt-path ".git"))
                                 (git-status-unflagged wt-path)
                                 {:exit 1 :err "its .git is missing"})
        files (remove str/blank? (str/split-lines (str out)))
        nested (when (and (zero? exit) (empty? files) (vcs-guard/holds-secrets?)) (nested-repositories wt-path))]
    (cond
      (:err nested) (str "git could not say whether a repository of its own is in it: " (str/trim (str (:err nested))))
      (seq nested) (str "it holds a repository of its own at " (str/join ", " nested) ", and what is uncommitted in that one "
                        "is not looked at from here. In the session, `git -C " (first nested) " status` says, and "
                        "`git submodule deinit " (first nested) "` takes it out where nothing is")
      (not (zero? exit)) (str "git could not say what is uncommitted there: " (str/trim (str err)))
      (seq files)        (str (count files) " uncommitted file" (when (next files) "s") ": "
                              (str/join ", " (map str/trim (take 5 files)))
                              (when (seq (drop 5 files)) ", …")))))

(defn- jj-unseen-problem
  "That the jj workspace at `wt-path` holds repositories of their own outside what the project ignores,
   in words; nil where it holds none. jj looks into no directory below its root that has a `.git` or a
   `.jj` in it: its snapshot leaves out all that is there, files the project tracks included, and says
   nothing of it. Which are ignored git says, by the rules jj reads; where git cannot, each counts."
  [wt-path]
  (let [root  (fs/path wt-path)
        own   #{".git" ".jj"}
        found (volatile! [])]
    (fs/walk-file-tree root
                       {:pre-visit-dir     (fn [d _]
                                             (cond
                                               (= (str d) (str root))          :continue
                                               (own (str (fs/file-name d)))    :skip-subtree
                                               (some #(fs/exists? (fs/path d %) {:nofollow-links true}) own)
                                               (do (vswap! found conj (str (fs/relativize root d))) :skip-subtree)
                                               :else                           :continue))
                        :visit-file-failed (fn [_ _] :continue)})
    (when (seq @found)
      (let [git-dir (:out (jj! wt-path ["git" "root"] :continue? true))
            {:keys [exit out]} (when (seq git-dir)
                                 (git! wt-path ["--git-dir" (str/trim git-dir) "--work-tree" (str wt-path) "-c" "core.bare=false"
                                                "check-ignore" "--no-index" "-z" "--stdin"]
                                       :continue? true :in (str (str/join "\u0000" @found) "\u0000")))
            ignored (if (= 0 exit) (set (str/split (str out) #"\u0000")) #{})]
        (when-let [left (seq (remove ignored (sort @found)))]
          (str "it holds a repository of its own at " (str/join ", " left) ", and jj takes nothing of what is in one, "
               "so no commit would hold it. Move it out of the session, or delete it where nothing in it is needed"))))))

(defn- kept-file
  "Where a destroy of session `ctx` records which commit its worktree's work is in: beside the
   session's state, which stays while the worktree does and goes with it."
  [{:keys [project-name name]}]
  (fs/path (state/instance-state-dir (state/session-key project-name name)) "work-kept.edn"))

(defn- inode
  "What tells the directory at `p` from another made later under its name, or nil."
  [p]
  (try (fs/get-attribute p "unix:ino" {:nofollow-links true}) (catch Exception _ nil)))

(defn- kept-work
  "The commit a destroy of session `ctx` proved the work of this very worktree to be in, before it
   began to remove it, or nil: a record of another directory, an earlier session's of the same name
   say, is none. It says nothing of what was written there since."
  [{:keys [wt-path] :as ctx}]
  (let [{:keys [path ino commit]} (try (edn/read-string (slurp (str (kept-file ctx)))) (catch Exception _ nil))]
    (when (and ino (= path (str wt-path)) (= ino (inode wt-path))) commit)))

(defn- record-kept!
  "Record that the work of session `ctx`'s worktree is in `commit`."
  [{:keys [wt-path] :as ctx} commit]
  (let [f (kept-file ctx)]
    (fs/create-dirs (fs/parent f))
    (spit (str f) (pr-str {:path (str wt-path) :ino (inode wt-path) :commit commit :at (core/now-iso)}))))

(defn- missing-files
  "What to say of session `ctx`'s worktree where an earlier destroy stopped as it removed it: that
   files may be missing there, and what puts them back. Nil where none did."
  [{:keys [wt-path] :as ctx}]
  (when-let [commit (kept-work ctx)]
    (str "a destroy of this session stopped while it removed " wt-path
         ": files may be missing there. All it held is in jj commit " commit
         "; `jj restore --from " commit "` there puts every file back as it was in it.")))

(defn- forget-kept!
  "Drop the record of an earlier destroy: session `ctx`'s worktree is worked in again, or about to be."
  [ctx]
  (some->> (missing-files ctx) (str "warning: ") core/log-step)
  (fs/delete-if-exists (kept-file ctx)))

(defn- emptied?
  "Whether nothing is left in the directory `wt-path` but, at most, its `.jj/`."
  [wt-path]
  (every? #(= ".jj" (str (fs/file-name %))) (fs/list-dir wt-path)))

(defn- keep-uncommitted-work!
  "Before the worktree of session `name` is removed: what a jj workspace holds uncommitted is set
   aside in the repository as a commit (`set-aside!`), which is logged with how to get it back; a git worktree has no such
   place, so one with uncommitted work is refused, as is any directory git cannot read. Throws {:reason :uncommitted-work :path …} for
   that, and for a workspace jj could not take whole or that holds a repository jj looks past
   (`jj-unseen-problem`), unless `force?`. The refusal's message names
   both ways on; its :why-kept says the same without the one that loses the work. The commit a jj
   workspace's work is in is recorded (`record-kept!`) before anything of it goes, so a destroy that
   stops part-way is finished by the next one, not forced: that one looks again at what is still
   there, and needs jj's answer no more once nothing is."
  [name {:keys [project-dir wt-path workstream] :as ctx} force?]
  ;; nido's own guidance files are no work of the session's; a stop that died leaves them there
  (when (fs/exists? wt-path) (agent-guidance/remove! wt-path))
  (let [proved (kept-work ctx)
        {:keys [kept at problem]}
        (cond
          (not (present? wt-path))             nil
          (and proved (emptied? wt-path))      nil
          (jj-workspace? wt-path)
          (let [unseen (jj-unseen-problem wt-path)]
            ;; refused before jj is asked, leaving the workspace as it was; forced, all but that is still kept
            (if (and unseen (not force?))
              {:problem unseen}
              (merge {:problem unseen} (set-aside! name wt-path workstream proved))))
          :else                                {:problem (git-work-problem wt-path)})]
    (when at (record-kept! ctx at))
    (when kept
      (core/log-step (str "The uncommitted work of " wt-path " is kept in jj commit " kept
                          ". To get it back, run `jj new " kept "` in a workspace of " project-dir
                          "; to find it later, `jj log -r 'description(substring:\""
                          (kept-title name) "\")'` there.")))
    (when problem
      (if force?
        (do (fs/delete-if-exists (kept-file ctx))
            (core/log-step (str "warning: removing " wt-path " although " problem)))
        (let [why-kept (str "Refusing to destroy session " name ": " wt-path " would take work with it — "
                            problem ". Commit or discard it")]
          (throw (ex-info (str why-kept ", or destroy with :force true.")
                          {:reason :uncommitted-work :path (str wt-path) :session name :why problem
                           :why-kept (str why-kept ".")})))))))

;; ---------------------------------------------------------------------------
;; Public lifecycle
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  session-name-problem
  "Why `s` cannot name a session, or nil when it can. A session name becomes a
   directory under the worktree root and, unless `:branch` is given, the jj
   bookmark and workspace name — and nido hands the bookmark to `jj bookmark
   list` as a revset pattern. So the rule is the intersection: ASCII letters,
   digits, `.`, `_`, `-` and `/` (slash-namespaced names like `feat/x` are
   real), starting with a letter or digit, never `..`, `//`, or a trailing `/`
   or `.`. Narrower than git's ref rules on purpose: `(`, `|` and quotes are
   legal refs yet break the revset, and a space is neither."
  [s]
  (cond
    (not (string? s))                           "it is not a string"
    (not (re-matches #"[A-Za-z0-9][A-Za-z0-9._/-]*" s))
    "it may hold only ASCII letters, digits, `.`, `_`, `-` and `/`, starting with a letter or digit"
    (re-find #"\.\.|//|[/.]$" s)              "it may not contain `..` or `//`, or end in `/` or `.`"))

(defn- unfollowed
  "`p` absolute, every directory above it resolved through the filesystem and `p`'s own last
   segment not: so a worktree that is itself a symlink is judged as the link, never as whatever
   it points at. The parent is resolved BEFORE any `..` is collapsed, as the kernel does, so
   `/wt/link/../s` is judged where removing it acts — beside `link`'s target, not at `/wt/s`. A
   last segment of `.` or `..` names no link and is resolved with the rest."
  [p]
  (let [a    (fs/absolutize (fs/expand-home (str p)))
        leaf (some-> (fs/file-name a) str)]
    (if-let [parent (and (not (#{"." ".."} leaf)) (fs/parent a))]
      (str (fs/path (canonical parent) leaf))
      (canonical a))))

(defn- not-owned-why
  "Why the directory `wt-path` is not session `name`'s own to remove, or nil when it is. A
   session owns exactly its worktree-path — the worktrees dir joined with its name — and only
   while that lies strictly inside the worktrees dir, is neither the project directory nor above
   it, and is no source checkout: a `.jj/repo` or `.git` DIRECTORY is a repository's own store,
   where a workspace or worktree holds a file pointing at one."
  [{:keys [name wt-path own-path worktrees-dir project-dir]}]
  (let [path (unfollowed wt-path)
        wtd  (canonical worktrees-dir)
        pd   (some-> project-dir canonical)]
    (cond
      (not= path (unfollowed own-path))
      (str "it is not session " name "'s own worktree " (unfollowed own-path))

      (not (str/starts-with? path (str wtd "/")))
      (str "it lies outside the project's worktrees dir " wtd)

      (and pd (or (= path pd) (str/starts-with? pd (str path "/"))))
      (str "it is the project directory " pd " or holds it")

      (and (not (fs/sym-link? path))
           (some #(fs/directory? (fs/path path %)) [".jj/repo" ".git"]))
      "it holds a repository of its own (a .jj/repo or .git directory)")))

(defn- refuse-not-owned!
  "Throw {:reason :not-owned} when the worktree of the session in `ctx` is not its own to remove —
   before the verb stops, detaches or removes anything."
  [verb ctx]
  (when-let [why (not-owned-why ctx)]
    (let [why-kept (str "Refusing to " (clojure.core/name verb) " session " (:name ctx) ": "
                        (:wt-path ctx) " is not its own to remove — " why)]
      (throw (ex-info why-kept
                      {:reason :not-owned :path (str (:wt-path ctx)) :session (:name ctx)
                       :verb verb :why why :why-kept why-kept})))))

(defn- refuse-unnameable!
  "Throw when `name`, or the bookmark it starts on, cannot name a session. A
   refusal: thrown before the start, so it is never kept as a start failure
   that a recovery would retry forever."
  [name branch]
  (doseq [[what s] [["session name" name] ["branch" branch]]]
    (when-let [why (session-name-problem s)]
      (throw (ex-info (str "Refusing " what " " (pr-str s) ": " why
                           " — e.g. " (pr-str (-> (str s) str/trim str/lower-case
                                                  (str/replace #"[^a-z0-9._/-]+" "-")
                                                  (str/replace #"^[^a-z0-9]+|[/.-]+$" ""))))
                      {:reason :invalid-session-name :session name :value s})))))

(defn- with-context
  "Where the session `name` lives and which runtime it is on. `:runtime-key` is the key it comes up
   under: the caller's `:runtime-key`, else the one it is up under, else its own whole name.
   `:instance-id` is that runtime's; `:on` is the runtime it is on now, nil when it is down."
  [name opts]
  (let [[project-name {:keys [directory]}] (resolve-project opts)
        ;; Absolute, so the path the ownership guard judges is the one git and jj act on: run
        ;; from the project directory, they would read a relative one against it instead.
        wt-path (or (some-> (:path opts) str fs/expand-home fs/absolutize str)
                    (worktree-path project-name directory name))
        branch (or (:branch opts) name)
        base   (or (:base opts) "origin/main")
        runtime-key (or (:runtime-key opts) (engine/runtime-key-of wt-path) name)]
    {:project-name project-name
     :project-dir  directory
     :name name
     :wt-path wt-path
     :own-path (worktree-path project-name directory name)
     :worktrees-dir (worktrees-dir project-name directory)
     :branch branch
     :base base
     :runtime-key runtime-key
     :instance-id (engine/runtime-instance-id wt-path project-name runtime-key)
     :on (engine/resolve-instance-id wt-path)}))

(defn- effective-profile
  "The resolved session profile: an explicit pre-resolved :profile in opts wins;
   otherwise resolve the :session-profile keyword (default :full) for the project.
   Lets a 'start' reuse a session's persisted profile instead of re-defaulting to
   :full (which would start ALL services on a :lite session)."
  [project-name opts]
  (or (:profile opts)
      (profiles/resolve-profile project-name (or (:session-profile opts) :full))))

(def ^:private kept-opts
  "The options a failed start keeps, so a restore can start it again the same
   way. Plain data only: a resolved :profile is kept too, because a session
   brought up with its persisted profile must come back with it. Never the
   :runtime-key: which workstream holds a session is nido's to say when it is
   started again, and may have changed — or ended — since the start failed."
  [:project :session-profile :profile :run-dir :base :branch :path])

(defn- keeping-failure
  "Run `start`, the part of a lifecycle verb that brings a session up; when it
   throws, keep the failure and rethrow it carrying the record's id under
   :session-failure/id, with its message and ex-data otherwise as they were.

   Only the start is wrapped, never the verb's refusals before it: an unknown
   project or a worktree that is not the session's own is the caller being told
   no, not a session that failed to come up.

   The caller's :origin option — on whose behalf the start ran — is kept as it
   stands, a person's start when there is none. An exception that already
   carries an id was kept by an inner start and is rethrown untouched."
  [verb name opts {:keys [project-name instance-id]} worktree-existed? start]
  (try
    (start)
    ;; Throwable, not Exception: an Error a start throws is a failed start too, kept like any.
    (catch Throwable e
      (if (:session-failure/id (ex-data e))
        (throw e)
        (let [kept (failure/record! {:verb              verb
                                     :session           name
                                     :project           project-name
                                     :instance-id       instance-id
                                     ;; a session's services log under its own state directory,
                                     ;; whatever runtime it is on (`session-state-id`)
                                     :log-ids           [(state/session-key project-name name) instance-id]
                                     :opts              (select-keys opts kept-opts)
                                     :worktree-existed? worktree-existed?
                                     :origin            (or (:origin opts) {:kind :person})}
                                    e)]
          (throw (if kept
                   (ex-info (or (ex-message e) "")
                            (assoc (or (ex-data e) {}) :session-failure/id (:id kept))
                            e)
                   e)))))))

;; ---------------------------------------------------------------------------
;; Where a verb runs: in a verb container of nido's runtime
;; ---------------------------------------------------------------------------

(def ^:dynamic *admit*
  "What a start waits on before it brings a container up: a delay a verb container binds to its
   host admission as a session start (`tasks.nido-session/exec`), forced once — by the first
   bring-up under the session's lock, after the session is addressable (its placeholder written)
   and has had what another start's admission may hold back (`before-admission!`).
   So a start queued in admission already holds the session: a destroy or a down asked meanwhile
   waits behind it rather than being undone by it once it is admitted. nil: nothing to wait on."
  nil)

(defn- admit!
  "Wait for this verb's admission (`*admit*`), once."
  []
  (some-> *admit* force))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  verb-id
  "The id of the verb container this process runs in (NIDO_VERB), or nil outside one."
  []
  (not-empty (System/getenv "NIDO_VERB")))

(defn- verb-here?
  "Whether a session verb runs in this process: outside nido's runtime, or in a verb container."
  []
  (or (not (container/runtime?)) (some? (verb-id))))

(def ^:private ^:dynamic *own-memory-peak*
  "Where the kernel says the most memory this process's container has held since it started."
  "/sys/fs/cgroup/memory.peak")

(defn- with-verb-peak
  "Bring-up answer `r` with :verb-memory-peak, the most bytes the verb container this runs in has
   held, where the kernel says so: what the bring-up's own script and all it started took, beside
   the session's container (`nido.bench.memory`). As it is outside a verb container."
  [r]
  (let [peak (when (verb-id)
               (some-> (try (slurp *own-memory-peak*) (catch Exception _ nil)) str/trim parse-long))]
    (cond-> r peak (assoc :verb-memory-peak peak))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  plain-data
  "`x` as plain data a verb's request and answer carry across containers: paths and files as
   strings, every other value no reader could read back dropped. Pure."
  [x]
  (letfn [(p [v]
            (cond
              (or (nil? v) (string? v) (keyword? v) (number? v) (boolean? v) (symbol? v)
                  (uuid? v) (inst? v)) v
              (or (instance? java.nio.file.Path v) (instance? java.io.File v)) (str v)
              (map? v) (into {} (keep (fn [[k x]] (let [x (p x)] (when-not (= ::drop x) [k x])))) v)
              (set? v) (into #{} (remove #{::drop}) (map p v))
              (sequential? v) (into [] (remove #{::drop}) (map p v))
              :else ::drop))]
    (let [r (p x)] (when-not (= ::drop r) r))))

(def ^{:malli/schema :string} result-mark
  "The prefix of the line a verb container prints its verb's answer on."
  "nido-verb-result: ")

(def ^{:malli/schema :string} error-mark
  "The prefix of the line a verb container prints its verb's failure on."
  "nido-verb-error: ")

(defn ^{:malli/schema [:=> [:cat :string :string :map] :any]}
  verb-outcome
  "What verb `verb` of session `name` answered, from its verb container's end `r` ({:exit :out
   :why}): the answer it printed (`result-mark`), or a throw carrying the failure it printed
   (`error-mark`) — its message and data, a refusal's :reason kept — or, where it printed none,
   its exit and last lines."
  [verb name {:keys [exit out why]}]
  (let [lines (str/split-lines (str out))
        marked (fn [mark] (some #(when (str/starts-with? % mark) (subs % (count mark))) (reverse lines)))
        rd #(try (edn/read-string %) (catch Exception _ nil))]
    (cond
      (and (= 0 exit) (marked result-mark)) (rd (marked result-mark))
      (= 0 exit) nil
      (marked error-mark) (let [{:keys [message data]} (rd (marked error-mark))]
                            (throw (ex-info (str message) (merge {:verb verb :session name} data))))
      :else (throw (ex-info (str "The session verb " verb " of " name
                                 (if exit (str " exited " exit) " was not seen to end")
                                 (when why (str ": " why))
                                 (let [t (remove #(str/blank? %) (take-last 4 lines))]
                                   (when (seq t) (str " — " (str/join " / " t)))))
                            {:verb verb :session name :exit exit})))))

(defn- start-verb!
  "Start session verb request `req` in a verb container: through this process's runtime where it
   reaches one (the core, intake), else through the core."
  [req]
  (if (container/delegated?)
    (service-job/session-verb! req)
    (runtime/start-session-verb! launch/call! req)))

(defn- verb-state [id]
  (if (container/delegated?)
    (service-job/session-verb-state id)
    (runtime/session-verb-state launch/call! id)))

(def ^:private taken-wait-ms
  "How long a background `up` waits for its verb container to take the session."
  120000)

(defn- await-taken!
  "Wait, at most `taken-wait-ms`, until background `up` verb `a` ({:started id}) of session `name`
   has taken the session — its registry entry a placeholder naming that verb, or a running session's —
   or has ended. A verb asked next of the session (a destroy, a down) then waits behind its lock
   rather than overtaking a bring-up whose container has not yet started."
  [a name opts]
  (let [wt (str (:wt-path (with-context name opts)))
        id (str (:started a))
        t0 (System/currentTimeMillis)]
    (loop []
      (let [e (get (state/read-registry) wt)]
        (when-not (or (= id (str (:boot-verb e)))
                      ;; A running session's entry; never a stale one, whose container stopped
                      ;; without a down and which the verb has yet to replace (r5-sessions I1).
                      (state/session-live? e)
                      (some? (:exit (try (verb-state id) (catch Exception _ nil))))
                      (> (- (System/currentTimeMillis) t0) taken-wait-ms))
          (Thread/sleep 250)
          (recur))))))

(defn- telling-missing
  "`f`'s answer — a start of session `name` — with :warning, `missing-files` as it read before `f`
   dropped the record, for whoever asked for the start: `f` may run it in another process, or leave it
   to one. A start that fails says it in its message, since the next one has no record to say it from."
  [name opts f]
  (if-let [w (try (missing-files (with-context name opts)) (catch Exception _ nil))]
    (try (let [r (f)] (assoc (if (map? r) r {}) :warning w))
         (catch clojure.lang.ExceptionInfo e
           (throw (if (str/includes? (str (ex-message e)) w)
                    e
                    (ex-info (str (ex-message e) "\n\nAlso, " w) (ex-data e) e)))))
    (f)))

(defn- remote!
  "Run verb `verb` of session `name` with `opts` in a verb container (`start-verb!`) and answer
   what it answered, its output printed as it runs; `:wait false` answers {:session :verb :log} as
   soon as it has taken the session (`await-taken!`)."
  [verb name opts]
  (let [a (start-verb! {:verb verb :session (str name) :opts (or (plain-data opts) {})})]
    (when-not (:started a)
      (throw (ex-info (str "The session verb " verb " of " name " could not be started: "
                           (or (:refused a) (:why a) (:message a) (some-> (:error a) clojure.core/name) (pr-str a)))
                      {:verb verb :session name :answer a})))
    (if (and (= "up" verb) (false? (:wait opts)))
      (let [log (str (:dir a) "/out")]
        (await-taken! a name opts)
        (core/log-step (str "Bringing " name " up in the background (verb " (:started a) ", log: " log ")"))
        {:session name :verb (:started a) :log log})
      (verb-outcome verb name
                    (runtime/await-verb! a verb-state
                                         {:on-line #(when-not (or (str/starts-with? % result-mark)
                                                                  (str/starts-with? % error-mark))
                                                      (println %) (flush))})))))

;; ---------------------------------------------------------------------------
;; One lifecycle verb per session at a time
;; ---------------------------------------------------------------------------

(def ^:private session-wait-ms
  "How long a verb waits for another verb on the same session before refusing.
   Long enough to outlast a cold `up` (an image build, a copy of each service, the
   app's start), so a second caller waits rather than being refused."
  (* 15 60 1000))

(defonce ^:private local-locks (atom {}))

(defn- local-lock ^java.util.concurrent.locks.ReentrantLock [k]
  (get (swap! local-locks update k #(or % (java.util.concurrent.locks.ReentrantLock.))) k))

(defn- with-verb-lock
  "Run `f` holding lock `lock-name`, for verb `verb` on `key`, waiting while another verb holds it.
   Throws when the wait runs out. The throw is a refusal, so it is never kept as a start failure.

   Two overlapping verbs on one session act on one container and one copy of each of its
   project's services, so the first one's stop or release would land under the second's up.

   The lock has two layers. A thread-reentrant in-process lock covers the TUI and the dashboard,
   which run verbs on several threads of one process, and wakes the next of them at once, where
   `nido.platform.lock`, which covers separate bb processes — the core runs each verb as one — is
   looked at again only every so often. That one is taken at the outermost hold alone: a nested verb
   (reset! -> up!) holds it already."
  [lock-name key verb f & [{:keys [wait-ms] :or {wait-ms session-wait-ms}}]]
  (let [l     (local-lock lock-name)
        until (+ (System/currentTimeMillis) wait-ms)]
    (when-not (.tryLock l wait-ms java.util.concurrent.TimeUnit/MILLISECONDS)
      (throw (ex-info (str "Another " key " lifecycle verb in this process is still running")
                      {:session key :verb verb :waited-ms wait-ms})))
    (try
      (if (> (.getHoldCount l) 1)
        (f)
        (lock/with-lock* lock-name (str (name verb) " " key)
          {:wait-ms (max 0 (- until (System/currentTimeMillis)))
           :poll-ms (min 2000 (max 50 (quot wait-ms 10)))
           :on-wait (fn [{:keys [label pid]}]
                      (core/log-step (str "Waiting for `" label "` (pid " pid
                                          ") to finish before " (name verb) "...")))}
          f))
      (finally (.unlock l)))))

(defn- session-lock [key] (str "session-" (state/file-safe key)))

(defn ^{:malli/schema [:=> [:cat :string :keyword [:=> [:cat] :any]] :any]}
  holding-session!
  "Run `f` holding the lifecycle lock of the session of key `key` (`state/session-key`), which each
   of its verbs holds from beginning to end; throws at once where a verb holds it."
  [key verb f]
  (with-verb-lock (session-lock key) key verb f {:wait-ms 0}))

(defn- as-registered
  "`ctx` on the runtime its session is registered on, whatever runtime its caller named: what a stop
   locks, looks at and commits the down of, and what a restart, a reset or an up comes back on. As it
   is where the session is registered on none."
  [{:keys [on wt-path runtime-key] :as ctx}]
  (cond-> ctx
    on (assoc :instance-id on :runtime-key (or (engine/runtime-key-of wt-path) runtime-key))))

(defn- worktree-holder
  "Which session other than `ctx`'s has its worktree, as a person reads it, or nil: the one the
   registry holds an entry of there; or, where the worktree is there and is not the one of the
   session's own name, one whose state directory's record still names it — the worktree record where
   no session record is left. The directory is the same whatever link it is reached through, but
   where the other's worktree is itself a link: a checkout such links share is no session's. Throws
   where a record cannot be read, since it may name one."
  [{:keys [project-name name wt-path own-path instance-id on]}]
  (let [path     (unfollowed wt-path)
        own?     (= path (unfollowed own-path))
        same?    (fn [wt] (or (= path (unfollowed wt))
                              (and (not own?) (not (fs/sym-link? wt)) (= (canonical wt-path) (canonical wt)))))
        another  (fn [p n] (when (and n (not= [p n] [project-name name])) (str p "/" n)))
        ours     (set [(state/session-key project-name name) instance-id on])
        recorded (fn [id]
                   (let [r (io/read-edn (state/session-state-file id))]
                     (if r
                       (some (fn [[wt n]] (when (same? wt) (another (or (:project-name r) project-name) n)))
                             (state/members r))
                       (when (some same? (state/read-instance-worktrees id)) (str "the session of " id)))))]
    (or (some (fn [[wt e]] (when-let [who (another (:project-name e) (:session-name e))] (when (same? wt) who)))
              (state/read-registry))
        (when (and (not own?) (fs/exists? wt-path) (fs/directory? (state/state-dir)))
          (some recorded (for [d (fs/list-dir (state/state-dir))
                               :let [id (str (fs/file-name d))]
                               :when (and (fs/directory? d) (not (ours id)))]
                           id))))))

(defn- refuse-anothers-worktree!
  "Throw {:reason :anothers-worktree :held-by …} where another session has `ctx`'s worktree: a
   refusal, before anything is stopped, made or recorded, and never kept as a start failure."
  [verb {:keys [name wt-path] :as ctx}]
  (when-let [who (worktree-holder ctx)]
    (throw (ex-info (str "Refusing to " (clojure.core/name verb) " session " name " in " wt-path ": it is the worktree of "
                         who ". A session's services run in a worktree of its own: use that session, or start " name
                         " without :path or with a directory no session has.")
                    {:reason :anothers-worktree :path (str wt-path) :session name :held-by who}))))

(defn- worktree-lock [wt-path]
  (str "worktree-" (java.util.UUID/nameUUIDFromBytes (.getBytes ^String (unfollowed wt-path) "UTF-8"))))

(defn- with-session
  "Run `(f ctx)` holding session `name`'s lifecycle lock, `ctx` read under it — so a verb that
   waited reads what the one before it left. Every verb is of the runtime the session is registered
   on (`as-registered`): an up moves it to its caller's only once a down took it off that one, since
   the chat a person has in it runs until that down
   [a-session-moves-runtimes-only-over-a-down]. One that starts it is refused in another session's
   worktree (`refuse-anothers-worktree!`), and holds that worktree's lock from asking to its end, so
   of two sessions started in one directory at once the second finds the first there."
  [name opts verb f]
  (let [{:keys [project-name]} (with-context name opts)]
    (let [key (state/session-key project-name name)]
      (with-verb-lock (session-lock key) key verb
        (fn []
          (let [ctx (with-context name opts)]
            (if (#{:up :restart :reset} verb)
              (with-verb-lock (worktree-lock (:wt-path ctx)) (:wt-path ctx) verb
                #(do (refuse-anothers-worktree! verb ctx)
                     (f (as-registered ctx))))
              (f (as-registered ctx)))))))))

(defn- with-runtime-stop
  "Run `f` holding the lock every stop of a session on runtime `instance-id` holds, for `verb`, from
   asking who else is up on that runtime until its own container is stopped and its registry entry
   gone. So of two sessions stopped at once the second finds the first gone, and one of them commits
   the down. Taken inside the session's own lock, never the other way round."
  [{:keys [instance-id]} verb f & [opts]]
  (with-verb-lock (str "runtime-" (state/file-safe instance-id)) (str "runtime " instance-id) verb f opts))

(defn ^{:malli/schema [:=> [:cat :string :map] :map]}
  session-coords
  "Resolve {:wt-path :instance-id} for a named session: its worktree, and the runtime it is on —
   or, while it is down, the one it would come up on."
  [name opts]
  (let [{:keys [wt-path instance-id on]} (with-context name opts)]
    {:wt-path wt-path :instance-id (or on instance-id)}))

(defn ^{:malli/schema [:=> [:cat :string :map] [:maybe [:map [:instance-id :string] [:key [:maybe :string]]]]]}
  runtime-of
  "The runtime the named session is up on, as {:instance-id :key}, or nil when it is down. `:key`
   is nil for a runtime started before runtimes recorded the key they were started under."
  [name opts]
  (let [{:keys [wt-path on]} (with-context name opts)]
    (when on
      {:instance-id on
       :key         (engine/runtime-key-of wt-path)})))

(defn- weight-from-worktree
  "Fallback reading of provisioned weight for a session whose profile snapshot
   did not survive — its state dir was reclaimed, or it predates profile.edn.
   The worktree SHAPE is the profile's `:worktree :strategy` made durable: the
   :lite strategy symlinks the project's own checkout, the full strategy builds a
   real worktree. nil when there is no worktree left to read."
  [wt-path]
  (cond
    (fs/sym-link? wt-path)  :light
    (fs/directory? wt-path) :heavy
    :else                   nil))

(defn ^{:malli/schema [:=> [:cat :string :map] :keyword]}
  session-weight
  "The `:weight` a named session's record should carry, read back from what
   `up!` actually provisioned rather than from what a caller assumed: the
   profile snapshot in its state dir, else the worktree shape. nil when neither
   survives — the provisioning is unknown, and the caller must not guess.

   This is the seam that keeps a session record honest: a full session (services
   + real worktree) is a workstream's runnable environment (`work/environment`
   selects on :heavy), a :lite one is not.

   Never throws. An unresolvable project or unreadable state dir is just another
   way of not knowing, and the daemon's every-5-minutes orphan sweep calls this
   per session — a throw there would take down the adoption invariant to get a
   display detail wrong."
  [name opts]
  (try
    (let [{:keys [wt-path project-name]} (with-context name opts)]
      (or (profiles/profile-weight (engine/read-profile-for-session project-name name))
          (weight-from-worktree wt-path)))
    (catch Exception _ nil)))

;; ---------------------------------------------------------------------------
;; A session is a container of nido's runtime
;;
;; A session's worktree is made on the code volume, and its services are its project's
;; declaration, brought up by `nido.session.container`. The verbs run in a process that reaches
;; the runtime — the core, or intake; a person's verb in the cli asks the core to run it
;; (`tasks.nido-session`).
;; ---------------------------------------------------------------------------

(defn- runtime-clutch [] (or (not-empty (System/getenv "NIDO_CLUTCH")) "legacy"))

(defn- session-state-id
  "The id of session `name`'s own state directory: the session's key, whatever runtime it is on —
   two sessions of one workstream are two containers, each with its own copy of every service."
  [project-name name]
  (state/session-key project-name name))

(defn ^{:malli/schema [:=> [:cat :string :map] :map]}
  runtime-ctx
  "What `nido.session.container` brings the named session up from, in this clutch: its clutch, its
   project, its worktree, its own state directory, its project's config directory, the release
   image, the clutch's user and volumes."
  [name opts]
  (let [{:keys [project-name wt-path]} (with-context name opts)
        clutch (runtime-clutch)]
    {:clutch        clutch
     :project       project-name
     :session       name
     :worktree      (str wt-path)
     :state-dir     (str (state/instance-state-dir (session-state-id project-name name)))
     :config-dir    (str (fs/path (core/nido-home) "projects" project-name))
     :release-image (System/getenv "NIDO_CONTAINER_IMAGE")
     :user          (container/own-user)
     :volumes       (container/volumes (System/getenv "NIDO_RUNTIME_VOLUMES") clutch)
     :log           core/log-step}))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  app-url
  "Where a person's browser reaches session `session` of project `project`'s app: the dashboard
   serves it under `<s>.<p>.localhost` on the port the clutch's dashboard is published on."
  [project session]
  (str "http://" (csession/host-of project session) ".localhost"
       (some->> (not-empty (System/getenv "NIDO_PORT")) (str ":"))))

(defn- project-ctx
  "What a project's services are brought up from in this clutch, without a session."
  [opts]
  (let [[project-name {:keys [directory]}] (resolve-project opts)
        clutch (runtime-clutch)]
    {:clutch clutch :project project-name :project-dir (str directory)
     :config-dir (str (fs/path (core/nido-home) "projects" project-name))
     :release-image (System/getenv "NIDO_CONTAINER_IMAGE")
     :user (container/own-user)
     :volumes (container/volumes (System/getenv "NIDO_RUNTIME_VOLUMES") clutch)
     :log core/log-step}))

(defn ^{:malli/schema [:=> [:cat :keyword [:maybe :string] :map] :any]}
  service!
  "Act on project service `svc` of the project `opts` names: :advance replaces its container with
   one on the image its declaration names now, keeping its data; :refresh brings the project's
   services up and renews its data by its declaration's `:refresh` steps, which read `:dump` (a
   path in the runtime the person names, a staging dump) as {{refresh.dump}}; :up brings every
   project service up."
  [verb svc opts]
  (if-not (verb-here?)
    (remote! "service" (or svc "-") (assoc opts :service-verb (keyword verb)))
    (let [{:keys [project] :as ctx} (project-ctx opts)
          decl (engine/load-session-edn project)]
      (case verb
        :advance (declared/advance! launch/call! ctx decl svc)
        :refresh (do (declared/services-up! launch/call! ctx decl)
                     (csession/refresh! launch/call! (assoc ctx :vars {"refresh.dump" (str (or (:dump opts) ""))})
                                        decl svc))
        :up      (declared/services-up! launch/call! ctx decl)))))

(defn- registry-entry [wt-path]
  (get (state/read-registry) (str wt-path)))

(defn- register!
  "Record session `name` in the registry under its worktree — with its container and the route
   the dashboard serves its app on, once `up` answered them; with the pid of its background
   bring-up, a placeholder, while that runs — and in its state directory's record, which says whose
   the directory is while the session is down, so no reclaim takes the copies it records. The entry
   is written last: where this throws, the registry says what it said before."
  [{:keys [project-name wt-path instance-id runtime-key name]} extra]
  (state/write-session! (session-state-id project-name name)
                        {:project-dir (str wt-path) :name name :project-name project-name})
  (state/upsert-registry! (str wt-path)
                          (merge {:project-dir  (str wt-path)
                                  :project-name project-name
                                  :instance-id  instance-id
                                  :runtime-key  runtime-key
                                  :session-name name
                                  :created-at   (core/now-iso)}
                                 (when-let [b (:id (proc/host-boot))] {:host-boot b})
                                 extra)))

(defn- write-home!
  "Write session `name`'s home: its briefing, MCP config and hooks; its app's URL where it has one.
   Throws where it cannot be made."
  [{:keys [project-name wt-path instance-id name]} route opts]
  (launcher/write-artifacts! {:session {:name name :project-dir (str wt-path)
                                        :project-name project-name :instance-id instance-id}
                              :app {:url (when route (app-url project-name name))}}
                             (:run-dir opts)))

(defn- make-worktree!
  "Make session `ctx`'s worktree where it is missing — a symlink, a jj workspace or a git worktree,
   as its profile and its project's VCS say — or make one `poisoned?` says is a poisoned jj workspace
   again, which its caller has seen is the session's own to remove. Answers whether it existed."
  [{:keys [project-name project-dir wt-path branch base name]} profile poisoned?]
  (let [exists? (fs/exists? wt-path)]
    (cond
      poisoned?
      (do (core/log-step (str "Worktree at " wt-path " is poisoned (empty working copy, @ on the root commit) — recreating."))
          (remove-jj-workspace! project-dir wt-path branch branch false)
          (create-jj-workspace! project-dir wt-path branch base))
      exists? (core/log-step (str "Worktree already exists at " wt-path " — starting session."))
      (= :symlink (-> profile :worktree :strategy)) (create-symlink-worktree! wt-path (-> profile :worktree :target))
      (jj-source-repo? project-dir) (create-jj-workspace! project-dir wt-path branch base)
      :else (create-git-worktree! project-dir wt-path branch base))
    ;; The one write over a recorded profile: this start made the working copy it describes.
    ;; Before the session home, which reads it back to choose the briefing.
    (when-not exists?
      (engine/write-profile-for-session! project-name name profile))
    exists?))

(defn- of-preview
  "The preview's `f`, resolved as it is called: the preview reads where a session's code is from here."
  [f]
  (requiring-resolve (symbol "nido.session.preview" (clojure.core/name f))))

(defn- before-admission!
  "What bringing session `ctx` up needs that may itself wait for the machine's admission, had while
   the start holds none [no-hold-and-wait]: its project's services brought up where the
   declaration has one built from source, whose build is a Job — they outlive this start and are no
   part of what it is admitted for — and its briefing's design rendered, a fukan Job, which needs
   the worktree alone. Answers the rendered design, for `launcher/*design-section*`."
  [{:keys [project-name wt-path name]} profile opts]
  (when (profiles/services-provisioned? profile)
    (let [decl (engine/load-session-edn project-name)]
      (when (some :build (declared/of-scope decl :project))
        (declared/services-up! launch/call!
                               (select-keys (runtime-ctx name opts) [:clutch :project :cli :log])
                               decl))))
  (launcher/design-section project-name (str wt-path)))

(defn- bring-up!
  "Bring session `ctx`'s container and its project's services up (`csession/up!`) — unless its
   profile provisions no services — then register it and write its home. Blocking. Where its entry
   cannot be written, the container this made or started is stopped again: nothing would say it
   runs. Once it is written the session is up, and stays so whatever its home's writing throws —
   which is answered as :home-error, for `up!` to throw once it has recorded the session up."
  [{:keys [project-name wt-path name] :as ctx} profile opts]
  ;; The state directory says whose it is before anything is provisioned into it: a first
  ;; bring-up that runs past the reclaim's grace (a session image build, a long setup) is then a
  ;; session down-not-gone, never an orphan whose copies a sweep releases under it (r2-sessions 12).
  (state/write-session! (session-state-id project-name name)
                        {:project-dir (str wt-path) :name name :project-name project-name})
  (let [decl (engine/load-session-edn project-name)
        r    (when (profiles/services-provisioned? profile)
               (csession/up! launch/call! (runtime-ctx name opts) decl))]
    (try (register! ctx (when r {:container (:container r) :route (:route r)}))
         (catch Throwable e
           (when (:started? r) (csession/stop-failed! launch/call! (runtime-ctx name opts)))
           (throw e)))
    (let [home-error (try (write-home! ctx (:route r) opts) nil (catch Throwable e e))]
     (core/log-step (str "Session " project-name "/" name " is up"
                         (when r (str " in " (:container r)))
                         (when (:route r) (str " — its app at " (app-url project-name name)))))
     (cond-> (assoc (dissoc r :started?) :session name :worktree (str wt-path))
       home-error (assoc :home-error home-error)))))

;; ---------------------------------------------------------------------------
;; Bringing a session up in the background
;;
;; A session a person starts is usable — its worktree, its home — long before its container has
;; built its image, made its copies and started its app, so `up!` can return at that point and
;; leave the bring-up to a detached bb, in the process's own container, running the ordinary
;; blocking `up!`. Until that finishes, the session's registry entry is a PLACEHOLDER naming the
;; bring-up's pid, so `session-from-cwd` resolves the session and no reading takes it for up. The
;; bring-up's own registration replaces it whole; one that fails is kept as a start failure.
;; ---------------------------------------------------------------------------

(defn- live-boot-pid
  "The background bring-up this worktree's placeholder names — its verb container's id, or outside
   nido's runtime its pid — while it still runs (`state/boot-live?`); nil once it has ended or when
   there is none."
  [wt-path]
  (let [entry (registry-entry wt-path)]
    (when (and (= :booting (state/entry-phase entry)) (state/boot-live? entry))
      (or (:boot-verb entry) (:boot-pid entry)))))

(defn- clear-placeholder!
  "Drop the worktree's registry entry when it is a placeholder. A full entry is never touched."
  [wt-path]
  (when (= :booting (state/entry-phase (registry-entry wt-path)))
    (state/remove-from-registry! (str wt-path))))

(defn- clearing-entry!
  "Run `f`, which takes what session `name`'s failed start left out of the registry. Where it throws
   that is logged and no more, so the start's own failure is the one told."
  [name f]
  (try (f)
       (catch Exception t
         (core/log-step (str "warning: the registry entry of " name "'s failed start was not cleared: "
                             (ex-message t))))))

(def ^:private boot-opts
  "The options a background bring-up is started with: which runtime it comes up on, and all that a
   failed start keeps, since it is the one that keeps it — the caller's :origin among them. Keyed
   the way the session:up task reads them back."
  (into [:runtime-key :origin] (remove #{:project} kept-opts)))

(defn- boot-log
  "Where the background bring-up of session `name` writes its output: in its own state directory."
  [project-name name]
  (str (fs/path (state/instance-state-dir (session-state-id project-name name)) "logs" "up.log")))

(defn- spawn-boot!
  "Run the blocking `up!` for `name` in a bb this process does not hold — `nido:session:up :wait
   true`, an owned process in this container, its clutch's operator Enclosure, started through
   platform-launch's start-owned!, its output to `boot-log` — and return that process's pid. No
   connection is held to it, so it outlives the verb that returns and the cli that asked."
  [name {:keys [project-name]} opts]
  (let [log  (boot-log project-name name)
        args (concat ["--config" (str (fs/path (core/nido-source-dir) "bb.edn"))
                      "nido:session:up" ":project" project-name name ":wait" "true"]
                     (mapcat (fn [k] (when-some [v (plain-data (get opts k))] [(str k) (pr-str v)])) boot-opts))]
    (fs/create-dirs (fs/parent log))
    (let [sp (try (launch/start-owned! (launch/operator-enclosure)
                                       (launch/argv-in (str (core/nido-source-dir))
                                                       (clutch/child-env)
                                                       (into ["sh" "-c" "exec \"$@\" > \"$0\" 2>&1" (str log) "bb"]
                                                             args))
                                       {:in :kept :out :kept :err :kept} :enclosure)
                  (catch Exception e {:started false :because (or (ex-message e) (str e))}))]
      (when-not (:started sp)
        (throw (ex-info (str "Failed to start the background bring-up of " name)
                        {:session name :error (:because sp)})))
      (:pid sp))))

(defn- brief-starting!
  "Write session `ctx`'s home for a start handed to the background, without its design, whose fukan
   reading may take a while. What an earlier up recorded of its services goes first: a container
   that stopped without a down, by a reboot, left it, and they are only starting now. Throws where
   the home cannot be made."
  [{:keys [project-name name] :as ctx} opts]
  (csession/forget-services! (str (state/instance-state-dir (session-state-id project-name name))))
  (binding [launcher/*render-design?* false]
    (write-home! ctx nil opts)))

(defn- open-here!
  "The `:wait false` half of `up!` in a verb container, under the session's lock: the session made
   addressable — its worktree, its home and a placeholder in the registry naming this verb
   container — before the bring-up this container then runs to its end. Throws, registering nothing,
   where its home cannot be made."
  [ctx opts verb]
  (brief-starting! ctx opts)
  (register! ctx {:boot-verb verb}))

(defn- open!
  "The `:wait false` half of `up!` outside nido's runtime, under the session's lock: the session made addressable — its
   worktree, its home and a placeholder in the registry — and its bring-up handed to a background
   `up!`, which takes the same lock, so it starts only once the placeholder is written. Answers
   {:session :boot-pid :log}; throws, starting nothing, where its home cannot be made."
  [{:keys [project-name wt-path name] :as ctx} opts]
  (if-let [pid (live-boot-pid wt-path)]
    (let [log (boot-log project-name name)]
      (core/log-step (str "Session " name " is already starting in the background (log: " log ")."))
      {:session name :boot-pid pid :log log})
    (do
      ;; The bring-up writes the briefing again, design and all, once the container is up.
      (brief-starting! ctx opts)
      (let [pid (spawn-boot! name ctx (assoc opts :runtime-key (:runtime-key ctx)))
            log (boot-log project-name name)]
        (register! ctx {:boot-pid pid})
        (core/log-step (str "Bringing " project-name "/" name " up in the background (pid " pid ", log: " log ")"))
        {:session name :boot-pid pid :log log}))))

(def ^:private presence-ms
  "How long a verb waits, for the runtime's lock and the core together, to record that a session came
   up or was stopped beside another: past it the core's own look at the heartbeats says it."
  10000)

(defn- say-presence!
  "What the core answered of `f`, the recording that session `ctx` `what`, asked off this thread for
   until `until`, in epoch ms, bound as this one is. One it did not take is logged and nothing else;
   what of `presence-ms` was gone before it was asked went on the runtime's lock."
  [{:keys [name]} what until f]
  (let [said (promise)
        left (max 1 (- until (System/currentTimeMillis)))
        secs #(format "%.1fs" (/ % 1000.0))
        f    (bound-fn* f)]
    (doto (Thread. ^Runnable #(deliver said (try (f) (catch Throwable t {:cause (or (ex-message t) (str t))}))))
      (.setDaemon true) (.start))
    (let [{:keys [answer cause]} (deref said left
                                      {:cause (if (< left (/ presence-ms 2))
                                                (str "another verb on its runtime took " (secs (- presence-ms left)) " of the "
                                                     (secs presence-ms) ", and the core did not say in the rest")
                                                (str "the core did not say within " (secs left)))})]
      ;; a refusal says the core holds it already, or holds no such session: neither is a failure
      (when-not (#{:recorded :core-refused :no-port :no-session} answer)
        (core/log-step (str "the core does not know yet that " name " " what " (" (or cause answer)
                            "); it reads it off the heartbeat"))))
    nil))

(defn- commit-up!
  "Record in the core that session `ctx`, just brought up, is up — under the lock a stop on its
   runtime holds, so one that found it still coming up has committed what it does before this
   [comes-up-in-the-log-with-its-bring-up]. The session is up whatever comes of it: nothing here
   throws, and the wait is bounded."
  [{:keys [project-name instance-id wt-path name] :as ctx}]
  (try
    (let [until (+ (System/currentTimeMillis) presence-ms)]
      (with-runtime-stop ctx :up
        ;; read under the lock: a stop that ended meanwhile left no entry, and nothing is up to record
        #(when-let [m (state/member wt-path (registry-entry wt-path))]
           (say-presence! ctx "is up" until (fn [] (service-job/session-up! project-name instance-id name m))))
        {:wait-ms presence-ms}))
    (catch Throwable t
      (core/log-step (str "the core does not know yet that " name " is up (" (or (ex-message t) (str t))
                          "); it reads it off the heartbeat")))))

(defn ^{:malli/schema [:=> [:cat :string :map] :any]}
  up!
  "Bring the named session up: make its worktree where missing, then its container from its
   project's session image and its copy of each of its project's services (`csession/up!`), and
   register and brief it. Idempotent — a running session is left running and briefed again. One
   registered on a runtime stays on it whatever `:runtime-key` says, until a down takes it off.

   By default returns once the session's services answer healthy and its home is made, or throws;
   where the home alone could not be made the session is up, and says so. `:wait false`
   returns as soon as the worktree, the session home and a registry placeholder exist, and brings
   the container up in a detached `nido:session:up :wait true` whose output is its state
   directory's `logs/up.log`, answering {:session :boot-pid :log}; a start that fails there is kept
   like any other (nido.session.failure), not thrown here. A session whose profile provisions no
   services is made in place either way.

   Worktree creation routes by source-repo VCS: jj-colocated → `jj workspace add`; plain git →
   `git worktree add`. A poisoned jj worktree is recreated, which removes it, so that is refused
   {:reason :not-owned} like destroy! for one not the session's own. A `:path` naming a worktree
   another session has is refused {:reason :anothers-worktree :held-by …}.

   Where a destroy stopped as it removed the worktree, the answer holds :warning, which says so and
   what puts the files back: every caller shows it to whoever asked."
  [name opts]
  (telling-missing name opts (fn []
  (if-not (verb-here?)
    (remote! "up" name opts)
  (let [{:keys [branch project-name]} (with-context name opts)
        profile (effective-profile project-name opts)]
    (refuse-unnameable! name branch)
    (with-session
     name opts :up
     (fn [{:keys [wt-path] :as ctx}]
       (let [existed?  (fs/exists? wt-path)
             poisoned? (and existed? (jj-worktree-poisoned? wt-path))]
         ;; A refusal, so before the start that keeps a failure, and before anything is dropped:
         ;; recreating removes the worktree.
         (when poisoned? (refuse-not-owned! :recreate ctx))
         (keeping-failure
          ;; the verb this start is the start of: a restart's and a reset's is theirs
          (::start-of opts :up) name opts ctx existed?
          (fn []
            (try
              (forget-kept! ctx)
              (make-worktree! ctx profile poisoned?)
              (catch Throwable e
                ;; The placeholder a background start outside nido's runtime found here is its own;
                ;; one asked beside a boot that still runs leaves that boot's.
                (when-not (and (false? (:wait opts)) (live-boot-pid wt-path))
                  (clearing-entry! name #(clear-placeholder! wt-path)))
                (throw e)))
            ;; A session running now is briefed again in place: its bring-up finds everything
            ;; running. One whose entry still names a container that stopped without a down — a
            ;; reboot, a dockerd restart — is not running: it is brought up as any other, placeholder
            ;; and admission included (r5-sessions I1). `session-live?` reads its heartbeat.
            (let [live? (state/session-live? (registry-entry wt-path))
                  bg?   (and (false? (:wait opts)) (profiles/services-provisioned? profile) (not live?))]
              (cond
                (and bg? (not (verb-id))) (open! ctx opts)
                (and bg? (live-boot-pid wt-path) (not= (verb-id) (live-boot-pid wt-path)))
                (do (core/log-step (str "Session " name " is already coming up (" (live-boot-pid wt-path) ")."))
                    {:session name :boot-verb (live-boot-pid wt-path)})
                :else
                (let [;; the entry a placeholder replaces: one naming a container that stopped without a
                      ;; down (a reboot, a dockerd restart), kept so a failed bring-up puts it back
                      stale (let [e (registry-entry wt-path)]
                              (when (and bg? (:container e) (not= :booting (state/entry-phase e))) e))]
                  (try
                    (when bg? (open-here! ctx opts (verb-id)))
                    ;; A running session is only briefed again: nothing to admit (r4-sessions N4).
                    ;; Admission is inside the try: one that throws leaves the session down as a
                    ;; failed bring-up does (r7-sessions N1). What waits for another start's admission
                    ;; is had first, so nothing is waited for while this start holds a lease.
                    (binding [launcher/*design-section* (when-not live? (before-admission! ctx profile opts))]
                      (when-not live? (admit!))
                      (let [r (bring-up! ctx profile opts)]
                        ;; what its last down ended may start again
                        ((of-preview 'allow!) project-name name)
                        (commit-up! ctx)
                        (when-let [e (:home-error r)]
                          (throw (ex-info (str "Session " project-name "/" name " is up, but its session home could not"
                                               " be made: " (or (ex-message e) (str e))
                                               ". Run the up again once what stopped it is repaired.")
                                          {:reason :no-session-home :session name} e)))
                        (with-verb-peak r)))
                    (catch Throwable e
                      ;; A bring-up that failed — by an Exception or an Error — leaves the session
                      ;; down, so the entry that said it was coming up goes with it — and the stale entry it replaced comes back,
                      ;; so the stopped container it names is still held as a casualty of its stop
                      ;; and offered to a revive (r6-sessions N2) — but only while that container is
                      ;; still there: one the bring-up removed (a changed image) is no stop to revive,
                      ;; and an entry naming it would linger (r7-sessions N1). Only an answer that
                      ;; the container is gone drops it: a runtime that did not answer (the failure
                      ;; may be that very outage) keeps the entry (r8-sessions N1).
                      ;; A registry that cannot be written now (a full disk, which may be the failure
                      ;; itself) keeps the placeholder of a bring-up that has ended, which reads down.
                      (clearing-entry!
                       name
                       #(if (and stale (not (try (csession/gone? launch/call! nil (str (:container stale)))
                                                 (catch Exception _ false))))
                          (when (= :booting (state/entry-phase (registry-entry wt-path)))
                            (state/upsert-registry! (str wt-path) stale))
                          (clear-placeholder! wt-path)))
                      (throw e))))))))))))))))

(defn- chat-dirs
  "The directories a person's agent chat of session `ctx` runs in — its worktree and its session
   home — which its Session's AccountingRow meters at a down beside those of every other session
   the Session carried [session-row]."
  [{:keys [project-name wt-path name]}]
  [(str wt-path) (str (state/session-home-dir project-name name))])

(defn- others-up
  "The names of the other sessions up on the runtime session `ctx` is on. The runtime says whether
   an entry's container runs, since one whose stop was cut off, or that a reboot stopped, still has
   its entry; where it does not answer, its heartbeat does. One still coming up is not up."
  [{:keys [instance-id wt-path]}]
  (vec (for [[dir e] (state/read-registry)
             :when (and (= instance-id (:instance-id e)) (not= (str dir) (str wt-path))
                        (not= :booting (state/entry-phase e)))
             :let [runs? (when (:container e) (csession/runs? launch/call! nil (str (:container e))))]
             :when (if (some? runs?) runs? (state/session-live? e))]
         (:session-name e))))

(defn- commit-down!
  "Commit the down of the Session `ctx`'s session is on for `verb`, so its chat is metered and its
   chat's Enclosure ends — unless another session is up on that runtime (`others-up`), whose chat
   that down would end: none is owed then, only this session is recorded down, and the last one
   stopped commits it [down-committed-by-the-last-session]. Called under `with-runtime-stop`. One owed that the core
   did not take is said and a :down or a :restart goes on — a
   session's container is the person's to stop whatever the core holds. A :reset or a :destroy
   throws {:reason :down-not-committed}, before it stops or removes anything: it takes away what
   the core still holds the Session to have, and :force? is no answer to that."
  [{:keys [project-name instance-id wt-path name] :as ctx} verb]
  (let [now     (core/now-iso)
        at      (:created-at (registry-entry wt-path))
        stopped (cond-> {:name name :looked-at now} at (assoc :registered-at at))]
    (if-let [others (seq (others-up ctx))]
      (do (core/log-step (str "no down of " instance-id " is committed: " (str/join ", " others) " still up on it"))
          (say-presence! ctx "is taken down" (+ (System/currentTimeMillis) presence-ms)
                         #(service-job/session-stopped! project-name instance-id stopped)))
      (let [a (try (service-job/commit-down! project-name instance-id (chat-dirs ctx) stopped)
                   (catch Exception e {:answer :unreached :cause (or (ex-message e) (str e))}))]
        (when-not (or (#{:committed :no-port :no-session} (:answer a))
                      ;; the core holds no such Session: there is no down to commit
                      (and (= :core-refused (:answer a)) (= :not-a-session (:reason a))))
          (let [why (or (some-> (:reason a) clojure.core/name) (:cause a) (pr-str a))]
            (if (#{:reset :destroy} verb)
              (throw (ex-info (str "Refusing to " (clojure.core/name verb) " session " name
                                   ": the core did not commit its down (" why "). Nothing was stopped or removed. "
                                   "See that the core runs (`bb nido:core:status`), then run the " (clojure.core/name verb)
                                   " again; `bb nido:session:down` stops the session meanwhile.")
                              {:reason :down-not-committed :session name :down a}))
              (core/log-step (str "warning: the down of " instance-id " was not committed: " why)))))))))

(defn- end-chats-and-preview!
  "End what the dashboard runs in session `ctx` before its container goes by `verb`, :down or
   :destroy: no preview of its code starts from now on, then its chats end — the end of one's turn
   would have started a preview —, then the preview, whoever started it. Answers why each that could
   not be confirmed ended was not, having tried them all."
  [{:keys [project-name name]} opts verb]
  (let [tried (fn [f] (try (f) (catch Exception e (or (ex-message e) (str e)))))]
    (into [] (remove nil?)
          [(tried #((of-preview 'hold!) project-name name verb))
           (tried #(:why (csession/end-chats! launch/call! (runtime-ctx name opts))))
           (tried #((of-preview 'stop!) project-name name))])))

(defn- say-left!
  "Throw where ending session `name`'s chats or preview left something (`left`), the rest of `verb`
   done: whoever ran it is told, and running the verb again tries again. The board's bring-down
   (`nido.coordinator.work/bring-down!`) downs what is up, so it does not: it says what was left once."
  [name verb left]
  (when-let [left (seq (distinct left))]
    (throw (ex-info (str "The " (clojure.core/name verb) " of " name " is done but for what the dashboard ran in it: "
                         (str/join "; " left))
                    {:session name :left (vec left)}))))

(defn- stop!
  "Stop session `ctx`'s container and keep it, its registry entry gone, its chats and its preview
   ended first, for `verb` — a :reset is refused where the core did not commit the down
   (`commit-down!`). Answers what `csession/down!` does, with :left, why each of those that could
   not be ended was not (`say-left!`)."
  [{:keys [wt-path name] :as ctx} opts verb]
  (with-runtime-stop
   ctx verb
   (fn []
     (commit-down! ctx verb)
     (let [left (end-chats-and-preview! ctx opts :down)
           r    (csession/down! launch/call! (runtime-ctx name opts))]
       (state/remove-from-registry! (str wt-path))
       (core/log-step (str (:container r) ": " (clojure.core/name (:did r))))
       (assoc (dissoc r :chats-left) :left (cond-> left (:chats-left r) (conj (:chats-left r))))))))

(defn ^{:malli/schema [:=> [:cat :string :map] :any]}
  down!
  "Stop the named session's container and keep it: its worktree, its state and its copies of its
   project's services stay. The dashboard's chats in it and its preview end first; where one could
   not be, the container is stopped all the same and this then throws, naming it."
  [name opts]
  (if-not (verb-here?)
    (remote! "down" name opts)
    (with-session name opts :down #(let [{:keys [left] :as r} (stop! % opts :down)]
                                     (say-left! name :down left)
                                     (dissoc r :left)))))

(defn ^{:malli/schema [:=> [:cat :string :map] :any]}
  restart!
  "Internal: stop then start the named session. Used by the dashboard's restart button. Not
   exposed as a bb task — `bb nido:session:down` followed by `:up` covers the CLI case. Answers
   `up!`'s :warning."
  [name opts]
  (telling-missing name opts (fn []
  (if-not (verb-here?)
    (remote! "restart" name opts)
  (with-session
   name opts :restart
   (fn [{:keys [project-name runtime-key] :as ctx}]
     ;; Read before the stop: the runtime it is on, the Run directory its home links to and the
     ;; profile it came up with.
     (let [opts (assoc opts
                       :runtime-key runtime-key
                       :run-dir (or (:run-dir opts)
                                    (run-link/run-dir (state/session-home-dir project-name name)))
                       :profile (or (:profile opts) (engine/read-profile-for-session project-name name)))]
       (let [{:keys [left]} (stop! ctx opts :restart)
             ;; it is stopped: whatever throws from here on is a start that failed
             r (keeping-failure :restart name opts ctx true
                                #(up! name (assoc opts :wait true ::start-of :restart)))]
         (say-left! name :restart left)
         r))))))))

(defn ^{:malli/schema [:=> [:cat :string :map] :any]}
  reset!
  "Recovery for a session in a bad state: stop its container, release its copy of each of its
   project's services, then bring it up again — which makes it fresh copies from what each service
   holds now (a refreshed template, say). Its worktree and its container stay. Throws {:reason
   :down-not-committed}, having touched nothing, where the core did not commit the session's down. Answers
   `up!`'s :warning."
  [name opts]
  (telling-missing name opts (fn []
  (if-not (verb-here?)
    (remote! "reset" name opts)
  (with-session
   name opts :reset
   (fn [{:keys [project-name wt-path runtime-key] :as ctx}]
     (when-not (fs/exists? wt-path)
       (throw (ex-info "Worktree does not exist" {:path wt-path :name name})))
     (let [opts (assoc opts :runtime-key runtime-key   ; read before the stop, which forgets it
                       :profile (or (:profile opts) (engine/read-profile-for-session project-name name)))
           {:keys [left]} (stop! ctx opts :reset)
           ;; it is stopped: whatever throws from here on is a start that failed
           r (keeping-failure
              :reset name opts ctx true
              (fn []
                (let [{:keys [state-dir] :as rctx} (runtime-ctx name opts)
                      decl (engine/load-session-edn project-name)]
                  (doseq [s (declared/release! launch/call! rctx decl name state-dir)]
                    (core/log-step (str s ": " name "'s copy released")))
                  (up! name (assoc opts :wait true ::start-of :reset)))))]
       (say-left! name :reset left)
       r)))))))

(defn- take-out-of-checkout!
  "Before the symlink `wt-path` of session `name` goes: take what nido wrote for the session out of
   the checkout it points at, which outlives it — its launch hooks, its home with them, and the
   briefing Codex reads there, unless another registered session's worktree is that checkout too."
  [{:keys [project-name wt-path name]}]
  (launcher/remove-artifacts! project-name name)
  (when (fs/exists? wt-path)
    (let [checkout (canonical wt-path)]
      (when-not (some (fn [dir] (and (not= (str dir) (str wt-path)) (= checkout (canonical dir))))
                      (keys (state/read-registry)))
        (agent-guidance/remove! checkout)))))

(defn- remove-worktree!
  "Remove session `ctx`'s worktree by what is at its path. Throws {:reason :worktree-left :path …}
   where anything is still there, saying what stayed and how to go on, and throws, having removed
   nothing, where whether anything is there cannot be told."
  [{:keys [project-dir wt-path branch name] :as ctx} link? delete-branch?]
  (present? wt-path)
  (let [kept (when-not link? (kept-work ctx))
        jj?  (and (not link?) (fs/exists? wt-path)
                  (or (jj-workspace? wt-path) (boolean (and kept (emptied? wt-path)))))
        why  (try (cond
                    link? (do (take-out-of-checkout! ctx) (remove-symlink-worktree! wt-path) nil)
                    jj?   (do (remove-jj-workspace! project-dir wt-path branch branch delete-branch?) nil)
                    :else (remove-git-worktree! project-dir wt-path branch delete-branch?))
                  (catch Exception e (str e)))]
    (cond
      (present? wt-path)
      (throw (ex-info (str "Session " name " is stopped but not destroyed: its worktree " wt-path
                           " was not removed" (when why (str " — " why)) ". Its files there are kept, and so are "
                           "its container, its copies of its project's services, its state, links and profile. "
                           (cond
                             link? "Remove what holds the link"
                             (and jj? kept) (str "All it held is in jj commit " kept ". Clear what kept its files, "
                                                 "then destroy it again, which finishes")
                             jj?   "Clear what kept its files, then destroy it again with :force true, which finishes"
                             :else (str "If someone locked it, run `git worktree unlock " wt-path "` in " project-dir
                                        "; otherwise take what you need out of it and delete it"))
                           (when-not jj? ", then destroy it again, which finishes") ".")
                      {:reason :worktree-left :path (str wt-path) :session name :why why}))
      ;; what went wrong after the worktree was gone (its bookmark's deletion, say) keeps nothing
      why (core/log-step (str "warning: " wt-path " is removed, but " why)))))

(defn ^{:malli/schema [:=> [:cat :string :map] :boolean]}
  removal-begun?
  "Whether a destroy of the named session began to remove its worktree and stopped before it was
   gone: files may be missing there, which nobody deleted. A new up of it ends this."
  [name opts]
  (some? (kept-work (with-context name opts))))

(defn ^{:malli/schema [:=> [:cat :string :map] :any]}
  destroy!
  "Remove the named session: its container, its copy of each of its project's services, its state,
   links, profile, MCP config, home and registry entry, and its worktree. Its container is stopped
   first, then its worktree removed, and only once nothing is at the worktree's path is the rest:
   its copies and all else it has on disk stay as long as its worktree does.
   opts: {... :delete-branch? bool (default false) :force? bool (default false)
          :workstream id — the one it was for, which work it leaves is kept under}
   Also accepts :delete-branch and :force (no `?`) since `?` is a zsh glob char.

   Uncommitted work is not removed with the worktree (`keep-uncommitted-work!`): what a jj workspace
   holds is first set aside as a commit of its own in the repository, and a git worktree holding some is
   refused {:reason :uncommitted-work :path …}, once the session's container is stopped and with
   everything it has on disk kept. :force? removes it all the same.

   The worktree-removal layer is read from what is at the path. A symlink is removed itself,
   its target there or gone — the shared checkout is never touched, nor its uncommitted work
   set aside. Otherwise: `.jj/` dir → `jj workspace forget`; a `.git` entry → `git worktree
   remove`. A worktree that stays all the same — git's, when someone locked it — throws {:reason
   :worktree-left :path …}, saying what stayed and how to go on; a destroy run again finishes.
   A symlink's checkout is left without the briefing nido wrote for Codex, unless another session
   is registered on it.

   Throws {:reason :down-not-committed}, forced or not, having touched nothing, where the core did
   not commit the session's down (`commit-down!`).

   Throws ex-info {:reason :not-owned :path …}, having touched nothing, when the worktree (`:path`
   or the default) is not the session's own to remove: anything but its worktree-path strictly
   inside the project's worktrees dir, the project directory or above it, or a source checkout."
  [name opts]
  (if-not (verb-here?)
    (remote! "destroy" name opts)
  (let [delete-branch? (boolean (or (:delete-branch? opts) (:delete-branch opts)))
        force?         (boolean (or (:force? opts) (:force opts)))]
    (with-session
     name opts :destroy
     (fn [{:keys [project-dir project-name wt-path branch runtime-key] :as ctx}]
       (refuse-not-owned! :destroy ctx)
       (let [link?   (fs/sym-link? wt-path)
             ;; read under the lock: the session may have come up for a workstream meanwhile
             workstream (or (:workstream opts) (when (not= name runtime-key) runtime-key))
             rctx    (runtime-ctx name opts)
             left    (with-runtime-stop
                      ctx :destroy
                      (fn []
                        (commit-down! ctx :destroy)
                        (let [left (end-chats-and-preview! ctx opts :destroy)
                              left (into left (some-> (:chats-left (csession/down! launch/call! rctx)) vector))]
                          (state/remove-from-registry! (str wt-path))
                          left)))]
         ;; Once its container is stopped, so nothing the session ran writes past it, and before
         ;; anything of it is removed: a refusal here leaves a stopped session with all it has on
         ;; disk, whose next up lets previews start again.
         (try
           (when-not link?
             (keep-uncommitted-work! name (assoc ctx :workstream workstream) force?))
           (remove-worktree! ctx link? delete-branch?)
           (catch clojure.lang.ExceptionInfo e
             (throw (if (seq left)
                      (ex-info (str (ex-message e) " Of what the dashboard ran in it, this could not be ended: "
                                    (str/join "; " (distinct left)))
                               (assoc (ex-data e) :left (vec (distinct left))) e)
                      e))))
         ;; Its worktree gone, so goes the rest. Its copies first, from the record of them its
         ;; state directory holds.
         (let [r (csession/destroy! launch/call! rctx (or (engine/read-session-edn project-name) {}))]
           (core/log-step (str (:container r) ": removed"))
           (fs/delete-tree (state/instance-state-dir (session-state-id project-name name)))
           ;; Links, the profile and the MCP config live outside the state-dir, so destroy is the one
           ;; verb that has to say so out loud.
           (links/delete-links! (state/session-key project-name name))
           (fs/delete-if-exists (state/session-profile-path project-name name))
           (fs/delete-if-exists (launcher/session-mcp-path project-name name))
           (launcher/remove-artifacts! project-name name)
           (fs/delete-tree (state/session-home-dir project-name name))
           ;; its worktree gone, no preview starts of it whatever is said here
           ((of-preview 'allow!) project-name name)
           (say-left! name :destroy (cond-> left (:chats-left r) (conj (:chats-left r))))
           (dissoc r :chats-left))))))))

(defn ^{:malli/schema [:=> [:cat :string :map] :any]}
  status
  "Print status for a named session."
  [name opts]
  (let [{:keys [wt-path project-name]} (with-context name opts)
        entry (registry-entry wt-path)]
    (println "session:" name)
    (println "worktree:" wt-path)
    (println "exists?:" (fs/exists? wt-path))
    (cond
      (live-boot-pid wt-path)
      (println (str "services: coming up in the background (" (live-boot-pid wt-path)
                    ", log: " (if (:boot-verb entry)
                                (str (runtime/verb-dir (:boot-verb entry)) "/out")
                                (boot-log project-name name)) ")"))
      (:container entry)
      (do (println "container:" (:container entry))
          (when (:route entry) (println "app:" (app-url project-name name))))
      entry (println "services: none provisioned")
      :else (println "services: down"))))

(defn ^{:malli/schema [:=> [:cat :string :map] [:maybe :Path]]}
  resolve-cd-target
  "Resolve (as a path string) the directory a tab for session `name` opens at, or throw with a
   hint (`spawn-tab!`).

   `:cd` selects the target:
     :home (default) — the session-home (CLAUDE.md, .mcp.json live here)
     :worktree       — the worktree symlink inside session-home, with a
                       fallback to the on-disk worktree path when the
                       session-home is gone (downed sessions retain
                       their worktree).

   Throws if `:cd home` and the session-home is missing, or if `:cd worktree`
   and neither the session-home symlink nor the on-disk worktree exists."
  [name opts]
  (let [[project-name project] (resolve-project opts)
        cd-target    (let [v (:cd opts)
                           s (cond (nil? v) "home"
                                   (or (keyword? v) (symbol? v)) (clojure.core/name v)
                                   :else (str v))]
                       (case s
                         "home" :home
                         "worktree" :worktree
                         (throw (ex-info (str "Invalid :cd value " (pr-str v))
                                         {:value v :valid #{"home" "worktree"}
                                          :hint "Pass :cd home (default) or :cd worktree"}))))
        session-home (state/session-home-dir project-name name)
        home-exists? (fs/exists? session-home)]
    (case cd-target
      :home
      (do
        (when-not home-exists?
          (throw (ex-info (str "No session home for '" name "' — is it running?")
                          {:expected session-home
                           :hint "Run `bb nido:session:up` to bring it up."})))
        session-home)

      :worktree
      (let [via-home   (str (fs/path session-home "worktree"))
            on-disk    (worktree-path project-name (:directory project) name)
            resolved   (cond
                         (and home-exists? (fs/exists? via-home)) via-home
                         (fs/exists? on-disk)                     on-disk
                         :else                                    nil)]
        (when-not resolved
          (throw (ex-info (str "Worktree no longer exists for '" name "'")
                          {:session-home via-home
                           :on-disk      on-disk
                           :hint "Run `bb nido:session:up` to recreate the worktree."})))
        resolved))))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  warp?
  "True when a spawned session opens as a tab for the person: inside Warp on
   this machine, or always when their desk is on another machine. Otherwise a
   session is entered with `nido shell <session>`."
  []
  (desk/opens-terminals?))

(defn ^{:malli/schema [:=> [:cat :string :map] :any]}
  spawn-tab!
  "Ask the person's desk for a new tab at the session's directory (`resolve-cd-target`) and return
   that path. The TUI calls this when `warp?`; otherwise it names `nido shell <session>`.

   `:command`, when given, runs in the tab as though typed at its prompt — on
   nido's host, wherever the person's tab is.

   `:dir`, when given, is where the tab opens instead — a resumed conversation reopens in the cwd
   it ran in, which may lie below the home or the worktree. `:auto-up?` brings the session up
   first."
  [name {:keys [command dir] :as opts}]
  (when (:auto-up? opts) (up! name opts))
  (let [path (str (or dir (resolve-cd-target name opts)))
        ;; the session the tab is for, so a desk on the person's machine opens it as
        ;; `nido shell` into the session's container
        project (try (first (resolve-project opts)) (catch Exception _ nil))]
    (desk/request! (cond-> {:kind :terminal :dir path}
                     command (assoc :command command)
                     project (assoc :session {:project (str project) :name (str name)})))
    path))

(defn- worktree-dir?
  "True if `dir` is a session worktree root. A git worktree's root has a
   `.git` entry (a file in linked worktrees, a directory in the main
   checkout); a jj workspace's root has a `.jj/` entry instead."
  [dir]
  (or (fs/exists? (fs/path dir ".git"))
      (fs/exists? (fs/path dir ".jj"))))

(defn- find-session-names
  "Recursively enumerate worktree roots under base. A directory that is
   itself a worktree terminates the descent — its session name is its path
   relative to base (so slash-namespaced names like `fix/foo` survive)."
  [base]
  (letfn [(walk [dir]
            (cond
              (worktree-dir? dir)  [dir]
              (fs/directory? dir)  (mapcat walk (fs/list-dir dir))
              :else                []))]
    (->> (walk base)
         (map #(str (fs/relativize base %)))
         sort)))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  list-all-data
  "Programmatic counterpart to `list-all`. Returns
   `{:project-name <name> :worktrees-dir <path> :sessions [{...}]}` where each
   session map carries `:name :worktree :container`, `:container` nil for a session
   that isn't registered (i.e. down)."
  [opts]
  (let [[project-name {:keys [directory]}] (resolve-project opts)
        base (worktrees-dir project-name directory)
        registry (state/read-registry)
        sessions (when (fs/exists? base)
                   (mapv (fn [n]
                           (let [wt-path (str (fs/path base n))]
                             {:name      n
                              :worktree  wt-path
                              :container (:container (get registry wt-path))}))
                         (find-session-names base)))]
    {:project-name project-name
     :worktrees-dir base
     :sessions (or sessions [])}))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  list-all
  "List every session for a project, with the container of each that is up."
  [opts]
  (let [{:keys [project-name worktrees-dir sessions]} (list-all-data opts)]
    (println "project:" project-name)
    (println "worktrees-dir:" worktrees-dir)
    (if (empty? sessions)
      (println "(no sessions)")
      (doseq [{:keys [name container]} sessions]
        (println (str "- " name (when container (str "  [" container "]"))))))))

;; ---------------------------------------------------------------------------
;; Link tracking (notion tickets, GH PRs, slack threads, etc.)
;;
;; Persistent at ~/.nido/state/<instance-id>/links.edn — survives down/up,
;; removed by destroy. Mutations re-render the session-home CLAUDE.md so
;; the next session start sees the change. Project + session can be
;; auto-resolved when invoked from a session-home cwd.
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat [:? :any]] [:maybe :map]]}
  session-home-coords-from-cwd
  "If cwd is a session-home (~/.nido/sessions/<project>/<session>/),
   return [project session]. Otherwise nil. The session name may itself
   contain slashes (feat/x), so it's everything after the first segment
   (the project) — not merely the second path segment."
  ([] (session-home-coords-from-cwd (System/getProperty "user.dir")))
  ([cwd]
   (let [cwd  (abs-path cwd)
         root (abs-path (state/sessions-root))]
     (when (and (str/starts-with? cwd (str root "/"))
                (not= cwd root))
       (let [rel   (subs cwd (inc (count root)))
             slash (str/index-of rel "/")]
         (when slash
           [(subs rel 0 slash) (subs rel (inc slash))]))))))

(defn ^{:malli/schema [:=> [:cat [:? :any]] [:maybe :Path]]}
  worktree-from-cwd
  "Resolve the worktree path for a cwd anywhere in a session's footprint —
   inside the worktree (registry → session-from-cwd) OR at the session-home
   (~/.nido/sessions/<p>/<s>/, which is not itself a jj workspace). This is the
   home-aware union that lets cwd-based verbs (e.g. review:loop) reach the code
   regardless of where in the session the agent stands. Returns the worktree
   path string, or nil when cwd belongs to no known session."
  ([] (worktree-from-cwd (System/getProperty "user.dir")))
  ([cwd]
   (or (:worktree (session-from-cwd cwd))
       (when-let [[project session] (session-home-coords-from-cwd cwd)]
         (when-let [{:keys [directory]} (get (config/read-projects) project)]
           (worktree-path project directory session))))))

(defn- resolve-link-coords
  "Resolve [project-name session-name links-key worktree] for a link
   command. Order of project/session resolution:
     1. explicit :project + positional <session>
     2. cwd inside a worktree (registry) → session-from-cwd
     3. cwd is a session-home → legacy derivation
   Throws with a useful hint if none work."
  [opts session-arg]
  (let [explicit-project (some-> (:project opts) name)
        from-cwd         (session-from-cwd)
        home-coords      (session-home-coords-from-cwd)
        project-name     (or explicit-project (:project from-cwd) (first home-coords))
        session-name     (or session-arg (:session from-cwd) (second home-coords))]
    (when-not (and project-name session-name)
      (throw (ex-info "Could not resolve project + session for link command"
                      {:hint (str "Pass :project <p> <session> explicitly, "
                                  "or cd into the worktree (or session home) first.")
                       :project project-name :session session-name})))
    (let [projects (config/read-projects)]
      (when-not (contains? projects project-name)
        (throw (ex-info (str "Unknown project: " project-name)
                        {:registered (vec (keys projects))}))))
    (let [{:keys [directory]} (get (config/read-projects) project-name)
          worktree    (worktree-path project-name directory session-name)]
      [project-name session-name (state/session-key project-name session-name) worktree])))

(defn ^{:malli/schema [:=> [:cat :any :map] :any]}
  link-add!
  "Append/replace a link for the resolved session. opts must include
   :type and :url; :title is optional. project + session may be passed
   explicitly or auto-resolved from cwd."
  [session-arg opts]
  (let [[project session links-key worktree] (resolve-link-coords opts session-arg)]
    (links/add! links-key (select-keys opts [:type :url :title]))
    (try (launcher/rerender-briefing! project session (engine/resolve-instance-id worktree))
         (catch Exception e
           (core/log-step (str "warning: briefing rerender: " (ex-message e)))))
    (println (str "Added link to " project "/" session
                  " (" (name (:type opts)) "  " (:url opts) ")"))))

(defn ^{:malli/schema [:=> [:cat :any :map] :any]}
  link-remove!
  "Drop the link with matching :url from the resolved session."
  [session-arg opts]
  (let [[project session links-key worktree] (resolve-link-coords opts session-arg)
        url (:url opts)]
    (when-not url
      (throw (ex-info "Missing :url" {:hint "Pass :url <url-to-remove>"})))
    (links/remove-by-url! links-key url)
    (try (launcher/rerender-briefing! project session (engine/resolve-instance-id worktree))
         (catch Exception e
           (core/log-step (str "warning: briefing rerender: " (ex-message e)))))
    (println (str "Removed link from " project "/" session " (" url ")"))))

(defn ^{:malli/schema [:=> [:cat :any :map] :any]}
  link-list
  "Print the resolved session's links grouped by type. No-op message
   when empty."
  [session-arg opts]
  (let [[project session links-key _] (resolve-link-coords opts session-arg)
        entries (links/read-links links-key)]
    (println (str "links for " project "/" session ":"))
    (if (empty? entries)
      (println "  (none)")
      (doseq [[t ls] (links/group-by-type entries)]
        (println (str "  " (links/display-labels t (name t))))
        (doseq [{:keys [url title]} ls]
          (println (str "    " url
                        (when (seq title) (str " — " title)))))))))
