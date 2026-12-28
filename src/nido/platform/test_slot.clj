(ns nido.platform.test-slot
  "The machine-wide test slot every full test suite runs holding: at most `capacity` at once — one —
   whatever project, clutch or nido home a suite runs for, first come first served.

   It stands beside the memory admission gate, never inside it. The gate asks whether a start fits
   in memory; the slot asks whether another suite is running. The two share no record, directory,
   lock, environment variable or code.

   Each start at the slot is a record under one directory, `<machine directory>/test-slot/slot` —
   the host's ~/.nido for the harness on a host, the home volume in nido's runtime — unless
   `NIDO_TEST_SLOT_ROOT` names another: `<id>.edn` says who it is for and whether it waits or holds,
   and `<id>.lock` is held under an OS file lock by the start's process for as long as it waits or
   holds. A record whose lock can be taken belongs to a process that has gone. Any reader removes
   it, so a holder killed mid-run, SIGKILL included, frees the slot without a timeout, a sweep or a
   cleanup step — once no Job it started under its hold in a container of its own may still run:
   each is noted beside the record before it starts (`note-job!`), since such a one outlives it. Every admission is decided under one more lock, `gate.lock`, so two waiters never
   both take the last place.

   Waiters are admitted strictly in arrival order. A waiter says whom it waits behind when it first
   waits, whenever that changes, and at least once a minute; it never gives up on a timer.

   A holder hands its hold to the processes it starts through `hold-env`: a start whose environment
   names a live hold of the same slot (`NIDO_TEST_SLOT_LEASE`) runs under it at once instead of
   queueing behind it. That is how a landing's inner suite runs inside the landing's hold.

   Every hold appends a line to a log under the machine directory, when it is admitted and when it
   ends. Nothing here reads that log."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.sealed :as sealed])
  (:import
   [java.io File]
   [java.nio.channels FileChannel]
   [java.nio.file Files OpenOption StandardOpenOption]
   [java.time Instant]))

(def ^:private capacity
  "How many starts may hold the slot at once, machine-wide. One: the failure the slot removes is
   one machine oversubscribed by suites running together."
  1)

(defn- machine-root
  "The slot's directory: one for the whole machine, shared by every process on it whatever nido
   home or clutch it runs for — under the machine directory, never /tmp, so it lives where the
   machine's other gates do (in nido's runtime, the home volume)."
  []
  (str (io/file (str (clutch/machine-dir)) "test-slot" "slot")))

(def ^:private root-env
  "The variable naming a slot of its own for the processes that see it, in place of the machine's:
   what `bb nido:test` gives every suite child, so nothing a test runs reaches the machine's slot."
  "NIDO_TEST_SLOT_ROOT")

(def ^:private lease-env
  "The variable naming the hold a process was started under. Only `hold-env` sets it."
  "NIDO_TEST_SLOT_LEASE")

(defn- ^:dynamic *getenv*
  "This process's environment variable `k`. Tests rebind this."
  [k]
  (System/getenv k))

(defn- ^:dynamic *root*
  "Where the records live: the machine's slot, unless `NIDO_TEST_SLOT_ROOT` names another. Always
   absolute — a relative name is resolved against this process's cwd here, once — so a child handed
   it (`hold-env`) names the same directory from whatever cwd it starts in. Tests rebind this."
  []
  (let [declared (*getenv* root-env)]
    (.getAbsoluteFile (io/file (if (str/blank? declared) (machine-root) declared)))))

(defn- ^:dynamic *log-root*
  "Where the log of holds lives: under the machine directory, which a reboot keeps. Tests rebind
   this."
  []
  (io/file (str (clutch/machine-dir)) "test-slot" "log"))

(def ^:private ^:dynamic *poll-ms*
  "How long a waiter sleeps between two readings of the line."
  500)

(def ^:private ^:dynamic *say-every-ms*
  "The longest a waiter goes without saying whom it waits behind."
  60000)

;; java.nio rather than babashka.fs, as in the admission gate: nothing here needs bb.

(defn- file ^File [dir & parts] (reduce #(File. ^File %1 ^String %2) (io/file (str dir)) parts))

(defn- record-file [id] (file (*root*) (str id ".edn")))
(defn- lock-file [id] (file (*root*) (str id ".lock")))

(def ^:private held
  "This process's own records, id → the open channel whose lock keeps each one live. A process
   never probes its own lock files — opening and closing a second channel on a file can drop the
   lock the first holds — so a record listed here is live by definition."
  (atom {}))

(def ^:private monitor
  "File locks exclude processes, not threads: the decision is also serialized in-process."
  (Object.))

(defn- self-pid [] (.pid (java.lang.ProcessHandle/current)))

(defn- open-channel ^FileChannel [f]
  (FileChannel/open (.toPath (io/file f))
                    (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE])))

(defn- delete-if-exists! [f] (Files/deleteIfExists (.toPath (io/file f))))

(defn- write-record!
  "Replace `id`'s record in one rename, so a reader sees the old record or the new, never half."
  [{:keys [id] :as rec}]
  (sealed/write-new! (record-file id) (pr-str rec)))

(defn- job-notes
  "The files noting the Jobs started under hold `id` in slot directory `root`."
  [root id]
  (filter #(str/starts-with? (.getName ^File %) (str id ".job-")) (or (.listFiles (io/file (str root))) [])))

(def ^:private ^:dynamic *may-run?*
  "Whether a Job may still run in the Enclosure of an id, what could not be read included: `with-slot`'s
   caller says how that is read, and unsaid, each may."
  (constantly true))

(def ^:private ran-at
  "When each noted Job was last read as one that may run, so the line, read often, asks seldom."
  (atom {}))

(defn- noted-jobs
  "The Jobs noted under hold `id`: a write killed midway noted nothing, no start came of it."
  [id]
  (remove #(str/ends-with? (.getName ^File %) ".tmp") (job-notes (*root*) id)))

(defn- job-runs? [note]
  (let [enc (try (sealed/read-text note) (catch Exception _ nil)) now (System/currentTimeMillis)]
    (or (nil? enc) (< (- now (get @ran-at enc 0)) 10000)
        (when (*may-run?* enc) (swap! ran-at assoc enc now) true))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :string] :any]}
  note-job!
  "Note, where environment `env` names a hold (`hold-env`), that a Job is about to start under it in
   Enclosure `enclosure`: the hold then stands while that Job may run, its holder gone or not."
  [env enclosure]
  (when-let [id (not-empty (get env lease-env))]
    (let [root (io/file (or (not-empty (get env root-env)) (str (*root*))))]
      (when (.exists (io/file root (str id ".edn")))
        (sealed/write-new! (io/file root (str id ".job-" (random-uuid))) enclosure)))))

(defn- locked?
  "Whether another process holds the lock of record `id`. A lock that can be taken was let go; one
   that cannot be tested reads as held, so no slot is given away on a file that could not be read."
  [id]
  (let [f (lock-file id)]
    (and (.exists f)
         (try
           (with-open [ch (open-channel f)]
             (nil? (.tryLock ch)))
           ;; OverlappingFileLockException: another thread here is probing it this instant.
           (catch IllegalStateException _ true)
           (catch Exception _ true)))))

(defn- live?
  "Whether the process that wrote `id` still holds its lock, or a Job started under it may still run
   (`note-job!`)."
  [id]
  (or (contains? @held id) (locked? id) (boolean (some job-runs? (noted-jobs id)))))

(defn- forget! [id]
  (delete-if-exists! (record-file id))
  (run! delete-if-exists! (job-notes (*root*) id))
  ;; and a half-written copy, which a write killed midway leaves
  (doseq [^File f (.listFiles (io/file (str (*root*))))
          :when (and (str/starts-with? (.getName f) (str id ".edn.")) (str/ends-with? (.getName f) ".tmp"))]
    (delete-if-exists! f))
  (delete-if-exists! (lock-file id)))

(defn- read-records
  "Every live record, in arrival order; a dead one is removed on the way."
  []
  (->> (or (.listFiles (io/file (str (*root*)))) [])
       (keep (fn [^File f]
               (let [n (.getName f)]
                 (when (str/ends-with? n ".edn")
                   (let [id (subs n 0 (- (count n) 4))]
                     (if (live? id)
                       (try (edn/read-string (slurp f)) (catch Exception _ nil))
                       (do (forget! id) nil)))))))
       (sort-by (juxt :arrival :id))
       vec))

(defn- with-gate*
  "Run `f` holding the slot's gate: the one lock every admission is decided under."
  [f]
  (locking monitor
    (.mkdirs (io/file (str (*root*))))
    (with-open [ch (open-channel (file (*root*) "gate.lock"))]
      (.lock ch)
      (f))))

(defn- log-hold!
  "Append one line for `rec` at `event` (:admitted or :ended) to the log of holds. A line that
   cannot be written is said on stderr and lost; the hold stands."
  [rec event]
  (try
    (let [now  (System/currentTimeMillis)
          line (str (pr-str (assoc (select-keys rec [:id :pid :workstream :worktree :command :arrival])
                                   :event event :at now))
                    "\n")
          dir  (*log-root*)
          f    (file dir (str (* 86400000 (quot now 86400000)) ".edn"))]
      (.mkdirs (io/file (str dir)))
      (Files/write (.toPath f) (.getBytes line "UTF-8")
                   ^"[Ljava.nio.file.OpenOption;"
                   (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/APPEND])))
    (catch Exception e
      (binding [*out* *err*]
        (println (str "nido test slot: could not log a hold: " (ex-message e)))))))

;; ---------------------------------------------------------------------------
;; The line
;; ---------------------------------------------------------------------------

(defn- admissible?
  "Whether the waiter `id` may take the slot, among the live `records`: fewer than `capacity` hold
   it, and no waiter arrived before it."
  [id records]
  (let [holding (filter #(= :holding (:state %)) records)
        first-w (first (filter #(= :waiting (:state %)) records))]
    (and (< (count holding) capacity) (= id (:id first-w)))))

(defn- place
  "Whom the waiter `id` waits behind among `records` — the holder when one holds, else the first
   waiter ahead of it — and its place in line, 1 for the next to be admitted."
  [id records]
  (let [waiting (filterv #(= :waiting (:state %)) records)
        n       (count (take-while #(not= id (:id %)) waiting))]
    {:ahead (or (first (filter #(= :holding (:state %)) records))
                (when (pos? n) (first waiting)))
     :place (inc n)}))

(defn- iso [ms] (str (Instant/ofEpochMilli ms)))

(defn- wait-line
  "What a waiter says: whom it waits behind, its place, and how long it has waited."
  [{:keys [ahead place waited-ms]}]
  (str "nido test slot: waiting"
       (if ahead
         (str " behind " (if (= :holding (:state ahead)) "the holder " "an earlier waiter ")
              "— workstream " (or (:workstream ahead) "none")
              " · worktree " (:worktree ahead)
              " · command " (:command ahead)
              " · since " (iso (:since ahead))
              " (pid " (:pid ahead) ")")
         " for the slot to be released")
       " — place " place " in line, waited " (quot waited-ms 1000) "s"))

(defn- say-wait [w]
  (binding [*out* *err*]
    (println (wait-line w))
    (flush)))

(defn- join!
  "Join the line for `who`: write a waiting record under the gate, its arrival after every live
   record's, and hold its lock for as long as this start lives. Answers the record."
  [who]
  (let [id (format "%d-%d-%s" (self-pid) (System/currentTimeMillis)
                   (subs (str (random-uuid)) 0 8))]
    (with-gate*
      (fn []
        (let [ch (open-channel (lock-file id))]
          (try
            (.lock ch)
            (swap! held assoc id ch)
            (let [now  (System/currentTimeMillis)
                  newest (reduce max 0 (map :arrival (read-records)))
                  rec  {:id id :pid (self-pid) :arrival (max now (inc newest))
                        :workstream (some-> (:workstream who) str not-empty)
                        :worktree (str (:worktree who)) :command (str (:command who))
                        :state :waiting :since now}]
              (write-record! rec)
              rec)
            (catch Throwable t
              (swap! held dissoc id)
              (.close ch)
              (forget! id)
              (throw t))))))))

(defn- leave!
  "End the record `id` this process holds: let go of its lock, and drop its record — unless a Job
   noted under it may still run, one this process stopped waiting for: the record then stands, as a
   killed holder's does, until a reader can say that Job is over."
  [id]
  (let [runs? (boolean (some job-runs? (noted-jobs id)))]
    (locking monitor
      (let [ch (get @held id)]
        (try (when-not runs? (forget! id))
             (finally
               (swap! held dissoc id)
               (when ch (.close ^FileChannel ch))))))))

(defn- take-when-first!
  "Under the gate, admit the waiter `rec` when it is first and there is room: its record rewritten
   as holding. Answers the holding record, or {:waiting (place …)}."
  [rec]
  (with-gate*
    (fn []
      (let [records (read-records)]
        (if (admissible? (:id rec) records)
          (let [h (assoc rec :state :holding :since (System/currentTimeMillis))]
            (write-record! h)
            (log-hold! h :admitted)
            h)
          {:waiting (place (:id rec) records)})))))

(defn- inherited-hold
  "The live holding record this process's environment names, in this slot, or nil: a name that is
   not a live hold here is ignored."
  []
  (when-let [id (not-empty (*getenv* lease-env))]
    (when (.exists (record-file id))
      (some #(when (and (= id (:id %)) (= :holding (:state %))) %) (read-records)))))

(defn ^{:malli/schema [:=> [:cat :map :map fn?] :any]}
  with-slot
  "Call `(f hold)` holding the slot for a start `who` describes — {:workstream :worktree :command}.

   When this process's environment names a live hold of this slot (`hold-env`), `f` runs at once
   under that hold and nothing is written. Otherwise the start joins the line and waits, in arrival
   order, saying whom it waits behind when it first waits, whenever that changes and at least once
   a minute — through `(:on-wait opts)` when given, called with {:ahead :place :waited-ms}, else on
   stderr — and sets no bound on the wait. The hold is released however `f` ends, and by its
   process's death, once no Job started under it may run: `(:may-run? opts)`
   answers that of an Enclosure's id."
  [who opts f]
  (binding [*may-run?* (or (:may-run? opts) *may-run?*)]
    (if-let [h (inherited-hold)]
      (f h)
      (let [say!  (or (:on-wait opts) say-wait)
            rec   (join! who)
            t0    (System/currentTimeMillis)]
        (try
          (let [hold (loop [last-ahead ::none said-at nil]
                       (let [r (take-when-first! rec)]
                         (if-let [w (:waiting r)]
                           (let [now       (System/currentTimeMillis)
                                 ahead-id  (:id (:ahead w))
                                 say?      (or (nil? said-at)
                                               (not= ahead-id last-ahead)
                                               (>= (- now said-at) *say-every-ms*))]
                             (when say? (say! (assoc w :waited-ms (- now t0))))
                             (Thread/sleep (long *poll-ms*))
                             (recur ahead-id (if say? now said-at)))
                           r)))]
            (try (f hold)
                 (finally (log-hold! hold :ended))))
          (finally (leave! (:id rec))))))))

(defn ^{:malli/schema [:=> [:cat :SlotHold] :boolean]}
  own?
  "Whether `hold`, as `with-slot` handed it, is one this process took, rather than the one its
   environment names (`hold-env`), which the process that started it holds. Its :pid does not say:
   two containers' processes can carry the same one."
  [hold]
  (not= (:id hold) (*getenv* lease-env)))

(defn ^{:malli/schema [:=> [:cat :SlotHold] [:map-of :string :string]]}
  hold-env
  "The environment a holder gives a child so that a start the child makes runs under `hold`
   instead of waiting behind it: the hold, and the slot it is held in."
  [hold]
  {lease-env (str (:id hold))
   root-env  (str (*root*))})

(defn ^{:malli/schema [:=> [:cat [:map-of :string :string] :string] [:map-of :string :string]]}
  isolated-env
  "`env`, a whole environment, answered whole with a slot of its own in `dir` and no hold named in
   it: what a suite runs each child's environment through, so nothing a test runs reaches the
   machine's slot or the suite's own hold."
  [env dir]
  (-> env (dissoc lease-env) (assoc root-env (.getAbsolutePath (io/file (str dir))))))
