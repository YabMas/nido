(ns nido.platform.jj-materialize-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.jj :as jj]))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true
                                               :extra-env {"JJ_USER" "t" "JJ_EMAIL" "t@t"}} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(defn- repo!
  "A jj repository whose commit `c` holds `src/a.clj`, `src/data.edn`, `canvas/d.clj` and a README,
   and whose working copy has since edited `src/a.clj` without committing it."
  []
  (let [dir (str (fs/create-temp-dir {:prefix "jj-materialize"}))]
    (sh! dir "jj" "git" "init")
    (fs/create-dirs (fs/path dir "src"))
    (fs/create-dirs (fs/path dir "canvas"))
    (spit (str (fs/path dir "src" "a.clj")) "(ns a)\n")
    (spit (str (fs/path dir "src" "data.edn")) "{:x 1}\n")
    (spit (str (fs/path dir "canvas" "d.clj")) "(ns d)\n")
    (spit (str (fs/path dir "README.md")) "hello\n")
    (sh! dir "jj" "commit" "-m" "base")
    (let [c (sh! dir "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id")]
      (spit (str (fs/path dir "src" "a.clj")) "(ns a) ;; edited, never committed\n")
      {:dir dir :commit c})))

(deftest a-tree-is-written-whole-at-its-revision
  (let [{:keys [dir commit]} (repo!)
        out (jj/materialize-tree! dir commit ["src" "canvas"])]
    (try
      (testing "every file under the dirs, not only declarations, as the revision holds it"
        (is (= "(ns a)" (str/trim (slurp (str (fs/path out "src" "a.clj"))))))
        (is (= "{:x 1}" (str/trim (slurp (str (fs/path out "src" "data.edn"))))))
        (is (= "(ns d)" (str/trim (slurp (str (fs/path out "canvas" "d.clj")))))))
      (testing "the dirs are the revision's own, never links into the worktree"
        (is (not (fs/sym-link? (fs/path out "src"))))
        (is (not (fs/sym-link? (fs/path out "canvas")))))
      (testing "everything else is linked in beside them"
        (is (fs/sym-link? (fs/path out "README.md"))))
      (testing "the worktree's own edit is neither read nor recorded"
        (is (= "(ns a) ;; edited, never committed" (str/trim (slurp (str (fs/path dir "src" "a.clj"))))))
        (is (str/blank? (sh! dir "jj" "diff" "--ignore-working-copy" "-r" "@" "--name-only"))
            "naming a revision snapshotted nothing"))
      (finally (fs/delete-tree out) (fs/delete-tree dir)))))

(deftest a-revision-that-names-nothing-materializes-nothing
  (let [{:keys [dir]} (repo!)]
    (try (is (nil? (jj/materialize-tree! dir "no-such-revision" ["src"])))
         (finally (fs/delete-tree dir)))))
