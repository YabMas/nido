(ns nido.session.snapshot-test
  "A snapshot is main's files alone — no repository, read-only, pinned to the commit it was made
   from — made once per owner and deleted when its owner releases it."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as process]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.session.snapshot :as snapshot]))

(defn- git! [dir & args]
  (apply process/shell {:dir (str dir) :out :string :err :string
                        :extra-env {"GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@t"
                                    "GIT_COMMITTER_NAME" "t" "GIT_COMMITTER_EMAIL" "t@t"}}
         "git" args))

(defn- with-repo [f]
  (let [tmp  (fs/create-temp-dir)
        repo (fs/path tmp "repo")]
    (try
      (fs/create-dirs (fs/path repo "src"))
      (git! repo "init" "-q" "-b" "main")
      (spit (str (fs/path repo "src" "a.clj")) "(ns a)")
      (git! repo "add" ".")
      (git! repo "commit" "-q" "-m" "one")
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
