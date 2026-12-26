(ns nido.platform.spawn-seam-test
  "No source outside the spawn seam names a var of it that could start a process past its entries.
   The SpawnSeam laws (`canvas.vocab.launch`) refuse it in a function or a method; a value or a
   registration of another namespace's is not extracted, so its source is read here."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.platform.launch :as launch]))

(def ^:private starts-nothing
  "The seam's private vars other namespaces may name: the reading of the Enclosure this process was
   started in. A public one is an entry, or reaches no process, by the laws."
  #{"inherited-enclosure"})

(defn- past-entries
  "Those of `named`, names of the seam's vars, that are neither public nor of `starts-nothing`."
  [named]
  (remove #(or (starts-nothing %) (contains? (ns-publics (:ns (meta #'launch/call!))) (symbol %))) named))

(defn- named-vars
  "The names after the seam's namespace, or an alias `source` requires it by, wherever `source` names
   a var of it: `#'launch/x`, `(var launch/x)`, or the symbol quoted for a resolve."
  [source]
  (let [aliases (map second (re-seq #"\[nido\.platform\.launch\s[^\]]*?:as(?:-alias)?\s+([^\s\]]+)" source))
        nss     (str/join "|" (map #(java.util.regex.Pattern/quote %) (cons "nido.platform.launch" aliases)))]
    (map second (re-seq (re-pattern (str "(?:'|\\(var\\s+|resolve\\s+`)(?:" nss ")/([^\\s()\\[\\]{}\"',;`]+)")) source))))

(defn- seams-own? [f] (str/ends-with? (str f) "nido/platform/launch.clj"))

(deftest no-source-outside-the-seam-names-a-var-of-it-that-could-start-a-process
  (is (= {} (into {} (for [f (cons "bb.edn" (map str (fs/glob "src" "**.{clj,cljc,bb}"))) :when (not (seams-own? f))
                           :let [found (past-entries (named-vars (slurp f)))] :when (seq found)]
                       [f (vec found)])))))

(deftest every-way-of-naming-one-is-read
  (let [ns-form "(ns a (:require [nido.platform.launch :as launch]))\n"]
    (doseq [form ["(def t {:run #'launch/run-call})"
                  "(def t [(var launch/run-call)])"
                  "(register! #'nido.platform.launch/run-call)"
                  "(def t (resolve 'nido.platform.launch/run-call))"
                  "(def t (requiring-resolve `launch/run-call))"
                  "(def t @#'launch/run-call)"]]
      (is (= ["run-call"] (past-entries (named-vars (str ns-form form)))) form))
    (is (= [] (named-vars (str ns-form "(launch/call! [\"true\"] {}) (def x \"launch/run-call\")")))
        "calling a public entry names no var")))
