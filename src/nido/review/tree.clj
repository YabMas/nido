;; src/nido/review/tree.clj
(ns nido.review.tree
  "Which tree a record round reads when its caller names none, and producing it.

   A record is ABOUT a revision, and the session worktree is not one. A baseline names the commit
   it was surveyed at (`:surveyed-at`, stamped as it is appended — `surveyed-at` reads it), so its
   round reads that commit: the area before the change for a first survey, the workstream's own
   build for a survey written after it. A design adds its declaration to the tree its cited
   baseline describes and no code, so it is read at that commit with the worktree's spec dirs laid
   over it — the bare commit would not declare its subjects, and the worktree would show code the
   design has not yet been decided on. A record naming no commit (written before records named
   one, or derived at a fork) is read at the fork point of the worktree's @ with main, the same
   commit a diff review measures the branch from, and the round warns that it is. A commit jj
   cannot produce — the record's, or a fork point it cannot read — is refused: no other tree stands
   in for it.

   A baseline reads its commit from a jj workspace added for the length of the round and removed
   after it, even when the worktree holds that very tree: the worktree is live, and a session
   writing its fix there while the round reads would move the tree the round's identity is taken
   over, unbanking confirmations of a revision that never moved. A design whose worktree differs
   from its reading only in what it declares reads the worktree in place, because its amender
   writes the declaration there and the next round must read that edit; otherwise it too reads a
   produced workspace, and the declaration its kept amendments edit there is carried back to the
   worktree (`nido.review.record`). It reads in place only while that holds: a round that finds
   code there beside the declaration ends the run, and the run started again reads the produced
   workspace (`nido.review.record`'s `:worktree-outgrew`)."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.edn :as edn]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.design.check :as design]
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

(defn- unknown-rev
  "Why jj in `worktree` cannot name commit `rev`, or nil when it can."
  [worktree rev]
  (let [{:keys [exit err]} (try (jj/jj! worktree "log" "-r" rev "--no-graph" "-T" "commit_id")
                                (catch Exception e {:exit 1 :err (ex-message e)}))]
    (when-not (zero? (long exit))
      (let [err (str/trim (str err))]
        (if (str/blank? err) "jj will not name it" err)))))

(def ^:private refusal-remedy
  " — jj cannot produce the tree this record describes; pass :code-cwd to judge a named directory")

(defn ^{:malli/schema [:=> [:cat [:enum :baseline :design] [:maybe :ProjectName] :Path [:maybe :string]] :map]}
  reading
  "Where a `kind` round in `worktree` reads when it is given no tree. `surveyed-at` is the revision
   the round's record describes — a baseline's, or a design's cited baseline's — or nil when it
   names none, and then the fork point of the worktree's @ with main stands in for it:

     {:dir <worktree>}                            a design whose worktree is already that tree
     {:rev <commit> :overlay [dir …] :ahead n}     that revision, with those of the worktree's
                                                   spec dirs laid over it; n paths of the
                                                   worktree differ from what the round reads, or
                                                   :unknown when jj would not diff them — a
                                                   baseline's is produced even at n = 0
     {:refused <why>}                              the record's revision jj cannot name, or —
                                                   naming none — no fork point jj can read (a
                                                   plain git checkout among them); no tree is
                                                   read in its place

   Either of the first two carries `:unrecorded true` when the record named no revision, so the
   round can warn that the fork point is standing in for one. `:overlay` is empty for a baseline,
   and the project's configured spec dirs for a design — whether or not the worktree's still hold
   a declaration, since emptying them is a change the design round must read — and empty with no
   project to ask. Reads jj, writes nothing, never throws."
  [kind project worktree surveyed-at]
  (let [rev (if surveyed-at
              (if-let [why (unknown-rev worktree surveyed-at)]
                (ex-info (str "the record's surveyed revision " surveyed-at " cannot be read (" why ")") {})
                surveyed-at)
              (try (pass/merge-base worktree base)
                   (catch Exception e
                     (ex-info (str "the record names no surveyed revision, and its fork point with "
                                   base " could not be read (" (ex-message e) ")")
                              {}))))]
    (if (instance? Exception rev)
      {:refused (str (ex-message rev) refusal-remedy)}
      (let [overlay (if (and (= :design kind) project)
                      (design/spec-dirs project)
                      [])
            ahead   (some->> (changed-paths worktree rev) (remove #(inside? overlay %)) count)]
        (cond-> (cond
                  ;; The revision is known, so a diff jj refuses cannot pick another tree: read
                  ;; the revision, as a worktree that differs from it would be.
                  (nil? ahead)                         {:rev rev :overlay overlay :ahead :unknown}
                  (and (zero? ahead) (= :design kind)) {:dir worktree}
                  :else                                {:rev rev :overlay overlay :ahead ahead})
          (nil? surveyed-at) (assoc :unrecorded true))))))

(def ^:private unrecorded-warning
  (str "⚠ warning: the record names no surveyed revision, so it is judged at " base
       "'s fork point — re-survey it if it describes another tree"))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  line
  "What a round reading `plan` says about its tree before it launches anything, or nil when it
   reads the worktree as it is and its record names its revision."
  [{:keys [rev overlay ahead refused unrecorded]}]
  (cond
    refused
    (str "refused: " refused)

    rev
    (str (when unrecorded (str unrecorded-warning "\n"))
         "judging " (subs rev 0 (min 12 (count rev)))
         (if unrecorded
           (str ", this worktree's fork point with " base)
           ", the revision the record was surveyed at")
         (when (seq overlay) (str ", with the worktree's " (str/join ", " overlay) "/"))
         " — " (if (= :unknown ahead)
                 "jj would not say which paths here differ from it"
                 (str ahead " path(s) here differ from it"))
         ". Name :code-cwd to judge another tree.")

    unrecorded
    unrecorded-warning))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :string]]}
  surveyed-at
  "The revision a survey written in `dir` describes: the commit its working copy is at — jj's @,
   which holds its uncommitted edits, or git's HEAD in a plain git checkout — or nil. git is asked
   only when jj says `dir` is in no jj repository: a jj workspace nested in a git checkout is one
   git would read as the outer repository."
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

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :Path :string] :string]}
  stamp-survey
  "`body`, the EDN of a :baseline a verb run at `cwd` appends to `project`'s `ws-id`, naming the
   revision it describes: as written when it already carries :surveyed-at or :supersedes, else with
   `surveyed-at` of the worktree `cwd` stands in (or whose session home it is), when that worktree
   is a session of a unit of `ws-id`. Throws, appending nothing, when neither names one: a survey
   whose revision nobody recorded is judged at main's fork point, which describes a build's survey
   falsely. A body that does not read as EDN is handed back for the ledger to refuse.

   A baseline superseding another describes the revision its source does, which the round reads
   down the :supersedes chain (`nido.review.record/baseline-revision`): the worktree's @ may by
   then carry the design's declaration, a tree no survey of the area before the change describes.

   Throws too when the workstream's own change merged after the survey `body` supersedes was
   taken (`standing/survey-predates-merge`): a restatement carries its source's reading of the
   code, which the merge has changed, whatever revision it is stamped with."
  [project ws-id cwd body]
  (let [record (try (edn/read-string body) (catch Exception _ nil))]
    (when (and (map? record) (:supersedes record))
      (when-let [w (ws/read-ws (keyword project) ws-id)]
        (when-let [{:keys [merged surveyed]}
                   (standing/survey-predates-merge (keyword project) ws-id w
                                                   (ws/entries-of (keyword project) ws-id :baseline)
                                                   (dissoc record :seq))]
          (throw (ex-info (str "this baseline supersedes the survey at entry " surveyed
                               ", taken before this workstream's own change merged at entry " merged
                               " — a restatement carries that survey's reading of code the merge has"
                               " changed. Survey the area again from the session worktree and append"
                               " it with no :supersedes.")
                          {:refused :survey-predates-merge :merged merged :surveyed surveyed})))))
    (if (or (not (map? record)) (:surveyed-at record) (:supersedes record))
      body
      (let [worktree (lifecycle/worktree-from-cwd cwd)
            session  (some-> worktree lifecycle/session-from-cwd)
            ours?    (and session
                          (= (name project) (name (:project session)))
                          (= ws-id (ws/of-session (keyword project) (:session session))))
            rev      (when ours? (surveyed-at worktree))]
        (if rev
          (pr-str (assoc record :surveyed-at rev))
          (throw (ex-info (str "a baseline names the revision it surveys, and none could be read: "
                               (cond
                                 (not worktree) (str cwd " is in no session's worktree")
                                 (not ours?)    (str worktree " is the worktree of no session of " ws-id)
                                 :else          (str "jj and git name no commit at " worktree))
                               " — append it from the session worktree it surveys, or write"
                               " :surveyed-at <commit> into the record")
                          {:refused :surveyed-at :cwd cwd :worktree worktree})))))))

(defn ^{:malli/schema [:=> [:cat :map :Path] :map]}
  stamp
  "Which revision a round reading `plan` in `dir` judges, as `nido.coordinator.report/JudgedTree`
   records it: the revision with its overlay and how far the worktree is ahead of it, or — when
   the round reads a tree as it stands — the commit `dir`'s working copy is at, with why no fork
   point could be read when that is why. Reads jj, or git, and never throws; a revision nothing
   would name is left out rather than guessed."
  [{:keys [rev overlay ahead unresolved]} dir]
  (if rev
    (cond-> {:rev rev}
      (seq overlay) (assoc :overlay (vec overlay))
      (some? ahead) (assoc :ahead ahead))
    (let [at (surveyed-at dir)]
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

(defn ^{:malli/schema [:=> [:cat :Path :map :string :Path [:=> [:cat :Path] :any]
                            [:? [:map [:remove? {:optional true} :boolean]]]] :any]}
  with-reading!
  "Call `f` with the directory `plan` names, and answer what it answers.

   A plan naming a directory is handed through. A plan naming a revision is produced first — a
   jj workspace named `ws-name` at `dir`, checked out at the revision, with the worktree's
   overlay dirs copied over the revision's. `dir` must not exist; its parent is created when
   missing, because jj adds no workspace under a parent that does not exist and a round's tree
   sits in a directory nothing has written yet. Throws when the workspace cannot be added,
   before `f` is called: a round has no tree to fall back to that would not be the wrong one. A
   plan that `reading` refused throws before `f` is called, naming why: no other tree stands in.

   A loop's tree is left where it is when `f` returns or throws: it is read for the loop's run,
   and goes only once that run's loop stream has ended and no claim names it (`reap-ended!`) —
   the loop may still be inside its run, and a stopped one never gets back here. A caller that is
   no loop's run, and so has no stream to be reaped by, passes `{:remove? true}`: the workspace
   is then removed when `f` returns or throws, so the repo lists none of its after it, and a
   removal that fails throws rather than answer as though it were gone — when `f` threw as well,
   that failure rides on f's throw."
  [worktree {:keys [rev overlay refused] :as plan} ws-name dir f & [{:keys [remove?]}]]
  (cond
    refused
    (throw (ex-info (str "refused: " refused) {:refused refused}))

    (not rev)
    (f (:dir plan))

    :else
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
                       (when remove?
                         (try (remove-workspace! worktree ws-name dir)
                              (catch Throwable removal (.addSuppressed t removal))))
                       (throw t)))]
        (when remove? (remove-workspace! worktree ws-name dir))
        answer))))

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
  (try (into #{} (keep (fn [[_ sm]] (when (:closed? sm) (get-in sm [:loop :run-id]))))
             (records/all-loops))
       (catch Exception _ nil)))

(defn- claim-held?
  "Whether a run still holds a workstream's review claim: a held claim names `run-id`, or the
   claims could not be read, which fails safe as this run's. A record round holds the
   claim around its `with-reading!`, so a run whose report is sealed can still be inside its
   function while the claim stands."
  [{:keys [run-ids unread?]} run-id]
  (or unread? (contains? run-ids run-id)))

(def ^:private resurvey-trees
  "The directory, in a design review's trees directory, holding the reading trees of the baseline
   re-surveys run inside it."
  "resurvey-trees")

(defn ^{:malli/schema [:=> [:cat :Path :string] :Path]}
  resurvey-tree
  "Where re-survey `nested-id`, run inside the design review whose trees directory is `trees`,
   has its reading tree produced: beside that review's own tree, since it reads for that run, so
   the tree is reaped once that review's loop stream has ended and no claim names it
   (`reap-ended!`). The workspace keeps the re-survey's own name, so it never collides with the
   review's own tree."
  [trees nested-id]
  (fs/path trees resurvey-trees nested-id))

(defn ^{:malli/schema [:=> [:cat :Path] [:map [:reaped [:sequential :string]]
                                         [:failed [:sequential [:tuple :string :string]]]]]}
  reap-ended!
  "Remove the produced tree of every run under `trees-dir` — each run's at `<run-id>/tree` —
   whose loop stream the core holds ended: its own, and each of the re-surveys run inside it
   (`resurvey-tree`), answering the workspace
   names reaped (a run's own tree is named for its run) and, for each one jj would not remove,
   why.

   This is the one removal a loop's reading tree has: `with-reading!` leaves it in place, since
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
     ;; own, and each re-survey's inside it (`resurvey-tree`) — whose workspace is named for the
     ;; re-survey, and whose run is the design review's.
     (for [run  (sort runs)
           :let [run-id (str (fs/file-name run))
                 nested (fs/path run resurvey-trees)]
           tree (cons [run-id run-id (fs/path run "tree")]
                      (when (fs/directory? nested)
                        (for [d (sort (fs/list-dir nested))]
                          [run-id (str (fs/file-name d)) d])))]
       tree))))
