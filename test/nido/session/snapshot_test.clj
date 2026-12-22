(ns nido.session.snapshot-test
  "A snapshot is main's files alone — no repository, read-only, pinned to the commit it was made
   from — made once per owner and deleted when its owner releases it."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as process]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.session.snapshot :as snapshot]
   [nido.test.repos :as repos]))

(defn- git! [dir & args]
  (apply process/shell {:dir (str dir) :out :string :err :string
                        :extra-env {"GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@t"
                                    "GIT_COMMITTER_NAME" "t" "GIT_COMMITTER_EMAIL" "t@t"}}
         "git" args))

(defn- with-repo [f]
  (let [tmp  (repos/copy! ::one-commit
                          (fn [dir]
                            (let [repo (fs/path dir "repo")]
                              (fs/create-dirs (fs/path repo "src"))
                              (git! repo "init" "-q" "-b" "main")
                              (spit (str (fs/path repo "src" "a.clj")) "(ns a)")
                              (git! repo "add" ".")
                              (git! repo "commit" "-q" "-m" "one"))))
        repo (fs/path tmp "repo")]
    (try
      (with-redefs [core/nido-root        (constantly (str (fs/path tmp "home")))
                    project/list-projects (constantly {"p" {:directory (str repo)}})]
        (f repo))
      (finally
        (process/shell {:continue true} "chmod" "-R" "u+w" (str tmp))
        (fs/delete-tree tmp)))))

(deftest a-snapshot-is-mains-files-alone-read-only
  (with-repo
    (fn [repo]
      (let [{:keys [dir commit]} (snapshot/checkout! "p" "chat-1")]
        (is (= "(ns a)" (slurp (str (fs/path dir "src" "a.clj")))))
        (is (not (fs/exists? (fs/path dir ".git"))) "no repository behind it")
        (is (not (fs/writable? (fs/path dir "src" "a.clj"))) "its files are read-only")
        (testing "pinned to the commit it was made from, while main moves on"
          (spit (str (fs/path repo "src" "b.clj")) "(ns b)")
          (git! repo "add" ".")
          (git! repo "commit" "-q" "-m" "two")
          (is (= {:dir dir :commit commit} (snapshot/checkout! "p" "chat-1")))
          (is (not (fs/exists? (fs/path dir "src" "b.clj")))))
        (testing "each owner has its own"
          (is (not= dir (:dir (snapshot/checkout! "p" "chat-2")))))
        (testing "released, it is gone"
          (snapshot/release! "p" "chat-1")
          (is (not (fs/exists? dir))))))))

(deftest a-project-with-no-main-is-refused
  (with-repo
    (fn [_]
      (is (= :no-main (:refused (snapshot/checkout! "unknown" "chat-1")))))))

(deftest no-link-in-a-snapshot-leads-out-of-it
  (with-repo
    (fn [repo]
      (fs/create-sym-link (fs/path repo "live") (fs/absolutize repo))          ; absolute, to the checkout
      (fs/create-sym-link (fs/path repo "src" "up") (fs/path ".." ".."))       ; climbing above the tree
      (fs/create-sym-link (fs/path repo "beside") (fs/path ".." "tree-extra" "secret")) ; a sibling sharing the root's name
      (fs/create-sym-link (fs/path repo "here") (fs/path "src" "a.clj"))       ; inside: kept
      (git! repo "add" ".")
      (git! repo "commit" "-q" "-m" "links")
      (let [{:keys [dir]} (snapshot/checkout! "p" "chat-1")]
        (is (not (fs/exists? (fs/path dir "live") {:nofollow-links true})) "the link to the live checkout is gone")
        (is (not (fs/exists? (fs/path dir "src" "up") {:nofollow-links true})) "the link above the copy is gone")
        (is (not (fs/exists? (fs/path dir "beside") {:nofollow-links true}))
            "the link into a sibling whose name begins with the copy's is gone, dangling or not")
        (is (= "(ns a)" (slurp (str (fs/path dir "here")))) "a link within the copy stays")))))

(defn- jj! [dir & args]
  (let [r (apply process/shell {:dir (str dir) :out :string :err :string :continue true} "jj" args)]
    (assert (zero? (:exit r)) (str args (:err r)))
    r))

(deftest a-jj-workspace-is-read-through-its-repositorys-store
  (let [tmp (fs/create-temp-dir)
        repo (fs/path tmp "repo")
        ws   (fs/path tmp "ws")]
    (try
      (fs/create-dirs (fs/path repo "src"))
      (jj! repo "git" "init" "--no-colocate")
      (spit (str (fs/path repo "src" "a.clj")) "(ns a)")
      (jj! repo "describe" "-m" "one")
      (jj! repo "bookmark" "create" "main" "-r" "@")
      (jj! repo "workspace" "add" "--name" "other" (str ws))
      (is (fs/regular-file? (fs/path ws ".jj" "repo")) "the workspace's .jj/repo points at the repository")
      (is (not (fs/exists? (fs/path ws ".git"))) "and no git checkout stands behind it")
      (with-redefs [core/nido-root        (constantly (str (fs/path tmp "home")))
                    project/list-projects (constantly {"p" {:directory (str ws)}})]
        (let [{:keys [dir]} (snapshot/checkout! "p" "chat-1")]
          (is (= "(ns a)" (slurp (str (fs/path dir "src" "a.clj")))))))
      (finally
        (process/shell {:continue true} "chmod" "-R" "u+w" (str tmp))
        (fs/delete-tree tmp)))))

(defn- git-layout-snapshot
  "A snapshot of main made where the project's checkout is the one `layout!` makes from a plain
   git repository with main at one commit: answers the file main holds, read from the copy."
  [layout!]
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [checkout (layout! tmp)]
        (with-redefs [core/nido-root        (constantly (str (fs/path tmp "home")))
                      project/list-projects (constantly {"p" {:directory (str checkout)}})]
          (let [{:keys [dir]} (snapshot/checkout! "p" "chat-1")]
            (slurp (str (fs/path dir "src" "a.clj"))))))
      (finally
        (process/shell {:continue true} "chmod" "-R" "u+w" (str tmp))
        (fs/delete-tree tmp)))))

(defn- committed! [repo]
  (fs/create-dirs (fs/path repo "src"))
  (spit (str (fs/path repo "src" "a.clj")) "(ns a)")
  (git! repo "add" ".")
  (git! repo "commit" "-q" "-m" "one"))

(deftest a-git-checkout-whose-dot-git-is-a-pointer-is-read-through-its-store
  (testing "a linked worktree"
    (is (= "(ns a)"
           (git-layout-snapshot
            (fn [tmp]
              (let [repo (fs/path tmp "repo") wt (fs/path tmp "wt")]
                (fs/create-dirs repo)
                (git! repo "init" "-q" "-b" "main")
                (committed! repo)
                (git! repo "worktree" "add" "-q" "-b" "other" (str wt) "main")
                (is (fs/regular-file? (fs/path wt ".git")))
                wt))))))
  (testing "a checkout whose git directory is kept apart"
    (is (= "(ns a)"
           (git-layout-snapshot
            (fn [tmp]
              (let [repo (fs/path tmp "repo")]
                (fs/create-dirs repo)
                (git! repo "init" "-q" "-b" "main" (str "--separate-git-dir=" (fs/path tmp "store.git")))
                (committed! repo)
                (is (fs/regular-file? (fs/path repo ".git")))
                repo)))))))

(deftest a-snapshot-holds-main-as-committed-whatever-its-attributes-say
  (with-repo
    (fn [repo]
      (fs/create-dirs (fs/path repo "dev"))
      (spit (str (fs/path repo "dev" "seed.clj")) "(ns seed)")
      (spit (str (fs/path repo "version.txt")) "$Format:%H$\n")
      (spit (str (fs/path repo ".gitattributes")) "dev export-ignore\nversion.txt export-subst\n")
      (git! repo "add" ".")
      (git! repo "commit" "-q" "-m" "attributes")
      (let [{:keys [dir]} (snapshot/checkout! "p" "chat-1")]
        (is (= "(ns seed)" (slurp (str (fs/path dir "dev" "seed.clj")))) "a path marked export-ignore is there")
        (is (= "$Format:%H$\n" (slurp (str (fs/path dir "version.txt")))) "a file marked export-subst is unchanged")
        (is (not (fs/exists? (fs/path (fs/parent dir) "shadow.git"))) "the repository it was read through is gone")
        (is (not (fs/exists? (fs/path repo ".git" "info" "attributes"))) "and nothing was written into the project's")))))
