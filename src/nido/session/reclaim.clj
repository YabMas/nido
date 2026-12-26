(ns nido.session.reclaim
  "Delete per-instance state dirs under the home's state/ that have no
   matching registry entry and no worktree still on disk. Useful after a
   session was destroyed uncleanly (a killed container, a crash, a manual
   rm) and left its state dir behind. Safe to run anytime — never touches
   the registry itself. A dir it deletes is released first: the session's container, where its
   state names one, is removed, and every copy of a project service its state records is released
   by the release recorded with it — or, where that service does not answer, owed to its next
   bring-up (`nido.session.declared/release!`) — so no reclaim leaks a database."
  (:require
   [babashka.fs :as fs]
   [clojure.edn]
   [clojure.string :as str]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.launch :as launch]
   [nido.session.container :as csession]
   [nido.session.declared :as declared]
   [nido.session.state :as state]))

(defn- release-orphan!
  "Release what orphan state dir `path` still holds before it goes: its session's container, and
   each copy of a project service it records (`declared/release!` over no declaration, so only
   what the dir recorded). Never throws: a dir whose release failed is kept for the next sweep."
  [path]
  (try
    (let [{:keys [project-name name]} (try (clojure.edn/read-string (slurp (str (fs/path path "session.edn"))))
                                           (catch Exception _ nil))
          clutch (or (not-empty (System/getenv "NIDO_CLUTCH")) "legacy")]
      (if-not (and project-name name)
        true
        (let [n (csession/container-name clutch project-name name)
              r (launch/call! ["docker" "rm" "-f" n] {:timeout-ms 60000})]
          ;; a container the runtime did not remove keeps the dir that names it: a process that
          ;; reaches no runtime (the cli) would otherwise forget a running container (r4-sessions I6)
          (if-not (or (= 0 (:exit r)) (re-find #"(?i)no such container" (str (:err r) (:out r))))
            (do (core/log-step (str "warning: " path " kept — its container " n " was not removed"
                                    (when-let [e (not-empty (str/trim (str (:err r) (:message r))))] (str ": " e))
                                    " (run the reclaim where the runtime is reached: intake sweeps hourly)"))
                false)
            (do (declared/release! launch/call! {:clutch clutch :project project-name :log core/log-step}
                                   {} name (str path))
                true)))))
    (catch Exception e
      (core/log-step (str "warning: " path " kept — releasing what it holds failed: " (ex-message e)))
      false)))

(defn- tracked-instance-ids []
  (->> (state/read-registry)
       vals
       (keep :instance-id)
       set))

(defn- down-not-gone?
  "Whether a worktree the instance records still exists — its session is down, not gone. A
   graceful down and a host boot both clear the registry entry and leave the dir; only a dir whose
   worktrees are all gone, or that names none, is garbage."
  [id]
  (boolean (some fs/directory? (state/read-instance-worktrees id))))

(defn- orphan-instance-dirs
  "State dirs under ~/.nido/state/ with no matching registry entry, whose recorded worktrees are
   all gone. Excludes top-level files (the registry itself, legacy metadata)."
  []
  (let [root (state/state-dir)
        tracked (tracked-instance-ids)]
    (when (fs/exists? root)
      (->> (fs/list-dir root)
           (filter fs/directory?)
           (map #(vector (str (fs/file-name %)) (str %)))
           (remove (fn [[id _]] (or (contains? tracked id) (down-not-gone? id))))
           (sort-by first)))))

(defn- dir-age-ms
  "Wall-clock ms since the state dir was last structurally modified. A
   session's instance dir is touched when its logs/ + session.edn are created
   at boot, so a mid-boot session reads as 'young' — which is exactly the
   window we must NOT reclaim (the registry entry is written LAST, after the
   services are provisioned and the app boots, so a booting session has a dir
   but no registry entry yet and would otherwise look like an orphan)."
  [path now-ms]
  (- now-ms (.toMillis (fs/last-modified-time path))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  reclaim-orphans!
  "Programmatic, age-guarded reclaim for the coordinator's periodic sweep.
   Deletes only orphan state dirs whose instance dir is older than
   :min-age-ms (the grace window that protects sessions still booting).
   :now-ms overridable for tests.

   Returns {:deleted [[id path] …]}.

   Distinct from reclaim! (the interactive CLI flow): no printing, no
   confirm gate, and it never deletes a young orphan."
  [{:keys [min-age-ms now-ms] :or {min-age-ms 0}}]
  (let [now-ms (or now-ms (System/currentTimeMillis))
        doomed (vec (filter (fn [[_ path]] (>= (dir-age-ms path now-ms) min-age-ms))
                            (orphan-instance-dirs)))]
    (let [deleted (vec (filter (fn [[_ path]] (and (fs/exists? path) (release-orphan! path)
                                                    (do (fs/delete-tree path) true)))
                               doomed))]
      {:deleted deleted})))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  reclaim!
  "List orphaned per-instance state dirs. With :force? true, delete
   them. An instance is orphaned iff its id is not present in any registry
   entry and no worktree it records still exists."
  [& {:keys [force?] :or {force? false}}]
  (let [orphans (orphan-instance-dirs)]
    (if (empty? orphans)
      (core/log-step "No orphaned state dirs found.")
      (do
        (println "Orphaned instance state dirs:")
        (doseq [[id path] orphans]
          (println (str "  " id "  — " path)))
        (if force?
          (let [done (vec (for [[id path] orphans
                                :when (and (fs/exists? path) (release-orphan! path))]
                            (do (core/log-step (str "Deleting " id " (" path ")"))
                                (fs/delete-tree path)
                                id)))]
            (core/log-step (str "Reclaimed " (count done) " dir(s)"
                                (when (< (count done) (count orphans))
                                  (str "; " (- (count orphans) (count done)) " kept"))
                                "."))
            :reclaimed)
          (do
            (println)
            (println (str (count orphans) " dir(s) listed. "
                          "Re-run with :force? true to delete."))
            :listed))))))

(def ^:private vcs-ms
  "The deadline of one jj or git command a sweep runs: a list, a forget, a prune."
  600000)

(defn- jj-out
  "jj's stdout in `dir` with the working copy left alone, or nil when jj refuses."
  [dir & args]
  (let [r (launch/sh! {:dir (str dir) :timeout-ms vcs-ms}
                 "jj" "--ignore-working-copy" args)]
    (when (zero? (long (:exit r))) (:out r))))

(defn- dangling-workspaces
  "The workspaces `repo-dir`'s repo lists whose root directory does not exist, by name — never
   `default`, and never one whose root jj does not report, since an absent root is not a gone
   one. Nil when jj will not list them."
  [repo-dir]
  (when-let [out (jj-out repo-dir "workspace" "list" "-T" "name ++ \"\\t\" ++ self.root() ++ \"\\n\"")]
    (vec (for [line (str/split-lines out)
               :let [[ws-name root] (str/split line #"\t" 2)]
               :when (and (not= "default" ws-name)
                          (not (str/blank? root))
                          (not (fs/exists? root)))]
           ws-name))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe [:sequential :string]]]}
  forget-dangling-workspaces!
  "Forget every workspace `repo-dir`'s repo still lists whose directory is gone, and answer
   their names — nil when jj will not list them or will not forget them.

   Every path that deletes a workspace's directory is meant to forget it first, and several do
   not: reclaim deletes a runtime checkout with the state directory it sits in, destroy skips the
   forget for a worktree already gone, a run directory goes with its round's tree in it, and an
   agent's scratchpad workspace has no owner in nido at all. Whatever deleted the directory, the
   registration is then state nothing reads and every jj operation in the repo carries — jj
   records each workspace's working copy in every operation it writes. A missing directory is
   the whole test, because `jj workspace add` makes the directory before it registers the name
   and every remover forgets before it deletes: no workspace in use is ever without one.

   Forgetting keeps the working-copy commit: an empty one goes with the name, a non-empty one
   stays as a visible head, so nothing written in a lost workspace is lost with it. A repo
   colocated with git backs each workspace with a git worktree that jj removes only while its
   directory exists, so every sweep prunes registrations whose directories are gone — whether or
   not it forgot anything, so one a forget elsewhere left, or a prune that failed, goes at the
   next — against the git directory jj reports, since `repo-dir` may be a workspace of that repo
   with no `.git` of its own."
  [repo-dir]
  (when-let [names (dangling-workspaces repo-dir)]
    (when (or (empty? names) (apply jj-out repo-dir "workspace" "forget" names))
      (when-let [git-dir (some-> (jj-out repo-dir "git" "root") str/trim not-empty)]
        (launch/sh! {:dir (str repo-dir) :timeout-ms vcs-ms}
                 "git" "--git-dir" git-dir "worktree" "prune"))
      names)))

(defn ^{:malli/schema [:=> [:cat] [:map-of :string [:maybe [:sequential :string]]]]}
  forget-dangling-everywhere!
  "`forget-dangling-workspaces!` over every registered project whose directory is a jj repo,
   by project name — the coordinator's sweep, so a registration whose owner never forgot it
   lasts at most one reclaim interval."
  []
  (into {}
        (for [[project-name {:keys [directory]}] (config/read-projects)
              :when (and directory (fs/directory? (fs/path directory ".jj")))]
          [project-name (forget-dangling-workspaces! directory)])))
