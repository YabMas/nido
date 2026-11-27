(ns nido.design.footprint-test
  "The footprint of an arc, over a tree of the test's own: a declaration with a Surface and a Tasks
   band, a Surface and a core namespace, the resources and test files each reaches."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.design.footprint :as fp]))

(defn- tree!
  "A tree holding `files` (rel-path -> text) under a declaration of Surface `app.ui.` and Tasks
   `tasks.`."
  [files]
  (let [root (str (fs/create-temp-dir {:prefix "nido-footprint-"}))]
    (doseq [[rel text] (merge {"canvas/bands.clj"
                               (str "(ns canvas.bands)\n"
                                    "(Band Surface \"the UI\" {:prefix [\"app.ui.\"]})\n"
                                    "(Band Core \"the core\" {:prefix [\"app.core.\"]})\n"
                                    "(Band Tasks \"tasks\" {:prefix [\"tasks.\"] :may-depend [Surface]})\n")}
                              files)]
      (let [p (fs/path root rel)]
        (fs/create-dirs (fs/parent p))
        (spit (str p) text)))
    root))

(def ^:private base
  {"src/app/ui/page.clj"      "(ns app.ui.page (:require [app.core.model :as m]))\n(def css (slurp (io/resource \"app/ui.edn\")))\n(def both (io/resource \"app/shared.edn\"))"
   "src/app/ui/style.clj"     "(ns app.ui.style)\n(defn color [] :red)"
   "src/app/core/model.clj"   "(ns app.core.model)\n(def shared (io/resource \"app/shared.edn\"))"
   "src/tasks/ui.clj"         "(ns tasks.ui (:require [app.ui.page]))"
   "resources/app/ui.edn"     "{}"
   "resources/app/shared.edn" "{}"
   "resources/app/orphan.edn" "{}"
   "test/app/ui/page_test.clj"    "(ns app.ui.page-test (:require [app.ui.page] [app.ui-helper]))\n(def fx \"test/fixtures/ui/one.json\")"
   "test/app/core/model_test.clj" "(ns app.core.model-test (:require [app.core.model] [app.shared-helper]))"
   "test/app/ui_helper.clj"       "(ns app.ui-helper (:require [app.shared-helper]))"
   "test/app/shared_helper.clj"   "(ns app.shared-helper)"
   "test/fixtures/ui/one.json"    "{}"
   "test/fixtures/other.json"     "{}"
   "docs/notes.md"                "notes"})

(deftest surface-source-and-the-resources-only-surface-reads
  (let [t (tree! base)]
    (testing "a Surface source file seeds its namespace"
      (is (= {:surface-only? true :seeds '[app.ui.page app.ui.style] :tests '[app.ui.page-test]}
             (fp/footprint t ["src/app/ui/page.clj" "src/app/ui/style.clj"]))))
    (testing "a resource only Surface names seeds the namespace that reads it"
      (is (= '[app.ui.page] (:seeds (fp/footprint t ["resources/app/ui.edn"])))))
    (testing "a resource named outside Surface is not Surface-only"
      (is (false? (:surface-only? (fp/footprint t ["resources/app/shared.edn"])))))
    (testing "a resource no namespace names is not Surface-only"
      (is (false? (:surface-only? (fp/footprint t ["resources/app/orphan.edn"])))))
    (testing "a path outside every band is not Surface-only"
      (is (false? (:surface-only? (fp/footprint t ["src/app/ui/style.clj" "docs/notes.md"])))))
    (testing "a source file outside Surface is not Surface-only, and says which"
      (let [r (fp/footprint t ["src/app/ui/page.clj" "src/app/core/model.clj"])]
        (is (false? (:surface-only? r)))
        (is (str/includes? (:why r) "app.core.model"))))
    (testing "a path the tree does not hold is not Surface-only"
      (is (false? (:surface-only? (fp/footprint t ["src/app/ui/gone.clj"])))))))

(deftest test-tree-files-reached-only-by-surface-tests
  (let [t (tree! base)]
    (testing "a test that reaches Surface, a helper only it reaches, a fixture only it names"
      (is (true? (:surface-only? (fp/footprint t ["test/app/ui/page_test.clj"
                                                  "test/app/ui_helper.clj"
                                                  "test/fixtures/ui/one.json"])))))
    (testing "a helper a test outside the scoped set also reaches is not Surface-only"
      (is (false? (:surface-only? (fp/footprint t ["test/app/shared_helper.clj"])))))
    (testing "a test that reaches no Surface namespace is not Surface-only"
      (is (false? (:surface-only? (fp/footprint t ["test/app/core/model_test.clj"])))))
    (testing "a fixture no scoped test names is not Surface-only"
      (is (false? (:surface-only? (fp/footprint t ["test/fixtures/other.json"])))))))

(deftest a-namespace-below-surface-reaching-it-spoils-every-arc
  (let [t (tree! (assoc base "src/app/core/leak.clj" "(ns app.core.leak (:require [app.ui.style]))"))
        r (fp/footprint t ["src/app/ui/style.clj"])]
    (is (false? (:surface-only? r)))
    (is (str/includes? (:why r) "app.core.leak"))))

(deftest the-scoped-tests-are-those-whose-requires-reach-surface
  (is (= '[app.ui.page-test] (fp/reaching-tests (tree! base)))))

(deftest what-cannot-be-read-is-not-surface-only
  (testing "no Surface band declared"
    (let [t (tree! (assoc base "canvas/bands.clj" "(ns canvas.bands)\n(Band Core \"c\" {:prefix [\"app.core.\"]})"))]
      (is (false? (:surface-only? (fp/footprint t ["src/app/ui/style.clj"]))))))
  (testing "an ns form that does not parse"
    (let [t (tree! (assoc base "src/app/ui/broken.clj" "(ns app.ui.broken (:require [x"))]
      (is (false? (:surface-only? (fp/footprint t ["src/app/ui/style.clj"]))))))
  (testing "no path at all"
    (is (false? (:surface-only? (fp/footprint (tree! base) []))))))

(deftest a-directory-read-outside-surface-spoils-its-resources
  (testing "a non-Surface namespace reading a resource's directory names it, however it writes it"
    (doseq [reader ["(io/file (io/resource \"app\"))"
                    "(fs/glob (io/file \"resources\") \"app/**.edn\")"
                    "(fs/glob root \"resources/app/**\")"
                    "(io/file \"resources\" \"app\" \"deep\")"
                    "(io/file root \"app\" \"deep\")"]]
      (let [t (tree! (merge base {"resources/app/deep/ui.edn" "{}"
                                  "src/app/ui/deep.clj" "(ns app.ui.deep)\n(def x (io/resource \"app/deep/ui.edn\"))"
                                  "src/app/core/model.clj" (str "(ns app.core.model)\n(def all " reader ")")}))]
        (is (false? (:surface-only? (fp/footprint t ["resources/app/deep/ui.edn"]))) reader)))))

(deftest a-read-outside-surface-the-text-cannot-resolve-spoils-what-it-may-reach
  (testing "with every reader a literal, a resource only Surface names stays Surface-only"
    (is (true? (:surface-only? (fp/footprint (tree! base) ["resources/app/ui.edn"])))))
  (testing "a non-Surface namespace reading a resource through a name it binds or cannot bind"
    (doseq [reader ["(def d \"app\")\n(def all (file-seq (io/file (io/resource d))))"
                    "(defn read-one [p] (slurp (io/resource p)))"
                    "(def all (io/resource (str \"app/\" (name :ui) \".edn\")))"
                    "(def all (file-seq (io/file root \"resources\")))"
                    "(defn under [d] (io/file \"resources\" d))"]]
      (let [t (tree! (assoc base "src/app/core/model.clj" (str "(ns app.core.model)\n" reader)))]
        (is (false? (:surface-only? (fp/footprint t ["resources/app/ui.edn"]))) reader))))
  (testing "a test outside the scoped set reading the test tree through a name it cannot resolve"
    (let [t (tree! (assoc base "test/app/core/model_test.clj"
                          "(ns app.core.model-test (:require [app.core.model]))\n(defn fx [f] (slurp (io/file \"test\" f)))"))]
      (is (false? (:surface-only? (fp/footprint t ["test/fixtures/ui/one.json"])))))))

(deftest a-name-is-a-literal-only-in-the-scope-that-binds-it
  (testing "a non-Surface read through a name some scope rebinds, or a root it holds in a name"
    (doseq [reader ["(def d \"elsewhere\")\n(defn read-one [d] (slurp (io/resource d)))"
                    "(def d \"elsewhere\")\n(defn read-one [m] (let [d (:p m)] (io/resource d)))"
                    "(def root \"resources\")\n(defn read-one [p] (slurp (io/file root p)))"
                    "(def root \"resources\")\n(def all (file-seq (io/file root)))"
                    "(defn read-one [p] (-> p io/resource slurp))"
                    "(def all (map io/resource [\"x\" \"y\"]))"
                    "(defn read-one [p] (slurp (str (Paths/get \"resources\" (into-array String [p])))))"]]
      (let [t (tree! (assoc base "src/app/core/model.clj" (str "(ns app.core.model)\n" reader)))]
        (is (false? (:surface-only? (fp/footprint t ["resources/app/ui.edn"]))) reader))))
  (testing "a name bound to a literal in its scope, naming another resource, spoils nothing"
    (doseq [reader ["(def d \"app/shared.edn\")\n(def v (io/resource d))"
                    "(defn v [] (let [d \"app/shared.edn\"] (slurp (io/resource d))))"
                    "(def root \"resources\")\n(def v (slurp (io/file root \"app\" \"shared.edn\")))"
                    "(defn v [path] (str path))"]]
      (let [t (tree! (assoc base "src/app/core/model.clj" (str "(ns app.core.model)\n" reader)))]
        (is (true? (:surface-only? (fp/footprint t ["resources/app/ui.edn"]))) reader)))))

(deftest a-read-s-options-and-a-leading-prefix-are-no-path
  (doseq [reader ["(def p \"resources/app/ui.edn\")\n(def v (slurp p :encoding \"UTF-8\"))"
                  "(defn v [x] (io/file (str \"resources/\" x) \"shared.edn\"))"]]
    (let [t (tree! (assoc base "src/app/core/model.clj" (str "(ns app.core.model)\n" reader)))]
      (is (false? (:surface-only? (fp/footprint t ["resources/app/ui.edn"]))) reader))))
