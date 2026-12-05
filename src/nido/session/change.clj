(ns nido.session.change
  "A session's unlanded change: what it is, sealing and landing it, bringing the worktree onto main
   after a landing or onto a named commit, undoing that, and throwing the change away.

   HIDES the revsets that say what a session has not landed and what it is landing, how a change is
   sealed — the working copy moves to a new change above it — how the worktree is brought onto main
   — a rebase that drops what main's content empties — or onto a named commit in a jj workspace or
   a git worktree, and how such a rebase is undone (`abandon-rebase!`), how a revert is made, and
   that publishing is the landing verb run as a process in the session's worktree, told the sealed
   revision.

   A change is a value, `{:description :files :rev :conflicts}`: the description of its newest
   described commit (what it would land as; blank when the agent has not described it), every path
   it touches, each `{:path :status}` with status one of :added :modified :deleted :renamed, the
   commit id of the working copy it was read at — what `seal!` is handed back, so a seal never
   fixes a change nobody saw — and the paths left conflicted in it, empty when none. No change is
   nil.

   Origin's main is read as the last fetch left it, so a change based on an older main still reads
   as only its own commits; publishing fetches for itself."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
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

(defn- jj! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir dir :continue true :out :string :err :string}
                                      "jj" args)]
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
       (mapcat #(str/split-lines (jj! dir "resolve" "--list" "-r" %)))
       (keep #(some-> (re-find #"^(\S+)" (str/trim %)) second))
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
  (let [{:keys [exit out err]} (apply p/shell {:dir dir :continue true :out :string :err :string}
                                      "git" args)]
    (when-not (zero? exit)
      (throw (ex-info (str "git " (str/join " " args) " failed: " (str/trim (str err)))
                      {:exit exit :err err})))
    (str/trim (str out))))

(defn- git-ok?
  "A git test: true on exit 0, false on exit 1, and a throw for any other exit — git could not
   answer, which is never read as a no."
  [dir & args]
  (let [{:keys [exit err]} (apply p/shell {:dir dir :continue true :out :string :err :string} "git" args)]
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
    (if (jj-dir? dir) (jj! dir "git" "fetch") (git! dir "fetch" "origin"))))

(defn- contains-commit? [dir commit]
  (if (jj-dir? dir)
    (not (str/blank? (jj! dir "log" "--no-graph" "-r" (str "present(" commit ") & ::@") "-T" "commit_id")))
    (git-ok? dir "merge-base" "--is-ancestor" commit "HEAD")))

(defn- failed
  "A failure named in what a verb answers: `e`'s message."
  [^Throwable e]
  (cond-> {:failed (or (ex-message e) (str (class e)))}
    (:abandoned (ex-data e)) (assoc :abandoned (:abandoned (ex-data e)))))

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

(defn- other-workspaces
  "Every other workspace of `dir`'s repository, each name to its working-copy commit."
  [dir]
  (into {} (map #(str/split % #" "))
        (lines (jj! dir "workspace" "list" "-T"
                    "if(current_workspace, \"\", name ++ \" \" ++ target.commit_id() ++ \"\\n\")"))))

(defn- arc-over
  "The revset of what `jj rebase -b @ -d <commit>` rewrites: the arc between `commit` and the working
   copy, with every descendant of its roots — the layers above the working copy included."
  [commit]
  (str "roots(" commit "..@)::"))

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

(defn- git-conflicts [dir]
  (vec (remove str/blank? (str/split-lines (git! dir "diff" "--name-only" "--diff-filter=U")))))

(defn- git-rebasing? [dir]
  (some #(fs/exists? (git! dir "rev-parse" "--path-format=absolute" "--git-path" %))
        ["rebase-merge" "rebase-apply"]))

(defn- rebase-onto*
  "`rebase-onto!`'s work: the conflicted paths, or a throw naming why it could not."
  [project session commit]
  (let [dir     (worktree project session)
        session (session-name session)]
    (note-tried! (rebase-record-path project dir) commit)
    (fetch-unknown! dir commit)
    (when-not (known? dir commit)
      (throw (ex-info (str "commit " commit " is not known to the repository, even after a fetch")
                      {:commit commit})))
    (if (contains-commit? dir commit)
      (cond
        (jj-dir? dir)             (conflicts dir (own (arc-over commit)))
        (seq (git-conflicts dir)) (git-conflicts dir)
        (git-rebasing? dir)       ["(git rebase not finished: run `git rebase --continue`)"]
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
          ;; autostash puts them back when the rebase ends, and the undo from here
          stash  (when-not (or jj? (git-ok? dir "diff" "--quiet" "HEAD"))
                   (not-empty (git! dir "stash" "create")))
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
                     ;; it tried included, noted before it began
                     (if prior (spit (str rec) prior) (fs/delete-if-exists rec))
                     (throw e))]
      (fs/create-dirs (fs/parent rec))
      (spit (str rec) (pr-str (cond-> {:before before :onto commit :tried commit :vcs (if jj? :jj :git)}
                                stash         (assoc :stash stash)
                                (seq heads)   (assoc :heads heads)
                                (seq marks)   (assoc :bookmarks marks)
                                (seq changes) (assoc :changes changes))))
      (if jj?
        (do (try (jj! dir "rebase" "-b" "@" "-d" commit "--skip-emptied")
                 (catch Exception e (refused! e)))
            ;; each other workspace whose working copy this rewrite made a new commit of: its name,
            ;; the commit it had and the one the rewrite gave it — the undo gives the old one back
            (let [now   (other-workspaces dir)
                  moved (vec (for [[w was] wcs
                                   :let [is (get now w)]
                                   :when (and is (not= is was))]
                               [w was is]))]
              (when (seq moved)
                (spit (str rec) (pr-str (assoc (edn/read-string (slurp (str rec))) :workspaces moved)))))
            (conflicts dir (own (arc-over commit))))
        (let [{:keys [exit err]} (p/shell {:dir dir :continue true :out :string :err :string}
                                          "git" "rebase" "--autostash" commit)
              left (git-conflicts dir)]
          (cond
            (zero? exit)        left
            (seq left)          left
            (git-rebasing? dir) ["(git rebase stopped with no conflict: see `git status`)"]
            :else (refused! (ex-info (str "git rebase onto " commit " was refused: " (str/trim (str err)))
                                     {:commit commit :exit exit :err err})))))))))

(defn ^{:malli/schema [:=> [:cat :any [:or :string [:map [:name :string] [:path {:optional true} :string]]] :string]
                        [:or [:map [:conflicts [:vector :string]]] [:map [:failed :string]]]]}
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
   above the working copy included — a git rebase stopped part-way, resolved and not continued, as
   one entry saying so, since what it has yet to replay is not on the branch. It fails, having
   changed nothing and leaving the record of an earlier rebase as it was, when the commit cannot be
   found, when a git rebase is still under way, when an earlier rebase not abandoned still holds
   conflicts in the arc's own commits, and when the rebase is refused rather than stopped on a
   conflict."
  [project session commit]
  (try {:conflicts (vec (rebase-onto* project session commit))}
       (catch Exception e (failed e))))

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
        (let [now (other-workspaces dir)]
          (doseq [[w was is] (:workspaces kept)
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
    ;; what is kept is only the commit the abandoned rebase was made onto, and the one the last
    ;; attempt tried, for a failure recorded after it
    (spit (str rec) (pr-str {:onto onto :tried (or (:tried kept) onto)}))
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
                        [:or [:map [:onto [:maybe :string]] [:tried [:maybe :string]]] [:map [:failed :string]]]]}
  rebase-standing
  "What is kept of `session`'s rebases — {:onto commit :tried commit} — :onto the commit its last
   rebase that changed the arc was made onto, while that rebase is not abandoned, else nil; :tried
   the commit its last `rebase-onto!` tried, whether that attempt rebased, was refused before it
   changed anything, failed while fetching, or was abandoned since; nil when none was tried. Or
   {:failed reason} when that could not be read; never a throw. Changes nothing."
  [project session]
  (try (let [{:keys [before onto tried]} (rebase-record (rebase-record-path project (worktree project session)))]
         {:onto (when before onto) :tried (or tried onto)})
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

(def ^:private own-session
  "Becomes a process in a session and process group of its own — so neither a signal to the
   publisher's group nor a supervisor ending the publisher's process group reaches it — that runs
   the command in its argv after the output file's path, waits for it, appends the exit line to
   that file — on a line of its own, after whatever the command left unfinished — and exits with
   the command's code. The line is written whether or not the publisher still runs, on every way
   it ends but SIGKILL, and never while a command it started runs: a SIGTERM, SIGHUP or SIGINT it
   receives never ends it — one that arrives before the command's handle is held is kept and
   passed on once it is, one after is passed on at once — and the line waits for the command's
   exit whatever else went wrong. A command that cannot be started, or a signal before its start,
   writes why and an exit of -1."
  (str "import os,signal,subprocess,sys\n"
       "p=None\n"
       "pending=[]\n"
       "def fwd(n,_):\n"
       "  if p is None: pending.append(n); return\n"
       "  try: p.send_signal(n)\n"
       "  except OSError: pass\n"
       "for s in (signal.SIGTERM,signal.SIGHUP,signal.SIGINT): signal.signal(s,fwd)\n"
       "code=-1\n"
       "try:\n"
       "  os.setsid()\n"
       "  if pending: raise SystemExit(128+pending[0])\n"
       "  p=subprocess.Popen(sys.argv[2:])\n"
       "  for n in pending:\n"
       "    try: p.send_signal(n)\n"
       "    except OSError: pass\n"
       "  code=p.wait()\n"
       "except BaseException as e:\n"
       "  if p is None:\n"
       "    sys.stderr.write('The landing could not be started: %r\\n' % (e,))\n"
       "    sys.stderr.flush()\n"
       "finally:\n"
       "  while p is not None and p.returncode is None:\n"
       "    try: code=p.wait()\n"
       "    except Exception: break\n"
       "  f=open(sys.argv[1],'ab+')\n"
       "  f.seek(0,2)\n"
       "  n=f.tell()\n"
       "  f.seek(max(n-1,0))\n"
       "  nl=b'' if n==0 or f.read(1)==b'\\n' else b'\\n'\n"
       "  f.write(nl+('publish exited \\u00b7 %d\\n' % code).encode('utf-8'))\n"
       "  f.close()\n"
       "sys.exit(code)\n"))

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
      (try (fs/delete-if-exists old) (catch Exception _ nil)))
    (str f)))

(defn- own-scope
  "On Linux under a user systemd manager, what to run in front of a command so it is in a transient
   scope of its own — outside the cgroup of the service that started it, which systemd empties when
   that service's main process exits; empty where no manager can start one, and on macOS, where a
   session of its own is what takes it out of the service launchd ends."
  []
  (if-let [sr (when (str/starts-with? (str/lower-case (System/getProperty "os.name")) "linux")
                (some-> (fs/which "systemd-run") str))]
    (let [argv [sr "--user" "--scope" "--quiet" "--collect" "--"]]
      (if (try (zero? (:exit (deref (p/process (conj argv "true") {:out :discard :err :discard})
                                   10000 {:exit -1})))
               (catch Exception _ false))
        argv
        []))
    []))

(defn ^{:malli/schema [:=> [:cat :any :string :string :any] [:map [:exit :int] [:log :string]]]}
  publish!
  "Land `session`'s sealed revision `rev` on origin's main by running `bb nido:land :rev <rev>` in
   its worktree, calling `on-line` with each line it prints as it prints it; once it has finished,
   `{:exit :log}` — its exit code, and the path of the file its whole output went to. The verb is
   the worktree's own and loads before it prints its first line, so its code is the tree the
   worktree held then. Zero is not the sign of a landing: a landing whose recording, core upgrade or
   dashboard reload failed exits non-zero after printing `land pushed · `. It acts for this
   process's clutch, which the worktree, outside the home, would not resolve from its cwd.

   The output is kept: the file is made under the home's publishes/<project>/<session>/ before the
   landing starts — the session's newest ten are kept — and once the landing exits its own session
   appends `publish exited · <code>` to it, which `on-line` is never handed. A landing that cannot
   be started writes why and an exit line of -1 there. Throws, starting nothing, only when the file
   cannot be made.

   The landing outlives the process that publishes it — the dashboard, which the landing itself
   restarts or ends after the push: it runs in a session and scope of its own and writes to the
   file this follows, so the end of its publisher neither kills it nor breaks the pipe it prints to."
  [project session rev on-line]
  (let [log  (new-output! project session rev)
        ;; The scope in front of the process that writes the exit line, so that it too outlives a
        ;; publisher whose cgroup systemd empties.
        proc (try (p/process (into (own-scope)
                                   ["python3" "-c" own-session log "bb" "nido:land" ":rev" rev])
                             {:dir (worktree project session) :in :inherit :out :append :out-file (fs/file log)
                              :err :out :extra-env (clutch/child-env)})
                  (catch Exception e
                    (spit log (str "The landing could not be started: " (or (ex-message e) (str e)) "\n"
                                   "publish exited · -1\n")
                          :append true)
                    nil))]
    (if-not proc
      {:exit -1 :log log}
      (let [recorded (atom false)]
        ;; Bytes, decoded a whole line at a time: a character the landing has half written when the
        ;; file's end is reached is read whole on the next pass.
        (with-open [in (io/input-stream log)]
          (let [line (java.io.ByteArrayOutputStream.)
                emit! #(let [l (.toString line "UTF-8")]
                         (.reset line)
                         (if (exit-of l) (reset! recorded true) (on-line l)))]
            (loop []
              (let [ended? (not (p/alive? proc))
                    b      (.read in)]
                (cond
                  (= b -1) (if ended?
                             (when (pos? (.size line)) (emit!))
                             (do (Thread/sleep 100) (recur)))
                  (= b 10) (do (emit!) (recur))
                  :else    (do (.write line (int b)) (recur)))))))
        ;; The wrapper that writes the exit line never ran — what puts it in a scope of its own
        ;; refused, or found no python3 — when the process ended unsignalled and left none: no
        ;; landing started, so the publisher records the end. A SIGKILLed wrapper (exit ≥ 128)
        ;; may have left its landing running, and gets no line it could not vouch for.
        (let [code (:exit @proc)]
          (when (and (not @recorded) (< -1 code 128))
            (let [f (fs/file log)
                  nl (if (and (pos? (.length f)) (not (str/ends-with? (slurp f) "\n"))) "\n" "")]
              (spit log (str nl "The landing could not be started (exit " code ")\n"
                             "publish exited · -1\n")
                    :append true)))
          {:exit code :log log})))))
