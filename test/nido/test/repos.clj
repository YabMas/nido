(ns nido.test.repos
  "Starting repositories built once and copied for each test.

   A test namespace that needs a jj/git repository builds each distinct starting repository — a
   source, its bare origin, its workspaces — once per process, as a template, and gives every test
   a copy at a directory of the test's own. jj records a workspace's repository relative to the
   workspace (`.jj/repo` holds `../../src/.jj/repo`) and a colocated repository's git directory
   relative to its store, so a copied tree is a working repository by itself. What git records as
   an absolute path — a remote's url, a worktree's gitdir — is re-pointed from the template into
   the copy, so no test reads or writes the template or another test's copy."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]))

(defonce ^:private templates (atom {}))

(defn- await-maintenance!
  "Wait until git's background maintenance, which a commit or a push starts, has ended in every
   repository under `dir`. git takes its lock before that commit or push returns, so none left
   is none running."
  [dir]
  (let [busy? #(try (boolean (seq (fs/glob dir "**{maintenance.lock,gc.pid}" {:hidden true})))
                    (catch Exception _ true))      ; a file went while it was listed
        end   (+ (System/currentTimeMillis) 60000)]
    (while (busy?)
      (when (> (System/currentTimeMillis) end)
        (throw (ex-info (str "git's maintenance under " dir " has not ended in a minute") {:dir dir})))
      (Thread/sleep 50))))

(defn template
  "The directory holding the template `k`, which `(build! dir)` fills the first time it is asked
   for in this process. Never handed to a test: `copy!` is."
  [k build!]
  (or (get @templates k)
      (locking templates
        (or (get @templates k)
            (let [dir (str (fs/create-temp-dir {:prefix "repo-template-"}))]
              (build! dir)
              (await-maintenance! dir)
              (swap! templates assoc k dir)
              dir)))))

(defn- path-files
  "The files under `dir` in which git records a path: a git directory's `config`, a worktree's
   `.git` file and the `gitdir` its git directory keeps for it."
  [dir]
  (->> (fs/glob dir "**" {:hidden true})
       (filter fs/regular-file?)
       (filter (fn [f]
                 (let [n (str (fs/file-name f))]
                   (or (= "gitdir" n) (= ".git" n)
                       (and (= "config" n)
                            (let [parent (str (fs/file-name (fs/parent f)))]
                              (or (= ".git" parent) (str/ends-with? parent ".git")
                                  (= "git" parent) (fs/exists? (fs/path (fs/parent f) "HEAD")))))))))))

(defn- repoint!
  "Re-point every path git recorded under the template `from` to the same path under `to`, in the
   copy at `to` — written as given or canonical, since git records whichever it was handed."
  [from to]
  (let [pairs (distinct [[(str (fs/canonicalize from)) (str (fs/canonicalize to))]
                         [(str from) (str to)]])]
    (doseq [f (path-files to)
            :let [s  (slurp (str f))
                  s' (reduce (fn [acc [a b]] (str/replace acc a b)) s pairs)]
            :when (not= s s')]
      (spit (str f) s'))))

(defn copy!
  "A copy of the template `k` (built by `build!` when this process has none yet) at a new
   directory of the caller's own, answered; every path git recorded inside the template names the
   same path inside the copy. The caller removes it."
  [k build!]
  (let [from (template k build!)
        to   (str (fs/create-temp-dir {:prefix "repo-"}))]
    (p/shell "cp" "-R" (str from "/.") to)
    (repoint! from to)
    to))
