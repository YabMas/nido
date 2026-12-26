(ns nido.core.sqlite
  "Which native file of SQLite the core runs on.

   SQLite forces its log with fsync unless its native file was built to use fdatasync, and
   sqlite-jdbc's was not. An fsync waits for the file system's journal, so on Linux a commit can
   stall behind whatever else the disk is writing. nido therefore carries a file of its own for
   Linux on x86-64: sqlite-jdbc's, built the same way with that one flag more
   (`resources/nido/sqlite/build.sh`, and `build.edn` beside each version's file, which says what
   it was built from).

   HIDES where that file lies and how sqlite-jdbc is told of it. The file is one version's:
   sqlite-jdbc's Java side is made for the native side of its own version alone and compares
   nothing itself, so a version without a file of its own runs on the packaged one: commits are then
   slow, never unsafe, and the core starts. So it does where the file does not load. sqlite-jdbc
   sees to that for a file the system refuses, but one cut short crashes the process as it is
   loaded, so a file is used only when it is, byte for byte, the one `build.edn` tells of.

   Loads under bb, for `bb nido:core:status`."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.security MessageDigest)
           (java.util Properties)))

(def ^:private file-name "libsqlitejdbc.so")

(defn- linux-x86-64? []
  (and (= "Linux" (System/getProperty "os.name"))
       (contains? #{"amd64" "x86_64"} (System/getProperty "os.arch"))))

(defn ^{:malli/schema [:=> [:cat :string :string] :any]}
  own-file
  "nido's file for sqlite-jdbc `version` in the resource folder `resources`, or nil where it has none."
  [resources version]
  (let [f (io/file resources "nido" "sqlite" version "Linux" "x86_64" file-name)]
    (when (.isFile f) f)))

(defn ^{:malli/schema [:=> [:cat :string :string] :any]}
  usable-file
  "`own-file` where it is the file its build.edn tells of, whole; else nil, also where either of the
   two cannot be read: the core starts without it."
  [resources version]
  (when-let [f (own-file resources version)]
    (try
      (let [about (io/file resources "nido" "sqlite" version "build.edn")
            sum   (.digest (MessageDigest/getInstance "SHA-256") (Files/readAllBytes (.toPath (io/file f))))]
        (when (and (.isFile about)
                   (= (:sha256 (edn/read-string (slurp about))) (str/join (map #(format "%02x" %) sum))))
          f))
      (catch Exception _ nil))))

(defn- running-version
  "The version of sqlite-jdbc on this process's classpath, or nil."
  []
  (when-let [r (io/resource "META-INF/maven/org.xerial/sqlite-jdbc/pom.properties")]
    (with-open [in (io/input-stream r)]
      (.getProperty (doto (Properties.) (.load in)) "version"))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  use-own!
  "Have sqlite-jdbc load nido's file in this process, where there is one for its version and this
   machine; anywhere else do nothing. It loads a native file once, at the first connection, so this
   comes before that."
  []
  (when (linux-x86-64?)
    (when-let [f (some->> (running-version) (usable-file "resources"))]
      (System/setProperty "org.sqlite.lib.path" (.getParent (.getAbsoluteFile f))))))

(defn ^{:malli/schema [:=> [:cat :string [:maybe [:sequential :string]]] [:maybe :string]]}
  said
  "In words, the SQLite a process running the release in `dir` loaded, `maps` being the lines of its
   memory map: nil where it has loaded none. Without a map — a machine nido has no file for, where
   it can only be the packaged one — it says that."
  [dir maps]
  (let [version (get-in (edn/read-string (slurp (io/file dir "deps.edn"))) [:deps 'org.xerial/sqlite-jdbc :mvn/version])
        loaded  (filter #(str/includes? % "sqlitejdbc") maps)]
    (cond
      (nil? maps)     (str version ", the packaged one · no build of nido's for this machine")
      (empty? loaded) nil
      (some #(str/includes? % "/nido/sqlite/") loaded) (str version ", nido's build (fdatasync)")
      :else (str version ", the packaged one (fsync): commits can stall · "
                 (if (own-file (str (io/file dir "resources")) version)
                   "nido's build could not be used" "no build of nido's for this version")))))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :int]] [:maybe :string]]}
  line
  "The SQLite the core running as `pid` from the release in `dir` loaded, in words — read off that
   process, not off what it was told to load; nil where that cannot be read or no such process runs.
   On a machine nido has no file for, there is only the packaged one to have loaded."
  [dir pid]
  (try (when pid
         (if (linux-x86-64?)
           ;; not by slurp, which asks how much there is to read: a memory map has no answer to that
           (said dir (vec (Files/readAllLines (.toPath (io/file "/proc" (str pid) "maps")))))
           (when (.isPresent (java.lang.ProcessHandle/of (long pid)))
             (said dir nil))))
       (catch java.io.IOException _ nil)))
