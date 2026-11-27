(ns nido.ui.reload-test
  "The dashboard's in-place reload, over throwaway Surface namespaces on a classpath of the test's
   own: what is swept in and in which order, which defonce values survive, and what a failure and
   a name outside Surface answer."
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.ui.reload :as reload]))

(defn- fixture!
  "A classpath root holding three namespaces under nido.ui.<tag>.: base, top (which requires base
   and caches a value computed from it) and aside (which requires nothing of them). Answers
   {:tag :write! :nsym :dir}."
  []
  (let [tag  (str "rlfx" (str/replace (subs (str (random-uuid)) 0 8) #"[^a-z0-9]" "x"))
        root (fs/create-temp-dir {:prefix "nido-reload-"})
        dir  (fs/create-dirs (fs/path root "nido" "ui" tag))
        nsn  (fn [leaf] (symbol (str "nido.ui." tag "." leaf)))
        write! (fn write!
                 ([leaf body] (write! leaf "" body))
                 ([leaf requires body]
                  (spit (str (fs/path dir (str leaf ".clj")))
                        (str "(ns " (nsn leaf) " " requires ")\n" body))))]
    (cp/add-classpath (str root))
    {:tag tag :write! write! :nsym nsn :dir dir}))

(deftest a-reload-sweeps-dependents-after-what-they-require
  (let [{:keys [write! nsym]} (fixture!)
        base (nsym "base") top (nsym "top") aside (nsym "aside")]
    (write! "base" "(defn v [] 1)\n(defonce kept (atom :old))\n(defonce changed (atom :old))\n")
    (write! "top" (str "(:require [" base " :as b])") "(def cached (b/v))\n")
    (write! "aside" "(def stamp (Object.))\n")
    (doseq [n [base top aside]] (require n))
    (reload/remember-loaded!)
    (reset! @(ns-resolve base 'kept) :mutated)
    (let [stamp @(ns-resolve aside 'stamp)]
      (write! "base" "(defn v [] 2)\n(defonce kept (atom :old))\n(defonce changed (atom :new))\n")
      (let [r (reload/reload! [base])]
        (is (= {:reloaded [base top]} r)
            "the named namespace, then the loaded Surface namespace that requires it — and nothing else")
        (is (= 2 @(ns-resolve top 'cached))
            "a value a dependent computed from the old definition is computed again")
        (is (= :mutated @@(ns-resolve base 'kept))
            "a defonce whose form the landing left alone keeps its value")
        (is (= :new @@(ns-resolve base 'changed))
            "a defonce whose form changed is unmapped, so its new form takes effect")
        (is (identical? stamp @(ns-resolve aside 'stamp))
            "a namespace requiring none of them is not re-evaluated")))))

(deftest a-reload-that-throws-names-the-namespace
  (let [{:keys [write! nsym]} (fixture!)
        base (nsym "base")]
    (write! "base" "(def v 1)\n")
    (require base)
    (reload/remember-loaded!)
    (write! "base" "(def v (throw (ex-info \"boom\" {})))\n")
    (let [r (reload/reload! [base])]
      (is (= base (:failed r)))
      (is (str/includes? (:why r) "boom")))))

(deftest only-surface-namespaces-reload
  (testing "a name outside nido.ui. is refused before anything is re-evaluated"
    (let [r (reload/reload! ['clojure.string])]
      (is (= 'clojure.string (:failed r)))
      (is (= [] (:reloaded r))))))

(deftest a-namespace-not-loaded-is-left-unloaded
  (let [{:keys [write! nsym]} (fixture!)
        n (nsym "never")]
    (write! "never" "(def v 1)\n")
    (is (= {:reloaded []} (reload/reload! [n])))
    (is (nil? (find-ns n)))))

(deftest a-namespace-a-reload-first-loads-keeps-its-unchanged-defonces
  (testing "a dependency a landing gives an existing namespace is remembered as the reload loaded it,
            so the next reload unmaps only the defonces whose forms changed"
    (let [{:keys [write! nsym]} (fixture!)
          top (nsym "top") fresh (nsym "fresh")]
      (write! "top" "(def v 1)\n")
      (require top)
      (reload/remember-loaded!)
      (write! "fresh" "(defonce kept (atom :old))\n(def w 1)\n")
      (write! "top" (str "(:require [" fresh "])") "(def v 2)\n")
      (is (= {:reloaded [top]} (reload/reload! [top])))
      (reset! @(ns-resolve fresh 'kept) :mutated)
      (write! "fresh" "(defonce kept (atom :old))\n(def w 2)\n")
      (is (= {:reloaded [fresh top]} (reload/reload! [fresh])))
      (is (= 2 @(ns-resolve fresh 'w)))
      (is (= :mutated @@(ns-resolve fresh 'kept))
          "its unchanged defonce keeps the value it held"))))

(deftest a-reload-orders-through-a-namespace-it-first-loads
  (testing "a loaded namespace that now requires a new one, which requires another the landing
            changed, is reloaded after that one — so the new one loads against the new definitions"
    (let [{:keys [write! nsym]} (fixture!)
          a (nsym "a") b (nsym "b") z (nsym "z")]
      (write! "z" "(defn v [] 1)\n")
      (write! "a" "(def v 1)\n")
      (doseq [n [z a]] (require n))
      (reload/remember-loaded!)
      (write! "z" "(defn v [] 2)\n")
      (write! "b" (str "(:require [" z " :as z])") "(def cached (z/v))\n")
      (write! "a" (str "(:require [" b "])") "(def v 2)\n")
      (let [r (reload/reload! [a z])]
        (is (= {:reloaded [z a]} r))
        (is (= 2 @(ns-resolve b 'cached)))))))

(deftest an-unchanged-defonce-holding-reader-created-values-keeps-its-value
  (testing "a regex, a fn literal and a syntax-quote gensym read fresh each parse, so the form is
            compared by its source text — left alone, the defonce keeps its value"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")
          body (fn [v] (str "(defonce kept (atom {:p #\"x\" :f #(inc %) :q `(a# b)}))\n(def v " v ")\n"))]
      (write! "base" (body 1))
      (require base)
      (reload/remember-loaded!)
      (swap! @(ns-resolve base 'kept) assoc :mutated true)
      (write! "base" (body 2))
      (is (= {:reloaded [base]} (reload/reload! [base])))
      (is (= 2 @(ns-resolve base 'v)))
      (is (:mutated @@(ns-resolve base 'kept))))))

(deftest a-changed-defonce-inside-a-top-level-form-is-unmapped
  (testing "a defonce nested in a top-level do is seen, and a change to that form unmaps it"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(do (defonce state (atom :old)))\n(do (defonce kept (atom :old)))\n")
      (require base)
      (reload/remember-loaded!)
      (reset! @(ns-resolve base 'kept) :mutated)
      (write! "base" "(do (defonce state (atom :new)))\n(do (defonce kept (atom :old)))\n")
      (is (= {:reloaded [base]} (reload/reload! [base])))
      (is (= :new @@(ns-resolve base 'state)))
      (is (= :mutated @@(ns-resolve base 'kept))))))

(deftest a-sibling-or-quoted-form-changing-leaves-a-defonce-alone
  (testing "a defonce in a top-level do is its own form, and quoted data naming it is none"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")
          body (fn [v] (str "(do (defonce kept (atom :initial)) (def version " v "))\n"
                            "(defonce state (atom :initial))\n"
                            "(def example '(defonce state " v "))\n"))]
      (write! "base" (body 1))
      (require base)
      (reload/remember-loaded!)
      (reset! @(ns-resolve base 'kept) :mutated)
      (reset! @(ns-resolve base 'state) :mutated)
      (write! "base" (body 2))
      (is (= {:reloaded [base]} (reload/reload! [base])))
      (is (= 2 @(ns-resolve base 'version)))
      (is (= :mutated @@(ns-resolve base 'kept)))
      (is (= :mutated @@(ns-resolve base 'state))))))

(deftest a-dependent-through-a-cljc-namespace-is-swept-in
  (testing "a .cljc link contributes its requires, so what reaches through it is reloaded"
    (let [{:keys [write! nsym dir]} (fixture!)
          base (nsym "base") mid (nsym "mid") top (nsym "top")]
      (write! "base" "(defn v [] 1)\n")
      (spit (str (fs/path dir "mid.cljc"))
            (str "(ns " mid " (:require [" base " :as b]))\n(def cached (b/v))\n"))
      (write! "top" (str "(:require [" mid " :as m])") "(def cached m/cached)\n")
      (require top)
      (reload/remember-loaded!)
      (write! "base" "(defn v [] 2)\n")
      (is (= {:reloaded [base mid top]} (reload/reload! [base])))
      (is (= 2 @(ns-resolve top 'cached))))))

(deftest a-once-form-the-text-cannot-show-refuses-the-whole-reload
  (testing "a qualified top-level defonce is compared like a bare one"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(clojure.core/defonce state (atom :old))\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(clojure.core/defonce state (atom :new))\n")
      (is (= {:reloaded [base]} (reload/reload! [base])))
      (is (= :new @@(ns-resolve base 'state)))))
  (testing "a defonce wrapped in another form, or a top-level macro from outside clojure.core, refuses before any reload"
    (doseq [[label body] [["inside a let" "(let [x 1] (defonce state (atom x)))\n"]
                          ["inside a when" "(when true (defonce state (atom :v)))\n"]
                          ["in a defonce's body" "(defonce outer (do (defonce inner 1) 2))\n"]
                          ["a project macro" "(defmacro defstate [n v] `(defonce ~n ~v))\n(defstate state (atom :v))\n"]]]
      (let [{:keys [write! nsym]} (fixture!)
            base (nsym "base") top (nsym "top")]
        (write! "base" "(def v 1)\n")
        (write! "top" (str "(:require [" base "])") "(def seen 1)\n")
        (require top)
        (reload/remember-loaded!)
        (write! "base" (str "(def v 2)\n" body))
        (let [r (reload/reload! [base])]
          (is (= base (:failed r)) label)
          (is (= [] (:reloaded r)) label)
          (is (str/includes? (:why r) "defonce and defmulti") label)
          (is (= 1 @(ns-resolve base 'v)) (str label ": nothing was re-evaluated")))))))

(deftest a-macro-is-judged-by-what-the-reload-puts-in-force
  (testing "a Surface helper the landing turns into a macro refuses its callers, at the top level or nested"
    (doseq [[label call] [["at the top level" "(b/mk :new)\n"]
                          ["in a def's initializer" "(def value (b/mk :new))\n"]]]
      (let [{:keys [write! nsym]} (fixture!)
            base (nsym "base") top (nsym "top")]
        (write! "base" "(defn mk [v] v)\n")
        (write! "top" (str "(:require [" base " :as b])") "(defonce state :old)\n")
        (require top)
        (reload/remember-loaded!)
        (write! "base" "(defmacro mk [v] `(defonce ~'state ~v))\n")
        (write! "top" (str "(:require [" base " :as b])") call)
        (let [r (reload/reload! [base top])]
          (is (= top (:failed r)) label)
          (is (= [] (:reloaded r)) label)
          (is (= :old @(ns-resolve top 'state)) (str label ": nothing was re-evaluated"))))))
  (testing "a nested macro from outside clojure.core refuses, whatever it expands to: the check cannot expand it as loading does"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (symbol (str tag "lib.core"))
          top  (nsym "top")]
      (fs/create-dirs (fs/path (fs/parent (fs/parent dir)) ".." (str tag "lib")))
      (spit (str (fs/path (fs/parent (fs/parent dir)) ".." (str tag "lib") "core.clj"))
            (str "(ns " lib ")\n(defmacro once [v] `(defonce ~'saved ~v))\n(defmacro twice [v] `(* 2 ~v))\n"))
      (write! "top" (str "(:require [" lib " :as l])") "(def value (l/twice 1))\n")
      (require top)
      (reload/remember-loaded!)
      (write! "top" (str "(:require [" lib " :as l])") "(def value (l/twice 2))\n")
      (let [r (reload/reload! [top])]
        (is (= top (:failed r)))
        (is (= 2 @(ns-resolve top 'value)) "nothing was re-evaluated"))
      (write! "top" (str "(:require [" lib " :as l])") "(def value (l/once :new))\n")
      (let [r (reload/reload! [top])]
        (is (= top (:failed r)))
        (is (= 2 @(ns-resolve top 'value)) "nothing was re-evaluated")))))

(deftest what-loading-compiles-is-judged-whole
  (testing "a macro reached only through a clojure.core macro's expansion is judged"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib (symbol (str tag "xlib.core"))
          top (nsym "top")
          ldir (fs/path (fs/parent (fs/parent dir)) ".." (str tag "xlib"))]
      (fs/create-dirs ldir)
      (spit (str (fs/path ldir "core.clj"))
            (str "(ns " lib ")\n(defmacro once [v] `(defonce ~'saved ~v))\n"))
      (write! "top" (str "(:require [" lib " :as l])") "(def value 1)\n")
      (require top)
      (reload/remember-loaded!)
      (write! "top" (str "(:require [" lib " :as l])") "(def value (-> :new l/once))\n")
      (let [r (reload/reload! [top])]
        (is (= top (:failed r)))
        (is (= 1 @(ns-resolve top 'value)) "nothing was re-evaluated"))))
  (testing "a helper the landing makes a macro through its metadata refuses its callers"
    (doseq [[label helper] [["by ^:macro" "(defn ^:macro mk [_ _ v] (list 'clojure.core/defonce 'state v))\n"]
                            ["by an attribute map" "(defn mk {:macro true} [_ _ v] (list 'clojure.core/defonce 'state v))\n"]]
            [where caller] [["in another namespace" :other] ["in its own namespace" :own]]]
      (let [{:keys [write! nsym]} (fixture!)
            base (nsym "base") top (nsym "top")]
        (write! "base" "(defn mk [v] v)\n")
        (write! "top" (str "(:require [" base " :as b])") "(defonce state :old)\n")
        (require top)
        (reload/remember-loaded!)
        (if (= :own caller)
          (write! "top" (str "(:require [" base " :as b])") (str helper "(mk :new)\n"))
          (do (write! "base" helper)
              (write! "top" (str "(:require [" base " :as b])") "(b/mk :new)\n")))
        (let [r (reload/reload! [base top])]
          (is (= top (:failed r)) (str label ", " where))
          (is (= :old @(ns-resolve top 'state)) (str label ", " where ": nothing was re-evaluated"))))))
  (testing "a top-level call of a code evaluator refuses"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(def v 2)\n(eval '(defonce state :new))\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")))))

(deftest a-macro-made-any-way-a-definition-allows-refuses-its-callers
  (doseq [[label helper] [["by a trailing attribute map"
                           "(defn mk ([_ _] nil) ([_ _ v] (list 'clojure.core/defonce 'state v)) {:macro true})\n"]
                          ["by ^:macro on a def" "(def ^:macro mk (fn [_ _ v] (list 'clojure.core/defonce 'state v)))\n"]]]
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base") top (nsym "top")]
      (write! "base" "(defn mk [v] v)\n")
      (write! "top" (str "(:require [" base " :as b])") "(defonce state :old)\n")
      (require top)
      (reload/remember-loaded!)
      (write! "base" helper)
      (write! "top" (str "(:require [" base " :as b])") "(b/mk :new)\n")
      (let [r (reload/reload! [base top])]
        (is (#{base top} (:failed r)) label)
        (is (= [] (:reloaded r)) label)
        (is (= :old @(ns-resolve top 'state)) (str label ": nothing was re-evaluated"))))))

(deftest a-reference-to-code-that-loads-code-refuses-in-any-position
  (doseq [[label body] [["eval passed to apply" "(apply eval ['(defonce state :new)])\n"]
                        ["eval in a partial" "(def run! (partial eval))\n(run! '(defonce state :new))\n"]
                        ["eval through its var" "(#'clojure.core/eval '(defonce state :new))\n"]
                        ["eval reached by name" "((resolve 'eval) '(defonce state :new))\n"]
                        ["a require with :reload" "(require 'clojure.set :reload)\n"]
                        ["require passed to apply" "(apply require ['clojure.set :reload])\n"]
                        ["an ns form requiring with :reload" :ns]
                        ["an ns form loading a file" :ns-load]]]
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(def v 1)\n(defonce state :old)\n")
      (require base)
      (reload/remember-loaded!)
      (case body
        :ns      (write! "base" "(:require [clojure.set] :reload)" "(def v 2)\n(defonce state :old)\n")
        :ns-load (write! "base" "(:load \"/nido/ui/none\")" "(def v 2)\n(defonce state :old)\n")
        (write! "base" (str "(def v 2)\n" body)))
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)) label)
        (is (= 1 @(ns-resolve base 'v)) (str label ": nothing was re-evaluated")))))
  (testing "a local that shares a name with one of them is no reference to it"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(defn f [{:keys [load]}] load)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(defn f [{:keys [load]}] (let [eval load] (eval)))\n")
      (is (= {:reloaded [base]} (reload/reload! [base]))))))

(deftest every-symbol-is-judged-by-what-it-names-where-it-stands
  (testing "an evaluator renamed by :refer-clojure refuses"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(:refer-clojure :rename {eval evaluate})" "(def v 2)\n(def value (evaluate '(defonce state :new)))\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated"))))
  (testing "a library macro referred as defonce is no plain once-form"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (symbol (str tag "olib.core"))
          base (nsym "base")
          ldir (fs/path (fs/parent (fs/parent dir)) ".." (str tag "olib"))
          head (str "(:refer-clojure :exclude [defonce]) (:require [" lib " :refer [defonce]])")]
      (fs/create-dirs ldir)
      (spit (str (fs/path ldir "core.clj"))
            (str "(ns " lib " (:refer-clojure :exclude [defonce]))\n"
                 "(defmacro defonce [n v] `(do (clojure.core/defonce ~n ~v) (clojure.core/defonce ~'hidden ~v)))\n"))
      (write! "base" head "(def v 1)\n(defonce state :old)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" head "(def v 2)\n(defonce state :new)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= :old @(ns-resolve base 'hidden)) "nothing was re-evaluated"))))
  (testing "a nested symbol that names nothing refuses"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(def v 2)\n(def value (when false (mystery 1)))\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")))))

(deftest what-a-source-declares-is-judged-in-evaluation-order
  (testing "a macro called before its name is redefined refuses"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(def v 2)\n(defmacro mk [] '(clojure.core/defonce state :new))\n(mk)\n(defn mk [] nil)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated"))))
  (testing "a second ns form naming another namespace refuses"
    (let [{:keys [write! nsym tag]} (fixture!)
          base  (nsym "base")
          other (symbol (str tag "other.ns"))]
      (write! "base" "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" (str "(def v 2)\n(ns " other ")\n(def leaked 1)\n"))
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (nil? (find-ns other)) "nothing was evaluated in the other namespace"))
      ;; a loaded namespace whose source cannot be read refuses every later reload
      (write! "base" "(def v 1)\n"))))

(deftest a-dependent-declared-through-a-qualified-ns-is-swept-in
  (let [{:keys [write! nsym dir]} (fixture!)
        base (nsym "base") top (nsym "top")]
    (write! "base" "(defn v [] 1)\n")
    (spit (str (fs/path dir "top.clj"))
          (str "(clojure.core/ns " top " (:require [" base " :as b]))\n(def cached (b/v))\n"))
    (require top)
    (reload/remember-loaded!)
    (write! "base" "(defn v [] 2)\n")
    (is (= {:reloaded [base top]} (reload/reload! [base])))
    (is (= 2 @(ns-resolve top 'cached)))))

(deftest a-namespace-the-reload-first-loads-is-checked-before-anything-is-re-evaluated
  (testing "a new Surface dependency the reload would load is preflighted like the rest"
    (let [{:keys [write! nsym]} (fixture!)
          top (nsym "top") fresh (nsym "fresh")]
      (write! "top" "(def v 1)\n")
      (require top)
      (reload/remember-loaded!)
      (write! "fresh" "(:require [clojure.set] :reload)" "(def w 1)\n")
      (write! "top" (str "(:require [" fresh "])") "(def v 2)\n")
      (let [r (reload/reload! [top])]
        (is (= fresh (:failed r)))
        (is (= [] (:reloaded r)))
        (is (= 1 @(ns-resolve top 'v)) "nothing was re-evaluated")
        (is (nil? (find-ns fresh)) "nothing was loaded"))
      (write! "top" "(def v 1)\n")))
  (testing "a namespace outside Surface the reload would first load refuses"
    (let [{:keys [write! nsym tag]} (fixture!)
          top (nsym "top")
          lib (symbol (str tag "never.loaded"))]
      (write! "top" "(def v 1)\n")
      (require top)
      (reload/remember-loaded!)
      (write! "top" (str "(:require [" lib "])") "(def v 2)\n")
      (let [r (reload/reload! [top])]
        (is (= lib (:failed r)))
        (is (= 1 @(ns-resolve top 'v)) "nothing was re-evaluated"))
      (write! "top" "(def v 1)\n"))))

(deftest a-binding-is-judged-as-the-loader-puts-it-in-force
  (testing "a name a :use excludes names clojure.core's, not the library's"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (symbol (str tag "elib.core"))
          base (nsym "base")
          ldir (fs/path (fs/parent (fs/parent dir)) ".." (str tag "elib"))
          head (str "(:use [" lib " :exclude [eval]])")]
      (fs/create-dirs ldir)
      (spit (str (fs/path ldir "core.clj"))
            (str "(ns " lib " (:refer-clojure :exclude [eval]))\n(defn eval [x] x)\n"))
      (write! "base" head "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" head "(def v 2)\n(def value (eval '(defonce hidden :new)))\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated"))))
  (testing "a ns option the reload does not model refuses"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(:require [clojure.set :as s :unheard-of true])" "(def v 2)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated"))
      (write! "base" "(def v 1)\n")))
  (testing "a call before its landed definition meets the macro loaded now"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(def v 1)\n(defmacro mk [] '(clojure.core/defonce hidden :old))\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(def v 2)\n(mk)\n(defn mk [] nil)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")))))

(defn- macro-lib!
  "A namespace outside Surface, on the fixture's classpath, defining the macro mk, which defines a
   defonce. Answers its name."
  [dir tag]
  (let [lib  (symbol (str tag "mlib.core"))
        ldir (fs/path (fs/parent (fs/parent dir)) ".." (str tag "mlib"))]
    (fs/create-dirs ldir)
    (spit (str (fs/path ldir "core.clj"))
          (str "(ns " lib ")\n(defmacro mk [] '(clojure.core/defonce hidden :new))\n"))
    lib))

(deftest a-call-before-its-landed-definition-meets-the-binding-in-force
  (testing "a referred macro loaded now is the one a call before the definition expands"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (macro-lib! dir tag)
          base (nsym "base")
          head (str "(:require [" lib " :refer [mk]])")]
      (write! "base" head "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" head "(def v 2)\n(mk)\n(defn mk [] nil)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated"))))
  (testing "a macro the landed ns form refers is the one a call before the definition expands"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (macro-lib! dir tag)
          base (nsym "base")]
      (require lib)
      (write! "base" "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" (str "(:require [" lib " :refer [mk]])") "(def v 2)\n(mk)\n(defn mk [] nil)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated"))))
  (testing "clojure.core's code-reacher is the one a reference before its landed definition reaches"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(def v 2)\n(def value (eval '(defonce hidden :new)))\n(defn eval [x] x)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")))))

(deftest a-mapping-the-loaded-namespace-keeps-is-the-one-loading-meets
  (testing "a macro whose landed definition was removed is still the one a call meets"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")
          head "(:refer-clojure :exclude [inc])"]
      (write! "base" head "(def v 1)\n(defmacro inc [_] '(clojure.core/defonce hidden :new))\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" head "(def v 2)\n(inc 1)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")
        (is (nil? (ns-resolve base 'hidden)) "no defonce was made"))))
  (testing "a name the landed ns form no longer refers still names what the loaded one referred"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (macro-lib! dir tag)
          base (nsym "base")]
      (write! "base" (str "(:require [" lib " :refer [mk]])") "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" (str "(:require [" lib "])") "(def v 2)\n(mk)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated"))))
  (testing "an alias the landed ns form drops still names what the loaded one aliased"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (macro-lib! dir tag)
          base (nsym "base")]
      (write! "base" (str "(:require [" lib " :as m])") "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(def v 2)\n(m/mk)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")))))

(deftest a-namespace-whose-loaded-once-forms-are-unknown-refuses
  (testing "a baseline remember-loaded! could not take refuses the reload, leaving every defonce"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(def v 1)\n(defonce kept (atom :initial))\n(when false (defonce hidden nil))\n")
      (require base)
      (reload/remember-loaded!)
      (reset! @(ns-resolve base 'kept) :mutated)
      (write! "base" "(def v 2)\n(defonce kept (atom :initial))\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= [] (:reloaded r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")
        (is (= :mutated @@(ns-resolve base 'kept)) "the unchanged defonce kept its value")))))

(deftest a-namespace-that-exists-but-was-never-loaded-is-a-first-load
  (testing "an outside-Surface library whose namespace exists unloaded refuses the reload that would load it"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (symbol (str tag "olib.core"))
          ldir (fs/path (fs/parent (fs/parent dir)) ".." (str tag "olib"))
          base (nsym "base")]
      (fs/create-dirs ldir)
      (spit (str (fs/path ldir "core.clj")) (str "(ns " lib ")\n(def evaluated true)\n"))
      (create-ns lib)
      (write! "base" "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" (str "(:require [" lib " :as o])") "(def v 2)\n")
      (let [r (reload/reload! [base])]
        (is (= lib (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")
        (is (nil? (ns-resolve lib 'evaluated)) "the library outside Surface was not evaluated")))))

(deftest a-macro-from-outside-clojure-core-is-never-expanded-by-the-check
  (testing "a nested library macro whose expansion reads &env refuses, rather than be judged by an expansion loading does not make"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (symbol (str tag "envlib.core"))
          ldir (fs/path (fs/parent (fs/parent dir)) ".." (str tag "envlib"))
          base (nsym "base")
          head (str "(:require [" lib " :as m])")]
      (fs/create-dirs ldir)
      (spit (str (fs/path ldir "core.clj"))
            (str "(ns " lib ")\n(defmacro mk [v] (when (contains? &env 'x) (list 'clojure.core/defonce 'state v)))\n"))
      (require lib)
      (write! "base" head "(def v 1)\n(defn f [] (let [x 1] (m/mk :old)))\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" head "(def v 2)\n(defn f [] (let [x 1] (m/mk :new)))\n")
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")))))

(deftest a-core-function-not-known-safe-refuses
  (testing "a load-time refer that changes what a later call names refuses the reload"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (macro-lib! dir tag)
          base (nsym "base")]
      (require lib)
      (write! "base" "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" (str "(def v 2)\n(refer '" lib " :only '[mk])\n(mk)\n(ns-unmap *ns* 'mk)\n(defn mk [] nil)\n"))
      (let [r (reload/reload! [base])]
        (is (= base (:failed r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")
        (is (nil? (ns-resolve base 'hidden)) "no defonce was made")))))

(deftest a-once-form-the-landing-removed-is-unmapped
  (testing "a defonce deleted by the landing no longer maps its old value"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (write! "base" "(def v 1)\n(defonce state :old)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" "(def v 2)\n")
      (is (= {:reloaded [base]} (reload/reload! [base])))
      (is (= 2 @(ns-resolve base 'v)))
      (is (nil? (ns-resolve base 'state)) "the removed defonce is unmapped"))))
