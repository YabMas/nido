(ns nido.platform.jj-materialize-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.jj :as jj]
            [nido.platform.launch :as launch]
            [nido.test.repos :as repos]))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true
                                               :extra-env {"JJ_USER" "t" "JJ_EMAIL" "t@t"}} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(defn- build!
  "Fill `dir` with a jj repository whose commit holds `src/a.clj`, `src/data.edn`, `canvas/d.clj`
   and a README, and whose working copy has since edited `src/a.clj` without committing it."
  [dir]
  (sh! dir "jj" "git" "init")
  (fs/create-dirs (fs/path dir "src"))
  (fs/create-dirs (fs/path dir "canvas"))
  (spit (str (fs/path dir "src" "a.clj")) "(ns a)\n")
  (spit (str (fs/path dir "src" "data.edn")) "{:x 1}\n")
  (spit (str (fs/path dir "canvas" "d.clj")) "(ns d)\n")
  (spit (str (fs/path dir "README.md")) "hello\n")
  (sh! dir "jj" "commit" "-m" "base")
  (spit (str (fs/path dir "src" "a.clj")) "(ns a) ;; edited, never committed\n"))

(defn- repo!
  "A test's own copy of that repository, built once a process [repo-template-copied], and its
   commit `c`."
  []
  (let [dir (repos/copy! ::repo build!)]
    {:dir dir :commit (sh! dir "jj" "log" "--no-graph" "--ignore-working-copy" "-r" "@-" "-T" "commit_id")}))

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

(defn- write! [root rel text]
  (let [f (fs/path root rel)]
    (fs/create-dirs (fs/parent f))
    (spit (str f) text)))

(deftest the-base-holds-the-spec-dirs-and-the-named-files-as-they-stood
  (let [repo (str (fs/create-temp-dir {:prefix "jj-materialize"}))]
    (sh! repo "jj" "git" "init")
    (write! repo "canvas/a.clj" "(ns canvas.a)\n")
    (write! repo "src/x/core.clj" "\n(ns x.core)\n(defn f [] 1)\n")
    (write! repo "src/x/other.clj" "(ns x.other)\n")
    (write! repo "deps.edn" "{}\n")
    (write! repo "src/x/shape.edn" "{:a 1}\n")
    (sh! repo "jj" "commit" "-m" "base")
    (let [base (sh! repo "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id")]
      (write! repo "canvas/a.clj" "(ns canvas.a) ; edited\n")
      (write! repo "src/x/core.clj" "(ns x.core)\n(defn f [] 2)\n")
      (write! repo "src/x/added.clj" "(ns x.added)\n")
      (let [dir (jj/materialize-files! repo base ["canvas"] ["src/x/core.clj" "src/x/added.clj"])]
        (try
          (is (= "(ns canvas.a)\n" (slurp (str (fs/path dir "canvas/a.clj")))) "the spec dirs are the base's")
          (is (= "\n(ns x.core)\n(defn f [] 1)\n" (slurp (str (fs/path dir "src/x/core.clj"))))
              "a named file is the base's, byte for byte")
          (is (not (fs/exists? (fs/path dir "src/x/added.clj"))) "a file the base did not hold is left out")
          (is (not (fs/exists? (fs/path dir "src/x/other.clj")))
              "a directory holding a named file holds only the files named")
          (is (not (fs/sym-link? (fs/path dir "src"))) "and is never a link into the worktree")
          (is (fs/sym-link? (fs/path dir "deps.edn")) "everything else is linked")
          (is (str/includes? (slurp (str (fs/path repo "src/x/core.clj"))) "2") "the worktree is untouched")
          (finally (fs/delete-tree dir))))
      (testing "a classpath root among the dirs: every file the base holds there, as it stood"
        (write! repo "src/x/twin.cljc" "(ns x.twin)\n")
        (let [dir (jj/materialize-files! repo base ["canvas" "src"] ["src/x/core.clj"])]
          (try
            (is (= "(ns x.other)\n" (slurp (str (fs/path dir "src/x/other.clj")))) "an unnamed source file of the base")
            (is (= "{:a 1}\n" (slurp (str (fs/path dir "src/x/shape.edn")))) "and a resource beside it")
            (is (= "\n(ns x.core)\n(defn f [] 1)\n" (slurp (str (fs/path dir "src/x/core.clj")))))
            (is (not (fs/exists? (fs/path dir "src/x/added.clj"))) "never one only the worktree holds")
            (is (not (fs/exists? (fs/path dir "src/x/twin.cljc"))))
            (is (not (fs/sym-link? (fs/path dir "src"))))
            (finally (fs/delete-tree dir)))))
      (testing "naming no file is materialize-spec-dirs!"
        (let [dir (jj/materialize-spec-dirs! repo base ["canvas"])]
          (try
            (is (fs/sym-link? (fs/path dir "src")))
            (finally (fs/delete-tree dir))))))))

(deftest the-base-holds-a-binary-resource-byte-for-byte
  (let [repo  (str (fs/create-temp-dir {:prefix "jj-materialize"}))
        bytes (byte-array (map unchecked-byte (concat [0x89 0x50 0x4e 0x47 0x0d 0x0a 0x1a 0x0a] (range 256))))]
    (try
      (sh! repo "jj" "git" "init")
      (write! repo "src/x/core.clj" "(ns x.core)\n")
      (fs/create-dirs (fs/path repo "resources"))
      (fs/write-bytes (fs/path repo "resources/icon.png") bytes)
      (sh! repo "jj" "commit" "-m" "base")
      (let [base (sh! repo "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id")
            dir  (jj/materialize-files! repo base ["src" "resources"] [])]
        (try
          (is (java.util.Arrays/equals ^bytes bytes ^bytes (fs/read-all-bytes (fs/path dir "resources/icon.png")))
              "a resource is the revision's bytes, never a text decoding of them")
          (finally (fs/delete-tree dir))))
      (finally (fs/delete-tree repo)))))

(deftest the-base-holds-a-file-whose-name-ends-in-whitespace-as-named
  (let [repo (str (fs/create-temp-dir {:prefix "jj-materialize"}))]
    (try
      (sh! repo "jj" "git" "init")
      (write! repo "resources/banner.txt" "plain\n")
      (write! repo "resources/banner.txt " "spaced\n")
      (write! repo "resources/a*\"b\\c.txt" "odd\n")
      (sh! repo "jj" "commit" "-m" "base")
      (let [base (sh! repo "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id")
            dir  (jj/materialize-files! repo base ["resources"] [])]
        (try
          (is (= "spaced\n" (slurp (str (fs/path dir "resources/banner.txt "))))
              "the name the revision holds, untrimmed, with its own bytes")
          (is (= "plain\n" (slurp (str (fs/path dir "resources/banner.txt")))))
          (is (= "odd\n" (slurp (str (fs/path dir "resources/a*\"b\\c.txt"))))
              "a name holding a glob, a quote or a backslash is the file it names")
          (finally (fs/delete-tree dir))))
      (finally (fs/delete-tree repo)))))

(deftest a-tree-of-many-files-is-read-in-a-few-calls-and-holds-each-as-it-stood
  ;; Reported from clutch brian: one process a file made each census of a drain take a quarter of
  ;; an hour, and a drain starts one slice a census.
  (let [repo  (str (fs/create-temp-dir {:prefix "jj-materialize"}))
        files (into {"src/empty.txt" "" "src/é ü.txt" "naïve\n" "src/no-newline.txt" "end"}
                    (for [i (range 450)] [(str "src/d" (mod i 7) "/f" i ".clj") (str "(ns f" i ")\n")]))]
    (try
      (sh! repo "jj" "git" "init")
      (doseq [[f t] files] (write! repo f t))
      (sh! repo "jj" "commit" "-m" "base")
      (let [base  (sh! repo "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id")
            shows (atom 0)
            real  launch/sh!
            dir   (with-redefs [launch/sh! (fn [o & args]
                                             (when (= ["jj" "file" "show"] (take 3 args)) (swap! shows inc))
                                             (apply real o args))]
                    (jj/materialize-files! repo base ["src"] []))]
        (try
          (is (= files (into {} (for [f (fs/glob dir "src/**") :when (fs/regular-file? f)]
                                  [(str (fs/relativize dir f)) (slurp (str f))]))))
          (is (<= @shows 3) "a call holds many files")
          (finally (fs/delete-tree dir))))
      (testing "a file the shared call does not answer for is asked for alone"
        (let [base (sh! repo "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id")
              real launch/sh!
              dir  (with-redefs [launch/sh! (fn [o & args]
                                              (if (some #{"-T"} (drop 3 args))
                                                (if (= "show" (nth args 2)) {:exit 1 :out "" :err "no"} (apply real o args))
                                                (apply real o args)))]
                     (jj/materialize-files! repo base [] ["src/no-newline.txt" "src/empty.txt"]))]
          (try
            (is (= "end" (slurp (str (fs/path dir "src/no-newline.txt")))))
            (is (= "" (slurp (str (fs/path dir "src/empty.txt")))))
            (finally (fs/delete-tree dir)))))
      (finally (fs/delete-tree repo)))))

(defn- failing-on
  "`launch/sh!` as it is, but for a `jj file show` that names `f`, which jj fails."
  [f]
  (let [real launch/sh!]
    (fn [o & args]
      (if (and (= ["jj" "file" "show"] (take 3 args)) (some #(str/includes? (str %) f) (flatten args)))
        {:exit 1 :out "" :err "the store is unreadable"}
        (apply real o args)))))

(deftest a-file-the-revision-holds-that-cannot-be-read-is-refused-never-left-out
  (let [{:keys [dir commit]} (repo!)
        before (set (map str (fs/glob (fs/temp-dir) "nido-{tree,design-base}-*")))]
    (try
      (doseq [[what f] {"a tree" #(jj/materialize-tree! dir commit ["src" "canvas"])
                        "a base" #(jj/materialize-files! dir commit ["src"] ["src/a.clj"])}]
        (testing what
          (let [e (with-redefs [launch/sh! (failing-on "src/a.clj")]
                    (try (f) (catch clojure.lang.ExceptionInfo e e)))]
            (is (instance? clojure.lang.ExceptionInfo e) "a smaller tree is no answer")
            (is (= "src/a.clj" (:unreadable (ex-data e))))
            (is (str/includes? (str (ex-message e)) "the store is unreadable") "and says why"))))
      (testing "the spec dirs"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"canvas/d.clj"
                              (with-redefs [launch/sh! (failing-on "canvas/d.clj")]
                                (jj/materialize-spec-dirs! dir commit ["canvas"])))))
      (testing "what was written before the failure is not left behind"
        (is (= before (set (map str (fs/glob (fs/temp-dir) "nido-{tree,design-base}-*"))))))
      (finally (fs/delete-tree dir)))))

(deftest a-symlink-and-a-conflicted-file-are-no-failed-read
  ;; jj answers 0 for each: nothing for a symlink, the conflict's markers for a conflicted file
  (let [repo (str (fs/create-temp-dir {:prefix "jj-materialize"}))
        at   #(sh! repo "jj" "log" "--no-graph" "-r" % "-T" "commit_id")]
    (try
      (sh! repo "jj" "git" "init")
      (write! repo "src/a.clj" "(ns a)\n")
      (write! repo "src/both.clj" "base\n")
      (fs/create-sym-link (fs/path repo "src/link") "a.clj")
      (fs/create-sym-link (fs/path repo "src/dangling") "nowhere")
      (sh! repo "jj" "commit" "-m" "base")
      (let [base (at "@-")
            side (fn [text]
                   (sh! repo "jj" "new" base)
                   (if text (write! repo "src/both.clj" text) (fs/delete (fs/path repo "src/both.clj")))
                   (sh! repo "jj" "commit" "-m" (str text))
                   (at "@-"))
            left (side "left\n") right (side "right\n") gone (side nil)]
        (doseq [other [right gone]]
          (sh! repo "jj" "new" left other)
          (let [dir (jj/materialize-tree! repo (at "@") ["src"])]
            (try
              (is (= "(ns a)\n" (slurp (str (fs/path dir "src/a.clj")))))
              (is (str/includes? (slurp (str (fs/path dir "src/both.clj"))) "<<<<<<<")
                  "a conflicted file is written as jj shows it")
              (is (fs/exists? (fs/path dir "src/link")))
              (is (fs/exists? (fs/path dir "src/dangling")))
              (finally (fs/delete-tree dir))))))
      (finally (fs/delete-tree repo)))))

(deftest a-listing-jj-did-not-answer-is-no-revision-that-names-nothing
  (let [{:keys [dir commit]} (repo!)
        real   launch/sh!
        listed (fn [answer]
                 (with-redefs [launch/sh! (fn [o & args]
                                            (if (= ["jj" "file" "list"] (take 3 args)) answer (apply real o args)))]
                   (try (jj/materialize-tree! dir commit ["src"]) (catch clojure.lang.ExceptionInfo e e))))]
    (try
      (doseq [[what answer] {"a call past its deadline"      {:exit 124 :out "" :err "jj did not end within 1 ms" :timed-out true}
                             "a call that was never started" {:exit 127 :out "" :err "no Enclosure is bound"}
                             "a jj that failed"              {:exit 1 :out "" :err "Error: the store is unreadable"}}]
        (testing what
          (let [e (listed answer)]
            (is (instance? clojure.lang.ExceptionInfo e))
            (is (= commit (:unreadable (ex-data e))))
            (is (str/includes? (str (ex-message e)) (:err answer))))))
      (testing "a revset that resolves to no revision names nothing"
        (is (nil? (jj/materialize-tree! dir "none()" ["src"]))))
      (testing "a revision that holds no file is an empty tree, not a failure and not nothing"
        (let [out (jj/materialize-tree! dir "root()" ["src"])]
          (try (is (some? out))
               (is (not (fs/exists? (fs/path out "src"))))
               (finally (when out (fs/delete-tree out))))))
      (finally (fs/delete-tree dir)))))
