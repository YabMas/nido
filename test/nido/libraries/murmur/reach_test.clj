(ns nido.libraries.murmur.reach-test
  "murmur-reaches-no-band: every namespace under nido.libraries.murmur requires only namespaces
   under nido.libraries.murmur and Clojure's own, and imports only the JDK; SQLite — java.sql, or
   a jdbc:sqlite URL — is reached by the log, blob, groups, parse, store and replay modules alone, and only
   through JDBC, never next.jdbc."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- sources []
  (for [f (sort (map str (fs/glob "src/nido/libraries/murmur" "**.{clj,cljc}")))]
    [f (slurp f)]))

(defn- ns-form [text]
  (read-string {:read-cond :allow :features #{:clj}} text))

(defn- clause [form k] (rest (some #(when (and (seq? %) (= k (first %))) %) form)))

(defn- required [form]
  (for [spec (clause form :require)]
    (if (sequential? spec) (first spec) spec)))

(defn- imported [form]
  (for [spec (clause form :import)]
    (str (if (sequential? spec) (first spec) spec))))

(def ^:private sqlite-modules #{"log" "blob" "groups" "parse" "store" "replay"})

(defn- module-of [f] (-> f fs/file-name str (str/replace #"\.cljc?$" "")))

(deftest murmur-reaches-nothing-outside-itself
  (let [srcs (sources)]
    (is (= #{"blob" "client" "engine" "groups" "guard" "log" "ops" "parse" "replay" "serve" "store" "trace" "vocab" "zset"}
           (set (map (comp module-of first) srcs))))
    (doseq [[f text] srcs
            :let [form (ns-form text)]]
      (testing f
        (doseq [r (required form)]
          (is (or (str/starts-with? (str r) "nido.libraries.murmur.")
                  (contains? #{"clojure.string" "clojure.edn" "clojure.set"} (str r)))
              (str f " requires " r)))
        (doseq [i (imported form)]
          (is (or (str/starts-with? i "java.") (str/starts-with? i "javax.")) (str f " imports " i)))
        (when-not (contains? sqlite-modules (module-of f))
          (is (not (re-find #"java\.sql|jdbc:sqlite|org\.sqlite" text)) (str f " reaches SQLite")))))))
