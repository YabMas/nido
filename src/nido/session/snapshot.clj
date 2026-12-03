(ns nido.session.snapshot
  "A copy of a project's main for an agent that reads a project's code and must not change it,
   owned by whoever asked for it: main's files alone, with no repository behind them.

   HIDES how main's files are read out of the project's repository — jj or plain git — where the
   copy is kept, that its files are written read-only, and that it is pinned to the commit main
   named when it was made. Nothing in it is a repository, a workspace of one or a link into one:
   main's tree is read out of the repository's git store as an archive (`git archive`), which
   carries no repository metadata and writes each symlink as the link it is, never as the file it
   points at; a link that leads out of the copy — absolute, climbing above it, or resolving
   outside it — is deleted before the copy is answered. So nothing done in it, and nothing read
   through it, reaches the project's repository, its checkout or any session's worktree. Its owner
   releases it, which deletes it.

   Kept under nido's home, at snapshots/<project>/<owner>/: `tree/`, the copy, and `commit`, the
   commit it was made from, written only once the tree is whole — so a copy whose making was cut
   off is made again rather than answered."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [nido.platform.core :as core]
            [nido.platform.project :as project]))

(defn- dir-of [project owner]
  (fs/path (core/nido-root) "snapshots" (str project) (str owner)))

(defn- sh
  "Run `argv` in `dir`, answering {:exit :out :err}; never throws on a non-zero exit."
  [dir argv]
  (apply process/shell {:dir (str dir) :out :string :err :string :continue true} argv))

(defn- git-dir
  "The git store behind the repository at `dir`: a jj repository's backing store (colocated or
   not), else the repository's own .git."
  [dir]
  (let [target (fs/path dir ".jj" "repo" "store" "git_target")]
    (if (fs/exists? target)
      (str (fs/normalize (fs/path dir ".jj" "repo" "store" (str/trim (slurp (str target))))))
      (str (fs/path dir ".git")))))

(defn- main-commit
  "The commit the repository at `dir` names main, or nil when it names none."
  [dir]
  (let [r (if (fs/exists? (fs/path dir ".jj" "repo"))
            (sh dir ["jj" "--ignore-working-copy" "log" "--no-graph" "-r" "main" "-T" "commit_id"])
            (sh dir ["git" "rev-parse" "--verify" "--quiet" "main^{commit}"]))]
    (when (zero? (:exit r)) (not-empty (str/trim (:out r))))))

(defn- writable! [path]
  (when (fs/exists? path)
    (sh (str (fs/parent path)) ["chmod" "-R" "u+w" (str path)])))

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
                  r1      (sh repo ["git" "--git-dir" (git-dir repo) "archive" "--format=tar"
                                    "-o" archive commit])
                  r2      (when (zero? (:exit r1)) (sh tree ["tar" "-xf" archive]))]
              (fs/delete-if-exists archive)
              (when-not (and r2 (zero? (:exit r2)))
                (delete! base)
                (throw (ex-info (str "Could not copy " project "'s main: "
                                     (str/trim (str (:err r1) (:err r2))))
                                {:project project :commit commit})))
              (escaping-links! tree)
              (sh base ["chmod" "-R" "a-w" (str tree)])
              (spit (str pinned) commit)
              {:dir (str tree) :commit commit})))))))

(defn ^{:malli/schema [:=> [:cat :string :string] :any]}
  release!
  "Delete `owner`'s copy of `project`'s main, when there is one."
  [project owner]
  (let [base (dir-of project owner)]
    (when (fs/exists? base) (delete! base))
    nil))
