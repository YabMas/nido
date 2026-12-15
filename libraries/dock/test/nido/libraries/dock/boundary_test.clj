(ns nido.libraries.dock.boundary-test
  "The library is held to the shape it would have in a repo of its own: nothing it loads requires
   a namespace outside nido.libraries.dock, and what it is run with is this directory alone."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private roots ["src" "test" "demo"])

(defn- sources []
  (for [r roots
        f (file-seq (io/file r))
        :when (and (.isFile ^java.io.File f) (str/ends-with? (str f) ".clj"))]
    f))

(defn- required-nss
  "The namespaces the ns form of file `f` requires, read as data."
  [f]
  (let [form (with-open [r (java.io.PushbackReader. (io/reader f))] (read r))]
    (for [clause (filter seq? form)
          :when (#{:require :use} (first clause))
          spec (rest clause)]
      (if (sequential? spec) (first spec) spec))))

(deftest nothing-requires-a-nido-namespace-outside-the-library
  (let [found (for [f (sources) ns (required-nss f)
                    :when (and (str/starts-with? (str ns) "nido.")
                               (not (str/starts-with? (str ns) "nido.libraries.dock")))]
                [(str f) ns])]
    (is (seq (sources)))
    (is (empty? found) (str "requires outside the library: " (pr-str found)))))

(deftest the-classpath-is-this-directory-alone
  (let [here (.getCanonicalPath (io/file "."))
        cp   (or (System/getProperty "babashka.classpath") (System/getProperty "java.class.path"))
        dirs (for [e (str/split (str cp) #":")
                   :let [f (io/file e)]
                   :when (and (not (str/blank? e)) (.isDirectory f))]
               (.getCanonicalPath f))]
    (is (seq dirs))
    (is (every? #(or (str/starts-with? % here) (str/includes? % "/.m2/") (str/includes? % "/.gitlibs/")) dirs)
        (str "a source directory outside libraries/dock: " (pr-str (remove #(str/starts-with? % here) dirs))))
    (is (nil? (io/resource "nido/ui/views.clj")) "nido's src/ is not on the classpath")))
