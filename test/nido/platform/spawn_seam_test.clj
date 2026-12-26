(ns nido.platform.spawn-seam-test
  "No source outside the spawn seam names a var of it that could start a process past its entries.
   The SpawnSeam laws (`canvas.vocab.launch`) refuse it in a function or a method; a value or a
   registration of another namespace's is not extracted, so its source is read here."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.platform.launch :as launch]
            [rewrite-clj.node :as node]
            [rewrite-clj.parser :as parser]))

(def ^:private starts-nothing
  "The seam's private vars other namespaces may name: the reading of the Enclosure this process was
   started in. A public one is an entry, or reaches no process, by the laws."
  #{"inherited-enclosure"})

(defn- past-entries
  "Those of `named` that reach past the seam's entries: a private var of the seam's that is not of
   `starts-nothing`, and the namespace itself, from which every private var is within reach."
  [named]
  (let [seam (:ns (meta #'launch/call!))
        past (into #{(str seam)}
                   (remove (into starts-nothing (map str (keys (ns-publics seam)))))
                   (map str (keys (ns-interns seam))))]
    (filter past named)))

(defn- without-comments
  "`source` with each comment gone, so none splits a libspec; a `;` in a string or a character stays."
  [source]
  (str/replace source #"(?s)\"[^\"\\]*+(?:\\.[^\"\\]*+)*+\"|\\.|;[^\n]*"
               #(if (str/starts-with? % ";") "" %)))

(defn- docstring-of
  "The node among `forms`, those of a list, that is its docstring: the string after the name that a `ns`
   or a definition opens with, where a value follows it; nil where it has none. The string a `def`
   gives as its value is no docstring."
  [forms]
  (let [[head named doc & more] forms]
    (when (and named doc more (= :token (node/tag head))
               (re-matches #"ns|def(?:n-?|macro|multi|once|protocol|record|type)?" (node/string head))
               (#{:token :multi-line} (node/tag doc))
               (str/starts-with? (node/string doc) "\""))
      doc)))

(defn- without-docs
  "Node `n` with every docstring in it an empty string, one given as `:doc` in metadata too."
  [n]
  (if-not (node/inner? n)
    n
    (let [forms (remove node/whitespace-or-comment? (node/children n))
          docs  (case (node/tag n)
                  :list [(docstring-of forms)]
                  :meta (when (= :map (node/tag (first forms)))
                          (for [[k v] (partition 2 (remove node/whitespace-or-comment? (node/children (first forms))))
                                :when (= ":doc" (node/string k))] v))
                  nil)
          doc?  (fn [c] (some #(identical? c %) docs))
          bare  (fn [c] (if (doc? c) (node/string-node "") c))]
      (node/replace-children
       n (map (fn [c] (without-docs (if (and (= :meta (node/tag n)) (= :map (node/tag c)))
                                      (node/replace-children c (map bare (node/children c)))
                                      (bare c))))
              (node/children n))))))

(defn- named-vars
  "What `source` names of the seam, by the seam's namespace or an alias it requires it by: the name
   of a var, written any way at all — plainly, since Babashka lets any namespace read a private var
   so, or as `#'launch/x`, quoted, in a string — or listed in a `:refer` or an `:only`; and, where it
   takes the namespace whole — `:refer :all`, `use`, or its name alone as `ns-resolve`, `ns-interns`
   or `alias` is handed it, or a string a var's name is built on — the namespace's own name, since
   any var is within reach from there. A keyword, a comment or a docstring names no var."
  [source]
  (let [source   (without-comments source)
        within   "(?:[^\\[\\]]|\\[[^\\[\\]]*\\])*?"  ; a libspec's options, a :refer vector among them
        libspec  (str "(?:\\[nido\\.platform\\.launch|[\\[(]nido\\.platform\\s" within "\\[launch)\\s" within)
        ends     "(?![\\w./*+!?<>=-])"
        aliases  (map second (re-seq (re-pattern (str libspec ":as(?:-alias)?\\s+([^\\s\\[\\]()]+)")) source))
        referred (map second (re-seq (re-pattern (str libspec ":(?:refer|only)\\s+(:all|\\[[^\\]]*\\]|\\([^)]*\\))")) source))
        used     (re-seq (re-pattern (str "\\(:?use\\s(?:[^()]|\\([^()]*\\))*?\\(?nido\\.platform(?:\\.launch" ends
                                          "|\\s(?:[^()]|\\([^()]*\\))*?\\blaunch" ends ")"))
                         source)
        nss      (str/join "|" (map #(java.util.regex.Pattern/quote %) (cons "nido.platform.launch" aliases)))]
    (concat
     (map second (re-seq (re-pattern (str "(?<![\\w./*+!?<>=:-])(?:" nss ")/([^\\s()\\[\\]{}\"',;`]+)")) source))
     (mapcat #(if (= ":all" %) ["nido.platform.launch"] (re-seq #"[^\s()\[\],]+" %)) referred)
     (map (constantly "nido.platform.launch") used)
     (map second (re-seq (re-pattern (str "(?:['`]\\s*|\"|\\(quote\\s+)(nido\\.platform\\.launch)(?:/\"|" ends ")")) source)))))

(defn- found-in
  "What `source` names that reaches past the seam's entries. Its docstrings are left out, which takes
   reading it form by form, so only where something was found at all."
  [source]
  (when (seq (past-entries (named-vars source)))
    (seq (past-entries (named-vars (node/string (without-docs (parser/parse-string-all source))))))))

(def ^:private sources
  "Every source of nido's that is no test: its tasks, both source roots, the dock library's demo and
   its scripts."
  (into ["bb.edn" "libraries/dock/bb.edn"]
        (mapcat #(map str (fs/glob % "**.{clj,cljc,bb}")))
        ["src" "libraries/dock/src" "libraries/dock/demo" "scripts" ".claude/skills"]))

(deftest no-source-outside-the-seam-names-a-var-of-it-that-could-start-a-process
  (is (= {} (into {} (for [f sources :when (not= "src/nido/platform/launch.clj" f)
                           :let [found (found-in (slurp f))] :when found]
                       [f (vec found)])))))

(deftest every-source-root-is-read
  (doseq [root (cons "src" (:extra-src (edn/read-string (slurp "fukan.edn"))))]
    (is (some #(str/starts-with? % (str root "/")) sources) root)))

(deftest every-way-of-naming-one-is-read
  (let [ns-form "(ns a (:require [nido.platform.launch :as launch]))\n"]
    (doseq [form ["(def t {:run launch/run-call})"
                  "(launch/run-call [\"x\"] {:timeout-ms 1000} {})"
                  "(def t [nido.platform.launch/run-call])"
                  "(def t {:run #'launch/run-call})"
                  "(def t [(var launch/run-call)])"
                  "(register! #'nido.platform.launch/run-call)"
                  "(def t (resolve 'nido.platform.launch/run-call))"
                  "(def t (requiring-resolve `launch/run-call))"
                  "(def t @#'launch/run-call)"
                  "(def t (find-var `launch/run-call))"
                  "(def t (resolve (symbol \"nido.platform.launch/run-call\")))"]]
      (is (= ["run-call"] (past-entries (named-vars (str ns-form form)))) form))
    (doseq [required ["[nido.platform.launch :refer [call!] :as l]"
                      "[nido.platform.launch :as-alias l]"
                      "[nido.platform.launch ; the seam's [entries\n :as l]"
                      "[nido.platform [enclosure :as e] [launch :as l]]"]]
      (is (= ["run-call"] (past-entries (named-vars (str "(ns a (:require " required "))\n(def t #'l/run-call)")))) required))
    (doseq [required ["[nido.platform.launch :refer [call! run-call]]"
                      "[nido.platform.launch :as l :refer (run-call)]"
                      "[nido.platform [launch :refer [run-call]]]"]]
      (is (= ["run-call"] (past-entries (named-vars (str "(ns a (:require " required "))")))) required))
    (doseq [form ["(ns a (:require [nido.platform.launch :refer :all]))"
                  "(ns a (:use nido.platform.launch))"
                  "(ns a (:use [clojure.set :only (union)] [nido.platform.launch]))"
                  "(ns a (:use (nido.platform enclosure launch)))"]]
      (is (= ["nido.platform.launch"] (past-entries (named-vars form))) form))
    (doseq [form ["(def t (ns-resolve 'nido.platform.launch 'run-call))"
                  "(def t (get (ns-interns 'nido.platform.launch) 'run-call))"
                  "(alias 'l 'nido.platform.launch)"
                  "(def t (ns-resolve (symbol \"nido.platform.launch\") 'run-call))"
                  "(def t (ns-resolve (quote nido.platform.launch) (quote run-call)))"
                  "(def t (ns-resolve ' nido.platform.launch 'run-call))"
                  "(def t (resolve (symbol (str \"nido.platform.launch/\" \"run-call\"))))"
                  "(def c [\\; \";\" 'nido.platform.launch])"]]
      (is (= ["nido.platform.launch"] (past-entries (named-vars (str ns-form form)))) form))
    (doseq [form ["(launch/call! [\"true\"] {})"
                  "(def t launch/call!)"
                  "(def t (#'launch/inherited-enclosure))"
                  "(def t {:launch/run-call 1 ::launch/run-call 2})"
                  "(def t \"launch/jobs\")"
                  "(def t 1) ; not launch/run-call"]]
      (is (= [] (past-entries (named-vars (str ns-form form)))) form))))

(deftest a-docstring-names-no-var
  (let [ns-form "(ns a (:require [nido.platform.launch :as launch]))\n"]
    (doseq [form ["(defn f \"Runs as `launch/run-call` does.\" [] 1)"
                  "(defn- ^{:malli/schema [:=> [:cat [:map [:a :int]]] :any]}\n  f\n  \"Not `launch/run-call`,\n   nor `nido.platform.launch/run-call`.\"\n  [_] 1)"
                  "(def x \"What `launch/run-call` answered.\" 1)"
                  "(def ^{:doc \"What `launch/run-call` answered.\"} x 1)"
                  "(defmulti m \"As `launch/run-call`.\" :k)"]]
      (is (nil? (found-in (str ns-form form))) form))
    (is (nil? (found-in "(ns a \"Beside `launch/run-call`.\" (:require [nido.platform.launch :as launch]))")))
    (doseq [form ["(def t (resolve (symbol \"nido.platform.launch/run-call\")))"
                  "(defn f \"Starts nothing.\" [] (resolve (symbol \"nido.platform.launch/run-call\")))"
                  "(def t \"nido.platform.launch/run-call\")"
                  "(defn f \"As `launch/run-call`.\" [] (launch/run-call [\"x\"] {} {}))"
                  "(def x \"As `launch/run-call`.\" launch/run-call)"]]
      (is (= ["run-call"] (found-in (str ns-form form))) form))))
