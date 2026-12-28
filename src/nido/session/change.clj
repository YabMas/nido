(ns nido.session.change
  "A session's unlanded change: what it is, sealing and landing it, bringing the worktree onto main
   after a landing or onto a named commit, undoing that, and throwing the change away.

   HIDES the revsets that say what a session has not landed and what it is landing, how a change is
   sealed — the working copy moves to a new change above it — how the worktree is brought onto main
   — a rebase that drops what main's content empties — or onto a named commit in a jj workspace or
   a git worktree, and how such a rebase is undone (`abandon-rebase!`), how a revert is made, that
   publishing is the landing verb run in the session's worktree, told the sealed revision — as the
   :publish Job its caller hands a runner of, in a container of its own, which writes its own exit
   line; else started through platform-kept-run under the label publish — and where publish output
   is kept and which of it is kept.

   A change is a value, `{:description :files :rev :conflicts}`: the description of its newest
   described commit (what it would land as; blank when the agent has not described it), every path
   it touches, each `{:path :status}` with status one of :added :modified :deleted :renamed, the
   commit id of the working copy it was read at — what `seal!` is handed back, so a seal never
   fixes a change nobody saw — and the paths left conflicted in it, empty when none. No change is
   nil.

   Origin's main is read as the last fetch left it, so a change based on an older main still reads
   as only its own commits; publishing fetches for itself."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.jj :as jj]
            [nido.platform.kept-run :as kept-run]
            [nido.platform.launch :as launch]
            [nido.session.lifecycle :as lifecycle]))

(def ^:private unlanded "main@origin..@")

(def ^{:doc "The commits that carry nothing: empty, and not a merge. A merge with nothing beyond its
   parents' merge is empty by construction and still joins them, so it is never one of these."}
  hollow
  "empty() ~ merges()")

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  tip-of
  "The revset naming the nearest commit at or below `rev` that is not `hollow` — the tip a change
   lands as. One commit, as no merge is passed over."
  [rev]
  (str "heads(::(" rev ") ~ (" hollow "))"))

(defn- worktree
  "The working copy of `session` — a session's name, or {:name :path} for one whose working copy
   is recorded at `:path` (a unit's recorded cwd, an adopted checkout's included), which is then
   the working copy itself, never rebuilt from the project's worktrees dir."
  [project session]
  (if (map? session)
    (:wt-path (lifecycle/session-coords (:name session)
                                        (cond-> {:project (name project)}
                                          (:path session) (assoc :path (:path session)))))
    (:wt-path (lifecycle/session-coords session {:project (name project)}))))

(defn- session-name
  "The name of `session`, as `worktree` takes it."
  [session]
  (if (map? session) (:name session) session))

(def ^:private vcs-ms
  "The deadline of one jj or git command over a session's change: a read, a rebase, a restore."
  600000)

(defn- jj-out!
  "jj `args` in `dir`, its output as jj wrote it — untrimmed, which platform-jj's wrapper is not;
   throws on a non-zero exit."
  [dir & args]
  (let [{:keys [exit out err]} (apply launch/sh! {:dir dir :timeout-ms vcs-ms} "jj" args)]
    (when-not (zero? exit)
      (throw (ex-info (str "jj " (str/join " " args) " failed: " (str/trim (str err)))
                      {:exit exit :err err})))
    (str out)))

(defn- jj!
  "jj `args` in `dir` through platform-jj's one wrapper, its trimmed output; throws on a non-zero
   exit."
  [dir & args]
  (let [{:keys [exit out err]} (apply jj/jj! dir args)]
    (when-not (zero? exit)
      (throw (ex-info (str "jj " (str/join " " args) " failed: " (str/trim (str err)))
                      {:exit exit :err err})))
    (str/trim (str out))))

(def ^:private statuses {"A" :added "M" :modified "D" :deleted "R" :renamed "C" :added})

(defn- parse-summary
  "`jj diff --summary` lines, `M path` or `R {old => new}`, as `{:path :status}`s."
  [out]
  (vec (for [line (str/split-lines out)
             :let [[_ code path] (re-matches #"([A-Z])\s+(.+)" (str/trim line))]
             :when code]
         {:path path :status (statuses code :modified)})))

(defn- described
  "The description of the newest described commit in `revset`, blank when none is described."
  [dir revset]
  (jj! dir "log" "--no-graph" "-r" (str "latest((" revset ") & description(regex:'.'))")
       "-T" "description"))

(defn ^{:malli/schema [:=> [:cat :any :string] [:maybe :string]]}
  one-commit
  "The commit id `revset` names in the repository at `dir` when it names exactly one commit, else
   nil — also when jj cannot answer."
  [dir revset]
  (try (let [ids (remove str/blank? (str/split-lines (jj! (str dir) "log" "--no-graph" "-r" revset
                                                          "-T" "commit_id ++ \"\\n\"")))]
         (when (= 1 (count ids)) (first ids)))
       (catch Exception _ nil)))

(defn- conflicts
  "The paths conflicted in any commit of `revset`, as a vector; empty when none is."
  [dir revset]
  (->> (str/split-lines (jj! dir "log" "--no-graph" "-r" (str "(" revset ") & conflicts()")
                            "-T" "commit_id ++ \"\\n\""))
       (remove str/blank?)
       ;; one path a line, whole — a path holding a space included, which `jj resolve --list`
       ;; pads into the column beside it — and read untrimmed, so a path that begins or ends
       ;; with whitespace is answered as it is
       (mapcat #(str/split-lines (jj-out! dir "file" "list" "-r" % "-T" "if(conflict, path ++ \"\\n\")")))
       (remove empty?)
       distinct
       vec))

(defn ^{:malli/schema [:=> [:cat :any :string [:? [:maybe :string]]] [:maybe :map]]}
  pending
  "The change `session` holds that origin's main does not, or nil when it holds none. Given the
   `sealed` revision of a publish, only what the worktree holds above it: the diff from that
   revision to the working copy. Throws when the worktree cannot be read."
  ([project session] (pending project session nil))
  ([project session sealed]
   (let [dir   (worktree project session)
         rev   (jj! dir "log" "--no-graph" "-r" "@" "-T" "commit_id")
         files (parse-summary (if sealed
                                (jj! dir "diff" "--summary" "--from" sealed "--to" "@")
                                (jj! dir "diff" "--summary" "-r" unlanded)))]
     (when (seq files)
       {:description (described dir (if sealed (str sealed "..@") unlanded))
        :files       files
        :rev         rev
        :conflicts   (conflicts dir unlanded)}))))

(defn ^{:malli/schema [:=> [:cat :any :string :string] [:maybe :map]]}
  landing
  "What `sealed` lands — the commits of origin's main..`sealed` taken together, as
   {:description :files} — or nil when origin's main holds them all."
  [project session sealed]
  (let [dir   (worktree project session)
        arc   (str "main@origin.." sealed)
        files (parse-summary (jj! dir "diff" "--summary" "-r" arc))]
    (when (seq files)
      {:description (described dir arc) :files files})))

(defn ^{:malli/schema [:=> [:cat :any :string :string] [:maybe :string]]}
  seal!
  "Fix `session`'s change as a revision and start a new change above it, when its working copy is
   still `rev` — the revision a `pending` reading returned — sits on origin's main and holds an
   unconflicted change. Returns the sealed commit id, or nil, sealing nothing, otherwise. Never
   called while the session's agent runs a turn."
  [project session rev]
  (let [dir (worktree project session)]
    (when (and (= rev (jj! dir "log" "--no-graph" "-r" "@" "-T" "commit_id"))
               (not (str/blank? (jj! dir "log" "--no-graph" "-r" "main@origin & ::@" "-T" "commit_id")))
               (seq (parse-summary (jj! dir "diff" "--summary" "-r" unlanded)))
               (empty? (conflicts dir unlanded)))
      (if (str/blank? (jj! dir "log" "--no-graph" "-r" (str "@ & (" hollow ")") "-T" "commit_id"))
        (do (jj! dir "new") rev)
        (one-commit dir (tip-of "@"))))))

(defn ^{:malli/schema [:=> [:cat :any :string] [:vector :string]]}
  onto-main!
  "When origin's main is not an ancestor of `session`'s working copy, rebase the worktree onto it,
   dropping each commit main's content empties — a landing's own commits, once main holds their
   copies. Returns the paths left conflicted, empty when none; a conflicted rebase stays in the
   worktree for the agent to resolve. Never called while the session's agent runs a turn."
  [project session]
  (let [dir (worktree project session)]
    (when (str/blank? (jj! dir "log" "--no-graph" "-r" "main@origin & ::@" "-T" "commit_id"))
      (jj! dir "rebase" "-b" "@" "-d" "main@origin" "--skip-emptied"))
    (conflicts dir unlanded)))

;; ── bringing the arc onto a named commit, and undoing that ─────────────────────
;;
;; A jj workspace and a plain git worktree are both served: the commit is named, never origin's
;; main by another name, and the arc's commits before the rebase are kept under the home, so the
;; rebase is undone by bringing back exactly those — never by restoring or undoing an operation of
;; the whole repository, which would move every other workspace and worktree with it.

(defn- lines [out] (vec (remove str/blank? (str/split-lines out))))

(defn- git! [dir & args]
  (let [{:keys [exit out err]} (launch/sh! {:dir dir :timeout-ms vcs-ms} "git" args)]
    (when-not (zero? exit)
      (throw (ex-info (str "git " (str/join " " args) " failed: " (str/trim (str err)))
                      {:exit exit :err err})))
    (str/trim (str out))))

(defn- git-ok?
  "A git test: true on exit 0, false on exit 1, and a throw for any other exit — git could not
   answer, which is never read as a no."
  [dir & args]
  (let [{:keys [exit err]} (launch/sh! {:dir dir :timeout-ms vcs-ms} "git" args)]
    (case (int exit)
      0 true
      1 false
      (throw (ex-info (str "git " (str/join " " args) " failed: " (str/trim (str err)))
                      {:exit exit :err err})))))

(defn- jj-dir? [dir] (fs/directory? (fs/path dir ".jj")))

(defn- known?
  "Whether the repository at `dir` knows `commit`."
  [dir commit]
  (if (jj-dir? dir)
    (not (str/blank? (jj! dir "log" "--no-graph" "-r" (str "present(" commit ")") "-T" "commit_id")))
    (git-ok? dir "rev-parse" "--verify" "--quiet" (str commit "^{commit}"))))

(defn- fetch-unknown!
  "Fetch from origin when the repository at `dir` does not know `commit`."
  [dir commit]
  (when-not (known? dir commit)
    (if (jj-dir? dir)
      ;; Through jj/fetch-origin!, so the fetch is on the record every fetch of origin nido makes
      ;; writes — what a release's standing reads as when origin was last fetched.
      (let [{:keys [exit err]} (jj/fetch-origin! dir)]
        (when-not (zero? exit)
          (throw (ex-info (str "jj git fetch --remote origin failed: " (str/trim (str err))) {:exit exit :err err}))))
      (git! dir "fetch" "origin"))))

(defn- contains-commit? [dir commit]
  (if (jj-dir? dir)
    (not (str/blank? (jj! dir "log" "--no-graph" "-r" (str "present(" commit ") & ::@") "-T" "commit_id")))
    (git-ok? dir "merge-base" "--is-ancestor" commit "HEAD")))

(defn- checkout-root
  "The working copy `dir` lies in: `dir` or its nearest parent holding a `.jj` or a `.git`, or `dir`
   itself when none does. Asked of the directories, not of git: a jj workspace nested in a checkout
   of its source has no `.git`, and git run there answers for that checkout."
  [dir]
  (let [holds? (fn [d] (some #(fs/exists? (fs/path d %)) [".jj" ".git"]))]
    (str (or (first (filter holds? (take-while some? (iterate fs/parent (fs/absolutize dir))))) dir))))

(defn- git-main
  "What a git worktree at `dir` knows origin's main as: the first of its names that resolves, or nil."
  [dir]
  (first (filter #(git-ok? dir "rev-parse" "--verify" "--quiet" (str % "^{commit}"))
                 ["origin/HEAD" "origin/main" "origin/master"])))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  arc-tip
  "The commit id of the newest finished commit of the change the working copy `dir` lies in, a jj
   workspace or a git worktree, holds beyond origin's main, or nil when it holds none. In jj that is
   a commit described and not empty: an undescribed working-copy commit is work in progress, never
   the tip. Throws when the working copy cannot be read or holds several such tips side by side —
   which is not known is never answered as none."
  [dir]
  (let [dir  (checkout-root dir)
        tips (try
               (if (jj-dir? dir)
                 (lines (jj! dir "log" "--no-graph" "-r"
                             "heads((main@origin..@) ~ empty() ~ description(exact:''))"
                             "-T" "commit_id ++ \"\\n\""))
                 (let [main (git-main dir)]
                   (lines (apply git! dir "rev-list" "-1" "HEAD" (when main [(str "^" main)])))))
               (catch Exception e
                 (throw (ex-info (str "The finished commit of the working copy at " dir
                                      " could not be read: " (ex-message e))
                                 {:reason :tip-unread :dir dir} e))))]
    (when (next tips)
      (throw (ex-info (str "The working copy at " dir " holds several finished commits side by side: "
                           (str/join ", " tips) ". Put them in one line, then try again.")
                      {:reason :tips-side-by-side :dir dir :tips tips})))
    (first tips)))

(defn- failed
  "A failure named in what a verb answers: `e`'s message."
  [^Throwable e]
  (cond-> {:failed (or (ex-message e) (str (class e)))}
    (:abandoned (ex-data e)) (assoc :abandoned (:abandoned (ex-data e)))
    (:put-back (ex-data e))  (assoc :put-back (:put-back (ex-data e)))
    (:left (ex-data e))      (assoc :left (:left (ex-data e)))))

(defn ^{:malli/schema [:=> [:cat :any [:or :string [:map [:name :string] [:path {:optional true} :string]]] :string
                              [:? [:map [:fetch? {:optional true} :boolean]]]]
                        [:or [:map [:holds? :boolean]] [:map [:failed :string]]]]}
  holds?
  "Whether `session`'s working copy already contains `commit`, fetching it first when the
   repository does not know it — {:holds? b} — or {:failed reason} when the fetch or the read
   failed; never a throw. With `{:fetch? false}` nothing is fetched: a commit the repository does
   not know is one the working copy does not hold, so the answer rests on local evidence alone.
   `session` is a name, or {:name :path} for a working copy recorded at `:path` (`worktree`), as
   for `rebase-onto!` and `abandon-rebase!`."
  ([project session commit] (holds? project session commit {}))
  ([project session commit {:keys [fetch?] :or {fetch? true}}]
   (try (let [dir (worktree project session)]
          (when fetch? (fetch-unknown! dir commit))
          {:holds? (boolean (and (known? dir commit) (contains-commit? dir commit)))})
        (catch Exception e (failed e)))))

(defn ^{:malli/schema [:=> [:cat :any [:or :string [:map [:name :string] [:path {:optional true} :string]]] :string]
                        [:maybe :string]]}
  fork-point
  "The newest commit both `session`'s working copy and `commit` hold — the base the working copy
   sits on, read before it is brought onto `commit` — or nil when it cannot be read; never a throw.
   Fetches `commit` when the repository does not know it, and changes nothing else."
  [project session commit]
  (try (let [dir (worktree project session)]
         (fetch-unknown! dir commit)
         (if (jj-dir? dir)
           (one-commit dir (str "heads(::@ & ::" commit ")"))
           (let [base (git! dir "merge-base" "HEAD" commit)]
             (when-not (str/blank? base) base))))
       (catch Exception _ nil)))

(defn- other-workspaces
  "Every other workspace of `dir`'s repository, each name to its working-copy commit."
  [dir]
  (into {} (map #(str/split % #" "))
        (lines (jj! dir "workspace" "list" "-T"
                    "if(current_workspace, \"\", name ++ \" \" ++ target.commit_id() ++ \"\\n\")"))))

(defn- standing-on
  "Each workspace of `names` in `dir`'s repository to its working-copy commit; one the list
   no longer holds is left out. Where the list cannot be read, each is read by its name, and a
   name that cannot be read throws."
  [dir names]
  (try (select-keys (other-workspaces dir) names)
       (catch Exception _
         (into {} (for [w names]
                    [w (jj! dir "log" "--no-graph" "-r" (str (pr-str w) "@") "-T" "commit_id")])))))

(defn- arc-over
  "The revset of what `jj rebase -b @ -d <commit>` rewrites: the arc between `commit` and the working
   copy, with every descendant of its roots — the layers above the working copy included. A commit
   jj will not rewrite, main's own above all, is no part of it: where the working copy has moved past
   `commit` onto a newer main, main's commits between the two would otherwise be its roots, and
   everything standing on main its descendants [others-conflicts-stop-no-rebase]."
  [commit]
  (str "roots((" commit "..@) & mutable())::"))

(defn- own
  "The revset of `arc`'s own commits [rebase-is-undoable]: those the working copy sits on and its
   layers above it — `arc` holds both — save any commit another workspace's working copy stands on,
   below the working copy as above it: that commit is the other workspace's, and so are its
   conflicts. Only that commit itself: the commits under it are still this arc's, whoever stacks
   on them."
  [arc]
  (str "(" arc ") ~ (working_copies() ~ @)"))

(defn- rebase-record-path
  "Where the commits the arc of the working copy at `dir` had before its last `rebase-onto!` are
   kept: under the home, outside every worktree, keyed by that working copy's canonical path — so
   two sessions of one name at different paths never share a record."
  [project dir]
  (let [wc  (str (fs/canonicalize dir))
        sha (->> (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes wc "UTF-8"))
                 (map #(format "%02x" (bit-and % 0xff)))
                 (apply str))]
    (fs/path (core/nido-root) "rebases" (name project) (str (fs/file-name wc) "-" (subs sha 0 16) ".edn"))))

(defn- rebase-record
  "What the record at `rec` keeps, or nil when there is none."
  [rec]
  (when (fs/exists? rec) (edn/read-string (slurp (str rec)))))

(defn- note-tried!
  "Keep `commit` in the record at `rec` as the one the last `rebase-onto!` tried, before anything
   of the attempt can fail — a fetch included — and whatever it then does: a failure is recorded
   onto the commit an attempt tried, which nothing else can tell once main has moved."
  [rec commit]
  (fs/create-dirs (fs/parent rec))
  (spit (str rec) (pr-str (assoc (rebase-record rec) :tried commit))))

(defn- git-diff-paths
  "The paths `git diff` names in the worktree at `dir` under `flags`, each whole and as it is on
   disk: read NUL-separated, so git neither quotes nor escapes one, and none is trimmed."
  [dir & flags]
  (let [args (into ["diff" "--name-only" "-z"] flags)
        {:keys [exit out err]} (launch/sh! {:dir dir :timeout-ms vcs-ms} "git" args)]
    (when-not (zero? exit)
      (throw (ex-info (str "git " (str/join " " args) " failed: " (str/trim (str err)))
                      {:exit exit :err err})))
    (vec (distinct (remove empty? (str/split (str out) #"\u0000"))))))

(defn- git-conflicts
  "The paths git holds unmerged in the worktree at `dir`."
  [dir]
  (git-diff-paths dir "--diff-filter=U"))

(defn- staged-apart
  "The paths whose staged edit the files at `dir` do not hold: the index differs there from HEAD and
   from the file on disk both, so the index alone has it — even where the file reads as HEAD does."
  [dir]
  (filterv (set (git-diff-paths dir "--no-renames"))
           (git-diff-paths dir "--no-renames" "--cached")))

(defn- git-rebasing? [dir]
  (some #(fs/exists? (git! dir "rev-parse" "--path-format=absolute" "--git-path" %))
        ["rebase-merge" "rebase-apply"]))

(defn- uncommitted
  "A git worktree's uncommitted edits at `dir` as one commit on HEAD that no ref names — tracked and
   untracked files both, ignored ones not — or nil when it has none. Where the index holds an edit
   the files do not (`staged-apart`), the commit's second parent holds the index. The worktree's own
   index is left as it was."
  [dir]
  (when-not (str/blank? (git! dir "status" "--porcelain"))
    (let [index (fs/path (fs/temp-dir) (str "nido-index-" (random-uuid)))
          git   (fn [& args]
                  (let [{:keys [exit out err]}
                        (launch/sh! {:dir dir :timeout-ms vcs-ms :env {"GIT_INDEX_FILE" (str index)}} "git" args)]
                    (when-not (zero? exit)
                      (throw (ex-info (str "the uncommitted edits could not be kept: git " (first args) " failed: "
                                           (str/trim (str err)))
                                      {:exit exit :err err})))
                    (str/trim (str out))))
          staged (when (seq (staged-apart dir))
                   (git! dir "commit-tree" "-p" "HEAD" "-m" "nido: staged edits before a rebase"
                         (git! dir "write-tree")))]
      (try (git "read-tree" "HEAD")
           (git "add" "--all")
           (apply git (concat ["commit-tree" "-p" "HEAD"]
                              (when staged ["-p" staged])
                              ["-m" "nido: uncommitted edits before a rebase" (git "write-tree")]))
           (finally (fs/delete-if-exists index))))))

(defn- fresh!
  "Bring the files of the jj workspace at `dir` up to the commit the repository has it on, where
   another workspace's command moved that commit and left them behind: jj refuses every other
   command in such a workspace. Changes nothing in one that is up to date."
  [dir]
  (jj! dir "workspace" "update-stale"))

(declare abandon-rebase*)

(defn- rebase-onto*
  "`rebase-onto!`'s work: the conflicted paths, or a throw naming why it could not."
  [project session commit {:keys [token]}]
  (let [dir     (worktree project session)
        asked   session
        session (session-name session)]
    (note-tried! (rebase-record-path project dir) commit)
    (when (jj-dir? dir) (fresh! dir))
    (fetch-unknown! dir commit)
    (when-not (known? dir commit)
      (throw (ex-info (str "commit " commit " is not known to the repository, even after a fetch")
                      {:commit commit})))
    (if (contains-commit? dir commit)
      (cond
        (jj-dir? dir)             (conflicts dir (own (arc-over commit)))
        (seq (git-conflicts dir)) (git-conflicts dir)
        ;; no path is conflicted, so none is answered: the rebase stopped part-way is no rebase
        ;; onto `commit` yet, and what it has yet to replay is not on the branch
        (git-rebasing? dir)       (throw (ex-info (str "a git rebase is stopped part-way in " session
                                                       ", its conflicts resolved: run `git rebase --continue`, or abandon it")
                                                  {:session session :commit commit}))
        :else                     [])
    (let [jj?    (jj-dir? dir)
          _      (when (and (not jj?) (git-rebasing? dir))
                   ;; its record is the only way back to the arc before it: never replaced while it
                   ;; is under way, whatever commit is asked for now
                   (throw (ex-info (str "a git rebase is still under way in " session
                                        ": finish it, or abandon it, before rebasing onto " commit)
                                   {:session session :commit commit})))
          ;; an earlier rebase not abandoned whose conflicts are still in the arc's own commits: its
          ;; record is the only way back to the arc before it unresolved, so it is never replaced —
          ;; the way out is abandoning it, or resolving them
          _      (when jj?
                   (let [{:keys [before onto]} (rebase-record (rebase-record-path project dir))]
                     (when-let [left (and before onto (seq (conflicts dir (own (arc-over onto)))))]
                       (throw (ex-info (str "the rebase of " session " onto " onto " still holds conflicts in "
                                            (str/join ", " left)
                                            ": resolve them, or abandon that rebase, before rebasing onto " commit)
                                       {:session session :commit commit :onto onto})))))
          before (if jj?
                   (jj! dir "log" "--no-graph" "-r" "@" "-T" "commit_id")
                   (git! dir "rev-parse" "HEAD"))
          ;; a git worktree's uncommitted index and tracked edits, as a commit no ref names: the
          ;; autostash puts them back when the rebase ends, and the undo from here. The index is
          ;; asked too: an edit staged and then taken back out of the file is in it alone
          stash  (when-not (or jj? (and (git-ok? dir "diff" "--quiet" "HEAD")
                                        (git-ok? dir "diff" "--cached" "--quiet" "HEAD")))
                   (not-empty (git! dir "stash" "create")))
          ;; whether some staged edit is in the index alone, which git's autostash does not put back
          apart? (boolean (and stash (seq (staged-apart dir))))
          ;; the same edits and the untracked files with them, in a commit the record names, so an
          ;; undo that fails loses none [failed-undo-loses-no-work]; in jj `before` holds them
          edits  (when-not jj? (uncommitted dir))
          ;; what `-b @` rewrites, as it stood: the heads of the arc — layers above the working
          ;; copy included — and the bookmarks on it, which the rewrite moves
          arc    (arc-over commit)
          heads  (when jj? (lines (jj! dir "log" "--no-graph" "-r" (str "heads(" arc ")")
                                       "-T" "commit_id ++ \"\\n\"")))
          marks  (when jj? (mapv #(str/split % #" ")
                                 (lines (jj! dir "log" "--no-graph" "-r" arc "-T"
                                             "local_bookmarks.map(|b| b.name() ++ \" \" ++ commit_id ++ \"\\n\").join(\"\")"))))
          ;; the changes the rewrite makes new commits of: the undo abandons those, never whatever
          ;; else comes to sit above the arc
          changes (when jj? (lines (jj! dir "log" "--no-graph" "-r" arc "-T" "change_id ++ \"\\n\"")))
          ;; the other workspaces' working copies, so the ones the rewrite carries along are known
          wcs    (when jj? (other-workspaces dir))
          rec    (rebase-record-path project dir)
          prior  (when (fs/exists? rec) (slurp (str rec)))
          refused! (fn [e]
                     ;; a rebase that never happened leaves the record as it found it — the commit
                     ;; it tried included, noted before it began — save that, where no earlier
                     ;; rebase stands in it, it names the commit holding this one's uncommitted
                     ;; edits: an abandon called next fails, and still names where they are
                     ;; [failed-undo-loses-no-work]
                     (let [kept (some-> prior edn/read-string)
                           held (if jj? before edits)]
                       (cond
                         (and held (not (:before kept))) (spit (str rec) (pr-str (assoc kept :uncommitted held)))
                         prior                           (spit (str rec) prior)
                         :else                           (fs/delete-if-exists rec)))
                     (throw e))
          ;; each other workspace whose working copy the rewrite made a new commit of: its name,
          ;; the commit it had and the one the rewrite gave it — the undo gives the old one back
          ;; [undo-returns-carried-workspaces]
          carried! (fn []
                     (let [now   (when (seq wcs) (standing-on dir (keys wcs)))
                           moved (vec (for [[w was] wcs
                                            :let [is (get now w)]
                                            :when (and is (not= is was))]
                                        [w was is]))]
                       (when (seq moved)
                         (spit (str rec) (pr-str (assoc (edn/read-string (slurp (str rec))) :workspaces moved))))))
          undone!  (fn [e]
                     ;; a rebase cut off part-way — refused, its command killed or past its deadline,
                     ;; a read after it failing — is undone before it is answered as failed
                     ;; [cut-off-rebase-is-undone] [failed-rebase-loses-no-work], as is one that
                     ;; stopped on a conflict holding edits aside; one that cannot be undone keeps its
                     ;; record and names where the edits are, and the paths it left conflicted. A jj
                     ;; rewrite that took effect before its command was cut off may have carried
                     ;; other workspaces along: they are recorded first, so the undo puts them back
                     (let [left  (atom (vec (:conflicts (ex-data e))))
                           ;; read before the undo touches anything, where `e` does not name them;
                           ;; unreadable, none is named and the undo goes on
                           left! (fn [read!]
                                   (when (empty? @left)
                                     (try (reset! left (vec (read!))) (catch Exception _ nil))))
                           unread
                           (try
                             (if-not jj?
                               (do (left! #(git-conflicts dir))
                                   (abandon-rebase* project asked)
                                   nil)
                               (do (fresh! dir)
                                   (when (not= before (jj! dir "log" "--no-graph" "-r" "@" "-T" "commit_id"))
                                     (left! #(conflicts dir (own (arc-over commit))))
                                     ;; which were carried cannot be read: the arc is undone all
                                     ;; the same, and the answer says they were not put back
                                     (let [unread (when-not (:workspaces (rebase-record rec))
                                                    (try (carried!) nil
                                                         (catch Exception why (or (ex-message why) (str (class why))))))]
                                       (abandon-rebase* project asked)
                                       unread))))
                             (catch Exception undo
                               (throw (ex-info (str (ex-message e) "; undoing what it left failed too: " (ex-message undo)
                                                    (when-let [held (if jj? before edits)]
                                                      (str "; the uncommitted edits are in commit " held
                                                           (when apart? " (its second parent holds the staged ones)"))))
                                               (cond-> {:session session :commit commit}
                                                 ;; the conflict it left still stands
                                                 (seq @left) (assoc :left @left))
                                               undo))))]
                       (refused! (if unread
                                   (ex-info (str (ex-message e) "; it is undone, but whether it moved another workspace ("
                                                 (str/join ", " (sort (keys wcs))) ") could not be read, so none was put back: " unread)
                                            (or (ex-data e) {}) e)
                                   e))))]
      (fs/create-dirs (fs/parent rec))
      (spit (str rec) (pr-str (cond-> {:before before :onto commit :tried commit :vcs (if jj? :jj :git)}
                                token         (assoc :token token)
                                stash         (assoc :stash stash)
                                edits         (assoc :uncommitted edits)
                                (seq heads)   (assoc :heads heads)
                                (seq marks)   (assoc :bookmarks marks)
                                (seq changes) (assoc :changes changes))))
      (if jj?
        (try (jj! dir "rebase" "-b" "@" "-d" commit "--skip-emptied")
             ;; what the rewrite carried along, and what it left conflicted, are read inside the
             ;; undo's reach: a read that fails after the rewrite is a rebase cut off part-way
             (carried!)
             (conflicts dir (own (arc-over commit)))
             (catch Exception e (undone! e)))
        (let [{:keys [exit err timed-out]} (try (launch/sh! {:dir dir :timeout-ms vcs-ms}
                                                            "git" "rebase" "--autostash" commit)
                                                (catch Exception e (undone! e)))
              ;; read inside the undo's reach: git may hold the tracked edits aside until the
              ;; rebase ends, so a read that fails here is a rebase cut off part-way
              ;; [failed-rebase-loses-no-work]
              left (try (git-conflicts dir) (catch Exception e (undone! e)))]
          (cond
            timed-out
            (undone! (ex-info (str "git rebase onto " commit " ran past its deadline")
                              {:commit commit :exit exit :conflicts left}))
            ;; the rebase went through, but git put the edits back without their index, and one
            ;; staged edit was there alone: they are put back again with it, or, where that cannot
            ;; be done, the rebase is undone [uncommitted-work-survives-the-rebase]
            (and (zero? exit) apart? (seq left))
            (undone! (ex-info (str "the working copy's uncommitted edits conflict with " commit " in "
                                   (str/join ", " left) ", and its staged edits would be lost: commit them, then rebase again")
                              {:commit commit :conflicts left :put-back (vec left)}))
            (and (zero? exit) apart?)
            (try (git! dir "reset" "--hard" "HEAD")
                 (git! dir "stash" "apply" "--index" stash)
                 left
                 (catch Exception e (undone! e)))
            (zero? exit)        left
            ;; git exits 1 when it stops on a conflict; any other exit beside conflicted paths is a
            ;; command that was killed, or died, before it could stop there by itself
            ;; [cut-off-rebase-is-undone]
            (and (seq left) (not= 1 exit))
            (undone! (ex-info (str "git rebase onto " commit " was cut off, exiting " exit)
                              {:commit commit :exit exit :err err :conflicts left}))
            ;; not cut off: git ended by itself, stopped on a conflict. It holds the tracked edits
            ;; aside until the rebase ends — in neither the working copy nor a path it names — so
            ;; the rebase is undone, which gives them back [uncommitted-work-survives-the-rebase]
            (and (seq left) stash)
            (undone! (ex-info (str "git rebase onto " commit " conflicts in " (str/join ", " left)
                                   ", and git would hold the working copy's uncommitted edits aside until it ends:"
                                   " commit them, then rebase again")
                              ;; reached `failed` only once the undo succeeded: the arc is back
                              {:commit commit :conflicts left :put-back (vec left)}))
            (seq left)          left
            (try (git-rebasing? dir) (catch Exception e (undone! e)))
            (undone! (ex-info (str "git rebase onto " commit " stopped with no conflict") {:commit commit :exit exit}))
            :else (undone! (ex-info (str "git rebase onto " commit " was refused: " (str/trim (str err)))
                                     {:commit commit :exit exit :err err})))))))))

(defn ^{:malli/schema [:=> [:cat :any [:or :string [:map [:name :string] [:path {:optional true} :string]]] :string]
                        [:or [:map [:carried [:vector [:map [:name :string] [:path [:maybe :string]]]]]] [:map [:failed :string]]]]}
  carried
  "The other workspaces whose working copy a `rebase-onto!` of `session` onto `commit` would rewrite
   — {:carried [{:name :path}]}, :path nil where the workspace's root cannot be read — empty in a
   git worktree and where the working copy already holds `commit`; or {:failed reason}, never a
   throw. Fetches `commit` when the repository does not know it, and changes nothing else."
  [project session commit]
  (try (let [dir (worktree project session)]
         (when (jj-dir? dir) (fresh! dir))
         (fetch-unknown! dir commit)
         {:carried (if (or (not (jj-dir? dir)) (contains-commit? dir commit))
                     []
                     (let [arc (set (lines (jj! dir "log" "--no-graph" "-r" (arc-over commit)
                                                "-T" "commit_id ++ \"\\n\"")))]
                       (vec (for [[w c] (other-workspaces dir) :when (arc c)]
                              {:name w
                               :path (try (jj! dir "workspace" "root" "--name" w)
                                          (catch Exception _ nil))}))))})
       (catch Exception e (failed e))))

(defn ^{:malli/schema [:=> [:cat :any [:or :string [:map [:name :string] [:path {:optional true} :string]]]]
                        [:or [:map [:carried [:vector [:map [:name :string] [:path [:maybe :string]]]]]] [:map [:failed :string]]]]}
  carried-back
  "The other workspaces an `abandon-rebase!` of `session` would put back on the commit they had —
   {:carried [{:name :path}]}, :path nil where the workspace's root cannot be read — those its last
   rebase not abandoned carried along that still stand where it put them; empty in a git worktree
   and when no rebase is recorded. Or {:failed reason}, never a throw. Changes nothing.

   Beside them, as :standing in the same shape, each other workspace whose working copy stands on
   the arc the undo brings back — one of the arc's old commits, or a commit above one — which a
   rebase made again after the undo would rewrite: what the undo leaves where it is, but a try that
   undoes in order to rebase again moves."
  [project session]
  (try (let [dir (worktree project session)
             root (fn [w] {:name w
                           :path (try (jj! dir "workspace" "root" "--name" w)
                                      (catch Exception _ nil))})]
         (if-not (jj-dir? dir)
           {:carried [] :standing []}
           (let [_   (fresh! dir)
                 {:keys [before onto heads workspaces]} (rebase-record (rebase-record-path project dir))
                 now (when before (other-workspaces dir))
                 back (vec (for [[w _ is] (when before workspaces)
                                 :when (= is (get now w))]
                             w))
                 ;; the old arc — its heads' commits not on the commit it was rebased onto — and
                 ;; whatever stands above it
                 old (when (and before onto (seq now))
                       (set (lines (jj! dir "log" "--no-graph" "-r"
                                        (str "roots(::(" (str/join "|" (distinct (cons before heads)))
                                             ") ~ ::" onto ")::")
                                        "-T" "commit_id ++ \"\\n\""))))]
             {:carried  (mapv root back)
              :standing (vec (for [[w c] now
                                   :when (and old (old c) (not (some #{w} back)))]
                               (root w)))})))
       (catch Exception e (failed e))))

(defn ^{:malli/schema [:=> [:cat :any [:or :string [:map [:name :string] [:path {:optional true} :string]]] :string
                              [:? [:maybe [:map [:token {:optional true} :string]]]]]
                        [:or [:map [:conflicts [:vector :string]]]
                             [:map [:failed :string] [:put-back {:optional true} [:vector :string]]
                              [:left {:optional true} [:vector :string]]]]]}
  rebase-onto!
  "Bring `session`'s unlanded arc onto `commit` — the commit named, fetched first when the
   repository does not know it — answering {:conflicts paths}, the paths left conflicted in the
   arc's own commits (`own`), empty when none, or {:failed reason} when it could not; never a
   throw. In a jj workspace the arc is rebased whole, dropping commits `commit`'s content empties,
   and a conflict stays in its commits for the agent to resolve; in a git worktree the branch is
   rebased, a conflict stopping the rebase where it stands. The arc's commits before the rebase are
   kept, so `abandon-rebase!` can bring them back, and `commit` is kept as the one the last attempt
   tried, whatever the attempt then does (`rebase-standing`). A working copy that already holds `commit` is
   rebased no further: it answers the conflicts still left in the arc's own commits — the layers
   above the working copy included. It fails, having
   changed nothing and leaving the record of an earlier rebase as it was, when the commit cannot be
   found, when a git rebase is still under way, when an earlier rebase not abandoned still holds
   conflicts in the arc's own commits, when a git rebase stopped part-way is resolved and not
   continued, and when the rebase is refused rather than stopped on a conflict. A git rebase that
   stops with no conflict, or on one while git holds the working copy's tracked edits aside, or
   that goes through but cannot put back an edit only the index held, is undone and fails, so no uncommitted edit is anywhere but the working copy or a path it names —
   or, when that undo itself fails, the commit its failure names;
   one undone that had stopped on a conflict names the conflicted paths as :put-back, the arc being
   back on the commits it had, and any rebase whose undo failed names the paths it left conflicted,
   where they could be read, as :left. With {:token t}, the record of the rebase it makes keeps `t`, which
   `rebase-standing` answers while that rebase stands — so a caller can tell the rebase it made from
   a later one onto the same commit."
  ([project session commit] (rebase-onto! project session commit nil))
  ([project session commit opts]
   (try {:conflicts (vec (rebase-onto* project session commit opts))}
        (catch Exception e (failed e)))))

(defn- abandon-rebase*
  "`abandon-rebase!`'s work: the commit the abandoned rebase tried, or a throw naming why not.
   Return `session`'s arc to the commits it had before its last `rebase-onto!`: in a jj workspace
   the working copy is put back on its old commit — which brings its arc back with it — another
   workspace the rebase carried along, still standing where the rebase put it, is put back on the
   commit it had, every old head of the arc is brought back — its layers above the working copy
   included, even where another workspace's commit keeps the rebase's rewrite of one alive — and
   so is each bookmark the rebase moved and nothing has moved since, and every commit the rebase
   made of the arc is abandoned, save one another workspace's working copy or a commit outside
   them still stands on, since abandoning it would move that commit; in a git worktree a rebase
   still under way is aborted and the branch reset to its old commit, its index and tracked edits
   as they were before the rebase. No other workspace or worktree of the repository changes.
   Throws when no rebase of the session is recorded — once it is abandoned, with that commit as
   the ex-data's `:abandoned` — and when, once it is done, the arc does not stand on the commit it
   had before the rebase or an old head of it is not visible again, keeping the record so that a
   call again can finish it."
  [project session]
  (let [dir  (worktree project session)
        session (session-name session)
        _    (when (jj-dir? dir) (fresh! dir))
        rec  (rebase-record-path project dir)
        {:keys [before onto vcs stash heads bookmarks] :as kept}
        (when (fs/exists? rec) (edn/read-string (slurp (str rec))))]
    (when-not before
      (throw (ex-info (str "no rebase of " session " is recorded to abandon")
                      (cond-> {:session session} onto (assoc :abandoned onto)))))
    (if (= :jj vcs)
      (do
        ;; another workspace the rewrite carried along, and that still stands where it put it, is
        ;; given back the commit it had — set from its own root, its files left alone, so it reads
        ;; as it did before the rebase and nothing of it is abandoned; one that has moved since is
        ;; left where it is
        (let [carried (:workspaces kept)
              now     (when (seq carried) (standing-on dir (map first carried)))]
          (doseq [[w was is] carried
                  :when (= is (get now w))]
            (jj! (jj! dir "workspace" "root" "--name" w) "--ignore-working-copy" "edit" was)))
        ;; what the rebase made is read once, while the working copy still stands on it, and kept:
        ;; an undo that stopped part-way and is run again must not read it from the restored arc
        ;; made: the new commits of the changes the rebase rewrote, and the working copy's own line
        ;; above `onto`; a commit some other line — or another workspace's working copy — still
        ;; stands on is left where it is
        (let [made (or (:made kept)
                       (let [x (str "(" (str/join "|" (cons (str onto "..@")
                                                            (map #(str "change_id(" % ")") (:changes kept))))
                                    ")")
                             m (lines (jj! dir "log" "--no-graph" "-r"
                                           (str x " ~ ::(" x ":: ~ " x ") ~ ::" before
                                                " ~ ::(working_copies() ~ @)")
                                           "-T" "commit_id ++ \"\\n\""))]
                         (spit (str rec) (pr-str (assoc kept :made m)))
                         m))
              ;; read again now, kept or not: a workspace may have come to stand on one since
              made     (if (seq made)
                         (let [y (str "(" (str/join "|" made) ")")]
                           (lines (jj! dir "log" "--no-graph" "-r"
                                       (str y " ~ ::(" y ":: ~ " y ") ~ ::(working_copies() ~ @)")
                                       "-T" "commit_id ++ \"\\n\"")))
                         made)
              ;; a bookmark is put back where the rebase left it: on a commit it abandons, or on a
              ;; rewrite of the arc's changes that another workspace's commit keeps alive; one moved
              ;; since onto any other commit stays
              rewrote  (str/join "|" (concat made (map #(str "present(change_id(" % "))") (:changes kept))))
              on-made  (if (seq rewrote)
                         (set (lines (jj! dir "log" "--no-graph" "-r" (str "(" rewrote ") ~ ::" before) "-T"
                                          "local_bookmarks.map(|b| b.name() ++ \"\\n\").join(\"\")")))
                         #{})
              tmp  (str "nido-rebase-undo-" (random-uuid))]
          (jj! dir "edit" before)
          ;; the rewrite hid the arc's old heads; a bookmark set on one makes it visible again, and
          ;; it stays so once the bookmark is gone. Every one is brought back: a rewrite of it that
          ;; another workspace's commit keeps alive is that workspace's to keep, not a reason to
          ;; leave the arc without its own layer
          (doseq [h heads]
            (jj! dir "bookmark" "set" tmp "-r" h "--allow-backwards")
            (jj! dir "bookmark" "delete" tmp))
          (doseq [[b id] bookmarks :when (on-made b)]
            (jj! dir "bookmark" "set" b "-r" id "--allow-backwards"))
          (when (seq made) (apply jj! dir "abandon" made))))
      (do (when (git-rebasing? dir)
            ;; the abort would apply the autostash only for the reset below to discard it, and an
            ;; apply that conflicts files it in the stash list every worktree shares
            (doseq [d ["rebase-merge" "rebase-apply"]]
              (fs/delete-if-exists (git! dir "rev-parse" "--path-format=absolute" "--git-path"
                                         (str d "/autostash"))))
            (git! dir "rebase" "--abort"))
          (git! dir "reset" "--hard" before)
          (when stash (git! dir "stash" "apply" "--index" stash))))
    ;; restored only once the arc stands on what it had again: anything short of that is a failure,
    ;; and the record stays for the undo to be run again
    (let [now (if (= :jj vcs)
                (jj! dir "log" "--no-graph" "-r" "@" "-T" "commit_id")
                (git! dir "rev-parse" "HEAD"))]
      (when-not (= before now)
        (throw (ex-info (str "the arc of " session " stands on " now " after the undo, not on " before
                             ", the commit it had before the rebase")
                        {:session session :before before :now now})))
      ;; and, in a jj workspace, only once every head the arc had — its layers above the working
      ;; copy — is visible again
      (when-let [hidden (and (= :jj vcs) (seq heads)
                             (seq (remove (set (lines (jj! dir "log" "--no-graph" "-r"
                                                           (str "(" (str/join "|" heads) ") & ::visible_heads()")
                                                           "-T" "commit_id ++ \"\\n\"")))
                                          heads)))]
        (throw (ex-info (str "the arc of " session " lacks " (str/join ", " hidden)
                             " after the undo, of the commits it had before the rebase")
                        {:session session :before before :hidden (vec hidden)}))))
    ;; what is kept is the commit the abandoned rebase was made onto, the one the last attempt
    ;; tried, for a failure recorded after it, and the commit holding the uncommitted edits the
    ;; working copy had before that rebase — so an abandon called again, which fails, still names
    ;; where they are [failed-undo-loses-no-work]
    (spit (str rec) (pr-str (cond-> {:onto onto :tried (or (:tried kept) onto)}
                              (if (= :jj vcs) before (:uncommitted kept))
                              (assoc :uncommitted (if (= :jj vcs) before (:uncommitted kept))))))
    onto))

(defn ^{:malli/schema [:=> [:cat :any [:or :string [:map [:name :string] [:path {:optional true} :string]]]]
                        [:or [:map [:restored :string]] [:map [:failed :string]]]]}
  abandon-rebase!
  "Return `session`'s arc to the commits it had before its last `rebase-onto!`, and put each other
   workspace that rebase carried along, still standing where it put it, back on the commit it had
   (`abandon-rebase*`) — answering {:restored commit}, the commit the abandoned rebase tried, only
   once the arc holds those commits again, else {:failed reason}; never a throw. A call after the
   rebase is abandoned already fails, naming the commit it tried as `:abandoned`."
  [project session]
  (try {:restored (abandon-rebase* project session)}
       (catch Exception e (failed e))))

(defn ^{:malli/schema [:=> [:cat :any [:or :string [:map [:name :string] [:path {:optional true} :string]]]]
                        [:or [:map [:onto [:maybe :string]] [:tried [:maybe :string]] [:token {:optional true} :string]
                              [:under-way {:optional true} :boolean]] [:map [:failed :string]]]]}
  rebase-standing
  "What is kept of `session`'s rebases — {:onto commit :tried commit} — :onto the commit its last
   rebase that changed the arc was made onto, while that rebase is not abandoned, else nil, with
   :token the token its `rebase-onto!` was handed, where it was handed one; :tried
   the commit its last `rebase-onto!` tried, whether that attempt rebased, was refused before it
   changed anything, failed while fetching, or was abandoned since; nil when none was tried; and
   :under-way true while that rebase is a git one git has not finished. Or
   {:failed reason} when that could not be read; never a throw. Changes nothing."
  [project session]
  (try (let [dir (worktree project session)
             {:keys [before onto tried token]} (rebase-record (rebase-record-path project dir))]
         (cond-> {:onto (when before onto) :tried (or tried onto)}
           (and before token) (assoc :token token)
           (and before (not (jj-dir? dir)) (git-rebasing? dir)) (assoc :under-way true)))
       (catch Exception e (failed e))))

(defn ^{:malli/schema [:=> [:cat :any :string] :any]}
  revert!
  "Throw away every change `session` holds that origin's main does not: its working copy becomes an
   empty change on origin's main, and the commits it had are abandoned. jj's operation log keeps
   them, so `jj op restore` brings them back. Throws when jj refuses, leaving what it had not done."
  [project session]
  (let [dir (worktree project session)
        old (jj! dir "log" "--no-graph" "-r" "@" "-T" "change_id")]
    (jj! dir "new" "main@origin")
    (jj! dir "abandon" (str "main@origin.." old))
    nil))

(def ^:private exit-line #"^publish exited · (-?\d+)$")

(def ^:private kept
  "How many publish outputs a session keeps."
  10)

(defn- outputs-dir
  "Where `session`'s publish outputs are kept: under the home, outside every worktree."
  [project session]
  (fs/path (core/nido-root) "publishes" (name project) session))

(defn- outputs
  "The session's kept publish outputs, oldest first: their names sort by when each publish started."
  [project session]
  (let [dir (outputs-dir project session)]
    (if (fs/directory? dir)
      (vec (sort-by #(str (fs/file-name %)) (fs/glob dir "*.log")))
      [])))

(defn ^{:malli/schema [:=> [:cat :any :string] [:maybe :string]]}
  latest-output
  "The path of `session`'s newest kept publish output — the one a publish running now writes — or
   nil when none is kept."
  [project session]
  (some-> (peek (outputs project session)) str))

(defn- exit-of
  "The exit code `line` records when it is the line a landing's own session appends to its output
   once the landing exited, else nil."
  [line]
  (some-> (re-find exit-line line) second parse-long))

(declare job-file)

(defn- new-output!
  "Make the file a publish of `rev` writes its output to, named for now and the revision, then
   delete the session's outputs beyond its newest `kept`. Throws when the file cannot be made."
  [project session rev]
  (let [dir   (outputs-dir project session)
        ;; UTC, to the microsecond: a local time runs backwards across a fall-back, and the
        ;; names are what orders the outputs.
        stamp (.format (.withZone (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss-SSSSSS'Z'")
                                  java.time.ZoneOffset/UTC)
                       (java.time.Instant/now))
        f     (fs/path dir (str stamp "-" (subs rev 0 (min 12 (count rev))) ".log"))]
    ;; Said without the path: a Publish whose output could not be kept starts no landing and names
    ;; no output — a filesystem exception's message is usually the path it could not make.
    (try (fs/create-dirs dir)
         (fs/create-file f)
         (catch Exception e
           (throw (ex-info (str "its output could not be kept (" (.getSimpleName (class e)) ")")
                           {:dir (str dir)} e))))
    ;; Once the file is made a publish starts whatever pruning does: an output that cannot be
    ;; deleted is kept, and goes at a later publish's start.
    (doseq [old (try (drop-last kept (outputs project session)) (catch Exception _ nil))]
      (try (fs/delete-if-exists old) (fs/delete-if-exists (job-file old)) (catch Exception _ nil)))
    (str f)))

(defn- await-end
  "The exit code of the landing started in `enclosure` whose output is `log`, told without its
   process: the one its exit line records, waited for while the Enclosure may still hold it — a
   reading of its members that cannot be made says nothing. -1 once the Enclosure has read empty
   for five seconds, time for a process just started to show there, and no exit line was written."
  [enclosure log]
  (let [recorded #(try (:exit (kept-run/outcome log "publish")) (catch Exception _ nil))
        empty-now? #(try (= [] (:members (enclosure/members launch/call! (:id enclosure))))
                         (catch Exception _ false))]
    (loop [empties 0]
      (or (recorded)
          (if (= empties 5)
            -1
            (let [n (if (empty-now?) (inc empties) 0)]
              (Thread/sleep 1000)
              (recur n)))))))

(defn- start-landing!
  "Start the landing `spec` describes: the process kept-run answers, or nil when it started none.
   kept-run may throw once the landing runs — the record it keeps beside the output could not be
   written — so a throw is no sign that nothing started: the landing is then followed by its
   output and its Enclosure (`await-end`)."
  [{:keys [enclosure log] :as spec}]
  (try (kept-run/start! spec)
       (catch Exception _ {:settled (future (await-end enclosure log))})))

(defn- landing-job-argv
  "The argv a published landing's Job runs: `land-argv` (bb nido:land :rev <rev>), which opens the
   :landing Job its gate runs in itself, under `env`, its clutch's,
   its output and its error appended to the kept output `log`, then the line
   `publish exited · <code>` written there by the Job itself — so the end of the landing is
   recorded where the publisher reads it even when the publisher has ended."
  [env land-argv log]
  (into ["env"]
        (concat (for [[k v] env :when v] (str k "=" v))
                ["sh" "-c" (str "log=$1; shift; exec >>\"$log\" 2>&1; \"$@\"; code=$?; "
                             ;; the exit on a line of its own, whatever the landing's last line lacked
                             "[ -n \"$(tail -c1 \"$log\")\" ] && echo; echo \"publish exited · $code\"")
                 "sh" (str log)]
                land-argv)))

(defn- follow!
  "Hand `on-line` each line written to `log` as it is written, until `ended?` answers true and the
   file has no more to read; answers the code its `publish exited · <code>` line records, else nil.
   A line `on-line` throws on is lost, and the next one read. Bytes, decoded a whole line at a time:
   a character half written when the file's end is reached is read whole on the next pass."
  [log on-line ended?]
  (let [code (atom nil)]
    (with-open [in (io/input-stream log)]
      (let [line (java.io.ByteArrayOutputStream.)
            emit! #(let [l (.toString line "UTF-8")]
                     (.reset line)
                     (if-let [c (exit-of l)]
                       (reset! code c)
                       (try (on-line l)
                            (catch Throwable e
                              (binding [*out* *err*]
                                (println (str "publish: a line of " log " was not followed: " (ex-message e))))))))]
        (loop []
          (let [done? (ended?)
                b     (.read in)]
            (cond
              (= b -1) (if (or done? @code)
                         (when (pos? (.size line)) (emit!))
                         (do (Thread/sleep 100) (recur)))
              (= b 10) (do (emit!) (recur))
              :else    (do (.write line (int b)) (recur)))))))
    @code))

(defn- followed!
  "`follow!`, a file that can no longer be followed ending nothing: it is said on stderr and answers
   nil once `settled` is realized."
  [log on-line settled]
  (try (follow! log on-line #(realized? settled))
       (catch Exception e
         (binding [*out* *err*] (println (str "publish: " log " is no longer followed: " (ex-message e))))
         (try (deref settled) (catch Exception _ nil))
         nil)))

(defn- job-file
  "Where the Job a landing whose output is `log` runs as is named, beside that output."
  [log]
  (str log ".job"))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  landing-job
  "The Job the landing whose kept output is `log` runs as, as its runner named it ({:stream :job});
   nil when none is recorded: it ran as no Job, or none was opened for it."
  [log]
  (try (edn/read-string (slurp (job-file log))) (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :string :map] :nil]}
  record-job-end!
  "Record in kept output `log`, unless it records an exit already, that its landing's Job ended as
   `end` ({:state :why :ran?}, or {:failed why :ran?} where it did not run or could not be followed)
   without the landing recording an exit of its own, then an exit line of -1. A landing that ran may
   have pushed, and the line says so."
  [log {:keys [state why ran? failed]}]
  (when-not (some exit-of (str/split-lines (slurp log)))
    (spit log (str (when-let [t (not-empty (slurp log))] (when-not (str/ends-with? t "\n") "\n"))
                   "the landing's Job "
                   (if state (str "ended " (name state) (when why (str " (" why ")"))) (str (if ran? "was not followed to its end (" "did not run (") failed ")"))
                   (cond ran?  " and recorded no exit: the landing may have pushed — check main before publishing again"
                         state " before its landing began")
                   "\npublish exited · -1\n")
          :append true))
  nil)

(defn ^{:malli/schema [:=> [:cat :any :string :string :any [:? [:maybe :map]]] [:map [:exit :int] [:log :string]]]}
  publish!
  "Land `session`'s sealed revision `rev` on origin's main by running `bb nido:land :rev <rev>` in
   its worktree, calling `on-line` with each line it prints as it prints it; once it has finished,
   `{:exit :log}` — its exit code, and the path of the file its whole output went to. The verb is
   the worktree's own and loads before it prints its first line, so its code is the tree the
   worktree held then. Zero is not the sign of a landing: a landing whose recording
   failed exits non-zero after printing `land pushed · `. It acts for this
   process's clutch, which the worktree, outside the home, would not resolve from its cwd.

   The output is kept: the file is made under the home's publishes/<project>/<session>/ before the
   landing starts — the session's newest ten are kept — and once the landing exits the line
   `publish exited · <code>` is appended to it, which `on-line` is never handed. A landing that
   cannot be started writes why and an exit line of -1 there. Throws only before anything is
   started: when the session's worktree or this process's clutch cannot be told, or the file cannot
   be made. An `on-line` that throws loses its line, never the landing's end; nor does an output
   that can no longer be followed or read, or a landing whose process could not be recorded.

   The landing outlives the process that publishes it — the dashboard, whose container an upgrade a
   landing leaves owed replaces. Given `:job!` in `opts` — (fn [argv {:dir :on-open}]) ->
   {:answer future}, a runner of the :publish Job its caller may open (`nido.boot.jobs`
   background-runner), what the dashboard hands it in nido's runtime — the landing runs as that
   Job, in a container of its own that the core owns and takes back once its opener is gone, and
   the Job itself appends its output and its exit line to the kept file (`landing-job-argv`). Which
   Job it is is kept beside that file (`landing-job`), so a dashboard that took the place of the one
   that published asks the core how a Job that recorded no exit ended (`nido.ui.chat-change`).
   Without it the landing is started through platform-kept-run in a process session of its own,
   which outlives its publisher's process but not the container that process runs in."
  ([project session rev on-line] (publish! project session rev on-line nil))
  ([project session rev on-line {:keys [job!]}]
   (let [dir  (worktree project session)
         argv ["bb" "nido:land" ":rev" rev]]
     (if job!
       (let [env    (clutch/child-env)
             log    (new-output! project session rev)
             answer (try (:answer (job! (landing-job-argv env argv log)
                                        {:dir dir :on-open #(spit (job-file log) (pr-str %))}))
                         (catch Exception e (doto (promise) (deliver {:failed (or (ex-message e) (str e))}))))
             code   (followed! log on-line answer)
             a      (when-not code (try (deref answer) (catch Exception e {:failed (or (ex-message e) (str e))})))]
         {:exit (or code
                    (try
                      (record-job-end!
                       log
                       (case (:answer a)
                         ;; a Job that ended with no Outcome of an Attempt ended before one began
                         (:ended :succeeded) {:state (:state a :succeeded) :ran? (or (= :succeeded (:answer a)) (contains? a :outcome))}
                         :not-started        {:failed (or (:because a) (some-> (:refused a) name) "nothing says why") :ran? false}
                         {:failed (or (:failed a) (some-> (:answer a) name) "nothing says why")
                          :ran?   (some? (landing-job log))}))
                      (some exit-of (str/split-lines (slurp log)))
                      ;; the landing ran whatever becomes of its output: its Job's own exit says how it ended
                      (catch Exception e
                        (binding [*out* *err*] (println (str "publish: " log " does not read: " (ex-message e))))
                        (:exit a)))
                    -1)
          :log log})
       (let [env       (clutch/child-env)
             enclosure (launch/operator-enclosure)
             log       (new-output! project session rev)
             proc      (start-landing! {:argv argv :dir dir :log log :label "publish" :env env :enclosure enclosure})]
         (if-not proc
           {:exit -1 :log log}
           (do (followed! log on-line (:settled proc))
               {:exit (try @(:settled proc) (catch Exception _ (await-end enclosure log))) :log log})))))))
