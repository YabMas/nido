;; src/nido/review/tree.clj
(ns nido.review.tree
  "Which tree a record round reads when its caller names none, and producing it.

   A record is ABOUT a revision, and the session worktree is not one. A baseline describes the
   area before the change, so a worktree carrying the change is the one tree it must not be
   judged against: the judge reports the change's new modules as omissions and the amender
   writes them into the survey. A design adds its declaration to that same base and no code, so
   it is judged against the base with the worktree's spec dirs laid over it — the base alone
   would not declare its subjects, and the worktree would show code the design has not yet been
   decided on.

   The base is the fork point of the worktree's @ with main, the same commit a diff review
   measures the branch from. A baseline reads it from a jj workspace added at the fork point for
   the length of the round and removed after it, even when the worktree holds that very tree: the
   worktree is live, and a session writing its fix there while the round reads would move the
   tree the round's identity is taken over, unbanking confirmations of a revision that never
   moved. A design whose worktree differs from its reading only in what it declares reads the
   worktree in place, because its amender writes the declaration there and the next round must
   read that edit; otherwise it too reads a produced workspace. It reads in place only while that
   holds: a round that finds code there beside the declaration ends the run, and the run started
   again reads the produced workspace (`nido.review.record`'s `:worktree-outgrew`)."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.state :as cstate]
   [nido.design.check :as design]
   [nido.review.frontend :as frontend]
   [nido.review.layers :as layers]
   [nido.review.pass :as pass]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.jj :as jj]))

(def ^:private base
  "What the fork point is taken with — the diff review's default base, so the tree a baseline
   is judged against is the one the branch's review diffs from."
  "main")

(defn- changed-paths
  "The paths @ changes relative to `rev` in `worktree`, or nil when jj will not say."
  [worktree rev]
  (let [{:keys [exit out]} (try (jj/jj! worktree "diff" "--name-only" "--from" rev "--to" "@")
                                (catch Exception _ {:exit 1}))]
    (when (zero? (long exit))
      (vec (remove str/blank? (str/split-lines out))))))

(defn- inside?
  "Whether `path` lies under one of `dirs`, each relative to the worktree root."
  [dirs path]
  (some #(str/starts-with? path (str % "/")) dirs))

(defn ^{:malli/schema [:=> [:cat [:enum :baseline :design] [:maybe :ProjectName] :Path] :map]}
  reading
  "Where a `kind` round in `worktree` reads when it is given no tree:

     {:dir <worktree>}                            a design whose worktree is already that tree
     {:dir <worktree> :unresolved <why>}           no fork point could be found; the worktree is
                                                   all there is, and the round says so
     {:rev <commit> :overlay [dir …] :ahead n}     the fork point, with those of the worktree's
                                                   spec dirs laid over it; n paths of the
                                                   worktree differ from what the round reads, or
                                                   :unknown when jj would not diff them — a known
                                                   fork point is read even then, and a baseline's
                                                   at n = 0 too

   `:overlay` is empty for a baseline, and the project's configured spec dirs for a design —
   whether or not the worktree's still hold a declaration, since emptying them is a change the
   design round must read — and empty with no project to ask. Reads jj and writes nothing, and
   never throws: a worktree with no fork point jj can find is read as it stands."
  [kind project worktree]
  (let [rev (try (pass/merge-base worktree base) (catch Exception e e))]
    (if (instance? Exception rev)
      {:dir worktree :unresolved (ex-message rev)}
      (let [overlay (if (and (= :design kind) project)
                      (design/spec-dirs project)
                      [])
            ahead   (some->> (changed-paths worktree rev) (remove #(inside? overlay %)) count)]
        (cond
          ;; The fork point is known, so a diff jj refuses cannot pick another tree: read the
          ;; fork point, as a worktree that differs from it would be.
          (nil? ahead)                         {:rev rev :overlay overlay :ahead :unknown}
          (and (zero? ahead) (= :design kind)) {:dir worktree}
          :else                                {:rev rev :overlay overlay :ahead ahead})))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  line
  "What a round reading `plan` says about its tree before it launches anything, or nil when it
   reads the worktree as it is."
  [{:keys [rev overlay ahead unresolved]}]
  (cond
    unresolved
    (str "note: judging the worktree as it stands — its fork point with " base
         " could not be read (" unresolved ")")

    rev
    (str "judging " (subs rev 0 (min 12 (count rev))) ", this worktree's fork point with " base
         (when (seq overlay) (str ", with the worktree's " (str/join ", " overlay) "/"))
         " — " (if (= :unknown ahead)
                 "jj would not say which paths here differ from it"
                 (str ahead " path(s) here differ from it"))
         ". Name :code-cwd to judge another tree.")))

(defn- working-copy-rev
  "The commit `dir`'s working copy is at — jj's @, which holds its uncommitted edits, or git's HEAD
   in a plain git checkout — or nil. git is asked only when jj says `dir` is in no jj repository: a
   jj workspace nested in a git checkout is one git would read as the outer repository."
  [dir]
  (try
    (let [{:keys [exit out]} (jj/jj! dir "log" "-r" "@" "--no-graph" "-T" "commit_id")]
      (if (zero? (long exit))
        (not-empty (str/trim out))
        (when-not (zero? (long (:exit (jj/jj! dir "root"))))
          (let [{:keys [exit out]} (p/shell {:dir dir :out :string :err :string :continue true}
                                            "git" "rev-parse" "HEAD")]
            (when (zero? (long exit)) (not-empty (str/trim out)))))))
    (catch Throwable _ nil)))

(defn ^{:malli/schema [:=> [:cat :map :Path] :map]}
  stamp
  "Which revision a round reading `plan` in `dir` judges, as `nido.coordinator.report/JudgedTree`
   records it: the fork point with its overlay and how far the worktree is ahead of it, or — when
   the round reads a tree as it stands — the commit `dir`'s working copy is at, with why no fork
   point could be read when that is why. Reads jj, or git, and never throws; a revision nothing
   would name is left out rather than guessed."
  [{:keys [rev overlay ahead unresolved]} dir]
  (if rev
    (cond-> {:rev rev}
      (seq overlay) (assoc :overlay (vec overlay))
      (some? ahead) (assoc :ahead ahead))
    (let [at (working-copy-rev dir)]
      (cond-> {}
        at         (assoc :rev at)
        unresolved (assoc :unresolved unresolved)))))

(defn- disk-against
  "How many files on disk in `dir` differ from commit `rev`'s tree, read without snapshotting (a
   stale copy refuses the snapshot) — or nil when `rev` is nil or the difference cannot be read."
  [dir rev]
  (when-let [patch (layers/working-copy-patch dir rev)]
    (count (re-seq #"(?m)^diff --git " patch))))

(defn- commit-at
  "The commit `dir`'s workspace has as @ at operation `op` (the current one when nil), asked without
   touching the working copy; nil when jj will not say."
  [dir op]
  (let [{:keys [exit out]} (apply jj/jj! dir "--ignore-working-copy"
                                  (concat (when op ["--at-op" op])
                                          ["log" "-r" "@" "--no-graph" "-T" "commit_id"]))]
    (when (zero? (long exit)) (not-empty out))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe [:map [:healed :boolean] [:line :string]]]]}
  heal-stale!
  "Heal `dir`'s working copy if jj refuses it as stale and healing it changes nothing, as
   `{:healed true :line …}`; leave it as it is and say why as `{:healed false :line …}`; nil when it
   is not stale.

   A stale copy is one whose commit another operation rewrote without updating its files. Every jj
   read there fails, so a record round reading it has no tree identity and nothing it confirms can
   settle, round after round. `jj workspace update-stale` is the remedy, and it has two effects a
   round must not cause: it checks the new commit out over the files a judge may be reading, and it
   records any file that differs from the commit they were checked out from as an edit, divergent
   from the rewritten one. So it is run only when the files on disk are BOTH commits' trees — the
   one the copy was last updated to (the operation jj's refusal names) and the one it would move
   to. Any difference, or one that cannot be read, is left for a person: it is the reviewed tree
   itself, or an edit nobody recorded, and neither is a round's to overwrite or commit.

   `:line` is the one sentence the run prints and the report carries; when not healed it names the
   command, so the person who has to run it does not have to work it out."
  [dir]
  (let [probe (try (jj/jj! dir "log" "-r" "@" "--no-graph" "-T" "commit_id")
                   (catch Throwable _ nil))]
    (when (and probe (lifecycle/workspace-stale? probe))
      (let [remedy (str " — run `jj workspace update-stale` in " dir
                        " once nothing is reading it; until then no round can settle what it confirms")
            op     (second (re-find #"not updated since operation ([0-9a-f]+)" (str (:err probe))))
            moving (disk-against dir (commit-at dir nil))
            edited (disk-against dir (when op (commit-at dir op)))]
        (cond
          (or (nil? moving) (nil? edited))
          {:healed false
           :line   (str "the working copy is stale, and whether healing it would change a file could not"
                        " be read" remedy)}

          (pos? (long moving))
          {:healed false
           :line   (str "the working copy is stale, and healing it would rewrite " moving " file(s) under"
                        " the reviewed tree" remedy)}

          (pos? (long edited))
          {:healed false
           :line   (str "the working copy is stale, and " edited " file(s) on disk hold edits jj has not"
                        " recorded, which healing it would commit beside the rewritten change" remedy)}

          :else
          (let [r (jj/jj! dir "workspace" "update-stale")]
            (if (and (zero? (long (:exit r))) (not (layers/stale? dir)))
              {:healed true
               :line   "the working copy was stale; `jj workspace update-stale` healed it, changing no file"}
              {:healed false
               :line   (str "the working copy is stale, and `jj workspace update-stale` did not heal it ("
                            "exited " (:exit r) (when-not (str/blank? (:err r)) (str ": " (:err r))) ")"
                            remedy)})))))))

(defn- remove-workspace!
  "Take the round's workspace out of the repo and off the disk. Its working-copy commit is
   abandoned first: an overlay makes it non-empty, and forgetting a workspace keeps a non-empty
   one as a visible head nobody asked for.

   Both run with --ignore-working-copy: the round's jj use in the workspace can leave the
   worktree's working copy stale, and a stale one would refuse the snapshot they otherwise
   take. Throws on the first step jj refuses, leaving the rest undone — the directory is
   deleted only once the workspace is forgotten, so a failure never leaves a registered
   workspace with no directory behind it."
  [worktree ws-name dir]
  (doseq [[what args] [["abandon its working-copy commit" ["abandon" (str ws-name "@")]]
                       ["forget it" ["workspace" "forget" ws-name]]]]
    (let [{:keys [exit err]} (apply jj/jj! worktree "--ignore-working-copy" args)]
      (when-not (zero? (long exit))
        (throw (ex-info (str "could not remove workspace " ws-name " — jj would not " what
                             ": " err)
                        {:ws-name ws-name :dir (str dir) :err err})))))
  (fs/delete-tree dir))

(defn- abandon-forgotten!
  "Abandon the working-copy commit of `ws-name`, a workspace the repo no longer lists, reading it
   from the tree at `dir` itself: its working copy names the operation it was last at, and the
   repo as that operation left it still lists the workspace. Forgetting kept a non-empty commit
   as a visible head, and the tree is the last thing that can name it. Named by its change, so a
   commit rewritten since is abandoned as it now stands; an empty one jj already dropped is
   hidden, and abandoning it does nothing. Throws when jj will not name or abandon it, so the
   tree that names it is not deleted."
  [ws-name dir]
  (let [{:keys [exit out err]} (jj/jj! (str dir) "--ignore-working-copy" "debug" "working-copy")
        op     (when (zero? (long exit))
                 (second (re-find #"Current operation: OperationId\(\"([0-9a-f]+)\"\)" out)))
        _      (when-not op
                 (throw (ex-info (str "could not read which operation workspace " ws-name
                                      " was last at: " err)
                                 {:ws-name ws-name :dir (str dir) :err err})))
        {:keys [exit out err]} (jj/jj! (str dir) "--ignore-working-copy" "--at-op" op "log"
                                       "-r" (str ws-name "@") "--no-graph" "-T" "change_id")
        change (when (zero? (long exit)) (not-empty (str/trim out)))]
    (when-not change
      (throw (ex-info (str "could not read workspace " ws-name "'s working-copy commit: " err)
                      {:ws-name ws-name :dir (str dir) :err err})))
    (let [{:keys [exit err]} (jj/jj! (str dir) "--ignore-working-copy" "abandon" "-r"
                                     (str "present(" change ")"))]
      (when-not (zero? (long exit))
        (throw (ex-info (str "could not abandon workspace " ws-name "'s working-copy commit: " err)
                        {:ws-name ws-name :dir (str dir) :err err}))))))

(defn- registered?
  "Whether the repo lists a workspace named `ws-name` — true, false, or nil when jj will not
   say. Run with --ignore-working-copy for the reason `remove-workspace!` gives."
  [worktree ws-name]
  (let [{:keys [exit out]} (jj/jj! worktree "--ignore-working-copy" "workspace" "list"
                                   "-T" "name ++ \"\\n\"")]
    (when (zero? (long exit))
      (boolean (some #{ws-name} (str/split-lines out))))))

(defn- undo-failed-add!
  "Clear what a `jj workspace add` that failed left behind. It can fail after registering the
   workspace, and deleting the directory alone would leave the repo listing a workspace with no
   directory — so a registered one is removed as a round's is. Where jj will not say whether it
   was registered, or will not remove it, the directory stays for the same reason
   `remove-workspace!` keeps it; the second case throws."
  [worktree ws-name dir]
  (case (registered? worktree ws-name)
    true  (remove-workspace! worktree ws-name dir)
    false (fs/delete-tree dir)
    nil))

(defn ^{:malli/schema [:=> [:cat :Path :map :string :Path [:=> [:cat :Path] :any]] :any]}
  with-reading!
  "Call `f` with the directory `plan` names, and answer what it answers.

   A plan naming a directory is handed through. A plan naming a revision is produced first — a
   jj workspace named `ws-name` at `dir`, checked out at the revision, with the worktree's
   overlay dirs copied over the revision's — and removed when `f` returns or throws, so the
   repo lists no workspace of the round's after it. `dir` must not exist; its parent is
   created when missing, because jj adds no workspace under a parent that does not exist and
   a round's tree sits in a run directory nothing has written yet. Throws when the
   workspace cannot be added, before `f` is called: a round has no tree to fall back to that
   would not be the wrong one. Throws, too, when the workspace cannot be removed, rather than
   answer as though it were gone; when `f` threw as well, that failure rides on f's throw."
  [worktree {:keys [rev overlay] :as plan} ws-name dir f]
  (if-not rev
    (f (:dir plan))
    (let [_ (fs/create-dirs (fs/parent (fs/absolutize dir)))
          {:keys [exit err]} (jj/jj! worktree "workspace" "add" "--name" ws-name
                                     "--revision" rev (str dir))]
      (when-not (zero? (long exit))
        (let [failure (ex-info (str "could not check out " rev " to judge against: " err)
                               {:rev rev :dir (str dir) :err err})]
          (try (undo-failed-add! worktree ws-name dir)
               (catch Throwable removal (.addSuppressed failure removal)))
          (throw failure)))
      (let [answer (try
                     (doseq [d overlay]
                       (fs/delete-tree (fs/path dir d))
                       (when (fs/directory? (fs/path worktree d))
                         (fs/copy-tree (fs/path worktree d) (fs/path dir d))))
                     (f (str dir))
                     (catch Throwable t
                       ;; A removal that fails too is carried on f's throw, not put in its place.
                       (try (remove-workspace! worktree ws-name dir)
                            (catch Throwable removal (.addSuppressed t removal)))
                       (throw t)))]
        (remove-workspace! worktree ws-name dir)
        answer))))

(defn- held-claims
  "The run ids of every activity claim held now, in any project's workstreams, and whether one is
   held by something whose payload cannot be read yet. Read from the claims themselves, so a run
   whose session has left the registry — stopped while its round still holds the claim — is
   still found holding it."
  []
  (let [projects (fs/path (cstate/nido-root) "projects")]
    (reduce
     (fn [acc lock]
       (let [ws-dir  (fs/parent lock)
             project (keyword (str (fs/file-name (fs/parent (fs/parent ws-dir)))))
             ws-id   (str (fs/file-name ws-dir))]
         (if-not (activity/held? project ws-id)
           acc
           (if-let [run-id (:run-id (activity/read-live project ws-id))]
             (update acc :run-ids conj run-id)
             (assoc acc :unread? true)))))
     {:run-ids #{} :unread? false}
     (when (fs/directory? projects)
       (fs/glob projects "*/workstreams/*/activity.lock")))))

(defn- claim-held?
  "Whether a run still holds a workstream's activity claim: a held claim names `run-id`, or one is
   held whose payload cannot be read yet, which fails safe as this run's. A record round holds the
   claim around its `with-reading!`, so a run whose report is sealed can still be inside its
   function while the claim stands."
  [{:keys [run-ids unread?]} run-id]
  (or unread? (contains? run-ids run-id)))

(defn ^{:malli/schema [:=> [:cat :Path] [:map [:reaped [:sequential :string]]
                                         [:failed [:sequential [:tuple :string :string]]]]]}
  reap-ended!
  "Remove the produced tree of every run under `runs-dir` whose report says the run has ended,
   answering the run ids reaped and, for each one jj would not remove, why.

   `with-reading!` removes a tree only from inside the round, so a round that never gets back
   there leaves its tree behind: a stopped round ends through its shutdown hook, which seals the
   report while the round is still inside `f`, and the process exits before the removal runs.
   The tree stays on disk and stays registered, and every later jj operation in the repo carries
   it. This is the removal such a round never reached.

   A run has ended when its report holds a status other than `running`. A `running` report is
   left whatever its age, as is a run with no readable report: nothing here can tell either
   from a round still reading its tree. Nor is a tree whose run still holds its workstream's
   activity claim, since the shutdown hook seals the report while the round may still be
   reading. The workspace is named for the run, as `with-reading!` names it, and is removed
   from inside the tree itself, since the worktree the round was produced for may be gone. A
   tree jj no longer lists has its working-copy commit abandoned, read from the tree itself, and
   is deleted."
  [runs-dir]
  (let [runs   (when (fs/directory? runs-dir) (fs/list-dir runs-dir))
        claims (delay (held-claims))]
    (reduce
     (fn [acc run]
       (let [run-id (str (fs/file-name run))
             dir    (fs/path run "tree")
             report (frontend/read-report (str (fs/path run "report.json")))
             status (:status report)]
         (if (or (not (fs/directory? dir)) (nil? status) (= "running" status))
           acc
           (try
             (if (claim-held? @claims run-id)
               acc
               (do (case (registered? (str dir) run-id)
                     true  (remove-workspace! (str dir) run-id dir)
                     false (do (abandon-forgotten! run-id dir)
                               (fs/delete-tree dir))
                     nil   (throw (ex-info "jj would not list the repo's workspaces" {})))
                   (update acc :reaped conj run-id)))
             (catch Exception e
               (update acc :failed conj [run-id (ex-message e)]))))))
     {:reaped [] :failed []}
     (sort runs))))
