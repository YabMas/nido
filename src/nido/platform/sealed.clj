(ns nido.platform.sealed
  "Files nido writes in its runtime where a Job could lead the write astray. Every container of a
   clutch runs as the same user, and a process that mounts the control volume also writes on the
   volumes every Job writes: a link a Job leaves there would lead such a write to any file of the
   control volume, and give it a text the Job chose — another image's content id, another URL for
   nido's main.

   Two answers. What lies on the control volume is kept without a write bit between writes, its
   directory's and its own (`unsealed`), so a write a link leads there is refused, whichever of
   nido's it is. And a write where Jobs write is led nowhere: made under a name nobody can guess and moved into
   place (`write-new!`), and, below a root, through no link found on the way (`write-below!`, which says
   what is left to a Job that puts one there in the instant after). What a Job
   wrote is read through no link either (`read-text`).

   HIDES how a directory is sealed, who takes turns at writing it, and how a link is kept from being
   followed."
  (:require [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.io IOException]
           [java.nio.channels Channels FileChannel]
           [java.nio.file CopyOption FileAlreadyExistsException Files LinkOption OpenOption StandardCopyOption StandardOpenOption]))

(def ^{:dynamic true :malli/schema :string} *volume*
  "Where the clutch's control volume is mounted: what lies below it is sealed. Elsewhere — a host's
   home, which only the person's own processes write — nothing is."
  "/nido/ctl")

(def ^:private open-dir    (fs/str->posix "rwx------"))
(def ^:private sealed-dir  (fs/str->posix "r-x------"))
(def ^:private open-file   (fs/str->posix "rw-------"))
(def ^:private sealed-file (fs/str->posix "r--------"))

(defn- on-volume? [f] (str/starts-with? (str (fs/absolutize f)) (str *volume* "/")))

(defn- options ^"[Ljava.nio.file.OpenOption;" [& os] (into-array OpenOption os))

(defn- create! [f text]
  (Files/write (fs/path f) (.getBytes (str text) "UTF-8") (options StandardOpenOption/CREATE_NEW StandardOpenOption/WRITE)))

(defn- into-place!
  "Give the file `tmp` the name `f`, in place of a file or a link there; throws where a directory is,
   into which `fs/move` would put it and say nothing."
  [tmp f]
  (Files/move (fs/path tmp) (fs/path f) (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE])))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  write-new!
  "Write `text` to `f`, whole or not at all: to a file made beside it under a name nobody can guess,
   then moved over it. A link in `f`'s place is replaced, never followed. The directory is the caller's to make."
  [f text]
  (let [tmp (str f "." (random-uuid) ".tmp")]
    (try (create! tmp text)
         (into-place! tmp f)
         (finally (fs/delete-if-exists tmp)))
    nil))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  make-parents-below!
  "Make the directories `f` lies in below `root`, and `root` itself. Throws where one of them below
   `root` is a link or no directory, or where `f` is not below `root`."
  [root f]
  (let [root (fs/normalize (fs/absolutize root))
        f    (fs/normalize (fs/absolutize f))]
    (when-not (and (fs/starts-with? f root) (not= f root))
      (throw (ex-info (str f " is not below " root ", so it is not written") {:path (str f) :root (str root)})))
    (fs/create-dirs root)
    (doseq [d (rest (butlast (reductions fs/path root (fs/components (fs/relativize root f)))))]
      (when-not (fs/exists? d {:nofollow-links true})
        (try (fs/create-dir d) (catch FileAlreadyExistsException _ nil)))
      (when-not (fs/directory? d {:nofollow-links true})
        (throw (ex-info (str d " is " (if (fs/sym-link? d) "a link" "no directory") ", so nothing is written through it: "
                             "remove it, or name a path that does not pass it")
                        {:path (str f) :root (str root) :at (str d)}))))
    nil))

(def ^{:dynamic true :malli/schema :int} *read-ms*
  "How long one file a Job wrote may take to be read (`read-text`)."
  20000)

(defn- within
  "What `f` answers, run on a thread of its own, or throws, within `ms`; throws what `late` answers after
   that. The thread is left to whatever holds it: a pipe opened with nobody at its other end cannot be
   interrupted. An interrupt of the caller ends no read, as it ends none of a file read in place, and is
   the caller's again after: what an interrupted caller cleans up by is read here."
  [ms f late]
  (let [p     (promise)
        until (+ (System/nanoTime) (* 1000000 (long ms)))]
    (doto (Thread. ^Runnable (fn [] (deliver p (try [(f)] (catch Throwable t t)))) "nido-read")
      (.setDaemon true) (.start))
    (loop [interrupted? false]
      (let [r (try (deref p (max 0 (quot (- until (System/nanoTime)) 1000000)) nil)
                   (catch InterruptedException _ ::interrupted))]
        (if (= ::interrupted r)
          (recur true)
          (do (when interrupted? (.interrupt (Thread/currentThread)))
              (cond (nil? r) (throw (late)) (vector? r) (first r) :else (throw r))))))))

(defn ^{:malli/schema [:function [:=> [:cat :any] [:maybe :string]] [:=> [:cat :any :int] [:maybe :string]]
                       [:=> [:cat :any :int [:maybe :int]] [:maybe :string]]]}
  read-text
  "The text of file `f`, which a Job wrote or could have, from byte `from` on; nil where there is
   none. Throws where there are more than `most` bytes of it, reading no more than that. Throws where a link or anything but a file lies there: a link would hand out, as the Job's
   own words, what this process can read and the Job cannot, and a pipe would never end. Throws too
   after `*read-ms*`: a pipe put there in the instant after it was looked at holds nobody up for longer."
  (^String [f] (read-text f 0))
  (^String [f from] (read-text f from nil))
  (^String [f from most]
   (let [p (fs/path f)]
     (when (fs/exists? p {:nofollow-links true})
       (when-not (fs/regular-file? p {:nofollow-links true})
         (throw (ex-info (str f " is " (if (fs/sym-link? p) "a link" "no file") ", so it is not read") {:path (str f)})))
       (within *read-ms*
               #(with-open [ch (FileChannel/open p (options StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS))]
                  (.position ch (long from))
                  (let [in (Channels/newInputStream ch)]
                    (if-not most
                      (slurp in :encoding "UTF-8")
                      (let [bs (.readNBytes in (int (inc most)))]
                        (when (< most (alength bs))
                          (throw (ex-info (str f " holds more than " most " bytes, so it is not read") {:path (str f)})))
                        (String. bs "UTF-8")))))
               #(ex-info (str f " was not read within " *read-ms* " ms, so it is left unread") {:path (str f)}))))))

(defn ^{:malli/schema [:=> [:cat :any :any :any] :any]}
  write-below!
  "Write `text` to `f`, below directory `root`, making the directories between. No link below `root`
   is followed: one in `f`'s place is replaced, and one in a directory's is refused
   (`make-parents-below!`). That look and the write are apart: a directory a Job swaps for a link in the
   instant between leads the file into another directory of the volume `root` is on, or an empty
   directory made on the way to anywhere. Never the file onto the control volume: it is written in
   `root` first and moved into place, and a rename does not leave its volume. To part them no more takes
   a rename relative to a directory held open (renameat), which bb does not offer."
  [root f text]
  (make-parents-below! root f)
  ;; named as what nido writes into a worktree and the image's git ignore keeps from every commit
  (let [tmp (fs/path root (str "." (random-uuid) ".nido-backup-tmp"))]
    (try (create! tmp text)
         (into-place! tmp f)
         (finally (fs/delete-if-exists tmp)))
    nil))

(defonce ^:private monitor (Object.))

(defn- mode! [f posix] (when (and (fs/exists? f) (not (fs/sym-link? f))) (fs/set-posix-file-permissions f posix)))

(defn- tree
  "`dir` and all it holds, each directory before what is in it, going through no link: one is an entry
   and never a way to what it leads to."
  [dir]
  (let [all (volatile! [])
        keep! (fn [p _] (vswap! all conj p) :continue)]
    (fs/walk-file-tree dir {:pre-visit-dir keep! :visit-file keep! :follow-links false})
    @all))

(defn- turn-at
  "The lock file of `dir`, open: one writer of it at a time, over the clutch's containers. Another's
   end may seal the directory between its opening here and the file's making, so it is tried again."
  ^FileChannel [dir]
  (let [f (fs/path dir ".lock")]
    (loop [n 0]
      (let [ch (try (mode! dir open-dir)
                    (mode! f open-file)
                    (FileChannel/open f (options StandardOpenOption/CREATE StandardOpenOption/WRITE))
                    (catch IOException e (when (= n 100) (throw e))))]
        (or ch (do (Thread/sleep 20) (recur (inc n))))))))

(defn ^{:malli/schema [:=> [:cat :any fn?] :any]}
  unsealed
  "The answer of `f`, run while directory `dir`, made where missing, can be written: alone, where it
   lies on the control volume, and sealed again after. Not to be called for `dir` within `f`."
  [dir f]
  (if-not (on-volume? dir)
    (do (fs/create-dirs dir) (f))
    ;; a file lock is a process's, not a thread's
    (locking monitor
      (fs/create-dirs dir)
      (with-open [ch (turn-at dir)]
        (.lock ch)
        ;; whoever held it before sealed it as it ended
        (mode! dir open-dir)
        (try (f) (finally (mode! dir sealed-dir)))))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  store!
  "Write `text` to `f` as `write-new!` does, in its directory `unsealed`, and leave `f` without a
   write bit where that is on the control volume."
  [f text]
  (unsealed (fs/parent f)
            #(do (write-new! f text)
                 (when (on-volume? f) (mode! f sealed-file))
                 nil)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  forget!
  "Delete `f`, a file `store!` wrote."
  [f]
  (when (fs/exists? f {:nofollow-links true}) (unsealed (fs/parent f) #(fs/delete-if-exists f)))
  nil)

(defn- without-write [f] (disj (set (fs/posix-file-permissions f)) java.nio.file.attribute.PosixFilePermission/OWNER_WRITE
                               java.nio.file.attribute.PosixFilePermission/GROUP_WRITE java.nio.file.attribute.PosixFilePermission/OTHERS_WRITE))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  seal-tree!
  "Take the write bit from directory `dir` and all it holds, following no link, where it lies on the
   control volume. What may be run stays so. `fs/delete-tree` with :force deletes it."
  [dir]
  (when (on-volume? dir)
    (doseq [f (reverse (tree dir)) :when (not (fs/sym-link? f))]
      (fs/set-posix-file-permissions f (without-write f)))))

(defn- store-parts
  "What of the bare git repository `store` a fetch changes: its directories — itself, objects' and
   refs' — where git puts a new file in an old one's place, and the files beside its configuration and
   below refs, none of which it writes in place. Never `config`, nor hooks/,
   info/ and objects/info/, which name a program, another repository's objects or what git skips and
   which no fetch of nido's writes: those are `:kept`, with all they hold. The objects git writes without a write bit itself."
  [store]
  (let [kids (fn [d] (when (fs/directory? d) (fs/list-dir d)))
        refs (when (fs/exists? (fs/path store "refs")) (tree (fs/path store "refs")))
        kept (mapcat tree (filter fs/exists? (map #(fs/path store %) ["config" "hooks" "info" "objects/info"])))
        kept? (set (map str kept))]
    {:kept kept
     :dirs (remove (comp kept? str) (concat [store (fs/path store "objects")] (filter fs/directory? (kids (fs/path store "objects")))
                                            (filter fs/directory? refs)))
     :files (remove (comp kept? str) (concat (filter fs/regular-file? (kids store)) (filter fs/regular-file? refs)))}))

(defn- seal-store!
  "Take every write bit from the bare git repository `store`, its directories last."
  [store]
  (let [{:keys [kept files dirs]} (store-parts store)]
    (doseq [k kept] (mode! k (if (fs/directory? k) sealed-dir sealed-file)))
    (doseq [x files] (mode! x sealed-file))
    (doseq [d dirs] (mode! d sealed-dir))))

(defn ^{:malli/schema [:=> [:cat :any fn?] :any]}
  make-repository!
  "Where no whole bare git repository stands at `store`, have `init` make one, called with where: beside
   `store`, under a name nobody can guess, and given `store`'s name only once it is whole and, on the
   control volume, sealed. What a kill left half made, there or under such a name, goes. What `init`
   answered, or nil where one stood. The caller sees that one runs at a time."
  [store init]
  (let [whole? (fn [d] (every? #(fs/exists? (fs/path d %)) ["HEAD" "config" "refs" "objects/pack"]))
        prefix (str (fs/file-name store) ".making-")
        tmp    (fs/path (fs/parent store) (str prefix (random-uuid)))
        sweep! #(doseq [d (fs/list-dir (fs/parent store)) :when (str/starts-with? (str (fs/file-name d)) prefix)]
                  (fs/delete-tree d {:force true}))]
    (when-not (whole? store)
      (sweep!)
      (try
        (let [r (init (str tmp))]
          (when (whole? tmp)
            ;; a directory is given another name only while it can itself be written
            (when (on-volume? store) (seal-store! tmp) (mode! tmp open-dir))
            (when (fs/exists? store {:nofollow-links true}) (fs/delete-tree store {:force true}))
            (into-place! tmp store)
            (when (on-volume? store) (mode! store sealed-dir)))
          r)
        (finally (sweep!))))))

(defn ^{:malli/schema [:=> [:cat :any fn?] :any]}
  repository-unsealed
  "The answer of `f`, run while the bare git repository `store` can be fetched into, and sealed after,
   where it lies on the control volume: every file it holds stays sealed meanwhile, and its hooks and
   where it looks for objects whole — only its other directories are open, for git to put files into. One a kill left
   open is sealed first. The caller sees that one runs at a time."
  [store f]
  (if-not (on-volume? store)
    (f)
    (do
      (when (fs/exists? store)
        (seal-store! store)
        (doseq [d (:dirs (store-parts store))] (mode! d open-dir)))
      (try (f)
           (finally (when (fs/exists? store) (seal-store! store)))))))
