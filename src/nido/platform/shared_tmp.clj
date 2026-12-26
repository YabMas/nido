(ns nido.platform.shared-tmp
  "Temporary files and directories another process of nido's reads or writes: what a Job is handed
   as its directory, an argument or an environment value. In nido's runtime every Job is a
   container of its own whose /tmp is private to it, so these are made in the clutch's home, on the
   machine volume every container mounts; outside the runtime they are the system temporary
   directory's. What only the making process reads stays in its own temporary directory, made with
   babashka.fs.

   In the runtime each process makes them under a directory of its own, <home>/handed/<id>/, and
   holds an exclusive lock on <home>/handed/<id>.lock for as long as it lives, so what a killed
   process left can be told from what a live one uses (`sweep!`, which the intake host runs
   hourly). A caller deletes what it made once it is done with it.

   HIDES where these are kept, how a process's are told from another's, and the lock."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.platform.core :as core]
            [nido.platform.enclosure.container :as container])
  (:import (java.nio.channels FileChannel)
           (java.nio.file OpenOption StandardOpenOption)))

(def ^:private ^:dynamic *shared?*
  "Whether a Job's temporary directory is another than this process's: in nido's runtime. Tests
   rebind it."
  container/runtime?)

(defn- root [] (fs/path (core/nido-root) "handed"))

(defonce ^{:private true
           :doc "This process's own directories, by root: {:id :dir :channel}. The channel holds the
   lock and is never closed: closing any descriptor on the lock file would let the lock go, so
   nothing here opens a lock file named in this map."}
  own
  (atom {}))

(defn- open-lock [f]
  (FileChannel/open (fs/path f) (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE])))

(defn- own-dir!
  "This process's directory under the root, made and locked at its first use."
  []
  (locking own
    (let [r (str (root))]
      (or (some-> (get-in @own [r :dir]) fs/create-dirs)
          (loop []
            (fs/create-dirs r)
            (let [id   (str/replace (str (random-uuid)) "-" "")
                  ch   (open-lock (fs/path r (str id ".lock")))]
              ;; a sweep testing the new lock file at this instant holds it: another id is taken
              (if (.tryLock ch)
                (let [dir (fs/create-dirs (fs/path r id))]
                  (swap! own assoc r {:id id :dir dir :channel ch})
                  dir)
                (do (.close ch) (recur)))))))))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  create-dir!
  "A fresh directory, named with `prefix`, that a Job can be handed. The caller deletes it."
  [prefix]
  (str (fs/create-temp-dir (cond-> {:prefix prefix} (*shared?*) (assoc :dir (own-dir!))))))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  create-file!
  "A fresh empty file, named with `prefix` and `suffix`, that a Job can be handed. The caller
   deletes it."
  [prefix suffix]
  (str (fs/create-temp-file (cond-> {:prefix prefix :suffix suffix} (*shared?*) (assoc :dir (own-dir!))))))

(defn- maker-gone?
  "Whether the process that made <id>/ is gone: its lock could be taken. False where it is held, is
   this process's own, or cannot be tested."
  [r id]
  (locking own
    (and (not= id (get-in @own [r :id]))
         (try (with-open [ch (open-lock (fs/path r (str id ".lock")))]
                (some? (.tryLock ch)))
              (catch Exception _ false)))))

(defn ^{:malli/schema [:=> [:cat [:=> [:cat] [:maybe :string]] :int :int] :int]}
  sweep!
  "Delete what processes that are gone left, and answer how many processes' directories went. One
   goes once its maker was seen gone by a sweep at least `min-ms` before `now-ms`, is still gone,
   and no live Job names it: `named` answers the text of every live Job's directory, argv and
   environment, or nil where they cannot be read — then nothing goes. The wait between the two
   sightings is for a Job its maker asked for just before it died, which no reading lists yet."
  [named min-ms now-ms]
  (let [r (str (root))
        gone (when (fs/directory? r)
               (doall (for [f (fs/glob r "*.lock")
                            :let [id (str/replace (str (fs/file-name f)) #"\.lock$" "")]
                            :when (maker-gone? r id)]
                        id)))
        seen (fn [id] (fs/path r (str id ".gone")))
        due  (doall (filter #(and (fs/exists? (seen %))
                                  (<= (+ (fs/file-time->millis (fs/last-modified-time (seen %))) min-ms) now-ms))
                            gone))
        text (when (seq due) (named))]
    (doseq [id gone :when (not (fs/exists? (seen id)))] (spit (str (seen id)) ""))
    (if-not text
      0
      (count (for [id due
                   :when (not (str/includes? text id))
                   :when (try (fs/delete-tree (fs/path r id))
                              (fs/delete-if-exists (seen id))
                              (fs/delete-if-exists (fs/path r (str id ".lock")))
                              true
                              (catch Exception _ false))]
               id)))))
