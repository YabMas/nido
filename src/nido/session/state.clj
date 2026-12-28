(ns nido.session.state
  (:require
   [babashka.fs :as fs]
   [clojure.string]
   [nido.platform.core :as core]
   [nido.platform.heartbeat :as heartbeat]
   [nido.platform.io :as io]
   [nido.platform.process :as proc]
   [nido.platform.runtime :as runtime]))

;; ---------------------------------------------------------------------------
;; Path helpers — all session state lives under ~/.nido/state/<instance-id>/
;;
;; instance-id identifies a runtime — the core's Session, which every session of
;; a workstream is on. For the main checkout it equals the project name (e.g.
;; "brian"); otherwise it is `keyed-id` of the key the runtime was started under
;; (e.g. "brian--ws-20261019-412858"). A session's container keeps its own state
;; under its session key (`session-key`). Config (session.edn) stays shared per
;; project.
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :project/id :string] :string]}
  keyed-id
  "A runtime's instance id, or a session's own key, spelled as `nido.platform.core/keyed-id` does."
  [project-name key]
  (core/keyed-id project-name key))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  file-safe
  "`id` spelled in `[A-Za-z0-9.-]` alone — a lock file's or a jj workspace's name — with every
   other byte, `_` included, written `_XX` in hex. The one spelling of a name built from a runtime
   key or an id derived from one: `_` begins only an escape, so distinct ids never share a name,
   and a name a consumer folds to `[A-Za-z0-9._-]` is left as it is."
  [id]
  (apply str (map (fn [b]
                    (let [c (char (bit-and b 0xff))]
                      (if (re-matches #"[A-Za-z0-9.-]" (str c))
                        c
                        (format "_%02X" (bit-and b 0xff)))))
                  (.getBytes (str id) "UTF-8"))))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :string]}
  session-key
  "The key of one session, whatever runtime it is on: what its links are kept under."
  [project-name session-name]
  (keyed-id project-name session-name))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :Path]}
  session-profile-path
  "Where the profile the session `session-name` was brought up with is kept:
   ~/.nido/profiles/<session-key>.edn. Keyed by the session, not the runtime it is on —
   sessions sharing a runtime each created their own working copy — and outside the state
   directory, which reclaim removes."
  [project-name session-name]
  (str (fs/path (core/nido-home) "profiles" (str (session-key project-name session-name) ".edn"))))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  state-dir
  "Root state directory: ~/.nido/state/"
  []
  (str (fs/path (core/nido-home) "state")))

(defn ^{:malli/schema [:=> [:cat :session/instance-id] :Path]}
  instance-state-dir
  "Per-instance state directory: ~/.nido/state/<instance-id>/"
  [instance-id]
  (str (fs/path (state-dir) instance-id)))

(defn ^{:malli/schema [:=> [:cat :session/instance-id] :Path]}
  session-state-file
  "Session state file: ~/.nido/state/<instance-id>/session.edn"
  [instance-id]
  (str (fs/path (instance-state-dir instance-id) "session.edn")))

(defn ^{:malli/schema [:=> [:cat :session/instance-id] :Path]}
  log-dir
  "Log directory: ~/.nido/state/<instance-id>/logs/"
  [instance-id]
  (str (fs/path (instance-state-dir instance-id) "logs")))

;; ---------------------------------------------------------------------------
;; Session-home — human-readable per-session dir users cd into.
;; ~/.nido/sessions/<project>/<session>/ holds .mcp.json, CLAUDE.md, AGENTS.md,
;; and a `worktree` symlink. Distinct from instance-state-dir (opaque hash,
;; owned by nido). Same session is reachable via both paths until the migration
;; off instance-state-dir is complete.
;; ---------------------------------------------------------------------------

(defn- leaf-instance-id
  "The instance id a session's runtime had before runtimes were keyed by session: `<project>--`
   and the leaf of its worktree path, which is the last segment of its name — `feat/x` was
   `<project>--x`. The one spelling of that key, for every reader of state written under it."
  [project-name session-name]
  (str project-name "--" (fs/file-name (fs/path session-name))))

(defn ^{:malli/schema [:=> [:cat :project/id :string] [:maybe :any]]}
  read-session-profile
  "The profile the session `session-name` was brought up with, or nil. A session brought up
   before profiles were kept by session has its profile in the state directory of the runtime it
   had to itself, keyed by its worktree's leaf (`leaf-instance-id`); the first read copies it to
   the session's own `session-profile-path`, so it outlives that runtime's directory, which
   reclaim removes once the session has moved off it."
  [project-name session-name]
  (let [own (session-profile-path project-name session-name)]
    (if (fs/exists? own)
      (io/read-edn own)
      (let [legacy (str (fs/path (instance-state-dir (leaf-instance-id project-name session-name))
                                 "profile.edn"))]
        (when (fs/exists? legacy)
          (let [profile (io/read-edn legacy)]
            (io/write-edn! own profile)
            profile))))))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  sessions-root
  "~/.nido/sessions/"
  []
  (str (fs/path (core/nido-home) "sessions")))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :Path]}
  session-home-dir
  "~/.nido/sessions/<project>/<session>/"
  [project-name session-name]
  (str (fs/path (sessions-root) project-name session-name)))

;; ---------------------------------------------------------------------------
;; Session record
;; ---------------------------------------------------------------------------

(defn- worktree-record-file [instance-id]
  (str (fs/path (instance-state-dir instance-id) "worktree.edn")))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:map-of :string [:maybe :string]]]}
  members
  "The worktrees on runtime record `session`, each mapped to its session's name — the one reading
   of a runtime's membership, so a change to it starts from this and never from the stored field. A
   runtime recorded before it had members has one: the session that started it; no record has none."
  [session]
  (cond
    (nil? session)      {}
    (:members session)  (:members session)
    :else               {(str (:project-dir session)) (:name session)}))

(defn- recorded-worktrees
  "The worktrees the instance's worktree record names: its :worktrees, and the single :worktree of
   one written before it held several. Throws where the record is there and could not be read."
  [instance-id]
  (let [{:keys [worktree worktrees]} (io/read-edn (worktree-record-file instance-id))]
    (concat worktrees [worktree])))

(defn- record-worktrees!
  "Add the worktrees of `data`'s members to the instance's worktree record. Never its
   :project-dir as such: a runtime's own checkout is deleted when the runtime stops. One already
   recorded stays when its member leaves — that session is down too, and its database is here.
   Called under the session record's file lock, since it reads what it writes."
  [instance-id data]
  (let [prior (try (doall (recorded-worktrees instance-id)) (catch Exception _ nil))]
    (when-let [wts (seq (remove clojure.string/blank? (concat (filter string? prior) (keys (members data)))))]
      (io/write-edn! (worktree-record-file instance-id) {:worktrees (vec (sort (distinct wts)))}))))

(defn ^{:malli/schema [:=> [:cat :session/instance-id :map] :any]}
  write-session!
  "Persist an instance's record, and its members' worktrees in a record of their own that
   outlives it."
  [instance-id data]
  ;; Under the record's file lock, so two processes' writings of the worktree record, each of which
  ;; adds to what it reads, do not lose one another's.
  (let [path (session-state-file instance-id)]
    (io/with-file-lock (io/lock-path-for path)
      #(do (record-worktrees! instance-id data)
           (io/write-edn! path data)))))

;; ---------------------------------------------------------------------------
;; Registry — global session index at ~/.nido/state/sessions.edn
;; ---------------------------------------------------------------------------

(def ^:private registry-file-path
  (delay (str (fs/path (state-dir) "sessions.edn"))))

(defn- legacy-registry-paths []
  (let [codex-home (or (System/getenv "CODEX_HOME")
                       (str (System/getProperty "user.home") "/.codex"))]
    [(str (fs/path codex-home "nido" "sessions.edn"))
     (str (fs/path codex-home "agent-cockpit" "sessions.edn"))]))

(defn- read-legacy-registry
  "The legacy registries merged in path order. Read separately from the
   canonical one because every mutation has to re-merge them UNDER the
   canonical value it was handed — see read-registry."
  []
  (reduce (fn [acc path] (merge acc (or (io/read-edn path) {})))
          {}
          (legacy-registry-paths)))

(defn ^{:malli/schema [:=> [:cat] :map]}
  read-registry []
  (merge (read-legacy-registry)
         (or (io/read-edn @registry-file-path) {})))

(defn ^{:malli/schema [:=> [:cat [:maybe :RegistryEntry]] [:maybe [:enum :serving :booting :lite]]]}
  entry-phase
  "Which kind of registry entry `entry` is — the one reading of that every reader makes:
   :serving for a session whose container `up` brought up (it names its container); :booting for a
   boot placeholder, which names the bring-up still starting the session — its verb container
   (:boot-verb), or outside nido's runtime its pid — and no container; :lite for an entry naming an
   instance and neither, a session provisioned without services. nil for no entry, or one naming
   no instance."
  [entry]
  (cond
    (or (:container entry) (pos-int? (:app-port entry)) (pos-int? (:nrepl-port entry))) :serving
    (or (string? (:boot-verb entry)) (pos-int? (:boot-pid entry)))                     :booting
    (:instance-id entry)                                                               :lite))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  boot-live?
  "Whether the background bring-up a boot placeholder names still runs: its verb container, read
   off the home volume from whichever container asks (`nido.platform.runtime/verb-running?`), or
   outside nido's runtime its pid."
  [entry]
  (boolean (cond (string? (:boot-verb entry)) (runtime/verb-running? (:boot-verb entry))
                 (pos-int? (:boot-pid entry)) (proc/process-alive? (:boot-pid entry)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  container-alive?
  "Whether the container registry entry `entry` names runs now, as every container of the clutch
   can read it without the runtime: its heartbeat in the session's state directory is fresh."
  [{:keys [project-name session-name]}]
  (boolean
   (when (and project-name session-name)
     (when-let [beat (try (heartbeat/last-beat (instance-state-dir (session-key project-name session-name)))
                          (catch java.io.IOException _ nil))]
       (< (- (System/currentTimeMillis) beat) heartbeat/span-ms)))))

(def ^:private boot-began
  "The instant this host boot began, read once: a process outlives no boot. Nil when unreadable."
  (delay (some-> (proc/host-boot) :began-at java.time.Instant/parse)))

(def ^:private boot-id
  "The kernel's id of this host boot, read once. Nil when unreadable."
  (delay (:id (proc/host-boot))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  registered-before-boot?
  "Whether registry entry `s` was registered before this host boot began: by the boot's id where the
   entry names the one it was registered in (:host-boot), since the instant a boot began moves with a
   clock set forward after a sleep; by that instant otherwise. False when neither can be read."
  [s]
  (boolean
   (if (and (:host-boot s) @boot-id)
     (not= (:host-boot s) @boot-id)
     (when-let [began @boot-began]
       (when-let [at (try (java.time.Instant/parse (str (:created-at s))) (catch Exception _ nil))]
         (.isBefore ^java.time.Instant at began))))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  session-live?
  "Is the session this registry entry records up RIGHT NOW? THE predicate for whether a session
   is up, which every reader of it asks.

   A session that recorded an app/nREPL port is up while one answers: probed rather than trusted,
   since the registry is only cleaned on a graceful `down!` (lifecycle/down! →
   state/remove-from-registry!), so a reboot, a JVM crash or a `kill` leaves an entry with its
   port numbers intact indefinitely. A `:lite` session (`:services []`) records no port and is in
   use without one, so it is up while its entry stands and was registered in this host boot — a
   reboot stops it without a word to the registry, and with no port to probe nothing else would
   say so; one with no readable registration time is taken as standing. Nil, or a map naming no
   instance, is a
   session that is down. A boot placeholder is a session whose services a background boot is
   still starting: not up, whether or not that boot still runs. Which of these an entry is, is
   `entry-phase`'s.

   `:repl-pid` is not a signal: PIDs are recycled, so a months-old entry whose PID was
   reused would read as live forever."
  [s]
  (case (entry-phase s)
    :serving (boolean (if (:container s)
                        (container-alive? s)
                        (or (and (pos-int? (:app-port s))   (proc/tcp-open? (:app-port s)))
                            (and (pos-int? (:nrepl-port s)) (proc/tcp-open? (:nrepl-port s))))))
    :lite    (not (registered-before-boot? s))
    false))

(defn ^{:malli/schema [:=> [:cat :any [:maybe :map]] [:maybe :map]]}
  member
  "What the core records of the session registry entry `e` under `worktree` is of, as a member of its
   runtime's Session: nil for one still coming up, one from before this host boot, and an entry
   naming no project, runtime or session."
  [worktree e]
  (let [phase (entry-phase e)]
    (when (and (#{:serving :lite} phase) (:project-name e) (:instance-id e)
               (not (clojure.string/blank? (str (:session-name e))))
               (not (registered-before-boot? e)))
      (cond-> {:worktree (str worktree) :lite? (= :lite phase)}
        (:runtime-key e)           (assoc :runtime-key (str (:runtime-key e)))
        (pos-int? (:app-port e))   (assoc :app-port (:app-port e))
        (pos-int? (:nrepl-port e)) (assoc :nrepl-port (:nrepl-port e))
        (:url e)                   (assoc :url (str (:url e)))
        (:created-at e)            (assoc :registered-at (str (:created-at e)))))))

(defn- update-registry!
  "Apply `f` to the merged registry and write the result to the canonical file,
   as one locked operation.

   Every session verb in nido mutates this one file — up, down, destroy,
   reclaim, the daemon adopting an orphan — so it is the single most contended
   piece of state here, and the read has to happen inside the lock rather than
   in the caller. remove-many-from-registry! already documents this race and
   could only shrink the window from N writes to 1; the lock is what closes it."
  [f]
  (io/update-edn! @registry-file-path
                  (fn [canonical]
                    (f (merge (read-legacy-registry) (or canonical {}))))))

(defn ^{:malli/schema [:=> [:cat :Path :map] :any]}
  upsert-registry! [project-dir entry]
  (update-registry! #(assoc % project-dir entry)))

(defn- prune-legacy-registry!
  "Drop `k` from any legacy registry that still carries it. read-registry merges
   those files UNDER the canonical one but every mutation only rewrites the
   canonical one — so without this, removing a legacy-only key is a no-op: the
   next read merges it back in and the entry is immortal."
  [k]
  (doseq [path (legacy-registry-paths)]
    (when-let [m (io/read-edn path)]
      (when (contains? m k)
        (io/write-edn! path (dissoc m k))))))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  remove-from-registry! [project-dir]
  (prune-legacy-registry! project-dir)
  (update-registry! #(dissoc % project-dir)))

(defn ^{:malli/schema [:=> [:cat [:vector :any]] :any]}
  remove-many-from-registry!
  "Remove several keys in ONE canonical write, still pruning each from the
   legacy registries.

   The lost update this was written against — a concurrent upsert-registry!
   landing between one key's read and its write, losing a just-registered
   session, which then reads as dead and becomes reclaimable — is now excluded
   by the lock rather than merely narrowed by it. N locked updates would be
   correct too; one write is kept because removing a set of sessions is one
   decision, and a reader never catches it half-done."
  [ks]
  (when (seq ks)
    (doseq [k ks] (prune-legacy-registry! k))
    (update-registry! #(apply dissoc % ks))))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  casualties-dir
  "Where the record of sessions that died with the host is kept: ~/.nido/casualties/ — under the
   nido home, never under the per-instance state root, so reclaiming an instance cannot delete
   it."
  []
  (str (fs/path (core/nido-home) "casualties")))


(defn ^{:malli/schema [:=> [:cat :session/instance-id] [:vector :Path]]}
  read-instance-worktrees
  "Every worktree an instance's state dir records a session of: those in its worktree record —
   the single :worktree of one written before it held several, too — and its session record's
   members'. Empty when it records none. The worktree record is written with the session record
   and left when that is deleted, so a down session's state dir still says whose it is. Throws where
   either is there and could not be read: it may name one."
  [instance-id]
  (into [] (comp (filter string?) (remove clojure.string/blank?) (distinct))
        (concat (recorded-worktrees instance-id)
                (keys (members (io/read-edn (session-state-file instance-id)))))))
