(ns nido.platform.presence
  "Whether a path a reader expects is there — told apart from whether it could be looked at.

   HIDES that `File.exists`, `fs/exists?` and `fs/directory?` answer false both for a path that is
   not there and for one that cannot be inspected — an ancestor that denies search, an I/O error —
   so a reader that takes false as absent reads what it never saw as empty. Here a path reads as
   absent only where it is known not to exist; every other failure to tell is thrown, for the
   reader to name what it could not read."
  (:require [babashka.fs :as fs])
  (:import [java.nio.file Files LinkOption Path Paths]))

(defn- path-of ^Path [p] (if (instance? Path p) p (Paths/get (str p) (make-array String 0))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  absent?
  "Whether `p` is known not to exist — never where that cannot be told."
  [p]
  (Files/notExists (path-of p) (make-array LinkOption 0)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  gone?
  "Whether `p` was looked for and is not there: the directory it lay in was read and does not hold
   it. False wherever that cannot be said — that directory denies reading, or is itself not there,
   as under a volume that is not mounted — and for a link whose target is gone. What is deleted for
   want of `p` is deleted on this alone."
  [p]
  (let [path (.toAbsolutePath (path-of p))]
    (and (absent? path)
         (try (not-any? #(= (str (fs/file-name %)) (str (.getFileName path))) (fs/list-dir (.getParent path)))
              (catch Exception _ false)))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  directory?
  "Whether `p` is a directory to read: false where it is known not to exist, true where it is a
   directory. Throws where it exists and is no directory, or where whether it exists cannot be
   told."
  [p]
  (let [path (path-of p)]
    (cond
      (Files/isDirectory path (make-array LinkOption 0)) true
      (absent? path) false
      (Files/exists path (make-array LinkOption 0))
      (throw (java.io.IOException. (str p " is no directory")))
      :else (throw (java.io.IOException. (str "whether " p " exists cannot be told"))))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  present?
  "Whether `p` exists: false where it is known not to, true where it does. Throws where that
   cannot be told."
  [p]
  (let [path (path-of p)]
    (cond
      (Files/exists path (make-array LinkOption 0)) true
      (absent? path) false
      :else (throw (java.io.IOException. (str "whether " p " exists cannot be told"))))))
