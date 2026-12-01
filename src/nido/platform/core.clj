(ns nido.platform.core
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn ^{:malli/schema [:=> [:cat] :string]}
  nido-home
  "Returns the nido home directory. Defaults to ~/.nido, overridable via $NIDO_HOME."
  []
  (or (System/getenv "NIDO_HOME")
      (str (fs/path (System/getProperty "user.home") ".nido"))))

(defn ^{:malli/schema [:=> [:cat] :string]}
  nido-source-dir
  "The directory containing nido's bb.edn — i.e. the nido project root.
   Derived at runtime from where this namespace was loaded so the value is
   correct regardless of the caller's cwd. Resolves
   <root>/src/nido/platform/core.clj → <root>."
  []
  (let [url (io/resource "nido/platform/core.clj")]
    (when-not url
      (throw (ex-info "Could not resolve nido source dir from classpath" {})))
    (-> url
        .toURI
        java.io.File.
        .getParentFile      ; platform/
        .getParentFile      ; nido/
        .getParentFile      ; src/
        .getParentFile      ; project root
        .getAbsolutePath)))

(defn ^{:malli/schema [:=> [:cat [:? :string]] :string]}
  lasting-source-dir
  "The nido tree a process meant to outlive this one should run from: the source checkout of the
   jj workspace `dir` (default `nido-source-dir`) is, when it is one and that checkout holds a
   bb.edn, else `dir` itself. A run's or session's worktree is destroyed when its work ends, and a
   process still loading from it then finds no source and no resources — a session's front, which
   reads the admission cost table at every on-demand start, refused every one as unmeasured."
  [& [dir]]
  ;; A workspace's `.jj/repo` is a file naming the source's `.jj/repo`; the source's own is a dir.
  (let [dir     (or dir (nido-source-dir))
        pointer (fs/path dir ".jj" "repo")
        source  (when (fs/regular-file? pointer)
                  (some-> (fs/path (fs/parent pointer) (str/trim (slurp (str pointer))))
                          fs/canonicalize fs/parent fs/parent))]
    (if (and source (fs/exists? (fs/path source "bb.edn")))
      (str source)
      (str dir))))

(defn ^{:malli/schema [:=> [:cat] :string]}
  nido-root
  "The nido home, as the single redirect seam. Production code reads it
   exactly like nido-home; tests with-redefs THIS var to point a whole run
   at a temp dir. It is deliberately distinct from nido-home: the session
   band addresses nido-home directly and is not redirected by it, so a test
   that redefines only this still sees nido-home's sessions. What keeps those
   from being a person's is `bb nido:test`, which runs every suite against a
   home of its own (tasks.nido-test). The core daemon is held apart even
   without it: nido.core.client never lets the daemon answer a process whose
   nido-root is not the home it serves, nor a request made inside a test."
  []
  (str (nido-home)))

(defn ^{:malli/schema [:=> [:cat [:or :string :keyword] :string] :string]}
  project-file
  "Path to a per-project definition file under ~/.nido/projects/<project>/.
   Every band addresses that directory -- notion-views.edn, github.edn,
   session-profiles.edn -- so the shape belongs here rather than being
   rebuilt at each call site."
  [project filename]
  (str (fs/path (nido-root) "projects" (name project) filename)))

(def ^:private log-lock (Object.))

(defn ^{:malli/schema [:=> [:cat :string] :nil]}
  log-step
  "Print a single nido status line. Synchronised so concurrent step-run
   futures can't interleave their messages — without the lock, parallel
   `println` calls corrupt each other (\"[nido] step-run a starting[nido] step-run b starting\")."
  [message]
  (locking log-lock
    (println (str "[nido] " message))
    (flush)))

(defn ^{:malli/schema [:=> [:cat] :string]}
  now-iso []
  (str (java.time.Instant/now)))

(def skeleton-dirs
  ["definitions" "definitions/rules" "definitions/commands"
   "definitions/skills" "definitions/agents"
   "projects" "state"])

(defn ^{:malli/schema [:=> [:cat] :string]}
  ensure-nido-home!
  "Creates the ~/.nido/ skeleton directory structure."
  []
  (let [home (nido-home)]
    (doseq [d skeleton-dirs]
      (fs/create-dirs (str (fs/path home d))))
    (log-step (str "Ensured nido home at " home))
    home))

