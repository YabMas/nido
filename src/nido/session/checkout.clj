(ns nido.session.checkout
  "A runtime's own checkout: a jj workspace of the project, outside every member's worktree, whose
   working copy is the merge of every member's working copy. A runtime of jj-workspace sessions
   runs out of it, so every file a member changes — code, resources, templates, config — reaches
   the runtime once the checkout is brought up to date, and no member's worktree backs anyone
   else's runtime.

   The checkout's working-copy commit is a COPY of the merge, parented on the root, never the
   merge itself: a merge is a descendant of the members' working-copy commits, which jj rebases
   every time a member snapshots, and a workspace sitting on a rebased commit goes stale and comes
   back with whatever conflicts the rebase wrote. A copy is no one's descendant."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.core :as core]
   [nido.platform.launch :as launch]
   [nido.session.state :as state]))

(defn ^{:malli/schema [:=> [:cat :Path] :boolean]}
  jj-workspace?
  "Is `dir` a jj workspace of a colocated source — its `.jj/repo` a pointer file, not the repo?"
  [dir]
  (fs/regular-file? (str (fs/path dir ".jj" "repo"))))

(defn ^{:malli/schema [:=> [:cat :session/instance-id] :Path]}
  checkout-dir
  "Where runtime `instance-id`'s checkout lives: inside its state directory, which no worktree is."
  [instance-id]
  (str (fs/path (state/instance-state-dir instance-id) "checkout")))

(defn- workspace-name
  "The jj workspace name of runtime `instance-id`'s checkout, spelled `state/file-safe` so two
   runtimes with two state directories — `p--feat~x` and `p--feat-x` — get two workspaces."
  [instance-id]
  (str "nido-runtime-" (state/file-safe instance-id)))

(def ^:private vcs-ms
  "The deadline of one jj or git command over a checkout: a read, a workspace add, a merge."
  600000)

(defn- jj-result!
  "Run jj in `dir` and return what it answered, `:out` and `:err`. `snapshot?` false passes
   `--ignore-working-copy`, so `dir`'s files are neither read nor written. Throws on a non-zero
   exit, naming the command and its stderr."
  [dir snapshot? & args]
  (let [argv (cond->> args (not snapshot?) (cons "--ignore-working-copy"))
        r    (launch/sh! {:dir (str dir) :timeout-ms vcs-ms} "jj" argv)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "jj " (str/join " " args) " failed in " dir ": " (str/trim (:err r)))
                      {:reason :jj :dir (str dir) :args (vec args) :err (:err r)})))
    r))

(defn- jj!
  "What `jj-result!` printed on stdout, trimmed."
  [dir snapshot? & args]
  (str/trim (:out (apply jj-result! dir snapshot? args))))

(defn- commit-id [dir snapshot? rev]
  (jj! dir snapshot? "log" "-r" rev "--no-graph" "-T" "commit_id"))

(defn ^{:malli/schema [:=> [:cat :Path] :Path]}
  git-dir
  "The git directory of the colocated source that checkout `dir` is a workspace of. git finds no
   repository from a checkout, which lies outside every one, so a process run there that shells
   to git — a project stamping its build with `git log` — has to be told this as `GIT_DIR`. A
   member's worktree needs no telling only because it nests inside the source."
  [dir]
  (jj! dir false "git" "root"))

(defn- created
  "The change `jj new --no-edit -m token` just made in `dir`, found by its unique description. A
   change id, not a commit id: a merge is rebased whenever a member snapshots while it exists."
  [dir token]
  (jj! dir false "log" "-r" (str "latest(description(exact:\"" token "\\n\"))")
       "--no-graph" "-T" "change_id"))

(defn- stale?
  "Is `e`, a failed `jj!`, jj's refusal of a workspace whose working-copy commit another
   operation rewrote while its files were left as they were?"
  [e]
  (str/includes? (str (:err (ex-data e))) "working copy is stale"))

(defn- unsnapshottable
  "The refusal of a refresh because the working copies of `dirs` (members' worktrees, in
   `members`) cannot be snapshotted without moving edits only their files carry: the runtime keeps
   serving the checkout it had, and nothing reads such a member as having no edits."
  [members dirs why]
  (ex-info (str "The working copies of " (str/join ", " (sort (map #(or (members %) %) dirs)))
                " cannot be snapshotted — " why
                "; bring them up to date (`jj workspace update-stale` in each) and sync again."
                " The runtime keeps serving the checkout it had")
           {:reason :checkout-unsnapshottable :members (mapv members dirs) :dirs (vec dirs)}))

(defn- snapshot!
  "Snapshot the working copy at `dir`. Returns the files jj left out of it as `path: size` — new
   ones over its `snapshot.max-new-file-size`, which it names on stderr while exiting 0."
  [dir]
  (->> (str/split-lines (str (:err (jj-result! dir true "log" "-r" "@" "--no-graph" "-T" "commit_id"))))
       (drop-while #(not (str/includes? % "Refused to snapshot")))
       rest
       (take-while #(str/starts-with? % "  "))
       (mapv #(str/trim (first (str/split % #"; the maximum size"))))))

(defn- warn-left-out!
  "Say, in one line per member, which files a snapshot left out — `left-out`, member's worktree to
   `path: size` strings — since the merge, and so the runtime, goes without them. The limit stays
   jj's: raising it would record the file in the member's own commit."
  [members left-out]
  (doseq [[dir files] left-out :when (seq files)]
    (core/log-step (str "warning: the runtime goes without files of " (or (members dir) dir)
                        " that are over jj's size limit for a new file: "
                        (str/join ", " (distinct files))))))

(defn- snapshot-members!
  "Snapshot the working copy of every member of `members` (worktree to session name) without
   losing an edit any of them holds, or refuse (`unsnapshottable`). Snapshotting a member rewrites
   its working-copy commit and rebases every commit on top of it — another member's, when their
   working copies are stacked — which leaves that member's workspace stale. So members are
   snapshotted descendants first, each before anything is rebased under it, and each one this
   leaves stale, holding nothing unrecorded, is then brought up to date. Members sharing one
   working-copy commit are refused before anything is snapshotted, since the first snapshot would
   strand the other's edits; a member already stale is refused once the others are brought up to
   date, since only its files carry what it changed since. A file jj leaves out of a snapshot for
   its size refuses nothing: it is named in a warning (`warn-left-out!`)."
  [members]
  (let [dirs      (keys members)
        by-commit (group-by #(commit-id % false "@") dirs)
        shared    (into [] (comp (filter #(< 1 (count %))) cat) (vals by-commit))
        _         (when (seq shared)
                    (throw (unsnapshottable members shared "they share one working-copy commit")))
        order     (str/split-lines
                   (jj! (first dirs) false "log" "-r" (str/join "|" (keys by-commit))
                        "--no-graph" "-T" "commit_id ++ \"\\n\""))
        left-out  (atom {})
        snap!     (fn [d] (let [files (snapshot! d)] (swap! left-out update d into files)))
        snapped   (group-by #(try (snap! %) true
                                  (catch clojure.lang.ExceptionInfo e
                                    (if (stale? e) false (throw e))))
                            (mapcat by-commit order))]
    (doseq [d (get snapped true)]
      (try (snap! d)
           (catch clojure.lang.ExceptionInfo e
             (if (stale? e) (jj! d true "workspace" "update-stale") (throw e)))))
    (warn-left-out! members @left-out)
    (when-let [stale (seq (get snapped false))]
      (throw (unsnapshottable members stale
                              "another workspace rewrote their commits before this sync")))))

(defn- merge-of
  "A new commit merging the working copies of `members` (worktree to session name): each member's
   working copy is snapshotted first (`snapshot-members!`, which refuses one it cannot snapshot),
   and a member whose working copy another's contains adds no parent. Returns its change id."
  [dir members token]
  (snapshot-members! members)
  (let [ids   (mapv #(commit-id % false "@") (keys members))
        heads (str/split-lines
               (jj! dir false "log" "-r" (str "heads(" (str/join "|" ids) ")")
                    "--no-graph" "-T" "commit_id ++ \"\\n\""))]
    (apply jj! dir false "new" "--no-edit" "-m" token heads)
    (created dir token)))

(defn- conflicted-paths [dir rev]
  (let [r (launch/sh! {:dir (str dir) :timeout-ms vcs-ms}
                 "jj" "--ignore-working-copy" "resolve" "--list" "-r" rev)]
    (->> (str/split-lines (:out r))
         (keep #(some-> (re-find #"^(\S+)" %) second))
         vec)))

(defn- conflict? [dir rev]
  (= "y" (jj! dir false "log" "-r" rev "--no-graph" "-T" "if(conflict, \"y\", \"n\")")))

(defn- generated-paths
  "The files runtime `instance-id`'s services rendered into where it runs out of — its config
   files — read from its own record, so every refresh of its checkout keeps them whoever asks for
   it. None for a runtime with no record yet."
  [instance-id]
  (let [runtime (state/read-session instance-id)]
    (into []
          (keep (fn [{:keys [type name]}]
                  (when (= :config-file type) (get-in runtime [:service-states name :path]))))
          (:service-defs runtime))))

;; A checkout's workspace outlives its directory whenever something deletes the state directory
;; without asking jj — reclaim of an orphan, a host reboot's prune, a hand `rm` — and `workspace
;; add` refuses a name jj still holds. The name is this runtime's alone and its working-copy
;; commit a copy nothing else descends from, so forgetting both loses nothing.
;;
;; In a colocated repo jj (0.47 on) backs each workspace with a git worktree, and `workspace
;; forget` removes that worktree only while its directory exists. One whose directory is already
;; gone stays registered with git as prunable, and git then refuses to add a worktree at that path
;; again — so the forget is followed by a prune, which drops only registrations whose directories
;; are gone, and is a no-op where jj made no git worktree.
(defn- forget-workspace!
  "Forget runtime `instance-id`'s checkout workspace, running jj in `at` (any working copy of the
   project), abandon its working-copy commit, and prune the git worktree registrations whose
   directories are gone. The forget is a no-op when jj holds no such workspace; the prune runs
   regardless."
  [instance-id at]
  (let [ws (workspace-name instance-id)]
    (when (some #{ws} (str/split-lines (jj! at false "workspace" "list" "-T" "name ++ \"\\n\"")))
      (let [copy (jj! at false "log" "-r" (str ws "@") "--no-graph" "-T" "change_id")]
        (jj! at false "workspace" "forget" ws)
        (jj! at false "abandon" copy)))
    (let [r (launch/sh! {:dir (str at) :timeout-ms vcs-ms}
                   "git" "--git-dir" (git-dir at) "worktree" "prune")]
      (when-not (zero? (:exit r))
        (throw (ex-info (str "git worktree prune failed for " at ": " (str/trim (:err r)))
                        {:reason :git :dir (str at) :err (:err r)}))))))

(declare remove!)

(defn- admitted-merge!
  "The merge of `members`' working copies (`merge-of`, described `token` + \" merge\"), refused
   when it conflicts or `admit!` throws on it — the merge abandoned and nothing else changed — and
   otherwise returned as {:from a member's worktree, :merge its change id, :fixed its commit id}.
   The change id moves whenever a member snapshots while the merge exists, so what is examined
   and what is copied are one commit, `:fixed`."
  [members token admit!]
  (let [from  (first (keys members))
        merge (merge-of from members (str token " merge"))
        fixed (commit-id from false merge)]
    (when (conflict? from fixed)
      (let [paths (conflicted-paths from fixed)]
        (jj! from false "abandon" merge)
        (throw (ex-info (str "The working copies of " (str/join ", " (sort (remove nil? (vals members))))
                             " conflict in " (str/join ", " paths)
                             "; the runtime keeps serving the checkout it had")
                        {:reason :checkout-conflict :members (vec (vals members)) :paths paths}))))
    (try (admit! from fixed)
         (catch Throwable e
           (jj! from false "abandon" merge)
           (throw e)))
    {:from from :merge merge :fixed fixed}))

(defn ^{:malli/schema [:=> [:cat :session/instance-id [:map-of :string [:maybe :string]] :any] :string]}
  examine!
  "Refuse, as `refresh!` would, a refresh of runtime `instance-id`'s checkout with `members`
   under `admit!` — a conflict or a throw from `admit!` goes to the caller — writing nothing: no
   checkout is made or changed, and the merge examined is abandoned. Returns the commit id of the
   tree it admitted, the candidate a later `refresh!` writes from instead of merging again, so
   what a member snapshots meanwhile cannot change what was admitted."
  [instance-id members admit!]
  (let [{:keys [from merge fixed]} (admitted-merge! members (str "nido runtime " instance-id " "
                                                                 (System/nanoTime))
                                                    admit!)]
    (jj! from false "abandon" merge)
    fixed))

(defn ^{:malli/schema [:function
                       [:=> [:cat :session/instance-id [:map-of :string [:maybe :string]]] :Path]
                       [:=> [:cat :session/instance-id [:map-of :string [:maybe :string]] :any] :Path]
                       [:=> [:cat :session/instance-id [:map-of :string [:maybe :string]] :any :any] :Path]
                       [:=> [:cat :session/instance-id [:map-of :string [:maybe :string]] :any :any [:maybe :string]] :Path]]}
  refresh!
  "Bring runtime `instance-id`'s checkout up to date with `members` (worktree to session name) —
   every one a jj workspace — creating it on first use, or when its directory is gone though jj
   still holds its workspace, and return its directory. `setup!` is
   called with the directory once, when it is created, so the steps that prepare a working copy
   for a JVM prepare this one too; a creation that throws, `setup!` included, leaves no checkout,
   workspace or copy behind, so the next refresh creates it again. The files the runtime's services rendered into the checkout
   (`generated-paths`) hold across the refresh what they held before it, since the members' copies
   of them carry none of the runtime's ports or database.

   A merge that conflicts is refused: nothing is changed, the checkout keeps the files it had, and
   the ex-info names the members and the conflicted paths (`:reason :checkout-conflict`). So is a
   refresh whose members' working copies cannot all be snapshotted (`:reason
   :checkout-unsnapshottable`): the checkout keeps the files it had, never one missing a member's
   edits.

   `admit!` is asked about the merged tree before anything is written: it is called with a working
   copy of the project and the merge's commit id — the very commit the checkout is then written
   from, whatever a member snapshots meanwhile — and a throw refuses the refresh the same way —
   nothing is changed, and its error goes on to the caller.

   `candidate`, when given, is a commit `examine!` returned for these members: the checkout is
   written from it — asked of `admit!` as a merge would be — and no merge is made."
  ([instance-id members] (refresh! instance-id members (fn [_])))
  ([instance-id members setup!] (refresh! instance-id members setup! (fn [_ _])))
  ([instance-id members setup! admit!] (refresh! instance-id members setup! admit! nil))
  ([instance-id members setup! admit! candidate]
   (let [dir   (checkout-dir instance-id)
         token (str "nido runtime " instance-id " " (System/nanoTime))
         {:keys [from merge fixed]} (if candidate
                                      (let [from (first (keys members))]
                                        (admit! from candidate)
                                        {:from from :fixed candidate})
                                      (admitted-merge! members token admit!))]
     (jj! from false "new" "--no-edit" "-m" token "root()")
     (let [copy (created from token)]
       (jj! from false "restore" "--from" fixed "--into" copy)
       (when merge (jj! from false "abandon" merge))
       (if (fs/exists? (fs/path dir ".jj"))
         (let [prior (jj! dir false "log" "-r" "@" "--no-graph" "-T" "change_id")
               held  (into {} (keep #(when (fs/exists? %) [% (fs/read-all-bytes %)]))
                           (generated-paths instance-id))]
           (jj! dir true "edit" copy)
           (doseq [[path content] held] (fs/write-bytes path content))
           ;; `edit` has already abandoned `prior` when it was empty and undescribed — the commit
           ;; `workspace add` leaves when a creation stops before its own `edit`, or a hand `jj
           ;; new` here — and abandoning a change that is gone throws, so it goes as `present`.
           (when (not= prior copy) (jj! dir false "abandon" (str "present(" prior ")"))))
         (do (fs/create-dirs (fs/parent dir))
             (forget-workspace! instance-id from)
             ;; A creation that throws part-way — a full disk kills `workspace add` mid-checkout,
             ;; a setup step fails — leaves a `.jj` the branch above reads as a checkout already
             ;; made, and the next start would serve its partial files with `setup!` never run.
             ;; So it is undone whole, the copy with it, before the error goes on.
             (try
               (jj! from true "workspace" "add" "--name" (workspace-name instance-id) "-r" copy dir)
               ;; `workspace add` puts an empty commit on top; edit the copy itself, which abandons it.
               (jj! dir true "edit" copy)
               (setup! dir)
               (catch Throwable e
                 (remove! instance-id from)
                 (try (jj! from false "abandon" (str "present(" copy ")"))
                      (catch Exception _ nil))
                 (throw e))))))
     dir)))

(defn ^{:malli/schema [:=> [:cat :session/instance-id [:maybe :Path]] [:maybe :string]]}
  remove!
  "Forget runtime `instance-id`'s checkout workspace and delete its directory, abandoning its
   working-copy commit. `from` is any working copy of the project, used when the checkout's own
   is already gone; nil skips the forget. Answers nil, or why the forget failed — the repository
   then still records the workspace, and a caller that must not leave that record refuses on it;
   a later remove! with `from` forgets it by name. Never throws: a runtime is stopped whatever is
   left, and the directory is deleted either way."
  [instance-id from]
  (let [dir    (checkout-dir instance-id)
        failed (try
                 (when-let [at (if (fs/exists? (fs/path dir ".jj")) dir from)]
                   (forget-workspace! instance-id at))
                 nil
                 (catch Exception e (ex-message e)))]
    (when (fs/exists? dir) (fs/delete-tree dir))
    failed))
