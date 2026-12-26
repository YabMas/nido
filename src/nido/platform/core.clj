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

(def ^:private running-tree
  "The real directory this process's nido was loaded from, or nil. Read as this namespace loads,
   with every link resolved, never at a later call: a classpath may name a link that
   is moved later, and then leads to another copy than the one this process runs."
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
   hands an agent or child: loaded-root, the source the process runs (in nido's runtime, the
   release image's /opt/nido/src)."
  []
  (loaded-root))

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

(defn ^{:malli/schema [:=> [:cat [:or :string :keyword] :string] :string]}
  keyed-id
  "`<project>--<key>`, a `/` in `key` written `~` so the id is one path segment. The one spelling
   of a key-derived id: a runtime's instance id, and a session's own key, which its state directory
   is named by. A `%` or `~` already in `key` is written `%25` or `%7E` first, so two keys never
   spell one id — `a/b` and `a~b` are two runtimes — while a key holding neither, as every session
   name does, is spelled as before."
  [project-name key]
  (str project-name "--"
       (-> (str key) (str/replace "%" "%25") (str/replace "~" "%7E") (str/replace "/" "~"))))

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

