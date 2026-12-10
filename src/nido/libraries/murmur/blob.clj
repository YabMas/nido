(ns nido.libraries.murmur.blob
  "Content-addressed blobs.

   HIDES where a large value's bytes live and how they are named. A :blob attribute is held in the
   log as the SHA-256 digest of its bytes, as lowercase hex; the bytes live here, written durably —
   to a temporary file, forced to disk, then moved into place, and the directory entries naming it
   forced too — before `put!` answers, or `has?` answers that it holds them, so a transaction
   naming the digest is appended only after its bytes are safe. The digest fixes the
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

(defn- force-dir!
  "Force a directory's entries to disk, so a file created, moved or made in it survives a crash."
  [^File d]
  (with-open [ch (FileChannel/open (.toPath d) (into-array OpenOption [StandardOpenOption/READ]))]
    (.force ch true)))

(defn- make-dirs-durably!
  "Create `d` and any missing ancestor, forcing the parent of each one created."
  [^File d]
  (let [made (vec (take-while #(not (.exists ^File %)) (iterate #(.getParentFile ^File %) (.getAbsoluteFile d))))]
    (.mkdirs d)
    ;; `d`'s own entry too, whoever made it: another store over the same path may not have forced it yet.
    (doseq [^File m (distinct (cons (.getAbsoluteFile d) (reverse made)))] (force-dir! (.getParentFile m)))))

(defn- write-durably! [^File dir ^File target ^bytes bs]
  (let [tmp (File/createTempFile "blob" ".tmp" dir)]
    (with-open [ch (FileChannel/open (.toPath tmp)
                                     (into-array OpenOption [StandardOpenOption/WRITE
                                                             StandardOpenOption/TRUNCATE_EXISTING]))]
      (.write ch (java.nio.ByteBuffer/wrap bs))
      (.force ch true))
    (.mkdirs (.getParentFile target))
    (Files/move (.toPath tmp) (.toPath target)
                (into-array java.nio.file.CopyOption [StandardCopyOption/ATOMIC_MOVE]))
    ;; The blob's entry in its shard, and the shard's in the store — whichever put! made the shard.
    (force-dir! (.getParentFile target))
    (force-dir! dir)))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  directory
  "A blob store kept in the directory `path`, created when absent."
  [path]
  (let [dir (doto (File. ^String path) (make-dirs-durably!))
        ;; A blob seen in place may have just been moved there by a put! still forcing it, so
        ;; answering that it is held forces its entries first: neither put! nor has? — which the
        ;; log asks before appending a transaction naming it — answers ahead of its durability.
        held! (fn [^File f] (when (.exists f) (force-dir! (.getParentFile f)) (force-dir! dir) true))]
    {:put   (fn [bs]
              (let [d (digest-of bs) f (file-of dir d)]
                (when-not (held! f) (write-durably! dir f bs))
                d))
     :fetch (fn [d] (when (digest? d)
                      (let [f (file-of dir d)] (when (.exists f) (Files/readAllBytes (.toPath f))))))
     :has?  (fn [d] (boolean (and (digest? d) (held! (file-of dir d)))))}))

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
