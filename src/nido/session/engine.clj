(ns nido.session.engine
  "A project's session configuration and the registry's reading of where a session runs: the
   project's session.edn, the instance id and runtime key a worktree's session is on, and the
   profile a session was made with. Bringing a session's services up and down is
   `nido.session.container`'s, in nido's runtime."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.launch :as launch]
   [nido.session.state :as state]))

(defn- git-common-project-root [project-dir]
  (let [result (launch/sh! {:timeout-ms 120000}
                      "git" "-C" project-dir "rev-parse" "--git-common-dir")]
    (when (zero? (:exit result))
      ;; --git-common-dir returns a relative path when discovery walks up
      ;; the tree (e.g. when a jj workspace lives below a colocated repo);
      ;; canonicalize against project-dir so callers always get an absolute
      ;; source root.
      (some-> (:out result)
              str/trim
              (->> (fs/path project-dir))
              fs/canonicalize
              fs/parent
              str))))

(defn- jj-source-root
  "When `project-dir` is a jj workspace (no `.git`, just `.jj/`), its
   `.jj/repo` is a small text file containing a relative path to the
   source's `.jj/repo/` directory. Resolve that pointer and return the
   source dir (parent of the source's `.jj/`)."
  [project-dir]
  (let [pointer (fs/path project-dir ".jj" "repo")]
    (when (fs/regular-file? pointer)
      (let [rel (str/trim (slurp (str pointer)))
            target (fs/canonicalize (fs/path (fs/parent pointer) rel))]
        (some-> target fs/parent fs/parent str)))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :Path]]}
  source-project-root
  "Resolve the source project root for a worktree at `project-dir`. jj
   workspaces (no `.git`, just a `.jj/repo` pointer file) take precedence
   so we don't accidentally walk up past the workspace via git's discovery
   behavior. Falls back to `git rev-parse --git-common-dir` for plain git
   worktrees."
  [project-dir]
  (or (jj-source-root project-dir)
      (git-common-project-root project-dir)))

;; ---------------------------------------------------------------------------
;; A project's session configuration
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :project/id] :Path]}
  session-edn-path [project-name]
  (str (fs/path (core/nido-home) "projects" project-name "session.edn")))

(defn ^{:malli/schema [:=> [:cat :project/id] [:maybe :map]]}
  read-session-edn
  "Soft read: the project's session.edn, or nil when it has no session.edn.
   For read-only callers that can still answer from defaults — a project can be
   registered in projects.edn but never configured, and enumerating it must not
   throw. Use `load-session-edn` wherever the config is genuinely required
   (anything that boots or mutates a session)."
  [project-name]
  (let [path (session-edn-path project-name)]
    (when (fs/exists? path)
      (io/read-edn path))))

(defn ^{:malli/schema [:=> [:cat :project/id] :map]}
  load-session-edn [project-name]
  (let [path (session-edn-path project-name)]
    (when-not (fs/exists? path)
      (throw (ex-info (str "No session.edn found for project '" project-name "'")
                      {:path path
                       :hint "Create a session.edn in ~/.nido/projects/<name>/session.edn"})))
    (io/read-edn path)))

(defn ^{:malli/schema [:=> [:cat :Path] :project/id]}
  resolve-project-name
  "Resolve a project-dir to its registered project name, falling back to the
   leaf path component."
  [project-dir]
  (let [projects (config/read-projects)]
    (or (some (fn [[name entry]]
                (when (= (str (fs/normalize (fs/path (:directory entry))))
                         (str (fs/normalize (fs/path project-dir))))
                  name))
              projects)
        (some (fn [[name entry]]
                (let [src-root (source-project-root project-dir)
                      reg-dir (str (fs/normalize (fs/path (:directory entry))))]
                  (when (and src-root
                             (= (str (fs/normalize (fs/path src-root)))
                                reg-dir))
                    name)))
              projects)
        (str (fs/file-name (fs/path project-dir))))))

(defn- main-checkout?
  "True when project-dir is the registered project's canonical directory
   (i.e. not a worktree)."
  [project-dir project-name]
  (let [projects (config/read-projects)
        reg-dir (some-> (get projects project-name) :directory)]
    (and reg-dir
         (= (str (fs/normalize (fs/path project-dir)))
            (str (fs/normalize (fs/path reg-dir)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :session/instance-id]}
  instance-id-for-key
  "The instance id of `project-name`'s runtime keyed by `runtime-key`: `<project>--<key>`, spelled by
   `state/keyed-id`, which keeps distinct keys distinct. The key is the caller's, taken
   whole — nothing here derives one from a path."
  [project-name runtime-key]
  (state/keyed-id project-name runtime-key))

(defn- registry-entry
  "The registry's entry for the session whose worktree is `project-dir`, or nil."
  [project-dir]
  (let [registry (state/read-registry)]
    (or (get registry (str project-dir))
        (get registry (str (fs/normalize (fs/path project-dir)))))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :session/instance-id]]}
  resolve-instance-id
  "The instance id of the runtime the session in `project-dir` is on: the one the registry
   recorded when it came up, else the project name for the project's own checkout, else nil — a
   worktree with no session up has no runtime, and none is guessed from its path."
  [project-dir]
  (or (:instance-id (registry-entry project-dir))
      (let [project-name (resolve-project-name project-dir)]
        (when (main-checkout? project-dir project-name)
          project-name))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :string]]}
  runtime-key-of
  "The runtime key the session in `project-dir` came up under, or nil when none is up there."
  [project-dir]
  (:runtime-key (registry-entry project-dir)))

(defn ^{:malli/schema [:=> [:cat :Path :project/id [:maybe :string]] :session/instance-id]}
  runtime-instance-id
  "The instance id a session in `project-dir` comes up on for `runtime-key`: the project name for
   the project's own checkout, else the key's. Throws when a worktree is given no key."
  [project-dir project-name runtime-key]
  (cond
    (main-checkout? project-dir project-name) project-name
    runtime-key (instance-id-for-key project-name runtime-key)
    :else (throw (ex-info (str "No runtime key for " project-dir)
                          {:reason :no-runtime-key :project-dir project-dir}))))

;; ---------------------------------------------------------------------------
;; Profile persistence — written at session-up so cleanup can read the
;; resolved profile without re-resolving from config (robust against
;; registry edits between up and destroy).
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :project/id :string :any] :any]}
  write-profile-for-session!
  "Persist the resolved profile the session `session-name` was brought up with, under its own key
   rather than the runtime it is on, so cleanup paths can read it back without re-resolving —
   while it is down too."
  [project-name session-name profile]
  (io/write-edn! (state/session-profile-path project-name session-name) profile))

(defn ^{:malli/schema [:=> [:cat :project/id :string] [:maybe :any]]}
  read-profile-for-session
  "Return the resolved profile the session `session-name` was brought up with. nil if absent
   (e.g. legacy sessions predating this feature)."
  [project-name session-name]
  (state/read-session-profile project-name session-name))
