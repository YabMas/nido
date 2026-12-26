(ns nido.core.sqlite-test
  "nido's own native file of SQLite is the one of the version it is used under, and `core:status`
   says which one a core loaded."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.sqlite :as sqlite]))

(def ^:private version
  (get-in (edn/read-string (slurp "deps.edn")) [:deps 'org.xerial/sqlite-jdbc :mvn/version]))

(def ^:private rebuild
  (str "sqlite-jdbc moved: build nido's file for " version " with resources/nido/sqlite/build.sh, on Linux x86-64"))

(defn- newest [versions]
  (last (sort-by #(vec (take 3 (concat (map parse-long (str/split % #"\.")) (repeat 0)))) versions)))

(deftest nidos-file-is-built-for-the-version-of-sqlite-jdbc-nido-runs
  (let [f     (sqlite/own-file "resources" version)
        about (fs/file "resources/nido/sqlite" version "build.edn")]
    (is (some? f) rebuild)
    (is (= [version] (keep #(when (fs/directory? %) (str (fs/file-name %))) (fs/list-dir "resources/nido/sqlite")))
        "no other version's file is kept")
    (when (and f (fs/exists? about))
      (let [{:keys [sqlite-jdbc glibc]} (edn/read-string (slurp about))
            bytes (fs/read-all-bytes f)
            text  (String. ^bytes bytes "ISO-8859-1")]
        (is (= version sqlite-jdbc) rebuild)
        (is (= f (sqlite/usable-file "resources" version)) "the file is the one build.edn tells of")
        (is (str/includes? text "\u0000fdatasync\u0000") "it forces with fdatasync")
        (is (= glibc (newest (distinct (map second (re-seq #"GLIBC_(\d+(?:\.\d+)*)" text)))))
            "and asks for no newer C library than build.edn says")))))

(deftest a-file-that-is-not-the-one-built-is-not-used
  (fs/with-temp-dir [dir {}]
    (fs/copy-tree "resources/nido/sqlite" (fs/path dir "nido/sqlite"))
    (is (some? (sqlite/usable-file (str dir) version)))
    (let [f (fs/file (sqlite/own-file (str dir) version))]
      (with-open [out (java.io.RandomAccessFile. f "rw")] (.setLength out 5000))
      (is (nil? (sqlite/usable-file (str dir) version)) "one cut short would crash the process loading it")
      (is (some? (sqlite/own-file (str dir) version)) "status can still tell it from a version without one"))))

(deftest a-file-or-build-record-that-cannot-be-read-is-not-used
  (fs/with-temp-dir [dir {}]
    (fs/copy-tree "resources/nido/sqlite" (fs/path dir "nido/sqlite"))
    (let [f     (fs/file (sqlite/own-file (str dir) version))
          about (fs/file dir "nido/sqlite" version "build.edn")
          whole (slurp about)]
      (doseq [damaged [(subs whole 0 40) "{:sha256}" "#nope {}" "" "7"]]
        (spit about damaged)
        (is (nil? (sqlite/usable-file (str dir) version)) (pr-str damaged)))
      (spit about whole)
      (is (some? (sqlite/usable-file (str dir) version)))
      (.setReadable f false false)
      ;; root reads it all the same
      (when-not (fs/readable? f)
        (is (nil? (sqlite/usable-file (str dir) version)) "a file the core may not read")))))

(deftest status-says-which-sqlite-a-core-loaded
  (fs/with-temp-dir [dir {}]
    (spit (fs/file dir "deps.edn") (pr-str {:deps {'org.xerial/sqlite-jdbc {:mvn/version "9.9"}}}))
    (let [said     #(sqlite/said (str dir) %)
          packaged ["7f00-7f01 r-xp 0 fd:00 1 /tmp/sqlite-9.9-1-libsqlitejdbc.so" "7f02-7f03 rw-p 0 00:00 0 [heap]"]
          own      (fs/file dir "resources/nido/sqlite/9.9/Linux/x86_64/libsqlitejdbc.so")]
      (is (= "9.9, the packaged one · no build of nido's for this machine" (said nil)) "a machine nido builds nothing for")
      (is (nil? (sqlite/line (str dir) nil)) "no core runs, so none loaded any")
      (when-not (and (= "Linux" (System/getProperty "os.name"))
                     (contains? #{"amd64" "x86_64"} (System/getProperty "os.arch")))
        (is (= (said nil) (sqlite/line (str dir) (.pid (java.lang.ProcessHandle/current))))))
      (is (nil? (said ["7f02-7f03 rw-p 0 00:00 0 [heap]"])) "nothing loaded yet")
      (testing "the packaged one, with why it is not nido's"
        (is (= "9.9, the packaged one (fsync): commits can stall · no build of nido's for this version" (said packaged)))
        (fs/create-dirs (fs/parent own))
        (spit own "")
        (is (= "9.9, the packaged one (fsync): commits can stall · nido's build could not be used" (said packaged))))
      (is (= "9.9, nido's build (fdatasync)" (said [(str "7f00-7f01 r-xp 0 fd:00 1 " own)]))))))
