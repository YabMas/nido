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
           (java.nio.file CopyOption Files StandardCopyOption)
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

(defn- short-hash [v]
  (subs (format "%064x" (BigInteger. 1 (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (pr-str v) "UTF-8")))) 0 16))

(defn- file-names
  "The names of the two stores: what they hold is of this home and of the homes its records can have
   been carried from (`origins`, in one order whatever the machine's list says); the groups, of the
   definitions of `vocab` as well — its every relation, its admission and its residency — and the
   parses of the parser whose code key is `parser`. A release's own directory is in neither."
  [home origins vocab parser]
  {:groups (str "groups-" store-format "-" (short-hash [home origins]) "-"
                (short-hash [(into (sorted-map) (:hashes vocab)) (get-in vocab [:admission :declared]) (get-in vocab [:residency :declared])])
                ".db")
   :parses (str "parses-" store-format "-" (short-hash [home origins parser]) ".db")})

(defn- store-files
  "The files of every store under `home`, whatever they were made under, each with SQLite's own beside
   it: a format and what it was made under, as `file-names` names one or an earlier release did."
  [home]
  (filter #(re-matches #"(groups|parses)-\d+(-[0-9a-f]{16})*\.db(-wal|-shm|-journal)?" (.getName ^java.io.File %))
          (.listFiles (store-dir home))))

(defn- drop-stores!
  "Delete the store files under `home` whose names `drop?` holds of."
  [home drop?]
  (doseq [^java.io.File f (store-files home) :when (drop? (.getName f))] (io/delete-file f true)))

(defn- of-store? [store] #(str/starts-with? % (str store "-")))

(defn- causes [t] (take-while some? (iterate #(.getCause ^Throwable %) t)))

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

;; what a group holds is read only once its stream is needed, so a store that opens and restores may
;; still fail a step, however late and under whatever name the engine gives it. The store is asked.
(defn- groups-files
  "The files of groups under `home`: the one the last life made its own (`file-names`), having deleted
   any other, or what stood there before a life that did not get so far."
  [home]
  (sort (filter #(re-matches #"groups-.*\.db" (.getName ^java.io.File %)) (store-files home))))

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
  [{:keys [home stopping read-back] :as d}]
  (try
    (let [files (groups-files home)]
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
   read of the life before found broken, is deleted and made again."
  [{:keys [home parses-broken]} file]
  (when @parses-broken
    (drop-stores! home (of-store? "parses"))
    (reset! parses-broken false))
  (let [open #(parse/service (policy/of [:derivation :parse-bytes]) {:disk (str file)})]
    (parse/declare-readers!
     (try (open)
          (catch Throwable t
            (when-not (unreadable? t false) (throw t))
            (log! "its parses cannot be read, and are made again:" (ex-message t))
            (drop-stores! home (of-store? "parses"))
            (open)))
     derived/entry-readers)))

(defn- given
  "The bindings a relation is computed under: `fetch`, how the fold reads a blob; how what a reading is
   handed of a state has its paths resolved under the home; and how a reading reads an entry, out of
   the parse service `svc`, its content's paths resolved the same way. A content that is not held throws
   out of the parse, so nothing is kept for it."
  [{:keys [parses-broken] :as d} fetch resolve-paths svc]
  {#'fold/*fetch* fetch
   #'aspects/*resolve* resolve-paths
   (requiring-resolve vocab/entry-reader)
   (fn [kind digest read-as]
     (try (parse/parsed svc kind digest #(read-as (resolve-paths (fetch digest))))
          (catch SQLException e
            (if (unreadable? e false)
              ;; it is the parses that broke: this life ends by it, whichever thread found it, and
              ;; nothing thrown blames the groups
              (do (reset! parses-broken true)
                  (wake! d)
                  (throw (ex-info (str "the parses cannot be read: " (ex-message e)) {:failure {:rule :parses-broken}})))
              (throw e)))))})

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

(defn- write-status!
  "Write what the derivation is doing to its file, whole or not at all. A status that cannot be
   written stops nothing."
  [{:keys [home status steps commits life turned-at] :as d}]
  ;; what is told is taken before the writing: what changes meanwhile is still to be told
  (let [s @status behind (lag d)]
    (try
      (let [at (now-ms)
            f (io/file home "core" "derivation.edn")
            tmp (io/file home "core" "derivation.edn.tmp")]
        (spit tmp (pr-str (merge s
                                 {:at at
                                  :pid (.pid (java.lang.ProcessHandle/current))
                                  :lag behind
                                  :heap-after-collection-mb (guard/after-collection-mb)
                                  :store-bytes (reduce + (map #(.length ^java.io.File %) (store-files home)))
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

(defn- keep!
  "Let ended and idle streams leave memory, and write what the steps changed to the store."
  [d e]
  (engine/sweep! e)
  (engine/flush! e)
  (let [{:keys [dir evicted pos]} (:state (engine/value e))
        away (count evicted)]
    ;; a life got past where the last one ended, and kept it: whatever ended it is over
    (when (> pos (:pos @(:failures d) -1)) (reset! (:failures d) nil))
    (tell! d {:flushed pos :resident (- (count dir) away) :evicted away})))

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
                more? (or full? (behind? d pos))
                since (or unflushed-since (when (pos? n) (now-ms)))
                due (when since (- (+ since (policy/of [:derivation :flush-ms])) (now-ms)))
                flush? (and since (or (<= due 0) (<= (policy/of [:derivation :flush-positions]) (- pos flushed))))]
            (when flush? (keep! d e))
            ;; over the soft budget, the coldest streams leave memory
            (guard/soften! g)
            (tell! d {:state (if full? :catching-up :running) :guard nil})
            (when-not (or more? (:caught-up-s @(:status d)))
              (tell! d {:caught-up-s (/ (quot (- (now-ms) started-at) 100) 10.0)}))
            (let [told-in (told-when-due! d)]
              ;; with nothing to tell or to flush it blocks until a commit, a trip, parses found
              ;; broken or a stop
              (when-not (or more? (behind? d pos) @(:tripped g) @parses-broken)
                (park! d (when-let [dues (seq (remove nil? [told-in (when-not flush? due)]))]
                           (reduce min dues)))))
            (recur (if flush? pos flushed) (when-not flush? since))))))))

(defn- live!
  "One life of the engine, from its store to whatever ends it."
  [{:keys [home code life] :as d}]
  (let [dir (io/file home "core")
        code (code)
        vocab (checked-vocabulary code)
        {:keys [rehome origins]} (clutch/rehoming)
        parser (symbol (namespace vocab/entry-reader))
        names (file-names home origins vocab
                          (or (get code parser)
                              (throw (ex-info "the entries' parser has no code key" {:ns parser}))))
        file #(io/file (store-dir home) (names %))
        lg (mlog/open (str dir "/murmur.db") vocab {:blobs (blob/directory (str dir "/blobs") {:root home}) :read-only true})
        fetch (fn [dig] (vocab/blob-value (or (blob/fetch (:blobs lg) dig)
                                              (throw (ex-info "a blob the log names is not held" {:digest dig})))))]
    (try
      (raise! d (or ((get-in lg [:storage :last])) 0))
      ;; not before there is a vocabulary and a log to make others from
      (drop-stores! home (fn [n] (not-any? #(str/starts-with? n %) (vals names))))
      (let [svc (parse-service! d (file :parses))]
        (try
          (let [given (given d fetch #(clutch/resolve-home-refs home % rehome) svc)]
            (with-bindings given
              (let [{e :engine st :store from :from}
                    (try (restored (file :groups) lg vocab)
                         (catch Throwable t
                           (when-not (unreadable? t true) (throw t))
                           (log! "its store cannot be read, and is made again from the log:" (ex-message t))
                           (drop-stores! home (of-store? "groups"))
                           (restored (file :groups) lg vocab)))
                    server (serve/server e)]
                (try
                  (reset! life {:id (str (random-uuid)) :engine e :server server :given given :parses svc})
                  (tell! d {:state :catching-up :position (position e) :from from})
                  (let [g (guard/guard {:engine e :soft-mb (policy/of [:derivation :soft-mb])
                                        :hard-mb (policy/of [:derivation :hard-mb])
                                        :on-halt [#(serve/cut-off-all! server) #(parse/empty! svc)]
                                        :on-trip #(wake! d)})]
                    (try (follow! d e server g) (finally (guard/disarm! g))))
                  ;; the life first: whoever subscribes after the cut sees that it ended
                  (finally (reset! life nil) (serve/cut-off-all! server) (groups/close-store! st))))))
          (finally (parse/close-service! svc))))
      (finally (mlog/close! lg)))))

(defn- run-loop
  "Lives, one after the other, each after a longer wait while they end where the last one did."
  [{:keys [stopping failures home] :as d}]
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
            (drop-stores! home (of-store? "groups")))
          (loop []
            ;; it steps nothing while it waits, and still tells how far behind that leaves it
            (let [left (- until (now-ms))]
              (when (and (pos? left) (not @stopping))
                (park! d (if-let [told-in (told-when-due! d)] (min told-in left) left))
                (recur))))))
      (recur))))

;; ── interface ────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :map]} start
  "Start the derivation over the log under the nido home (:home opts), on a thread of its own, and
   answer at once. Options:
     :code     (fn []) -> every namespace's code key (`nido.core.code-key`), called on the thread
     :commits  the writer's window of commit times (`nido.core.latency`), told beside its own"
  [{:keys [home code commits]}]
  (let [d {:home home :code code :commits commits
           :committed (AtomicLong. 0) :stopping (atom false)
           ;; {:id :engine :server :given :parses} while one runs: the engine, who it tells of its steps,
           ;; what its relations are computed under, and the parse service
           :life (atom nil) :parses-broken (atom false)
           :status (atom {:state :starting}) :told (atom nil) :written-at (atom 0)
           :thread (atom nil) :failures (atom nil) :read-back (atom nil) :steps (latency/window) :started-at (now-ms) :turned-at (atom (now-ms))}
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
    (wake! d))
  nil)

(defn- unavailable [rel why] {:failed {:rel rel :rule :unavailable :why why}})

(defn ^{:malli/schema [:=> [:cat :map :keyword :map] :map]} read-rel
  "The rows of the relation `rel` whose attributes equal `where`'s, at the position the derivation `d`
   is at: {:ok rows}, row key to row, or {:failed …}, its :rule :unavailable while no engine runs or
   memory halted it. The one way a relation is read, from any thread: a read of a stream that left
   memory computes it there, so it is given the blobs and parses the engine's own steps are."
  [d rel where]
  (if-let [{:keys [engine given] :as life} @(:life d)]
    (try (with-bindings given (engine/read-rel engine rel where))
         (catch Exception e
           ;; the life it read from ended meanwhile, its stores closed under it
           (if (identical? life @(:life d)) (throw e) (unavailable rel "the engine is starting again"))))
    (unavailable rel "no engine runs")))

(defn ^{:malli/schema [:=> [:cat :map :keyword :map [:maybe :map]] :map]} subscribe!
  "Subscribe to the slice `where` of the relation `rel` that the derivation `d` keeps: {:ok {:life id
   :resumed? b :next (fn [timeout-ms]) :close (fn [])}}, `next` answering the subscription's messages as
   `nido.libraries.murmur.client` reads them, the last a :cut-off, or {:failed …}, saying the :rule.

   What it is sent first holds everything committed when it asked, which it waits for under the read
   socket's deadline (:behind once that passed). `from`, {:life :pos}, is what a view it already has
   reflects: it is sent only what came after while the engine of that life runs, a position saying
   nothing of the definitions another one had; any other is sent the whole, as nil is. {:wrong why}
   says that rows it held were found not to be these, and is counted in the status.

   It serves what every step keeps, and starts reading nothing: a relation the steps do not keep, or
   a stream the vocabulary does not admit, is refused."
  [{:keys [life status ^AtomicLong committed] :as d} rel where from]
  (when-let [why (:wrong from)]
    (swap! status update :followers-wrong (fn [w] {:n (inc (:n w 0)) :rel rel :why why :at (now-ms)}))
    (wake! d))
  (let [asked (.get committed)
        until (+ (now-ms) (policy/of [:read :wait-ms]))
        refused (fn [rule why & {:as more}] {:failed (merge {:rel rel :rule rule :why why} more)})]
    (loop []
      (if-let [{:keys [id engine server given] :as now} @life]
        (let [{:keys [pos halted maintained]} (:state (engine/value engine))]
          (cond
            halted (unavailable rel "memory over budget halted the engine")
            (not (contains? maintained rel)) (refused :not-kept (str "no step keeps " rel))
            (and (:ws where) (not (streams/read? (:ws where)))) (refused :not-read (str "nothing is derived of " (:ws where)))
            (and (< pos asked) (<= until (now-ms))) (refused :behind "the engine is catching up" :position pos :at-least asked)
            (< pos asked) (do (Thread/sleep 5) (recur))
            :else
            (try
              (let [sub (with-bindings given
                          (serve/subscribe! server rel (cond-> {:where where}
                                                         (and (= id (:life from)) (int? (:pos from))) (assoc :from (:pos from)))))]
                ;; one registered after its life ended is told of nothing any more
                (if (identical? now @life)
                  {:ok {:life id :resumed? (boolean (:resumed? sub))
                        :next #(serve/take! sub %) :close #(serve/unsubscribe! server sub)}}
                  (unavailable rel "the engine is starting again")))
              (catch Exception e
                (cond (not (identical? now @life)) (unavailable rel "the engine is starting again")
                      (:failure (ex-data e)) {:failed (:failure (ex-data e))}
                      :else (throw e))))))
        (unavailable rel "no engine runs")))))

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
