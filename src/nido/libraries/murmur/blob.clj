(ns nido.libraries.murmur.blob
  "Content-addressed blobs.

   HIDES where a large value's bytes live and how they are named. A :blob attribute is held in the
   log as the SHA-256 digest of its bytes, as lowercase hex; the bytes live here, written durably —
   to a temporary file, forced to disk, then moved into place, and the directory entries naming it
   forced too — before `put!` answers, or `has?` answers that it holds them, so a transaction
   naming the digest is appended only after its bytes are safe. The digest fixes the
   bytes, so reading one is pure and storing the same bytes twice is a no-op.

   A blob store is a map of capabilities — `{:put … :fetch … :has? …}` — whose two
   implementations are a directory and memory. A log kept in SQLite reads the one it is given
   behind the blobs its own database keeps (`nido.libraries.murmur.log/open`)."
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
  "Create `d` when absent and force the entry of `d` and of every ancestor of it, up to `root` —
   the filesystem's root when none is named — on every call, whoever created them: a directory
   another store's constructor made, and has not forced yet, is as liable to vanish as one made
   here. An ancestor above `root` is one the store's owner keeps durable, and is not forced. Both
   are compared as the real paths they name, links resolved; a `root` that is not `d` or one of its
   ancestors is refused, before anything is made, since forcing nothing would read as forcing
   enough. The ancestors forced are the real directories, links resolved."
  [^File d ^File root]
  (let [lo (make-array java.nio.file.LinkOption 0)
        ;; where a directory is or will be, read through the nearest of its ancestors that exists —
        ;; so a root is checked before anything is made
        real-of (fn [^File f]
                  (let [abs (.normalize (.toPath (.getAbsoluteFile f)))
                        e (first (filter #(java.nio.file.Files/exists % lo) (iterate #(.getParent ^java.nio.file.Path %) abs)))]
                    (.resolve (.toRealPath ^java.nio.file.Path e lo) (.relativize ^java.nio.file.Path e abs))))
        real (real-of d)
        stop (when root
               (let [r (real-of root)]
                 (when-not (.startsWith ^java.nio.file.Path real ^java.nio.file.Path r)
                   (throw (ex-info (str "the blob store's root " root " is not " d " or an ancestor of it")
                                   {:path (str d) :root (str root)})))
                 r))]
    (.mkdirs d)
    (doseq [^java.nio.file.Path p (take-while #(and (some? %) (or (nil? stop) (.startsWith ^java.nio.file.Path % stop)))
                                              (iterate #(.getParent ^java.nio.file.Path %) (.getParent real)))]
      (force-dir! (.toFile p)))))

(defn- write-fully!
  "Write every byte of `buf` to `ch`: a channel's write may take only part of a buffer."
  [^java.nio.channels.WritableByteChannel ch ^java.nio.ByteBuffer buf]
  (while (.hasRemaining buf) (.write ch buf)))

(defn- write-durably!
  "Put the bytes `bs` in place at `target`: written whole to a temporary file, forced to disk,
   then moved into place. Their entries are forced by `settle!`, which every answer goes through."
  [^File dir ^File target ^bytes bs force?]
  (let [tmp (File/createTempFile "blob" ".tmp" dir)]
    (with-open [ch (FileChannel/open (.toPath tmp)
                                     (into-array OpenOption [StandardOpenOption/WRITE
                                                             StandardOpenOption/TRUNCATE_EXISTING]))]
      (write-fully! ch (java.nio.ByteBuffer/wrap bs))
      (when force? (.force ch true)))
    (.mkdirs (.getParentFile target))
    (Files/move (.toPath tmp) (.toPath target)
                (into-array java.nio.file.CopyOption [StandardCopyOption/ATOMIC_MOVE]))))

(defn ^{:malli/schema [:=> [:cat :string [:? :map]] :map]}
  directory
  "A blob store kept in the directory `path`, created when absent. `opts` may name the `:root` its
   directory's ancestors are forced up to: the directory a store's owner keeps durable itself, at
   or above `path`. With none, every ancestor up to the filesystem's root is forced. With
   `:bulk true` nothing a put writes is forced to disk as it is written — for a store loaded once
   from elsewhere, whose loader makes what it wrote durable as a whole with `sync!` when it is
   done, and loads it again if it is lost before."
  [path & [{:keys [root bulk]}]]
  (let [dir (doto (File. ^String path) (make-dirs-durably! (some-> root str File.)))
        ;; The one way a blob is answered as held — by put! or by has?, which the log asks before
        ;; appending a transaction naming it: its entry in its shard and the shard's in the store
        ;; forced first, whichever put! moved it there or made the shard. The store's own entry and
        ;; its ancestors' were forced when it was constructed.
        settle! (if bulk
                  (fn [_] true)
                  (fn [^File f] (force-dir! (.getParentFile f)) (force-dir! dir) true))
        ;; what a bulk store wrote and has not forced yet
        unforced (atom [])]
    {:put   (fn [bs]
              (let [d (digest-of bs) f (file-of dir d)]
                (when-not (.exists f)
                  (write-durably! dir f bs (not bulk))
                  (when bulk (swap! unforced conj f)))
                (settle! f)
                d))
     :fetch (fn [d] (when (digest? d)
                      (let [f (file-of dir d)] (when (.exists f) (Files/readAllBytes (.toPath f))))))
     :has?  (fn [d] (let [f (when (digest? d) (file-of dir d))]
                      (boolean (and f (.exists f) (settle! f)))))
     :sync  (fn []
              (let [[fs _] (reset-vals! unforced [])]
                (doseq [^File f fs]
                  (with-open [ch (FileChannel/open (.toPath f) (into-array OpenOption [StandardOpenOption/READ]))]
                    (.force ch true)))
                (doseq [d (distinct (map #(.getParentFile ^File %) fs))] (force-dir! d))
                (when (seq fs) (force-dir! dir))
                nil))}))

(defn ^{:malli/schema [:=> [:cat :any] :nil]}
  sync!
  "Force to disk every blob a `:bulk` store wrote since it last did, and their entries; a store
   that forces each put as it writes it holds none unforced."
  [blobs]
  (when-let [f (:sync blobs)] (f))
  nil)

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
