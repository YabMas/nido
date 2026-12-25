(ns nido.platform.core
  "Paths under the current clutch's home, and the seam tests redirect. The home itself is
   platform-clutch's to resolve; this namespace builds paths under it."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.platform.clutch :as clutch]))

(defn ^{:malli/schema [:=> [:cat] :string]}
  nido-home
  "The current clutch's home directory, as platform-clutch resolves it — on a machine not yet
   adopted, today's: $NIDO_HOME, else ~/.nido."
  []
  (let [[tag v] (clutch/current)]
    (case tag :clutch (:home v) :legacy v :refused (throw (ex-info (:why v) (assoc v :refused :no-clutch))))))

(def ^:private source-mark
  "The file mark-source! writes into a copy of the checkout, naming the checkout it was copied from."
  ".nido-source")

(defn ^{:malli/schema [:=> [:cat :string :string] :nil]}
  mark-source!
  "Record, in `copy-dir` — a copy of the nido checkout, as a core release is — the checkout
   `from-dir` it was copied from: what nido-source-dir answers in a process that runs the copy."
  [copy-dir from-dir]
  (spit (str (fs/path copy-dir source-mark)) (str (fs/canonicalize from-dir) "\n"))
  nil)

(def ^:private running-tree
  "The real directory this process's nido was loaded from, or nil. Read as this namespace loads,
   with every link resolved, never at a later call: a service's classpath names a link an upgrade
   moves (`core/current`, `core/dashboard`), which later leads to another release than the one this
   process runs."
  (some-> (io/resource "nido/platform/core.clj")
          .toURI
          java.io.File.
          .getParentFile      ; platform/
          .getParentFile      ; nido/
          .getParentFile      ; src/
          .getParentFile      ; project root
          .getCanonicalPath))

(defn ^{:malli/schema [:=> [:cat] :string]}
  loaded-root
  "The directory this namespace was loaded from — <root>/src/nido/platform/core.clj → <root>. In
   a process that runs a release it is that release's copy, whatever release the link it was
   started by points at since: what a reading of the code a process runs takes (a hash of its src/,
   the resources it ships)."
  []
  (or running-tree
      (throw (ex-info "Could not resolve nido source dir from classpath" {}))))

(defn ^{:malli/schema [:=> [:cat] :string]}
  nido-source-dir
  "The nido checkout — the directory holding nido's bb.edn whose verbs, hooks and skills a process
   hands an agent or child: loaded-root, or, when that is a copy mark-source! marked (a core
   release), the checkout it records. Nido's live source, never a release's copy."
  []
  (let [root (loaded-root)
        mark (io/file root source-mark)]
    (or (when (.isFile mark) (not-empty (str/trim (slurp mark))))
        root)))

(defn- installed-release
  "The directory of the release the current clutch has installed — the one its `core/current` link
   points at, never the link — or nil where it has none."
  []
  (let [link (fs/path (nido-home) "core" "current")]
    (when (fs/directory? link) (str (fs/canonicalize link)))))

(defn- source-checkout
  "The source checkout of the jj workspace `dir` is, when it is one and that checkout holds a
   bb.edn; else nil."
  [dir]
  ;; A workspace's `.jj/repo` is a file naming the source's `.jj/repo`; the source's own is a dir.
  (let [pointer (fs/path dir ".jj" "repo")
        source  (when (fs/regular-file? pointer)
                  (some-> (fs/path (fs/parent pointer) (str/trim (slurp (str pointer))))
                          fs/canonicalize fs/parent fs/parent))]
    (when (and source (fs/exists? (fs/path source "bb.edn"))) (str source))))

(defn ^{:malli/schema [:=> [:cat [:? :string]] :string]}
  lasting-source-dir
  "The nido tree a process meant to outlive this one should run from, for a caller loaded from
   `dir` (default: the tree this process was loaded from): `dir` itself when it is a core release
   (`mark-source!`), so the process runs its starter's code; else the release the current clutch has
   installed; else the source checkout of the jj workspace `dir` is; else `dir`.

   A run's or session's worktree is destroyed when its work ends, and a process still loading from
   it then finds no source and no resources. The source checkout outlives it, but nothing keeps it
   current: a process run from a stale one shares the host with releases whose code it does not
   match."
  [& [dir]]
  (let [dir (if dir (str (fs/canonicalize dir)) running-tree)]
    (if (fs/regular-file? (fs/path dir source-mark))
      dir
      (or (installed-release) (source-checkout dir) dir))))

(defn ^{:malli/schema [:=> [:cat] :string]}
  nido-root
  "The nido home, as the single redirect seam. Production code reads it
   exactly like nido-home; tests with-redefs THIS var to point a whole run
   at a temp dir. It is deliberately distinct from nido-home: the session
   band addresses nido-home directly and is not redirected by it — the
   per-instance state directory and the canonical registry from nido-home, the
   legacy registries from $CODEX_HOME, locks from locks-dir, which asks
   platform-clutch for the home as nido-home does — so a test that redefines
   only this reads and acts on the sessions of the home its environment names.
   What keeps those
   from being a person's is `bb nido:test`, which runs every suite against a
   home of its own (tasks.nido-test). The core daemon is held apart even
   without it: nido.core.client never lets the daemon answer a process whose
   nido-root is not the home it serves, nor a request made inside a test."
  []
  (str (nido-home)))

(defn ^{:malli/schema [:=> [:cat [:or :string :keyword] :string] :string]}
  project-file
  "Path to a per-project definition file under the home's projects/<project>/.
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
  "Creates the current clutch's home skeleton, returning the home path."
  []
  (let [home (nido-home)]
    (doseq [d skeleton-dirs]
      (fs/create-dirs (str (fs/path home d))))
    (log-step (str "Ensured nido home at " home))
    home))

