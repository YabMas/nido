(ns nido.core.derivation
  "The readings' engine inside the core: one thread that keeps nido's derived relations
   (`nido.core.vocab`) at the log's end, beside the writer and never in its way.

   HIDES the engine, the store its groups are kept in, the parses its relations read, when they are
   written, what a read must be given, and what is done when any of them fails or memory runs short.

   What the writer does for it is `changed!`: raise a number and wake the thread. Everything else
   happens on the thread, over its own read-only connection to the log.

   Two files under `<home>/core/readings` hold what is derived: `groups-….db` the relations' groups
   and `parses-….db` the ledger entries they read, parsed. A row may hold a path as it is under this
   home, so each file's name says what its content was made under (`file-names`), and one of another
   name is deleted once the log it would be made again from is open. The groups' says under which
   definitions, too: a relation that moved may have to be computed for every stream in one act, which
   no guard on memory interrupts, so whatever moved, the log is folded again, in batches, over the
   parses kept. Both are derived from the log alone: one that cannot be read is deleted and made again.

   A relation's function may read a blob, or an entry's parse. Whoever computes one is given both
   (`given`): the thread's steps, every read, which goes through `read-rel`, and what a subscriber is
   sent first (`subscribe!`).

   Subscribers are told of each step as the thread makes it, each through a bounded queue of its own:
   one that does not keep up is cut off, and no step waits for it. They last as long as the engine
   they subscribed to: when its life ends, or memory halts it, each is cut off.

   One life of the engine: open the store, restore its last cut, then step in batches, the heap
   looked at around every one, and every so many positions, or a while after the first not kept,
   let finished streams go and write what changed to the store. A life ends when any of it throws;
   the next starts from the store after a wait that doubles. There is no shutdown step: a kill loses
   what was stepped since the last flush.

   What it is doing is in `<home>/core/derivation.edn`, written only once something happened."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.core.aspects :as aspects]
            [nido.core.derived :as derived]
            [nido.core.fold :as fold]
            [nido.core.latency :as latency]
            [nido.core.policy :as policy]
            [nido.core.store :as core-store]
            [nido.core.streams :as streams]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.guard :as guard]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.parse :as parse]
            [nido.libraries.murmur.serve :as serve]
            [nido.libraries.murmur.store :as store]
            [nido.libraries.murmur.vocab :as mvocab]
            [nido.platform.clutch :as clutch])
  (:import (java.lang.management ManagementFactory)
           (java.nio.channels FileChannel OverlappingFileLockException)
           (java.nio.file CopyOption Files OpenOption StandardCopyOption StandardOpenOption)
           (java.security MessageDigest)
           (java.sql SQLException)
           (java.util.concurrent.atomic AtomicLong)
           (java.util.concurrent.locks LockSupport)
           (java.util.function LongBinaryOperator)))

(def ^:private store-format
  "The format of what Murmur keeps of a group in its store (`engine/flush!`, `groups`) and of a parse,
   and of how a content's paths are resolved (`clutch/resolve-home-refs`). Neither's code is in a
   relation's hash or an entry's parser's, so raise this when what an earlier one wrote would be
   misread: the old files are deleted and the log folded into new ones."
  1)

(defn- log! [& xs] (binding [*out* *err*] (apply println "nido.core.derivation:" xs) (flush)))

(defn- now-ms ^long [] (System/currentTimeMillis))

;; ── the stores' files ────────────────────────────────────────────────────────

(defn- store-dir ^java.io.File [home] (io/file home "core" "readings"))

(defn- next-dir
  "Where `prepare!` makes the store of groups of a release that does not run yet, apart from that of the
   one that does: no engine of a core reads, writes or deletes anything here but to take a finished one.
   The parses are not here: every release's lie in `store-dir`, a file for each parser."
  ^java.io.File [home]
  (io/file home "core" "readings-next"))

(defn- short-hash [v]
  (subs (format "%064x" (BigInteger. 1 (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (pr-str v) "UTF-8")))) 0 16))

(defn- file-names
  "The names of the two stores: what they hold is of this home and of the homes its records can have
   been carried from (`origins`, in one order whatever the machine's list says) and, where an import
   carried its log here, of the `moves` its blobs are read through; the groups, of the
   definitions of `vocab` as well — its every relation, its admission and its residency — and the
   parses of the parser whose code key is `parser`. A release's own directory is in neither."
  [home origins moves vocab parser]
  (let [under (cond-> [home origins] (seq moves) (conj (into (sorted-map) moves)))]
  {:groups (str "groups-" store-format "-" (short-hash under) "-"
                (short-hash [(into (sorted-map) (:hashes vocab)) (get-in vocab [:admission :declared]) (get-in vocab [:residency :declared])])
                ".db")
   :parses (str "parses-" store-format "-" (short-hash (conj under parser)) ".db")}))

(defn- whole-mark
  "The file beside the store of groups named `n` in `dir` that says it was once folded to the log's
   end: one without it goes on from wherever its making stopped, the log's start perhaps."
  ^java.io.File [dir n]
  (io/file dir (str n ".whole")))

(defn- store-files
  "The files of every store in `dir`, whatever they were made under, each with SQLite's own and its
   `whole-mark` beside it: a format and what it was made under, as `file-names` names one or an earlier release did."
  [^java.io.File dir]
  (filter #(re-matches #"(groups|parses)-\d+(-[0-9a-f]{16})*\.db(-wal|-shm|-journal|\.whole)?" (.getName ^java.io.File %))
          (.listFiles dir)))

(defn- mark-of
  "The name of the store the file named `n` says is whole (`whole-mark`), or nil where it is none."
  [n]
  (second (re-matches #"(.*)\.whole" n)))

(defn- drop-stores!
  "Delete the store files in `dir` whose names `drop?` holds of: the marks first, so a kill on the way
   leaves none that says so of a store no longer there, and SQLite's own files last, so it leaves none
   without the write-ahead file it is read with."
  [dir drop?]
  (doseq [^java.io.File f (sort-by #(let [n (.getName ^java.io.File %)] (cond (mark-of n) 0 (str/ends-with? n ".db") 1 :else 2)) (store-files dir))
          :when (drop? (.getName f))]
    (io/delete-file f true)))

(defn- whole-in?
  "Whether the store of groups named `n` lies whole in `dir`."
  [dir n]
  (and (.exists (whole-mark dir n)) (.exists (io/file dir n))))

(defn- whole-under?
  "Whether the store of groups named `n` stands whole under `home`: among the running release's, among
   the prepared, or halfway between the two, its mark yet to follow it (`take-prepared!`)."
  [home n]
  (let [own (store-dir home) here (next-dir home)]
    (or (whole-in? own n) (whole-in? here n)
        (and (.exists (whole-mark here n)) (.exists (io/file own n))))))

(defn- last-prepared
  "The name of the store of groups `prepare!` made whole last under `home`, taken over by a core since
   or not; nil where none is left. The mark of one it made says when; that of one a core folded itself
   says nothing."
  [home]
  (->> (for [dir [(store-dir home) (next-dir home)]
             ^java.io.File f (store-files dir)
             :let [n (mark-of (.getName f))
                   ;; one may be moved or deleted meanwhile
                   at (when n (try (parse-long (slurp f)) (catch java.io.IOException _ nil)))]
             :when at]
         [at n])
       sort last second))

(defn- waiting-prepared
  "The name of the store `last-prepared` tells of where no core has taken it over yet, or nil."
  [home]
  (when-let [n (last-prepared home)]
    (when (and (whole-in? (next-dir home) n) (not (whole-in? (store-dir home) n))) n)))

(defn- of-file?
  "Whether a store file is the one named `n`, or one kept beside it."
  [n]
  #(str/starts-with? % n))

(defn- drop-own!
  "Delete the store `k`, :groups or :parses, of the derivation `d`: its own, never another release's.
   Before a life named its own none was opened, and nothing is deleted."
  [{:keys [dir names]} k]
  (when-let [n (get @names k)] (drop-stores! dir (of-file? n))))

(defn- causes [t] (take-while some? (iterate #(.getCause ^Throwable %) t)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} of-the-machine?
  "Whether `t`, thrown by `prepare!`, is of the machine and not of the release's own code: memory, a
   disk that is full, fails or may not be read, a store another process kept locked, that does not open
   or that is damaged, or a blob the clutch's log names and does not hold. Told by what the machine says: a statement SQLite refuses, a file that is not there or a stack that ran over are
   the code's own."
  [t]
  (boolean
   (some #(or (::machine? (ex-data %))
              (and (instance? VirtualMachineError %) (not (instance? StackOverflowError %)))
              ;; busy, no memory, an I/O error, corrupt, full, cannot open, locking failed, no database
              (and (instance? SQLException %)
                   (contains? #{5 7 10 11 13 14 15 26} (bit-and 0xff (.getErrorCode ^SQLException %))))
              (instance? java.nio.file.AccessDeniedException %)
              (and (instance? java.io.IOException %)
                   (re-find #"(?i)no space left|input/output error|too many open files|quota exceeded|cannot allocate memory|permission denied|read-only file system"
                            (str (ex-message %)))))
         (causes t))))

(defn- ran-short?
  "Whether `t` says that memory or the disk ran out, that a file was locked or that the log lacks what
   it names: none leaves a store other than as it was last written whole."
  [t]
  (boolean
   (some #(or (::machine? (ex-data %))
              (instance? OutOfMemoryError %)
              ;; busy, no memory, full
              (and (instance? SQLException %) (contains? #{5 7 13} (bit-and 0xff (.getErrorCode ^SQLException %))))
              (and (instance? java.io.IOException %)
                   (re-find #"(?i)no space left|too many open files|quota exceeded|cannot allocate memory" (str (ex-message %)))))
         (causes t))))

(defn- unreadable?
  "Whether `t` says the store itself cannot be read: SQLite calls the file corrupt (11) or no
   database (26), or — while a cut was being restored — what it holds did not read as state. Memory
   running out, or a store another process has locked, says nothing of what it holds."
  [t restoring?]
  (let [sql (first (filter #(instance? SQLException %) (causes t)))]
    (cond
      sql (contains? #{11 26} (bit-and 0xff (.getErrorCode ^SQLException sql)))
      (some #(instance? Error %) (causes t)) false
      :else (and restoring? (nil? (:failure (ex-data t)))))))

(defn- parses-unreadable?
  "Whether `t` says the file of parses cannot be used: SQLite cannot read (10) or open (14) it, or calls
   it corrupt (11) or no database (26). Unlike the store of groups (`unreadable?`) it is only a saving,
   so one the machine keeps from being read is given up as a broken one is."
  [t]
  (boolean (some #(and (instance? SQLException %)
                       (contains? #{10 11 14 26} (bit-and 0xff (.getErrorCode ^SQLException %))))
                 (causes t))))

;; what a group holds is read only once its stream is needed, so a store that opens and restores may
;; still fail a step, however late and under whatever name the engine gives it. The store is asked.
(defn- groups-files
  "The files of groups of the derivation `d`: the one its last life made its own (`file-names`), none
   before a life got so far."
  [{:keys [dir names]}]
  (when-let [n (:groups @names)] (filter #(= n (.getName ^java.io.File %)) (store-files dir))))

(defn- read-through!
  "Read every group of the store in `file` back, one at a time, until told to stop."
  [{:keys [stopping]} file]
  (let [g (groups/open-store (str file))]
    (try
      (groups/reduce-entries g (fn [_ {:keys [state-text]}] (when-not @stopping (edn/read-string state-text)) nil) nil)
      (finally (groups/close-store! g)))))

(defn- written
  "What `files` are, how long each is and when it was last written: another once anything is written
   to one."
  [files]
  (mapv (fn [^java.io.File f] [(.getName f) (.length f) (.lastModified f)]) files))

(defn- holds-unreadable?
  "Whether the store of groups under `home` holds one that does not read back. One found to hold none is
   not looked through again until it is written to: a life that fails for a reason of its own ends
   over the same store every time."
  [{:keys [stopping read-back] :as d}]
  (try
    (let [files (groups-files d)]
      (when (not= @read-back (written files))
        (run! #(read-through! d %) files)
        (when-not @stopping (reset! read-back (written files)))))
    false
    (catch Throwable t (unreadable? t true))))

(defn- store-lost?
  "Whether a life that ended with `t` ended over a store of groups that cannot be read. Only what may
   have come of a group is worth looking through the store for: not memory running out, nor an SQLite
   error, which says itself whether the file can be read, nor parses found broken."
  [{:keys [parses-broken] :as d} t]
  (or (unreadable? t false)
      (and (not @parses-broken)
           (not-any? #(or (instance? Error %) (instance? SQLException %)) (causes t))
           (holds-unreadable? d))))

;; ── one life of the engine ───────────────────────────────────────────────────

(defn- failed! [what failure]
  (throw (ex-info (str what " failed at " (:pos failure) ", " (:rel failure) ": " (:why failure)) {:failure failure})))

(defn- checked-vocabulary [code]
  (let [{:keys [ok] :as r} (mvocab/vocabulary (assoc vocab/declaration :code code))]
    (or ok (throw (ex-info "nido's vocabulary is refused" {:failure r})))))

(defn- restored
  "An engine at the last cut of the store in `file`, or at 0 where it holds none it can use, with
   its store: the log after it is left to be stepped."
  [file lg vocab]
  (let [g (groups/open-store (str file))]
    (try
      (let [{:keys [ok failed from]} (store/cold-start {:log lg :vocab vocab :store g :policies {} :to 0})]
        (when failed (failed! "the start" failed))
        {:engine ok :store g :from from})
      (catch Throwable t (groups/close-store! g) (throw t)))))

(defn- position [e] (get-in (engine/value e) [:state :pos] 0))

(defn- park!
  "Wait until woken (`wake!`), or for `ms` where it is not nil. The caller looks at what it would be
   woken for just before: a wake that came earlier may have been spent on another wait."
  [{:keys [stopping] :as d} ms]
  (when-not @stopping
    (if ms (LockSupport/parkNanos d (* 1000000 (long (max 1 ms)))) (LockSupport/park d))))

(defn- wake! [d] (LockSupport/unpark ^Thread @(:thread d)))

(defn- behind? [{:keys [^AtomicLong committed]} pos] (< (long pos) (.get committed)))

(defn- raise! [{:keys [^AtomicLong committed]} pos]
  (.accumulateAndGet committed (long pos) (reify LongBinaryOperator (applyAsLong [_ a b] (max a b)))))

;; ── what a relation's function is given ──────────────────────────────────────

(defn- parse-service!
  "The parse service of one life, its disk store in `file`: a store that cannot be opened, or that a
   read of the life before found broken, is deleted and made again. Where it cannot be deleted, or the
   one made again is no better, this life keeps its parses in memory alone, and the next tries the disk
   again. One that cannot be opened and lies among another derivation's stores is that one's to delete:
   it is noted as broken, and this throws. Where `file` is nil there is no room for one, and the
   parses are kept in memory alone."
  [{:keys [parses-broken parses-remade dir] :as d} ^java.io.File file]
  (let [service (fn [opts]
                  (parse/service (policy/of [:derivation :parse-bytes])
                                 (assoc opts :remade #(log! "an entry is parsed again:" %))))
        without (fn [why]
                  (reset! parses-remade false)
                  (log! "its parses cannot be kept on disk, and are kept in memory alone:" why)
                  (service {}))
        again! (fn [why]
                 (drop-own! d :parses)
                 (cond
                   (.exists file) (without (str why ", and the file could not be deleted"))
                   @parses-remade (without why)
                   :else
                   (do (log! "its parses cannot be read, and are made again:" why)
                       (reset! parses-remade true)
                       (try (service {:disk (str file)})
                            (catch SQLException e
                              (when-not (parses-unreadable? e) (throw e))
                              (without (ex-message e)))))))
        [broken _] (reset-vals! parses-broken nil)]
    (parse/declare-readers!
     (cond
       (nil? file) (without "there is no room for them")
       broken      (again! broken)
       :else
       (try (service {:disk (str file)})
            (catch SQLException e
              (when-not (parses-unreadable? e) (throw e))
              (when-not (= dir (.getParentFile file))
                (reset! parses-broken (or (ex-message e) (str (class e))))
                (throw e))
              (again! (ex-message e)))))
     derived/entry-readers)))

(defn- noting
  "`f`, which reads for a relation's function, a failure of the machine's in it noted in `d`: the engine
   says of a function that threw only that it did."
  [{:keys [machine-failed]} f]
  (fn [& args]
    (try (apply f args)
         (catch Exception e
           (when (of-the-machine? e) (reset! machine-failed e))
           (throw e)))))

(defn- given
  "The bindings a relation is computed under: `fetch`, how the fold reads a blob; how what a reading is
   handed of a state has its paths resolved under the home; and how a reading reads an entry, out of
   the parse service `svc`, its content's paths resolved the same way. A content that is not held throws
   out of the parse, so nothing is kept for it."
  [{:keys [parses-broken] :as d} fetch resolve-paths svc]
  {#'fold/*fetch* (noting d fetch)
   #'aspects/*resolve* resolve-paths
   (requiring-resolve vocab/entry-reader)
   (noting d
    (fn [kind digest read-as]
     (let [logs (volatile! nil)]
      (try (parse/parsed svc kind digest #(try (read-as (resolve-paths (fetch digest)))
                                               (catch SQLException e (vreset! logs e) (throw e))))
          (catch SQLException e
            ;; one the log's own database threw says nothing of the parses
            (if (and (not (identical? e @logs)) (parses-unreadable? e))
              ;; it is the parses that broke: this life ends by it, whichever thread found it, and
              ;; nothing thrown blames the groups
              (do (reset! parses-broken (or (ex-message e) (str (class e))))
                  (wake! d)
                  (throw (ex-info (str "the parses cannot be read: " (ex-message e))
                                  {:failure {:rule :parses-broken} ::machine? true})))
              (throw e)))))))})

;; ── what it says of itself ───────────────────────────────────────────────────

(defn- thread-figures
  "The CPU time and the bytes allocated so far by thread `t`."
  [^Thread t]
  (let [mx (ManagementFactory/getThreadMXBean)
        id (.getId t)]
    {:cpu-ms (quot (.getThreadCpuTime mx id) 1000000)
     :allocated-bytes (when (instance? com.sun.management.ThreadMXBean mx)
                        (.getThreadAllocatedBytes ^com.sun.management.ThreadMXBean mx id))}))

(defn- lag
  "How far what the derivation tells of its position is behind the last commit it was told of."
  [{:keys [status ^AtomicLong committed]}]
  (max 0 (- (.get committed) (long (or (:position @status) 0)))))

(def ^:private most-noted "How many commits not stepped yet are told apart by when they were made." 64)

(defn- noted
  "`waiting`, oldest first, {:pos :at} of the commits not stepped yet, with the one at `pos` made at `at`.
   Where there are too many every two neighbours become one, as old as the older: what it says of when a
   commit was made is never too late, and too early by no more than the time between two it once told apart."
  [waiting pos at]
  (cond (<= (long pos) (long (:pos (peek waiting) -1))) waiting
        (< (count waiting) most-noted) (conj waiting {:pos pos :at at})
        :else (conj (mapv (fn [[a b]] (assoc a :pos (:pos (or b a)))) (partition-all 2 waiting)) {:pos pos :at at})))

(defn- await-step!
  "Forget the commits stepped once the engine is at `pos`, and note those it was told of by no `changed!`."
  [{:keys [waiting ^AtomicLong committed]} pos]
  (let [to (.get committed) at (now-ms)]
    (swap! waiting (fn [w] (let [left (into [] (drop-while #(<= (long (:pos %)) (long pos))) w)]
                             (if (< (long pos) to) (noted left to at) left))))))

(defn- standing
  "Whether the rows a client asks for can be had, as a client is told that is served none:
     {:state :starting}              it is not known yet what there is to go on from
     {:state :making :done percent}  the log is folded into a new store, there being none to go on from
     {:state :failed :why :at}       the engine ended, and starts again after a wait
     {:state :behind :since}         it goes on from its store, and is not at the log's end."
  [{:keys [status waiting ^AtomicLong committed]}]
  (let [{:keys [state making? position failure]} @status]
    (cond
      (= :starting state) {:state :starting}
      (= :failed state) {:state :failed :why (:why failure) :at (:at failure)}
      making?           {:state :making :done (min 99 (quot (* 100 (long (or position 0))) (max 1 (.get committed))))}
      :else             {:state :behind :since (:at (first @waiting))})))

(defn- halted-standing
  "How the rows stand, as `standing` says it, while memory halted the engine: it dropped them and works
   nothing into them, so it is neither behind nor making them, and starts again once there is room."
  [{:keys [status]} why]
  {:state :failed :why why :at (or (:halted-at @status) (now-ms))})

(defn- overdue
  "What a client that is served is told while a commit has waited to be stepped longer than the policy's
   :behind-ms: {:state :behind :since :pos}, :since when the oldest such was made and :pos the newest such,
   from which on its rows are current again; nil before."
  [{:keys [waiting]}]
  (let [until (- (now-ms) (long (policy/of [:follower :behind-ms])))]
    (when-let [late (seq (take-while #(< (long (:at %)) until) @waiting))]
      {:state :behind :since (:at (first late)) :pos (:pos (last late))})))

(defn- write-status!
  "Write what the derivation is doing to its file, whole or not at all. A status that cannot be
   written stops nothing."
  [{:keys [home status steps commits life turned-at mark] :as d}]
  ;; what is told is taken before the writing: what changes meanwhile is still to be told
  (let [s @status behind (lag d)]
    (try
      (let [at (now-ms)
            f (io/file home "core" "derivation.edn")
            tmp (io/file home "core" "derivation.edn.tmp")]
        (spit tmp (pr-str (merge s
                                 {:at at
                                  :pid (.pid (java.lang.ProcessHandle/current))
                                  :mark mark
                                  :lag behind
                                  :heap-after-collection-mb (guard/after-collection-mb)
                                  :store-bytes (reduce + (map #(.length ^java.io.File %) (store-files (store-dir home))))
                                  :step-ms (latency/summary steps)
                                  :commit-ms (some-> commits latency/summary)
                                  ;; the relations that read an entry and are not declared to: none should
                                  :undeclared (some-> @life :parses parse/metrics :undeclared not-empty)
                                  ;; parses another process's lock kept from the disk, in this life
                                  :parses-not-kept (some-> @life :parses parse/metrics :not-kept (as-> n (when (pos? n) n)))}
                                 (thread-figures (Thread/currentThread)))))
        (Files/move (.toPath tmp) (.toPath f)
                    (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING StandardCopyOption/ATOMIC_MOVE]))
        ;; the times it tells are of the last one or two of these
        (when (<= (+ @turned-at (policy/of [:derivation :times-ms])) at)
          (reset! turned-at at)
          (latency/turn! steps)
          (some-> commits latency/turn!)))
      (catch Throwable t (log! "its status could not be written:" (ex-message t))))
    (reset! (:written-at d) (now-ms))
    (reset! (:told d) [s behind])))

(defn- tell!
  "Take `m` into what the derivation says of itself; it is written when due (`told-when-due!`)."
  [{:keys [status]} m]
  (swap! status merge m))

(defn- told-when-due!
  "Write the status if something happened since it was written, a commit it has yet to step
   included, and the last writing is old enough; answers how long until it is due, or nil when
   there is nothing to tell."
  [{:keys [status told written-at] :as d}]
  (when (not= [@status (lag d)] @told)
    (let [left (- (+ @written-at (policy/of [:derivation :status-ms])) (now-ms))]
      (if (pos? left) left (do (write-status! d) nil)))))

;; ── the loop ─────────────────────────────────────────────────────────────────

(defn- always-settled [f] (f) true)

(defn- alone-at-next!
  "Call `f` as the one process at the stores in `next-dir`, once no other is: nil, `f` not called, where
   `wait?` is false and another is."
  [home wait? f]
  (.mkdirs (next-dir home))
  (with-open [channel (FileChannel/open (.toPath (io/file home "core" "readings-next.lock"))
                                        (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
    (when (if wait? (.lock channel) (try (.tryLock channel) (catch OverlappingFileLockException _ nil)))
      (f))))

(defn- drop-others!
  "Delete the stores of other releases, once no release is being put in place of another (`:when-settled`):
   until then the one that ran may be put back, and goes on from its own. Another parser's parses stay as
   well while a store is being made or waits to be taken over: they may be what its release reads."
  [{:keys [home dir names when-settled]}]
  (let [others (remove (fn [n] (some #((of-file? %) n) (vals @names))) (map #(.getName ^java.io.File %) (store-files dir)))
        {parses true groups false} (group-by #(str/starts-with? % "parses-") others)
        unread? #(nil? (waiting-prepared home))]
    (when groups (when-settled #(drop-stores! dir (set groups))))
    (when (and parses (unread?))
      (when-settled (fn [] (alone-at-next! home false #(when (unread?) (drop-stores! dir (set parses)))))))))

(defn- tidy-next!
  "Delete what no upgrade goes on from in `next-dir`, nothing while a store is being made there or an
   upgrade is under way: every whole store but the one made last, that one too once a core took it
   over; and, once in the derivation `d`'s time, what a preparation that was killed left."
  [{:keys [home when-settled tidied]}]
  (let [here (next-dir home)
        left (fn []
               (let [fs    (map #(.getName ^java.io.File %) (store-files here))
                     kept  (waiting-prepared home)
                     old   (remove #{kept} (keep mark-of fs))]
                 (filter (fn [n] (or (some #((of-file? %) n) old)
                                     (not (or @tidied (and kept ((of-file? kept) n))))))
                         fs)))]
    (cond (empty? (left)) (reset! tidied true)
          (when-settled (fn [] (alone-at-next! home false #(drop-stores! here (set (left)))))) (reset! tidied true))))

(defn- keep!
  "Let ended and idle streams leave memory, and write what the steps changed to the store."
  [d e]
  (engine/sweep! e)
  (engine/flush! e)
  (let [{:keys [evicted pos] held :dir} (:state (engine/value e))
        away (count evicted)
        mark (whole-mark (:dir d) (:groups @(:names d)))]
    (when-not (or (behind? d pos) (.exists mark)) (spit mark ""))
    (drop-others! d)
    (tidy-next! d)
    ;; a life got past where the last one ended, and kept it: whatever ended it is over
    (when (> pos (:pos @(:failures d) -1)) (reset! (:failures d) nil))
    (tell! d {:flushed pos :resident (- (count held) away) :evicted away})))

(defn- batch!
  "Step at most a batch, its subscribers told, answering how many positions it applied. Each counts as
   the batch's mean."
  [{:keys [steps] :as d} e server]
  (let [t (System/nanoTime)
        {:keys [ok failed]} (serve/publish! server {:limit (policy/of [:derivation :batch])})
        n (count ok)]
    (when failed (failed! "a step" failed))
    (when (pos? n)
      (let [each (quot (- (System/nanoTime) t) n)]
        (dotimes [_ n] (latency/add! steps each)))
      (tell! d {:position (position e)}))
    n))

(defn- follow!
  "Keep the engine `e` at the log's end, and `server`'s subscribers with it, until told to stop, under
   the guard `g`."
  [{:keys [stopping started-at parses-broken] :as d} e server g]
  (loop [flushed (position e) unflushed-since nil]
    (when @parses-broken (failed! "a read" {:pos (position e) :rel "an entry" :why "the parses cannot be read"}))
    (when-not @stopping
      (let [was-halted? (engine/halted? e)
            halted? (= :halted (guard/tick! g))]
        (when (and halted? (not was-halted?))
          (log! "memory over budget: derivation halted")
          (swap! (:status d) update :halts (fnil inc 0)))
        (if halted?
          (do (tell! d {:state :halted :guard (dissoc (peek @(:log g)) :at)})
              (let [told-in (told-when-due! d) look (policy/of [:derivation :guard-ms])]
                (park! d (if told-in (min told-in look) look)))
              (recur flushed unflushed-since))
          (let [n (batch! d e server)
                full? (>= n (policy/of [:derivation :batch]))
                pos (position e)
                _ (await-step! d pos)
                more? (or full? (behind? d pos))
                since (or unflushed-since (when (pos? n) (now-ms)))
                due (when since (- (+ since (policy/of [:derivation :flush-ms])) (now-ms)))
                flush? (and since (or (<= due 0) (<= (policy/of [:derivation :flush-positions]) (- pos flushed))))]
            (when flush? (keep! d e))
            ;; over the soft budget, the coldest streams leave memory
            (guard/soften! g)
            (tell! d {:state (if full? :catching-up :running) :guard nil :halted-at nil})
            (when (and (not more?) (:making? @(:status d))) (tell! d {:making? false}))
            (when-not (or more? (:caught-up-s @(:status d)))
              (tell! d {:caught-up-s (/ (quot (- (now-ms) started-at) 100) 10.0)}))
            (let [told-in (told-when-due! d)]
              ;; with nothing to tell or to flush it blocks until a commit, a trip, parses found
              ;; broken or a stop
              (when-not (or more? (behind? d pos) @(:tripped g) @parses-broken)
                (park! d (when-let [dues (seq (remove nil? [told-in (when-not flush? due)]))]
                           (reduce min dues)))))
            (recur (if flush? pos flushed) (when-not flush? since))))))))

(defn- take-prepared!
  "Make the store `prepare!` made whole for this release this home's own, in the place of one of the
   same name that never was whole. A kill between any two of its steps is gone on from by the next:
   the store moves before its mark, so a mark whose store is not beside it is of one moved already."
  [home {:keys [groups]}]
  (let [here (next-dir home) own (store-dir home)
        move! (fn [n] (let [from (io/file here n)]
                        (when (.exists from)
                          (Files/move (.toPath from) (.toPath (io/file own n))
                                      (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE])))))]
    (when (and (.exists (whole-mark here groups)) (not (whole-in? own groups)))
      (when (.exists (io/file here groups))
        (drop-stores! own (of-file? groups))
        (move! groups))
      (if (.exists (io/file own groups))
        (move! (.getName (whole-mark here groups)))
        ;; the store it was of is gone
        (io/delete-file (whole-mark here groups) true)))))

(defn- made-under
  "What the stores of the release this code is are made under, over the log of `home`: its checked
   vocabulary, the stores' names, how a path in a content is read under the home, and how a blob's
   value reads since an import carried the log here (`core-store/relocation`)."
  [home code]
  (let [code (code)
        vocab (checked-vocabulary code)
        {:keys [rehome origins]} (clutch/rehoming)
        {:keys [moves relocate]} (core-store/relocation (str (io/file home "core")))
        parser (symbol (namespace vocab/entry-reader))]
    {:vocab vocab :relocate (or relocate identity) :resolve-paths #(clutch/resolve-home-refs home % rehome)
     :names (file-names home origins moves vocab
                        (or (get code parser)
                            (throw (ex-info "the entries' parser has no code key" {:ns parser}))))}))

(defn- with-engine
  "Call `f` with an engine over the log under the home of `d`, at the last cut of its store of groups in
   the file `groups`, its entries' parses in the file `parses`, and with what it is computed under, all
   made under `made-under`'s answer: {:engine :from :given :parses :log-end}, `log-end` answering the
   position of the log's last commit now. Whatever was opened is closed when
   `f` ends."
  [{:keys [home] :as d} {:keys [vocab names resolve-paths relocate]} groups parses f]
  (let [dir (io/file home "core")
        lg (mlog/open (str dir "/murmur.db") vocab {:blobs (blob/directory (str dir "/blobs") {:root home}) :read-only true})
        fetch (fn [dig] (relocate (vocab/blob-value (or (blob/fetch (:blobs lg) dig)
                                                        (throw (ex-info "a blob the log names is not held" {:digest dig ::machine? true}))))))]
    (try
      (raise! d (or ((get-in lg [:storage :last])) 0))
      (reset! (:names d) names)
      (let [svc (parse-service! d parses)]
        (try
          (let [given (given d fetch resolve-paths svc)]
            (with-bindings given
              (let [{e :engine st :store from :from}
                    (try (restored groups lg vocab)
                         (catch Throwable t
                           (when-not (unreadable? t true) (throw t))
                           (log! "its store cannot be read, and is made again from the log:" (ex-message t))
                           (drop-own! d :groups)
                           (restored groups lg vocab)))]
                (try (f {:engine e :from from :given given :parses svc
                         :log-end #(or ((get-in lg [:storage :last])) 0)})
                     (finally (groups/close-store! st))))))
          (finally (parse/close-service! svc))))
      (finally (mlog/close! lg)))))

(defn- guarded
  "Call `f` with a guard over the engine `e`, `on-halt` run when memory runs over its hard budget."
  [d e on-halt f]
  (let [g (guard/guard {:engine e :soft-mb (policy/of [:derivation :soft-mb]) :hard-mb (policy/of [:derivation :hard-mb])
                        :on-halt on-halt :on-trip #(wake! d)})]
    (try (f g) (finally (guard/disarm! g)))))

(defn- live!
  "One life of the engine, from its store to whatever ends it."
  [{:keys [home code dir life] :as d}]
  (let [{:keys [names] :as under} (made-under home code)]
    (take-prepared! home names)
    (with-engine
      d under (io/file dir (:groups names)) (io/file dir (:parses names))
      (fn [{e :engine :keys [from given parses log-end]}]
        (let [server (serve/server e)]
          (try
            ;; before anyone can read it: whether its rows are whole
            (tell! d {:state :catching-up :position (position e) :from from
                      :making? (not (.exists (whole-mark dir (:groups names))))})
            (reset! life {:id (str (random-uuid)) :engine e :server server :given given :parses parses :log-end log-end})
            ;; at once: an upgrade waits to hear whether this release has what it goes on from
            (write-status! d)
            (guarded d e [;; before the cut: whoever it cuts off asks again, and is told since when
                          #(tell! d {:halted-at (now-ms)})
                          #(serve/cut-off-all! server) #(parse/empty! parses)] #(follow! d e server %))
            ;; the life first: whoever subscribes after the cut sees that it ended
            (finally (reset! life nil) (serve/cut-off-all! server))))))))

(defn- run-loop
  "Lives, one after the other, each after a longer wait while they end where the last one did."
  [{:keys [stopping failures] :as d}]
  (loop []
    (when-not @stopping
      (when-let [t (try (live! d) nil (catch Throwable t t))]
        (let [n (:n (swap! failures (fn [f] {:n (inc (:n f 0)) :pos (max (:pos f -1) (:position @(:status d) -1))})))
              wait (policy/backoff-ms (policy/of [:derivation :retry]) n)
              until (+ (now-ms) wait)]
          (log! "stopped, and starts again in" (quot wait 1000) "s:" (or (ex-message t) (str (class t))))
          (tell! d {:state :failed :failure {:at (now-ms) :why (or (ex-message t) (str (class t))) :in-a-row n}})
          (write-status! d)
          ;; looked through only once the failure is told: a large store takes a while
          (when (store-lost? d t)
            (log! "its store cannot be read, and is made again from the log")
            (drop-own! d :groups))
          (loop []
            ;; it steps nothing while it waits, and still tells how far behind that leaves it
            (let [left (- until (now-ms))]
              (when (and (pos? left) (not @stopping))
                (park! d (if-let [told-in (told-when-due! d)] (min told-in left) left))
                (recur))))))
      (recur))))

(defn- derivation-of
  "What a derivation over the log under `home` keeps of itself, on no thread yet."
  [{:keys [home code commits when-settled dir mark]}]
  {:mark mark :home home :code code :commits commits :when-settled (or when-settled always-settled)
   ;; where its stores lie
   :dir (or dir (store-dir home))
   :committed (AtomicLong. 0) :stopping (atom false)
   ;; {:pos :at} of a commit not stepped yet, and when it was told: how old the oldest there is can be
   :waiting (atom [])
   ;; the names of its stores, once a life knows them
   :names (atom nil)
   ;; whether what a killed preparation left was looked for
   :tidied (atom false)
   ;; {:id :engine :server :given :parses :log-end} while one runs: the engine, who it tells of its
   ;; steps, what its relations are computed under, the parse service, and where the log ends now
   :life (atom nil)
   ;; why a read found the parses broken, until the next life made them again
   :parses-broken (atom nil)
   ;; whether they were made again since a life last did without them on disk: broken once more, the next does
   :parses-remade (atom false)
   ;; the last failure of the machine's in what a relation's function reads
   :machine-failed (atom nil)
   :status (atom {:state :starting}) :told (atom nil) :written-at (atom 0)
   :thread (atom nil) :failures (atom nil) :read-back (atom nil) :steps (latency/window) :started-at (now-ms) :turned-at (atom (now-ms))})

(defn- step-to-end!
  "Step the engine `e` to where the log ended when it was opened, its store written on the way as
   `follow!` writes it and once more at the end."
  [d e g]
  (let [server (serve/server e)]
    (loop [flushed (position e)]
      (when (= :halted (guard/tick! g)) (throw (ex-info "memory over budget" {:position (position e) ::machine? true})))
      (when-let [why @(:parses-broken d)]
        (throw (ex-info (str "the parses cannot be read: " why) {:position (position e) ::machine? true})))
      (if (behind? d (position e))
        (let [_ (batch! d e server)
              pos (position e)
              flush? (<= (policy/of [:derivation :flush-positions]) (- pos flushed))]
          (when flush? (engine/sweep! e) (engine/flush! e))
          (guard/soften! g)
          (recur (if flush? pos flushed)))
        (do (engine/sweep! e) (engine/flush! e))))))

;; ── interface ────────────────────────────────────────────────────────────────

(defn- free-bytes [^java.io.File dir] (.getUsableSpace dir))

(defn- room!
  "Throw where the disk would be left with less than `:spare-bytes` by a store of groups in `dir` as large
   as the largest under `home`, twice over for its write-ahead file, and by parses made anew (`parses?`)
   as large as the largest there: the log lies on that disk."
  [home dir parses?]
  (let [size (fn [kind] (transduce (comp (filter #(re-matches (re-pattern (str kind "-.*\\.db")) (.getName ^java.io.File %)))
                                         (map #(.length ^java.io.File %)))
                                   max 0 (concat (store-files (store-dir home)) (store-files dir))))
        takes (+ (* 2 (size "groups")) (if parses? (size "parses") 0))
        free (free-bytes dir)
        mb #(quot % 1048576)]
    (when (< free (+ takes (policy/of [:derivation :spare-bytes])))
      (throw (ex-info (str "not enough free space: " (mb free) " MB free, "
                           (mb (+ takes (policy/of [:derivation :spare-bytes]))) " MB needed")
                      {::machine? true})))))

(defn- keep-alone!
  "Delete every store in `dir` but those named `kept`."
  [dir kept]
  (drop-stores! dir (fn [n] (not-any? #((of-file? %) n) kept))))

(defn- made!
  "`prepare!`'s making of the stores `under` says (`made-under`), alone at it under the home of `opts`; one
   made whole while it waited to be is as good."
  [{:keys [home code when-settled] :or {when-settled always-settled}} under]
  (let [here  (next-dir home)
        {:keys [groups parses]} (:names under)
        kept-parses (io/file (store-dir home) parses)]
    (if (whole-under? home groups)
      {:prepared :stands :groups groups}
      (let [d (derivation-of {:home home :code code :dir here})
            ;; the last one made whole stays until this one is: an upgrade may still go to its release
            last-whole (let [n (last-prepared home)] (when (and n (whole-in? here n)) n))
            fold! (fn [parses-file]
                    (with-engine
                      d under (io/file here groups) parses-file
                      (fn [{e :engine svc :parses}] (guarded d e [#(parse/empty! svc)] #(step-to-end! d e %)))))
            ;; whether the parses in that file broke under the fold, which is then gone on with from its last flush
            broke? (fn [parses-file]
                     (try (fold! parses-file) false
                          (catch Exception e
                            (when-not @(:parses-broken d) (throw e))
                            (reset! (:machine-failed d) nil)
                            true)))
            room? #(try (room! home here true) true
                        (catch clojure.lang.ExceptionInfo _ false))]
        (reset! (:thread d) (Thread/currentThread))
        ;; a mark whose store is gone would say it of the one made now
        (io/delete-file (whole-mark here groups) true)
        (when-settled #(keep-alone! here (remove nil? [groups last-whole])))
        (room! home here (not (.exists kept-parses)))
        (.mkdirs (store-dir home))
        (try
          (when (broke? kept-parses)
            ;; that file is for the core that reads it to delete: the next goes with this making
            (let [own-parses (when (room?) (io/file here parses))]
              ;; broken there too, they are kept in memory alone (`parse-service!`)
              (when (broke? own-parses) (fold! own-parses))))
          (catch Throwable e
            ;; of a relation's function that threw the engine says only that it did: what failed it was noted
            (let [m (when-not (of-the-machine? e) @(:machine-failed d))]
              ;; it may be the store gone on from that is damaged: the next begins at the log's start
              (when-not (ran-short? (or m e)) (drop-own! d :groups))
              (throw (if m (ex-info (str (ex-message e) ": " (ex-message m)) {::machine? true} e) e)))))
        ;; said only once the store is closed, its write-ahead file written back
        (spit (whole-mark here groups) (str (now-ms)))
        ;; the one made whole before goes now, or with the core's next look once an upgrade is over
        (when-settled #(keep-alone! here [groups]))
        {:prepared :made :groups groups}))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} prepare!
  "Make the stores this code's derivation goes on from, beside a core that runs another release over the
   nido home `:home`: {:prepared :stands|:made :groups <the store's name>}, :stands where a whole one
   stood already, which is answered whatever else is being made, else :made, the log folded to where it
   ended when this began. Throws where they could not be made. `:code` and `:when-settled` are as `start`
   takes them.

   What one stopped halfway made is not taken for whole, and the next goes on from it, unless it failed
   for anything but memory, the disk, a lock or a blob the log names and lacks: then it is deleted. While it is
   made, the running release's own and the last one made whole before are kept, and once it is whole
   only the running release's own beside it; any other is deleted, unless an upgrade is under way.
   Entries are parsed into the file cores keep this parser's parses in; where that cannot be read, into
   one that goes with the making, and where that cannot either, into memory alone. One process at a time makes any under a home: another waits for it."
  [{:keys [home code] :as opts}]
  (let [{{:keys [groups]} :names :as under} (made-under home code)]
    (if (whole-under? home groups)
      {:prepared :stands :groups groups}
      (alone-at-next! home true #(made! opts under)))))

(defn ^{:malli/schema [:=> [:cat :string :string] :boolean]} stands?
  "Whether the store of groups named `groups` stands whole under the nido home `home`, for a release to
   go on from."
  [home groups]
  (boolean (whole-under? home groups)))

(defn ^{:malli/schema [:=> [:cat :map] :map]} start
  "Start the derivation over the log under the nido home (:home opts), on a thread of its own, and
   answer at once. Options:
     :code     (fn []) -> every namespace's code key (`nido.core.code-key`), called on the thread
     :commits  the writer's window of commit times (`nido.core.latency`), told beside its own
     :when-settled (fn [f]) calls `f`, and answers true, where no release is being put in place of
               another, and lets none begin until `f` ended; else nil. The stores of other releases are
               deleted only so (default: it always calls it)
     :mark     what tells this start of a core from every other, written with what it says"
  [{:keys [home] :as opts}]
  (let [d (derivation-of opts)
        t (doto (Thread. ^Runnable #(run-loop d) "nido-core-derivation") (.setDaemon true))]
    (.mkdirs ^java.io.File (store-dir home))
    (reset! (:thread d) t)
    (.start t)
    d))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] :nil]} changed!
  "Tell the derivation `d` what the writer published, {:pos …} each: it catches up in its own time.
   Takes no lock, waits for nothing and does no I/O, whatever the derivation is doing."
  [d changes]
  (when-let [pos (reduce (fn [m c] (max (or m 0) (:pos c 0))) nil changes)]
    (raise! d pos)
    (swap! (:waiting d) noted pos (now-ms))
    (wake! d))
  nil)

(defn- unavailable [d rel why] {:failed {:rel rel :rule :unavailable :why why :standing (standing d)}})

(defn ^{:malli/schema [:=> [:cat :map :keyword :map] :map]} read-rel
  "The rows of the relation `rel` whose attributes equal `where`'s, at the position the derivation `d`
   is at: {:ok rows}, row key to row, or {:failed …}, its :rule :unavailable while no engine runs,
   memory halted it or its store is still being made from the log. The one way a relation is read, from
   any thread: a read of a stream that left memory computes it there, so it is given the blobs and
   parses the engine's own steps are."
  [d rel where]
  (let [{:keys [engine given] :as life} @(:life d)]
    (cond
      (nil? life) (unavailable d rel "no engine runs")
      (:making? @(:status d)) (unavailable d rel "its rows are still being made from the log")
      :else
      (try (with-bindings given (engine/read-rel engine rel where))
           (catch Exception e
             ;; the life it read from ended meanwhile, its stores closed under it
             (if (identical? life @(:life d)) (throw e) (unavailable d rel "the engine is starting again")))))))

(defn- log-end!
  "Where the log ends now, the derivation `d` told of it where it was not yet; nil while no engine runs."
  [{:keys [life ^AtomicLong committed] :as d}]
  (when-let [{:keys [log-end]} @life]
    ;; that life may end meanwhile, its log closed under it
    (when-let [pos (try (log-end) (catch SQLException _ nil))]
      (when (< (.get committed) (long pos)) (changed! d [{:pos pos}]))
      pos)))

(defn ^{:malli/schema [:=> [:cat :map :keyword :map [:maybe :map]] :map]} subscribe!
  "Subscribe to the slice `where` of the relation `rel` that the derivation `d` keeps: {:ok {:life id
   :resumed? b :next (fn [timeout-ms]) :overdue (fn []) :close (fn [])}}, `next` answering the
   subscription's messages as `nido.libraries.murmur.client` reads them, the last a :cut-off, and
   `overdue`, while a commit waits too long to be stepped, since when and at which position the rows
   are current again; or {:failed …}, saying the :rule and, where the rows will be had later, how that
   stands (:standing, `standing`, or `halted-standing` while memory halted the engine).

   What it is sent first holds everything committed when it asked, read of the log itself, since a
   commit is answered before the derivation is told of it; it waits for that under the read
   socket's deadline (:behind once that passed), or not at all while the store is made anew.
   `from`, {:life :pos}, is what a view it already has reflects: it is sent only what came after while the engine of that life runs, a position saying
   nothing of the definitions another one had; any other is sent the whole, as nil is. {:wrong why}
   says that rows it held were found not to be these, and is counted in the status.

   It serves what every step keeps, and starts reading nothing: a relation the steps do not keep, or
   a stream the vocabulary does not admit, is refused."
  [{:keys [life status] :as d} rel where from]
  (when-let [why (:wrong from)]
    (swap! status update :followers-wrong (fn [w] {:n (inc (:n w 0)) :rel rel :why why :at (now-ms)}))
    (wake! d))
  (let [asked (log-end! d)
        until (+ (now-ms) (policy/of [:read :wait-ms]))
        refused (fn [rule why & {:as more}] {:failed (merge {:rel rel :rule rule :why why} more)})]
    (loop []
      (if-let [{:keys [id engine server given] :as now} (when asked @life)]
        (let [{:keys [pos halted maintained]} (:state (engine/value engine))]
          (cond
            halted (let [why "memory over budget halted the engine"]
                     (refused :unavailable why :standing (halted-standing d why)))
            (not (contains? maintained rel)) (refused :not-kept (str "no step keeps " rel))
            (and (:ws where) (not (streams/read? (:ws where)))) (refused :not-read (str "nothing is derived of " (:ws where)))
            (and (< pos asked) (or (:making? @status) (<= until (now-ms))))
            (refused :behind "the engine is catching up" :position pos :at-least asked :standing (standing d))
            (< pos asked) (do (Thread/sleep 5) (recur))
            :else
            (try
              (let [sub (with-bindings given
                          (serve/subscribe! server rel (cond-> {:where where}
                                                         (and (= id (:life from)) (int? (:pos from))) (assoc :from (:pos from)))))]
                ;; one registered after its life ended is told of nothing any more
                (if (identical? now @life)
                  {:ok {:life id :resumed? (boolean (:resumed? sub))
                        :next #(serve/take! sub %) :overdue #(overdue d) :close #(serve/unsubscribe! server sub)}}
                  (unavailable d rel "the engine is starting again")))
              (catch Exception e
                (cond (not (identical? now @life)) (unavailable d rel "the engine is starting again")
                      (:failure (ex-data e)) {:failed (:failure (ex-data e))}
                      :else (throw e))))))
        (unavailable d rel "no engine runs")))))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} stop!
  "End the derivation's thread and wait for it. Nothing is written first, so its next start goes on
   from its last flush, as after a kill."
  [d]
  (reset! (:stopping d) true)
  (wake! d)
  (.join ^Thread @(:thread d))
  nil)

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]} status
  "What the derivation under nido home `home` last said of itself, or nil when it never did."
  [home]
  (let [f (io/file home "core" "derivation.edn")]
    (when (.isFile f) (edn/read-string (slurp f)))))
