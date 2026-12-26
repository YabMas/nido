(ns nido.platform.spawn-seam-test
  "No source outside the spawn seam names a var of it that could start a process past its entries.
   The SpawnSeam laws (`canvas.vocab.launch`) refuse it in a function or a method; a value or a
   registration of another namespace's is not extracted, so its source is read here."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.platform.launch :as launch]))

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

(defn- named-vars
  "What `source` names of the seam, by the seam's namespace or an alias it requires it by: the name
   of a var, written any way at all — plainly, since Babashka lets any namespace read a private var
   so, or as `#'launch/x`, quoted, in a string — or listed in a `:refer` or an `:only`; and, where it
   takes the namespace whole — `:refer :all`, `use`, or its name alone as `ns-resolve`, `ns-interns`
   or `alias` is handed it, or a string a var's name is built on — the namespace's own name, since
   any var is within reach from there. A keyword or a comment names no var."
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

(def ^:private sources
  "Every source of nido's that is no test: its tasks, both source roots, the dock library's demo and
   its scripts."
  (into ["bb.edn" "libraries/dock/bb.edn"]
        (mapcat #(map str (fs/glob % "**.{clj,cljc,bb}")))
        ["src" "libraries/dock/src" "libraries/dock/demo" "scripts" ".claude/skills"]))

(deftest no-source-outside-the-seam-names-a-var-of-it-that-could-start-a-process
  (is (= {} (into {} (for [f sources :when (not= "src/nido/platform/launch.clj" f)
                           :let [found (past-entries (named-vars (slurp f)))] :when (seq found)]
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
