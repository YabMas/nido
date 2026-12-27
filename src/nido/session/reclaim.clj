(ns nido.session.reclaim
  "Delete per-instance state dirs under the home's state/ that have no
   matching registry entry and whose worktrees are known to be gone. Useful after a
   session was destroyed uncleanly (a killed container, a crash, a manual
   rm) and left its state dir behind. Safe to run anytime — never touches
   the registry itself. A dir it deletes is released first: the session's container, where its
   state names one, is removed, and every copy of a project service its state records is released
   by the release recorded with it — or, where that service does not answer, owed to its next
   bring-up (`nido.session.declared/release!`) — so no reclaim leaks a database."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.launch :as launch]
   [nido.platform.presence :as presence]
   [nido.session.container :as csession]
   [nido.session.declared :as declared]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.state :as state]))

(defn- release-orphan!
  "Release what orphan state dir `path` still holds before it goes: its session's container, and
   each copy of a project service it records (`declared/release!` over no declaration, so only
   what the dir recorded). Never throws: a dir whose release failed is kept for the next sweep."
  [path]
  (try
    (let [{:keys [project-name name]} (io/read-edn (str (fs/path path "session.edn")))
          clutch (or (not-empty (System/getenv "NIDO_CLUTCH")) "legacy")]
      (if-not (and project-name name)
        (or (empty? (fs/list-dir path "provisioned-*"))
            (throw (ex-info "it records copies of services and not whose they are" {})))
        (let [n (csession/container-name clutch project-name name)
              ;; by its own id, never by the name alone, which may be another's
              id (try (declared/own-container launch/call! {:clutch clutch} n "session" (str project-name "/" name))
                      (catch clojure.lang.ExceptionInfo e (when-not (:another (ex-data e)) (throw e))))
              r (if id (launch/call! ["docker" "rm" "-f" "-v" id] {:timeout-ms 60000}) {:exit 0})]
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

(defn- live-session?
  "Whether the registry names session `name` of `project`, on whatever runtime: its container and copies are
   then its own, whichever state dir records them."
  [project name]
  (boolean (some #(= [project name] [(:project-name %) (:session-name %)]) (vals (state/read-registry)))))

(defn- tracked-instance-ids []
  (->> (state/read-registry)
       vals
       (keep :instance-id)
       set))

(defn- down-not-gone?
  "Whether a worktree the instance records may still be there — its session is down, not gone. A
   graceful down and a host boot both clear the registry entry and leave the dir; only a dir whose
   worktrees are all known to be gone (`presence/gone?`), or that names none, is garbage. One whose
   record could not be read is kept, and said; so is one with no worktree to be seen of which it
   cannot be told whether it is gone, since a volume that never comes back would keep it for good."
  [id]
  (try (let [wts    (state/read-instance-worktrees id)
             untold (remove presence/gone? wts)]
         (when (and (seq untold) (not-any? fs/exists? wts))
           (core/log-step (str "warning: " id " kept — whether its worktree " (first untold) " is gone cannot be told: "
                               (fs/parent (first untold)) " is not there or cannot be read. Once that is back a reclaim "
                               "tells; if it never will be, remove " (state/instance-state-dir id)
                               " by hand, with the container and the database copies it records")))
         (boolean (seq untold)))
       (catch Exception e
         (core/log-step (str "warning: " id " kept — which worktrees it is for could not be read: " (ex-message e)))
         true)))

(defn- orphan-instance-dirs
  "State dirs under ~/.nido/state/ with no matching registry entry, whose recorded worktrees are
   all known to be gone. Excludes top-level files (the registry itself, legacy metadata)."
  []
  (let [root (state/state-dir)
        tracked (tracked-instance-ids)]
    (when (fs/exists? root)
      (->> (fs/list-dir root)
           (filter fs/directory?)
           (map #(vector (str (fs/file-name %)) (str %)))
           (remove (fn [[id _]] (or (contains? tracked id) (down-not-gone? id))))
           (sort-by first)))))

(defn- reclaim-dir!
  "Release and delete orphan state dir `path` of instance `id`: true where it went. Under the lock
   every verb of the session it records holds, and only where it is an orphan still: releasing the
   ones before it takes minutes, in which its session may have been brought up again, whose
   container and copies these then are — on this runtime or, `live-session?`, another. One whose session a verb is at work on is kept. Never throws."
  [id path]
  (try
    (let [{:keys [project-name name]} (try (io/read-edn (str (fs/path path "session.edn"))) (catch Exception _ nil))]
      (lifecycle/holding-session!
       (if (and project-name name) (state/session-key project-name name) id) :reclaim
       #(cond
          (not (fs/exists? path)) false
          (or (contains? (tracked-instance-ids) id) (and name (live-session? project-name name)) (down-not-gone? id))
          (do (core/log-step (str id " kept — its session is there again")) false)
          (release-orphan! path) (do (fs/delete-tree path) true)
          :else false)))
    (catch Exception e
      (core/log-step (str "warning: " path " kept — " (ex-message e)))
      false)))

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
    {:deleted (filterv (fn [[id path]] (reclaim-dir! id path)) doomed)}))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  reclaim!
  "List orphaned per-instance state dirs. With :force? true, delete
   them. An instance is orphaned iff its id is not present in any registry
   entry and every worktree it records is known to be gone."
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
                                :when (reclaim-dir! id path)]
                            (do (core/log-step (str "Deleted " id " (" path ")"))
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

(defn- deleted?
  "Whether directory `dir` is known to be gone (`presence/gone?`) — or lay in this clutch's home, which
   is there: all of a home lies on one volume, so what is missing from it was deleted, the directory
   it lay in with it, as a run's tree goes with the run's directory."
  [dir]
  (or (presence/gone? dir)
      (let [home (core/nido-home)]
        (and (presence/absent? dir) (fs/directory? home)
             (boolean (some #(fs/starts-with? dir %) [home (fs/canonicalize home)]))))))

(defn- dangling-workspaces
  "The workspaces `repo-dir`'s repo lists whose root directory is known to be gone (`deleted?`), by
   name — never `default`, and never one whose root jj does not report. One missing of which that
   cannot be told is said. Nil when jj will not list them."
  [repo-dir]
  (when-let [out (jj-out repo-dir "workspace" "list" "-T" "name ++ \"\\t\" ++ self.root() ++ \"\\n\"")]
    (let [missing (for [line (str/split-lines out)
                        :let [[ws-name root] (str/split line #"\t" 2)]
                        :when (and (not= "default" ws-name)
                                   (not (str/blank? root))
                                   (presence/absent? root))]
                    [ws-name (deleted? root)])
          untold  (map first (remove second missing))]
      (when (seq untold)
        (core/log-step (str "warning: " repo-dir " keeps the workspaces " (str/join ", " untold)
                            " — whether their directories are gone cannot be told, since what they lay in is not "
                            "there or cannot be read; jj workspace forget each that is gone for good")))
      (mapv first (filter second missing)))))

(defn- drop-dangling-worktrees!
  "Drop the git worktrees git dir `git-dir` registers whose directories are known to be gone
   (`deleted?`), each by its path: `git worktree prune` drops one whose volume is not mounted with them. Each is
   looked for again right before git is told, since git removes a directory made there again meanwhile; between that
   look and git's own a moment stays open. A locked one is git's to keep."
  [repo-dir git-dir]
  (let [git (fn [& args] (launch/sh! {:dir (str repo-dir) :timeout-ms vcs-ms} "git" "--git-dir" git-dir "worktree" args))
        r   (git "list" "--porcelain")]
    (when (zero? (long (:exit r)))
      (doseq [entry (str/split (str (:out r)) #"\n\n")
              :let  [path (second (re-find #"^worktree (.+)" entry))]
              :when (and path (re-find #"(?m)^prunable" entry) (deleted? path))]
        ;; without --force git would run a status there, which the guard refuses beside the credentials
        (git "remove" "--force" path)))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe [:sequential :string]]]}
  forget-dangling-workspaces!
  "Forget every workspace `repo-dir`'s repo still lists whose directory is gone, and answer
   their names — nil when jj will not list them or will not forget them.

   Every path that deletes a workspace's directory is meant to forget it first, and several do
   not: reclaim deletes a runtime checkout with the state directory it sits in, destroy skips the
   forget for a worktree already gone, a run directory goes with its round's tree in it, and an
   agent's scratchpad workspace has no owner in nido at all. Whatever deleted the directory, the
   registration is then state nothing reads and every jj operation in the repo carries — jj
   records each workspace's working copy in every operation it writes. A directory known
   to be gone (`deleted?`) is the whole test — one that cannot be looked for, its volume not
   mounted, is none — because `jj workspace add` makes the directory before it registers the name
   and every remover forgets before it deletes: no workspace in use is ever without one.

   Forgetting keeps the working-copy commit: an empty one goes with the name, a non-empty one
   stays as a visible head, so nothing written in a lost workspace is lost with it. A repo
   colocated with git backs each workspace with a git worktree that jj removes only while its
   directory exists, so every sweep drops registrations whose directories are gone — whether or
   not it forgot anything, so one a forget elsewhere left, or a drop that failed, goes at the
   next — against the git directory jj reports, since `repo-dir` may be a workspace of that repo
   with no `.git` of its own."
  [repo-dir]
  (when-let [names (dangling-workspaces repo-dir)]
    (when (or (empty? names) (apply jj-out repo-dir "workspace" "forget" names))
      (when-let [git-dir (some-> (jj-out repo-dir "git" "root") str/trim not-empty)]
        (drop-dangling-worktrees! repo-dir git-dir))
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
