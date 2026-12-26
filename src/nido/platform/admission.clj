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

   Every start writes a description of itself, one file per start, under the host's gate
   directory for the gate protocol this code declares (`gate-protocol`, `gate-dir`) — or under
   the gate of its own `NIDO_ADMISSION_ROOT` names, which every `bb nido:test` run gets:
   `<id>.edn` says what the start is, what it requests and, once it has one, the container its
   work lives in. Whether it holds is read off the kernel at every reading, never kept
   [held-is-read-off-the-kernel]: a waiting start while its own process lives; an admitted one
   while its container has a process — the cgroup of a Job's allocation it was placed in, the
   Enclosure a dispatcher's Job runs in (`contain!`), or the wrapper process that is its start —
   and, with none named, while the process that took it lives. A description whose container is
   gone is stale, and whoever reads it deletes it; one that does not parse is read as no start
   and named in `status` (`read-descriptions`, the one place a description is parsed). An
   Enclosure's lease therefore outlives the dispatcher that took it, and a start whose top
   process is killed while a child lives on in its cgroup holds until that child exits. Every
   decision is made under one lock, `gate.lock`, so two processes never admit against the same
   free memory.

   What a start still owes is derived at every reading, never stored: its request, less what its
   container uses now — a cgroup's or Enclosure's memory, or the resident memory of a wrapper and
   its descendants, each process counted for the innermost start only — less the requests of the
   starts nested in it [admit-on-observed-headroom]. A start made inside a leased process learns
   its lease from the `NIDO_ADMISSION_LEASE` environment variable, or, in the leasing process
   itself, from the leases it holds — and draws on that lease first.

   A start whose work runs in a container (`reserve-container!`) is in the containers' pool: the
   container daemon holds its memory, in a cgroup all containers share and under that cgroup's
   limit, so the start's own process uses none of it. It is admitted while the pool's admitted
   requests, or what the pool uses where that is more, leave room for its whole request under that
   limit, and while the host's memory covers it as any start's [pool-holds-whole-requests]. Pool
   starts wait in a line of their own.

   Waiters are admitted strictly in order [order-is-class-then-arrival]: every nested start before
   every start that is not — its parent holds memory and waits on it — then by admission class,
   :person (a person waits on it now), then :unit (a workstream's unit needs it), then
   :background (sweeps, analyses, trigger fires), then by arrival; none is admitted while one
   ahead of it waits. Whoever launches a start states its class (`:class`); one that states none
   takes the class `NIDO_ADMISSION_CLASS` names, which a wrapper hands the command it runs, else
   :person where the process has a terminal — a verb a person runs — else :background
   (`own-class`). The core's dispatcher stamps each Job's class from its committed state.

   A kind's cost is its entry in the checked-in cost table. A kind the table lacks requests its
   allocation's memory cap — the `:cap-bytes` its caller names (the dispatcher names each Job's
   Enclosure's), else the cap the Enclosure port places a :job allocation under — so no start is refused for want of a measurement, and a
   kind is first measured by running the cost bench, admitted like any other start.

   Every admission appends one line to the admission log (`admissions`), which outlives the host's
   boot: what a reading of the host's throughput reconstructs a day's work from. Nothing here reads
   it, and a line that cannot be written costs the log that line, never the admission."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.enclosure :as enclosure]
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
   time, and `darwin-reading` puts it on this scale: normal reads 0.0, warn 5.0 (under the
   threshold), critical 100.0."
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

(def await-start-grace-ms
  "How long a lease awaiting an Enclosure (`contain!`) holds, once the process that took it has
   died, while no process runs in that Enclosure yet: the Attempt whose record named it awaited was
   answered committed, so whoever recorded it may still be about to start its process there — a
   core that stops between that answer and the process's start must not leave the process to run
   unleased, nor a core that starts again admit its Job a second time. Past it, an Enclosure still
   empty has nothing coming."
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

(defn ^{:malli/schema [:=> [:cat] [:maybe :int]]}
  job-cap-bytes
  "What a start of a kind the cost table lacks requests when its caller names no cap of its own:
   the memory cap an allocation of the :job class is placed under on this host, as the Enclosure
   port gives it (`enclosure/make`, its driver's caps for the class) — the cap a Job's Enclosure
   and an allocation this gate makes (`*own-allocation!*`) both run under — so an unmeasured start
   reserves no more than the kernel would let it use, and never runs ungated."
  []
  (:memory (:caps (enclosure/make {:kind :verb :id "admission"} :job {}))))

(def ^:private poll-ms
  "How often a waiting start reads the host again."
  1000)

(def starved-hold-ms
  "How long a start `try-admit!` refused under a `:key` keeps its place in line after it was last
   asked [order-is-class-then-arrival]: a dispatcher that keeps its waiting Jobs Starved asks again
   every few seconds, and while it does each holds its class and arrival, so no start behind it
   passes it between asks. One its dispatcher stopped asking for — withdrawn, expired, admitted
   under another key — is stale past this."
  30000)

(def ^:private lease-env
  "The variable a leased command's children find their lease in."
  "NIDO_ADMISSION_LEASE")

;; ---------------------------------------------------------------------------
;; Admission classes
;; ---------------------------------------------------------------------------

(def classes
  "The admission classes, first admitted first [order-is-class-then-arrival]: :person, a person
   waits on the start now; :unit, a workstream's unit needs it; :background, sweeps, analyses and
   trigger fires."
  [:person :unit :background])

(def ^:private class-rank (zipmap classes (range)))

(def class-env
  "The variable naming the admission class of the starts a process makes that state none: what a
   wrapper hands the command it runs, so work the command starts waits in the class it was
   launched in."
  "NIDO_ADMISSION_CLASS")

(def ^:dynamic *stated-class*
  "The admission class a caller states for every start it makes that states none, bound around
   the work — a verb the core runs for a unit states the unit's — or nil."
  nil)

(defn- ^:dynamic *terminal?*
  "Whether this process has a terminal: a verb a person runs."
  []
  (some? (System/console)))

(defn ^{:malli/schema [:=> [:cat] [:maybe [:enum :person :unit :background]]]}
  stated-class
  "The admission class this process's starts are stated in when they state none, or nil where
   nothing states one: the class its caller binds (`*stated-class*`), else the one
   `NIDO_ADMISSION_CLASS` names, else :person where the process has a terminal — a verb a person
   runs in it."
  []
  (or (when (class-rank *stated-class*) *stated-class*)
      (some-> (System/getenv class-env) (str/replace #"^:" "") not-empty keyword class-rank
              (->> (nth classes)))
      (when (*terminal?*) :person)))

(defn ^{:malli/schema [:=> [:cat] [:enum :person :unit :background]]}
  own-class
  "The admission class of a start that states none (`stated-class`), else :background: a start
   nobody says a person or a unit waits on is in the last class [order-is-class-then-arrival]."
  []
  (or (stated-class) :background))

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
   5.0 at warn, under the threshold, and 100.0 at critical, over it; load is the 1-minute load
   average, the first figure of `{ 1m 5m 15m }`.

   Warn pauses nothing because it is no stall: macOS holds it for hours with half of memory
   free, once the compressor holds a large daemon's pages (fseventsd at 30 GB, 2026-12-19), and
   read as 100 it shut the gate on every start until the level fell, while the free percentage
   above still covered them. Critical is the level at which the kernel starts reclaiming by
   killing, and the free share is what holds a start back short of it."
  [text]
  (let [lines (str/split-lines (str text))
        [total pct level] (map #(some-> % str/trim parse-long) (take 3 lines))]
    {:available-bytes (when (and total pct (<= 0 pct 100)) (quot (* total pct) 100))
     :pressure        (case level 1 0.0 2 5.0 4 100.0 nil)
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

(defn- read-darwin-processes
  "This macOS host's process table, `[{:pid :ppid :rss-bytes :tag}]`, from one `ps` — :tag the
   Enclosure id a process's environment carries (`NIDO_ENCLOSURE`), nil where it shows none — or
   nil off macOS or where ps cannot be run: what a process container's memory is read from where
   /proc is not, its allocation stopping where another Enclosure's process begins (`used-bytes`)."
  []
  (when (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac")
    (try
      (let [{:keys [exit out]} (launch/sh! {:timeout-ms 10000} "/bin/ps" "-axwwE" "-o" "pid=,ppid=,rss=,command=")]
        (when (zero? exit)
          (vec (keep #(when-let [[_ pid ppid rss rest] (re-matches #"\s*(\d+)\s+(\d+)\s+(\d+)\s?(.*)" %)]
                        {:pid (parse-long pid) :ppid (parse-long ppid) :rss-bytes (* 1024 (parse-long rss))
                         :tag (second (re-find #"(?:^|\s)NIDO_ENCLOSURE=(\S+)" rest))})
                     (str/split-lines out)))))
      (catch Exception _ nil))))

(def ^:private gate-protocol
  "The version of the gate protocol this code speaks: the files a start writes in the gate's
   directory and how each is read. Releases, checkouts and long-running processes of different
   revisions run on one host at once, and a reader deletes a description it reads as stale; so a
   change that would make this code delete or misread a live start's description another revision
   writes, or that one do so to this code's, takes the next version, and with it a directory the
   other never opens (`gate-dir`). `nido.platform.admission-protocol-test` pins what this version
   means. Gates of two versions do not see each other's leases: until the older processes end, each
   accounts for the other's work only through the host's free memory and load. A new sort of start
   needs no new version where its descriptions go in files older code never opens
   (`pool-suffix`)."
  1)

(def ^:private unversioned-root
  "The gate directory of all code from before protocol versions were declared, which may still be
   running: no declared version uses it."
  "/tmp/nido-admission")

(defn- gate-dir
  "The machine-wide gate's directory for gate protocol `version`."
  [version]
  (str unversioned-root "-v" version))

(def ^:private host-root
  "The machine-wide gate's directory: one for the whole host per gate protocol, shared by every
   process that speaks it whatever nido home it runs under — a gate keyed by `NIDO_HOME` would be
   one gate per home, each admitting without the others' leases."
  (gate-dir gate-protocol))

(def ^:private host-roots
  "Every directory that is, or was, a machine-wide gate's: this protocol's, each earlier one's and
   the unversioned one."
  (into [unversioned-root] (map gate-dir) (range 1 (inc gate-protocol))))

(def ^:private root-env
  "The variable naming a gate of its own for the processes that see it, in place of the host's:
   what `bb nido:test` gives a suite run, so no test waits behind — or holds up — a real start.
   Its children inherit it, so every admission wrapper a test launches joins the same gate. Read
   only inside a running test run (`root-for`); anywhere else the host's gate decides."
  "NIDO_ADMISSION_ROOT")

(def ^:private reading-env
  "The variable declaring, as EDN `{:available-bytes n :pressure p}` — with `:load` and `:cores`
   where it declares them, else no load and this host's cores — the reading a gate named by
   `NIDO_ADMISSION_ROOT` takes in place of the host's, its containers' share included: such a gate
   has none (`*read-pool*`). The machine-wide gate never takes it."
  "NIDO_ADMISSION_READING")

(def ^:private test-home-env
  "The variable `bb nido:test` names the home it made for a child of its run in, which every
   process the child starts inherits: <machine>/homes/<name>, its machine directory holding the
   run's mark."
  "NIDO_TEST_HOME")

(defn- in-test-run?
  "Whether `test-home` — what `NIDO_TEST_HOME` reads — places this process inside a `bb nido:test`
   run that is running now: the home lies in a machine directory (<machine>/homes/<name>) whose
   `run.edn` names the run's process as {:pid :started-ms}, and that process lives, started when
   the mark says, so a pid reused by another process is no run. Nothing else is: a variable alone,
   a mark that does not parse, a run that has ended."
  [test-home]
  (boolean
   (when-not (str/blank? test-home)
     (let [machine (some-> (io/file (str test-home)) .getAbsoluteFile .getParentFile .getParentFile)
           mark    (try (some-> machine (File. "run.edn") slurp edn/read-string) (catch Exception _ nil))]
       (when (and (map? mark) (int? (:pid mark)) (int? (:started-ms mark)))
         (let [ph (java.lang.ProcessHandle/of (long (:pid mark)))]
           (and (.isPresent ph)
                (let [h ^java.lang.ProcessHandle (.get ph)]
                  (and (.isAlive h)
                       (= (:started-ms mark)
                          (some-> (.info h) .startInstant (.orElse nil) .toEpochMilli)))))))))))

(defn- root-for
  "The gate directory a process uses when `NIDO_ADMISSION_ROOT` reads `declared`: that directory
   only for a child of a running `bb nido:test` (`test-run?`, `in-test-run?`), whose stand-in starts
   then neither wait behind nor hold up a real one; else, whatever it names, the machine-wide one
   [admission-is-host-wide] — every start outside a test run decides under the host's lock."
  [declared test-run?]
  (if (and test-run? (not (str/blank? declared))) declared host-root))

(def ^:private env-root
  "This process's gate directory, read once from its environment (`root-for`): neither variable,
   nor the run it names, changes under a process — a child outlives no run that made it."
  (delay (let [declared (System/getenv root-env)]
           (root-for declared (and (not (str/blank? declared))
                                   (in-test-run? (System/getenv test-home-env)))))))

(defn- ^:dynamic *root*
  "Where the records live: the machine-wide `host-root`, unless this process is a child of a
   running `bb nido:test` whose `NIDO_ADMISSION_ROOT` names a gate of its own (`root-for`). Tests
   rebind this."
  []
  (io/file @env-root))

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

(defn- mac? []
  (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac"))

(defn- shared-cpu-busy
  "The CPU reading every process on the host shares, as it was last written, however old:
   `{:at <epoch ms> :cores n}`, or nil where there is none."
  []
  (try (let [r (edn/read-string (slurp (cpu-busy-file)))]
         (when (and (map? r) (number? (:cores r)) (int? (:at r))) r))
       (catch Exception _ nil)))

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
  (when (mac?)
    (try
      (with-cpu-busy-lock
       (fn []
        (let [f      (cpu-busy-file)
              now    (System/currentTimeMillis)
              before (shared-cpu-busy)]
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
  "Whether `root` may be a machine-wide gate's directory (`host-roots`), by whatever path names it.
   Compared without case, since macOS's filesystem ignores it — and before the host's directory
   exists, canonicalising cannot settle a name's case — and, where both exist, as the same file. A
   distinct directory whose name differs only in case is read as the host's: that errs towards
   the host's reading, never away from it."
  [root]
  (let [r (io/file (str root))]
    (boolean
     (some (fn [host]
             (let [h (io/file host)]
               (or (.equalsIgnoreCase (canonical r) (canonical h))
                   (and (.exists r) (.exists h)
                        (try (Files/isSameFile (.toPath r) (.toPath h)) (catch Exception _ true))))))
           host-roots))))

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

(def ^:private ^:dynamic *measure-cpu?*
  "Whether a reading of the host measures the CPU where no file gives it. `shared-status` alone
   binds it false."
  true)

(defn- cpu-load
  "The CPU busy of host reading `h`, in cores, as `{:load n}`, nil where nothing gives it: /proc's
   1-minute load average where there is one; on macOS what the processors measured
   (`measured-cpu-busy`), its load average, `average`, only if that failed — or, where no
   measurement is to be made, the shared reading as it is, with the time it was taken, `:load-at`."
  [h average]
  (let [proc (get-in h [:load :one])]
    (cond
      proc            {:load proc}
      *measure-cpu?*  {:load (or (measured-cpu-busy (:cores h)) average)}
      (mac?)          (let [{:keys [cores at]} (shared-cpu-busy)] {:load cores :load-at at})
      :else           {:load average})))

(defn- ^:dynamic *read-host*
  "One reading: `{:available-bytes :pressure :processes :load :cores}` — each but `:cores` nil
   where the host will not give it. `:processes` is `[{:pid :ppid :rss-bytes}]`, read from /proc,
   or on macOS from `ps` (`read-darwin-processes`): a process container's memory is read from it. `:load` is the CPU busy, in cores: the 1-minute load average where /proc gives
   it, the measured minute average on macOS (`cpu-load`). A gate of its own
   may declare its reading instead (`declared-reading`)."
  []
  (or (declared-reading (str (*root*)) (System/getenv reading-env))
      (let [h (host/read-host {:path (System/getProperty "user.home")})
            d (when-not (and (get-in h [:memory :available-bytes]) (get-in h [:load :one])) (read-darwin))]
        (merge {:available-bytes (or (get-in h [:memory :available-bytes]) (:available-bytes d))
                :pressure        (or (read-pressure) (:pressure d))
                :processes       (or (:processes h) (read-darwin-processes))
                :cores           (:cores h)}
               (cpu-load h (:load d))))))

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

(def ^:private suffix
  "What the file of every start's description ends in but a pool's."
  ".edn")

(def ^:private pool-suffix
  "What the file of a pool's start ends in. Code from before pools reads only `.edn` files, so it
   never opens one: it would drop the :pool, and let a start waiting for the containers' share hold
   back its own line. It accounts for a container only through the host's free memory and load."
  ".pool")

(defn- record-file
  "Where a start's description is, its file ending in `end`."
  [id end]
  (file (*root*) (str id end)))
;; A start's record is a DESCRIPTION it writes of itself — what it is, what it requests, when it
;; arrived and the CONTAINER its work lives in — and whether it holds is read off the kernel, never
;; kept: a waiting start while its own process lives; an admitted one while its container has a
;; process — a cgroup, an Enclosure, or the wrapper process that is its start — and, with none named,
;; while the process that took it lives. Admission writes no end of a start whose work the kernel
;; holds: a description whose container is gone is stale, and any reader deletes it.

(defn- lock-file
  "The lock file an older release kept beside each record: removed with the record, read by nothing."
  [id]
  (file (*root*) (str id ".lock")))

(def ^:private held
  "This process's own starts, by id: `{:thread}`, the thread that took each one — what a start made
   here is nested in (`enclosing`). Whether a start holds is never read from here."
  (atom {}))

(def ^:private monitor
  "File locks exclude processes, not threads: the gate's decision is also serialized in-process."
  (Object.))

(def ^:private adopted
  "The ids of leases this process adopted (`keyed`) from a dispatcher before it: it holds them as
   that one did, though each still names that one as its holder — a start it nests in one is
   inside it (`nested-claim`)."
  (atom #{}))

(defn- self-pid [] (.pid (java.lang.ProcessHandle/current)))

(defn- process-start
  "When process `pid` started, in epoch ms, or nil where the host will not say."
  [pid]
  (try (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil) .info .startInstant (.orElse nil) .toEpochMilli)
       (catch Exception _ nil)))

(defn- process-alive?
  "Whether process `pid` lives and — where `start` is known and the host says when it started — is
   the process that started then, not a later one given the same pid."
  [pid start]
  (boolean
   (when-let [h (try (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil)) (catch Exception _ nil))]
     (and (.isAlive h)
          (let [s (try (some-> h .info .startInstant (.orElse nil) .toEpochMilli) (catch Exception _ nil))]
            (or (nil? start) (nil? s) (<= (Math/abs (long (- (long start) (long s)))) 1000)))))))

(def ^:private ^:dynamic *container-call*
  "The bounded call a container is read through. A read of every description (`read-descriptions`)
   binds one that answers a repeated command from its first answer, so every container it reads is
   read from one listing of the processes, however many starts hold."
  (fn [argv opts] (launch/call! argv opts)))

(defn- ^:dynamic *read-container*
  "What the kernel says of a cgroup or Enclosure `container` now: `{:live? bool :used-bytes n
   :members [pid…]}`. A {:cgroup path} lives while it or a cgroup beneath it holds a process, and
   uses its memory.current; an {:enclosure id} lives while its driver lists a member
   (`enclosure/members`) and uses what the driver samples. A population that cannot be read counts
   as live; a memory that cannot be read is nil, and the start then owes its whole request."
  [container]
  (cond
    (:cgroup container)
    (let [dir (io/file (str "/sys/fs/cgroup" (:cgroup container)))]
      (if-not (.isDirectory dir)
        {:live? false}
        {:live?      (boolean (try (some #(not (str/blank? (slurp %)))
                                         (filter #(= "cgroup.procs" (.getName ^File %)) (file-seq dir)))
                                   (catch Exception _ true)))
         :used-bytes (try (some-> (slurp (io/file dir "memory.current")) str/trim parse-long)
                          (catch Exception _ nil))}))

    (:enclosure container)
    (let [m (try (enclosure/members *container-call* (:enclosure container))
                 (catch Exception e {:unavailable true :why (ex-message e)}))]
      (cond
        (:unavailable m)      {:live? true}
        (empty? (:members m)) {:live? false}
        :else {:live?      true
               :members    (:members m)
               :used-bytes (try (get-in (enclosure/sample *container-call* (:enclosure container))
                                        [:usage :mem-bytes :value])
                                (catch Exception _ nil))}))

    :else {:live? true}))

(defn- ^:dynamic *own-tag*
  "The id of the Enclosure this process was started inside, as its environment names it
   (`NIDO_ENCLOSURE`, the marker every process the launcher starts in one carries and passes on),
   or nil where it names none."
  []
  (not-empty (System/getenv "NIDO_ENCLOSURE")))

(defn- ^:dynamic *own-cgroup*
  "The cgroup this process runs in, as /proc/self/cgroup names it (`/user.slice/…`), or nil where
   the host has no cgroups (macOS)."
  []
  (try (some->> (String. (Files/readAllBytes (.toPath (io/file "/proc/self/cgroup"))) "UTF-8")
                (re-find #"(?m)^0::(.*)$") second str/trim not-empty)
       (catch Exception _ nil)))

(def ^:private job-cgroup
  "A Job's allocation cgroup: a `nido-jobs-` slice, or the `nido-in-` scope the systemd driver
   places a launched command in beneath one."
  #"/nido-jobs-[^/]+\.slice(?:/nido-in-[^/]+\.scope)?$")

(def ^:private session-scope
  "The `nido-in-` scope the systemd driver places a launched command in beneath a :session
   Enclosure's slice — a chat's wrapper, started in its Session's chat Enclosure."
  #"/nido-sessions-[^/]+\.slice/nido-in-[^/]+\.scope$")

(defn- own-container
  "The container of a start this process is the wrapper of: on a host that places, the cgroup it
   runs in where that matches `placed` — by default a Job's allocation (`job-cgroup`) — and no
   live start names it yet — its wrapper the cgroup's first process — else this process itself,
   as `{:pid :start}`, which is what a start's container is on a host that places nothing."
  [records & [placed]]
  (let [cg    (*own-cgroup*)
        named (set (keep #(get-in % [:container :cgroup]) records))]
    (if (and cg (re-find (or placed job-cgroup) cg) (not (named cg)))
      (cond-> {:cgroup cg} (*own-tag*) (assoc :tag (*own-tag*)))
      (cond-> {:pid (self-pid) :start (process-start (self-pid))}
        ;; The Enclosure the wrapper runs in: what its command carries, so a process placed in
        ;; another is told from one of its own (`containment`).
        (*own-tag*) (assoc :tag (*own-tag*))))))

(defn- write-record!
  "Replace `id`'s record in one rename, so a reader sees the old record or the new, never half. What
   a reader read of its container is not part of it."
  [{:keys [id] :as rec}]
  (let [end (if (:pool rec) pool-suffix suffix)
        tmp (record-file id (str end ".tmp"))]
    (spit tmp (pr-str (dissoc rec ::reading)))
    (move! tmp (record-file id end) StandardCopyOption/REPLACE_EXISTING)))

(defn- end-all!
  "Run every cleanup in `steps`, each a fn of no arguments, whatever any of them throws — eagerly,
   never as a side effect of a lazy sequence something may stop reading — then raise the first
   throw. Every cleanup here ends what it holds through this, so one that fails never leaves the
   others' records behind."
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
  (end-all! (conj (vec (for [end [suffix pool-suffix], f [end (str end ".tmp")]]
                         #(delete-if-exists! (record-file id f))))
                  #(delete-if-exists! (lock-file id)))))

(defn- container-shape?
  "Whether `c` is a container every reader can take: `{:pid int :start int?}`, `{:cgroup string}`
   or `{:enclosure string}`, each with an optional `:tag` and `:marker` string — no field of
   another type."
  [c]
  (and (map? c)
       (or (nil? (:tag c)) (string? (:tag c)))
       (or (nil? (:marker c)) (string? (:marker c)))
       (cond
         (contains? c :pid)       (and (int? (:pid c)) (or (nil? (:start c)) (int? (:start c))))
         (contains? c :cgroup)    (string? (:cgroup c))
         (contains? c :enclosure) (string? (:enclosure c))
         :else                    false)))

(defn- parse-description
  "A description file's `text` as the one trusted shape every reader takes, or nil where it is not
   one: an id, a kind, a state (:waiting or :admitted — :leased, an older release's name for
   :admitted, read as it), a holder pid, an arrival and a request in bytes (an older release's
   :cost-bytes read as it); a container, where one is named, `{:pid}`, `{:cgroup}` or `{:enclosure}`;
   a class, :person, :unit or :background — :background where it states none; each optional
   field of its own type where present — :awaits, the Enclosure an admitted start's
   work is to run in before a process runs there, `{:enclosure}`; :awaited-by, the process that
   will start it there or, once :began-at says its process was started (`began!`), that process.
   Nothing else it holds is kept."
  [text]
  (let [m (try (edn/read-string text) (catch Exception _ nil))]
    (when (map? m)
      (let [m (cond-> m
                (= :leased (:state m))                         (assoc :state :admitted)
                (and (nil? (:request-bytes m)) (:cost-bytes m)) (assoc :request-bytes (:cost-bytes m)))
            c (:container m)]
        (when (and (string? (:id m)) (keyword? (:kind m)) (#{:waiting :admitted} (:state m))
                   (int? (:holder m)) (int? (:arrival m)) (pos-int? (:request-bytes m))
                   (or (nil? c) (container-shape? c))
                   (every? (fn [[k ok?]] (or (nil? (get m k)) (ok? (get m k))))
                           {:holder-start int? :class class-rank :nested-in string? :cpu int? :excess int?
                            :asked-at int?
                            :key string? :pool string? :contained-at int? :admitted-at int? :awaited-at int?
                            :began-at int?
                            :awaits #(and (map? %) (string? (:enclosure %)))
                            :awaited-by #(and (map? %) (int? (:pid %)) (or (nil? (:start %)) (int? (:start %))))}))
          (-> (select-keys m [:id :kind :state :holder :holder-start :arrival :request-bytes :class
                              :nested-in :cpu :excess :key :pool :container :contained-at :admitted-at
                              :awaits :awaited-at :awaited-by :began-at :asked-at])
              ;; A start that states no class — an older release's among them — is :background.
              (update :class #(or % :background))
              (cond-> c (assoc :container (select-keys c [:pid :start :cgroup :enclosure :tag :marker])))))))))

(defn- reading-of
  "What holds `rec` at `now`, or nil once nothing does — it is then stale. A waiting start holds
   while the process that took it lives — and one `try-admit!` refused, only within
   `starved-hold-ms` of when it was last asked — and, where it names another process as its
   container (`reserve-container!`), only while that one lives too; a cgroup or an Enclosure a
   waiting start names is the one its own process runs in, and lives with it. An admitted one naming no container holds while
   the process that took it lives, until it awaits an Enclosure (`contain!`): from then on while
   that Enclosure has a process, and — before its process is started — while the process that will
   start it lives (:awaited-by), else, that being unnamed, while its taker lives or for
   `await-start-grace-ms` from when it was awaited; once its process was started there (`began!`),
   only while that process or the Enclosure lives, whatever its taker does, so work that ran and
   ended before anything named the Enclosure as its container holds nothing
   [held-is-read-off-the-kernel]. One whose container is a process holds while that process lives;
   one whose container is a cgroup or an Enclosure, while the kernel says it has a process — a
   container is named only once it has one (`contain!`), so an empty one has ended, never yet to
   start."
  [{:keys [state holder holder-start container awaits awaited-at awaited-by began-at asked-at]} now]
  (let [alive? (fn [p] (and p (process-alive? (:pid p) (:start p))))]
    (cond
      ;; A start `try-admit!` refused keeps its place only while its dispatcher keeps asking.
      (= :waiting state) (when (and (process-alive? holder holder-start)
                                    (or (nil? asked-at) (< (- (long now) (long asked-at)) starved-hold-ms))
                                    (or (nil? (:pid container)) (alive? container)))
                           {:live? true})
      (and (nil? container) (nil? awaits)) (when (process-alive? holder holder-start) {:live? true})
      (nil? container) (let [r (*read-container* awaits)]
                         (cond
                           (:live? r)          r
                           (alive? awaited-by) {:live? true}
                           began-at            nil
                           awaited-by          nil
                           (process-alive? holder holder-start) {:live? true}
                           (and awaited-at (< (- (long now) (long awaited-at)) await-start-grace-ms))
                           {:live? true}))
      (:pid container) (when (process-alive? (:pid container) (:start container)) {:live? true})
      :else (let [r (*read-container* container)]
              (when (:live? r) r)))))

(defn- read-descriptions
  "Every description in the gate, parsed in one place (`parse-description`): `{:records :unparsed}`
   — the starts that hold, oldest first, each carrying what its container reads now, and the names
   of the files that do not parse, which order no waiter, are owed nothing and are deleted by
   nobody: `status` names them. A description that holds no longer (`reading-of`) is deleted on the
   way. A start's :nested-in is kept only while it names a start admitted now: its place in line
   and its draw on that start are read from the starts as they are, never as they were."
  []
  (let [dir  (io/file (str (*root*)))
        now  (System/currentTimeMillis)
        ;; Every file before any container: the listing the containers are read from is then newer
        ;; than every description, so one that names an Enclosure is never judged by a listing
        ;; from before its process ran, and deleted as stale.
        files (into [] (keep (fn [^File f]
                               (let [n (.getName f)]
                                 (when-let [end (some #(when (str/ends-with? n %) %) [suffix pool-suffix])]
                                   (when-let [text (try (slurp f) (catch Exception _ nil))]
                                     [n (subs n 0 (- (count n) (count end))) text])))))
                    (.listFiles dir))
        read (binding [*container-call* (memoize launch/call!)]
               (into [] (keep (fn [[n id text]]
                                (if-let [rec (parse-description text)]
                                  (if-let [r (reading-of rec now)]
                                    (assoc rec ::reading r)
                                    (do (forget! id) nil))
                                  {::unparsed n})))
                     files))
        recs (sort-by (juxt :arrival :id) (remove ::unparsed read))
        live (set (keep #(when (= :admitted (:state %)) (:id %)) recs))]
    {:records  (mapv #(cond-> % (and (:nested-in %) (not (live (:nested-in %)))) (assoc :nested-in nil)) recs)
     :unparsed (vec (sort (keep ::unparsed read)))}))

(defn- read-records
  "Every start that holds, oldest first (`read-descriptions`)."
  []
  (:records (read-descriptions)))

(def container-pool
  "The pool the machine's containers share: a start whose work runs in a container names it, since
   the container daemon, not the start, holds its memory."
  "containers")

(defn- slice-path
  "Where systemd keeps the slice named `slice`: beneath each slice its dashes name, so
   `a-b.slice` is `/a.slice/a-b.slice`."
  [slice]
  (let [parts (str/split (str/replace slice #"\.slice$" "") #"-")]
    (str/join (map #(str "/" (str/join "-" (take % parts)) ".slice")
                   (range 1 (inc (count parts)))))))

(defn- container-cgroup
  "The cgroup every container of this host is placed beneath, as the Docker daemon's configuration
   `text` names it (`cgroup-parent`), or nil where it names none: containers then share no limit.
   A slice's name is systemd's to place (`slice-path`), unless the daemon is configured to make its
   cgroups itself (the `cgroupfs` driver), which takes the name as a path."
  [text]
  (when-let [parent (second (re-find #"\"cgroup-parent\"\s*:\s*\"([^\"]+)\"" (str text)))]
    (if (and (re-matches #"[^/]+\.slice" parent)
             (not (re-find #"native\.cgroupdriver=cgroupfs" (str text))))
      (slice-path parent)
      (str/replace parent #"^/*" "/"))))

(defn- pool-memory
  "A pool's memory from its cgroup's `memory.max`, `memory.current` and `memory.stat` texts:
   `{:limit-bytes :used-bytes}`, each nil where it is not a number — a limit of `max` is none.
   Used leaves out the page cache, which the kernel takes back before the limit kills anything;
   shared memory and tmpfs, counted in `file`, stay in. `:unread? true` is there where the limit or
   the use could not be read, which a limit of `max` is not."
  [limit current stat]
  (let [n    #(some-> % str/trim parse-long)
        stat (fn [k] (some-> (re-find (re-pattern (str "(?m)^" k " (\\d+)$")) (str stat)) second parse-long))
        used (n current)]
    (cond-> {:limit-bytes (n limit)
             :used-bytes  (when used (max 0 (- used (max 0 (- (or (stat "file") 0) (or (stat "shmem") 0))))))}
      (or (nil? used) (not (or (n limit) (= "max" (some-> limit str/trim)))))
      (assoc :unread? true))))

(defn- ^:dynamic *read-pool*
  "What the kernel says of the pool named `pool` now (`pool-memory`); both nil where the host gives
   it no cgroup, as macOS does. Where the host does and it cannot be read, or the file that would
   say so cannot, it carries `:unread? true`: a reading not taken, never one of no limit. A gate
   that takes a declared reading (`declared-reading`) reads nothing of the host here either: its
   pools have no limit and no use, so no real container holds back a stand-in's start."
  [pool]
  (if (declared-reading (str (*root*)) (System/getenv reading-env))
    {:limit-bytes nil :used-bytes nil}
    (let [read #(try (slurp (io/file %)) (catch Exception _ nil))
          conf "/etc/docker/daemon.json"
          text (when (= container-pool pool) (read conf))
          dir  (some->> (container-cgroup text) (str "/sys/fs/cgroup"))]
      (if dir
        (pool-memory (read (str dir "/memory.max")) (read (str dir "/memory.current")) (read (str dir "/memory.stat")))
        (cond-> {:limit-bytes nil :used-bytes nil}
          (and (= container-pool pool) (nil? text) (.exists (io/file conf))) (assoc :unread? true))))))

(defn- ->lease
  "A record as a Lease, carrying what it requests as its cost and the container it names, where it
   names one; with the CPU it requested, the excess it was admitted with beyond its parent's and
   the key its dispatcher took it under, where it has them."
  [{:keys [id kind request-bytes holder container nested-in cpu excess key pool]}]
  (cond-> {:id id :kind kind :cost-bytes request-bytes :holder holder :nested-in nested-in}
    pool              (assoc :pool pool)
    container         (assoc :container container)
    (pos-int? cpu)    (assoc :cpu cpu)
    (pos-int? excess) (assoc :excess excess)
    key               (assoc :key key)))

(defn- ->waiter [{:keys [kind class arrival holder nested-in cpu pool]}]
  (cond-> {:kind kind :class class :arrival arrival :holder holder :nested-in nested-in}
    pool           (assoc :pool pool)
    (pos-int? cpu) (assoc :cpu cpu)))

;; ---------------------------------------------------------------------------
;; The arithmetic
;; ---------------------------------------------------------------------------

(declare allocation-tree)

(defn- used-bytes
  "`{start-id bytes}`: the memory each admitted start's work uses now, as the kernel reads its
   container — a cgroup's or an Enclosure's own figure; for a process container, the resident
   memory of its allocation's process tree (`allocation-tree`) — the process, what carries its
   marker, and its descendants, stopping at one placed in another Enclosure, which is that
   Enclosure's to count, never this start's — each process counted only for the deepest-nested
   start whose tree holds it. A start naming no container, or whose memory cannot be read, uses
   nothing here: it owes its whole request [admit-on-observed-headroom]."
  [leases processes]
  (let [by-id (into {} (map (juxt :id identity)) leases)
        depth (fn [rec] (loop [r rec n 0 seen #{}]
                          (let [p (:nested-in r)]
                            (if (and p (contains? by-id p) (not (seen p)))
                              (recur (by-id p) (inc n) (conj seen p))
                              n))))
        trees (keep (fn [l]
                      (when-let [pid (get-in l [:container :pid])]
                        (let [{:keys [marker tag]} (:container l)]
                          [l (set (map :pid (allocation-tree processes pid
                                                             (set (remove nil? [marker tag]))
                                                             marker)))])))
                    leases)
        owner (reduce (fn [m [l pids]]
                        (reduce (fn [m pid]
                                  (update m pid (fn [cur] (if (and cur (>= (depth cur) (depth l))) cur l))))
                                m pids))
                      {} trees)
        rss   (reduce (fn [m {:keys [pid rss-bytes]}]
                        (if-let [l (owner pid)] (update m (:id l) (fnil + 0) (or rss-bytes 0)) m))
                      {} processes)]
    (into {}
          (map (fn [l] [(:id l) (or (get-in l [::reading :used-bytes]) (get rss (:id l) 0))]))
          leases)))

(defn- outstanding
  "`{start-id bytes}`: what each admitted start still owes — its request less what its container
   uses now (`used-bytes`), never below zero [admit-on-observed-headroom]. A start nested in
   another is an allocation of its own: its request is its own to owe, never drawn from its
   parent's. A start in a pool is not among them: its work is the pool's (`pool-owed`)."
  [records processes]
  (let [leases (filter #(and (= :admitted (:state %)) (nil? (:pool %))) records)
        used   (used-bytes leases processes)]
    (into {}
          (map (fn [{:keys [id request-bytes]}]
                 [id (max 0 (- (or request-bytes 0) (get used id 0)))]))
          leases)))

(defn- pool-requests
  "`{pool bytes}`: what the admitted starts of each pool request together."
  [records]
  (reduce (fn [m {:keys [pool request-bytes]}] (update m pool (fnil + 0) (or request-bytes 0)))
          {} (filter #(and (:pool %) (= :admitted (:state %))) records)))

(defn- pool-owed
  "What the pools' admitted starts may still take of the host's memory: each pool's requests less
   what the pool uses now, never below zero. Read for the pool as a whole, since a container is
   the daemon's child and no start's; a pool whose use cannot be read owes every request whole."
  [records]
  (reduce + 0 (map (fn [[pool asked]] (max 0 (- asked (or (:used-bytes (*read-pool* pool)) 0))))
                   (pool-requests records))))

(defn- pool-refusal
  "Why the pool `rec` runs in has no room for it now, or nil where it has, or where the pool has no
   limit or `rec` names none [pool-holds-whole-requests]. Its starts count at all they requested,
   never at what they use: a test run grows for minutes to its peak, so what is free as one starts
   is no room. The pool's use counts where it is larger, which covers containers nothing asked for."
  [rec records]
  (when-let [pool (:pool rec)]
    (let [{:keys [limit-bytes used-bytes]} (*read-pool* pool)
          want  (or (:request-bytes rec) 0)
          taken (max (get (pool-requests records) pool 0) (or used-bytes 0))]
      (when (and limit-bytes (> (+ taken want) limit-bytes))
        (format "needs %d MiB, %d of the %d MiB the machine's %s share is taken"
                (quot want 1048576) (quot taken 1048576) (quot limit-bytes 1048576) pool)))))

(defn- refuse-never-fits!
  "Throw where `rec` requests more than the limit of the pool it runs in: no wait would admit it,
   and waiting it would hold back every start behind it in the pool's line. Nothing where it names
   no pool, or the pool's limit is not there to read [pool-holds-whole-requests]."
  [{:keys [pool request-bytes]}]
  (when-let [limit (when pool (:limit-bytes (*read-pool* pool)))]
    (when (> request-bytes limit)
      (throw (ex-info (format "a container of %d MiB can never fit: this machine's containers share %d MiB"
                              (quot request-bytes 1048576) (quot limit 1048576))
                      {:reason :never-fits :memory-bytes request-bytes :limit-bytes limit})))))

(defn- with-ancestors
  "Process `pid` and those it descends from, as the host says now."
  [pid]
  (into #{pid} (keep #(some-> ^java.lang.ProcessHandle % .pid))
        (take-while some? (iterate (fn [^java.lang.ProcessHandle h] (some-> h .parent (.orElse nil)))
                                   (.orElse (java.lang.ProcessHandle/of pid) nil)))))

(defn- refuse-second-reservation!
  "Throw where the process that would hold the pool's start `rec`, or one it descends from, already
   holds one among the live `records`: an ancestor waits for its child, so a child waiting for what
   its ancestor holds would wait for good. A reservation ends only with its process, so one waiting for a second keeps its first
   from every start ahead of it: two such processes would wait for each other for good. It states
   what all its containers may use together, once.

   The pid alone says which are its own: every live record's process runs now, so two that name
   one pid name one process. Their start times may differ, or be missing: each was read by the
   process that reserved, and the host does not give every reader the same one (`process-alive?`)."
  [rec records]
  (when-let [pool (:pool rec)]
    (let [pid  (:pid (:container rec))
          line (with-ancestors pid)]
      (when-let [mine (some #(when (and (= :admitted (:state %)) (= pool (:pool %))
                                        (line (:pid (:container %))))
                               %)
                            records)]
        (throw (ex-info (format "process %d already holds a reservation of %d MiB until it ends: reserve what all its containers, and those of what it runs, may use together, once"
                                (:pid (:container mine)) (quot (or (:request-bytes mine) 0) 1048576))
                        {:reason :holds-already :pid pid}))))))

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
  (let [leases (filter #(= :admitted (:state %)) records)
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
        leases (filter #(= :admitted (:state %)) records)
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
  "A waiter's place in line, smallest first: nested before not nested, whatever either's class;
   then by class, :person, :unit, :background; then earlier arrival; then, between starts that
   arrived together, by the key a dispatcher asked under — the order it asks for its own Jobs in —
   and last by id."
  [{:keys [nested-in class arrival key id]}]
  [(if nested-in 0 1) (get class-rank class (count classes)) arrival (or key "") id])

(defn- decide
  "Whether waiter `rec` may be admitted now, given the live `records` and a host `reading` at
   `now`: `{:admit? bool :unmeasured #{…} :why str :excess n}` — :excess, on an admission, the CPU
   a nested start takes beyond its parent's (`cpu-decision`). An unread load is named unmeasured
   only for a start that requests CPU, and an unread containers' share (:containers) only for one
   that draws on it: the one condition each waives."
  [rec records {:keys [available-bytes pressure processes load cores]} now]
  (let [rec        (or (some #(when (= (:id rec) (:id %)) %) records) rec)
        ahead      (->> records
                        ;; A pool's starts wait in a line of their own: one the pool has no room for
                        ;; holds back no start that runs outside it [pool-holds-whole-requests].
                        (filter #(and (= :waiting (:state %)) (= (:pool rec) (:pool %))))
                        ;; Strictly, with no exception for any caller: a dispatcher's own Jobs
                        ;; keep the gate's order because each states its arrival (`admit*`).
                        (sort-by precedence)
                        first)
        by-id      (into {} (map (juxt :id identity)) records)
        leases     (filter #(= :admitted (:state %)) records)
        owed       (+ (reduce + 0 (vals (outstanding records (or processes [])))) (pool-owed records))
        full       (pool-refusal rec records)
        need       (+ (or (:request-bytes rec) 0) (headroom))
        free       (some-> available-bytes (- owed))
        cpu        (cpu-decision rec records load cores now)
        unmeasured (cond-> #{}
                     (nil? available-bytes) (conj :memory)
                     (nil? pressure)        (conj :pressure)
                     (and (nil? load) (pos-int? (:cpu rec))) (conj :load)
                     (and (:pool rec) (:unread? (*read-pool* (:pool rec)))) (conj :containers))]
    (cond
      (and ahead (not= (:id ahead) (:id rec)))
      {:admit? false :why (str "behind " (name (:kind ahead)) " (pid " (:holder ahead) ")")}

      full {:admit? false :why full}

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

(defn- ^:dynamic *cgroup-of*
  "The cgroup process `pid` runs in, as /proc/<pid>/cgroup names it, or nil where the host has no
   cgroups or will not say."
  [pid]
  (try (some->> (String. (Files/readAllBytes (.toPath (io/file (str "/proc/" pid "/cgroup")))) "UTF-8")
                (re-find #"(?m)^0::(.*)$") second str/trim not-empty)
       (catch Exception _ nil)))

(defn- ancestry
  "This process and its ancestors, nearest first, as the host's `processes` say ([{:pid :ppid}]);
   just this process where they are not given."
  [processes]
  (let [parent (into {} (map (juxt :pid :ppid)) processes)]
    (loop [p (self-pid) seen [] ]
      (if (or (nil? p) (zero? p) (some #{p} seen))
        seen
        (recur (parent p) (conj seen p))))))

(defn- beneath?
  "Whether cgroup `cg` is cgroup `root` or one beneath it."
  [cg root]
  (boolean (and cg root (or (= cg root) (str/starts-with? cg (str root "/"))))))

(defn- placed-tag?
  "Whether a process carrying Enclosure tag `tag` and running in cgroup `cg` is where its cgroup
   puts it: it carries no tag, the one the allocation's starter ran under (`ctag`), or one its
   cgroup names. A readable cgroup is no proof the host places: where a launcher's driver tags
   what it starts rather than placing it, a process started in another Enclosure — a background
   boot carrying a tag of its own — stays in its starter's cgroup, and its tag is what says it
   is not that starter's."
  [tag cg ctag]
  (boolean (or (nil? tag) (= tag ctag) (some #{tag} (str/split cg #"/")))))

(defn- containment
  "How deep inside the live lease `lease`'s allocation this process is, or nil where it is not —
   smaller is further in. Membership is the allocation's own boundary, never ancestry alone
   [nested-work-runs-on-its-allocation]: a process placed in an Enclosure of its own (a Session's
   service, a Job, a background boot) is outside the allocation of the process that started it.

   The allocation is the lease's container, else the Enclosure it awaits (`contain!`): a Job's
   Attempt is running there before its container is named, and what it starts is inside it then
   as after. Membership follows how that container holds its processes, not what the host is:

   - a cgroup: where this process's cgroup (`cg`) is it or beneath it;
   - an Enclosure: where `cg` names it (its driver placed it), or this process's Enclosure tag
     (`tag`) is its id (a driver that tags what it starts rather than placing it);
   - in either, never where it carries a tag its cgroup does not name and the allocation's starter
     did not run under (`placed-tag?`): it was started in another Enclosure by a driver that left
     it where its starter runs;
   - a process that made itself an allocation carrying a :marker (a driver that adopts no running
     process): by the marker its wrapper hands on — inside where `tag` is the marker, where its
     environment names the lease (`env`), or where it descends from that process (`chain`),
     carrying no tag but the one that process ran under (:tag): a process placed in another
     Enclosure carries that one's tag;
   - any other process: where `cg` is beneath that process's cgroup and this process descends from
     it or its environment names the lease, or, with no cgroups, where its environment names it —
     never where it carries a tag other than the one that process ran under.

   A lease naming no container and awaiting none holds what its environment names it to, and
   nothing else."
  [lease cg chain tag env]
  (let [{:keys [cgroup enclosure pid marker] ctag :tag :as c} (or (:container lease) (:awaits lease))
        enclosure (some-> enclosure str)
        named?    (and env (= env (:id lease)))
        own-tag?  (or (nil? tag) (= tag ctag))
        depth     (fn [] (first (keep-indexed (fn [i p] (when (= p pid) i)) chain)))]
    (cond
      (nil? c)   (when named? [0 0])
      cgroup     (if cg
                   (when (and (beneath? cg cgroup) (placed-tag? tag cg ctag)) [0 (- (count cgroup))])
                   (when (and named? (nil? tag)) [0 0]))
      enclosure  (cond
                   (and cg (some #{enclosure} (str/split cg #"/")) (placed-tag? tag cg ctag))
                   [0 (- (count enclosure))]
                   (= tag enclosure)                              [0 0]
                   (and (not cg) named? (nil? tag))               [0 0])
      (and pid marker) (cond
                         (= tag marker)       [0 0]
                         (and named? own-tag?) [0 0]
                         own-tag?             (when-let [d (depth)] [d 0]))
      pid        (when own-tag?
                   (if cg
                     (let [pcg (*cgroup-of* pid)
                           d   (depth)]
                       (when (and pcg (beneath? cg pcg) (or named? d))
                         [(if named? 0 d) (- (count pcg))]))
                     (when named? [0 0]))))))

(defn- handle-ancestry
  "This process and its ancestors, nearest first, as the JVM's process handles give them: what a
   host with no cgroups reads descent from, with no process table to read."
  []
  (loop [^java.lang.ProcessHandle h (java.lang.ProcessHandle/current) seen []]
    (let [p (.pid h)]
      (if (or (zero? p) (some #{p} seen))
        seen
        (if-let [parent (.orElse (.parent h) nil)]
          (recur parent (conj seen p))
          (conj seen p))))))

(defn- containing
  "The id of the live lease, among `leases`, whose allocation holds this process (`containment`)
   — the innermost where several do, the newest among equals; or nil. A start made from inside an
   allocation is nested in it whether or not anything told it so, and one placed outside it is
   not, whatever its environment or ancestry say. A pool's start holds none: the process its
   container is run from stays in the allocation it was started in [pool-holds-whole-requests]."
  [all]
  (when-let [leases (seq (remove :pool all))]
    (let [env   (*inherited-lease*)
          cg    (*own-cgroup*)
          tag   (*own-tag*)
          chain (cond
                  (and cg (some #(get-in % [:container :pid]) leases)) (ancestry (:processes (*read-host*)))
                  (and (not cg) (some #(get-in % [:container :marker]) leases)) (handle-ancestry)
                  :else [(self-pid)])]
      (some->> leases
               (keep (fn [l] (when-let [c (containment l cg chain tag env)] [c l])))
               (sort-by (fn [[c l]] [c (- (:arrival l 0))]))
               first second :id))))

(defn- enclosing
  "The id of the live lease a start made here is nested in — a start made from inside a process
   a live lease holds or contains is nested in it, whichever thread holds it: the newest one this
   thread itself holds, its innermost, else the newest any thread of this process holds — so work
   this process runs on another thread, which the lease does not cover (`with-lease`), still
   draws on it — else the innermost whose allocation holds this process (`containing`): the one
   its environment names, where it was not placed outside it, or one whose cgroup or Enclosure it
   runs in — or nil. A pool's start this process took holds a container's room, never this process,
   so nothing is nested in it [pool-holds-whole-requests]. It follows that two bring-ups one process makes at once nest the later in the
   earlier, as the process rule says."
  []
  (let [leases (filter #(and (= :admitted (:state %)) (nil? (:pool %))) (read-records))
        ids    (set (map :id leases))
        me     (Thread/currentThread)
        newest (fn [pred] (->> @held (keep (fn [[id {:keys [thread]}]] (when (pred thread) id))) (filter ids) sort last))]
    (or (newest #(= me %)) (newest any?) (containing leases))))

(def ^:private entered
  "The id of the lease this process entered admission under as it started (`enter!`), or nil: the
   process is then an allocation of its own, and everything it starts runs inside it."
  (atom nil))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  allocation
  "The id of the live allocation this process runs inside, or nil where it runs outside every one:
   the one it entered as it started (`enter!`), else the innermost whose allocation holds it
   (`containing`) — on Linux its cgroup is inside the allocation's, elsewhere it carries the
   allocation's marker; a process placed in an Enclosure of its own is inside none of its
   starter's, whatever its environment or ancestry say. A lease one of its threads merely holds makes no process inside it: a
   light process, a long-running service among them, admits each start it makes on its own."
  []
  (let [leases (filter #(= :admitted (:state %)) (read-records))
        ids    (set (map :id leases))]
    (or (some-> @entered ids)
        (containing leases))))

(defn- nested-claim
  "`id` when it names a live lease that holds or covers this process or one of its ancestors —
   a start made here is then inside it — else nil: a claimed nesting is never taken at its word.
   Inside means held by this process — taken here, or adopted here (`keyed`) from a dispatcher
   before it — descended from the process that took it, the process that is its container, or a
   member of the Enclosure that is, or running in its cgroup or Enclosure (`containment`). Where
   the host gives no process table, a live lease is. A pool's start holds and covers no process."
  [id]
  (when-let [lease (and id (some #(when (and (= :admitted (:state %)) (nil? (:pool %)) (= id (:id %))) %)
                                (read-records)))]
    (if-let [processes (and (not (contains? @adopted id)) (:processes (*read-host*)))]
      (let [chain  (ancestry processes)
            inside (into #{(:holder lease)}
                         (concat (some-> (get-in lease [:container :pid]) vector)
                                 (get-in lease [::reading :members])))]
        (when (or (some inside chain)
                  (containment lease (*own-cgroup*) chain (*own-tag*) (*inherited-lease*)))
          id))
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
                                     :class      (:class rec)
                                     :nested?    (some? (:nested-in rec))}
                              (:pool rec)               (assoc :pool (:pool rec))
                              (:request-bytes rec)      (assoc :cost-bytes (:request-bytes rec))
                              (pos-int? (:cpu rec))     (assoc :cpu (:cpu rec))
                              (pos-int? (:excess rec))  (assoc :excess (:excess rec))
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
   :holder :unit :class :nested?}, with :cost-bytes, :cpu, :excess and :unmeasured where the admission had them. :unit is the scope or service the admitted process ran in, nil where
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

;; ---------------------------------------------------------------------------
;; Leases a thread holds, and the locks no start waits under
;; ---------------------------------------------------------------------------

(def ^:private ^:dynamic *covering*
  "The leases this thread holds for the starts it makes: nil, else `{:owner thread :live atom
   :leases {kind lease}}`, bound by `with-lease`. Read through `held-lease`, never directly: a
   future, agent send or `bound-fn` conveys it with every other binding, but runs beside the
   thread that took the lease or after it has been released — so a lease covers its owner thread
   alone, and only while `:live` holds, true until `with-lease` returns."
  nil)

(def ^:private ^:dynamic *locked*
  "The thread inside `under-lock`, else nil: no start may wait for memory there."
  nil)

(defn- held-lease
  "The lease of `kind` this thread holds (`with-lease`), else nil."
  [kind]
  (let [c *covering*]
    (when (and c (identical? (:owner c) (Thread/currentThread)) @(:live c)) (get-in c [:leases kind]))))

(defn- locked?
  "Whether this thread is inside `under-lock`."
  []
  (identical? *locked* (Thread/currentThread)))

(defn ^{:malli/schema [:=> [:cat fn?] :any]}
  under-lock
  "Run `f`, which holds a lock, so that no start in it waits for memory: one its thread holds no
   lease of, and that its process's allocation does not cover, is refused there, naming why,
   instead of waiting with the lock held. A verb takes the lease before the lock (`with-lease`), or
   enters admission as its process starts (`enter!`)."
  [f]
  (binding [*locked* (Thread/currentThread)] (f)))

(defn- refuse-under-lock!
  [kind]
  (throw (ex-info (str "nido admission: a start of " (name kind) " would wait for memory holding a "
                       "lock — its lease is taken before the lock, or its verb enters admission as it starts")
                  {:reason :uncovered-under-lock :kind kind})))

(declare admit! admit* release!)

(defn ^{:malli/schema [:=> [:cat :keyword] :boolean]}
  covered?
  "Whether a start of `kind` made here runs on what is already admitted: the allocation this
   process runs inside (`allocation`) — a verb that entered admission as it started — or a lease
   of `kind` this thread holds (`with-lease`)."
  [kind]
  (boolean (or (held-lease kind) (allocation))))

(defn ^{:malli/schema [:=> [:cat :keyword :map fn?] :any]}
  with-lease
  "Run `f`, which starts something of `kind`, admitted: at once when that start is covered
   (`covered?`) — what runs inside an allocation runs on it [nested-work-runs-on-its-allocation] —
   else under a lease of `kind` waited for here and held, by this thread, while `f` runs, released
   however it ends. Taken before any lock `f` takes: inside `under-lock` an uncovered start is
   refused rather than waited for. Every start `f` makes of `kind` runs on the lease; one of another
   kind is admitted on its own. `opts` are `admit!`'s."
  [kind opts f]
  (if (covered? kind)
    (f)
    (do (when (locked?) (refuse-under-lock! kind))
        (let [lease (admit! kind opts)
              outer (when-let [c *covering*]
                      (when (and (identical? (:owner c) (Thread/currentThread)) @(:live c)) (:leases c)))
              live  (atom true)]
          (try (binding [*covering* {:owner (Thread/currentThread) :live live :leases (assoc outer kind lease)}] (f))
               (finally (reset! live false) (release! lease)))))))

(defn ^{:malli/schema [:=> [:cat :keyword [:map [:class {:optional true} [:enum :person :unit :background]] [:cpu {:optional true} :int]
                                         [:cap-bytes {:optional true} :int]
                                         [:container {:optional true} :any] [:key {:optional true} :string]]]
                       :Lease]}
  admit!
  "Wait until a start of `kind` is admitted, then return its lease. Its cost is the kind's entry in
   the cost table, or, for a kind the table lacks, `:cap-bytes` — the memory cap of the allocation
   it will run in — else the cap the Enclosure port places a :job allocation under
   (`job-cap-bytes`); no start is refused for want of a measurement.

   `:class` — :person, :unit or :background, else `own-class` — orders this start among the
   waiters [order-is-class-then-arrival]: a start made inside a leased process is nested in that
   lease and waits ahead of every start that is not, whatever class either was stated in. `:cpu`, centicores, is the CPU it requests; none, it is
   never held on CPU. `:on-wait`, called once with the reason a start is first
   held, lets a caller say what it is waiting for rather than appear to hang."
  [kind opts]
  ;; Under a lock, a wait would hold it: the lease is taken before the lock (`with-lease`).
  (when (locked?) (refuse-under-lock! kind))
  (admit* kind opts true))

(defn ^{:malli/schema [:=> [:cat :keyword [:map [:class {:optional true} [:enum :person :unit :background]] [:cpu {:optional true} :int]
                                         [:cap-bytes {:optional true} :int]
                                         [:container {:optional true} :any] [:key {:optional true} :string]]]
                       [:or :Lease [:map [:starved :string]]]]}
  try-admit!
  "A start of `kind` admitted now, or not at all: its lease when the gate admits it at once —
   every waiter ahead of it, the leases' debts and the host's pressure read as `admit!` reads
   them — else `{:starved why}`, nothing waited for. A refused start that names a `:key` keeps
   its place in line under that key — its class and first arrival — for `starved-hold-ms` after
   each ask, and the next ask under the key takes it up again, so a start behind it, of whatever
   caller, does not pass it between asks [order-is-class-then-arrival]; one naming none leaves
   nothing behind. A start may state its `:arrival` (epoch ms, never taken as later than now): a
   dispatcher states each Job's opening, so the gate orders its own Jobs as it asks for them, and
   a place it keeps for a younger Job of its own is behind an older one it asks for — never an
   exception to the order [order-is-class-then-arrival-own-places-never-block]. What a
   dispatcher that keeps its own waiting Jobs Starved asks, so none of its threads blocks on
   the machine's memory or cores; a Job's memory and CPU are one start, decided at once. `:nest? false` nests it only in the lease `:nested-in` names, never in
   one this thread or process holds: a dispatcher's Jobs are independent of each other."
  [kind opts]
  (admit* kind opts false))

(defn- operator-owner
  "The Owner of this process's clutch's operator, as its composition root gives it
   (`launch/*operator*`), or nil where it binds none or cannot make it: what the bounded calls a
   verb makes are confirmed durable under."
  []
  (try (some-> launch/*operator* (#(%)) :owner) (catch Throwable _ nil)))

(def ^:private cap-watch-ms
  "How often a watchdog-enforced allocation's members are sampled against its memory cap."
  5000)

(defn- ^:dynamic *read-tagged-processes*
  "Every process `ps` lists, as `[{:pid :ppid :rss-bytes :tag}]` — :tag the Enclosure id its
   environment carries (`NIDO_ENCLOSURE`), nil where it shows none (an Apple binary hides its
   environment) — or nil where ps did not answer."
  []
  (try
    (let [mac? (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac")
          {:keys [exit out]} (if mac?
                               (launch/sh! {:timeout-ms 15000} "/bin/ps" "-axwwE" "-o" "pid=,ppid=,rss=,command=")
                               (launch/sh! {:timeout-ms 15000} "ps" "axwwe" "-o" "pid=,ppid=,rss=,command="))]
      (when (zero? exit)
        (vec (keep (fn [line]
                     (when-let [[_ pid ppid rss rest] (re-matches #"\s*(\d+)\s+(\d+)\s+(\d+)\s(.*)" line)]
                       {:pid (parse-long pid) :ppid (parse-long ppid) :rss-bytes (* 1024 (parse-long rss))
                        :tag (second (re-find #"(?:^|\s)NIDO_ENCLOSURE=(\S+)" rest))}))
                   (str/split-lines out)))))
    (catch Exception _ nil)))

(defn- allocation-tree
  "The processes of `procs` in the allocation whose container is process `root` and whose marker is
   `marker`: `root`, every process carrying `marker` wherever it now runs — a helper that
   daemonized and was reparented away from `root` keeps the marker, and is inside the allocation
   still (`containment`) — and every descendant of those carrying no Enclosure tag or one of `tags`
   (the allocation's marker, the one its container ran under), stopping at one carrying another's,
   with all under it — a Job or a Session's service started from inside it runs in its own
   [nested-work-runs-on-its-allocation]."
  [procs root tags marker]
  (let [kids  (group-by :ppid procs)
        mine? #(or (nil? (:tag %)) (contains? tags (:tag %)))
        roots (vec (distinct (concat (filter #(= root (:pid %)) procs)
                                     (when marker (filter #(= marker (:tag %)) procs)))))]
    (if (some #(= root (:pid %)) roots)
      (loop [found roots seen (set (map :pid roots)) frontier (mapv :pid roots)]
        (if-let [p (peek frontier)]
          (let [new (->> (get kids p) (filter mine?) (remove #(seen (:pid %))))]
            (recur (into found new) (into seen (map :pid new)) (into (pop frontier) (map :pid new))))
          found))
      [])))

(defn- ^:dynamic *end-pids!*
  "SIGTERM `pids`, and SIGKILL those still live three seconds later."
  [pids]
  (when (seq pids)
    (apply launch/sh! {:timeout-ms 15000} "kill" "-TERM" (map str pids))
    (Thread/sleep 3000)
    (when-let [live (seq (filter #(process-alive? % nil) pids))]
      (apply launch/sh! {:timeout-ms 15000} "kill" "-KILL" (map str live)))))

(defn- watch-cap!
  "Where Enclosure `enc`'s driver enforces caps by watchdog — it adopts no running process, so the
   allocation is process `root`, its tree and every process carrying its marker `id`, reparented or
   not (`allocation-tree`), whatever started each helper and however it was tagged — sample that
   tree's memory every `cap-watch-ms`, for as long as this process lives, and end its helpers once the allocation uses more than its cap: the helpers this
   process starts run under its allocation's cap [nested-work-runs-on-its-allocation]. A sample that
   cannot be read ends nothing."
  [{:keys [id caps capabilities]} root tags]
  (when (and (= :watchdog (:enforcement capabilities)) (pos-int? (:memory caps)))
    (doto (Thread. ^Runnable
                   (fn []
                     (loop []
                       (Thread/sleep (long cap-watch-ms))
                       (try
                         (when-let [procs (*read-tagged-processes*)]
                           (let [tree (allocation-tree procs root tags id)
                                 v    (reduce + 0 (keep :rss-bytes tree))]
                             (when (> v (:memory caps))
                               (binding [*out* *err*]
                                 (println (str "nido admission: this allocation uses " v
                                               " bytes, past its cap of " (:memory caps) " — ending its helpers"))
                                 (flush))
                               (*end-pids!* (vec (remove #{root} (map :pid tree)))))))
                         (catch InterruptedException e (throw e))
                         (catch Throwable _ nil))
                       (recur)))
                   (str "nido-allocation-cap-" id))
      (.setDaemon true)
      (.start))))

(defn- ^:dynamic *own-allocation!*
  "Make this running process an allocation of its own, before it waits, and answer the container
   its description names: where the host's driver enforces caps in the kernel (systemd --user), a
   new :job Enclosure owned by this clutch's operator — the Owner the recorder confirms durable
   before any call is placed in it [owned-before-it-exists] — into which the driver moves this
   process (`enclosure/adopt!`) and holds it to the Enclosure's caps, the allocation's cgroup this
   process its first; and every bounded call it makes from
   then on is placed in that Enclosure (`launch/*enclosure*`), so every process it starts runs
   inside the allocation, under its cap, never in an Enclosure beside it; on a host that places
   nothing (macOS), this process itself, as `{:pid :start :marker}`, its bounded calls placed in
   that Enclosure all the same, and its whole process tree — however each helper was started —
   held to its cap by a watchdog (`watch-cap!`). Throws, naming why, before anything is made or
   moved where its composition root binds no operator port (`launch/*operator*`) — an Enclosure
   no recorder could confirm the Owner of is never made — and where the driver could not move it
   under its caps. `owner` names whose start the allocation is for, in that refusal."
  [owner]
  (let [op  (or (operator-owner)
                (throw (ex-info (str "nido admission: " (:kind owner) " " (:id owner)
                                     " binds no operator port, so no allocation can be made for it: an"
                                     " Enclosure is owned only by an Owner the recorder confirms")
                                {:reason :no-operator :owner owner})))
        enc (enclosure/make op :job {})]
    ;; Whether the host's driver holds the Enclosure to its caps by placing a process in it (the
    ;; kernel's) or by a watchdog over what it tags is the Capabilities the port gives it: how
    ;; the process is moved and capped is the driver's alone [placement-is-platforms].
    (if (= :kernel (get-in enc [:capabilities :enforcement]))
      (let [{:keys [adopted failed]} (enclosure/adopt! launch/call! enc [(self-pid)])]
        (when-not (seq adopted)
          (throw (ex-info (str "could not move this process into an allocation of its own, under its cap: "
                               (or (:why (first failed)) "the manager did not move it"))
                          {:reason :not-placed :failed failed})))
        ;; Its bounded calls are wrapped into the allocation's own slice, beneath its cap, by an
        ;; Owner the recorder confirms — never into the operator Enclosure the root bound.
        (alter-var-root #'launch/*enclosure* (constantly enc))
        (alter-var-root #'launch/inherited-enclosure (constantly (constantly nil)))
        ;; The Enclosure this process was started inside: what its helpers started any other way
        ;; carry, so they are told from one started in another (`placed-tag?`).
        (cond-> {:enclosure (:id enc)} (*own-tag*) (assoc :tag (*own-tag*))))
      ;; A driver that adopts no running process (macOS's): this process is the allocation's
      ;; container, and the Enclosure holds what it starts — every bounded call is placed in it,
      ;; tagged, and a watchdog ends its members past the allocation's cap, as the launcher's
      ;; watchdog ends a Job's.
      ;; Its helpers are this process's tree: those its bounded calls start carry the
      ;; allocation's marker — or, where this process was itself started inside an Enclosure, whose
      ;; tag its bounded calls keep, that one — and one it starts any other way carries what it
      ;; carries; each is inside it (`containment`), and the watchdog holds the tree to its cap.
      (let [ran-under (*own-tag*)]
        ;; Every bounded call it makes from here on is placed in the allocation's Enclosure,
        ;; carrying its marker, never the tag this process inherited: the launcher places a process
        ;; started inside an Enclosure in that one, so a helper of a verb that was itself started in
        ;; one (a background boot) would carry the older tag, and once it daemonized and was
        ;; reparented away nothing would read it as this allocation's — not `containment`, not the
        ;; watchdog's `allocation-tree` — and it would run past the cap
        ;; [nested-work-runs-on-its-allocation]. Placed through the bound Enclosure, not the
        ;; inherited tag, so each call still waits on the recorder's answer that its Owner is
        ;; durable [owned-before-it-exists] — the wrapper included, whose root binds its clutch's
        ;; operator and recorder as every verb's does (`nido.boot.launcher/bind!`).
        (alter-var-root #'launch/*enclosure* (constantly enc))
        (alter-var-root #'launch/inherited-enclosure (constantly (constantly nil)))
        (watch-cap! enc (self-pid) (cond-> #{(:id enc)} ran-under (conj ran-under)))
        (cond-> {:pid (self-pid) :start (process-start (self-pid)) :marker (:id enc)}
          ran-under (assoc :tag ran-under))))))

(defn ^{:malli/schema [:=> [:cat [:map [:kind :keyword] [:id :string]]] :any]}
  wrapper-container!
  "The container a wrapper (`nido:admission:run`) that runs inside no allocation admits its start
   in, made before it waits: `:self` where it was placed in a Job's allocation cgroup no live start
   names yet (`own-container`) — that cgroup is a `:job` Enclosure's, already under its cap; where
   it was started inside a :session Enclosure — a Session's chat, which is Session work and never a
   Job [session-enclosure] — where it runs now, neither moved nor re-tagged: the `nido-in-` scope
   its driver placed it in there, else itself, uncapped as its Session's Enclosure is, its bounded
   calls staying in that Enclosure, which the Session's down ends; else a Job allocation of its own
   (`*own-allocation!*`), capped at its class's memory cap, or held to it by a watchdog where the
   driver adopts no running process — every helper started inside it runs on it and under its cap,
   admitted no more [nested-work-runs-on-its-allocation]. Work a chat starts that needs a cap is
   a Job of its own, admitted and capped where it is opened. Throws, naming why, where the
   allocation cannot be made."
  [owner]
  (let [records (read-records)]
    (cond
      (:cgroup (own-container records))                       :self
      (= :session (some-> (*own-tag*) enclosure/class-of))    (own-container records session-scope)
      :else                                                   (*own-allocation!* owner))))

(defn- place-inside!
  "Where this process runs inside the allocation `id` but was handed no Enclosure tag (a helper
   started with a cleared environment, found inside by its cgroup or ancestry), its bounded calls
   are placed in that allocation's Enclosure — the one its container names, or the marker it
   hands on — never in the operator Enclosure its composition root bound, which lies outside the
   allocation and its cap [nested-work-runs-on-its-allocation]. A process handed a tag keeps it.
   An allocation whose container is a bare cgroup is held by the cgroup itself: what this process
   starts unwrapped stays in it, so its calls run unwrapped, carrying the tag its starter ran under,
   else the Enclosure its cgroup path names (the `nido-jobs-` slice its driver placed it in) — a
   tag `containment` reads as placed there."
  [id]
  (when-not (or (= id @entered) (#'launch/inherited-enclosure))
    (when-let [c (some #(when (= id (:id %)) (or (:container %) (:awaits %))) (read-records))]
      (when-let [enc (or (some-> (:enclosure c) str)
                         (:marker c)
                         (when (string? (:cgroup c))
                           (or (:tag c)
                               (last (filter #(re-matches #"nido-jobs-.+\.slice" %)
                                             (str/split (:cgroup c) #"/")))
                               (last (remove str/blank? (str/split (:cgroup c) #"/"))))))]
        (alter-var-root #'launch/inherited-enclosure (constantly (constantly enc)))))))

(defn ^{:malli/schema [:=> [:cat :keyword [:map [:owner [:map [:kind :keyword] [:id :string]]]
                                         [:class {:optional true} [:enum :person :unit :background]]
                                         [:cap-bytes {:optional true} :int]
                                         [:on-wait {:optional true} fn?]]]
                       [:enum :admitted :inside]]}
  enter!
  "Enter admission as this process starts, as a start of `kind`, before it takes any lock
   [admission-at-process-entry]: `:inside` at once where the process already runs inside an
   allocation (`allocation`) — it runs on that one and is never admitted again
   [nested-work-runs-on-its-allocation]; else the process first becomes an allocation of its own,
   for `:owner` (`*own-allocation!*`), its description naming that container, and waits there
   until the start is admitted, answering `:admitted`. From then on everything this process starts
   is inside it, and it holds exactly while its container lives [held-is-read-off-the-kernel]:
   nothing releases it. `:class`, `:cap-bytes` and `:on-wait` are `admit!`'s.

   Otherwise it fails before admitting anything, naming why — the process could not be made an
   allocation, or its description could not be written or the gate's lock taken — and leaves
   nothing behind [one-description-parse]."
  [kind {:keys [owner class cap-bytes on-wait]}]
  (if-let [id (allocation)]
    (do (place-inside! id) :inside)
    (let [why       (fn [what ^Throwable t]
                      (ex-info (str "nido admission: could not enter as " (name kind) ": " what
                                    (some->> (ex-message t) (str " — ")))
                               {:reason :not-entered :kind kind} t))
          container (try (*own-allocation!* owner)
                         (catch Throwable t (throw (why "this process could not become an allocation" t))))
          lease     (try (admit* kind (cond-> {:container container :class class :on-wait on-wait}
                                        (pos-int? cap-bytes) (assoc :cap-bytes cap-bytes))
                                 true)
                         (catch InterruptedException t (throw t))
                         (catch Throwable t (throw (why "its description could not be written or the gate's lock taken" t))))]
      (reset! entered (:id lease))
      :admitted)))

(def ^:private verb-kind
  "The kind a nido verb enters admission as when bb.edn declares it neither light nor of a kind of
   its own: nobody classified it, so it is admitted [admission-at-process-entry] — requesting its
   allocation's cap, as every kind the cost table lacks does [request-is-the-kinds-peak]."
  :nido-verb)

(defn ^{:malli/schema [:=> [:cat :string :any] [:enum :admitted :inside]]}
  enter-verb!
  "Enter admission as the nido verb `task` starts — what bb.edn's :enter runs for every task it
   does not declare light — as a start of the kind it declares (`declared`), else `verb-kind`, in
   this process's own class (`own-class`: :person at a terminal). Says on stderr, once, what it
   waits for; a verb that cannot enter is ended with exit 75, before it does anything, naming why."
  [task declared]
  (let [kind (if (keyword? declared) declared verb-kind)]
    (try
      (enter! kind {:owner   {:kind :verb :id (str task)}
                    :on-wait #(binding [*out* *err*]
                                (println (str "nido admission: " task " waits to start as " (name kind) " — " %))
                                (flush))})
      (catch clojure.lang.ExceptionInfo e
        (binding [*out* *err*] (println (ex-message e)) (flush))
        (System/exit 75)))))

(defn- admit*
  [kind {:keys [class on-wait nested-in nest? cpu cap-bytes container key arrival pool]} wait?]
  (let [cost (or (:peak-bytes (get (*read-cost-table*) kind))
                 (when (pos-int? cap-bytes) cap-bytes)
                 (job-cap-bytes))
        ;; `:nest? false`: nested only in the lease `:nested-in` names, never in one this thread or
        ;; process happens to hold — a dispatcher admitting independent Jobs.
        nest (nested-claim (or nested-in (when-not (false? nest?) (enclosing))))
        class (if (class-rank class) class (own-class))
        ;; A refused try under a key keeps its place in line; its next try takes that place up.
        keep? (and (not wait?) (string? key))]
    ;; Everything a start holds is taken inside `acquiring`, from its description on: a start that
    ;; gives up — interrupted, or failing anywhere — leaves none of it behind.
    (acquiring
     (fn [hold!]
       (.mkdirs (io/file (str (*root*))))
       (let [rec (hold! #(with-gate*
                           (fn []
                             (let [now    (System/currentTimeMillis)
                                   before (when keep?
                                            (some (fn [r] (when (and (= :waiting (:state r)) (= key (:key r))) r))
                                                  (read-records)))
                                   rec (cond-> {:id            (or (:id before) (new-id)) :state :waiting :kind kind
                                                :holder        (self-pid)
                                                :holder-start  (process-start (self-pid))
                                                :class         class
                                                ;; A stated arrival — a Job's opening — is never later
                                                ;; than now: a start cannot arrive after it asks.
                                                :arrival       (or (:arrival before)
                                                                   (when (int? arrival) (min (long arrival) now))
                                                                   now)
                                                :nested-in     nest
                                                :request-bytes cost}
                                         keep?           (assoc :asked-at now)
                                         (pos-int? cpu)  (assoc :cpu cpu)
                                         pool            (assoc :pool pool)
                                         key             (assoc :key key)
                                         (= :self container) (assoc :container (own-container (read-records)))
                                         (map? container)    (assoc :container container
                                                                    :contained-at (System/currentTimeMillis)))]
                               (write-record! rec)
                               rec)))
                        (fn [rec] (forget! (:id rec))))
             id  (:id rec)]
         (hold! #(swap! held assoc id {:thread (Thread/currentThread)})
                (fn [_] (swap! held dissoc id)))
         (loop [told? false]
           (let [r (with-gate*
                     (fn []
                       ;; The clock is read after the host: the moment an admission is logged at
                       ;; is never earlier than the reading that admitted it.
                       (let [records (read-records)
                             host    (*read-host*)
                             now     (System/currentTimeMillis)
                             {:keys [pid start]} (:container rec)
                             {:keys [admit? unmeasured why excess]} (decide rec records host now)]
                         ;; Its container ended while it waited: the description is stale, and
                         ;; there is nothing left to admit.
                         (when (and pid (not (process-alive? pid start)))
                           (throw (ex-info (str "process " pid ", which was to hold this start, has ended")
                                           {:reason :no-holder :pid pid})))
                         ;; At every look, not only as it asks: the pool's limit may first be
                         ;; readable, or be lowered, while this waits.
                         (refuse-second-reservation! rec records)
                         (refuse-never-fits! rec)
                         (if admit?
                           (let [admitted (cond-> (-> rec (assoc :state :admitted :admitted-at now) (dissoc :asked-at))
                                            (:container rec)  (assoc :contained-at now)
                                            (pos-int? excess) (assoc :excess excess))]
                             (write-record! admitted)
                             (log-admission! admitted now unmeasured)
                             {:lease (->lease admitted) :unmeasured unmeasured})
                           {:why why}))))]
             (cond
               (:lease r)
               (do (warn-unmeasured! kind (:unmeasured r)) (:lease r))

               (not wait?)
               (do (swap! held dissoc id)
                   (when-not keep? (forget! id))
                   {:starved (:why r)})

               :else
               (do (when (and on-wait (not told?)) (on-wait (:why r)))
                   (Thread/sleep (long poll-ms))
                   (recur true))))))))))

(defn ^{:malli/schema [:=> [:cat :Lease :Container] :Lease]}
  contain!
  "Name the container `lease`'s work lives in — the Enclosure a dispatcher's Job runs in, once a
   process runs in it: name none before its first, which an empty container would read as ended.
   From then on the lease holds exactly while that container has a process, whatever becomes of
   the process that took it: it outlives a dispatcher that stops, and ends when its work does.
   What the container uses is netted off what the lease still owes.

   An Enclosure handed `:awaiting? true` — the one a Job's Attempt is recorded to run in, before
   its process can start — is named as awaited instead: the lease still names no container, and
   holds while the process that took it lives or that Enclosure has a process, so work that starts
   there before it is named is never read as ended for want of its name — and, for
   `await-start-grace-ms`, while that Enclosure is still empty — and, where it names `:starter`
   ({:pid :start}, the process that will start the work there), for as long as that process lives,
   so a starter that is slow to start the work never finds its lease gone. A lease that no longer
   holds throws rather than await anything."
  [lease container]
  (if (:awaiting? container)
    (let [awaits  (dissoc container :awaiting? :starter)
          starter (let [{:keys [pid start]} (:starter container)]
                    (when (int? pid) (cond-> {:pid pid} (int? start) (assoc :start start))))]
      (with-gate*
        (fn []
          (let [rec (some #(when (= (:id lease) (:id %)) %) (read-records))]
            ;; A lease that no longer holds cannot carry the work it was to cover: said, never
            ;; passed over, so whoever is about to start that work does not start it unleased.
            (when-not rec
              (throw (ex-info (str "lease " (:id lease) " holds no longer: it cannot await " (pr-str awaits))
                              {:lease (:id lease) :awaits awaits})))
            (when-not (:container rec)
              (write-record! (cond-> (assoc rec :awaits awaits :awaited-at (System/currentTimeMillis))
                               starter (assoc :awaited-by starter)))))))
      lease)
    (do
      (with-gate*
        (fn []
          (when-let [rec (some #(when (= (:id lease) (:id %)) %) (read-records))]
            (write-record! (-> rec
                               (dissoc :awaits :awaited-at :awaited-by :began-at)
                               (assoc :container container :contained-at (System/currentTimeMillis)))))))
      (assoc lease :container container))))

(defn ^{:malli/schema [:=> [:cat :string [:map [:pid :int] [:start {:optional true} :int]]] :nil]}
  began!
  "Say that `process` ({:pid :start}) — an Attempt's top process — was started in Enclosure
   `enclosure-id`: every lease that awaits that Enclosure (`contain!`) and names no container yet
   holds from now on only while that process or the Enclosure lives, never for its taker's sake,
   so work that runs and ends before the Enclosure is named as its container holds nothing once it
   has [held-is-read-off-the-kernel]. A lease that awaits no such Enclosure is left as it is."
  [enclosure-id {:keys [pid start]}]
  (with-gate*
    (fn []
      (doseq [rec (read-records)
              :when (and (nil? (:container rec)) (= enclosure-id (get-in rec [:awaits :enclosure])))]
        (write-record! (assoc rec
                              :awaited-by (cond-> {:pid pid} (int? start) (assoc :start start))
                              :began-at (System/currentTimeMillis))))))
  nil)

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :Lease]]}
  keyed
  "The admitted start a dispatcher took under `key`, read off the gate, or nil where none holds: what
   a dispatcher that started again finds its Jobs' leases by, rather than admitting them again.
   This process holds a lease it finds so, as the dispatcher before it did: a start it nests in
   that lease is inside it, though the lease still names the earlier dispatcher as its holder."
  [key]
  (when-let [l (some #(when (and (= :admitted (:state %)) (= key (:key %))) (->lease %)) (read-records))]
    (swap! adopted conj (:id l))
    l))

(defn ^{:malli/schema [:=> [:cat :Lease] :nil]}
  release!
  "Withdraw `lease` where it names no container: its description is deleted. One naming a
   container — a cgroup, an Enclosure or a wrapper process — is left to the kernel: it holds while
   its container has a process and is stale once it has none, so a start's end is never written,
   only read. One that awaits an Enclosure (`contain!`) which has a process now names it, and is
   left to the kernel so; one whose awaited Enclosure has none is withdrawn."
  [lease]
  (let [id  (:id lease)
        rec (some #(when (= id (:id %)) %) (read-records))
        c   (or (:container rec) (:container lease))]
    (swap! held dissoc id)
    (swap! adopted disj id)
    (when-not c
      (if (and (:awaits rec) (:live? (*read-container* (:awaits rec))))
        (with-gate*
          (fn []
            (when-let [rec (some #(when (= id (:id %)) %) (read-records))]
              (write-record! (-> rec
                                 (dissoc :awaits :awaited-at :awaited-by :began-at)
                                 (assoc :container (:awaits rec) :contained-at (System/currentTimeMillis)))))))
        (forget! id)))
    nil))

(def ^:private beyond-any-host-bytes
  "More memory than any host has: 1 EiB. A request above it never fits, whether or not the
   containers' limit can be read, and one within it can be summed with others as a long."
  (bit-shift-left 1 60))

(defn ^{:malli/schema [:=> [:cat [:map [:pid :int] [:memory-bytes :int]
                               [:class {:optional true} [:enum :person :unit :background]]
                               [:on-wait {:optional true} fn?]]]
                       :Lease]}
  reserve-container!
  "Wait until the machine's containers have room for one that may use `:memory-bytes`, then return
   its lease, held while process `:pid` — the one that runs the container — lives
   [held-is-read-off-the-kernel], whatever becomes of this process. The request is what the caller
   states, the memory limit it gives the container [request-is-the-kinds-peak]. It is asked for
   inside an allocation too, and nested in none: a container is the daemon's child, so it runs on
   no allocation of its starter's [pool-holds-whole-requests].

   Throws, admitting nothing, where `:pid` is no live process or ends while this waits, or where
   none would end well: `:pid` already holds a reservation — it asks once, for all the containers
   it runs — or the request is over the limit all containers share, as it asks or as that limit reads at any
   look while it waits, or over what any host has."
  [{:keys [pid memory-bytes class on-wait]}]
  (let [start (process-start pid)]
    (when-not (process-alive? pid start)
      (throw (ex-info (str "no process " pid " runs to hold the reservation") {:reason :no-holder :pid pid})))
    ;; Before its size is judged: a process that holds one is told so, whatever it asks for, since
    ;; no size would be admitted.
    (refuse-second-reservation! {:pool container-pool :container {:pid pid}} (read-records))
    (when (> memory-bytes beyond-any-host-bytes)
      (throw (ex-info "a container of that size can never fit: it is more memory than any machine has"
                      {:reason :never-fits :memory-bytes memory-bytes})))
    (refuse-never-fits! {:pool container-pool :request-bytes memory-bytes})
    (when (locked?) (refuse-under-lock! :container))
    (admit* :container {:class class :on-wait on-wait :nest? false :cap-bytes memory-bytes :pool container-pool
                  :container {:pid pid :start start}}
            true)))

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
                              [:class {:optional true} [:enum :person :unit :background]]
                              [:end-grace-ms {:optional true} [:int {:min 0 :max 5000}]]]]
                        [:vector :string]]]}
  wrap-command
  "The argv that runs `argv` once a start of `kind` is admitted, holding its lease for the
   command's life — what a caller prefixes a launch with, so the wait happens inside the launched
   process. Inside an allocation — a verb that entered admission as it started — it waits for
   nothing: it runs on that allocation [nested-work-runs-on-its-allocation]. Under a lock
   (`under-lock`) it is refused outside one, since its caller would wait for it holding the lock.
   A start made from inside a lease this thread holds, or that this process was started
   under, is nested in it — unless `:nest? false`, for an argv that is run somewhere else, as a
   command typed into a person's terminal is, and so is inside no lease of this one's. `:class` is
   the admission class it waits in [order-is-class-then-arrival] — a launcher that knows a person
   waits on it states :person — else this process's own (`own-class`). With
   `:end-grace-ms` — from 0 to `wrapper-end-grace-ms`, never
   longer, so `wrapper-stop-ms` still covers it — the wrapper gives the command that long, once
   asked to stop, before it kills what lives on of it, instead of `wrapper-end-grace-ms`.

   While the command waits, the file `NIDO_ADMISSION_WAIT_FILE` names in the environment, when it
   names one, exists; the command does not inherit the variable."
  ([kind argv] (wrap-command kind argv {}))
  ([kind argv {:keys [nest? end-grace-ms class] :or {nest? true}}]
   (when (some? end-grace-ms)
     (when-not (and (int? end-grace-ms) (<= 0 end-grace-ms wrapper-end-grace-ms))
       (throw (ex-info (str "an end grace is 0 to " wrapper-end-grace-ms "ms, not " (pr-str end-grace-ms))
                       {:end-grace-ms end-grace-ms}))))
   (when (and nest? (locked?) (not (allocation)))
     (refuse-under-lock! kind))
   (let [dir    (nido-dir)
         nested (when nest? (enclosing))]
     (into [(bb-binary) "--classpath" (str dir "/src:" dir "/resources") "-m" "tasks.nido-admission"
            "run" ":kind" (pr-str kind) ":class" (pr-str (if (class-rank class) class (own-class)))]
           (concat (when nested [":nested-in" (pr-str nested)])
                   (when (some? end-grace-ms) [":end-grace-ms" (str end-grace-ms)])
                   ["--"] argv)))))

(defn ^{:malli/schema [:=> [:cat] :GateStatus]}
  status
  "The gate now: measured, carrying every reading, or unmeasured, naming the readings it could not
   take — :containers among them, where this host's containers share a cgroup whose limit or use
   cannot be read; its CPU — :capacity, :load (the CPU busy in centicores as the gate reads it — the
   1-minute load, or on macOS the measured minute average — nil unread) and :reserved,
   what the live leases reserve (`cpu-owed`), all in centicores; with every live lease and every
   waiter, the waiters in the order they will be admitted; and `:unparsed`, the description files
   that do not parse, where there are any — read as no start, so a person can see and remove them."
  []
  (let [{:keys [available-bytes pressure load load-at cores]} (*read-host*)
        {:keys [records unparsed]} (read-descriptions)
        cap        (cpu-capacity cores)
        unmeasured (cond-> #{}
                     (nil? available-bytes) (conj :memory)
                     (nil? pressure)        (conj :pressure)
                     (and (nil? load) *measure-cpu?*) (conj :load)
                     (:unread? (*read-pool* container-pool)) (conj :containers))]
    (cond-> {:measured?       (empty? unmeasured)
             :pressure        pressure
             :available-bytes available-bytes
             :cpu             (cond-> {:capacity cap
                                       :load     (when load (long (Math/ceil (* 100 (double load)))))
                                       :reserved (reduce + 0 (vals (cpu-owed cap records)))}
                                load-at (assoc :load-at load-at))
             :leases          (mapv ->lease (filter #(= :admitted (:state %)) records))
             :waiters         (mapv ->waiter (sort-by precedence (filter #(= :waiting (:state %)) records)))}
      (seq unmeasured) (assoc :unmeasured unmeasured)
      (seq unparsed)   (assoc :unparsed unparsed))))

(defn ^{:malli/schema [:=> [:cat] :GateStatus]}
  shared-status
  "The gate now, as `status` answers it, for a reader that decides nothing by it and so measures no
   CPU: on macOS its CPU's :load is the reading the host's processes share, as it is, however old,
   with the time it was taken as :load-at — nil, with no :load-at, where none was ever written.
   That is no reading the gate could not take, so it is not named :unmeasured: an admission
   measures for itself."
  []
  (binding [*measure-cpu?* false] (status)))

;; ---------------------------------------------------------------------------
;; The census: what runs around the gate
;; ---------------------------------------------------------------------------

(defn- argv-of
  "The command line `command` as its words: the program's base name and the arguments after it.
   An interpreter (node, bun, bash, sh) running a script is read as the script: `node …/claude -p x`
   is the program claude."
  [command]
  (let [ws   (str/split (str/trim (str command)) #"\s+")
        base #(last (str/split (str %) #"/"))
        prog (base (first ws))]
    (if (and (#{"node" "bun" "bash" "sh" "zsh"} prog) (second ws) (not (str/starts-with? (second ws) "-")))
      {:program (base (second ws)) :args (vec (nnext ws))}
      {:program prog :args (vec (rest ws))})))

(def ^:private bb-valued-options
  #{"--config" "--deps-root" "-cp" "--classpath" "--init" "-f" "--file" "-e" "--eval" "-m" "--main"
    "-x" "--exec"})

(defn- bb-task
  "The task a bb command line runs — the first of its arguments that is no option — or nil where it
   is not bb's, or runs no task."
  [{:keys [program args]}]
  (when (= "bb" program)
    (loop [[a & more] args]
      (cond (nil? a)                     nil
            (bb-valued-options a)        (recur (rest more))
            (str/starts-with? a "-")     (recur more)
            :else                        a))))

(defn- clojure-main
  "The main namespace a Clojure command line runs and the aliases it names:
   `{:main ns :aliases #{…}}` for `java … clojure.main -m ns …` or `clojure|clj … -M[:a:b] [-m ns]`,
   else nil. Only what precedes the program's own arguments is read."
  [{:keys [program args]}]
  (case program
    "java" (let [i (.indexOf ^java.util.List args "clojure.main")]
             (when (and (>= i 0) (= "-m" (get args (inc i))))
               {:main (get args (+ i 2)) :aliases #{}}))
    ("clojure" "clj")
    (let [i (first (keep-indexed (fn [i a] (when (or (str/starts-with? a "-M") (str/starts-with? a "-X")) i)) args))]
      (when i
        {:aliases (set (rest (str/split (get args i) #":")))
         :main    (when (= "-m" (get args (inc i))) (get args (+ i 2)))}))
    nil))

(def ^:private service-forms
  "nido's long-running services, each a predicate of the command line's words: the core, the
   intake host, the dashboard, the TUI, the desk and an on-demand front. Each is light: it is not
   admitted itself [bypass-is-closed]. What a service's command line names in its arguments makes
   no process a service."
  [[:core      #(or (= "nido.core.release" (:main (clojure-main %))) (= "nido:core:start" (bb-task %)))]
   [:intake    #(= "nido:intake:run" (bb-task %))]
   [:dashboard #(= "nido:ui" (bb-task %))]
   [:tui       #(= "nido:tui" (bb-task %))]
   [:desk      #(= "nido:desk" (bb-task %))]
   [:front     #(= "nido:session:front" (bb-task %))]])

(def ^:private launcher-forms
  "The commands a declared launcher starts work of a named kind as, each a predicate of the command
   line's words — an agent's CLI (an agent turn, a judge, a review or design run's agent), a fukan
   reading — besides every nido verb bb.edn does not declare light (`heavy-verbs`): what the census
   counts where one runs outside every allocation [bypass-is-closed-unadmitted-reading]. A tool
   call (git, jj, rg, ps, systemctl and the like) matches none, whatever its arguments name, and
   neither does an agent's CLI asked about itself (`claude --version`, a provider's health probe):
   an agent run is the form the executors start one as — `claude -p|--print …`, `codex exec …` —
   the one `nido work` hands a terminal to — `claude --session-id|--resume …`, `codex --cd …` —
   or the ACP adapter a chat's agent runs as (`npx … @agentclientprotocol/claude-agent-acp@…`, and
   the `claude-agent-acp` script npx starts)."
  [[:agent-run #(case (:program %)
                  "claude" (boolean (some #{"-p" "--print" "--resume" "--session-id"} (:args %)))
                  "codex"  (or (= "exec" (first (remove (fn [a] (str/starts-with? a "-")) (:args %))))
                               (boolean (some #{"--cd"} (:args %))))
                  "claude-agent-acp" true
                  "npx"    (boolean (some-> (first (remove (fn [a] (str/starts-with? a "-")) (:args %)))
                                            (str/replace #"@[^/@]*$" "")
                                            (str/ends-with? "claude-agent-acp")))
                  false)]
   [:fukan     #(let [m (clojure-main %)]
                  (or (contains? (:aliases m) "fukan") (#{"fukan.cli" "fukan.main"} (:main m))))]])

(defn- heavy-verbs
  "The nido verbs the bb.edn beside this code declares anything but light — each enters admission
   as its process starts [admission-at-process-entry] — or none where it holds no bb.edn."
  []
  (try
    (let [f (io/file (nido-dir) "bb.edn")]
      (when (.exists f)
        (->> (:tasks (edn/read-string {:default (fn [_ v] v)} (slurp f)))
             (keep (fn [[k v]] (when (and (symbol? k) (map? v) (not= :light (:admission v)))
                                 (str k))))
             set)))
    (catch Exception _ nil)))

(defn- named-kind
  "The named kind `command` is a form of, or nil: an agent's CLI, a fukan reading, or a nido verb
   not declared light — read off the program and the task it runs, never off its arguments."
  [verbs command]
  (let [argv (argv-of command)]
    (or (some (fn [[k form?]] (when (form? argv) k)) launcher-forms)
        (when (some-> (bb-task argv) verbs) :nido-verb))))

(defn- ^:dynamic *read-census-processes*
  "Every process as `[{:pid :ppid :pgid :started :command :tag :lease}]` — when it started, as ps prints
   it (`lstart`, to the second: with the pid, what tells one process from a later one reusing its
   pid), its own command line, the Enclosure id and the lease id its environment carries where ps
   shows them — or nil where ps did not answer.
   Two listings joined by pid: the command is read without the environment, so a variable's value
   is never read as a command."
  []
  (try
    (let [mac? (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac")
          ps   (if mac? "/bin/ps" "ps")
          cmds (launch/sh! {:timeout-ms 15000} ps (if mac? "-axww" "axww") "-o" "pid=,ppid=,pgid=,lstart=,command=")
          envs (launch/sh! {:timeout-ms 15000} ps (if mac? "-axwwE" "axwwe") "-o" "pid=,command=")]
      (when (and (zero? (:exit cmds)) (zero? (:exit envs)))
        (let [env (into {} (keep (fn [line]
                                   (when-let [[_ pid rest] (re-matches #"\s*(\d+)\s(.*)" line)]
                                     [(parse-long pid)
                                      {:tag   (second (re-find #"(?:^|\s)NIDO_ENCLOSURE=(\S+)" rest))
                                       :lease (second (re-find (re-pattern (str "(?:^|\\s)" lease-env "=(\\S+)")) rest))}])))
                        (str/split-lines (:out envs)))]
          (vec (keep (fn [line]
                       (when-let [[_ pid ppid pgid started command]
                                  (re-matches #"\s*(\d+)\s+(\d+)\s+(\d+)\s+(\w{3}\s+\w{3}\s+\d+\s+\d\d:\d\d:\d\d\s+\d{4})\s+(.*)" line)]
                         (let [pid (parse-long pid)]
                           (merge {:pid pid :ppid (parse-long ppid) :pgid (parse-long pgid)
                                   :started (str/replace started #"\s+" " ")
                                   :command command}
                                  (env pid)))))
                     (str/split-lines (:out cmds)))))))
    (catch Exception _ nil)))

(defn- enclosure-members
  "The pids of `procs` an Enclosure `id` holds where no cgroup says so, reconstructed as the driver
   that tags what it starts reconstructs them: those tagged with it, every process sharing a tagged
   one's process group, and every descendant of either — stopping at every process in another
   Enclosure, with all under it: one tagged with another's id, or one that shows no tag in the
   process group of one that is. A process whose environment ps hides (an Apple binary, a child
   whose environment was not read) is its tagged ancestor's member."
  [procs id]
  (let [tagged (filter #(= id (:tag %)) procs)
        groups (set (keep :pgid tagged))
        others (into #{} (comp (filter #(and (:tag %) (not= id (:tag %)))) (keep :pgid) (remove groups))
                     procs)
        other? #(if (:tag %) (not= id (:tag %)) (boolean (some-> (:pgid %) others)))
        seed   (into (set (map :pid tagged))
                     (comp (filter #(and (:pgid %) (groups (:pgid %)) (not (other? %)))) (map :pid))
                     procs)
        kids   (group-by :ppid procs)]
    (loop [found seed, frontier (vec seed)]
      (if-let [p (peek frontier)]
        (let [new (->> (get kids p) (remove other?) (map :pid) (remove found))]
          (recur (into found new) (into (pop frontier) new)))
        found))))

(defn- census-of
  "What runs around the gate among `procs`, given the starts that hold now (`records`) and the nido
   verbs that are not light (`verbs`): `{:jobs-slice [...] :started-by-services [...]}`, each
   `{:pid :started :command}` — every process in the jobs slice (on a host that places, under
   nido-jobs.slice; elsewhere, in a :job Enclosure) that no admitted start's allocation holds; and
   every process one of nido's long-running services started, directly or not, that is of a named
   kind (`named-kind`) and that no admitted start's allocation holds — a Session's Enclosure is
   none, and neither is a container's reservation, which holds nothing of the script that made it
   [pool-holds-whole-requests]. Where no cgroup an Enclosure driver placed it in says where a process is — it has none,
   or a driver that tags rather than places left it in its starter's (Linux without a systemd user
   manager) — an Enclosure holds what its driver reconstructs as
   its members (`enclosure-members`): an untagged descendant of a tagged process is its — both for
   whether it is in the jobs slice and for whether an admitted allocation holds it. A
   service's own processes, its tool calls, the light verbs it runs and a start still waiting at
   the gate are none of these [bypass-is-closed-unadmitted-reading]."
  [records procs verbs cgroup-of]
  (let [admitted (filter #(and (= :admitted (:state %)) (nil? (:pool %))) records)
        waiting  (set (keep #(when (and (= :waiting (:state %)) (nil? (:pool %))) (:holder %)) records))
        parent   (into {} (map (juxt :pid :ppid)) procs)
        chain    (fn [pid] (loop [p pid acc [] seen #{}]
                             (if (or (nil? p) (zero? p) (seen p)) acc
                                 (recur (parent p) (conj acc p) (conj seen p)))))
        class-of (fn [tag] (some-> tag enclosure/class-of))
        service  (into {} (keep (fn [{:keys [pid command]}]
                                  (let [argv (argv-of command)]
                                    (some (fn [[k form?]] (when (form? argv) [pid k])) service-forms))))
                       procs)
        ;; where no cgroup places a process, it is in the jobs slice when a :job Enclosure holds it
        ;; as that Enclosure's driver reconstructs it — its untagged helpers with it
        in-job   (delay (into #{} (comp (keep :tag) (distinct) (filter #(= :job (class-of %)))
                                        (mapcat #(enclosure-members procs %)))
                              procs))
        held     (delay (into #{} (comp (keep #(some-> (or (:container %) (:awaits %)) :enclosure str))
                                         (distinct)
                                         (mapcat #(enclosure-members procs %)))
                              admitted))
        ;; a cgroup an Enclosure driver placed the process in: one under a class slice. Any other
        ;; — none, or the one a host whose driver tags rather than places leaves it in — says
        ;; nothing of which Enclosure holds it
        placed?  (fn [cg] (boolean (and cg (some #(str/includes? cg %)
                                                 ["nido-jobs.slice" "nido-sessions.slice" "nido-operator.slice"]))))
        inside?  (fn [{:keys [pid tag lease]} cg]
                   (or (some #(containment % cg (chain pid) tag lease) admitted)
                       ;; no cgroup places it: an Enclosure holds it as its driver reconstructs it
                       (and (not (placed? cg)) (contains? @held pid))))
        row      (fn [{:keys [pid started command]}]
                   (cond-> {:pid pid :command (subs command 0 (min 300 (count command)))}
                     started (assoc :started started)))]
    (reduce
     (fn [acc {:keys [pid command] :as p}]
       (if (or (service pid) (waiting pid))
         acc
         (let [cg      (cgroup-of pid)
               in-jobs (if (placed? cg)
                         (str/includes? cg "nido-jobs.slice")
                         (contains? @in-job pid))
               by-svc  (some service (rest (chain pid)))
               kind    (when by-svc (named-kind verbs command))
               out?    (delay (not (inside? p cg)))]
           (cond-> acc
             (and in-jobs @out?)
             (update :jobs-slice conj (row p))
             (and kind @out?)
             (update :started-by-services conj (assoc (row p) :service by-svc :kind kind))))))
     {:jobs-slice [] :started-by-services []}
     procs)))

(defn- ^:dynamic *census-root*
  "Where the census lines live: beside the admission log, under the machine directory."
  []
  (file (clutch/machine-dir) "admission" "census"))

(defn ^{:malli/schema [:=> [:cat :int] [:maybe :map]]}
  census!
  "Count, at `now`, what runs around the gate (`census-of`), and append it as one line to the
   census beside the admission log; answers the line, or nil where the processes could not be read
   — nothing is appended then, and the reading reports that stretch :unknown. Admits, orders and
   ends nothing [throughput-is-a-separate-reading]."
  [now]
  (when-let [procs (*read-census-processes*)]
    (let [c    (census-of (read-records) procs (or (heavy-verbs) #{}) *cgroup-of*)
          line (assoc c :at now)
          dir  (*census-root*)
          f    (file dir (str (* log-day-ms (quot now log-day-ms)) ".edn"))]
      (.mkdirs (io/file (str dir)))
      (Files/write (.toPath f) (.getBytes (str (pr-str line) "\n") "UTF-8")
                   ^"[Ljava.nio.file.OpenOption;" (into-array OpenOption [StandardOpenOption/CREATE
                                                                          StandardOpenOption/APPEND]))
      line)))

(defn ^{:malli/schema [:=> [:cat :int :int] [:vector :map]]}
  censuses
  "Every census line whose :at is in [from, to), oldest first: {:at :jobs-slice
   :started-by-services}. A line that does not parse is left out."
  [from to]
  (let [dir (io/file (str (*census-root*)))]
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
         (sort-by :at)
         vec)))
