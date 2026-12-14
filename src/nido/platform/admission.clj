(ns nido.platform.admission
  "The host-wide admission gate for the machine's memory and cores: every process that starts
   heavy work — an agent run, a session bring-up, a fukan reading — takes a lease here first, and
   waits until the start fits.

   A start of kind k is admitted when MemAvailable, less what every live lease still owes, covers
   k's measured cost plus `headroom-bytes`, and while memory pressure is at or below
   `pressure-threshold`. On Linux both come from /proc (MemAvailable, PSI); on macOS, which has
   neither, from the kernel's memorystatus (`darwin-reading`). A reading the host will not give
   waives only its own condition: the
   start goes ahead with a warning on stderr, and `status` says the gate is unmeasured. Nothing
   here stops, signals or throttles a process that is already running.

   A start may also request CPU, `:cpu` in centicores (100 is one core); one that requests none is
   never held on CPU. The capacity is the host's cores less one, kept for the person and the
   system (`cpu-capacity`), and a request larger than it is clamped to it, so every request can
   fit. What a live lease still reserves is its CPU less what the leases nested in it draw from it
   (`cpu-owed`). A start not nested in a live lease is admitted while the larger of what the
   leases reserve and the CPU busy — the 1-minute load average, or on macOS, whose load average
   counts more than CPU-runnable work, the minute average of what its processors measured
   (`measured-cpu-busy`) — plus its request, fits the capacity — the
   reservations cover the load average's lag behind starts just admitted, the load covers CPU used
   outside every lease — or whatever either reads while no lease reserves CPU, so the gate always
   admits one. A start nested in a live lease draws on its parent's unspent CPU first; what it
   asks beyond that, its excess, is judged on the load alone (and on the excesses admitted in the
   last `excess-lag-ms`, which the load cannot show yet), never on reservations: a parent waiting
   on its nested start holds a reservation but burns almost nothing, so reservations alone could
   hold two parents' nested starts behind each other forever. While no lease admitted with an
   excess is live on the machine, a nested start's excess is admitted whatever the load, so one
   always runs. Once admitted, an excess counts in what the leases reserve like any lease.

   The leases are files, one per start, under `/tmp/nido-admission/`, one directory for the host — or under the gate of its own
   `NIDO_ADMISSION_ROOT` names, which every `bb nido:test` run gets: `<id>.edn` says what the
   start is, and `<id>.lock` is held under an OS file lock by the start's process for as long as
   it waits or holds. A record whose lock can be taken belongs to a process that has gone, so a
   killed holder's lease ends with it and nothing has to time it out. Every decision is made under
   one more lock, `gate.lock`, so two processes never admit against the same free memory.

   What a lease still owes is derived at every reading, never stored: its cost, less the resident
   memory of the processes it covers (and their descendants), less the costs of the starts nested
   in it. A process is netted off the innermost lease covering it only. A start made inside a
   leased process learns its lease from the `NIDO_ADMISSION_LEASE` environment variable, or, in
   the leasing process itself, from the leases it holds — and draws on that lease first.

   Waiters are admitted strictly in order: every nested start before every start that is not
   nested, then by the caller's `:priority` within each of those two classes, then by arrival. A
   caller's priority therefore orders starts of its own class and can never lift a start that is
   not nested above one that is.

   A kind the cost table lacks has no default. An ordinary start of it is refused, and the refusal
   names the bench that measures it (`refusal-message`). The cost bench's own sample of it
   (`with-first-measurement`, or `wrap-command`'s `:first-measurement?`) is admitted as the kind's
   first measurement, only on an idle gate — no live lease, nobody ahead, pressure at or below the
   threshold, MemAvailable covering the headroom — and its lease carries no cost, so it reserves
   nothing; while it holds, only starts nested in it are admitted.

   Every admission appends one line to the admission log (`admissions`), which outlives the host's
   boot: what a reading of the host's throughput reconstructs a day's work from. Nothing here reads
   it, and a line that cannot be written costs the log that line, never the admission."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.host :as host]
   [nido.platform.launch :as launch])
  (:import
   [java.io File]
   [java.nio.channels FileChannel]
   [java.nio.file CopyOption Files OpenOption StandardCopyOption StandardOpenOption]))

;; java.nio rather than babashka.fs: the core, which wraps every run it launches, runs on a JVM
;; whose classpath carries no babashka.fs.

(defn- file ^File [dir & parts] (reduce #(File. ^File %1 ^String %2) (io/file (str dir)) parts))

(defn- move! [from to & opts]
  (Files/move (.toPath (io/file from)) (.toPath (io/file to))
              ^"[Ljava.nio.file.CopyOption;" (into-array CopyOption (cons StandardCopyOption/ATOMIC_MOVE opts))))

(defn- delete-if-exists! [f] (Files/deleteIfExists (.toPath (io/file f))))

;; ---------------------------------------------------------------------------
;; Declared values
;; ---------------------------------------------------------------------------

(def ^:private headroom-bytes
  "What must stay free beyond a start's own cost. On 2026-11-28 this host (89 GiB, 7 GiB swap,
   already full) read MemAvailable 51 GiB with a dozen session JVMs up, and the 2026-11-27 OOM
   came with MemAvailable near zero; 4 GiB keeps the kernel's page cache and the processes
   nothing leases (the desktop, a person's editor) out of the reclaim that ended in that kill."
  (* 4 1024 1024 1024))

(defn- ^:dynamic *headroom-override*
  "The headroom `NIDO_ADMISSION_HEADROOM_BYTES` declares for the processes that see it, or nil."
  []
  (some-> (System/getenv "NIDO_ADMISSION_HEADROOM_BYTES") parse-long))

(defn- headroom
  "The headroom in force: `headroom-bytes`, or more where `NIDO_ADMISSION_HEADROOM_BYTES`
   declares more — what an on-host demonstration narrows the gate with, rather than exhausting the
   host to show it waiting. It only ever raises it: a caller's bound may hold a start back longer,
   never admit one the declared headroom would not."
  []
  (max headroom-bytes (or (*headroom-override*) 0)))

(def ^:private pressure-threshold
  "/proc/pressure/memory `some avg10`, in percent, above which nothing new is admitted. Idle, this
   host reads 0.00; ten percent of wall time stalled on memory is well past ordinary reclaim and
   short of the thrashing that preceded the 2026-11-27 OOM. macOS reports a level, not a share of
   time, and `darwin-reading` puts it on this scale: normal reads 0.0, warn or critical 100.0."
  10.0)

(def ^:private cpu-headroom
  "Centicores of the host's cores no start is admitted into: one core, for the person's own work,
   the desktop and the processes nothing leases."
  100)

(def ^:private excess-lag-ms
  "How long a nested start's admitted excess counts beside the load average when the next one is
   judged: the minute the 1-minute average needs to show most of a step in load, so a burst of
   nested starts asked at once is not all admitted against a load that has not risen yet. Past it
   only the load counts, so no excess holds another back for longer."
  60000)

(def wrapper-end-grace-ms
  "How long the admission wrapper gives the command it runs, once asked to stop, before it kills
   what lives on of it — and only then ends, ending its lease."
  5000)

(def wrapper-stop-ms
  "How long whoever stops an admission wrapper must give it before killing the wrapper alone: its
   `wrapper-end-grace-ms`, and as long again for its own JVM to reach its shutdown hook, reap the
   command's tree and exit. A caller that kills the wrapper sooner leaves the command running
   past the lease that covered it; one that kills the wrapper's whole tree at once ends the
   command with it, and needs no such wait."
  (* 2 wrapper-end-grace-ms))

(def ^:private poll-ms
  "How often a waiting start reads the host again."
  1000)

(def ^:private lease-env
  "The variable a leased command's children find their lease in."
  "NIDO_ADMISSION_LEASE")

;; ---------------------------------------------------------------------------
;; The cost table
;; ---------------------------------------------------------------------------

(def ^:private cost-table-resource "nido/admission/costs.edn")

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  valid-cost?
  "Whether `entry` is a cost-table entry the gate reads as measured: a kind, a positive peak, and
   the bench measurement it came from. A table holding any other refuses every start."
  [{:keys [kind peak-bytes measured]}]
  (and (keyword? kind) (pos-int? peak-bytes)
       (string? (:at measured)) (string? (:host measured))
       (pos-int? (:samples measured)) (string? (:bench measured))))

(defn- ^:dynamic *read-cost-table*
  "The checked-in cost table: `{kind JobCost}`. An entry without its measurement is not a cost —
   the table refuses to load rather than admit against it."
  []
  (let [entries (some-> (io/resource cost-table-resource) slurp edn/read-string :costs)]
    (when-let [bad (seq (remove valid-cost? entries))]
      (throw (ex-info (str "admission cost table: entries without a measurement: "
                           (str/join ", " (map #(pr-str (:kind %)) bad)))
                      {:entries (vec bad)})))
    (into {} (map (juxt :kind identity)) entries)))

;; ---------------------------------------------------------------------------
;; Readings
;; ---------------------------------------------------------------------------

(defn- read-pressure
  "`some avg10` from /proc/pressure/memory, or nil where the host does not report it."
  []
  (try
    (let [s (String. (Files/readAllBytes (.toPath (io/file "/proc/pressure/memory"))) "UTF-8")]
      (some-> (re-find #"(?m)^some\s+avg10=([0-9.]+)" s) second parse-double))
    (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :string] [:map [:available-bytes [:maybe :int]] [:pressure [:maybe :double]]
                                             [:load [:maybe :double]]]]}
  darwin-reading
  "The reading macOS gives, from what `sysctl -n hw.memsize kern.memorystatus_level
   kern.memorystatus_vm_pressure_level vm.loadavg` prints: `{:available-bytes :pressure :load}`,
   each nil where its line is missing or not a number. Available is the kernel's own free
   percentage (memorystatus_level, what `memory_pressure` reports) of physical memory; pressure is
   the kernel's level (1 normal, 2 warn, 4 critical) on the gate's PSI scale — 0.0 at normal,
   100.0 at warn or critical, over any threshold the gate declares; load is the 1-minute load
   average, the first figure of `{ 1m 5m 15m }`."
  [text]
  (let [lines (str/split-lines (str text))
        [total pct level] (map #(some-> % str/trim parse-long) (take 3 lines))]
    {:available-bytes (when (and total pct (<= 0 pct 100)) (quot (* total pct) 100))
     :pressure        (case level 1 0.0 (2 4) 100.0 nil)
     :load            (some->> (nth lines 3 nil) (re-find #"^\s*\{\s*([0-9.]+)\s") second parse-double)}))

(defn- read-darwin
  "`darwin-reading` of this host, or nil off macOS or where sysctl cannot be run. One short
   process per reading — the gate reads once per start, and once a second only while one waits."
  []
  (when (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac")
    (try
      (let [{:keys [exit out]} (launch/sh! {:timeout-ms 30000}
                                           "/usr/sbin/sysctl" "-n" "hw.memsize" "kern.memorystatus_level"
                                           "kern.memorystatus_vm_pressure_level" "vm.loadavg")]
        (when (zero? exit) (darwin-reading out)))
      (catch Exception _ nil))))

(def ^:private host-root
  "The machine-wide gate's directory: one for the whole host, shared by every process on it
   whatever nido home it runs under — a gate keyed by `NIDO_HOME` would be one gate per home, each
   admitting without the others' leases."
  "/tmp/nido-admission")

(def ^:private root-env
  "The variable naming a gate of its own for the processes that see it, in place of the host's:
   what `bb nido:test` gives a suite run, so no test waits behind — or holds up — a real start.
   Its children inherit it, so every admission wrapper a test launches joins the same gate."
  "NIDO_ADMISSION_ROOT")

(def ^:private reading-env
  "The variable declaring, as EDN `{:available-bytes n :pressure p}` — with `:load` and `:cores`
   where it declares them, else no load and this host's cores — the reading a gate named by
   `NIDO_ADMISSION_ROOT` takes in place of the host's. The machine-wide gate never takes it."
  "NIDO_ADMISSION_READING")

(defn- root-for
  "The gate directory a process uses when `NIDO_ADMISSION_ROOT` reads `declared`: that directory,
   or the machine-wide one when it names none."
  [declared]
  (if (str/blank? declared) host-root declared))

(defn- ^:dynamic *root*
  "Where the records live: the machine-wide `host-root`, unless `NIDO_ADMISSION_ROOT` names a gate
   of its own (`root-for`). Tests rebind this."
  []
  (io/file (root-for (System/getenv root-env))))

(defn ^{:malli/schema [:=> [:cat :string :int] [:maybe :int]]}
  darwin-cpu-busy
  "The centicores busy on a host of `cores`, from what `iostat -c 2 -w 1` prints: its last line,
   the second sample, covers the one second between them, and its `us sy id` columns sit just
   before the three load averages that end it — busy is 100 less `id`, of every core. Nil where
   the last line holds no such columns."
  [text cores]
  (let [cols (some-> (last (remove str/blank? (str/split-lines (str text)))) str/trim (str/split #"\s+"))
        idle (when (>= (count cols) 6) (parse-long (nth cols (- (count cols) 4))))]
    (when (and idle (<= 0 idle 100) (pos-int? cores))
      (* (- 100 idle) cores))))

(def ^:private cpu-busy-fresh-ms
  "How long a measured CPU reading answers every process on the host before one measures again:
   a measurement costs its taker a second, and a waiting start reads once a second."
  5000)

(def ^:private cpu-busy-window-ms
  "The span the CPU reading averages over, as the 1-minute load average does: each measurement
   moves it by 1 − e^(−Δt/60s), so one busy second moves it little and a busy minute fully."
  60000)

(defn- cpu-busy-file
  "Where the shared CPU reading is kept: in the gate's directory, under a name that is no `.edn` —
   every `.edn` there is a record, and `read-records` removes one it does not know as dead."
  []
  (file (*root*) "cpu-busy.reading"))

(defn- open-channel ^FileChannel [f]
  (FileChannel/open (.toPath (io/file f))
                    (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE])))

(def ^:private cpu-busy-monitor
  "File locks exclude processes, not threads: the shared reading's refresh is also serialized
   in-process."
  (Object.))

(defn- with-cpu-busy-lock
  "Call `f` holding the shared CPU reading's own lock, `cpu-busy.lock` in the gate's directory —
   apart from `gate.lock`, since status and Metrology read it without admitting. Under it a reader
   reads the reading, measures where it is stale and writes the fold, so a reading is measured
   once per freshness span and no fold is lost to, or overwrites, another's. Taken inside
   `gate.lock` by admission and never the other way round."
  [f]
  (locking cpu-busy-monitor
    (.mkdirs (io/file (str (*root*))))
    (with-open [ch (open-channel (file (*root*) "cpu-busy.lock"))]
      (.lock ch)
      (f))))

(defn ^{:malli/schema [:=> [:cat :int] [:maybe :double]]}
  measured-cpu-busy
  "The CPU busy on this macOS host of `cores`, in cores, averaged over about a minute: what
   `iostat` measured over its last second (`darwin-cpu-busy`) folded into the reading every
   process on the host shares, in the gate's directory — kept `cpu-busy-fresh-ms`, so a burst of
   starts measures once. Nil off macOS, or where iostat answers nothing; the caller then reads the
   load average instead.

   The gate admits on this rather than macOS's load average because that average counts more than
   CPU-runnable work: on 2026-12-14 it read 12-19 on a 14-core host whose nido processes used 4-5
   cores, and held every fukan reading 200-260s waiting for it to fall below 10."
  [cores]
  (when (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac")
    (try
      (with-cpu-busy-lock
       (fn []
        (let [f      (cpu-busy-file)
              now    (System/currentTimeMillis)
              before (try (let [r (edn/read-string (slurp f))] (when (and (map? r) (number? (:cores r))) r))
                          (catch Exception _ nil))]
          (if (and before (< (- now (long (:at before))) cpu-busy-fresh-ms))
            (double (:cores before))
            (let [{:keys [exit out]} (launch/sh! {:timeout-ms 10000} "/usr/sbin/iostat" "-c" "2" "-w" "1")
                  sample (when (zero? exit) (some-> (darwin-cpu-busy out cores) (/ 100.0)))]
              (when sample
                (let [dt  (if before (- now (long (:at before))) cpu-busy-window-ms)
                      w   (- 1.0 (Math/exp (- (/ (double dt) cpu-busy-window-ms))))
                      avg (if before (+ (* w sample) (* (- 1.0 w) (double (:cores before)))) sample)
                      tmp (file (*root*) (str "cpu-busy.reading.tmp" (System/nanoTime)))]
                  (.mkdirs (io/file (str (*root*))))
                  (spit tmp (pr-str {:at now :cores avg :last sample}))
                  (Files/move (.toPath tmp) (.toPath f)
                              (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING StandardCopyOption/ATOMIC_MOVE]))
                  avg)))))))
      (catch Exception _ nil))))

(defn- canonical [f] (.getCanonicalPath (io/file (str f))))

(defn- host-gate?
  "Whether `root` may be the machine-wide gate's directory, by whatever path names it. Compared
   without case, since macOS's filesystem ignores it — and before the host's directory exists,
   canonicalising cannot settle a name's case — and, where both exist, as the same file. A
   distinct directory whose name differs only in case is read as the host's: that errs towards
   the host's reading, never away from it."
  [root]
  (let [r (io/file (str root)) h (io/file host-root)]
    (or (.equalsIgnoreCase (canonical r) (canonical h))
        (and (.exists r) (.exists h)
             (try (Files/isSameFile (.toPath r) (.toPath h)) (catch Exception _ true))))))

(defn- declared-reading
  "The reading `NIDO_ADMISSION_READING`'s value `declared` gives a gate at `root`, or nil: only a
   gate other than the machine-wide one takes a declared reading — a variable can never admit a
   start the host's gate would hold (`host-gate?`) — and only a map carrying both readings as
   numbers."
  [root declared]
  (when-not (or (str/blank? declared) (host-gate? root))
    (let [r (try (edn/read-string declared) (catch Exception _ nil))]
      (when (and (map? r) (int? (:available-bytes r)) (number? (:pressure r)))
        {:available-bytes (:available-bytes r) :pressure (double (:pressure r)) :processes nil
         :load  (if (number? (:load r)) (double (:load r)) 0.0)
         :cores (if (pos-int? (:cores r)) (:cores r) (.availableProcessors (Runtime/getRuntime)))}))))

(defn- ^:dynamic *read-host*
  "One reading: `{:available-bytes :pressure :processes :load :cores}` — each but `:cores` nil
   where the host will not give it. `:processes` is `[{:pid :ppid :rss-bytes}]`, read from /proc
   and so nil on macOS: there no lease is netted off what it covers, and each owes its whole cost
   while it lives. `:load` is the CPU busy, in cores: the 1-minute load average where /proc gives
   it, the measured minute average on macOS (`measured-cpu-busy`). A gate of its own
   may declare its reading instead (`declared-reading`)."
  []
  (or (declared-reading (str (*root*)) (System/getenv reading-env))
      (let [h (host/read-host {:path (System/getProperty "user.home")})
            d (when-not (and (get-in h [:memory :available-bytes]) (get-in h [:load :one])) (read-darwin))]
        {:available-bytes (or (get-in h [:memory :available-bytes]) (:available-bytes d))
         :pressure        (or (read-pressure) (:pressure d))
         :processes       (:processes h)
         ;; CPU busy, in cores: /proc's load average where there is one; on macOS what the
         ;; processors measured (`measured-cpu-busy`), its load average only if that failed
         :load            (or (get-in h [:load :one]) (measured-cpu-busy (:cores h)) (:load d))
         :cores           (:cores h)})))

;; ---------------------------------------------------------------------------
;; Records
;; ---------------------------------------------------------------------------

(defn- ^:dynamic *log-root*
  "Where the admission log lives: under the machine directory, which every clutch on the host
   shares and which, unlike `*root*`, a reboot keeps — the log is read days later. Tests rebind
   this."
  []
  (file (clutch/machine-dir) "admission" "log"))

(def ^:private log-day-ms
  "The span one log file holds: a UTC day, named by the epoch ms it begins at."
  86400000)

(defn- record-file [id] (file (*root*) (str id ".edn")))
(defn- lock-file [id] (file (*root*) (str id ".lock")))

(def ^:private held
  "This process's own starts, by id: `{:ch :thread}`, the open channel whose lock keeps each one
   alive and the thread that took it. A process never probes its own lock files — opening and
   closing a second channel on a file can drop the lock the first holds — so a start listed here
   is live by definition."
  (atom {}))

(def ^:private monitor
  "File locks exclude processes, not threads: the gate's decision is also serialized in-process."
  (Object.))

(defn- self-pid [] (.pid (java.lang.ProcessHandle/current)))

(defn- write-record!
  "Replace `id`'s record in one rename, so a reader sees the old record or the new, never half."
  [{:keys [id] :as rec}]
  (let [tmp (file (*root*) (str id ".edn.tmp"))]
    (spit tmp (pr-str rec))
    (move! tmp (record-file id) StandardCopyOption/REPLACE_EXISTING)))

(defn- live?
  "Whether the process that wrote `id` still holds it. A lock that can be taken was let go."
  [id]
  (or (contains? @held id)
      (let [f (lock-file id)]
        (and (.exists f)
             (try
               (with-open [ch (open-channel f)]
                 (nil? (.tryLock ch)))
               ;; OverlappingFileLockException: another thread here is probing it this instant.
               (catch IllegalStateException _ true)
               (catch Exception _ false))))))

(defn- end-all!
  "Run every cleanup in `steps`, each a fn of no arguments, whatever any of them throws — eagerly,
   never as a side effect of a lazy sequence something may stop reading — then raise the first
   throw. Every cleanup here ends what it holds through this, so one that fails never leaves the
   others' leases, lock files or channels held."
  [steps]
  (when-let [e (first (into [] (keep #(try (%) nil (catch Throwable t t))) steps))]
    (throw e)))

(defn- acquiring
  "Call `(body hold!)`, where every resource admission takes is taken through `hold!`:
   `(hold! acquire release)` calls `acquire`, keeps `(release value)` and answers the value. If
   anything in `body` throws — an `acquire` included, and an interrupt — every release kept so far
   runs, newest first, each whatever the others throw (`end-all!`), and the throw is raised with
   theirs suppressed on it. On a normal return all of it stays held: its owner releases it."
  [body]
  (let [undo (atom ())]
    (try
      (body (fn [acquire release]
              (let [v (acquire)]
                (swap! undo conj #(release v))
                v)))
      (catch Throwable t
        (try (end-all! @undo) (catch Throwable c (.addSuppressed t c)))
        (throw t)))))

(defn- forget! [id]
  ;; The record's half-written copy too: a write that failed leaves it (`write-record!`).
  (end-all! [#(delete-if-exists! (record-file id))
             #(delete-if-exists! (file (*root*) (str id ".edn.tmp")))
             #(delete-if-exists! (lock-file id))]))

(defn- read-records
  "Every live record, oldest first; a dead one is removed on the way. A record's `:nested-in`
   is kept only while it names a lease live now: a start is nested in a live lease, not in one
   that has ended since it was made — so its place in line, its draw on that lease and its pass
   through a first measurement are all read from the leases as they are, never as they were."
  []
  (let [dir  (io/file (str (*root*)))
        recs (->> (or (.listFiles dir) [])
                  (keep (fn [^java.io.File f]
                          (let [n (.getName f)]
                            (when (str/ends-with? n ".edn")
                              (let [id (subs n 0 (- (count n) 4))]
                                (if (live? id)
                                  (try (edn/read-string (slurp f)) (catch Exception _ nil))
                                  (do (forget! id) nil)))))))
                  (sort-by (juxt :arrival :id)))
        live (set (keep #(when (= :leased (:state %)) (:id %)) recs))]
    (mapv #(cond-> % (and (:nested-in %) (not (live (:nested-in %)))) (assoc :nested-in nil))
          recs)))

(defn- ->lease
  "A record as a Lease: a costed one carrying its cost, or a first measurement carrying none; with
   the CPU it requested and the excess it was admitted with beyond its parent's, where it has them."
  [{:keys [id kind cost-bytes first-measurement? holder covers nested-in cpu excess]}]
  (cond-> {:id id :kind kind :first-measurement? (boolean first-measurement?)
           :holder holder :covers (set covers) :nested-in nested-in}
    (not first-measurement?) (assoc :cost-bytes cost-bytes)
    (pos-int? cpu)           (assoc :cpu cpu)
    (pos-int? excess)        (assoc :excess excess)))

(defn- ->waiter [{:keys [kind priority arrival holder nested-in cpu]}]
  (cond-> {:kind kind :priority priority :arrival arrival :holder holder :nested-in nested-in}
    (pos-int? cpu) (assoc :cpu cpu)))

;; ---------------------------------------------------------------------------
;; The arithmetic
;; ---------------------------------------------------------------------------

(defn- depth
  "How many leases `rec` is nested inside, among `by-id`."
  [by-id rec]
  (loop [r rec n 0 seen #{}]
    (let [p (:nested-in r)]
      (if (and p (contains? by-id p) (not (seen p)))
        (recur (by-id p) (inc n) (conj seen p))
        n))))

(defn- coverage
  "pid → the id of the innermost lease covering it: the nearest ancestor (the pid itself first)
   that a lease names, and where two leases name one pid, the deeper-nested of them."
  [leases processes]
  (let [by-id   (into {} (map (juxt :id identity)) leases)
        named   (reduce (fn [m l]
                          (reduce (fn [m pid]
                                    (update m pid (fn [cur]
                                                    (if (and cur (>= (depth by-id (by-id cur)) (depth by-id l)))
                                                      cur
                                                      (:id l)))))
                                  m (:covers l)))
                        {} leases)
        parent  (into {} (map (juxt :pid :ppid)) processes)]
    (into {}
          (keep (fn [{:keys [pid]}]
                  (loop [p pid seen #{}]
                    (cond
                      (contains? named p) [pid (named p)]
                      (or (nil? p) (zero? p) (seen p)) nil
                      :else (recur (parent p) (conj seen p))))))
          processes)))

(defn- outstanding
  "`{lease-id bytes}`: what each live lease still owes — its cost, less the resident memory of
   the processes it is the innermost cover of, less the costs of every start (waiting or
   holding) nested in it; never below zero. A first measurement carries no cost and owes nothing,
   and a start nested in it draws nothing off it."
  [records processes]
  (let [leases  (filter #(= :leased (:state %)) records)
        cov     (coverage leases processes)
        rss     (reduce (fn [m {:keys [pid rss-bytes]}]
                          (if-let [l (cov pid)] (update m l (fnil + 0) (or rss-bytes 0)) m))
                        {} processes)
        nested  (reduce (fn [m {:keys [nested-in cost-bytes]}]
                          (if (and nested-in cost-bytes) (update m nested-in (fnil + 0) cost-bytes) m))
                        {} records)]
    (into {}
          (map (fn [{:keys [id cost-bytes first-measurement?]}]
                 [id (if first-measurement?
                       0
                       (max 0 (- cost-bytes (get rss id 0) (get nested id 0))))]))
          leases)))

(defn- cpu-capacity
  "The centicores starts may be admitted into on a host of `cores`: all of them less
   `cpu-headroom`, never below none. On a one-core host that is none: every request is clamped
   to nothing, so no start is held on CPU there."
  [cores]
  (max 0 (- (* 100 (or cores 1)) cpu-headroom)))

(defn- own-cpu
  "The CPU `rec` requests, clamped to `cap` so that every request can fit; 0 for none."
  [cap rec]
  (let [c (:cpu rec)] (if (pos-int? c) (min cap c) 0)))

(defn- cpu-owed
  "`{lease-id centicores}`: what each live lease still reserves of the CPU — its request less the
   requests of the leases nested in it, which draw on it first; never below zero. Only admitted
   starts draw on a lease: one still waiting has taken nothing of its parent's."
  [cap records]
  (let [leases (filter #(= :leased (:state %)) records)
        drawn  (reduce (fn [m {:keys [nested-in] :as l}]
                         (if nested-in (update m nested-in (fnil + 0) (own-cpu cap l)) m))
                       {} leases)]
    (into {} (map (fn [l] [(:id l) (max 0 (- (own-cpu cap l) (get drawn (:id l) 0)))])) leases)))

(defn- cpu-decision
  "Whether waiter `rec`'s CPU request is admitted now over the live `records`, on a host of
   `cores` whose 1-minute load is `load` (nil: unread, taken as none) at `now`: `{:admit? true
   :excess n}` — n the CPU it takes beyond its parent's unspent, for a nested start — or
   `{:admit? false :why str}`. The rule is the namespace's: a start not nested on the larger of
   reservations and load, a nested start's excess on the load alone, each with the exemption that
   keeps one admitted."
  [rec records load cores now]
  (let [cap    (cpu-capacity cores)
        want   (own-cpu cap rec)
        owed   (cpu-owed cap records)
        busy   (if load (long (Math/ceil (* 100 (double load)))) 0)
        leases (filter #(= :leased (:state %)) records)
        parent (:nested-in rec)]
    (cond
      (zero? want) {:admit? true :excess 0}

      parent
      (let [excess (max 0 (- want (get owed parent 0)))
            live   (filter #(pos-int? (:excess %)) leases)
            recent (reduce + 0 (keep #(when (> (or (:admitted-at %) 0) (- now excess-lag-ms)) (:excess %)) live))]
        (cond
          (zero? excess)                         {:admit? true :excess 0}
          (empty? live)                          {:admit? true :excess excess}
          (<= (+ (max busy recent) excess) cap) {:admit? true :excess excess}
          :else {:admit? false
                 :why (format "needs %d centicores beyond its parent's, load %d and %d just admitted of %d"
                              excess busy recent cap)}))

      (not-any? #(pos? (own-cpu cap %)) leases) {:admit? true :excess 0}

      :else
      (let [reserved (reduce + 0 (vals owed))]
        (if (<= (+ (max reserved busy) want) cap)
          {:admit? true :excess 0}
          {:admit? false
           :why (format "needs %d centicores, %d reserved and load %d of %d" want reserved busy cap)})))))

(defn- inside?
  "Whether `rec` is nested, directly or through other nested starts, in the lease `id`."
  [by-id rec id]
  (loop [p (:nested-in rec) seen #{}]
    (cond
      (nil? p)       false
      (= p id)       true
      (seen p)       false
      :else          (recur (:nested-in (by-id p)) (conj seen p)))))

(defn- precedence
  "A waiter's place in line, smallest first: nested before not nested, whatever either's
   priority; then higher priority; then earlier arrival."
  [{:keys [nested-in priority arrival id]}]
  [(if nested-in 0 1) (- (or priority 0)) arrival id])

(defn- decide
  "Whether waiter `rec` may be admitted now, given the live `records` and a host `reading` at
   `now`: `{:admit? bool :unmeasured #{…} :why str :excess n}` — :excess, on an admission, the CPU
   a nested start takes beyond its parent's (`cpu-decision`). An unread load is named unmeasured
   only for a start that requests CPU, the one condition it waives."
  [rec records {:keys [available-bytes pressure processes load cores]} now]
  (let [rec        (or (some #(when (= (:id rec) (:id %)) %) records) rec)
        ahead      (->> records
                        (filter #(= :waiting (:state %)))
                        (sort-by precedence)
                        first)
        by-id      (into {} (map (juxt :id identity)) records)
        leases     (filter #(= :leased (:state %)) records)
        measuring  (first (filter #(and (:first-measurement? %) (not (inside? by-id rec (:id %)))) leases))
        owed       (reduce + 0 (vals (outstanding records (or processes []))))
        need       (+ (or (:cost-bytes rec) 0) (headroom))
        free       (some-> available-bytes (- owed))
        cpu        (cpu-decision rec records load cores now)
        unmeasured (cond-> #{}
                     (nil? available-bytes) (conj :memory)
                     (nil? pressure)        (conj :pressure)
                     (and (nil? load) (pos-int? (:cpu rec))) (conj :load))]
    (cond
      (and ahead (not= (:id ahead) (:id rec)))
      {:admit? false :why (str "behind " (name (:kind ahead)) " (pid " (:holder ahead) ")")}

      measuring
      {:admit? false :why (str "the first measurement of " (name (:kind measuring))
                               " (pid " (:holder measuring) ") holds the gate")}

      (and (:first-measurement? rec) (seq leases))
      {:admit? false :why (str "a first measurement waits for an idle gate; "
                               (count leases) " lease(s) live")}

      (and pressure (> pressure pressure-threshold))
      {:admit? false :why (format "memory pressure %.2f above %.2f" pressure pressure-threshold)}

      (and free (< free need))
      {:admit? false :why (format "needs %d MiB, %d MiB free of what leases owe"
                                  (quot need 1048576) (quot free 1048576))}

      (not (:admit? cpu)) {:admit? false :why (:why cpu)}

      :else {:admit? true :unmeasured unmeasured :excess (:excess cpu)})))

;; ---------------------------------------------------------------------------
;; The gate lock
;; ---------------------------------------------------------------------------

(defn- with-gate*
  "Run `f` holding the gate: the one lock every admission decision is made under."
  [f]
  (locking monitor
    (.mkdirs (io/file (str (*root*))))
    (with-open [ch (open-channel (file (*root*) "gate.lock"))]
      (.lock ch)
      (f))))

;; ---------------------------------------------------------------------------
;; Nesting
;; ---------------------------------------------------------------------------

(defn- ^:dynamic *inherited-lease*
  "The lease this process was started inside of, as its environment names it, or nil."
  []
  (System/getenv lease-env))

(defn- enclosing
  "The id of the live lease a start made here is nested in — a start made from inside a process
   a live lease holds is nested in it, whichever thread holds it: the newest one this thread
   itself holds, its innermost, else the newest any thread of this process holds — so work this
   process runs on another thread, which owns no scope of the lease's (`scope`), still draws on
   it — else the one this process inherited through its environment — or nil. It follows that two
   bring-ups one process makes at once nest the later in the earlier, as the process rule says."
  []
  (let [ids    (set (map :id (filter #(= :leased (:state %)) (read-records))))
        me     (Thread/currentThread)
        newest (fn [pred] (->> @held (keep (fn [[id {:keys [thread]}]] (when (pred thread) id))) (filter ids) sort last))
        env    (*inherited-lease*)]
    (or (newest #(= me %)) (newest any?) (when (and env (ids env)) env))))

(defn- nested-claim
  "`id` when it names a live lease that holds or covers this process or one of its ancestors —
   a start made here is then inside it — else nil: a claimed nesting is never taken at its word.
   Where the host gives no process table (macOS), a live lease is."
  [id]
  (when-let [lease (and id (some #(when (and (= :leased (:state %)) (= id (:id %))) %) (read-records)))]
    (if-let [processes (:processes (*read-host*))]
      (let [parent (into {} (map (juxt :pid :ppid)) processes)
            inside (conj (set (:covers lease)) (:holder lease))]
        (loop [p (self-pid) seen #{}]
          (cond
            (contains? inside p)             id
            (or (nil? p) (zero? p) (seen p)) nil
            :else                            (recur (parent p) (conj seen p)))))
      id)))

;; ---------------------------------------------------------------------------
;; The admission log
;; ---------------------------------------------------------------------------

(defn- ^:dynamic *own-unit*
  "The scope or service unit this process runs in, read from /proc/self/cgroup — the deepest
   component of its cgroup path that names one — or nil where the host has no cgroups (macOS) or
   the path names none."
  []
  (try
    (let [s (String. (Files/readAllBytes (.toPath (io/file "/proc/self/cgroup"))) "UTF-8")]
      (some->> (re-find #"(?m)^0::(.*)$" s) second
               (#(str/split % #"/"))
               (filter #(re-find #"\.(?:scope|service)$" %))
               last))
    (catch Exception _ nil)))

(defn- log-admission!
  "Append one line for the start `rec` admitted at `at`: what it is, when it arrived, who holds it
   and in which unit, as one EDN map. Called under the gate lock, so lines never interleave. A line
   that cannot be written is said on stderr and lost; the admission stands."
  [rec at unmeasured]
  (try
    (let [line (str (pr-str (cond-> {:at         at
                                     :id         (:id rec)
                                     :kind       (:kind rec)
                                     :arrival    (:arrival rec)
                                     :holder     (:holder rec)
                                     :unit       (*own-unit*)
                                     :priority   (:priority rec)
                                     :nested?    (some? (:nested-in rec))}
                              (:cost-bytes rec)         (assoc :cost-bytes (:cost-bytes rec))
                              (pos-int? (:cpu rec))     (assoc :cpu (:cpu rec))
                              (pos-int? (:excess rec))  (assoc :excess (:excess rec))
                              (:first-measurement? rec) (assoc :first-measurement? true)
                              (seq unmeasured)          (assoc :unmeasured (set unmeasured))))
                    "\n")
          dir  (*log-root*)
          f    (file dir (str (* log-day-ms (quot at log-day-ms)) ".edn"))]
      (.mkdirs (io/file (str dir)))
      (Files/write (.toPath f) (.getBytes line "UTF-8")
                   ^"[Ljava.nio.file.OpenOption;" (into-array OpenOption [StandardOpenOption/CREATE
                                                                          StandardOpenOption/APPEND])))
    (catch Exception e
      (binding [*out* *err*]
        (println (str "nido admission: could not log the admission of " (name (:kind rec)) ": "
                      (ex-message e)))))))

(defn ^{:malli/schema [:=> [:cat :int :int] [:vector :map]]}
  admissions
  "Every admission the log holds whose :at is in [from, to), oldest first: {:at :id :kind :arrival
   :holder :unit :priority :nested?}, with :cost-bytes, :cpu, :excess, :first-measurement? and
   :unmeasured where the admission had them. :unit is the scope or service the admitted process ran in, nil where
   the host has no cgroups. A line that does not parse is left out — the log is a reading's input,
   and what it lacks the reading reports as unknown."
  [from to]
  (let [dir (io/file (str (*log-root*)))]
    (->> (or (.listFiles dir) [])
         (keep (fn [^File f]
                 (when-let [start (some->> (.getName f) (re-matches #"(\d+)\.edn") second parse-long)]
                   (when (and (< start to) (> (+ start log-day-ms) from)) f))))
         (mapcat (fn [^File f]
                   (with-open [r (io/reader f)]
                     (into [] (keep #(try (let [m (edn/read-string %)] (when (and (map? m) (int? (:at m))) m))
                                          (catch Exception _ nil)))
                           (line-seq r)))))
         (filter #(and (<= from (:at %)) (< (:at %) to)))
         (sort-by (juxt :at :id))
         vec)))

;; ---------------------------------------------------------------------------
;; Operations
;; ---------------------------------------------------------------------------

(def ^:private arrivals (atom 0))

(defn- new-id []
  (format "%d-%d-%d" (self-pid) (System/currentTimeMillis) (swap! arrivals inc)))

(defn- warn-unmeasured! [kind unmeasured]
  (when (seq unmeasured)
    (binding [*out* *err*]
      (println (str "nido admission: could not read "
                    (str/join " or " (map name (sort unmeasured)))
                    " — admitting " (name kind) " without "
                    (if (< 1 (count unmeasured)) "those conditions" "that condition"))))))

(def ^:private ^:dynamic *measuring*
  "The kinds whose starts made in this thread are the cost bench's samples of them."
  #{})

(defn ^{:malli/schema [:=> [:cat :keyword fn?] :any]}
  with-first-measurement
  "Call `f` with every start of `kind` it makes in this thread taken as the cost bench's sample of
   that kind: admitted as any start while the kind has a measured cost, and as its first
   measurement while it has none."
  [kind f]
  (binding [*measuring* (conj *measuring* kind)]
    (f)))

(defn ^{:malli/schema [:=> [:cat :keyword] :string]}
  refusal-message
  "What a refused start of `kind`, which has no measured cost, tells a person: the bench verb
   that measures it."
  [kind]
  (str "nido admission: refused " (name kind) " — it has no measured cost in the admission cost "
       "table; measure it with bb nido:bench:costs :kinds [" (pr-str kind) "]"))

;; ---------------------------------------------------------------------------
;; Admission scopes: no wait under a lock
;; ---------------------------------------------------------------------------

(def ^:private ^:dynamic *scope*
  "This thread's admission scope: nil outside one, else `{:leases {kind lease}}` — the leases the
   scope holds, each covering the starts of its kind made in it. A start in a scope of a kind it
   holds no lease of may not wait: it would wait under the scope's locks. `:free? true` marks the
   leases an `admitted-start` made outside any scope took for itself: they cover their kind, and
   a start of another kind there waits as it would outside, since no scope's locks are held.
   `:owner` is the thread that opened it, and `:live` an atom true only while it runs: read it
   through `scope`, never directly."
  nil)

(defn- scope
  "This thread's admission scope, else nil. A scope is its owner thread's alone: a future, agent
   send or `bound-fn` conveys `*scope*` with every other binding, but runs beside the scope's
   thread and may run on after it has ended — its leases released while that work still starts,
   its locks held by another thread. Work on any other thread is therefore in no scope: a lock it
   takes opens a scope of its own first (`with-admission-scope`), and a start it makes takes a
   lease it owns for the start's whole duration. Nor is a scope that has ended — a `bound-fn`
   called back on its own thread afterwards."
  []
  (let [s *scope*]
    (when (and s (identical? (:owner s) (Thread/currentThread)) @(:live s)) s)))

(defn- with-scope
  "Call `f` with `s` as this thread's admission scope, owned by this thread and live only while
   `f` runs."
  [s f]
  (let [live (atom true)]
    (try (binding [*scope* (assoc s :owner (Thread/currentThread) :live live)] (f))
         (finally (reset! live false)))))

(defn- in-scope?
  "Whether this thread is inside a live `with-admission-scope`, where no start may wait."
  []
  (let [s (scope)] (and (some? s) (not (:free? s)))))

(defn- needs-lease!
  "Signal the scope this start is made in that it needs a lease of `kind`. The scope is told
   twice: by the throw, which unwinds the pass, and in its own record, which a handler between
   them cannot swallow — a pass that ends without the throw reaching the scope is run again under
   the lease all the same.

   It is thrown as an `Error`, its request in the `ex-info` it carries as its cause, so a
   `catch Exception` between the start and its scope — a step that logs a failure and goes on —
   never catches it: the pass goes no further once it has asked. Only a `catch Throwable` sees
   it, and must rethrow it (`needs-lease?`)."
  [kind]
  (some-> (:asked (scope)) (swap! #(or % kind)))
  (let [msg (str "nido admission: a start of " (name kind) " needs its scope's lease")]
    (throw (Error. msg (ex-info msg {::needs-lease kind})))))

(defn- needed-kind
  "The kind a scope's signal in `e` asks a lease of, or nil when `e` carries none."
  [e]
  (some #(::needs-lease (ex-data %)) (take-while some? (iterate ex-cause e))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  needs-lease?
  "Whether `e` is a scope's signal that a start inside it needs a lease — which a catch between
   the scope and the start must rethrow, never keep or swallow, so the scope can take it."
  [e]
  (some? (needed-kind e)))

(declare admit! admit* release!)

(defn- measured? [kind] (some? (get (*read-cost-table*) kind)))

(defn ^{:malli/schema [:=> [:cat :keyword :map fn?] :any]}
  with-admission-scope
  "Run `f` — a verb that takes locks and may start something under them — so that no start in it
   ever waits for memory holding those locks. Taken before the first lock. A start in `f` of a kind
   the scope holds no lease of (`admit!`, `admitted-start`, `wrap-command`) throws instead of
   waiting, unwinding `f` and every lock it took; the scope then waits for a lease of that kind
   here, holding nothing, and runs `f` again — `f` reads its state anew, under its locks — and
   every start of a kind it holds is covered by that kind's lease. Inside a scope already open,
   `f` just runs. A verb that starts nothing never takes a lease.

   `kind` is the scope's own kind. `:with`, a set of kinds, is admitted alongside it — nested in
   it — whenever the scope takes its own, a kind with no measured cost skipped (its start refuses
   without waiting), so a verb that starts those too never unwinds after starting `kind`'s.
   `:lease-first? true` takes them all before `f` first runs: for a verb that stops or alters
   something before its start, which a run of `f` unwound after that would leave done."
  [kind {:keys [lease-first? with] :as opts} f]
  (if (in-scope?)
    (f)
    (let [;; Inside an admitted start of its own: what it holds covers its kind here too.
          outer  (:leases (scope))
          leases (atom {})
          held?  #(or (contains? outer %) (contains? @leases %))
          take!  (fn [k]
                   (when-not (held? k)
                     (let [lease (admit! k opts)]
                       (when (:refused lease)
                         (throw (ex-info (refusal-message k) lease)))
                       (swap! leases assoc k lease))))
          own!   (fn []
                   (take! kind)
                   (doseq [k (sort with) :when (measured? k)] (take! k)))]
      (try
        (when lease-first? (own!))
        (loop []
          (let [asked (atom nil)
                r     (try {:value (with-scope {:leases (merge outer @leases) :asked asked} f)}
                           (catch Throwable e
                             (let [k (or (needed-kind e) @asked)]
                               (if (and k (not (held? k))) {:retry k} (throw e)))))
                ;; A signal a handler in `f` swallowed still asked: the pass ran without a start
                ;; it needed, so it is run again under the lease.
                r     (if-let [k (and (not (:retry r)) @asked)]
                        (if (held? k) r {:retry k})
                        r)]
            (if-let [k (:retry r)]
              (do (if (or (= k kind) (contains? with k)) (own!) (take! k))
                  (recur))
              (:value r))))
        (finally
          ;; Every lease ends, even past one whose release throws; the first such throw is raised.
          (end-all! (map (fn [lease] #(release! lease)) (vals @leases))))))))

(defn ^{:malli/schema [:=> [:cat :keyword :map fn?] :any]}
  admitted-start
  "Run `f`, a start of `kind`, admitted: covered by the lease of that kind the scope it is made in
   holds, else under a lease of its own, waited for here and held while `f` runs — and inside a
   scope that holds none of `kind`, not waited for at all (`with-admission-scope`). A refused kind
   throws."
  [kind opts f]
  (cond
    (get-in (scope) [:leases kind]) (f)
    (in-scope?)                     (needs-lease! kind)
    :else
    (let [lease (admit! kind opts)]
      (when (:refused lease)
        (throw (ex-info (refusal-message kind) lease)))
      (try (with-scope (-> (or (scope) {:free? true}) (assoc-in [:leases kind] lease)) f)
           (finally (release! lease))))))

(defn ^{:malli/schema [:=> [:cat :keyword [:map [:priority {:optional true} :int] [:cpu {:optional true} :int]]]
                       [:or :Lease [:map [:refused [:enum :unmeasured-kind]] [:kind :keyword]]]]}
  admit!
  "Wait until a start of `kind` is admitted, then return its lease; a kind with no measured cost
   is refused at once, as `{:refused :unmeasured-kind :kind kind}` — unless the start is the cost
   bench's sample of it (`with-first-measurement`, or `:first-measurement? true`), which waits for
   an idle gate and is admitted as the kind's first measurement, a lease with no cost.

   `:priority` (default 0) orders this start among waiters of its own class only: a start made
   inside a leased process is nested in that lease and waits ahead of every start that is not,
   whatever priority either was given. `:cpu`, centicores, is the CPU it requests; none, it is
   never held on CPU. `:on-wait`, called once with the reason a start is first
   held, lets a caller say what it is waiting for rather than appear to hang."
  [kind opts]
  ;; Inside a scope, a wait would be under the scope's locks: the scope takes its leases itself.
  (when (in-scope?) (needs-lease! kind))
  (admit* kind opts true))

(defn ^{:malli/schema [:=> [:cat :keyword [:map [:priority {:optional true} :int] [:cpu {:optional true} :int]]]
                       [:or :Lease [:map [:starved :string]]
                        [:map [:refused [:enum :unmeasured-kind]] [:kind :keyword]]]]}
  try-admit!
  "A start of `kind` admitted now, or not at all: its lease when the gate admits it at once —
   every waiter ahead of it, the leases' debts and the host's pressure read as `admit!` reads
   them — else `{:starved why}`, nothing of it left behind and nothing waited for. What a
   dispatcher that keeps its own waiting Jobs Starved asks, so none of its threads blocks on
   the machine's memory or cores; a Job's memory and CPU are one start, decided at once. `:nest? false` nests it only in the lease `:nested-in` names, never in
   one this thread or process holds: a dispatcher's Jobs are independent of each other."
  [kind opts]
  (admit* kind opts false))

(defn- admit*
  [kind {:keys [priority on-wait nested-in nest? first-measurement? cpu] :or {priority 0}} wait?]
  (let [cost  (get (*read-cost-table*) kind)
        first? (and (nil? cost) (or first-measurement? (contains? *measuring* kind)))]
  (if (or cost first?)
    (let [;; Read before the start's lock exists, so a reading that throws leaves nothing held.
          ;; `:nest? false`: nested only in the lease `:nested-in` names, never in one this
          ;; thread or process happens to hold — a dispatcher admitting independent Jobs.
          nest (nested-claim (or nested-in (when-not (false? nest?) (enclosing))))
          id   (new-id)]
      ;; Everything a start holds is taken inside `acquiring`, from its first file on: a start
      ;; that gives up — interrupted, or failing anywhere — leaves none of it behind.
      (acquiring
       (fn [hold!]
         (.mkdirs (io/file (str (*root*))))
         (let [tmp (file (*root*) (str id ".lock.tmp"))
               ch  (hold! #(open-channel tmp)
                          (fn [^FileChannel ch] (.close ch) (delete-if-exists! tmp)))]
           (.lock ch)
           ;; Locked before it has its name, so no reader ever sees an unlocked lock file of a
           ;; start still being made and takes it for a dead one. Its record goes with it.
           (hold! #(move! tmp (lock-file id)) (fn [_] (forget! id)))
           (hold! #(swap! held assoc id {:ch ch :thread (Thread/currentThread)})
                  (fn [_] (swap! held dissoc id)))
           (let [rec (with-gate*
                       (fn []
                         (let [rec (cond-> {:id        id :state :waiting :kind kind
                                            :holder    (self-pid) :covers #{} :priority priority
                                            :arrival   (System/currentTimeMillis)
                                            :nested-in nest}
                                     first? (assoc :first-measurement? true)
                                     cost   (assoc :cost-bytes (:peak-bytes cost))
                                     (pos-int? cpu) (assoc :cpu cpu))]
                           (write-record! rec)
                           rec)))]
             (loop [told? false]
               (let [r (with-gate*
                         (fn []
                           ;; The clock is read after the host: the moment an admission is logged
                           ;; at is never earlier than the reading that admitted it.
                           (let [records (read-records)
                                 host    (*read-host*)
                                 now     (System/currentTimeMillis)
                                 {:keys [admit? unmeasured why excess]} (decide rec records host now)]
                             (if admit?
                               (let [leased (cond-> (assoc rec :state :leased :admitted-at now)
                                              (pos-int? excess) (assoc :excess excess))]
                                 (write-record! leased)
                                 (log-admission! leased now unmeasured)
                                 {:lease (->lease leased) :unmeasured unmeasured})
                               {:why why}))))]
                 (cond
                   (:lease r)
                   (do (warn-unmeasured! kind (:unmeasured r)) (:lease r))

                   (not wait?)
                   (do (release! {:id id}) {:starved (:why r)})

                   :else
                   (do (when (and on-wait (not told?)) (on-wait (:why r)))
                       (Thread/sleep (long poll-ms))
                       (recur true))))))))))
    {:refused :unmeasured-kind :kind kind})))

(defn ^{:malli/schema [:=> [:cat :Lease [:set :int]] :Lease]}
  cover!
  "Name the processes `lease` covers. Their resident memory — and their descendants' — is netted
   off what the lease still owes, unless a lease nested in it covers them too."
  [lease pids]
  (let [l (update lease :covers (fnil into #{}) pids)]
    (with-gate*
      (fn []
        (when-let [rec (some #(when (= (:id lease) (:id %)) %) (read-records))]
          (write-record! (assoc rec :covers (:covers l))))))
    l))

(defn ^{:malli/schema [:=> [:cat :Lease] :nil]}
  release!
  "End `lease`. A lease also ends when its holder's process does."
  [lease]
  (let [id (:id lease)]
    ;; The channel closes even when the record will not go: its lock is what keeps the lease live.
    (end-all! [#(forget! id)
               #(when-let [{:keys [ch]} (get @held id)]
                  (swap! held dissoc id)
                  (.close ^FileChannel ch))])
    nil))

(defn- bb-binary
  "The babashka running this process — the same one runs the wrapper, whatever PATH a service has."
  []
  (or (some-> (java.lang.ProcessHandle/current) .info .command (.orElse nil)
              (#(when (str/ends-with? % "bb") %)))
      "bb"))

(defn- nido-dir
  "The nido tree this namespace was loaded from — a checkout, or a core release, which carries
   src/ and resources/ but no bb.edn — so the wrapper runs from exactly the code that wrapped it."
  []
  (-> (io/resource "nido/platform/admission.clj") .toURI java.io.File.
      .getParentFile .getParentFile .getParentFile .getParentFile str))

(defn ^{:malli/schema [:function
                       [:=> [:cat :keyword [:vector :string]] [:vector :string]]
                       [:=> [:cat :keyword [:vector :string]
                             [:map [:nest? {:optional true} :boolean]
                              [:first-measurement? {:optional true} :boolean]
                              [:end-grace-ms {:optional true} [:int {:min 0 :max 5000}]]]]
                        [:vector :string]]]}
  wrap-command
  "The argv that runs `argv` once a start of `kind` is admitted, holding its lease for the
   command's life — what a caller prefixes a launch with, so the wait happens inside the launched
   process. Inside an admission scope holding a lease of `kind`, the command waits for nothing: it
   runs under that lease, which the scope took before its locks (`with-admission-scope`). A start made from inside a lease this thread holds, or that this process was started
   under, is nested in it — unless `:nest? false`, for an argv that is run somewhere else, as a
   command typed into a person's terminal is, and so is inside no lease of this one's. A refused
   kind exits non-zero without running `argv`. With `:first-measurement? true` — the default
   inside `with-first-measurement` of `kind` — the start is the cost bench's sample of `kind`, as
   `with-first-measurement` says. With `:end-grace-ms` — from 0 to `wrapper-end-grace-ms`, never
   longer, so `wrapper-stop-ms` still covers it — the wrapper gives the command that long, once
   asked to stop, before it kills what lives on of it, instead of `wrapper-end-grace-ms`.

   While the command waits, the file `NIDO_ADMISSION_WAIT_FILE` names in the environment, when it
   names one, exists; the command does not inherit the variable."
  ([kind argv] (wrap-command kind argv {}))
  ([kind argv {:keys [nest? first-measurement? end-grace-ms] :or {nest? true}}]
   (when (some? end-grace-ms)
     (when-not (and (int? end-grace-ms) (<= 0 end-grace-ms wrapper-end-grace-ms))
       (throw (ex-info (str "an end grace is 0 to " wrapper-end-grace-ms "ms, not " (pr-str end-grace-ms))
                       {:end-grace-ms end-grace-ms}))))
   (let [first? (if (some? first-measurement?) first-measurement? (contains? *measuring* kind))
         held   (when nest? (get-in (scope) [:leases kind]))
         dir    (nido-dir)]
     ;; The command waits in its own process, but its caller waits for it: inside a scope, that
     ;; wait would be under the scope's locks — so the scope takes the lease, and the command
     ;; runs under it. A kind with no measured cost is refused without a wait, so it needs none.
     (when (and nest? (in-scope?) (not held) (or first? (measured? kind)))
       (needs-lease! kind))
     (let [nested (when (and nest? (not held)) (enclosing))]
       (into [(bb-binary) "--classpath" (str dir "/src:" dir "/resources") "-m" "tasks.nido-admission"
              "run" ":kind" (pr-str kind)]
             (concat (when held [":held" (pr-str (:id held))])
                     (when nested [":nested-in" (pr-str nested)])
                     (when (and first? (not held)) [":first-measurement" "true"])
                     (when (some? end-grace-ms) [":end-grace-ms" (str end-grace-ms)])
                     ["--"] argv))))))

(defn ^{:malli/schema [:=> [:cat] :GateStatus]}
  status
  "The gate now: measured, carrying every reading, or unmeasured, naming the readings it could not
   take; its CPU — :capacity, :load (the CPU busy in centicores as the gate reads it — the
   1-minute load, or on macOS the measured minute average — nil unread) and :reserved,
   what the live leases reserve (`cpu-owed`), all in centicores; with every live lease and every
   waiter, the waiters in the order they will be admitted."
  []
  (let [{:keys [available-bytes pressure load cores]} (*read-host*)
        records    (read-records)
        cap        (cpu-capacity cores)
        unmeasured (cond-> #{}
                     (nil? available-bytes) (conj :memory)
                     (nil? pressure)        (conj :pressure)
                     (nil? load)            (conj :load))]
    (cond-> {:measured?       (empty? unmeasured)
             :pressure        pressure
             :available-bytes available-bytes
             :cpu             {:capacity cap
                               :load     (when load (long (Math/ceil (* 100 (double load)))))
                               :reserved (reduce + 0 (vals (cpu-owed cap records)))}
             :leases          (mapv ->lease (filter #(= :leased (:state %)) records))
             :waiters         (mapv ->waiter (sort-by precedence (filter #(= :waiting (:state %)) records)))}
      (seq unmeasured) (assoc :unmeasured unmeasured))))
