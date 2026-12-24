(ns nido.test.repos-test
  "[repo-template-copied]: a starting repository is built once, and a copy of it is the test's alone."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.test.repos :as repos]))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(deftest a-copy-shares-nothing-with-the-template-or-another-copy
  (let [built (atom 0)
        copy  #(repos/copy! ::start
                            (fn [dir]
                              (swap! built inc)
                              (let [origin (str (fs/path dir "origin.git")) co (str (fs/path dir "co"))]
                                (sh! dir "git" "init" "-q" "--bare" "-b" "main" origin)
                                (sh! dir "jj" "git" "clone" origin co)
                                (sh! co "jj" "commit" "-m" "base")
                                (sh! co "jj" "bookmark" "set" "main" "-r" "@-")
                                (sh! co "jj" "git" "push" "-b" "main")
                                (sh! co "jj" "workspace" "add" "--name" "other" (str (fs/path dir "other"))))))
        [a b] [(copy) (copy)]
        main  (fn [root] (sh! (fs/path root "origin.git") "git" "rev-parse" "main"))
        start (main b)]
    (try
      (is (= 1 @built))
      (testing "a commit pushed from one copy's second workspace reaches that copy's origin alone"
        (let [other (fs/path a "other")]
          (sh! other "jj" "commit" "-m" "moved")
          (sh! other "jj" "bookmark" "set" "main" "-r" "@-" "--allow-backwards")
          (sh! other "jj" "git" "push" "-b" "main")
          (is (not= start (main a)))
          (is (str/includes? (sh! (fs/path a "co") "jj" "log" "--ignore-working-copy" "--no-graph" "-r" "main" "-T" "description") "moved")
              "the copy's workspaces share the copy's own store")
          (is (= start (main b)))
          (is (= start (main (repos/template ::start (fn [_])))))))
      (finally (run! fs/delete-tree [a b])))))

(deftest a-template-git-is-still-maintaining-is-not-copied-yet
  (let [copy (repos/copy! ::maintained
                          (fn [dir]
                            (let [objects (fs/create-dirs (fs/path dir "src" ".git" "objects"))
                                  lock    (fs/path objects "maintenance.lock")]
                              (spit (str lock) "")
                              (future (Thread/sleep 500)
                                      (spit (str (fs/path objects "packed")) "")
                                      (fs/delete lock)))))]
    (try
      (is (= ["packed"] (map (comp str fs/file-name) (fs/list-dir (fs/path copy "src" ".git" "objects"))))
          "the copy holds what the maintenance left, and none of its lock")
      (finally (fs/delete-tree copy)))))
