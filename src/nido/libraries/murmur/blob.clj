(ns nido.libraries.murmur.blob
  "Content-addressed blobs.

   HIDES where a large value's bytes live and how they are named. A :blob attribute is held in the
   log as the SHA-256 digest of its bytes, as lowercase hex; the bytes live here, written durably —
   to a temporary file, forced to disk, then moved into place — before `put!` answers, so a
   transaction naming the digest is appended only after its bytes are safe. The digest fixes the
   bytes, so reading one is pure and storing the same bytes twice is a no-op.

   A blob store is a map of capabilities — `{:put … :fetch … :has? …}` — whose two
   implementations are a directory and memory."
  (:import (java.io File)
           (java.nio.channels FileChannel)
           (java.nio.file Files OpenOption StandardCopyOption StandardOpenOption)
           (java.security MessageDigest)))

(defn- digest-of [^bytes bs]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") bs))))

(defn- digest? [d] (and (string? d) (re-matches #"[0-9a-f]{64}" d)))

(defn ^{:malli/schema [:=> [:cat] :map]}
  memory
  "A blob store held in memory, for tests and for engines whose log is in memory too."
  []
  (let [blobs (atom {})]
    {:put   (fn [bs] (let [d (digest-of bs)] (swap! blobs assoc d (aclone ^bytes bs)) d))
     :fetch (fn [d] (some-> (get @blobs d) aclone))
     :has?  (fn [d] (contains? @blobs d))}))

(defn- file-of ^File [^File dir d]
  (File. (File. dir (subs d 0 2)) ^String d))

(defn- write-durably! [^File dir ^File target ^bytes bs]
  (let [tmp (File/createTempFile "blob" ".tmp" dir)]
    (with-open [ch (FileChannel/open (.toPath tmp)
                                     (into-array OpenOption [StandardOpenOption/WRITE
                                                             StandardOpenOption/TRUNCATE_EXISTING]))]
      (.write ch (java.nio.ByteBuffer/wrap bs))
      (.force ch true))
    (.mkdirs (.getParentFile target))
    (Files/move (.toPath tmp) (.toPath target)
                (into-array java.nio.file.CopyOption [StandardCopyOption/ATOMIC_MOVE]))))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  directory
  "A blob store kept in the directory `path`, created when absent."
  [path]
  (let [dir (doto (File. ^String path) (.mkdirs))]
    {:put   (fn [bs]
              (let [d (digest-of bs) f (file-of dir d)]
                (when-not (.exists f) (write-durably! dir f bs))
                d))
     :fetch (fn [d] (when (digest? d)
                      (let [f (file-of dir d)] (when (.exists f) (Files/readAllBytes (.toPath f))))))
     :has?  (fn [d] (boolean (and (digest? d) (.exists (file-of dir d)))))}))

(defn ^{:malli/schema [:=> [:cat :any :any] :string]}
  put!
  "Store bytes, answering their digest; storing the same bytes again is a no-op."
  [blobs bs]
  ((:put blobs) bs))

(defn ^{:malli/schema [:=> [:cat :any :string] :any]}
  fetch
  "The bytes a digest names, or nil when the store holds none."
  [blobs d]
  ((:fetch blobs) d))
