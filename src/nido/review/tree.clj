;; src/nido/review/tree.clj
(ns nido.review.tree
  "The trees review runs read in jj workspaces of their own, and the working copies they read.

   A tree a run produced as a jj workspace is removed once its run has ended (`reap-ended!`), or
   by hand (`remove-reading!`); `heal-stale!` heals a working copy jj refuses as stale when healing
   changes nothing."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.review.layers :as layers]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.jj :as jj]))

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

(defn ^{:malli/schema [:=> [:cat :Path :string :Path] :any]}
  remove-reading!
  "Remove the tree at `dir` that a reading left behind — the repo's workspace `ws-name` — as a
   round's own removal does, running jj in `worktree`, any working copy of the repo, so a tree
   whose directory is gone is forgotten too. Throws on the first step jj refuses, keeping the
   directory."
  [worktree ws-name dir]
  (remove-workspace! worktree ws-name dir))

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

(defn- held-claims
  "The run ids of every review claim the core holds unexpired now, in any project's workstreams,
   and whether the claim set could not be read. A claim names its run whether or not its session
   is still registered — a run stopped while its round still holds the claim is found holding it.
   A core that cannot answer is read as an unread claim: nothing is reaped while who holds what
   cannot be told."
  []
  (try {:run-ids (activity/live-run-ids) :unread? false}
       (catch Exception _ {:run-ids #{} :unread? true})))

(defn- ended-loops
  "The run id of every loop stream the core holds ended, or nil when the core cannot answer."
  []
  (try (into #{} (keep (fn [[_ sm]] (when (:closed? sm) (get-in sm [:loop :id]))))
             (records/all-loops))
       (catch Exception _ nil)))

(defn- claim-held?
  "Whether a run still holds a workstream's review claim: a held claim names `run-id`, or the
   claims could not be read, which fails safe as this run's. A record round holds the
   claim around its reading, so a run whose report is sealed can still be inside its
   function while the claim stands."
  [{:keys [run-ids unread?]} run-id]
  (or unread? (contains? run-ids run-id)))

(def ^:private resurvey-trees
  "The directory, in a design review's trees directory, holding the reading trees of the baseline
   re-surveys run inside it."
  "resurvey-trees")

(defn ^{:malli/schema [:=> [:cat :Path] [:map [:reaped [:sequential :string]]
                                         [:failed [:sequential [:tuple :string :string]]]]]}
  reap-ended!
  "Remove the produced tree of every run under `trees-dir` — each run's at `<run-id>/tree` —
   whose loop stream the core holds ended: its own, and each of the re-surveys run inside it
   (`resurvey-tree`), answering the workspace
   names reaped (a run's own tree is named for its run) and, for each one jj would not remove,
   why.

   This is the one removal a loop's reading tree has: a run leaves it in place, since
   the loop may still be inside its run, and a stopped round never gets back there. Until it
   runs the tree stays on disk and stays registered, and every later jj operation in the repo
   carries it.

   A run has ended when the core holds its loop stream ended. An unended stream is left whatever
   its age, as is a run with no stream, or any run while the core cannot answer: nothing here can
   tell either from a round still reading its tree. Nor is a tree whose run an unexpired review
   claim still names, since the shutdown hook ends the stream while the round may still be
   reading. The workspace is named for the run, as `with-reading!` names it, and is removed
   from inside the tree itself, since the worktree the round was produced for may be gone. A
   tree jj no longer lists has its working-copy commit abandoned, read from the tree itself, and
   is deleted."
  [trees-dir]
  (let [runs   (when (fs/directory? trees-dir) (fs/list-dir trees-dir))
        claims (delay (held-claims))
        ended  (delay (ended-loops))]
    (reduce
     (fn [acc [run-id ws-name dir]]
       (if (or (not (fs/directory? dir)) (not (contains? @ended run-id)))
         acc
         (try
           (if (claim-held? @claims run-id)
             acc
             (do (case (registered? (str dir) ws-name)
                   true  (remove-workspace! (str dir) ws-name dir)
                   false (do (abandon-forgotten! ws-name dir)
                             (fs/delete-tree dir))
                   nil   (throw (ex-info "jj would not list the repo's workspaces" {})))
                 (update acc :reaped conj ws-name)))
           (catch Exception e
             (update acc :failed conj [ws-name (ex-message e)])))))
     {:reaped [] :failed []}
     ;; Each tree with the run it was read for, which is what decides whether it may go: a run's
     ;; own, and each re-survey's inside it, left by a retired design round — whose workspace is named for the
     ;; re-survey, and whose run is the design review's.
     (for [run  (sort runs)
           :let [run-id (str (fs/file-name run))
                 nested (fs/path run resurvey-trees)]
           tree (cons [run-id run-id (fs/path run "tree")]
                      (when (fs/directory? nested)
                        (for [d (sort (fs/list-dir nested))]
                          [run-id (str (fs/file-name d)) d])))]
       tree))))
