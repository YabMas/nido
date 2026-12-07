(ns nido.session.snapshot
  "A copy of a project's main for an agent that reads a project's code and must not change it,
   owned by whoever asked for it: main's files alone, with no repository behind them.

   HIDES how main's files are read out of the project's repository — jj or plain git — where the
   copy is kept, that its files are written read-only, and that it is pinned to the commit main
   named when it was made. Nothing in it is a repository, a workspace of one or a link into one:
   main's tree is read out of the repository's git store as an archive (`git archive`), which
   carries no repository metadata and writes each symlink as the link it is, never as the file it
   points at — read through a throwaway repository borrowing the store's objects, whose attributes
   override the tree's, so no path is left out and no byte rewritten; a link that leads out of the copy — absolute, climbing above it, or resolving
   outside it — is deleted before the copy is answered. So nothing done in it, and nothing read
   through it, reaches the project's repository, its checkout or any session's worktree. Its owner
   releases it, which deletes it.

   Kept under nido's home, at snapshots/<project>/<owner>/: `tree/`, the copy, and `commit`, the
   commit it was made from, written only once the tree is whole — so a copy whose making was cut
   off is made again rather than answered."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.platform.core :as core]
            [nido.platform.jj :as jj]
            [nido.platform.launch :as launch]
            [nido.platform.project :as project]))

(defn- dir-of [project owner]
  (fs/path (core/nido-root) "snapshots" (str project) (str owner)))

(def ^:private read-ms 120000)

(def ^:private copy-ms
  "The deadline of a step over the whole tree: its archive, its unpacking, a chmod over it."
  14400000)

(defn- sh
  "Run `argv` in `dir` under `timeout-ms` (`read-ms` when not given), answering {:exit :out :err};
   never throws on a non-zero exit."
  ([dir argv] (sh dir argv read-ms))
  ([dir argv timeout-ms]
   (launch/sh! {:dir (str dir) :timeout-ms timeout-ms} argv)))

(defn- git-dir
  "The git store behind the checkout at `dir`, whatever its layout (`project/stores`): the one it
   shares with every other checkout of the repository."
  [dir]
  (first (project/stores dir)))

(defn- main-commit
  "The commit the repository at `dir` names main, or nil when it names none."
  [dir]
  (let [r (if (jj/repo? dir)
            (sh dir ["jj" "--ignore-working-copy" "log" "--no-graph" "-r" "main" "-T" "commit_id"])
            (sh dir ["git" "rev-parse" "--verify" "--quiet" "main^{commit}"]))]
    (when (zero? (:exit r)) (not-empty (str/trim (:out r))))))

(defn- writable! [path]
  (when (fs/exists? path)
    (sh (str (fs/parent path)) ["chmod" "-R" "u+w" (str path)] copy-ms)))

(defn- delete! [path]
  (writable! path)
  (fs/delete-tree path))

(defn- within?
  "Whether `path` is `root` or lies under it, compared name by name — so a sibling whose name only
   begins with root's (`tree-extra` beside `tree`) is outside it."
  [root path]
  (.startsWith ^java.nio.file.Path (fs/path path) ^java.nio.file.Path (fs/path root)))

(defn- escaping-links!
  "Delete every symlink in `tree` that leads out of it — read from its own text, absolute or
   climbing above the tree, or, where it resolves, resolving outside — so the copy leads nowhere
   but into itself. The walk follows no link, so it never leaves the tree either. Answers the
   paths, relative to the tree, of the links it deleted."
  [tree]
  (let [root  (fs/normalize (fs/absolutize tree))
        real  (fs/real-path root)
        links (volatile! [])]
    (fs/walk-file-tree root {:visit-file (fn [path _]
                                           (when (fs/sym-link? path) (vswap! links conj path))
                                           :continue)})
    (vec (for [link @links
               :let [lexical  (fs/normalize (fs/path (fs/parent link) (str (fs/read-link link))))
                     resolved (try (fs/real-path link) (catch Exception _ nil))]
               :when (or (not (within? root lexical))
                         (and resolved (not (within? real resolved))))]
           (do (fs/delete link) (str (fs/relativize root link)))))))

(def ^:private as-committed
  "The attributes the archive is read under, over whatever the tree's own .gitattributes say: no
   path left out (export-ignore), no placeholder filled in (export-subst), and no conversion of a
   file's bytes on the way out (text, ident, filter, working-tree-encoding) — so the copy holds
   main's tree exactly as it was committed."
  "* -export-ignore -export-subst -text -ident -filter -working-tree-encoding\n")

(defn- shadow!
  "Make `shadow`, an empty bare repository that reads its objects from `store` — the project's git
   store, borrowed and never written — and whose own info/attributes, which outrank every
   .gitattributes a tree holds, are `as-committed`. The archive is read through it, so nothing is
   written into the project's repository to make it faithful. Answers what git answered."
  [shadow store]
  (let [r (sh (str (fs/parent shadow)) ["git" "init" "-q" "--bare" shadow])]
    (when (zero? (:exit r))
      (spit (str (fs/path shadow "objects" "info" "alternates"))
            (str (fs/path (str store) "objects") "\n"))
      (fs/create-dirs (fs/path shadow "info"))
      (spit (str (fs/path shadow "info" "attributes")) as-committed))
    r))

(defn ^{:malli/schema [:=> [:cat :string :string]
                       [:or [:map [:dir :string] [:commit :string]]
                        [:map [:refused [:= :no-main]] [:why :string]]]]}
  checkout!
  "A read-only copy of `project`'s main for `owner`, made once and answered again while it stands:
   `{:dir :commit}`, or `{:refused :no-main :why}` when the project has no main."
  [project owner]
  (let [base   (dir-of project owner)
        tree   (fs/path base "tree")
        pinned (fs/path base "commit")]
    (if (and (fs/exists? pinned) (fs/directory? tree))
      {:dir (str tree) :commit (str/trim (slurp (str pinned)))}
      (let [repo   (get-in (project/list-projects) [(str project) :directory])
            commit (when (and repo (fs/directory? repo)) (main-commit repo))]
        (if-not commit
          {:refused :no-main
           :why     (str project (if repo " has no main to read" " has no checkout nido knows"))}
          (do
            (when (fs/exists? base) (delete! base))
            (fs/create-dirs tree)
            (let [archive (str (fs/path base "main.tar"))
                  shadow  (str (fs/path base "shadow.git"))
                  r0      (shadow! shadow (git-dir repo))
                  r1      (if (zero? (:exit r0))
                            (sh base ["git" "--git-dir" shadow "archive" "--format=tar" "-o" archive commit] copy-ms)
                            r0)
                  r2      (when (zero? (:exit r1)) (sh tree ["tar" "-xf" archive] copy-ms))]
              (fs/delete-if-exists archive)
              (when (fs/exists? shadow) (fs/delete-tree shadow))
              (when-not (and r2 (zero? (:exit r2)))
                (delete! base)
                (throw (ex-info (str "Could not copy " project "'s main: "
                                     (str/trim (str (:err r1) (:err r2))))
                                {:project project :commit commit})))
              (escaping-links! tree)
              (sh base ["chmod" "-R" "a-w" (str tree)] copy-ms)
              (spit (str pinned) commit)
              {:dir (str tree) :commit commit})))))))

(defn ^{:malli/schema [:=> [:cat :string :string] :any]}
  release!
  "Delete `owner`'s copy of `project`'s main, when there is one."
  [project owner]
  (let [base (dir-of project owner)]
    (when (fs/exists? base) (delete! base))
    nil))
