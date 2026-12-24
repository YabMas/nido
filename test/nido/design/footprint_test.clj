(ns nido.design.footprint-test
  "The footprint of an arc, over a tree of the test's own: a declaration with a Surface and a Tasks
   band, a Surface and a core namespace, and resources and test files beside them."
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

(deftest surface-source-is-surface-only-and-a-resource-never-is
  (let [t (tree! base)]
    (testing "a Surface source file is Surface-only"
      (is (= {:surface-only? true :tests '[app.ui.page-test]}
             (fp/footprint t ["src/app/ui/page.clj" "src/app/ui/style.clj"]))))
    (testing "a resource is never Surface-only, even one only Surface names, and says why"
      (doseq [r ["resources/app/ui.edn" "resources/app/shared.edn" "resources/app/orphan.edn"]]
        (let [fp (fp/footprint t ["src/app/ui/style.clj" r])]
          (is (false? (:surface-only? fp)) r)
          (is (str/includes? (:why fp) "is a resource") r))))
    (testing "a path outside every band is not Surface-only"
      (is (false? (:surface-only? (fp/footprint t ["src/app/ui/style.clj" "docs/notes.md"])))))
    (testing "a source file outside Surface is not Surface-only, and says which"
      (let [r (fp/footprint t ["src/app/ui/page.clj" "src/app/core/model.clj"])]
        (is (false? (:surface-only? r)))
        (is (str/includes? (:why r) "app.core.model"))))
    (testing "a path the tree does not hold is not Surface-only"
      (is (false? (:surface-only? (fp/footprint t ["src/app/ui/gone.clj"])))))))

(deftest only-a-test-reaching-surface-is-surface-only-in-the-test-tree
  (let [t (tree! base)]
    (testing "a test whose requires reach Surface, beside a Surface source"
      (is (= {:surface-only? true :tests '[app.ui.page-test]}
             (fp/footprint t ["src/app/ui/style.clj" "test/app/ui/page_test.clj"]))))
    (testing "a helper namespace is not Surface-only, even one only a scoped test reaches"
      (is (false? (:surface-only? (fp/footprint t ["test/app/ui_helper.clj"])))))
    (testing "a helper file declaring a scoped test's namespace is not Surface-only"
      (let [t (tree! (assoc base "test/app/ui/page_extra.clj" "(ns app.ui.page-test)\n(def extra 1)"))
            r (fp/footprint t ["test/app/ui/page_extra.clj"])]
        (is (false? (:surface-only? r)))
        (is (str/includes? (:why r) "page_extra.clj"))))
    (testing "a fixture is not Surface-only, even one only a scoped test names"
      (is (false? (:surface-only? (fp/footprint t ["test/fixtures/ui/one.json"])))))
    (testing "a test that reaches no Surface namespace is not Surface-only"
      (is (false? (:surface-only? (fp/footprint t ["test/app/core/model_test.clj"])))))))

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

(deftest a-cljc-or-bb-namespace-is-read-like-a-clj-one
  (testing "a .cljc source outside Surface reaching Surface spoils the arc"
    (let [t (tree! (assoc base "src/app/core/bridge.cljc" "(ns app.core.bridge (:require [app.ui.style]))"))
          r (fp/footprint t ["src/app/ui/style.clj"])]
      (is (false? (:surface-only? r)))
      (is (str/includes? (:why r) "app.core.bridge"))))
  (testing "a test reaching Surface through a .bb helper is in the scoped set"
    (let [t (tree! (assoc base
                          "test/app/core/via_test.clj" "(ns app.core.via-test (:require [app.via-helper]))"
                          "test/app/via_helper.bb"     "(ns app.via-helper (:require [app.ui.style]))"))]
      (is (some #{'app.core.via-test} (fp/reaching-tests t))))))

(deftest a-require-only-one-runtime-reads-is-in-the-graph
  (testing "a reader conditional's JVM branch counts though bb reads another"
    (let [t (tree! (assoc base "src/app/core/bridge.cljc"
                          "(ns app.core.bridge (:require #?@(:bb [] :clj [[app.ui.style]])))"))
          r (fp/footprint t ["src/app/ui/style.clj"])]
      (is (false? (:surface-only? r)))
      (is (str/includes? (:why r) "app.core.bridge")))))

(deftest every-runtime-source-of-a-namespace-counts
  (testing "a namespace outside Surface whose .clj alone reaches Surface spoils the arc, whichever
            of its sources is read last"
    (doseq [[bb clj] [["(ns app.core.dual)" "(ns app.core.dual (:require [app.ui.style]))"]
                      ["(ns app.core.dual (:require [app.ui.style]))" "(ns app.core.dual)"]]]
      (let [t (tree! (assoc base "src/app/core/dual.bb" bb "src/app/core/dual.clj" clj))
            r (fp/footprint t ["src/app/ui/style.clj"])]
        (is (false? (:surface-only? r)))
        (is (str/includes? (str (:why r)) "app.core.dual")))))
  (testing "a test reaching Surface only through one runtime's source of a helper is scoped"
    (doseq [[bb clj] [["(ns app.dual-helper)" "(ns app.dual-helper (:require [app.ui.style]))"]
                      ["(ns app.dual-helper (:require [app.ui.style]))" "(ns app.dual-helper)"]]]
      (let [t (tree! (assoc base
                            "test/app/core/dual_test.clj" "(ns app.core.dual-test (:require [app.dual-helper]))"
                            "test/app/dual_helper.bb"     bb
                            "test/app/dual_helper.clj"    clj))]
        (is (some #{'app.core.dual-test} (fp/reaching-tests t)))))))

(deftest a-namespace-source-is-read-past-a-preamble-or-refused
  (testing "an ns form after a preamble still contributes its requires"
    (let [t (tree! (assoc base "src/app/core/bridge.clj"
                          "(comment \"preamble\")\n(ns app.core.bridge (:require [app.ui.page]))"))
          r (fp/footprint t ["src/app/ui/style.clj"])]
      (is (false? (:surface-only? r)))
      (is (str/includes? (str (:why r)) "app.core.bridge"))))
  (testing "a namespace source with no ns form is not Surface-only"
    (let [t (tree! (assoc base "src/app/core/loose.clj" "(in-ns 'app.core.loose)\n(require 'app.ui.page)"))
          r (fp/footprint t ["src/app/ui/style.clj"])]
      (is (false? (:surface-only? r)))
      (is (str/includes? (str (:why r)) "src/app/core/loose.clj")))))

(deftest a-file-declaring-more-than-one-namespace-is-not-surface-only
  (doseq [[label text] [["a second ns form" "(ns app.ui.extra)\n(ns app.core.extra (:require [app.ui.page]))"]
                        ["an in-ns" "(ns app.ui.extra)\n(in-ns 'app.core.extra)\n(require 'app.ui.page)"]
                        ["a second ns form naming the same one" "(ns app.ui.extra)\n(ns app.ui.extra (:require [app.core.model]))"]
                        ["a nested qualified ns form" "(ns app.ui.extra)\n(when true (clojure.core/ns app.ui.extra (:require [app.core.model])))"]]]
    (let [t (tree! (assoc base "src/app/ui/extra.clj" text))
          r (fp/footprint t ["src/app/ui/style.clj"])]
      (is (false? (:surface-only? r)) label)
      (is (str/includes? (str (:why r)) "src/app/ui/extra.clj") label))))

(deftest a-source-its-runtimes-read-as-different-namespaces-is-not-surface-only
  (let [t (tree! (assoc base "src/app/ui/split.cljc" "(ns #?(:bb app.ui.split :clj app.core.split))"))
        r (fp/footprint t ["src/app/ui/split.cljc"])]
    (is (false? (:surface-only? r)))
    (is (str/includes? (str (:why r)) "src/app/ui/split.cljc"))))

(def ^:private surface-canvas
  "A canvas file declaring only Surface modules: a Kind its Module holds, an Operation inside."
  (str "(ns canvas.ui.page (:require [fukan.common.vocab.code.module :refer [Module]]))\n"
       "(Kind Look \"a look\")\n"
       "(Module ui-page \"the page\" {:child [Look]}\n  (Operation render \"render\" {:signature [:=> [:catn] :any]}))\n"))

(deftest a-canvas-file-declaring-only-surface-modules-is-surface-only
  (let [t (tree! (assoc base
                        "canvas/ui/page.clj"     surface-canvas
                        "canvas/other/style.clj" "(ns canvas.other.style)\n(Module ui-style \"style\")"))]
    (testing "beside a Surface source, it is Surface-only"
      (is (= {:surface-only? true :tests '[app.ui.page-test]}
             (fp/footprint t ["src/app/ui/style.clj" "canvas/ui/page.clj"]))))
    (testing "alone, it is Surface-only"
      (is (= {:surface-only? true :tests '[app.ui.page-test]}
             (fp/footprint t ["canvas/ui/page.clj"]))))
    (testing "a Module under the name a :rename gives it is still a Module"
      (let [t (tree! (assoc base "canvas/ui/part.clj"
                            "(ns canvas.ui.part (:require [fukan.common.vocab.code.module :refer [Module] :rename {Module Part}]))\n(Part ui-page \"p\")"))]
        (is (true? (:surface-only? (fp/footprint t ["canvas/ui/part.clj"]))))))
    (testing "its path below canvas/ plays no part: one outside canvas/ui/ is Surface-only too"
      (is (true? (:surface-only? (fp/footprint t ["canvas/other/style.clj"])))))))

(deftest any-other-canvas-file-is-not-surface-only-and-names-its-path
  (doseq [[label rel text]
          [["a Module realized outside Surface, under canvas/ui/"
            "canvas/ui/model.clj" "(ns canvas.ui.model)\n(Module core-model \"m\")"]
           ["a nested Module realized outside Surface"
            "canvas/ui/nest.clj" "(ns canvas.ui.nest)\n(Module ui-page \"p\" (Module core-model \"m\"))"]
           ["a Module realized outside Surface, nested deeper than a Module's body"
            "canvas/ui/deep.clj" "(ns canvas.ui.deep)\n(Module ui-page \"p\" [(Module core-model \"m\")])"]
           ["a Band form" "canvas/ui/bands2.clj"
            "(ns canvas.ui.bands2)\n(Module ui-page \"p\")\n(Band Extra \"x\" {:prefix [\"app.x.\"]})"]
           ["a nil top-level form ahead of a Band" "canvas/ui/nilband.clj"
            "(ns canvas.ui.nilband)\nnil\n(Band Extra \"x\" {:prefix [\"app.extra.\"]})\n(Module ui-page \"p\")"]
           ["a false top-level form ahead of a Band" "canvas/ui/falseband.clj"
            "(ns canvas.ui.falseband)\nfalse\n(Band Extra \"x\" {:prefix [\"app.extra.\"]})\n(Module ui-page \"p\")"]
           ["a nameless Kind no Module holds" "canvas/ui/nameless.clj"
            "(ns canvas.ui.nameless)\n(Kind)\n(Module ui-page \"p\")"]
           ["a Claim form" "canvas/claims/page.clj"
            "(ns canvas.claims.page)\n(Claim page-renders \"it renders\" {:evidence \"round\" :reads [ui-page] :kind \"guarantee\" :source \"judged\"})"]
           ["a claim written in a Surface module's form" "canvas/ui/clause.clj"
            "(ns canvas.ui.clause)\n(Module ui-page \"p\" {}\n  (Claim page-renders \"it renders\" {:evidence \"round\" :kind \"guarantee\" :source \"judged\"}))"]
           ["a Guarantee written in a Surface operation's form" "canvas/ui/clause2.clj"
            "(ns canvas.ui.clause2)\n(Module ui-page \"p\" {}\n  (Operation render \"r\" {}\n    (Guarantee renders \"it renders\" {:source \"judged\"})))"]
           ["a claim reached through an alias" "canvas/ui/clause3.clj"
            "(ns canvas.ui.clause3 (:require [fabric.vocab :as c]))\n(Module ui-page \"p\" {}\n  (c/Claim page-renders \"it renders\" {:source \"judged\"}))"]
           ["a Decision written in a Surface module's form" "canvas/ui/clause4.clj"
            "(ns canvas.ui.clause4)\n(Module ui-page \"p\" {}\n  (Decision page-first \"the page first\" {}))"]
           ["a Band written in a Surface module's form" "canvas/ui/band3.clj"
            "(ns canvas.ui.band3)\n(Module ui-page \"p\" {}\n  (Band Extra \"x\" {:prefix [\"app.x.\"]}))"]
           ["a Stratum nested deeper in a Surface module's form, through an alias" "canvas/ui/stratum.clj"
            "(ns canvas.ui.stratum (:require [fabric.vocab :as c]))\n(Module ui-page \"p\" {}\n  (Operation render \"r\" {:x [(c/Stratum low \"l\" {})]}))"]
           ["a Fulfilment written in a Surface module's form" "canvas/ui/fulfil.clj"
            "(ns canvas.ui.fulfil)\n(Module ui-page \"p\" {}\n  (Fulfilment page-meets \"m\" {}))"]
           ["a nested Module reached through an alias, realized outside Surface" "canvas/ui/nest2.clj"
            "(ns canvas.ui.nest2 (:require [fabric.vocab :as c]))\n(Module ui-page \"p\" (c/Module core-model \"m\"))"]
           ["a Band nested under the name a :rename gives it" "canvas/ui/renamed.clj"
            "(ns canvas.ui.renamed (:require [fukan.common.vocab.code.band :refer [Band] :rename {Band Layer}]))\n(Module ui-page \"p\" {}\n  (Layer Extra \"x\" {}))"]
           ["a claim nested under the name a :use's :rename gives it" "canvas/ui/renamed2.clj"
            "(ns canvas.ui.renamed2 (:use [fabric.vocab :only [Claim] :rename {Claim Note}]))\n(Module ui-page \"p\" {}\n  (Operation render \"r\" {:x [(Note page-renders \"it renders\" {})]}))"]
           ["a Band renamed to Module" "canvas/ui/renamed3.clj"
            "(ns canvas.ui.renamed3 (:require [fukan.common.vocab.code.band :refer [Band] :rename {Band Module}]))\n(Module ui-page \"p\")"]
           ["a renamed nested Module realized outside Surface" "canvas/ui/renamed4.clj"
            "(ns canvas.ui.renamed4 (:require [fukan.common.vocab.code.module :refer [Module] :rename {Module Part}]))\n(Part ui-page \"p\" (Part core-model \"m\"))"]
           ["no Module" "canvas/ui/empty.clj" "(ns canvas.ui.empty)"]
           ["a Kind no Module holds" "canvas/ui/loose.clj"
            "(ns canvas.ui.loose)\n(Kind Stray \"s\")\n(Module ui-page \"p\")"]
           ["a Module that pairs with no namespace" "canvas/ui/gone.clj"
            "(ns canvas.ui.gone)\n(Module ui-gone \"g\")"]
           ["a Module that pairs with two namespaces" "canvas/ui/twice.clj"
            "(ns canvas.ui.twice)\n(Module style \"s\")"]
           ["a file that cannot be read" "canvas/ui/bad.clj" "(ns canvas.ui.bad)\n(Module ui-page"]
           ["a file that is no .clj declaration" "canvas/README.md" "# notes"]]]
    (let [t (tree! (assoc base rel text "src/app/ui/extra/style.clj" "(ns app.ui.extra.style)"))
          r (fp/footprint t ["src/app/ui/style.clj" rel])]
      (is (false? (:surface-only? r)) label)
      (is (str/includes? (str (:why r)) rel) label))))

(deftest one-rule-chooses-what-a-landing-tests
  (is (= :all (fp/landing-tests {:surface-only? false :tests '[a-test]})))
  (is (= :all (fp/landing-tests {})) "an arc nobody could read runs everything")
  (is (= :all (fp/landing-tests {:surface-only? false :fukan? true})))
  (is (= :skip-fukan (fp/landing-tests {:surface-only? false :fukan? false})))
  (is (= '[a-test] (fp/landing-tests {:surface-only? true :tests '[a-test] :fukan? false})))
  (is (= '[a-test] (fp/landing-tests {:surface-only? true :tests '[a-test]}))))
