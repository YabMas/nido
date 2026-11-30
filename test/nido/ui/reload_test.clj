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
  (testing "a name outside Surface is refused before anything is re-evaluated"
    (let [r (reload/reload! ['clojure.string])]
      (is (= 'clojure.string (:refused r)))
      (is (not (contains? r :reloaded)) "a refusal is not a confirmation"))))

(deftest the-reload-never-re-evaluates-itself
  (testing "a reload naming nido.ui.reload is refused before anything is re-evaluated: re-evaluating
            it would replace the records of the loaded defonce forms and the steps the rest of the
            sweep runs on, so a dependent's unchanged defonce would be unmapped"
    (reload/remember-loaded!)
    (let [kept @#'reload/loaded-forms
          r    (reload/reload! ['nido.ui.reload])]
      (is (= 'nido.ui.reload (:refused r)))
      (is (not (contains? r :reloaded)) "a refusal is not a confirmation")
      (is (identical? kept @#'reload/loaded-forms) "its tracking state is the one it had"))))

(deftest a-namespace-the-dashboard-never-loaded-is-left-out
  (testing "a named namespace the dashboard never loaded is skipped, with nothing restarted for it —
            whatever its shape or its requires, since it is never read"
    (let [{:keys [write! nsym]} (fixture!)
          n (nsym "never")]
      (write! "never" "(:require [some.library.never.loaded])" "(def v 1)\n(println :side-effect)\n")
      (is (= {:reloaded []} (reload/reload! [n])))
      (is (nil? (find-ns n))))))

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

(deftest a-dependent-declared-through-a-qualified-ns-is-refused
  (testing "a qualified ns head is out of shape, so a sweep that reads it refuses before anything is re-evaluated"
    (let [{:keys [write! nsym dir]} (fixture!)
          base (nsym "base") top (nsym "top")]
      (write! "base" "(defn v [] 1)\n")
      (spit (str (fs/path dir "top.clj"))
            (str "(clojure.core/ns " top " (:require [" base " :as b]))\n(def cached (b/v))\n"))
      (require top)
      (reload/remember-loaded!)
      (write! "base" "(defn v [] 2)\n")
      (let [r (reload/reload! [base])]
        (is (= top (:refused r)))
        (is (= 1 (@(ns-resolve base 'v))) "nothing was re-evaluated"))
      (write! "top" (str "(:require [" base " :as b])") "(def cached (b/v))\n"))))

(deftest a-namespace-the-reload-first-loads-is-checked-before-anything-is-re-evaluated
  (testing "a new Surface dependency out of shape refuses"
    (let [{:keys [write! nsym]} (fixture!)
          top (nsym "top") fresh (nsym "fresh")]
      (write! "top" "(def v 1)\n")
      (require top)
      (reload/remember-loaded!)
      (write! "fresh" "(:require [clojure.set] :reload)" "(def w 1)\n")
      (write! "top" (str "(:require [" fresh "])") "(def v 2)\n")
      (let [r (reload/reload! [top])]
        (is (= fresh (:refused r)))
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
        (is (= lib (:refused r)))
        (is (= 1 @(ns-resolve top 'v)) "nothing was re-evaluated"))
      (write! "top" "(def v 1)\n"))))

(deftest a-namespace-whose-loaded-defonce-forms-are-not-recorded-refuses
  (testing "a namespace loaded after the record was taken refuses the reload, leaving every defonce"
    (let [{:keys [write! nsym]} (fixture!)
          base (nsym "base")]
      (reload/remember-loaded!)
      (write! "base" "(def v 1)\n(defonce kept (atom :initial))\n")
      (require base)
      (reset! @(ns-resolve base 'kept) :mutated)
      (write! "base" "(def v 2)\n(defonce kept (atom :initial))\n")
      (let [r (reload/reload! [base])]
        (is (= base (:refused r)))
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
        (is (= lib (:refused r)))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated")
        (is (nil? (ns-resolve lib 'evaluated)) "the library outside Surface was not evaluated")))))

(deftest a-source-out-of-shape-refuses-the-whole-reload
  (testing "a landed source that breaks the shape refuses before any namespace is re-evaluated"
    (doseq [[label body] [["a defonce inside a let" "(let [x 1] (defonce state (atom x)))\n"]
                          ["a defonce inside a top-level do" "(do (defonce state (atom :v)))\n"]
                          ["a defonce in a defonce's body" "(defonce outer (do (defonce inner 1) 2))\n"]
                          ["a qualified defonce" "(clojure.core/defonce state (atom :v))\n"]
                          ["a macro definition" "(defmacro defstate [n v] `(defonce ~n ~v))\n"]
                          ["a top-level call" "(println :loaded)\n"]
                          ["a namespace switch" "(in-ns 'user)\n"]
                          ["a runtime require" "(require 'clojure.set)\n"]]]
      (let [{:keys [write! nsym]} (fixture!)
            base (nsym "base") top (nsym "top")]
        (write! "base" "(def v 1)\n")
        (write! "top" (str "(:require [" base "])") "(def seen 1)\n")
        (require top)
        (reload/remember-loaded!)
        (write! "base" (str "(def v 2)\n" body))
        (let [r (reload/reload! [base])]
          (is (= base (:refused r)) label)
          (is (not (contains? r :reloaded)) label)
          (is (= 1 @(ns-resolve base 'v)) (str label ": nothing was re-evaluated")))
        (write! "base" "(def v 1)\n")))))

(deftest a-top-level-call-of-a-non-core-macro-is-refused
  (testing "a library macro called at the top level is refused by the shape, whatever it expands to"
    (let [{:keys [write! nsym dir tag]} (fixture!)
          lib  (symbol (str tag "mlib.core"))
          ldir (fs/path (fs/parent (fs/parent dir)) ".." (str tag "mlib"))
          base (nsym "base")
          head (str "(:require [" lib " :as m])")]
      (fs/create-dirs ldir)
      (spit (str (fs/path ldir "core.clj"))
            (str "(ns " lib ")\n(defmacro mk [v] (list 'def 'made v))\n"))
      (require lib)
      (write! "base" head "(def v 1)\n")
      (require base)
      (reload/remember-loaded!)
      (write! "base" head "(def v 2)\n(m/mk :new)\n")
      (let [r (reload/reload! [base])]
        (is (= base (:refused r)))
        (is (str/includes? (:why r) "m/mk"))
        (is (= 1 @(ns-resolve base 'v)) "nothing was re-evaluated"))
      (write! "base" head "(def v 1)\n"))))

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
