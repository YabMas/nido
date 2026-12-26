(ns nido.core.derivation
  "The readings' engine inside the core: one thread that keeps nido's derived relations
   (`nido.core.vocab`) at the log's end, beside the writer and never in its way.

   HIDES the engine, the store its groups are kept in, when both are written, and what is done when
   either fails or memory runs short.

   What the writer does for it is `changed!`: raise a number and wake the thread. Everything else
   happens on the thread, over its own read-only connection to the log.

   The store is `<home>/core/readings/groups-<n>.db`, `n` the format of what Murmur keeps of a group.
   It is derived from the log alone and holds each path as the log keeps it, so it names no home; it
   is deleted, and the log folded again, when it cannot be read.

   One life of the engine: open the store, restore its last cut, then step in batches, the heap
   looked at around every one, and every so many positions, or a while after the first not kept,
   let finished streams go and write what changed to the store. A life ends when any of it throws;
   the next starts from the store after a wait that doubles. There is no shutdown step: a kill loses
   what was stepped since the last flush.

   What it is doing is in `<home>/core/derivation.edn`, written only once something happened."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.core.fold :as fold]
            [nido.core.latency :as latency]
            [nido.core.policy :as policy]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.guard :as guard]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.store :as store]
            [nido.libraries.murmur.vocab :as mvocab])
  (:import (java.lang.management ManagementFactory)
           (java.nio.file CopyOption Files StandardCopyOption)
           (java.sql SQLException)
           (java.util.concurrent.atomic AtomicLong)
           (java.util.concurrent.locks LockSupport)
           (java.util.function LongBinaryOperator)))

(def ^:private store-format
  "The format of what Murmur keeps of a group in its store (`engine/flush!`, `groups`). Murmur's own
   code is in no relation's hash, so raise this when a store an earlier Murmur wrote would be
   misread: the old file is deleted and the log folded into a new one."
  1)

(defn- log! [& xs] (binding [*out* *err*] (apply println "nido.core.derivation:" xs) (flush)))

(defn- now-ms ^long [] (System/currentTimeMillis))

;; ── the store's file ─────────────────────────────────────────────────────────

(defn- store-dir [home] (io/file home "core" "readings"))
(defn- store-file [home] (io/file (store-dir home) (str "groups-" store-format ".db")))

(defn- store-files
  "The files of every store under `home`, of any format, each with SQLite's own beside it."
  [home]
  (filter #(re-matches #"groups-\d+\.db(-wal|-shm|-journal)?" (.getName ^java.io.File %))
          (.listFiles (store-dir home))))

(defn- drop-stores!
  "Delete the store files under `home` that `drop?` holds of."
  [home drop?]
  (doseq [^java.io.File f (store-files home) :when (drop? f)] (io/delete-file f true)))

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
(defn- read-through!
  "Read every group of the store under `home` back, one at a time, until told to stop."
  [{:keys [home stopping]}]
  (let [g (groups/open-store (str (store-file home)))]
    (try
      (groups/reduce-entries g (fn [_ {:keys [state-text]}] (when-not @stopping (edn/read-string state-text)) nil) nil)
      (finally (groups/close-store! g)))))

(defn- written
  "The length of the store's file under `home` and when it was last written: another once anything is
   written to it."
  [home]
  (let [^java.io.File f (store-file home)] [(.length f) (.lastModified f)]))

(defn- holds-unreadable?
  "Whether the store under `home` holds a group that does not read back. One found to hold none is
   not looked through again until it is written to: a life that fails for a reason of its own ends
   over the same store every time."
  [{:keys [home stopping read-back] :as d}]
  (try
    (when (and (.isFile ^java.io.File (store-file home)) (not= @read-back (written home)))
      (read-through! d)
      (when-not @stopping (reset! read-back (written home))))
    false
    (catch Throwable t (unreadable? t true))))

(defn- store-lost?
  "Whether a life that ended with `t` ended over a store that cannot be read. Only what may have come
   of a group is worth looking through the store for: not memory running out, nor an SQLite error,
   which says itself whether the file can be read."
  [d t]
  (or (unreadable? t false)
      (and (not-any? #(or (instance? Error %) (instance? SQLException %)) (causes t))
           (holds-unreadable? d))))

;; ── one life of the engine ───────────────────────────────────────────────────

(defn- failed! [what failure]
  (throw (ex-info (str what " failed at " (:pos failure) ", " (:rel failure) ": " (:why failure)) {:failure failure})))

(defn- checked-vocabulary [code]
  (let [{:keys [ok] :as r} (mvocab/vocabulary (assoc vocab/declaration :code code))]
    (or ok (throw (ex-info "nido's vocabulary is refused" {:failure r})))))

(defn- restored
  "An engine at the last cut of the store under `home`, or at 0 where it holds none it can use, with
   its store: the log after it is left to be stepped."
  [home lg vocab]
  (let [g (groups/open-store (str (store-file home)))]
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
  [{:keys [home status steps commits turned-at] :as d}]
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
                                  :commit-ms (some-> commits latency/summary)}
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
  "Step at most a batch, answering how many positions it applied. Each counts as the batch's mean."
  [{:keys [steps] :as d} e]
  (let [t (System/nanoTime)
        {:keys [ok failed]} (engine/step! e {:limit (policy/of [:derivation :batch])})
        n (count ok)]
    (when failed (failed! "a step" failed))
    (when (pos? n)
      (let [each (quot (- (System/nanoTime) t) n)]
        (dotimes [_ n] (latency/add! steps each)))
      (tell! d {:position (position e)}))
    n))

(defn- follow!
  "Keep the engine `e` at the log's end until told to stop, under the guard `g`."
  [{:keys [stopping started-at] :as d} e g]
  (loop [flushed (position e) unflushed-since nil]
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
          (let [n (batch! d e)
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
              ;; with nothing to tell or to flush it blocks until a commit, a trip or a stop
              (when-not (or more? (behind? d pos) @(:tripped g))
                (park! d (when-let [dues (seq (remove nil? [told-in (when-not flush? due)]))]
                           (reduce min dues)))))
            (recur (if flush? pos flushed) (when-not flush? since))))))))

(defn- live!
  "One life of the engine, from its store to whatever ends it."
  [{:keys [home code] :as d}]
  (drop-stores! home #(not (str/starts-with? (.getName ^java.io.File %) (str "groups-" store-format "."))))
  (let [dir (io/file home "core")
        vocab (checked-vocabulary (code))
        blobs (blob/directory (str dir "/blobs") {:root home})
        fetch (fn [dig] (vocab/blob-value (or (blob/fetch blobs dig)
                                              (throw (ex-info "a blob the log names is not held" {:digest dig})))))
        lg (mlog/open (str dir "/murmur.db") vocab {:blobs blobs :read-only true})]
    (try
      (raise! d (or ((get-in lg [:storage :last])) 0))
      (binding [fold/*fetch* fetch]
        (let [{e :engine st :store from :from}
              (try (restored home lg vocab)
                   (catch Throwable t
                     (when-not (unreadable? t true) (throw t))
                     (log! "its store cannot be read, and is made again from the log:" (ex-message t))
                     (drop-stores! home any?)
                     (restored home lg vocab)))]
          (try
            (reset! (:engine d) e)
            (tell! d {:state :catching-up :position (position e) :from from})
            (let [g (guard/guard {:engine e :soft-mb (policy/of [:derivation :soft-mb])
                                  :hard-mb (policy/of [:derivation :hard-mb])
                                  :on-trip #(wake! d)})]
              (try (follow! d e g) (finally (guard/disarm! g))))
            (finally (reset! (:engine d) nil) (groups/close-store! st)))))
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
            (drop-stores! home any?))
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
           :committed (AtomicLong. 0) :stopping (atom false) :engine (atom nil)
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
