(ns nido.core.code-key-test
  "Code keys: a namespace's key moves with the source of every namespace its requires and literal
   resolves reach, and with the pins, and with nothing else."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.core.code-key :as ck]
            [nido.core.release :as release]))

(def ^:private tree
  {'nido.a "(ns nido.a (:require [nido.b :as b] [clojure.string :as str]))\n(defn f [] (b/g))"
   'nido.b "(ns nido.b)\n(defn g [] ((requiring-resolve 'nido.c/h)))"
   'nido.c "(ns nido.c)\n(defn h [] 1)"
   'nido.d "(ns nido.d (:require (nido [e :as e])))\n(defn k [s] ((requiring-resolve s)))"
   'nido.e "(ns nido.e)"})

(deftest edges-are-nido-requires-and-literal-resolves
  (let [g (ck/graph tree)]
    (is (= #{'nido.a 'nido.b 'nido.c} (ck/closure g 'nido.a)))
    (is (= #{'nido.d 'nido.e} (ck/closure g 'nido.d)) "a prefix list names each namespace in it")
    (testing "a resolve of a symbol computed at run time adds no edge"
      (is (= #{'nido.e} (get-in g ['nido.d :edges]))))))

(defn- edges [body] (get-in (ck/graph (assoc tree 'nido.x (str "(ns nido.x)\n" body))) ['nido.x :edges]))

(deftest every-literal-symbol-a-call-names-is-an-edge
  (testing "each argument of a require"
    (is (= '#{nido.b nido.c} (edges "(require 'nido.b 'nido.c)")))
    (is (= '#{nido.a nido.b nido.c nido.d nido.e}
           (edges "(clojure.core/require '[nido.a :as a] '(nido b [c :as c]) ['nido.d :as 'd]\n (quote nido.e) :reload)"))))
  (testing "the symbol a resolve is given, whatever precedes it"
    (is (= '#{nido.b} (edges "(ns-resolve *ns* 'nido.b/f)")))
    (is (= '#{nido.b} (edges "(ns-resolve 'nido.b 'f)")))
    (is (= '#{nido.b} (edges "(ns-resolve 'nido.b 'alias/f)")))
    (is (= '#{nido.b nido.c} (edges "#(resolve {} 'nido.b/f) @(requiring-resolve ; why\n `nido.c/h)")))
    (is (= '#{nido.b} (edges "(defmacro m [] `(do (require 'nido.b) ~(inc 1)))"))))
  (testing "whatever separates the call from its argument, or is on either"
    (doseq [body ["(require,'nido.b)" "(require;why\n 'nido.b)" "(require(quote nido.b))" "(require #_x 'nido.b)"
                  "(^:m require ^:m 'nido.b)" "(require '^:m nido.b)" "(resolve 'nido.b/f #?(:cljs x))"
                  "^{:k (require 'nido.b)} []"]]
      (is (= '#{nido.b} (edges body)) body)))
  (testing "a namespace outside nido.* that the sources hold, and what it reaches"
    (let [g (ck/graph (assoc tree
                             'helper "(ns helper (:require [nido.e]))"
                             'nido.x "(ns nido.x)\n(requiring-resolve 'helper/f)"
                             'nido.y "(ns nido.y (:require [helper]))"))]
      (is (= '#{nido.x helper nido.e} (ck/closure g 'nido.x)))
      (is (= '#{nido.y helper nido.e} (ck/closure g 'nido.y)) "a require of one is an edge too")))
  (testing "a symbol that names no namespace adds none"
    (is (empty? (edges "(resolve 'f)"))))
  (testing "a quoted value that is no symbol names no namespace"
    (doseq [v ["nil" "true" "false" "\"nido.b/f\"" ":nido.b/f" "1" "-1" "\\a" "[nido.b/f]"]]
      (is (= (if (= v "[nido.b/f]") '#{nido.b} #{}) (edges (str "(resolve '" v ")"))) v)))
  (testing "a resolve of a symbol computed at run time adds no edge but the namespace a literal names"
    (is (= '#{nido.b} (edges "(ns-resolve 'nido.b s) #(requiring-resolve %) (resolve (symbol \"a\" x))")))))

(deftest a-literal-handed-to-a-rebound-call-is-an-edge
  (testing "a prefix list, however it is quoted"
    (doseq [spec ["'(nido b)" "'(nido [b])" "'(nido [b :as x])" "'[nido b]" "'[nido [b :as x]]" "(quote (nido [b]))"
                  "( quote (nido b))" "['nido 'b]" "['nido '[b :as x]]" "'(nido #?@(:clj [b]))" "`(~'nido ~'b)"]
            call ["(let [r require] (r %s))" "(require %s)"]]
      (let [body (format call spec)]
        (is (= '#{nido.b} (edges body)) body))))
  (testing "a symbol, whatever lies between the quote and it"
    (doseq [q ["( quote nido.b/f)" "(\n quote nido.b/f)" "(,quote nido.b/f)" "(#_x quote nido.b/f)" "(^:m quote nido.b/f)"
               "' nido.b/f" "'#_x nido.b/f" "'#?(:cljs x) nido.b/f"]]
      (let [body (str "(let [r requiring-resolve] (r " q "))")]
        (is (= '#{nido.b} (edges body)) body))))
  (testing "the key moves with it"
    (doseq [body ["(let [r require] (r (quote (nido [b]))))" "(let [r requiring-resolve] (r ( quote nido.b/f)))"]]
      (let [t (assoc tree 'nido.x (str "(ns nido.x)\n" body))]
        (is (not= ((ck/code-keys t "p") 'nido.x)
                  ((ck/code-keys (assoc t 'nido.b "(ns nido.b) 2") "p") 'nido.x)) body))))
  (testing "a vector or list of symbols nothing quotes is none"
    (is (empty? (edges "(defn f [nido b] [nido b] (nido b))")))
    (is (empty? (edges "(defn f [nido b] ['x nido b])")))))

(deftest only-code-calls
  (doseq [body ["; (requiring-resolve 'nido.b/f)"
                "(def s \"a \\\" (requiring-resolve 'nido.b/f) (resolve x)\")"]]
    (is (empty? (edges body)) body))
  (testing "a form the reader would discard, or a branch no runtime of the release takes, may over-count"
    (doseq [body ["#_(requiring-resolve 'nido.b/f) #_ #_ (require 'nido.b) (resolve x) 1"
                  "#?(:cljs (require 'nido.b) :clj 1)"]]
      (is (contains? #{#{} '#{nido.b}} (edges body)) body)))
  (testing "a symbol quoted in a comment or quoted data is an edge, over-counting"
    (doseq [body ["(comment (require 'nido.b) (resolve x))"
                  "(clojure.core/comment (require 'nido.b) (resolve x))"
                  "(def form '(do (require 'nido.b) (resolve x)))"]]
      (is (= '#{nido.b} (edges body)) body)))
  (testing "and what follows one of them is still read"
    (is (= '#{nido.b} (edges "[\\\" \\( #\"\\\"(\" ::b/k #'x #:a{:b 1} #inst \"2026\" ^:m y] #?(:cljs 1 :clj (require 'nido.b))")))))

(deftest a-comment-and-a-space-end-where-the-reader-ends-them
  (doseq [body ["; why\r(require 'nido.b)" "#! why\r(require 'nido.b)" "; why\r\n(require 'nido.b)"
                "(require '[nido.b\u2003:as b])" "(require '[nido.b\u001c:as b])" "(require '\u2028nido.b)"]]
    (is (= '#{nido.b} (edges body)) (pr-str body))
    (let [t (assoc tree 'nido.x (str "(ns nido.x)\n" body))]
      (is (not= ((ck/code-keys t "p") 'nido.x)
                ((ck/code-keys (assoc t 'nido.b "(ns nido.b) 2") "p") 'nido.x)) (pr-str body))))
  (testing "what the comment holds before its line end is no code"
    (is (= '#{nido.c} (edges "; (require 'nido.b)\r(require 'nido.c)")))))

(deftest the-pins-hold-every-dependency-map-and-local-library
  (let [root (str (fs/create-temp-dir))
        away (str (fs/create-temp-dir))
        write (fn [dir f text] (let [p (fs/path dir f)] (fs/create-dirs (fs/parent p)) (spit (str p) text)))
        moves? (fn [dir f text]
                 (let [before (ck/pins root) old (when (fs/exists? (fs/path dir f)) (slurp (str (fs/path dir f))))]
                   (write dir f text)
                   (let [moved (not= before (ck/pins root))]
                     (if old (write dir f old) (fs/delete (fs/path dir f)))
                     (is (= before (ck/pins root)))
                     moved)))
        deps (fn [v alias-v] (pr-str {:deps {'demo/lib {:mvn/version v} 'in/lib {:local/root "libraries/in"} 'away/lib {:local/root away}}
                                      :aliases {:a {:extra-deps {'demo/lib {:mvn/version alias-v}}}
                                                :b {:extra-deps {'demo/lib {:mvn/version "9"}}}}}))]
    (write root "deps.edn" (deps "1" "2"))
    (write root "bb.edn" "{:deps {demo/lib {:mvn/version \"3\"}} :tasks {t (println 1)}}")
    (write root "libraries/in/deps.edn" "{:deps {next/lib {:local/root \"../next\"}}}")
    (write root "libraries/in/src/in.clj" "(ns in)")
    (write root "libraries/next/src/next.clj" "(ns next)")
    (write away "src/away.clj" "(ns away)")
    (testing "a library pinned in several maps is pinned by each"
      (is (moves? root "deps.edn" (deps "1.1" "2")))
      (is (moves? root "deps.edn" (deps "1" "2.1")))
      (is (moves? root "bb.edn" "{:deps {demo/lib {:mvn/version \"3.1\"}} :tasks {t (println 1)}}")))
    (testing "a bb.edn whose tasks hold forms edn refuses still pins its dependency maps and local libraries"
      (let [bb (fn [v task] (str "{:tasks {t " task " u {:extra-deps {u/lib {:mvn/version \"" v "\"}} :task (f)}}\n"
                                 " :deps {demo/lib #:mvn{:version \"" v "\"} bb/lib {:local/root \"libraries/bb\"}}}"))
            task "(run! #(println % #\"\\d}\" @x #'y) '[{:deps {no/lib {:mvn/version \"1\"}}}])"
            old (slurp (str (fs/path root "bb.edn")))]
        (write root "libraries/bb/src/bb.clj" "(ns bb)")
        (write root "bb.edn" (bb "1" task))
        (is (moves? root "bb.edn" (bb "2" task)))
        (is (moves? root "libraries/bb/src/bb.clj" "(ns bb) 1"))
        (is (not (moves? root "bb.edn" (bb "1" "(run! #(prn %) '[{:deps {no/lib {:mvn/version \"2\"}}}])"))))
        (write root "bb.edn" old)))
    (testing "the source of a library inside the root, outside it, and reached through another"
      (is (moves? root "libraries/in/src/in.clj" "(ns in) 1"))
      (is (moves? away "src/away.clj" "(ns away) 1"))
      (is (moves? root "libraries/next/src/next.clj" "(ns next) 1")))
    (testing "a dependency coordinate a local library's own deps.edn declares"
      (is (moves? root "libraries/in/deps.edn"
                  "{:deps {next/lib {:local/root \"../next\"} other/lib {:mvn/version \"2\"}}}")))
    (testing "nothing else"
      (is (not (moves? root "bb.edn" "{:tasks {t (println 2)} :deps {demo/lib {:mvn/version \"3\"}}}")))
      (is (not (moves? away "README.md" "words"))))))

(deftest a-key-moves-with-its-closure-and-the-pins-alone
  (let [k (ck/code-keys tree "pins")]
    (testing "a changed body anywhere in the closure moves the key, a literal-resolve edge included"
      (is (not= (k 'nido.a) ((ck/code-keys (assoc tree 'nido.b "(ns nido.b)\n(defn g [] 2)") "pins") 'nido.a)))
      (is (not= (k 'nido.a) ((ck/code-keys (assoc tree 'nido.c "(ns nido.c)\n(defn h [] 2)") "pins") 'nido.a))))
    (testing "a change outside the closure moves none of its keys"
      (let [k' (ck/code-keys (assoc tree 'nido.e "(ns nido.e)\n(def x 1)") "pins")]
        (is (= (select-keys k '[nido.a nido.b nido.c]) (select-keys k' '[nido.a nido.b nido.c])))
        (is (not= (k 'nido.d) (k' 'nido.d)))))
    (testing "the pins move every key"
      (let [k' (ck/code-keys tree "other pins")]
        (is (every? #(not= (k %) (k' %)) (keys tree)))))))

(deftest the-tree-keys-a-reading-by-what-it-reaches
  (let [srcs (ck/sources ".")
        g (ck/graph srcs)
        k (ck/code-keys srcs (ck/pins "."))]
    (is (= '#{nido.core.domain nido.core.fold nido.core.job nido.core.landing nido.core.policy nido.core.rebase nido.core.streams} (ck/closure g 'nido.core.fold)))
    (is (contains? srcs 'nido.ui.catalog))
    (is (not (contains? (ck/closure g 'nido.core.fold) 'nido.ui.catalog)))
    (testing "the pipeline lane reaches nido.core.store through a literal resolve"
      (is (contains? (ck/closure g 'nido.coordinator.lane.pipeline) 'nido.core.store)))
    (testing "a call this namespace's docstring shows is no edge of it"
      (is (= '#{nido.core.code-key} (ck/closure g 'nido.core.code-key))))
    (testing "a change to a namespace the fold reaches moves its key; one to a namespace it does not, none"
      (is (not= (k 'nido.core.fold)
                ((ck/code-keys (update srcs 'nido.core.policy str "\n(def changed 1)") (ck/pins ".")) 'nido.core.fold)))
      (is (= (k 'nido.core.fold)
             ((ck/code-keys (update srcs 'nido.ui.catalog str "\n(def changed 1)") (ck/pins ".")) 'nido.core.fold))))))

(deftest a-release-records-its-code-keys-at-install
  (let [from (str (fs/create-temp-dir))
        home (str (fs/create-temp-dir))
        _ (spit (str (fs/path from "deps.edn")) "{:deps {a/b {:mvn/version \"1\"}}}")
        _ (fs/create-dirs (fs/path from "src/nido"))
        _ (spit (str (fs/path from "src/nido/x.clj")) "(ns nido.x (:require [nido.y]))")
        _ (spit (str (fs/path from "src/nido/y.clj")) "(ns nido.y)")
        _ (fs/create-dirs (fs/path from "libraries/l/src/nido/libraries"))
        _ (spit (str (fs/path from "libraries/l/src/nido/libraries/l.clj")) "(ns nido.libraries.l)")
        rel (release/install-release! (release/paths home) from "r1" nil)]
    (is (= (ck/of-tree from) (release/release-code-keys rel)))
    (is (= '#{nido.x nido.y nido.libraries.l} (set (keys (release/release-code-keys rel))))
        "a library the release carries is keyed with the rest")
    (testing "a release from before releases recorded them answers nil"
      (is (nil? (release/release-code-keys (str (fs/create-temp-dir))))))))

(deftest a-call-through-an-alias-of-clojure-core-is-an-edge
  (let [t {'nido.x "(ns nido.x (:require [clojure.core :as c]))\n(defn f [] ((c/requiring-resolve 'nido.y/g)))"
           'nido.y "(ns nido.y)\n(defn g [] 1)"}]
    (is (contains? (get-in (ck/graph t) ['nido.x :edges]) 'nido.y))
    (is (not= ((ck/code-keys t "p") 'nido.x)
              ((ck/code-keys (assoc t 'nido.y "(ns nido.y)\n(defn g [] 2)") "p") 'nido.x)))))

(defn- edges-under
  "The edges of a nido.x whose ns form holds `clauses` and whose body is `body`."
  [clauses body]
  (get-in (ck/graph (assoc tree 'nido.x (str "(ns nido.x " clauses ")\n" body))) ['nido.x :edges]))

(deftest a-call-is-followed-however-the-ns-form-names-clojure-core
  (doseq [[clauses body]
          [["(:refer-clojure :rename {requiring-resolve rr})" "(rr 'nido.b/f)"]
           ["(:refer-clojure :only [defn require] :rename {require load-it})" "(load-it 'nido.b)"]
           ["(:refer-clojure :exclude [resolve])" "(require 'nido.b)"]
           ["(:refer-clojure :exclude [resolve])" "(clojure.core/resolve 'nido.b/f)"]
           ["(:refer-clojure :exclude [resolve]) (:require [clojure.core :refer [resolve] :rename {resolve r}])" "(r 'nido.b/f)"]
           ["(:require [clojure.core :refer :all :as c])" "(c/resolve 'nido.b/f)"]
           ["(:require [clojure.core :as-alias c])" "(c/resolve 'nido.b/f)"]
           ["(:require (clojure [string :as str] [core :as c]))" "(c/resolve 'nido.b/f)"]
           ["(:use [clojure.core :rename {resolve r}])" "(r 'nido.b/f)"]]]
    (is (= '#{nido.b} (edges-under clauses body)) (str clauses " " body)))
  (testing "a literal symbol is an edge whatever the ns form makes of the call it is handed to"
    (doseq [[clauses body] [["(:refer-clojure :exclude [resolve])" "(resolve 'nido.b/f)"]
                            ["(:refer-clojure :only [defn])" "(resolve 'nido.b/f)"]
                            ["(:refer-clojure :rename {resolve r})" "(resolve 'nido.b/f)"]
                            ["(:require [clojure.core :as c])" "(c/comment (require 'nido.b))"]
                            ["(:refer-clojure :rename {comment aside})" "(aside (require 'nido.b))"]
                            ["(:refer-clojure :exclude [comment])" "(comment (require 'nido.b))"]
                            ["" "(let [comment identity] (comment (requiring-resolve 'nido.b/f)))"]
                            ["(:refer-clojure :exclude [resolve]) (:use clojure.core)" "(resolve 'nido.b/f)"]]]
      (is (= '#{nido.b} (edges-under clauses body)) (str clauses " " body))))
  (testing "the key moves with what a renamed call reaches"
    (let [t (assoc tree 'nido.x "(ns nido.x (:refer-clojure :rename {requiring-resolve rr}))\n(rr 'nido.b/f)")]
      (is (not= ((ck/code-keys t "p") 'nido.x)
                ((ck/code-keys (assoc t 'nido.b "(ns nido.b) 2") "p") 'nido.x))))))

(deftest every-namespace-an-ns-form-loads-is-an-edge
  (doseq [clause ["(:require nido.b)" "(:require [nido.b])" "(:require (nido b))" "(:require (nido [b :as x]))"
                  "(:require [nido b])" "(:require [nido [b :as x]])" "(:use nido.b)" "(:use [nido.b :only [c]])"
                  "(:require [nido.b :refer [c]])"]]
    (is (= '#{nido.b} (edges-under clause "")) clause)))

(deftest a-local-librarys-deps-edn-is-pinned-by-what-it-says
  (let [root (str (fs/create-temp-dir))
        pins-with (fn [own] (spit (str (fs/path root "lib/deps.edn")) own) (ck/pins root))]
    (fs/create-dirs (fs/path root "lib"))
    (spit (str (fs/path root "deps.edn")) "{:deps {l/lib {:local/root \"lib\"}}}")
    (let [before (pins-with "{:paths [\"src\"] :deps {a/a {:git/url \"u\" :git/sha \"1\"} b/b {:mvn/version \"1\"}}}")]
      (is (= before (pins-with "{:deps {b/b {:mvn/version \"1\"}\n a/a {:git/sha \"1\" :git/url \"u\"}} :paths [\"src\"]}")))
      (is (not= before (pins-with "{:paths [\"src\"] :deps {a/a {:git/url \"u\" :git/sha \"2\"} b/b {:mvn/version \"1\"}}}"))))))

(deftest the-pins-do-not-move-with-the-order-a-map-is-written-in
  (let [root (str (fs/create-temp-dir))
        write (fn [f text] (let [p (fs/path root f)] (fs/create-dirs (fs/parent p)) (spit (str p) text)))]
    (write "libraries/a/deps.edn" "{:deps {c/lib {:local/root \"../c\"}}}")
    (write "libraries/b/deps.edn" "{:deps {c/lib {:local/root \"../c\"}}}")
    (write "libraries/c/src/c.clj" "(ns c)")
    (write "deps.edn" "{:deps {a/lib {:local/root \"libraries/a\"} b/lib {:local/root \"libraries/b\"}}}")
    (let [before (ck/pins root)]
      (write "deps.edn" "{:deps {b/lib {:local/root \"libraries/b\"} a/lib {:local/root \"libraries/a\"}}}")
      (is (= before (ck/pins root))))))

(deftest a-library-a-local-library-reaches-under-an-alias-is-pinned
  (let [root (str (fs/create-temp-dir))
        write (fn [f text] (let [p (fs/path root f)] (fs/create-dirs (fs/parent p)) (spit (str p) text)))]
    (write "deps.edn" "{:deps {a/lib {:local/root \"libraries/a\"}}}")
    (write "libraries/a/deps.edn" "{:aliases {:dev {:extra-deps {b/lib {:local/root \"../../b\"}}}}}")
    (write "b/src/b.clj" "(ns b)")
    (let [before (ck/pins root)]
      (write "b/src/b.clj" "(ns b) 1")
      (is (not= before (ck/pins root))))))

(deftest a-source-is-read-as-every-runtime-that-loads-it-reads-it
  (doseq [[body es] [["#?(:bb (require 'nido.b) :clj nil)" '#{nido.b}]
                     ["#?(:clj nil :bb (require 'nido.b))" '#{}]
                     ["#?(:bb (require 'nido.b) :clj (require 'nido.c))" '#{nido.b nido.c}]
                     ["#?(:bb (require 'nido.b) :default (require 'nido.c) :clj (require 'nido.d))" '#{nido.b nido.c}]
                     ["(require '#?(:bb nido.b :clj nido.c))" '#{nido.b nido.c}]
                     ["(require '(nido #?@(:bb [b] :clj [c])))" '#{nido.b nido.c}]
                     ["(require '#?(:clj nido.c) nido.b)" '#{nido.c}]]]
    (is (every? (edges body) es) body))
  (is (= '#{nido.b nido.c} (edges-under "(:require #?(:bb [nido.b] :clj [nido.c]))" "")))
  (let [t (assoc tree 'nido.x "(ns nido.x) #?(:bb (require 'nido.b) :clj nil)")]
    (is (not= ((ck/code-keys t "p") 'nido.x)
              ((ck/code-keys (assoc t 'nido.b "(ns nido.b) 2") "p") 'nido.x)))))

(deftest an-ns-form-counts-however-it-is-written-and-wherever-it-stands
  (let [root (str (fs/create-temp-dir))
        write (fn [f text] (let [p (fs/path root "src" f)] (fs/create-dirs (fs/parent p)) (spit (str p) text)))]
    (write "demo/b.clj" "(ns demo.b)")
    (doseq [text ["(clojure.core/ns demo.a (:require [demo.b]))"
                  "(set! *warn-on-reflection* true)\n(ns demo.a (:require [demo.b]))"
                  "(do (ns ^{:doc \"a\"} demo.a \"doc\" {:author 1} (:use demo.b)))"
                  "#?(:bb (ns demo.a (:require [demo.b])) :clj (ns demo.a))"
                  "(ns demo.a [:require demo.b])"
                  "(ns demo.a (:require [demo.b :as b]) (:import #=(f)))"
                  "(ns demo.other) (ns demo.a (:require [demo.b]))"]]
      (write "demo/a.clj" text)
      (let [srcs (ck/sources root)]
        (is (= text (srcs 'demo.a)) text)
        (is (every? (ck/closure (ck/graph srcs) 'demo.a) '#{demo.a demo.b}) text)
        (is (not= ((ck/code-keys srcs "p") 'demo.a)
                  ((ck/code-keys (assoc srcs 'demo.b "(ns demo.b) 2") "p") 'demo.a)) text)))
    (testing "a quoted ns form declares no namespace"
      (write "demo/a.clj" "(ns demo.a) (def form '(ns demo.b))")
      (is (= "(ns demo.b)" ((ck/sources root) 'demo.b))))
    (testing "a namespace two files declare moves with either"
      (write "demo/a.clj" "(ns demo.a)")
      (write "demo/a.bb" "(ns demo.a (:require [demo.b]))")
      (let [k (ck/code-keys (ck/sources root) "p")]
        (is (= '#{demo.a demo.b} (ck/closure (ck/graph (ck/sources root)) 'demo.a)))
        (doseq [f ["demo/a.clj" "demo/a.bb"]]
          (let [old (slurp (str (fs/path root "src" f)))]
            (write f (str old " 1"))
            (is (not= (k 'demo.a) ((ck/code-keys (ck/sources root) "p") 'demo.a)) f)
            (write f old)))))))

(deftest a-symbol-the-forms-around-it-hide-is-still-an-edge
  (doseq [body ["(def targets '#:é{:f nido.b/f})" "(def targets '#:+{:f nido.b/f})" "(defn f [] nido.b/f)"]]
    (is (contains? (edges body) 'nido.b) body))
  (testing "a namespace whose whole name is a sign or a dot, and the key with it"
    (doseq [n ["+" "-" "." "-a" "+é" ".5"]
            body ["(def targets '#:é{:f %s})" "(def targets '#:+{:f %s})" "(def target '%s)" "(def target '%s/f)" "[%s]"]
            :let [body (format body n)
                  t (assoc tree 'nido.x (str "(ns nido.x)\n" body) (symbol n) (str "(ns " n ")"))]]
      (is (contains? (ck/closure (ck/graph t) 'nido.x) (symbol n)) body)
      (is (not= ((ck/code-keys t "p") 'nido.x)
                ((ck/code-keys (update t (symbol n) str " 2") "p") 'nido.x)) body)))
  (testing "a prefix list under a namespaced map whose prefix is any symbol"
    (doseq [p ["é" "+" "a*b" ":é"]
            :let [body (str "(def targets '#:" p "{:f (nido [b])})")]]
      (is (contains? (edges body) 'nido.b) body)))
  (testing "a signed number names nothing"
    (is (empty? (edges "[+1 -1 1]")))))
