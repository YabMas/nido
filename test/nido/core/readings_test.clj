(ns nido.core.readings-test
  "The readings install check (L2b F10): a declared reading's closure reaches no I/O namespace and
   no unfollowed resolve but an exempted one; a release declaring none is never refused."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.core.code-key :as ck]
            [nido.core.readings :as readings]
            [nido.core.release :as release]))

(def ^:private decl
  {:io {:prefixes ["nido.platform."] :namespaces '[nido.core.store]}
   :resolve-exempt [{:in 'nido.libraries.murmur.vocab/resolve-fn! :why "test"}]
   :readings {:r {:roots '[nido.r]}}})

(defn- refused [sources] (readings/refusals decl sources))

(defn- rules [sources] (set (map :rule (refused sources))))

(deftest an-io-edge-in-a-reading-s-closure-is-refused-with-its-path
  (let [found (refused {'nido.r "(ns nido.r (:require [nido.s]))"
                        'nido.s "(ns nido.s (:require [nido.platform.io]))"
                        'nido.platform.io "(ns nido.platform.io)"})]
    (is (= [{:rule :io-edge :ns 'nido.platform.io :path '[nido.r nido.s nido.platform.io] :reading :r}] found)))
  (testing "a named I/O namespace, reached by a literal resolve"
    (is (= #{:io-edge} (rules {'nido.r "(ns nido.r) (defn f [] ((requiring-resolve 'nido.core.store/x)))"
                               'nido.core.store "(ns nido.core.store)"}))))
  (testing "a closure that reaches none passes"
    (is (empty? (refused {'nido.r "(ns nido.r (:require [nido.s]))" 'nido.s "(ns nido.s)"})))))

(deftest an-unfollowed-resolve-is-refused-wherever-it-stands
  (doseq [body ["(defn f [s] (requiring-resolve s))"
                "(defn f [s] (resolve s))"
                "(defn f [s] (ns-resolve *ns* s))"
                "(defn f [] (ns-resolve *ns* 'nido.s/g))"
                "(defn f [n] (binding [*ns* n] (ns-resolve *ns* 'identity)))"
                "(defn f [] ((resolve 'hidden)))"
                "(defn f [target] #demo/runtime (requiring-resolve 'hidden.ns/f))"
                "(defn f [] #=(requiring-resolve 'hidden.ns/f))"
                "(defn f [] (requiring-resolve 'hidden))"
                "(defn f [s] (find-var s))"
                "(defn f [s] (require s))"
                "(def f requiring-resolve)"
                "(defn f [s] (let [r clojure.core/resolve] (r s)))"
                "(defn f [] (map resolve '[a/b]))"
                ;; a runtime value unquoted into a syntax quote
                "(defn f [s] (requiring-resolve `~s))"
                "(defn f [s] (require `[~s :as x]))"
                "(defn f [s] (require `[nido.s ~@s]))"
                ;; a symbol the syntax quote makes anew
                "(defn f [] (resolve `nido.s/g#))"
                "(defn f [] (requiring-resolve `g#))"
                "(defn f [] (require `[nido.s# :as s]))"
                ;; the definition it stands in, however its form is named or placed
                "(clojure.core/defn f [s] (requiring-resolve s))"
                "(clojure.core/defn- f [s] (requiring-resolve s))"
                "(clojure.core/def ^:private f requiring-resolve)"
                "(defonce f (resolve (symbol \"a\" \"b\")))"
                "(defmulti f (fn [s] (resolve s)))"
                "(do (defn e [] 1) (defn f [s] (requiring-resolve s)))"
                ;; literal to one runtime, computed in the other
                "(defn f [s] (requiring-resolve #?(:bb 'nido.s/f :clj s)))"
                "(defn f [s] (requiring-resolve #?(:bb s :clj 'nido.s/f)))"
                ;; quoted data
                "(defn f [] '(requiring-resolve 'nido.s/f))"
                "(defn f [] (quote (requiring-resolve 'nido.s/f)))"
                "(defn f [] `(requiring-resolve 'nido.s/f))"
                "(defn f [] '[a {:b (resolve 'nido.s/f)}])"
                ;; a value threaded in beside the literals
                "(defn f [s] (->> s (require 'nido.s)))"
                "(defn f [s] (doto s (require 'nido.s)))"
                "(defn f [s] (-> s (-> (require 'nido.s))))"]]
    (is (= ['f] (distinct (map :in (ck/unfollowed body)))) body)
    (is (= #{:unfollowed-resolve} (rules {'nido.r (str "(ns nido.r)\n" body)})) body))
  (testing "a rename in the ns form is refused too"
    (is (= #{:unfollowed-resolve} (rules {'nido.r "(ns nido.r (:refer-clojure :rename {resolve r}))"}))))
  (testing "a literal one is followed and passes"
    (doseq [body ["(defn f [] (requiring-resolve 'nido.s/g))" "(require 'nido.s '[nido.s :as s])"

                  "(defn f [] (requiring-resolve `nido.s/g))"
                  "(defn f [] (requiring-resolve 'nido.s/g#))"
                  "(defn f [] (requiring-resolve #?(:bb 'nido.s/g :clj 'nido.s/h)))"
                  "(defn f [] (some-> (requiring-resolve 'nido.s/g) deref))"
                  "(require '[nido.s :as s :refer [g]] :reload)"]]
      (is (empty? (refused {'nido.r (str "(ns nido.r)\n" body) 'nido.s "(ns nido.s)"})) body))))

(deftest the-exemption-covers-the-function-it-names-and-no-other
  (let [vocab-src (fn [body] (str "(ns nido.libraries.murmur.vocab)\n" body))
        reaching {'nido.r "(ns nido.r (:require [nido.libraries.murmur.vocab]))"}]
    (is (empty? (refused (assoc reaching 'nido.libraries.murmur.vocab
                                (vocab-src "(defn- resolve-fn! [rel what sym] (requiring-resolve sym))")))))
    (testing "another non-literal resolve in murmur itself is refused"
      (is (= [{:name "requiring-resolve" :in 'other-fn :ns 'nido.libraries.murmur.vocab}]
             (map #(select-keys % [:name :in :ns])
                  (refused (assoc reaching 'nido.libraries.murmur.vocab
                                  (vocab-src "(defn- resolve-fn! [s] (requiring-resolve s))\n(defn other-fn [s] (requiring-resolve s))")))))))
    (testing "and so is one whose symbol is unquoted into a syntax quote"
      (is (= ['other-fn]
             (map :in (refused (assoc reaching 'nido.libraries.murmur.vocab
                                      (vocab-src "(defn other-fn [s] (requiring-resolve `~s))")))))))
    (testing "and so is one whose definition only one runtime reads under the exempted name"
      ;; Babashka reads :clj too and takes the first branch it knows, so :bb stands first
      (doseq [body ["(defn #?(:bb other-fn :clj resolve-fn!) [s] (requiring-resolve s))"
                    "(defn #?(:bb resolve-fn! :clj other-fn) [s] (requiring-resolve s))"
                    "(#?(:bb comment :clj defn) resolve-fn! [s] (requiring-resolve s))"]]
        (is (= [{:rule :unfollowed-resolve :in nil}]
               (map #(select-keys % [:rule :in])
                    (refused (assoc reaching 'nido.libraries.murmur.vocab (vocab-src body)))))
            body)))
    (testing "while one every runtime that holds it reads under that name is exempt"
      (doseq [body ["(defn #?(:clj resolve-fn! :bb other-fn) [s] (requiring-resolve s))"
                    "(defn resolve-fn! [s] #?(:clj (requiring-resolve s) :bb (resolve s)))"
                    "#?(:bb nil :clj (defn resolve-fn! [s] (requiring-resolve s)))"]]
        (is (empty? (refused (assoc reaching 'nido.libraries.murmur.vocab (vocab-src body)))) body)))
    (testing "and so is one outside any definition"
      (is (= #{:unfollowed-resolve}
             (rules (assoc reaching 'nido.libraries.murmur.vocab (vocab-src "(requiring-resolve (symbol \"a\" \"b\"))"))))))))

(deftest a-root-the-release-does-not-hold-is-refused
  (is (= #{:unknown-root} (rules {}))))

(defn- tree! [files]
  (let [root (str (fs/create-temp-dir))]
    (spit (str (fs/path root "deps.edn")) "{}")
    (doseq [[f text] files]
      (let [p (fs/path root f)] (fs/create-dirs (fs/parent p)) (spit (str p) text)))
    root))

(deftest install-refuses-a-release-whose-readings-are-refused
  (let [home (str (fs/create-temp-dir))
        ps (release/paths home)
        bad (tree! {"resources/nido/readings.edn" (pr-str decl)
                    "src/nido/r.clj" "(ns nido.r (:require [nido.platform.io]))"
                    "src/nido/platform/io.clj" "(ns nido.platform.io)"})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"r1 is refused.*io-edge"
                          (release/install-release! ps bad "r1" nil)))
    (is (not (fs/exists? (fs/path (:releases ps) "r1"))) "nothing is installed")
    (is (not (fs/exists? (fs/path (:releases ps) ".r1.tmp"))) "and its copy is gone")
    (testing "a release that declares no readings is never refused"
      (let [plain (tree! {"src/nido/r.clj" "(ns nido.r (:require [nido.platform.io]))"
                          "src/nido/platform/io.clj" "(ns nido.platform.io)"})]
        (is (= {:ok []} (readings/check plain)))
        (is (fs/exists? (release/install-release! ps plain "r2" nil)))))
    (testing "a release whose readings pass is installed"
      (let [good (tree! {"resources/nido/readings.edn" (pr-str decl) "src/nido/r.clj" "(ns nido.r)"})]
        (is (fs/exists? (release/install-release! ps good "r3" nil)))))))

(deftest nido-declares-what-passes-and-refuses-what-l3-rewrites
  (is (= {:ok [:board :core :drain :parse :pipeline :recovery :relation :schedule :standing :ws-state]} (readings/check ".")))
  (let [d (readings/declaration ".")
        srcs (ck/sources "." "libraries" "resources" "src")]
    (doseq [[reading root] [[:the-pipelines-wrapper 'nido.coordinator.lane.pipeline]
                            [:the-board-wrapper 'nido.coordinator.work]]]
      (let [found (readings/refusals (assoc d :readings {reading {:roots [root]}}) srcs)]
        (is (some #(= :io-edge (:rule %)) found) (str reading))))
    (testing "murmur's vocabulary passes only by its declared exemption"
      (is (empty? (readings/refusals (assoc d :readings {:v {:roots '[nido.libraries.murmur.vocab]}}) srcs)))
      (is (seq (readings/refusals (assoc d :readings {:v {:roots '[nido.libraries.murmur.vocab]}} :resolve-exempt []) srcs))))))
